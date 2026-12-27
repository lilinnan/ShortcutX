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
        final Dialog dialog = createBaseDialog(ctx, Gravity.BOTTOM);

        LinearLayout wrapper = new LinearLayout(ctx);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(ctx, 12), UiKit.dp(ctx, 12), UiKit.dp(ctx, 12), UiKit.dp(ctx, 18));

        // Main options glass card
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 18));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 18));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            t.setTextColor(ThemeManager.textMuted(light));
            t.setGravity(Gravity.CENTER);
            t.setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 13), UiKit.dp(ctx, 18), UiKit.dp(ctx, 13));
            card.addView(t);
            card.addView(hairline(ctx, light));
        }

        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < items.length; i++) {
            if (i > 0) list.addView(hairline(ctx, light));
            final int idx = i;
            String label = items[i];
            boolean destructive = isDestructiveLabel(label);

            TextView row = new TextView(ctx);
            row.setText(label);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            row.setTextColor(destructive ? ThemeManager.DANGER : ThemeManager.textPrimary(light));
            row.setGravity(Gravity.CENTER);
            row.setLineSpacing(UiKit.dp(ctx, 2), 1f);
            row.setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 15), UiKit.dp(ctx, 18), UiKit.dp(ctx, 15));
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
            int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.52f);
            card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH));
        } else {
            card.addView(list);
        }

        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Separated WeChat-style Cancel glass card
        LinearLayout cancelCard = new LinearLayout(ctx);
        cancelCard.setOrientation(LinearLayout.VERTICAL);
        cancelCard.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 18));
        UiKit.applyRoundedOutline(cancelCard, UiKit.dp(ctx, 18));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.setMargins(0, UiKit.dp(ctx, 8), 0, 0);

        TextView cancelBtn = new TextView(ctx);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        cancelBtn.setTextColor(ThemeManager.textSecondary(light));
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 15), UiKit.dp(ctx, 18), UiKit.dp(ctx, 15));
        UiKit.applyPressEffect(cancelBtn, light);
        cancelBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        cancelCard.addView(cancelBtn);
        wrapper.addView(cancelCard, cLp);

        if (onCancel != null) {
            dialog.setOnCancelListener(d -> onCancel.run());
        }

        dialog.setContentView(wrapper);
        dialog.show();
        applyFullWidth(dialog);
        animateSlideUp(wrapper, UiKit.dp(ctx, 26));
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
                ThemeManager.cardStroke(light), 18));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 18));

        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(ctx);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(light));
            t.setGravity(Gravity.CENTER);
            t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), UiKit.dp(ctx, 20),
                    TextUtils.isEmpty(message) ? UiKit.dp(ctx, 18) : UiKit.dp(ctx, 8));
            card.addView(t);
        }

        if (!TextUtils.isEmpty(message)) {
            TextView m = new TextView(ctx);
            m.setText(message);
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            m.setTextColor(ThemeManager.textSecondary(light));
            m.setGravity(Gravity.CENTER);
            m.setLineSpacing(UiKit.dp(ctx, 3), 1f);
            m.setPadding(UiKit.dp(ctx, 20), TextUtils.isEmpty(title) ? UiKit.dp(ctx, 20) : 0,
                    UiKit.dp(ctx, 20), UiKit.dp(ctx, 20));
            card.addView(m);
        }

        card.addView(hairline(ctx, light));

        LinearLayout btnRow = new LinearLayout(ctx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = makeModalBtn(ctx, "取消", ThemeManager.textSecondary(light), false, light);
        cancelBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View vSep = new View(ctx);
        vSep.setBackgroundColor(ThemeManager.divider(light));
        btnRow.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView okBtn = makeModalBtn(ctx, okText, destructive ? ThemeManager.DANGER : ThemeManager.accent(light), true, light);
        okBtn.setOnClickListener(v -> {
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
        card.setBackground(UiKit.glassSurface(ctx,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 18));
        UiKit.applyRoundedOutline(card, UiKit.dp(ctx, 18));

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(light));
        t.setGravity(Gravity.CENTER);
        t.setPadding(UiKit.dp(ctx, 20), UiKit.dp(ctx, 18), UiKit.dp(ctx, 20), UiKit.dp(ctx, 14));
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
        inLp.setMargins(UiKit.dp(ctx, 18), 0, UiKit.dp(ctx, 18), UiKit.dp(ctx, 18));
        card.addView(input, inLp);

        card.addView(hairline(ctx, light));

        LinearLayout btnRow = new LinearLayout(ctx);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = makeModalBtn(ctx, "取消", ThemeManager.textSecondary(light), false, light);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View vSep = new View(ctx);
        vSep.setBackgroundColor(ThemeManager.divider(light));
        btnRow.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView okBtn = makeModalBtn(ctx, okText, ThemeManager.accent(light), true, light);
        okBtn.setOnClickListener(v -> {
            String val = input.getText().toString().trim();
            dialog.dismiss();
            if (onText != null) onText.onText(val);
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(btnRow);
        wrapper.addView(card);

        Window w = dialog.getWindow();
        if (w != null) {
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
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
