package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.TriggerRuleStore;
import com.lilinnan.shortcutx.dialog.DialogManager;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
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
 * without being frozen by HyperOS SmartPower / GreezeManager or Doze.
 *
 * <p>Provides a live status notification featuring:</p>
 * <ul>
 *   <li>A <b>"停止"</b> action button that stops the active script and invokes its {@code onStop} cleanup hook</li>
 *   <li>Tap-to-restore: tapping the notification brings any backgrounded script UI ({@link OverlayDialogActivity})
 *       immediately back to the foreground</li>
 * </ul>
 */
public class ScriptRunnerService extends Service {

    public static final String ACTION_STOP_SCRIPT = "com.lilinnan.shortcutx.action.STOP_SCRIPT";
    public static final String ACTION_RESTORE_UI = "com.lilinnan.shortcutx.action.RESTORE_UI";

    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_REQUESTED_ID = "requested_id";
    public static final String EXTRA_SCREEN_LOCKED = "is_screen_locked";
    public static final String EXTRA_FG_APP = "foreground_app";
    public static final String EXTRA_SHARED_TEXT = "shared_text";
    public static final String EXTRA_SHARED_MIME = "shared_mime";
    public static final String EXTRA_SHARED_FILES = "shared_files";
    public static final String EXTRA_FRIDA_CALLBACK_TASK_ID = "frida_callback_task_id";
    public static final String EXTRA_STOP_TARGET = "stop_target";
    public static final String EXTRA_RUN_TOKEN = "run_token";

    private static final String CHANNEL_ID = "shortcutx_runner_v2";
    private static final int NOTIF_ID = 9001;
    private static final int NOTIF_CHILD_BASE = 9100;
    private static final int NOTIF_CHILD_MAX = 16;
    private static final Pattern PKG_PATTERN = Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/");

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
    private final Object mLifecycleLock = new Object();
    private PowerManager.WakeLock mWakeLock;
    private volatile int mLastStartId = -1;
    private volatile boolean mDestroyed = false;
    private volatile boolean mStopRequested = false;

    private final Runnable mNotificationRefresher = () -> mMainHandler.post(this::refreshNotificationIfAlive);

    /** Convenience helper so manual UI / MCP script starts also enjoy WakeLock + live Stop/Restore notification. */
    public static void startScript(Context context, String triggerAction, String scriptId) {
        if (context == null || scriptId == null || scriptId.isEmpty()) return;
        Intent svc = new Intent(context.getApplicationContext(), ScriptRunnerService.class);
        svc.putExtra(EXTRA_TRIGGER_ACTION, triggerAction == null ? "manual_test" : triggerAction);
        svc.putExtra(EXTRA_REQUESTED_ID, scriptId);
        svc.putExtra(EXTRA_SCREEN_LOCKED, false);
        svc.putExtra(EXTRA_FG_APP, "");
        try {
            context.getApplicationContext().startForegroundService(svc);
        } catch (Throwable t) {
            ScriptEngine.executeAsync(context, triggerAction, scriptId);
        }
    }

    /**
     * Dispatches a Frida callback task onto the already-running service instance, if any.
     * Returns {@code false} when the caller must start the service via startForegroundService.
     */
    public static boolean tryDispatchFridaCallback(Context context, String taskId) {
        ScriptRunnerService svc = sInstance;
        if (svc == null) return false;
        return svc.trySubmitCallbackTask(taskId);
    }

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
        ScriptEngine.addRunStateListener(mNotificationRefresher);
        DialogManager.addUiStateListener(mNotificationRefresher);
        promoteToForeground();
        acquireWakeLock();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        mLastStartId = startId;

        if (intent != null && ACTION_STOP_SCRIPT.equals(intent.getAction())) {
            String target = intent.getStringExtra(EXTRA_STOP_TARGET);
            if (target != null && !target.isEmpty()) {
                ScriptEngine.stopScript(target);
            } else {
                ScriptEngine.stopAllScripts();
            }
            if (!ScriptEngine.getActiveExecutions().isEmpty()) {
                promoteToForeground();
            } else {
                scheduleStopIfIdle();
            }
            return START_NOT_STICKY;
        }

        if (intent != null && ACTION_RESTORE_UI.equals(intent.getAction())) {
            String runToken = intent.getStringExtra(EXTRA_RUN_TOKEN);
            boolean restored = DialogManager.bringToFront(this, runToken);
            if (!restored) {
                try {
                    Intent main = new Intent(this, MainActivity.class);
                    main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(main);
                } catch (Throwable ignored) {
                }
            }
            if (!ScriptEngine.getActiveExecutions().isEmpty()) {
                promoteToForeground();
            } else {
                scheduleStopIfIdle();
            }
            return START_NOT_STICKY;
        }

