package com.lilinnan.shortcutx.dialog;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import com.lilinnan.shortcutx.OverlayDialogActivity;
import com.lilinnan.shortcutx.ScriptApi;

import org.mozilla.javascript.Scriptable;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-instance session registry and window-stack coordinator for {@link OverlayDialogActivity}.
 *
 * <p>Key properties:</p>
 * <ul>
 *   <li>Unlimited stacked dialogs (e.g., confirm/loading modal on top of an interactive dialog).</li>
 *   <li>Zero shell argument serialization: only a short {@code session_id} is passed to the Activity.</li>
 *   <li>Smart launch: stacks directly on top of an already visible dialog Activity (instant, zero flicker);
 *       uses {@code su -c am start} to bypass Background Activity Launch (BAL) when triggered from background;
 *       falls back cleanly to {@code context.startActivity} if Root is unavailable.</li>
 *   <li>Automatic cleanup of leaked dialogs when a script execution finishes.</li>
 * </ul>
 */
public final class DialogManager {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicLong SEQ = new AtomicLong(1);
    private static final java.util.concurrent.atomic.AtomicInteger SCREENSHOT_DEPTH =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final Map<String, DialogSession> SESSIONS = new ConcurrentHashMap<>();
    private static final Deque<WeakReference<OverlayDialogActivity>> ACTIVE_ACTIVITIES = new ArrayDeque<>();

    public static boolean isScreenshotInFlight() {
        return SCREENSHOT_DEPTH.get() > 0;
    }

    private DialogManager() {
    }

