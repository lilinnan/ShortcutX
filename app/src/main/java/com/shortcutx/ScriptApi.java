package com.shortcutx;

import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptPrefsXml;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.data.AiConfigStore;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Toast;

import org.json.JSONObject;

import com.shortcutx.frida.FridaStore;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Full host API exposed to JavaScript scripts as the global object `api`.
 */
public class ScriptApi {

    private static final String TAG = "ShortcutX-Script";
    /** openAiChat 失败时返回的统一前缀，调用方据此区分错误信息与模型输出。 */
    public static final String AI_ERROR_PREFIX = "【AI错误】";
    private static final String PREF_KV = "shortcutx_kv";
    public static final String PREF_KV_PREFIX = "shortcutx_kv_";
    private static final String NOTIF_CHANNEL_ID = "shortcutx_script_notif";
    private static final AtomicBoolean sTorchState = new AtomicBoolean(false);
    private static final AtomicInteger sNotifSeq = new AtomicInteger(100);

    private final Context mContext;
    private final String mScriptId;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    public ScriptApi(Context context) {
        this(context, null);
    }

    public ScriptApi(Context context, String scriptId) {
        this.mContext = context.getApplicationContext();
        this.mScriptId = (scriptId == null || scriptId.trim().isEmpty()) ? null : scriptId.trim();
    }

    public String getScriptId() {
        return mScriptId == null ? "" : mScriptId;
    }