        synchronized (mLifecycleLock) {
            mStopRequested = false;
            mMainHandler.removeCallbacks(mStopRunnable);
        }
        promoteToForeground();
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

    private void scheduleStopIfIdle() {
        synchronized (mLifecycleLock) {
            if (mDestroyed || mActiveTasks.get() > 0 || !ScriptEngine.getActiveExecutions().isEmpty()) return;
            mMainHandler.removeCallbacks(mStopRunnable);
            mMainHandler.post(mStopRunnable);
        }
    }

    private final Runnable mStopRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (mLifecycleLock) {
                if (mDestroyed || mActiveTasks.get() > 0 || !ScriptEngine.getActiveExecutions().isEmpty()) return;
                mStopRequested = true;
                releaseWakeLock();
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } catch (Throwable ignored) {
                }
                cancelRunnerNotification();
                int startId = mLastStartId;
                if (startId >= 0) {
                    if (!stopSelfResult(startId)) {
                        // A newer startId arrived concurrently — reset flag so the new task runs cleanly
                        mStopRequested = false;
                    }
                } else {
                    stopSelf();
                }
            }
        }
    };

    private void cancelRunnerNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIF_ID);
                for (int i = 0; i < NOTIF_CHILD_MAX; i++) {
                    nm.cancel(NOTIF_CHILD_BASE + i);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void runDispatchTask(String triggerAction, String requestedId, boolean isScreenLocked, String passedFg,
                                 String sharedText, String sharedMime, String[] sharedFiles) {
        String targetId = requestedId == null ? "" : requestedId.trim();
        String fgApp = passedFg == null ? "" : passedFg;

        // Direct execution path: MainHook, ShareTargetActivity, or manual UI already resolved the script ID.
        if (!targetId.isEmpty()
                && !TriggerRuleStore.SPECIAL_MULTI_MENU.equals(targetId)
                && !TriggerRuleStore.isSystemDefault(targetId)
                && !TriggerRuleStore.isBlock(targetId)
                && !TriggerRuleStore.MARKER_RULES_ONLY.equals(targetId)) {
            ScriptEngine.executeSync(this, triggerAction, targetId, isScreenLocked, fgApp,
                    sharedText, sharedFiles, sharedMime);
            return;
        }

        // Rule-based path (e.g. multi_menu or unresolved trigger action)
        TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, triggerAction);
        if (targetId.isEmpty()) {
            if (isScreenLocked && !rule.allowOnLockscreen) {
                targetId = rule.lockscreenScriptId == null ? "" : rule.lockscreenScriptId.trim();
            } else {
                if (fgApp.isEmpty() && !rule.appOverrides.isEmpty()) {
                    fgApp = new ScriptApi(this).app.foreground();
                }
                targetId = matchRuleTarget(rule, fgApp);
            }
        }

        if (targetId.isEmpty()
                || TriggerRuleStore.isSystemDefault(targetId)
                || TriggerRuleStore.isBlock(targetId)
                || TriggerRuleStore.MARKER_RULES_ONLY.equals(targetId)) {
            return;
        }

        if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(targetId)) {
            List<String> ids = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (String id : rule.menuScriptIds) {
                ScriptItem item = ScriptStore.findById(this, id);
                if (item != null && !item.isModule) {
                    ids.add(item.id);
                    names.add(item.name);
                }
            }
            if (ids.isEmpty()) {
                ScriptApi.showToast(this, "快捷菜单未配置任何脚本");
                return;
            }
            int idx = new ScriptApi(this).ui.choose("快捷菜单", names.toArray(new String[0]));
            if (idx >= 0 && idx < ids.size()) {
                ScriptEngine.executeSync(this, triggerAction, ids.get(idx), isScreenLocked, fgApp,
                        sharedText, sharedFiles, sharedMime);
            }
            return;
        }

        ScriptEngine.executeSync(this, triggerAction, targetId, isScreenLocked, fgApp,
                sharedText, sharedFiles, sharedMime);
    }

    private static String matchRuleTarget(TriggerRuleStore.Rule rule, String fgApp) {
        if (!fgApp.isEmpty() && !rule.appOverrides.isEmpty()) {
            String fgPkg = extractPackage(fgApp);
            for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
                String key = e.getKey().trim();
                if (key.contains("/") && ScriptDispatchProvider.matchesForeground(fgApp, key)) {
                    return e.getValue();
                }
            }
            if (!fgPkg.isEmpty()) {
                for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
                    String key = e.getKey().trim();
                    if (!key.isEmpty() && !key.contains("/") && fgPkg.equals(key)) {
                        return e.getValue();
                    }
                }
            }
        }
        return rule.defaultScriptId == null ? "" : rule.defaultScriptId.trim();
    }

    private static String extractPackage(String fgRaw) {
        if (fgRaw == null || fgRaw.isEmpty()) return "";
        Matcher m = PKG_PATTERN.matcher(fgRaw);
        if (m.find()) return m.group(1);
        String trimmed = fgRaw.trim();
        if (!trimmed.contains(" ") && !trimmed.contains("/")) return trimmed;
        return "";
    }

    private void refreshNotificationIfAlive() {
        synchronized (mLifecycleLock) {
            if (mDestroyed || mStopRequested) return;
        }
        if (ScriptEngine.getActiveExecutions().isEmpty()) {
            // Never flash a stale "正在准备执行脚本..." notification after a script finishes
            scheduleStopIfIdle();
            return;
        }
        promoteToForeground();
    }

    private void promoteToForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "ShortcutX 脚本运行", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }

            List<ScriptExecution> active = ScriptEngine.getActiveExecutions();
            String title;
            String content = "";
            String stopTarget = "";
            String restoreToken = "";
            boolean hasActiveUi = false;

            if (active.size() == 1) {
                ScriptExecution ex = active.get(0);
                stopTarget = ex.runToken;
                restoreToken = ex.runToken;
                hasActiveUi = DialogManager.hasActiveDialog(ex.runToken);
                title = "正在执行 " + ex.scriptName;
            } else if (active.size() > 1) {
                hasActiveUi = false;
                title = "正在执行 " + active.size() + " 个脚本";
            } else {
                title = "ShortcutX";
                content = "正在准备执行...";
            }

            // Use direct PendingIntent.getActivity() with document-scoped URI per runToken so
            // multiple concurrent scripts can be restored independently on Android 15+.
            Intent contentIntent;
            if (hasActiveUi && !restoreToken.isEmpty()) {
                contentIntent = DialogManager.createHostIntent(this, restoreToken);
            } else {
                contentIntent = new Intent(this, MainActivity.class);
                contentIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            }
            PendingIntent contentPi = PendingIntent.getActivity(
                    this, 101, contentIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent stopIntent = new Intent(this, ScriptRunnerService.class);
            stopIntent.setAction(ACTION_STOP_SCRIPT);
            if (!stopTarget.isEmpty()) stopIntent.putExtra(EXTRA_STOP_TARGET, stopTarget);
            PendingIntent stopPi = PendingIntent.getService(
                    this, 102, stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Action stopAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    active.size() > 1 ? "全部停止" : "停止",
                    stopPi
            ).build();

            Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle(title)
                    .setContentIntent(contentPi)
                    .addAction(stopAction)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true);
            if (!content.isEmpty()) {
                b.setContentText(content);
            }

            startForeground(NOTIF_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);

            // When 2+ scripts run concurrently, post an individual clean notification per script
            // so each script's UI can be restored or stopped independently from the status bar.
            if (nm != null) {
                int posted = 0;
                if (active.size() > 1) {
                    for (int i = 0; i < active.size() && i < NOTIF_CHILD_MAX; i++) {
                        ScriptExecution ex = active.get(i);
                        boolean exUi = DialogManager.hasActiveDialog(ex.runToken);
                        Intent exContent = exUi
                                ? DialogManager.createHostIntent(this, ex.runToken)
                                : new Intent(this, MainActivity.class)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        PendingIntent exContentPi = PendingIntent.getActivity(
                                this, 200 + i, exContent,
                                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

                        Intent exStop = new Intent(this, ScriptRunnerService.class);
                        exStop.setAction(ACTION_STOP_SCRIPT);
                        exStop.putExtra(EXTRA_STOP_TARGET, ex.runToken);
                        PendingIntent exStopPi = PendingIntent.getService(
                                this, 300 + i, exStop,
                                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

                        Notification.Action exStopAction = new Notification.Action.Builder(
                                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                                "停止",
                                exStopPi
                        ).build();

                        Notification child = new Notification.Builder(this, CHANNEL_ID)
                                .setSmallIcon(android.R.drawable.ic_media_play)
                                .setContentTitle("正在执行 " + ex.scriptName)
                                .setContentIntent(exContentPi)
                                .addAction(exStopAction)
                                .setOngoing(true)
                                .setOnlyAlertOnce(true)
                                .build();
                        nm.notify(NOTIF_CHILD_BASE + i, child);
                        posted++;
                    }
                }
                for (int j = posted; j < NOTIF_CHILD_MAX; j++) {
                    nm.cancel(NOTIF_CHILD_BASE + j);
                }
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
        ScriptEngine.removeRunStateListener(mNotificationRefresher);
        DialogManager.removeUiStateListener(mNotificationRefresher);
        synchronized (mLifecycleLock) {
            mDestroyed = true;
            if (sInstance == this) sInstance = null;
            mMainHandler.removeCallbacks(mStopRunnable);
        }
        releaseWakeLock();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        cancelRunnerNotification();
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
