package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.TriggerRuleStore;
import com.lilinnan.shortcutx.data.ShortcutTriggers;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Short-lived Foreground Service with a PARTIAL_WAKE_LOCK that executes shortcut scripts
 * without being frozen by HyperOS SmartPower / GreezeManager or Doze while waiting for
 * network responses (e.g. DeepSeek/OpenAI) or speaking TTS audio.
 *
 * Automatically stops itself as soon as all running scripts finish.
 */
public class ScriptRunnerService extends Service {

    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_REQUESTED_ID = "requested_id";
    public static final String EXTRA_SCREEN_LOCKED = "is_screen_locked";
    public static final String EXTRA_FG_APP = "foreground_app";
    public static final String EXTRA_SHARED_TEXT = "shared_text";
    public static final String EXTRA_SHARED_MIME = "shared_mime";
    public static final String EXTRA_SHARED_FILES = "shared_files";
    public static final String EXTRA_FRIDA_CALLBACK_TASK_ID = "frida_callback_task_id";

    private static final String CHANNEL_ID = "shortcutx_runner";
    private static final int NOTIF_ID = 9001;
    private static final long IDLE_STOP_GRACE_MS = 2500L;
    private static final Pattern PKG_PATTERN = Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/");

    /** Live instance used to reuse the running service instead of restarting FGS per callback. */
    private static volatile ScriptRunnerService sInstance;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = new ThreadPoolExecutor(
            2, 16, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-runner");
                t.setDaemon(true);
                return t;
            }
    );
    private final AtomicInteger mActiveTasks = new AtomicInteger(0);
    /** R2-4: serializes task reservation against the idle-stop decision (no TOCTOU). */
    private final Object mLifecycleLock = new Object();
    private PowerManager.WakeLock mWakeLock;
    private volatile int mLastStartId = -1;
    private volatile boolean mDestroyed = false;
    private volatile boolean mStopRequested = false;

    /**
     * Dispatches a Frida callback task onto the already-running service instance, if any.
     * Returns {@code false} when the caller must start the service via startForegroundService.
     */
    public static boolean tryDispatchFridaCallback(Context context, String taskId) {
        ScriptRunnerService svc = sInstance;
        if (svc == null) return false;
        return svc.trySubmitCallbackTask(taskId);
    }

    /**
     * Reserves a task slot under {@link #mLifecycleLock} so mStopRunnable can never observe
     * {@code mActiveTasks == 0} and stop/shutdown the executor after we already passed the
     * lifecycle checks. Also renews the WakeLock since reused services never call onStartCommand.
     */
    private boolean trySubmitCallbackTask(final String taskId) {
        synchronized (mLifecycleLock) {
            if (mDestroyed || mStopRequested || mExecutor.isShutdown()) return false;
            mMainHandler.removeCallbacks(mStopRunnable);
            mActiveTasks.incrementAndGet();
            acquireWakeLock();
        }
        try {
            mExecutor.execute(() -> {
                try {
                    FridaHub.executeCallbackTask(this, taskId);
                } finally {
                    if (mActiveTasks.decrementAndGet() <= 0) {
                        scheduleStopIfIdle();
                    }
                }
            });
        } catch (RejectedExecutionException ree) {
            mActiveTasks.decrementAndGet();
            try {
                FridaHub.failCallbackTask(this, taskId, "宿主任务队列已满，请稍后重试");
            } catch (Throwable ignored) {
            }
            scheduleStopIfIdle();
        }
        return true;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        synchronized (mLifecycleLock) {
            sInstance = this;
            mDestroyed = false;
        }
        promoteToForeground("正在执行快捷键脚本...");
        acquireWakeLock();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        mLastStartId = startId;
        synchronized (mLifecycleLock) {
            mStopRequested = false;
            mMainHandler.removeCallbacks(mStopRunnable);
        }
        promoteToForeground("正在执行快捷键脚本...");
        acquireWakeLock();

        if (intent == null) {
            scheduleStopIfIdle();
            return START_NOT_STICKY;
        }

        final String fridaCallbackTaskId = intent.getStringExtra(EXTRA_FRIDA_CALLBACK_TASK_ID);
        if (fridaCallbackTaskId != null && !fridaCallbackTaskId.isEmpty()) {
            submitTask(() -> FridaHub.executeCallbackTask(this, fridaCallbackTaskId),
                    () -> FridaHub.failCallbackTask(this, fridaCallbackTaskId, "宿主任务队列已满，请稍后重试"));
            return START_NOT_STICKY;
        }

        final String triggerAction = intent.getStringExtra(EXTRA_TRIGGER_ACTION);
        final String requestedId = intent.getStringExtra(EXTRA_REQUESTED_ID);
        final boolean isScreenLocked = intent.getBooleanExtra(EXTRA_SCREEN_LOCKED, false);
        final String passedFg = intent.getStringExtra(EXTRA_FG_APP);
        final String sharedText = intent.getStringExtra(EXTRA_SHARED_TEXT);
        final String sharedMime = intent.getStringExtra(EXTRA_SHARED_MIME);
        final ArrayList<String> sharedFilesList = intent.getStringArrayListExtra(EXTRA_SHARED_FILES);
        final String[] sharedFiles = sharedFilesList == null ? null
                : sharedFilesList.toArray(new String[0]);

        submitTask(() -> runDispatchTask(
                triggerAction == null ? "" : triggerAction,
                requestedId == null ? "" : requestedId,
                isScreenLocked,
                passedFg == null ? "" : passedFg,
                sharedText,
                sharedMime,
                sharedFiles
        ));

        return START_NOT_STICKY;
    }

    private void submitTask(final Runnable work) {
        submitTask(work, null);
    }

    private void submitTask(final Runnable work, final Runnable onRejected) {
        synchronized (mLifecycleLock) {
            mMainHandler.removeCallbacks(mStopRunnable);
            mActiveTasks.incrementAndGet();
        }
        try {
            mExecutor.execute(() -> {
                try {
                    work.run();
                } finally {
                    if (mActiveTasks.decrementAndGet() <= 0) {
                        scheduleStopIfIdle();
                    }
                }
            });
        } catch (RejectedExecutionException ree) {
            mActiveTasks.decrementAndGet();
            if (onRejected != null) {
                try {
                    onRejected.run();
                } catch (Throwable ignored) {
                }
            }
            scheduleStopIfIdle();
        }
    }

    /**
     * Defers {@code stopSelfResult(lastStartId)} to the main thread after a short grace period and
     * re-checks active task count, so a concurrent {@code onStartCommand} is never killed by a
     * racing parameterless {@code stopSelf()} from a worker thread.
     */
    private void scheduleStopIfIdle() {
        synchronized (mLifecycleLock) {
            if (mDestroyed || mActiveTasks.get() > 0) return;
            mMainHandler.removeCallbacks(mStopRunnable);
            mMainHandler.postDelayed(mStopRunnable, IDLE_STOP_GRACE_MS);
        }
    }

    private final Runnable mStopRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (mLifecycleLock) {
                if (mDestroyed || mActiveTasks.get() > 0) return;
                int startId = mLastStartId;
                if (startId >= 0) {
                    if (stopSelfResult(startId)) {
                        mStopRequested = true;
                        releaseWakeLock();
                        stopForeground(STOP_FOREGROUND_REMOVE);
                    }
                    // stopSelfResult == false: a newer onStartCommand arrived, keep running.
                } else {
                    mStopRequested = true;
                    releaseWakeLock();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            }
        }
    };

    private void runDispatchTask(String triggerAction, String requestedId, boolean isScreenLocked, String passedFg,
                                 String sharedText, String sharedMime, String[] sharedFiles) {
        TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, triggerAction);

        if (isScreenLocked && !rule.allowOnLockscreen) {
            String lsId = rule.lockscreenScriptId == null ? "" : rule.lockscreenScriptId.trim();
            if (TriggerRuleStore.isSystemDefault(lsId)) {
                ScriptStore.appendLog(this, "锁屏走系统默认: " + triggerAction);
                return;
            }
            if (TriggerRuleStore.isBlock(lsId)) {
                ScriptStore.appendLog(this, "锁屏已屏蔽触发: " + triggerAction);
                return;
            }
            if (!TriggerRuleStore.SPECIAL_MULTI_MENU.equals(lsId)) {
                ScriptStore.appendLog(this, "锁屏触发 [" + triggerAction + "] -> " + lsId);
                ScriptEngine.executeSync(this, triggerAction, lsId, true, passedFg,
                        sharedText, sharedFiles, sharedMime);
            }
            return;
        }

        ScriptApi api = new ScriptApi(this);
        boolean needFg = !rule.appOverrides.isEmpty();
        String fgApp = passedFg.isEmpty() && needFg ? api.app.foreground() : passedFg;

        String targetId = requestedId;
        if (!fgApp.isEmpty() && !rule.appOverrides.isEmpty()) {
            String fgPkg = extractPackage(fgApp);
            String matchedKey = null;
            String matchedAction = null;

            // 1. Exact pkg/Activity rules take highest priority
            for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
                String key = e.getKey().trim();
                if (key.contains("/") && ScriptDispatchProvider.matchesForeground(fgApp, key)) {
                    matchedKey = key;
                    matchedAction = e.getValue();
                    break;
                }
            }
            // 2. Exact package name match (avoids substring collision)
            if (matchedKey == null && !fgPkg.isEmpty()) {
                for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
                    String key = e.getKey().trim();
                    if (!key.isEmpty() && !key.contains("/") && fgPkg.equals(key)) {
                        matchedKey = key;
                        matchedAction = e.getValue();
                        break;
                    }
                }
            }
            if (matchedKey != null) {
                targetId = matchedAction;
                ScriptStore.appendLog(this, "前台命中规则 [" + matchedKey + "] -> " + targetId);
            }
        }

        if (TriggerRuleStore.isSystemDefault(targetId)
                || TriggerRuleStore.isBlock(targetId)
                || TriggerRuleStore.MARKER_RULES_ONLY.equals(targetId)) {
            return;
        }

        if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(targetId)) {
            List<String> ids = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (String id : rule.menuScriptIds) {
                ScriptItem item = ScriptStore.findById(this, id);
                if (item != null) {
                    ids.add(item.id);
                    names.add(item.name);
                }
            }
            if (ids.isEmpty()) {
                api.toast("快捷菜单未配置任何脚本");
                return;
            }
            int idx = api.ui.choose("快捷菜单", names.toArray(new String[0]));
            if (idx >= 0 && idx < ids.size()) {
                ScriptEngine.executeSync(this, triggerAction, ids.get(idx), isScreenLocked, fgApp,
                        sharedText, sharedFiles, sharedMime);
            }
            return;
        }

        ScriptEngine.executeSync(this, triggerAction, targetId, isScreenLocked, fgApp,
                sharedText, sharedFiles, sharedMime);
    }

    private static String extractPackage(String fgRaw) {
        if (fgRaw == null || fgRaw.isEmpty()) return "";
        Matcher m = PKG_PATTERN.matcher(fgRaw);
        if (m.find()) return m.group(1);
        String trimmed = fgRaw.trim();
        if (!trimmed.contains(" ") && !trimmed.contains("/")) return trimmed;
        return "";
    }

    private void promoteToForeground(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "ShortcutX 后台运行", NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("ShortcutX")
                    .setContentText(text)
                    .setOngoing(true);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, b.build());
            }
        } catch (Throwable ignored) {
        }
    }

    private void acquireWakeLock() {
        try {
            if (mWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShortcutX::ScriptRunner");
                    mWakeLock.setReferenceCounted(false);
                }
            }
            if (mWakeLock != null) {
                // Non-reference-counted WakeLock: acquiring again refreshes the 120s timeout in
                // place without a release gap (safe against concurrent reuse/onStartCommand).
                mWakeLock.acquire(120_000L);
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (mWakeLock != null && mWakeLock.isHeld()) {
                mWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        synchronized (mLifecycleLock) {
            mDestroyed = true;
            if (sInstance == this) sInstance = null;
            mMainHandler.removeCallbacks(mStopRunnable);
        }
        releaseWakeLock();
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
