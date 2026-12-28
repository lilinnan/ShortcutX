package com.lilinnan.shortcutx.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Crisp geometric vector icons drawn via Canvas (WeChat-style thin 1.7dp stroke).
 * Eliminates noisy Unicode/emoji symbols across navigation and action bars.
 */
public class NavIconView extends View {

    public static final int ICON_SHORTCUT = 0;
    public static final int ICON_SCRIPT = 1;
    public static final int ICON_LOG = 2;
    public static final int ICON_SETTINGS = 3;
    public static final int ICON_PLUS = 4;
    public static final int ICON_BACK = 5;

    private final int mType;
    private int mColor = 0xFF888888;
    private boolean mActive = false;
    private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mPath = new Path();
    private final RectF mRect = new RectF();

    public NavIconView(Context context, int type) {
        super(context);
        mType = type;
        mStroke.setStyle(Paint.Style.STROKE);
        mStroke.setStrokeCap(Paint.Cap.ROUND);
        mStroke.setStrokeJoin(Paint.Join.ROUND);
        mFill.setStyle(Paint.Style.FILL);
    }

    public void setIconStyle(int color, boolean active) {
        mColor = color;
        mActive = active;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float s = Math.min(w, h);
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float sw = Math.max(1.5f, s * (mActive ? 0.095f : 0.08f));
        mStroke.setStrokeWidth(sw);
        mStroke.setColor(mColor);
        mFill.setColor(mColor);
        mPath.reset();

        if (mType == ICON_SHORTCUT) {
            // Minimal geometric lightning / command bolt
            mPath.moveTo(cx + s * 0.06f, cy - s * 0.36f);
            mPath.lineTo(cx - s * 0.24f, cy + s * 0.04f);
            mPath.lineTo(cx - s * 0.01f, cy + s * 0.04f);
            mPath.lineTo(cx - s * 0.08f, cy + s * 0.36f);
            mPath.lineTo(cx + s * 0.24f, cy - s * 0.05f);
            mPath.lineTo(cx + s * 0.01f, cy - s * 0.05f);
            mPath.close();
            if (mActive) {
                c.drawPath(mPath, mFill);
            } else {
                c.drawPath(mPath, mStroke);
            }
        } else if (mType == ICON_SCRIPT) {
            // Clean rounded document with code chevrons
            float r = s * 0.32f;
            mRect.set(cx - r, cy - r, cx + r, cy + r);
            c.drawRoundRect(mRect, s * 0.14f, s * 0.14f, mStroke);
            // < >
            mPath.moveTo(cx - s * 0.06f, cy - s * 0.11f);
            mPath.lineTo(cx - s * 0.16f, cy);
            mPath.lineTo(cx - s * 0.06f, cy + s * 0.11f);
            mPath.moveTo(cx + s * 0.06f, cy - s * 0.11f);
            mPath.lineTo(cx + s * 0.16f, cy);
            mPath.lineTo(cx + s * 0.06f, cy + s * 0.11f);
            c.drawPath(mPath, mStroke);
        } else if (mType == ICON_LOG) {
            // Clean 3 horizontal lines inside subtle frame / list
            float x1 = cx - s * 0.28f;
            float x2 = cx + s * 0.28f;
            float x3 = cx + s * 0.14f;
            c.drawLine(x1, cy - s * 0.20f, x2, cy - s * 0.20f, mStroke);
            c.drawLine(x1, cy, x2, cy, mStroke);
            c.drawLine(x1, cy + s * 0.20f, x3, cy + s * 0.20f, mStroke);
        } else if (mType == ICON_SETTINGS) {
            // Clean minimal 2-row sliders (classic modern settings icon)
            float x1 = cx - s * 0.30f;
            float x2 = cx + s * 0.30f;
            float y1 = cy - s * 0.15f;
            float y2 = cy + s * 0.15f;
            float kr = s * 0.095f;
            float k1 = cx + s * 0.08f;
            float k2 = cx - s * 0.08f;
            c.drawLine(x1, y1, k1 - kr, y1, mStroke);
            c.drawLine(k1 + kr, y1, x2, y1, mStroke);
            c.drawLine(x1, y2, k2 - kr, y2, mStroke);
            c.drawLine(k2 + kr, y2, x2, y2, mStroke);
            if (mActive) {
                c.drawCircle(k1, y1, kr, mFill);
                c.drawCircle(k2, y2, kr, mFill);
            } else {
                c.drawCircle(k1, y1, kr, mStroke);
                c.drawCircle(k2, y2, kr, mStroke);
            }
        } else if (mType == ICON_PLUS) {
            float r = s * 0.26f;
            c.drawLine(cx - r, cy, cx + r, cy, mStroke);
            c.drawLine(cx, cy - r, cx, cy + r, mStroke);
        } else if (mType == ICON_BACK) {
            mPath.moveTo(cx + s * 0.12f, cy - s * 0.26f);
            mPath.lineTo(cx - s * 0.14f, cy);
            mPath.lineTo(cx + s * 0.12f, cy + s * 0.26f);
            c.drawPath(mPath, mStroke);
        }
    }
}
