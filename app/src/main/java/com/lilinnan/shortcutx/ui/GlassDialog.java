package com.lilinnan.shortcutx.ui;

import androidx.activity.ComponentDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView;
import com.lilinnan.shortcutx.ui.liquid.LiquidViews;

/**
 * Unified WeChat × Liquid Glass dialogs replacing all stock Android AlertDialogs:
 * - showMenu: floating bottom frosted glass ActionSheet (with separated 取消 card)
 * - showConfirm: centered frosted glass modal with 1px split footer buttons
 * - showInput: centered frosted glass input modal
 * - showLoading: compact frosted progress card
 * All interactive elements use pure flat pressed darkening (no Material ripple).
 */
public final class GlassDialog {

    public interface OnPick {
        void onPick(int index);
    }

    public interface OnText {
        void onText(String text);
    }

    public interface OnMultiPick {
        void onConfirm(boolean[] checked);
    }

    public static final class MenuSection {
        public final String header;
        public final String[] items;
        public final int selectedIndex;

        public MenuSection(String header, String[] items, int selectedIndex) {
            this.header = header;
            this.items = items;
            this.selectedIndex = selectedIndex;
        }
    }

    /** ScrollView that wraps content naturally and only caps height at {@code maxHeightPx}. */
    private static final class MaxHeightScrollView extends ScrollView {
        private final int mMaxHeightPx;

        MaxHeightScrollView(Context context, int maxHeightPx) {
            super(context);
            this.mMaxHeightPx = maxHeightPx;
            setVerticalScrollBarEnabled(false);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int capped = View.MeasureSpec.makeMeasureSpec(mMaxHeightPx, View.MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, capped);
        }
    }

    private GlassDialog() {
    }

    public static Dialog showMenu(Context ctx, String title, String[] items, OnPick onPick) {
        return showMenu(ctx, title, items, onPick, null);
    }

