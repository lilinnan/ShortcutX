package com.lilinnan.shortcutx.dialog;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Design tokens, color parsing, rich-text styling, and unified button/surface helpers
 * shared across all ShortcutX dialogs.
 */
public final class DialogStyle {

    public static final int INFO_BLUE = 0xFF2563EB;

    public static final int[] COLOR_PRESETS = {
            0xFF1FAA4E, 0xFF10B981, 0xFF0EA5E9, 0xFF2563EB,
            0xFF6366F1, 0xFF8B5CF6, 0xFFEC4899, 0xFFE53935,
            0xFFD97706, 0xFFFACC15, 0xFF64748B, 0xFF18181D
    };

    private DialogStyle() {
    }

    public static int dp(Context ctx, int value) {
        return UiKit.dp(ctx, value);
    }

    public static int dpF(Context ctx, float value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }

    /** Resolves hex colors (`#RGB`, `#RRGGBB`, `#AARRGGBB`) and semantic token names. */
    public static int parseColor(String raw, boolean light, int fallback) {
        if (TextUtils.isEmpty(raw)) return fallback;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "primary":
            case "accent":
            case "green":
            case "success":
                return ThemeManager.WECHAT_GREEN;
            case "danger":
            case "error":
            case "red":
                return ThemeManager.DANGER;
            case "warn":
            case "warning":
            case "orange":
                return ThemeManager.WARN;
            case "info":
            case "blue":
                return INFO_BLUE;
            case "link":
                return ThemeManager.link(light);
            case "muted":
                return ThemeManager.textMuted(light);
            case "secondary":
                return ThemeManager.textSecondary(light);
            case "text":
                return ThemeManager.textPrimary(light);
            case "transparent":
                return Color.TRANSPARENT;
            default:
                break;
        }
        try {
            String hex = raw.trim();
            if (!hex.startsWith("#")) hex = "#" + hex;
            if (hex.length() == 4) { // #RGB -> #RRGGBB
                hex = "#" + hex.charAt(1) + hex.charAt(1)
                        + hex.charAt(2) + hex.charAt(2)
                        + hex.charAt(3) + hex.charAt(3);
            }
            return Color.parseColor(hex);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static int statusColor(String status) {
        if (status == null) return INFO_BLUE;
        switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "success":
            case "ok":
                return ThemeManager.WECHAT_GREEN;
            case "error":
            case "fail":
            case "danger":
                return ThemeManager.DANGER;
            case "warn":
            case "warning":
                return ThemeManager.WARN;
            default:
                return INFO_BLUE;
        }
    }

    public static int statusSoftBg(String status, boolean light) {
        int base = statusColor(status) & 0x00FFFFFF;
        return base | (light ? 0x1A000000 : 0x26000000);
    }

    public static int parseAlign(String align, int fallback) {
        if (TextUtils.isEmpty(align)) return fallback;
        switch (align.trim().toLowerCase(Locale.ROOT)) {
            case "center":
                return Gravity.CENTER;
            case "end":
            case "right":
                return Gravity.END | Gravity.CENTER_VERTICAL;
            case "start":
            case "left":
                return Gravity.START | Gravity.CENTER_VERTICAL;
            default:
                return fallback;
        }
    }

    public static int surfaceTop(boolean light) {
        return light ? 0xF7FFFFFF : 0xF01A1A20;
    }

    public static int surfaceBottom(boolean light) {
        return light ? 0xF7FAFAFC : 0xF015151A;
    }

    public static int subCardBg(boolean light) {
        return ThemeManager.subtleFill(light);
    }

    public static int inputBg(boolean light) {
        return ThemeManager.inputFill(light);
    }

