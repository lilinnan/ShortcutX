package com.lilinnan.shortcutx.frida;

import org.json.JSONObject;

/**
 * Assembles the secret-free static Frida runtime script executed inside a target App process by
 * combining {@code assets/frida_bridge.js}, {@code assets/frida_java_bridge.js}, and a private
 * non-secret boot config ({@code pkg, process, dir, storeDir, ipcSocket, maxFrameBytes}).
 *
 * <p>Zero secrets (no bridge tokens, no owner tokens, no user extension scripts) are ever written
 * into the disk script; user extensions and their tokens arrive strictly in memory over
 * {@code s.sock} via the {@code bootstrap} / {@code __reload} frames.</p>
 */
public final class FridaScriptBuilder {

    private static final String MARKER_CONFIG = "/*__SX_CONFIG__*/";
    private static final String MARKER_JAVA_BRIDGE = "/*__SX_JAVA_BRIDGE__*/";

    private FridaScriptBuilder() {
    }

    /**
     * Formats the secret-free static runtime script cached on disk in the target App directory.
     */
    public static String buildStaticRuntime(
            String packageName,
            String processName,
            String baseDir,
            String ipcSocketPath,
            String bridgeTemplateJs,
            String javaBridgeJs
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
            cfg.put("dir", resolvedBase);
            cfg.put("storeDir", FridaProtocol.storeDirFromBase(resolvedBase));
            cfg.put("ipcSocket", resolvedSocket);
            cfg.put("maxFrameBytes", FridaProtocol.MAX_SOCKET_FRAME_BYTES);
        } catch (Exception ignored) {
        }

        String tpl = bridgeTemplateJs == null ? "" : bridgeTemplateJs;
        String step1 = replaceLiteral(tpl, MARKER_CONFIG, cfg.toString());
        return replaceLiteral(step1, MARKER_JAVA_BRIDGE, javaBridgeJs == null ? "" : javaBridgeJs);
    }

    /** Gadget configuration: run the static runtime script next to the library. */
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
