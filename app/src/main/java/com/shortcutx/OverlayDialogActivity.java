package com.shortcutx;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.UiKit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WeChat × Liquid Glass translucent modal dialog for `api.alert()`, `api.choose()`,
 * `api.confirm()`, `api.prompt()`, and multi-script shortcut menus.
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

    private boolean mLight;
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
        mLight = ThemeManager.isLight(this);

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setBackground(UiKit.glassSurface(this,
                mLight ? 0xF5FFFFFF : 0xF21B1D21,
                mLight ? 0xEEF4F5F7 : 0xF2141619,
                ThemeManager.cardStroke(mLight), 18));
        UiKit.applyRoundedOutline(mCard, UiKit.dp(this, 18));
        mCard.setClickable(true);

        TextView titleView = new TextView(this);
        titleView.setText(title == null || title.isEmpty() ? "ShortcutX" : title);
        titleView.setTextColor(ThemeManager.textPrimary(mLight));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 18), UiKit.dp(this, 20), UiKit.dp(this, 12));
        mCard.addView(titleView);

        if (MODE_CHOOSE.equals(mode) && items != null) {
            mCard.addView(fullDivider());

            ScrollView scroll = new ScrollView(this);
            LinearLayout list = new LinearLayout(this);
            list.setOrientation(LinearLayout.VERTICAL);

            for (int i = 0; i < items.length; i++) {
                if (i > 0) list.addView(fullDivider());
                final int idx = i;
                TextView row = new TextView(this);
                row.setText(items[i]);
                row.setTextColor(ThemeManager.textPrimary(mLight));
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                row.setGravity(Gravity.CENTER);
                row.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 14), UiKit.dp(this, 16), UiKit.dp(this, 14));
                UiKit.applyPressEffect(row, mLight);
                row.setOnClickListener(v -> finishWithAnimation(idx));
                list.addView(row);
            }
            scroll.addView(list);
            mCard.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            mCard.addView(fullDivider());
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1));
            mCard.addView(cancelBtn);
        } else if (MODE_CONFIRM.equals(mode)) {
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(ThemeManager.textSecondary(mLight));
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setGravity(Gravity.CENTER);
            msgView.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 18));
            mCard.addView(msgView);

            mCard.addView(fullDivider());
            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(0));
            btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            View vSep = new View(this);
            vSep.setBackgroundColor(ThemeManager.divider(mLight));
            btnRow.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> finishWithAnimation(1));
            btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            mCard.addView(btnRow);
        } else if (MODE_PROMPT.equals(mode)) {
            final EditText input = new EditText(this);
            String hint = getIntent().getStringExtra(EXTRA_HINT);
            String defText = getIntent().getStringExtra(EXTRA_DEFAULT);
            input.setHint(hint == null ? "请输入" : hint);
            input.setHintTextColor(ThemeManager.textMuted(mLight));
            input.setTextColor(ThemeManager.textPrimary(mLight));
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            input.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
            input.setBackground(UiKit.glassSurface(this,
                    mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                    mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                    ThemeManager.divider(mLight), 10));
            if (defText != null) {
                input.setText(defText);
                input.setSelection(defText.length());
            }
            LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            inLp.setMargins(UiKit.dp(this, 18), 0, UiKit.dp(this, 18), UiKit.dp(this, 16));
            mCard.addView(input, inLp);

            mCard.addView(fullDivider());
            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1, null));
            btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            View vSep = new View(this);
            vSep.setBackgroundColor(ThemeManager.divider(mLight));
            btnRow.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> finishWithAnimation(1, input.getText().toString()));
            btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            mCard.addView(btnRow);
        } else {
            ScrollView msgScroll = new ScrollView(this);
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(ThemeManager.textSecondary(mLight));
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setLineSpacing(UiKit.dp(this, 3), 1f);
            msgView.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 18));
            msgScroll.addView(msgView);
            mCard.addView(msgScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            mCard.addView(fullDivider());
            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> finishWithAnimation(0));
            mCard.addView(okBtn);
        }

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.setMargins(UiKit.dp(this, 32), UiKit.dp(this, 28), UiKit.dp(this, 32), UiKit.dp(this, 28));
        mRoot.addView(mCard, cardLp);

        setContentView(mRoot);
        playEnterAnimation();
    }

    private View fullDivider() {
        View v = new View(this);
        v.setBackgroundColor(ThemeManager.divider(mLight));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    private TextView makeModalAction(String text, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 14), UiKit.dp(this, 12), UiKit.dp(this, 14));
        UiKit.applyPressEffect(tv, mLight);
        return tv;
    }

    private void playEnterAnimation() {
        mRoot.setBackgroundColor(0x00000000);
        mCard.setAlpha(0f);
        mCard.setScaleX(0.95f);
        mCard.setScaleY(0.95f);

        ValueAnimator dim = ValueAnimator.ofArgb(0x00000000, 0x73000000);
        dim.setDuration(190);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(190)
                .setInterpolator(new DecelerateInterpolator())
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
        ValueAnimator dim = ValueAnimator.ofArgb(0x73000000, 0x00000000);
        dim.setDuration(150);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(0f).scaleX(0.96f).scaleY(0.96f)
                .setDuration(150)
                .setInterpolator(new AccelerateInterpolator())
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

    @Override
    protected void onDestroy() {
        if (!mDelivered) {
            mDelivered = true;
            finishResult(mReqId, -1);
        }
        super.onDestroy();
    }
}
