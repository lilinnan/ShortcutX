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
 * Hardened Root shell helper for Frida fallback mailbox I/O, liveness verification, and
 * {@code .early} marker pre-sync.
 *
 * <p>Key improvements over naive {@code ProcessBuilder("su", ...)} calls:</p>
 * <ul>
 *   <li>Caches whether {@code su --mount-master} is supported instead of double-forking on every call.</li>
 *   <li>Enforces strict execution timeouts so a hung {@code su} prompt never blocks threads forever.</li>
 *   <li>Explicitly distinguishes {@code suAvailable=false} (root error/timeout) from a genuine
 *       empty {@code pidof} result, preventing false offline status wipes.</li>
 * </ul>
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
            // Permission denied / su binary missing usually returns 126/127 or explicit denied message
            if (code == 126 || code == 127 || output.contains("Permission denied")) {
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

    public static boolean writeAtomicFile(String dir, String fileName, byte[] payload, String tmpSuffix) {
        try {
            String d = shQuote(dir);
            String tmp = shQuote(dir + "/" + fileName + tmpSuffix);
            String dst = shQuote(dir + "/" + fileName);
            String shell = "[ -d " + d + " ] && cat > " + tmp + " && chmod 644 " + tmp + " && mv -f " + tmp + " " + dst;
            SuResult r = exec(shell, payload);
            if (!r.suAvailable || r.code != 0) {
                Log.w(TAG, "writeAtomicFile failed rc=" + r.code + " avail=" + r.suAvailable);
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "writeAtomicFile error: " + t.getMessage());
            return false;
        }
    }

    public static String readFile(String path) {
        SuResult r = exec("cat " + shQuote(path) + " 2>/dev/null", null);
        if (!r.suAvailable || r.code != 0 || r.out.isEmpty()) return null;
        return r.out;
    }

    public static String readAndDeleteFile(String path) {
        String q = shQuote(path);
        SuResult r = exec("if [ -f " + q + " ]; then cat " + q + " && rm -f " + q + "; fi", null);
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
        // Strict safety guard: only ever remove a target App's files/shortcutx directory.
        if (!d.startsWith("/data/") || !d.endsWith("/files/" + FridaProtocol.DATA_DIR_NAME) || d.contains("..")) {
            return;
        }
        exec("rm -rf " + shQuote(d), null);
    }

    /**
     * Checks running PIDs for a batch of process names in a single {@code su} invocation.
     * Uses an explicit sentinel line so root failure is never mistaken for "all processes dead".
     *
     * <p>Output uses {@code proc=pid1 pid2 ...} (process names cannot contain {@code '='}),
     * unlike the legacy {@code proc:pids} format that broke on child processes like
     * {@code com.foo.app:tools} because the first {@code ':'} was consumed as separator.</p>
     */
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
