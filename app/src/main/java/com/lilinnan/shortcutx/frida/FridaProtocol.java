package com.lilinnan.shortcutx.frida;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;

/**
 * Shared protocol constants, target addressing, and security validation helpers
 * for the ShortcutX bidirectional Frida bridge.
 *
 * <p>Target addressing supports both main-process shorthand ({@code "com.example.app"})
 * and explicit child-process targets ({@code "com.example.app:tools"}).</p>
 */
public final class FridaProtocol {

    public static final String SHORTCUTX_PACKAGE = "com.lilinnan.shortcutx";
    public static final String FRIDA_PROVIDER_AUTHORITY = "com.lilinnan.shortcutx.frida.provider";

    public static final String ACTION_CMD = "com.lilinnan.shortcutx.action.FRIDA_CMD";
    public static final String ACTION_REPLY = "com.lilinnan.shortcutx.action.FRIDA_REPLY";
    public static final String ACTION_EVENT = "com.lilinnan.shortcutx.action.FRIDA_EVENT";
    public static final String ACTION_CALLBACK = "com.lilinnan.shortcutx.action.FRIDA_CALLBACK";
    public static final String ACTION_CALLBACK_REPLY = "com.lilinnan.shortcutx.action.FRIDA_CALLBACK_REPLY";
    public static final String ACTION_NEED_SCRIPT = "com.lilinnan.shortcutx.action.FRIDA_NEED_SCRIPT";
    public static final String ACTION_SCRIPT = "com.lilinnan.shortcutx.action.FRIDA_SCRIPT";

    public static final String DATA_DIR_NAME = "shortcutx";
    public static final String SUBDIR_INBOX = "inbox";
    public static final String SUBDIR_OUTBOX = "outbox";
    public static final String SUBDIR_CB_INBOX = "cb_inbox";
    public static final String SUBDIR_STORE = "store";
    public static final String IPC_SOCKET_NAME = "s.sock";
    public static final String EARLY_MARKER = ".early";
    public static final String PROCESSES_MARKER = ".processes";

    /** Payloads above this char threshold spill to outbox file to stay well under Binder limits. */
    public static final int INLINE_PAYLOAD_LIMIT = 180_000;
    /** Max framed Unix domain socket payload (16 MB). */
    public static final int MAX_SOCKET_FRAME_BYTES = 16 * 1024 * 1024;
    /** Linux sockaddr_un.sun_path is 108 bytes including NUL terminator; keep safe margin. */
    public static final int MAX_UNIX_SOCKET_PATH_BYTES = 96;

    public static final String ASSET_BRIDGE_TEMPLATE = "frida_bridge.js";
    public static final String ASSET_JAVA_BRIDGE = "frida_java_bridge.js";

    // --- A-1 cross-process IBinder channel transaction codes ---
    /** Host -> target: small JSON frame (cmd / cb_reply) delivered oneway. */
    public static final int TX_TARGET_FRAME = 0x53580101;
    /** Host -> target: JSON meta (with {@code __pfdField}) + ParcelFileDescriptor read end for payload. */
    public static final int TX_TARGET_FRAME_PFD = 0x53580102;
    /** Target -> host: small JSON frame (ack / reply / event / callback) delivered oneway. */
    public static final int TX_HOST_FRAME = 0x53580201;
    /** Target -> host: JSON meta (with {@code __pfdField}) + ParcelFileDescriptor read end for payload. */
    public static final int TX_HOST_FRAME_PFD = 0x53580202;
    /** Target -> host: synchronous reverse callback (sx.callSync); host writes response string to reply Parcel. */
    public static final int TX_HOST_SYNC_CALLBACK = 0x53580203;

    public static final String BINDER_KEY_TARGET = "targetBinder";
    public static final String BINDER_KEY_HOST = "hostBinder";
    public static final String BINDER_PFD_FIELD = "__pfdField";

    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final Pattern SAFE_PKG_PATTERN = Pattern.compile("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$");
    private static final Pattern SAFE_CB_FILE_PATTERN = Pattern.compile("^cb_[a-zA-Z0-9_-]{1,64}\\.json$");
    private static final Pattern SAFE_REPLY_FILE_PATTERN = Pattern.compile("^reply_[a-zA-Z0-9_-]{1,64}\\.json$");

    /**
     * Parsed target specification supporting {@code "pkg"} (main process) and
     * {@code "pkg:suffix"} (specific child process).
     */
    public static final class Target {
        public final String pkg;
        public final String processName;
        public final boolean explicitProcess;

        public Target(String pkg, String processName, boolean explicitProcess) {
            this.pkg = pkg;
            this.processName = processName;
            this.explicitProcess = explicitProcess;
        }

        public String endpointKey() {
            return FridaProtocol.endpointKey(pkg, processName);
        }

        public boolean isMainProcess() {
            return pkg.equals(processName);
        }
    }

    private FridaProtocol() {
    }

    /** Parses {@code "com.foo.app"} or {@code "com.foo.app:tools"} into a normalized {@link Target}. */
    public static Target parseTarget(String rawTarget) {
        if (rawTarget == null) return null;
        String trimmed = rawTarget.trim();
        if (trimmed.isEmpty()) return null;
        int colon = trimmed.indexOf(':');
        if (colon > 0) {
            String pkg = trimmed.substring(0, colon).trim();
            String suffix = trimmed.substring(colon + 1).trim();
            if (pkg.isEmpty()) return null;
            if (suffix.isEmpty()) {
                return new Target(pkg, pkg, false);
            }
            return new Target(pkg, pkg + ":" + suffix, true);
        }
        return new Target(trimmed, trimmed, false);
    }

    public static String endpointKey(String pkg, String processName) {
        String p = pkg == null ? "" : pkg.trim();
        String proc = normalizeProcessName(p, processName);
        return p + "|" + proc;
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

    public static boolean isValidPackageName(String pkg) {
        if (pkg == null) return false;
        String trimmed = pkg.trim();
        return !trimmed.isEmpty()
                && trimmed.length() <= 192
                && !SHORTCUTX_PACKAGE.equals(trimmed)
                && SAFE_PKG_PATTERN.matcher(trimmed).matches();
    }

    public static String sanitizeId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        return SAFE_ID_PATTERN.matcher(s).matches() ? s : null;
    }

    public static boolean isSafeCallbackFile(String fileName) {
        return fileName != null && SAFE_CB_FILE_PATTERN.matcher(fileName.trim()).matches();
    }

    public static boolean isSafeReplyFile(String fileName) {
        return fileName != null && SAFE_REPLY_FILE_PATTERN.matcher(fileName.trim()).matches();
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
