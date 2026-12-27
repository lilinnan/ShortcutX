package com.shortcutx;

import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptStore;

import android.content.Context;
import android.util.Log;

import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs user-defined JavaScript shortcut scripts using Mozilla Rhino,
 * returning structured execution results (elapsed ms, error line, captured output).
 */
public final class ScriptEngine {

    private static final String TAG = "ShortcutX-Engine";
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();

    public static final class RunResult {
        public boolean ok;
        public long elapsedMs;
        public String output;
        public String error;
        public int errorLine = -1;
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

    /** Manually runs only a script's `function init(ctx)` and refreshes its init hash. */
    public static void runInitAsync(final Context context, final String functionId, final Callback callback) {
        final Context appCtx = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            RunResult res = runInitSync(appCtx, functionId);
            if (callback != null) {
                callback.onComplete(res);
            }
        });
    }

    public static RunResult runInitSync(Context context, String functionId) {
        RunResult res = new RunResult();
        long start = System.currentTimeMillis();
        ScriptItem item = ScriptStore.findById(context, functionId);
        if (item == null) {
            res.ok = false;
            res.error = "未找到脚本: " + functionId;
            res.elapsedMs = System.currentTimeMillis() - start;
            return res;
        }
        ScriptStore.appendLog(context, "初始化 [" + item.name + "] (" + functionId + ")");
        return runRhino(context, item.code, item.id, "manual_init", functionId, false, "",
                res, start, null, null, null, true, true, false);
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
                res, start, null, null, null, false, false, true);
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
                res, start, sharedText, sharedFiles, sharedMime, false, false, false);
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
                "api_adhoc", isScreenLocked, foregroundApp, res, start, null, null, null, false, false, false);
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
            boolean forceInit,
            boolean initOnly,
            boolean settingsOnly
    ) {
        final StringBuilder captured = new StringBuilder();

        org.mozilla.javascript.Context rhino = org.mozilla.javascript.Context.enter();
        try {
            rhino.setOptimizationLevel(-1);
            rhino.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
            // Rhino wraps java.lang.String returns from `api.*` Java methods as NativeJavaObject
            // (typeof === "object"), which breaks String methods / JSON handling in scripts.
            // Unwrap CharSequence results to real JS strings.
            rhino.setWrapFactory(new org.mozilla.javascript.WrapFactory() {
                @Override
                public Object wrap(org.mozilla.javascript.Context cx, Scriptable scope, Object obj, Class<?> staticType) {
                    if (obj instanceof CharSequence) return obj.toString();
                    return super.wrap(cx, scope, obj, staticType);
                }
            });

            Scriptable scope = rhino.initStandardObjects();
            ScriptApi api = new ScriptApi(context, scriptId) {
                @Override
                public void log(String message) {
                    if (captured.length() > 0) captured.append('\n');
                    captured.append(message == null ? "" : message);
                    super.log(message);
                }
            };
            ScriptableObject.putProperty(scope, "api", org.mozilla.javascript.Context.javaToJS(api, scope));

            rhino.evaluateString(scope, code, scriptId + ".js", 1, null);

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

            // Optional one-time `init(ctx)` lifecycle: runs once per script code hash (or on manual init).
            Object initObj = scope.get("init", scope);
            if (initObj instanceof org.mozilla.javascript.Function) {
                boolean isAdhoc = "shortcutx_api_adhoc".equals(scriptId);
                String codeHash = isAdhoc ? "" : ScriptStore.computeCodeHash(code);
                boolean needInit = forceInit || isAdhoc || !codeHash.equals(ScriptStore.getInitHash(context, scriptId));
                if (needInit) {
                    org.mozilla.javascript.Function initFn = (org.mozilla.javascript.Function) initObj;
                    Object initRet = initFn.call(rhino, scope, scope, new Object[]{ctxObj});
                    if (!isAdhoc) {
                        ScriptStore.setInitHash(context, scriptId, codeHash);
                    }
                    ScriptStore.appendLog(context, "初始化完成 [" + scriptId + "]");
                    if (initOnly) {
                        res.ok = true;
                        if (initRet != null && initRet != org.mozilla.javascript.Context.getUndefinedValue()) {
                            if (captured.length() > 0) captured.append('\n');
                            captured.append("=> ").append(org.mozilla.javascript.Context.toString(initRet));
                        }
                        res.output = captured.toString();
                        return res;
                    }
                }
            } else if (initOnly) {
                throw new IllegalStateException("脚本未定义初始化函数: function init(ctx) { ... }");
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
            org.mozilla.javascript.Context.exit();
            res.elapsedMs = System.currentTimeMillis() - start;
        }
        return res;
    }
}