    public static Dialog showMenu(
            Context ctx, String title, final String[] items, final OnPick onPick, final Runnable onCancel
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 32), UiKit.dp(ctx, 24), UiKit.dp(ctx, 32), UiKit.dp(ctx, 24));

        // Unified centered frosted glass menu card
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(light));
            t.setGravity(Gravity.START);
            t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 10));
            t.setMaxLines(2);
            t.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(t);
        }

        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < items.length; i++) {
            if (i > 0) list.addView(insetHairline(ctx, light));
            final int idx = i;
            String label = items[i];
            boolean destructive = isDestructiveLabel(label);

            TextView row = new TextView(ctx);
            row.setText(label);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            row.setTextColor(destructive ? ThemeManager.danger(light) : ThemeManager.textPrimary(light));
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            row.setLineSpacing(UiKit.dp(ctx, 2), 1f);
            row.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 14), UiKit.dp(ctx, 20), UiKit.dp(ctx, 14));
            UiKit.applyPressEffect(row, light);
            row.setOnClickListener(v -> {
                dialog.dismiss();
                if (onPick != null) onPick.onPick(idx);
            });
            list.addView(row);
        }

        int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.55f);
        MaxHeightScrollView scroll = new MaxHeightScrollView(ctx, maxH);
        scroll.addView(list);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout footer = makePillFooter(ctx);
        LiquidGlassButtonView cancelBtn = makeGlassBtn(ctx, "取消", false, false, light, () -> {
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        footer.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(footer);

        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (onCancel != null) {
            dialog.setOnCancelListener(d -> onCancel.run());
        }

        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        animatePopIn(card);
        return dialog;
    }

    public static Dialog showMultiSelect(
            Context ctx,
            String title,
            final String[] items,
            final boolean[] initialChecked,
            final OnMultiPick onConfirm
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);
        final boolean[] state = new boolean[items.length];
        for (int i = 0; i < items.length; i++) {
            state[i] = initialChecked != null && i < initialChecked.length && initialChecked[i];
        }

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 32), UiKit.dp(ctx, 24), UiKit.dp(ctx, 32), UiKit.dp(ctx, 24));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(light));
            t.setGravity(Gravity.START);
            t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 10));
            card.addView(t);
        }

        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < items.length; i++) {
            if (i > 0) list.addView(insetHairline(ctx, light));
            final int idx = i;

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 14), UiKit.dp(ctx, 20), UiKit.dp(ctx, 14));
            UiKit.applyPressEffect(row, light);

            TextView labelTv = new TextView(ctx);
            labelTv.setText(items[i]);
            labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            labelTv.setTextColor(ThemeManager.textPrimary(light));
            row.addView(labelTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final TextView checkTv = new TextView(ctx);
            checkTv.setText(state[idx] ? "✓" : "");
            checkTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            checkTv.setTypeface(Typeface.DEFAULT_BOLD);
            checkTv.setTextColor(ThemeManager.accent(light));
            row.addView(checkTv);

            row.setOnClickListener(v -> {
                state[idx] = !state[idx];
                checkTv.setText(state[idx] ? "✓" : "");
            });
            list.addView(row);
        }

        int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.55f);
        MaxHeightScrollView scroll = new MaxHeightScrollView(ctx, maxH);
        scroll.addView(list);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = makePillFooter(ctx);
        LiquidGlassButtonView cancelBtn = makeGlassBtn(ctx, "取消", false, false, light, dialog::dismiss);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMargins(0, 0, UiKit.dp(ctx, 10), 0);
        btnRow.addView(cancelBtn, cLp);

        LiquidGlassButtonView okBtn = makeGlassBtn(ctx, "确定", true, false, light, () -> {
            dialog.dismiss();
            if (onConfirm != null) onConfirm.onConfirm(state);
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(btnRow);

        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        animatePopIn(card);
        return dialog;
    }

    /**
     * Adaptive-height centered menu grouped into visual sections (e.g. System Actions vs Scripts).
     * {@code onPick} receives the flat 0-based index across all sections in order.
     */
    public static Dialog showSectionedMenu(
            Context ctx,
            String title,
            final MenuSection[] sections,
            final OnPick onPick
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 28), UiKit.dp(ctx, 24), UiKit.dp(ctx, 28), UiKit.dp(ctx, 24));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(light));
            t.setGravity(Gravity.START);
            t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 8));
            t.setMaxLines(2);
            t.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(t);
        }

        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 4), UiKit.dp(ctx, 14), UiKit.dp(ctx, 4));

        int flatIdx = 0;
        for (int s = 0; s < sections.length; s++) {
            MenuSection sec = sections[s];
            if (sec == null || sec.items == null || sec.items.length == 0) continue;

            if (!TextUtils.isEmpty(sec.header)) {
                TextView hdr = new TextView(ctx);
                hdr.setText(sec.header);
                hdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                hdr.setTypeface(Typeface.DEFAULT_BOLD);
                hdr.setTextColor(ThemeManager.textMuted(light));
                hdr.setPadding(UiKit.dp(ctx, 8), s == 0 ? UiKit.dp(ctx, 4) : UiKit.dp(ctx, 12),
                        UiKit.dp(ctx, 8), UiKit.dp(ctx, 6));
                body.addView(hdr);
            }

            LinearLayout group = new LinearLayout(ctx);
            group.setOrientation(LinearLayout.VERTICAL);
            group.setBackground(UiKit.glassSurface(ctx,
                    light ? 0xFFF3F4F6 : 0x16FFFFFF,
                    light ? 0xFFF3F4F6 : 0x16FFFFFF,
                    ThemeManager.divider(light), 14));
            UiKit.applyRoundedOutline(group, UiKit.dp(ctx, 14));

            for (int i = 0; i < sec.items.length; i++) {
                if (i > 0) {
                    View div = new View(ctx);
                    div.setBackgroundColor(ThemeManager.divider(light));
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
                    dlp.setMargins(UiKit.dp(ctx, 14), 0, UiKit.dp(ctx, 14), 0);
                    group.addView(div, dlp);
                }
                final int pickIndex = flatIdx++;
                String label = sec.items[i];
                boolean destructive = isDestructiveLabel(label);
                boolean selected = (i == sec.selectedIndex);

                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(UiKit.dp(ctx, 14), UiKit.dp(ctx, 13), UiKit.dp(ctx, 14), UiKit.dp(ctx, 13));
                UiKit.applyPressEffect(row, light);

                TextView tv = new TextView(ctx);
                tv.setText(label);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                if (selected) tv.setTypeface(Typeface.DEFAULT_BOLD);
                tv.setTextColor(destructive ? ThemeManager.DANGER
                        : (selected ? ThemeManager.accent(light) : ThemeManager.textPrimary(light)));
                row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                if (selected) {
                    TextView chk = new TextView(ctx);
                    chk.setText("✓");
                    chk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    chk.setTypeface(Typeface.DEFAULT_BOLD);
                    chk.setTextColor(destructive ? ThemeManager.DANGER : ThemeManager.accent(light));
                    row.addView(chk);
                }

                row.setOnClickListener(v -> {
                    dialog.dismiss();
                    if (onPick != null) onPick.onPick(pickIndex);
                });
                group.addView(row);
            }
            body.addView(group);
        }

        int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.60f);
        MaxHeightScrollView scroll = new MaxHeightScrollView(ctx, maxH);
        scroll.addView(body);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout footer = makePillFooter(ctx);
        LiquidGlassButtonView cancelBtn = makeGlassBtn(ctx, "取消", false, false, light, dialog::dismiss);
        footer.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(footer);

        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        animatePopIn(card);
        return dialog;
    }

    public static Dialog showConfirm(
            Context ctx, String title, String message,
            String okText, boolean destructive, final Runnable onOk
    ) {
        return showConfirm(ctx, title, message, okText, destructive, onOk, null);
    }

    public static Dialog showConfirm(
            Context ctx, String title, String message,
            String okText, boolean destructive, final Runnable onOk, final Runnable onCancel
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 32), 0, UiKit.dp(ctx, 32), 0);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(light));
            t.setGravity(Gravity.START);
            t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20),
                    TextUtils.isEmpty(message) ? UiKit.dp(ctx, 8) : UiKit.dp(ctx, 6));
            card.addView(t);
        }

        if (!TextUtils.isEmpty(message)) {
            TextView m = new TextView(ctx);
            m.setText(message);
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            m.setTextColor(ThemeManager.textSecondary(light));
            m.setGravity(Gravity.START);
            m.setLineSpacing(UiKit.dp(ctx, 3), 1f);
            m.setPadding(UiKit.dp(ctx, 20), TextUtils.isEmpty(title) ? UiKit.dp(ctx, 20) : 0,
                    UiKit.dp(ctx, 20), UiKit.dp(ctx, 8));
            card.addView(m);
        }

        LinearLayout btnRow = makePillFooter(ctx);
        LiquidGlassButtonView cancelBtn = makeGlassBtn(ctx, "取消", false, false, light, () -> {
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMargins(0, 0, UiKit.dp(ctx, 10), 0);
        btnRow.addView(cancelBtn, cLp);

        LiquidGlassButtonView okBtn = makeGlassBtn(ctx, okText, true, destructive, light, () -> {
            dialog.dismiss();
            if (onOk != null) onOk.run();
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(btnRow);
        wrapper.addView(card);

        if (onCancel != null) {
            dialog.setOnCancelListener(d -> onCancel.run());
        }

        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        animatePopIn(card);
        return dialog;
    }

    public static Dialog showInput(
            Context ctx, String title, String hint, String preset, String okText, final OnText onText
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 28), 0, UiKit.dp(ctx, 28), 0);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(light));
        t.setGravity(Gravity.START);
        t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 12));
        card.addView(t);

        final EditText input = new EditText(ctx);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        input.setTextColor(ThemeManager.textPrimary(light));
        input.setHintTextColor(ThemeManager.textMuted(light));
        input.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 10), UiKit.dp(ctx, 12), UiKit.dp(ctx, 10));
        input.setBackground(UiKit.glassSurface(ctx,
                light ? 0xFFF2F3F5 : 0x1AFFFFFF,
                light ? 0xFFF2F3F5 : 0x1AFFFFFF,
                ThemeManager.divider(light), 10));
        if (!TextUtils.isEmpty(preset)) {
            input.setText(preset);
            input.setSelection(preset.length());
        }
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inLp.setMargins(UiKit.dp(ctx, 18), 0, UiKit.dp(ctx, 18), UiKit.dp(ctx, 6));
        card.addView(input, inLp);

        LinearLayout btnRow = makePillFooter(ctx);
        LiquidGlassButtonView cancelBtn = makeGlassBtn(ctx, "取消", false, false, light, dialog::dismiss);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMargins(0, 0, UiKit.dp(ctx, 10), 0);
        btnRow.addView(cancelBtn, cLp);

        LiquidGlassButtonView okBtn = makeGlassBtn(ctx, okText, true, false, light, () -> {
            String val = input.getText().toString().trim();
            dialog.dismiss();
            if (onText != null) onText.onText(val);
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(btnRow);
        wrapper.addView(card);

        Window w = dialog.getWindow();
        if (w != null) {
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        input.requestFocus();
        animatePopIn(card);
        return dialog;
    }

    public static Dialog showLoading(Context ctx, String message) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);
        dialog.setCancelable(false);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setGravity(Gravity.CENTER);
        wrapper.setPadding(UiKit.dp(ctx, 40), 0, UiKit.dp(ctx, 40), 0);

        TextView tv = new TextView(ctx);
        tv.setText(message);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTextColor(ThemeManager.textPrimary(light));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiKit.dp(ctx, 26), UiKit.dp(ctx, 16), UiKit.dp(ctx, 26), UiKit.dp(ctx, 16));
        tv.setBackground(new LiquidGlassRimDrawable(ctx, light, 24));
        UiKit.applyRoundedOutline(tv, UiKit.dp(ctx, 24));
        wrapper.addView(tv);

        dialog.setContentView(wrapper);
        try {
            dialog.show();
        } catch (Throwable ignored) {
        }
        return dialog;
    }

    private static void applyFullWidth(Dialog dialog) {
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /** Centered frosted glass multiline code editor dialog with optional delete action. */
    public static Dialog showCodeEditor(
            Context ctx,
            String title,
            String hint,
            String initialCode,
            final OnText onSave,
            final Runnable onDelete
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 24), UiKit.dp(ctx, 20), UiKit.dp(ctx, 24));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        TextView t = new TextView(ctx);
        t.setText(title == null ? "编辑脚本" : title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(light));
        t.setGravity(Gravity.CENTER);
        t.setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 16), UiKit.dp(ctx, 18), UiKit.dp(ctx, 12));
        card.addView(t);

        final EditText input = new EditText(ctx);
        input.setText(initialCode == null ? "" : initialCode);
        input.setHint(hint == null ? "在此输入 Frida JS 脚本..." : hint);
        input.setHintTextColor(ThemeManager.textMuted(light));
        input.setTextColor(ThemeManager.textPrimary(light));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        input.setTypeface(Typeface.MONOSPACE);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setMinLines(10);
        input.setMaxLines(16);
        input.setHorizontallyScrolling(true);
        input.setVerticalScrollBarEnabled(true);
        input.setBackground(UiKit.glassSurface(ctx, ThemeManager.subtleFill(light),
                ThemeManager.subtleFill(light), ThemeManager.cardStroke(light), 12));
        input.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 10), UiKit.dp(ctx, 12), UiKit.dp(ctx, 10));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(UiKit.dp(ctx, 14), 0, UiKit.dp(ctx, 14), UiKit.dp(ctx, 14));
        card.addView(input, ilp);

        LinearLayout footer = makePillFooter(ctx);

        if (onDelete != null) {
            LiquidGlassButtonView delBtn = makeGlassBtn(ctx, "移除", true, true, light, () -> {
                dialog.dismiss();
                onDelete.run();
            });
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            dlp.setMargins(0, 0, UiKit.dp(ctx, 8), 0);
            footer.addView(delBtn, dlp);
        }

        LiquidGlassButtonView cancelBtn = makeGlassBtn(ctx, "取消", false, false, light, dialog::dismiss);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMargins(0, 0, UiKit.dp(ctx, 8), 0);
        footer.addView(cancelBtn, clp);

        LiquidGlassButtonView saveBtn = makeGlassBtn(ctx, "保存", true, false, light, () -> {
            String code = input.getText().toString();
            dialog.dismiss();
            if (onSave != null) onSave.onText(code);
        });
        footer.addView(saveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(footer);
        wrapper.addView(card);
        dialog.setContentView(wrapper);
        applyFullWidth(dialog);
        dialog.show();
        animatePopIn(card);
        return dialog;
    }

    private static Dialog createBaseDialog(Context ctx, int gravity) {
        ComponentDialog dialog = new ComponentDialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(gravity);
            w.setDimAmount(0.52f);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setWindowAnimations(0);
        }
        dialog.setCanceledOnTouchOutside(true);
        return dialog;
    }

    private static View hairline(Context ctx, boolean light) {
        View v = new View(ctx);
        v.setBackgroundColor(ThemeManager.divider(light));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    private static View insetHairline(Context ctx, boolean light) {
        View v = new View(ctx);
        v.setBackgroundColor(ThemeManager.divider(light));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        int m = UiKit.dp(ctx, 18);
        lp.setMargins(m, 0, m, 0);
        v.setLayoutParams(lp);
        return v;
    }

    private static LinearLayout makePillFooter(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setClipChildren(false);
        row.setClipToPadding(false);
        row.setPadding(UiKit.dp(ctx, 16), UiKit.dp(ctx, 12), UiKit.dp(ctx, 16), UiKit.dp(ctx, 16));
        return row;
    }

    /** Official Kyant0 LiquidButton capsule footer action (identical shape pressed & released). */
    private static LiquidGlassButtonView makeGlassBtn(
            Context ctx, String text, boolean primary, boolean destructive, boolean light, Runnable onClick
    ) {
        int variant;
        if (primary && destructive) {
            variant = LiquidGlassButtonView.VARIANT_DANGER;
        } else if (primary) {
            variant = LiquidGlassButtonView.VARIANT_PRIMARY;
        } else {
            variant = LiquidGlassButtonView.VARIANT_SECONDARY;
        }
        return LiquidViews.createButton(ctx, text, variant, light, 44f, 15f, true, onClick);
    }

    /**
     * Structured key-value detail sheet inside a centered frosted glass modal.
     * Each row is {@code {label, value}} or {@code {label, value, "mono"}}. Tapping a row copies its value.
     */
    public static Dialog showDetail(
            Context ctx,
            String title,
            java.util.List<String[]> rows,
            String primaryLabel,
            final Runnable onPrimary
    ) {
        final boolean light = ThemeManager.isLight(ctx);
        final Dialog dialog = createBaseDialog(ctx, Gravity.CENTER);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 26), UiKit.dp(ctx, 24), UiKit.dp(ctx, 26), UiKit.dp(ctx, 24));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new LiquidGlassRimDrawable(ctx, light, 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 22));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(light));
            t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 10));
            t.setMaxLines(2);
            t.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(t);
        }

        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        if (rows != null) {
            for (int i = 0; i < rows.size(); i++) {
                String[] pair = rows.get(i);
                if (pair == null || pair.length < 2) continue;
                if (i > 0) list.addView(insetHairline(ctx, light));

                final String label = pair[0] == null ? "" : pair[0];
                final String val = pair[1] == null ? "" : pair[1];
                boolean mono = pair.length >= 3 && "mono".equals(pair[2]);

                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 10), UiKit.dp(ctx, 20), UiKit.dp(ctx, 10));
                UiKit.applyPressEffect(row, light);
                row.setOnClickListener(v -> {
                    if (!TextUtils.isEmpty(val)) {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, val));
                            android.widget.Toast.makeText(ctx, "已复制「" + label + "」", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }
                });

                TextView lTv = new TextView(ctx);
                lTv.setText(label);
                lTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                lTv.setTextColor(ThemeManager.textMuted(light));
                row.addView(lTv);

                TextView vTv = new TextView(ctx);
                vTv.setText(val);
                vTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, mono ? 12.5f : 14f);
                vTv.setTextColor(ThemeManager.textPrimary(light));
                if (mono) vTv.setTypeface(Typeface.MONOSPACE);
                vTv.setLineSpacing(UiKit.dp(ctx, 2), 1f);
                vTv.setPadding(0, UiKit.dp(ctx, 3), 0, 0);
                row.addView(vTv);

                list.addView(row);
            }
        }

        int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.58f);
        MaxHeightScrollView scroll = new MaxHeightScrollView(ctx, maxH);
        scroll.addView(list);
        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = makePillFooter(ctx);
        LiquidGlassButtonView closeBtn = makeGlassBtn(ctx, "关闭", false, false, light, dialog::dismiss);
        if (!TextUtils.isEmpty(primaryLabel) && onPrimary != null) {
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            cLp.setMargins(0, 0, UiKit.dp(ctx, 10), 0);
            btnRow.addView(closeBtn, cLp);
            LiquidGlassButtonView primaryBtn = makeGlassBtn(ctx, primaryLabel, true, false, light, () -> {
                onPrimary.run();
                dialog.dismiss();
            });
            btnRow.addView(primaryBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            btnRow.addView(closeBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        card.addView(btnRow);
        wrapper.addView(card);

        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        animatePopIn(card);
        return dialog;
    }

    private static boolean isDestructiveLabel(String label) {
        return label != null && (label.startsWith("删除") || label.startsWith("移除") || label.startsWith("无响应"));
    }

    private static void animateSlideUp(View v, float offsetPx) {
        v.setAlpha(0f);
        v.setTranslationY(offsetPx);
        v.animate().alpha(1f).translationY(0f)
                .setDuration(190)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private static void animatePopIn(View v) {
        v.setAlpha(0f);
        v.setScaleX(0.95f);
        v.setScaleY(0.95f);
        v.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(170)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }
}
