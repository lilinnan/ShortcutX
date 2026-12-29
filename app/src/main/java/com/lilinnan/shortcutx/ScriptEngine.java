package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.DialogManager;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import android.app.KeyguardManager;
import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs user-defined JavaScript shortcut scripts using Mozilla Rhino,
 * returning structured execution results (elapsed ms, error line, captured output),
 * with compiled-script caching for low-latency reverse Frida callbacks.
 */
public final class ScriptEngine {

    private static final String TAG = "ShortcutX-Engine";
    private static final ExecutorService EXECUTOR = new ThreadPoolExecutor(
            2, 12, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-engine");
                t.setDaemon(true);
                return t;
            }
    );
    private static final Set<String> RUNNING_SCRIPTS = ConcurrentHashMap.newKeySet();

    private static final class CompiledEntry {
        final String code;
        final Script script;
        final boolean hasCallbackHint;

        CompiledEntry(String code, Script script, boolean hasCallbackHint) {
            this.code = code;
            this.script = script;
            this.hasCallbackHint = hasCallbackHint;
        }
    }

    private static final Map<String, CompiledEntry> COMPILED_CACHE = new ConcurrentHashMap<>();
    private static final Pattern CALLBACK_HINT_PATTERN = Pattern.compile(
            "api\\s*\\.\\s*frida\\s*\\.\\s*on\\s*\\(|\\bfunction\\s+onFrida\\s*\\(");
    private static final Pattern JS_COMMENTS_PATTERN = Pattern.compile(
            "//[^\\r\\n]*|/\\*[\\s\\S]*?\\*/");
    private static volatile ScriptableObject sSealedStdObjects;

    private static Scriptable newLightScope(org.mozilla.javascript.Context rhino) {
        try {
            ScriptableObject proto = sSealedStdObjects;
            if (proto == null) {
                synchronized (ScriptEngine.class) {
                    proto = sSealedStdObjects;
                    if (proto == null) {
                        proto = rhino.initStandardObjects(null, false);
                        // Remove lazy E4X XML ctors before sealing: Android's Harmony DocumentBuilderFactory
                        // rejects FEATURE_SECURE_PROCESSING when Rhino eagerly initializes XMLLibImpl on sealObject().
                        proto.delete("XML");
                        proto.delete("XMLList");
                        proto.delete("Namespace");
                        proto.delete("QName");
                        proto.delete("isXMLName");
                        proto.sealObject();
                        sSealedStdObjects = proto;
                    }
                }
            }
            Scriptable scope = rhino.newObject(proto);
            scope.setPrototype(proto);
            scope.setParentScope(null);
            return scope;
        } catch (Throwable t) {
            Log.w(TAG, "newLightScope fallback to initStandardObjects: " + t.getMessage());
            return rhino.initStandardObjects();
        }
    }

    private static boolean detectCallbackHint(String code) {
        if (code == null || code.isEmpty()) return false;
        String stripped = JS_COMMENTS_PATTERN.matcher(code).replaceAll(" ");
        return CALLBACK_HINT_PATTERN.matcher(stripped).find();
    }

    public static boolean isRunning(String scriptId) {
        return scriptId != null && RUNNING_SCRIPTS.contains(scriptId);
    }

    /** Fast check indicating whether a script declares any reverse Frida callback handler. */
    public static boolean hasCallbackHandlerHint(Context context, String scriptId) {
        if (scriptId == null || scriptId.isEmpty()) return false;
        ScriptItem item = ScriptStore.findById(context, scriptId);
        if (item == null || item.code == null || item.code.isEmpty()) return false;
        CompiledEntry cached = COMPILED_CACHE.get(scriptId);
        if (cached != null && item.code.equals(cached.code)) {
            return cached.hasCallbackHint;
        }
        return detectCallbackHint(item.code);
    }

    /** Evicts cached compiled Rhino bytecode when a script is updated or deleted. */
    public static void evictCompiledCache(String scriptId) {
        if (scriptId != null) {
            COMPILED_CACHE.remove(scriptId);
        }
    }

    private static Script getOrCompile(org.mozilla.javascript.Context rhino, String scriptId, String code) {
        String safeCode = code == null ? "" : code;
        if (scriptId != null && !"shortcutx_api_adhoc".equals(scriptId)) {
            CompiledEntry cached = COMPILED_CACHE.get(scriptId);
            if (cached != null && safeCode.equals(cached.code)) {
                return cached.script;
            }
            Script compiled = rhino.compileString(safeCode, scriptId + ".js", 1, null);
            boolean hint = detectCallbackHint(safeCode);
            COMPILED_CACHE.put(scriptId, new CompiledEntry(safeCode, compiled, hint));
            return compiled;
        }
        return rhino.compileString(safeCode, "adhoc.js", 1, null);
    }

    public static final class RunResult {
        public boolean ok;
        public long elapsedMs;
        public String output;
        public String error;
        public int errorLine = -1;
    }

    public static final class FridaCallbackResult {
        public boolean ok;
        public boolean handled;
        public long elapsedMs;
        public Object resultValue;
        public String output;
        public String error;
    }

    public interface Callback {
        void onComplete(RunResult result);
    }

    private ScriptEngine() {
    }

    public static void executeAsync(final Context context, final String triggerAction, final String functionId) {
        executeAsync(context, triggerAction, functionId, false, "", null);
    }

    public static void executeAsync(
            final Context context,
            final String triggerAction,
            final String functionId,
            final boolean isScreenLocked,
            final String foregroundApp
    ) {
        executeAsync(context, triggerAction, functionId, isScreenLocked, foregroundApp, null);
    }

    public static void executeAsync(
            final Context context,
            final String triggerAction,
            final String functionId,
            final boolean isScreenLocked,
            final String foregroundApp,
            final Callback callback
    ) {
        final Context appCtx = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            RunResult res = executeSync(appCtx, triggerAction, functionId, isScreenLocked, foregroundApp);
            if (callback != null) {
                callback.onComplete(res);
            }
        });
    }

    /** Manually runs only a script's `function settings(ctx)` entry. */
    public static void runSettingsAsync(final Context context, final String functionId, final Callback callback) {
        final Context appCtx = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            RunResult res = runSettingsSync(appCtx, functionId);
            if (callback != null) {
                callback.onComplete(res);
            }
        });
    }

    public static RunResult runSettingsSync(Context context, String functionId) {
        RunResult res = new RunResult();
        long start = System.currentTimeMillis();
        ScriptItem item = ScriptStore.findById(context, functionId);
        if (item == null) {
            res.ok = false;
            res.error = "未找到脚本: " + functionId;
            res.elapsedMs = System.currentTimeMillis() - start;
            return res;
        }
        ScriptStore.appendLog(context, "打开设置 [" + item.name + "] (" + functionId + ")");
        return runRhino(context, item.code, item.id, "settings", functionId, false, "",
                res, start, null, null, null, true);
    }

    public static RunResult executeSync(
            Context context,
            String triggerAction,
            String functionId,
            boolean isScreenLocked,
            String foregroundApp
    ) {
        return executeSync(context, triggerAction, functionId, isScreenLocked, foregroundApp,
                null, null, null);
    }

    /** Full variant used by the share-sheet target: additionally exposes shared content to ctx. */
    public static RunResult executeSync(
            Context context,
            String triggerAction,
            String functionId,
            boolean isScreenLocked,
            String foregroundApp,
            String sharedText,
            String[] sharedFiles,
            String sharedMime
    ) {
        RunResult res = new RunResult();
        long start = System.currentTimeMillis();

        ScriptItem item = ScriptStore.findById(context, functionId);
        if (item == null) {
            res.ok = false;
            res.error = "未找到脚本: " + functionId;
            res.elapsedMs = System.currentTimeMillis() - start;
            ScriptStore.appendLog(context, res.error + " (trigger=" + triggerAction + ")");
            new ScriptApi(context).toast(res.error);
            return res;
        }

        ScriptStore.appendLog(context, "运行 [" + item.name + "] (" + functionId + ") <- " + triggerAction);
        return runRhino(context, item.code, item.id, triggerAction, functionId, isScreenLocked, foregroundApp,
                res, start, sharedText, sharedFiles, sharedMime, false);
    }

    /**
     * Runs an ad-hoc script body (not saved in the script store) — used by the HTTP API
     * {@code POST /api/run} so an external AI can test generated code directly.
     */
    public static RunResult executeAdhocSync(
            Context context,
            String code,
            String triggerAction,
            boolean isScreenLocked,
            String foregroundApp
    ) {
        RunResult res = new RunResult();
        long start = System.currentTimeMillis();
        String trigger = triggerAction == null ? "" : triggerAction;
        ScriptStore.appendLog(context, "运行 [API 调试脚本] <- " + trigger);
        return runRhino(context, code == null ? "" : code, "shortcutx_api_adhoc", trigger,
                "api_adhoc", isScreenLocked, foregroundApp, res, start, null, null, null, false);
    }

    private static RunResult runRhino(
            Context context,
            String code,
            String scriptId,
            String triggerAction,
            String functionId,
            boolean isScreenLocked,
            String foregroundApp,
            RunResult res,
            long start,
            String sharedText,
            String[] sharedFiles,
            String sharedMime,
            boolean settingsOnly
    ) {
        if (!RUNNING_SCRIPTS.add(scriptId)) {
            res.ok = false;
            res.error = "脚本正在运行，已跳过重复触发";
            res.elapsedMs = System.currentTimeMillis() - start;
            ScriptStore.appendLog(context, "脚本正在运行，跳过重复触发 [" + scriptId + "]");
            return res;
        }
        final StringBuilder captured = new StringBuilder();
        final String runToken = scriptId + "_" + System.nanoTime();

        org.mozilla.javascript.Context rhino = org.mozilla.javascript.Context.enter();
        try {
            rhino.setOptimizationLevel(-1);
            rhino.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
            org.mozilla.javascript.WrapFactory wrapFactory = new org.mozilla.javascript.WrapFactory() {
                @Override
                public Object wrap(org.mozilla.javascript.Context cx, Scriptable scope, Object obj, Class<?> staticType) {
                    if (obj instanceof CharSequence) return obj.toString();
                    return super.wrap(cx, scope, obj, staticType);
                }
            };
            wrapFactory.setJavaPrimitiveWrap(false);
            rhino.setWrapFactory(wrapFactory);

            Scriptable scope = newLightScope(rhino);
            ScriptApi api = new ScriptApi(context, scriptId, runToken, scope) {
                @Override
                public void log(String message) {
                    if (captured.length() > 0) captured.append('\n');
                    captured.append(message == null ? "" : message);
                    super.log(message);
                }
            };
            ScriptableObject.putProperty(scope, "api", org.mozilla.javascript.Context.javaToJS(api, scope));

            Script compiled = getOrCompile(rhino, scriptId, code);
            compiled.exec(rhino, scope);

            Scriptable ctxObj = rhino.newObject(scope);
            ScriptableObject.putProperty(ctxObj, "triggerAction", triggerAction == null ? "" : triggerAction);
            ScriptableObject.putProperty(ctxObj, "functionId", functionId == null ? "" : functionId);
            ScriptableObject.putProperty(ctxObj, "isScreenLocked", isScreenLocked);
            ScriptableObject.putProperty(ctxObj, "foregroundApp", foregroundApp == null ? "" : foregroundApp);
            ScriptableObject.putProperty(ctxObj, "sharedText", sharedText == null ? "" : sharedText);
            ScriptableObject.putProperty(ctxObj, "sharedMime", sharedMime == null ? "" : sharedMime);
            Scriptable sharedFilesArr = rhino.newArray(scope, sharedFiles == null ? 0 : sharedFiles.length);
            if (sharedFiles != null) {
                for (int i = 0; i < sharedFiles.length; i++) {
                    ScriptableObject.putProperty(sharedFilesArr, i, sharedFiles[i] == null ? "" : sharedFiles[i]);
                }
            }
            ScriptableObject.putProperty(ctxObj, "sharedFiles", sharedFilesArr);

            if (settingsOnly) {
                Object settingsObj = scope.get("settings", scope);
                if (!(settingsObj instanceof org.mozilla.javascript.Function)) {
                    throw new IllegalStateException("脚本未定义设置函数: function settings(ctx) { ... }");
                }
                org.mozilla.javascript.Function settingsFn = (org.mozilla.javascript.Function) settingsObj;
                Object ret = settingsFn.call(rhino, scope, scope, new Object[]{ctxObj});
                res.ok = true;
                if (ret != null && ret != org.mozilla.javascript.Context.getUndefinedValue()) {
                    if (captured.length() > 0) captured.append('\n');
                    captured.append("=> ").append(org.mozilla.javascript.Context.toString(ret));
                }
                res.output = captured.toString();
                return res;
            }

            // Strictly require a `main(ctx)` entry function.
            Object mainObj = scope.get("main", scope);
            if (!(mainObj instanceof org.mozilla.javascript.Function)) {
                throw new IllegalStateException("脚本必须定义入口函数: function main(ctx) { ... }");
            }
            org.mozilla.javascript.Function mainFn = (org.mozilla.javascript.Function) mainObj;
            Object ret = mainFn.call(rhino, scope, scope, new Object[]{ctxObj});

            res.ok = true;
            if (ret != null && ret != org.mozilla.javascript.Context.getUndefinedValue()) {
                if (captured.length() > 0) captured.append('\n');
                captured.append("=> ").append(org.mozilla.javascript.Context.toString(ret));
            }
            res.output = captured.toString();
        } catch (RhinoException re) {
            res.ok = false;
            res.errorLine = re.lineNumber();
            res.error = "第 " + re.lineNumber() + " 行: " + re.details();
            res.output = captured.toString();
            String msg = "脚本异常 [" + scriptId + "] " + res.error;
            Log.e(TAG, msg, re);
            ScriptStore.appendLog(context, msg);
            new ScriptApi(context).toast(msg);
        } catch (Throwable t) {
            res.ok = false;
            res.error = t.getMessage();
            res.output = captured.toString();
            String msg = "脚本异常 [" + scriptId + "]: " + t.getMessage();
            Log.e(TAG, msg, t);
            ScriptStore.appendLog(context, msg);
            new ScriptApi(context).toast(msg);
        } finally {
            DialogManager.closeByRunToken(runToken);
            AppPowerManager.restoreByRunToken(context, runToken);
            FridaHub.closeWaitersByRunToken(runToken);
            org.mozilla.javascript.Context.exit();
            RUNNING_SCRIPTS.remove(scriptId);
            res.elapsedMs = System.currentTimeMillis() - start;
        }
        return res;
    }

    /**
     * Executes a reverse callback from a target App's Frida extension inside the owning script's
     * Rhino environment. Runs in an isolated Rhino Context/Scope (reusing cached compiled bytecode)
     * so callbacks can execute concurrently or re-entrantly even while {@code main(ctx)} is running.
     *
     * <p>Dispatch priority (strictly explicit opt-in handlers — never invokes {@code main}):</p>
     * <ol>
     *   <li>Exact {@code api.frida.on(action, fn)} handler (receives spread {@code ...args} with
     *       {@code this} bound to {@code ctx.frida})</li>
     *   <li>Wildcard {@code api.frida.on("*", fn)} handler (receives {@code ctx.frida} as its
     *       single argument and as {@code this})</li>
     *   <li>Fallback {@code function onFrida(ctx)}</li>
     * </ol>
     */
    public static FridaCallbackResult executeFridaCallbackSync(
            Context context,
            String ownerScriptId,
            String pkg,
            String processName,
            String action,
            String mode,
            String callId,
            String argsJson,
            boolean consumedByWaiter
    ) {
        FridaCallbackResult res = new FridaCallbackResult();
        long start = System.currentTimeMillis();
        ScriptItem item = ScriptStore.findById(context, ownerScriptId);
        if (item == null) {
            res.ok = false;
            res.error = "未找到脚本: " + ownerScriptId;
            res.elapsedMs = System.currentTimeMillis() - start;
            return res;
        }

        final StringBuilder captured = new StringBuilder();
        final String runToken = ownerScriptId + "_cb_" + System.nanoTime();
        boolean isScreenLocked = false;
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            isScreenLocked = km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
        }

        org.mozilla.javascript.Context rhino = org.mozilla.javascript.Context.enter();
        try {
            rhino.setOptimizationLevel(-1);
            rhino.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
            org.mozilla.javascript.WrapFactory wrapFactory = new org.mozilla.javascript.WrapFactory() {
                @Override
                public Object wrap(org.mozilla.javascript.Context cx, Scriptable scope, Object obj, Class<?> staticType) {
                    if (obj instanceof CharSequence) return obj.toString();
                    return super.wrap(cx, scope, obj, staticType);
                }
            };
            wrapFactory.setJavaPrimitiveWrap(false);
            rhino.setWrapFactory(wrapFactory);

            Scriptable scope = newLightScope(rhino);
            ScriptApi api = new ScriptApi(context, item.id, runToken, scope) {
                @Override
                public void log(String message) {
                    if (captured.length() > 0) captured.append('\n');
                    captured.append(message == null ? "" : message);
                    super.log(message);
                }
            };
            ScriptableObject.putProperty(scope, "api", org.mozilla.javascript.Context.javaToJS(api, scope));

            Script compiled = getOrCompile(rhino, item.id, item.code);
            compiled.exec(rhino, scope);

            JSONArray parsedArgs;
            try {
                parsedArgs = (argsJson == null || argsJson.trim().isEmpty())
                        ? new JSONArray() : new JSONArray(argsJson.trim());
            } catch (Throwable t) {
                parsedArgs = new JSONArray();
            }
            Object[] jsArgs = new Object[parsedArgs.length()];
            Scriptable jsArgsArr = rhino.newArray(scope, parsedArgs.length());
            for (int i = 0; i < parsedArgs.length(); i++) {
                Object v = RhinoBridge.toJs(parsedArgs.opt(i), scope);
                jsArgs[i] = v;
                ScriptableObject.putProperty(jsArgsArr, i, v);
            }
            Object firstData = jsArgs.length > 0 ? jsArgs[0] : null;

            Scriptable fridaObj = rhino.newObject(scope);
            ScriptableObject.putProperty(fridaObj, "pkg", pkg == null ? "" : pkg);
            ScriptableObject.putProperty(fridaObj, "process",
                    (processName == null || processName.isEmpty()) ? (pkg == null ? "" : pkg) : processName);
            ScriptableObject.putProperty(fridaObj, "action", action == null ? "" : action);
            ScriptableObject.putProperty(fridaObj, "mode", mode == null ? "emit" : mode);
            ScriptableObject.putProperty(fridaObj, "callId", callId == null ? "" : callId);
            ScriptableObject.putProperty(fridaObj, "args", jsArgsArr);
            ScriptableObject.putProperty(fridaObj, "data", firstData);

            String triggerAction = "call".equals(mode) ? "frida_callback" : "frida_event";
            Scriptable ctxObj = rhino.newObject(scope);
            ScriptableObject.putProperty(ctxObj, "triggerAction", triggerAction);
            ScriptableObject.putProperty(ctxObj, "functionId", item.id);
            ScriptableObject.putProperty(ctxObj, "isScreenLocked", isScreenLocked);
            ScriptableObject.putProperty(ctxObj, "foregroundApp", pkg == null ? "" : pkg);
            ScriptableObject.putProperty(ctxObj, "sharedText", "");
            ScriptableObject.putProperty(ctxObj, "sharedMime", "");
            ScriptableObject.putProperty(ctxObj, "sharedFiles", rhino.newArray(scope, 0));
            ScriptableObject.putProperty(ctxObj, "frida", fridaObj);

            Object ret = null;
            boolean invoked = false;

            Function exactHandler = api.frida.findCallbackHandler(action);
            if (exactHandler != null) {
                ret = exactHandler.call(rhino, scope, fridaObj, jsArgs);
                invoked = true;
            } else {
                Function wildcardHandler = api.frida.findCallbackHandler("*");
                if (wildcardHandler != null) {
                    ret = wildcardHandler.call(rhino, scope, fridaObj, new Object[]{fridaObj});
                    invoked = true;
                } else {
                    Object onFridaObj = scope.get("onFrida", scope);
                    if (onFridaObj instanceof Function) {
                        ret = ((Function) onFridaObj).call(rhino, scope, scope, new Object[]{ctxObj});
                        invoked = true;
                    }
                }
            }

            if (!invoked) {
                if ("emit".equals(mode)) {
                    res.ok = true;
                    res.handled = consumedByWaiter;
                    res.output = captured.toString();
                    return res;
                }
                res.ok = false;
                res.handled = false;
                res.error = "脚本 [" + item.id + "] 未注册 Frida 回调处理函数: " + action
                        + "（请使用 api.frida.on(\"" + action + "\", fn) 或 function onFrida(ctx)）";
                res.output = captured.toString();
                ScriptStore.appendLog(context, "Frida 回调未匹配 [" + item.id + " <- " + pkg + "] " + action);
                return res;
            }

            res.ok = true;
            res.handled = true;
            Object jsonVal = RhinoBridge.toJsonValue(ret, 0);
            res.resultValue = (jsonVal == JSONObject.NULL) ? null : jsonVal;
            res.output = captured.toString();
        } catch (RhinoException re) {
            res.ok = false;
            res.error = "第 " + re.lineNumber() + " 行: " + re.details();
            res.output = captured.toString();
            String msg = "Frida 回调异常 [" + item.id + " <- " + pkg + "#" + action + "] " + res.error;
            Log.e(TAG, msg, re);
            ScriptStore.appendLog(context, msg);
        } catch (Throwable t) {
            res.ok = false;
            res.error = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
            res.output = captured.toString();
            String msg = "Frida 回调异常 [" + item.id + " <- " + pkg + "#" + action + "]: " + res.error;
            Log.e(TAG, msg, t);
            ScriptStore.appendLog(context, msg);
        } finally {
            DialogManager.closeByRunToken(runToken);
            AppPowerManager.restoreByRunToken(context, runToken);
            FridaHub.closeWaitersByRunToken(runToken);
            org.mozilla.javascript.Context.exit();
            res.elapsedMs = System.currentTimeMillis() - start;
        }
        return res;
    }
}