    private SharedPreferences kvPrefs() {
        String name = (mScriptId != null) ? (PREF_KV_PREFIX + mScriptId) : PREF_KV;
        return mContext.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    // =========================================================================
    // 1. Feedback & Logging
    // =========================================================================

    public void toast(final String message) {
        final String text = message == null ? "" : message;
        mMainHandler.post(() -> Toast.makeText(mContext, text, Toast.LENGTH_SHORT).show());
    }

    public void log(String message) {
        String text = message == null ? "" : message;
        Log.i(TAG, text);
        ScriptStore.appendLog(mContext, text);
    }

    public void sleep(long ms) {
        try {
            Thread.sleep(Math.max(0, ms));
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    public void vibrate(long ms) {
        try {
            Vibrator vibrator = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(Math.max(10, ms), VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Throwable t) {
            log("vibrate error: " + t.getMessage());
        }
    }

    public void notify(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) mContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        NOTIF_CHANNEL_ID, "ShortcutX 脚本通知", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(mContext, NOTIF_CHANNEL_ID)
                    : new Notification.Builder(mContext);
            b.setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title == null ? "ShortcutX" : title)
                    .setContentText(text == null ? "" : text)
                    .setAutoCancel(true);
            nm.notify(sNotifSeq.incrementAndGet(), b.build());
        } catch (Throwable t) {
            log("notify error: " + t.getMessage());
        }
    }

    public void alert(final String title, final String message) {
        String safeTitle = (title == null ? "ShortcutX" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity"
                + " -f 0x18080000"
                + " --es mode alert"
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeMsg + "'");
        if (out.contains("Error")) {
            toast((title != null ? title + ": " : "") + (message == null ? "" : message));
        }
    }

    /**
     * Shows a translucent dialog-style Activity and blocks until the user picks an item
     * (returns index) or cancels (returns -1). No SYSTEM_ALERT_WINDOW permission required.
     */
    public int choose(final String title, final Object rawItems) {
        final String[] items = toStringArray(rawItems);
        if (items.length == 0) {
            return -1;
        }
        String reqId = "c_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);

        String safeTitle = (title == null ? "请选择" : title).replace("'", "'\\''");
        StringBuilder arrArg = new StringBuilder();
        for (int i = 0; i < items.length; i++) {
            if (i > 0) arrArg.append(',');
            arrArg.append(items[i].replace(",", "，").replace("'", "'\\''"));
        }
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity"
                + " -f 0x18080000"
                + " --es mode choose"
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --esa items '" + arrArg + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, -1);
            toast("弹窗启动失败");
            return -1;
        }
        try {
            pending.latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return pending.choice.get();
    }

    /**
     * Shows a centered custom Liquid Glass multi-level menu (unlimited nesting depth).
     * Accepts a JS Array of items (or JSON array string). Each item can be:
     * - String shorthand (title = value)
     * - Object { title, subtitle?, right?, value?, key?, type?, defaultValue?, hint?,
     *            multiline?, format?, min?, max?, step?, unit?, options?, children?: [...] }
     * Supported types: item(default), input/text, password, number/integer, decimal/float,
     * date, time, datetime, slider/range, switch/toggle/bool, multi/checkbox, color, rating/rate.
     * Returns the chosen item's value (or edited/selected value), or "" if cancelled.
     */
    public String menu(final String title, final Object rawItems) {
        return menu(title, rawItems, null);
    }

    /**
     * Same as {@link #menu(String, Object)}, with optional root {@code options}:
     * {@code { confirmText?, cancelText?, confirmValue?, onCancel? }}.
     * When {@code confirmText} is set, the root list shows a side-by-side native bottom bar
     * {@code [ cancelText | confirmText ]} and returns {@code confirmValue} on confirm.
     */
    public String menu(final String title, final Object rawItems, final Object rawOptions) {
        String json = menuEx(title, rawItems, rawOptions);
        if (json == null || json.isEmpty()) return "";
        try {
            return new org.json.JSONObject(json).optString("value", "");
        } catch (Throwable t) {
            return json;
        }
    }

    /**
     * Same as {@link #menu(String, Object)}, but returns a JSON string:
     * {@code {"value":"...","title":"...","type":"...","path":["一级",...],"key?":"...","text?":"...","selected?":[...],"values?":{...}}},
     * or "" if cancelled.
     */
    public String menuEx(final String title, final Object rawItems) {
        return menuEx(title, rawItems, null);
    }

    public String menuEx(final String title, final Object rawItems, final Object rawOptions) {
        java.util.List<OverlayDialogActivity.MenuNode> roots = parseMenuNodes(rawItems, 1);
        if (roots.isEmpty()) {
            log("menu 参数为空或解析失败");
            return "";
        }

        OverlayDialogActivity.MenuNode rootOpts = parseRootMenuOptions(title, rawOptions);
        String reqId = "m_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.registerMenu(reqId, roots, rootOpts);

        // If a keepOpen popup is already alive, update & re-arm it in-place with zero relaunch/flicker
        boolean rearmed = rootOpts != null && rootOpts.keepOpen
                && OverlayDialogActivity.rearmActiveMenu(reqId, title, roots, rootOpts);
        if (!rearmed) {
            String safeTitle = (title == null ? "请选择" : title).replace("'", "'\\''");
            String out = shell("am start -n com.shortcutx/.OverlayDialogActivity"
                    + " -f 0x18080000"
                    + " --es mode " + OverlayDialogActivity.MODE_TREE_MENU
                    + " --es req_id '" + reqId + "'"
                    + " --es title '" + safeTitle + "'");
            if (out.contains("Error")) {
                OverlayDialogActivity.finishResult(reqId, -1, null);
                log("menu 弹窗启动失败: " + out);
                toast("弹窗启动失败");
                return "";
            }
        }
        try {
            pending.latch.await(180, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return pending.choice.get() == 1 && pending.text != null ? pending.text : "";
    }

    private OverlayDialogActivity.MenuNode parseRootMenuOptions(String title, Object rawOptions) {
        if (rawOptions == null || rawOptions == org.mozilla.javascript.Context.getUndefinedValue()
                || rawOptions == org.mozilla.javascript.Scriptable.NOT_FOUND) {
            return null;
        }
        try {
            OverlayDialogActivity.MenuNode n = new OverlayDialogActivity.MenuNode();
            n.type = OverlayDialogActivity.TYPE_ITEM;
            n.title = title == null ? "" : title;
            if (rawOptions instanceof CharSequence) {
                String s = rawOptions.toString().trim();
                if (s.startsWith("{")) {
                    rawOptions = new org.json.JSONObject(s);
                } else {
                    return null;
                }
            }
            if (rawOptions instanceof org.json.JSONObject) {
                org.json.JSONObject o = (org.json.JSONObject) rawOptions;
                n.confirmText = o.optString("confirmText", "");
                n.cancelText = o.optString("cancelText", "");
                n.confirmDisabled = o.optBoolean("confirmDisabled", false);
                n.confirmDisabledReason = o.optString("confirmDisabledReason", "");
                n.showCancel = !o.has("showCancel") || o.optBoolean("showCancel", true);
                if (o.has("buttons")) n.buttons = parseButtonSpecs(o.opt("buttons"));
                n.keepOpen = o.optBoolean("keepOpen", false);
                if (o.has("cancelOnTouchOutside")) n.cancelOnTouchOutside = o.optBoolean("cancelOnTouchOutside", true);
                else if (o.has("dismissOnTouchOutside")) n.cancelOnTouchOutside = o.optBoolean("dismissOnTouchOutside", true);
                else if (o.has("cancelable")) n.cancelOnTouchOutside = o.optBoolean("cancelable", true);
                n.interceptBack = o.optBoolean("interceptBack", false);
                if (o.has("showBreadcrumb")) n.showBreadcrumb = o.optBoolean("showBreadcrumb", true);
                else if (o.has("showPath")) n.showBreadcrumb = o.optBoolean("showPath", true);
                if (o.has("showSelectedCount")) n.showSelectedCount = o.optBoolean("showSelectedCount", false);
                if (o.has("popToDepth")) n.popToDepth = Math.max(1, o.optInt("popToDepth", 1));
                if (o.has("navPath")) n.navPath = parseStringList(o.opt("navPath"));
                n.onCancel = o.optString("onCancel", "close");
                n.onConfirm = o.optString("onConfirm", "close");
                n.value = firstNonEmpty(o.optString("confirmValue", ""), o.optString("value", ""), n.confirmText);
                return n;
            }
            if (rawOptions instanceof org.mozilla.javascript.Scriptable) {
                org.mozilla.javascript.Scriptable s = (org.mozilla.javascript.Scriptable) rawOptions;
                n.confirmText = jsPropString(s, "confirmText");
                n.cancelText = jsPropString(s, "cancelText");
                n.confirmDisabled = jsPropBool(s, "confirmDisabled", false);
                n.confirmDisabledReason = jsPropString(s, "confirmDisabledReason");
                n.showCancel = jsPropBool(s, "showCancel", true);
                Object bs = s.get("buttons", s);
                if (bs != null && bs != org.mozilla.javascript.Scriptable.NOT_FOUND
                        && bs != org.mozilla.javascript.Context.getUndefinedValue()) {
                    n.buttons = parseButtonSpecs(bs);
                }
                n.keepOpen = jsPropBool(s, "keepOpen", false);
                n.cancelOnTouchOutside = jsPropBool(s, "cancelOnTouchOutside",
                        jsPropBool(s, "dismissOnTouchOutside", jsPropBool(s, "cancelable", true)));
                n.interceptBack = jsPropBool(s, "interceptBack", false);
                n.showBreadcrumb = jsPropBool(s, "showBreadcrumb", jsPropBool(s, "showPath", true));
                n.showSelectedCount = jsPropBool(s, "showSelectedCount", false);
                Double ptd = jsPropDouble(s, "popToDepth");
                if (ptd != null) n.popToDepth = Math.max(1, (int) Math.round(ptd));
                Object np = s.get("navPath", s);
                if (np != null && np != org.mozilla.javascript.Scriptable.NOT_FOUND
                        && np != org.mozilla.javascript.Context.getUndefinedValue()) {
                    n.navPath = parseStringList(np);
                }
                String oc = jsPropString(s, "onCancel");
                n.onCancel = oc.isEmpty() ? "close" : oc;
                String ok = jsPropString(s, "onConfirm");
                n.onConfirm = ok.isEmpty() ? "close" : ok;
                n.value = firstNonEmpty(jsPropString(s, "confirmValue"), jsPropString(s, "value"), n.confirmText);
                return n;
            }
        } catch (Throwable t) {
            log("menu options 解析失败: " + t.getMessage());
        }
        return null;
    }

    private java.util.List<OverlayDialogActivity.MenuNode> parseMenuNodes(Object raw, int depth) {
        java.util.List<OverlayDialogActivity.MenuNode> out = new java.util.ArrayList<>();
        if (raw == null || depth > OverlayDialogActivity.MAX_PARSE_DEPTH) return out;
        try {
            if (raw instanceof CharSequence) {
                String s = raw.toString().trim();
                if (s.startsWith("[")) {
                    org.json.JSONArray arr = new org.json.JSONArray(s);
                    for (int i = 0; i < arr.length(); i++) {
                        OverlayDialogActivity.MenuNode n = parseMenuNode(arr.opt(i), depth);
                        if (n != null) out.add(n);
                    }
                }
                return out;
            }
            if (raw instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) raw;
                for (int i = 0; i < arr.length(); i++) {
                    OverlayDialogActivity.MenuNode n = parseMenuNode(arr.opt(i), depth);
                    if (n != null) out.add(n);
                }
                return out;
            }
            if (raw instanceof org.mozilla.javascript.NativeArray) {
                org.mozilla.javascript.NativeArray na = (org.mozilla.javascript.NativeArray) raw;
                int len = (int) na.getLength();
                for (int i = 0; i < len; i++) {
                    OverlayDialogActivity.MenuNode n = parseMenuNode(na.get(i, na), depth);
                    if (n != null) out.add(n);
                }
                return out;
            }
            if (raw instanceof Object[]) {
                for (Object item : (Object[]) raw) {
                    OverlayDialogActivity.MenuNode n = parseMenuNode(item, depth);
                    if (n != null) out.add(n);
                }
                return out;
            }
            if (raw instanceof java.util.List) {
                for (Object item : (java.util.List<?>) raw) {
                    OverlayDialogActivity.MenuNode n = parseMenuNode(item, depth);
                    if (n != null) out.add(n);
                }
            }
        } catch (Throwable t) {
            log("menu 解析失败: " + t.getMessage());
        }
        return out;
    }

    private OverlayDialogActivity.MenuNode parseMenuNode(Object item, int depth) {
        if (item == null || item == org.mozilla.javascript.Context.getUndefinedValue()
                || item == org.mozilla.javascript.Scriptable.NOT_FOUND) {
            return null;
        }
        if (item instanceof CharSequence) {
            String s = item.toString();
            OverlayDialogActivity.MenuNode n = new OverlayDialogActivity.MenuNode();
            n.title = s;
            n.value = s;
            return n;
        }
        if (item instanceof org.json.JSONObject) {
            org.json.JSONObject o = (org.json.JSONObject) item;
            OverlayDialogActivity.MenuNode n = new OverlayDialogActivity.MenuNode();
            n.title = firstNonEmpty(o.optString("title", ""), o.optString("name", ""), o.optString("label", ""));
            if (n.title.isEmpty()) return null;
            String sub = firstNonEmpty(o.optString("subtitle", ""), o.optString("desc", ""), "");
            n.subtitle = sub.isEmpty() ? null : sub;
            String rt = firstNonEmpty(o.optString("right", ""), o.optString("rightText", ""), o.optString("badge", ""));
            n.rightText = rt.isEmpty() ? null : rt;
            n.value = o.optString("value", "");
            n.key = o.optString("key", "");
            n.onConfirm = o.optString("onConfirm", "");
            n.onCancel = o.optString("onCancel", "");
            n.confirmText = o.optString("confirmText", "");
            n.cancelText = o.optString("cancelText", "");
            n.titleColor = firstNonEmpty(o.optString("titleColor", ""), o.optString("color", ""), "");
            n.titleBold = o.optBoolean("titleBold", o.optBoolean("bold", false));
            n.titleItalic = o.optBoolean("titleItalic", o.optBoolean("italic", false));
            n.titleUnderline = o.optBoolean("titleUnderline", o.optBoolean("underline", false));
            n.titleStrike = o.optBoolean("titleStrike", o.optBoolean("strike", false));
            n.subtitleColor = o.optString("subtitleColor", "");
            n.subtitleBold = o.optBoolean("subtitleBold", false);
            n.subtitleItalic = o.optBoolean("subtitleItalic", false);
            n.rightColor = o.optString("rightColor", "");
            n.rightBold = o.optBoolean("rightBold", false);
            n.rightItalic = o.optBoolean("rightItalic", false);
            n.checked = o.optBoolean("checked", false);
            n.type = normalizeNodeType(o.optString("type", ""), o.optBoolean("input", false));
            if (o.has("showBreadcrumb")) n.showBreadcrumb = o.optBoolean("showBreadcrumb", true);
            else if (o.has("showPath")) n.showBreadcrumb = o.optBoolean("showPath", true);
            if (o.has("showSelectedCount")) n.showSelectedCount = o.optBoolean("showSelectedCount", false);
            if (n.isInteractiveLeaf()) {
                n.defaultValue = firstNonEmpty(
                        o.optString("defaultValue", ""),
                        o.optString("default", ""),
                        o.optString("defaultText", "")
                );
                if (n.defaultValue.isEmpty() && !n.value.isEmpty() && n.key.isEmpty()) {
                    n.defaultValue = n.value;
                }
                n.hint = o.optString("hint", "");
                n.imagePath = firstNonEmpty(o.optString("imagePath", ""), o.optString("path", ""), o.optString("src", ""));
                n.format = o.optString("format", "");
                n.unit = o.optString("unit", "");
                n.multiline = !o.has("multiline") || o.optBoolean("multiline", true);
                if (o.has("min")) { n.min = o.optDouble("min", 0); n.hasMin = !Double.isNaN(n.min); }
                if (o.has("max")) { n.max = o.optDouble("max", 100); n.hasMax = !Double.isNaN(n.max); }
                if (o.has("step")) { double st = o.optDouble("step", 1); if (!Double.isNaN(st) && st > 0) n.step = st; }
                if (OverlayDialogActivity.TYPE_MULTI.equals(n.type)
                        || OverlayDialogActivity.TYPE_SELECT.equals(n.type)) {
                    Object opts = o.opt("options");
                    if (opts == null) opts = o.opt("items");
                    if (opts == null) opts = o.opt("children");
                    n.options = parseStringList(opts);
                }
                if (OverlayDialogActivity.TYPE_FORM.equals(n.type)) {
                    Object fl = o.opt("fields");
                    if (fl == null) fl = o.opt("items");
                    if (fl == null) fl = o.opt("children");
                    n.fields = parseMenuNodes(fl, depth + 1);
                }
            } else if (depth < OverlayDialogActivity.MAX_PARSE_DEPTH) {
                Object ch = o.opt("children");
                if (ch == null) ch = o.opt("items");
                java.util.List<OverlayDialogActivity.MenuNode> subs = parseMenuNodes(ch, depth + 1);
                if (!subs.isEmpty()) n.children = subs;
            }
            return n;
        }
        if (item instanceof org.mozilla.javascript.Scriptable) {
            org.mozilla.javascript.Scriptable s = (org.mozilla.javascript.Scriptable) item;
            OverlayDialogActivity.MenuNode n = new OverlayDialogActivity.MenuNode();
            n.title = firstNonEmpty(jsPropString(s, "title"), jsPropString(s, "name"), jsPropString(s, "label"));
            if (n.title.isEmpty()) return null;
            String sub = firstNonEmpty(jsPropString(s, "subtitle"), jsPropString(s, "desc"), "");
            n.subtitle = sub.isEmpty() ? null : sub;
            String rt = firstNonEmpty(jsPropString(s, "right"), jsPropString(s, "rightText"), jsPropString(s, "badge"));
            n.rightText = rt.isEmpty() ? null : rt;
            n.value = jsPropString(s, "value");
            n.key = jsPropString(s, "key");
            n.onConfirm = jsPropString(s, "onConfirm");
            n.onCancel = jsPropString(s, "onCancel");
            n.confirmText = jsPropString(s, "confirmText");
            n.cancelText = jsPropString(s, "cancelText");
            n.titleColor = firstNonEmpty(jsPropString(s, "titleColor"), jsPropString(s, "color"), "");
            n.titleBold = jsPropBool(s, "titleBold", jsPropBool(s, "bold", false));
            n.titleItalic = jsPropBool(s, "titleItalic", jsPropBool(s, "italic", false));
            n.titleUnderline = jsPropBool(s, "titleUnderline", jsPropBool(s, "underline", false));
            n.titleStrike = jsPropBool(s, "titleStrike", jsPropBool(s, "strike", false));
            n.subtitleColor = jsPropString(s, "subtitleColor");
            n.subtitleBold = jsPropBool(s, "subtitleBold", false);
            n.subtitleItalic = jsPropBool(s, "subtitleItalic", false);
            n.rightColor = jsPropString(s, "rightColor");
            n.rightBold = jsPropBool(s, "rightBold", false);
            n.rightItalic = jsPropBool(s, "rightItalic", false);
            n.checked = jsPropBool(s, "checked", false);
            n.showBreadcrumb = jsPropBool(s, "showBreadcrumb", jsPropBool(s, "showPath", true));
            n.showSelectedCount = jsPropBool(s, "showSelectedCount", false);
            n.type = normalizeNodeType(jsPropString(s, "type"), jsPropBool(s, "input", false));
            if (n.isInteractiveLeaf()) {
                n.defaultValue = firstNonEmpty(
                        jsPropString(s, "defaultValue"),
                        jsPropString(s, "default"),
                        jsPropString(s, "defaultText")
                );
                if (n.defaultValue.isEmpty() && !n.value.isEmpty() && n.key.isEmpty()) {
                    n.defaultValue = n.value;
                }
                n.hint = jsPropString(s, "hint");
                n.imagePath = firstNonEmpty(jsPropString(s, "imagePath"), jsPropString(s, "path"), jsPropString(s, "src"));
                n.format = jsPropString(s, "format");
                n.unit = jsPropString(s, "unit");
                n.multiline = jsPropBool(s, "multiline", true);
                Double mn = jsPropDouble(s, "min");
                if (mn != null) { n.min = mn; n.hasMin = true; }
                Double mx = jsPropDouble(s, "max");
                if (mx != null) { n.max = mx; n.hasMax = true; }
                Double st = jsPropDouble(s, "step");
                if (st != null && st > 0) n.step = st;
                if (OverlayDialogActivity.TYPE_MULTI.equals(n.type)
                        || OverlayDialogActivity.TYPE_SELECT.equals(n.type)) {
                    Object opts = s.get("options", s);
                    if (opts == null || opts == org.mozilla.javascript.Scriptable.NOT_FOUND) opts = s.get("items", s);
                    if (opts == null || opts == org.mozilla.javascript.Scriptable.NOT_FOUND) opts = s.get("children", s);
                    n.options = parseStringList(opts);
                }
                if (OverlayDialogActivity.TYPE_FORM.equals(n.type)) {
                    Object fl = s.get("fields", s);
                    if (fl == null || fl == org.mozilla.javascript.Scriptable.NOT_FOUND) fl = s.get("items", s);
                    if (fl == null || fl == org.mozilla.javascript.Scriptable.NOT_FOUND) fl = s.get("children", s);
                    n.fields = parseMenuNodes(fl, depth + 1);
                }
            } else if (depth < OverlayDialogActivity.MAX_PARSE_DEPTH) {
                Object ch = s.get("children", s);
                if (ch == null || ch == org.mozilla.javascript.Scriptable.NOT_FOUND) {
                    ch = s.get("items", s);
                }
                java.util.List<OverlayDialogActivity.MenuNode> subs = parseMenuNodes(ch, depth + 1);
                if (!subs.isEmpty()) n.children = subs;
            }
            return n;
        }
        return null;
    }

    private String normalizeNodeType(String rawType, boolean inputFlag) {
        if (inputFlag && (rawType == null || rawType.isEmpty())) return OverlayDialogActivity.TYPE_INPUT;
        if (rawType == null) return OverlayDialogActivity.TYPE_ITEM;
        String t = rawType.trim().toLowerCase(Locale.ROOT);
        switch (t) {
            case "input":
            case "text":
            case "textarea":
                return OverlayDialogActivity.TYPE_INPUT;
            case "password":
            case "pwd":
                return OverlayDialogActivity.TYPE_PASSWORD;
            case "number":
            case "int":
            case "integer":
                return OverlayDialogActivity.TYPE_NUMBER;
            case "decimal":
            case "float":
            case "double":
                return OverlayDialogActivity.TYPE_DECIMAL;
            case "date":
                return OverlayDialogActivity.TYPE_DATE;
            case "time":
                return OverlayDialogActivity.TYPE_TIME;
            case "datetime":
            case "date_time":
            case "timestamp":
                return OverlayDialogActivity.TYPE_DATETIME;
            case "slider":
            case "range":
            case "seekbar":
                return OverlayDialogActivity.TYPE_SLIDER;
            case "switch":
            case "toggle":
            case "bool":
            case "boolean":
                return OverlayDialogActivity.TYPE_SWITCH;
            case "multi":
            case "multiselect":
            case "checkbox":
            case "checks":
                return OverlayDialogActivity.TYPE_MULTI;
            case "select":
            case "radio":
            case "single":
            case "choice":
            case "list":
                return OverlayDialogActivity.TYPE_SELECT;
            case "form":
                return OverlayDialogActivity.TYPE_FORM;
            case "color":
            case "colour":
                return OverlayDialogActivity.TYPE_COLOR;
            case "image":
            case "img":
            case "photo":
            case "preview":
                return OverlayDialogActivity.TYPE_IMAGE;
            case "rating":
            case "rate":
            case "star":
                return OverlayDialogActivity.TYPE_RATING;
            case "header":
            case "section":
            case "group":
                return OverlayDialogActivity.TYPE_HEADER;
            case "divider":
            case "separator":
            case "line":
                return OverlayDialogActivity.TYPE_DIVIDER;
            default:
                return OverlayDialogActivity.TYPE_ITEM;
        }
    }

    private java.util.List<String> parseStringList(Object raw) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (raw == null || raw == org.mozilla.javascript.Scriptable.NOT_FOUND
                || raw == org.mozilla.javascript.Context.getUndefinedValue()) {
            return out;
        }
        try {
            if (raw instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) raw;
                for (int i = 0; i < arr.length(); i++) {
                    Object el = arr.opt(i);
                    if (el instanceof org.json.JSONObject) {
                        out.add(((org.json.JSONObject) el).optString("title", String.valueOf(el)));
                    } else if (el != null) {
                        out.add(String.valueOf(el));
                    }
                }
            } else if (raw instanceof org.mozilla.javascript.NativeArray) {
                org.mozilla.javascript.NativeArray na = (org.mozilla.javascript.NativeArray) raw;
                int len = (int) na.getLength();
                for (int i = 0; i < len; i++) {
                    Object el = na.get(i, na);
                    if (el instanceof org.mozilla.javascript.Scriptable) {
                        String t = jsPropString((org.mozilla.javascript.Scriptable) el, "title");
                        out.add(t.isEmpty() ? String.valueOf(el) : t);
                    } else if (el != null) {
                        out.add(String.valueOf(el));
                    }
                }
            } else if (raw instanceof CharSequence) {
                String s = raw.toString().trim();
                if (s.startsWith("[")) return parseStringList(new org.json.JSONArray(s));
                for (String p : s.split(",")) {
                    if (!p.trim().isEmpty()) out.add(p.trim());
                }
            } else if (raw instanceof Object[]) {
                for (Object el : (Object[]) raw) {
                    if (el != null) out.add(String.valueOf(el));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private Double jsPropDouble(org.mozilla.javascript.Scriptable s, String key) {
        Object v = s.get(key, s);
        if (v == null || v == org.mozilla.javascript.Scriptable.NOT_FOUND
                || v == org.mozilla.javascript.Context.getUndefinedValue()) {
            return null;
        }
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            String str = String.valueOf(v).trim();
            return str.isEmpty() ? null : Double.parseDouble(str);
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean jsPropBool(org.mozilla.javascript.Scriptable s, String key, boolean fallback) {
        Object v = s.get(key, s);
        if (v == null || v == org.mozilla.javascript.Scriptable.NOT_FOUND
                || v == org.mozilla.javascript.Context.getUndefinedValue()) {
            return fallback;
        }
        if (v instanceof Boolean) return (Boolean) v;
        return "true".equalsIgnoreCase(String.valueOf(v));
    }

    private java.util.List<OverlayDialogActivity.ButtonSpec> parseButtonSpecs(Object raw) {
        java.util.List<OverlayDialogActivity.ButtonSpec> out = new java.util.ArrayList<>();
        if (raw == null) return out;
        try {
            if (raw instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) raw;
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    OverlayDialogActivity.ButtonSpec b = new OverlayDialogActivity.ButtonSpec();
                    b.text = firstNonEmpty(o.optString("text", ""), o.optString("title", ""), o.optString("label", ""));
                    b.bg = firstNonEmpty(o.optString("bg", ""), o.optString("bgColor", ""), o.optString("background", ""));
                    b.textColor = firstNonEmpty(o.optString("textColor", ""), o.optString("fg", ""), "");
                    if (o.has("bold")) b.bold = o.optBoolean("bold", false);
                    b.action = o.optString("action", "event");
                    b.value = o.optString("value", "");
                    b.disabled = o.optBoolean("disabled", false);
                    b.disabledReason = o.optString("disabledReason", "");
                    out.add(b);
                }
            } else if (raw instanceof org.mozilla.javascript.NativeArray) {
                org.mozilla.javascript.NativeArray na = (org.mozilla.javascript.NativeArray) raw;
                int len = (int) na.getLength();
                for (int i = 0; i < len; i++) {
                    Object el = na.get(i, na);
                    if (el instanceof org.mozilla.javascript.Scriptable) {
                        org.mozilla.javascript.Scriptable s = (org.mozilla.javascript.Scriptable) el;
                        OverlayDialogActivity.ButtonSpec b = new OverlayDialogActivity.ButtonSpec();
                        b.text = firstNonEmpty(jsPropString(s, "text"), jsPropString(s, "title"), jsPropString(s, "label"));
                        b.bg = firstNonEmpty(jsPropString(s, "bg"), jsPropString(s, "bgColor"), jsPropString(s, "background"));
                        b.textColor = firstNonEmpty(jsPropString(s, "textColor"), jsPropString(s, "fg"), "");
                        Object boldVal = s.get("bold", s);
                        if (boldVal != null && boldVal != org.mozilla.javascript.Scriptable.NOT_FOUND
                                && boldVal != org.mozilla.javascript.Context.getUndefinedValue()) {
                            b.bold = jsPropBool(s, "bold", false);
                        }
                        String act = jsPropString(s, "action");
                        b.action = act.isEmpty() ? "event" : act;
                        b.value = jsPropString(s, "value");
                        b.disabled = jsPropBool(s, "disabled", false);
                        b.disabledReason = jsPropString(s, "disabledReason");
                        out.add(b);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private String jsPropString(org.mozilla.javascript.Scriptable s, String key) {
        Object v = s.get(key, s);
        if (v == null || v == org.mozilla.javascript.Scriptable.NOT_FOUND
                || v == org.mozilla.javascript.Context.getUndefinedValue()) {
            return "";
        }
        if (v instanceof org.mozilla.javascript.NativeArray) {
            org.mozilla.javascript.NativeArray na = (org.mozilla.javascript.NativeArray) v;
            org.json.JSONArray arr = new org.json.JSONArray();
            int len = (int) na.getLength();
            for (int i = 0; i < len; i++) {
                Object el = na.get(i, na);
                if (el != null && el != org.mozilla.javascript.Scriptable.NOT_FOUND
                        && el != org.mozilla.javascript.Context.getUndefinedValue()) {
                    arr.put(String.valueOf(el));
                }
            }
            return arr.toString();
        }
        if (v instanceof java.util.Collection) {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Object el : (java.util.Collection<?>) v) {
                if (el != null) arr.put(String.valueOf(el));
            }
            return arr.toString();
        }
        return String.valueOf(v);
    }

    // ---- Additional UI Popups: Loading, Progress, Result, Text, Image, Countdown, Form ----

    /** Shows a non-blocking centered loading spinner popup. Call updateLoading()/hideLoading() to control it. */
    public void showLoading(String title, String message) {
        String safeTitle = (title == null ? "正在处理" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_LOADING
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeMsg + "'");
    }

    public void showLoading(String message) {
        showLoading("正在处理", message);
    }

    /** Updates the currently open loading dialog's message (and optional title). */
    public void updateLoading(String message, String title) {
        OverlayDialogActivity.updateActiveLoading(message, title);
    }

    public void updateLoading(String message) {
        OverlayDialogActivity.updateActiveLoading(message, null);
    }

    /** Dismisses the active loading or progress dialog. */
    public void hideLoading() {
        OverlayDialogActivity.dismissActiveLoading();
    }

    /** Live-updates the currently open api.menu/menuEx root title, items, and options in-place. */
    public void updateMenu(String title, Object rawItems) {
        updateMenu(title, rawItems, null);
    }

    /** Closes the currently open api.menu/menuEx popup (used with keepOpen: true). */
    public void closeMenu() {
        OverlayDialogActivity.closeActiveMenu();
    }

    public void updateMenu(String title, Object rawItems, Object rawOptions) {
        java.util.List<OverlayDialogActivity.MenuNode> roots = parseMenuNodes(rawItems, 1);
        OverlayDialogActivity.MenuNode rootOpts = parseRootMenuOptions(title, rawOptions);
        OverlayDialogActivity.updateActiveMenu(title, roots.isEmpty() ? null : roots, rootOpts);
    }

    /** Shows a non-blocking horizontal progress bar popup (0..max). */
    public void showProgress(String title, int max, String message) {
        String safeTitle = (title == null ? "执行进度" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_PROGRESS
                + " --es title '" + safeTitle + "'"
                + " --ei max " + Math.max(1, max)
                + " --es message '" + safeMsg + "'");
    }

    public void showProgress(String title, int max) {
        showProgress(title, max, "");
    }

    /** Updates the currently open progress dialog. */
    public void updateProgress(int current, String message, int maxOverride) {
        OverlayDialogActivity.updateActiveProgress(current, message, maxOverride);
    }

    public void updateProgress(int current, String message) {
        OverlayDialogActivity.updateActiveProgress(current, message, -1);
    }

    public void hideProgress() {
        OverlayDialogActivity.dismissActiveLoading();
    }

    /** Shows a centered status modal with minimal geometric icon: success / error / warn / info. */
    public void showResult(String title, String message, String status) {
        String reqId = "rs_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);
        String safeTitle = (title == null ? "完成" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        String safeSt = (status == null ? "success" : status).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_RESULT
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeMsg + "'"
                + " --es status '" + safeSt + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, -1);
            return;
        }
        try { pending.latch.await(60, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    /** Shows a scrollable monospace text modal with one-tap copy button. */
    public void showText(String title, String text) {
        String reqId = "tx_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);
        String safeTitle = (title == null ? "内容" : title).replace("'", "'\\''");
        String safeText = (text == null ? "" : text).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_TEXT
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeText + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, -1);
            return;
        }
        try { pending.latch.await(120, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    /** Previews a local image file (e.g. screenshot) and returns true if user taps 确定. */
    public boolean showImage(String imagePath, String title, String message) {
        String reqId = "im_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);
        String safeTitle = (title == null ? "" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        String safePath = (imagePath == null ? "" : imagePath).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_IMAGE
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeMsg + "'"
                + " --es image_path '" + safePath + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, 0);
            return false;
        }
        try { pending.latch.await(120, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        return pending.choice.get() == 1;
    }

    /** Auto-closing countdown popup. Returns true if countdown finishes or user taps 立即执行, false if cancelled. */
    public boolean countdown(String title, String message, int seconds) {
        String reqId = "cd_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);
        String safeTitle = (title == null ? "即将执行" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        int secs = Math.max(1, seconds);
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_COUNTDOWN
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeMsg + "'"
                + " --ei seconds " + secs);
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, 0);
            return false;
        }
        try { pending.latch.await(secs + 15, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        return pending.choice.get() == 1;
    }

    /**
     * Multi-field single-page form popup.
     * Each field: { key, title, type: 'input'|'password'|'number'|'decimal'|'switch'|'slider', defaultValue?, hint?, min?, max?, step?, unit? }
     * Returns JSON object string `{ key: value, ... }`, or "" if cancelled.
     */
    public String form(String title, Object rawFields) {
        java.util.List<OverlayDialogActivity.MenuNode> fields = parseMenuNodes(rawFields, 1);
        if (fields.isEmpty()) return "";
        String reqId = "fm_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.registerMenu(reqId, fields);
        String safeTitle = (title == null ? "填写信息" : title).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity -f 0x18080000"
                + " --es mode " + OverlayDialogActivity.MODE_FORM
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, -1, null);
            return "";
        }
        try { pending.latch.await(180, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        return pending.choice.get() == 1 && pending.text != null ? pending.text : "";
    }

    private String firstNonEmpty(String a, String b, String c) {
        if (a != null && !a.isEmpty()) return a;
        if (b != null && !b.isEmpty()) return b;
        return c == null ? "" : c;
    }

    private String[] toStringArray(Object raw) {
        if (raw instanceof String[]) {
            return (String[]) raw;
        }
        if (raw instanceof Object[]) {
            Object[] arr = (Object[]) raw;
            String[] out = new String[arr.length];
            for (int i = 0; i < arr.length; i++) {
                out[i] = String.valueOf(arr[i]);
            }
            return out;
        }
        if (raw instanceof org.mozilla.javascript.NativeArray) {
            org.mozilla.javascript.NativeArray na = (org.mozilla.javascript.NativeArray) raw;
            int len = (int) na.getLength();
            String[] out = new String[len];
            for (int i = 0; i < len; i++) {
                Object val = na.get(i, na);
                out[i] = val == null ? "" : String.valueOf(val);
            }
            return out;
        }
        return new String[0];
    }

    // =========================================================================
    // 2. Clipboard
    // =========================================================================

    public void copyText(final String text) {
        mMainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("ShortcutX", text));
                }
            } catch (Throwable t) {
                log("copyText error: " + t.getMessage());
            }
        });
    }

    public String getClipboard() {
        final AtomicReference<String> ref = new AtomicReference<>("");
        final CountDownLatch latch = new CountDownLatch(1);
        mMainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(mContext);
                    if (cs != null) ref.set(cs.toString());
                }
            } catch (Throwable t) {
                log("getClipboard error: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    // =========================================================================
    // 3. Shell & Screen / Input Automation
    // =========================================================================

    /** Runs a root command in the global mount namespace (`su -mm -c`), allowing direct access to /data/data/<pkg>. */
    public String shellMaster(String command) {
        if (command == null || command.trim().isEmpty()) {
            return "";
        }
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-mm", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            process.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            log("shellMaster error: " + t.getMessage());
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }

    public String shell(String command) {
        if (command == null || command.trim().isEmpty()) {
            return "";
        }
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            process.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            log("shell error: " + t.getMessage());
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }

    public void tap(int x, int y) {
        shell("input tap " + x + " " + y);
    }

    public void swipe(int x1, int y1, int x2, int y2, int durationMs) {
        shell("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + Math.max(50, durationMs));
    }

    public void keyEvent(int keyCode) {
        shell("input keyevent " + keyCode);
    }

    public String getForegroundApp() {
        String out = shell("dumpsys activity activities | grep -m 1 -E 'topResumedActivity|mResumedActivity'");
        if (out.isEmpty()) {
            out = shell("dumpsys window | grep -m 1 mCurrentFocus");
        }
        return out;
    }

    public String screenshot() {
        File dir = new File(mContext.getCacheDir(), ScreenshotFileProvider.SUBDIR);
        if (!dir.exists() && !dir.mkdirs()) {
            log("Failed to create screenshot dir: " + dir.getAbsolutePath());
            return null;
        }
        cleanupOldScreenshots(dir);

        String name = "shot_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + ".png";
        File outFile = new File(dir, name);
        String outPath = outFile.getAbsolutePath();

        int uid = android.os.Process.myUid();
        shell("screencap -p '" + outPath + "' && chown " + uid + ":" + uid + " '" + outPath + "' && chmod 644 '" + outPath + "'");

        if (outFile.exists() && outFile.length() > 0) {
            return outPath;
        }
        log("Screenshot file missing or empty: " + outPath);
        return null;
    }

    public String screenshotRegion(int x, int y, int width, int height) {
        String fullPath = screenshot();
        if (fullPath == null) return null;
        try {
            Bitmap src = BitmapFactory.decodeFile(fullPath);
            if (src == null) return null;
            int rx = Math.max(0, Math.min(x, src.getWidth() - 1));
            int ry = Math.max(0, Math.min(y, src.getHeight() - 1));
            int rw = Math.max(1, Math.min(width, src.getWidth() - rx));
            int rh = Math.max(1, Math.min(height, src.getHeight() - ry));
            Bitmap cropped = Bitmap.createBitmap(src, rx, ry, rw, rh);
            src.recycle();

            File outFile = new File(fullPath.replace(".png", "_crop.png"));
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                cropped.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            cropped.recycle();
            deleteFile(fullPath);
            return outFile.getAbsolutePath();
        } catch (Throwable t) {
            log("screenshotRegion error: " + t.getMessage());
            return fullPath;
        }
    }

    public String imageToBase64(String filePath) {
        try (FileInputStream fis = new FileInputStream(filePath);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            log("imageToBase64 error: " + t.getMessage());
            return "";
        }
    }

    private void cleanupOldScreenshots(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length <= 10) return;
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (now - f.lastModified() > 10 * 60 * 1000L) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    // =========================================================================
    // 4. App Launch, Share & DeepLink
    // =========================================================================

    public boolean shareImage(String packageName, String className, String filePath) {
        if (filePath == null || filePath.trim().isEmpty()) {
            log("shareImage: empty filePath");
            return false;
        }
        try {
            File file = new File(filePath);
            if (!file.exists()) {
                log("shareImage: file does not exist: " + filePath);
                return false;
            }
            Uri contentUri = ScreenshotFileProvider.getUriForFile(file);

            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("image/png");
            intent.putExtra(Intent.EXTRA_STREAM, contentUri);
            intent.setClipData(ClipData.newUri(mContext.getContentResolver(), "screenshot", contentUri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    intent.setComponent(new ComponentName(packageName, className));
                } else {
                    intent.setPackage(packageName);
                }
                mContext.grantUriPermission(packageName, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }

            StringBuilder cmd = new StringBuilder();
            cmd.append("am start -a android.intent.action.SEND -t image/png");
            cmd.append(" --eu android.intent.extra.STREAM '").append(contentUri.toString()).append("'");
            cmd.append(" --grant-read-uri-permission -f 0x10000001");
            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    cmd.append(" -n '").append(packageName).append("/").append(className).append("'");
                } else {
                    cmd.append(" -p '").append(packageName).append("'");
                }
            }
            String out = shell(cmd.toString());
            log("shareImage am start: " + out);
            if (out.contains("Error")) {
                mContext.startActivity(intent);
            }
            return true;
        } catch (Throwable t) {
            log("shareImage error: " + t.getMessage());
            return false;
        }
    }

    public boolean shareText(String packageName, String className, String text) {
        try {
            String safeText = (text == null ? "" : text).replace("'", "'\\''");
            StringBuilder cmd = new StringBuilder("am start -a android.intent.action.SEND -t text/plain -f 0x10000000");
            cmd.append(" --es android.intent.extra.TEXT '").append(safeText).append("'");
            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    cmd.append(" -n '").append(packageName).append("/").append(className).append("'");
                } else {
                    cmd.append(" -p '").append(packageName).append("'");
                }
            }
            String out = shell(cmd.toString());
            return !out.contains("Error");
        } catch (Throwable t) {
            log("shareText error: " + t.getMessage());
            return false;
        }
    }

    public boolean openUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String safe = url.replace("'", "'\\''");
        String out = shell("am start -a android.intent.action.VIEW -d '" + safe + "' -f 0x10000000");
        return !out.contains("Error");
    }

    public boolean startApp(String packageName) {
        try {
            Intent intent = mContext.getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null) {
                log("startApp: no launch intent for " + packageName);
                return false;
            }
            if (intent.getComponent() != null) {
                String out = shell("am start -n '" + intent.getComponent().flattenToShortString() + "' -f 0x10000000");
                if (out.contains("Error")) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    mContext.startActivity(intent);
                }
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mContext.startActivity(intent);
            }
            return true;
        } catch (Throwable t) {
            log("startApp error: " + t.getMessage());
            return false;
        }
    }

    public boolean startActivity(String action, String packageName, String className) {
        try {
            Intent intent = (action != null && !action.isEmpty()) ? new Intent(action) : new Intent();
            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    intent.setComponent(new ComponentName(packageName, className));
                } else {
                    intent.setPackage(packageName);
                }
            }
            if (intent.getComponent() != null) {
                String out = shell("am start -n '" + intent.getComponent().flattenToShortString() + "' -f 0x10000000");
                if (out.contains("Error")) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    mContext.startActivity(intent);
                }
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mContext.startActivity(intent);
            }
            return true;
        } catch (Throwable t) {
            log("startActivity error: " + t.getMessage());
            return false;
        }
    }

    // =========================================================================
    // 5. HTTP Requests
    // =========================================================================

    public String httpGet(String urlStr) {
        return httpGet(urlStr, null);
    }

    public String httpGet(String urlStr, String headersJson) {
        return httpRequest("GET", urlStr, null, headersJson);
    }

    public String httpPost(String urlStr, String body) {
        return httpPost(urlStr, body, null);
    }

    public String httpPost(String urlStr, String body, String headersJson) {
        return httpRequest("POST", urlStr, body, headersJson);
    }

    public String httpUpload(String urlStr, String filePath, String fileField) {
        return httpUpload(urlStr, filePath, fileField, null, null);
    }

    public String httpUpload(String urlStr, String filePath, String fileField, String formFieldsJson) {
        return httpUpload(urlStr, filePath, fileField, formFieldsJson, null);
    }

    /** Uploads a local file using multipart/form-data. Returns raw HTTP response body. */
    public String httpUpload(String urlStr, String filePath, String fileField, String formFieldsJson, String headersJson) {
        if (filePath == null || filePath.trim().isEmpty()) return "";
        File file = new File(filePath);
        if (!file.exists()) {
            log("httpUpload file not found: " + filePath);
            return "";
        }
        String field = (fileField == null || fileField.trim().isEmpty()) ? "file" : fileField.trim();
        String boundary = "----ShortcutX" + System.nanoTime();
        String lineEnd = "\r\n";
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            if (headersJson != null && !headersJson.trim().isEmpty()) {
                JSONObject hObj = new JSONObject(headersJson);
                Iterator<String> keys = hObj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, hObj.optString(k, ""));
                }
            }
            try (java.io.DataOutputStream dos = new java.io.DataOutputStream(conn.getOutputStream())) {
                if (formFieldsJson != null && !formFieldsJson.trim().isEmpty()) {
                    JSONObject fObj = new JSONObject(formFieldsJson);
                    Iterator<String> keys = fObj.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        dos.writeBytes("--" + boundary + lineEnd);
                        dos.writeBytes("Content-Disposition: form-data; name=\"" + k + "\"" + lineEnd + lineEnd);
                        dos.write(fObj.optString(k, "").getBytes(StandardCharsets.UTF_8));
                        dos.writeBytes(lineEnd);
                    }
                }
                dos.writeBytes("--" + boundary + lineEnd);
                dos.write(("Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + file.getName() + "\"" + lineEnd)
                        .getBytes(StandardCharsets.UTF_8));
                String mime = guessMime(file.getName());
                dos.writeBytes("Content-Type: " + mime + lineEnd + lineEnd);
                try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        dos.write(buf, 0, n);
                    }
                }
                dos.writeBytes(lineEnd + "--" + boundary + "--" + lineEnd);
                dos.flush();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            log("httpUpload error: " + t.getMessage());
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String guessMime(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".txt") || lower.endsWith(".log")) return "text/plain";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    private String httpRequest(String method, String urlStr, String body, String headersJson) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            if ("POST".equals(method)) {
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            }
            if (headersJson != null && !headersJson.trim().isEmpty()) {
                JSONObject obj = new JSONObject(headersJson);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, obj.optString(k, ""));
                }
            }
            if (body != null && ("POST".equals(method) || "PUT".equals(method))) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            log("http" + method + " error: " + t.getMessage());
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // =========================================================================
    // 6. System Controls (Torch, Brightness, Volume, Media, Toggles)
    // =========================================================================

    public boolean setTorch(boolean on) {
        try {
            CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return false;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cm.setTorchMode(id, on);
                    sTorchState.set(on);
                    return true;
                }
            }
        } catch (Throwable t) {
            log("setTorch error: " + t.getMessage());
        }
        return false;
    }

    public boolean toggleTorch() {
        return setTorch(!sTorchState.get());
    }

    public void setBrightness(int level) {
        int clamped = Math.max(1, Math.min(255, level));
        putSetting("system", "screen_brightness_mode", "0");
        putSetting("system", "screen_brightness", String.valueOf(clamped));
    }

    public void setVolume(String stream, int level) {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int streamType = AudioManager.STREAM_MUSIC;
            if ("ring".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_RING;
            else if ("alarm".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_ALARM;
            else if ("call".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_VOICE_CALL;
            else if ("notification".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_NOTIFICATION;
            int max = am.getStreamMaxVolume(streamType);
            am.setStreamVolume(streamType, Math.max(0, Math.min(max, level)), AudioManager.FLAG_SHOW_UI);
        } catch (Throwable t) {
            log("setVolume error: " + t.getMessage());
        }
    }

    public void mediaPlayPause() {
        keyEvent(85);
    }

    public void mediaNext() {
        keyEvent(87);
    }

    public void mediaPrev() {
        keyEvent(88);
    }

    public void setRotationLock(boolean locked) {
        putSetting("system", "accelerometer_rotation", locked ? "0" : "1");
    }

    public void setWifi(boolean on) {
        shell("svc wifi " + (on ? "enable" : "disable"));
    }

    public void setData(boolean on) {
        shell("svc data " + (on ? "enable" : "disable"));
    }

    public void setDnd(boolean on) {
        shell("cmd notification set_dnd " + (on ? "on" : "off"));
    }

    // =========================================================================
    // 7. SettingsProvider, KV Store & File I/O
    // =========================================================================

    public String getSetting(String namespace, String key) {
        try {
            switch (namespace == null ? "system" : namespace.toLowerCase(Locale.ROOT)) {
                case "secure":
                    return Settings.Secure.getString(mContext.getContentResolver(), key);
                case "global":
                    return Settings.Global.getString(mContext.getContentResolver(), key);
                default:
                    return Settings.System.getString(mContext.getContentResolver(), key);
            }
        } catch (Throwable t) {
            log("getSetting error: " + t.getMessage());
            return null;
        }
    }

    public boolean putSetting(String namespace, String key, String value) {
        String ns = namespace == null ? "system" : namespace.toLowerCase(Locale.ROOT);
        try {
            if ("secure".equals(ns)) {
                Settings.Secure.putString(mContext.getContentResolver(), key, value);
            } else if ("global".equals(ns)) {
                Settings.Global.putString(mContext.getContentResolver(), key, value);
            } else {
                Settings.System.putString(mContext.getContentResolver(), key, value);
            }
            return true;
        } catch (Throwable ignored) {
            String cmd = value == null
                    ? "settings delete " + ns + " " + key
                    : "settings put " + ns + " " + key + " '" + value.replace("'", "'\\''") + "'";
            shell(cmd);
            return true;
        }
    }

    public String storeGet(String key, String defaultValue) {
        if (mScriptId != null) {
            return ScriptPrefsXml.get(mContext, mScriptId, key, defaultValue);
        }
        return kvPrefs().getString(key, defaultValue);
    }

    public void storeSet(String key, String value) {
        if (mScriptId != null) {
            ScriptPrefsXml.put(mContext, mScriptId, key, value);
            return;
        }
        kvPrefs().edit().putString(key, value).apply();
    }

    public void storeRemove(String key) {
        if (mScriptId != null) {
            ScriptPrefsXml.remove(mContext, mScriptId, key);
            return;
        }
        kvPrefs().edit().remove(key).apply();
    }

    public void storeClear() {
        if (mScriptId != null) {
            ScriptPrefsXml.clear(mContext, mScriptId);
            return;
        }
        kvPrefs().edit().clear().apply();
    }

    public String storeKeys() {
        org.json.JSONArray arr = new org.json.JSONArray();
        if (mScriptId != null) {
            for (String k : ScriptPrefsXml.keys(mContext, mScriptId)) {
                arr.put(k);
            }
            return arr.toString();
        }
        for (String k : kvPrefs().getAll().keySet()) {
            arr.put(k);
        }
        return arr.toString();
    }

    public String readFile(String path) {
        try {
            File f = new File(path);
            if (f.canRead()) {
                byte[] data = new byte[(int) f.length()];
                try (FileInputStream fis = new FileInputStream(f)) {
                    int read = fis.read(data);
                    return read > 0 ? new String(data, 0, read, StandardCharsets.UTF_8) : "";
                }
            }
            return shell("cat '" + path.replace("'", "'\\''") + "'");
        } catch (Throwable t) {
            log("readFile error: " + t.getMessage());
            return "";
        }
    }

    public boolean writeFile(String path, String content) {
        try {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Throwable t) {
            log("writeFile error: " + t.getMessage());
            return false;
        }
    }

    public boolean deleteFile(String path) {
        try {
            File f = new File(path);
            if (f.exists()) {
                return f.delete();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // =========================================================================
    // 8. Advanced Prompts, Device Info, Audio, MIUI Controls & Cross-Script
    // =========================================================================

    public static final class BatteryInfo {
        public int level;
        public boolean charging;
        public double temperature;
    }

    public static final class ScreenSize {
        public int width;
        public int height;
    }

    public boolean confirm(String title, String message) {
        return confirm(title, message, null);
    }

    /**
     * 确认弹窗，可选第 3 参数 options: { buttons?, confirmText?/okText?, cancelText?, cancelOnTouchOutside? }。
     * 点 action:"confirm" 返回 true，其余返回 false。
     */
    public boolean confirm(String title, String message, Object rawOptions) {
        String reqId = "cf_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);
        if (rawOptions != null) {
            OverlayDialogActivity.MenuNode opts = parseRootMenuOptions(title, rawOptions);
            if (opts != null) {
                OverlayDialogActivity.setConfirmOptions(reqId, opts);
            }
        }
        String safeTitle = (title == null ? "确认" : title).replace("'", "'\\''");
        String safeMsg = (message == null ? "" : message).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity"
                + " -f 0x18080000 --es mode confirm"
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --es message '" + safeMsg + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.takeConfirmOptions(reqId);
            OverlayDialogActivity.finishResult(reqId, 0);
            return false;
        }
        try {
            pending.latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return pending.choice.get() == 1;
    }

    public String prompt(String title, String hint, String defaultText) {
        String reqId = "pr_" + System.nanoTime();
        OverlayDialogActivity.PendingResult pending = OverlayDialogActivity.register(reqId);
        String safeTitle = (title == null ? "请输入" : title).replace("'", "'\\''");
        String safeHint = (hint == null ? "" : hint).replace("'", "'\\''");
        String safeDef = (defaultText == null ? "" : defaultText).replace("'", "'\\''");
        String out = shell("am start -n com.shortcutx/.OverlayDialogActivity"
                + " -f 0x18080000 --es mode prompt"
                + " --es req_id '" + reqId + "'"
                + " --es title '" + safeTitle + "'"
                + " --es hint '" + safeHint + "'"
                + " --es default_text '" + safeDef + "'");
        if (out.contains("Error")) {
            OverlayDialogActivity.finishResult(reqId, -1, null);
            return null;
        }
        try {
            pending.latch.await(120, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return pending.choice.get() == 1 ? pending.text : null;
    }

    public boolean setClipboardImage(final String filePath) {
        if (filePath == null || filePath.trim().isEmpty()) return false;
        final File file = new File(filePath);
        if (!file.exists()) return false;
        final Uri uri = ScreenshotFileProvider.getUriForFile(file);
        final AtomicBoolean ok = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        mMainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newUri(mContext.getContentResolver(), "image", uri));
                    ok.set(true);
                }
            } catch (Throwable t) {
                log("setClipboardImage error: " + t.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ok.get();
    }

    public BatteryInfo getBattery() {
        BatteryInfo info = new BatteryInfo();
        try {
            Intent i = mContext.registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                int scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                info.level = scale > 0 ? (level * 100 / scale) : level;
                int status = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                info.charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                        || status == android.os.BatteryManager.BATTERY_STATUS_FULL;
                int temp = i.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
                info.temperature = temp / 10.0;
            }
        } catch (Throwable t) {
            log("getBattery error: " + t.getMessage());
        }
        return info;
    }

    public ScreenSize getScreenSize() {
        ScreenSize s = new ScreenSize();
        android.util.DisplayMetrics dm = mContext.getResources().getDisplayMetrics();
        s.width = dm.widthPixels;
        s.height = dm.heightPixels;
        return s;
    }

    public int getBrightness() {
        String v = getSetting("system", "screen_brightness");
        try {
            return v == null ? -1 : Integer.parseInt(v);
        } catch (Exception e) {
            return -1;
        }
    }

    public int getVolume(String stream) {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return -1;
            int streamType = AudioManager.STREAM_MUSIC;
            if ("ring".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_RING;
            else if ("alarm".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_ALARM;
            else if ("call".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_VOICE_CALL;
            else if ("notification".equalsIgnoreCase(stream)) streamType = AudioManager.STREAM_NOTIFICATION;
            return am.getStreamVolume(streamType);
        } catch (Throwable t) {
            return -1;
        }
    }

    public String getWifiSsid() {
        String out = shell("dumpsys wifi | grep -m 1 'SSID:'");
        int idx = out.indexOf("SSID:");
        if (idx >= 0) {
            String rest = out.substring(idx + 5).trim();
            int comma = rest.indexOf(',');
            if (comma > 0) rest = rest.substring(0, comma);
            return rest.replace("\"", "").trim();
        }
        return "";
    }

    public boolean isAppInstalled(String packageName) {
        try {
            mContext.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public String getAppName(String packageName) {
        try {
            android.content.pm.PackageManager pm = mContext.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)));
        } catch (Throwable ignored) {
            return packageName;
        }
    }

    private static android.speech.tts.TextToSpeech sTts;

    public void speak(final String text) {
        if (text == null || text.isEmpty()) return;
        mMainHandler.post(() -> {
            try {
                if (sTts == null) {
                    sTts = new android.speech.tts.TextToSpeech(mContext, status -> {
                        if (status == android.speech.tts.TextToSpeech.SUCCESS && sTts != null) {
                            sTts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                sTts.setAudioAttributes(new android.media.AudioAttributes.Builder()
                                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build());
                            }
                            sTts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "sx_tts");
                        }
                    });
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        sTts.setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    }
                    sTts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "sx_tts");
                }
            } catch (Throwable t) {
                log("speak error: " + t.getMessage());
            }
        });
    }

    public void playBeep() {
        try {
            android.media.ToneGenerator tg = new android.media.ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80);
            tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 150);
            mMainHandler.postDelayed(tg::release, 300);
        } catch (Throwable t) {
            log("playBeep error: " + t.getMessage());
        }
    }

    public void expandNotifications() {
        shell("cmd statusbar expand-notifications");
    }

    public void expandQuickSettings() {
        shell("cmd statusbar expand-settings");
    }

    public void lockScreen() {
        shell("input keyevent 223");
    }

    public void forceStopApp(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        shell("am force-stop '" + packageName.replace("'", "'\\''") + "'");
    }

    public void openAppInfo(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        shell("am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d 'package:" + packageName.replace("'", "'\\''") + "' -f 0x10000000");
    }

    public void inputText(String text) {
        if (text == null || text.isEmpty()) return;
        String safe = text.replace(" ", "%s").replace("'", "'\\''");
        shell("input text '" + safe + "'");
    }

    public boolean runScript(String nameOrId) {
        if (nameOrId == null || nameOrId.isEmpty()) return false;
        ScriptItem target = ScriptStore.findById(mContext, nameOrId);
        if (target == null) {
            for (ScriptItem s : ScriptStore.getAll(mContext)) {
                if (nameOrId.equals(s.name)) {
                    target = s;
                    break;
                }
            }
        }
        if (target == null) {
            log("runScript: not found " + nameOrId);
            return false;
        }
        ScriptEngine.RunResult res = ScriptEngine.executeSync(mContext, "runScript", target.id, false, "");
        return res.ok;
    }

    // =========================================================================
    // 9. Fun & Utility APIs (v0.8.0)
    // =========================================================================

    public String getCurrentAppPackage() {
        String raw = getForegroundApp();
        if (raw == null || raw.isEmpty()) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
                .matcher(raw);
        return m.find() ? m.group(1) : "";
    }

    public String getOrientation() {
        int o = mContext.getResources().getConfiguration().orientation;
        return o == android.content.res.Configuration.ORIENTATION_LANDSCAPE ? "landscape" : "portrait";
    }

    public boolean isHeadsetConnected() {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            android.media.AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (android.media.AudioDeviceInfo d : devs) {
                int t = d.getType();
                if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET) {
                    return true;
                }
            }
        } catch (Throwable t) {
            log("isHeadsetConnected error: " + t.getMessage());
        }
        return false;
    }

    public String getBluetoothDevices() {
        return shell("dumpsys bluetooth_manager | grep -E 'Connected devices|mCurrentDevice' | head -n 10");
    }

    public String getDateTime() {
        return getDateTime("yyyy-MM-dd HH:mm:ss");
    }

    public String getDateTime(String format) {
        try {
            String fmt = (format == null || format.isEmpty()) ? "yyyy-MM-dd HH:mm:ss" : format;
            return new SimpleDateFormat(fmt, Locale.getDefault()).format(new Date());
        } catch (Throwable t) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
        }
    }

    public String getIpAddress() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nics = java.net.NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable t) {
            log("getIpAddress error: " + t.getMessage());
        }
        return "";
    }

    public String screenshotToGallery() {
        String name = "ShortcutX_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
        String path = "/sdcard/Pictures/ShortcutX/" + name;
        shell("mkdir -p /sdcard/Pictures/ShortcutX && screencap -p '" + path + "' && am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://" + path + "'");
        return path;
    }

    public void launchLastApp() {
        shell("input keyevent 187 && sleep 0.12 && input keyevent 187");
    }

    public void setAlarm(int hour, int minute, String label) {
        String safe = (label == null ? "ShortcutX 闹钟" : label).replace("'", "'\\''");
        shell("am start -a android.intent.action.SET_ALARM"
                + " --ei android.intent.extra.alarm.HOUR " + hour
                + " --ei android.intent.extra.alarm.MINUTES " + minute
                + " --es android.intent.extra.alarm.MESSAGE '" + safe + "'"
                + " --ez android.intent.extra.alarm.SKIP_UI true"
                + " -f 0x10000000");
    }

    public void startTimer(int seconds, String label) {
        String safe = (label == null ? "ShortcutX 倒计时" : label).replace("'", "'\\''");
        shell("am start -a android.intent.action.SET_TIMER"
                + " --ei android.intent.extra.alarm.LENGTH " + Math.max(1, seconds)
                + " --es android.intent.extra.alarm.MESSAGE '" + safe + "'"
                + " --ez android.intent.extra.alarm.SKIP_UI true"
                + " -f 0x10000000");
    }

    public void vibratePattern(Object rawPattern) {
        try {
            Vibrator vibrator = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) return;
            String[] parts = toStringArray(rawPattern);
            if (parts.length == 0) return;
            long[] pattern = new long[parts.length];
            for (int i = 0; i < parts.length; i++) {
                pattern[i] = Math.max(0L, Long.parseLong(parts[i].trim()));
            }
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
        } catch (Throwable t) {
            log("vibratePattern error: " + t.getMessage());
        }
    }

    public String pickApp() {
        try {
            android.content.pm.PackageManager pm = mContext.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            java.util.Collections.sort(apps, (a, b) ->
                    String.valueOf(a.loadLabel(pm)).compareToIgnoreCase(String.valueOf(b.loadLabel(pm))));
            String[] labels = new String[apps.size()];
            String[] pkgs = new String[apps.size()];
            for (int i = 0; i < apps.size(); i++) {
                pkgs[i] = apps.get(i).activityInfo.packageName;
                labels[i] = apps.get(i).loadLabel(pm) + " (" + pkgs[i] + ")";
            }
            int idx = choose("选择应用", labels);
            return (idx >= 0 && idx < pkgs.length) ? pkgs[idx] : "";
        } catch (Throwable t) {
            log("pickApp error: " + t.getMessage());
            return "";
        }
    }

    /**
     * Calls the configured OpenAI-compatible Chat Completions endpoint.
     * Credentials are read from isolated AiConfigStore (not accessible to JS via api.storeGet).
     */
    /** Single-argument convenience overload for text-only AI chat. */
    public String openAiChat(String prompt) {
        return openAiChat(prompt, "");
    }

    public String openAiChat(String prompt, String imagePath) {
        String apiKey = AiConfigStore.getApiKey(mContext);
        if (apiKey.isEmpty()) {
            return AI_ERROR_PREFIX + "请先在「设置」中填入 API Key";
        }
        String url = AiConfigStore.getUrl(mContext);
        String model = AiConfigStore.getModel(mContext);
        String systemPrompt = AiConfigStore.getSystemPrompt(mContext);
        try {
            JSONObject payload = new JSONObject();
            payload.put("model", model);
            org.json.JSONArray msgs = new org.json.JSONArray();
            if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
                msgs.put(new JSONObject().put("role", "system").put("content", systemPrompt.trim()));
            }
            JSONObject userMsg = new JSONObject();
            userMsg.put("role", "user");

            if (imagePath != null && !imagePath.trim().isEmpty()) {
                String b64 = imageToBase64(imagePath);
                org.json.JSONArray content = new org.json.JSONArray();
                content.put(new JSONObject().put("type", "text").put("text", prompt == null ? "" : prompt));
                content.put(new JSONObject().put("type", "image_url")
                        .put("image_url", new JSONObject().put("url", "data:image/png;base64," + b64)));
                userMsg.put("content", content);
            } else {
                userMsg.put("content", prompt == null ? "" : prompt);
            }
            msgs.put(userMsg);
            payload.put("messages", msgs);

            String headers = new JSONObject().put("Authorization", "Bearer " + apiKey).toString();

            // AI 独立超时：连接 15 秒；等待响应 readSec（设置项，默认 120 秒）；总上限 = 连接 + 响应。
            int timeoutSec = AiConfigStore.getTimeoutSec(mContext);
            int connectMs = 15_000;
            int readMs = timeoutSec * 1000;
            int totalMs = connectMs + readMs;
            AiHttpResponse http = aiHttpRequest(url, payload.toString(), headers, connectMs, readMs, totalMs);
            if (http.error != null) {
                return AI_ERROR_PREFIX + http.error;
            }
            try {
                JSONObject r = new JSONObject(http.body);
                if (r.has("error") && !r.has("choices")) {
                    JSONObject errObj = r.optJSONObject("error");
                    String errMsg = errObj != null ? errObj.optString("message", errObj.toString()) : r.opt("error").toString();
                    return AI_ERROR_PREFIX + "接口返回错误: " + errMsg;
                }
                return r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
            } catch (Throwable pe) {
                log("openAiChat parse error: " + pe.getMessage());
                String snippet = http.body == null ? "" : http.body;
                if (snippet.length() > 200) snippet = snippet.substring(0, 200) + "…";
                return AI_ERROR_PREFIX + "响应解析失败（非 OpenAI 兼容格式）: " + snippet;
            }
        } catch (Throwable t) {
            log("openAiChat error: " + t.getMessage());
            return AI_ERROR_PREFIX + "请求构造失败: " + t.getMessage();
        }
    }

    private static final class AiHttpResponse {
        String body;
        String error;
    }

    /**
     * Dedicated HTTP POST for AI chat requests with explicit timeout handling:
     * connect timeout, read timeout and a hard total deadline (watchdog disconnects the socket).
     * Never returns silently on timeout — fills {@link AiHttpResponse#error} with a clear message.
     */
    private AiHttpResponse aiHttpRequest(String urlStr, String body, String headersJson,
                                         int connectMs, int readMs, int totalMs) {
        AiHttpResponse out = new AiHttpResponse();
        HttpURLConnection conn = null;
        java.util.concurrent.ScheduledExecutorService timer =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        final AtomicBoolean totalFired = new AtomicBoolean(false);
        final long t0 = System.currentTimeMillis();
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            final HttpURLConnection connRef = conn;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (headersJson != null && !headersJson.trim().isEmpty()) {
                JSONObject obj = new JSONObject(headersJson);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    conn.setRequestProperty(k, obj.optString(k, ""));
                }
            }
            conn.setDoOutput(true);
            timer.schedule(() -> {
                totalFired.set(true);
                try {
                    connRef.disconnect();
                } catch (Throwable ignored) {
                }
            }, totalMs, TimeUnit.MILLISECONDS);

            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = "";
            if (is != null) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(line);
                    }
                }
                resp = sb.toString();
            }
            if (code < 200 || code >= 300) {
                String snippet = resp.length() > 300 ? resp.substring(0, 300) + "…" : resp;
                out.error = "接口返回 HTTP " + code + (snippet.isEmpty() ? "" : ": " + snippet);
            } else {
                out.body = resp;
            }
        } catch (Throwable t) {
            long elapsed = System.currentTimeMillis() - t0;
            if (totalFired.get()) {
                out.error = "AI 请求超时（超过总上限 " + (totalMs / 1000) + " 秒，已等待 "
                        + (elapsed / 1000) + " 秒）";
            } else if (t instanceof java.net.SocketTimeoutException) {
                if (elapsed < connectMs + 800) {
                    out.error = "AI 连接超时（" + (connectMs / 1000) + " 秒内无法连接到接口地址）";
                } else {
                    out.error = "AI 响应超时（等待 " + (readMs / 1000) + " 秒仍未收到响应，可在设置中调大超时时间）";
                }
            } else if (totalFired.get()) {
                out.error = "AI 请求超时（超过总上限 " + (totalMs / 1000) + " 秒）";
            } else {
                out.error = "网络异常: " + t.getMessage();
            }
            log("openAiChat http error: " + out.error);
        } finally {
            try {
                timer.shutdownNow();
            } catch (Throwable ignored) {
            }
            if (conn != null) conn.disconnect();
        }
        return out;
    }

    public String hash(String algorithm, String text) {
        try {
            String algo = (algorithm == null || algorithm.isEmpty()) ? "SHA-256" : algorithm;
            java.security.MessageDigest md = java.security.MessageDigest.getInstance(algo);
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    public String base64Encode(String text) {
        return Base64.encodeToString((text == null ? "" : text).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    public String base64Decode(String b64) {
        try {
            return new String(Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    public String urlEncode(String text) {
        try {
            return java.net.URLEncoder.encode(text == null ? "" : text, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    public String urlDecode(String text) {
        try {
            return java.net.URLDecoder.decode(text == null ? "" : text, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    // =========================================================================
    // 10. Extended System, Image, Notification, Window & Utility APIs (v0.11.0)
    // =========================================================================

    public static final class MemoryInfo {
        public long availMB;
        public long totalMB;
        public boolean lowMemory;
    }

    public static final class AppEntry {
        public String name;
        public String packageName;
    }

    public ScreenSize getImageSize(String filePath) {
        ScreenSize s = new ScreenSize();
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(filePath, opts);
            s.width = opts.outWidth;
            s.height = opts.outHeight;
        } catch (Throwable t) {
            log("getImageSize error: " + t.getMessage());
        }
        return s;
    }

    public String resizeImage(String filePath, int maxWidth) {
        try {
            Bitmap src = BitmapFactory.decodeFile(filePath);
            if (src == null) return filePath;
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= maxWidth || maxWidth <= 0) {
                src.recycle();
                return filePath;
            }
            int newH = Math.max(1, (int) ((long) h * maxWidth / w));
            Bitmap scaled = Bitmap.createScaledBitmap(src, maxWidth, newH, true);
            src.recycle();
            String outPath = filePath.replace(".png", "_resized.png");
            try (FileOutputStream fos = new FileOutputStream(outPath)) {
                scaled.compress(Bitmap.CompressFormat.PNG, 90, fos);
            }
            scaled.recycle();
            return outPath;
        } catch (Throwable t) {
            log("resizeImage error: " + t.getMessage());
            return filePath;
        }
    }

    public String cropCenter(String filePath, double widthRatio, double heightRatio) {
        try {
            Bitmap src = BitmapFactory.decodeFile(filePath);
            if (src == null) return filePath;
            double wr = Math.max(0.05, Math.min(1.0, widthRatio));
            double hr = Math.max(0.05, Math.min(1.0, heightRatio));
            int cw = Math.max(1, (int) (src.getWidth() * wr));
            int ch = Math.max(1, (int) (src.getHeight() * hr));
            int x = Math.max(0, (src.getWidth() - cw) / 2);
            int y = Math.max(0, (src.getHeight() - ch) / 2);
            Bitmap cropped = Bitmap.createBitmap(src, x, y, cw, ch);
            src.recycle();
            String outPath = filePath.replace(".png", "_center.png");
            try (FileOutputStream fos = new FileOutputStream(outPath)) {
                cropped.compress(Bitmap.CompressFormat.PNG, 95, fos);
            }
            cropped.recycle();
            return outPath;
        } catch (Throwable t) {
            log("cropCenter error: " + t.getMessage());
            return filePath;
        }
    }

    public String getActiveNotifications() {
        return shell("dumpsys notification --noredact | grep -E 'pkg=|android.title=|android.text=' | head -n 60");
    }

    public void cancelAllNotifications() {
        try {
            NotificationManager nm = (NotificationManager) mContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancelAll();
        } catch (Throwable ignored) {
        }
    }

    public void killBackgroundApps() {
        shell("am kill-all");
    }

    public AppEntry[] getInstalledApps() {
        try {
            android.content.pm.PackageManager pm = mContext.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            java.util.List<android.content.pm.ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            java.util.List<AppEntry> out = new java.util.ArrayList<>();
            for (android.content.pm.ResolveInfo ri : apps) {
                AppEntry e = new AppEntry();
                e.name = String.valueOf(ri.loadLabel(pm));
                e.packageName = ri.activityInfo.packageName;
                out.add(e);
            }
            return out.toArray(new AppEntry[0]);
        } catch (Throwable t) {
            log("getInstalledApps error: " + t.getMessage());
            return new AppEntry[0];
        }
    }

    public void pressHome() { keyEvent(3); }
    public void pressBack() { keyEvent(4); }
    public void openRecents() { keyEvent(187); }
    public void wakeScreen() { keyEvent(224); }

    public void toggleSplitScreen() {
        shell("service call statusbar 1 || input keyevent 187");
    }

    public boolean isScreenOn() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    public boolean isScreenLocked() {
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager) mContext.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean isCharging() {
        return getBattery().charging;
    }

    public boolean isAirplaneMode() {
        return "1".equals(getSetting("global", "airplane_mode_on"));
    }

    public void setAirplaneMode(boolean on) {
        shell("cmd connectivity airplane-mode " + (on ? "enable" : "disable"));
    }

    public boolean isBluetoothOn() {
        return "1".equals(getSetting("global", "bluetooth_on"));
    }

    public void setBluetooth(boolean on) {
        shell("cmd bluetooth_manager " + (on ? "enable" : "disable"));
    }

    public boolean isWifiOn() {
        return "1".equals(getSetting("global", "wifi_on"));
    }

    public long getFreeStorageMB() {
        try {
            android.os.StatFs sf = new android.os.StatFs(android.os.Environment.getDataDirectory().getPath());
            return sf.getAvailableBytes() / (1024L * 1024L);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public MemoryInfo getMemoryInfo() {
        MemoryInfo m = new MemoryInfo();
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                m.availMB = mi.availMem / (1024L * 1024L);
                m.totalMB = mi.totalMem / (1024L * 1024L);
                m.lowMemory = mi.lowMemory;
            }
        } catch (Throwable ignored) {
        }
        return m;
    }

    public long timestamp() {
        return System.currentTimeMillis();
    }

    public String uuid() {
        return java.util.UUID.randomUUID().toString();
    }

    public int randomInt(int min, int max) {
        if (max <= min) return min;
        return min + new java.util.Random().nextInt(max - min + 1);
    }

    public void sleepUntil(String hhmm) {
        try {
            String[] parts = hhmm.trim().split(":");
            int th = Integer.parseInt(parts[0]);
            int tm = Integer.parseInt(parts[1]);
            java.util.Calendar target = java.util.Calendar.getInstance();
            target.set(java.util.Calendar.HOUR_OF_DAY, th);
            target.set(java.util.Calendar.MINUTE, tm);
            target.set(java.util.Calendar.SECOND, 0);
            target.set(java.util.Calendar.MILLISECOND, 0);
            long diff = target.getTimeInMillis() - System.currentTimeMillis();
            if (diff <= 0) diff += 24L * 60L * 60L * 1000L;
            sleep(diff);
        } catch (Throwable t) {
            log("sleepUntil error: " + t.getMessage());
        }
    }

    public boolean fileExists(String path) {
        return path != null && new File(path).exists();
    }

    public long getFileSize(String path) {
        if (path == null) return -1;
        File f = new File(path);
        return f.exists() ? f.length() : -1;
    }

    public String[] listDir(String path) {
        if (path == null) return new String[0];
        File d = new File(path);
        String[] list = d.list();
        return list == null ? new String[0] : list;
    }

    public void playAudio(final String path) {
        if (path == null || path.isEmpty()) return;
        mMainHandler.post(() -> {
            try {
                final android.media.MediaPlayer mp = new android.media.MediaPlayer();
                mp.setDataSource(path);
                mp.setOnCompletionListener(android.media.MediaPlayer::release);
                mp.prepare();
                mp.start();
            } catch (Throwable t) {
                log("playAudio error: " + t.getMessage());
            }
        });
    }

    public void setClipboardHtml(final String label, final String html, final String plainText) {
        mMainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newHtmlText(
                            label == null ? "ShortcutX" : label,
                            plainText == null ? "" : plainText,
                            html == null ? "" : html));
                }
            } catch (Throwable t) {
                log("setClipboardHtml error: " + t.getMessage());
            }
        });
    }

    public void openSettings(String page) {
        String action = Settings.ACTION_SETTINGS;
        String p = page == null ? "" : page.toLowerCase(Locale.ROOT);
        switch (p) {
            case "wifi": action = Settings.ACTION_WIFI_SETTINGS; break;
            case "bluetooth": action = Settings.ACTION_BLUETOOTH_SETTINGS; break;
            case "display": action = Settings.ACTION_DISPLAY_SETTINGS; break;
            case "sound": action = Settings.ACTION_SOUND_SETTINGS; break;
            case "battery": action = Settings.ACTION_BATTERY_SAVER_SETTINGS; break;
            case "app": action = Settings.ACTION_APPLICATION_SETTINGS; break;
            case "dev": action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS; break;
            case "locale": action = Settings.ACTION_LOCALE_SETTINGS; break;
        }
        shell("am start -a " + action + " -f 0x10000000");
    }

    // =========================================================================
    // 11. Geek / Power-User APIs (v0.12.0)
    // =========================================================================

    public static final class UrlParts {
        public String scheme = "";
        public String host = "";
        public int port = -1;
        public String path = "";
        public String query = "";
    }

    public void setScreenTimeout(int ms) {
        putSetting("system", "screen_off_timeout", String.valueOf(Math.max(15000, ms)));
    }

    public int getScreenTimeout() {
        String v = getSetting("system", "screen_off_timeout");
        try { return v == null ? -1 : Integer.parseInt(v); } catch (Exception e) { return -1; }
    }

    public float getRefreshRate() {
        try {
            android.view.WindowManager wm = (android.view.WindowManager) mContext.getSystemService(Context.WINDOW_SERVICE);
            return wm != null ? wm.getDefaultDisplay().getRefreshRate() : 60f;
        } catch (Throwable ignored) {
            return 60f;
        }
    }

    public void setRefreshRate(int hz) {
        putSetting("system", "peak_refresh_rate", String.valueOf(hz));
        putSetting("system", "min_refresh_rate", String.valueOf(hz));
        putSetting("system", "user_refresh_rate", String.valueOf(hz));
    }

    public void setDarkMode(boolean on) {
        shell("cmd uimode night " + (on ? "yes" : "no"));
    }

    public boolean ping(String host) {
        if (host == null || host.trim().isEmpty()) return false;
        String safe = host.replace("'", "'\\''");
        String out = shell("ping -c 1 -W 2 '" + safe + "' >/dev/null 2>&1 && echo OK");
        return out.contains("OK");
    }

    public boolean isNetworkAvailable() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            android.net.Network net = cm.getActiveNetwork();
            if (net == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public String getNetworkType() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "none";
            android.net.Network net = cm.getActiveNetwork();
            if (net == null) return "none";
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return "none";
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) return "mobile";
            if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
            return "other";
        } catch (Throwable ignored) {
            return "none";
        }
    }

    public boolean isMediaPlaying() {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean isDeviceMuted() {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void setRingerMode(String mode) {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if ("silent".equalsIgnoreCase(mode)) am.setRingerMode(AudioManager.RINGER_MODE_SILENT);
            else if ("vibrate".equalsIgnoreCase(mode)) am.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);
            else am.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        } catch (Throwable t) {
            log("setRingerMode error: " + t.getMessage());
        }
    }

    public float getLightSensor() {
        final java.util.concurrent.atomic.AtomicReference<Float> lux = new java.util.concurrent.atomic.AtomicReference<>(-1f);
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            android.hardware.SensorManager sm = (android.hardware.SensorManager) mContext.getSystemService(Context.SENSOR_SERVICE);
            android.hardware.Sensor sensor = sm != null ? sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT) : null;
            if (sm == null || sensor == null) return -1f;
            android.hardware.SensorEventListener listener = new android.hardware.SensorEventListener() {
                @Override
                public void onSensorChanged(android.hardware.SensorEvent event) {
                    if (event.values != null && event.values.length > 0) lux.set(event.values[0]);
                    sm.unregisterListener(this);
                    latch.countDown();
                }
                @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) {}
            };
            sm.registerListener(listener, sensor, android.hardware.SensorManager.SENSOR_DELAY_FASTEST);
            latch.await(1, TimeUnit.SECONDS);
            sm.unregisterListener(listener);
        } catch (Throwable ignored) {
        }
        return lux.get();
    }

    public String regexMatch(String pattern, String text) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(text == null ? "" : text);
            return m.find() ? m.group(0) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    public String regexReplace(String pattern, String replacement, String text) {
        try {
            return (text == null ? "" : text).replaceAll(pattern, replacement == null ? "" : replacement);
        } catch (Throwable t) {
            return text == null ? "" : text;
        }
    }

    public UrlParts parseUrl(String urlStr) {
        UrlParts p = new UrlParts();
        try {
            Uri u = Uri.parse(urlStr);
            if (u.getScheme() != null) p.scheme = u.getScheme();
            if (u.getHost() != null) p.host = u.getHost();
            p.port = u.getPort();
            if (u.getPath() != null) p.path = u.getPath();
            if (u.getQuery() != null) p.query = u.getQuery();
        } catch (Throwable ignored) {
        }
        return p;
    }

    public String jsonPretty(String jsonStr) {
        try {
            String trimmed = jsonStr == null ? "" : jsonStr.trim();
            if (trimmed.startsWith("[")) return new org.json.JSONArray(trimmed).toString(2);
            return new JSONObject(trimmed).toString(2);
        } catch (Throwable t) {
            return jsonStr == null ? "" : jsonStr;
        }
    }

    public void openCamera() {
        shell("am start -a android.media.action.STILL_IMAGE_CAMERA -f 0x10000000");
    }

    public void dial(String number) {
        if (number == null || number.trim().isEmpty()) return;
        shell("am start -a android.intent.action.DIAL -d 'tel:" + number.replace("'", "'\\''") + "' -f 0x10000000");
    }

    public String copyCurrentActivity() {
        String pkg = getCurrentAppPackage();
        copyText(pkg);
        return pkg;
    }

    public void reboot() {
        shell("reboot");
    }

    public void softReboot() {
        shell("killall system_server");
    }

    // =========================================================================
    // 12. Frida 注入（LSPosed 进程内运行时，调用其他 App 的功能）
    // =========================================================================

    /** 环境自检：ABI、内置 Gadget 是否就绪、已配置脚本数等。返回 JSON。 */
    public String fridaCheck() {
        return FridaHub.checkJson(mContext);
    }

    /**
     * 为指定包名配置/更新注入到目标 App 进程内的处理脚本（Frida 脚本，可用 Java.use 与
     * Interceptor 等，通过 sxExport("名字", function(...){...}) 暴露处理函数）。
     * 修改后需重启目标 App 生效。返回 JSON。
     */
    public String fridaSetScript(String packageName, String jsCode) {
        JSONObject out = new JSONObject();
        try {
            if (packageName == null || packageName.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "包名不能为空");
                return out.toString();
            }
            String pkg = packageName.trim();
            if (mContext.getPackageName().equals(pkg)) {
                out.put("ok", false);
                out.put("error", "不能注入 ShortcutX 自身");
                return out.toString();
            }
            if (jsCode == null) jsCode = "";
            if (mScriptId != null) {
                FridaStore.setScriptForOwner(mContext, mScriptId, pkg, jsCode);
            } else {
                FridaStore.setScript(mContext, pkg, jsCode);
            }
            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("scriptLength", jsCode.length());
            out.put("note", "已保存。请确认 LSPosed 作用域已勾选该应用，然后重启目标 App（如 api.startApp）使脚本生效");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    /** 读取已保存的注入脚本。返回 JSON。 */
    public String fridaGetScript(String packageName) {
        JSONObject out = new JSONObject();
        try {
            String script = null;
            if (packageName != null) {
                String pkg = packageName.trim();
                script = mScriptId != null
                        ? FridaStore.getScriptForOwner(mContext, mScriptId, pkg)
                        : FridaStore.getScript(mContext, pkg);
            }
            out.put("ok", true);
            out.put("pkg", packageName);
            out.put("configured", script != null);
            out.put("script", script == null ? "" : script);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    /** 删除已保存的注入脚本。返回 JSON。 */
    public String fridaRemoveScript(String packageName) {
        JSONObject out = new JSONObject();
        try {
            boolean removed = false;
            if (packageName != null) {
                String pkg = packageName.trim();
                removed = mScriptId != null
                        ? FridaStore.removeScriptForOwner(mContext, mScriptId, pkg)
                        : FridaStore.removeScript(mContext, pkg);
            }
            out.put("ok", true);
            out.put("pkg", packageName);
            out.put("removed", removed);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    /** 查看已配置 App 的运行状态 / 已注册处理函数列表。返回 JSON。 */
    public String fridaStatus(String packageName) {
        return FridaHub.statusJson(mContext, mScriptId, packageName == null ? "" : packageName.trim());
    }

    /** 列出所有已配置注入脚本的 App 及运行状态。返回 JSON。 */
    public String fridaList() {
        return FridaHub.listJson(mContext, mScriptId);
    }

    /** 调用目标 App 内注册的处理函数（无参数，默认超时 5 秒）。返回 JSON: {id, ok, result|error} */
    public String fridaCall(String packageName, String method) {
        return FridaHub.call(mContext, mScriptId, packageName, method, "[]", 0);
    }

    /** 调用目标 App 内注册的处理函数，argsJson 为 JSON 数组字符串。返回 JSON。 */
    public String fridaCall(String packageName, String method, String argsJson) {
        return FridaHub.call(mContext, mScriptId, packageName, method, argsJson, 0);
    }

    /** 调用目标 App 内注册的处理函数并指定超时（毫秒）。返回 JSON。 */
    public String fridaCall(String packageName, String method, String argsJson, int timeoutMs) {
        return FridaHub.call(mContext, mScriptId, packageName, method, argsJson, timeoutMs);
    }
}
