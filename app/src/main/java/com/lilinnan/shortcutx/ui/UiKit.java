package com.lilinnan.shortcutx.ui;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.lilinnan.shortcutx.ui.liquid.LiquidGlassToggleView;
import com.lilinnan.shortcutx.ui.liquid.LiquidViews;
import com.lilinnan.shortcutx.ui.liquid.OnToggleChangedListener;

/**
 * Shared iOS 26 Liquid Glass UI kit.
 * Features iOS Inset Grouped frosted containers, capsule search bars, hairline separators,
 * shape-preserving spring press physics (identical pressed & resting morphology),
 * and Kyant0 LiquidToggle switches.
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
        final View decor = window.getDecorView(); // Must install DecorView before calling getInsetsController()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController ic = decor != null ? decor.getWindowInsetsController() : null;
            if (ic != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ic.setSystemBarsAppearance(light ? mask : 0, mask);
            } else if (decor != null) {
                decor.post(() -> {
                    android.view.WindowInsetsController delayed = decor.getWindowInsetsController();
                    if (delayed != null) {
                        int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        delayed.setSystemBarsAppearance(light ? mask : 0, mask);
                    }
                });
            }
        } else if (decor != null) {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (light && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (light && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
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
                float r = Math.min(radius, Math.min(v.getWidth(), v.getHeight()) * 0.5f);
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r);
            }
        });
        view.setClipToOutline(true);
    }

    public static void applyCapsuleOutline(View view) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                float r = Math.min(v.getWidth(), v.getHeight()) * 0.5f;
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r);
            }
        });
        view.setClipToOutline(true);
    }

    public static GradientDrawable glassSurface(Context ctx, int topColor, int bottomColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{topColor, bottomColor});
        bg.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) bg.setStroke(Math.max(1, dp(ctx, 1) / 2), strokeColor);
        return bg;
    }

    public static GradientDrawable gradientPill(Context ctx, int[] colors, int strokeColor) {
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors);
        bg.setCornerRadius(dp(ctx, 999));
        if (strokeColor != 0) bg.setStroke(Math.max(1, dp(ctx, 1) / 2), strokeColor);
        return bg;
    }

    public static GradientDrawable pill(Context ctx, int fillColor, int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(dp(ctx, 999));
        if (strokeColor != 0) bg.setStroke(Math.max(1, dp(ctx, 1) / 2), strokeColor);
        return bg;
    }

    /** Standard padded architectural card for standalone forms or blocks. */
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
        applyRoundedOutline(card, dp(ctx, 16));
        card.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(ctx, 12));
        card.setLayoutParams(lp);
        return card;
    }

    /** Applies clean iOS list-row press highlight (clipped by parent group card). */
    public static void applyPressEffect(View view, boolean light) {
        applyPressEffect(view, null, light, 0);
    }

    /**
     * Shape-preserving iOS press physics:
     * - For pills/buttons (content != null or radiusDp > 0): keeps the EXACT same background & shape
     *   in both pressed & resting states, using native StateListAnimator spring scale (0.965x) +
     *   gentle opacity dim (0.82f) — NEVER morphing corner radius or flashing a black rectangle.
     * - For flat list rows inside rounded cards (content == null && radiusDp == 0): uses a subtle
     *   iOS UITableViewCell selection highlight.
     */
    public static void applyPressEffect(View view, Drawable content, boolean light, int radiusDp) {
        if (content != null) {
            view.setBackground(content);
            if (radiusDp >= 900) {
                applyCapsuleOutline(view);
            } else if (radiusDp > 0) {
                applyRoundedOutline(view, dp(view.getContext(), radiusDp));
            }
            applyIosSpringPressAnimator(view);
            view.setClickable(true);
            return;
        }

        int pressedColor = light ? 0x10000000 : 0x16FFFFFF;
        GradientDrawable overlay = new GradientDrawable();
        overlay.setColor(pressedColor);
        if (radiusDp > 0) {
            overlay.setCornerRadius(dp(view.getContext(), radiusDp));
        }

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, overlay);
        sld.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        view.setBackground(sld);
        if (radiusDp > 0) {
            applyIosSpringPressAnimator(view);
        }
        view.setClickable(true);
    }

    /** Smooth iOS tactile press scale + subtle dim without changing drawable geometry. */
    public static void applyIosSpringPressAnimator(View view) {
        StateListAnimator sla = new StateListAnimator();

        AnimatorSet down = new AnimatorSet();
        down.playTogether(
                ObjectAnimator.ofFloat(view, View.SCALE_X, 0.965f),
                ObjectAnimator.ofFloat(view, View.SCALE_Y, 0.965f),
                ObjectAnimator.ofFloat(view, View.ALPHA, 0.82f)
        );
        down.setDuration(85);
        down.setInterpolator(new DecelerateInterpolator());

        AnimatorSet up = new AnimatorSet();
        up.playTogether(
                ObjectAnimator.ofFloat(view, View.SCALE_X, 1f),
                ObjectAnimator.ofFloat(view, View.SCALE_Y, 1f),
                ObjectAnimator.ofFloat(view, View.ALPHA, 1f)
        );
        up.setDuration(150);
        up.setInterpolator(new DecelerateInterpolator());

        sla.addState(new int[]{android.R.attr.state_pressed}, down);
        sla.addState(new int[]{}, up);
        view.setStateListAnimator(sla);
    }

    /** Calm inset grouped container (16dp corners, razor-fine uniform hairline, zero glare). */
    public static LinearLayout makeGroupCard(Context ctx, boolean light) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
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

    /** Clean iOS Inset Grouped cell row (52dp height, crisp SF-style proportions & chevron). */
    public static LinearLayout makeListRow(
            Context ctx, boolean light,
            String title, String subtitle,
            String rightValue, int rightValueColor,
            boolean showChevron
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 50));
        row.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
        applyPressEffect(row, light);

        LinearLayout left = new LinearLayout(ctx);
        left.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(ctx);
        t.setText(parseRichText(title));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTextColor(ThemeManager.textPrimary(light));
        t.setMaxLines(1);
        t.setEllipsize(TextUtils.TruncateAt.END);
        left.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(ctx);
            s.setText(parseRichText(subtitle));
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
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
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            v.setTextColor(rightValueColor);
            v.setMaxLines(1);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setMaxWidth(dp(ctx, 150));
            v.setPadding(dp(ctx, 8), 0, showChevron ? dp(ctx, 5) : 0, 0);
            row.addView(v);
        }

        if (showChevron) {
            TextView chev = new TextView(ctx);
            chev.setText("›");
            chev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
            chev.setTextColor(light ? 0x4C3C3C43 : 0x55EBEBF5);
            chev.setPadding(dp(ctx, 2), 0, 0, dp(ctx, 1));
            row.addView(chev);
        }
        return row;
    }

    /** Crisp 0.5dp iOS inset separator. */
    public static View makeInsetDivider(Context ctx, boolean light) {
        View v = new View(ctx);
        v.setBackgroundColor(ThemeManager.divider(light));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.setMargins(dp(ctx, 16), 0, 0, 0);
        v.setLayoutParams(lp);
        return v;
    }

    /** Official Kyant0/AndroidLiquidGlass iOS 26 LiquidToggle switch view (interactive glass droplet). */
    public static LiquidGlassToggleView makeToggleSwitch(Context ctx, boolean light, boolean checked) {
        return LiquidViews.createToggle(ctx, light, checked, null);
    }

    /** Official Kyant0/AndroidLiquidGlass iOS 26 LiquidToggle switch view with direct change listener. */
    public static LiquidGlassToggleView makeToggleSwitch(
            Context ctx, boolean light, boolean checked, OnToggleChangedListener listener
    ) {
        return LiquidViews.createToggle(ctx, light, checked, listener);
    }

    public static TextView makeSectionHeader(Context ctx, boolean light, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        tv.setTextColor(ThemeManager.textMuted(light));
        tv.setPadding(dp(ctx, 16), dp(ctx, 6), dp(ctx, 16), dp(ctx, 7));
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

    /** Clean tactile capsule action pill with shape-preserving spring press. */
    public static TextView makeActionPill(Context ctx, String text, int textColor, int fillColor, int strokeColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(textColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 16), dp(ctx, 11), dp(ctx, 16), dp(ctx, 11));
        Drawable bg = pill(ctx, fillColor, strokeColor);
        applyPressEffect(tv, bg, true, 999);
        return tv;
    }

    public static TextView makeGradientActionPill(Context ctx, String text, int[] colors) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(0xFFFFFFFF);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 16), dp(ctx, 11), dp(ctx, 16), dp(ctx, 11));
        applyPressEffect(tv, gradientPill(ctx, colors, 0x22FFFFFF), true, 999);
        return tv;
    }

    /** Clean compact capsule chip with crisp uniform hairline (no specular glare). */
    public static TextView makeSmallChip(Context ctx, String text, int textColor, int fillColor, int strokeColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(textColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6));
        Drawable bg = pill(ctx, fillColor, strokeColor);
        applyPressEffect(tv, bg, true, 999);
        return tv;
    }

    /** Calm recessed full-capsule search bar with vector magnifying glass icon. */
    public static EditText makeSearchInput(Context ctx, boolean light, String hint, String value) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(value);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        et.setTextColor(ThemeManager.textPrimary(light));
        et.setHintTextColor(ThemeManager.textMuted(light));
        et.setGravity(Gravity.CENTER_VERTICAL);
        et.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 16), dp(ctx, 10));
        et.setCompoundDrawablePadding(dp(ctx, 8));
        Drawable searchIcon = new SearchGlyphDrawable(ctx, ThemeManager.textMuted(light));
        int iconSz = dp(ctx, 15);
        searchIcon.setBounds(0, 0, iconSz, iconSz);
        et.setCompoundDrawables(searchIcon, null, null, null);
        et.setBackground(pill(ctx, ThemeManager.inputFill(light), ThemeManager.cardStroke(light)));
        applyCapsuleOutline(et);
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
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        et.setTypeface(isPassword ? Typeface.MONOSPACE : Typeface.DEFAULT);
        if (isPassword) {
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setTextColor(ThemeManager.textPrimary(light));
        et.setHintTextColor(ThemeManager.textMuted(light));
        et.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10));
        et.setBackground(glassSurface(
                ctx,
                ThemeManager.inputFill(light),
                ThemeManager.inputFill(light),
                ThemeManager.cardStroke(light),
                12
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

    /** Crisp minimal SF-style magnifying glass icon for iOS capsule search bars. */
    private static final class SearchGlyphDrawable extends Drawable {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int mSize;

        SearchGlyphDrawable(Context ctx, int color) {
            float d = ctx.getResources().getDisplayMetrics().density;
            mSize = (int) (16f * d);
            mPaint.setColor(color);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(1.7f * d);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            int w = getBounds().width() > 0 ? getBounds().width() : mSize;
            int h = getBounds().height() > 0 ? getBounds().height() : mSize;
            float cx = w * 0.43f;
            float cy = h * 0.43f;
            float r = w * 0.28f;
            canvas.drawCircle(cx, cy, r, mPaint);
            float start = r * 0.72f;
            canvas.drawLine(cx + start, cy + start, w * 0.86f, h * 0.86f, mPaint);
        }

        @Override public void setAlpha(int alpha) { mPaint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { mPaint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return mSize; }
        @Override public int getIntrinsicHeight() { return mSize; }
    }
}
