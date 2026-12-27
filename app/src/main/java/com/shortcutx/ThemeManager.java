package com.shortcutx;

import android.content.Context;

/**
 * Simple light/dark aurora glass theme manager.
 */
public final class ThemeManager {

    private static final String PREF = "shortcutx_prefs";
    private static final String KEY_LIGHT = "theme_light";

    private ThemeManager() {
    }

    public static boolean isLight(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_LIGHT, false);
    }

    public static void toggle(Context context) {
        boolean next = !isLight(context);
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY_LIGHT, next).apply();
    }

    public static int textPrimary(boolean light) {
        return light ? 0xFF0F172A : 0xFFF8FAFC;
    }

    public static int textSecondary(boolean light) {
        return light ? 0xFF334155 : 0xB8E2E8F0;
    }

    public static int textMuted(boolean light) {
        return light ? 0xFF64748B : 0x80CBD5E1;
    }

    public static int cardTop(boolean light) {
        return light ? 0xCCFFFFFF : 0x2EFFFFFF;
    }

    public static int cardBottom(boolean light) {
        return light ? 0x99F1F5F9 : 0x12FFFFFF;
    }

    public static int cardStroke(boolean light) {
        return light ? 0xCCFFFFFF : 0x42FFFFFF;
    }

    public static int headerOverlay(boolean light) {
        return light ? 0x66FFFFFF : 0x2A0F172A;
    }

    public static int dockOverlay(boolean light) {
        return light ? 0x77FFFFFF : 0x300F172A;
    }

    public static int tabSelectedFill(boolean light) {
        return light ? 0xCCFFFFFF : 0x44FFFFFF;
    }

    public static int tabSelectedStroke(boolean light) {
        return light ? 0xFFCBD5E1 : 0x77FFFFFF;
    }

    public static int divider(boolean light) {
        return light ? 0x220F172A : 0x33FFFFFF;
    }
}
