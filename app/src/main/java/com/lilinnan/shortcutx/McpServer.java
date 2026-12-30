package com.lilinnan.shortcutx;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.lilinnan.shortcutx.api.ApiDocRegistry;
import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.DialogManager;
import com.lilinnan.shortcutx.frida.FridaStore;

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
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Localhost Model Context Protocol (MCP) Streamable HTTP server ({@code http://127.0.0.1:18765/mcp}).
 *
 * <p>Replaces the legacy custom REST API with standard JSON-RPC 2.0 MCP (protocol {@code 2025-03-26} /
 * {@code 2024-11-05} compatible), protected by an auto-generated Bearer Token so local third-party
 * apps cannot hijack Root script execution.</p>
 *
 * <p>Start from PC &amp; retrieve ready-to-use MCP client configuration JSON in one command:</p>
 * <pre>
 * adb forward tcp:18765 tcp:18765 &amp;&amp; adb shell content call --uri content://com.lilinnan.shortcutx.provider --method start_mcp
 * </pre>
 */
public final class McpServer {

    private static final String TAG = "ShortcutX-MCP";
    public static final int PORT = 18765;
    public static final String ENDPOINT_PATH = "/mcp";
    public static final String PROTOCOL_VERSION = "2025-03-26";
    public static final String SERVER_NAME = "shortcutx";
    public static final String SERVER_VERSION = "1.0.0";

    private static final String PREF = "shortcutx_mcp";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_ENABLED = "enabled";
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 120_000;

    private static final SecureRandom RNG = new SecureRandom();
    private static McpServer sInstance;

    private final Context mContext;
    private final ExecutorService mExecutor = new ThreadPoolExecutor(
            2, 16, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "shortcutx-mcp-worker");
                t.setDaemon(true);
                return t;
            }
    );
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;
    private volatile boolean mRunning = false;

    private McpServer(Context context) {
        this.mContext = context.getApplicationContext();
    }

    // =========================================================================
    // Preferences & Client Config Generation
    // =========================================================================

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** Returns the persistent Bearer token, auto-generating a 32-hex-char random token on first access. */
    public static synchronized String getOrCreateToken(Context context) {
        SharedPreferences p = prefs(context);
        String t = p.getString(KEY_TOKEN, "");
        if (t != null && !t.trim().isEmpty()) {
            return t.trim();
        }
        String generated = generateRandomToken();
        p.edit().putString(KEY_TOKEN, generated).apply();
        return generated;
    }

    public static synchronized String regenerateToken(Context context) {
        String generated = generateRandomToken();
        prefs(context).edit().putString(KEY_TOKEN, generated).apply();
        return generated;
    }

    public static synchronized void setToken(Context context, String token) {
        String clean = token == null ? "" : token.trim();
        if (clean.isEmpty()) clean = generateRandomToken();
        prefs(context).edit().putString(KEY_TOKEN, clean).apply();
    }

    private static String generateRandomToken() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return "sx_" + sb;
    }

    public static String getEndpointUrl() {
        return "http://127.0.0.1:" + PORT + ENDPOINT_PATH;
    }

    public static String getCliStartCommand() {
        return "adb forward tcp:" + PORT + " tcp:" + PORT
                + " && adb shell content call --uri content://com.lilinnan.shortcutx.provider --method start_mcp";
    }

    /** Builds standard MCP client configuration JSON (`mcpServers`) ready for AI agents to add. */
    public static JSONObject buildClientConfigJson(Context context) {
        String token = getOrCreateToken(context);
        JSONObject root = new JSONObject();
        try {
            JSONObject headers = new JSONObject();
            headers.put("Authorization", "Bearer " + token);

            JSONObject server = new JSONObject();
            server.put("type", "http");
            server.put("url", getEndpointUrl());
            server.put("headers", headers);

            JSONObject servers = new JSONObject();
            servers.put(SERVER_NAME, server);

            root.put("mcpServers", servers);
        } catch (Throwable ignored) {
        }
        return root;
    }

    /** Formats {@link #buildClientConfigJson} as clean JSON with unescaped forward slashes. */
    public static String buildClientConfigString(Context context, boolean pretty) {
        JSONObject obj = buildClientConfigJson(context);
        String raw;
        try {
            raw = pretty ? obj.toString(2) : obj.toString();
        } catch (Throwable t) {
            raw = obj.toString();
        }
        return raw.replace("\\/", "/");
    }

    // =========================================================================
    // Server Lifecycle
    // =========================================================================

    public static synchronized boolean isRunning() {
        return sInstance != null && sInstance.mRunning;
    }

    public static synchronized int start(Context context) {
        if (sInstance != null && sInstance.mRunning) return PORT;
        getOrCreateToken(context);
        McpServer server = new McpServer(context);
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
            server.mServerSocket = ss;
            server.mRunning = true;
            server.mAcceptThread = new Thread(server::acceptLoop, "shortcutx-mcp-accept");
            server.mAcceptThread.setDaemon(true);
            server.mAcceptThread.start();
            sInstance = server;
            Log.i(TAG, "MCP server listening on " + getEndpointUrl());
            return PORT;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start MCP server", t);
            return -1;
        }
    }

    public static synchronized void stop() {
        McpServer server = sInstance;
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
        Log.i(TAG, "MCP server stopped");
    }

    private void acceptLoop() {
        while (mRunning) {
            try {
                final Socket socket = mServerSocket.accept();
                mExecutor.execute(() -> handleConnection(socket));
            } catch (Throwable t) {
                if (mRunning) Log.w(TAG, "accept error: " + t.getMessage());
            }
        }
    }

    // =========================================================================
    // HTTP Transport (Streamable HTTP MCP)
    // =========================================================================

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, jsonRpcError(JSONObject.NULL, -32600, "Invalid HTTP request line"), null);
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            String path = target;
            String queryStr = "";
            int qIdx = target.indexOf('?');
            if (qIdx >= 0) {
                path = target.substring(0, qIdx);
                queryStr = target.substring(qIdx + 1);
            }
            if (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                            line.substring(idx + 1).trim());
                }
            }

            if (!ENDPOINT_PATH.equals(path)) {
                writeJson(out, 404, jsonRpcError(JSONObject.NULL, -32004,
                        "Unknown endpoint. Use MCP Streamable HTTP at POST " + ENDPOINT_PATH), null);
                return;
            }

            // Bearer Token authentication (mandatory by default)
            String expectedToken = getOrCreateToken(mContext);
            String gotToken = extractToken(headers, queryStr);
            if (!expectedToken.equals(gotToken)) {
                writeJson(out, 401, jsonRpcError(JSONObject.NULL, -32001,
                        "Unauthorized: provide Authorization: Bearer <token>"), null);
                return;
            }

            if ("DELETE".equals(method)) {
                writeEmpty(out, 204);
                return;
            }
            if ("GET".equals(method)) {
                writeJson(out, 405, jsonRpcError(JSONObject.NULL, -32600,
                        "SSE GET stream not enabled; send JSON-RPC requests via POST " + ENDPOINT_PATH), null);
                return;
            }
            if (!"POST".equals(method)) {
                writeJson(out, 405, jsonRpcError(JSONObject.NULL, -32600, "Method Not Allowed: " + method), null);
                return;
            }

            // Parse request body (Content-Length or Transfer-Encoding: chunked)
            byte[] bodyBytes;
            String te = headers.get("transfer-encoding");
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                bodyBytes = readChunked(in, MAX_BODY_BYTES);
                if (bodyBytes == null) {
                    writeJson(out, 413, jsonRpcError(JSONObject.NULL, -32600, "Payload Too Large"), null);
                    return;
                }
            } else {
                String cl = headers.get("content-length");
                if (cl == null) {
                    writeJson(out, 411, jsonRpcError(JSONObject.NULL, -32600, "Length Required"), null);
                    return;
                }
                int len;
                try {
                    len = Integer.parseInt(cl.trim());
                } catch (Throwable t) {
                    writeJson(out, 400, jsonRpcError(JSONObject.NULL, -32600, "Invalid Content-Length"), null);
                    return;
                }
                if (len < 0 || len > MAX_BODY_BYTES) {
                    writeJson(out, 413, jsonRpcError(JSONObject.NULL, -32600, "Payload Too Large"), null);
                    return;
                }
                bodyBytes = new byte[len];
                int off = 0;
                while (off < len) {
                    int n = in.read(bodyBytes, off, len - off);
                    if (n < 0) break;
                    off += n;
                }
            }

            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8).trim();
            if (bodyStr.isEmpty()) {
                writeJson(out, 400, jsonRpcError(JSONObject.NULL, -32700, "Empty JSON-RPC body"), null);
                return;
            }

            String sessionId = headers.get("mcp-session-id");
            if (bodyStr.startsWith("[")) {
                JSONArray batch = new JSONArray(bodyStr);
                JSONArray replies = new JSONArray();
                for (int i = 0; i < batch.length(); i++) {
                    JSONObject msg = batch.optJSONObject(i);
                    if (msg == null) continue;
                    DispatchResult dr = dispatchJsonRpc(mContext, msg);
                    if (dr.sessionId != null) sessionId = dr.sessionId;
                    if (dr.response != null) replies.put(dr.response);
                }
                if (replies.length() == 0) {
                    writeEmpty(out, 202);
                } else {
                    writeRawJson(out, 200, replies.toString(), sessionId);
                }
            } else {
                JSONObject msg = new JSONObject(bodyStr);
                DispatchResult dr = dispatchJsonRpc(mContext, msg);
                if (dr.sessionId != null) sessionId = dr.sessionId;
                if (dr.response == null) {
                    writeEmpty(out, 202);
                } else {
                    writeJson(out, 200, dr.response, sessionId);
                }
            }
        } catch (org.json.JSONException je) {
            try {
                writeJson(socket.getOutputStream(), 400,
                        jsonRpcError(JSONObject.NULL, -32700, "Parse error: " + je.getMessage()), null);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.e(TAG, "handleConnection error", t);
            try {
                writeJson(socket.getOutputStream(), 500,
                        jsonRpcError(JSONObject.NULL, -32603, "Internal error: " + t.getMessage()), null);
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // =========================================================================
    // MCP JSON-RPC 2.0 Dispatcher (Package-private for JVM Unit Testing)
    // =========================================================================

    static final class DispatchResult {
        final JSONObject response;
        final String sessionId;

        DispatchResult(JSONObject response, String sessionId) {
            this.response = response;
            this.sessionId = sessionId;
        }
    }

    static DispatchResult dispatchJsonRpc(Context context, JSONObject req) {
        Object id = req.has("id") ? req.opt("id") : null;
        String method = req.optString("method", "").trim();
        JSONObject params = req.optJSONObject("params");
        if (params == null) params = new JSONObject();

        // Notifications (no id) return 202 Accepted with no body
        boolean isNotification = (id == null || id == JSONObject.NULL) && method.startsWith("notifications/");
        if (isNotification) {
            return new DispatchResult(null, null);
        }

        try {
            switch (method) {
                case "initialize": {
                    String clientVer = params.optString("protocolVersion", PROTOCOL_VERSION);
                    String chosenVer = "2024-11-05".equals(clientVer) ? "2024-11-05" : PROTOCOL_VERSION;
                    JSONObject caps = new JSONObject();
                    caps.put("tools", new JSONObject().put("listChanged", false));
                    caps.put("resources", new JSONObject().put("subscribe", false).put("listChanged", false));

                    JSONObject serverInfo = new JSONObject();
                    serverInfo.put("name", SERVER_NAME);
                    serverInfo.put("version", SERVER_VERSION);

                    JSONObject result = new JSONObject();
                    result.put("protocolVersion", chosenVer);
                    result.put("capabilities", caps);
                    result.put("serverInfo", serverInfo);
                    result.put("instructions",
                            "ShortcutX Android 15+ automation & Frida MCP server. Call get_api_docs before authoring scripts or @module libraries.");
                    return new DispatchResult(jsonRpcResult(id, result), "sx-" + UUID.randomUUID());
                }
                case "ping": {
                    return new DispatchResult(jsonRpcResult(id, new JSONObject()), null);
                }
                case "tools/list": {
                    JSONObject result = new JSONObject();
                    result.put("tools", buildToolDefinitions());
                    return new DispatchResult(jsonRpcResult(id, result), null);
                }
                case "tools/call": {
                    String toolName = params.optString("name", "").trim();
                    JSONObject args = params.optJSONObject("arguments");
                    if (args == null) args = new JSONObject();
                    JSONObject toolResult = executeTool(context, toolName, args);
                    return new DispatchResult(jsonRpcResult(id, toolResult), null);
                }
                case "resources/list": {
                    JSONObject result = new JSONObject();
                    result.put("resources", buildResourceDefinitions());
                    return new DispatchResult(jsonRpcResult(id, result), null);
                }
                case "resources/read": {
                    String uri = params.optString("uri", "").trim();
                    JSONObject result = readResource(context, uri);
                    return new DispatchResult(jsonRpcResult(id, result), null);
                }
                default:
                    if (id == null) return new DispatchResult(null, null);
                    return new DispatchResult(jsonRpcError(id, -32601, "Method not found: " + method), null);
            }
        } catch (Throwable t) {
            return new DispatchResult(jsonRpcError(id == null ? JSONObject.NULL : id, -32603,
                    t.getMessage() == null ? String.valueOf(t) : t.getMessage()), null);
        }
    }

    // =========================================================================
    // MCP Tool Catalog
    // =========================================================================

    static JSONArray buildToolDefinitions() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(toolDef("list_scripts",
                "列出全部 ShortcutX 脚本与 @module 模块，包含 id/name/description/isModule/keepAlive/running 状态。",
                schemaObj(null, null)));
        tools.put(toolDef("get_script",
                "读取指定脚本或模块的完整源码与元信息。",
                schemaObj(new String[][]{{"id", "string", "脚本或模块 ID"}}, new String[]{"id"})));
        tools.put(toolDef("save_script",
                "新建或更新脚本/模块；自动解析 // @name、// @description、// @module、// @keepAlive 头部注释。",
                schemaObj(new String[][]{
                        {"code", "string", "JavaScript 源码"},
                        {"id", "string", "可选：脚本 ID（更新已有脚本或自定义新建 ID）"},
                        {"name", "string", "可选：显示名称（默认从 @name 读取）"},
                        {"description", "string", "可选：简介（默认从 @description 读取）"}
                }, new String[]{"code"})));
        tools.put(toolDef("delete_script",
                "删除指定脚本或模块，并清理快捷键绑定、存储与 Frida 令牌。",
                schemaObj(new String[][]{{"id", "string", "脚本 ID"}}, new String[]{"id"})));
        tools.put(toolDef("run_script",
                "运行指定已保存脚本（自动拒绝 @module 模块脚本）；支持同步等待结果或异步后台启动。",
                schemaObj(new String[][]{
                        {"id", "string", "脚本 ID"},
                        {"triggerAction", "string", "可选触发标识，默认 mcp_run"},
                        {"foregroundApp", "string", "可选模拟前台应用"},
                        {"isScreenLocked", "boolean", "可选模拟锁屏状态"},
                        {"async", "boolean", "可选：true 时通过前台服务异步启动（带停止通知与保活）"}
                }, new String[]{"id"})));
        tools.put(toolDef("stop_script",
                "停止正在运行的脚本（触发脚本的 onStop 清理钩子并自动恢复 @keepAlive）。",
                schemaObj(new String[][]{
                        {"id", "string", "可选：脚本 ID 或 runToken；为空且 all=true 时停止全部"},
                        {"all", "boolean", "可选：true 停止所有运行中的脚本"}
                }, null)));
        tools.put(toolDef("list_running_scripts",
                "列出当前正在运行的全部脚本及其 runToken、运行时长与弹窗状态。",
                schemaObj(null, null)));
        tools.put(toolDef("run_adhoc",
                "在隔离上下文中临时运行一段 JavaScript 测试代码（不保存文件，支持并发执行）。",
                schemaObj(new String[][]{
                        {"code", "string", "包含 function main(ctx){} 的测试脚本代码"},
                        {"triggerAction", "string", "可选触发标识，默认 mcp_adhoc"}
                }, new String[]{"code"})));
        tools.put(toolDef("get_logs",
                "查询 ShortcutX 运行日志（支持按数量、scriptId、level 过滤）。",
                schemaObj(new String[][]{
                        {"limit", "integer", "最大返回条数，默认 50"},
                        {"scriptId", "string", "可选：按脚本 ID 过滤"},
                        {"level", "string", "可选：info / warn / error"}
                }, null)));
        tools.put(toolDef("clear_logs",
                "清空 ShortcutX 运行日志。",
                schemaObj(null, null)));
        tools.put(toolDef("get_api_docs",
                "获取完整 JDK 风格的 ShortcutX 脚本 API 参考文档（含参数类型、返回值结构、头部注解、模块系统与示例）。",
                schemaObj(new String[][]{
                        {"module", "string", "可选过滤：all / headers / modules / root / net / ui / app / screen / ai / store / fs / clipboard / device / media / shell / frida / util"}
                }, null)));
        tools.put(toolDef("list_templates",
                "列出内置示例脚本模板。",
                schemaObj(null, null)));
        tools.put(toolDef("frida_list",
                "列出指定脚本配置的全部 Frida 扩展及其在线绑定状态。",
                schemaObj(new String[][]{{"scriptId", "string", "宿主脚本 ID"}}, new String[]{"scriptId"})));
        tools.put(toolDef("frida_get_script",
                "读取宿主脚本针对目标 App 的 Frida 扩展源码。",
                schemaObj(new String[][]{
                        {"scriptId", "string", "宿主脚本 ID"},
                        {"pkg", "string", "目标 App 包名"}
                }, new String[]{"scriptId", "pkg"})));
        tools.put(toolDef("frida_set_script",
                "保存宿主脚本针对目标 App 的 Frida 扩展源码（可选立即热重载）。",
                schemaObj(new String[][]{
                        {"scriptId", "string", "宿主脚本 ID"},
                        {"pkg", "string", "目标 App 包名"},
                        {"code", "string", "Frida 扩展源码"},
                        {"reload", "boolean", "可选：保存后立即免重启热重载"},
                        {"timeoutMs", "integer", "可选：热重载超时 ms"}
                }, new String[]{"scriptId", "pkg", "code"})));
        tools.put(toolDef("frida_delete_script",
                "删除宿主脚本针对目标 App 的 Frida 扩展及令牌。",
                schemaObj(new String[][]{
                        {"scriptId", "string", "宿主脚本 ID"},
                        {"pkg", "string", "目标 App 包名"}
                }, new String[]{"scriptId", "pkg"})));
        tools.put(toolDef("frida_reload",
                "免重启热重载目标 App 内的 Frida 扩展脚本。",
                schemaObj(new String[][]{
                        {"scriptId", "string", "宿主脚本 ID"},
                        {"pkg", "string", "目标 App 包名（支持 pkg:proc@userId）"},
                        {"timeoutMs", "integer", "可选超时 ms，默认 5000"}
                }, new String[]{"scriptId", "pkg"})));
        tools.put(toolDef("frida_call",
                "调用目标 App 内 Frida 扩展通过 sx.export 导出的方法。",
                schemaObj(new String[][]{
                        {"scriptId", "string", "宿主脚本 ID"},
                        {"pkg", "string", "目标包名（支持 pkg:proc@userId）"},
                        {"method", "string", "导出方法名"},
                        {"args", "array", "可选参数数组"},
                        {"timeoutMs", "integer", "可选超时 ms"}
                }, new String[]{"scriptId", "pkg", "method"})));
        tools.put(toolDef("frida_simulate_callback",
                "模拟目标 App 反向调用宿主脚本的 api.frida.on / onFrida 处理器，便于联调。",
                schemaObj(new String[][]{
                        {"scriptId", "string", "宿主脚本 ID"},
                        {"pkg", "string", "模拟来源包名"},
                        {"action", "string", "回调动作名"},
                        {"mode", "string", "call 或 emit，默认 call"},
                        {"args", "array", "可选参数数组"}
                }, new String[]{"scriptId", "pkg", "action"})));
        return tools;
    }

    private static JSONObject executeTool(Context context, String name, JSONObject args) throws Exception {
        switch (name) {
            case "get_api_docs": {
                String mod = args.optString("module", "all");
                return toolTextResult(ApiDocRegistry.renderMarkdownDoc(mod), false);
            }
            case "list_running_scripts": {
                JSONArray arr = new JSONArray();
                long now = System.currentTimeMillis();
                for (ScriptExecution ex : ScriptEngine.getActiveExecutions()) {
                    JSONObject o = new JSONObject();
                    o.put("runToken", ex.runToken);
                    o.put("scriptId", ex.scriptId);
                    o.put("scriptName", ex.scriptName);
                    o.put("isAdhoc", ex.isAdhoc);
                    o.put("elapsedMs", Math.max(0L, now - ex.startTimeMs));
                    o.put("hasDialogUi", DialogManager.hasActiveDialog(ex.runToken));
                    o.put("stopping", ex.isStopped());
                    arr.put(o);
                }
                JSONObject out = new JSONObject().put("count", arr.length()).put("running", arr);
                return toolJsonResult(out, false);
            }
            case "stop_script": {
                boolean all = args.optBoolean("all", false);
                String id = args.optString("id", "").trim();
                JSONObject out = new JSONObject();
                if (all || id.isEmpty()) {
                    int n = ScriptEngine.stopAllScripts();
                    out.put("ok", true).put("stoppedCount", n);
                } else {
                    boolean stopped = ScriptEngine.stopScript(id);
                    out.put("ok", stopped).put("target", id);
                    if (!stopped) out.put("message", "未找到正在运行的脚本: " + id);
                }
                return toolJsonResult(out, !out.optBoolean("ok", true));
            }
            case "list_scripts": {
                requireContext(context);
                JSONArray arr = new JSONArray();
                for (ScriptItem s : ScriptStore.getAll(context)) {
                    arr.put(scriptSummaryJson(s));
                }
                return toolJsonResult(new JSONObject().put("count", arr.length()).put("scripts", arr), false);
            }
            case "get_script": {
                requireContext(context);
                ScriptItem item = findScript(context, args.optString("id", ""));
                if (item == null) return toolTextResult("未找到脚本: " + args.optString("id", ""), true);
                return toolJsonResult(scriptDetailJson(item), false);
            }
            case "save_script": {
                requireContext(context);
                String code = args.optString("code", "");
                if (code.trim().isEmpty()) return toolTextResult("缺少 code 参数", true);
                String rawId = args.optString("id", "").trim();
                ScriptItem existing = rawId.isEmpty() ? null : findScript(context, rawId);
                String id = existing != null ? existing.id
                        : (!rawId.isEmpty() ? ScriptStore.normalizeId(rawId) : ScriptStore.newGeneratedId());
                ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(code, existing != null ? existing.name : id);
                String sName = args.has("name") ? args.optString("name", hm.name) : hm.name;
                String sDesc = args.has("description") ? args.optString("description", hm.description) : hm.description;
                ScriptItem updated = new ScriptItem(
                        id, sName, sDesc, code,
                        existing != null && existing.builtIn,
                        existing != null ? existing.sourceUrl : ""
                );
                ScriptStore.upsert(context, updated);
                ScriptItem saved = ScriptStore.findById(context, id);
                return toolJsonResult(new JSONObject().put("saved", true).put("script", scriptSummaryJson(saved)), false);
            }
            case "delete_script": {
                requireContext(context);
                ScriptItem existing = findScript(context, args.optString("id", ""));
                if (existing == null) return toolTextResult("未找到脚本: " + args.optString("id", ""), true);
                int cleared = ScriptStore.delete(context, existing.id);
                return toolJsonResult(new JSONObject().put("deleted", existing.id).put("clearedBindings", cleared), false);
            }
            case "run_script": {
                requireContext(context);
                ScriptItem existing = findScript(context, args.optString("id", ""));
                if (existing == null) return toolTextResult("未找到脚本: " + args.optString("id", ""), true);
                if (existing.isModule) {
                    return toolTextResult("模块脚本「" + existing.name + "」无法单独运行，请在其他脚本中使用 require(\"" + existing.id + "\") 导入", true);
                }
                String trigger = args.optString("triggerAction", "mcp_run");
                if (args.optBoolean("async", false)) {
                    ScriptRunnerService.startScript(context, trigger, existing.id);
                    return toolJsonResult(new JSONObject().put("started", true).put("scriptId", existing.id), false);
                }
                String fg = args.optString("foregroundApp", "");
                boolean locked = args.optBoolean("isScreenLocked", false);
                ScriptEngine.RunResult r = ScriptEngine.executeSync(context, trigger, existing.id, locked, fg);
                return toolJsonResult(runResultJson(existing.id, r), !r.ok);
            }
            case "run_adhoc": {
                requireContext(context);
                String code = args.optString("code", "");
                if (code.trim().isEmpty()) return toolTextResult("缺少 code 参数", true);
                String trigger = args.optString("triggerAction", "mcp_adhoc");
                ScriptEngine.RunResult r = ScriptEngine.executeAdhocSync(context, code, trigger, false, "");
                return toolJsonResult(runResultJson("adhoc", r), !r.ok);
            }
            case "get_logs": {
                requireContext(context);
                int limit = Math.max(1, args.optInt("limit", 50));
                String filterScriptId = args.optString("scriptId", "").trim();
                String filterLevel = args.optString("level", "").trim().toLowerCase(Locale.ROOT);
                return toolJsonResult(queryLogsJson(context, limit, filterScriptId, filterLevel), false);
            }
            case "clear_logs": {
                requireContext(context);
                ScriptStore.clearLogs(context);
                return toolJsonResult(new JSONObject().put("cleared", true), false);
            }
            case "list_templates": {
                requireContext(context);
                JSONArray arr = new JSONArray();
                for (ScriptItem t : ScriptStore.getTemplates(context)) {
                    arr.put(scriptDetailJson(t));
                }
                return toolJsonResult(new JSONObject().put("templates", arr), false);
            }
            case "frida_list": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                return toolJsonResult(new JSONObject(FridaHub.listJson(context, s.id)), false);
            }
            case "frida_get_script": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                String pkg = args.optString("pkg", "").trim();
                String code = FridaStore.getScriptForOwner(context, s.id, pkg);
                JSONObject o = new JSONObject()
                        .put("scriptId", s.id).put("pkg", pkg)
                        .put("configured", code != null).put("code", code == null ? "" : code);
                return toolJsonResult(o, false);
            }
            case "frida_set_script": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                String pkg = args.optString("pkg", "").trim();
                String code = args.optString("code", "");
                FridaStore.setScriptForOwner(context, s.id, pkg, code);
                JSONObject o = new JSONObject().put("scriptId", s.id).put("pkg", pkg).put("saved", true);
                if (args.optBoolean("reload", false)) {
                    String resp = FridaHub.reload(context, s.id, pkg, args.optInt("timeoutMs", 5000));
                    o.put("reload", new JSONObject(resp));
                }
                return toolJsonResult(o, false);
            }
            case "frida_delete_script": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                String pkg = args.optString("pkg", "").trim();
                boolean removed = FridaStore.removeScriptForOwner(context, s.id, pkg);
                return toolJsonResult(new JSONObject().put("scriptId", s.id).put("pkg", pkg).put("removed", removed), false);
            }
            case "frida_reload": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                String pkg = args.optString("pkg", "").trim();
                String resp = FridaHub.reload(context, s.id, pkg, args.optInt("timeoutMs", 5000));
                JSONObject r = new JSONObject(resp);
                return toolJsonResult(r, !r.optBoolean("ok", false));
            }
            case "frida_call": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                String pkg = args.optString("pkg", "").trim();
                String fn = args.optString("method", "").trim();
                String argsJson = !args.isNull("args") ? args.opt("args").toString() : "[]";
                int timeoutMs = args.optInt("timeoutMs", 0);
                String resp = FridaHub.call(context, s.id, pkg, fn, argsJson, timeoutMs);
                JSONObject r = new JSONObject(resp);
                return toolJsonResult(r, !r.optBoolean("ok", false));
            }
            case "frida_simulate_callback": {
                requireContext(context);
                ScriptItem s = findScript(context, args.optString("scriptId", ""));
                if (s == null) return toolTextResult("未找到宿主脚本", true);
                String pkg = args.optString("pkg", "").trim();
                String action = args.optString("action", "").trim();
                String mode = args.optString("mode", "call");
                String argsJson = !args.isNull("args") ? args.opt("args").toString() : "[]";
                String resp = FridaHub.simulateCallback(context, s.id, pkg, action, mode, argsJson);
                JSONObject r = new JSONObject(resp);
                return toolJsonResult(r, !r.optBoolean("ok", false));
            }
            default:
                return toolTextResult("未知工具: " + name, true);
        }
    }

    // =========================================================================
    // MCP Resources
    // =========================================================================

    private static JSONArray buildResourceDefinitions() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("uri", "shortcutx://docs/api")
                .put("name", "ShortcutX JDK-Style API Reference")
                .put("description", "完整的 ShortcutX 脚本 API、头部注解、模块系统与停止钩子参考文档")
                .put("mimeType", "text/markdown"));
        arr.put(new JSONObject()
                .put("uri", "shortcutx://docs/ui")
                .put("name", "ShortcutX Declarative UI Cheatsheet")
                .put("description", "api.ui 声明式弹窗引擎组件与窗口规格速查")
                .put("mimeType", "text/plain"));
        arr.put(new JSONObject()
                .put("uri", "shortcutx://scripts")
                .put("name", "Installed Scripts & Modules")
                .put("description", "当前设备上已保存的全部脚本与模块清单")
                .put("mimeType", "application/json"));
        arr.put(new JSONObject()
                .put("uri", "shortcutx://logs")
                .put("name", "Recent Execution Logs")
                .put("description", "最近 50 条 ShortcutX 运行日志")
                .put("mimeType", "application/json"));
        return arr;
    }

    private static JSONObject readResource(Context context, String uri) throws Exception {
        String text;
        String mime;
        switch (uri) {
            case "shortcutx://docs/api":
                text = ApiDocRegistry.renderMarkdownDoc("all");
                mime = "text/markdown";
                break;
            case "shortcutx://docs/ui":
                text = ApiDocRegistry.buildUiCheatsheet();
                mime = "text/plain";
                break;
            case "shortcutx://scripts": {
                requireContext(context);
                JSONArray arr = new JSONArray();
                for (ScriptItem s : ScriptStore.getAll(context)) arr.put(scriptSummaryJson(s));
                text = arr.toString(2);
                mime = "application/json";
                break;
            }
            case "shortcutx://logs":
                requireContext(context);
                text = queryLogsJson(context, 50, "", "").toString(2);
                mime = "application/json";
                break;
            default:
                throw new IllegalArgumentException("Unknown resource URI: " + uri);
        }
        JSONArray contents = new JSONArray();
        contents.put(new JSONObject().put("uri", uri).put("mimeType", mime).put("text", text));
        return new JSONObject().put("contents", contents);
    }

    // =========================================================================
    // JSON & HTTP Helpers
    // =========================================================================

    private static void requireContext(Context context) {
        if (context == null) throw new IllegalStateException("Android Context not available");
    }

    private static ScriptItem findScript(Context context, String rawId) {
        if (rawId == null || rawId.trim().isEmpty()) return null;
        String id = rawId.trim();
        ScriptItem item = ScriptStore.findById(context, id);
        if (item == null) item = ScriptStore.findById(context, ScriptStore.normalizeId(id));
        return item;
    }

    private static JSONObject scriptSummaryJson(ScriptItem s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", s.id);
        o.put("name", s.name == null ? "" : s.name);
        o.put("description", s.description == null ? "" : s.description);
        o.put("builtIn", s.builtIn);
        o.put("isModule", s.isModule);
        o.put("reentrant", s.allowReentrant);
        o.put("hasSettings", ScriptStore.hasSettingsFunction(s.code));
        o.put("running", ScriptEngine.isRunning(s.id));
        JSONArray ka = new JSONArray();
        if (s.keepAlivePackages != null) {
            for (String p : s.keepAlivePackages) ka.put(p);
        }
        o.put("keepAlivePackages", ka);
        return o;
    }

    private static JSONObject scriptDetailJson(ScriptItem s) throws Exception {
        JSONObject o = scriptSummaryJson(s);
        o.put("code", s.code == null ? "" : s.code);
        o.put("sourceUrl", s.sourceUrl == null ? "" : s.sourceUrl);
        return o;
    }

    private static JSONObject runResultJson(String scriptId, ScriptEngine.RunResult r) throws Exception {
        JSONObject o = new JSONObject();
        o.put("scriptId", scriptId);
        o.put("ok", r.ok);
        o.put("stopped", r.stopped);
        o.put("elapsedMs", r.elapsedMs);
        o.put("output", r.output == null ? "" : r.output);
        o.put("error", r.error == null ? "" : r.error);
        o.put("errorLine", r.errorLine);
        return o;
    }

    private static JSONObject queryLogsJson(Context context, int limit, String filterScriptId, String filterLevel) throws Exception {
        List<String> logs = ScriptStore.getLogs(context);
        JSONArray items = new JSONArray();
        Pattern timePat = Pattern.compile("^\\[([^\\]]+)\\]\\s*(.*)$");
        Pattern idPat = Pattern.compile("(shortcutx_[a-zA-Z0-9_]+)");
        for (int i = 0; i < logs.size() && items.length() < limit; i++) {
            String raw = logs.get(i);
            String time = "";
            String msg = raw;
            Matcher tm = timePat.matcher(raw);
            if (tm.find()) {
                time = tm.group(1);
                msg = tm.group(2);
            }
            String sid = "";
            Matcher im = idPat.matcher(raw);
            if (im.find()) sid = im.group(1);
            String lvl = (raw.contains("异常") || raw.contains("error") || raw.contains("Exception") || raw.contains("失败"))
                    ? "error" : ((raw.contains("警告") || raw.contains("warn")) ? "warn" : "info");
            if (!filterScriptId.isEmpty() && !filterScriptId.equals(sid)) continue;
            if (!filterLevel.isEmpty() && !filterLevel.equals(lvl)) continue;
            items.put(new JSONObject().put("time", time).put("scriptId", sid).put("level", lvl).put("message", msg));
        }
        return new JSONObject().put("count", items.length()).put("items", items);
    }

    private static JSONObject toolDef(String name, String description, JSONObject inputSchema) throws Exception {
        return new JSONObject()
                .put("name", name)
                .put("description", description)
                .put("inputSchema", inputSchema);
    }

    private static JSONObject schemaObj(String[][] props, String[] required) throws Exception {
        JSONObject schema = new JSONObject().put("type", "object");
        JSONObject pObj = new JSONObject();
        if (props != null) {
            for (String[] p : props) {
                pObj.put(p[0], new JSONObject().put("type", p[1]).put("description", p[2]));
            }
        }
        schema.put("properties", pObj);
        if (required != null && required.length > 0) {
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            schema.put("required", req);
        }
        return schema;
    }

    private static JSONObject toolTextResult(String text, boolean isError) throws Exception {
        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text", text == null ? "" : text));
        JSONObject res = new JSONObject().put("content", content);
        if (isError) res.put("isError", true);
        return res;
    }

    private static JSONObject toolJsonResult(JSONObject payload, boolean isError) throws Exception {
        return toolTextResult(payload.toString(2), isError);
    }

    private static JSONObject jsonRpcResult(Object id, JSONObject result) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", "2.0");
            o.put("id", id == null ? JSONObject.NULL : id);
            o.put("result", result);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONObject jsonRpcError(Object id, int code, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", "2.0");
            o.put("id", id == null ? JSONObject.NULL : id);
            o.put("error", new JSONObject().put("code", code).put("message", message == null ? "" : message));
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static String extractToken(Map<String, String> headers, String queryStr) {
        String auth = headers.get("authorization");
        if (auth != null) {
            String trimmed = auth.trim();
            if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return trimmed.substring(7).trim();
            }
        }
        String custom = headers.get("x-shortcutx-token");
        if (custom != null && !custom.trim().isEmpty()) return custom.trim();
        if (queryStr != null && !queryStr.isEmpty()) {
            for (String pair : queryStr.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "token".equals(pair.substring(0, eq))) {
                    return pair.substring(eq + 1).trim();
                }
            }
        }
        return "";
    }

    private static void writeJson(OutputStream out, int code, JSONObject json, String sessionId) throws IOException {
        writeRawJson(out, code, json.toString(), sessionId);
    }

    private static void writeRawJson(OutputStream out, int code, String jsonText, String sessionId) throws IOException {
        byte[] body = jsonText.getBytes(StandardCharsets.UTF_8);
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(' ').append(httpReason(code)).append("\r\n");
        head.append("Content-Type: application/json; charset=utf-8\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        if (sessionId != null && !sessionId.isEmpty()) {
            head.append("Mcp-Session-Id: ").append(sessionId).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void writeEmpty(OutputStream out, int code) throws IOException {
        String head = "HTTP/1.1 " + code + " " + httpReason(code) + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String httpReason(int code) {
        switch (code) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            default: return code >= 500 ? "Internal Server Error" : "Error";
        }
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

    private static byte[] readChunked(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int chunkSize = Integer.parseInt(sizeLine.trim(), 16);
            if (chunkSize == 0) {
                readLine(in);
                break;
            }
            if (out.size() + chunkSize > maxBytes) return null;
            byte[] buf = new byte[Math.min(chunkSize, 16384)];
            int remain = chunkSize;
            while (remain > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remain));
                if (n < 0) break;
                out.write(buf, 0, n);
                remain -= n;
            }
            readLine(in); // trailing CRLF
        }
        return out.toByteArray();
    }
}
