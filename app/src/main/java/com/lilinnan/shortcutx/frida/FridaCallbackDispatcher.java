package com.lilinnan.shortcutx.frida;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.lilinnan.shortcutx.ScriptEngine;
import com.lilinnan.shortcutx.ScriptRunnerService;
import com.lilinnan.shortcutx.data.ScriptStore;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reverse callback &amp; lifecycle event dispatcher (Target App &rarr; ShortcutX).
 *
 * <ul>
 *   <li>Uses separate pools for lightweight intake/event processing ({@code INTAKE_EXECUTOR})
 *       and fallback inline execution ({@code EXEC_FALLBACK_EXECUTOR}) — completely isolated from
 *       {@link FridaRpcClient}'s {@code REPLY_IO_EXECUTOR} to eliminate thread-pool deadlocks.</li>
 *   <li>Offloads {@code FRIDA_EVENT} logging and SharedPreferences writes off the main thread.</li>
 *   <li>Tracks active {@code sx.callSync} invocations per {@code (pkg, processName)} endpoint
 *       globally (not only via {@code ThreadLocal}) to catch both same-thread and cross-thread
 *       AB-BA re-entry deadlocks.</li>
 * </ul>
 */
public final class FridaCallbackDispatcher {

    private static final String TAG = "ShortcutX-FridaCb";
    private static final int MAX_CONCURRENT_CALLBACKS_PER_OWNER = 8;
    private static final SecureRandom RNG = new SecureRandom();

    private static final class CallbackRequest {
        final String ownerScriptId;
        final String pkg;
        final String processName;
        final String bridgeToken;
        final String action;
        final String mode; // "call" or "emit"
        final boolean sync;
        final int syncTimeoutMs;
        final String callId;
        final String argsJson;
        final boolean consumedByWaiter;

        CallbackRequest(String ownerScriptId, String pkg, String processName, String bridgeToken,
                        String action, String mode, boolean sync, int syncTimeoutMs, String callId,
                        String argsJson, boolean consumedByWaiter) {
            this.ownerScriptId = ownerScriptId;
            this.pkg = pkg;
            this.processName = processName;
            this.bridgeToken = bridgeToken;
            this.action = action;
            this.mode = mode;
            this.sync = sync;
            this.syncTimeoutMs = syncTimeoutMs;
            this.callId = callId;
            this.argsJson = argsJson;
            this.consumedByWaiter = consumedByWaiter;
        }
    }

    public static final String EXTRA_FRIDA_CALLBACK_TASK_ID = "frida_callback_task_id";

    /** A-1: waiting Binder thread for synchronous {@code sx.callSync} over the host IBinder. */
    private static final class SyncWaiter {
        final java.util.concurrent.CompletableFuture<String> future =
                new java.util.concurrent.CompletableFuture<>();
        final long createdAt = System.currentTimeMillis();
    }

    private static final Map<String, CallbackRequest> PENDING_CALLBACKS = new ConcurrentHashMap<>();
    private static final Map<String, SyncWaiter> PENDING_SYNC_REPLIES = new ConcurrentHashMap<>();
    private static final Map<String, Semaphore> OWNER_SEMAPHORES = new ConcurrentHashMap<>();
    /**
     * Global per-endpoint active sync-callback deadlines (epoch ms). A target-side {@code sx.callSync}
     * that already timed out no longer blocks new forward calls even if the host callback is still running.
     */
    private static final Map<String, java.util.List<Long>> ACTIVE_SYNC_DEADLINES = new ConcurrentHashMap<>();
    private static final ThreadLocal<String> ACTIVE_SYNC_ENDPOINT_TL = new ThreadLocal<>();

