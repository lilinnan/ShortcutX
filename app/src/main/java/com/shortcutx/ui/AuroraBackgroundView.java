package com.shortcutx.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * Ultra-restrained WeChat × Liquid Glass ambient canvas.
 * Neutral architectural frost in light mode and calm charcoal-slate in dark mode,
 * with whisper-subtle specular refraction rather than loud neon blobs.
 */
public class AuroraBackgroundView extends View {

    private final Paint mBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mOrbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RadialGradient mOrb1;
    private RadialGradient mOrb2;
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
            // Classic WeChat #EDEDED mist with delicate pearl/ice glass sheen
            mBasePaint.setShader(new LinearGradient(
                    0, 0, 0, mH,
                    new int[]{0xFFEDEDED, 0xFFF2F3F5, 0xFFE8ECEF},
                    new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP
            ));
            mOrb1 = new RadialGradient(mW * 0.2f, mH * 0.06f, mW * 0.9f,
                    new int[]{0x55FFFFFF, 0x18E2E8F0, 0x00000000},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
            mOrb2 = new RadialGradient(mW * 0.85f, mH * 0.82f, mW * 0.85f,
                    new int[]{0x1807C160, 0x0894A3B8, 0x00000000},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        } else {
            // Classic WeChat #111111 deep charcoal with subtle smoked-glass highlight
            mBasePaint.setShader(new LinearGradient(
                    0, 0, 0, mH,
                    new int[]{0xFF111214, 0xFF15171A, 0xFF0E1012},
                    new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP
            ));
            mOrb1 = new RadialGradient(mW * 0.18f, mH * 0.08f, mW * 0.9f,
                    new int[]{0x1EFFFFFF, 0x0A94A3B8, 0x00000000},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
            mOrb2 = new RadialGradient(mW * 0.86f, mH * 0.84f, mW * 0.85f,
                    new int[]{0x1607C160, 0x08334155, 0x00000000},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mW <= 0 || mH <= 0) return;
        canvas.drawRect(0, 0, mW, mH, mBasePaint);
        if (mOrb1 != null) { mOrbPaint.setShader(mOrb1); canvas.drawRect(0, 0, mW, mH, mOrbPaint); }
        if (mOrb2 != null) { mOrbPaint.setShader(mOrb2); canvas.drawRect(0, 0, mW, mH, mOrbPaint); }
    }
}
