package com.lilinnan.shortcutx.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * Calm, architectural canvas background:
 * - Light mode: refined cool alabaster (#F7F7F9 -> #F2F2F5)
 * - Dark mode: deep neutral obsidian (#0D0D11 -> #0A0A0D) with a barely perceptible top skylight wash
 * Keeps content effortless to read and lets floating frosted navigation feel genuinely layered.
 */
public class AuroraBackgroundView extends View {

    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSkylightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RadialGradient mSkylight;
    private int mW;
    private int mH;
    private boolean mLight;

    public AuroraBackgroundView(Context context) {
        super(context);
        mLight = ThemeManager.isLight(context);
    }

    public void setLightMode(boolean light) {
        if (mLight != light) {
            mLight = light;
            rebuildShaders();
            invalidate();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        mW = w;
        mH = h;
        rebuildShaders();
    }

    private void rebuildShaders() {
        if (mW <= 0 || mH <= 0) return;
        if (mLight) {
            mBasePaint.setShader(new LinearGradient(
                    0, 0, 0, mH,
                    new int[]{0xFFF7F7F9, 0xFFF5F5F7, 0xFFF0F1F4},
                    new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP
            ));
            mSkylight = new RadialGradient(
                    mW * 0.5f, 0f, mW * 0.95f,
                    new int[]{0x55FFFFFF, 0x00FFFFFF},
                    new float[]{0f, 1f},
                    Shader.TileMode.CLAMP
            );
        } else {
            mBasePaint.setShader(new LinearGradient(
                    0, 0, 0, mH,
                    new int[]{0xFF0E0E13, 0xFF0B0B0E, 0xFF09090C},
                    new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP
            ));
            mSkylight = new RadialGradient(
                    mW * 0.5f, -mH * 0.05f, mW * 0.9f,
                    new int[]{0x10FFFFFF, 0x00FFFFFF},
                    new float[]{0f, 1f},
                    Shader.TileMode.CLAMP
            );
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mW <= 0 || mH <= 0) return;
        canvas.drawRect(0, 0, mW, mH, mBasePaint);
        if (mSkylight != null) {
            mSkylightPaint.setShader(mSkylight);
            canvas.drawRect(0, 0, mW, mH, mSkylightPaint);
        }
    }
}
