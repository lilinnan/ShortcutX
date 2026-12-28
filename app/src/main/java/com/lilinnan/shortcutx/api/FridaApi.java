package com.lilinnan.shortcutx.api;

import com.lilinnan.shortcutx.FridaHub;
import com.lilinnan.shortcutx.dialog.RhinoBridge;
import com.lilinnan.shortcutx.frida.FridaStore;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Per-script isolated Frida injection runtime API exposed as {@code api.frida}.
 * All methods return native JS objects (no manual {@code JSON.parse} needed), and {@link #call}
 * accepts either a native JS array or a JSON array string for {@code args}.
 */
public final class FridaApi {

    private final ApiHost mHost;

    public FridaApi(ApiHost host) {
        this.mHost = host;
    }

    public Object check() {
        return parseToJs(FridaHub.checkJson(mHost.context));
    }

    public Object setScript(String packageName, String jsCode) {
        JSONObject out = new JSONObject();
        try {
            if (packageName == null || packageName.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "包名不能为空");
                return mHost.toJs(out);
            }
            String pkg = packageName.trim();
            if (mHost.context.getPackageName().equals(pkg)) {
                out.put("ok", false);
                out.put("error", "不能注入 ShortcutX 自身");
                return mHost.toJs(out);
            }
            String code = jsCode == null ? "" : jsCode;
            if (mHost.scriptId != null) {
                FridaStore.setScriptForOwner(mHost.context, mHost.scriptId, pkg, code);
            } else {
                FridaStore.setScript(mHost.context, pkg, code);
            }
            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("scriptLength", code.length());
            out.put("note", "已保存。请确认 LSPosed 作用域已勾选该应用，然后重启目标 App（如 api.app.start）使脚本生效");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return mHost.toJs(out);
    }

    public Object getScript(String packageName) {
        JSONObject out = new JSONObject();
        try {
            String script = null;
            if (packageName != null) {
                String pkg = packageName.trim();
                script = mHost.scriptId != null
                        ? FridaStore.getScriptForOwner(mHost.context, mHost.scriptId, pkg)
                        : FridaStore.getScript(mHost.context, pkg);
            }
            out.put("ok", true);
            out.put("pkg", packageName == null ? "" : packageName);
            out.put("configured", script != null);
            out.put("script", script == null ? "" : script);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return mHost.toJs(out);
    }

    public Object removeScript(String packageName) {
        JSONObject out = new JSONObject();
        try {
            boolean removed = false;
            if (packageName != null) {
                String pkg = packageName.trim();
                removed = mHost.scriptId != null
                        ? FridaStore.removeScriptForOwner(mHost.context, mHost.scriptId, pkg)
                        : FridaStore.removeScript(mHost.context, pkg);
            }
            out.put("ok", true);
            out.put("pkg", packageName == null ? "" : packageName);
            out.put("removed", removed);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return mHost.toJs(out);
    }

    public Object status(String packageName) {
        return parseToJs(statusJson(packageName));
    }

    /** Java helper returning raw status JSON string (for editor console). */
    public String statusJson(String packageName) {
        return FridaHub.statusJson(mHost.context, mHost.scriptId, packageName == null ? "" : packageName.trim());
    }

    public Object list() {
        return parseToJs(FridaHub.listJson(mHost.context, mHost.scriptId));
    }

    public Object call(String packageName, String method) {
        return call(packageName, method, null, 0);
    }

    public Object call(String packageName, String method, Object args) {
        return call(packageName, method, args, 0);
    }

    /** Calls an exported handler in the target App. {@code args} accepts a JS array or JSON array string. */
    public Object call(String packageName, String method, Object args, int timeoutMs) {
        String argsJson;
        if (RhinoBridge.isNullOrUndefined(args)) {
            argsJson = "[]";
        } else if (args instanceof CharSequence) {
            String s = args.toString().trim();
            argsJson = s.isEmpty() ? "[]" : s;
        } else {
            JSONArray arr = RhinoBridge.toJsonArray(args);
            argsJson = arr.toString();
        }
        String raw = FridaHub.call(mHost.context, mHost.scriptId, packageName, method, argsJson, timeoutMs);
        return parseToJs(raw);
    }

    private Object parseToJs(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return null;
        try {
            String t = rawJson.trim();
            if (t.startsWith("[")) return mHost.toJs(new JSONArray(t));
            if (t.startsWith("{")) return mHost.toJs(new JSONObject(t));
        } catch (Throwable ignored) {
        }
        return rawJson;
    }
}
