package com.lilinnan.shortcutx.frida;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;

/**
 * Shared protocol constants, target addressing, and validation helpers
 * for the ShortcutX bidirectional Frida bridge.
 *
 * <p>Unified 2-hop transport architecture:</p>
 * <ul>
 *   <li><b>Cross-process (ShortcutX &harr; Target App)</b>: single authenticated bidirectional
 *       IBinder channel (small inline oneway frames + ephemeral PFD pipe for payloads &gt; 120K chars).
 *       Zero data broadcasts, zero Root file mailboxes, zero host Binder thread blocking.</li>
 *   <li><b>In-process (Target Java &harr; Frida Gadget JS)</b>: full-duplex length-prefixed JSON
 *       Unix Domain Socket ({@code s.sock}).</li>
 * </ul>
 *
 * <p>Target addressing supports {@code "pkg"}, {@code "pkg:suffix"}, {@code "pkg@userId"},
 * and {@code "pkg:suffix@userId"}.</p>
 */
public final class FridaProtocol {

    public static final String SHORTCUTX_PACKAGE = "com.lilinnan.shortcutx";
    public static final String FRIDA_PROVIDER_AUTHORITY = "com.lilinnan.shortcutx.frida.provider";

    /**
     * Stateless host-back-online wake signal sent when ShortcutX restarts and needs an already
     * running target process to re-establish its Binder pair via {@code ContentProvider.call("rebind")}.
     * Carries zero payload and zero secrets.
     */
    public static final String ACTION_REBIND = "com.lilinnan.shortcutx.action.FRIDA_REBIND";
    /**
     * {@code Settings.System} key holding comma-separated configured Frida target package names.
     * Read by {@code MainHook}'s {@code ComputerEngine#shouldFilterApplication} hook in
     * {@code system_server} to grant {@code FridaScriptProvider} visibility strictly to configured
     * Frida target Apps.
     */
    public static final String SETTING_FRIDA_VISIBLE_PKGS = "shortcutx_frida_visible_pkgs";

    public static final String CALL_HANDSHAKE = "request_script";
    public static final String CALL_REBIND = "rebind";

    public static final String DATA_DIR_NAME = "shortcutx";
    public static final String SUBDIR_STORE = "store";
    public static final String IPC_SOCKET_NAME = "s.sock";
    public static final String EARLY_MARKER = ".early";
    public static final String PROCESSES_MARKER = ".processes";

    /** APK zip entries for Gadget and secret-free static JS runtime assets. */
    public static final String GADGET_APK_ENTRY = "lib/arm64-v8a/libfrida-gadget.so";
    public static final String ASSET_BRIDGE_TEMPLATE = "frida_bridge.js";
    public static final String ASSET_JAVA_BRIDGE = "frida_java_bridge.js";
    public static final String APK_ASSET_BRIDGE_ENTRY = "assets/" + ASSET_BRIDGE_TEMPLATE;
    public static final String APK_ASSET_JAVA_BRIDGE_ENTRY = "assets/" + ASSET_JAVA_BRIDGE;

    /** Payloads above this char threshold stream over an ephemeral PFD pipe to stay well under Binder limits. */
    public static final int INLINE_PAYLOAD_LIMIT = 120_000;
    /** Max framed Unix domain socket / PFD payload (16 MB). */
    public static final int MAX_SOCKET_FRAME_BYTES = 16 * 1024 * 1024;
    /** Linux sockaddr_un.sun_path is 108 bytes including NUL terminator; keep safe margin. */
    public static final int MAX_UNIX_SOCKET_PATH_BYTES = 96;

    // --- Symmetric bidirectional IBinder channel transaction codes ---
    /** Host -> target: inline JSON frame (cmd / cb_reply) delivered oneway. */
    public static final int TX_TARGET_FRAME = 0x53580101;
    /** Host -> target: JSON meta (with {@code __pfdField}) + ParcelFileDescriptor read end. */
    public static final int TX_TARGET_FRAME_PFD = 0x53580102;
    /** Target -> host: inline JSON frame (ack / reply / event / callback) delivered oneway. */
    public static final int TX_HOST_FRAME = 0x53580201;
    /** Target -> host: JSON meta (with {@code __pfdField}) + ParcelFileDescriptor read end. */
    public static final int TX_HOST_FRAME_PFD = 0x53580202;

    public static final String BINDER_KEY_TARGET = "targetBinder";
    public static final String BINDER_KEY_HOST = "hostBinder";
    public static final String BINDER_PFD_FIELD = "__pfdField";

    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final Pattern SAFE_PKG_PATTERN = Pattern.compile("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$");

    /**
     * Parsed target specification supporting {@code "pkg"}, {@code "pkg:suffix"},
     * {@code "pkg@userId"}, and {@code "pkg:suffix@userId"}.
     */
    public static final class Target {
        public final String pkg;
        public final String processName;
        public final boolean explicitProcess;
        /** Exact Android user id (0 / 999 / ...) when specified; -1 = unspecified / most recent. */
        public final int userId;

