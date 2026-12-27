package com.shortcutx;

import com.shortcutx.data.ShortcutTriggers;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hooks com.miui.server.input.util.ShortCutActionsUtils#triggerFunction in system_server.
 *
 * Interception strategy (only hooks the trigger point):
 * 1. Direct mode: write a value starting with "shortcutx_" (e.g. "shortcutx_qianji_ai")
 *    directly to the native Settings.System key (e.g. double_click_power_key).
 * 2. Override mode: write a value (e.g. "shortcutx_qianji_ai") to
 *    Settings.System["shortcutx_" + action] (e.g. shortcutx_double_click_mi_ai_key).
 *    Useful for triggers like MiAiKeyRuleV2 or VolumeDownKeyRule whose rule classes
 *    validate or map the native Settings.System value before calling triggerFunction.
 *
 * When intercepted, dispatches the call to com.shortcutx.provider (Rhino JS engine in app process)
 * and blocks the original MIUI action via param.setResult(true).
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[ShortcutX] ";
    private static final String TARGET_PACKAGE = "android";
    private static final String TARGET_CLASS = "com.miui.server.input.util.ShortCutActionsUtils";
    private static final String TARGET_METHOD = "triggerFunction";

    private static final Uri DISPATCH_URI = Uri.parse("content://com.shortcutx.provider");
    private static final String METHOD_RUN_SCRIPT = "run_script";
    private static final String EXTRA_TRIGGER_ACTION = "trigger_action";

    private static volatile ExecutorService sDispatchExecutor;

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
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            // Any other package in LSPosed scope: inject the configured Frida handler script
            // into this App process (com.fuck.iab style in-process Frida runtime injection).
            try {
                com.shortcutx.frida.FridaRuntime.onPackageLoaded(lpparam);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "FridaRuntime error: " + t);
            }
            return;
        }

        try {
            Class<?> clazz = XposedHelpers.findClassIfExists(TARGET_CLASS, lpparam.classLoader);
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

            // HyperOS 4.0 signature:
            // public boolean triggerFunction(String function, String action, Bundle extras,
            //                                boolean hapticFeedback, String effectKey)
            boolean hooked = tryHook(
                    clazz,
                    hook,
                    String.class,
                    String.class,
                    Bundle.class,
                    boolean.class,
                    String.class
            );

            if (!hooked) {
                // Fallback for older MIUI versions with only the 4-arg method.
                hooked = tryHook(
                        clazz,
                        hook,
                        String.class,
                        String.class,
                        Bundle.class,
                        boolean.class
                );
            }

            XposedBridge.log(TAG + (hooked
                    ? "Successfully hooked " + TARGET_CLASS + "#" + TARGET_METHOD
                    : "Failed to find matching " + TARGET_METHOD + " signature"));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Error while hooking " + TARGET_CLASS);
            XposedBridge.log(t);
        }
    }

    private boolean tryHook(Class<?> clazz, XC_MethodHook hook, Class<?>... paramTypes) {
        try {
            Object[] paramsAndCallback = new Object[paramTypes.length + 1];
            System.arraycopy(paramTypes, 0, paramsAndCallback, 0, paramTypes.length);
            paramsAndCallback[paramTypes.length] = hook;
            XposedHelpers.findAndHookMethod(clazz, TARGET_METHOD, paramsAndCallback);
            return true;
        } catch (NoSuchMethodError | XposedHelpers.ClassNotFoundError ignored) {
            return false;
        }
    }

    private void handleTriggerFunction(XC_MethodHook.MethodHookParam param) {
        String function = (String) param.args[0];
        String action = (String) param.args[1];

        Context context = getContext(param.thisObject);
        String customValue = resolveCustomValue(context, function, action);

        XposedBridge.log(TAG + "triggerFunction called: action=" + action
                + ", function=" + function
                + (customValue != null ? ", matched=" + customValue : ""));

        if (customValue == null) {
            return;
        }

        // If configured to fall back to system default on lockscreen, do not block the original action.
        if (context != null && action != null && !action.isEmpty()) {
            try {
                android.app.KeyguardManager km = (android.app.KeyguardManager)
                        context.getSystemService(Context.KEYGUARD_SERVICE);
                if (km != null && km.isKeyguardLocked()) {
                    String lockSys = Settings.System.getString(
                            context.getContentResolver(),
                            "shortcutx_lock_sys_" + action);
                    if ("1".equals(lockSys)) {
                        XposedBridge.log(TAG + "Lockscreen system default pass-through: action=" + action);
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // Intercept and block original MIUI action.
        param.setResult(true);

        if (context == null) {
            XposedBridge.log(TAG + "mContext is null, cannot dispatch: " + customValue);
            return;
        }

        // Ignore key-release (ACTION_UP / power_up) follow-up calls sent by HyperOS
        // when long_press_power_key is configured to launch_voice_assistant.
        Bundle inExtras = (param.args.length > 2 && param.args[2] instanceof Bundle) ? (Bundle) param.args[2] : null;
        if (inExtras != null) {
            if ("power_up".equals(inExtras.getString("event_source"))
                    || inExtras.getInt("extra_key_action", 0) == 1
                    || "power_up".equals(inExtras.getString("extra_long_press_power_function"))) {
                XposedBridge.log(TAG + "Ignored release event for action=" + action + ", extras=" + inExtras);
                return;
            }
        }

        final String targetAction = action == null ? "" : action;
        final String targetFunction = customValue;

        // Dispatch asynchronously to com.shortcutx app process so input thread is never blocked.
        getExecutor().execute(() -> {
            try {
                Bundle extras = new Bundle();
                extras.putString(EXTRA_TRIGGER_ACTION, targetAction);
                try {
                    android.app.KeyguardManager km = (android.app.KeyguardManager)
                            context.getSystemService(Context.KEYGUARD_SERVICE);
                    if (km != null) {
                        extras.putBoolean("is_screen_locked", km.isKeyguardLocked());
                    }
                } catch (Throwable ignored) {
                }
                Bundle res = context.getContentResolver().call(
                        DISPATCH_URI,
                        METHOD_RUN_SCRIPT,
                        targetFunction,
                        extras
                );
                if (res == null || !res.getBoolean("ok", false)) {
                    showToast(context, "ShortcutX 拦截成功，但调度脚本失败: " + targetFunction);
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Dispatch failed for " + targetFunction + ": " + t);
                showToast(context, "ShortcutX 调度异常: " + t.getMessage());
            }
        });
    }

    private String resolveCustomValue(Context context, String function, String action) {
        if (isCustomValue(function)) {
            return function;
        }

        if (context != null && !TextUtils.isEmpty(action)) {
            try {
                String overrideValue = Settings.System.getString(
                        context.getContentResolver(),
                        ShortcutTriggers.OVERRIDE_KEY_PREFIX + action
                );
                if (!TextUtils.isEmpty(overrideValue) && !"none".equalsIgnoreCase(overrideValue)) {
                    return overrideValue;
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Failed reading override key for action=" + action + ": " + t);
            }
        }

        return null;
    }

    private boolean isCustomValue(String value) {
        return value != null && (value.startsWith(ShortcutTriggers.CUSTOM_PREFIX)
                || value.startsWith("shortcutx:"));
    }

    private Context getContext(Object instance) {
        if (instance == null) {
            return null;
        }
        try {
            Object ctx = XposedHelpers.getObjectField(instance, "mContext");
            if (ctx instanceof Context) {
                return (Context) ctx;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to read mContext: " + t);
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
