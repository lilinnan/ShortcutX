package com.lilinnan.shortcutx.frida;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Hardened Root shell helper reserved strictly for host maintenance &amp; liveness probing
 * ({@code pidof}, {@code alive.json} read, {@code .early}/{@code .processes} marker pre-sync,
 * and runtime directory cleanup).
 *
 * <p>No IPC mailbox traffic uses Root shell; all runtime RPC and callbacks travel over Binder.</p>
 */
public final class FridaRootShell {

    private static final String TAG = "ShortcutX-FridaRoot";
    private static final long DEFAULT_TIMEOUT_MS = 4500L;

    /** {@code null} = not yet probed, {@code true} = supports {@code --mount-master}, {@code false} = plain {@code su -c}. */
    private static volatile Boolean sSupportsMountMaster = null;

    public static final class SuResult {
        public final boolean suAvailable;
        public final int code;
        public final String out;

        SuResult(boolean suAvailable, int code, String out) {
            this.suAvailable = suAvailable;
            this.code = code;
            this.out = out == null ? "" : out;
        }
    }

    public static final class PidofBatchResult {
        public final boolean suAvailable;
        /** Map of {@code processName -> all running PIDs} (may contain multiple PIDs across users). */
        public final Map<String, List<Integer>> runningPids;

        PidofBatchResult(boolean suAvailable, Map<String, List<Integer>> runningPids) {
            this.suAvailable = suAvailable;
            this.runningPids = runningPids;
        }
    }

    private FridaRootShell() {
    }

    public static SuResult exec(String cmd, byte[] stdin) {
        return exec(cmd, stdin, DEFAULT_TIMEOUT_MS);
    }

    public static SuResult exec(String cmd, byte[] stdin, long timeoutMs) {
        Boolean mountMaster = sSupportsMountMaster;
        if (mountMaster == null) {
            SuResult r = runProcess(new String[]{"su", "--mount-master", "-c", cmd}, stdin, timeoutMs);
            if (!r.suAvailable) {
                return r;
            }
            if (r.code != 0 && isInvalidOptionOutput(r.out)) {
                sSupportsMountMaster = Boolean.FALSE;
                return runProcess(new String[]{"su", "-c", cmd}, stdin, timeoutMs);
            }
            sSupportsMountMaster = Boolean.TRUE;
            return r;
        }
        String[] argv = mountMaster
                ? new String[]{"su", "--mount-master", "-c", cmd}
                : new String[]{"su", "-c", cmd};
        return runProcess(argv, stdin, timeoutMs);
    }

    private static boolean isInvalidOptionOutput(String out) {
        if (out == null || out.isEmpty()) return false;
        return out.contains("unknown option")
                || out.contains("invalid option")
                || out.contains("Usage:")
                || out.contains("usage:");
    }

    /**
     * Checks whether a non-zero exit indicates {@code su} itself failed (missing binary or denied
     * elevation), without misclassifying a child command's stdout that happens to contain text like
     * "Permission denied".
     */
    static boolean isSuInvocationFailure(int exitCode, String output) {
        if (exitCode == 126 || exitCode == 127) return true;
        if (exitCode == 0 || output == null) return false;
        String trimmed = output.trim();
        return "Permission denied".equals(trimmed)
                || trimmed.startsWith("su:")
                || trimmed.contains("su: Permission denied");
    }

    private static SuResult runProcess(String[] argv, byte[] stdin, long timeoutMs) {
        Process p = null;
        try {
            p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            final Process proc = p;
            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();

            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        outBuf.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {
                }
            }, "shortcutx-su-read");
            reader.setDaemon(true);
            reader.start();

            try (OutputStream os = proc.getOutputStream()) {
                if (stdin != null && stdin.length > 0) {
                    os.write(stdin);
                    os.flush();
                }
            } catch (Throwable ignored) {
            }

