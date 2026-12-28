package com.lilinnan.shortcutx.dialog;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.DatePicker;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.TimePicker;

import com.lilinnan.shortcutx.R;
import com.lilinnan.shortcutx.ui.OverlayDialogViews;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Declarative component-tree renderer for the ShortcutX dialog engine.
 *
 * <p>Supports free nesting and mixing of layout containers ({@code column}, {@code row},
 * {@code card}, {@code grid}, {@code tabs}, {@code collapsible}), rich display components
 * ({@code text}, {@code header}, {@code divider}, {@code banner}, {@code status}, {@code kv},
 * {@code tags}, {@code image}, {@code progress}, {@code spinner}, {@code countdown}), and
 * interactive/form controls ({@code list}, {@code item}, {@code button}, {@code input},
 * {@code switch}, {@code slider}, {@code select}, {@code multi}, {@code date}, {@code time},
 * {@code datetime}, {@code color}, {@code rating}, {@code search}).</p>
 *
 * <p>Every component with an {@code id}/{@code key} registers a {@link ComponentBinding}
 * supporting live value reads, writes, validation, and zero-flicker incremental {@code patch()}.</p>
 */
public final class DialogRenderer {

    public interface EventSink {
        void onEvent(String type, String id, Object value, String source, boolean autoClose);
        void onPushSubPage(DialogSpec.PageSpec subPage);
        void onTitleSuffix(String suffix);
        void onToast(String message);
        void onCopyText(String text);
    }

    private static final class RenderCtx {
        final boolean inGroup;      // inside unpadded card or list (no individual outer border)
        final boolean inPaddedCard; // inside padded card (avoid double card border)
        final boolean paddedParent; // parent container has horizontal content padding
        final String listId;        // fallback id from enclosing list
        final boolean autoPush;     // whether item.children auto-pushes a subpage on click

        RenderCtx(boolean inGroup, boolean inPaddedCard, boolean paddedParent, String listId) {
            this(inGroup, inPaddedCard, paddedParent, listId, true);
        }

        RenderCtx(boolean inGroup, boolean inPaddedCard, boolean paddedParent, String listId, boolean autoPush) {
            this.inGroup = inGroup;
            this.inPaddedCard = inPaddedCard;
            this.paddedParent = paddedParent;
            this.listId = listId == null ? "" : listId;
            this.autoPush = autoPush;
        }
    }

    public static abstract class ComponentBinding {
        public final View rootView;
        public final boolean isFormField;

        protected ComponentBinding(View rootView, boolean isFormField) {
            this.rootView = rootView;
            this.isFormField = isFormField;
        }

        public Object readValue() {
            return null;
        }

        public void writeValue(Object value) {
        }

        /** Returns an error message if invalid, or null if valid. */
        public String validate() {
            return null;
        }

        public void patch(JSONObject props) {
            if (props != null && props.has("visible") && rootView != null) {
                rootView.setVisibility(props.optBoolean("visible", true) ? View.VISIBLE : View.GONE);
            }
        }
    }

    public interface FilterableList {
        void applyFilter(String query);
    }

    public static final class RenderedPage {
        public final LinearLayout bodyRoot;
        public final Map<String, ComponentBinding> bindings = new LinkedHashMap<>();
        public final Map<String, FilterableList> filterTargets = new LinkedHashMap<>();
        public final List<Runnable> disposers = new ArrayList<>();
        public EditText focusInput;

        RenderedPage(LinearLayout bodyRoot) {
            this.bodyRoot = bodyRoot;
        }

        public JSONObject collectValues() {
            JSONObject out = new JSONObject();
            for (Map.Entry<String, ComponentBinding> e : bindings.entrySet()) {
                ComponentBinding b = e.getValue();
                if (!b.isFormField) continue;
                try {
                    Object v = b.readValue();
                    out.put(e.getKey(), v == null ? JSONObject.NULL : v);
                } catch (Throwable ignored) {
                }
            }
            return out;
        }

        /** Validates all form bindings on this page. Returns first error string, or null if all valid. */
        public String validateAll() {
            String firstErr = null;
            for (ComponentBinding b : bindings.values()) {
                if (!b.isFormField) continue;
                String err = b.validate();
                if (err != null && firstErr == null) firstErr = err;
            }
            return firstErr;
        }

