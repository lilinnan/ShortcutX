package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.ui.JsEditorLanguage;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tiny localhost HTTP API (127.0.0.1:18765) so an external AI / PC tool can manage and run
 * ShortcutX scripts. Reach it from a PC with {@code adb forward tcp:18765 tcp:18765}.
 *
 * Endpoints:
 *   GET    /api/ping
 *   GET    /api/docs[?full=1]
 *   GET    /api/templates
 *   GET    /api/scripts
 *   POST   /api/scripts            {name?, description?, code, id?}
 *   GET    /api/scripts/{id}
 *   PUT    /api/scripts/{id}       {name?, description?, code?}
 *   DELETE /api/scripts/{id}
 *   POST   /api/scripts/{id}/run   {triggerAction?, foregroundApp?, isScreenLocked?}
 *   POST   /api/run                {code, triggerAction?, foregroundApp?, isScreenLocked?}
 *   GET    /api/logs[?limit=50]
 *   DELETE /api/logs
 */
public final class ApiServer {

    private static final String TAG = "ShortcutX-ApiServer";
    public static final int PORT = 18765;
    public static final String PREF = "shortcutx_api";
    public static final String KEY_TOKEN = "token";
    public static final String KEY_ENABLED = "enabled";

    private static ApiServer sInstance;

    private final Context mContext;
    private final ExecutorService mExecutor = Executors.newCachedThreadPool();
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;
    private volatile boolean mRunning = false;

    private ApiServer(Context context) {
        mContext = context.getApplicationContext();
    }

    // ---------------------------------------------------------------------
    // Preferences
    // ---------------------------------------------------------------------

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** Optional access token; empty means no auth (localhost only). */
    public static String getToken(Context context) {
        String t = prefs(context).getString(KEY_TOKEN, "");
        return t == null ? "" : t.trim();
    }

    public static void setToken(Context context, String token) {
        prefs(context).edit().putString(KEY_TOKEN, token == null ? "" : token.trim()).apply();
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    public static synchronized boolean isRunning() {
        return sInstance != null && sInstance.mRunning;
    }

    /** Starts the server if not already running. Returns the port, or -1 on failure. */
    public static synchronized int start(Context context) {
        if (sInstance != null && sInstance.mRunning) return PORT;
        ApiServer server = new ApiServer(context);
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
            server.mServerSocket = ss;
            server.mRunning = true;
            server.mAcceptThread = new Thread(server::acceptLoop, "shortcutx-api-accept");
            server.mAcceptThread.setDaemon(true);
            server.mAcceptThread.start();
            sInstance = server;
            Log.i(TAG, "API server listening on 127.0.0.1:" + PORT);
            return PORT;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start API server", t);
            return -1;
        }
    }

    public static synchronized void stop() {
        ApiServer server = sInstance;
        sInstance = null;
        if (server == null) return;
        server.mRunning = false;
        try {
            if (server.mServerSocket != null) server.mServerSocket.close();
        } catch (Throwable ignored) {
        }
        try {
            server.mExecutor.shutdownNow();
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "API server stopped");
    }

