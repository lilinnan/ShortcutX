package com.lilinnan.shortcutx;

import android.os.Bundle;
import android.view.Window;

import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;

/**
 * Shared base Activity for all ShortcutX full-screen pages.
 * Centralizes window chrome, safe edge-to-edge configuration (after DecorView installation),
 * and automatic light/dark status & navigation bar syncing.
 */
public abstract class BaseActivity extends FragmentActivity {

    protected boolean mIsLightTheme = false;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        mIsLightTheme = ThemeManager.isLight(this);
        // Install DecorView safely before configuring edge-to-edge & WindowInsetsController
        UiKit.configureEdgeToEdge(this, mIsLightTheme);
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean light = ThemeManager.isLight(this);
        if (light != mIsLightTheme) {
            mIsLightTheme = light;
            UiKit.configureEdgeToEdge(this, light);
            onThemeChanged(light);
        } else {
            UiKit.configureEdgeToEdge(this, light);
        }
    }

    protected void applyEdgeToEdge(boolean light) {
        mIsLightTheme = light;
        UiKit.configureEdgeToEdge(this, light);
    }

    /** Override in subclasses that need to rebuild views when theme changes while paused. */
    protected void onThemeChanged(boolean light) {
    }
}
