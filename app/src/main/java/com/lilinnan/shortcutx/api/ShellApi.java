package com.lilinnan.shortcutx.api;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Root shell execution exposed as {@code api.shell}.
 */
public final class ShellApi {

    private final ApiHost mHost;

    public ShellApi(ApiHost host) {
        this.mHost = host;
    }

    /** Executes a Root shell command (`su -c`) inside the App's mount namespace. */
    public String exec(String command) {
        return runSu(false, command);
    }

    /** Executes a Root shell command (`su -mm -c`) in the global mount namespace (can access other Apps' /data/data). */
    public String execMaster(String command) {
        return runSu(true, command);
    }

    private String runSu(boolean master, String command) {
        if (command == null || command.trim().isEmpty()) return "";
        Process process = null;
        try {
            ProcessBuilder pb = master
                    ? new ProcessBuilder("su", "-mm", "-c", command)
                    : new ProcessBuilder("su", "-c", command);
            process = pb.redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            process.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            mHost.log((master ? "shell.execMaster" : "shell.exec") + " error: " + t.getMessage());
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }
}
