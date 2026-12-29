package com.lilinnan.shortcutx.frida;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Forward RPC client (ShortcutX &rarr; Target App).
 *
 * <ul>
 *   <li>Registers {@code ACTION_REPLY} on a dedicated background {@link HandlerThread} (off UI thread).</li>
 *   <li>Uses an isolated {@code REPLY_IO_EXECUTOR} for {@code replyFile} (&gt;180KB) reads so
 *       reverse callback saturation can never starve or deadlock forward RPC replies.</li>
 *   <li>Routes every command with an explicit {@code process} extra so multi-process target Apps
 *       never race or cross-talk.</li>
 *   <li>Supports isolated per-owner hot-reload (only reloads the caller's extension unless
 *       system-wide {@code replaceAll} is requested).</li>
 * </ul>
 */
public final class FridaRpcClient {

    private static final String TAG = "ShortcutX-FridaRpc";
    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final long FAST_ACK_WAIT_MS = 450;
    private static final long SU_POLL_INITIAL_MS = 500;
    private static final long SU_POLL_MAX_MS = 1000;

    private static final class Pending {
        final String pkg;
        final String processName;
        final String token;
        final AtomicBoolean acked = new AtomicBoolean(false);
        final CountDownLatch ackOrResultLatch = new CountDownLatch(1);
        final CountDownLatch resultLatch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();

        Pending(String pkg, String processName, String token) {
            this.pkg = pkg;
            this.processName = processName;
            this.token = token;
        }

        void markAck() {
            if (acked.compareAndSet(false, true)) {
                ackOrResultLatch.countDown();
            }
        }

        void complete(String resp) {
            if (result.compareAndSet(null, resp)) {
                acked.set(true);
                ackOrResultLatch.countDown();
                resultLatch.countDown();
            }
        }
    }

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static final SecureRandom RNG = new SecureRandom();

