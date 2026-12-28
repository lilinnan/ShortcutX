package com.lilinnan.shortcutx.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * Refined frosted-glass surface drawable with a physically plausible overhead hairline sheen.
 *
 * <p>Replaces the previous dual-corner 45-degree specular shader that caused harsh white flares
 * on opposing corners of every card and chip. Uses a crisp vertical gradient border (slightly
 * brighter along the top edge, settling softly toward the bottom) for calm architectural depth.</p>
 */
public class LiquidGlassRimDrawable extends Drawable {

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mInnerTopPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final RectF mStrokeRect = new RectF();
    private final RectF mInnerRect = new RectF();

    private final float mCornerRadiusPx;
    private final float mStrokeWidthPx;
    private final int mTopBorderColor;
    private final int mBottomBorderColor;
    private final boolean mDrawInnerHighlight;

    /** Default floating modal / sheet surface. */
    public LiquidGlassRimDrawable(Context ctx, boolean light, int cornerRadiusDp) {
        this(
                ctx,
                ThemeManager.modalSurface(light),
                ThemeManager.rimTop(light),
                light ? 0x70FFFFFF : 0x22FFFFFF,
                cornerRadiusDp,
                0.75f,
                0f,
                0f
        );
    }

    /**
     * Backward-compatible constructor. {@code specularColor} gently tints the top edge highlight
     * (automatically clamped to subtle alpha so cards never glow harshly).
     */
    public LiquidGlassRimDrawable(
            Context ctx,
            int fillColor,
            int ambientBorderColor,
            int specularColor,
            float cornerRadiusDp,
            float strokeWidthDp,
            float angleRad,
            float falloff
    ) {
        float density = ctx.getResources().getDisplayMetrics().density;
        mCornerRadiusPx = cornerRadiusDp * density;
        mStrokeWidthPx = Math.max(1f, Math.min(strokeWidthDp, 0.85f) * density);

        mFillPaint.setStyle(Paint.Style.FILL);
        mFillPaint.setColor(fillColor);

        boolean lightFill = isLightColor(fillColor);
        // Subtle vertical overhead edge: never bright sticker-white on corners
        mBottomBorderColor = ambientBorderColor;
        int clampedTopAlpha = lightFill
                ? Math.min(Color.alpha(ambientBorderColor) + 10, 0x24)
                : Math.min(Math.max(Color.alpha(ambientBorderColor), Color.alpha(specularColor) / 3), 0x28);
        int topRgb = lightFill ? (ambientBorderColor & 0x00FFFFFF) : 0x00FFFFFF;
        mTopBorderColor = (clampedTopAlpha << 24) | topRgb;

        mBorderPaint.setStyle(Paint.Style.STROKE);
        mBorderPaint.setStrokeWidth(mStrokeWidthPx);

        // Very faint inner top sheen only on dark translucent floating surfaces
        mDrawInnerHighlight = !lightFill && Color.alpha(specularColor) > 0;
        mInnerTopPaint.setStyle(Paint.Style.STROKE);
        mInnerTopPaint.setStrokeWidth(Math.max(1f, 0.5f * density));
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        mRect.set(bounds);
        float half = mStrokeWidthPx * 0.5f;
        mStrokeRect.set(
                bounds.left + half,
                bounds.top + half,
                bounds.right - half,
                bounds.bottom - half
        );
        float inset = mStrokeWidthPx + 0.5f;
        mInnerRect.set(
                bounds.left + inset,
                bounds.top + inset,
                bounds.right - inset,
                bounds.bottom - inset
        );
        if (bounds.height() > 0) {
            mBorderPaint.setShader(new LinearGradient(
                    0, mStrokeRect.top, 0, mStrokeRect.bottom,
                    mTopBorderColor, mBottomBorderColor,
                    Shader.TileMode.CLAMP
            ));
            if (mDrawInnerHighlight) {
                mInnerTopPaint.setShader(new LinearGradient(
                        0, mInnerRect.top, 0, mInnerRect.top + Math.min(bounds.height() * 0.35f, 64f),
                        0x14FFFFFF, 0x00FFFFFF,
                        Shader.TileMode.CLAMP
                ));
            }
        }
    }

    @Override
    public void draw(Canvas canvas) {
        if (mRect.isEmpty()) return;
        float r = Math.min(mCornerRadiusPx, Math.min(mRect.width(), mRect.height()) * 0.5f);
        if (Color.alpha(mFillPaint.getColor()) > 0) {
            canvas.drawRoundRect(mRect, r, r, mFillPaint);
        }
        if (Color.alpha(mTopBorderColor) > 0 || Color.alpha(mBottomBorderColor) > 0) {
            canvas.drawRoundRect(mStrokeRect, Math.max(0f, r - mStrokeWidthPx * 0.5f),
                    Math.max(0f, r - mStrokeWidthPx * 0.5f), mBorderPaint);
        }
        if (mDrawInnerHighlight && mInnerRect.width() > 4f && mInnerRect.height() > 4f) {
            float ir = Math.max(0f, r - mStrokeWidthPx);
            canvas.drawRoundRect(mInnerRect, ir, ir, mInnerTopPaint);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        mFillPaint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        mFillPaint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    private static boolean isLightColor(int color) {
        double luma = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color);
        return luma > 155;
    }
}
