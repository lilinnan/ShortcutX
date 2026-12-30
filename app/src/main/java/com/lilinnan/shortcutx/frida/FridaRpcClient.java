package com.lilinnan.shortcutx.frida;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Forward RPC client (ShortcutX &rarr; Target App) over the single unified Binder channel.
 *
 * <ul>
 *   <li>Zero broadcast receivers, zero Root mailbox I/O, zero {@code su} polling loops.</li>
 *   <li>When ShortcutX restarted and lost the target's Binder, sends a stateless
 *       {@link FridaProtocol#ACTION_REBIND} poke and awaits rebind (~5ms) before failing fast.</li>
 *   <li>Distinguishes {@code ack} received (slow handler) vs {@code !acked} (frozen target /
 *       wedged JS event loop) on timeout for accurate HyperOS diagnostics.</li>
 *   <li>Fails in-flight calls immediately on kernel {@code linkToDeath}.</li>
 * </ul>
 */
public final class FridaRpcClient {

    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final long REBIND_WAIT_MS = 500L;

    private static final class Pending {
        final String pkg;
        final String processName;
        final int userId;
        final AtomicBoolean acked = new AtomicBoolean(false);
        final CountDownLatch resultLatch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();

        Pending(String pkg, String processName, int userId) {
            this.pkg = pkg;
            this.processName = processName;
            this.userId = userId;
        }

        void markAck() {
            acked.set(true);
        }

        void complete(String resp) {
            if (result.compareAndSet(null, resp)) {
                acked.set(true);
                resultLatch.countDown();
            }
        }
    }

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static final SecureRandom RNG = new SecureRandom();

    private FridaRpcClient() {
    }

    /** Direct typed ACK callback from {@link FridaBinderChannel}. */
    static void onHostAck(String pkg, String processName, int userId, String id) {
        if (pkg == null || id == null || id.isEmpty()) return;
        FridaEndpointRegistry.touchSeen(pkg, processName, userId);
        Pending p = PENDING.get(id);
        if (p != null && p.pkg.equals(pkg)) {
            p.markAck();
        }
    }

    /** Direct typed reply callback from {@link FridaBinderChannel}. */
    static void onHostReply(String pkg, String processName, int userId, String id, String resp) {
        if (pkg == null || id == null || id.isEmpty() || resp == null) return;
        FridaEndpointRegistry.touchSeen(pkg, processName, userId);
        Pending p = PENDING.get(id);
        if (p != null && p.pkg.equals(pkg)) {
            p.complete(resp);
        }
    }

    /** Immediately fails in-flight RPCs whose target process just died ({@code linkToDeath}). */
    static void failPendingForEndpoint(String pkg, String processName, int userId, String reason) {
        if (pkg == null) return;
        String safeProc = FridaProtocol.normalizeProcessName(pkg, processName);
        String msg = errorJson("目标进程 [" + safeProc + "] 已退出：" + (reason == null ? "" : reason));
        for (Map.Entry<String, Pending> e : PENDING.entrySet()) {
            Pending p = e.getValue();
            if (!p.pkg.equals(pkg) || !p.processName.equals(safeProc)) continue;
            if (userId >= 0 && p.userId != userId) continue;
            p.complete(msg);
        }
    }

    public static String call(Context context, String ownerScriptId, String rawTarget,
                              String method, String argsJson, int timeoutMs) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty()) {
            return errorJson("请在已保存的脚本中调用 api.frida.call");
        }
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        if (target == null) return errorJson("包名不能为空或格式错误");
        if (method == null || method.trim().isEmpty()) return errorJson("处理函数名不能为空");
        String methodName = method.trim();
        if (methodName.startsWith("__") && !"__ping".equals(methodName) && !"__list".equals(methodName)) {
            return errorJson("保留方法不可直接调用: " + methodName);
        }
        return callInternal(context, ownerScriptId.trim(), target, methodName, argsJson, timeoutMs, false);
    }

    /**
     * Hot-reloads Frida extensions inside a running target App without restarting it.
     *
     * <p>When {@code ownerScriptId} is provided, only that owner's script is unloaded and reloaded
     * ({@code replaceAll: false}), preserving isolation from other co-injected scripts.</p>
     */
    public static String reload(Context context, String ownerScriptId, String rawTarget, int timeoutMs) {
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        if (target == null) return errorJson("包名不能为空或格式错误");
        Context app = context.getApplicationContext();

        if (!target.explicitProcess && target.userId < 0) {
            java.util.List<FridaEndpointRegistry.EndpointState> active =
                    FridaEndpointRegistry.activeStatesForPackage(app, target.pkg);
            if (active.isEmpty()) {
                // Host may have restarted recently: poke all known processes and verify via Root.
                FridaEndpointRegistry.sendRebindPoke(app, target.pkg, null);
                java.util.LinkedHashMap<String, FridaEndpointRegistry.EndpointState> verified =
                        new java.util.LinkedHashMap<>();
                for (FridaEndpointRegistry.EndpointState st
                        : FridaEndpointRegistry.listStatesForPackage(app, target.pkg)) {
                    String k = st.processName + "|" + st.userId;
                    if (verified.containsKey(k)) continue;
                    if (FridaEndpointRegistry.isAliveChecked(app, st.pkg, st.processName, st.userId)
                            && FridaEndpointRegistry.isEndpointAlive(st)) {
                        verified.put(k, st);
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
            if (hasNonMain || active.size() > 1) {
                JSONObject merged = new JSONObject();
                JSONArray results = new JSONArray();
                boolean allOk = true;
                StringBuilder errs = new StringBuilder();
                try {
                    for (FridaEndpointRegistry.EndpointState st : active) {
                        FridaProtocol.Target sub = new FridaProtocol.Target(
                                target.pkg, st.processName, !st.processName.equals(target.pkg), st.userId);
                        String resp = reloadSingle(app, ownerScriptId, sub, timeoutMs);
                        boolean ok = false;
                        try {
                            JSONObject ro = new JSONObject(resp);
                            ok = ro.optBoolean("ok", false);
                            if (!ok && ro.has("error")) {
                                if (errs.length() > 0) errs.append("; ");
                                errs.append(st.processName).append('@').append(st.userId)
                                        .append(": ").append(ro.optString("error", "重载失败"));
                            }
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
                    if (!allOk && errs.length() > 0) merged.put("error", errs.toString());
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
        return normalizeReloadResponse(
                callInternal(app, callerOwner, target, "__reload", args.toString(), timeoutMs, true));
    }

    /**
     * Collapses any per-owner failure inside {@code result.results} into top-level {@code ok: false}
     * + {@code error} so UI, REST API, and multi-process reloads always report accurate status.
     */
    static String normalizeReloadResponse(String resp) {
        try {
            JSONObject o = new JSONObject(resp);
            if (!o.optBoolean("ok", false)) return resp;
            JSONObject res = o.optJSONObject("result");
            JSONArray results = res == null ? null : res.optJSONArray("results");
            if (results == null) return resp;
            boolean allOk = true;
            StringBuilder errs = new StringBuilder();
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.optJSONObject(i);
                if (item == null) continue;
                if (item.has("ok") && !item.optBoolean("ok", true)) {
                    allOk = false;
                    if (errs.length() > 0) errs.append("; ");
                    String owner = item.optString("owner", "");
                    if (!owner.isEmpty()) errs.append(owner).append(": ");
                    errs.append(item.optString("error", "加载失败"));
                }
            }
            if (!allOk) {
                o.put("ok", false);
                o.put("error", errs.length() > 0 ? errs.toString() : "热重载失败");
            }
            return o.toString();
        } catch (Throwable t) {
            return resp;
        }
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

        if (FridaCallbackDispatcher.isEndpointBlockedInSyncCallback(
                target.pkg, target.processName, target.userId)) {
            return errorJson("检测到同步重入死锁：目标进程 [" + target.processName
                    + "] 正阻塞在 sx.callSync 等待宿主回调返回，无法反向调用 api.frida.call(\"" + target.processName
                    + "\")；请将目标 App 侧改为异步 sx.call");
        }

        if (!skipOwnerCheck && !FridaStore.hasOwnerScript(app, ownerScriptId, target.pkg)) {
            return errorJson("当前脚本未配置 " + target.pkg + " 的 Frida 扩展脚本");
        }

        String normalizedArgs;
        try {
            normalizedArgs = (argsJson == null || argsJson.trim().isEmpty())
                    ? "[]" : new JSONArray(argsJson.trim()).toString();
        } catch (Throwable t) {
            return errorJson("argsJson 必须是 JSON 数组，例如 \"[1,\\\"abc\\\"]\"");
        }

        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(200, Math.min(120_000, timeoutMs));
        FridaEndpointRegistry.ResolvedEndpoint ep = FridaEndpointRegistry.getTargetEndpoint(
                app, target.pkg, target.processName, target.userId);
        if (ep == null) {
            ep = FridaEndpointRegistry.pokeAndAwaitTargetEndpoint(
                    app, target.pkg, target.processName, target.userId,
                    Math.min(REBIND_WAIT_MS, timeout));
        }
        if (ep == null) {
            return errorJson("目标进程 [" + target.processName + "] 未注入或未运行：请先启动目标 App（可调用 api.app.start），"
                    + "并确认已在 LSPosed/Vector 中把 " + target.pkg + " 加入 ShortcutX 作用域；首次配置脚本后需重启目标 App");
        }

        String id = newId();
        Pending pending = new Pending(target.pkg, target.processName, ep.userId);
        PENDING.put(id, pending);
        try {
            JSONObject cmdFrame = new JSONObject();
            cmdFrame.put("type", "cmd");
            cmdFrame.put("id", id);
            cmdFrame.put("owner", ownerScriptId);
            cmdFrame.put("method", method);
            cmdFrame.put("argsJson", normalizedArgs);

            boolean big = normalizedArgs.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
            if (!FridaBinderChannel.sendTargetFrameDirect(
                    ep.binder, target.pkg, target.processName, cmdFrame, big ? "argsJson" : null)) {
                return errorJson("向目标进程 [" + target.processName + "] 发送 Binder 调用帧失败（进程可能已退出或重启）");
            }

            pending.resultLatch.await(timeout, TimeUnit.MILLISECONDS);
            String resp = pending.result.get();
            if (resp != null) return resp;

            if (pending.acked.get()) {
                return errorJson("目标进程 [" + target.processName + "] 已受理调用但 " + timeout
                        + "ms 内未返回结果（处理函数耗时过长，或执行途中被系统冻结）");
            }
            return errorJson("目标进程 [" + target.processName + "] " + timeout
                    + "ms 内未响应 ACK（可能已被 HyperOS 冻结或 JS 事件循环阻塞；请在调用前使用 api.app.acquireKeepAlive 保活）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorJson("调用被中断");
        } catch (Throwable t) {
            return errorJson("构造或发送调用失败: " + t.getMessage());
        } finally {
            PENDING.remove(id);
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
