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
        final String callId;
        final String argsJson;
        final boolean consumedByWaiter;

        CallbackRequest(String ownerScriptId, String pkg, String processName, String bridgeToken,
                        String action, String mode, boolean sync, String callId,
                        String argsJson, boolean consumedByWaiter) {
            this.ownerScriptId = ownerScriptId;
            this.pkg = pkg;
            this.processName = processName;
            this.bridgeToken = bridgeToken;
            this.action = action;
            this.mode = mode;
            this.sync = sync;
            this.callId = callId;
            this.argsJson = argsJson;
            this.consumedByWaiter = consumedByWaiter;
        }
    }

    private static final Map<String, CallbackRequest> PENDING_CALLBACKS = new ConcurrentHashMap<>();
    private static final Map<String, Semaphore> OWNER_SEMAPHORES = new ConcurrentHashMap<>();
    /** Global per-endpoint active sync callback counter (catches cross-thread AB-BA deadlocks). */
    private static final Map<String, AtomicInteger> ACTIVE_SYNC_ENDPOINTS = new ConcurrentHashMap<>();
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
        AtomicInteger cnt = ACTIVE_SYNC_ENDPOINTS.get(key);
        return cnt != null && cnt.get() > 0;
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
                            app, pkg, processName, pid, dir, tablesStr);
                    if (notifyReady) {
                        String label = pkg.equals(processName) ? pkg : processName;
                        ScriptStore.appendLog(app, "Frida 注入脚本已就绪 [" + label + "]");
                    }
                } else {
                    FridaEndpointRegistry.touchSeen(pkg, processName);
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
                final String action = FridaProtocol.safeTrim(intent.getStringExtra("action"));
                final String callId = FridaProtocol.sanitizeId(intent.getStringExtra("callId"));
                final String payloadFile = FridaProtocol.safeTrim(intent.getStringExtra("payloadFile"));
                String argsJson = intent.getStringExtra("args");

                if (pkg.isEmpty() || action.isEmpty()) return;
                if (!FridaStore.verifyBridgeToken(app, pkg, bridgeToken)) {
                    Log.w(TAG, "Rejected callback with invalid bridgeToken from " + pkg);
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

                FridaEndpointRegistry.touchSeen(pkg, processName);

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

                boolean consumedByWaiter = "emit".equals(mode)
                        && FridaEventBroker.deliver(owner, pkg, processName, action, argsJson);

                // Skip starting ScriptRunnerService + Rhino for emit when no handler is declared
                if ("emit".equals(mode) && !ScriptEngine.hasCallbackHandlerHint(app, owner)) {
                    return;
                }

                String taskId = newId();
                CallbackRequest req = new CallbackRequest(
                        owner, pkg, processName, bridgeToken, action, mode, sync,
                        callId == null ? "" : callId, argsJson, consumedByWaiter
                );
                PENDING_CALLBACKS.put(taskId, req);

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
                        PENDING_CALLBACKS.remove(taskId);
                        if ("call".equals(mode) && callId != null) {
                            sendCallbackReply(app, pkg, processName, bridgeToken, callId, sync,
                                    callbackErrorJson(callId, "宿主回调线程池已满，请稍后重试"));
                        }
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "handleCallbackIntent error", t);
            } finally {
                finishPending(pendingResult);
            }
        };

        try {
            INTAKE_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "Frida intake queue saturated, dropping callback");
            finishPending(pendingResult);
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
        AtomicInteger syncCounter = null;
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
                syncCounter = ACTIVE_SYNC_ENDPOINTS.computeIfAbsent(endpointKey, k -> new AtomicInteger(0));
                syncCounter.incrementAndGet();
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
            if (syncCounter != null) {
                if (syncCounter.decrementAndGet() <= 0) {
                    ACTIVE_SYNC_ENDPOINTS.remove(endpointKey, syncCounter);
                }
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
                && FridaEventBroker.deliver(ownerScriptId, pkg, processName, action, normArgs);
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
