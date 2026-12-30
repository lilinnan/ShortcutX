package com.lilinnan.shortcutx.dialog;

import android.content.Context;

import com.lilinnan.shortcutx.ScriptApi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;

import java.util.List;

/**
 * Unified dialog facade exposed to scripts as {@code api.ui}.
 *
 * <h3>Core Layer (Full Customizability)</h3>
 * <ul>
 *   <li>{@link #open(Object)} — Opens a persistent, multi-page, declarative component-tree dialog and
 *       returns a live {@link DialogSession} handle ({@code waitEvent}, {@code render}, {@code patch},
 *       {@code push}, {@code pop}, {@code popTo}, {@code getValues}, {@code setValue}, {@code close}).</li>
 *   <li>{@link #show(Object)} — One-shot variant of {@code open()}: blocks until a button/item click,
 *       automatically closes, and returns the native JS event object (or {@code null} on cancel).</li>
 *   <li>{@link #closeAll()} — Closes every open dialog belonging to this script run.</li>
 * </ul>
 *
 * <h3>Sugar Layer (1-Line Common Dialogs, 100% Powered by the Core Engine)</h3>
 * {@code alert}, {@code confirm}, {@code prompt}, {@code choose}, {@code sheet}, {@code pick},
 * {@code multiPick}, {@code form}, {@code loading}, {@code progress}, {@code result},
 * {@code text}, {@code image}, {@code countdown}.
 */
public final class DialogApi {

    private final Context mContext;
    private final ScriptApi mApi;
    private final String mRunToken;
    private final Scriptable mScope;

    public DialogApi(Context context, ScriptApi api, String runToken, Scriptable scope) {
        this.mContext = context.getApplicationContext();
        this.mApi = api;
        this.mRunToken = runToken;
        this.mScope = scope;
    }

    // =========================================================================
    // Core Layer
    // =========================================================================

    /** Opens a live declarative dialog session (non-blocking; drive with {@code dlg.waitEvent()}). */
    public DialogSession open(Object rawSpec) {
        JSONObject obj = RhinoBridge.toJsonObject(rawSpec);
        DialogSpec.WindowSpec win = DialogSpec.WindowSpec.fromJson(obj);
        if (mApi != null && mApi.isStoppingOutsideCleanup()) {
            DialogSession closed = new DialogSession("dlg_stopped", mRunToken, win, mScope);
            closed.markClosed(DialogSession.CLOSE_REASON_STOPPED);
            return closed;
        }
        return DialogManager.open(mContext, mApi, mRunToken, win, mScope);
    }

    /**
     * Opens a one-shot declarative dialog, blocks until the user triggers a button/item/submit/timeout
     * action (auto-closes unless {@code close: false} on that action), and returns the native JS event
     * object {@code { type, id, value, pageId, depth, values }} or {@code null} if dismissed.
     */
    public Object show(Object rawSpec) {
        JSONObject obj = RhinoBridge.toJsonObject(rawSpec);
        if (obj == null) obj = new JSONObject();
        try {
            if (!obj.has("closeOnAction")) obj.put("closeOnAction", true);
        } catch (Throwable ignored) {
        }
        DialogSession dlg = open(obj);
        try {
            while (dlg.isOpen()) {
                JSONObject ev = dlg.waitEventRaw(30L * 60L * 1000L);
                if (ev == null) return null;
                String t = ev.optString("type", "");
                if ("change".equals(t)) continue;
                dlg.close();
                return RhinoBridge.toJs(ev, mScope);
            }
            return null;
        } finally {
            dlg.close();
        }
    }

    /** Closes all open dialogs created during the current script execution. */
    public void closeAll() {
        if (mRunToken != null && !mRunToken.isEmpty()) {
            DialogManager.closeByRunToken(mRunToken);
        } else {
            DialogManager.closeAll();
        }
    }

    /**
     * Returns the topmost currently open {@link DialogSession} for this script run (or {@code null}
     * if none is open). Useful for smoothly morphing an existing loading dialog in-place via
     * {@code api.ui.active().render(...)}.
     */
    public DialogSession active() {
        return DialogManager.getActiveSession(mRunToken);
    }

    /**
     * Dynamically toggles screenshot exclusion on the currently active dialog of this script run.
     * Returns {@code true} if an active dialog was updated, {@code false} if no dialog is open.
     */
    public boolean setExcludeFromScreenshot(boolean exclude) {
        DialogSession cur = active();
        if (cur == null) return false;
        cur.setExcludeFromScreenshot(exclude);
        return true;
    }

