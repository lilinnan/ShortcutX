package com.shortcutx.ui;

import android.content.Context;

/**
 * WeChat × Liquid Glass design tokens.
 * Restrained neutral glass surfaces paired with signature WeChat Emerald Green (#07C160).
 */
public final class ThemeManager {

    private static final String PREF = "shortcutx_prefs";
    private static final String KEY_LIGHT = "theme_light";

    /** Signature WeChat Emerald Green */
    public static final int WECHAT_GREEN = 0xFF07C160;
    public static final int ACCENT = WECHAT_GREEN;
    public static final int ACCENT_LINK = 0xFF576B95;
    public static final int ACCENT_PURPLE = 0xFF059669;
    public static final int SUCCESS = 0xFF07C160;
    public static final int WARN = 0xFFFA9D3B;
    public static final int DANGER = 0xFFFA5151;

    private ThemeManager() {
    }

    public static boolean isLight(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_LIGHT, false);
    }

    public static void setLight(Context context, boolean light) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY_LIGHT, light).apply();
    }

    public static void toggle(Context context) {
        setLight(context, !isLight(context));
    }

    public static int accent(boolean light) {
        return light ? 0xFF07C160 : 0xFF22C55E;
    }

    public static int link(boolean light) {
        return light ? 0xFF576B95 : 0xFF7DD3FC;
    }

    public static int textPrimary(boolean light) {
        return light ? 0xFF191919 : 0xFFF2F5F7;
    }

    public static int textSecondary(boolean light) {
        return light ? 0xFF666666 : 0xA8DCE4EA;
    }

    public static int textMuted(boolean light) {
        return light ? 0xFF999999 : 0x70B8C4CE;
    }

    public static int cardTop(boolean light) {
        return light ? 0xDCFFFFFF : 0x20FFFFFF;
    }

    public static int cardBottom(boolean light) {
        return light ? 0xC4FFFFFF : 0x11FFFFFF;
    }

    public static int cardStroke(boolean light) {
        return light ? 0xF0FFFFFF : 0x2AFFFFFF;
    }

    public static int activeCardTop(boolean light) {
        return light ? 0xE6FFFFFF : 0x2607C160;
    }

    public static int activeCardBottom(boolean light) {
        return light ? 0xCCEFFDF5 : 0x1407C160;
    }

    public static int activeCardStroke(boolean light) {
        return light ? 0x6607C160 : 0x5522C55E;
    }

    public static int inputFill(boolean light) {
        return light ? 0xCCFFFFFF : 0x1AFFFFFF;
    }

    public static int subtleFill(boolean light) {
        return light ? 0x10000000 : 0x18FFFFFF;
    }

    public static int headerOverlay(boolean light) {
        return light ? 0xA8F2F4F7 : 0x550A0F12;
    }

    public static int dockOverlay(boolean light) {
        return light ? 0xB8FFFFFF : 0x550C1216;
    }

    public static int tabSelectedFill(boolean light) {
        return light ? 0x1A07C160 : 0x2622C55E;
    }

    public static int tabSelectedStroke(boolean light) {
        return light ? 0x3307C160 : 0x4422C55E;
    }

    public static int divider(boolean light) {
        return light ? 0x14000000 : 0x1CFFFFFF;
    }
}
