package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.lilinnan.shortcutx.ScriptEngine;
import com.lilinnan.shortcutx.ScriptRunnerService;
import com.lilinnan.shortcutx.data.ScriptStore;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Typed reverse callback &amp; lifecycle event dispatcher (Target App &rarr; ShortcutX).
 *
 * <ul>
 *   <li>Receives typed calls directly from {@link FridaBinderChannel} (zero fake {@code Intent}s,
 *       zero broadcast fallback, zero Root mailbox I/O).</li>
 *   <li>Never blocks any ShortcutX Binder thread: even {@code sx.callSync} arrives as an
 *       asynchronous frame and replies back over {@code TargetBinder}, where the target App's
 *       calling thread awaits its own local {@code CompletableFuture}.</li>
 *   <li>Tracks active {@code sx.callSync} deadlines per {@code (pkg, processName, userId)} via
 *       atomic {@link ConcurrentHashMap#compute} to prevent AB-BA re-entry deadlocks without
 *       cross-user interference.</li>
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
        final int userId;
        final String action;
        final String mode; // "call" or "emit"
        final boolean sync;
        final int syncTimeoutMs;
        final String callId;
        final String argsJson;
        final boolean consumedByWaiter;

        CallbackRequest(String ownerScriptId, String pkg, String processName, int userId,
                        String action, String mode, boolean sync, int syncTimeoutMs, String callId,
                        String argsJson, boolean consumedByWaiter) {
            this.ownerScriptId = ownerScriptId;
            this.pkg = pkg;
            this.processName = processName;
            this.userId = userId;
            this.action = action;
            this.mode = mode;
            this.sync = sync;
            this.syncTimeoutMs = syncTimeoutMs;
            this.callId = callId;
            this.argsJson = argsJson;
            this.consumedByWaiter = consumedByWaiter;
        }
    }

    private static final Map<String, CallbackRequest> PENDING_CALLBACKS = new ConcurrentHashMap<>();
    private static final Map<String, Semaphore> OWNER_SEMAPHORES = new ConcurrentHashMap<>();
    /** Global per-{@code (pkg, processName, userId)} active sync-callback deadlines (epoch ms). */
    private static final Map<String, List<Long>> ACTIVE_SYNC_DEADLINES = new ConcurrentHashMap<>();
    private static final ThreadLocal<String> ACTIVE_SYNC_ENDPOINT_TL = new ThreadLocal<>();

    /** Fast intake for Binder events and callback validation. */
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

    public static boolean isEndpointBlockedInSyncCallback(String pkg, String processName, int userId) {
        String prefix = FridaProtocol.endpointKey(pkg, processName) + "|";
        String tl = ACTIVE_SYNC_ENDPOINT_TL.get();
        if (userId >= 0) {
            String exact = FridaProtocol.endpointKey(pkg, processName, userId);
            if (exact.equals(tl)) return true;
            return checkActiveDeadlinesForKey(exact);
        }
        if (tl != null && tl.startsWith(prefix)) return true;
        for (String key : ACTIVE_SYNC_DEADLINES.keySet()) {
            if (key.startsWith(prefix) && checkActiveDeadlinesForKey(key)) return true;
        }
        return false;
    }

    private static boolean checkActiveDeadlinesForKey(String key) {
        final long now = System.currentTimeMillis();
        final boolean[] active = new boolean[]{false};
        ACTIVE_SYNC_DEADLINES.computeIfPresent(key, (k, list) -> {
            Iterator<Long> it = list.iterator();
            boolean any = false;
            while (it.hasNext()) {
                if (it.next() <= now) it.remove();
                else any = true;
            }
            active[0] = any;
            return list.isEmpty() ? null : list;
        });
        return active[0];
    }

    static void registerSyncDeadline(String key, long deadlineMs) {
        ACTIVE_SYNC_DEADLINES.compute(key, (k, list) -> {
            List<Long> target = list == null ? new ArrayList<>() : list;
            target.add(deadlineMs);
            return target;
        });
    }

    static void unregisterSyncDeadline(String key, long deadlineMs) {
        ACTIVE_SYNC_DEADLINES.computeIfPresent(key, (k, list) -> {
            list.remove(Long.valueOf(deadlineMs));
            return list.isEmpty() ? null : list;
        });
    }

    /** Direct typed event entry from {@link FridaBinderChannel}. */
    static void onHostEvent(final Context app, final String rawPkg, final String rawProcess,
                            final int userId, final String type, final String data) {
        Runnable task = () -> {
            try {
                String pkg = FridaProtocol.safeTrim(rawPkg);
                if (pkg.isEmpty()) return;
                String processName = FridaProtocol.normalizeProcessName(pkg, rawProcess);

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
                Log.e(TAG, "onHostEvent error", t);
            }
        };
        try {
            INTAKE_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "INTAKE_EXECUTOR saturated, dropping event");
        }
    }

    /** Direct typed reverse callback entry from {@link FridaBinderChannel}. */
    static void onHostCallback(
            final Context app,
            final String rawPkg,
            final String rawProcess,
            final int userId,
            final String rawOwner,
            final String ownerToken,
            final String rawMode,
            final boolean sync,
            final String rawAction,
            final String rawCallId,
            final int syncTimeoutMs,
            final String rawArgsJson
    ) {
        final String pkg = FridaProtocol.safeTrim(rawPkg);
        final String processName = FridaProtocol.normalizeProcessName(pkg, rawProcess);
        final String mode = "call".equals(rawMode) ? "call" : "emit";
        final String callId = FridaProtocol.sanitizeId(rawCallId);

        Runnable task = () -> {
            try {
                final String owner = FridaProtocol.safeTrim(rawOwner);
                final String action = FridaProtocol.safeTrim(rawAction);
                String argsJson = (rawArgsJson == null || rawArgsJson.trim().isEmpty()) ? "[]" : rawArgsJson;

                if (pkg.isEmpty() || action.isEmpty()) {
                    if ("call".equals(mode) && callId != null) {
                        sendCallbackReply(app, pkg, processName, userId, callId,
                                callbackErrorJson(callId, "回调参数无效（缺少 pkg 或 action）"));
                    }
                    return;
                }
                if (owner.isEmpty() || !FridaStore.verifyOwnerToken(app, owner, pkg, ownerToken)) {
                    Log.w(TAG, "Rejected callback with invalid ownerToken from " + pkg + " owner=" + owner);
                    if ("call".equals(mode) && callId != null) {
                        sendCallbackReply(app, pkg, processName, userId, callId,
                                callbackErrorJson(callId, "反向回调鉴权失败：脚本未绑定该应用或令牌失效"));
                    }
                    return;
                }

                FridaEndpointRegistry.touchSeen(pkg, processName, userId);

                int delivery = "emit".equals(mode)
                        ? FridaEventBroker.deliverWithMode(owner, pkg, processName, userId, action, argsJson)
                        : FridaEventBroker.DELIVERY_NONE;
                boolean consumedByWaiter = (delivery & FridaEventBroker.DELIVERY_CONSUMED) != 0;
                boolean exclusiveConsumed = (delivery & FridaEventBroker.DELIVERY_EXCLUSIVE) != 0;

                if ("emit".equals(mode)) {
                    if (exclusiveConsumed) return;
                    if (!ScriptEngine.acceptsFridaCallback(app, owner, action)) {
                        return;
                    }
                }

                String taskId = newId();
                int effectiveSyncTimeout = syncTimeoutMs > 0 ? syncTimeoutMs : 8000;
                CallbackRequest req = new CallbackRequest(
                        owner, pkg, processName, userId, action, mode, sync, effectiveSyncTimeout,
                        callId == null ? "" : callId, argsJson, consumedByWaiter
                );
                PENDING_CALLBACKS.put(taskId, req);

                if (ScriptRunnerService.tryDispatchFridaCallback(app, taskId)) {
                    return;
                }
                Intent svc = new Intent(app, ScriptRunnerService.class);
                svc.putExtra(ScriptRunnerService.EXTRA_FRIDA_CALLBACK_TASK_ID, taskId);
                try {
                    app.startForegroundService(svc);
                } catch (Throwable fgsErr) {
                    Log.w(TAG, "startForegroundService blocked for Frida callback, using fallback pool: "
                            + fgsErr.getMessage());
                    try {
                        EXEC_FALLBACK_EXECUTOR.execute(() -> executeCallbackTask(app, taskId));
                    } catch (RejectedExecutionException ree) {
                        failCallbackTask(app, taskId, "宿主回调线程池已满，请稍后重试");
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "onHostCallback error", t);
                if ("call".equals(mode) && callId != null) {
                    sendCallbackReply(app, pkg, processName, userId, callId,
                            callbackErrorJson(callId, "宿主回调处理异常: " + t.getMessage()));
                }
            }
        };

        try {
            INTAKE_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "Frida intake queue saturated, dropping callback");
            if ("call".equals(mode) && callId != null) {
                sendCallbackReply(app, pkg, processName, userId, callId,
                        callbackErrorJson(callId, "宿主回调队列已满，请稍后重试"));
            }
        }
    }

    public static void failCallbackTask(Context context, String taskId, String reason) {
        if (taskId == null || taskId.isEmpty()) return;
        CallbackRequest req = PENDING_CALLBACKS.remove(taskId);
        if (req == null) return;
        Context app = context.getApplicationContext();
        String msg = reason == null || reason.isEmpty() ? "宿主回调任务被拒绝" : reason;
        ScriptStore.appendLog(app, "Frida 回调未执行: " + msg);
        if ("call".equals(req.mode) && !req.callId.isEmpty()) {
            sendCallbackReply(app, req.pkg, req.processName, req.userId, req.callId,
                    callbackErrorJson(req.callId, msg));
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
        String endpointKey = FridaProtocol.endpointKey(req.pkg, req.processName, req.userId);
        String prevSyncEndpoint = ACTIVE_SYNC_ENDPOINT_TL.get();
        long syncDeadlineMs = 0L;
        try {
            acquired = sem.tryAcquire(5, TimeUnit.SECONDS);
            if (!acquired) {
                String msg = "脚本 [" + req.ownerScriptId + "] 并发反向回调过多，已限流";
                ScriptStore.appendLog(app, msg);
                if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                    sendCallbackReply(app, req.pkg, req.processName, req.userId, req.callId,
                            callbackErrorJson(req.callId, msg));
                }
                return;
            }

            if (req.sync) {
                ACTIVE_SYNC_ENDPOINT_TL.set(endpointKey);
                syncDeadlineMs = System.currentTimeMillis() + req.syncTimeoutMs;
                registerSyncDeadline(endpointKey, syncDeadlineMs);
            }

            ScriptEngine.FridaCallbackResult cbRes = ScriptEngine.executeFridaCallbackSync(
                    app, req.ownerScriptId, req.pkg, req.processName, req.userId, req.action,
                    req.mode, req.callId, req.argsJson, req.consumedByWaiter);

            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                JSONObject resp = new JSONObject();
                resp.put("id", req.callId);
                resp.put("ok", cbRes.ok);
                if (cbRes.ok) {
                    resp.put("result", cbRes.resultValue == null ? JSONObject.NULL : cbRes.resultValue);
                } else {
                    resp.put("error", cbRes.error == null ? "回调执行失败" : cbRes.error);
                }
                sendCallbackReply(app, req.pkg, req.processName, req.userId, req.callId, resp.toString());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                sendCallbackReply(app, req.pkg, req.processName, req.userId, req.callId,
                        callbackErrorJson(req.callId, "回调执行被中断"));
            }
        } catch (Throwable t) {
            Log.e(TAG, "executeCallbackTask failed: " + t.getMessage(), t);
            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                sendCallbackReply(app, req.pkg, req.processName, req.userId, req.callId,
                        callbackErrorJson(req.callId, String.valueOf(t.getMessage())));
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
        int userId = target == null ? 0 : Math.max(0, target.userId);
        String normMode = "emit".equals(mode) ? "emit" : "call";
        String normArgs = (argsJson == null || argsJson.trim().isEmpty()) ? "[]" : argsJson.trim();
        String callId = "sim_" + newId();
        boolean consumed = "emit".equals(normMode)
                && (FridaEventBroker.deliverWithMode(ownerScriptId, pkg, processName, userId, action, normArgs)
                        & FridaEventBroker.DELIVERY_CONSUMED) != 0;
        ScriptEngine.FridaCallbackResult cbRes = ScriptEngine.executeFridaCallbackSync(
                context.getApplicationContext(), ownerScriptId, pkg, processName, userId, action,
                normMode, callId, normArgs, consumed);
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

    /** Pushes both async ({@code sx.call}) and sync ({@code sx.callSync}) replies over TargetBinder. */
    private static void sendCallbackReply(
            Context app,
            String pkg,
            String processName,
            int userId,
            String callId,
            String respJson
    ) {
        try {
            JSONObject frame = new JSONObject();
            frame.put("type", "cb_reply");
            frame.put("callId", callId == null ? "" : callId);
            frame.put("resp", respJson == null ? "" : respJson);
            boolean big = respJson != null && respJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
            if (!FridaBinderChannel.sendTargetFrame(app, pkg, processName, userId, frame, big ? "resp" : null)) {
                Log.w(TAG, "sendCallbackReply failed (no live target binder) for " + pkg + " (" + processName + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendCallbackReply error: " + t.getMessage());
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
