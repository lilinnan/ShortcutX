package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptStore;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.lilinnan.shortcutx.frida.FridaRuntime;
import com.lilinnan.shortcutx.frida.FridaScriptBuilder;
import com.lilinnan.shortcutx.frida.FridaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * ShortcutX app-process side of the Frida bridge:
 * <ul>
 *   <li>receives {@code FRIDA_REPLY} / {@code FRIDA_EVENT} broadcasts from scripts running
 *       inside target Apps (injected via LSPosed by {@link FridaRuntime}),</li>
 *   <li>sends commands to the target App script over two channels:
 *       (1) fast explicit broadcast {@code FRIDA_CMD}; on HyperOS / Android 14+ broadcasts to
 *       background Apps are blocked (Greezer Denial) or the reply gets blocked, so if no reply
 *       arrives quickly we fall back to (2) the root-written file mailbox
 *       {@code code_cache/shortcutx_frida/cmd.json} → {@code reply_<id>.json},</li>
 *   <li>tracks which injected Apps are alive (in-memory events + {@code alive.json} heartbeat
 *       read through root).</li>
 * </ul>
 */
public final class FridaHub {

    private static final String TAG = "ShortcutX-FridaHub";
    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final long ALIVE_WINDOW_MS = 20_000;

    private static final class Pending {
        final String pkg;
        final String token;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();

        Pending(String pkg, String token) {
            this.pkg = pkg;
            this.token = token;
        }
    }

    private static final class SuResult {
        final int code;
        final String out;

        SuResult(int code, String out) {
            this.code = code;
            this.out = out;
        }
    }

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_SEEN = new ConcurrentHashMap<>();
    private static final Map<String, String> HANDLERS = new ConcurrentHashMap<>();
    private static final Map<String, String> TABLES = new ConcurrentHashMap<>();
    private static boolean sReceiverRegistered = false;
    private static BroadcastReceiver sReceiver;

    private FridaHub() {
    }

    static synchronized void ensureReceiver(final Context context) {
        if (sReceiverRegistered) return;
        final Context app = context.getApplicationContext();
        sReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                try {
                    handleBroadcast(app, intent);
                } catch (Throwable t) {
                    Log.e(TAG, "onReceive error", t);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(FridaScriptBuilder.ACTION_REPLY);
        filter.addAction(FridaScriptBuilder.ACTION_EVENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(sReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(sReceiver, filter);
            }
            sReceiverRegistered = true;
        } catch (Throwable t) {
            Log.e(TAG, "registerReceiver failed", t);
        }
    }

    private static void handleBroadcast(Context app, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        String pkg = intent.getStringExtra("pkg");
        String token = intent.getStringExtra("token");
        if (pkg == null || pkg.isEmpty() || token == null) return;
        String expected = FridaStore.getToken(app, pkg);
        if (expected == null || !expected.equals(token)) {
            Log.w(TAG, "Ignored broadcast with invalid token from " + pkg);
            return;
        }
        if (FridaScriptBuilder.ACTION_REPLY.equals(action)) {
            String id = intent.getStringExtra("id");
            String resp = intent.getStringExtra("resp");
            if (id == null || resp == null) return;
            LAST_SEEN.put(pkg, System.currentTimeMillis());
            Pending p = PENDING.get(id);
            if (p != null && p.pkg.equals(pkg) && p.token.equals(token)) {
                p.result.compareAndSet(null, resp);
                p.latch.countDown();
                try {
                    deleteFileViaRoot(payloadDir(pkg) + "/reply_" + id + ".json");
                } catch (Throwable ignored) {
                }
            }
            return;
        }
        if (FridaScriptBuilder.ACTION_EVENT.equals(action)) {
            String type = intent.getStringExtra("type");
            String data = intent.getStringExtra("data");
            Long prevSeen = LAST_SEEN.get(pkg);
            LAST_SEEN.put(pkg, System.currentTimeMillis());
            if ("hello".equals(type)) {
                String oldHandlers = HANDLERS.get(pkg);
                try {
                    JSONObject obj = new JSONObject(data == null ? "{}" : data);
                    JSONArray handlers = obj.optJSONArray("handlers");
                    HANDLERS.put(pkg, handlers == null ? "[]" : handlers.toString());
                    JSONObject tables = obj.optJSONObject("tables");
                    if (tables != null) TABLES.put(pkg, tables.toString());
                } catch (Throwable ignored) {
                    HANDLERS.put(pkg, "[]");
                }
                boolean becameAlive = prevSeen == null || (System.currentTimeMillis() - prevSeen) > 15_000;
                if (becameAlive || !HANDLERS.get(pkg).equals(oldHandlers)) {
                    ScriptStore.appendLog(app, "Frida 注入脚本已就绪 [" + pkg + "]");
                }
            } else if ("notify".equals(type)) {
                final String text = data == null ? "" : data;
                ScriptStore.appendLog(app, "Frida 通知 [" + pkg + "]: " + text);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        Toast.makeText(app, "Frida[" + pkg + "]: " + text, Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                });
            } else if ("log".equals(type)) {
                ScriptStore.appendLog(app, "Frida [" + pkg + "]: " + (data == null ? "" : data));
            }
        }
    }