    /** Dedicated pool strictly for replyFile reads (isolated from callback execution). */
    private static final ExecutorService REPLY_IO_EXECUTOR = new ThreadPoolExecutor(
            1, 4, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-reply-io");
                t.setDaemon(true);
                return t;
            }
    );

    private static boolean sReceiverRegistered = false;
    private static HandlerThread sReplyThread;
    private static BroadcastReceiver sReceiver;

    private FridaRpcClient() {
    }

    public static synchronized void ensureReplyReceiver(Context context) {
        if (sReceiverRegistered) return;
        final Context app = context.getApplicationContext();
        HandlerThread ht = new HandlerThread("shortcutx-frida-reply-rx");
        ht.setDaemon(true);
        ht.start();
        sReplyThread = ht;
        Handler replyHandler = new Handler(ht.getLooper());

        sReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                try {
                    handleReplyBroadcast(app, intent);
                } catch (Throwable t) {
                    Log.e(TAG, "onReceive error", t);
                }
            }
        };
        IntentFilter filter = new IntentFilter(FridaProtocol.ACTION_REPLY);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(sReceiver, filter, null, replyHandler, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(sReceiver, filter, null, replyHandler);
            }
            sReceiverRegistered = true;
        } catch (Throwable t) {
            Log.e(TAG, "registerReceiver failed", t);
        }
    }

    static void handleReplyBroadcast(Context app, Intent intent) {
        if (intent == null || !FridaProtocol.ACTION_REPLY.equals(intent.getAction())) return;
        final String pkg = FridaProtocol.safeTrim(intent.getStringExtra("pkg"));
        final String token = intent.getStringExtra("token");
        if (pkg.isEmpty() || !FridaStore.verifyBridgeToken(app, pkg, token)) {
            Log.w(TAG, "Ignored reply broadcast with invalid token from " + pkg);
            return;
        }
        final String id = FridaProtocol.safeTrim(intent.getStringExtra("id"));
        if (id.isEmpty()) return;
        final String processName = FridaProtocol.normalizeProcessName(pkg, intent.getStringExtra("process"));
        FridaEndpointRegistry.touchSeen(pkg, processName, intent.getIntExtra("userId", -1));

        final Pending p = PENDING.get(id);
        if (p == null || !p.pkg.equals(pkg) || !FridaProtocol.tokenEquals(p.token, token)) return;

        if (intent.getBooleanExtra("ack", false)) {
            p.markAck();
            return;
        }

        final String replyFile = FridaProtocol.safeTrim(intent.getStringExtra("replyFile"));
        if (!replyFile.isEmpty()) {
            if (!FridaProtocol.isSafeReplyFile(replyFile)) {
                Log.w(TAG, "Ignored unsafe replyFile: " + replyFile);
                return;
            }
            p.markAck();
            try {
                REPLY_IO_EXECUTOR.execute(() -> {
                    try {
                        String path = FridaEndpointRegistry.outboxDir(app, pkg, p.processName) + "/" + replyFile;
                        String content = FridaRootShell.readAndDeleteFile(path);
                        if (content != null && !content.isEmpty()) {
                            p.complete(content.trim());
                        } else {
                            // Wake the caller immediately instead of blocking until the full timeout.
                            p.complete(errorJson("读取大回包文件失败（" + replyFile
                                    + "）：可能已被清理、Root 不可用或目标进程已退出"));
                        }
                    } catch (Throwable t) {
                        p.complete(errorJson("读取大回包文件异常: " + t.getMessage()));
                    }
                });
            } catch (RejectedExecutionException ree) {
                Log.w(TAG, "REPLY_IO_EXECUTOR saturated for replyFile read");
                p.complete(errorJson("宿主大回包读取线程池繁忙，请稍后重试"));
            }
            return;
        }

        String resp = intent.getStringExtra("resp");
        if (resp != null) {
            p.complete(resp);
        }
    }

    public static String call(Context context, String ownerScriptId, String rawTarget,
                              String method, String argsJson, int timeoutMs) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty()) {
            return errorJson("请在已保存的脚本中调用 api.frida.call");
        }
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        if (target == null) return errorJson("包名不能为空");
        if (method == null || method.trim().isEmpty()) return errorJson("处理函数名不能为空");
        return callInternal(context, ownerScriptId.trim(), target, method.trim(), argsJson, timeoutMs, false);
    }

    /**
     * Hot-reloads Frida extensions inside a running target App without restarting it.
     *
     * <p>When {@code ownerScriptId} is provided, only that owner's script is unloaded and reloaded
     * ({@code replaceAll: false}), preserving complete isolation from other co-injected scripts.</p>
     */
    public static String reload(Context context, String ownerScriptId, String rawTarget, int timeoutMs) {
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        if (target == null) return errorJson("包名不能为空");
        Context app = context.getApplicationContext();
        String bridgeToken = FridaStore.getBridgeToken(app, target.pkg);
        if (bridgeToken == null || bridgeToken.isEmpty()) {
            return errorJson("未找到 " + target.pkg + " 的 Frida 通信令牌，请先保存脚本并启动目标 App");
        }

        // Package-level hot reload fans out to every active endpoint (main + child processes) so
        // subprocess-only scripts are reloaded too. Explicit "pkg:suffix" targets reload only that one.
        if (!target.explicitProcess) {
            java.util.List<FridaEndpointRegistry.EndpointState> active =
                    FridaEndpointRegistry.activeStatesForPackage(app, target.pkg);
            if (active.isEmpty()) {
                // Host may have restarted recently (memory empty) while target endpoints are still
                // alive; fall back to a root-verified check of persisted endpoints.
                java.util.LinkedHashMap<String, FridaEndpointRegistry.EndpointState> verified =
                        new java.util.LinkedHashMap<>();
                for (FridaEndpointRegistry.EndpointState st
                        : FridaEndpointRegistry.listStatesForPackage(app, target.pkg)) {
                    if (verified.containsKey(st.processName)) continue;
                    if (FridaEndpointRegistry.isAliveChecked(app, st.pkg, st.processName)) {
                        verified.put(st.processName, st);
                    }
                }
                active = new java.util.ArrayList<>(verified.values());
            }
            boolean hasNonMain = false;
            for (FridaEndpointRegistry.EndpointState st : active) {
                if (!st.processName.equals(target.pkg)) {
                    hasNonMain = true;
                    break;
                }
            }
            if (hasNonMain) {
                JSONObject merged = new JSONObject();
                JSONArray results = new JSONArray();
                boolean allOk = true;
                try {
                    for (FridaEndpointRegistry.EndpointState st : active) {
                        FridaProtocol.Target sub = new FridaProtocol.Target(
                                target.pkg, st.processName, !st.processName.equals(target.pkg));
                        String resp = reloadSingle(app, ownerScriptId, sub, timeoutMs);
                        boolean ok = false;
                        try {
                            ok = new JSONObject(resp).optBoolean("ok", false);
                        } catch (Throwable ignored) {
                        }
                        if (!ok) allOk = false;
                        JSONObject item = new JSONObject();
                        item.put("process", st.processName);
                        item.put("userId", st.userId);
                        try {
                            item.put("response", new JSONObject(resp));
                        } catch (Throwable t) {
                            item.put("response", resp);
                        }
                        results.put(item);
                    }
                    merged.put("ok", allOk);
                    merged.put("multiProcess", true);
                    merged.put("reloaded", results.length());
                    merged.put("results", results);
                } catch (Throwable t) {
                    try {
                        merged.put("ok", false);
                        merged.put("error", String.valueOf(t.getMessage()));
                    } catch (Exception ignored) {
                    }
                }
                return merged.toString();
            }
        }
        return reloadSingle(app, ownerScriptId, target, timeoutMs);
    }

    private static String reloadSingle(Context app, String ownerScriptId,
                                       FridaProtocol.Target target, int timeoutMs) {
        boolean scopedToOwner = ownerScriptId != null && !ownerScriptId.trim().isEmpty();
        JSONArray owners = scopedToOwner
                ? FridaStore.buildSingleOwnerBundle(app, ownerScriptId.trim(), target.pkg, target.processName)
                : FridaStore.buildOwnerBundle(app, target.pkg, target.processName, null, null);

        JSONObject payload = new JSONObject();
        try {
            payload.put("owners", owners);
            payload.put("replaceAll", !scopedToOwner);
        } catch (Exception ignored) {
        }
        JSONArray args = new JSONArray();
        args.put(payload);
        String callerOwner = scopedToOwner ? ownerScriptId.trim() : "__system";
        return callInternal(app, callerOwner, target, "__reload", args.toString(), timeoutMs, true);
    }

    private static String callInternal(
            Context context,
            String ownerScriptId,
            FridaProtocol.Target target,
            String method,
            String argsJson,
            int timeoutMs,
            boolean skipOwnerCheck
    ) {
        final Context app = context.getApplicationContext();
        ensureReplyReceiver(app);

        // Guard against single-thread AND cross-thread AB-BA deadlock with sx.callSync
        if (FridaCallbackDispatcher.isEndpointBlockedInSyncCallback(target.pkg, target.processName)) {
            return errorJson("检测到同步重入死锁：目标进程 [" + target.processName
                    + "] 正阻塞在 sx.callSync 等待宿主回调返回，无法反向调用 api.frida.call(\"" + target.processName
                    + "\")；请将目标 App 侧改为异步 sx.call");
        }

        if (!skipOwnerCheck && !FridaStore.hasOwnerScript(app, ownerScriptId, target.pkg)) {
            return errorJson("当前脚本未配置 " + target.pkg + " 的 Frida 扩展脚本");
        }
        String bridgeToken = FridaStore.getBridgeToken(app, target.pkg);
        if (bridgeToken == null || bridgeToken.isEmpty()) {
            return errorJson("未找到 " + target.pkg + " 的 Frida 通信令牌，请重新保存脚本并重启目标 App");
        }

        String normalizedArgs;
        try {
            normalizedArgs = (argsJson == null || argsJson.trim().isEmpty())
                    ? "[]" : new JSONArray(argsJson.trim()).toString();
        } catch (Throwable t) {
            return errorJson("argsJson 必须是 JSON 数组，例如 \"[1,\\\"abc\\\"]\"");
        }

        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(200, Math.min(120_000, timeoutMs));
        String id = newId();
        Pending pending = new Pending(target.pkg, target.processName, bridgeToken);
        PENDING.put(id, pending);
        final long deadline = System.currentTimeMillis() + timeout;
        try {
            JSONObject cmdFrame = null;
            try {
                cmdFrame = new JSONObject();
                cmdFrame.put("type", "cmd");
                cmdFrame.put("id", id);
                cmdFrame.put("owner", ownerScriptId);
                cmdFrame.put("method", method);
                cmdFrame.put("argsJson", normalizedArgs);
            } catch (Exception ignored) {
            }
            if (cmdFrame == null) return errorJson("构造调用帧失败");

            boolean viaBinder = false;
            boolean isInline = normalizedArgs.length() <= FridaProtocol.INLINE_PAYLOAD_LIMIT;
            if (isInline) {
                // A-1: direct oneway Binder delivery to the target process (zero broadcast).
                viaBinder = FridaBinderChannel.sendTargetFrame(
                        app, target.pkg, target.processName, cmdFrame, null);
                if (!viaBinder) {
                    try {
                        Intent cmd = new Intent(FridaProtocol.ACTION_CMD);
                        cmd.setPackage(target.pkg);
                        cmd.putExtra("token", bridgeToken);
                        cmd.putExtra("pkg", target.pkg);
                        cmd.putExtra("process", target.processName);
                        cmd.putExtra("id", id);
                        cmd.putExtra("owner", ownerScriptId);
                        cmd.putExtra("method", method);
                        cmd.putExtra("args", normalizedArgs);
                        app.sendBroadcast(cmd);
                    } catch (Throwable t) {
                        Log.w(TAG, "sendBroadcast failed: " + t.getMessage());
                    }
                }

                long waitMs = Math.min(FAST_ACK_WAIT_MS, Math.max(1, deadline - System.currentTimeMillis()));
                pending.ackOrResultLatch.await(waitMs, TimeUnit.MILLISECONDS);
                String resp = pending.result.get();
                if (resp != null) return resp;

                if (pending.acked.get() || viaBinder) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining > 0) {
                        pending.resultLatch.await(remaining, TimeUnit.MILLISECONDS);
                    }
                    String finalResp = pending.result.get();
                    if (finalResp != null) return finalResp;
                    if (!viaBinder) {
                        String fileResp = FridaRootShell.readAndDeleteFile(
                                FridaEndpointRegistry.outboxDir(app, target.pkg, target.processName)
                                        + "/reply_" + id + ".json");
                        if (fileResp != null && !fileResp.isEmpty()) return fileResp.trim();
                    }
                    return errorJson("目标进程 [" + target.processName + "] 已受理调用但 " + timeout
                            + "ms 内未返回结果（处理函数耗时过长，或执行途中被系统冻结）");
                }
            } else {
                // Large payload: stream args over a PFD pipe through Binder (no disk / Root), with
                // the legacy Root inbox file as fallback when no Binder channel is available.
                viaBinder = FridaBinderChannel.sendTargetFrame(
                        app, target.pkg, target.processName, cmdFrame, "argsJson");
            }

            if (viaBinder) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining > 0) {
                    pending.resultLatch.await(remaining, TimeUnit.MILLISECONDS);
                }
                String r = pending.result.get();
                if (r != null) return r;
                return errorJson("目标进程 [" + target.processName + "] 已受理调用但 " + timeout
                        + "ms 内未返回结果（处理函数耗时过长，或执行途中被系统冻结）");
            }

            // Legacy fallback / large-payload path: write cmd file via Root + process-targeted doorbell
            String inbox = FridaEndpointRegistry.inboxDir(app, target.pkg, target.processName);
            String replyPath = FridaEndpointRegistry.outboxDir(app, target.pkg, target.processName)
                    + "/reply_" + id + ".json";
            boolean cmdWritten = writeCmdFileViaRoot(inbox, id, bridgeToken, target.processName,
                    ownerScriptId, method, normalizedArgs);
            if (cmdWritten) {
                sendDoorbellBroadcast(app, target.pkg, target.processName, bridgeToken, FridaProtocol.ACTION_CMD);
            }

            long pollInterval = SU_POLL_INITIAL_MS;
            long nextSuPoll = System.currentTimeMillis() + pollInterval;
            while (System.currentTimeMillis() < deadline) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;

                if (pending.acked.get()) {
                    pending.resultLatch.await(remaining, TimeUnit.MILLISECONDS);
                    String r = pending.result.get();
                    if (r != null) return r;
                    break;
                }

                long waitSlice = Math.min(120, remaining);
                if (pending.resultLatch.await(waitSlice, TimeUnit.MILLISECONDS)) {
                    String r = pending.result.get();
                    if (r != null) return r;
                }

                long now = System.currentTimeMillis();
                if (!pending.acked.get() && (now >= nextSuPoll || now >= deadline)) {
                    String fileResp = FridaRootShell.readAndDeleteFile(replyPath);
                    if (fileResp != null && !fileResp.isEmpty()) {
                        return fileResp.trim();
                    }
                    pollInterval = Math.min(SU_POLL_MAX_MS, pollInterval + 250);
                    nextSuPoll = now + pollInterval;
                }
            }

            String lastCheck = FridaRootShell.readAndDeleteFile(replyPath);
            if (lastCheck != null && !lastCheck.isEmpty()) return lastCheck.trim();

            String hint;
            if (!cmdWritten) {
                hint = "目标进程 [" + target.processName + "] 未注入或未运行：请先启动目标 App（可调用 api.app.start），"
                        + "并确认已在 LSPosed/Vector 中把 " + target.pkg + " 加入 ShortcutX 作用域；首次配置脚本后需重启目标 App";
            } else if (FridaEndpointRegistry.isAliveChecked(app, target.pkg, target.processName)) {
                hint = "目标进程 [" + target.processName + "] 已注入但 " + timeout
                        + "ms 内未返回结果（处理函数可能耗时过长，或被系统冻结）";
            } else {
                hint = "目标进程 [" + target.processName + "] 无响应：请确认目标 App 仍在运行，且已加入 ShortcutX 作用域";
            }
            return errorJson(hint);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorJson("调用被中断");
        } finally {
            PENDING.remove(id);
        }
    }

    private static boolean writeCmdFileViaRoot(String inboxDir, String id, String token, String processName,
                                               String owner, String method, String argsJson) {
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("id", id);
            cmd.put("token", token);
            cmd.put("process", processName);
            cmd.put("owner", owner);
            cmd.put("method", method);
            cmd.put("argsJson", argsJson);
            byte[] payload = cmd.toString().getBytes(StandardCharsets.UTF_8);
            return FridaRootShell.writeAtomicFile(inboxDir, "cmd_" + id + ".json", payload, ".su.tmp");
        } catch (Throwable t) {
            Log.w(TAG, "writeCmdFileViaRoot failed: " + t.getMessage());
            return false;
        }
    }

    static void sendDoorbellBroadcast(Context app, String pkg, String processName,
                                      String bridgeToken, String action) {
        try {
            Intent bell = new Intent(action);
            bell.setPackage(pkg);
            bell.putExtra("token", bridgeToken);
            bell.putExtra("pkg", pkg);
            bell.putExtra("process", processName);
            bell.putExtra("doorbell", true);
            app.sendBroadcast(bell);
        } catch (Throwable ignored) {
        }
    }

    public static String errorJson(String msg) {
        JSONObject out = new JSONObject();
        try {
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