    /**
     * Moves the currently active dialog window to the background so the user returns to the
     * underlying app while the script continues running (restorable via notification or Recents).
     */
    public boolean minimize() {
        DialogSession cur = active();
        if (cur == null) return false;
        cur.minimize();
        return true;
    }

    // =========================================================================
    // Sugar Layer
    // =========================================================================

    public boolean alert(String title, String message) {
        return alert(title, message, null);
    }

    public boolean alert(String title, String message, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "提示"));
            spec.put("body", new JSONArray().put(
                    new JSONObject().put("type", "text").put("text", message == null ? "" : message)));
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray().put(
                    new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        return ev != null && "ok".equals(ev.optString("id", ""));
    }

    public boolean confirm(String title, String message) {
        return confirm(title, message, null);
    }

    public boolean confirm(String title, String message, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "确认"));
            spec.put("body", new JSONArray().put(
                    new JSONObject().put("type", "text").put("text", message == null ? "" : message)));
            if (opts != null && opts.has("buttons")) {
                spec.put("footer", opts.opt("buttons"));
            } else {
                String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
                String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
                boolean danger = opts != null && opts.optBoolean("danger", false);
                spec.put("footer", new JSONArray()
                        .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                        .put(new JSONObject().put("id", "confirm").put("text", okText).put("variant", danger ? "danger" : "primary").put("close", true)));
            }
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null) return false;
        String id = ev.optString("id", "");
        if ("confirm".equals(id) || "ok".equals(id)) return true;
        return opts != null && opts.has("buttons") && !"cancel".equals(id);
    }

    public String prompt(String title) {
        return prompt(title, null, null);
    }

    public String prompt(String title, Object hintOrOptions) {
        if (hintOrOptions instanceof CharSequence) {
            return prompt(title, hintOrOptions.toString(), "");
        }
        return promptWithOptions(title, RhinoBridge.toJsonObject(hintOrOptions));
    }

    public String prompt(String title, String hint, String defaultValue) {
        JSONObject opts = new JSONObject();
        try {
            if (hint != null) opts.put("hint", hint);
            if (defaultValue != null) opts.put("value", defaultValue);
        } catch (Throwable ignored) {
        }
        return promptWithOptions(title, opts);
    }

    private String promptWithOptions(String title, JSONObject opts) {
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "请输入"));
            JSONObject input = new JSONObject();
            input.put("type", "input");
            input.put("id", "value");
            input.put("autoFocus", true);
            input.put("showClear", true);
            if (opts != null) {
                copyIfPresent(opts, input, "hint", "placeholder", "value", "defaultValue",
                        "inputType", "multiline", "lines", "min", "max", "maxLength", "required", "label");
            }
            spec.put("body", new JSONArray().put(input));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("action", "submit").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        return vals != null ? vals.optString("value", "") : "";
    }

    public int choose(String title, Object rawItems) {
        return choose(title, rawItems, null);
    }

    public int choose(String title, Object rawItems, Object rawOptions) {
        JSONObject picked = runChooseInternal(title, rawItems, RhinoBridge.toJsonObject(rawOptions), "center");
        return picked == null ? -1 : picked.optInt("index", -1);
    }

    /** Bottom-sheet variant of {@link #choose(String, Object, Object)}. */
    public int sheet(String title, Object rawItems) {
        return sheet(title, rawItems, null);
    }

    public int sheet(String title, Object rawItems, Object rawOptions) {
        JSONObject picked = runChooseInternal(title, rawItems, RhinoBridge.toJsonObject(rawOptions), "bottom");
        return picked == null ? -1 : picked.optInt("index", -1);
    }

    /** Single-choice list returning native JS object {@code { index, title, value }} or {@code null}. */
    public Object pick(String title, Object rawItems) {
        return pick(title, rawItems, null);
    }

    public Object pick(String title, Object rawItems, Object rawOptions) {
        JSONObject picked = runChooseInternal(title, rawItems, RhinoBridge.toJsonObject(rawOptions), "center");
        return picked == null ? null : RhinoBridge.toJs(picked, mScope);
    }

    private JSONObject runChooseInternal(String title, Object rawItems, JSONObject opts, String defaultPos) {
        JSONArray arr = RhinoBridge.toJsonArray(rawItems);
        if (arr.length() == 0) return null;

        boolean searchable = opts != null && opts.optBoolean("searchable", false);
        int selectedIdx = opts != null ? opts.optInt("selectedIndex", -1) : -1;
        String selectedVal = opts != null ? opts.optString("value", "") : "";

        JSONArray listItems = new JSONArray();
        String[] titles = new String[arr.length()];
        Object[] vals = new Object[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            JSONObject row = new JSONObject();
            try {
                row.put("type", "item");
                row.put("id", "idx_" + i);
                row.put("close", true);
                if (el instanceof JSONObject) {
                    JSONObject o = (JSONObject) el;
                    String t = DialogStyle.firstNonEmpty(o.optString("title", ""), o.optString("label", ""), o.optString("name", ""));
                    Object v = o.has("value") ? o.opt("value") : t;
                    titles[i] = t;
                    vals[i] = v;
                    row.put("title", t);
                    row.put("value", i);
                    copyIfPresent(o, row, "subtitle", "desc", "right", "badge", "badgeColor",
                            "danger", "titleColor", "rightColor", "disabled", "chevron", "checked");
                    if (i == selectedIdx || (!selectedVal.isEmpty() && selectedVal.equals(String.valueOf(v)))) {
                        row.put("checked", true);
                    }
                } else {
                    String s = el == null ? "" : String.valueOf(el);
                    titles[i] = s;
                    vals[i] = s;
                    row.put("title", s);
                    row.put("value", i);
                    if (i == selectedIdx || (!selectedVal.isEmpty() && selectedVal.equals(s))) {
                        row.put("checked", true);
                    }
                }
                listItems.put(row);
            } catch (Throwable ignored) {
            }
        }

        JSONObject spec = copyWindowOpts(opts);
        try {
            if (!spec.has("position")) spec.put("position", defaultPos);
            spec.put("title", nonEmpty(title, "请选择"));
            if (opts != null && opts.has("subtitle")) spec.put("subtitle", opts.optString("subtitle", ""));
            JSONArray body = new JSONArray();
            if (searchable) {
                spec.put("padded", true);
                body.put(new JSONObject().put("type", "search").put("id", "search").put("target", "choose_list")
                        .put("placeholder", opts.optString("searchHint", "搜索选项...")));
                body.put(new JSONObject().put("type", "list").put("id", "choose_list").put("card", true).put("items", listItems));
            } else {
                spec.put("padded", false);
                body.put(new JSONObject().put("type", "list").put("id", "choose_list").put("items", listItems));
            }
            spec.put("body", body);
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            if (opts == null || !opts.has("showCancel") || opts.optBoolean("showCancel", true)) {
                spec.put("footer", new JSONArray().put(
                        new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close")));
            }
        } catch (Throwable ignored) {
        }

        JSONObject ev = runOneShotRaw(spec);
        if (ev == null) return null;
        String id = ev.optString("id", "");
        if (!id.startsWith("idx_")) return null;
        try {
            int idx = Integer.parseInt(id.substring(4));
            if (idx < 0 || idx >= titles.length) return null;
            JSONObject res = new JSONObject();
            res.put("index", idx);
            res.put("title", titles[idx]);
            res.put("value", vals[idx]);
            return res;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Multi-select picker returning a native JS string array, or {@code null} on cancel. */
    public Object multiPick(String title, Object rawItems) {
        return multiPick(title, rawItems, null);
    }

    public Object multiPick(String title, Object rawItems, Object rawOptions) {
        JSONArray arr = RhinoBridge.toJsonArray(rawItems);
        if (arr.length() == 0) return null;
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "请选择"));
            JSONObject multi = new JSONObject();
            multi.put("type", "multi");
            multi.put("id", "selected");
            multi.put("options", arr);
            multi.put("showCount", opts == null || !opts.has("showCount") || opts.optBoolean("showCount", true));
            if (opts != null) {
                copyIfPresent(opts, multi, "value", "defaultValue", "style", "maxSelect", "label", "searchable", "searchHint");
            }
            spec.put("body", new JSONArray().put(multi));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        JSONArray selected = vals != null ? vals.optJSONArray("selected") : new JSONArray();
        return RhinoBridge.toJs(selected != null ? selected : new JSONArray(), mScope);
    }

    /**
     * Single-page multi-field form supporting ALL component types (input, password, number, decimal,
     * textarea, switch, slider, select, multi, date, time, datetime, color, rating, plus any display
     * components like header/divider/text/banner/image). Returns a native JS object {@code { key: value }}
     * or {@code null} on cancel.
     */
    public Object form(String title, Object rawFields) {
        return form(title, rawFields, null);
    }

    public Object form(String title, Object rawFields, Object rawOptions) {
        JSONArray fields = RhinoBridge.toJsonArray(rawFields);
        if (fields.length() == 0) return null;
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "填写信息"));
            if (opts != null && opts.has("subtitle")) spec.put("subtitle", opts.optString("subtitle", ""));
            spec.put("body", fields);
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("action", "submit").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        return RhinoBridge.toJs(vals != null ? vals : new JSONObject(), mScope);
    }

    /** Single-field date picker returning formatted date string (default {@code yyyy-MM-dd}), or {@code null}. */
    public String pickDate(String title) {
        return pickDate(title, "", null);
    }

    public String pickDate(String title, String defaultValue) {
        return pickDate(title, defaultValue, null);
    }

    public String pickDate(String title, String defaultValue, Object rawOptions) {
        return pickTemporal("date", nonEmpty(title, "选择日期"), defaultValue, RhinoBridge.toJsonObject(rawOptions));
    }

    /** Single-field 24h time picker returning formatted time string (default {@code HH:mm}), or {@code null}. */
    public String pickTime(String title) {
        return pickTime(title, "", null);
    }

    public String pickTime(String title, String defaultValue) {
        return pickTime(title, defaultValue, null);
    }

    public String pickTime(String title, String defaultValue, Object rawOptions) {
        return pickTemporal("time", nonEmpty(title, "选择时间"), defaultValue, RhinoBridge.toJsonObject(rawOptions));
    }

    /** Single-field date & time picker returning formatted string (default {@code yyyy-MM-dd HH:mm}), or {@code null}. */
    public String pickDateTime(String title) {
        return pickDateTime(title, "", null);
    }

    public String pickDateTime(String title, String defaultValue) {
        return pickDateTime(title, defaultValue, null);
    }

    public String pickDateTime(String title, String defaultValue, Object rawOptions) {
        return pickTemporal("datetime", nonEmpty(title, "选择日期时间"), defaultValue, RhinoBridge.toJsonObject(rawOptions));
    }

    private String pickTemporal(String mode, String title, String defaultValue, JSONObject opts) {
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", title);
            if (opts != null && opts.has("subtitle")) spec.put("subtitle", opts.optString("subtitle", ""));
            JSONObject field = new JSONObject()
                    .put("type", mode)
                    .put("id", "value");
            if (defaultValue != null && !defaultValue.isEmpty()) field.put("value", defaultValue);
            if (opts != null) copyIfPresent(opts, field, "format", "value", "defaultValue", "label");
            spec.put("body", new JSONArray().put(field));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        return vals != null ? vals.optString("value", "") : "";
    }

    /** Single-field color picker returning {@code #RRGGBB} hex string, or {@code null}. */
    public String pickColor(String title) {
        return pickColor(title, "#1FAA4E", null);
    }

    public String pickColor(String title, String defaultHex) {
        return pickColor(title, defaultHex, null);
    }

    public String pickColor(String title, String defaultHex, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "选择颜色"));
            JSONObject field = new JSONObject().put("type", "color").put("id", "value");
            if (defaultHex != null && !defaultHex.isEmpty()) field.put("value", defaultHex);
            if (opts != null) copyIfPresent(opts, field, "presets", "value", "label");
            spec.put("body", new JSONArray().put(field));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        return vals != null ? vals.optString("value", "") : "";
    }

    /** Single-field slider picker returning a native JS number, or {@code null} on cancel. */
    public Object pickSlider(String title, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "调整数值"));
            JSONObject field = new JSONObject().put("type", "slider").put("id", "value").put("showStepper", true);
            if (opts != null) {
                copyIfPresent(opts, field, "label", "value", "defaultValue", "min", "max", "step", "unit", "showStepper");
            }
            spec.put("body", new JSONArray().put(field));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        return vals != null ? RhinoBridge.toJs(vals.opt("value"), mScope) : null;
    }

    /** Single-field rating picker returning an integer score (1..max), or {@code null} on cancel. */
    public Object pickRating(String title) {
        return pickRating(title, 0, null);
    }

    public Object pickRating(String title, int defaultScore) {
        return pickRating(title, defaultScore, null);
    }

    public Object pickRating(String title, int defaultScore, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "评分"));
            JSONObject field = new JSONObject().put("type", "rating").put("id", "value").put("value", defaultScore);
            if (opts != null) copyIfPresent(opts, field, "max", "label", "value");
            spec.put("body", new JSONArray().put(field));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null || !"ok".equals(ev.optString("id", ""))) return null;
        JSONObject vals = ev.optJSONObject("values");
        return vals != null ? RhinoBridge.toJs(vals.opt("value"), mScope) : null;
    }

    /** Opens a non-blocking loading dialog and returns its {@link DialogSession} handle. */
    public DialogSession loading(String title) {
        return loading(title, "", null);
    }

    public DialogSession loading(String title, String message) {
        return loading(title, message, null);
    }

    public DialogSession loading(String title, String message, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            if (!spec.has("cancelable") && !spec.has("cancelOnTouchOutside")) spec.put("cancelable", false);
            spec.put("hideHeader", true);
            spec.put("body", new JSONArray().put(new JSONObject()
                    .put("type", "spinner")
                    .put("id", "spinner")
                    .put("text", nonEmpty(title, "正在处理"))
                    .put("subtext", message == null ? "" : message)));
        } catch (Throwable ignored) {
        }
        return open(spec);
    }

    /**
     * Scoped loading helper: opens a loading dialog (stacked cleanly on top of any active dialog),
     * invokes {@code fn(loadingSession)} so the task can update progress via {@code ld.setLoading(...)},
     * and guarantees {@code ld.close()} in {@code finally} before returning {@code fn}'s result.
     */
    public Object withLoading(String title, Object messageOrFn) {
        if (messageOrFn instanceof Function) {
            return withLoading(title, "", messageOrFn, null);
        }
        return null;
    }

    public Object withLoading(String title, Object messageOrFn, Object fnOrOpts) {
        if (messageOrFn instanceof Function) {
            return withLoading(title, "", messageOrFn, fnOrOpts);
        }
        return withLoading(title, messageOrFn == null ? "" : String.valueOf(messageOrFn), fnOrOpts, null);
    }

    public Object withLoading(String title, String message, Object fnRaw, Object rawOptions) {
        if (!(fnRaw instanceof Function)) {
            throw new IllegalArgumentException("api.ui.withLoading 需要传入执行函数 fn(loading)");
        }
        Function fn = (Function) fnRaw;
        DialogSession ld = loading(title, message, rawOptions);
        try {
            org.mozilla.javascript.Context cx = org.mozilla.javascript.Context.getCurrentContext();
            if (cx == null || mScope == null) return null;
            return fn.call(cx, mScope, mScope, new Object[]{ld});
        } finally {
            try {
                ld.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Opens a non-blocking progress dialog and returns its {@link DialogSession} handle. */
    public DialogSession progress(String title) {
        return progress(title, 100, "", null);
    }

    public DialogSession progress(String title, int max) {
        return progress(title, max, "", null);
    }

    public DialogSession progress(String title, int max, String message) {
        return progress(title, max, message, null);
    }

    public DialogSession progress(String title, int max, String message, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            if (!spec.has("cancelable") && !spec.has("cancelOnTouchOutside")) spec.put("cancelable", false);
            spec.put("title", nonEmpty(title, "执行进度"));
            spec.put("body", new JSONArray().put(new JSONObject()
                    .put("type", "progress")
                    .put("id", "progress")
                    .put("value", 0)
                    .put("max", Math.max(1, max))
                    .put("label", message == null ? "" : message)));
        } catch (Throwable ignored) {
        }
        return open(spec);
    }

    /** Centered status result card: {@code status} is {@code "success"|"error"|"warn"|"info"}. */
    public boolean result(String status, String title) {
        return result(status, title, "", null);
    }

    public boolean result(String status, String title, String message) {
        return result(status, title, message, null);
    }

    public boolean result(String status, String title, String message, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("hideHeader", true);
            spec.put("body", new JSONArray().put(new JSONObject()
                    .put("type", "status")
                    .put("status", nonEmpty(status, "success"))
                    .put("title", nonEmpty(title, "完成"))
                    .put("subtitle", message == null ? "" : message)));
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray().put(
                    new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        return ev != null;
    }

    /** Scrollable text viewer modal with built-in one-tap copy button. */
    public boolean text(String title, String content) {
        return text(title, content, null);
    }

    public boolean text(String title, String content, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        boolean mono = opts == null || !opts.has("mono") || opts.optBoolean("mono", true);
        try {
            spec.put("title", nonEmpty(title, "内容"));
            spec.put("body", new JSONArray().put(new JSONObject()
                    .put("type", "text")
                    .put("text", content == null ? "" : content)
                    .put("mono", mono)
                    .put("size", mono ? 13 : 14)
                    .put("selectable", true)
                    .put("color", "text")));
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "copy").put("text", "复制").put("variant", "secondary"))
                    .put(new JSONObject().put("id", "ok").put("text", opts != null ? opts.optString("confirmText", "确定") : "确定")
                            .put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        DialogSession dlg = open(spec);
        try {
            while (dlg.isOpen()) {
                JSONObject ev = dlg.waitEventRaw(30L * 60L * 1000L);
                if (ev == null) return false;
                if ("copy".equals(ev.optString("id", ""))) {
                    if (mApi != null) mApi.clipboard.set(content == null ? "" : content);
                    dlg.toast("已复制");
                    continue;
                }
                dlg.close();
                return true;
            }
            return false;
        } finally {
            dlg.close();
        }
    }

    /** Local image / screenshot preview modal with confirm & cancel buttons. */
    public boolean image(String imagePath) {
        return image(imagePath, "", "", null);
    }

    public boolean image(String imagePath, String title) {
        return image(imagePath, title, "", null);
    }

    public boolean image(String imagePath, String title, String message) {
        return image(imagePath, title, message, null);
    }

    public boolean image(String imagePath, String title, String message, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            if (title != null && !title.isEmpty()) spec.put("title", title);
            else spec.put("hideHeader", true);
            spec.put("body", new JSONArray().put(new JSONObject()
                    .put("type", "image")
                    .put("path", imagePath == null ? "" : imagePath)
                    .put("caption", message == null ? "" : message)));
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "确定") : "确定";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "ok").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        return ev != null && "ok".equals(ev.optString("id", ""));
    }

    /** Auto-confirming countdown popup. Returns true on timeout or immediate confirm, false on cancel. */
    public boolean countdown(String title, String message, int seconds) {
        return countdown(title, message, seconds, null);
    }

    public boolean countdown(String title, String message, int seconds, Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        JSONObject spec = copyWindowOpts(opts);
        try {
            spec.put("title", nonEmpty(title, "即将执行"));
            JSONArray body = new JSONArray();
            if (message != null && !message.isEmpty()) {
                body.put(new JSONObject().put("type", "text").put("text", message).put("align", "center"));
            }
            body.put(new JSONObject()
                    .put("type", "countdown")
                    .put("id", "countdown")
                    .put("seconds", Math.max(1, seconds))
                    .put("close", true));
            spec.put("body", body);
            String cancelText = opts != null ? opts.optString("cancelText", "取消") : "取消";
            String okText = opts != null ? opts.optString("confirmText", "立即执行") : "立即执行";
            spec.put("footer", new JSONArray()
                    .put(new JSONObject().put("id", "cancel").put("text", cancelText).put("variant", "secondary").put("action", "close"))
                    .put(new JSONObject().put("id", "go").put("text", okText).put("variant", "primary").put("close", true)));
        } catch (Throwable ignored) {
        }
        JSONObject ev = runOneShotRaw(spec);
        if (ev == null) return false;
        return "timeout".equals(ev.optString("type", "")) || "go".equals(ev.optString("id", ""));
    }

    // =========================================================================
    // Internal Helpers
    // =========================================================================

    private JSONObject runOneShotRaw(JSONObject spec) {
        DialogSession dlg = open(spec);
        try {
            while (dlg.isOpen()) {
                JSONObject ev = dlg.waitEventRaw(30L * 60L * 1000L);
                if (ev == null) return null;
                String t = ev.optString("type", "");
                if ("change".equals(t)) continue;
                dlg.close();
                return ev;
            }
            return null;
        } finally {
            dlg.close();
        }
    }

    private static JSONObject copyWindowOpts(JSONObject opts) {
        JSONObject spec = new JSONObject();
        if (opts == null) return spec;
        copyIfPresent(opts, spec, "position", "width", "maxHeight", "dim",
                "cancelOnTouchOutside", "cancelOnBack", "cancelable",
                "theme", "radius", "bgColor", "animation",
                "excludeFromScreenshot", "hideInScreenshot", "skipScreenshot", "secure");
        return spec;
    }

    private static void copyIfPresent(JSONObject src, JSONObject dst, String... keys) {
        if (src == null || dst == null) return;
        for (String k : keys) {
            if (src.has(k)) {
                try {
                    dst.put(k, src.opt(k));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String nonEmpty(String s, String fallback) {
        return (s == null || s.trim().isEmpty()) ? fallback : s;
    }
}
