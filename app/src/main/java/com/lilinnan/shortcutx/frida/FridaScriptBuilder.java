package com.lilinnan.shortcutx.frida;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Assembles the final bidirectional Frida script executed inside a target App process by
 * combining {@code assets/frida_bridge.js} (closure-encapsulated runtime template),
 * {@code assets/frida_java_bridge.js}, a private {@code __SX_CONFIG} object passed into the
 * bridge IIFE (never leaked to {@code globalThis}), and all per-owner isolated user extensions.
 */
public final class FridaScriptBuilder {

    public static final String ACTION_CMD = "com.lilinnan.shortcutx.action.FRIDA_CMD";
    public static final String ACTION_REPLY = "com.lilinnan.shortcutx.action.FRIDA_REPLY";
    public static final String ACTION_EVENT = "com.lilinnan.shortcutx.action.FRIDA_EVENT";
    public static final String ACTION_CALLBACK = "com.lilinnan.shortcutx.action.FRIDA_CALLBACK";
    public static final String ACTION_CALLBACK_REPLY = "com.lilinnan.shortcutx.action.FRIDA_CALLBACK_REPLY";
    public static final String ACTION_NEED_SCRIPT = "com.lilinnan.shortcutx.action.FRIDA_NEED_SCRIPT";
    public static final String ACTION_SCRIPT = "com.lilinnan.shortcutx.action.FRIDA_SCRIPT";
    public static final String SHORTCUTX_PACKAGE = "com.lilinnan.shortcutx";
    public static final String DATA_DIR_NAME = "shortcutx";
    public static final String SUBDIR_INBOX = "inbox";
    public static final String SUBDIR_OUTBOX = "outbox";
    public static final String SUBDIR_CB_INBOX = "cb_inbox";
    public static final String SUBDIR_STORE = "store";
    public static final String DIRTY_FILE = ".dirty";
    public static final String IPC_SOCKET_NAME = "ipc.sock";
    /** Payloads above this char threshold spill to file mailbox to avoid Binder 512KB limit. */
    public static final int INLINE_PAYLOAD_LIMIT = 180_000;

    public static final String ASSET_BRIDGE_TEMPLATE = "frida_bridge.js";
    private static final String MARKER_CONFIG = "/*__SX_CONFIG__*/";
    private static final String MARKER_JAVA_BRIDGE = "/*__SX_JAVA_BRIDGE__*/";
    private static final String MARKER_OWNER_BUNDLE = "/*__SX_OWNER_BUNDLE__*/";

    private FridaScriptBuilder() {
    }

    /** Fallback base directory for user 0 when target App has not reported its real filesDir yet. */
    public static String defaultPayloadDir(String packageName) {
        return "/data/user/0/" + packageName + "/files/" + DATA_DIR_NAME;
    }

    /** @deprecated Prefer {@link #defaultPayloadDir(String)} or runtime-reported baseDir. */
    @Deprecated
    public static String payloadDir(String packageName) {
        return defaultPayloadDir(packageName);
    }

    public static String normalizeBaseDir(String baseDir, String packageName) {
        if (baseDir != null) {
            String trimmed = baseDir.trim();
            while (trimmed.endsWith("/") && trimmed.length() > 1) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            if (!trimmed.isEmpty() && trimmed.startsWith("/") && !trimmed.contains("..")) {
                return trimmed;
            }
        }
        return defaultPayloadDir(packageName);
    }

    public static String inboxDirFromBase(String baseDir) {
        return baseDir + "/" + SUBDIR_INBOX;
    }

    public static String outboxDirFromBase(String baseDir) {
        return baseDir + "/" + SUBDIR_OUTBOX;
    }

    public static String cbInboxDirFromBase(String baseDir) {
        return baseDir + "/" + SUBDIR_CB_INBOX;
    }

    public static String storeDirFromBase(String baseDir) {
        return baseDir + "/" + SUBDIR_STORE;
    }

    public static String ipcSocketFromBase(String baseDir) {
        return baseDir + "/" + IPC_SOCKET_NAME;
    }

    /**
     * Formats the final executable Frida script from {@code assets/frida_bridge.js}.
     * All bridge state stays inside the outer IIFE closure; nothing sensitive is attached to globalThis.
     */
    public static String build(
            String packageName,
            String processName,
            String baseDir,
            String bridgeToken,
            String bridgeTemplateJs,
            String javaBridgeJs,
            JSONArray ownerBundle
    ) {
        String resolvedBase = normalizeBaseDir(baseDir, packageName);
        String resolvedProc = (processName == null || processName.trim().isEmpty())
                ? (packageName == null ? "" : packageName) : processName.trim();

        JSONObject cfg = new JSONObject();
        try {
            cfg.put("pkg", packageName == null ? "" : packageName);
            cfg.put("process", resolvedProc);
            cfg.put("token", bridgeToken == null ? "" : bridgeToken);
            cfg.put("dir", resolvedBase);
            cfg.put("inboxDir", inboxDirFromBase(resolvedBase));
            cfg.put("outboxDir", outboxDirFromBase(resolvedBase));
            cfg.put("cbInboxDir", cbInboxDirFromBase(resolvedBase));
            cfg.put("storeDir", storeDirFromBase(resolvedBase));
            cfg.put("ipcSocket", ipcSocketFromBase(resolvedBase));
            cfg.put("dirtyFile", DIRTY_FILE);
            cfg.put("inlineLimit", INLINE_PAYLOAD_LIMIT);
            cfg.put("shortcutxPkg", SHORTCUTX_PACKAGE);
            cfg.put("actionReply", ACTION_REPLY);
            cfg.put("actionEvent", ACTION_EVENT);
            cfg.put("actionCallback", ACTION_CALLBACK);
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