    /** Sends one command to the injected script in pkg and waits for its JSON reply. */
    public static String call(Context context, String pkg, String method, String argsJson, int timeoutMs) {
        return call(context, null, pkg, method, argsJson, timeoutMs);
    }

    /** Scoped variant: verifies that {@code ownerScriptId} owns a Frida token for {@code pkg}. */
    public static String call(Context context, String ownerScriptId, String pkg, String method, String argsJson, int timeoutMs) {
        if (pkg == null || pkg.trim().isEmpty()) return errorJson("包名不能为空");
        if (method == null || method.trim().isEmpty()) return errorJson("处理函数名不能为空");
        pkg = pkg.trim();
        final Context app = context.getApplicationContext();
        ensureReceiver(app);
        String token = (ownerScriptId != null && !ownerScriptId.isEmpty())
                ? FridaStore.getOwnerToken(app, ownerScriptId, pkg)
                : FridaStore.getToken(app, pkg);
        if (token == null) {
            return errorJson("当前脚本未配置 " + pkg + " 的 Frida 扩展脚本");
        }
        String normalizedArgs;
        try {
            normalizedArgs = (argsJson == null || argsJson.trim().isEmpty())
                    ? "[]" : new JSONArray(argsJson.trim()).toString();
        } catch (Throwable t) {
            return errorJson("argsJson 必须是 JSON 数组，例如 \"[1,\\\"abc\\\"]\"");
        }
        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(200, Math.min(60000, timeoutMs));
        String id = newId();
        Pending pending = new Pending(pkg, token);
        PENDING.put(id, pending);
        final long start = System.currentTimeMillis();
        final long deadline = start + timeout;
        try {
            // Fast path: explicit broadcast (works while the target App is in the foreground).
            try {
                Intent cmd = new Intent(FridaScriptBuilder.ACTION_CMD);
                cmd.setPackage(pkg);
                cmd.putExtra("token", token);
                cmd.putExtra("pkg", pkg);
                cmd.putExtra("id", id);
                cmd.putExtra("owner", ownerScriptId == null ? "" : ownerScriptId);
                cmd.putExtra("method", method.trim());
                cmd.putExtra("args", normalizedArgs);
                app.sendBroadcast(cmd);
            } catch (Throwable t) {
                Log.w(TAG, "sendBroadcast failed: " + t.getMessage());
            }
            boolean got = pending.latch.await(Math.min(180, Math.max(1, deadline - System.currentTimeMillis())),
                    TimeUnit.MILLISECONDS);
            String resp = got ? pending.result.get() : null;
            if (resp != null) return resp;

            // Fallback: root-written file mailbox (HyperOS Greezer blocks broadcasts to background Apps).
            String dir = payloadDir(pkg);
            String replyPath = dir + "/reply_" + id + ".json";
            boolean cmdWritten = writeCmdFileViaRoot(dir, id, token, ownerScriptId, method.trim(), normalizedArgs);
            while (System.currentTimeMillis() < deadline) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                if (pending.latch.await(Math.min(80, remaining), TimeUnit.MILLISECONDS)) {
                    resp = pending.result.get();
                    if (resp != null) return resp;
                }
                if (cmdWritten) {
                    String fileResp = readTextViaRoot(replyPath);
                    if (fileResp != null && !fileResp.isEmpty()) {
                        deleteFileViaRoot(replyPath);
                        return fileResp.trim();
                    }
                }
            }
            String hint;
            if (!cmdWritten) {
                hint = "目标 App 未注入或未运行：请先启动目标 App（可调用 api.app.start），并确认已在 LSPosed/Vector 中把 "
                        + pkg + " 加入 ShortcutX 作用域；首次配置或修改脚本后需重启目标 App";
            } else if (isAliveChecked(app, pkg)) {
                hint = "目标 App 已注入但 " + timeout + "ms 内未返回结果（处理函数可能耗时过长，或被系统冻结）";
            } else {
                hint = "目标 App 无响应：请确认目标 App 仍在运行（可调用 api.app.start 重新拉起），且已加入 ShortcutX 作用域";
            }
            return errorJson(hint);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorJson("调用被中断");
        } finally {
            PENDING.remove(id);
        }
    }

    private static String payloadDir(String pkg) {
        return FridaScriptBuilder.payloadDir(pkg);
    }

    // ---------------------------------------------------------------------
    // Root file mailbox
    // ---------------------------------------------------------------------

    private static boolean writeCmdFileViaRoot(String dir, String id, String token, String owner, String method, String argsJson) {
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("id", id);
            cmd.put("token", token);
            cmd.put("owner", owner == null ? "" : owner);
            cmd.put("method", method);
            cmd.put("argsJson", argsJson);
            byte[] payload = cmd.toString().getBytes(StandardCharsets.UTF_8);
            String d = shQuote(dir);
            String tmp = shQuote(dir + "/cmd.json.tmp");
            String dst = shQuote(dir + "/cmd.json");
            // Never create the payload dir as root: it must stay owned by the target App.
            String shell = "[ -d " + d + " ] && cat > " + tmp + " && chmod 644 " + tmp + " && mv -f " + tmp + " " + dst;
            SuResult r = su(shell, payload);
            if (r.code != 0) Log.w(TAG, "writeCmdFileViaRoot rc=" + r.code + " out=" + r.out);
            return r.code == 0;
        } catch (Throwable t) {
            Log.w(TAG, "writeCmdFileViaRoot failed: " + t.getMessage());
            return false;
        }
    }

    private static String readTextViaRoot(String path) {
        SuResult r = su("cat " + shQuote(path) + " 2>/dev/null", null);
        if (r.code != 0 || r.out.isEmpty()) return null;
        return r.out;
    }

    private static void deleteFileViaRoot(String path) {
        su("rm -f " + shQuote(path), null);
    }

    private static SuResult su(String cmd, byte[] stdin) {
        // Android isolates each App's mount namespace, hiding other Apps' data dirs even from
        // root launched inside the App. "--mount-master" (Magisk / KernelSU) runs the shell in
        // the global mount namespace so the target App's code_cache is visible.
        SuResult r = execSu(new String[]{"su", "--mount-master", "-c", cmd}, stdin);
        if (r.code != 0 && (r.out.contains("unknown option") || r.out.contains("invalid option")
                || r.out.contains("Usage:") || r.out.contains("usage:"))) {
            r = execSu(new String[]{"su", "-c", cmd}, stdin);
        }
        return r;
    }

    private static SuResult execSu(String[] argv, byte[] stdin) {
        Process p = null;
        try {
            p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            try (OutputStream os = p.getOutputStream()) {
                if (stdin != null && stdin.length > 0) {
                    os.write(stdin);
                    os.flush();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            int code = p.waitFor();
            return new SuResult(code, new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new SuResult(-1, "");
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String shQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\\''")) + "'";
    }

    // ---------------------------------------------------------------------
    // Liveness
    // ---------------------------------------------------------------------

    /** Memory-only liveness (safe to call from UI thread). */
    static boolean isAlive(Context context, String pkg) {
        Long ts = LAST_SEEN.get(pkg);
        return ts != null && (System.currentTimeMillis() - ts) < ALIVE_WINDOW_MS;
    }

    /** Liveness check combining process existence (pidof), heartbeat memory cache, and alive.json (may run su; call off UI thread). */
    static boolean isAliveChecked(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        SuResult pr = su("pidof " + shQuote(pkg.trim()), null);
        if (pr.code != 0 || pr.out == null || pr.out.trim().isEmpty()) {
            LAST_SEEN.remove(pkg);
            return false;
        }
        if (isAlive(context, pkg)) return true;
        JSONObject alive = readAliveFile(pkg);
        if (alive == null) return false;
        long ts = alive.optLong("ts", 0);
        boolean ok = ts > 0 && (System.currentTimeMillis() - ts) < ALIVE_WINDOW_MS;
        if (ok) {
            LAST_SEEN.put(pkg, ts);
            JSONArray handlers = alive.optJSONArray("handlers");
            if (handlers != null) HANDLERS.put(pkg, handlers.toString());
            JSONObject tables = alive.optJSONObject("tables");
            if (tables != null) TABLES.put(pkg, tables.toString());
        }
        return ok;
    }

    private static JSONObject readAliveFile(String pkg) {
        try {
            String txt = readTextViaRoot(payloadDir(pkg) + "/alive.json");
            if (txt == null) return null;
            return new JSONObject(txt.trim());
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Status / info JSON
    // ---------------------------------------------------------------------

    public static String statusJson(Context context, String pkg) {
        return statusJson(context, null, pkg);
    }

    public static String statusJson(Context context, String ownerScriptId, String pkg) {
        JSONObject out = new JSONObject();
        try {
            String script;
            long updatedAt;
            if (ownerScriptId != null && !ownerScriptId.isEmpty()) {
                script = FridaStore.getScriptForOwner(context, ownerScriptId, pkg);
                java.io.File extFile = FridaStore.getOwnerScriptFile(context, ownerScriptId, pkg);
                updatedAt = (extFile != null && extFile.exists()) ? extFile.lastModified() : 0;
            } else {
                script = FridaStore.getScript(context, pkg);
                updatedAt = FridaStore.getUpdatedAt(context, pkg);
            }
            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("configured", script != null);
            out.put("scriptLength", script == null ? 0 : script.length());
            out.put("updatedAt", updatedAt);
            boolean alive = isAliveChecked(context, pkg);
            Long ts = LAST_SEEN.get(pkg);
            out.put("alive", alive);
            out.put("lastSeenAgoMs", ts == null ? -1 : Math.max(0, System.currentTimeMillis() - ts));
            String handlers = HANDLERS.get(pkg);
            String tables = TABLES.get(pkg);
            out.put("handlers", handlersForOwner(handlers, tables, ownerScriptId));
            if (!alive) {
                out.put("hint", "启动目标 App 后注入脚本才会就绪；请确认已在 LSPosed/Vector 中把 " + pkg + " 加入 ShortcutX 作用域");
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private static JSONArray handlersForOwner(String handlersRaw, String tablesRaw, String ownerScriptId) {
        JSONArray result = new JSONArray();
        try {
            if (handlersRaw != null) {
                JSONArray base = new JSONArray(handlersRaw);
                for (int i = 0; i < base.length(); i++) {
                    result.put(base.optString(i, ""));
                }
            }
            if (ownerScriptId != null && !ownerScriptId.isEmpty() && tablesRaw != null) {
                JSONObject tables = new JSONObject(tablesRaw);
                JSONArray own = tables.optJSONArray(ownerScriptId);
                if (own != null) {
                    for (int i = 0; i < own.length(); i++) {
                        result.put(own.optString(i, ""));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    public static String listJson(Context context) {
        return listJson(context, null);
    }

    public static String listJson(Context context, String ownerScriptId) {
        JSONObject out = new JSONObject();
        try {
            JSONArray packages = (ownerScriptId != null && !ownerScriptId.isEmpty())
                    ? FridaStore.listPackagesForOwner(context, ownerScriptId)
                    : FridaStore.listPackages(context);
            for (int i = 0; i < packages.length(); i++) {
                JSONObject p = packages.getJSONObject(i);
                String pkg = p.getString("pkg");
                boolean alive = isAliveChecked(context, pkg);
                p.put("alive", alive);
                Long ts = LAST_SEEN.get(pkg);
                p.put("lastSeenAgoMs", ts == null ? -1 : Math.max(0, System.currentTimeMillis() - ts));
                String handlers = HANDLERS.get(pkg);
                String tables = TABLES.get(pkg);
                if (handlers != null || tables != null) {
                    p.put("handlers", handlersForOwner(handlers, tables, ownerScriptId));
                }
            }
            out.put("ok", true);
            out.put("count", packages.length());
            out.put("apps", packages);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    public static String checkJson(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
            out.put("abi", abi);
            out.put("arm64", "arm64-v8a".equals(abi));
            long size = -1;
            boolean bridgeAsset = false;
            try (ZipFile zip = new ZipFile(context.getApplicationInfo().sourceDir)) {
                ZipEntry e = zip.getEntry(FridaRuntime.GADGET_APK_ENTRY);
                size = e == null ? -1 : e.getSize();
            }
            try {
                context.getAssets().open("frida_java_bridge.js").close();
                bridgeAsset = true;
            } catch (IOException ignored) {
            }
            out.put("gadgetSize", size);
            out.put("gadgetReady", size > 0);
            out.put("javaBridgeAsset", bridgeAsset);
            out.put("configured", FridaStore.listPackages(context).length());
            out.put("injectedProcesses", LAST_SEEN.size());
            out.put("note", "需要 LSPosed/Vector 作用域包含目标 App；目标 App 启动时由 FridaRuntime 在进程内加载 libfrida-gadget.so 执行注入脚本");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private static String errorJson(String msg) {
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
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