        public void dispose() {
            for (Runnable r : disposers) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            }
            disposers.clear();
        }
    }

    private final Context mCtx;
    private final boolean mLight;
    private final EventSink mSink;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    public DialogRenderer(Context context, boolean light, EventSink sink) {
        this.mCtx = context;
        this.mLight = light;
        this.mSink = sink;
    }

    public RenderedPage render(DialogSpec.PageSpec page) {
        LinearLayout container = new LinearLayout(mCtx);
        container.setOrientation(LinearLayout.VERTICAL);
        RenderedPage rp = new RenderedPage(container);

        boolean pureEdgeList = isPureListNodes(page.body) && !page.paddedBody;
        int padH = pureEdgeList ? 0 : (page.paddedBody ? dp(18) : 0);
        int padV = pureEdgeList ? 0 : (page.paddedBody ? dp(12) : 0);
        container.setPadding(padH, padV, padH, padV);

        RenderCtx rootCtx = new RenderCtx(false, false, page.paddedBody && !pureEdgeList, "");
        boolean prevListLike = false;
        for (int i = 0; i < page.body.size(); i++) {
            JSONObject node = page.body.get(i);
            String type = normalizeType(node);
            boolean listLike = "item".equals(type) || "switch".equals(type);
            if (i > 0) {
                if (listLike && prevListLike && !page.paddedBody) {
                    container.addView(DialogStyle.makeInsetHairline(mCtx, mLight));
                } else if (!"divider".equals(type)) {
                    addSpace(container, page.paddedBody ? 10 : 0);
                }
            }
            View child = renderNode(node, rp, false, rootCtx);
            if (child != null) {
                applyCommonLayout(child, node, false);
                container.addView(child);
            }
            prevListLike = listLike;
        }
        return rp;
    }

    private boolean isPureListNodes(List<JSONObject> nodes) {
        if (nodes == null || nodes.isEmpty()) return false;
        for (JSONObject n : nodes) {
            String t = normalizeType(n);
            if (!"item".equals(t) && !"header".equals(t) && !"divider".equals(t) && !"switch".equals(t)) {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // Dispatcher
    // =========================================================================

    private View renderNode(JSONObject node, RenderedPage rp, boolean inRow) {
        return renderNode(node, rp, inRow, new RenderCtx(false, false, true, ""));
    }

    private View renderNode(JSONObject node, RenderedPage rp, boolean inRow, RenderCtx rctx) {
        if (node == null) return null;
        String type = normalizeType(node);
        View v;
        switch (type) {
            // Layouts
            case "column":
                v = renderColumn(node, rp, rctx);
                break;
            case "row":
                v = renderRow(node, rp, rctx);
                break;
            case "card":
                v = renderCard(node, rp);
                break;
            case "grid":
                v = renderGrid(node, rp, rctx);
                break;
            case "tabs":
                v = renderTabs(node, rp);
                break;
            case "collapsible":
                v = renderCollapsible(node, rp);
                break;
            // Display & Media
            case "text":
                v = renderText(node, rp);
                break;
            case "header":
                v = renderHeader(node, rp);
                break;
            case "divider":
                v = renderDivider(node);
                break;
            case "banner":
                v = renderBanner(node, rp);
                break;
            case "status":
                v = renderStatus(node, rp);
                break;
            case "kv":
                v = renderKv(node, rp);
                break;
            case "tags":
                v = renderTags(node, rp);
                break;
            case "image":
                v = renderImage(node, rp);
                break;
            case "progress":
                v = renderProgress(node, rp);
                break;
            case "spinner":
                v = renderSpinner(node, rp);
                break;
            case "countdown":
                v = renderCountdown(node, rp);
                break;
            // Interactive & Form Controls
            case "list":
                v = renderList(node, rp, rctx);
                break;
            case "item":
                v = renderItem(node, rp, rctx);
                break;
            case "button":
                v = renderButton(node, rp);
                break;
            case "input":
                v = renderInput(node, rp, null);
                break;
            case "password":
                v = renderInput(node, rp, "password");
                break;
            case "number":
                v = renderInput(node, rp, "number");
                break;
            case "decimal":
                v = renderInput(node, rp, "decimal");
                break;
            case "textarea":
                v = renderInput(node, rp, "multiline");
                break;
            case "switch":
                v = renderSwitch(node, rp, rctx);
                break;
            case "slider":
                v = renderSlider(node, rp);
                break;
            case "select":
                v = renderSelect(node, rp);
                break;
            case "multi":
                v = renderMulti(node, rp);
                break;
            case "date":
                v = renderDateTime(node, rp, "date");
                break;
            case "time":
                v = renderDateTime(node, rp, "time");
                break;
            case "datetime":
                v = renderDateTime(node, rp, "datetime");
                break;
            case "color":
                v = renderColor(node, rp);
                break;
            case "rating":
                v = renderRating(node, rp);
                break;
            case "search":
                v = renderSearch(node, rp);
                break;
            default:
                v = renderText(node, rp);
                break;
        }
        if (v != null && node.has("visible") && !node.optBoolean("visible", true)) {
            v.setVisibility(View.GONE);
        }
        return v;
    }

    private String normalizeType(JSONObject node) {
        String raw = node.optString("type", "").trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) {
            if (node.has("children") && !node.has("title")) return "column";
            if (node.has("title")) return "item";
            return "text";
        }
        switch (raw) {
            case "vbox":
            case "col":
                return "column";
            case "hbox":
                return "row";
            case "group":
            case "section":
                return "header";
            case "separator":
            case "line":
            case "spacer":
            case "space":
                return "divider";
            case "alert":
            case "callout":
            case "notice":
                return "banner";
            case "result":
                return "status";
            case "stat":
            case "stats":
            case "metrics":
            case "info":
                return "kv";
            case "badge":
            case "badges":
            case "chips":
                return "tags";
            case "img":
            case "photo":
            case "preview":
                return "image";
            case "loading":
            case "loader":
                return "spinner";
            case "btn":
                return "button";
            case "pwd":
                return "password";
            case "int":
            case "integer":
                return "number";
            case "float":
            case "double":
                return "decimal";
            case "toggle":
            case "bool":
            case "boolean":
                return "switch";
            case "range":
            case "seekbar":
                return "slider";
            case "radio":
            case "single":
            case "choice":
                return "select";
            case "checkbox":
            case "multiselect":
            case "checks":
                return "multi";
            case "date_time":
                return "datetime";
            case "colour":
                return "color";
            case "rate":
            case "star":
                return "rating";
            case "accordion":
            case "expand":
                return "collapsible";
            case "segment":
            case "segmented":
                return "tabs";
            default:
                return raw;
        }
    }

    // =========================================================================
    // 1. Layout Containers: column, row, card, grid, tabs, collapsible
    // =========================================================================

    private View renderColumn(JSONObject node, RenderedPage rp, RenderCtx rctx) {
        LinearLayout col = new LinearLayout(mCtx);
        col.setOrientation(LinearLayout.VERTICAL);
        applyBoxDecoration(col, node, 0, 12);
        int gap = node.optInt("gap", 8);
        JSONArray children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                JSONObject childNode = DialogSpec.PageSpec.normalizeNode(children.opt(i));
                if (childNode == null) continue;
                if (i > 0 && gap > 0) addSpace(col, gap);
                View child = renderNode(childNode, rp, false, rctx);
                if (child != null) {
                    applyCommonLayout(child, childNode, false);
                    col.addView(child);
                }
            }
        }
        registerSimpleBinding(node, col, rp);
        return col;
    }

    private View renderRow(JSONObject node, RenderedPage rp, RenderCtx rctx) {
        LinearLayout row = new LinearLayout(mCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(DialogStyle.parseAlign(node.optString("align", ""), Gravity.CENTER_VERTICAL));
        applyBoxDecoration(row, node, 0, 12);
        int gap = node.optInt("gap", 8);
        JSONArray children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                JSONObject childNode = DialogSpec.PageSpec.normalizeNode(children.opt(i));
                if (childNode == null) continue;
                View child = renderNode(childNode, rp, true, rctx);
                if (child == null) continue;
                double w = childNode.optDouble("weight", 1.0);
                int fixedW = childNode.optInt("width", -1);
                LinearLayout.LayoutParams lp;
                if (fixedW > 0) {
                    lp = new LinearLayout.LayoutParams(dp(fixedW), ViewGroup.LayoutParams.WRAP_CONTENT);
                } else if (childNode.has("weight") && w <= 0) {
                    lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                } else {
                    lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, (float) Math.max(0.1, w));
                }
                if (i > 0 && gap > 0) lp.leftMargin = dp(gap);
                row.addView(child, lp);
            }
        }
        registerSimpleBinding(node, row, rp);
        return row;
    }

    private View renderCard(JSONObject node, RenderedPage rp) {
        LinearLayout outer = new LinearLayout(mCtx);
        outer.setOrientation(LinearLayout.VERTICAL);

        String cardTitle = node.optString("title", "");
        if (!cardTitle.isEmpty()) {
            TextView hdr = new TextView(mCtx);
            hdr.setText(UiKit.parseRichText(cardTitle));
            hdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            hdr.setTypeface(Typeface.DEFAULT_BOLD);
            hdr.setTextColor(ThemeManager.textMuted(mLight));
            hdr.setPadding(dp(4), 0, dp(4), dp(6));
            outer.addView(hdr);
        }

        LinearLayout card = new LinearLayout(mCtx);
        card.setOrientation(LinearLayout.VERTICAL);
        int radius = node.optInt("radius", 14);
        int bg = DialogStyle.parseColor(node.optString("bg", ""), mLight, DialogStyle.subCardBg(mLight));
        int stroke = DialogStyle.parseColor(node.optString("borderColor", ""), mLight, ThemeManager.divider(mLight));
        card.setBackground(DialogStyle.roundedBox(mCtx, bg, stroke, radius));
        UiKit.applyRoundedOutline(card, dp(radius));

        JSONArray children = node.optJSONArray("children");
        if (children == null) children = node.optJSONArray("items");
        List<JSONObject> childList = new ArrayList<>();
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                JSONObject cn = DialogSpec.PageSpec.normalizeNode(children.opt(i));
                if (cn != null) childList.add(cn);
            }
        }
        boolean listCard = !node.has("padded") && isPureListNodes(childList);
        boolean padded = node.has("padded") ? node.optBoolean("padded", true) : !listCard;
        if (padded) {
            int p = node.optInt("padding", 14);
            card.setPadding(dp(p), dp(p), dp(p), dp(p));
        }

        RenderCtx childCtx = listCard
                ? new RenderCtx(true, false, false, "")
                : new RenderCtx(false, true, true, "");
        int gap = node.optInt("gap", padded ? 8 : 0);
        boolean prevDecorative = true;
        for (int i = 0; i < childList.size(); i++) {
            JSONObject cn = childList.get(i);
            String ctype = normalizeType(cn);
            boolean decorative = "header".equals(ctype) || "divider".equals(ctype);
            if (i > 0) {
                if (listCard) {
                    if (!decorative && !prevDecorative) {
                        card.addView(DialogStyle.makeInsetHairline(mCtx, mLight));
                    }
                } else if (gap > 0) {
                    addSpace(card, gap);
                }
            }
            View child = renderNode(cn, rp, false, childCtx);
            if (child != null) {
                if (listCard && "header".equals(ctype)) {
                    child.setPadding(dp(16), dp(10), dp(14), dp(4));
                }
                applyCommonLayout(child, cn, false);
                card.addView(child);
            }
            prevDecorative = decorative;
        }
        outer.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        registerSimpleBinding(node, outer, rp);
        return outer;
    }

    private View renderGrid(JSONObject node, RenderedPage rp, RenderCtx rctx) {
        int cols = Math.max(1, Math.min(6, node.optInt("columns", 2)));
        int gap = node.optInt("gap", 8);
        LinearLayout grid = new LinearLayout(mCtx);
        grid.setOrientation(LinearLayout.VERTICAL);

        JSONArray children = node.optJSONArray("children");
        if (children == null) children = node.optJSONArray("items");
        if (children != null) {
            LinearLayout currentRow = null;
            int colIdx = 0;
            for (int i = 0; i < children.length(); i++) {
                JSONObject cn = DialogSpec.PageSpec.normalizeNode(children.opt(i));
                if (cn == null) continue;
                if (colIdx % cols == 0) {
                    currentRow = new LinearLayout(mCtx);
                    currentRow.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (colIdx > 0) rlp.topMargin = dp(gap);
                    grid.addView(currentRow, rlp);
                }
                View child = renderNode(cn, rp, true, rctx);
                if (child != null && currentRow != null) {
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (colIdx % cols > 0) clp.leftMargin = dp(gap);
                    currentRow.addView(child, clp);
                }
                colIdx++;
            }
            // Pad incomplete final row for even widths
            if (currentRow != null && colIdx % cols != 0) {
                int rem = cols - (colIdx % cols);
                for (int r = 0; r < rem; r++) {
                    View spacer = new View(mCtx);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, 1, 1f);
                    slp.leftMargin = dp(gap);
                    currentRow.addView(spacer, slp);
                }
            }
        }
        registerSimpleBinding(node, grid, rp);
        return grid;
    }

    private View renderTabs(JSONObject node, RenderedPage rp) {
        final String id = nodeId(node);
        final List<String> labels = new ArrayList<>();
        final List<String> values = new ArrayList<>();
        JSONArray items = node.optJSONArray("items");
        if (items == null) items = node.optJSONArray("options");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                Object el = items.opt(i);
                if (el instanceof JSONObject) {
                    JSONObject o = (JSONObject) el;
                    String lbl = DialogStyle.firstNonEmpty(o.optString("label", ""), o.optString("title", ""), o.optString("text", ""));
                    String val = DialogStyle.firstNonEmpty(o.optString("value", ""), lbl);
                    labels.add(lbl);
                    values.add(val);
                } else if (el != null) {
                    String s = String.valueOf(el);
                    labels.add(s);
                    values.add(s);
                }
            }
        }
        final String[] selected = {DialogStyle.firstNonEmpty(
                node.optString("value", ""), node.optString("defaultValue", ""),
                values.isEmpty() ? "" : values.get(0))};
        final boolean fireChange = !node.has("onChange") || node.optBoolean("onChange", true);

        LinearLayout track = new LinearLayout(mCtx);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setPadding(dp(3), dp(3), dp(3), dp(3));
        track.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), 0, 12));

        final List<TextView> tabViews = new ArrayList<>();
        final Runnable refresh = () -> {
            for (int i = 0; i < tabViews.size(); i++) {
                boolean active = values.get(i).equals(selected[0]);
                TextView tv = tabViews.get(i);
                tv.setTextColor(active ? ThemeManager.textPrimary(mLight) : ThemeManager.textMuted(mLight));
                tv.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
                if (active) {
                    tv.setBackground(DialogStyle.roundedBox(mCtx,
                            mLight ? 0xFFFFFFFF : 0x33FFFFFF,
                            mLight ? 0x10000000 : 0x1AFFFFFF, 9));
                } else {
                    tv.setBackground(null);
                }
            }
        };

        for (int i = 0; i < labels.size(); i++) {
            final int idx = i;
            TextView tv = new TextView(mCtx);
            tv.setText(UiKit.parseRichText(labels.get(i)));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setGravity(Gravity.CENTER);
            tv.setMaxLines(1);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setPadding(dp(8), dp(8), dp(8), dp(8));
            tv.setOnClickListener(v -> {
                String next = values.get(idx);
                if (next.equals(selected[0])) return;
                selected[0] = next;
                refresh.run();
                if (fireChange) {
                    mSink.onEvent("change", id, next, "tabs", false);
                }
            });
            tabViews.add(tv);
            track.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        refresh.run();

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(track, true) {
                @Override public Object readValue() { return selected[0]; }
                @Override public void writeValue(Object value) {
                    selected[0] = value == null ? "" : String.valueOf(value);
                    refresh.run();
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("value")) writeValue(props.opt("value"));
                }
            });
        }
        return track;
    }

    private View renderCollapsible(JSONObject node, RenderedPage rp) {
        final boolean[] expanded = {node.optBoolean("expanded", false)};
        LinearLayout card = new LinearLayout(mCtx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 12));
        UiKit.applyRoundedOutline(card, dp(12));

        LinearLayout header = new LinearLayout(mCtx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(12), dp(14), dp(12));
        UiKit.applyPressEffect(header, mLight);

        TextView titleTv = new TextView(mCtx);
        titleTv.setText(UiKit.parseRichText(node.optString("title", "展开详情")));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(ThemeManager.textPrimary(mLight));
        header.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView arrow = new TextView(mCtx);
        arrow.setText(expanded[0] ? "▾" : "▸");
        arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        arrow.setTextColor(ThemeManager.textMuted(mLight));
        header.addView(arrow);
        card.addView(header);

        final LinearLayout content = new LinearLayout(mCtx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(14), 0, dp(14), dp(12));
        content.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);

        JSONArray children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                JSONObject cn = DialogSpec.PageSpec.normalizeNode(children.opt(i));
                if (cn == null) continue;
                if (i > 0) addSpace(content, 8);
                View cv = renderNode(cn, rp, false);
                if (cv != null) {
                    applyCommonLayout(cv, cn, false);
                    content.addView(cv);
                }
            }
        }
        card.addView(content);

        header.setOnClickListener(v -> {
            expanded[0] = !expanded[0];
            arrow.setText(expanded[0] ? "▾" : "▸");
            content.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
        });

        String id = nodeId(node);
        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(card, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("expanded")) {
                        expanded[0] = props.optBoolean("expanded", false);
                        arrow.setText(expanded[0] ? "▾" : "▸");
                        content.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
                    }
                    if (props.has("title")) titleTv.setText(UiKit.parseRichText(props.optString("title", "")));
                }
            });
        }
        return card;
    }

    // =========================================================================
    // 2. Display & Media: text, header, divider, banner, status, kv, tags, image, progress, spinner, countdown
    // =========================================================================

    private View renderText(JSONObject node, RenderedPage rp) {
        final TextView tv = new TextView(mCtx);
        String txt = DialogStyle.firstNonEmpty(node.optString("text", ""), node.optString("title", ""));
        tv.setText(UiKit.parseRichText(txt));
        tv.setLineSpacing(dp(3), 1f);
        DialogStyle.applyTextProps(tv, node, mLight, ThemeManager.textSecondary(mLight), 14f, false);
        if (node.optBoolean("selectable", false)) tv.setTextIsSelectable(true);
        int maxLines = node.optInt("maxLines", 0);
        if (maxLines > 0) {
            tv.setMaxLines(maxLines);
            tv.setEllipsize(TextUtils.TruncateAt.END);
        }
        applyBoxDecoration(tv, node, 0, 10);

        View wrapper = tv;
        if (node.optBoolean("copyable", false)) {
            LinearLayout box = new LinearLayout(mCtx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.addView(tv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView copyLink = new TextView(mCtx);
            copyLink.setText("复制内容");
            copyLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            copyLink.setTextColor(ThemeManager.accent(mLight));
            copyLink.setGravity(Gravity.END);
            copyLink.setPadding(0, dp(6), dp(2), 0);
            copyLink.setOnClickListener(v -> mSink.onCopyText(tv.getText().toString()));
            box.addView(copyLink);
            wrapper = box;
        }

        String id = nodeId(node);
        if (!id.isEmpty()) {
            final View finalWrap = wrapper;
            rp.bindings.put(id, new ComponentBinding(finalWrap, false) {
                @Override public Object readValue() { return tv.getText().toString(); }
                @Override public void writeValue(Object value) {
                    tv.setText(UiKit.parseRichText(value == null ? "" : String.valueOf(value)));
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("text")) tv.setText(UiKit.parseRichText(props.optString("text", "")));
                    if (props.has("color") || props.has("textColor") || props.has("bold") || props.has("size")) {
                        DialogStyle.applyTextProps(tv, props, mLight, tv.getCurrentTextColor(), 14f, false);
                    }
                }
            });
        }
        return wrapper;
    }

    private View renderHeader(JSONObject node, RenderedPage rp) {
        LinearLayout row = new LinearLayout(mCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(6), dp(2), dp(2));

        TextView left = new TextView(mCtx);
        String txt = DialogStyle.firstNonEmpty(node.optString("text", ""), node.optString("title", ""));
        left.setText(UiKit.parseRichText(txt));
        left.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        left.setTypeface(Typeface.DEFAULT_BOLD);
        left.setTextColor(DialogStyle.parseColor(node.optString("color", ""), mLight, ThemeManager.textMuted(mLight)));
        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String rightTxt = node.optString("right", "");
        if (!rightTxt.isEmpty()) {
            TextView right = new TextView(mCtx);
            right.setText(UiKit.parseRichText(rightTxt));
            right.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            right.setTextColor(DialogStyle.parseColor(node.optString("rightColor", ""), mLight, ThemeManager.textMuted(mLight)));
            row.addView(right);
        }
        registerSimpleBinding(node, row, rp);
        return row;
    }

    private View renderDivider(JSONObject node) {
        String style = node.optString("style", "line").trim().toLowerCase(Locale.ROOT);
        View v = new View(mCtx);
        if ("space".equals(style) || "spacer".equals(style)) {
            int h = Math.max(1, node.optInt("height", 10));
            v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h)));
            return v;
        }
        int color = DialogStyle.parseColor(node.optString("color", ""), mLight, ThemeManager.divider(mLight));
        v.setBackgroundColor(color);
        int h = node.has("height") ? dp(Math.max(1, node.optInt("height", 1))) : 1;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h);
        if ("inset".equals(style)) lp.leftMargin = dp(16);
        v.setLayoutParams(lp);
        return v;
    }

    private View renderBanner(JSONObject node, RenderedPage rp) {
        String status = node.optString("status", "info");
        int accent = DialogStyle.statusColor(status);
        int bg = DialogStyle.statusSoftBg(status, mLight);

        LinearLayout box = new LinearLayout(mCtx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(11), dp(14), dp(11));
        box.setBackground(DialogStyle.roundedBox(mCtx, bg, (accent & 0x00FFFFFF) | 0x44000000, 12));

        String title = node.optString("title", "");
        String text = DialogStyle.firstNonEmpty(node.optString("text", ""), node.optString("message", ""));
        final TextView titleTv = new TextView(mCtx);
        if (!title.isEmpty()) {
            titleTv.setText(UiKit.parseRichText(title));
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setTextColor(accent);
            box.addView(titleTv);
        }
        final TextView bodyTv = new TextView(mCtx);
        if (!text.isEmpty()) {
            bodyTv.setText(UiKit.parseRichText(text));
            bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            bodyTv.setTextColor(ThemeManager.textPrimary(mLight));
            bodyTv.setLineSpacing(dp(2), 1f);
            if (!title.isEmpty()) bodyTv.setPadding(0, dp(3), 0, 0);
            box.addView(bodyTv);
        }

        String id = nodeId(node);
        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(box, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("title")) titleTv.setText(UiKit.parseRichText(props.optString("title", "")));
                    if (props.has("text")) bodyTv.setText(UiKit.parseRichText(props.optString("text", "")));
                    if (props.has("status")) {
                        String st = props.optString("status", "info");
                        int ac = DialogStyle.statusColor(st);
                        box.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.statusSoftBg(st, mLight),
                                (ac & 0x00FFFFFF) | 0x44000000, 12));
                        titleTv.setTextColor(ac);
                    }
                }
            });
        }
        return box;
    }

    private View renderStatus(JSONObject node, RenderedPage rp) {
        String status = node.optString("status", "success");
        LinearLayout body = new LinearLayout(mCtx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(dp(8), dp(12), dp(8), dp(8));

        OverlayDialogViews.StatusGlyphView glyph = new OverlayDialogViews.StatusGlyphView(mCtx, status);
        body.addView(glyph, new LinearLayout.LayoutParams(dp(50), dp(50)));

        final TextView titleTv = new TextView(mCtx);
        String title = node.optString("title", "");
        titleTv.setText(UiKit.parseRichText(title));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(ThemeManager.textPrimary(mLight));
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, dp(14), 0, 0);
        titleTv.setVisibility(title.isEmpty() ? View.GONE : View.VISIBLE);
        body.addView(titleTv);

        final TextView subTv = new TextView(mCtx);
        String sub = DialogStyle.firstNonEmpty(node.optString("subtitle", ""), node.optString("text", ""), node.optString("message", ""));
        subTv.setText(UiKit.parseRichText(sub));
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subTv.setTextColor(ThemeManager.textSecondary(mLight));
        subTv.setGravity(Gravity.CENTER);
        subTv.setLineSpacing(dp(2), 1f);
        subTv.setPadding(0, dp(6), 0, 0);
        subTv.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
        body.addView(subTv);

        String id = nodeId(node);
        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(body, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("title")) {
                        String t = props.optString("title", "");
                        titleTv.setText(UiKit.parseRichText(t));
                        titleTv.setVisibility(t.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                    if (props.has("subtitle") || props.has("text")) {
                        String s = DialogStyle.firstNonEmpty(props.optString("subtitle", ""), props.optString("text", ""));
                        subTv.setText(UiKit.parseRichText(s));
                        subTv.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                }
            });
        }
        return body;
    }

    private View renderKv(JSONObject node, RenderedPage rp) {
        JSONArray items = node.optJSONArray("items");
        if (items == null) {
            items = new JSONArray();
            items.put(node);
        }
        String layout = node.optString("layout", "list").trim().toLowerCase(Locale.ROOT);
        LinearLayout container = new LinearLayout(mCtx);
        container.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 12));
        container.setPadding(dp(14), dp(10), dp(14), dp(10));

        if ("row".equals(layout) || "grid".equals(layout)) {
            container.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                LinearLayout col = new LinearLayout(mCtx);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setGravity(Gravity.CENTER);

                TextView valTv = new TextView(mCtx);
                valTv.setText(UiKit.parseRichText(it.optString("value", "")));
                valTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                valTv.setTypeface(Typeface.DEFAULT_BOLD);
                valTv.setTextColor(DialogStyle.parseColor(it.optString("color", ""), mLight, ThemeManager.textPrimary(mLight)));
                valTv.setGravity(Gravity.CENTER);
                col.addView(valTv);

                TextView lblTv = new TextView(mCtx);
                lblTv.setText(UiKit.parseRichText(DialogStyle.firstNonEmpty(it.optString("label", ""), it.optString("title", ""))));
                lblTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                lblTv.setTextColor(ThemeManager.textMuted(mLight));
                lblTv.setGravity(Gravity.CENTER);
                lblTv.setPadding(0, dp(3), 0, 0);
                col.addView(lblTv);

                container.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
        } else {
            container.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                LinearLayout row = new LinearLayout(mCtx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(i == 0 ? 2 : 6), 0, dp(2));

                TextView lbl = new TextView(mCtx);
                lbl.setText(UiKit.parseRichText(DialogStyle.firstNonEmpty(it.optString("label", ""), it.optString("title", ""))));
                lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                lbl.setTextColor(ThemeManager.textSecondary(mLight));
                row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView val = new TextView(mCtx);
                val.setText(UiKit.parseRichText(it.optString("value", "")));
                val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                val.setTypeface(Typeface.DEFAULT, it.optBoolean("bold", false) ? Typeface.BOLD : Typeface.NORMAL);
                val.setTextColor(DialogStyle.parseColor(it.optString("color", ""), mLight, ThemeManager.textPrimary(mLight)));
                val.setGravity(Gravity.END);
                row.addView(val);
                container.addView(row);
            }
        }
        registerSimpleBinding(node, container, rp);
        return container;
    }

    private View renderTags(JSONObject node, RenderedPage rp) {
        FlowWrapLayout flow = new FlowWrapLayout(mCtx, dp(8), dp(8));
        JSONArray items = node.optJSONArray("items");
        if (items == null) items = node.optJSONArray("options");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                Object el = items.opt(i);
                String text;
                String id = "";
                String bgStr = "";
                String fgStr = "";
                boolean clickable = false;
                if (el instanceof JSONObject) {
                    JSONObject o = (JSONObject) el;
                    text = DialogStyle.firstNonEmpty(o.optString("text", ""), o.optString("label", ""), o.optString("title", ""));
                    id = DialogStyle.firstNonEmpty(o.optString("id", ""), o.optString("value", ""));
                    bgStr = o.optString("bg", "");
                    fgStr = o.optString("color", "");
                    clickable = o.optBoolean("clickable", !id.isEmpty());
                } else {
                    text = String.valueOf(el);
                }
                int bg = DialogStyle.parseColor(bgStr, mLight, ThemeManager.subtleFill(mLight));
                int fg = DialogStyle.parseColor(fgStr, mLight, ThemeManager.textPrimary(mLight));
                TextView chip = new TextView(mCtx);
                chip.setText(UiKit.parseRichText(text));
                chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                chip.setTextColor(fg);
                chip.setPadding(dp(11), dp(5), dp(11), dp(5));
                GradientDrawable pillBg = UiKit.pill(mCtx, bg, 0);
                if (clickable) {
                    final String tagId = id.isEmpty() ? text : id;
                    UiKit.applyPressEffect(chip, pillBg, mLight, 999);
                    chip.setOnClickListener(v -> mSink.onEvent("click", tagId, text, "tag", false));
                } else {
                    chip.setBackground(pillBg);
                }
                flow.addView(chip);
            }
        }
        registerSimpleBinding(node, flow, rp);
        return flow;
    }

    private View renderImage(JSONObject node, RenderedPage rp) {
        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        final ImageView iv = new ImageView(mCtx);
        int radius = node.optInt("radius", 12);
        iv.setAdjustViewBounds(true);
        String fit = node.optString("fit", "contain").trim().toLowerCase(Locale.ROOT);
        iv.setScaleType("cover".equals(fit) ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        int maxH = node.has("maxHeight")
                ? dp(node.optInt("maxHeight", 320))
                : (int) (mCtx.getResources().getDisplayMetrics().heightPixels * 0.45f);
        iv.setMaxHeight(maxH);
        UiKit.applyRoundedOutline(iv, dp(radius));

        final TextView errTv = new TextView(mCtx);
        errTv.setText("无法加载图片");
        errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        errTv.setTextColor(ThemeManager.textMuted(mLight));
        errTv.setGravity(Gravity.CENTER);
        errTv.setPadding(0, dp(24), 0, dp(24));

        String path = DialogStyle.firstNonEmpty(node.optString("path", ""), node.optString("src", ""), node.optString("imagePath", ""));
        String b64 = node.optString("base64", "");
        Bitmap bmp = decodeBitmapSafe(path, b64);
        int fixedH = node.optInt("height", 0);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                fixedH > 0 ? dp(fixedH) : ViewGroup.LayoutParams.WRAP_CONTENT);
        if (bmp != null) {
            iv.setImageBitmap(bmp);
            errTv.setVisibility(View.GONE);
        } else {
            iv.setVisibility(View.GONE);
        }
        wrap.addView(iv, ivLp);
        wrap.addView(errTv);

        final TextView captionTv = new TextView(mCtx);
        String caption = DialogStyle.firstNonEmpty(node.optString("caption", ""), node.optString("subtitle", ""));
        captionTv.setText(UiKit.parseRichText(caption));
        captionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        captionTv.setTextColor(ThemeManager.textMuted(mLight));
        captionTv.setGravity(Gravity.CENTER);
        captionTv.setPadding(0, dp(6), 0, 0);
        captionTv.setVisibility(caption.isEmpty() ? View.GONE : View.VISIBLE);
        wrap.addView(captionTv);

        final String id = nodeId(node);
        if (node.optBoolean("clickable", false) && !id.isEmpty()) {
            iv.setOnClickListener(v -> mSink.onEvent("click", id, path, "image", false));
        }

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(wrap, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("path") || props.has("src") || props.has("base64")) {
                        String p = DialogStyle.firstNonEmpty(props.optString("path", ""), props.optString("src", ""));
                        String b = props.optString("base64", "");
                        Bitmap next = decodeBitmapSafe(p, b);
                        if (next != null) {
                            iv.setImageBitmap(next);
                            iv.setVisibility(View.VISIBLE);
                            errTv.setVisibility(View.GONE);
                        } else {
                            iv.setVisibility(View.GONE);
                            errTv.setVisibility(View.VISIBLE);
                        }
                    }
                    if (props.has("caption")) {
                        String c = props.optString("caption", "");
                        captionTv.setText(UiKit.parseRichText(c));
                        captionTv.setVisibility(c.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                }
            });
        }
        return wrap;
    }

    private View renderProgress(JSONObject node, RenderedPage rp) {
        final String id = DialogStyle.firstNonEmpty(nodeId(node), "progress");
        final int[] maxRef = {Math.max(1, node.optInt("max", 100))};
        final int[] valRef = {Math.max(0, Math.min(maxRef[0], node.optInt("value", 0)))};
        final boolean showPct = !node.has("showPercent") || node.optBoolean("showPercent", true);

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout topRow = new LinearLayout(mCtx);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        final TextView labelTv = new TextView(mCtx);
        String lbl = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("text", ""));
        labelTv.setText(UiKit.parseRichText(lbl));
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        labelTv.setTextColor(ThemeManager.textSecondary(mLight));
        topRow.addView(labelTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView pctTv = new TextView(mCtx);
        pctTv.setText(Math.round(valRef[0] * 100f / maxRef[0]) + "%");
        pctTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        pctTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pctTv.setTextColor(DialogStyle.parseColor(node.optString("color", ""), mLight, ThemeManager.accent(mLight)));
        pctTv.setVisibility(showPct ? View.VISIBLE : View.GONE);
        topRow.addView(pctTv);
        wrap.addView(topRow);

        // Sleek iOS 26 capsule progress bar (replaces stock Android yellow/Holo ProgressBar)
        final int tint = DialogStyle.parseColor(node.optString("color", ""), mLight, ThemeManager.accent(mLight));
        final android.graphics.drawable.GradientDrawable trackBg = new android.graphics.drawable.GradientDrawable();
        trackBg.setCornerRadius(dp(999));
        trackBg.setColor(mLight ? 0x1E787880 : 0x36787880);

        final android.graphics.drawable.GradientDrawable fillBg = new android.graphics.drawable.GradientDrawable();
        fillBg.setCornerRadius(dp(999));
        fillBg.setColor(tint);
        final android.graphics.drawable.ClipDrawable clipFill = new android.graphics.drawable.ClipDrawable(
                fillBg, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);

        final ProgressBar bar = new ProgressBar(mCtx, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressDrawable(new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{trackBg, clipFill}));
        bar.setIndeterminate(node.optBoolean("indeterminate", false));
        bar.setIndeterminateTintList(ColorStateList.valueOf(tint));
        bar.setMax(maxRef[0]);
        bar.setProgress(valRef[0]);
        UiKit.applyCapsuleOutline(bar);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(7));
        blp.topMargin = dp(8);
        wrap.addView(bar, blp);

        rp.bindings.put(id, new ComponentBinding(wrap, false) {
            @Override public Object readValue() { return valRef[0]; }
            @Override public void writeValue(Object value) {
                if (value instanceof Number) {
                    valRef[0] = Math.max(0, Math.min(maxRef[0], ((Number) value).intValue()));
                    bar.setProgress(valRef[0]);
                    pctTv.setText(Math.round(valRef[0] * 100f / maxRef[0]) + "%");
                }
            }
            @Override public void patch(JSONObject props) {
                super.patch(props);
                if (props.has("max")) {
                    maxRef[0] = Math.max(1, props.optInt("max", maxRef[0]));
                    bar.setMax(maxRef[0]);
                }
                if (props.has("value")) {
                    valRef[0] = Math.max(0, Math.min(maxRef[0], props.optInt("value", valRef[0])));
                    bar.setProgress(valRef[0]);
                }
                if (props.has("indeterminate")) {
                    bar.setIndeterminate(props.optBoolean("indeterminate", false));
                }
                if (props.has("label") || props.has("text")) {
                    labelTv.setText(UiKit.parseRichText(
                            DialogStyle.firstNonEmpty(props.optString("label", ""), props.optString("text", ""))));
                }
                pctTv.setText(Math.round(valRef[0] * 100f / maxRef[0]) + "%");
            }
        });
        return wrap;
    }

    private View renderSpinner(JSONObject node, RenderedPage rp) {
        final String id = DialogStyle.firstNonEmpty(nodeId(node), "spinner");
        boolean inline = node.optBoolean("inline", false);

        LinearLayout box = new LinearLayout(mCtx);
        box.setOrientation(inline ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(8), dp(inline ? 8 : 18), dp(8), dp(inline ? 8 : 14));

        final OverlayDialogViews.SpinnerArcView spin = new OverlayDialogViews.SpinnerArcView(mCtx, mLight);
        int sz = dp(inline ? 22 : 42);
        box.addView(spin, new LinearLayout.LayoutParams(sz, sz));
        spin.start();
        rp.disposers.add(spin::stop);

        final TextView titleTv = new TextView(mCtx);
        String txt = DialogStyle.firstNonEmpty(node.optString("text", ""), node.optString("title", ""));
        titleTv.setText(UiKit.parseRichText(txt));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, inline ? 14 : 16);
        titleTv.setTypeface(Typeface.DEFAULT, inline ? Typeface.NORMAL : Typeface.BOLD);
        titleTv.setTextColor(ThemeManager.textPrimary(mLight));
        titleTv.setGravity(Gravity.CENTER);
        if (inline) titleTv.setPadding(dp(10), 0, 0, 0);
        else titleTv.setPadding(0, dp(14), 0, 0);
        titleTv.setVisibility(txt.isEmpty() ? View.GONE : View.VISIBLE);
        box.addView(titleTv);

        final TextView subTv = new TextView(mCtx);
        String sub = DialogStyle.firstNonEmpty(node.optString("subtext", ""), node.optString("message", ""));
        subTv.setText(UiKit.parseRichText(sub));
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subTv.setTextColor(ThemeManager.textMuted(mLight));
        subTv.setGravity(Gravity.CENTER);
        subTv.setPadding(0, dp(4), 0, 0);
        subTv.setVisibility((inline || sub.isEmpty()) ? View.GONE : View.VISIBLE);
        if (!inline) box.addView(subTv);

        rp.bindings.put(id, new ComponentBinding(box, false) {
            @Override public void patch(JSONObject props) {
                super.patch(props);
                if (props.has("text") || props.has("title")) {
                    String t = DialogStyle.firstNonEmpty(props.optString("text", ""), props.optString("title", ""));
                    titleTv.setText(UiKit.parseRichText(t));
                    titleTv.setVisibility(t.isEmpty() ? View.GONE : View.VISIBLE);
                }
                if (props.has("subtext") || props.has("message")) {
                    String s = DialogStyle.firstNonEmpty(props.optString("subtext", ""), props.optString("message", ""));
                    subTv.setText(UiKit.parseRichText(s));
                    subTv.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
                }
            }
        });
        return box;
    }

    private View renderCountdown(JSONObject node, RenderedPage rp) {
        final String id = DialogStyle.firstNonEmpty(nodeId(node), "countdown");
        final int[] left = {Math.max(1, node.optInt("seconds", 3))};
        final String fmt = node.optString("format", "{s}s");
        final boolean autoClose = node.optBoolean("close", false);

        LinearLayout box = new LinearLayout(mCtx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(0, dp(6), 0, dp(4));

        final TextView timerTv = new TextView(mCtx);
        timerTv.setText(fmt.replace("{s}", String.valueOf(left[0])));
        timerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        timerTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerTv.setTextColor(DialogStyle.parseColor(node.optString("color", ""), mLight, ThemeManager.accent(mLight)));
        timerTv.setGravity(Gravity.CENTER);
        box.addView(timerTv);

        String label = node.optString("label", "");
        if (!label.isEmpty()) {
            TextView lblTv = new TextView(mCtx);
            lblTv.setText(UiKit.parseRichText(label));
            lblTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lblTv.setTextColor(ThemeManager.textMuted(mLight));
            lblTv.setPadding(0, dp(4), 0, 0);
            box.addView(lblTv);
        }

        final boolean[] stopped = {false};
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (stopped[0]) return;
                left[0]--;
                if (left[0] <= 0) {
                    timerTv.setText(fmt.replace("{s}", "0"));
                    stopped[0] = true;
                    mSink.onEvent("timeout", id, 0, "countdown", autoClose);
                } else {
                    timerTv.setText(fmt.replace("{s}", String.valueOf(left[0])));
                    mMain.postDelayed(this, 1000);
                }
            }
        };
        mMain.postDelayed(tick, 1000);
        rp.disposers.add(() -> {
            stopped[0] = true;
            mMain.removeCallbacks(tick);
        });

        rp.bindings.put(id, new ComponentBinding(box, false) {
            @Override public Object readValue() { return left[0]; }
        });
        return box;
    }

    // =========================================================================
    // 3. Interactive & Form Controls
    // =========================================================================

    private View renderList(JSONObject node, RenderedPage rp, RenderCtx rctx) {
        final String id = nodeId(node);
        final boolean showDividers = !node.has("dividers") || node.optBoolean("dividers", true);
        final boolean asCard = node.has("card")
                ? node.optBoolean("card", false)
                : (rctx.paddedParent && !rctx.inPaddedCard && !rctx.inGroup);
        final boolean deepSearch = !node.has("deepSearch") || node.optBoolean("deepSearch", true);
        final boolean listAutoPush = !node.has("autoPush") || node.optBoolean("autoPush", true);

        final LinearLayout list = new LinearLayout(mCtx);
        list.setOrientation(LinearLayout.VERTICAL);
        if (asCard) {
            list.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 14));
            UiKit.applyRoundedOutline(list, dp(14));
        }

        final TextView emptyView = makeEmptyFilterView(node.optString("emptyText", "无匹配项"));
        final RenderCtx itemCtx = new RenderCtx(true, false, false, id, listAutoPush);
        final RenderCtx searchItemCtx = new RenderCtx(true, false, false, id, false);

        final JSONArray[] primaryItemsRef = {node.optJSONArray("items") != null
                ? node.optJSONArray("items") : node.optJSONArray("children")};
        final JSONArray[] searchItemsRef = {node.optJSONArray("searchItems")};
        final String[] activeQueryRef = {""};

        final Runnable rebuild = () -> {
            list.removeAllViews();
            String q = activeQueryRef[0] == null ? "" : activeQueryRef[0].trim().toLowerCase(Locale.ROOT);
            List<JSONObject> displayItems = new ArrayList<>();
            boolean usingSearchSource = false;

            if (q.isEmpty()) {
                collectDirectListItems(primaryItemsRef[0], displayItems);
            } else if (searchItemsRef[0] != null) {
                usingSearchSource = true;
                List<JSONObject> pool = new ArrayList<>();
                collectDirectListItems(searchItemsRef[0], pool);
                for (JSONObject item : pool) {
                    if (buildItemSearchKey(item).contains(q)) {
                        displayItems.add(item);
                    }
                }
            } else if (deepSearch && hasNestedChildren(primaryItemsRef[0])) {
                usingSearchSource = true;
                List<JSONObject> flat = new ArrayList<>();
                flattenTreeForSearch(primaryItemsRef[0], "", flat, 0);
                for (JSONObject item : flat) {
                    if (buildItemSearchKey(item).contains(q)) {
                        displayItems.add(item);
                    }
                }
            } else {
                List<JSONObject> pool = new ArrayList<>();
                collectDirectListItems(primaryItemsRef[0], pool);
                for (JSONObject item : pool) {
                    if (buildItemSearchKey(item).contains(q)) {
                        displayItems.add(item);
                    }
                }
            }

            RenderCtx rowCtx = usingSearchSource ? searchItemCtx : itemCtx;
            for (int i = 0; i < displayItems.size(); i++) {
                JSONObject itemObj = displayItems.get(i);
                if (i > 0 && showDividers) {
                    list.addView(DialogStyle.makeInsetHairline(mCtx, mLight));
                }
                View row = renderNode(itemObj, rp, false, rowCtx);
                if (row != null) {
                    list.addView(row);
                }
            }
            emptyView.setVisibility(displayItems.isEmpty() ? View.VISIBLE : View.GONE);
            list.addView(emptyView);
        };

        rebuild.run();

        if (!id.isEmpty()) {
            rp.filterTargets.put(id, query -> {
                activeQueryRef[0] = query == null ? "" : query;
                rebuild.run();
            });
            rp.bindings.put(id, new ComponentBinding(list, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    boolean changed = false;
                    if (props.has("items") || props.has("children")) {
                        primaryItemsRef[0] = props.optJSONArray("items") != null
                                ? props.optJSONArray("items") : props.optJSONArray("children");
                        changed = true;
                    }
                    if (props.has("searchItems")) {
                        searchItemsRef[0] = props.optJSONArray("searchItems");
                        changed = true;
                    }
                    if (props.has("emptyText")) {
                        emptyView.setText(props.optString("emptyText", "无匹配项"));
                    }
                    if (changed) rebuild.run();
                }
            });
        }
        return list;
    }

    private void collectDirectListItems(JSONArray raw, List<JSONObject> out) {
        if (raw == null) return;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject obj = DialogSpec.PageSpec.normalizeNode(raw.opt(i));
            if (obj == null) continue;
            if (!obj.has("type")) {
                try { obj.put("type", "item"); } catch (Throwable ignored) {}
            }
            out.add(obj);
        }
    }

    private boolean hasNestedChildren(JSONArray raw) {
        if (raw == null) return false;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject obj = raw.optJSONObject(i);
            if (obj != null) {
                JSONArray ch = obj.optJSONArray("children");
                if (ch != null && ch.length() > 0) return true;
            }
        }
        return false;
    }

    private void flattenTreeForSearch(JSONArray raw, String parentPath, List<JSONObject> out, int depth) {
        if (raw == null || depth > 12) return;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject src = DialogSpec.PageSpec.normalizeNode(raw.opt(i));
            if (src == null) continue;
            String title = DialogStyle.firstNonEmpty(src.optString("title", ""), src.optString("label", ""), src.optString("text", ""));
            JSONArray ch = src.optJSONArray("children");
            boolean hasCh = ch != null && ch.length() > 0;
            String nextPath = parentPath.isEmpty() ? title : (parentPath + " / " + title);

            // Emit leaf nodes, and also emit parent nodes that have an explicit value/id or aren't pure folder-only wrappers
            if (!hasCh || src.has("value") || !nodeId(src).isEmpty()) {
                try {
                    JSONObject copy = new JSONObject(src.toString());
                    copy.remove("children");
                    copy.remove("page");
                    if (!copy.has("type")) copy.put("type", "item");
                    if (!parentPath.isEmpty()) {
                        String origSub = copy.optString("subtitle", "");
                        copy.put("subtitle", origSub.isEmpty() ? parentPath : (parentPath + " · " + origSub));
                        String origKw = copy.optString("keywords", "");
                        copy.put("keywords", origKw.isEmpty() ? parentPath : (origKw + " " + parentPath));
                    }
                    if (!hasCh) copy.put("chevron", false);
                    out.add(copy);
                } catch (Throwable ignored) {
                }
            }
            if (hasCh) {
                flattenTreeForSearch(ch, nextPath, out, depth + 1);
            }
        }
    }

    private String buildItemSearchKey(JSONObject item) {
        if (item == null) return "";
        return (item.optString("title", "") + " "
                + item.optString("label", "") + " "
                + item.optString("subtitle", "") + " "
                + item.optString("desc", "") + " "
                + item.optString("right", "") + " "
                + item.optString("value", "") + " "
                + item.optString("keywords", "")).toLowerCase(Locale.ROOT);
    }

    private View renderItem(JSONObject node, RenderedPage rp, RenderCtx rctx) {
        final String id = nodeId(node);
        String title = DialogStyle.firstNonEmpty(node.optString("title", ""), node.optString("label", ""), node.optString("text", ""));
        String subtitle = DialogStyle.firstNonEmpty(node.optString("subtitle", ""), node.optString("desc", ""));
        String right = DialogStyle.firstNonEmpty(node.optString("right", ""), node.optString("rightText", ""));
        String badge = node.optString("badge", "");
        boolean checked = node.optBoolean("checked", false);
        final boolean[] disabled = {node.optBoolean("disabled", false)};
        final boolean autoClose = node.optBoolean("close", false);
        final JSONObject subPageObj = node.optJSONObject("page");
        final JSONArray subChildren = node.optJSONArray("children");
        final boolean hasSub = subPageObj != null || (subChildren != null && subChildren.length() > 0);
        boolean showChevron = node.has("chevron") ? node.optBoolean("chevron", false) : hasSub;
        boolean clickable = !node.has("clickable") || node.optBoolean("clickable", true);

        LinearLayout row = new LinearLayout(mCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        boolean standaloneCard = !rctx.inGroup && !rctx.inPaddedCard && rctx.paddedParent;
        if (standaloneCard) {
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            GradientDrawable bg = DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 12);
            UiKit.applyRoundedOutline(row, dp(12));
            if (clickable) UiKit.applyPressEffect(row, bg, mLight, 12);
            else row.setBackground(bg);
        } else if (rctx.inPaddedCard) {
            row.setPadding(dp(2), dp(10), dp(2), dp(10));
            if (clickable) UiKit.applyPressEffect(row, null, mLight, 8);
        } else if (rctx.inGroup) {
            row.setPadding(dp(16), dp(13), dp(14), dp(13));
            if (clickable) UiKit.applyPressEffect(row, mLight);
        } else {
            row.setPadding(dp(18), dp(13), dp(16), dp(13));
            if (clickable) UiKit.applyPressEffect(row, mLight);
        }

        LinearLayout leftCol = new LinearLayout(mCtx);
        leftCol.setOrientation(LinearLayout.VERTICAL);

        final TextView titleTv = new TextView(mCtx);
        titleTv.setText(UiKit.parseRichText(title));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        int titleDefaultColor = node.optBoolean("danger", false) ? ThemeManager.DANGER : ThemeManager.textPrimary(mLight);
        titleTv.setTextColor(DialogStyle.parseColor(
                DialogStyle.firstNonEmpty(node.optString("titleColor", ""), node.optString("color", "")),
                mLight, titleDefaultColor));
        UiKit.applyTextStyle(titleTv, null,
                node.optBoolean("titleBold", node.optBoolean("bold", false)),
                node.optBoolean("titleItalic", node.optBoolean("italic", false)),
                node.optBoolean("titleUnderline", node.optBoolean("underline", false)),
                node.optBoolean("titleStrike", node.optBoolean("strike", false)));
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        leftCol.addView(titleTv);

        final TextView subTv = new TextView(mCtx);
        subTv.setText(UiKit.parseRichText(subtitle));
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subTv.setTextColor(DialogStyle.parseColor(node.optString("subtitleColor", ""), mLight, ThemeManager.textMuted(mLight)));
        UiKit.applyTextStyle(subTv, null,
                node.optBoolean("subtitleBold", false),
                node.optBoolean("subtitleItalic", false), false, false);
        subTv.setPadding(0, dp(2), 0, 0);
        subTv.setMaxLines(2);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subTv.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
        leftCol.addView(subTv);

        row.addView(leftCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView badgeTv = new TextView(mCtx);
        if (!badge.isEmpty()) {
            int bc = DialogStyle.parseColor(node.optString("badgeColor", ""), mLight, ThemeManager.accent(mLight));
            badgeTv.setText(UiKit.parseRichText(badge));
            badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            badgeTv.setTextColor(bc);
            badgeTv.setPadding(dp(8), dp(2), dp(8), dp(2));
            badgeTv.setBackground(UiKit.pill(mCtx, (bc & 0x00FFFFFF) | 0x20000000, 0));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = dp(8);
            row.addView(badgeTv, blp);
        }

        final TextView rightTv = new TextView(mCtx);
        String effectiveRight = !right.isEmpty() ? right : (checked ? "✓" : "");
        int rightDefColor = (checked && right.isEmpty()) ? ThemeManager.accent(mLight) : ThemeManager.textMuted(mLight);
        rightTv.setText(UiKit.parseRichText(effectiveRight));
        rightTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, (checked && right.isEmpty()) ? 16 : 13);
        rightTv.setTextColor(DialogStyle.parseColor(node.optString("rightColor", ""), mLight, rightDefColor));
        UiKit.applyTextStyle(rightTv, null,
                node.optBoolean("rightBold", checked && right.isEmpty()),
                node.optBoolean("rightItalic", false), false, false);
        rightTv.setMaxLines(1);
        rightTv.setEllipsize(TextUtils.TruncateAt.END);
        rightTv.setMaxWidth(dp(150));
        rightTv.setPadding(dp(8), 0, showChevron ? dp(4) : 0, 0);
        rightTv.setVisibility(effectiveRight.isEmpty() ? View.GONE : View.VISIBLE);
        row.addView(rightTv);

        if (showChevron) {
            TextView chev = new TextView(mCtx);
            chev.setText("›");
            chev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            chev.setTextColor(ThemeManager.textMuted(mLight));
            chev.setPadding(dp(2), 0, 0, dp(1));
            row.addView(chev);
        }

        row.setAlpha(disabled[0] ? 0.42f : 1f);
        final Object itemVal = node.has("value") ? node.opt("value") : title;
        final String clickId = !id.isEmpty() ? id : (!rctx.listId.isEmpty() ? rctx.listId : String.valueOf(itemVal));
        final boolean allowAutoPush = node.has("autoPush") ? node.optBoolean("autoPush", true) : rctx.autoPush;
        if (clickable) {
            row.setOnClickListener(v -> {
                if (disabled[0]) return;
                if (hasSub && allowAutoPush) {
                    DialogSpec.PageSpec sub;
                    if (subPageObj != null) {
                        sub = DialogSpec.PageSpec.fromJson(subPageObj);
                        if (sub.title.isEmpty()) sub.title = title;
                    } else {
                        JSONObject auto = new JSONObject();
                        try {
                            auto.put("id", id);
                            auto.put("title", title);
                            auto.put("padded", false);
                            auto.put("body", subChildren);
                        } catch (Throwable ignored) {
                        }
                        sub = DialogSpec.PageSpec.fromJson(auto);
                    }
                    mSink.onPushSubPage(sub);
                } else {
                    mSink.onEvent("click", clickId, itemVal, "item", autoClose);
                }
            });
        }

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(row, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("title")) titleTv.setText(UiKit.parseRichText(props.optString("title", "")));
                    if (props.has("subtitle")) {
                        String s = props.optString("subtitle", "");
                        subTv.setText(UiKit.parseRichText(s));
                        subTv.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                    if (props.has("right") || props.has("checked")) {
                        String r = props.optString("right", "");
                        boolean chk = props.optBoolean("checked", false);
                        String txt = !r.isEmpty() ? r : (chk ? "✓" : "");
                        rightTv.setText(UiKit.parseRichText(txt));
                        rightTv.setVisibility(txt.isEmpty() ? View.GONE : View.VISIBLE);
                        if (chk && r.isEmpty()) rightTv.setTextColor(ThemeManager.accent(mLight));
                    }
                    if (props.has("rightColor")) {
                        rightTv.setTextColor(DialogStyle.parseColor(props.optString("rightColor", ""), mLight, ThemeManager.textMuted(mLight)));
                    }
                    if (props.has("disabled")) {
                        disabled[0] = props.optBoolean("disabled", false);
                        row.setAlpha(disabled[0] ? 0.42f : 1f);
                    }
                }
            });
        }
        return row;
    }

    private View renderButton(JSONObject node, RenderedPage rp) {
        final DialogSpec.ButtonSpec bs = DialogSpec.ButtonSpec.fromJson(node);
        if (bs == null) return null;
        final com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView btn = DialogStyle.createGlassButton(
                mCtx, bs, mLight, false, true, () -> {
                    if (bs.disabled) {
                        if (!bs.disabledReason.isEmpty()) mSink.onToast(bs.disabledReason);
                        return;
                    }
                    String val = bs.value.isEmpty() ? bs.text : bs.value;
                    String evType = "submit".equals(bs.action) ? "submit" : "click";
                    mSink.onEvent(evType, bs.id, val, "button", bs.close || "close".equals(bs.action));
                });

        if (!bs.id.isEmpty()) {
            rp.bindings.put(bs.id, new ComponentBinding(btn, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("text")) bs.text = props.optString("text", bs.text);
                    if (props.has("variant")) bs.variant = props.optString("variant", bs.variant);
                    if (props.has("bg") || props.has("bgColor")) {
                        bs.bg = DialogStyle.firstNonEmpty(props.optString("bg", ""), props.optString("bgColor", ""), bs.bg);
                    }
                    if (props.has("color") || props.has("textColor")) {
                        bs.color = DialogStyle.firstNonEmpty(props.optString("color", ""), props.optString("textColor", ""), bs.color);
                    }
                    if (props.has("borderColor")) bs.borderColor = props.optString("borderColor", bs.borderColor);
                    if (props.has("bold")) bs.bold = props.optBoolean("bold", Boolean.TRUE.equals(bs.bold));
                    if (props.has("disabled")) bs.disabled = props.optBoolean("disabled", bs.disabled);
                    if (props.has("disabledReason")) bs.disabledReason = props.optString("disabledReason", bs.disabledReason);
                    DialogStyle.applyGlassButtonSpec(btn, bs, mLight);
                }
            });
        }
        return btn;
    }

    private View renderInput(JSONObject node, RenderedPage rp, String forcedInputType) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        final String hint = DialogStyle.firstNonEmpty(node.optString("placeholder", ""), node.optString("hint", ""), "请输入");
        final String initVal = DialogStyle.firstNonEmpty(node.optString("value", ""), node.optString("defaultValue", ""));
        final String inputType = forcedInputType != null
                ? forcedInputType
                : node.optString("inputType", node.optBoolean("multiline", false) ? "multiline" : "text").trim().toLowerCase(Locale.ROOT);
        final boolean isPwd = "password".equals(inputType);
        final boolean isInt = "number".equals(inputType) || "integer".equals(inputType);
        final boolean isDec = "decimal".equals(inputType) || "float".equals(inputType);
        final boolean isNum = isInt || isDec;
        final boolean isMulti = "multiline".equals(inputType) || "textarea".equals(inputType) || node.optBoolean("multiline", false);
        final boolean hasMin = node.has("min");
        final boolean hasMax = node.has("max");
        final double minVal = node.optDouble("min", 0);
        final double maxVal = node.optDouble("max", 0);
        final boolean required = node.optBoolean("required", false);
        final boolean fireChange = node.optBoolean("onChange", false);

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);

        if (!label.isEmpty()) {
            TextView lblTv = new TextView(mCtx);
            lblTv.setText(UiKit.parseRichText(label + (required ? " <font color='#FA5151'>*</font>" : "")));
            lblTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lblTv.setTextColor(ThemeManager.textMuted(mLight));
            lblTv.setPadding(dp(2), 0, 0, dp(5));
            wrap.addView(lblTv);
        }

        final EditText et = new EditText(mCtx);
        et.setHint(hint);
        et.setHintTextColor(ThemeManager.textMuted(mLight));
        et.setTextColor(ThemeManager.textPrimary(mLight));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.inputBg(mLight), ThemeManager.divider(mLight), 12));

        if (isPwd) {
            et.setSingleLine(true);
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        } else if (isNum) {
            et.setSingleLine(true);
            et.setInputType(isDec
                    ? (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED)
                    : (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED));
        } else if (isMulti) {
            et.setSingleLine(false);
            int defaultMin = node.optInt("lines", 4);
            int minLines = Math.max(2, node.optInt("minLines", defaultMin));
            int maxLines = Math.max(minLines, node.optInt("maxLines", Math.max(minLines, 10)));
            et.setMinLines(minLines);
            et.setMaxLines(maxLines);
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setVerticalScrollBarEnabled(true);
            et.setOnTouchListener((v, event) -> {
                if (v.canScrollVertically(1) || v.canScrollVertically(-1)) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    if (event.getAction() == android.view.MotionEvent.ACTION_UP
                            || event.getAction() == android.view.MotionEvent.ACTION_CANCEL) {
                        v.getParent().requestDisallowInterceptTouchEvent(false);
                    }
                }
                return false;
            });
        } else {
            et.setSingleLine(true);
        }
        int maxLen = node.optInt("maxLength", 0);
        if (maxLen > 0) et.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxLen)});
        et.setText(initVal);
        et.setSelection(initVal.length());
        et.setEnabled(!node.optBoolean("disabled", false));
        wrap.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (node.optBoolean("autoFocus", false) && rp.focusInput == null) {
            rp.focusInput = et;
        }

        final TextView errTv = new TextView(mCtx);
        String initErr = node.optString("error", "");
        errTv.setText(initErr);
        errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        errTv.setTextColor(ThemeManager.DANGER);
        errTv.setPadding(dp(2), dp(4), 0, 0);
        errTv.setVisibility(initErr.isEmpty() ? View.GONE : View.VISIBLE);
        wrap.addView(errTv);

        boolean showTools = isPwd || node.optBoolean("showClear", false);
        if (showTools) {
            LinearLayout tools = new LinearLayout(mCtx);
            tools.setOrientation(LinearLayout.HORIZONTAL);
            tools.setGravity(Gravity.END);
            tools.setPadding(0, dp(4), 0, 0);
            if (isPwd) {
                final boolean[] shown = {false};
                TextView toggle = makeMiniLink("显示密码");
                toggle.setOnClickListener(v -> {
                    shown[0] = !shown[0];
                    int sel = et.getSelectionEnd();
                    et.setInputType(shown[0]
                            ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                            : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
                    et.setSelection(Math.max(0, sel));
                    toggle.setText(shown[0] ? "隐藏密码" : "显示密码");
                });
                tools.addView(toggle);
            }
            if (node.optBoolean("showClear", false)) {
                TextView clr = makeMiniLink("清空");
                clr.setOnClickListener(v -> {
                    et.setText("");
                    et.requestFocus();
                });
                tools.addView(clr);
            }
            wrap.addView(tools);
        }

        final Runnable clearErr = () -> {
            if (errTv.getVisibility() == View.VISIBLE) {
                errTv.setVisibility(View.GONE);
                et.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.inputBg(mLight), ThemeManager.divider(mLight), 12));
            }
        };

        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                clearErr.run();
                if (fireChange && !id.isEmpty()) {
                    mSink.onEvent("change", id, s.toString(), "input", false);
                }
            }
        });

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() { return et.getText().toString(); }
                @Override public void writeValue(Object value) {
                    String s = value == null ? "" : String.valueOf(value);
                    et.setText(s);
                    et.setSelection(s.length());
                }
                @Override public String validate() {
                    String text = et.getText().toString().trim();
                    if (required && text.isEmpty()) {
                        String msg = (label.isEmpty() ? "此项" : label) + "不能为空";
                        showError(msg);
                        return msg;
                    }
                    if (isNum && !text.isEmpty()) {
                        try {
                            double v = Double.parseDouble(text);
                            if (hasMin && v < minVal) {
                                String msg = "不能小于 " + formatNum(minVal);
                                showError(msg);
                                return msg;
                            }
                            if (hasMax && v > maxVal) {
                                String msg = "不能大于 " + formatNum(maxVal);
                                showError(msg);
                                return msg;
                            }
                        } catch (NumberFormatException e) {
                            String msg = "请输入有效数字";
                            showError(msg);
                            return msg;
                        }
                    }
                    return null;
                }
                private void showError(String msg) {
                    errTv.setText(msg);
                    errTv.setVisibility(TextUtils.isEmpty(msg) ? View.GONE : View.VISIBLE);
                    int stroke = TextUtils.isEmpty(msg) ? ThemeManager.divider(mLight) : ThemeManager.DANGER;
                    et.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.inputBg(mLight), stroke, 12));
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("value")) writeValue(props.opt("value"));
                    if (props.has("error")) showError(props.optString("error", ""));
                    if (props.has("placeholder") || props.has("hint")) {
                        et.setHint(DialogStyle.firstNonEmpty(props.optString("placeholder", ""), props.optString("hint", "")));
                    }
                    if (props.has("disabled")) et.setEnabled(!props.optBoolean("disabled", false));
                }
            });
        }
        return wrap;
    }

    private View renderSwitch(JSONObject node, RenderedPage rp, RenderCtx rctx) {
        final String id = nodeId(node);
        final boolean[] state = {parseBool(node.opt("value"), parseBool(node.opt("defaultValue"), false))};
        final boolean[] disabled = {node.optBoolean("disabled", false)};
        final boolean fireChange = node.optBoolean("onChange", false);

        final LinearLayout row = new LinearLayout(mCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        boolean standaloneCard = !rctx.inGroup && !rctx.inPaddedCard && rctx.paddedParent;
        row.setClipChildren(false);
        row.setClipToPadding(false);
        if (standaloneCard) {
            row.setPadding(dp(14), dp(6), dp(6), dp(6));
            GradientDrawable bg = DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 14);
            UiKit.applyRoundedOutline(row, dp(14));
            UiKit.applyPressEffect(row, bg, mLight, 14);
        } else if (rctx.inPaddedCard) {
            row.setPadding(dp(2), dp(4), dp(0), dp(4));
            UiKit.applyPressEffect(row, null, mLight, 8);
        } else if (rctx.inGroup) {
            row.setPadding(dp(16), dp(5), dp(6), dp(5));
            UiKit.applyPressEffect(row, mLight);
        } else {
            row.setPadding(dp(18), dp(5), dp(6), dp(5));
            UiKit.applyPressEffect(row, mLight);
        }

        LinearLayout left = new LinearLayout(mCtx);
        left.setOrientation(LinearLayout.VERTICAL);

        final TextView titleTv = new TextView(mCtx);
        titleTv.setText(UiKit.parseRichText(DialogStyle.firstNonEmpty(node.optString("title", ""), node.optString("label", ""))));
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleTv.setTextColor(ThemeManager.textPrimary(mLight));
        left.addView(titleTv);

        String sub = node.optString("subtitle", "");
        final TextView subTv = new TextView(mCtx);
        subTv.setText(UiKit.parseRichText(sub));
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subTv.setTextColor(ThemeManager.textMuted(mLight));
        subTv.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
        left.addView(subTv);

        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setClipChildren(false);
        final com.lilinnan.shortcutx.ui.liquid.LiquidGlassToggleView toggle = UiKit.makeToggleSwitch(mCtx, mLight, state[0], checked -> {
            if (disabled[0]) {
                return;
            }
            state[0] = checked;
            if (fireChange && !id.isEmpty()) {
                mSink.onEvent("change", id, state[0], "switch", false);
            }
        });
        row.addView(toggle);
        row.setAlpha(disabled[0] ? 0.42f : 1f);

        final Runnable updateVisual = () -> toggle.setChecked(state[0]);

        row.setOnClickListener(v -> {
            if (disabled[0]) return;
            state[0] = !state[0];
            updateVisual.run();
            if (fireChange && !id.isEmpty()) {
                mSink.onEvent("change", id, state[0], "switch", false);
            }
        });

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(row, true) {
                @Override public Object readValue() { return state[0]; }
                @Override public void writeValue(Object value) {
                    state[0] = parseBool(value, false);
                    updateVisual.run();
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("value")) writeValue(props.opt("value"));
                    if (props.has("title")) titleTv.setText(UiKit.parseRichText(props.optString("title", "")));
                    if (props.has("subtitle")) {
                        String s = props.optString("subtitle", "");
                        subTv.setText(UiKit.parseRichText(s));
                        subTv.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                    if (props.has("disabled")) {
                        disabled[0] = props.optBoolean("disabled", false);
                        row.setAlpha(disabled[0] ? 0.42f : 1f);
                    }
                }
            });
        }
        return row;
    }

    private View renderSlider(JSONObject node, RenderedPage rp) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        final double min = node.optDouble("min", 0);
        final double max = node.optDouble("max", 100);
        final double step = Math.max(1e-6, node.optDouble("step", 1));
        final int steps = Math.max(1, (int) Math.round((max - min) / step));
        final String unit = node.optString("unit", "");
        final boolean showStepper = node.optBoolean("showStepper", false);
        final boolean fireChange = node.optBoolean("onChange", false);

        double init = min;
        Object rawVal = node.has("value") ? node.opt("value") : node.opt("defaultValue");
        if (rawVal != null && rawVal != JSONObject.NULL) {
            try { init = Double.parseDouble(String.valueOf(rawVal).trim()); } catch (Throwable ignored) {}
        }
        init = Math.max(min, Math.min(max, init));
        final int[] prog = {(int) Math.round((init - min) / step)};

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(mCtx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView lblTv = new TextView(mCtx);
        lblTv.setText(UiKit.parseRichText(label));
        lblTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        lblTv.setTextColor(ThemeManager.textSecondary(mLight));
        top.addView(lblTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView valTv = new TextView(mCtx);
        valTv.setText(formatNum(min + prog[0] * step) + unit);
        valTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        valTv.setTypeface(Typeface.DEFAULT_BOLD);
        valTv.setTextColor(ThemeManager.accent(mLight));
        top.addView(valTv);
        wrap.addView(top);

        LinearLayout ctrlRow = new LinearLayout(mCtx);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);
        ctrlRow.setClipChildren(false);
        ctrlRow.setClipToPadding(false);
        ctrlRow.setPadding(0, dp(2), 0, 0);

        final int sliderAccent = DialogStyle.parseColor(node.optString("color", ""), mLight, ThemeManager.accent(mLight));
        final com.lilinnan.shortcutx.ui.liquid.LiquidGlassSliderView[] sliderRef = new com.lilinnan.shortcutx.ui.liquid.LiquidGlassSliderView[1];
        sliderRef[0] = com.lilinnan.shortcutx.ui.liquid.LiquidViews.createSlider(
                mCtx,
                mLight,
                0f,
                (float) steps,
                (float) prog[0],
                sliderAccent,
                (rawProgress, fromUser) -> {
                    int snapped = Math.max(0, Math.min(steps, Math.round(rawProgress)));
                    if (snapped != prog[0] || !fromUser) {
                        prog[0] = snapped;
                        double v = min + snapped * step;
                        valTv.setText(formatNum(v) + unit);
                        if (fromUser && fireChange && !id.isEmpty()) {
                            mSink.onEvent("change", id, toNumberVal(v), "slider", false);
                        }
                    }
                }
        );

        if (showStepper) {
            TextView minus = makeStepperBtn("−");
            minus.setOnClickListener(v -> {
                if (prog[0] > 0) sliderRef[0].setValue(prog[0] - 1);
            });
            ctrlRow.addView(minus);
        }
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ctrlRow.addView(sliderRef[0], blp);
        if (showStepper) {
            TextView plus = makeStepperBtn("+");
            plus.setOnClickListener(v -> {
                if (prog[0] < steps) sliderRef[0].setValue(prog[0] + 1);
            });
            ctrlRow.addView(plus);
        }
        wrap.addView(ctrlRow);

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() { return toNumberVal(min + prog[0] * step); }
                @Override public void writeValue(Object value) {
                    if (value == null) return;
                    try {
                        double d = Math.max(min, Math.min(max, Double.parseDouble(String.valueOf(value))));
                        int targetStep = (int) Math.round((d - min) / step);
                        prog[0] = Math.max(0, Math.min(steps, targetStep));
                        valTv.setText(formatNum(min + prog[0] * step) + unit);
                        sliderRef[0].setValue((float) prog[0]);
                    } catch (Throwable ignored) {}
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("value")) writeValue(props.opt("value"));
                }
            });
        }
        return wrap;
    }

    private View renderSelect(JSONObject node, RenderedPage rp) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        final String style = node.optString("style", "list").trim().toLowerCase(Locale.ROOT);
        final boolean fireChange = node.optBoolean("onChange", false);
        final boolean autoClose = node.optBoolean("close", false);
        final boolean searchable = node.optBoolean("searchable", false);
        final List<OptionEntry> opts = parseOptions(node);
        final String[] chosen = {DialogStyle.firstNonEmpty(node.optString("value", ""), node.optString("defaultValue", ""))};

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        if (!label.isEmpty()) {
            TextView lbl = new TextView(mCtx);
            lbl.setText(UiKit.parseRichText(label));
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lbl.setTextColor(ThemeManager.textMuted(mLight));
            lbl.setPadding(dp(2), 0, 0, dp(6));
            wrap.addView(lbl);
        }

        final List<Runnable> refreshers = new ArrayList<>();
        final List<View> itemViews = new ArrayList<>();
        final List<View> dividerViews = new ArrayList<>();
        final List<String> searchKeys = new ArrayList<>();
        final TextView emptyView = makeEmptyFilterView(node.optString("emptyText", "无匹配项"));

        EditText inlineSearch = null;
        if (searchable) {
            inlineSearch = makeInlineSearchBox(node.optString("searchHint", "搜索选项..."));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.bottomMargin = dp(8);
            wrap.addView(inlineSearch, slp);
        }

        if ("chips".equals(style)) {
            FlowWrapLayout flow = new FlowWrapLayout(mCtx, dp(8), dp(8));
            for (final OptionEntry opt : opts) {
                final TextView chip = new TextView(mCtx);
                chip.setText(UiKit.parseRichText(opt.label));
                chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                chip.setPadding(dp(14), dp(8), dp(14), dp(8));
                Runnable update = () -> {
                    boolean active = opt.value.equals(chosen[0]);
                    chip.setTextColor(active ? 0xFFFFFFFF : ThemeManager.textPrimary(mLight));
                    chip.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
                    UiKit.applyPressEffect(chip, UiKit.pill(mCtx,
                            active ? ThemeManager.WECHAT_GREEN : DialogStyle.subCardBg(mLight),
                            active ? 0 : ThemeManager.divider(mLight)), mLight, 999);
                };
                refreshers.add(update);
                update.run();
                chip.setOnClickListener(v -> {
                    chosen[0] = opt.value;
                    for (Runnable r : refreshers) r.run();
                    if (fireChange || autoClose) {
                        mSink.onEvent(autoClose ? "click" : "change", id, opt.value, "select", autoClose);
                    }
                });
                flow.addView(chip);
                itemViews.add(chip);
                dividerViews.add(null);
                searchKeys.add(optionSearchKey(opt));
            }
            wrap.addView(flow);
            emptyView.setVisibility(opts.isEmpty() ? View.VISIBLE : View.GONE);
            wrap.addView(emptyView);
        } else {
            LinearLayout card = new LinearLayout(mCtx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 12));
            UiKit.applyRoundedOutline(card, dp(12));
            for (int i = 0; i < opts.size(); i++) {
                View div = null;
                if (i > 0) {
                    div = DialogStyle.makeInsetHairline(mCtx, mLight);
                    card.addView(div);
                }
                dividerViews.add(div);
                final OptionEntry opt = opts.get(i);
                LinearLayout row = UiKit.makeListRow(mCtx, mLight, opt.label, opt.subtitle, null, 0, false);
                final TextView mark = new TextView(mCtx);
                mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                mark.setTypeface(Typeface.DEFAULT_BOLD);
                mark.setTextColor(ThemeManager.accent(mLight));
                mark.setMinWidth(dp(22));
                mark.setGravity(Gravity.CENTER);
                row.addView(mark);
                Runnable update = () -> mark.setText(opt.value.equals(chosen[0]) ? "✓" : "");
                refreshers.add(update);
                update.run();
                row.setOnClickListener(v -> {
                    chosen[0] = opt.value;
                    for (Runnable r : refreshers) r.run();
                    if (fireChange || autoClose) {
                        mSink.onEvent(autoClose ? "click" : "change", id, opt.value, "select", autoClose);
                    }
                });
                card.addView(row);
                itemViews.add(row);
                searchKeys.add(optionSearchKey(opt));
            }
            emptyView.setVisibility(opts.isEmpty() ? View.VISIBLE : View.GONE);
            card.addView(emptyView);
            wrap.addView(card);
        }

        FilterableList filter = buildOptionFilter(itemViews, dividerViews, searchKeys, emptyView);
        if (inlineSearch != null) attachInlineFilter(inlineSearch, filter);
        if (!id.isEmpty()) {
            rp.filterTargets.put(id, filter);
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() { return chosen[0]; }
                @Override public void writeValue(Object value) {
                    chosen[0] = value == null ? "" : String.valueOf(value);
                    for (Runnable r : refreshers) r.run();
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("value")) writeValue(props.opt("value"));
                }
            });
        }
        return wrap;
    }

    private View renderMulti(JSONObject node, RenderedPage rp) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        final String style = node.optString("style", "list").trim().toLowerCase(Locale.ROOT);
        final boolean explicitShowCount = node.has("showCount") && node.optBoolean("showCount", false);
        final boolean showCount = node.optBoolean("showCount", true);
        final boolean syncPageTitle = explicitShowCount || (label.isEmpty() && showCount);
        final boolean searchable = node.optBoolean("searchable", false);
        final int maxSelect = node.optInt("maxSelect", 0);
        final boolean fireChange = node.optBoolean("onChange", false);
        final List<OptionEntry> opts = parseOptions(node);
        final Set<String> selected = new LinkedHashSet<>();
        Object rawInit = node.has("value") ? node.opt("value") : node.opt("defaultValue");
        selected.addAll(RhinoBridge.toStringList(rawInit));

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);

        final TextView lbl = new TextView(mCtx);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        lbl.setTextColor(ThemeManager.textMuted(mLight));
        lbl.setPadding(dp(2), 0, 0, dp(6));
        final Runnable updateCount = () -> {
            String countPart = showCount ? ("（已选 " + selected.size() + (maxSelect > 0 ? "/" + maxSelect : "") + "）") : "";
            if (syncPageTitle) {
                mSink.onTitleSuffix(countPart);
            }
            if (label.isEmpty()) {
                lbl.setVisibility(View.GONE);
            } else {
                lbl.setVisibility(View.VISIBLE);
                lbl.setText(UiKit.parseRichText(label + countPart));
            }
        };
        updateCount.run();
        wrap.addView(lbl);

        final List<Runnable> refreshers = new ArrayList<>();
        final List<View> itemViews = new ArrayList<>();
        final List<View> dividerViews = new ArrayList<>();
        final List<String> searchKeys = new ArrayList<>();
        final TextView emptyView = makeEmptyFilterView(node.optString("emptyText", "无匹配项"));

        EditText inlineSearch = null;
        if (searchable) {
            inlineSearch = makeInlineSearchBox(node.optString("searchHint", "搜索选项..."));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.bottomMargin = dp(8);
            wrap.addView(inlineSearch, slp);
        }

        if ("chips".equals(style)) {
            FlowWrapLayout flow = new FlowWrapLayout(mCtx, dp(8), dp(8));
            for (final OptionEntry opt : opts) {
                final TextView chip = new TextView(mCtx);
                chip.setText(UiKit.parseRichText(opt.label));
                chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                chip.setPadding(dp(14), dp(8), dp(14), dp(8));
                Runnable update = () -> {
                    boolean active = selected.contains(opt.value);
                    chip.setTextColor(active ? 0xFFFFFFFF : ThemeManager.textPrimary(mLight));
                    chip.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
                    UiKit.applyPressEffect(chip, UiKit.pill(mCtx,
                            active ? ThemeManager.WECHAT_GREEN : DialogStyle.subCardBg(mLight),
                            active ? 0 : ThemeManager.divider(mLight)), mLight, 999);
                };
                refreshers.add(update);
                update.run();
                chip.setOnClickListener(v -> {
                    if (selected.contains(opt.value)) {
                        selected.remove(opt.value);
                    } else {
                        if (maxSelect > 0 && selected.size() >= maxSelect) {
                            mSink.onToast("最多选择 " + maxSelect + " 项");
                            return;
                        }
                        selected.add(opt.value);
                    }
                    update.run();
                    updateCount.run();
                    if (fireChange && !id.isEmpty()) {
                        mSink.onEvent("change", id, new JSONArray(selected), "multi", false);
                    }
                });
                flow.addView(chip);
                itemViews.add(chip);
                dividerViews.add(null);
                searchKeys.add(optionSearchKey(opt));
            }
            wrap.addView(flow);
            emptyView.setVisibility(opts.isEmpty() ? View.VISIBLE : View.GONE);
            wrap.addView(emptyView);
        } else {
            LinearLayout card = new LinearLayout(mCtx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.subCardBg(mLight), ThemeManager.divider(mLight), 12));
            UiKit.applyRoundedOutline(card, dp(12));
            for (int i = 0; i < opts.size(); i++) {
                View div = null;
                if (i > 0) {
                    div = DialogStyle.makeInsetHairline(mCtx, mLight);
                    card.addView(div);
                }
                dividerViews.add(div);
                final OptionEntry opt = opts.get(i);
                LinearLayout row = UiKit.makeListRow(mCtx, mLight, opt.label, opt.subtitle, null, 0, false);
                final TextView mark = new TextView(mCtx);
                mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                mark.setTypeface(Typeface.DEFAULT_BOLD);
                mark.setTextColor(ThemeManager.accent(mLight));
                mark.setMinWidth(dp(22));
                mark.setGravity(Gravity.CENTER);
                row.addView(mark);
                Runnable update = () -> mark.setText(selected.contains(opt.value) ? "✓" : "");
                refreshers.add(update);
                update.run();
                row.setOnClickListener(v -> {
                    if (selected.contains(opt.value)) {
                        selected.remove(opt.value);
                    } else {
                        if (maxSelect > 0 && selected.size() >= maxSelect) {
                            mSink.onToast("最多选择 " + maxSelect + " 项");
                            return;
                        }
                        selected.add(opt.value);
                    }
                    update.run();
                    updateCount.run();
                    if (fireChange && !id.isEmpty()) {
                        mSink.onEvent("change", id, new JSONArray(selected), "multi", false);
                    }
                });
                card.addView(row);
                itemViews.add(row);
                searchKeys.add(optionSearchKey(opt));
            }
            emptyView.setVisibility(opts.isEmpty() ? View.VISIBLE : View.GONE);
            card.addView(emptyView);
            wrap.addView(card);
        }

        FilterableList filter = buildOptionFilter(itemViews, dividerViews, searchKeys, emptyView);
        if (inlineSearch != null) attachInlineFilter(inlineSearch, filter);
        if (!id.isEmpty()) {
            rp.filterTargets.put(id, filter);
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() { return new JSONArray(selected); }
                @Override public void writeValue(Object value) {
                    selected.clear();
                    selected.addAll(RhinoBridge.toStringList(value));
                    for (Runnable r : refreshers) r.run();
                    updateCount.run();
                }
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("value")) writeValue(props.opt("value"));
                }
            });
        }
        return wrap;
    }

    private EditText makeInlineSearchBox(String hint) {
        EditText et = new EditText(mCtx);
        et.setHint(TextUtils.isEmpty(hint) ? "搜索..." : hint);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setTextColor(ThemeManager.textPrimary(mLight));
        et.setHintTextColor(ThemeManager.textMuted(mLight));
        et.setPadding(dp(14), dp(9), dp(14), dp(9));
        et.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.inputBg(mLight), ThemeManager.divider(mLight), 12));
        return et;
    }

    private TextView makeEmptyFilterView(String text) {
        TextView tv = new TextView(mCtx);
        tv.setText(TextUtils.isEmpty(text) ? "无匹配项" : text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(ThemeManager.textMuted(mLight));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(16), dp(18), dp(16), dp(18));
        tv.setVisibility(View.GONE);
        return tv;
    }

    private String optionSearchKey(OptionEntry opt) {
        return ((opt.label == null ? "" : opt.label) + " "
                + (opt.subtitle == null ? "" : opt.subtitle) + " "
                + (opt.value == null ? "" : opt.value)).toLowerCase(Locale.ROOT);
    }

    private FilterableList buildOptionFilter(final List<View> views, final List<View> divs,
                                             final List<String> keys, final TextView emptyView) {
        return query -> {
            String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
            int visibleCount = 0;
            for (int i = 0; i < views.size(); i++) {
                boolean match = q.isEmpty() || keys.get(i).contains(q);
                views.get(i).setVisibility(match ? View.VISIBLE : View.GONE);
                View d = i < divs.size() ? divs.get(i) : null;
                if (d != null) d.setVisibility(match && visibleCount > 0 ? View.VISIBLE : View.GONE);
                if (match) visibleCount++;
            }
            emptyView.setVisibility(visibleCount == 0 ? View.VISIBLE : View.GONE);
        };
    }

    private void attachInlineFilter(EditText et, final FilterableList target) {
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                target.applyFilter(s.toString());
            }
        });
    }

    private View renderDateTime(JSONObject node, RenderedPage rp, String mode) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        final String rawVal = DialogStyle.firstNonEmpty(node.optString("value", ""), node.optString("defaultValue", ""));
        final String format = node.optString("format",
                "date".equals(mode) ? "yyyy-MM-dd" : ("time".equals(mode) ? "HH:mm" : "yyyy-MM-dd HH:mm"));

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        if (!label.isEmpty()) {
            TextView lbl = new TextView(mCtx);
            lbl.setText(UiKit.parseRichText(label));
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lbl.setTextColor(ThemeManager.textMuted(mLight));
            lbl.setPadding(dp(2), 0, 0, dp(4));
            wrap.addView(lbl);
        }

        Calendar cal = parseCalendar(rawVal,
                "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/MM/dd HH:mm",
                "yyyy-MM-dd", "yyyy/MM/dd", "HH:mm:ss", "HH:mm");

        final DatePicker dpView;
        if ("date".equals(mode) || "datetime".equals(mode)) {
            dpView = inflateDatePicker();
            dpView.init(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH), null);
            wrap.addView(dpView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            dpView = null;
        }

        final TimePicker tpView;
        if ("time".equals(mode) || "datetime".equals(mode)) {
            if (dpView != null) wrap.addView(DialogStyle.makeHairline(mCtx, mLight));
            tpView = inflateTimePicker();
            tpView.setIs24HourView(true);
            tpView.setHour(cal.get(Calendar.HOUR_OF_DAY));
            tpView.setMinute(cal.get(Calendar.MINUTE));
            wrap.addView(tpView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            tpView = null;
        }

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() {
                    Calendar out = Calendar.getInstance();
                    if (dpView != null) {
                        out.set(Calendar.YEAR, dpView.getYear());
                        out.set(Calendar.MONTH, dpView.getMonth());
                        out.set(Calendar.DAY_OF_MONTH, dpView.getDayOfMonth());
                    }
                    if (tpView != null) {
                        out.set(Calendar.HOUR_OF_DAY, tpView.getHour());
                        out.set(Calendar.MINUTE, tpView.getMinute());
                    } else {
                        out.set(Calendar.HOUR_OF_DAY, 0);
                        out.set(Calendar.MINUTE, 0);
                    }
                    out.set(Calendar.SECOND, 0);
                    try {
                        return new SimpleDateFormat(format, Locale.US).format(out.getTime());
                    } catch (Throwable t) {
                        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(out.getTime());
                    }
                }
            });
        }
        return wrap;
    }

    private View renderColor(JSONObject node, RenderedPage rp) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        String initHex = DialogStyle.firstNonEmpty(node.optString("value", ""), node.optString("defaultValue", ""), "#07C160");
        int initColor = DialogStyle.parseColor(initHex, mLight, ThemeManager.WECHAT_GREEN);

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        if (!label.isEmpty()) {
            TextView lbl = new TextView(mCtx);
            lbl.setText(UiKit.parseRichText(label));
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            lbl.setTextColor(ThemeManager.textMuted(mLight));
            lbl.setPadding(dp(2), 0, 0, dp(6));
            wrap.addView(lbl);
        }

        final View preview = new View(mCtx);
        preview.setBackground(UiKit.pill(mCtx, initColor, ThemeManager.divider(mLight)));
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32));
        pvLp.bottomMargin = dp(10);
        wrap.addView(preview, pvLp);

        final EditText hexInput = new EditText(mCtx);
        hexInput.setSingleLine(true);
        hexInput.setHint("#RRGGBB");
        hexInput.setText(String.format(Locale.US, "#%06X", initColor & 0xFFFFFF));
        hexInput.setTextColor(ThemeManager.textPrimary(mLight));
        hexInput.setHintTextColor(ThemeManager.textMuted(mLight));
        hexInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hexInput.setTypeface(Typeface.MONOSPACE);
        hexInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        hexInput.setBackground(DialogStyle.roundedBox(mCtx, DialogStyle.inputBg(mLight), ThemeManager.divider(mLight), 10));

        int[] presets = DialogStyle.COLOR_PRESETS;
        JSONArray customPresets = node.optJSONArray("presets");
        if (customPresets != null && customPresets.length() > 0) {
            presets = new int[customPresets.length()];
            for (int i = 0; i < customPresets.length(); i++) {
                presets[i] = DialogStyle.parseColor(customPresets.optString(i, ""), mLight, ThemeManager.WECHAT_GREEN);
            }
        }

        FlowWrapLayout dots = new FlowWrapLayout(mCtx, dp(10), dp(10));
        for (final int c : presets) {
            View dot = new View(mCtx);
            int sz = dp(30);
            dot.setLayoutParams(new ViewGroup.LayoutParams(sz, sz));
            dot.setBackground(UiKit.pill(mCtx, c, 0x22000000));
            dot.setOnClickListener(v -> {
                String hex = String.format(Locale.US, "#%06X", c & 0xFFFFFF);
                hexInput.setText(hex);
                hexInput.setSelection(hex.length());
                preview.setBackground(UiKit.pill(mCtx, c, ThemeManager.divider(mLight)));
            });
            dots.addView(dot);
        }
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.bottomMargin = dp(10);
        wrap.addView(dots, dlp);
        wrap.addView(hexInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hexInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                int parsed = DialogStyle.parseColor(s.toString(), mLight, Integer.MIN_VALUE);
                if (parsed != Integer.MIN_VALUE) {
                    preview.setBackground(UiKit.pill(mCtx, parsed, ThemeManager.divider(mLight)));
                }
            }
        });

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() {
                    int parsed = DialogStyle.parseColor(hexInput.getText().toString(), mLight, Integer.MIN_VALUE);
                    return parsed == Integer.MIN_VALUE
                            ? hexInput.getText().toString().trim()
                            : String.format(Locale.US, "#%06X", parsed & 0xFFFFFF);
                }
                @Override public void writeValue(Object value) {
                    if (value != null) hexInput.setText(String.valueOf(value));
                }
            });
        }
        return wrap;
    }

    private View renderRating(JSONObject node, RenderedPage rp) {
        final String id = nodeId(node);
        final String label = DialogStyle.firstNonEmpty(node.optString("label", ""), node.optString("title", ""));
        final int max = Math.max(2, Math.min(10, node.optInt("max", 5)));
        int init = 0;
        try {
            Object raw = node.has("value") ? node.opt("value") : node.opt("defaultValue");
            if (raw != null && raw != JSONObject.NULL) init = Integer.parseInt(String.valueOf(raw).trim());
        } catch (Throwable ignored) {}
        final int[] chosen = {Math.max(0, Math.min(max, init))};
        final boolean fireChange = node.optBoolean("onChange", false);

        LinearLayout wrap = new LinearLayout(mCtx);
        wrap.setOrientation(LinearLayout.VERTICAL);

        final TextView topTv = new TextView(mCtx);
        topTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        topTv.setTextColor(ThemeManager.textSecondary(mLight));
        topTv.setPadding(dp(2), 0, 0, dp(8));
        final Runnable updateTop = () -> topTv.setText(
                (label.isEmpty() ? "评分" : label) + " · " + (chosen[0] > 0 ? chosen[0] + " / " + max : "未选择"));
        updateTop.run();
        wrap.addView(topTv);

        LinearLayout row = new LinearLayout(mCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final TextView[] btns = new TextView[max];
        final Runnable refresh = () -> {
            for (int i = 0; i < btns.length; i++) {
                boolean active = (i + 1) <= chosen[0];
                btns[i].setTextColor(active ? 0xFFFFFFFF : ThemeManager.textSecondary(mLight));
                btns[i].setBackground(UiKit.pill(mCtx,
                        active ? ThemeManager.WECHAT_GREEN : ThemeManager.subtleFill(mLight), 0));
            }
            updateTop.run();
        };

        for (int i = 0; i < max; i++) {
            final int score = i + 1;
            TextView b = new TextView(mCtx);
            b.setText(String.valueOf(score));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setGravity(Gravity.CENTER);
            int sz = dp(34);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
            if (i > 0) lp.leftMargin = dp(6);
            b.setOnClickListener(v -> {
                chosen[0] = score;
                refresh.run();
                if (fireChange && !id.isEmpty()) {
                    mSink.onEvent("change", id, chosen[0], "rating", false);
                }
            });
            btns[i] = b;
            row.addView(b, lp);
        }
        refresh.run();
        wrap.addView(row);

        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(wrap, true) {
                @Override public Object readValue() { return chosen[0]; }
                @Override public void writeValue(Object value) {
                    if (value instanceof Number) {
                        chosen[0] = Math.max(0, Math.min(max, ((Number) value).intValue()));
                        refresh.run();
                    }
                }
            });
        }
        return wrap;
    }

    private View renderSearch(JSONObject node, RenderedPage rp) {
        final String id = DialogStyle.firstNonEmpty(nodeId(node), "search");
        final String target = node.optString("target", "");
        final boolean fireChange = node.optBoolean("onChange", target.isEmpty());
        final EditText et = UiKit.makeSearchInput(
                mCtx,
                mLight,
                DialogStyle.firstNonEmpty(node.optString("placeholder", ""), node.optString("hint", ""), "搜索..."),
                ""
        );
        et.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        String init = node.optString("value", "");
        if (!init.isEmpty()) {
            et.setText(init);
            et.setSelection(init.length());
            if (!target.isEmpty()) {
                et.post(() -> {
                    FilterableList fl = rp.filterTargets.get(target);
                    if (fl != null) fl.applyFilter(init);
                });
            }
        }

        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s.toString();
                if (!target.isEmpty()) {
                    FilterableList fl = rp.filterTargets.get(target);
                    if (fl != null) fl.applyFilter(q);
                }
                if (fireChange) {
                    mSink.onEvent("change", id, q, "search", false);
                }
            }
        });

        rp.bindings.put(id, new ComponentBinding(et, true) {
            @Override public Object readValue() { return et.getText().toString(); }
            @Override public void writeValue(Object value) {
                et.setText(value == null ? "" : String.valueOf(value));
            }
        });
        return et;
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static final class OptionEntry {
        final String label;
        final String value;
        final String subtitle;

        OptionEntry(String label, String value, String subtitle) {
            this.label = label;
            this.value = value;
            this.subtitle = subtitle;
        }
    }

    private List<OptionEntry> parseOptions(JSONObject node) {
        List<OptionEntry> out = new ArrayList<>();
        JSONArray arr = node.optJSONArray("options");
        if (arr == null) arr = node.optJSONArray("items");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (el instanceof JSONObject) {
                JSONObject o = (JSONObject) el;
                String lbl = DialogStyle.firstNonEmpty(o.optString("label", ""), o.optString("title", ""), o.optString("text", ""));
                String val = DialogStyle.firstNonEmpty(o.optString("value", ""), lbl);
                String sub = o.optString("subtitle", "");
                out.add(new OptionEntry(lbl, val, sub.isEmpty() ? null : sub));
            } else if (el != null && el != JSONObject.NULL) {
                String s = String.valueOf(el);
                out.add(new OptionEntry(s, s, null));
            }
        }
        return out;
    }

    private void registerSimpleBinding(JSONObject node, View view, RenderedPage rp) {
        String id = nodeId(node);
        if (!id.isEmpty()) {
            rp.bindings.put(id, new ComponentBinding(view, false) {});
        }
    }

    private String nodeId(JSONObject node) {
        return DialogStyle.firstNonEmpty(node.optString("id", ""), node.optString("key", ""));
    }

    private void applyBoxDecoration(View v, JSONObject node, int defaultPadDp, int defaultRadiusDp) {
        if (node.has("padding")) {
            int p = dp(node.optInt("padding", defaultPadDp));
            v.setPadding(p, p, p, p);
        }
        String bgStr = DialogStyle.firstNonEmpty(node.optString("bg", ""), node.optString("bgColor", ""));
        String borderStr = node.optString("borderColor", "");
        if (!bgStr.isEmpty() || !borderStr.isEmpty()) {
            int bg = DialogStyle.parseColor(bgStr, mLight, Color.TRANSPARENT);
            int stroke = DialogStyle.parseColor(borderStr, mLight, 0);
            int radius = node.optInt("radius", defaultRadiusDp);
            v.setBackground(DialogStyle.roundedBox(mCtx, bg, stroke, radius));
            if (radius > 0) UiKit.applyRoundedOutline(v, dp(radius));
        }
    }

    private void applyCommonLayout(View v, JSONObject node, boolean inRow) {
        if (inRow) return;
        LinearLayout.LayoutParams lp = (v.getLayoutParams() instanceof LinearLayout.LayoutParams)
                ? (LinearLayout.LayoutParams) v.getLayoutParams()
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (node.has("marginTop")) lp.topMargin = dp(node.optInt("marginTop", 0));
        if (node.has("marginBottom")) lp.bottomMargin = dp(node.optInt("marginBottom", 0));
        v.setLayoutParams(lp);
    }

    private void addSpace(LinearLayout parent, int heightDp) {
        if (heightDp <= 0) return;
        View s = new View(mCtx);
        parent.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)));
    }

    private TextView makeMiniLink(String text) {
        TextView tv = new TextView(mCtx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(ThemeManager.textMuted(mLight));
        tv.setPadding(dp(10), dp(4), dp(4), dp(4));
        UiKit.applyPressEffect(tv, null, mLight, 6);
        return tv;
    }

    private TextView makeStepperBtn(String symbol) {
        TextView tv = new TextView(mCtx);
        tv.setText(symbol);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setTextColor(ThemeManager.textPrimary(mLight));
        tv.setGravity(Gravity.CENTER);
        int sz = dp(30);
        tv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        UiKit.applyPressEffect(tv, UiKit.pill(mCtx, ThemeManager.subtleFill(mLight), 0), mLight, 999);
        return tv;
    }

    private DatePicker inflateDatePicker() {
        ContextThemeWrapper themed = new ContextThemeWrapper(mCtx,
                mLight ? android.R.style.Theme_DeviceDefault_Light_Dialog
                        : android.R.style.Theme_DeviceDefault_Dialog);
        return (DatePicker) LayoutInflater.from(themed).inflate(R.layout.picker_date_spinner, null, false);
    }

    private TimePicker inflateTimePicker() {
        ContextThemeWrapper themed = new ContextThemeWrapper(mCtx,
                mLight ? android.R.style.Theme_DeviceDefault_Light_Dialog
                        : android.R.style.Theme_DeviceDefault_Dialog);
        return (TimePicker) LayoutInflater.from(themed).inflate(R.layout.picker_time_spinner, null, false);
    }

    private Bitmap decodeBitmapSafe(String path, String base64) {
        try {
            if (!TextUtils.isEmpty(base64)) {
                String clean = base64.contains(",") ? base64.substring(base64.indexOf(',') + 1) : base64;
                byte[] bytes = Base64.decode(clean, Base64.DEFAULT);
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            }
            if (!TextUtils.isEmpty(path)) {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, opts);
                int sample = 1;
                int maxDim = Math.max(opts.outWidth, opts.outHeight);
                while (maxDim / sample > 1280) sample *= 2;
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = sample;
                return BitmapFactory.decodeFile(path, opts);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Calendar parseCalendar(String raw, String... patterns) {
        Calendar cal = Calendar.getInstance();
        if (TextUtils.isEmpty(raw)) return cal;
        String s = raw.trim();
        for (String p : patterns) {
            try {
                Date d = new SimpleDateFormat(p, Locale.US).parse(s);
                if (d != null) {
                    cal.setTime(d);
                    return cal;
                }
            } catch (Throwable ignored) {}
        }
        return cal;
    }

    private static boolean parseBool(Object v, boolean fallback) {
        if (v == null || v == JSONObject.NULL) return fallback;
        if (v instanceof Boolean) return (Boolean) v;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return fallback;
        return "true".equals(s) || "1".equals(s) || "on".equals(s) || "yes".equals(s);
    }

    private static Object toNumberVal(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9) return (long) Math.rint(v);
        return v;
    }

    private static String formatNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9) return String.valueOf((long) Math.rint(v));
        return String.valueOf(v);
    }

    private int dp(int v) {
        return DialogStyle.dp(mCtx, v);
    }

    /** Lightweight wrapping flow container for tags and chips (zero external dependency). */
    private static final class FlowWrapLayout extends ViewGroup {
        private final int mHGap;
        private final int mVGap;

        FlowWrapLayout(Context context, int hGap, int vGap) {
            super(context);
            mHGap = hGap;
            mVGap = vGap;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxWidth = MeasureSpec.getSize(widthMeasureSpec);
            int modeW = MeasureSpec.getMode(widthMeasureSpec);
            int usableW = modeW == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : Math.max(0, maxWidth - getPaddingLeft() - getPaddingRight());

            int x = 0;
            int y = 0;
            int lineH = 0;
            int maxLineW = 0;

            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                measureChild(child,
                        MeasureSpec.makeMeasureSpec(usableW, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (x > 0 && x + mHGap + cw > usableW) {
                    maxLineW = Math.max(maxLineW, x);
                    x = cw;
                    y += lineH + mVGap;
                    lineH = ch;
                } else {
                    x = (x == 0) ? cw : (x + mHGap + cw);
                    lineH = Math.max(lineH, ch);
                }
            }
            maxLineW = Math.max(maxLineW, x);
            int totalH = y + lineH + getPaddingTop() + getPaddingBottom();
            int totalW = modeW == MeasureSpec.EXACTLY ? maxWidth : (maxLineW + getPaddingLeft() + getPaddingRight());
            setMeasuredDimension(resolveSize(totalW, widthMeasureSpec), resolveSize(totalH, heightMeasureSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int usableW = (r - l) - getPaddingLeft() - getPaddingRight();
            int x = getPaddingLeft();
            int y = getPaddingTop();
            int lineH = 0;
            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (x > getPaddingLeft() && (x - getPaddingLeft()) + mHGap + cw > usableW) {
                    x = getPaddingLeft();
                    y += lineH + mVGap;
                    lineH = 0;
                } else if (x > getPaddingLeft()) {
                    x += mHGap;
                }
                child.layout(x, y, x + cw, y + ch);
                x += cw;
                lineH = Math.max(lineH, ch);
            }
        }
    }
}