            long waitMs = Math.max(500L, timeoutMs);
            boolean finished = proc.waitFor(waitMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.destroyForcibly();
                Log.w(TAG, "su command timed out after " + waitMs + "ms");
                return new SuResult(false, -1, "");
            }
            try {
                reader.join(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            int code = proc.exitValue();
            String output = new String(outBuf.toByteArray(), StandardCharsets.UTF_8);
            if (isSuInvocationFailure(code, output)) {
                return new SuResult(false, code, output);
            }
            return new SuResult(true, code, output);
        } catch (Throwable t) {
            return new SuResult(false, -1, "");
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static String shQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\\''")) + "'";
    }

    public static String readFile(String path) {
        SuResult r = exec("cat " + shQuote(path) + " 2>/dev/null", null);
        if (!r.suAvailable || r.code != 0 || r.out.isEmpty()) return null;
        return r.out;
    }

    public static void syncEarlyMarker(String rootDir, boolean early) {
        if (rootDir == null || rootDir.isEmpty()) return;
        String d = shQuote(rootDir);
        String marker = shQuote(rootDir + "/" + FridaProtocol.EARLY_MARKER);
        if (early) {
            exec("[ -d " + d + " ] && (: > " + marker + " && chmod 644 " + marker + ")", null);
        } else {
            exec("[ -f " + marker + " ] && rm -f " + marker, null);
        }
    }

    /** Pre-syncs the target App's {@code .processes} marker via Root so child processes started
     *  before the main process can still be injected. */
    public static void syncProcessesMarker(String rootDir, List<String> processes) {
        if (rootDir == null || rootDir.isEmpty()) return;
        String d = shQuote(rootDir);
        String markerPath = rootDir + "/" + FridaProtocol.PROCESSES_MARKER;
        String marker = shQuote(markerPath);
        StringBuilder sb = new StringBuilder();
        if (processes != null) {
            for (String p : processes) {
                if (p != null && !p.trim().isEmpty()) sb.append(p.trim()).append('\n');
            }
        }
        if (sb.length() == 0) {
            exec("[ -f " + marker + " ] && rm -f " + marker, null);
            return;
        }
        String tmp = shQuote(markerPath + ".su.tmp");
        String shell = "[ -d " + d + " ] && cat > " + tmp
                + " && chmod 644 " + tmp + " && mv -f " + tmp + " " + marker;
        exec(shell, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Best-effort removal of the injected runtime directory (gadget so + config + store + markers). */
    public static void cleanupTargetRuntime(String rootDir) {
        if (rootDir == null || rootDir.isEmpty()) return;
        String d = rootDir.trim();
        if (!d.startsWith("/data/") || !d.endsWith("/files/" + FridaProtocol.DATA_DIR_NAME) || d.contains("..")) {
            return;
        }
        exec("rm -rf " + shQuote(d), null);
    }

    /** Checks running PIDs for a batch of process names in a single {@code su} invocation. */
    public static PidofBatchResult batchPidof(List<String> processNames) {
        if (processNames == null || processNames.isEmpty()) {
            return new PidofBatchResult(true, Collections.emptyMap());
        }
        final String sentinel = "__SX_PIDOF_OK__";
        StringBuilder cmd = new StringBuilder();
        for (String proc : processNames) {
            if (proc == null || proc.trim().isEmpty()) continue;
            String q = shQuote(proc.trim());
            cmd.append("p=$(pidof ").append(q).append(" 2>/dev/null); ")
                    .append("[ -n \"$p\" ] && echo ").append(q).append("=\"$p\"; ");
        }
        cmd.append("echo ").append(sentinel);
        SuResult r = exec(cmd.toString(), null);
        if (!r.suAvailable || !r.out.contains(sentinel)) {
            return new PidofBatchResult(false, Collections.emptyMap());
        }
        Map<String, List<Integer>> map = new HashMap<>();
        for (String line : r.out.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || sentinel.equals(trimmed)) continue;
            int idx = trimmed.indexOf('=');
            if (idx <= 0) continue;
            String procName = trimmed.substring(0, idx).trim();
            String pids = trimmed.substring(idx + 1).trim();
            if (procName.isEmpty() || pids.isEmpty()) continue;
            List<Integer> parsed = map.get(procName);
            if (parsed == null) {
                parsed = new java.util.ArrayList<>();
                map.put(procName, parsed);
            }
            for (String token : pids.split("\\s+")) {
                try {
                    int pid = Integer.parseInt(token);
                    if (pid > 0 && !parsed.contains(pid)) parsed.add(pid);
                } catch (Throwable ignored) {
                }
            }
        }
        return new PidofBatchResult(true, map);
    }
}
