package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.DialogManager;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import android.app.KeyguardManager;
import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.BaseFunction;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.WrapFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs user-defined JavaScript shortcut scripts using Mozilla Rhino with:
 * <ul>
 *   <li>Cooperative stop/cancel via Rhino bytecode instruction observation, {@code api.onStop(fn)}
 *       and top-level {@code function onStop(ctx)} cleanup hooks</li>
 *   <li>CommonJS module loading via {@code // @module} header + global {@code require(idOrName)}</li>
 *   <li>Framework-managed app keep-alive &amp; thaw via {@code // @keepAlive pkg1, pkg2}</li>
 *   <li>Compiled-script caching and static reverse Frida callback hints</li>
 * </ul>
 */
public final class ScriptEngine {

    private static final String TAG = "ShortcutX-Engine";
    private static final int INSTRUCTION_OBSERVER_THRESHOLD = 5000;
    private static final long CLEANUP_TIMEOUT_MS = 3000L;

    private static final ExecutorService EXECUTOR = new ThreadPoolExecutor(
            2, 12, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-engine");
                t.setDaemon(true);
                return t;
            }
    );

    private static final ScheduledExecutorService CLEANUP_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "shortcutx-stop-watchdog");
                t.setDaemon(true);
                return t;
            });

    /** Serialized daemon worker for non-blocking {@code @keepAlive} acquire & restore so script UI opens at 0ms. */
    private static final ExecutorService KEEP_ALIVE_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "shortcutx-keepalive");
                t.setDaemon(true);
                return t;
            });

    /** Active runs keyed by {@code runToken}. */
    private static final Map<String, ScriptExecution> ACTIVE_BY_TOKEN = new ConcurrentHashMap<>();
    /** Non-adhoc active runs keyed by {@code scriptId} (prevents duplicate concurrent runs). */
    private static final Map<String, ScriptExecution> ACTIVE_BY_SCRIPT_ID = new ConcurrentHashMap<>();
    private static final CopyOnWriteArrayList<Runnable> RUN_STATE_LISTENERS = new CopyOnWriteArrayList<>();

    /** Custom Rhino Context subclass carrying the current {@link ScriptExecution} for instruction checks. */
    private static final class StoppableContext extends org.mozilla.javascript.Context {
        volatile ScriptExecution execution;

        StoppableContext(ContextFactory factory) {
            super(factory);
        }
    }

    private static final ContextFactory RHINO_FACTORY = new ContextFactory() {
        @Override
        protected org.mozilla.javascript.Context makeContext() {
            StoppableContext cx = new StoppableContext(this);
            cx.setOptimizationLevel(-1);
            cx.setLanguageVersion(org.mozilla.javascript.Context.VERSION_ES6);
            cx.setInstructionObserverThreshold(INSTRUCTION_OBSERVER_THRESHOLD);
            WrapFactory wf = new WrapFactory() {
                @Override
                public Object wrap(org.mozilla.javascript.Context c, Scriptable scope, Object obj, Class<?> staticType) {
                    if (obj instanceof CharSequence) return obj.toString();
                    return super.wrap(c, scope, obj, staticType);
                }
            };
            wf.setJavaPrimitiveWrap(false);
            cx.setWrapFactory(wf);
            return cx;
        }

        @Override
        protected void observeInstructionCount(org.mozilla.javascript.Context cx, int instructionCount) {
            if (cx instanceof StoppableContext) {
                ScriptExecution exec = ((StoppableContext) cx).execution;
                if (exec != null && exec.shouldAbortInstructions()) {
                    throw new ScriptExecution.ScriptStoppedError();
                }
            }
        }
    };

    /**
     * Statically extracted reverse-callback listener info: explicit {@code api.frida.on("x", fn)}
     * action names plus wildcard flags ({@code "*"}, {@code onFrida}, or a dynamic expression).
     */
    public static final class CallbackHint {
        public static final CallbackHint NONE = new CallbackHint(
                Collections.<String>emptySet(), false, false);
        final Set<String> actions;
        final boolean wildcard;
        public final boolean hasAnyHandler;

        CallbackHint(Set<String> actions, boolean wildcard, boolean hasAnyHandler) {
            this.actions = actions;
            this.wildcard = wildcard;
            this.hasAnyHandler = hasAnyHandler;
        }

        public boolean accepts(String action) {
            if (!hasAnyHandler) return false;
            if (wildcard) return true;
            return action != null && actions.contains(action);
        }
    }

    private static final class CompiledEntry {
        final String code;
        final Script script;
        final CallbackHint hint;

        CompiledEntry(String code, Script script, CallbackHint hint) {
            this.code = code;
            this.script = script;
            this.hint = hint;
        }
    }

    private static final Map<String, CompiledEntry> COMPILED_CACHE = new ConcurrentHashMap<>();
    /** Intake-stage hint cache (evicted together with compiled cache on script update/delete). */
    private static final Map<String, CallbackHint> HINT_CACHE = new ConcurrentHashMap<>();
    private static final Pattern CALLBACK_ANY_PATTERN = Pattern.compile(
            "api\\s*\\.\\s*frida\\s*\\.\\s*on\\s*\\(");
    private static final Pattern CALLBACK_LITERAL_PATTERN = Pattern.compile(
            "api\\s*\\.\\s*frida\\s*\\.\\s*on\\s*\\(\\s*(['\"])([^'\"\\r\\n]*)\\1");
    private static final Pattern ON_FRIDA_FN_PATTERN = Pattern.compile(
            "\\bfunction\\s+onFrida\\s*\\("
                    + "|\\b(?:var|let|const)\\s+onFrida\\s*="
                    + "|\\b(?:this|globalThis|window)\\s*\\.\\s*onFrida\\s*="
                    + "|(?:^|[;{}\\r\\n])\\s*onFrida\\s*=");
    private static volatile ScriptableObject sSealedStdObjects;

    public static final class RunResult {
        public boolean ok;
        public boolean stopped;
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

    /** Optional test seam allowing JVM unit tests to supply in-memory modules for {@code require()}. */
    public interface ModuleResolver {
        ScriptItem resolve(String ref);
    }

    private ScriptEngine() {
    }

    // =========================================================================
    // Active Execution Registry & Stop Control
    // =========================================================================

    public static boolean isRunning(String scriptId) {
        if (scriptId == null || scriptId.isEmpty()) return false;
        if (ACTIVE_BY_SCRIPT_ID.containsKey(scriptId)) return true;
        for (ScriptExecution e : ACTIVE_BY_TOKEN.values()) {
            if (scriptId.equals(e.scriptId)) return true;
        }
        return false;
    }

    public static ScriptExecution getActiveExecution(String scriptIdOrToken) {
        if (scriptIdOrToken == null || scriptIdOrToken.isEmpty()) return null;
        ScriptExecution e = ACTIVE_BY_TOKEN.get(scriptIdOrToken);
        if (e != null) return e;
        e = ACTIVE_BY_SCRIPT_ID.get(scriptIdOrToken);
        if (e != null) return e;
        for (ScriptExecution cur : ACTIVE_BY_TOKEN.values()) {
            if (scriptIdOrToken.equals(cur.scriptId)) return cur;
        }
        return null;
    }

    public static List<ScriptExecution> getActiveExecutions() {
        List<ScriptExecution> list = new ArrayList<>(ACTIVE_BY_TOKEN.values());
        list.sort((a, b) -> Long.compare(a.startTimeMs, b.startTimeMs));
        return list;
    }

    public static boolean stopScript(String scriptIdOrToken) {
        if (scriptIdOrToken == null || scriptIdOrToken.isEmpty()) return false;
        // Exact runToken match stops only that single instance (important for @reentrant scripts).
        ScriptExecution exact = ACTIVE_BY_TOKEN.get(scriptIdOrToken);
        if (exact != null) {
            exact.requestStop();
            notifyRunStateChanged();
            return true;
        }
        int stopped = 0;
        for (ScriptExecution cur : new ArrayList<>(ACTIVE_BY_TOKEN.values())) {
            if (scriptIdOrToken.equals(cur.scriptId)) {
                cur.requestStop();
                stopped++;
            }
        }
        if (stopped > 0) {
            notifyRunStateChanged();
            return true;
        }
        return false;
    }

    public static int stopAllScripts() {
        int count = 0;
        for (ScriptExecution exec : new ArrayList<>(ACTIVE_BY_TOKEN.values())) {
            exec.requestStop();
            count++;
        }
        if (count > 0) notifyRunStateChanged();
        return count;
    }

    public static void addRunStateListener(Runnable listener) {
        if (listener != null && !RUN_STATE_LISTENERS.contains(listener)) {
            RUN_STATE_LISTENERS.add(listener);
        }
    }

    public static void removeRunStateListener(Runnable listener) {
        if (listener != null) RUN_STATE_LISTENERS.remove(listener);
    }

    private static void notifyRunStateChanged() {
        for (Runnable r : RUN_STATE_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    // =========================================================================
    // JS Comment Stripper & Callback Hints
    // =========================================================================

    private static boolean canStartRegex(char lastSig, String lastWord) {
        if ("return".equals(lastWord) || "typeof".equals(lastWord) || "instanceof".equals(lastWord)
                || "in".equals(lastWord) || "of".equals(lastWord) || "new".equals(lastWord)
                || "delete".equals(lastWord) || "void".equals(lastWord) || "throw".equals(lastWord)
                || "case".equals(lastWord) || "do".equals(lastWord) || "else".equals(lastWord)
                || "yield".equals(lastWord) || "await".equals(lastWord)) {
            return true;
        }
        if (lastSig == 0) return true;
        return "=(,:[!&|?{};+-*%^~<>".indexOf(lastSig) >= 0;
    }

    /**
     * Strips JS line/block comments while respecting single/double/template string literals,
     * backslash escapes, and regex literals.
     */
    static String stripJsComments(String code) {
        if (code == null || code.isEmpty()) return "";
        int n = code.length();
        StringBuilder out = new StringBuilder(n);
        int i = 0;
        char quote = 0;
        char lastSig = 0;
        StringBuilder wordBuf = new StringBuilder();
        String lastWord = "";
        while (i < n) {
            char c = code.charAt(i);
            if (quote != 0) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(code.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == quote) {
                    quote = 0;
                    lastSig = c;
                    lastWord = "";
                }
                i++;
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                wordBuf.setLength(0);
                quote = c;
                out.append(c);
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = code.charAt(i + 1);
                if (next == '/') {
                    i += 2;
                    while (i < n && code.charAt(i) != '\n' && code.charAt(i) != '\r') i++;
                    out.append(' ');
                    continue;
                }
                if (next == '*') {
                    i += 2;
                    boolean closed = false;
                    while (i + 1 < n) {
                        char a = code.charAt(i);
                        if (a == '*' && code.charAt(i + 1) == '/') {
                            i += 2;
                            closed = true;
                            break;
                        }
                        if (a == '\n' || a == '\r') out.append(a);
                        i++;
                    }
                    if (!closed) i = n;
                    out.append(' ');
                    continue;
                }
                String pendingWord = wordBuf.length() > 0 ? wordBuf.toString() : lastWord;
                if (canStartRegex(lastSig, pendingWord)) {
                    out.append('/');
                    i++;
                    boolean inClass = false;
                    while (i < n) {
                        char r = code.charAt(i);
                        out.append(r);
                        if (r == '\\' && i + 1 < n) {
                            out.append(code.charAt(i + 1));
                            i += 2;
                            continue;
                        }
                        if (r == '\n' || r == '\r') {
                            i++;
                            break;
                        }
                        if (r == '[') inClass = true;
                        else if (r == ']') inClass = false;
                        else if (r == '/' && !inClass) {
                            i++;
                            break;
                        }
                        i++;
                    }
                    while (i < n && Character.isLetter(code.charAt(i))) {
                        out.append(code.charAt(i));
                        i++;
                    }
                    lastSig = 'r';
                    lastWord = "";
                    wordBuf.setLength(0);
                    continue;
                }
            }
            out.append(c);
            i++;
            if (Character.isWhitespace(c)) {
                if (wordBuf.length() > 0) {
                    lastWord = wordBuf.toString();
                    wordBuf.setLength(0);
                }
            } else if (Character.isLetterOrDigit(c) || c == '_' || c == '$') {
                wordBuf.append(c);
                lastSig = 'a';
            } else {
                if (wordBuf.length() > 0) {
                    lastWord = wordBuf.toString();
                    wordBuf.setLength(0);
                }
                lastSig = c;
                lastWord = "";
            }
        }
        return out.toString();
    }

    private static Scriptable newLightScope(org.mozilla.javascript.Context rhino) {
        try {
            ScriptableObject proto = sSealedStdObjects;
            if (proto == null) {
                synchronized (ScriptEngine.class) {
                    proto = sSealedStdObjects;
                    if (proto == null) {
                        proto = rhino.initStandardObjects(null, false);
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

    static CallbackHint detectCallbackHint(String code) {
        if (code == null || code.isEmpty()) return CallbackHint.NONE;
        String stripped = stripJsComments(code);
        int anyCount = 0;
        int literalCount = 0;
        Set<String> actions = new HashSet<>();
        boolean wildcard = ON_FRIDA_FN_PATTERN.matcher(stripped).find();
        Matcher anyMatcher = CALLBACK_ANY_PATTERN.matcher(stripped);
        while (anyMatcher.find()) anyCount++;
        Matcher litMatcher = CALLBACK_LITERAL_PATTERN.matcher(stripped);
        while (litMatcher.find()) {
            literalCount++;
            String act = litMatcher.group(2).trim();
            if ("*".equals(act)) wildcard = true;
            else if (!act.isEmpty()) actions.add(act);
        }
        if (anyCount > literalCount) wildcard = true;
        boolean hasAny = anyCount > 0 || wildcard;
        if (!hasAny) return CallbackHint.NONE;
        return new CallbackHint(Collections.unmodifiableSet(actions), wildcard, true);
    }

    public static CallbackHint getCallbackHint(Context context, String scriptId) {
        if (scriptId == null || scriptId.isEmpty()) return CallbackHint.NONE;
        CallbackHint cached = HINT_CACHE.get(scriptId);
        if (cached != null) return cached;
        CompiledEntry ce = COMPILED_CACHE.get(scriptId);
        if (ce != null) {
            HINT_CACHE.put(scriptId, ce.hint);
            return ce.hint;
        }
        ScriptItem item = ScriptStore.findById(context, scriptId);
        if (item == null || item.code == null || item.code.isEmpty()) return CallbackHint.NONE;
        CallbackHint hint = detectCallbackHint(item.code);
        HINT_CACHE.put(scriptId, hint);
        return hint;
    }

    public static boolean hasCallbackHandlerHint(Context context, String scriptId) {
        return getCallbackHint(context, scriptId).hasAnyHandler;
    }

    public static boolean acceptsFridaCallback(Context context, String scriptId, String action) {
        return getCallbackHint(context, scriptId).accepts(action);
    }

    public static void evictCompiledCache(String scriptId) {
        if (scriptId != null) {
            COMPILED_CACHE.remove(scriptId);
            HINT_CACHE.remove(scriptId);
        }
    }

    private static Script getOrCompile(org.mozilla.javascript.Context rhino, String cacheId, String code) {
        String safeCode = code == null ? "" : code;
        if (cacheId != null && !cacheId.isEmpty()) {
            CompiledEntry cached = COMPILED_CACHE.get(cacheId);
            if (cached != null && safeCode.equals(cached.code)) {
                return cached.script;
            }
            Script compiled = rhino.compileString(safeCode, cacheId + ".js", 1, null);
            CallbackHint hint = detectCallbackHint(safeCode);
            HINT_CACHE.put(cacheId, hint);
            COMPILED_CACHE.put(cacheId, new CompiledEntry(safeCode, compiled, hint));
            return compiled;
        }
        return rhino.compileString(safeCode, "adhoc.js", 1, null);
    }

    // =========================================================================
    // Public Execution Entry Points
    // =========================================================================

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

    /** Manually runs only a script's {@code function settings(ctx)} entry. */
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
        if (item.isModule) {
            res.ok = false;
            res.error = "模块脚本「" + item.name + "」无法单独运行";
            res.elapsedMs = System.currentTimeMillis() - start;
            ScriptApi.showToast(context, res.error);
            return res;
        }
        ScriptStore.appendLog(context, "打开设置 [" + item.name + "] (" + functionId + ")");
        return runRhino(context, item.code, item.id, item.name, item.keepAlivePackages,
                "settings", functionId, false, "", res, start, null, null, null, true, false, false, null, null);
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
            ScriptApi.showToast(context, res.error);
            return res;
        }
        if (item.isModule) {
            res.ok = false;
            res.error = "模块脚本「" + item.name + "」无法单独运行，请在其他脚本中使用 require(\"" + item.id + "\") 导入";
            res.elapsedMs = System.currentTimeMillis() - start;
            ScriptStore.appendLog(context, res.error);
            ScriptApi.showToast(context, "模块脚本「" + item.name + "」无法单独运行，请使用 require() 导入");
            return res;
        }

        ScriptStore.appendLog(context, "运行 [" + item.name + "] (" + functionId + ") <- " + triggerAction);
        return runRhino(context, item.code, item.id, item.name, item.keepAlivePackages,
                triggerAction, functionId, isScreenLocked, foregroundApp,
                res, start, sharedText, sharedFiles, sharedMime, false, false, item.allowReentrant, null, null);
    }

    /**
     * Runs an ad-hoc script body (not saved in the script store). Each invocation receives a unique
     * execution token so concurrent MCP ad-hoc calls never collide or pollute {@code files/}.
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
        String safeCode = code == null ? "" : code;
        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(safeCode, "MCP 调试脚本");
        if (hm.isModule) {
            res.ok = false;
            res.error = "模块脚本无法单独运行，请保存后在其他脚本中使用 require() 导入";
            res.elapsedMs = System.currentTimeMillis() - start;
            return res;
        }
        String trigger = triggerAction == null ? "" : triggerAction;
        ScriptStore.appendLog(context, "运行 [" + hm.name + "] <- " + trigger);
        return runRhino(context, safeCode, null, hm.name, hm.keepAlivePackages,
                trigger, "adhoc", isScreenLocked, foregroundApp, res, start,
                null, null, null, false, true, true, null, null);
    }

    /** Package-private test entrypoint for JVM unit tests (no Android Context required). */
    static RunResult executeForTest(String code, ModuleResolver resolver, ScriptExecution[] outExecHolder) {
        return executeForTest(null, code, resolver, outExecHolder);
    }

    static RunResult executeForTest(String scriptId, String code, ModuleResolver resolver, ScriptExecution[] outExecHolder) {
        RunResult res = new RunResult();
        long start = System.currentTimeMillis();
        String safeCode = code == null ? "" : code;
        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(safeCode, "test_script");
        if (hm.isModule) {
            res.ok = false;
            res.error = "模块脚本无法单独运行";
            res.elapsedMs = System.currentTimeMillis() - start;
            return res;
        }
        boolean isAdhoc = scriptId == null || scriptId.isEmpty();
        return runRhino(null, safeCode, isAdhoc ? null : scriptId, hm.name, Collections.emptyList(),
                "test", "test", false, "", res, start,
                null, null, null, false, isAdhoc, hm.allowReentrant, resolver, outExecHolder);
    }

    // =========================================================================
    // Unified Rhino Execution Core
    // =========================================================================

    private static RunResult runRhino(
            Context context,
            String code,
            String scriptId,
            String scriptName,
            List<String> keepAlivePkgs,
            String triggerAction,
            String functionId,
            boolean isScreenLocked,
            String foregroundApp,
            RunResult res,
            long start,
            String sharedText,
            String[] sharedFiles,
            String sharedMime,
            boolean settingsOnly,
            boolean isAdhoc,
            boolean allowReentrant,
            ModuleResolver customResolver,
            ScriptExecution[] outExecHolder
    ) {
        final String runToken = (scriptId == null ? "adhoc" : scriptId) + "_" + System.nanoTime();
        final ScriptExecution execution = new ScriptExecution(
                runToken, scriptId == null ? runToken : scriptId, scriptName, isAdhoc);
        execution.attachWorkerThread(Thread.currentThread());
        if (outExecHolder != null && outExecHolder.length > 0) {
            outExecHolder[0] = execution;
        }

        if (!isAdhoc && scriptId != null && !allowReentrant) {
            ScriptExecution existing = ACTIVE_BY_SCRIPT_ID.putIfAbsent(scriptId, execution);
            if (existing != null) {
                boolean hasUi = DialogManager.hasActiveDialog(existing.runToken);
                String notice = hasUi
                        ? "「" + existing.scriptName + "」正在运行中，点击通知可恢复界面"
                        : "「" + existing.scriptName + "」正在运行中";
                res.ok = false;
                res.error = notice;
                res.elapsedMs = System.currentTimeMillis() - start;
                if (context != null) {
                    ScriptStore.appendLog(context, "重复触发跳过: " + notice + " [" + scriptId + "]");
                    ScriptApi.showToast(context, notice);
                }
                return res;
            }
        }
        ACTIVE_BY_TOKEN.put(runToken, execution);
        notifyRunStateChanged();

        // Kick off @keepAlive asynchronously so script UI (e.g. api.ui.loading) appears at 0ms;
        // Frida/App APIs targeting declared packages lazily await completion if still in flight.
        acquireHeaderKeepAliveAsync(context, execution, keepAlivePkgs);

        final StringBuilder captured = new StringBuilder();
        StoppableContext rhino = (StoppableContext) RHINO_FACTORY.enterContext();
        rhino.execution = execution;
        Scriptable scope = null;
        Scriptable ctxObj = null;
        try {
            scope = newLightScope(rhino);
            installApiAndRequire(rhino, scope, context, scriptId, runToken, execution, captured, customResolver);

            Script compiled = getOrCompile(rhino, isAdhoc ? null : scriptId, code);
            compiled.exec(rhino, scope);

            ctxObj = buildCtxObject(rhino, scope, triggerAction, functionId, isScreenLocked,
                    foregroundApp, sharedText, sharedFiles, sharedMime);

            if (settingsOnly) {
                Object settingsObj = scope.get("settings", scope);
                if (!(settingsObj instanceof Function)) {
                    throw new IllegalStateException("脚本未定义设置函数: function settings(ctx) { ... }");
                }
                Object ret = ((Function) settingsObj).call(rhino, scope, scope, new Object[]{ctxObj});
                res.ok = true;
                appendReturnValue(captured, ret);
                res.output = captured.toString();
                return res;
            }

            Object mainObj = scope.get("main", scope);
            if (!(mainObj instanceof Function)) {
                throw new IllegalStateException("脚本必须定义入口函数: function main(ctx) { ... }");
            }
            Object ret = ((Function) mainObj).call(rhino, scope, scope, new Object[]{ctxObj});

            if (execution.isStopped()) {
                runStopCleanupHooks(rhino, scope, ctxObj, execution, context);
                res.ok = false;
                res.stopped = true;
                res.error = "脚本已被用户停止";
                res.output = captured.toString();
                if (context != null) {
                    ScriptStore.appendLog(context, "脚本已停止 [" + execution.scriptName + "]");
                    ScriptApi.showToast(context, "已停止「" + execution.scriptName + "」");
                }
                return res;
            }

            res.ok = true;
            appendReturnValue(captured, ret);
            res.output = captured.toString();
        } catch (ScriptExecution.ScriptStoppedError stoppedErr) {
            runStopCleanupHooks(rhino, scope, ctxObj, execution, context);
            res.ok = false;
            res.stopped = true;
            res.error = "脚本已被用户停止";
            res.output = captured.toString();
            if (context != null) {
                ScriptStore.appendLog(context, "脚本已停止 [" + execution.scriptName + "]");
                ScriptApi.showToast(context, "已停止「" + execution.scriptName + "」");
            }
        } catch (RhinoException re) {
            if (execution.isStopped()) {
                runStopCleanupHooks(rhino, scope, ctxObj, execution, context);
                res.ok = false;
                res.stopped = true;
                res.error = "脚本已被用户停止";
                res.output = captured.toString();
            } else {
                res.ok = false;
                res.errorLine = re.lineNumber();
                res.error = "第 " + re.lineNumber() + " 行: " + re.details();
                res.output = captured.toString();
                String msg = "脚本异常 [" + (scriptId == null ? "adhoc" : scriptId) + "] " + res.error;
                Log.e(TAG, msg, re);
                if (context != null) {
                    ScriptStore.appendLog(context, msg);
                    ScriptApi.showToast(context, msg);
                }
            }
        } catch (Throwable t) {
            if (execution.isStopped()) {
                runStopCleanupHooks(rhino, scope, ctxObj, execution, context);
                res.ok = false;
                res.stopped = true;
                res.error = "脚本已被用户停止";
                res.output = captured.toString();
            } else {
                res.ok = false;
                res.error = t.getMessage();
                res.output = captured.toString();
                String msg = "脚本异常 [" + (scriptId == null ? "adhoc" : scriptId) + "]: " + t.getMessage();
                Log.e(TAG, msg, t);
                if (context != null) {
                    ScriptStore.appendLog(context, msg);
                    ScriptApi.showToast(context, msg);
                }
            }
        } finally {
            DialogManager.closeByRunToken(runToken);
            FridaHub.closeWaitersByRunToken(runToken);
            rhino.execution = null;
            org.mozilla.javascript.Context.exit();
            ACTIVE_BY_TOKEN.remove(runToken);
            if (!isAdhoc && scriptId != null) {
                ACTIVE_BY_SCRIPT_ID.remove(scriptId, execution);
            }
            notifyRunStateChanged();
            if (context != null) {
                final Context appCtx = context.getApplicationContext();
                KEEP_ALIVE_EXECUTOR.execute(() -> {
                    execution.awaitAllKeepAlive();
                    AppPowerManager.restoreByRunToken(appCtx, runToken);
                });
            }
            res.elapsedMs = System.currentTimeMillis() - start;
        }
        return res;
    }

    /**
     * Runs user-registered {@code api.onStop(fn)} callbacks and optional top-level
     * {@code function onStop(ctx)} inside a bounded 3-second cleanup window.
     */
    private static void runStopCleanupHooks(
            StoppableContext rhino,
            Scriptable scope,
            Scriptable ctxObj,
            ScriptExecution execution,
            Context context
    ) {
        if (scope == null || execution == null) return;
        execution.beginCleanupPhase();
        ScheduledFuture<?> watchdog = CLEANUP_WATCHDOG.schedule(
                execution::forceAbortCleanup, CLEANUP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            Object[] args = ctxObj != null ? new Object[]{ctxObj} : new Object[0];
            for (Function fn : execution.snapshotStopCallbacks()) {
                try {
                    fn.call(rhino, scope, scope, args);
                } catch (Throwable t) {
                    if (context != null) {
                        ScriptStore.appendLog(context, "onStop 回调异常 [" + execution.scriptName + "]: " + t.getMessage());
                    }
                }
            }
            Object onStopObj = scope.get("onStop", scope);
            if (onStopObj instanceof Function) {
                try {
                    ((Function) onStopObj).call(rhino, scope, scope, args);
                } catch (Throwable t) {
                    if (context != null) {
                        ScriptStore.appendLog(context, "onStop(ctx) 异常 [" + execution.scriptName + "]: " + t.getMessage());
                    }
                }
            }
        } finally {
            watchdog.cancel(false);
        }
    }

    private static void acquireHeaderKeepAliveAsync(Context context, ScriptExecution execution, List<String> pkgs) {
        if (context == null || execution == null || pkgs == null || pkgs.isEmpty()) return;
        final Context appCtx = context.getApplicationContext();
        final List<String> cleanPkgs = new ArrayList<>();
        for (String pkg : pkgs) {
            if (pkg != null && !pkg.trim().isEmpty()) {
                cleanPkgs.add(pkg.trim());
            }
        }
        if (cleanPkgs.isEmpty()) return;
        java.util.concurrent.CompletableFuture<Void> future = java.util.concurrent.CompletableFuture.runAsync(() -> {
            if (execution.isStopped()) return;
            List<String> acquired = new ArrayList<>();
            for (String pkg : cleanPkgs) {
                if (execution.isStopped()) break;
                try {
                    if (AppPowerManager.acquireKeepAlive(appCtx, execution.runToken, pkg) != null) {
                        acquired.add(pkg);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "acquireKeepAlive failed for " + pkg + ": " + t.getMessage());
                }
            }
            if (!acquired.isEmpty()) {
                ScriptStore.appendLog(appCtx, "框架保活已启用: " + acquired);
            }
        }, KEEP_ALIVE_EXECUTOR);
        for (String pkg : cleanPkgs) {
            execution.registerKeepAliveFuture(pkg, future);
        }
    }

    /**
     * Installs {@code api} and CommonJS {@code require(idOrName)} onto a Rhino execution scope.
     */
    private static ScriptApi installApiAndRequire(
            org.mozilla.javascript.Context rhino,
            Scriptable scope,
            Context context,
            String scriptId,
            String runToken,
            ScriptExecution execution,
            StringBuilder captured,
            ModuleResolver customResolver
    ) {
        ScriptApi api = null;
        if (context != null) {
            api = new ScriptApi(context, scriptId, runToken, scope, execution) {
                @Override
                public void log(String message) {
                    if (captured.length() > 0) captured.append('\n');
                    captured.append(message == null ? "" : message);
                    super.log(message);
                }
            };
            ScriptableObject.putProperty(scope, "api", org.mozilla.javascript.Context.javaToJS(api, scope));
        } else {
            // Minimal test api stub for JVM unit tests
            Scriptable testApi = rhino.newObject(scope);
            ScriptableObject.putProperty(testApi, "log", new BaseFunction() {
                @Override
                public Object call(org.mozilla.javascript.Context cx, Scriptable sc, Scriptable thisObj, Object[] args) {
                    String m = args.length > 0 ? org.mozilla.javascript.Context.toString(args[0]) : "";
                    if (captured.length() > 0) captured.append('\n');
                    captured.append(m);
                    return org.mozilla.javascript.Context.getUndefinedValue();
                }
            });
            ScriptableObject.putProperty(testApi, "onStop", new BaseFunction() {
                @Override
                public Object call(org.mozilla.javascript.Context cx, Scriptable sc, Scriptable thisObj, Object[] args) {
                    if (execution != null && args.length > 0 && args[0] instanceof Function) {
                        execution.addStopCallback((Function) args[0]);
                    }
                    return org.mozilla.javascript.Context.getUndefinedValue();
                }
            });
            ScriptableObject.putProperty(testApi, "isStopped", new BaseFunction() {
                @Override
                public Object call(org.mozilla.javascript.Context cx, Scriptable sc, Scriptable thisObj, Object[] args) {
                    return execution != null && execution.isStopped();
                }
            });
            ScriptableObject.putProperty(testApi, "sleep", new BaseFunction() {
                @Override
                public Object call(org.mozilla.javascript.Context cx, Scriptable sc, Scriptable thisObj, Object[] args) {
                    long ms = args.length > 0 ? Math.max(0L, (long) org.mozilla.javascript.Context.toNumber(args[0])) : 0L;
                    try {
                        Thread.sleep(ms);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return org.mozilla.javascript.Context.getUndefinedValue();
                }
            });
            ScriptableObject.putProperty(scope, "api", testApi);
        }

        // CommonJS require(moduleId) — strictly resolves by module ID with per-execution cache & circular safety
        final Map<String, Scriptable> moduleObjects = new HashMap<>();
        BaseFunction requireFn = new BaseFunction() {
            @Override
            public Object call(org.mozilla.javascript.Context cx, Scriptable sc, Scriptable thisObj, Object[] args) {
                if (args == null || args.length == 0 || RhinoBridge.isNullOrUndefined(args[0])) {
                    throw org.mozilla.javascript.Context.reportRuntimeError("require() 缺少模块 ID");
                }
                String ref = org.mozilla.javascript.Context.toString(args[0]).trim();
                if (ref.isEmpty()) {
                    throw org.mozilla.javascript.Context.reportRuntimeError("require() 模块 ID 不能为空");
                }
                ScriptItem mod = resolveModule(context, ref, customResolver);
                if (mod == null) {
                    throw org.mozilla.javascript.Context.reportRuntimeError("未找到模块 ID: " + ref + "（仅支持按模块 ID 导入）");
                }
                String modKey = (mod.id != null && !mod.id.isEmpty()) ? mod.id : ref;
                Scriptable existingMod = moduleObjects.get(modKey);
                if (existingMod != null) {
                    return existingMod.get("exports", existingMod);
                }

                // Also acquire any @keepAlive packages declared by the imported module asynchronously.
                if (context != null && mod.keepAlivePackages != null && !mod.keepAlivePackages.isEmpty()) {
                    acquireHeaderKeepAliveAsync(context, execution, mod.keepAlivePackages);
                }

                Scriptable exportsObj = cx.newObject(scope);
                Scriptable moduleObj = cx.newObject(scope);
                ScriptableObject.putProperty(moduleObj, "id", modKey);
                ScriptableObject.putProperty(moduleObj, "name", mod.name == null ? modKey : mod.name);
                ScriptableObject.putProperty(moduleObj, "exports", exportsObj);
                // Register BEFORE executing so circular require() gets the in-progress exports object.
                moduleObjects.put(modKey, moduleObj);

                Scriptable modScope = cx.newObject(scope);
                modScope.setPrototype(scope);
                modScope.setParentScope(null);
                ScriptableObject.putProperty(modScope, "module", moduleObj);
                ScriptableObject.putProperty(modScope, "exports", exportsObj);

                Script compiledMod = getOrCompile(cx, context != null ? modKey : null, mod.code);
                try {
                    compiledMod.exec(cx, modScope);
                } catch (Throwable t) {
                    moduleObjects.remove(modKey);
                    throw t;
                }
                return moduleObj.get("exports", moduleObj);
            }
        };
        ScriptableObject.putProperty(scope, "require", requireFn);
        return api;
    }

    /** Resolves a module strictly by its exact script ID (name lookup is intentionally disallowed). */
    private static ScriptItem resolveModule(Context context, String ref, ModuleResolver customResolver) {
        if (customResolver != null) {
            return customResolver.resolve(ref);
        }
        if (context == null || ref == null || ref.isEmpty()) return null;
        return ScriptStore.findById(context, ref);
    }

    private static Scriptable buildCtxObject(
            org.mozilla.javascript.Context rhino,
            Scriptable scope,
            String triggerAction,
            String functionId,
            boolean isScreenLocked,
            String foregroundApp,
            String sharedText,
            String[] sharedFiles,
            String sharedMime
    ) {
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
        return ctxObj;
    }

    private static void appendReturnValue(StringBuilder captured, Object ret) {
        if (ret != null && ret != org.mozilla.javascript.Context.getUndefinedValue()) {
            if (captured.length() > 0) captured.append('\n');
            captured.append("=> ").append(org.mozilla.javascript.Context.toString(ret));
        }
    }

    // =========================================================================
    // Reverse Frida Callback Execution (Shares Unified Rhino Setup)
    // =========================================================================

    public static FridaCallbackResult executeFridaCallbackSync(
            Context context,
            String ownerScriptId,
            String pkg,
            String processName,
            int userId,
            String action,
            String mode,
            String callId,
            String argsJson,
            boolean consumedByWaiter
    ) {
        FridaCallbackResult res = new FridaCallbackResult();
        long start = System.currentTimeMillis();
        String callbackCode;
        CompiledEntry cachedEntry = COMPILED_CACHE.get(ownerScriptId);
        if (cachedEntry != null) {
            callbackCode = cachedEntry.code;
        } else {
            ScriptItem item = ScriptStore.findById(context, ownerScriptId);
            if (item == null) {
                res.ok = false;
                res.error = "未找到脚本: " + ownerScriptId;
                res.elapsedMs = System.currentTimeMillis() - start;
                return res;
            }
            callbackCode = item.code == null ? "" : item.code;
        }

        final StringBuilder captured = new StringBuilder();
        final String runToken = ownerScriptId + "_cb_" + System.nanoTime();
        final ScriptExecution execution = new ScriptExecution(runToken, ownerScriptId, ownerScriptId, true);
        execution.attachWorkerThread(Thread.currentThread());

        boolean isScreenLocked = false;
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            isScreenLocked = km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
        }

        StoppableContext rhino = (StoppableContext) RHINO_FACTORY.enterContext();
        rhino.execution = execution;
        try {
            Scriptable scope = newLightScope(rhino);
            ScriptApi api = installApiAndRequire(
                    rhino, scope, context, ownerScriptId, runToken, execution, captured, null);

            Script compiled = getOrCompile(rhino, ownerScriptId, callbackCode);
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
            ScriptableObject.putProperty(fridaObj, "userId", Math.max(0, userId));
            ScriptableObject.putProperty(fridaObj, "action", action == null ? "" : action);
            ScriptableObject.putProperty(fridaObj, "mode", mode == null ? "emit" : mode);
            ScriptableObject.putProperty(fridaObj, "callId", callId == null ? "" : callId);
            ScriptableObject.putProperty(fridaObj, "args", jsArgsArr);
            ScriptableObject.putProperty(fridaObj, "data", firstData);

            String triggerAction = "call".equals(mode) ? "frida_callback" : "frida_event";
            Scriptable ctxObj = buildCtxObject(rhino, scope, triggerAction, ownerScriptId,
                    isScreenLocked, pkg == null ? "" : pkg, "", null, "");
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
                res.error = "脚本 [" + ownerScriptId + "] 未注册 Frida 回调处理函数: " + action
                        + "（请使用 api.frida.on(\"" + action + "\", fn) 或 function onFrida(ctx)）";
                res.output = captured.toString();
                ScriptStore.appendLog(context, "Frida 回调未匹配 [" + ownerScriptId + " <- " + pkg + "] " + action);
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
            String msg = "Frida 回调异常 [" + ownerScriptId + " <- " + pkg + "#" + action + "] " + res.error;
            Log.e(TAG, msg, re);
            ScriptStore.appendLog(context, msg);
        } catch (Throwable t) {
            res.ok = false;
            res.error = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
            res.output = captured.toString();
            String msg = "Frida 回调异常 [" + ownerScriptId + " <- " + pkg + "#" + action + "]: " + res.error;
            Log.e(TAG, msg, t);
            ScriptStore.appendLog(context, msg);
        } finally {
            DialogManager.closeByRunToken(runToken);
            AppPowerManager.restoreByRunToken(context, runToken);
            FridaHub.closeWaitersByRunToken(runToken);
            rhino.execution = null;
            org.mozilla.javascript.Context.exit();
            res.elapsedMs = System.currentTimeMillis() - start;
        }
        return res;
    }
}
