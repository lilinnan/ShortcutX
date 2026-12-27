package com.shortcutx.ui;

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
        card.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 22));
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
            row.setTextColor(destructive ? ThemeManager.DANGER : ThemeManager.textPrimary(light));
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

        if (items.length > 6) {
            ScrollView scroll = new ScrollView(ctx);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(list);
            int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.50f);
            card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH));
        } else {
            card.addView(list);
        }

        LinearLayout footer = makePillFooter(ctx);
        TextView cancelBtn = makePillBtn(ctx, "取消", false, false, light);
        cancelBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        footer.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 44)));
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
        card.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 22));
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
        TextView cancelBtn = makePillBtn(ctx, "取消", false, false, light);
        cancelBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(ctx, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(ctx, 10), 0);
        btnRow.addView(cancelBtn, cLp);

        TextView okBtn = makePillBtn(ctx, okText, true, destructive, light);
        okBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (onOk != null) onOk.run();
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(ctx, 44), 1f));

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
        card.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 22));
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
        TextView cancelBtn = makePillBtn(ctx, "取消", false, false, light);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(ctx, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(ctx, 10), 0);
        btnRow.addView(cancelBtn, cLp);

        TextView okBtn = makePillBtn(ctx, okText, true, false, light);
        okBtn.setOnClickListener(v -> {
            String val = input.getText().toString().trim();
            dialog.dismiss();
            if (onText != null) onText.onText(val);
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(ctx, 44), 1f));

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
        tv.setPadding(UiKit.dp(ctx, 24), UiKit.dp(ctx, 16), UiKit.dp(ctx, 24), UiKit.dp(ctx, 16));
        tv.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 16));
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
        card.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF8FFFFFF : 0xF51C1E22,
                light ? 0xF2F5F6F8 : 0xF515171A,
                ThemeManager.cardStroke(light), 18));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 18));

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

        card.addView(hairline(ctx, light));

        LinearLayout footer = new LinearLayout(ctx);
        footer.setOrientation(LinearLayout.HORIZONTAL);

        if (onDelete != null) {
            TextView delBtn = makeModalBtn(ctx, "移除", ThemeManager.DANGER, false, light);
            delBtn.setOnClickListener(v -> {
                dialog.dismiss();
                onDelete.run();
            });
            footer.addView(delBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            View vDiv1 = new View(ctx);
            vDiv1.setBackgroundColor(ThemeManager.divider(light));
            footer.addView(vDiv1, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        TextView cancelBtn = makeModalBtn(ctx, "取消", ThemeManager.textSecondary(light), false, light);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        footer.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View vDiv = new View(ctx);
        vDiv.setBackgroundColor(ThemeManager.divider(light));
        footer.addView(vDiv, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView saveBtn = makeModalBtn(ctx, "保存", ThemeManager.accent(light), true, light);
        saveBtn.setOnClickListener(v -> {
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
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(gravity);
            w.setDimAmount(0.45f);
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
        row.setPadding(UiKit.dp(ctx, 16), UiKit.dp(ctx, 12), UiKit.dp(ctx, 16), UiKit.dp(ctx, 16));
        return row;
    }

    private static TextView makePillBtn(Context ctx, String text, boolean primary, boolean destructive, boolean light) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setGravity(Gravity.CENTER);
        int bgColor;
        int fgColor;
        if (primary && destructive) {
            bgColor = ThemeManager.DANGER;
            fgColor = 0xFFFFFFFF;
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else if (primary) {
            bgColor = ThemeManager.WECHAT_GREEN;
            fgColor = 0xFFFFFFFF;
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            bgColor = light ? 0x0F000000 : 0x1AFFFFFF;
            fgColor = ThemeManager.textPrimary(light);
        }
        tv.setTextColor(fgColor);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(UiKit.dp(ctx, 12));
        bg.setColor(bgColor);
        UiKit.applyPressEffect(tv, bg, light, 12);
        return tv;
    }

    private static TextView makeModalBtn(Context ctx, String text, int color, boolean bold, boolean light) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 14), UiKit.dp(ctx, 12), UiKit.dp(ctx, 14));
        UiKit.applyPressEffect(tv, light);
        return tv;
    }

    private static boolean isDestructiveLabel(String label) {
        return label != null && (label.startsWith("删除") || label.startsWith("移除"));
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
