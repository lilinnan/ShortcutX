package com.lilinnan.shortcutx.api;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.lilinnan.shortcutx.ScriptApi;
import com.lilinnan.shortcutx.core.RootShell;
import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import org.mozilla.javascript.Scriptable;

import java.net.HttpURLConnection;

/**
 * Internal shared execution context passed to every modular {@code api.*} sub-object.
 */
public final class ApiHost {

    private static final Handler SHARED_MAIN_HANDLER = new Handler(Looper.getMainLooper());

    public final Context context;
    public final String scriptId;
    public final String runToken;
    public final Scriptable scope;
    public final Handler mainHandler = SHARED_MAIN_HANDLER;
    public final ScriptApi root;
    public final ScriptExecution execution;

    public ApiHost(Context context, String scriptId, String runToken, Scriptable scope, ScriptApi root) {
        this(context, scriptId, runToken, scope, root, null);
    }

    public ApiHost(Context context, String scriptId, String runToken, Scriptable scope,
                   ScriptApi root, ScriptExecution execution) {
        this.context = context.getApplicationContext();
        this.scriptId = (scriptId == null || scriptId.trim().isEmpty()) ? null : scriptId.trim();
        this.runToken = runToken == null ? "" : runToken;
        this.scope = scope;
        this.root = root;
        this.execution = execution;
    }

    public void log(String message) {
        root.log(message);
    }

    public String shell(String command) {
        return root.shell.exec(command);
    }

    public RootShell.ProcessTracker processTracker() {
        return execution;
    }

    public boolean isStopped() {
        return execution != null && execution.isStopped();
    }

    public void trackConnection(HttpURLConnection conn) {
        if (execution != null) execution.trackConnection(conn);
    }

    public void untrackConnection(HttpURLConnection conn) {
        if (execution != null) execution.untrackConnection(conn);
    }

    public void awaitKeepAlive(String packageName) {
        if (execution != null) execution.awaitKeepAliveForPackage(packageName);
    }

    public Object toJs(Object value) {
        return RhinoBridge.toJs(value, scope);
    }
}
