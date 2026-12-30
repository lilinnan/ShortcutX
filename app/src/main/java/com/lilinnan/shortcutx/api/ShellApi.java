package com.lilinnan.shortcutx.api;

import com.lilinnan.shortcutx.core.RootShell;

import org.json.JSONObject;

/**
 * Root shell execution exposed as {@code api.shell}.
 *
 * <p>Backed by the unified {@link RootShell} executor with timeout enforcement and cooperative
 * cancellation whenever the owning script is stopped.</p>
 */
public final class ShellApi {

    private final ApiHost mHost;

    public ShellApi(ApiHost host) {
        this.mHost = host;
    }

    /** Executes a Root shell command ({@code su -c}) inside the App's mount namespace and returns stdout/stderr. */
    public String exec(String command) {
        return exec(command, RootShell.DEFAULT_TIMEOUT_MS);
    }

    /** Executes a Root shell command ({@code su -c}) with a custom timeout in milliseconds. */
    public String exec(String command, long timeoutMs) {
        RootShell.Result r = RootShell.exec(false, command, timeoutMs, mHost.processTracker());
        if (!r.error.isEmpty() && !r.canceled) {
            mHost.log("shell.exec error: " + r.error);
        }
        return r.output;
    }

    /** Executes a Root shell command ({@code su -mm -c}) in the global mount namespace. */
    public String execMaster(String command) {
        return execMaster(command, RootShell.DEFAULT_TIMEOUT_MS);
    }

    /** Executes a Root shell command ({@code su -mm -c}) with a custom timeout in milliseconds. */
    public String execMaster(String command, long timeoutMs) {
        RootShell.Result r = RootShell.exec(true, command, timeoutMs, mHost.processTracker());
        if (!r.error.isEmpty() && !r.canceled) {
            mHost.log("shell.execMaster error: " + r.error);
        }
        return r.output;
    }

    /**
     * Structured Root shell execution returning {@code { ok, exitCode, output, timedOut, canceled, error }}.
     */
    public Object run(String command) {
        return run(command, false, RootShell.DEFAULT_TIMEOUT_MS);
    }

    public Object run(String command, boolean masterNamespace) {
        return run(command, masterNamespace, RootShell.DEFAULT_TIMEOUT_MS);
    }

    public Object run(String command, boolean masterNamespace, long timeoutMs) {
        RootShell.Result r = RootShell.exec(masterNamespace, command, timeoutMs, mHost.processTracker());
        JSONObject o = new JSONObject();
        try {
            o.put("ok", r.isOk());
            o.put("exitCode", r.exitCode);
            o.put("output", r.output);
            o.put("timedOut", r.timedOut);
            o.put("canceled", r.canceled);
            o.put("error", r.error);
        } catch (Throwable ignored) {
        }
        return mHost.toJs(o);
    }

    /** Quotes a string safely for POSIX single-quoted shell arguments. */
    public String quote(String s) {
        return RootShell.quote(s);
    }
}
