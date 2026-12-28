package com.lilinnan.shortcutx.api;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.lilinnan.shortcutx.ScriptApi;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import org.mozilla.javascript.Scriptable;

/**
 * Internal shared execution context passed to every modular {@code api.*} sub-object.
 */
public final class ApiHost {

    public final Context context;
    public final String scriptId;
    public final String runToken;
    public final Scriptable scope;
    public final Handler mainHandler = new Handler(Looper.getMainLooper());
    public final ScriptApi root;

    public ApiHost(Context context, String scriptId, String runToken, Scriptable scope, ScriptApi root) {
        this.context = context.getApplicationContext();
        this.scriptId = (scriptId == null || scriptId.trim().isEmpty()) ? null : scriptId.trim();
        this.runToken = runToken == null ? "" : runToken;
        this.scope = scope;
        this.root = root;
    }

    public void log(String message) {
        root.log(message);
    }

    public String shell(String command) {
        return root.shell.exec(command);
    }

    public Object toJs(Object value) {
        return RhinoBridge.toJs(value, scope);
    }
}