    private void acceptLoop() {
        while (mRunning) {
            try {
                final Socket socket = mServerSocket.accept();
                mExecutor.execute(() -> handleConnection(socket));
            } catch (Throwable t) {
                if (mRunning) Log.w(TAG, "accept loop error: " + t.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------------
    // HTTP handling
    // ---------------------------------------------------------------------

    private static final class Request {
        String method;
        String path;
        final Map<String, String> query = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];

        JSONObject jsonBody() {
            if (body.length == 0) return new JSONObject();
            try {
                return new JSONObject(new String(body, StandardCharsets.UTF_8));
            } catch (Exception e) {
                return null;
            }
        }

        String query(String key, String def) {
            String v = query.get(key);
            return v == null ? def : v;
        }
    }

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, error("无效的请求行"));
                return;
            }
            Request req = new Request();
            req.method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            int qIdx = target.indexOf('?');
            if (qIdx >= 0) {
                req.path = target.substring(0, qIdx);
                parseQuery(target.substring(qIdx + 1), req.query);
            } else {
                req.path = target;
            }
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    req.headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                            line.substring(idx + 1).trim());
                }
            }
            String cl = req.headers.get("content-length");
            if (cl != null) {
                try {
                    int len = Integer.parseInt(cl.trim());
                    if (len > 0 && len <= 8 * 1024 * 1024) {
                        byte[] body = new byte[len];
                        int off = 0;
                        while (off < len) {
                            int n = in.read(body, off, len - off);
                            if (n < 0) break;
                            off += n;
                        }
                        req.body = body;
                    }
                } catch (Throwable ignored) {
                }
            }

            // Optional token auth
            String token = getToken(mContext);
            if (!token.isEmpty()) {
                String got = req.headers.get("x-shortcutx-token");
                if (got == null) got = req.query("token", "");
                if (!token.equals(got)) {
                    writeJson(out, 401, error("未授权：请求头 X-ShortcutX-Token 或 ?token= 不正确"));
                    return;
                }
            }

            writeJson(out, 200, route(req));
        } catch (Throwable t) {
            Log.e(TAG, "handleConnection error", t);
            try {
                OutputStream out = socket.getOutputStream();
                writeJson(out, 500, error("服务器内部错误: " + t.getMessage()));
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private JSONObject route(Request req) throws Exception {
        String path = req.path;
        if (path == null) path = "/";
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        String method = req.method;

        if ("GET".equals(method) && "/api/ping".equals(path)) {
            JSONObject o = ok();
            o.put("app", "ShortcutX");
            o.put("version", "0.23.0");
            o.put("port", PORT);
            o.put("api", 1);
            o.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()));
            o.put("scripts", ScriptStore.getAll(mContext).size());
            return o;
        }

        if ("GET".equals(method) && "/api/docs".equals(path)) {
            boolean full = "1".equals(req.query("full", "0")) || "true".equalsIgnoreCase(req.query("full", ""));
            JSONObject o = ok();
            o.put("full", full);
            o.put("docs", full ? JsEditorLanguage.buildAllApiDocs() : JsEditorLanguage.buildAiApiDocs());
            o.put("uiSpec", JsEditorLanguage.buildUiCheatsheet());
            o.put("constraints", "Rhino 1.7.15 ES6 解释模式：必须定义 function main(ctx){}；可选定义 function settings(ctx){}（在脚本菜单「脚本设置」中调用，用于配置当前脚本自己的偏好）；已移除 init(ctx)。"
                    + "不要使用 async/await、可选链 ?.、空值合并 ??、console.log、setTimeout；如需延时用 api.sleep(ms)。"
                    + "API 已全面模块化为命名空间子对象（已移除旧版扁平顶层方法）："
                    + "顶层仅保留 api.log / api.toast / api.sleep / api.sleepUntil / api.getScriptId；"
                    + "其余按领域归属到 13 个子对象：api.ui（声明式弹窗引擎）、api.app（应用控制/分享/HyperOS省电与保活）、api.screen（截屏/输入/图片）、api.net（HTTP/上传/网络）、api.ai（大模型）、api.store（脚本独立KV存储）、api.fs（文件）、api.clipboard（剪贴板）、api.device（硬件/开关/通知/设置）、api.media（音频/音量/TTS）、api.shell（Root Shell）、api.frida（Frida注入）、api.util（时间/编解码/哈希/正则）。"
                    + "所有返回结构化数据的 API（api.ui.*、api.app.list/getPowerPolicy/noRestrictList/acquireKeepAlive、api.screen.size/imageSize、api.device.battery/memory、api.net.parseUrl、api.store.keys、api.fs.list、api.frida.*）均直接返回原生 JS 对象/数组，无需 JSON.parse；api.net.post/upload 的 body/headers/formFields 与 api.frida.call 的 args 也直接支持原生 JS 对象/数组。"
                    + "每个脚本独立存储于 files/<scriptId>/{script.js, meta.json, prefs.xml, internal.xml, frida_<pkg>.js}：api.store.get/set/remove/clear/keys 隔离在 prefs.xml，internal.xml 仅框架内部使用（脚本不可访问）。"
                    + "api.* 返回值已是原生 JS 类型（字符串即 string）；不要把字符串再 JSON.stringify（会二次转义）；解析模型返回的 JSON 前先 String(x).trim() 并去掉 ``` 代码块标记。"
                    + "脚本也可被加入系统分享面板（「用 ShortcutX 脚本处理」）：此时 triggerAction 为 share，ctx 提供 sharedText / sharedMime / sharedFiles；开启 1 个直达该脚本，开启多个则弹出仅含已开启脚本的选择列表。");
            o.put("ctx", "ctx 字段：triggerAction（快捷键 action；系统分享面板触发时为 \"share\"）、functionId、isScreenLocked（布尔）、foregroundApp；分享触发时另有 sharedText（分享进来的文本，String）、sharedMime（如 text/plain、image/png）、sharedFiles（分享的图片/文件已复制到 App 缓存的本地绝对路径数组，JS Array<string>）。");
            o.put("fridaEndpoints", "每个脚本独立隔离的双向 Frida 扩展 REST API（存储于 files/{id}/frida_{pkg}.js，支持正向 RPC、反向回调与免重启热重载）："
                    + "GET /api/scripts/{id}/frida（列表与状态）；"
                    + "GET /api/scripts/{id}/frida/{pkg}（读取代码）；"
                    + "PUT /api/scripts/{id}/frida/{pkg}（保存代码 {code, reload?}）；"
                    + "DELETE /api/scripts/{id}/frida/{pkg}（删除扩展及令牌）；"
                    + "POST /api/scripts/{id}/frida/{pkg}/reload（免重启热重载目标 App 内脚本 {timeoutMs?}）；"
                    + "POST /api/scripts/{id}/frida/{pkg}/call（正向调用目标 App {method, args?, timeoutMs?}）；"
                    + "POST /api/scripts/{id}/frida/{pkg}/callback（模拟目标 App 反向回调调试 {action, mode?, args?}）。");
            return o;
        }

        if ("GET".equals(method) && "/api/templates".equals(path)) {
            JSONArray arr = new JSONArray();
            for (ScriptItem t : ScriptStore.getTemplates(mContext)) {
                arr.put(scriptJson(t));
            }
            JSONObject o = ok();
            o.put("templates", arr);
            return o;
        }

        if ("GET".equals(method) && "/api/scripts".equals(path)) {
            JSONArray arr = new JSONArray();
            for (ScriptItem s : ScriptStore.getAll(mContext)) arr.put(scriptJson(s));
            JSONObject o = ok();
            o.put("count", arr.length());
            o.put("scripts", arr);
            return o;
        }

        if ("POST".equals(method) && "/api/scripts".equals(path)) {
            JSONObject body = req.jsonBody();
            if (body == null) return error("请求体必须是 JSON 对象");
            String code = body.optString("code", "");
            if (code.trim().isEmpty()) return error("缺少 code 字段");
            String id = body.optString("id", "").trim();
            if (!id.isEmpty()) {
                id = ScriptStore.normalizeId(id);
                if (ScriptStore.findById(mContext, id) != null && !body.optBoolean("overwrite", false)) {
                    JSONObject e = error("脚本 ID 已存在: " + id + "（可改用 PUT /api/scripts/" + id + " 或传 overwrite:true）");
                    e.put("code", 409);
                    return e;
                }
            } else {
                id = ScriptStore.newGeneratedId();
            }
            String fallbackName = body.optString("name", id);
            String[] meta = ScriptStore.parseHeaderMeta(code, fallbackName);
            String name = body.has("name") ? body.optString("name", meta[0]) : meta[0];
            String desc = body.has("description") ? body.optString("description", meta[1]) : meta[1];
            ScriptItem item = new ScriptItem(id, name, desc, code, false, "");
            ScriptStore.upsert(mContext, item);
            JSONObject o = ok();
            o.put("id", id);
            o.put("script", scriptJson(ScriptStore.findById(mContext, id)));
            return o;
        }

        if (path.startsWith("/api/scripts/")) {
            String rest = path.substring("/api/scripts/".length());
            if (rest.isEmpty()) return error("缺少脚本 ID");
            int slash = rest.indexOf('/');
            String rawId = slash >= 0 ? rest.substring(0, slash) : rest;
            String action = slash >= 0 ? rest.substring(slash + 1) : "";
            String id = decode(rawId);
            ScriptItem existing = ScriptStore.findById(mContext, id);
            if (existing == null) existing = ScriptStore.findById(mContext, ScriptStore.normalizeId(id));
            if (existing == null) {
                JSONObject e = error("未找到脚本: " + id);
                e.put("code", 404);
                return e;
            }

            if (slash < 0 && "GET".equals(method)) {
                JSONObject o = ok();
                o.put("script", scriptJson(existing));
                return o;
            }
            if (slash < 0 && "PUT".equals(method)) {
                JSONObject body = req.jsonBody();
                if (body == null) return error("请求体必须是 JSON 对象");
                String code = body.has("code") ? body.optString("code", existing.code) : existing.code;
                String[] meta = ScriptStore.parseHeaderMeta(code, existing.name);
                String name = body.has("name") ? body.optString("name", existing.name)
                        : (body.has("code") ? meta[0] : existing.name);
                String desc = body.has("description") ? body.optString("description", existing.description)
                        : (body.has("code") ? meta[1] : existing.description);
                ScriptItem updated = new ScriptItem(existing.id, name, desc, code, existing.builtIn,
                        existing.sourceUrl == null ? "" : existing.sourceUrl);
                ScriptStore.upsert(mContext, updated);
                JSONObject o = ok();
                o.put("id", existing.id);
                o.put("script", scriptJson(ScriptStore.findById(mContext, existing.id)));
                return o;
            }
            if (slash < 0 && "DELETE".equals(method)) {
                int cleared = ScriptStore.delete(mContext, existing.id);
                JSONObject o = ok();
                o.put("deleted", existing.id);
                o.put("clearedBindings", cleared);
                return o;
            }
            if ("POST".equals(method) && "run".equals(action)) {
                JSONObject body = req.jsonBody();
                if (body == null) body = new JSONObject();
                String trigger = body.optString("triggerAction", "api_test");
                String fg = body.optString("foregroundApp", "");
                boolean locked = body.optBoolean("isScreenLocked", false);
                ScriptEngine.RunResult r = ScriptEngine.executeSync(mContext, trigger, existing.id, locked, fg);
                JSONObject o = ok();
                o.put("scriptId", existing.id);
                o.put("result", resultJson(r));
                return o;
            }
            if ("frida".equals(action) && "GET".equals(method)) {
                JSONObject o = new JSONObject(FridaHub.listJson(mContext, existing.id));
                o.put("scriptId", existing.id);
                return o;
            }
            if (action.startsWith("frida/")) {
                String sub = action.substring("frida/".length());
                int subSlash = sub.indexOf('/');
                String pkg = decode(subSlash >= 0 ? sub.substring(0, subSlash) : sub).trim();
                String subAction = subSlash >= 0 ? sub.substring(subSlash + 1) : "";
                if (pkg.isEmpty()) return error("缺少目标 App 包名");
                if (subAction.isEmpty() && "GET".equals(method)) {
                    String code = com.lilinnan.shortcutx.frida.FridaStore.getScriptForOwner(mContext, existing.id, pkg);
                    JSONObject o = ok();
                    o.put("scriptId", existing.id);
                    o.put("pkg", pkg);
                    o.put("configured", code != null);
                    o.put("code", code == null ? "" : code);
                    return o;
                }
                if (subAction.isEmpty() && "PUT".equals(method)) {
                    JSONObject body = req.jsonBody();
                    if (body == null) return error("请求体必须是 JSON 对象");
                    String code = body.has("code") ? body.optString("code", "") : body.optString("script", "");
                    try {
                        com.lilinnan.shortcutx.frida.FridaStore.setScriptForOwner(mContext, existing.id, pkg, code);
                    } catch (IllegalArgumentException iae) {
                        JSONObject e = error(iae.getMessage());
                        e.put("code", 400);
                        return e;
                    }
                    JSONObject o = ok();
                    o.put("scriptId", existing.id);
                    o.put("pkg", pkg);
                    o.put("saved", true);
                    if (body.optBoolean("reload", false)) {
                        String reloadResp = FridaHub.reload(mContext, existing.id, pkg, body.optInt("timeoutMs", 5000));
                        o.put("reload", new JSONObject(reloadResp));
                    } else {
                        o.put("hint", "已保存；可调用 POST .../reload 热重载或重启目标 App 生效");
                    }
                    return o;
                }
                if (subAction.isEmpty() && "DELETE".equals(method)) {
                    boolean removed = com.lilinnan.shortcutx.frida.FridaStore.removeScriptForOwner(mContext, existing.id, pkg);
                    JSONObject o = ok();
                    o.put("scriptId", existing.id);
                    o.put("pkg", pkg);
                    o.put("removed", removed);
                    return o;
                }
                if ("reload".equals(subAction) && "POST".equals(method)) {
                    JSONObject body = req.jsonBody();
                    int timeoutMs = body != null ? body.optInt("timeoutMs", 5000) : 5000;
                    String rawResp = FridaHub.reload(mContext, existing.id, pkg, timeoutMs);
                    JSONObject o = ok();
                    o.put("scriptId", existing.id);
                    o.put("pkg", pkg);
                    o.put("response", new JSONObject(rawResp));
                    return o;
                }
                if ("call".equals(subAction) && "POST".equals(method)) {
                    JSONObject body = req.jsonBody();
                    if (body == null) return error("请求体必须是 JSON 对象");
                    String fnName = body.optString("method", "");
                    String argsJson = !body.isNull("args") ? body.opt("args").toString() : "[]";
                    int timeoutMs = body.optInt("timeoutMs", 0);
                    String rawResp = FridaHub.call(mContext, existing.id, pkg, fnName, argsJson, timeoutMs);
                    JSONObject o = ok();
                    o.put("scriptId", existing.id);
                    o.put("pkg", pkg);
                    o.put("response", new JSONObject(rawResp));
                    return o;
                }
                if ("callback".equals(subAction) && "POST".equals(method)) {
                    JSONObject body = req.jsonBody();
                    if (body == null) return error("请求体必须是 JSON 对象");
                    String cbAction = body.optString("action", "").trim();
                    if (cbAction.isEmpty()) return error("缺少 action 字段");
                    String cbMode = body.optString("mode", "call");
                    String argsJson = !body.isNull("args") ? body.opt("args").toString() : "[]";
                    String rawResp = FridaHub.simulateCallback(mContext, existing.id, pkg, cbAction, cbMode, argsJson);
                    JSONObject o = ok();
                    o.put("scriptId", existing.id);
                    o.put("pkg", pkg);
                    o.put("response", new JSONObject(rawResp));
                    return o;
                }
            }
        }

        if ("POST".equals(method) && "/api/run".equals(path)) {
            JSONObject body = req.jsonBody();
            if (body == null) return error("请求体必须是 JSON 对象");
            String code = body.optString("code", "");
            if (code.trim().isEmpty()) return error("缺少 code 字段");
            String trigger = body.optString("triggerAction", "api_test");
            String fg = body.optString("foregroundApp", "");
            boolean locked = body.optBoolean("isScreenLocked", false);
            ScriptEngine.RunResult r = ScriptEngine.executeAdhocSync(mContext, code, trigger, locked, fg);
            JSONObject o = ok();
            o.put("result", resultJson(r));
            return o;
        }

        if ("GET".equals(method) && "/api/logs".equals(path)) {
            int limit = 50;
            try {
                limit = Integer.parseInt(req.query("limit", "50"));
            } catch (Throwable ignored) {
            }
            if (limit <= 0) limit = 50;
            String filterScriptId = req.query("scriptId", "").trim();
            String filterLevel = req.query("level", "").trim().toLowerCase(Locale.ROOT);

            List<String> logs = ScriptStore.getLogs(mContext);
            JSONArray rawArr = new JSONArray();
            JSONArray itemsArr = new JSONArray();
            java.util.regex.Pattern timePat = java.util.regex.Pattern.compile("^\\[([^\\]]+)\\]\\s*(.*)$");
            java.util.regex.Pattern idPat = java.util.regex.Pattern.compile("(shortcutx_[a-zA-Z0-9_]+)");

            for (int i = 0; i < logs.size() && rawArr.length() < limit; i++) {
                String raw = logs.get(i);
                String time = "";
                String msg = raw;
                java.util.regex.Matcher tm = timePat.matcher(raw);
                if (tm.find()) {
                    time = tm.group(1);
                    msg = tm.group(2);
                }
                String scriptId = "";
                java.util.regex.Matcher im = idPat.matcher(raw);
                if (im.find()) scriptId = im.group(1);

                String level = "info";
                if (raw.contains("异常") || raw.contains("error") || raw.contains("Exception") || raw.contains("失败")) {
                    level = "error";
                } else if (raw.contains("警告") || raw.contains("warn")) {
                    level = "warn";
                }

                if (!filterScriptId.isEmpty() && !filterScriptId.equals(scriptId)) continue;
                if (!filterLevel.isEmpty() && !filterLevel.equals(level)) continue;

                rawArr.put(raw);
                JSONObject item = new JSONObject();
                item.put("time", time);
                item.put("scriptId", scriptId);
                item.put("level", level);
                item.put("message", msg);
                item.put("raw", raw);
                itemsArr.put(item);
            }
            JSONObject o = ok();
            o.put("count", rawArr.length());
            o.put("logs", rawArr);
            o.put("items", itemsArr);
            return o;
        }

        if ("DELETE".equals(method) && "/api/logs".equals(path)) {
            ScriptStore.clearLogs(mContext);
            JSONObject o = ok();
            o.put("cleared", true);
            return o;
        }

        JSONObject e = error("未知接口: " + method + " " + path);
        e.put("code", 404);
        return e;
    }

    // ---------------------------------------------------------------------
    // JSON helpers
    // ---------------------------------------------------------------------

    private static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static JSONObject error(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "" : msg);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject scriptJson(ScriptItem s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", s.id);
        o.put("name", s.name == null ? "" : s.name);
        o.put("description", s.description == null ? "" : s.description);
        o.put("code", s.code == null ? "" : s.code);
        o.put("builtIn", s.builtIn);
        o.put("sourceUrl", s.sourceUrl == null ? "" : s.sourceUrl);
        return o;
    }

    private static JSONObject resultJson(ScriptEngine.RunResult r) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", r.ok);
        o.put("elapsedMs", r.elapsedMs);
        o.put("output", r.output == null ? "" : r.output);
        o.put("error", r.error == null ? "" : r.error);
        o.put("errorLine", r.errorLine);
        return o;
    }

    // ---------------------------------------------------------------------
    // Low-level HTTP helpers
    // ---------------------------------------------------------------------

    private static void writeJson(OutputStream out, int status, JSONObject json) throws IOException {
        int code = status;
        if (json.has("code") && json.optInt("code", 0) >= 400) {
            code = json.optInt("code", status);
        }
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 201: reason = "Created"; break;
            case 400: reason = "Bad Request"; break;
            case 401: reason = "Unauthorized"; break;
            case 404: reason = "Not Found"; break;
            case 409: reason = "Conflict"; break;
            default: reason = code >= 500 ? "Internal Server Error" : "Error"; break;
        }
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 64 * 1024) break;
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void parseQuery(String q, Map<String, String> out) {
        for (String pair : q.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            out.put(decode(k), decode(v));
        }
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }
}
