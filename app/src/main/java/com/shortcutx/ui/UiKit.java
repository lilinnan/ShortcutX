package com.shortcutx.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Html;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared WeChat × Liquid Glass UI kit.
 * Features grouped translucent glass list containers, hairline inset dividers,
 * clean single/two-line WeChat cells, and tactile pill controls.
 */
public final class UiKit {

    private UiKit() {
    }

    public static int dp(Context ctx, int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics());
    }

    public static void configureEdgeToEdge(Activity activity, boolean light) {
        Window window = activity.getWindow();
        if (window == null) return;
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (light && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (light && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
    }

    /** Applies system bar + IME (keyboard) insets as padding so centered popups move above the keyboard. */
    public static void attachImePadding(final View root) {
        if (root == null) return;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                int mask = WindowInsets.Type.systemBars() | WindowInsets.Type.ime();
                android.graphics.Insets ins = insets.getInsets(mask);
                top = ins.top;
                bottom = ins.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, top, 0, bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    public static void applyRoundedOutline(View view, final float radius) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius);
            }
        });
        view.setClipToOutline(true);
    }

    public static GradientDrawable glassSurface(Context ctx, int topColor, int bottomColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{topColor, bottomColor});
        bg.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) bg.setStroke(dp(ctx, 1), strokeColor);
        return bg;
    }

    public static GradientDrawable gradientPill(Context ctx, int[] colors, int strokeColor) {
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors);
        bg.setCornerRadius(dp(ctx, 999));
        if (strokeColor != 0) bg.setStroke(dp(ctx, 1), strokeColor);
        return bg;
    }

    public static GradientDrawable pill(Context ctx, int fillColor, int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(dp(ctx, 999));
        if (strokeColor != 0) bg.setStroke(dp(ctx, 1), strokeColor);
        return bg;
    }

    /** Standard padded glass card for standalone forms or blocks. */
    public static LinearLayout makeCard(Context ctx, boolean light, boolean active) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassSurface(
                ctx,
                active ? ThemeManager.activeCardTop(light) : ThemeManager.cardTop(light),
                active ? ThemeManager.activeCardBottom(light) : ThemeManager.cardBottom(light),
                active ? ThemeManager.activeCardStroke(light) : ThemeManager.cardStroke(light),
                16
        ));
        card.setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(ctx, 10));
        card.setLayoutParams(lp);
        return card;
    }

    /** Applies WeChat-style pressed darkening + ripple feedback to any clickable row or view. */
    public static void applyPressEffect(View view, boolean light) {
        applyPressEffect(view, null, light, 0);
    }

    /** Applies pure flat pressed darkening (WeChat style, no ripple wave). */
    public static void applyPressEffect(View view, Drawable content, boolean light, int radiusDp) {
        int pressedColor = light ? 0x18000000 : 0x38000000;
        GradientDrawable overlay = new GradientDrawable();
        overlay.setColor(pressedColor);
        if (radiusDp > 0) overlay.setCornerRadius(dp(view.getContext(), radiusDp));

        Drawable pressedDrawable;
        if (content != null) {
            Drawable normalCopy = content.getConstantState() != null
                    ? content.getConstantState().newDrawable(view.getResources()).mutate()
                    : content;
            pressedDrawable = new LayerDrawable(new Drawable[]{normalCopy, overlay});
        } else {
            pressedDrawable = overlay;
        }

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, pressedDrawable);
        sld.addState(new int[]{}, content != null ? content : new ColorDrawable(Color.TRANSPARENT));
        view.setBackground(sld);
        view.setClickable(true);
    }

    /** WeChat-style grouped glass container holding multiple rows separated by inset hairlines. */
    public static LinearLayout makeGroupCard(Context ctx, boolean light) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassSurface(
                ctx,
                ThemeManager.cardTop(light),
                ThemeManager.cardBottom(light),
                ThemeManager.cardStroke(light),
                16
        ));
        applyRoundedOutline(card, dp(ctx, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(ctx, 12));
        card.setLayoutParams(lp);
        return card;
    }

    /** Parses lightweight HTML rich text (`<b>`, `<i>`, `<u>`, `<s>`, `<font color="#...">`, `<small>`, `<big>`). */
    public static CharSequence parseRichText(String text) {
        if (text == null) return "";
        if (text.indexOf('<') < 0 || text.indexOf('>') < 0) return text;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return Html.fromHtml(text, Html.FROM_HTML_MODE_COMPACT);
        }
        return Html.fromHtml(text);
    }

    /** Applies optional color, bold, italic, underline, and strikethrough styles to a TextView. */
    public static void applyTextStyle(
            TextView tv, String colorHex, boolean bold, boolean italic, boolean underline, boolean strike
    ) {
        if (tv == null) return;
        if (!TextUtils.isEmpty(colorHex)) {
            try {
                String hex = colorHex.trim();
                if (!hex.startsWith("#")) hex = "#" + hex;
                tv.setTextColor(Color.parseColor(hex));
            } catch (Throwable ignored) {
            }
        }
        int style = Typeface.NORMAL;
        if (bold && italic) style = Typeface.BOLD_ITALIC;
        else if (bold) style = Typeface.BOLD;
        else if (italic) style = Typeface.ITALIC;
        if (style != Typeface.NORMAL) {
            tv.setTypeface(tv.getTypeface(), style);
        }
        int flags = tv.getPaintFlags();
        if (underline) flags |= Paint.UNDERLINE_TEXT_FLAG;
        if (strike) flags |= Paint.STRIKE_THRU_TEXT_FLAG;
        tv.setPaintFlags(flags);
    }

    /** Clean WeChat-style cell row inside a grouped glass card (with pressed darkening). */
    public static LinearLayout makeListRow(
            Context ctx, boolean light,
            String title, String subtitle,
            String rightValue, int rightValueColor,
            boolean showChevron
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 14), dp(ctx, 13));
        applyPressEffect(row, light);

        LinearLayout left = new LinearLayout(ctx);
        left.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(ctx);
        t.setText(parseRichText(title));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTextColor(ThemeManager.textPrimary(light));
        t.setMaxLines(1);
        t.setEllipsize(TextUtils.TruncateAt.END);
        left.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(ctx);
            s.setText(parseRichText(subtitle));
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            s.setTextColor(ThemeManager.textMuted(light));
            s.setMaxLines(1);
            s.setEllipsize(TextUtils.TruncateAt.END);
            s.setPadding(0, dp(ctx, 2), 0, 0);
            left.addView(s);
        }

        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (rightValue != null && !rightValue.isEmpty()) {
            TextView v = new TextView(ctx);
            v.setText(parseRichText(rightValue));
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            v.setTextColor(rightValueColor);
            v.setMaxLines(1);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setMaxWidth(dp(ctx, 140));
            v.setPadding(dp(ctx, 8), 0, showChevron ? dp(ctx, 4) : 0, 0);
            row.addView(v);
        }

        if (showChevron) {
            TextView chev = new TextView(ctx);
            chev.setText("›");
            chev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            chev.setTextColor(ThemeManager.textMuted(light));
            chev.setPadding(dp(ctx, 2), 0, 0, dp(ctx, 1));
            row.addView(chev);
        }
        return row;
    }

    /** Crisp 1px inset divider matching WeChat list separators. */
    public static View makeInsetDivider(Context ctx, boolean light) {
        View v = new View(ctx);
        v.setBackgroundColor(ThemeManager.divider(light));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(dp(ctx, 16), 0, 0, 0);
        v.setLayoutParams(lp);
        return v;
    }

    /** Clean WeChat-style pill toggle switch view. */
    public static FrameLayout makeToggleSwitch(Context ctx, boolean light, boolean checked) {
        FrameLayout track = new FrameLayout(ctx);
        int w = dp(ctx, 44);
        int h = dp(ctx, 25);
        track.setLayoutParams(new LinearLayout.LayoutParams(w, h));
        int trackColor = checked ? ThemeManager.WECHAT_GREEN : (light ? 0x24000000 : 0x2EFFFFFF);
        track.setBackground(pill(ctx, trackColor, 0));

        View thumb = new View(ctx);
        int size = dp(ctx, 21);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(size, size);
        tlp.gravity = Gravity.CENTER_VERTICAL | (checked ? Gravity.END : Gravity.START);
        tlp.setMargins(dp(ctx, 2), 0, dp(ctx, 2), 0);
        thumb.setBackground(pill(ctx, 0xFFFFFFFF, 0));
        track.addView(thumb, tlp);
        return track;
    }

    public static TextView makeSectionHeader(Context ctx, boolean light, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(ThemeManager.textMuted(light));
        tv.setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 6));
        return tv;
    }

    public static TextView makeBadge(Context ctx, String text, int textColor, int fillColor, int strokeColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTextColor(textColor);
        tv.setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2));
        tv.setBackground(pill(ctx, fillColor, strokeColor));
        return tv;
    }

    public static TextView makeActionPill(Context ctx, String text, int textColor, int fillColor, int strokeColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(textColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 14), dp(ctx, 9), dp(ctx, 14), dp(ctx, 9));
        applyPressEffect(tv, pill(ctx, fillColor, strokeColor), true, 999);
        return tv;
    }

    public static TextView makeGradientActionPill(Context ctx, String text, int[] colors) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(0xFFFFFFFF);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        applyPressEffect(tv, gradientPill(ctx, colors, 0x33FFFFFF), true, 999);
        return tv;
    }

    public static TextView makeSmallChip(Context ctx, String text, int textColor, int fillColor, int strokeColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(textColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 11), dp(ctx, 5), dp(ctx, 11), dp(ctx, 5));
        applyPressEffect(tv, pill(ctx, fillColor, strokeColor), true, 999);
        return tv;
    }

    /** WeChat-style translucent glass search bar. */
    public static EditText makeSearchInput(Context ctx, boolean light, String hint, String value) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(value);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setTextColor(ThemeManager.textPrimary(light));
        et.setHintTextColor(ThemeManager.textMuted(light));
        et.setPadding(dp(ctx, 14), dp(ctx, 9), dp(ctx, 14), dp(ctx, 9));
        et.setBackground(glassSurface(
                ctx,
                ThemeManager.inputFill(light),
                ThemeManager.inputFill(light),
                ThemeManager.cardStroke(light),
                12
        ));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(ctx, 10));
        et.setLayoutParams(lp);
        return et;
    }

    public static EditText makeInput(Context ctx, boolean light, String hint, String value, boolean isPassword) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(value);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setTypeface(isPassword ? Typeface.MONOSPACE : Typeface.DEFAULT);
        if (isPassword) {
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setTextColor(ThemeManager.textPrimary(light));
        et.setHintTextColor(ThemeManager.textMuted(light));
        et.setPadding(dp(ctx, 12), dp(ctx, 9), dp(ctx, 12), dp(ctx, 9));
        et.setBackground(glassSurface(
                ctx,
                ThemeManager.inputFill(light),
                ThemeManager.inputFill(light),
                ThemeManager.cardStroke(light),
                10
        ));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(ctx, 8));
        et.setLayoutParams(lp);
        return et;
    }

    public static View makeDivider(Context ctx, boolean light) {
        View v = new View(ctx);
        v.setBackgroundColor(ThemeManager.divider(light));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(0, dp(ctx, 8), 0, dp(ctx, 8));
        v.setLayoutParams(lp);
        return v;
    }
}
