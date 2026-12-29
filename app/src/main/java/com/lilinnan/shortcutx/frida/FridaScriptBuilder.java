package com.lilinnan.shortcutx.frida;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Assembles the final bidirectional Frida script executed inside a target App process by
 * combining {@code assets/frida_bridge.js} (closure-encapsulated framed Unix socket runtime),
 * {@code assets/frida_java_bridge.js}, a private {@code __SX_CONFIG} object passed into the
 * bridge IIFE (never leaked to {@code globalThis}), and all per-owner isolated user extensions.
 */
public final class FridaScriptBuilder {

    // Re-export protocol constants for backward compatibility with existing callers
    public static final String ACTION_CMD = FridaProtocol.ACTION_CMD;
    public static final String ACTION_REPLY = FridaProtocol.ACTION_REPLY;
    public static final String ACTION_EVENT = FridaProtocol.ACTION_EVENT;
    public static final String ACTION_CALLBACK = FridaProtocol.ACTION_CALLBACK;
    public static final String ACTION_CALLBACK_REPLY = FridaProtocol.ACTION_CALLBACK_REPLY;
    public static final String ACTION_NEED_SCRIPT = FridaProtocol.ACTION_NEED_SCRIPT;
    public static final String ACTION_SCRIPT = FridaProtocol.ACTION_SCRIPT;
    public static final String SHORTCUTX_PACKAGE = FridaProtocol.SHORTCUTX_PACKAGE;
    public static final String DATA_DIR_NAME = FridaProtocol.DATA_DIR_NAME;
    public static final String SUBDIR_INBOX = FridaProtocol.SUBDIR_INBOX;
    public static final String SUBDIR_OUTBOX = FridaProtocol.SUBDIR_OUTBOX;
    public static final String SUBDIR_CB_INBOX = FridaProtocol.SUBDIR_CB_INBOX;
    public static final String SUBDIR_STORE = FridaProtocol.SUBDIR_STORE;
    public static final String IPC_SOCKET_NAME = FridaProtocol.IPC_SOCKET_NAME;
    public static final int INLINE_PAYLOAD_LIMIT = FridaProtocol.INLINE_PAYLOAD_LIMIT;
    public static final String ASSET_BRIDGE_TEMPLATE = FridaProtocol.ASSET_BRIDGE_TEMPLATE;

    private static final String MARKER_CONFIG = "/*__SX_CONFIG__*/";
    private static final String MARKER_JAVA_BRIDGE = "/*__SX_JAVA_BRIDGE__*/";
    private static final String MARKER_OWNER_BUNDLE = "/*__SX_OWNER_BUNDLE__*/";

    private FridaScriptBuilder() {
    }

    /**
     * Formats the final executable Frida script from {@code assets/frida_bridge.js}.
     * All bridge state stays inside the outer IIFE closure; nothing sensitive is attached to globalThis.
     */
    public static String build(
            String packageName,
            String processName,
            String baseDir,
            String ipcSocketPath,
            String bridgeToken,
            String bridgeTemplateJs,
            String javaBridgeJs,
            JSONArray ownerBundle
    ) {
        String resolvedProc = FridaProtocol.normalizeProcessName(packageName, processName);
        String resolvedBase = FridaProtocol.normalizeBaseDir(baseDir, packageName, resolvedProc);
        String resolvedSocket = (ipcSocketPath != null && !ipcSocketPath.trim().isEmpty())
                ? ipcSocketPath.trim()
                : FridaProtocol.ipcSocketFromBase(resolvedBase);

        JSONObject cfg = new JSONObject();
        try {
            cfg.put("pkg", packageName == null ? "" : packageName);
            cfg.put("process", resolvedProc);
            cfg.put("token", bridgeToken == null ? "" : bridgeToken);
            cfg.put("dir", resolvedBase);
            cfg.put("outboxDir", FridaProtocol.outboxDirFromBase(resolvedBase));
            cfg.put("cbInboxDir", FridaProtocol.cbInboxDirFromBase(resolvedBase));
            cfg.put("storeDir", FridaProtocol.storeDirFromBase(resolvedBase));
            cfg.put("ipcSocket", resolvedSocket);
            cfg.put("inlineLimit", INLINE_PAYLOAD_LIMIT);
            cfg.put("maxFrameBytes", FridaProtocol.MAX_SOCKET_FRAME_BYTES);
            cfg.put("shortcutxPkg", SHORTCUTX_PACKAGE);
        } catch (Exception ignored) {
        }

        String tpl = bridgeTemplateJs == null ? "" : bridgeTemplateJs;
        String step1 = replaceLiteral(tpl, MARKER_CONFIG, cfg.toString());
        String step2 = replaceLiteral(step1, MARKER_JAVA_BRIDGE, javaBridgeJs == null ? "" : javaBridgeJs);
        String bundleJson = ownerBundle == null ? "[]" : ownerBundle.toString();
        return replaceLiteral(step2, MARKER_OWNER_BUNDLE, bundleJson);
    }

    /** Gadget configuration: run the embedded script payload next to the library. */
    public static String buildGadgetConfigJson(String libBaseName) {
        return "{\n"
                + "  \"interaction\": {\n"
                + "    \"type\": \"script\",\n"
                + "    \"path\": \"" + libBaseName + ".script.so\"\n"
                + "  }\n"
                + "}\n";
    }

    /** Literal string replacement (never interprets {@code $} or {@code \} as regex groups). */
    private static String replaceLiteral(String src, String marker, String replacement) {
        int idx = src.indexOf(marker);
        if (idx < 0) return src;
        StringBuilder sb = new StringBuilder(src.length() - marker.length() + replacement.length());
        sb.append(src, 0, idx);
        sb.append(replacement);
        sb.append(src, idx + marker.length(), src.length());
        return sb.toString();
    }
}
