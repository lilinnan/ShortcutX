package com.shortcutx;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * Rich ambient aurora mesh background supporting both Deep Aurora (dark) and Cloud Glass (light).
 */
public class AuroraBackgroundView extends View {

    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOrbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RadialGradient mOrb1;
    private RadialGradient mOrb2;
    private RadialGradient mOrb3;
    private RadialGradient mOrb4;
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
                    0, 0, mW * 0.4f, mH,
                    new int[]{0xFFEFF6FF, 0xFFF5F3FF, 0xFFE0F2FE},
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP
            ));
            mOrb1 = new RadialGradient(mW * 0.12f, mH * 0.10f, mW * 0.78f,
                    new int[]{0x9993C5FD, 0x33A5B4FC, 0x00000000},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
            mOrb2 = new RadialGradient(mW * 0.92f, mH * 0.24f, mW * 0.72f,
                    new int[]{0x88D8B4FE, 0x33F9A8D4, 0x00000000},
                    new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
            mOrb3 = new RadialGradient(mW * 0.18f, mH * 0.72f, mW * 0.80f,
                    new int[]{0x8867E8F9, 0x2293C5FD, 0x00000000},
                    new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP);
            mOrb4 = new RadialGradient(mW * 0.86f, mH * 0.88f, mW * 0.68f,
                    new int[]{0x88FBCFE8, 0x22C4B5FD, 0x00000000},
                    new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP);
        } else {
            mBasePaint.setShader(new LinearGradient(
                    0, 0, mW * 0.4f, mH,
                    new int[]{0xFF0A0F24, 0xFF111834, 0xFF090D1C},
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP
            ));
            mOrb1 = new RadialGradient(mW * 0.12f, mH * 0.10f, mW * 0.78f,
                    new int[]{0x993B82F6, 0x336366F1, 0x00000000},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
            mOrb2 = new RadialGradient(mW * 0.92f, mH * 0.24f, mW * 0.72f,
                    new int[]{0x99A855F7, 0x33EC4899, 0x00000000},
                    new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
            mOrb3 = new RadialGradient(mW * 0.18f, mH * 0.72f, mW * 0.80f,
                    new int[]{0x7706B6D4, 0x223B82F6, 0x00000000},
                    new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP);
            mOrb4 = new RadialGradient(mW * 0.86f, mH * 0.88f, mW * 0.68f,
                    new int[]{0x88EC4899, 0x227C3AED, 0x00000000},
                    new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mW <= 0 || mH <= 0) return;
        canvas.drawRect(0, 0, mW, mH, mBasePaint);
        if (mOrb1 != null) { mOrbPaint.setShader(mOrb1); canvas.drawRect(0, 0, mW, mH, mOrbPaint); }
        if (mOrb2 != null) { mOrbPaint.setShader(mOrb2); canvas.drawRect(0, 0, mW, mH, mOrbPaint); }
        if (mOrb3 != null) { mOrbPaint.setShader(mOrb3); canvas.drawRect(0, 0, mW, mH, mOrbPaint); }
        if (mOrb4 != null) { mOrbPaint.setShader(mOrb4); canvas.drawRect(0, 0, mW, mH, mOrbPaint); }
    }
}
