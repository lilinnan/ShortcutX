package com.lilinnan.shortcutx;

import android.app.ActivityManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Choreographer;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

import androidx.activity.ComponentActivity;

import com.lilinnan.shortcutx.dialog.DialogManager;
import com.lilinnan.shortcutx.dialog.DialogModalView;
import com.lilinnan.shortcutx.dialog.DialogSession;
import com.lilinnan.shortcutx.ui.UiKit;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Thin Single-Host translucent Activity for ShortcutX's declarative dialog engine ({@code api.ui}).
 *
 * <p>Each running script ({@code runToken}) owns at most ONE {@code OverlayDialogActivity} instance
 * that hosts a stack of {@link DialogModalView} layers inside a single {@link FrameLayout}.
 * Sequential dialogs ({@code loading -> review -> result}) and stacked modals ({@code confirm} over
 * {@code review}) reuse this single Activity with zero Activity relaunch flicker and zero
 * {@code finishAndRemoveTask} races.</p>
 */
public class OverlayDialogActivity extends ComponentActivity implements DialogModalView.HostCallbacks {

    private static final String TAG = "ShortcutX-Dialog";
    private static final int EXTRA_FLAG_IS_NO_SCREENSHOT = 0x00800000;
    private static final PathInterpolator SCRIM_EASE_OUT = new PathInterpolator(0.20f, 0.92f, 0.25f, 1f);
    private static final PathInterpolator SCRIM_EASE_IN = new PathInterpolator(0.4f, 0f, 1f, 1f);

    public static final String EXTRA_HOST_TOKEN = "host_token";

    private String mRunToken = "";
    private FrameLayout mRootFrame;
    private View mHostScrim;
    private FrameLayout mLayerContainer;
    private final List<DialogModalView> mLayers = new ArrayList<>();