    /** Fast intake for BroadcastReceiver events and callback parsing. */
    private static final ExecutorService INTAKE_EXECUTOR = new ThreadPoolExecutor(
            2, 6, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-intake");
                t.setDaemon(true);
                return t;
            }
    );

    /** Fallback callback execution pool when FGS start is restricted by Android 12+. */
    private static final ExecutorService EXEC_FALLBACK_EXECUTOR = new ThreadPoolExecutor(
            2, 8, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-cb-exec");
                t.setDaemon(true);
                return t;
            }
    );

    private FridaCallbackDispatcher() {
    }

    public static boolean isEndpointBlockedInSyncCallback(String pkg, String processName) {
        String key = FridaProtocol.endpointKey(pkg, processName);
        if (key.equals(ACTIVE_SYNC_ENDPOINT_TL.get())) return true;
        java.util.List<Long> deadlines = ACTIVE_SYNC_DEADLINES.get(key);
        if (deadlines == null) return false;
        long now = System.currentTimeMillis();
        boolean active = false;
        synchronized (deadlines) {
            java.util.Iterator<Long> it = deadlines.iterator();
            while (it.hasNext()) {
                if (it.next() <= now) {
                    it.remove();
                } else {
                    active = true;
                }
            }
            if (deadlines.isEmpty()) ACTIVE_SYNC_DEADLINES.remove(key, deadlines);
        }
        return active;
    }

    private static void registerSyncDeadline(String key, long deadlineMs) {
        java.util.List<Long> list = ACTIVE_SYNC_DEADLINES.computeIfAbsent(
                key, k -> new java.util.ArrayList<>());
        synchronized (list) {
            list.add(deadlineMs);
        }
    }

    private static void unregisterSyncDeadline(String key, long deadlineMs) {
        java.util.List<Long> list = ACTIVE_SYNC_DEADLINES.get(key);
        if (list == null) return;
        synchronized (list) {
            list.remove(Long.valueOf(deadlineMs));
            if (list.isEmpty()) ACTIVE_SYNC_DEADLINES.remove(key, list);
        }
    }

    /** Handles {@code FRIDA_EVENT} off the main thread so SharedPreferences logging never stalls UI. */
    public static void handleEventIntent(final Context app, final Intent intent,
                                         final BroadcastReceiver.PendingResult pendingResult) {
        Runnable task = () -> {
            try {
                if (intent == null || !FridaProtocol.ACTION_EVENT.equals(intent.getAction())) return;
                String pkg = FridaProtocol.safeTrim(intent.getStringExtra("pkg"));
                String token = intent.getStringExtra("token");
                if (pkg.isEmpty() || !FridaStore.verifyBridgeToken(app, pkg, token)) {
                    Log.w(TAG, "Ignored event broadcast with invalid token from " + pkg);
                    return;
                }
                String processName = FridaProtocol.normalizeProcessName(pkg, intent.getStringExtra("process"));
                int userId = intent.getIntExtra("userId", -1);
                String type = intent.getStringExtra("type");
                String data = intent.getStringExtra("data");

                if ("hello".equals(type)) {
                    int pid = 0;
                    String dir = "";
                    String tablesStr = null;
                    try {
                        JSONObject obj = new JSONObject(data == null ? "{}" : data);
                        JSONObject tables = obj.optJSONObject("tables");
                        if (tables != null) tablesStr = tables.toString();
                        pid = obj.optInt("pid", 0);
                        dir = obj.optString("dir", "");
                        String procInPayload = obj.optString("process", "");
                        if (!procInPayload.isEmpty()) {
                            processName = FridaProtocol.normalizeProcessName(pkg, procInPayload);
                        }
                    } catch (Throwable ignored) {
                    }
                    boolean notifyReady = FridaEndpointRegistry.recordHello(
                            app, pkg, processName, pid, dir, tablesStr, userId);
                    if (notifyReady) {
                        String label = pkg.equals(processName) ? pkg : processName;
                        ScriptStore.appendLog(app, "Frida 注入脚本已就绪 [" + label + "]");
                    }
                } else {
                    FridaEndpointRegistry.touchSeen(pkg, processName, userId);
                    if ("notify".equals(type)) {
                        final String text = data == null ? "" : data;
                        ScriptStore.appendLog(app, "Frida 通知 [" + processName + "]: " + text);
                        new Handler(Looper.getMainLooper()).post(() -> {
                            try {
                                Toast.makeText(app, "Frida[" + pkg + "]: " + text, Toast.LENGTH_SHORT).show();
                            } catch (Throwable ignored) {
                            }
                        });
                    } else if ("log".equals(type)) {
                        ScriptStore.appendLog(app, "Frida [" + processName + "]: " + (data == null ? "" : data));
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "handleEventIntent error", t);
            } finally {
                finishPending(pendingResult);
            }
        };
        try {
            INTAKE_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "INTAKE_EXECUTOR saturated, dropping event");
            finishPending(pendingResult);
        }
    }

    public static void handleCallbackIntent(
            final Context app,
            final Intent intent,
            final BroadcastReceiver.PendingResult pendingResult
    ) {
        final boolean syncEarly = intent != null && intent.getBooleanExtra("sync", false);
        final String callIdEarly = intent == null ? null
                : FridaProtocol.sanitizeId(intent.getStringExtra("callId"));
        Runnable task = () -> {
            try {
                if (intent == null) return;
                final String pkg = FridaProtocol.safeTrim(intent.getStringExtra("pkg"));
                final String processName = FridaProtocol.normalizeProcessName(pkg, intent.getStringExtra("process"));
                final String bridgeToken = intent.getStringExtra("token");
                final String owner = FridaProtocol.safeTrim(intent.getStringExtra("owner"));
                final String ownerToken = intent.getStringExtra("ownerToken");
                final String mode = "call".equals(intent.getStringExtra("mode")) ? "call" : "emit";
                final boolean sync = intent.getBooleanExtra("sync", false);
                final int syncTimeoutMs = intent.getIntExtra("timeoutMs", 0);
                final int userId = intent.getIntExtra("userId", -1);
                final String action = FridaProtocol.safeTrim(intent.getStringExtra("action"));
                final String callId = FridaProtocol.sanitizeId(intent.getStringExtra("callId"));
                final String payloadFile = FridaProtocol.safeTrim(intent.getStringExtra("payloadFile"));
                String argsJson = intent.getStringExtra("args");

                if (pkg.isEmpty() || action.isEmpty()) {
                    if (sync && callId != null) {
                        completeSyncWaiter(callId, callbackErrorJson(callId, "回调参数无效（缺少 pkg 或 action）"));
                    }
                    return;
                }
                if (!FridaStore.verifyBridgeToken(app, pkg, bridgeToken)) {
                    Log.w(TAG, "Rejected callback with invalid bridgeToken from " + pkg);
                    if (sync && callId != null) {
                        completeSyncWaiter(callId, callbackErrorJson(callId, "反向回调鉴权失败：bridgeToken 无效"));
                    }
                    return;
                }
                if (owner.isEmpty() || !FridaStore.verifyOwnerToken(app, owner, pkg, ownerToken)) {
                    Log.w(TAG, "Rejected callback with invalid ownerToken from " + pkg + " owner=" + owner);
                    if ("call".equals(mode) && callId != null) {
                        sendCallbackReply(app, pkg, processName, bridgeToken, callId, sync,
                                callbackErrorJson(callId, "反向回调鉴权失败：脚本未绑定该应用或令牌失效"));
                    }
                    return;
                }

                FridaEndpointRegistry.touchSeen(pkg, processName, userId);

                if (!payloadFile.isEmpty()) {
                    if (!FridaProtocol.isSafeCallbackFile(payloadFile)) {
                        Log.w(TAG, "Rejected unsafe callback payloadFile: " + payloadFile);
                        if ("call".equals(mode) && callId != null) {
                            sendCallbackReply(app, pkg, processName, bridgeToken, callId, sync,
                                    callbackErrorJson(callId, "非法的回调负载文件名"));
                        }
                        return;
                    }
                    String filePath = FridaEndpointRegistry.outboxDir(app, pkg, processName) + "/" + payloadFile;
                    String loaded = FridaRootShell.readAndDeleteFile(filePath);
                    argsJson = loaded == null ? "[]" : loaded.trim();
                }
                if (argsJson == null || argsJson.trim().isEmpty()) {
                    argsJson = "[]";
                }

                int delivery = "emit".equals(mode)
                        ? FridaEventBroker.deliverWithMode(owner, pkg, processName, action, argsJson)
                        : FridaEventBroker.DELIVERY_NONE;
                boolean consumedByWaiter = (delivery & FridaEventBroker.DELIVERY_CONSUMED) != 0;
                boolean exclusiveConsumed = (delivery & FridaEventBroker.DELIVERY_EXCLUSIVE) != 0;

                // Skip starting ScriptRunnerService + Rhino when the event is exclusively owned by a
                // subscriber, or no handler (exact / wildcard / onFrida) is declared for this action.
                if ("emit".equals(mode)) {
                    if (exclusiveConsumed) return;
                    if (!ScriptEngine.acceptsFridaCallback(app, owner, action)) {
                        return;
                    }
                }

                String taskId = newId();
                int effectiveSyncTimeout = syncTimeoutMs > 0 ? syncTimeoutMs : 8000;
                CallbackRequest req = new CallbackRequest(
                        owner, pkg, processName, bridgeToken, action, mode, sync, effectiveSyncTimeout,
                        callId == null ? "" : callId, argsJson, consumedByWaiter
                );
                PENDING_CALLBACKS.put(taskId, req);

                // Reuse the already-running service instance instead of repeatedly calling
                // startForegroundService (avoids notification flicker and Android 12+ FGS limits).
                if (ScriptRunnerService.tryDispatchFridaCallback(app, taskId)) {
                    return;
                }
                Intent svc = new Intent(app, ScriptRunnerService.class);
                svc.putExtra(ScriptRunnerService.EXTRA_FRIDA_CALLBACK_TASK_ID, taskId);
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        app.startForegroundService(svc);
                    } else {
                        app.startService(svc);
                    }
                } catch (Throwable fgsErr) {
                    Log.w(TAG, "startForegroundService blocked for Frida callback, dispatching to fallback pool: "
                            + fgsErr.getMessage());
                    try {
                        EXEC_FALLBACK_EXECUTOR.execute(() -> executeCallbackTask(app, taskId));
                    } catch (RejectedExecutionException ree) {
                        failCallbackTask(app, taskId, "宿主回调线程池已满，请稍后重试");
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "handleCallbackIntent error", t);
                if (syncEarly && callIdEarly != null) {
                    completeSyncWaiter(callIdEarly,
                            callbackErrorJson(callIdEarly, "宿主回调处理异常: " + t.getMessage()));
                }
            } finally {
                finishPending(pendingResult);
            }
        };

        try {
            INTAKE_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "Frida intake queue saturated, dropping callback");
            if (syncEarly && callIdEarly != null) {
                completeSyncWaiter(callIdEarly, callbackErrorJson(callIdEarly, "宿主回调队列已满，请稍后重试"));
            }
            finishPending(pendingResult);
        }
    }

    /** Completes a waiting Binder-thread sync callback (no-op for legacy broadcast requests). */
    private static boolean completeSyncWaiter(String callId, String respJson) {
        if (callId == null) return false;
        SyncWaiter waiter = PENDING_SYNC_REPLIES.remove(callId);
        if (waiter == null) return false;
        waiter.future.complete(respJson);
        return true;
    }

    /**
     * Cleans up and fails a queued callback task that could not be scheduled (e.g. executor
     * rejection), preventing {@link #PENDING_CALLBACKS} leaks and target-side timeouts.
     */
    /**
     * A-1 synchronous reverse callback entry (called from {@link FridaBinderChannel}'s HostBinder
     * on a Binder thread). Executes the callback through the normal dispatcher pipeline and blocks
     * only this Binder thread until the result is ready or {@code timeoutMs} elapses.
     */
    public static String awaitSyncCallbackReply(
            Context app, String pkg, String processName, int userId, String bridgeToken,
            String owner, String ownerToken, String action, String callId,
            int timeoutMs, String argsJson) {
        String safeCallId = FridaProtocol.sanitizeId(callId);
        if (safeCallId == null || !safeCallId.equals(callId)) {
            return callbackErrorJson(callId, "同步回调 callId 无效");
        }
        sweepSyncWaiters();
        SyncWaiter waiter = new SyncWaiter();
        SyncWaiter prev = PENDING_SYNC_REPLIES.put(callId, waiter);
        if (prev != null) {
            prev.future.complete(callbackErrorJson(callId, "重复的同步回调 callId"));
        }
        int timeout = timeoutMs <= 0 ? 8000 : Math.max(200, Math.min(60000, timeoutMs));
        Intent intent = new Intent(FridaProtocol.ACTION_CALLBACK);
        intent.putExtra("pkg", pkg == null ? "" : pkg);
        intent.putExtra("process", processName == null ? "" : processName);
        intent.putExtra("token", bridgeToken == null ? "" : bridgeToken);
        intent.putExtra("userId", userId);
        intent.putExtra("owner", owner == null ? "" : owner);
        intent.putExtra("ownerToken", ownerToken == null ? "" : ownerToken);
        intent.putExtra("mode", "call");
        intent.putExtra("sync", true);
        intent.putExtra("action", action == null ? "" : action);
        intent.putExtra("callId", callId);
        intent.putExtra("timeoutMs", timeout);
        intent.putExtra("args", argsJson == null || argsJson.isEmpty() ? "[]" : argsJson);
        try {
            handleCallbackIntent(app, intent, null);
            try {
                return waiter.future.get(timeout, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                String err = callbackErrorJson(callId, "等待 ShortcutX 同步回调超时 (" + timeout + "ms)");
                // Keep the map entry briefly so a late completion is swallowed by sendCallbackReply.
                waiter.future.complete(err);
                return err;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                PENDING_SYNC_REPLIES.remove(callId, waiter);
                return callbackErrorJson(callId, "同步回调被中断");
            }
        } catch (Throwable t) {
            // Keep the entry (future completed with error) so a late completion is swallowed.
            String err = callbackErrorJson(callId, String.valueOf(t.getMessage()));
            waiter.future.complete(err);
            return err;
        }
    }

    private static void sweepSyncWaiters() {
        long now = System.currentTimeMillis();
        java.util.List<String> stale = new java.util.ArrayList<>();
        for (Map.Entry<String, SyncWaiter> e : PENDING_SYNC_REPLIES.entrySet()) {
            if ((now - e.getValue().createdAt) > 300_000L) stale.add(e.getKey());
        }
        for (String k : stale) PENDING_SYNC_REPLIES.remove(k);
    }

    public static void failCallbackTask(Context context, String taskId, String reason) {
        if (taskId == null || taskId.isEmpty()) return;
        CallbackRequest req = PENDING_CALLBACKS.remove(taskId);
        if (req == null) return;
        Context app = context.getApplicationContext();
        String msg = reason == null || reason.isEmpty() ? "宿主回调任务被拒绝" : reason;
        ScriptStore.appendLog(app, "Frida 回调未执行: " + msg);
        if ("call".equals(req.mode) && !req.callId.isEmpty()) {
            sendCallbackReply(app, req.pkg, req.processName, req.bridgeToken,
                    req.callId, req.sync, callbackErrorJson(req.callId, msg));
        }
    }

    public static void executeCallbackTask(Context context, String taskId) {
        if (taskId == null || taskId.isEmpty()) return;
        CallbackRequest req = PENDING_CALLBACKS.remove(taskId);
        if (req == null) return;
        Context app = context.getApplicationContext();

        Semaphore sem = OWNER_SEMAPHORES.computeIfAbsent(
                req.ownerScriptId, k -> new Semaphore(MAX_CONCURRENT_CALLBACKS_PER_OWNER));
        boolean acquired = false;
        String endpointKey = FridaProtocol.endpointKey(req.pkg, req.processName);
        String prevSyncEndpoint = ACTIVE_SYNC_ENDPOINT_TL.get();
        long syncDeadlineMs = 0L;
        try {
            acquired = sem.tryAcquire(5, TimeUnit.SECONDS);
            if (!acquired) {
                String msg = "脚本 [" + req.ownerScriptId + "] 并发反向回调过多，已限流";
                ScriptStore.appendLog(app, msg);
                if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                    sendCallbackReply(app, req.pkg, req.processName, req.bridgeToken,
                            req.callId, req.sync, callbackErrorJson(req.callId, msg));
                }
                return;
            }

            if (req.sync) {
                ACTIVE_SYNC_ENDPOINT_TL.set(endpointKey);
                syncDeadlineMs = System.currentTimeMillis() + req.syncTimeoutMs;
                registerSyncDeadline(endpointKey, syncDeadlineMs);
            }

            ScriptEngine.FridaCallbackResult cbRes = ScriptEngine.executeFridaCallbackSync(
                    app, req.ownerScriptId, req.pkg, req.processName, req.action, req.mode,
                    req.callId, req.argsJson, req.consumedByWaiter);

            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                JSONObject resp = new JSONObject();
                resp.put("id", req.callId);
                resp.put("ok", cbRes.ok);
                if (cbRes.ok) {
                    resp.put("result", cbRes.resultValue == null ? JSONObject.NULL : cbRes.resultValue);
                } else {
                    resp.put("error", cbRes.error == null ? "回调执行失败" : cbRes.error);
                }
                sendCallbackReply(app, req.pkg, req.processName, req.bridgeToken,
                        req.callId, req.sync, resp.toString());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                sendCallbackReply(app, req.pkg, req.processName, req.bridgeToken,
                        req.callId, req.sync, callbackErrorJson(req.callId, "回调执行被中断"));
            }
        } catch (Throwable t) {
            Log.e(TAG, "executeCallbackTask failed: " + t.getMessage(), t);
            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                sendCallbackReply(app, req.pkg, req.processName, req.bridgeToken,
                        req.callId, req.sync, callbackErrorJson(req.callId, String.valueOf(t.getMessage())));
            }
        } finally {
            if (syncDeadlineMs > 0L) {
                unregisterSyncDeadline(endpointKey, syncDeadlineMs);
            }
            if (prevSyncEndpoint == null) ACTIVE_SYNC_ENDPOINT_TL.remove();
            else ACTIVE_SYNC_ENDPOINT_TL.set(prevSyncEndpoint);
            if (acquired) sem.release();
        }
    }

    public static String simulateCallback(
            Context context,
            String ownerScriptId,
            String rawTarget,
            String action,
            String mode,
            String argsJson
    ) {
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        String pkg = target == null ? "" : target.pkg;
        String processName = target == null ? "" : target.processName;
        String normMode = "emit".equals(mode) ? "emit" : "call";
        String normArgs = (argsJson == null || argsJson.trim().isEmpty()) ? "[]" : argsJson.trim();
        String callId = "sim_" + newId();
        boolean consumed = "emit".equals(normMode)
                && (FridaEventBroker.deliverWithMode(ownerScriptId, pkg, processName, action, normArgs)
                        & FridaEventBroker.DELIVERY_CONSUMED) != 0;
        ScriptEngine.FridaCallbackResult cbRes = ScriptEngine.executeFridaCallbackSync(
                context.getApplicationContext(), ownerScriptId, pkg, processName, action, normMode,
                callId, normArgs, consumed);
        JSONObject out = new JSONObject();
        try {
            out.put("id", callId);
            out.put("ok", cbRes.ok);
            out.put("handled", cbRes.handled);
            out.put("elapsedMs", cbRes.elapsedMs);
            if (cbRes.output != null && !cbRes.output.isEmpty()) out.put("output", cbRes.output);
            if (cbRes.ok) {
                out.put("result", cbRes.resultValue == null ? JSONObject.NULL : cbRes.resultValue);
            } else {
                out.put("error", cbRes.error == null ? "" : cbRes.error);
            }
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static void sendCallbackReply(
            Context app,
            String pkg,
            String processName,
            String bridgeToken,
            String callId,
            boolean sync,
            String respJson
    ) {
        // 1) A-1 synchronous Binder waiter (sx.callSync): complete the waiting Binder thread.
        if (sync && callId != null) {
            SyncWaiter waiter = PENDING_SYNC_REPLIES.remove(callId);
            if (waiter != null) {
                waiter.future.complete(respJson);
                return;
            }
            // Legacy broadcast-based sx.callSync (no Binder waiter): the target is polling
            // cb_inbox, so it must receive the reply via the legacy broadcast/file path.
        } else {
            // 2) A-1: push async cb_reply directly into the target process over its IBinder.
            try {
                JSONObject frame = new JSONObject();
                frame.put("type", "cb_reply");
                frame.put("callId", callId == null ? "" : callId);
                frame.put("resp", respJson);
                boolean big = respJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
                if (FridaBinderChannel.sendTargetFrame(app, pkg, processName, frame, big ? "resp" : null)) {
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        // 3) Legacy broadcast / Root file fallback (cross-user or non-binder endpoints).
        if (respJson.length() <= FridaProtocol.INLINE_PAYLOAD_LIMIT) {
            try {
                Intent reply = new Intent(FridaProtocol.ACTION_CALLBACK_REPLY);
                reply.setPackage(pkg);
                reply.putExtra("token", bridgeToken);
                reply.putExtra("pkg", pkg);
                reply.putExtra("process", processName);
                reply.putExtra("callId", callId);
                reply.putExtra("sync", sync);
                reply.putExtra("resp", respJson);
                app.sendBroadcast(reply);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "sendCallbackReply broadcast failed, falling back to root: " + t.getMessage());
            }
        }
        String dir = FridaEndpointRegistry.cbInboxDir(app, pkg, processName);
        if (FridaRootShell.writeAtomicFile(dir, "reply_" + callId + ".json",
                respJson.getBytes(StandardCharsets.UTF_8), ".su.tmp")) {
            FridaRpcClient.sendDoorbellBroadcast(app, pkg, processName, bridgeToken,
                    FridaProtocol.ACTION_CALLBACK_REPLY);
        }
    }

    private static void finishPending(BroadcastReceiver.PendingResult pendingResult) {
        if (pendingResult != null) {
            try {
                pendingResult.finish();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String callbackErrorJson(String callId, String msg) {
        JSONObject out = new JSONObject();
        try {
            out.put("id", callId == null ? "" : callId);
            out.put("ok", false);
            out.put("error", msg == null ? "" : msg);
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static String newId() {
        byte[] bytes = new byte[8];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
