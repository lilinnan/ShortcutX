package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ShortcutTriggers;
import com.lilinnan.shortcutx.data.TriggerRuleStore;

import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.WindowManager;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Universal MIUI / HyperOS shortcut interceptor in {@code system_server}.
 *
 * <p>Supports three-way synchronous decisions right inside {@code system_server} based on
 * lockscreen state and foreground App/Activity:</p>
 * <ul>
 *   <li><b>PASS_THROUGH</b>: do not block — let HyperOS execute its original system action.</li>
 *   <li><b>BLOCK</b>: swallow the trigger silently ("无响应") without launching a script or system action.</li>
 *   <li><b>RUN</b>: block the native HyperOS action and dispatch the matched script / menu to ShortcutX.</li>
 * </ul>
 *
 * <p>Matching priority: {@code Lockscreen rule (if locked &amp; !lockAllow)} → exact {@code pkg/Activity}
 * (including {@code pkg/.SubActivity} shorthand) → exact {@code pkg} → global default action.</p>
 */
public class MainHook implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    private static final String TAG = "[ShortcutX] ";
    private static final String TARGET_PACKAGE = "android";
    private static final String TARGET_CLASS = "com.miui.server.input.util.ShortCutActionsUtils";
    private static final String TARGET_METHOD = "triggerFunction";
    private static final String LOCK_SYS_PREFIX = TriggerRuleStore.LOCKSCREEN_SYS_DEFAULT_PREFIX;
    private static final String RULE_KEY_PREFIX = TriggerRuleStore.RULE_KEY_PREFIX;
    private static final String FRIDA_VISIBLE_PKGS_KEY =
            com.lilinnan.shortcutx.frida.FridaProtocol.SETTING_FRIDA_VISIBLE_PKGS;
    private static final String FRIDA_PROVIDER_CLASS =
            "com.lilinnan.shortcutx.frida.FridaScriptProvider";

    private static final Uri DISPATCH_URI = Uri.parse("content://com.lilinnan.shortcutx.provider");
    private static final String METHOD_RUN_SCRIPT = "run_script";
    private static final String EXTRA_TRIGGER_ACTION = "trigger_action";

    private static final Pattern COMP_PATTERN = Pattern.compile(
            "([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/([a-zA-Z0-9_.$]+)");

    private static final Set<String> GESTURE_ACTIONS = new HashSet<>(Arrays.asList(
            "back_double_tap",
            "back_triple_tap",
            "fingerprint_double_tap",
            "three_gesture_down",
            "three_gesture_up",
            "three_gesture_long_press",
            "two_gesture_long_press",
            "double_knock",
            "knock_gesture_v",
            "knock_slide_shape",
            "knock_vertical_slid",
            "knock_long_press_horizontal_slid"
    ));

    private static final RuleSnapshot EMPTY_RULE = new RuleSnapshot(
            TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT, true, TriggerRuleStore.SPECIAL_BLOCK, new LinkedHashMap<>());

    private static volatile ExecutorService sDispatchExecutor;
    private static volatile boolean sObserverRegistered = false;
    private static final ConcurrentHashMap<String, RuleSnapshot> sRuleCache = new ConcurrentHashMap<>();
    /** Configured Frida target packages allowed to query ShortcutX FridaScriptProvider. */
    private static volatile Set<String> sFridaVisiblePkgs = java.util.Collections.emptySet();
    private static final Set<String> sLoggedVisibleCallers =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

    // Cached foreground state updated directly on BaseMiuiPhoneWindowManager focus changes
    private static volatile String sLastFocusedPkg = "";
    private static volatile String sLastFocusedComponent = "";
    private static volatile Object sPhoneWindowManager = null;

    private enum DecisionKind {
        PASS_THROUGH,
        BLOCK,
        RUN
    }

    private static final class Decision {
        final DecisionKind kind;
        final String targetId;
        final String foreground;

        Decision(DecisionKind kind, String targetId, String foreground) {
            this.kind = kind;
            this.targetId = targetId == null ? "" : targetId;
            this.foreground = foreground == null ? "" : foreground;
        }

        static final Decision PASS = new Decision(DecisionKind.PASS_THROUGH, "", "");
        static final Decision SILENT_BLOCK = new Decision(DecisionKind.BLOCK, "", "");
    }

    private static final class RuleSnapshot {
        final String defAction;
        final boolean lockAllow;
        final String lockFn;
        final Map<String, String> rules; // key: pkg or pkg/Activity, value: scriptId | __system_default__ | __block__ | multi_menu
        final boolean hasActive;

        RuleSnapshot(String defAction, boolean lockAllow, String lockFn, Map<String, String> rules) {
            this.defAction = TriggerRuleStore.isSystemDefault(defAction)
                    ? TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT : defAction.trim();
            this.lockAllow = lockAllow;
            this.lockFn = (lockFn == null || lockFn.trim().isEmpty())
                    ? TriggerRuleStore.SPECIAL_BLOCK : lockFn.trim();
            this.rules = rules;

            boolean active = !TriggerRuleStore.isSystemDefault(this.defAction)
                    || (!this.lockAllow && !TriggerRuleStore.isSystemDefault(this.lockFn));
            if (!active) {
                for (String v : rules.values()) {
                    if (!TriggerRuleStore.isSystemDefault(v)) {
                        active = true;
                        break;
                    }
                }
            }
            this.hasActive = active;
        }

        String matchForeground(String fgPkg, String fgComp) {
            if (rules.isEmpty()) return null;
            // 1. Exact pkg/Activity rules (including pkg/.SubActivity shorthand) take highest priority
            if (!TextUtils.isEmpty(fgComp)) {
                for (Map.Entry<String, String> e : rules.entrySet()) {
                    String k = e.getKey();
                    if (k.contains("/") && matchesComponent(fgComp, k)) {
                        return e.getValue();
                    }
                }
            }
            // 2. Exact package name match
            if (!TextUtils.isEmpty(fgPkg)) {
                String matched = rules.get(fgPkg);
                if (matched != null) {
                    return matched;
                }
            }
            return null;
        }
    }

    private static ExecutorService getExecutor() {
        if (sDispatchExecutor == null) {
            synchronized (MainHook.class) {
                if (sDispatchExecutor == null) {
                    sDispatchExecutor = Executors.newSingleThreadExecutor();
                }
            }
        }
        return sDispatchExecutor;
    }

    @Override
    public void initZygote(StartupParam startupParam) {
        if (startupParam != null && startupParam.modulePath != null && !startupParam.modulePath.isEmpty()) {
            com.lilinnan.shortcutx.frida.target.FridaRuntime.setModulePath(startupParam.modulePath);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            try {
                com.lilinnan.shortcutx.frida.target.FridaRuntime.onPackageLoaded(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "FridaRuntime error: " + t);
            }
            return;
        }

        ClassLoader cl = lpparam.classLoader;
        hookFocusedWindowTracker(cl);
        hookWakePathChecker(cl);
        hookAppsFilter(cl);
        hookTriggerFunction(cl);
        hookPowerKeyRule(cl);
        hookVolumeDownKeyRule(cl);
        hookMiAiKeyRules(cl);
        hookDefaultAndMiscSingleKeyRules(cl);
        hookCombinationKeyRule(cl);
        hookGestureSettingsAndServices(cl);
    }

    // =========================================================================
    // 0. Zero-Latency Foreground Window Tracker inside system_server
    // =========================================================================

    private void hookFocusedWindowTracker(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.server.policy.BaseMiuiPhoneWindowManager", cl);
        if (cls == null) return;
        boolean ok = tryHookAll(cls, "onDefaultDisplayFocusChangedLw", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sPhoneWindowManager = param.thisObject;
                if (param.args.length > 0 && param.args[0] != null) {
                    updateForegroundFromWindow(param.args[0]);
                }
            }
        });
        if (ok) {
            XposedBridge.log(TAG + "Hooked BaseMiuiPhoneWindowManager#onDefaultDisplayFocusChangedLw");
        }
    }

    private void updateForegroundFromWindow(Object win) {
        if (win == null) return;
        try {
            String pkg = null;
            try {
                Object p = XposedHelpers.callMethod(win, "getOwningPackage");
                if (p instanceof String) pkg = (String) p;
            } catch (Throwable ignored) {
            }
            // Ignore transient IME / StatusBar / ShortcutX overlay focus changes when tracking app Activity
            if ("com.android.systemui".equals(pkg)) {
                return;
            }
            String comp = extractComponentFromWindow(win, pkg);
            if (!TextUtils.isEmpty(pkg)) {
                boolean samePkg = pkg.equals(sLastFocusedPkg);
                sLastFocusedPkg = pkg;
                if (!TextUtils.isEmpty(comp)) {
                    sLastFocusedComponent = comp;
                } else if (!samePkg) {
                    sLastFocusedComponent = "";
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private String extractComponentFromWindow(Object win, String fallbackPkg) {
        if (win == null) return "";
        try {
            Object attrs = XposedHelpers.getObjectField(win, "mAttrs");
            if (attrs instanceof WindowManager.LayoutParams) {
                CharSequence title = ((WindowManager.LayoutParams) attrs).getTitle();
                if (title != null) {
                    String t = title.toString();
                    Matcher m = COMP_PATTERN.matcher(t);
                    if (m.find()) {
                        return m.group(1) + "/" + m.group(2);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String s = String.valueOf(win);
            Matcher m = COMP_PATTERN.matcher(s);
            if (m.find()) {
                return m.group(1) + "/" + m.group(2);
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * Resolves the current foreground {@code [packageName, pkg/Activity]} synchronously in system_server.
     */
    private String[] resolveCurrentForeground(Context context) {
        String pkg = "";
        String comp = "";

        // 1. Live focused window from BaseMiuiPhoneWindowManager (nanosecond in-process read)
        try {
            Object pwm = sPhoneWindowManager;
            if (pwm != null) {
                Object win = XposedHelpers.callMethod(pwm, "getFocusedWindow");
                if (win != null) {
                    Object p = XposedHelpers.callMethod(win, "getOwningPackage");
                    if (p instanceof String) pkg = (String) p;
                    comp = extractComponentFromWindow(win, pkg);
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. If focused window is a dialog/PopupWindow/IME without an Activity title, check cached or top task
        if (TextUtils.isEmpty(comp) && !TextUtils.isEmpty(pkg) && pkg.equals(sLastFocusedPkg)
                && !TextUtils.isEmpty(sLastFocusedComponent)) {
            comp = sLastFocusedComponent;
        }

        if (TextUtils.isEmpty(pkg) || TextUtils.isEmpty(comp) || "com.android.systemui".equals(pkg)) {
            try {
                if (context != null) {
                    ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) {
                        @SuppressWarnings("deprecation")
                        List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                        if (tasks != null && !tasks.isEmpty() && tasks.get(0).topActivity != null) {
                            ComponentName cn = tasks.get(0).topActivity;
                            if (TextUtils.isEmpty(pkg) || "com.android.systemui".equals(pkg)) {
                                pkg = cn.getPackageName();
                            }
                            if (TextUtils.isEmpty(comp) || "com.android.systemui".equals(pkg)) {
                                comp = cn.getPackageName() + "/" + cn.getClassName();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (TextUtils.isEmpty(pkg)) pkg = sLastFocusedPkg;
        if (TextUtils.isEmpty(comp)) comp = sLastFocusedComponent;

        return new String[]{pkg == null ? "" : pkg, comp == null ? "" : comp};
    }

    // =========================================================================
    // 1. Universal ShortCutActionsUtils#triggerFunction Hook
    // =========================================================================

    private void hookTriggerFunction(ClassLoader cl) {
        try {
            Class<?> clazz = XposedHelpers.findClassIfExists(TARGET_CLASS, cl);
            if (clazz == null) {
                XposedBridge.log(TAG + "Class not found: " + TARGET_CLASS);
                return;
            }

            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    handleTriggerFunction(param);
                }
            };

            boolean hooked = tryHook(
                    clazz, TARGET_METHOD, hook,
                    String.class, String.class, Bundle.class, boolean.class, String.class
            );
            if (!hooked) {
                hooked = tryHook(
                        clazz, TARGET_METHOD, hook,
                        String.class, String.class, Bundle.class, boolean.class
                );
            }
            XposedBridge.log(TAG + (hooked
                    ? "Hooked " + TARGET_CLASS + "#" + TARGET_METHOD
                    : "Failed to find matching " + TARGET_METHOD + " signature"));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Error hooking " + TARGET_CLASS);
            XposedBridge.log(t);
        }
    }

    private void handleTriggerFunction(XC_MethodHook.MethodHookParam param) {
        String function = (String) param.args[0];
        String rawAction = (String) param.args[1];
        String action = normalizeAction(rawAction);

        Context context = getContextField(param.thisObject);
        ensureObserverRegistered(context);

        Decision d = evaluateTrigger(context, action, function);
        if (d.kind == DecisionKind.PASS_THROUGH) {
            return;
        }

        XposedBridge.log(TAG + "triggerFunction: action=" + action
                + ", decision=" + d.kind
                + (d.targetId.isEmpty() ? "" : ", target=" + d.targetId)
                + (d.foreground.isEmpty() ? "" : ", fg=" + d.foreground));

        // Block original MIUI action for both BLOCK and RUN.
        param.setResult(true);

        if (d.kind == DecisionKind.BLOCK || context == null) {
            return;
        }

        // Ignore key-release (ACTION_UP / power_up) follow-up calls sent by HyperOS.
        Bundle inExtras = (param.args.length > 2 && param.args[2] instanceof Bundle) ? (Bundle) param.args[2] : null;
        if (inExtras != null) {
            if ("power_up".equals(inExtras.getString("event_source"))
                    || inExtras.getInt("extra_key_action", 0) == 1
                    || "power_up".equals(inExtras.getString("extra_long_press_power_function"))) {
                XposedBridge.log(TAG + "Ignored release event for action=" + action + ", extras=" + inExtras);
                return;
            }
        }

        dispatchToShortcutX(context, action, d.targetId, d.foreground);
    }

    // =========================================================================
    // 2. PowerKeyRule (long_press / double_click / five_click)
    // =========================================================================

    private void hookPowerKeyRule(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.server.input.shortcut.singlekeyrule.PowerKeyRule", cl);
        if (cls == null) return;

        int count = 0;

        if (tryHook(cls, "getMiuiMaxMultiPressCount", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Context ctx = getContextField(param.thisObject);
                ensureObserverRegistered(ctx);
                int cur = param.getResult() instanceof Integer ? (Integer) param.getResult() : 1;
                if (hasAnyActiveRule(ctx, "five_click_power_key") && cur < 5) {
                    param.setResult(5);
                } else if (hasAnyActiveRule(ctx, "double_click_power_key") && cur < 2) {
                    param.setResult(2);
                }
            }
        })) count++;

        if (tryHook(cls, "supportMiuiLongPress", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(param.getResult())) return;
                Context ctx = getContextField(param.thisObject);
                ensureObserverRegistered(ctx);
                if (hasAnyActiveRule(ctx, "long_press_power_key")) {
                    param.setResult(true);
                }
            }
        })) count++;

        if (tryHook(cls, "triggerLongPress", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                handleRuleHook(param, "long_press_power_key", true);
            }
        })) count++;

        if (tryHook(cls, "triggerDoubleClick", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                handleRuleHook(param, "double_click_power_key", true);
            }
        })) count++;

        if (tryHook(cls, "triggerFiveClick", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                handleRuleHook(param, "five_click_power_key", true);
            }
        })) count++;

        XposedBridge.log(TAG + "Hooked PowerKeyRule (" + count + " methods)");
    }

    // =========================================================================
    // 3. VolumeDownKeyRule (double_click_volume_down — screen on & off!)
    // =========================================================================

    private void hookVolumeDownKeyRule(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.server.input.shortcut.singlekeyrule.VolumeDownKeyRule", cl);
        if (cls == null) return;

        int count = 0;

        if (tryHook(cls, "getMiuiMaxMultiPressCount", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Context ctx = getContextField(param.thisObject);
                ensureObserverRegistered(ctx);
                int cur = param.getResult() instanceof Integer ? (Integer) param.getResult() : 1;
                if (cur < 2 && hasAnyActiveRule(ctx, "double_click_volume_down")) {
                    param.setResult(2);
                }
            }
        })) count++;

        if (tryHookAll(cls, "onMiuiMultiPress", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (extractFirstIntArg(param.args) != 2) return;
                handleRuleHook(param, "double_click_volume_down", false);
            }
        })) count++;

        XposedBridge.log(TAG + "Hooked VolumeDownKeyRule (" + count + " methods)");
    }

    // =========================================================================
    // 4. MiAiKeyRuleV2 & MiAiKeyRule (click / double_click / long_press AI key)
    // =========================================================================

    private void hookMiAiKeyRules(ClassLoader cl) {
        String[] ruleNames = {
                "com.android.server.input.shortcut.singlekeyrule.MiAiKeyRuleV2",
                "com.android.server.input.shortcut.singlekeyrule.MiAiKeyRule"
        };
        for (String name : ruleNames) {
            Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
            if (cls == null) continue;
            int count = 0;

            if (tryHook(cls, "getMiuiMaxMultiPressCount", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context ctx = getContextField(param.thisObject);
                    ensureObserverRegistered(ctx);
                    int cur = param.getResult() instanceof Integer ? (Integer) param.getResult() : 1;
                    if (cur < 2 && hasAnyActiveRule(ctx, "double_click_mi_ai_key")) {
                        param.setResult(2);
                    }
                }
            })) count++;

            if (tryHookAll(cls, "onMiuiPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    handleRuleHook(param, "click_mi_ai_key", false);
                }
            })) count++;

            if (tryHookAll(cls, "onMiuiMultiPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (extractFirstIntArg(param.args) != 2) return;
                    handleRuleHook(param, "double_click_mi_ai_key", false);
                }
            })) count++;

            if (tryHookAll(cls, "onMiuiLongPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    handleRuleHook(param, "long_press_mi_ai_key", false);
                }
            })) count++;

            XposedBridge.log(TAG + "Hooked " + cls.getSimpleName() + " (" + count + " methods)");
        }
    }

    // =========================================================================
    // 5. DefaultSingleKeyRule (Back/Menu), HomeKeyRule, CameraKeyRule, ShortcutKeyRule
    // =========================================================================

    private void hookDefaultAndMiscSingleKeyRules(ClassLoader cl) {
        String[] mapBasedRules = {
                "com.android.server.input.shortcut.singlekeyrule.DefaultSingleKeyRule",
                "com.android.server.input.shortcut.singlekeyrule.HomeKeyRule"
        };
        for (String name : mapBasedRules) {
            Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
            if (cls == null) continue;
            int count = 0;

            if (tryHook(cls, "miuiSupportLongPress", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getResult())) return;
                    Context ctx = getContextField(param.thisObject);
                    String action = getLongPressActionFromMap(param.thisObject);
                    ensureObserverRegistered(ctx);
                    if (action != null && hasAnyActiveRule(ctx, action)) {
                        param.setResult(true);
                    }
                }
            })) count++;

            if (tryHookAll(cls, "onMiuiLongPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String action = getLongPressActionFromMap(param.thisObject);
                    if (action != null) {
                        handleRuleHook(param, action, false);
                    }
                }
            })) count++;

            XposedBridge.log(TAG + "Hooked " + cls.getSimpleName() + " (" + count + " methods)");
        }

        Class<?> camCls = XposedHelpers.findClassIfExists(
                "com.android.server.input.shortcut.singlekeyrule.CameraKeyRule", cl);
        if (camCls != null) {
            tryHookAll(camCls, "onMiuiLongPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    handleRuleHook(param, "long_press_camera_key", false);
                }
            });
            XposedBridge.log(TAG + "Hooked CameraKeyRule");
        }

        Class<?> scCls = XposedHelpers.findClassIfExists(
                "com.android.server.input.shortcut.singlekeyrule.ShortcutKeyRule", cl);
        if (scCls != null) {
            tryHookAll(scCls, "onMiuiLongPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    handleRuleHook(param, "long_press_shortcut_key", false);
                }
            });
            XposedBridge.log(TAG + "Hooked ShortcutKeyRule");
        }
    }

    // =========================================================================
    // 6. DefaultCombinationKeyRule (all 6 key_combination_* shortcuts)
    // =========================================================================

    private void hookCombinationKeyRule(ClassLoader cl) {
        Class<?> cls = XposedHelpers.findClassIfExists(
                "com.android.server.input.shortcut.combinationkeyrule.DefaultCombinationKeyRule", cl);
        if (cls == null) return;

        int count = 0;

        if (tryHook(cls, "miuiPreCondition", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(param.getResult())) return;
                Context ctx = getContextField(param.thisObject);
                String action = getActionField(param.thisObject);
                ensureObserverRegistered(ctx);
                if (action != null && hasAnyActiveRule(ctx, action)) {
                    param.setResult(true);
                }
            }
        })) count++;

        if (tryHook(cls, "miuiExecute", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String action = getActionField(param.thisObject);
                if (action != null) {
                    handleRuleHook(param, action, false);
                }
            }
        })) count++;

        XposedBridge.log(TAG + "Hooked DefaultCombinationKeyRule (" + count + " methods)");
    }

    // =========================================================================
    // 7. Gesture Rules (BackTap, Three-Finger, Two-Finger, Knock, Fingerprint)
    // =========================================================================

    private void hookGestureSettingsAndServices(ClassLoader cl) {
        Class<?> miuiSettingsKey = XposedHelpers.findClassIfExists("android.provider.MiuiSettings$Key", cl);
        if (miuiSettingsKey != null) {
            boolean ok = tryHook(miuiSettingsKey, "getKeyAndGestureShortcutFunction", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !(param.args[0] instanceof Context) || !(param.args[1] instanceof String)) {
                        return;
                    }
                    Context ctx = (Context) param.args[0];
                    String action = (String) param.args[1];
                    ensureObserverRegistered(ctx);
                    if (!GESTURE_ACTIONS.contains(action)) return;
                    if (!hasAnyActiveRule(ctx, action)) return;
                    // If the native gesture already has a non-empty function, keep it so PASS_THROUGH
                    // works seamlessly for system default! Only synthesize a placeholder when native is empty/none
                    // so the gesture sensor / detector registers and reaches triggerFunction.
                    Object cur = param.getResult();
                    String curStr = cur instanceof String ? (String) cur : null;
                    if (TextUtils.isEmpty(curStr) || "none".equalsIgnoreCase(curStr)) {
                        param.setResult(TriggerRuleStore.MARKER_RULES_ONLY);
                    }
                }
            }, Context.class, String.class);
            if (ok) {
                XposedBridge.log(TAG + "Hooked MiuiSettings$Key#getKeyAndGestureShortcutFunction");
            }
        }

        Class<?> twoFingerCls = XposedHelpers.findClassIfExists(
                "com.miui.server.input.gesture.launchAifingergesture.MiuiLaunchAiFingerGestureManager", cl);
        if (twoFingerCls != null) {
            tryHookAll(twoFingerCls, "canPerformGesture", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getResult())) return;
                    Context ctx = getContextField(param.thisObject);
                    ensureObserverRegistered(ctx);
                    if (!hasAnyActiveRule(ctx, "two_gesture_long_press")) return;
                    try {
                        boolean screenOn = XposedHelpers.getBooleanField(param.thisObject, "mIsScreenOn");
                        boolean provisioned = XposedHelpers.getBooleanField(param.thisObject, "mDeviceProvisioned");
                        if (screenOn && provisioned) {
                            param.setResult(true);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log(TAG + "Hooked MiuiLaunchAiFingerGestureManager#canPerformGesture");
        }
    }

    // =========================================================================
    // Unified Decision Engine (PASS_THROUGH / BLOCK / RUN)
    // =========================================================================

    private void handleRuleHook(XC_MethodHook.MethodHookParam param, String action, boolean returnsBoolean) {
        Context ctx = getContextField(param.thisObject);
        ensureObserverRegistered(ctx);
        Decision d = evaluateTrigger(ctx, action, null);
        if (d.kind == DecisionKind.PASS_THROUGH) {
            return;
        }
        XposedBridge.log(TAG + action + " -> " + d.kind
                + (d.targetId.isEmpty() ? "" : " (" + d.targetId + ")")
                + (d.foreground.isEmpty() ? "" : " fg=" + d.foreground));
        param.setResult(returnsBoolean ? Boolean.TRUE : null);
        if (d.kind == DecisionKind.RUN && ctx != null) {
            dispatchToShortcutX(ctx, action, d.targetId, d.foreground);
        }
    }

    private Decision evaluateTrigger(Context context, String action, String nativeFunction) {
        RuleSnapshot rule = getRuleSnapshot(context, action);

        // Support legacy direct-mode where nativeFunction itself is a shortcutx_* script ID
        boolean nativeIsCustom = isDirectCustomScript(nativeFunction);
        if (!rule.hasActive && !nativeIsCustom) {
            // If nativeFunction was our synthesized gesture placeholder (MARKER_RULES_ONLY) and rule became inactive, swallow cleanly
            if (TriggerRuleStore.MARKER_RULES_ONLY.equals(nativeFunction)) {
                return Decision.SILENT_BLOCK;
            }
            return Decision.PASS;
        }

        // 1. Lockscreen check
        boolean locked = isKeyguardLocked(context);
        if (locked && !rule.lockAllow) {
            return decideFromActionValue(rule.lockFn, "", nativeFunction);
        }

        // 2. Foreground App / Activity rule match (only query foreground when per-app rules exist)
        String fgDisplay = "";
        String matched = null;
        if (!rule.rules.isEmpty()) {
            String[] fg = resolveCurrentForeground(context);
            String fgPkg = fg[0];
            String fgComp = fg[1];
            fgDisplay = !fgComp.isEmpty() ? fgComp : fgPkg;
            matched = rule.matchForeground(fgPkg, fgComp);
        }

        String chosen = matched != null ? matched
                : (!TriggerRuleStore.isSystemDefault(rule.defAction) ? rule.defAction
                : (nativeIsCustom ? nativeFunction : TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT));

        return decideFromActionValue(chosen, fgDisplay, nativeFunction);
    }

    private Decision decideFromActionValue(String actionValue, String fgDisplay, String nativeFunction) {
        if (TriggerRuleStore.isSystemDefault(actionValue)) {
            // If this gesture only reached triggerFunction because we synthesized MARKER_RULES_ONLY
            // (native setting was actually empty/none), don't let ShortCutActionsUtils complain about unknown function.
            if (TriggerRuleStore.MARKER_RULES_ONLY.equals(nativeFunction)) {
                return Decision.SILENT_BLOCK;
            }
            return Decision.PASS;
        }
        if (TriggerRuleStore.isBlock(actionValue)) {
            return Decision.SILENT_BLOCK;
        }
        if (TriggerRuleStore.MARKER_RULES_ONLY.equals(actionValue)) {
            return Decision.PASS;
        }
        return new Decision(DecisionKind.RUN, actionValue, fgDisplay);
    }

    private boolean hasAnyActiveRule(Context context, String action) {
        return getRuleSnapshot(context, action).hasActive;
    }

    private RuleSnapshot getRuleSnapshot(Context context, String action) {
        if (context == null || TextUtils.isEmpty(action)) return EMPTY_RULE;
        if (sObserverRegistered) {
            RuleSnapshot cached = sRuleCache.get(action);
            if (cached != null) return cached;
        }
        RuleSnapshot loaded = loadRuleSnapshot(context.getContentResolver(), action);
        if (sObserverRegistered) {
            sRuleCache.put(action, loaded);
        }
        return loaded;
    }

    private RuleSnapshot loadRuleSnapshot(ContentResolver resolver, String action) {
        try {
            String ruleJson = Settings.System.getString(resolver, RULE_KEY_PREFIX + action);
            if (!TextUtils.isEmpty(ruleJson)) {
                JSONObject o = new JSONObject(ruleJson);
                String def = o.optString("def", TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT);
                boolean lockAllow = o.optBoolean("lockAllow", true);
                String lockFn = o.optString("lockFn", TriggerRuleStore.SPECIAL_BLOCK);
                Map<String, String> rules = new LinkedHashMap<>();
                JSONObject rObj = o.optJSONObject("rules");
                if (rObj != null) {
                    Iterator<String> it = rObj.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = rObj.optString(k, "");
                        if (!TextUtils.isEmpty(k)) {
                            rules.put(k.trim(), v.trim());
                        }
                    }
                }
                return new RuleSnapshot(def, lockAllow, lockFn, rules);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed parsing rule JSON for " + action + ": " + t);
        }

        // Legacy fallback: read shortcutx_<action> & shortcutx_lock_sys_<action>
        try {
            String legacy = Settings.System.getString(resolver, ShortcutTriggers.OVERRIDE_KEY_PREFIX + action);
            if (!TextUtils.isEmpty(legacy) && !"none".equalsIgnoreCase(legacy)
                    && !TriggerRuleStore.MARKER_RULES_ONLY.equals(legacy)) {
                String lockSys = Settings.System.getString(resolver, LOCK_SYS_PREFIX + action);
                boolean lockAllow = !"1".equals(lockSys);
                String lockFn = "1".equals(lockSys)
                        ? TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT : TriggerRuleStore.SPECIAL_BLOCK;
                return new RuleSnapshot(legacy, lockAllow, lockFn, new LinkedHashMap<>());
            }
        } catch (Throwable ignored) {
        }
        return EMPTY_RULE;
    }

    // =========================================================================
    // Live ContentObserver Relay & Cache Invalidation
    // =========================================================================

    private void ensureObserverRegistered(Context context) {
        if (sObserverRegistered || context == null) return;
        synchronized (MainHook.class) {
            if (sObserverRegistered) return;
            try {
                final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
                final ContentResolver resolver = appCtx.getContentResolver();
                Handler handler = new Handler(Looper.getMainLooper());
                ContentObserver observer = new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange, Uri uri) {
                        if (uri == null) return;
                        String key = uri.getLastPathSegment();
                        if (TextUtils.isEmpty(key)) return;
                        if (FRIDA_VISIBLE_PKGS_KEY.equals(key)) {
                            reloadFridaVisiblePkgs(resolver);
                            return;
                        }
                        String action = null;
                        if (key.startsWith(RULE_KEY_PREFIX)) {
                            action = key.substring(RULE_KEY_PREFIX.length());
                        } else if (key.startsWith(LOCK_SYS_PREFIX)) {
                            action = key.substring(LOCK_SYS_PREFIX.length());
                        } else if (key.startsWith(ShortcutTriggers.OVERRIDE_KEY_PREFIX)) {
                            action = key.substring(ShortcutTriggers.OVERRIDE_KEY_PREFIX.length());
                        }
                        if (TextUtils.isEmpty(action)) return;

                        RuleSnapshot updated = loadRuleSnapshot(resolver, action);
                        sRuleCache.put(action, updated);
                        XposedBridge.log(TAG + "Rule synced: " + action
                                + " active=" + updated.hasActive
                                + " def=" + updated.defAction
                                + " appRules=" + updated.rules.size());

                        if (GESTURE_ACTIONS.contains(action)) {
                            try {
                                resolver.notifyChange(Settings.System.getUriFor(action), null);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                };
                resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer);
                reloadFridaVisiblePkgs(resolver);
                sObserverRegistered = true;
                XposedBridge.log(TAG + "Registered live Settings.System rule observer");
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Failed registering rule observer: " + t);
            }
        }
    }

    // =========================================================================
    // Matching & Helpers
    // =========================================================================

    private static boolean matchesComponent(String fgComp, String ruleKey) {
        if (fgComp.equals(ruleKey)) return true;
        int slash = ruleKey.indexOf('/');
        if (slash > 0 && slash + 1 < ruleKey.length()) {
            String pkg = ruleKey.substring(0, slash);
            String cls = ruleKey.substring(slash + 1);
            if (cls.startsWith(".")) {
                String expanded = pkg + "/" + pkg + cls;
                if (fgComp.equals(expanded)) return true;
            } else if (cls.startsWith(pkg + ".")) {
                String shortened = pkg + "/" + cls.substring(pkg.length());
                if (fgComp.equals(shortened)) return true;
            }
        }
        return false;
    }

    private boolean isKeyguardLocked(Context context) {
        if (context == null) return false;
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isDirectCustomScript(String value) {
        if (value == null || TriggerRuleStore.MARKER_RULES_ONLY.equals(value)) return false;
        return value.startsWith(ShortcutTriggers.CUSTOM_PREFIX) || value.startsWith("shortcutx:");
    }

    private String normalizeAction(String action) {
        if ("five_tap_power".equals(action)) {
            return "five_click_power_key";
        }
        return action == null ? "" : action;
    }

    private int extractFirstIntArg(Object[] args) {
        if (args == null) return 0;
        for (Object a : args) {
            if (a instanceof Integer) return (Integer) a;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private String getLongPressActionFromMap(Object ruleObj) {
        try {
            Object map = XposedHelpers.getObjectField(ruleObj, "mActionMapForType");
            if (map instanceof Map) {
                Object val = ((Map<?, ?>) map).get("longPress");
                if (val instanceof String && !((String) val).isEmpty()) {
                    return (String) val;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // =========================================================================
    // Async Dispatch to ShortcutX App Process
    // =========================================================================

    private void dispatchToShortcutX(final Context context, final String action,
                                     final String customValue, final String foreground) {
        if (context == null || TextUtils.isEmpty(customValue)) return;

        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShortcutX:KeyDispatch");
                wl.setReferenceCounted(false);
                wl.acquire(3000L);
            }
        } catch (Throwable ignored) {
        }

        final PowerManager.WakeLock wakeLock = wl;
        final String targetAction = action == null ? "" : action;

        getExecutor().execute(() -> {
            try {
                Bundle extras = new Bundle();
                extras.putString(EXTRA_TRIGGER_ACTION, targetAction);
                extras.putBoolean("is_screen_locked", isKeyguardLocked(context));
                if (!TextUtils.isEmpty(foreground)) {
                    extras.putString("foreground_app", foreground);
                }
                Bundle res = context.getContentResolver().call(
                        DISPATCH_URI,
                        METHOD_RUN_SCRIPT,
                        customValue,
                        extras
                );
                if (res == null || !res.getBoolean("ok", false)) {
                    showToast(context, "ShortcutX 拦截成功，但调度脚本失败: " + customValue);
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Dispatch failed for " + customValue + ": " + t);
                showToast(context, "ShortcutX 调度异常: " + t.getMessage());
            } finally {
                if (wakeLock != null) {
                    try {
                        if (wakeLock.isHeld()) wakeLock.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    // =========================================================================
    // HyperOS WakePathChecker Allowlist for ShortcutX Bidirectional Frida IPC
    // =========================================================================

    private void hookWakePathChecker(ClassLoader cl) {
        Class<?> checker = XposedHelpers.findClassIfExists("com.miui.server.WakePathChecker", cl);
        if (checker == null) return;

        tryHookAll(checker, "checkBroadcastWakePath", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof android.content.Intent)) {
                    return;
                }
                android.content.Intent intent = (android.content.Intent) param.args[0];
                String action = intent.getAction();
                if (action == null || !action.startsWith("com.lilinnan.shortcutx.action.FRIDA_")) {
                    return;
                }
                String pkg = intent.getPackage();
                if (pkg == null && intent.getComponent() != null) {
                    pkg = intent.getComponent().getPackageName();
                }
                if ("com.lilinnan.shortcutx".equals(pkg)) {
                    param.setResult(Boolean.TRUE);
                }
            }
        });

        tryHookAll(checker, "isAllowedByWakePathRule", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                // Signature: (String action, String className, String caller, String callee, ...)
                if (param.args == null || param.args.length < 4) return;
                if (!"com.lilinnan.shortcutx".equals(param.args[3])) return;
                String action = param.args[0] instanceof String ? (String) param.args[0] : "";
                String className = param.args[1] instanceof String ? (String) param.args[1] : "";
                if (action.startsWith("com.lilinnan.shortcutx.action.FRIDA_")
                        || "com.lilinnan.shortcutx.ScriptDispatchProvider".equals(className)
                        || "com.lilinnan.shortcutx.frida.FridaScriptProvider".equals(className)) {
                    param.setResult(Boolean.TRUE);
                }
            }
        });
    }

    // =========================================================================
    // Android 15+ Visibility Grant (Strictly FridaScriptProvider for Configured Targets)
    // =========================================================================

    private void hookAppsFilter(ClassLoader cl) {
        // Load persisted Frida target package allowlist right after systemReady (before user apps start).
        Class<?> amsCls = XposedHelpers.findClassIfExists("com.android.server.am.ActivityManagerService", cl);
        if (amsCls != null) {
            tryHookAll(amsCls, "systemReady", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context ctx = getContextField(param.thisObject);
                    if (ctx != null) {
                        ensureObserverRegistered(ctx);
                    }
                }
            });
        }

        // Hook ComputerEngine#shouldFilterApplication directly (Android 15+):
        // 1) Scopes visibility strictly to FridaScriptProvider (ShortcutX stays hidden from getInstalledPackages).
        // 2) Runs above AppsFilterBase#shouldFilterApplication, avoiding ArtMethod hook conflicts with
        //    third-party Zygisk modules (e.g. HMA-OSS vmtools hooking AppsFilterImpl#shouldFilterApplication).
        Class<?> computerCls = XposedHelpers.findClassIfExists("com.android.server.pm.ComputerEngine", cl);
        if (computerCls == null) return;

        boolean hooked = tryHookAll(computerCls, "shouldFilterApplication", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Set<String> allowed = sFridaVisiblePkgs;
                if (allowed.isEmpty()) return;
                if (param.args == null || param.args.length < 3
                        || !(param.args[1] instanceof Integer)
                        || !(param.args[2] instanceof ComponentName)) {
                    return;
                }
                ComponentName comp = (ComponentName) param.args[2];
                if (!com.lilinnan.shortcutx.frida.FridaProtocol.SHORTCUTX_PACKAGE.equals(comp.getPackageName())
                        || !FRIDA_PROVIDER_CLASS.equals(comp.getClassName())) {
                    return;
                }
                int callingUid = (Integer) param.args[1];
                String matchedCaller = findAllowedFridaCallerByUid(param.thisObject, callingUid, allowed);
                if (matchedCaller != null) {
                    param.setResult(Boolean.FALSE);
                    if (sLoggedVisibleCallers.add(matchedCaller)) {
                        XposedBridge.log(TAG + "Frida provider visibility granted: " + matchedCaller);
                    }
                }
            }
        });
        if (hooked) {
            XposedBridge.log(TAG + "Hooked ComputerEngine#shouldFilterApplication for Frida targets");
        }
    }

    private void reloadFridaVisiblePkgs(ContentResolver resolver) {
        if (resolver == null) return;
        try {
            String raw = Settings.System.getString(resolver, FRIDA_VISIBLE_PKGS_KEY);
            if (TextUtils.isEmpty(raw)) {
                sFridaVisiblePkgs = java.util.Collections.emptySet();
                sLoggedVisibleCallers.clear();
                return;
            }
            Set<String> next = new HashSet<>();
            for (String part : raw.split(",")) {
                String p = part.trim();
                if (!p.isEmpty()) next.add(p);
            }
            sFridaVisiblePkgs = next.isEmpty()
                    ? java.util.Collections.emptySet()
                    : java.util.Collections.unmodifiableSet(next);
            sLoggedVisibleCallers.clear();
            XposedBridge.log(TAG + "Frida AppsFilter allowlist synced (" + sFridaVisiblePkgs.size() + " pkgs)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "reloadFridaVisiblePkgs failed: " + t);
        }
    }

    private static String extractPackageName(Object pkgState) {
        if (pkgState == null) return null;
        try {
            Object p = XposedHelpers.callMethod(pkgState, "getPackageName");
            return p instanceof String ? (String) p : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String findAllowedFridaCallerByUid(Object computer, int callingUid, Set<String> allowed) {
        if (computer == null || callingUid < 0) return null;
        int appId = callingUid % 100000;
        if (appId < android.os.Process.FIRST_APPLICATION_UID) return null;
        try {
            Object settings = XposedHelpers.getObjectField(computer, "mSettings");
            if (settings != null) {
                Object callingSetting = XposedHelpers.callMethod(settings, "getSettingBase", appId);
                String matched = findAllowedFridaCaller(callingSetting, allowed);
                if (matched != null) return matched;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object res = XposedHelpers.callMethod(
                    computer, "getPackagesForUidInternal", callingUid, android.os.Process.SYSTEM_UID);
            if (res instanceof String[]) {
                for (String p : (String[]) res) {
                    if (p != null && allowed.contains(p)) return p;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String findAllowedFridaCaller(Object callingSetting, Set<String> allowed) {
        if (callingSetting == null) return null;
        String directPkg = extractPackageName(callingSetting);
        if (directPkg != null) {
            return allowed.contains(directPkg) ? directPkg : null;
        }
        // SharedUserSetting: check all packages sharing this UID.
        try {
            Object states = XposedHelpers.callMethod(callingSetting, "getPackageStates");
            if (states instanceof Iterable) {
                for (Object st : (Iterable<?>) states) {
                    String p = extractPackageName(st);
                    if (p != null && allowed.contains(p)) return p;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object pkgs = XposedHelpers.getObjectField(callingSetting, "packages");
            if (pkgs instanceof Map) {
                for (Object k : ((Map<?, ?>) pkgs).keySet()) {
                    if (k instanceof String && allowed.contains(k)) return (String) k;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // =========================================================================
    // Reflection & Hook Helpers
    // =========================================================================

    private boolean tryHook(Class<?> clazz, String methodName, XC_MethodHook hook, Class<?>... paramTypes) {
        try {
            Object[] paramsAndCallback = new Object[paramTypes.length + 1];
            System.arraycopy(paramTypes, 0, paramsAndCallback, 0, paramTypes.length);
            paramsAndCallback[paramTypes.length] = hook;
            XposedHelpers.findAndHookMethod(clazz, methodName, paramsAndCallback);
            return true;
        } catch (NoSuchMethodError | XposedHelpers.ClassNotFoundError ignored) {
            return false;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "tryHook failed " + clazz.getSimpleName() + "#" + methodName + ": " + t);
            return false;
        }
    }

    private boolean tryHookAll(Class<?> clazz, String methodName, XC_MethodHook hook) {
        try {
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(clazz, methodName, hook);
            return hooks != null && !hooks.isEmpty();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "tryHookAll failed " + clazz.getSimpleName() + "#" + methodName + ": " + t);
            return false;
        }
    }

    private Context getContextField(Object instance) {
        if (instance == null) return null;
        try {
            Object ctx = XposedHelpers.getObjectField(instance, "mContext");
            if (ctx instanceof Context) return (Context) ctx;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String getActionField(Object instance) {
        if (instance == null) return null;
        try {
            Object act = XposedHelpers.getObjectField(instance, "mAction");
            if (act instanceof String && !((String) act).isEmpty()) return (String) act;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void showToast(final Context context, final String text) {
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null) {
                new Handler(mainLooper).post(() -> {
                    try {
                        Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "Failed to show Toast: " + t);
                    }
                });
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to post Toast: " + t);
        }
    }
}
