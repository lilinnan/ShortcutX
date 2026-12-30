package com.lilinnan.shortcutx.dialog;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import com.lilinnan.shortcutx.OverlayDialogActivity;
import com.lilinnan.shortcutx.ScriptApi;
import com.lilinnan.shortcutx.core.RootShell;

import org.mozilla.javascript.Scriptable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-Host modal stack coordinator for {@link OverlayDialogActivity}.
 *
 * <p>Architecture:</p>
 * <ul>
 *   <li>Each script execution ({@code runToken}) owns at most ONE {@link HostSlot} backed by ONE
 *       {@link OverlayDialogActivity} instance.</li>
 *   <li>Opening a stacked dialog ({@code confirm} over {@code review}) or sequentially handing off
 *       ({@code loading.close()} followed immediately by {@code open(review)}) reuses the SAME host
 *       Activity with zero relaunch flicker, zero BAL shell overhead, and zero task-kill races.</li>
 *   <li>When all modal layers close, a brief {@value #EMPTY_HANDOFF_GRACE_MS}ms handoff window allows
 *       back-to-back dialogs to reuse the host seamlessly; if none arrives (or when the script stops),
 *       the host immediately calls {@code finishAndRemoveTask()} so Recent Tasks stays spotless.</li>
 * </ul>
 */
public final class DialogManager {

    private static final long EMPTY_HANDOFF_GRACE_MS = 140L;
    private static final long EXIT_ANIM_SAFETY_MS = 380L;
    private static final String DEFAULT_HOST_TOKEN = "__global__";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicLong SEQ = new AtomicLong(1);
    private static final AtomicInteger SCREENSHOT_DEPTH = new AtomicInteger(0);
    private static final Object LOCK = new Object();

    /** Active host slots keyed by normalized runToken (insertion-ordered so last = most recent). */
    private static final Map<String, HostSlot> SLOTS = new LinkedHashMap<>();
    private static final CopyOnWriteArrayList<Runnable> UI_STATE_LISTENERS = new CopyOnWriteArrayList<>();

    static final class HostSlot {
        final String runToken;
        final List<DialogSession> sessions = new ArrayList<>();
        OverlayDialogActivity host;
        boolean launching;
        Runnable pendingEmptyClose;

        HostSlot(String runToken) {
            this.runToken = runToken;
        }
    }

    private DialogManager() {
    }

    private static String normalizeToken(String runToken) {
        return (runToken == null || runToken.trim().isEmpty()) ? DEFAULT_HOST_TOKEN : runToken.trim();
    }

    public static void addUiStateListener(Runnable r) {
        if (r != null && !UI_STATE_LISTENERS.contains(r)) UI_STATE_LISTENERS.add(r);
    }

    public static void removeUiStateListener(Runnable r) {
        if (r != null) UI_STATE_LISTENERS.remove(r);
    }

    private static void notifyUiStateChanged() {
        for (Runnable r : UI_STATE_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean isScreenshotInFlight() {
        return SCREENSHOT_DEPTH.get() > 0;
    }

    // =========================================================================
    // Session Open / Query / Lifecycle
    // =========================================================================

    public static DialogSession open(
            Context context,
            ScriptApi api,
            String runToken,
            DialogSpec.WindowSpec spec,
            Scriptable scope
    ) {
        final String key = normalizeToken(runToken);
        final String sid = "dlg_" + System.currentTimeMillis() + "_" + SEQ.getAndIncrement();
        final DialogSession session = new DialogSession(sid, key, spec, scope);

        OverlayDialogActivity existingHost = null;
        boolean needLaunch = false;

        synchronized (LOCK) {
            HostSlot slot = SLOTS.get(key);
            if (slot == null) {
                slot = new HostSlot(key);
                SLOTS.put(key, slot);
            }
            // Cancel any pending empty-host teardown (e.g. loadDlg.close() -> open(review) handoff!)
            if (slot.pendingEmptyClose != null) {
                MAIN.removeCallbacks(slot.pendingEmptyClose);
                slot.pendingEmptyClose = null;
            }
            slot.sessions.add(session);

            if (slot.host != null && !slot.host.isHostClosing() && !slot.host.isFinishing() && !slot.host.isDestroyed()) {
                existingHost = slot.host;
            } else if (!slot.launching) {
                slot.host = null;
                slot.launching = true;
                needLaunch = true;
            }
        }

        if (existingHost != null) {
            // Instant 0ms in-window layer mount — zero Activity relaunch!
            existingHost.mountSession(session);
            session.awaitReady(2000);
            notifyUiStateChanged();
            return session;
        }

        if (needLaunch) {
            boolean launched = launchHostActivity(context, key, session);
            if (!launched) {
                synchronized (LOCK) {
                    HostSlot slot = SLOTS.get(key);
                    if (slot != null) {
                        slot.launching = false;
                        slot.sessions.remove(session);
                        if (slot.sessions.isEmpty() && slot.host == null) {
                            SLOTS.remove(key);
                        }
                    }
                }
                session.markClosed(DialogSession.CLOSE_REASON_HOST);
                notifyUiStateChanged();
                return session;
            }
        }

        if (!session.awaitReady(5000)) {
            session.close();
        }
        notifyUiStateChanged();
        return session;
    }

    /** Returns the topmost live {@link DialogSession} for {@code runToken}, or {@code null} if none. */
    public static DialogSession getActiveSession(String runToken) {
        String key = normalizeToken(runToken);
        synchronized (LOCK) {
            HostSlot slot = SLOTS.get(key);
            if (slot == null || slot.sessions.isEmpty()) return null;
            for (int i = slot.sessions.size() - 1; i >= 0; i--) {
                DialogSession s = slot.sessions.get(i);
                if (s.isOpen()) return s;
            }
            return null;
        }
    }

    /** Called by {@link OverlayDialogActivity#onCreate} to claim all queued sessions for {@code runToken}. */
    public static List<DialogSession> attachHost(String runToken, OverlayDialogActivity activity) {
        String key = normalizeToken(runToken);
        List<DialogSession> snapshot;
        synchronized (LOCK) {
            HostSlot slot = SLOTS.get(key);
            if (slot == null || slot.sessions.isEmpty()) {
                return Collections.emptyList();
            }
            if (slot.pendingEmptyClose != null) {
                MAIN.removeCallbacks(slot.pendingEmptyClose);
                slot.pendingEmptyClose = null;
            }
            slot.host = activity;
            slot.launching = false;
            snapshot = new ArrayList<>(slot.sessions);
        }
        notifyUiStateChanged();
        return snapshot;
    }

    /** Called by {@link DialogSession} when a modal layer closes. */
    static void onSessionClosed(DialogSession session, boolean immediate) {
        if (session == null) return;
        String key = normalizeToken(session.runToken);
        OverlayDialogActivity hostToCloseNow = null;

        synchronized (LOCK) {
            HostSlot slot = SLOTS.get(key);
            if (slot == null) return;
            slot.sessions.remove(session);
            if (slot.sessions.isEmpty()) {
                if (immediate) {
                    if (slot.pendingEmptyClose != null) {
                        MAIN.removeCallbacks(slot.pendingEmptyClose);
                        slot.pendingEmptyClose = null;
                    }
                    hostToCloseNow = slot.host;
                    slot.host = null;
                    SLOTS.remove(key);
                } else if (slot.host != null && slot.pendingEmptyClose == null) {
                    // Safety fallback only (in case host is paused or never fires onHostStackEmpty);
                    // normal exit finishes smoothly via onHostStackEmpty() after the 160ms fade-out.
                    scheduleEmptyCloseLocked(slot, EXIT_ANIM_SAFETY_MS);
                } else if (slot.host == null && !slot.launching) {
                    SLOTS.remove(key);
                }
            }
        }
        if (hostToCloseNow != null) {
            hostToCloseNow.finishHostNow();
        }
        notifyUiStateChanged();
    }

    /** Called by {@link OverlayDialogActivity} when its last layer finishes animating out. */
    public static void onHostStackEmpty(String runToken, OverlayDialogActivity activity) {
        String key = normalizeToken(runToken);
        synchronized (LOCK) {
            HostSlot slot = SLOTS.get(key);
            if (slot == null) {
                activity.finishHostNow();
                return;
            }
            if (slot.host != activity) return;
            if (!slot.sessions.isEmpty()) {
                // New session arrived while previous layer was animating out — mount it!
                for (DialogSession s : slot.sessions) {
                    activity.mountSession(s);
                }
                return;
            }
            if (slot.pendingEmptyClose != null) {
                MAIN.removeCallbacks(slot.pendingEmptyClose);
                slot.pendingEmptyClose = null;
            }
            scheduleEmptyCloseLocked(slot, EMPTY_HANDOFF_GRACE_MS);
        }
    }

    private static void scheduleEmptyCloseLocked(final HostSlot slot, long delayMs) {
        final OverlayDialogActivity expectedHost = slot.host;
        Runnable task = () -> {
            OverlayDialogActivity toFinish = null;
            synchronized (LOCK) {
                slot.pendingEmptyClose = null;
                if (slot.sessions.isEmpty() && slot.host == expectedHost) {
                    toFinish = slot.host;
                    slot.host = null;
                    SLOTS.remove(slot.runToken);
                }
            }
            if (toFinish != null) {
                toFinish.finishHostNow();
            }
            notifyUiStateChanged();
        };
        slot.pendingEmptyClose = task;
        MAIN.postDelayed(task, delayMs);
    }

    /** Called by {@link OverlayDialogActivity#onDestroy}. */
    public static void onHostDestroyed(String runToken, OverlayDialogActivity activity) {
        String key = normalizeToken(runToken);
        List<DialogSession> orphans = Collections.emptyList();
        synchronized (LOCK) {
            HostSlot slot = SLOTS.get(key);
            if (slot != null && slot.host == activity) {
                if (slot.pendingEmptyClose != null) {
                    MAIN.removeCallbacks(slot.pendingEmptyClose);
                    slot.pendingEmptyClose = null;
                }
                slot.host = null;
                slot.launching = false;
                if (!slot.sessions.isEmpty()) {
                    orphans = new ArrayList<>(slot.sessions);
                    slot.sessions.clear();
                }
                SLOTS.remove(key);
            }
        }
        for (DialogSession s : orphans) {
            s.markClosed(DialogSession.CLOSE_REASON_HOST);
        }
        notifyUiStateChanged();
    }

    // =========================================================================
    // Active UI Queries, Foreground Restore & Bulk Close
    // =========================================================================

    /** True when there is at least one live dialog host (optionally matching {@code runToken}). */
    public static boolean hasActiveDialog(String runToken) {
        return findLiveHost(runToken) != null;
    }

    /**
     * Builds the canonical document-scoped Intent for a specific script's {@link OverlayDialogActivity}.
     * Paired with {@code documentLaunchMode="intoExisting"}, each distinct {@code runToken} gets its
     * own independent Activity &amp; Recent Tasks card so multiple scripts can show/minimize/restore
     * dialogs concurrently without interfering with each other.
     */
    public static Intent createHostIntent(Context context, String runToken) {
        String key = normalizeToken(runToken);
        Intent intent = new Intent(context, OverlayDialogActivity.class);
        intent.setData(Uri.parse("shortcutx://dialog/" + Uri.encode(key)));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        intent.putExtra(OverlayDialogActivity.EXTRA_HOST_TOKEN, key);
        return intent;
    }

    /** Restores a backgrounded script dialog Activity back to the foreground. */
    public static boolean bringToFront(Context context, String runToken) {
        OverlayDialogActivity target = findLiveHost(runToken);
        if (target == null && runToken != null && !runToken.isEmpty()) {
            target = findLiveHost(null);
        }
        if (target == null || target.isHostClosing() || target.isFinishing() || target.isDestroyed()) {
            return false;
        }
        if (context != null) {
            try {
                Intent intent = createHostIntent(context, target.getRunToken());
                context.startActivity(intent, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle());
                return true;
            } catch (Throwable ignored) {
            }
        }
        int taskId = target.getTaskId();
        if (taskId >= 0) {
            RootShell.Result r = RootShell.exec("am task move-to-front " + taskId);
            return r.isOk();
        }
        return false;
    }

    /** Immediately closes every dialog opened during {@code runToken} and removes its Recents card. */
    public static void closeByRunToken(String runToken) {
        if (runToken == null || runToken.isEmpty()) return;
        String key = normalizeToken(runToken);
        List<DialogSession> toClose;
        OverlayDialogActivity host;
        synchronized (LOCK) {
            HostSlot slot = SLOTS.remove(key);
            if (slot == null) return;
            if (slot.pendingEmptyClose != null) {
                MAIN.removeCallbacks(slot.pendingEmptyClose);
                slot.pendingEmptyClose = null;
            }
            toClose = new ArrayList<>(slot.sessions);
            slot.sessions.clear();
            host = slot.host;
            slot.host = null;
        }
        for (DialogSession s : toClose) {
            s.forceCloseForStop();
        }
        if (host != null) {
            host.finishHostNow();
        }
        notifyUiStateChanged();
    }

    /** Immediately closes all active dialogs across all script runs. */
    public static void closeAll() {
        List<DialogSession> toClose = new ArrayList<>();
        List<OverlayDialogActivity> hosts = new ArrayList<>();
        synchronized (LOCK) {
            for (HostSlot slot : SLOTS.values()) {
                if (slot.pendingEmptyClose != null) {
                    MAIN.removeCallbacks(slot.pendingEmptyClose);
                    slot.pendingEmptyClose = null;
                }
                toClose.addAll(slot.sessions);
                slot.sessions.clear();
                if (slot.host != null) {
                    hosts.add(slot.host);
                    slot.host = null;
                }
            }
            SLOTS.clear();
        }
        for (DialogSession s : toClose) {
            s.forceCloseForStop();
        }
        for (OverlayDialogActivity h : hosts) {
            h.finishHostNow();
        }
        notifyUiStateChanged();
    }

    private static OverlayDialogActivity findLiveHost(String runToken) {
        synchronized (LOCK) {
            if (runToken != null && !runToken.isEmpty()) {
                HostSlot slot = SLOTS.get(normalizeToken(runToken));
                if (slot != null && isHostLive(slot.host) && !slot.sessions.isEmpty()) {
                    return slot.host;
                }
                return null;
            }
            OverlayDialogActivity last = null;
            for (HostSlot slot : SLOTS.values()) {
                if (isHostLive(slot.host) && !slot.sessions.isEmpty()) {
                    last = slot.host;
                }
            }
            return last;
        }
    }

    private static boolean isHostLive(OverlayDialogActivity h) {
        return h != null && !h.isHostClosing() && !h.isFinishing() && !h.isDestroyed();
    }

    // =========================================================================
    // Screenshot Exclusion Fallback Coordinator
    // =========================================================================

    public static List<OverlayDialogActivity> hideExcludedForScreenshot() {
        SCREENSHOT_DEPTH.incrementAndGet();
        List<OverlayDialogActivity> targets = new ArrayList<>();
        synchronized (LOCK) {
            for (HostSlot slot : SLOTS.values()) {
                OverlayDialogActivity h = slot.host;
                if (isHostLive(h) && h.wantsExcludeFromScreenshot() && !h.isNativeSkipScreenshotActive()) {
                    targets.add(h);
                }
            }
        }
        if (targets.isEmpty()) return targets;

        final CountDownLatch latch = new CountDownLatch(targets.size());
        MAIN.post(() -> {
            for (OverlayDialogActivity act : targets) {
                if (!isHostLive(act)) {
                    latch.countDown();
                    continue;
                }
                act.setHiddenForScreenshot(true, latch::countDown);
            }
        });
        try {
            latch.await(260, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return targets;
    }

    public static void restoreExcludedAfterScreenshot(List<OverlayDialogActivity> hidden) {
        int remaining = SCREENSHOT_DEPTH.decrementAndGet();
        if (remaining < 0) {
            SCREENSHOT_DEPTH.set(0);
            remaining = 0;
        }
        if (remaining > 0) return;

        final List<OverlayDialogActivity> toRestore = new ArrayList<>();
        if (hidden != null) toRestore.addAll(hidden);
        synchronized (LOCK) {
            for (HostSlot slot : SLOTS.values()) {
                OverlayDialogActivity h = slot.host;
                if (isHostLive(h) && h.wantsExcludeFromScreenshot()
                        && !h.isNativeSkipScreenshotActive() && !toRestore.contains(h)) {
                    toRestore.add(h);
                }
            }
        }
        if (toRestore.isEmpty()) return;
        MAIN.post(() -> {
            for (OverlayDialogActivity act : toRestore) {
                if (isHostLive(act)) {
                    act.setHiddenForScreenshot(false, null);
                }
            }
        });
    }

    // =========================================================================
    // Host Activity Launch Helper
    // =========================================================================

    private static boolean launchHostActivity(Context context, String hostToken, DialogSession firstSession) {
        if (canLaunchDirectly(context)) {
            try {
                Intent intent = createHostIntent(context, hostToken);
                context.startActivity(intent, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle());
                if (firstSession.awaitReady(350)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }

        // Background BAL bypass via Root (~110ms):
        // 0x10090000 = FLAG_ACTIVITY_NEW_TASK (0x10000000) | FLAG_ACTIVITY_NEW_DOCUMENT (0x00080000) | FLAG_ACTIVITY_NO_ANIMATION (0x00010000)
        String docUri = "shortcutx://dialog/" + Uri.encode(hostToken);
        String cmd = "am start -n com.lilinnan.shortcutx/.OverlayDialogActivity"
                + " -d " + RootShell.quote(docUri)
                + " -f 0x10090000 --es " + OverlayDialogActivity.EXTRA_HOST_TOKEN
                + " " + RootShell.quote(hostToken);
        RootShell.Result r = RootShell.exec(cmd);
        if (r.isOk() && !r.output.contains("Error")) {
            return true;
        }

        // Final fallback when Root is unavailable
        try {
            Intent intent = createHostIntent(context, hostToken);
            context.startActivity(intent, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean canLaunchDirectly(Context context) {
        if (context == null) return false;
        try {
            if (Settings.canDrawOverlays(context)) return true;
        } catch (Throwable ignored) {
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null) {
                    int myPid = android.os.Process.myPid();
                    for (ActivityManager.RunningAppProcessInfo p : procs) {
                        if (p.pid == myPid) {
                            return p.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // =========================================================================
    // Package-private Unit Test Seams
    // =========================================================================

    static void resetForTest() {
        synchronized (LOCK) {
            SLOTS.clear();
        }
    }

    static int activeSlotCountForTest() {
        synchronized (LOCK) {
            return SLOTS.size();
        }
    }
}