    public static DialogSession open(
            Context context,
            ScriptApi api,
            String runToken,
            DialogSpec.WindowSpec spec,
            Scriptable scope
    ) {
        String sid = "dlg_" + System.currentTimeMillis() + "_" + SEQ.getAndIncrement();
        DialogSession session = new DialogSession(sid, runToken, spec, scope);
        SESSIONS.put(sid, session);

        Activity topHost = peekTopActivity();
        boolean launched = false;
        if (topHost != null) {
            // Stack directly on top of the current dialog in the same transparent task — instant & smooth!
            final Activity parent = topHost;
            final boolean[] ok = {false};
            final java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
            MAIN.post(() -> {
                try {
                    if (!parent.isFinishing() && !parent.isDestroyed()) {
                        Intent intent = new Intent(parent, OverlayDialogActivity.class);
                        intent.putExtra(OverlayDialogActivity.EXTRA_SESSION_ID, sid);
                        parent.startActivity(intent);
                        ok[0] = true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    startLatch.countDown();
                }
            });
            try {
                startLatch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            launched = ok[0];
        }

        if (!launched) {
            // Bypass Android 10+ BAL when triggered in background via physical shortcut
            String out = api != null
                    ? api.shell.exec("am start -n com.lilinnan.shortcutx/.OverlayDialogActivity"
                    + " -f 0x18080000 --es " + OverlayDialogActivity.EXTRA_SESSION_ID + " '" + sid + "'")
                    : "";
            if (out != null && !out.isEmpty() && !out.contains("Error")) {
                launched = true;
            }
        }

        if (!launched) {
            // Fallback when Root is unavailable (e.g. running from foreground UI)
            try {
                Intent intent = new Intent(context, OverlayDialogActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                intent.putExtra(OverlayDialogActivity.EXTRA_SESSION_ID, sid);
                context.startActivity(intent);
                launched = true;
            } catch (Throwable ignored) {
            }
        }

        if (!launched) {
            session.markClosed();
            return session;
        }

        // Wait briefly for Activity onCreate to attach; prevents indefinite deadlock if launch was blocked.
        if (!session.awaitReady(5000)) {
            session.close();
        }
        return session;
    }

    public static DialogSession get(String sessionId) {
        return sessionId == null ? null : SESSIONS.get(sessionId);
    }

    public static void unregister(String sessionId) {
        if (sessionId != null) SESSIONS.remove(sessionId);
    }

    public static void registerActivity(OverlayDialogActivity act) {
        synchronized (ACTIVE_ACTIVITIES) {
            pruneActivitiesLocked();
            ACTIVE_ACTIVITIES.addLast(new WeakReference<>(act));
        }
    }

    public static void unregisterActivity(OverlayDialogActivity act) {
        synchronized (ACTIVE_ACTIVITIES) {
            Iterator<WeakReference<OverlayDialogActivity>> it = ACTIVE_ACTIVITIES.iterator();
            while (it.hasNext()) {
                OverlayDialogActivity cur = it.next().get();
                if (cur == null || cur == act) it.remove();
            }
        }
    }

    private static OverlayDialogActivity peekTopActivity() {
        synchronized (ACTIVE_ACTIVITIES) {
            pruneActivitiesLocked();
            WeakReference<OverlayDialogActivity> last = ACTIVE_ACTIVITIES.peekLast();
            return last == null ? null : last.get();
        }
    }

    private static void pruneActivitiesLocked() {
        Iterator<WeakReference<OverlayDialogActivity>> it = ACTIVE_ACTIVITIES.iterator();
        while (it.hasNext()) {
            OverlayDialogActivity a = it.next().get();
            if (a == null || a.isFinishing() || a.isDestroyed()) {
                it.remove();
            }
        }
    }

    /** Closes every dialog opened during a specific script execution run. */
    public static void closeByRunToken(String runToken) {
        if (runToken == null || runToken.isEmpty()) return;
        List<DialogSession> toClose = new ArrayList<>();
        for (DialogSession s : SESSIONS.values()) {
            if (runToken.equals(s.runToken)) {
                toClose.add(s);
            }
        }
        for (DialogSession s : toClose) {
            s.close();
        }
    }

    /** Closes all currently active dialogs across the app. */
    public static void closeAll() {
        List<DialogSession> snapshot = new ArrayList<>(SESSIONS.values());
        for (DialogSession s : snapshot) {
            s.close();
        }
    }

    /**
     * Temporarily hides every active dialog marked {@code excludeFromScreenshot: true}
     * and waits until the transparent frame is committed to SurfaceFlinger before returning.
     * Always pair with {@link #restoreExcludedAfterScreenshot(List)} inside {@code finally}.
     */
    public static List<OverlayDialogActivity> hideExcludedForScreenshot() {
        SCREENSHOT_DEPTH.incrementAndGet();
        List<OverlayDialogActivity> targets = new ArrayList<>();
        synchronized (ACTIVE_ACTIVITIES) {
            pruneActivitiesLocked();
            for (WeakReference<OverlayDialogActivity> ref : ACTIVE_ACTIVITIES) {
                OverlayDialogActivity act = ref.get();
                if (act != null && !act.isFinishing() && !act.isDestroyed() && act.isExcludeFromScreenshot()) {
                    targets.add(act);
                }
            }
        }
        if (targets.isEmpty()) return targets;

        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(targets.size());
        MAIN.post(() -> {
            for (OverlayDialogActivity act : targets) {
                if (act.isFinishing() || act.isDestroyed()) {
                    latch.countDown();
                    continue;
                }
                act.setHiddenForScreenshot(true, latch::countDown);
            }
        });
        try {
            latch.await(320, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return targets;
    }

    /** Restores dialogs temporarily hidden by {@link #hideExcludedForScreenshot()}. */
    public static void restoreExcludedAfterScreenshot(List<OverlayDialogActivity> hidden) {
        int remaining = SCREENSHOT_DEPTH.decrementAndGet();
        if (remaining < 0) SCREENSHOT_DEPTH.set(0);
        if (remaining > 0) return;

        final List<OverlayDialogActivity> toRestore = new ArrayList<>();
        if (hidden != null) toRestore.addAll(hidden);
        synchronized (ACTIVE_ACTIVITIES) {
            pruneActivitiesLocked();
            for (WeakReference<OverlayDialogActivity> ref : ACTIVE_ACTIVITIES) {
                OverlayDialogActivity act = ref.get();
                if (act != null && !act.isFinishing() && !act.isDestroyed()
                        && act.isExcludeFromScreenshot() && !toRestore.contains(act)) {
                    toRestore.add(act);
                }
            }
        }
        if (toRestore.isEmpty()) return;
        MAIN.post(() -> {
            for (OverlayDialogActivity act : toRestore) {
                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                    act.setHiddenForScreenshot(false, null);
                }
            }
        });
    }
}
