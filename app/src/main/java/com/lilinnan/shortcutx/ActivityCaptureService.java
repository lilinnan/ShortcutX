package com.lilinnan.shortcutx;

import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Floating draggable glass pill that captures the current foreground `package/Activity`
 * and returns directly to TriggerConfigActivity (supporting both override & blacklist modes).
 */
public class ActivityCaptureService extends Service {

    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_CAPTURED_COMPONENT = "captured_component";
    public static final String EXTRA_CAPTURE_MODE = "capture_mode";

    public static final String MODE_OVERRIDE = "override";
    public static final String MODE_BLACKLIST = "blacklist";

    private static final Pattern COMP_PATTERN =
            Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+)");

    private WindowManager mWm;
    private LinearLayout mFloatView;
    private TextView mCaptureBtn;
    private WindowManager.LayoutParams mParams;
    private String mTriggerAction = "";
    private String mCaptureMode = MODE_OVERRIDE;
    private ScriptApi mApi;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        mWm = (WindowManager) getSystemService(WINDOW_SERVICE);
        mApi = new ScriptApi(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String act = intent.getStringExtra(EXTRA_TRIGGER_ACTION);
            if (act != null && !act.isEmpty()) mTriggerAction = act;
            String mode = intent.getStringExtra(EXTRA_CAPTURE_MODE);
            mCaptureMode = MODE_BLACKLIST.equals(mode) ? MODE_BLACKLIST : MODE_OVERRIDE;
        }
        showFloatingPill();
        updatePillLabel();
        return START_NOT_STICKY;
    }

    private void updatePillLabel() {
        if (mCaptureBtn != null) {
            mCaptureBtn.setText(MODE_BLACKLIST.equals(mCaptureMode) ? "捕获加入黑名单" : "捕获当前页面");
        }
    }

    private void showFloatingPill() {
        if (mFloatView != null) {
            mFloatView.setVisibility(View.VISIBLE);
            return;
        }
        if (mWm == null) return;

        mFloatView = new LinearLayout(this);
        mFloatView.setOrientation(LinearLayout.HORIZONTAL);
        mFloatView.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xE81C1E22, 0xE8121417}
        );
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), 0x44FFFFFF);
        mFloatView.setBackground(bg);
        mFloatView.setPadding(dp(12), dp(8), dp(8), dp(8));

        View dot = new View(this);
        dot.setBackground(UiKit.pill(this,
                MODE_BLACKLIST.equals(mCaptureMode) ? ThemeManager.DANGER : ThemeManager.WECHAT_GREEN, 0));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dlp.setMargins(0, 0, dp(8), 0);
        mFloatView.addView(dot, dlp);

        mCaptureBtn = new TextView(this);
        mCaptureBtn.setTextColor(0xFFF2F5F7);
        mCaptureBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mCaptureBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mCaptureBtn.setPadding(dp(2), dp(2), dp(10), dp(2));
        mFloatView.addView(mCaptureBtn);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("×");
        closeBtn.setTextColor(0xCCDCE4EA);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(dp(8), dp(1), dp(8), dp(2));
        UiKit.applyPressEffect(closeBtn, UiKit.pill(this, 0x22FFFFFF, 0), false, 999);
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

        mCaptureBtn.setOnTouchListener(new View.OnTouchListener() {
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
                        mFloatView.setAlpha(0.75f);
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
                    case MotionEvent.ACTION_CANCEL:
                        mFloatView.setAlpha(1f);
                        if (e.getAction() == MotionEvent.ACTION_UP && !moved) {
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
        if (mFloatView != null) mFloatView.setVisibility(View.INVISIBLE);
        final String action = mTriggerAction;
        final String mode = mCaptureMode;
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException ignored) {
            }
            final String component = detectForegroundComponent();
            if (component == null || component.isEmpty()) {
                mMain.post(() -> {
                    Toast.makeText(this, "未识别到前台页面，请切换到目标应用后重试", Toast.LENGTH_SHORT).show();
                    if (mFloatView != null) mFloatView.setVisibility(View.VISIBLE);
                });
                return;
            }

            // Launch TriggerConfigActivity directly via root `am start` with CLEAR_TOP | SINGLE_TOP | NEW_TASK (0x34000000)
            String cmd = "am start -n com.lilinnan.shortcutx/.TriggerConfigActivity -f 0x34000000"
                    + " --es " + TriggerConfigActivity.EXTRA_ACTION + " '" + safeQuote(action) + "'"
                    + " --es " + EXTRA_TRIGGER_ACTION + " '" + safeQuote(action) + "'"
                    + " --es " + EXTRA_CAPTURED_COMPONENT + " '" + safeQuote(component) + "'"
                    + " --es " + EXTRA_CAPTURE_MODE + " '" + safeQuote(mode) + "'";
            mApi.shell.exec(cmd);
            mMain.post(this::stopSelf);
        });
    }

    private String detectForegroundComponent() {
        List<String> candidates = new ArrayList<>();
        String actOut = mApi.shell.exec("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'");
        extractAll(actOut, candidates);
        if (candidates.isEmpty()) {
            String winOut = mApi.shell.exec("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'");
            extractAll(winOut, candidates);
        }
        // Prefer real foreground app (skip rear subscreen launcher and ShortcutX itself if another exists)
        for (String c : candidates) {
            if (!c.startsWith("com.xiaomi.subscreencenter/") && !c.startsWith(getPackageName() + "/")) {
                return c;
            }
        }
        return candidates.isEmpty() ? "" : candidates.get(0);
    }

    private void extractAll(String raw, List<String> out) {
        if (raw == null || raw.isEmpty()) return;
        Matcher m = COMP_PATTERN.matcher(raw);
        while (m.find()) {
            String comp = m.group(1);
            if (comp != null && !out.contains(comp)) {
                out.add(comp);
            }
        }
    }

    private static String safeQuote(String s) {
        return s == null ? "" : s.replace("'", "'\\''");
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
