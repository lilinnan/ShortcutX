package com.lilinnan.shortcutx.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Clean geometric Canvas views used inside OverlayDialogActivity:
 * - SpinnerArcView: restrained WeChat-green thin rotating progress arc
 * - StatusGlyphView: minimal check / cross / exclamation / info emblem
 */
public final class OverlayDialogViews {

    private OverlayDialogViews() {
    }

    public static final class SpinnerArcView extends View {
        private final Paint mTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mArc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private float mAngle = 0f;
        private ValueAnimator mAnim;

        public SpinnerArcView(Context ctx, boolean light) {
            super(ctx);
            float sw = ctx.getResources().getDisplayMetrics().density * 3f;
            mTrack.setStyle(Paint.Style.STROKE);
            mTrack.setStrokeWidth(sw);
            mTrack.setColor(light ? 0x1A000000 : 0x24FFFFFF);

            mArc.setStyle(Paint.Style.STROKE);
            mArc.setStrokeCap(Paint.Cap.ROUND);
            mArc.setStrokeWidth(sw);
            mArc.setColor(ThemeManager.WECHAT_GREEN);
        }

        public void start() {
            stop();
            mAnim = ValueAnimator.ofFloat(0f, 360f);
            mAnim.setDuration(900);
            mAnim.setRepeatCount(ValueAnimator.INFINITE);
            mAnim.setInterpolator(new LinearInterpolator());
            mAnim.addUpdateListener(a -> {
                mAngle = (float) a.getAnimatedValue();
                invalidate();
            });
            mAnim.start();
        }

        public void stop() {
            if (mAnim != null) {
                mAnim.cancel();
                mAnim = null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float pad = mArc.getStrokeWidth();
            mRect.set(pad, pad, getWidth() - pad, getHeight() - pad);
            canvas.drawOval(mRect, mTrack);
            canvas.drawArc(mRect, mAngle, 95f, false, mArc);
        }
    }

    public static final class StatusGlyphView extends View {
        private final String mStatus;
        private final Paint mBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();

        public StatusGlyphView(Context ctx, String status) {
            super(ctx);
            mStatus = status == null ? "info" : status.toLowerCase();
            int color;
            switch (mStatus) {
                case "success":
                case "ok":
                    color = ThemeManager.WECHAT_GREEN;
                    break;
                case "error":
                case "fail":
                    color = ThemeManager.DANGER;
                    break;
                case "warn":
                case "warning":
                    color = ThemeManager.WARN;
                    break;
                default:
                    color = 0xFF2563EB;
                    break;
            }
            mBg.setStyle(Paint.Style.FILL);
            mBg.setColor((color & 0x00FFFFFF) | 0x22000000);

            mStroke.setStyle(Paint.Style.STROKE);
            mStroke.setStrokeCap(Paint.Cap.ROUND);
            mStroke.setStrokeJoin(Paint.Join.ROUND);
            mStroke.setColor(color);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth();
            float h = getHeight();
            float s = Math.min(w, h);
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            c.drawCircle(cx, cy, s * 0.46f, mBg);
            mStroke.setStrokeWidth(Math.max(2f, s * 0.08f));
            mPath.reset();

            if ("success".equals(mStatus) || "ok".equals(mStatus)) {
                mPath.moveTo(cx - s * 0.20f, cy + s * 0.02f);
                mPath.lineTo(cx - s * 0.05f, cy + s * 0.16f);
                mPath.lineTo(cx + s * 0.22f, cy - s * 0.14f);
                c.drawPath(mPath, mStroke);
            } else if ("error".equals(mStatus) || "fail".equals(mStatus)) {
                float r = s * 0.16f;
                c.drawLine(cx - r, cy - r, cx + r, cy + r, mStroke);
                c.drawLine(cx + r, cy - r, cx - r, cy + r, mStroke);
            } else if ("warn".equals(mStatus) || "warning".equals(mStatus)) {
                c.drawLine(cx, cy - s * 0.20f, cx, cy + s * 0.06f, mStroke);
                c.drawPoint(cx, cy + s * 0.19f, mStroke);
            } else {
                c.drawPoint(cx, cy - s * 0.18f, mStroke);
                c.drawLine(cx, cy - s * 0.03f, cx, cy + s * 0.20f, mStroke);
            }
        }
    }
}
