package com.lilinnan.shortcutx.ui;

import android.content.Context;

/**
 * Refined architectural frosted-glass design tokens.
 * Single source of truth for both the app UI and the exposed dialog API ({@code api.ui}),
 * with user-selectable accent color presets persisted in SharedPreferences.
 */
public final class ThemeManager {

    private static final String PREF = "shortcutx_prefs";
    private static final String KEY_LIGHT = "theme_light";
    private static final String KEY_ACCENT_INDEX = "theme_accent_index";

    /** Curated, calm accent color presets: name, light-mode color, dark-mode color. */
    public static final String[] ACCENT_NAMES = {
            "翡翠绿", "森林绿", "薄荷青", "青碧",
            "湖蓝", "天青蓝", "克莱因蓝", "靛青",
            "鸢尾紫", "薰衣草", "绯红", "珊瑚红",
            "琥珀橙", "暖金", "陶土棕", "石墨灰"
    };
    public static final int[] ACCENT_LIGHT = {
            0xFF1B9E47, 0xFF15803D, 0xFF059669, 0xFF0D9488,
            0xFF0891B2, 0xFF0284C7, 0xFF2563EB, 0xFF4F46E5,
            0xFF7C3AED, 0xFF9333EA, 0xFFE11D48, 0xFFEA580C,
            0xFFD97706, 0xFFB45309, 0xFF9A3412, 0xFF3F3F46
    };
    public static final int[] ACCENT_DARK = {
            0xFF32C95D, 0xFF4ADE80, 0xFF34D399, 0xFF2DD4BF,
            0xFF22D3EE, 0xFF38BDF8, 0xFF60A5FA, 0xFF818CF8,
            0xFFA78BFA, 0xFFC084FC, 0xFFFB7185, 0xFFFB923C,
            0xFFF5A524, 0xFFFBBF24, 0xFFD97757, 0xFFD4D4D8
    };

    private static volatile int sCachedAccentIndex = 0;
    private static volatile boolean sAccentLoaded = false;

    /** Semantic fallback constants (kept for source compatibility). */
    public static final int WECHAT_GREEN = 0xFF1FAA4E;
    public static final int ACCENT = WECHAT_GREEN;
    public static final int ACCENT_LINK = 0xFF2563EB;
    public static final int ACCENT_PURPLE = 0xFF32C95D;
    public static final int SUCCESS = 0xFF1FAA4E;
    public static final int WARN = 0xFFD97706;
    public static final int DANGER = 0xFFE53935;

    private ThemeManager() {
    }

    private static void ensureAccentLoaded(Context context) {
        if (!sAccentLoaded && context != null) {
            int raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getInt(KEY_ACCENT_INDEX, 0);
            sCachedAccentIndex = clampAccentIndex(raw);
            sAccentLoaded = true;
        }
    }

    private static int clampAccentIndex(int index) {
        if (index < 0 || index >= ACCENT_NAMES.length) return 0;
        return index;
    }

    public static boolean isLight(Context context) {
        ensureAccentLoaded(context);
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_LIGHT, false);
    }

    public static void setLight(Context context, boolean light) {
        ensureAccentLoaded(context);
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY_LIGHT, light).apply();
    }

    public static void toggle(Context context) {
        setLight(context, !isLight(context));
    }

    public static int getAccentIndex(Context context) {
        ensureAccentLoaded(context);
        return sCachedAccentIndex;
    }

    public static void setAccentIndex(Context context, int index) {
        int clamped = clampAccentIndex(index);
        sCachedAccentIndex = clamped;
        sAccentLoaded = true;
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(KEY_ACCENT_INDEX, clamped).apply();
    }

    public static String getAccentName(Context context) {
        return ACCENT_NAMES[getAccentIndex(context)];
    }

    public static int accent(Context context, boolean light) {
        ensureAccentLoaded(context);
        return accent(light);
    }

    public static int accent(boolean light) {
        int idx = clampAccentIndex(sCachedAccentIndex);
        return light ? ACCENT_LIGHT[idx] : ACCENT_DARK[idx];
    }

    /** Text color readable on top of a solid {@link #accent(boolean)} background. */
    public static int onAccent(boolean light) {
        int c = accent(light);
        int r = (c >> 16) & 0xFF;
        int g = (c >> 8) & 0xFF;
        int b = c & 0xFF;
        double luma = 0.299 * r + 0.587 * g + 0.114 * b;
        return luma > 175 ? 0xFF111216 : 0xFFFFFFFF;
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    public static int danger(boolean light) {
        return light ? 0xFFDC2626 : 0xFFFF5A52;
    }

    public static int warn(boolean light) {
        return light ? 0xFFD97706 : 0xFFF5A524;
    }

    public static int link(boolean light) {
        return light ? 0xFF2563EB : 0xFF60A5FA;
    }

    public static int canvasBg(boolean light) {
        return light ? 0xFFF5F5F7 : 0xFF0B0B0E;
    }

    public static int textPrimary(boolean light) {
        return light ? 0xFF111216 : 0xFFF4F4F6;
    }

    public static int textSecondary(boolean light) {
        return light ? 0xFF5C606B : 0xFFA1A1AA;
    }

    public static int textMuted(boolean light) {
        return light ? 0xFF8B8F9A : 0xFF71717A;
    }

    /** Calm elevated surface for cards and grouped lists. */
    public static int cardTop(boolean light) {
        return light ? 0xFFFFFFFF : 0xFF16161B;
    }

    public static int cardBottom(boolean light) {
        return light ? 0xFFFFFFFF : 0xFF15151A;
    }

    /** Whisper-fine hairline border for cards. */
    public static int cardStroke(boolean light) {
        return light ? 0x10000000 : 0x14FFFFFF;
    }

    /** Subtle top-edge ambient light tint for elevated dark/floating surfaces. */
    public static int rimTop(boolean light) {
        return light ? 0x14000000 : 0x24FFFFFF;
    }

    public static int rimBottom(boolean light) {
        return light ? 0x0C000000 : 0x0AFFFFFF;
    }

    /** Translucent frosted surface reserved strictly for floating modals & sheets. */
    public static int modalSurface(boolean light) {
        return light ? 0xF7FFFFFF : 0xF018181D;
    }

    public static int activeCardTop(boolean light) {
        return withAlpha(accent(light), light ? 0x12 : 0x1A);
    }

    public static int activeCardBottom(boolean light) {
        return withAlpha(accent(light), light ? 0x0A : 0x10);
    }

    public static int activeCardStroke(boolean light) {
        return withAlpha(accent(light), light ? 0x33 : 0x3A);
    }

    /** Recessed neutral fill for inputs and search bars. */
    public static int inputFill(boolean light) {
        return light ? 0x0D000000 : 0x12FFFFFF;
    }

    public static int subtleFill(boolean light) {
        return light ? 0x0A000000 : 0x12FFFFFF;
    }

    public static int headerOverlay(boolean light) {
        return light ? 0xCCF5F5F7 : 0xCC0B0B0E;
    }

    public static int dockOverlay(boolean light) {
        return light ? 0xC8FFFFFF : 0xB818181D;
    }

    public static int tabSelectedFill(boolean light) {
        return withAlpha(accent(light), light ? 0x18 : 0x22);
    }

    public static int tabSelectedStroke(boolean light) {
        return withAlpha(accent(light), light ? 0x2E : 0x36);
    }

    public static int divider(boolean light) {
        return light ? 0x0E000000 : 0x12FFFFFF;
    }
}