    public static GradientDrawable roundedBox(Context ctx, int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) gd.setStroke(Math.max(1, dp(ctx, 1) / 2), strokeColor);
        return gd;
    }

    /** Creates a sheet surface with rounded top corners only (for bottom sheets). */
    public static GradientDrawable bottomSheetSurface(Context ctx, boolean light, int customBg, int radiusDp) {
        float r = dp(ctx, radiusDp);
        GradientDrawable gd = customBg != 0
                ? new GradientDrawable()
                : new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{surfaceTop(light), surfaceBottom(light)});
        if (customBg != 0) gd.setColor(customBg);
        gd.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        gd.setStroke(Math.max(1, dp(ctx, 1) / 2), ThemeManager.rimTop(light));
        return gd;
    }

    public static Drawable cardSurface(Context ctx, boolean light, int customBg, int radiusDp) {
        if (customBg != 0) {
            return new com.lilinnan.shortcutx.ui.LiquidGlassRimDrawable(
                    ctx, customBg, ThemeManager.cardStroke(light),
                    light ? 0x00FFFFFF : 0x1AFFFFFF, radiusDp, 0.75f,
                    0f, 0f);
        }
        return new com.lilinnan.shortcutx.ui.LiquidGlassRimDrawable(ctx, light, radiusDp);
    }

    /** Applies optional color, size, bold, italic, underline, strike, monospace, align to a TextView. */
    public static void applyTextProps(TextView tv, JSONObject spec, boolean light,
                                      int defaultColor, float defaultSp, boolean defaultBold) {
        if (tv == null || spec == null) return;
        String colorStr = firstNonEmpty(spec.optString("color", ""), spec.optString("textColor", ""));
        tv.setTextColor(parseColor(colorStr, light, defaultColor));
        double sp = spec.optDouble("size", Double.NaN);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, Double.isNaN(sp) ? defaultSp : (float) sp);

        boolean bold = spec.has("bold") ? spec.optBoolean("bold", defaultBold) : defaultBold;
        boolean italic = spec.optBoolean("italic", false);
        boolean mono = spec.optBoolean("mono", false);
        Typeface base = mono ? Typeface.MONOSPACE : Typeface.DEFAULT;
        int style = Typeface.NORMAL;
        if (bold && italic) style = Typeface.BOLD_ITALIC;
        else if (bold) style = Typeface.BOLD;
        else if (italic) style = Typeface.ITALIC;
        tv.setTypeface(base, style);

        int flags = tv.getPaintFlags() & ~(Paint.UNDERLINE_TEXT_FLAG | Paint.STRIKE_THRU_TEXT_FLAG);
        if (spec.optBoolean("underline", false)) flags |= Paint.UNDERLINE_TEXT_FLAG;
        if (spec.optBoolean("strike", false)) flags |= Paint.STRIKE_THRU_TEXT_FLAG;
        tv.setPaintFlags(flags);

        String align = spec.optString("align", "");
        if (!align.isEmpty()) {
            tv.setGravity(parseAlign(align, tv.getGravity()));
        }
    }

    /** Builds an official Kyant0 LiquidButton glass capsule matching DialogSpec.ButtonSpec. */
    public static com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView createGlassButton(
            Context ctx,
            DialogSpec.ButtonSpec btn,
            boolean light,
            boolean compact,
            boolean fillWidth,
            Runnable onClick
    ) {
        String text = UiKit.parseRichText(btn.text == null ? "" : btn.text).toString();
        float h = compact ? 40f : 44f;
        float sp = compact ? 14f : 15f;
        com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView view = com.lilinnan.shortcutx.ui.liquid.LiquidViews.createButton(
                ctx, text, mapVariant(btn.variant), light, h, sp, fillWidth, onClick);
        applyGlassButtonSpec(view, btn, light);
        return view;
    }

    public static void applyGlassButtonSpec(
            com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView view,
            DialogSpec.ButtonSpec btn,
            boolean light
    ) {
        if (view == null || btn == null) return;
        String text = UiKit.parseRichText(btn.text == null ? "" : btn.text).toString();
        int customBg = !TextUtils.isEmpty(btn.bg) ? parseColor(btn.bg, light, 0) : 0;
        int customText = !TextUtils.isEmpty(btn.color) ? parseColor(btn.color, light, 0) : 0;
        float radius = btn.radius > 0 ? btn.radius : 999f;
        view.applyCustomStyle(text, mapVariant(btn.variant), customBg, customText, btn.bold, radius, !btn.disabled);
    }

    private static int mapVariant(String raw) {
        String v = raw == null ? "secondary" : raw.trim().toLowerCase(Locale.ROOT);
        switch (v) {
            case "primary": return com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_PRIMARY;
            case "danger": return com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_DANGER;
            case "outline": return com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_OUTLINE;
            case "ghost": return com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_GHOST;
            default: return com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_SECONDARY;
        }
    }

    /** Builds a styled pill button matching primary / secondary / danger / outline / ghost variants. */
    public static TextView createButton(Context ctx, DialogSpec.ButtonSpec btn, boolean light, boolean compact) {
        TextView tv = new TextView(ctx);
        tv.setText(UiKit.parseRichText(btn.text == null ? "" : btn.text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 14 : 15);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(ctx, 14), 0, dp(ctx, 14), 0);
        styleButtonView(ctx, tv, btn, light);
        return tv;
    }

    public static void styleButtonView(Context ctx, TextView tv, DialogSpec.ButtonSpec btn, boolean light) {
        String v = btn.variant == null ? "secondary" : btn.variant.trim().toLowerCase(Locale.ROOT);
        int bgColor;
        int fgColor;
        int strokeColor = 0;
        boolean defaultBold = false;

        switch (v) {
            case "primary":
                bgColor = ThemeManager.WECHAT_GREEN;
                fgColor = 0xFFFFFFFF;
                defaultBold = true;
                break;
            case "danger":
                bgColor = ThemeManager.DANGER;
                fgColor = 0xFFFFFFFF;
                defaultBold = true;
                break;
            case "outline":
                bgColor = Color.TRANSPARENT;
                fgColor = ThemeManager.accent(light);
                strokeColor = ThemeManager.accent(light);
                defaultBold = true;
                break;
            case "ghost":
                bgColor = Color.TRANSPARENT;
                fgColor = ThemeManager.textSecondary(light);
                break;
            default: // secondary
                bgColor = light ? 0x0F000000 : 0x1AFFFFFF;
                fgColor = ThemeManager.textPrimary(light);
                break;
        }

        if (!TextUtils.isEmpty(btn.bg)) {
            bgColor = parseColor(btn.bg, light, bgColor);
            if (TextUtils.isEmpty(btn.color) && Color.alpha(bgColor) > 160 && isDarkColor(bgColor)) {
                fgColor = 0xFFFFFFFF;
            }
        }
        if (!TextUtils.isEmpty(btn.color)) {
            fgColor = parseColor(btn.color, light, fgColor);
        }
        if (!TextUtils.isEmpty(btn.borderColor)) {
            strokeColor = parseColor(btn.borderColor, light, strokeColor);
        }
        boolean bold = btn.bold != null ? btn.bold : defaultBold;
        tv.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setTextColor(fgColor);

        int radius = btn.radius > 0 ? btn.radius : 999;
        Drawable bg = roundedBox(ctx, bgColor, strokeColor != 0 ? strokeColor : ThemeManager.cardStroke(light), radius);
        if ("ghost".equals(v)) {
            bg = roundedBox(ctx, Color.TRANSPARENT, 0, radius);
        }
        UiKit.applyPressEffect(tv, bg, light, radius);
        tv.setAlpha(btn.disabled ? 0.42f : 1f);
        tv.setText(UiKit.parseRichText(btn.text == null ? "" : btn.text));
    }

    public static boolean isDarkColor(int color) {
        double luma = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color);
        return luma < 155;
    }

    public static View makeHairline(Context ctx, boolean light) {
        View v = new View(ctx);
        v.setBackgroundColor(ThemeManager.divider(light));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    public static View makeInsetHairline(Context ctx, boolean light) {
        return UiKit.makeInsetDivider(ctx, light);
    }

    public static String firstNonEmpty(String... values) {
        if (values == null) return "";
        for (String s : values) {
            if (s != null && !s.isEmpty()) return s;
        }
        return "";
    }
}