    private boolean mResumed = false;
    private boolean mHostClosing = false;
    private boolean mHiddenForScreenshot = false;
    private boolean mNativeSkipApplied = false;
    private boolean mLastAppliedSkipState = false;
    private boolean mFirstFrameCommitted = false;
    private boolean mEnterTriggerScheduled = false;
    private float mTargetScrimAlpha = 0f;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0);
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);

        mRunToken = getIntent() != null ? getIntent().getStringExtra(EXTRA_HOST_TOKEN) : "";
        if (mRunToken == null) mRunToken = "";

        List<DialogSession> initialSessions = DialogManager.attachHost(mRunToken, this);
        if (initialSessions.isEmpty()) {
            finishHostInternal();
            return;
        }

        configureWindow();

        // Full-bleed edge-to-edge root: mHostScrim covers status bar, cutout, and navigation bar.
        mRootFrame = new FrameLayout(this);
        mRootFrame.setBackgroundColor(Color.TRANSPARENT);
        mRootFrame.setFitsSystemWindows(false);

        mHostScrim = new View(this);
        mHostScrim.setBackgroundColor(Color.BLACK);
        mHostScrim.setAlpha(0f);
        mRootFrame.addView(mHostScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mLayerContainer = new FrameLayout(this);
        mLayerContainer.setBackgroundColor(Color.TRANSPARENT);
        mLayerContainer.setFitsSystemWindows(false);
        mRootFrame.addView(mLayerContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(mRootFrame);

        for (DialogSession s : initialSessions) {
            mountSessionOnUiThread(s);
        }
        syncHostWindowFlags();
        scheduleSynchronizedInitialEnter();
        if (wantsExcludeFromScreenshot() && !mNativeSkipApplied && DialogManager.isScreenshotInFlight()) {
            setHiddenForScreenshot(true, null);
        }
    }

    /**
     * Waits until Frame 0 (transparent initial layout + Compose warmup + SurfaceFlinger commit)
     * has actually been submitted by RenderThread via {@code registerFrameCommitCallback}, then
     * triggers BOTH the full-bleed dim scrim and initial dialog card(s) on the exact next VSYNC.
     */
    private void scheduleSynchronizedInitialEnter() {
        if (mFirstFrameCommitted || mEnterTriggerScheduled || mRootFrame == null) return;
        mEnterTriggerScheduled = true;

        final Runnable fireEnter = () -> {
            if (mFirstFrameCommitted || mHostClosing) return;
            mFirstFrameCommitted = true;
            mEnterTriggerScheduled = false;
            mRootFrame.postOnAnimation(() -> {
                if (mHostClosing) return;
                syncHostScrim(true);
                for (DialogModalView layer : mLayers) {
                    layer.startPendingEnterAnimation();
                }
            });
        };

        mRootFrame.getViewTreeObserver().registerFrameCommitCallback(fireEnter);
        // Safety fallback in case the window opens off-screen / screen-off.
        mRootFrame.postDelayed(fireEnter, 180);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Any newly queued sessions for this runToken are mounted directly via mountSession().
    }

    public String getRunToken() {
        return mRunToken;
    }

    public boolean isHostClosing() {
        return mHostClosing;
    }

    @Override
    public boolean isHostResumed() {
        return mResumed;
    }

    @Override
    public boolean isHostFirstFrameCommitted() {
        return mFirstFrameCommitted;
    }

    // =========================================================================
    // Layer Stack Management (invoked by DialogManager on Main thread)
    // =========================================================================

    public void mountSession(final DialogSession session) {
        if (session == null) return;
        runOnUiThread(() -> {
            if (mHostClosing || isFinishing() || isDestroyed()) {
                session.markClosed(DialogSession.CLOSE_REASON_HOST);
                return;
            }
            mountSessionOnUiThread(session);
        });
    }

    private void mountSessionOnUiThread(DialogSession session) {
        if (!session.isOpen()) return;
        for (DialogModalView existing : mLayers) {
            if (existing.getSession() == session) return;
        }
        boolean isStacked = hasActiveVisibleLayer();
        DialogModalView view = new DialogModalView(this, session, this, isStacked);
        mLayers.add(view);
        mLayerContainer.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        updateTaskLabel(view.getCurrentTitle());
        syncHostWindowFlags();
        syncHostScrim(true);
    }

    private boolean hasActiveVisibleLayer() {
        for (DialogModalView layer : mLayers) {
            if (!layer.isClosing()) return true;
        }
        return false;
    }

    private float computeTargetScrimAlpha() {
        float maxDim = 0f;
        for (DialogModalView layer : mLayers) {
            if (!layer.isClosing()) {
                float d = layer.getSession().spec.dim;
                if (d > maxDim) maxDim = d;
            }
        }
        return Math.max(0f, Math.min(1f, maxDim));
    }

    private boolean wantsImmediateScrim() {
        for (DialogModalView layer : mLayers) {
            if (!layer.isClosing() && "none".equals(layer.getSession().spec.animation)) {
                return true;
            }
        }
        return false;
    }

    private void syncHostScrim(boolean animate) {
        if (mHostScrim == null) return;
        final float targetAlpha = computeTargetScrimAlpha();
        mTargetScrimAlpha = targetAlpha;

        if (!animate || (targetAlpha > 0f && wantsImmediateScrim())) {
            mHostScrim.animate().cancel();
            mHostScrim.setAlpha(targetAlpha);
            return;
        }

        // Hold at alpha=0 until Frame 0 is committed so the fade-in never burns out off-screen.
        if (!mFirstFrameCommitted && targetAlpha > 0f) {
            mHostScrim.animate().cancel();
            mHostScrim.setAlpha(0f);
            scheduleSynchronizedInitialEnter();
            return;
        }

        boolean fadingOut = targetAlpha < mHostScrim.getAlpha();
        long dur = fadingOut ? 195 : 280;
        PathInterpolator interp = fadingOut ? SCRIM_EASE_IN : SCRIM_EASE_OUT;

        mHostScrim.animate().cancel();
        if (Math.abs(mHostScrim.getAlpha() - targetAlpha) < 0.005f) {
            mHostScrim.setAlpha(targetAlpha);
            return;
        }
        mHostScrim.animate()
                .alpha(targetAlpha)
                .setDuration(dur)
                .setInterpolator(interp)
                .start();
    }

    /** Immediately tears down all layers and removes this host's Recents card. */
    public void finishHostNow() {
        runOnUiThread(() -> {
            if (mHostClosing) {
                finishHostInternal();
                return;
            }
            mHostClosing = true;
            for (DialogModalView layer : new ArrayList<>(mLayers)) {
                layer.dispose();
            }
            mLayers.clear();
            if (mLayerContainer != null) mLayerContainer.removeAllViews();
            finishHostInternal();
        });
    }

    private void finishHostInternal() {
        mHostClosing = true;
        try {
            finishAndRemoveTask();
        } catch (Throwable t) {
            finish();
        }
    }

    // =========================================================================
    // DialogModalView.HostCallbacks
    // =========================================================================

    @Override
    public void onLayerTitleChanged(DialogModalView layer, String title) {
        if (!mLayers.isEmpty() && mLayers.get(mLayers.size() - 1) == layer) {
            updateTaskLabel(title);
        }
    }

    @Override
    public void onLayerFlagsChanged(DialogModalView layer) {
        syncHostWindowFlags();
        syncHostScrim(true);
    }

    @Override
    public void onLayerClosing(DialogModalView layer, boolean immediate) {
        syncHostScrim(!immediate);
    }

    @Override
    public void onMinimizeRequested() {
        if (mHostClosing || isFinishing() || isDestroyed()) return;
        try {
            moveTaskToBack(true);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onLayerClosed(DialogModalView layer) {
        mLayers.remove(layer);
        if (mLayerContainer != null) {
            mLayerContainer.removeView(layer);
        }
        if (!mLayers.isEmpty()) {
            DialogModalView top = mLayers.get(mLayers.size() - 1);
            updateTaskLabel(top.getCurrentTitle());
            syncHostWindowFlags();
            syncHostScrim(true);
        } else {
            syncHostScrim(true);
            DialogManager.onHostStackEmpty(mRunToken, this);
        }
    }

    // =========================================================================
    // Window Configuration, Dynamic Screenshot Exclusion & Flags
    // =========================================================================

    private void configureWindow() {
        Window w = getWindow();
        if (w == null) return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarContrastEnforced(false);
        w.setNavigationBarContrastEnforced(false);

        WindowManager.LayoutParams lp = w.getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        w.setAttributes(lp);

        View decor = w.getDecorView();
        if (decor != null) {
            WindowInsetsController ic = decor.getWindowInsetsController();
            if (ic != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                // Keep light (white) status/nav icons readable over the dark dim scrim.
                ic.setSystemBarsAppearance(0, mask);
            }
        }
    }

    private void updateTaskLabel(String title) {
        String label = !TextUtils.isEmpty(title) ? title : "ShortcutX 脚本";
        try {
            setTaskDescription(new ActivityManager.TaskDescription.Builder().setLabel(label).build());
        } catch (Throwable ignored) {
        }
    }

    /** True when at least one active modal layer requests screenshot exclusion. */
    public boolean wantsExcludeFromScreenshot() {
        for (DialogModalView layer : mLayers) {
            if (!layer.isClosing() && layer.getSession().spec.excludeFromScreenshot) {
                return true;
            }
        }
        return false;
    }

    /** True when native SurfaceControl SKIP_SCREENSHOT is confirmed active for the current skip state. */
    public boolean isNativeSkipScreenshotActive() {
        return mNativeSkipApplied && mLastAppliedSkipState;
    }

    private void syncHostWindowFlags() {
        Window w = getWindow();
        if (w == null) return;

        boolean wantSecure = false;
        boolean wantSkip = false;
        for (DialogModalView layer : mLayers) {
            if (layer.isClosing()) continue;
            if (layer.getSession().spec.secure) wantSecure = true;
            if (layer.getSession().spec.excludeFromScreenshot) wantSkip = true;
        }

        if (wantSecure) w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else w.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);

        applyMiuiExtraSkipFlag(w, wantSkip);
        applySurfaceSkipScreenshot(wantSkip);
    }

    private static void applyMiuiExtraSkipFlag(Window w, boolean skip) {
        try {
            HiddenApiBypass.invoke(Window.class, w, "setExtraFlags",
                    skip ? EXTRA_FLAG_IS_NO_SCREENSHOT : 0, EXTRA_FLAG_IS_NO_SCREENSHOT);
            return;
        } catch (Throwable ignored) {
        }
        try {
            WindowManager.LayoutParams lp = w.getAttributes();
            for (Field f : HiddenApiBypass.getInstanceFields(WindowManager.LayoutParams.class)) {
                if ("extraFlags".equals(f.getName())) {
                    f.setAccessible(true);
                    int cur = f.getInt(lp);
                    int next = skip ? (cur | EXTRA_FLAG_IS_NO_SCREENSHOT) : (cur & ~EXTRA_FLAG_IS_NO_SCREENSHOT);
                    f.setInt(lp, next);
                    w.setAttributes(lp);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean applySurfaceSkipScreenshot(boolean skip) {
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor == null) return false;
        try {
            Object vri = HiddenApiBypass.invoke(View.class, decor, "getViewRootImpl");
            if (vri == null) return false;
            Object scObj = HiddenApiBypass.invoke(vri.getClass(), vri, "getSurfaceControl");
            if (scObj instanceof SurfaceControl) {
                SurfaceControl sc = (SurfaceControl) scObj;
                if (sc.isValid()) {
                    try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                        HiddenApiBypass.invoke(SurfaceControl.Transaction.class, tx,
                                "setSkipScreenshot", sc, skip);
                        tx.apply();
                        mNativeSkipApplied = true;
                        mLastAppliedSkipState = skip;
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "SurfaceControl.setSkipScreenshot(" + skip + ") failed: " + t.getMessage());
        }
        return false;
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        syncHostWindowFlags();
        final View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null && !mNativeSkipApplied) {
            decor.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    if (applySurfaceSkipScreenshot(wantsExcludeFromScreenshot()) || mHostClosing) {
                        decor.getViewTreeObserver().removeOnPreDrawListener(this);
                    }
                    return true;
                }
            });
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !mHostClosing) {
            syncHostWindowFlags();
        }
    }

    /**
     * Fallback soft-hide used only when native SurfaceControl SKIP_SCREENSHOT is not yet active.
     */
    public void setHiddenForScreenshot(boolean hidden, final Runnable onFrameCommitted) {
        if (mRootFrame == null) {
            if (onFrameCommitted != null) onFrameCommitted.run();
            return;
        }
        mHiddenForScreenshot = hidden;
        Window w = getWindow();
        if (hidden) {
            if (w != null) {
                try {
                    WindowManager.LayoutParams lp = w.getAttributes();
                    lp.alpha = 0f;
                    w.setAttributes(lp);
                } catch (Throwable ignored) {
                }
            }
            mRootFrame.setVisibility(View.INVISIBLE);
            mRootFrame.invalidate();
            if (onFrameCommitted != null) {
                Choreographer ch = Choreographer.getInstance();
                ch.postFrameCallback(t1 -> ch.postFrameCallback(t2 -> onFrameCommitted.run()));
            }
        } else {
            if (mHostClosing) {
                if (onFrameCommitted != null) onFrameCommitted.run();
                return;
            }
            if (w != null) {
                try {
                    WindowManager.LayoutParams lp = w.getAttributes();
                    lp.alpha = 1f;
                    w.setAttributes(lp);
                } catch (Throwable ignored) {
                }
            }
            mRootFrame.setVisibility(View.VISIBLE);
            mRootFrame.invalidate();
            if (onFrameCommitted != null) onFrameCommitted.run();
        }
    }

    // =========================================================================
    // Activity Lifecycle
    // =========================================================================

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        if (mHostClosing || mLayers.isEmpty()) {
            finishHostInternal();
        }
    }

    @Override
    protected void onPause() {
        mResumed = false;
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        for (int i = mLayers.size() - 1; i >= 0; i--) {
            DialogModalView layer = mLayers.get(i);
            if (!layer.isClosing()) {
                layer.handleSystemBack();
                return;
            }
        }
        finishHostInternal();
    }

    @Override
    protected void onDestroy() {
        for (DialogModalView layer : new ArrayList<>(mLayers)) {
            layer.dispose();
            layer.getSession().markClosed(DialogSession.CLOSE_REASON_HOST);
        }
        mLayers.clear();
        DialogManager.onHostDestroyed(mRunToken, this);
        super.onDestroy();
    }
}
