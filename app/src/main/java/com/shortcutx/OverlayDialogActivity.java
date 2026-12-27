package com.shortcutx;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Translucent dialog-style Activity for `api.alert()` and `api.choose()`.
 * Launched via `su -c am start` so it works from the background without requiring
 * SYSTEM_ALERT_WINDOW (overlay) permission.
 */
public class OverlayDialogActivity extends Activity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_REQ_ID = "req_id";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_ITEMS = "items";
    public static final String EXTRA_HINT = "hint";
    public static final String EXTRA_DEFAULT = "default_text";

    public static final String MODE_ALERT = "alert";
    public static final String MODE_CHOOSE = "choose";
    public static final String MODE_CONFIRM = "confirm";
    public static final String MODE_PROMPT = "prompt";

    private static final Map<String, PendingResult> PENDING = new ConcurrentHashMap<>();

    public static final class PendingResult {
        public final CountDownLatch latch = new CountDownLatch(1);
        public final AtomicInteger choice = new AtomicInteger(-1);
        public volatile String text = null;
    }

    public static PendingResult register(String reqId) {
        PendingResult pr = new PendingResult();
        PENDING.put(reqId, pr);
        return pr;
    }

    public static void finishResult(String reqId, int index) {
        finishResult(reqId, index, null);
    }

    public static void finishResult(String reqId, int index, String text) {
        if (reqId == null) return;
        PendingResult pr = PENDING.remove(reqId);
        if (pr != null) {
            pr.choice.set(index);
            pr.text = text;
            pr.latch.countDown();
        }
    }

    private String mReqId;
    private boolean mDelivered = false;
    private boolean mClosing = false;
    private FrameLayout mRoot;
    private LinearLayout mCard;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        overridePendingTransition(0, 0);

        Window w = getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
        }

        mReqId = getIntent().getStringExtra(EXTRA_REQ_ID);
        String mode = getIntent().getStringExtra(EXTRA_MODE);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        String message = getIntent().getStringExtra(EXTRA_MESSAGE);
        String[] items = getIntent().getStringArrayExtra(EXTRA_ITEMS);

        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(0x00000000);
        mRoot.setOnClickListener(v -> finishWithAnimation(-1));

        mCard = new LinearLayout(this);
        FrameLayout root = mRoot;
        LinearLayout card = mCard;
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassDialogBg());
        card.setPadding(dp(20), dp(18), dp(20), dp(16));
        card.setClickable(true);

        TextView titleView = new TextView(this);
        titleView.setText(title == null || title.isEmpty() ? "ShortcutX" : title);
        titleView.setTextColor(0xFFF8FAFC);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(titleView);

        if (MODE_CHOOSE.equals(mode) && items != null) {
            ScrollView scroll = new ScrollView(this);
            LinearLayout list = new LinearLayout(this);
            list.setOrientation(LinearLayout.VERTICAL);
            list.setPadding(0, dp(12), 0, dp(4));

            for (int i = 0; i < items.length; i++) {
                final int idx = i;
                TextView row = new TextView(this);
                row.setText(items[i]);
                row.setTextColor(0xFFF1F5F9);
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                row.setPadding(dp(14), dp(11), dp(14), dp(11));
                row.setBackground(pillBg(0x24FFFFFF, 0x3DFFFFFF));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lp.setMargins(0, 0, 0, dp(8));
                row.setLayoutParams(lp);
                row.setOnClickListener(v -> finishWithAnimation(idx));
                list.addView(row);
            }
            scroll.addView(list);
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            card.addView(scroll, scrollLp);

            TextView cancelBtn = makeButton("取消", 0x22FFFFFF, 0x44FFFFFF);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cLp.setMargins(0, dp(6), 0, 0);
            card.addView(cancelBtn, cLp);
        } else if (MODE_CONFIRM.equals(mode)) {
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(0xDDE2E8F0);
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setPadding(0, dp(10), 0, dp(16));
            card.addView(msgView);

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = makeButton("取消", 0x22FFFFFF, 0x44FFFFFF);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(0));
            LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b1.setMargins(0, 0, dp(6), 0);
            btnRow.addView(cancelBtn, b1);

            TextView okBtn = makeButton("确定", 0x663B82F6, 0x9993C5FD);
            okBtn.setOnClickListener(v -> finishWithAnimation(1));
            LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b2.setMargins(dp(6), 0, 0, 0);
            btnRow.addView(okBtn, b2);
            card.addView(btnRow);
        } else if (MODE_PROMPT.equals(mode)) {
            final android.widget.EditText input = new android.widget.EditText(this);
            String hint = getIntent().getStringExtra(EXTRA_HINT);
            String defText = getIntent().getStringExtra(EXTRA_DEFAULT);
            input.setHint(hint == null ? "请输入..." : hint);
            input.setHintTextColor(0x8094A3B8);
            input.setTextColor(0xFFF8FAFC);
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            input.setPadding(dp(12), dp(10), dp(12), dp(10));
            input.setBackground(pillBg(0x22FFFFFF, 0x44FFFFFF));
            if (defText != null) {
                input.setText(defText);
                input.setSelection(defText.length());
            }
            LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            inLp.setMargins(0, dp(12), 0, dp(14));
            card.addView(input, inLp);

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = makeButton("取消", 0x22FFFFFF, 0x44FFFFFF);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1, null));
            LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b1.setMargins(0, 0, dp(6), 0);
            btnRow.addView(cancelBtn, b1);

            TextView okBtn = makeButton("确定", 0x663B82F6, 0x9993C5FD);
            okBtn.setOnClickListener(v -> finishWithAnimation(1, input.getText().toString()));
            LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b2.setMargins(dp(6), 0, 0, 0);
            btnRow.addView(okBtn, b2);
            card.addView(btnRow);
        } else {
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(0xDDE2E8F0);
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setPadding(0, dp(10), 0, dp(16));
            card.addView(msgView);

            TextView okBtn = makeButton("确定", 0x663B82F6, 0x9993C5FD);
            okBtn.setOnClickListener(v -> finishWithAnimation(0));
            card.addView(okBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        }

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        cardLp.gravity = Gravity.CENTER;
        cardLp.setMargins(dp(28), dp(24), dp(28), dp(24));
        root.addView(card, cardLp);

        setContentView(root);
        playEnterAnimation();
    }

    private void playEnterAnimation() {
        mRoot.setBackgroundColor(0x00000000);
        mCard.setAlpha(0f);
        mCard.setScaleX(0.88f);
        mCard.setScaleY(0.88f);
        mCard.setTranslationY(dp(18));

        android.animation.ValueAnimator dim = android.animation.ValueAnimator.ofArgb(0x00000000, 0x73000000);
        dim.setDuration(220);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(260)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.05f))
                .start();
    }

    private void finishWithAnimation(final int choiceIndex) {
        finishWithAnimation(choiceIndex, null);
    }

    private void finishWithAnimation(final int choiceIndex, final String text) {
        if (mClosing) return;
        mClosing = true;
        if (!mDelivered) {
            mDelivered = true;
            finishResult(mReqId, choiceIndex, text);
        }
        android.animation.ValueAnimator dim = android.animation.ValueAnimator.ofArgb(0x73000000, 0x00000000);
        dim.setDuration(180);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(0f)
                .scaleX(0.92f)
                .scaleY(0.92f)
                .translationY(dp(12))
                .setDuration(180)
                .setInterpolator(new android.view.animation.AccelerateInterpolator())
                .withEndAction(() -> {
                    finish();
                    overridePendingTransition(0, 0);
                })
                .start();
    }

    @Override
    public void onBackPressed() {
        finishWithAnimation(-1);
    }

    private void cancelAndFinish() {
        if (!mDelivered) {
            mDelivered = true;
            finishResult(mReqId, -1);
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        if (!mDelivered) {
            mDelivered = true;
            finishResult(mReqId, -1);
        }
        super.onDestroy();
    }

    private TextView makeButton(String text, int fill, int stroke) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFF8FAFC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tv.setBackground(pillBg(fill, stroke));
        return tv;
    }

    private GradientDrawable glassDialogBg() {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xEE1E293B, 0xEE0F172A}
        );
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), 0x55FFFFFF);
        return bg;
    }

    private GradientDrawable pillBg(int fill, int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), stroke);
        return bg;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                getResources().getDisplayMetrics()
        );
    }
}
