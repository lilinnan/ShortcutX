package com.lilinnan.shortcutx.ui;

import android.content.Context;
import android.graphics.Color;

/**
 * Material 3 / Material You tonal design tokens.
 *
 * <p>Provides a calm, high-contrast neutral surface hierarchy ({@code surface},
 * {@code surfaceContainerLow}, {@code surfaceContainer}, {@code surfaceContainerHigh})
 * paired with user-selectable Material You seed accent colors and derived tonal containers
 * ({@code primaryContainer}, {@code onPrimaryContainer}) across Light and Dark modes.</p>
 */
public final class ThemeManager {

    private static final String PREF = "shortcutx_prefs";
    private static final String KEY_LIGHT = "theme_light";
    private static final String KEY_ACCENT_INDEX = "theme_accent_index";

    /** Curated Material You seed accent presets (default index 6: Indigo Blue). */
    public static final String[] ACCENT_NAMES = {
            "翡翠绿", "森林绿", "薄荷青", "青碧",
            "湖蓝", "天青蓝", "克莱因蓝", "靛青",
            "鸢尾紫", "薰衣草", "绯红", "珊瑚红",
            "琥珀橙", "暖金", "陶土棕", "石墨灰"
    };
    public static final int[] ACCENT_LIGHT = {
            0xFF15803D, 0xFF166534, 0xFF059669, 0xFF0F766E,
            0xFF0369A1, 0xFF0284C7, 0xFF2563EB, 0xFF4F46E5,
            0xFF6D28D9, 0xFF7E22CE, 0xFFBE123C, 0xFFC2410C,
            0xFFB45309, 0xFFA16207, 0xFF9A3412, 0xFF3F3F46
    };
    public static final int[] ACCENT_DARK = {
            0xFF4ADE80, 0xFF6EE7B7, 0xFF34D399, 0xFF2DD4BF,
            0xFF38BDF8, 0xFF60A5FA, 0xFF7AA2F7, 0xFF818CF8,
            0xFFA78BFA, 0xFFC084FC, 0xFFFB7185, 0xFFFB923C,
            0xFFFBBF24, 0xFFFDE047, 0xFFFD9B63, 0xFFD4D4D8
    };

    private static final int DEFAULT_ACCENT_INDEX = 6; // Default indigo-blue seed
    private static volatile int sCachedAccentIndex = DEFAULT_ACCENT_INDEX;
    private static volatile boolean sAccentLoaded = false;

    public static final int WECHAT_GREEN = 0xFF16A34A;
    public static final int ACCENT = 0xFF2563EB;
    public static final int ACCENT_LINK = 0xFF2563EB;
    public static final int ACCENT_PURPLE = 0xFF6366F1;
    public static final int SUCCESS = 0xFF16A34A;
    public static final int WARN = 0xFFD97706;
    public static final int DANGER = 0xFFDC2626;

    private ThemeManager() {
    }

    private static void ensureAccentLoaded(Context context) {
        if (!sAccentLoaded && context != null) {
            int raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getInt(KEY_ACCENT_INDEX, DEFAULT_ACCENT_INDEX);
            sCachedAccentIndex = clampAccentIndex(raw);
            sAccentLoaded = true;
        }
    }

    private static int clampAccentIndex(int index) {
        if (index < 0 || index >= ACCENT_NAMES.length) return DEFAULT_ACCENT_INDEX;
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

    public static int onAccent(boolean light) {
        int c = accent(light);
        double luma = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c);
        return luma > 165 ? 0xFF0F1117 : 0xFFFFFFFF;
    }

    /** Material 3 tonal primaryContainer derived from the selected seed accent. */
    public static int primaryContainer(boolean light) {
        int base = light ? 0xFFFFFFFF : 0xFF1A1D24;
        return blend(base, accent(light), light ? 0.14f : 0.22f);
    }

    public static int onPrimaryContainer(boolean light) {
        return accent(light);
    }

    /** Material 3 tonal surface hierarchy. */
    public static int surface(boolean light) {
        return light ? 0xFFF6F8FB : 0xFF101216;
    }

    public static int surfaceContainerLow(boolean light) {
        return light ? 0xFFFFFFFF : 0xFF171A21;
    }

    public static int surfaceContainer(boolean light) {
        return light ? 0xFFF0F3F8 : 0xFF1D212A;
    }

    public static int surfaceContainerHigh(boolean light) {
        return light ? 0xFFE6EBF3 : 0xFF252A35;
    }

    public static int outlineVariant(boolean light) {
        return light ? 0x160F172A : 0x18FFFFFF;
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    public static int blend(int bg, int fg, float ratio) {
        float inv = 1f - ratio;
        int r = Math.round(Color.red(bg) * inv + Color.red(fg) * ratio);
        int g = Math.round(Color.green(bg) * inv + Color.green(fg) * ratio);
        int b = Math.round(Color.blue(bg) * inv + Color.blue(fg) * ratio);
        return Color.rgb(Math.min(255, Math.max(0, r)), Math.min(255, Math.max(0, g)), Math.min(255, Math.max(0, b)));
    }

    public static int danger(boolean light) {
        return light ? 0xFFDC2626 : 0xFFF87171;
    }

    public static int dangerContainer(boolean light) {
        return light ? 0xFFFEE2E2 : 0xFF3A1D22;
    }

    public static int warn(boolean light) {
        return light ? 0xFFD97706 : 0xFFFBBF24;
    }

    public static int link(boolean light) {
        return light ? 0xFF2563EB : 0xFF60A5FA;
    }

    // Legacy token aliases mapped cleanly to Material 3 tonal surfaces
    public static int canvasBg(boolean light) {
        return surface(light);
    }

    public static int textPrimary(boolean light) {
        return light ? 0xFF111827 : 0xFFF3F4F6;
    }

    public static int textSecondary(boolean light) {
        return light ? 0xFF4B5563 : 0xFF9CA3AF;
    }

    public static int textMuted(boolean light) {
        return light ? 0xFF6B7280 : 0xFF7B8394;
    }

    public static int cardTop(boolean light) {
        return surfaceContainerLow(light);
    }

    public static int cardBottom(boolean light) {
        return surfaceContainerLow(light);
    }

    public static int cardStroke(boolean light) {
        return outlineVariant(light);
    }

    public static int rimTop(boolean light) {
        return outlineVariant(light);
    }

    public static int rimBottom(boolean light) {
        return outlineVariant(light);
    }

    public static int modalSurface(boolean light) {
        return light ? 0xFCFFFFFF : 0xFA181B22;
    }

    public static int activeCardTop(boolean light) {
        return primaryContainer(light);
    }

    public static int activeCardBottom(boolean light) {
        return primaryContainer(light);
    }

    public static int activeCardStroke(boolean light) {
        return withAlpha(accent(light), light ? 0x40 : 0x4D);
    }

    public static int inputFill(boolean light) {
        return surfaceContainer(light);
    }

    public static int subtleFill(boolean light) {
        return surfaceContainer(light);
    }

    public static int headerOverlay(boolean light) {
        return surface(light);
    }

    public static int dockOverlay(boolean light) {
        return surfaceContainerLow(light);
    }

    public static int tabSelectedFill(boolean light) {
        return primaryContainer(light);
    }

    public static int tabSelectedStroke(boolean light) {
        return withAlpha(accent(light), light ? 0x3A : 0x44);
    }

    public static int divider(boolean light) {
        return outlineVariant(light);
    }
}
