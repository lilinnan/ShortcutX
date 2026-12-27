package com.shortcutx;

import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.IBinder;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Floating draggable glass pill that lets the user navigate to any app/Activity,
 * tap to capture its exact `package/Activity`, and return straight to ShortcutX
 * to bind a script to it.
 */
public class ActivityCaptureService extends Service {

    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_CAPTURED_COMPONENT = "captured_component";

    private WindowManager mWm;
    private LinearLayout mFloatView;
    private WindowManager.LayoutParams mParams;
    private String mTriggerAction = "";
    private ScriptApi mApi;

    @Override
    public void onCreate() {
        super.onCreate();
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        mApi = new ScriptApi(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.hasExtra(EXTRA_TRIGGER_ACTION)) {
            mTriggerAction = intent.getStringExtra(EXTRA_TRIGGER_ACTION);
        }
        showFloatingPill();
        return START_NOT_STICKY;
    }

    private void showFloatingPill() {
        if (mFloatView != null || mWm == null) return;

        mFloatView = new LinearLayout(this);
        mFloatView.setOrientation(LinearLayout.HORIZONTAL);
        mFloatView.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xEE1E293B, 0xEE0F172A}
        );
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), 0xAA60A5FA);
        mFloatView.setBackground(bg);
        mFloatView.setPadding(dp(14), dp(8), dp(10), dp(8));

        TextView captureBtn = new TextView(this);
        captureBtn.setText("🎯 捕获当前页面");
        captureBtn.setTextColor(0xFFF8FAFC);
        captureBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        captureBtn.setTypeface(Typeface.DEFAULT_BOLD);
        captureBtn.setPadding(0, 0, dp(10), 0);
        mFloatView.addView(captureBtn);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(0xFFCBD5E1);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        closeBtn.setPadding(dp(6), dp(2), dp(6), dp(2));
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setColor(0x33FFFFFF);
        closeBg.setCornerRadius(dp(999));
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> stopSelf());
        mFloatView.addView(closeBtn);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        mParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        mParams.gravity = Gravity.TOP | Gravity.START;
        mParams.x = dp(24);
        mParams.y = dp(220);

        captureBtn.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = mParams.x;
                        startY = mParams.y;
                        touchX = e.getRawX();
                        touchY = e.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (e.getRawX() - touchX);
                        int dy = (int) (e.getRawY() - touchY);
                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) {
                            moved = true;
                            mParams.x = startX + dx;
                            mParams.y = startY + dy;
                            try {
                                mWm.updateViewLayout(mFloatView, mParams);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            doCapture();
                        }
                        return true;
                }
                return false;
            }
        });

        try {
            mWm.addView(mFloatView, mParams);
        } catch (Throwable t) {
            Toast.makeText(this, "悬浮窗创建失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            stopSelf();
        }
    }

    private void doCapture() {
        mFloatView.setVisibility(View.INVISIBLE);
        Executors.newSingleThreadExecutor().execute(() -> {
            String raw = mApi.getForegroundApp();
            Matcher m = Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+)").matcher(raw == null ? "" : raw);
            final String component = m.find() ? m.group(1) : "";
            mApi.shell("am start -n com.shortcutx/.MainActivity -f 0x30000000"
                    + " --es " + EXTRA_TRIGGER_ACTION + " '" + mTriggerAction + "'"
                    + " --es " + EXTRA_CAPTURED_COMPONENT + " '" + component + "'");
            stopSelf();
        });
    }

    @Override
    public void onDestroy() {
        if (mFloatView != null && mWm != null) {
            try {
                mWm.removeView(mFloatView);
            } catch (Throwable ignored) {
            }
            mFloatView = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
