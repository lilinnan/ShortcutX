package com.lilinnan.shortcutx.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Unified Root shell executor shared across {@code ShellApi}, {@code AppPowerManager}, and
 * internal host utilities.
 *
 * <p>Guarantees bounded execution via explicit timeouts, captures {@code exitCode}, prevents
 * shell injection through {@link #quote(String)}, and allows active script runs to track and
 * forcibly terminate in-flight {@code su} child processes when cancelled.</p>
 */
public final class RootShell {

    public static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final int MAX_OUTPUT_CHARS = 2 * 1024 * 1024;

    public static final class Result {
        public final int exitCode;
        public final String output;
        public final boolean timedOut;
        public final boolean canceled;
        public final String error;

        public Result(int exitCode, String output, boolean timedOut, boolean canceled, String error) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
            this.timedOut = timedOut;
            this.canceled = canceled;
            this.error = error == null ? "" : error;
        }

        public boolean isOk() {
            return exitCode == 0 && !timedOut && !canceled && error.isEmpty();
        }
    }

    public interface ProcessTracker {
        void onStart(Process p);
        void onEnd(Process p);
        boolean isCanceled();
    }

    private RootShell() {
    }

    /** Safely quotes an arbitrary string for POSIX single-quoted shell arguments. */
    public static String quote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    public static Result exec(String command) {
        return exec(false, command, DEFAULT_TIMEOUT_MS, null);
    }

    public static Result exec(boolean masterNamespace, String command, long timeoutMs) {
        return exec(masterNamespace, command, timeoutMs, null);
    }

    public static Result exec(boolean masterNamespace, String command, long timeoutMs, ProcessTracker tracker) {
        if (command == null || command.trim().isEmpty()) {
            return new Result(0, "", false, false, "");
        }
        if (tracker != null && tracker.isCanceled()) {
            return new Result(-1, "", false, true, "脚本已停止");
        }
        long effectiveTimeout = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        Process process = null;
        Thread readerThread = null;
        final StringBuilder sb = new StringBuilder();
        try {
            ProcessBuilder pb = masterNamespace
                    ? new ProcessBuilder("su", "-mm", "-c", command)
                    : new ProcessBuilder("su", "-c", command);
            pb.redirectErrorStream(true);
            process = pb.start();
            if (tracker != null) {
                tracker.onStart(process);
                if (tracker.isCanceled()) {
                    process.destroyForcibly();
                    return new Result(-1, "", false, true, "脚本已停止");
                }
            }

            final Process pRef = process;
            readerThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(pRef.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (sb) {
                            if (sb.length() < MAX_OUTPUT_CHARS) {
                                if (sb.length() > 0) sb.append('\n');
                                sb.append(line);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "shortcutx-su-read");
            readerThread.setDaemon(true);
            readerThread.start();

            boolean finished = process.waitFor(effectiveTimeout, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                try {
                    readerThread.join(300L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                boolean canceled = tracker != null && tracker.isCanceled();
                String out;
                synchronized (sb) {
                    out = sb.toString().trim();
                }
                return new Result(-1, out, !canceled, canceled,
                        canceled ? "脚本已停止" : ("命令执行超时 (" + effectiveTimeout + "ms)"));
            }

            try {
                readerThread.join(1000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            int code = process.exitValue();
            boolean canceled = tracker != null && tracker.isCanceled();
            String out;
            synchronized (sb) {
                out = sb.toString().trim();
            }
            return new Result(code, out, false, canceled, canceled ? "脚本已停止" : "");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            boolean canceled = tracker != null && tracker.isCanceled();
            String out;
            synchronized (sb) {
                out = sb.toString().trim();
            }
            return new Result(-1, out, false, canceled, canceled ? "脚本已停止" : "命令被中断");
        } catch (Throwable t) {
            return new Result(-1, "", false, false, t.getMessage() == null ? String.valueOf(t) : t.getMessage());
        } finally {
            if (process != null) {
                if (tracker != null) {
                    try {
                        tracker.onEnd(process);
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    if (process.isAlive()) process.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static String execOutput(String command) {
        return exec(false, command, DEFAULT_TIMEOUT_MS, null).output;
    }

    public static int execExitCode(String command) {
        return exec(false, command, DEFAULT_TIMEOUT_MS, null).exitCode;
    }
}
