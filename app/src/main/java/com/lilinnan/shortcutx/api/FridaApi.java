package com.lilinnan.shortcutx.api;

import com.lilinnan.shortcutx.FridaHub;
import com.lilinnan.shortcutx.dialog.RhinoBridge;
import com.lilinnan.shortcutx.frida.FridaStore;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Function;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-script isolated bidirectional Frida runtime API exposed as {@code api.frida}.
 * All methods return native JS objects (no manual {@code JSON.parse} needed), and {@link #call}
 * accepts either a native JS array or a JSON array string for {@code args}.
 *
 * <p>Reverse callbacks from the target App ({@code sx.call} / {@code sx.callSync} / {@code sx.emit})
 * are handled via top-level {@link #on(String, Object)} registrations (symmetric with target-side
 * {@code sx.export}), fallback {@code function onFrida(ctx)}, in-flight {@link #waitEvent}, or
 * race-free {@link #subscribe(String, String)} handles.</p>
 */
public final class FridaApi {

    /**
     * Race-free event subscription handle returned by {@link #subscribe(String, String)}.
     * Automatically closed when the current script run finishes.
     */
    public static final class EventSubscription {
        private final ApiHost mHost;
        private final String mSubKey;

        EventSubscription(ApiHost host, String subKey) {
            this.mHost = host;
            this.mSubKey = subKey;
        }

        public Object waitEvent() {
            return waitEvent(5000);
        }

        public Object waitEvent(int timeoutMs) {
            JSONObject evt = FridaHub.waitForSubscription(mSubKey, timeoutMs);
            return evt == null ? null : mHost.toJs(evt);
        }

        /** Alias for {@link #waitEvent(int)} to keep script code concise. */
        public Object next() {
            return waitEvent(5000);
        }

        public Object next(int timeoutMs) {
            return waitEvent(timeoutMs);
        }

        public void close() {
            FridaHub.closeSubscription(mSubKey);
        }
    }

    private final ApiHost mHost;
    private final Map<String, Function> mCallbackHandlers = new LinkedHashMap<>();

    public FridaApi(ApiHost host) {
        this.mHost = host;
    }

    /**
     * Registers a reverse callback handler for {@code action} (or {@code "*"} as wildcard).
     * Call at top-level of {@code script.js}, symmetric with {@code sx.export} in {@code frida_<pkg>.js}.
     * <ul>
     *   <li>Exact match: {@code fn(...args)} with {@code this} bound to event context.</li>
     *   <li>Wildcard {@code "*"}: {@code fn(ev)} where {@code ev} (and {@code this}) is
     *       {@code { pkg, action, mode, callId, args, data }}.</li>
     * </ul>
     *
     * <p>Note: host scripts should keep top-level code side-effect free because every reverse
     * callback re-executes the script body in a fresh Rhino scope; use {@code api.store} to share
     * state across callbacks, and register listeners at top level so unhandled actions can be
     * filtered statically without entering Rhino.</p>
     */
    public void on(String action, Object handler) {
        if (action == null || action.trim().isEmpty()) return;
        if (handler instanceof Function) {
            mCallbackHandlers.put(action.trim(), (Function) handler);
        }
    }

    /** Internal lookup used by {@link com.lilinnan.shortcutx.ScriptEngine} during reverse callback dispatch. */
    public Function findCallbackHandler(String action) {
        if (action == null) return null;
        return mCallbackHandlers.get(action.trim());
    }

    /**
     * Creates a pre-emptive event subscription before invoking {@link #call} to eliminate
     * emit-before-wait races. Call {@code sub.next(timeoutMs)} (or {@code sub.waitEvent(timeoutMs)})
     * and {@code sub.close()} when done.
     */
    public EventSubscription subscribe(String packageName) {
        return subscribe(packageName, null);
    }

    public EventSubscription subscribe(String packageName, String actionFilter) {
        return subscribe(packageName, actionFilter, false);
    }

    /**
     * @param exclusive when {@code true}, events consumed by this subscription are NOT also
     *                  dispatched to {@code api.frida.on} / {@code onFrida} handlers.
     */
    public EventSubscription subscribe(String packageName, String actionFilter, boolean exclusive) {
        String subKey = FridaHub.createEventSubscription(
                mHost.runToken, mHost.scriptId, packageName, actionFilter, exclusive);
        return subKey == null ? null : new EventSubscription(mHost, subKey);
    }

    public Object waitEvent(String packageName) {
        return waitEvent(packageName, null, 5000);
    }

    public Object waitEvent(String packageName, Object actionOrTimeout) {
        if (actionOrTimeout instanceof Number) {
            return waitEvent(packageName, null, ((Number) actionOrTimeout).intValue());
        }
        String action = RhinoBridge.isNullOrUndefined(actionOrTimeout) ? null : String.valueOf(actionOrTimeout);
        return waitEvent(packageName, action, 5000);
    }

    public Object waitEvent(String packageName, String actionFilter, int timeoutMs) {
        JSONObject evt = FridaHub.waitForEvent(
                mHost.runToken, mHost.scriptId, packageName, actionFilter, timeoutMs);
        return evt == null ? null : mHost.toJs(evt);
    }

    public Object check() {
        return parseToJs(FridaHub.checkJson(mHost.context));
    }

    public Object setScript(String packageName, String jsCode) {
        JSONObject out = new JSONObject();
        try {
            if (mHost.scriptId == null) {
                out.put("ok", false);
                out.put("error", "请在已保存的脚本中使用 api.frida.setScript");
                return mHost.toJs(out);
            }
            if (packageName == null || packageName.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "包名不能为空");
                return mHost.toJs(out);
            }
            String pkg = packageName.trim();
            String code = jsCode == null ? "" : jsCode;
            FridaStore.setScriptForOwner(mHost.context, mHost.scriptId, pkg, code);
            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("scriptLength", code.length());
            out.put("note", "已保存。若目标 App 已注入可直接调用 api.frida.reload(\"" + pkg + "\") 热重载，或重启目标 App 生效");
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
            String script = (mHost.scriptId != null && packageName != null)
                    ? FridaStore.getScriptForOwner(mHost.context, mHost.scriptId, packageName.trim())
                    : null;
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
            String pkg = packageName == null ? "" : packageName.trim();
            boolean removed = (mHost.scriptId != null && !pkg.isEmpty())
                    && FridaStore.removeScriptForOwner(mHost.context, mHost.scriptId, pkg);
            out.put("ok", true);
            out.put("pkg", pkg);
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

    /** Hot-reloads Frida extension scripts inside an already-running target App without restarting it. */
    public Object reload(String packageName) {
        return reload(packageName, 5000);
    }

    public Object reload(String packageName, int timeoutMs) {
        mHost.awaitKeepAlive(packageName);
        String raw = FridaHub.reload(mHost.context, mHost.scriptId, packageName, timeoutMs);
        return parseToJs(raw);
    }

    public Object status(String packageName) {
        return parseToJs(statusJson(packageName));
    }

    public String statusJson(String packageName) {
        mHost.awaitKeepAlive(packageName);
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

    public Object call(String packageName, String method, Object args, int timeoutMs) {
        mHost.awaitKeepAlive(packageName);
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