        public Target(String pkg, String processName, boolean explicitProcess) {
            this(pkg, processName, explicitProcess, -1);
        }

        public Target(String pkg, String processName, boolean explicitProcess, int userId) {
            this.pkg = pkg;
            this.processName = processName;
            this.explicitProcess = explicitProcess;
            this.userId = userId;
        }

        public String endpointKey() {
            return FridaProtocol.endpointKey(pkg, processName);
        }

        public String fullEndpointKey() {
            return FridaProtocol.endpointKey(pkg, processName, userId);
        }

        public boolean isMainProcess() {
            return pkg.equals(processName);
        }
    }

    private FridaProtocol() {
    }

    /**
     * Parses {@code "com.foo.app"}, {@code "com.foo.app:tools"}, {@code "com.foo.app@999"},
     * or {@code "com.foo.app:tools@999"} into a normalized {@link Target}.
     */
    public static Target parseTarget(String rawTarget) {
        if (rawTarget == null) return null;
        String trimmed = rawTarget.trim();
        if (trimmed.isEmpty()) return null;

        int userId = -1;
        int at = trimmed.lastIndexOf('@');
        if (at >= 0) {
            String uidPart = trimmed.substring(at + 1).trim();
            if (uidPart.isEmpty()) return null;
            try {
                userId = Integer.parseInt(uidPart);
                if (userId < 0) return null;
            } catch (NumberFormatException e) {
                return null;
            }
            trimmed = trimmed.substring(0, at).trim();
            if (trimmed.isEmpty()) return null;
        }

        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            String pkg = trimmed.substring(0, colon).trim();
            String suffix = trimmed.substring(colon + 1).trim();
            if (pkg.isEmpty()) return null;
            if (suffix.isEmpty()) {
                return new Target(pkg, pkg, false, userId);
            }
            return new Target(pkg, pkg + ":" + suffix, true, userId);
        }
        return new Target(trimmed, trimmed, false, userId);
    }

    public static String endpointKey(String pkg, String processName) {
        String p = pkg == null ? "" : pkg.trim();
        String proc = normalizeProcessName(p, processName);
        return p + "|" + proc;
    }

    public static String endpointKey(String pkg, String processName, int userId) {
        return endpointKey(pkg, processName) + "|" + Math.max(0, userId);
    }

    public static String normalizeProcessName(String pkg, String rawProcess) {
        String safePkg = pkg == null ? "" : pkg.trim();
        if (rawProcess == null || rawProcess.trim().isEmpty()) return safePkg;
        String p = rawProcess.trim();
        if (p.equals(safePkg) || p.startsWith(safePkg + ":")) return p;
        return safePkg;
    }

    public static String defaultPayloadDir(String pkg) {
        return "/data/user/0/" + pkg + "/files/" + DATA_DIR_NAME;
    }

    public static String defaultPayloadDir(String pkg, String processName) {
        String base = defaultPayloadDir(pkg);
        String proc = normalizeProcessName(pkg, processName);
        if (proc.equals(pkg)) return base;
        String suffix = proc.startsWith(pkg + ":") ? proc.substring(pkg.length() + 1) : proc;
        String safe = suffix.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.isEmpty()) safe = "sub";
        return base + "/proc_" + safe;
    }

    public static String normalizeBaseDir(String baseDir, String pkg, String processName) {
        if (baseDir != null) {
            String trimmed = baseDir.trim();
            while (trimmed.endsWith("/") && trimmed.length() > 1) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            if (!trimmed.isEmpty() && trimmed.startsWith("/")
                    && !trimmed.contains("..") && !trimmed.contains("\n") && !trimmed.contains("\r")) {
                return trimmed;
            }
        }
        return defaultPayloadDir(pkg, processName);
    }

    public static String storeDirFromBase(String baseDir) {
        return baseDir + "/" + SUBDIR_STORE;
    }

    public static String ipcSocketFromBase(String baseDir) {
        return baseDir + "/" + IPC_SOCKET_NAME;
    }

    public static boolean isValidPackageName(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        return !trimmed.isEmpty()
                && trimmed.length() <= 192
                && !SHORTCUTX_PACKAGE.equals(trimmed)
                && SAFE_PKG_PATTERN.matcher(trimmed).matches();
    }

    /** Validates that an APK path looks like an installed ShortcutX base.apk under /data/app/. */
    public static boolean isTrustedModuleApk(String path) {
        if (path == null) return false;
        String p = path.trim();
        return p.startsWith("/data/app/")
                && (p.contains("/" + SHORTCUTX_PACKAGE + "-")
                        || p.contains("/" + SHORTCUTX_PACKAGE + "/"))
                && p.endsWith(".apk")
                && !p.contains("..");
    }

    public static String sanitizeId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        return SAFE_ID_PATTERN.matcher(s).matches() ? s : null;
    }

    /** Constant-time token comparison. */
    public static boolean tokenEquals(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }
}
