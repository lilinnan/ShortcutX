package com.lilinnan.shortcutx;

import android.animation.ValueAnimator;
import androidx.activity.ComponentActivity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.data.AiConfigStore;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.ui.JsEditorLanguage;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView;
import com.lilinnan.shortcutx.ui.liquid.LiquidViews;

import java.util.concurrent.Executors;

/**
 * Calm WeChat × Liquid Glass AI script generation & editing modal.
 * Adapts to light/dark theme, uses flat pressed darkening and a refined WeChat Green progress arc.
 */
public class AiGenerateActivity extends BaseActivity {

    public static final String EXTRA_EXISTING_CODE = "existing_code";
    public static final String EXTRA_RESULT_CODE = "result_code";

    private boolean mLight;
    private FrameLayout mRoot;
    private LinearLayout mCard;
    private LinearLayout mInputSection;
    private LinearLayout mLoadingSection;
    private EditText mPromptInput;
    private TextView mStatusLabel;
    private TextView mTimerLabel;
    private CleanSpinnerView mSpinnerView;

    private String mExistingCode = null;
    private boolean mEditMode = false;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private long mStartTime = 0L;
    private boolean mGenerating = false;
    private boolean mClosing = false;
    private ScriptApi mApi;

    private static final String[] STATUS_STEPS = {
            "正在理解需求...",
            "正在匹配接口...",
            "正在生成脚本...",
            "即将完成..."
    };

    private final Runnable mTimerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mGenerating) return;
            long elapsed = System.currentTimeMillis() - mStartTime;
            mTimerLabel.setText(String.format("%.1fs", elapsed / 1000.0));
            int idx = (int) Math.min(STATUS_STEPS.length - 1, elapsed / 2200);
            mStatusLabel.setText(STATUS_STEPS[idx]);
            mHandler.postDelayed(this, 100);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        mLight = ThemeManager.isLight(this);
        mApi = new ScriptApi(this);
        mExistingCode = getIntent().getStringExtra(EXTRA_EXISTING_CODE);
        mEditMode = mExistingCode != null && !mExistingCode.trim().isEmpty();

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.setBlurBehindRadius(36);
                mCurrentBlurRadius = 36;
                w.setAttributes(lp);
            }
        }

        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(0x00000000);
        UiKit.attachImePadding(mRoot);
        mRoot.setOnClickListener(v -> {
            if (!mGenerating) dismissAnimated();
        });

        mCard = new LinearLayout(this);
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setBackground(new com.lilinnan.shortcutx.ui.LiquidGlassRimDrawable(this, mLight, 28));
        UiKit.applyRoundedOutline(mCard, UiKit.dp(this, 28));
        mCard.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 18));
        mCard.setClickable(true);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(mEditMode ? "AI 调整脚本" : "AI 生成脚本");
        title.setTextColor(ThemeManager.textPrimary(mLight));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView modelText = new TextView(this);
        modelText.setText(AiConfigStore.getModel(this));
        modelText.setTextColor(ThemeManager.textMuted(mLight));
        modelText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        modelText.setTypeface(Typeface.MONOSPACE);
        header.addView(modelText);
        mCard.addView(header);

        // Input section
        mInputSection = new LinearLayout(this);
        mInputSection.setOrientation(LinearLayout.VERTICAL);
        mInputSection.setPadding(0, UiKit.dp(this, 14), 0, 0);

        mPromptInput = new EditText(this);
        mPromptInput.setHint(mEditMode ? "描述修改要求" : "描述需要实现的功能");
        mPromptInput.setHintTextColor(ThemeManager.textMuted(mLight));
        mPromptInput.setTextColor(ThemeManager.textPrimary(mLight));
        mPromptInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mPromptInput.setMinLines(4);
        mPromptInput.setMaxLines(8);
        mPromptInput.setGravity(Gravity.TOP | Gravity.START);
        mPromptInput.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
        mPromptInput.setBackground(UiKit.glassSurface(this,
                mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                ThemeManager.divider(mLight), 12));
        mInputSection.addView(mPromptInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Suggestion chips
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setPadding(0, UiKit.dp(this, 10), 0, 0);

        String[][] ideas = mEditMode ? new String[][]{
                {"加异常捕获", "给关键操作加上 try/catch，出错时记录日志并弹出 Toast"},
                {"加震动反馈", "脚本开始时震动 30ms，结束时弹出 Toast"},
                {"锁屏跳过", "若 ctx.isScreenLocked 为 true 则直接返回"},
                {"整理代码", "拆分为清晰的辅助函数并补全简短注释"}
        } : new String[][]{
                {"快捷菜单", "弹出快捷菜单：手电筒、截图发钱迹、支付宝扫一扫、播放暂停"},
                {"锁屏切歌", "锁屏时震动 30ms 并切下一首，亮屏时播放/暂停"},
                {"总结屏幕", "截取当前屏幕并调用 openAiChat 总结要点，用 alert 显示"},
                {"清理链接", "清理剪贴板 URL 的追踪参数并写回剪贴板"},
                {"播报时间电量", "获取当前时间与电量并语音播报"}
        };
        for (final String[] idea : ideas) {
            TextView chip = UiKit.makeSmallChip(
                    this,
                    idea[0],
                    ThemeManager.textSecondary(mLight),
                    mLight ? 0xCCFFFFFF : 0xB8262830,
                    mLight ? 0x10000000 : 0x1EFFFFFF
            );
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, UiKit.dp(this, 6), 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                mPromptInput.setText(idea[1]);
                mPromptInput.setSelection(idea[1].length());
            });
            chipRow.addView(chip);
        }
        chipScroll.addView(chipRow);
        mInputSection.addView(chipScroll);

        // Action row (Kyant0 Liquid Glass capsules)
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setClipChildren(false);
        btnRow.setClipToPadding(false);
        btnRow.setPadding(0, UiKit.dp(this, 16), 0, 0);

        LiquidGlassButtonView cancelBtn = LiquidViews.createButton(
                this, "取消", LiquidGlassButtonView.VARIANT_SECONDARY, mLight, 44f, 15f, true, this::dismissAnimated);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        btnRow.addView(cancelBtn, cLp);

        LiquidGlassButtonView genBtn = LiquidViews.createButton(
                this, mEditMode ? "开始调整" : "生成脚本",
                LiquidGlassButtonView.VARIANT_PRIMARY, mLight, 44f, 15f, true, this::startGeneration);
        btnRow.addView(genBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));

        mInputSection.addView(btnRow);
        mCard.addView(mInputSection);

        // Loading section
        mLoadingSection = new LinearLayout(this);
        mLoadingSection.setOrientation(LinearLayout.VERTICAL);
        mLoadingSection.setGravity(Gravity.CENTER_HORIZONTAL);
        mLoadingSection.setPadding(0, UiKit.dp(this, 26), 0, UiKit.dp(this, 18));
        mLoadingSection.setVisibility(View.GONE);

        mSpinnerView = new CleanSpinnerView(this, mLight);
        mLoadingSection.addView(mSpinnerView, new LinearLayout.LayoutParams(UiKit.dp(this, 44), UiKit.dp(this, 44)));

        mStatusLabel = new TextView(this);
        mStatusLabel.setText(STATUS_STEPS[0]);
        mStatusLabel.setTextColor(ThemeManager.textPrimary(mLight));
        mStatusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        mStatusLabel.setPadding(0, UiKit.dp(this, 16), 0, UiKit.dp(this, 4));
        mLoadingSection.addView(mStatusLabel);

        mTimerLabel = new TextView(this);
        mTimerLabel.setText("0.0s");
        mTimerLabel.setTextColor(ThemeManager.textMuted(mLight));
        mTimerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mTimerLabel.setTypeface(Typeface.MONOSPACE);
        mLoadingSection.addView(mTimerLabel);

        mCard.addView(mLoadingSection);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.setMargins(UiKit.dp(this, 22), UiKit.dp(this, 24), UiKit.dp(this, 22), UiKit.dp(this, 24));
        mRoot.addView(mCard, cardLp);

        setContentView(mRoot);
        playEnterAnimation();
    }

    private void startGeneration() {
        String req = mPromptInput.getText().toString().trim();
        if (req.isEmpty()) {
            Toast.makeText(this, "请先输入需求", Toast.LENGTH_SHORT).show();
            return;
        }
        mGenerating = true;
        mStartTime = System.currentTimeMillis();

        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(mPromptInput.getWindowToken(), 0);

        mInputSection.animate().alpha(0f).setDuration(150).withEndAction(() -> {
            mInputSection.setVisibility(View.GONE);
            mLoadingSection.setAlpha(0f);
            mLoadingSection.setVisibility(View.VISIBLE);
            mLoadingSection.animate().alpha(1f).setDuration(180).start();
            mSpinnerView.start();
        }).start();

        mHandler.post(mTimerRunnable);

        final String prompt =
                "你是 ShortcutX（Android/HyperOS Xposed + Mozilla Rhino ES6 引擎）的脚本"
                + (mEditMode ? "修改" : "生成") + "助手。\n"
                + "请严格按以下要求只输出完整的 JavaScript 代码，不要输出任何额外解释：\n"
                + "1. 顶部保留或更新注释：\n// @name 简短中文名\n// @description 一句话说明\n"
                + "2. 必须定义入口函数 function main(ctx) { ... }，ctx 包含 triggerAction, functionId, isScreenLocked, foregroundApp；当通过系统分享面板触发（triggerAction == 'share'）时还有 sharedText（分享文本）、sharedMime（MIME）、sharedFiles（本地文件路径数组）。可选定义 function settings(ctx) { ... } 作为脚本设置入口。\n"
                + "3. 可拆分辅助函数，代码简洁可靠；所有弹窗均通过 api.ui.* 调用（返回值已是原生 JS 对象/数组，无需 JSON.parse）。\n"
                + "4. 完整可用全局对象 api 的所有方法清单（签名 : 说明）：\n"
                + JsEditorLanguage.buildAiApiDocs()
                + "5. 不要使用 async/await、可选链 ?.、空值合并 ??、console.log、setTimeout。\n"
                + "6. 不要使用 api.frida.* 系列 API（Frida 注入需要其他 App 的源码与类结构，无法在 App 内生成）。\n"
                + "7. api.* 返回值已是原生 JS 类型（字符串就是 string，可直接 trim/replace/JSON.parse）；"
                + "不要把字符串再 JSON.stringify（会变成带引号转义的字符串字面量）。"
                + "解析大模型/接口返回的文本前先 String(x).trim() 并去掉 ``` 代码块标记。\n\n"
                + (mEditMode
                    ? "当前脚本代码：\n```javascript\n" + mExistingCode + "\n```\n\n修改要求：\n" + req
                    : "用户需求：\n" + req);

        Executors.newSingleThreadExecutor().execute(() -> {
            final String raw = mApi.ai.chat(prompt, "");
            runOnUiThread(() -> {
                mGenerating = false;
                mHandler.removeCallbacks(mTimerRunnable);
                if (mSpinnerView != null) mSpinnerView.stop();

                if (raw == null || raw.trim().isEmpty() || raw.startsWith("请先")
                        || raw.startsWith(ScriptApi.AI_ERROR_PREFIX)) {
                    Toast.makeText(this, raw == null || raw.isEmpty() ? "生成失败，请检查配置" : raw, Toast.LENGTH_LONG).show();
                    mLoadingSection.setVisibility(View.GONE);
                    mInputSection.setVisibility(View.VISIBLE);
                    mInputSection.setAlpha(1f);
                    return;
                }

                String code = stripCodeFences(raw);
                if (mEditMode) {
                    Intent res = new Intent();
                    res.putExtra(EXTRA_RESULT_CODE, code);
                    setResult(RESULT_OK, res);
                    finish();
                    overridePendingTransition(0, 0);
                    return;
                }
                String[] meta = ScriptStore.parseHeaderMeta(code, "AI 脚本");
                String id = ScriptStore.newGeneratedId();
                ScriptStore.upsert(this, new ScriptItem(id, meta[0], meta[1], code, false));
                Toast.makeText(this, "已生成 " + meta[0], Toast.LENGTH_SHORT).show();

                Intent editor = new Intent(this, ScriptEditorActivity.class);
                editor.putExtra(ScriptEditorActivity.EXTRA_SCRIPT_ID, id);
                startActivity(editor);
                finish();
                overridePendingTransition(0, 0);
            });
        });
    }

    private String stripCodeFences(String text) {
        String s = text.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) s = s.substring(firstNl + 1);
            int lastFence = s.lastIndexOf("```");
            if (lastFence >= 0) s = s.substring(0, lastFence);
        }
        return s.trim() + "\n";
    }

    private int mCurrentBlurRadius = 0;

    private void setBlurRadius(int radius) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        int clamped = Math.max(0, radius);
        if (clamped == mCurrentBlurRadius) return;
        Window w = getWindow();
        if (w == null) return;
        mCurrentBlurRadius = clamped;
        try {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.setBlurBehindRadius(clamped);
            w.setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private void playEnterAnimation() {
        mRoot.setBackgroundColor(0x00000000);
        mCard.setAlpha(0f);
        mCard.setScaleX(0.95f);
        mCard.setScaleY(0.95f);

        ValueAnimator dim = ValueAnimator.ofFloat(0f, 1f);
        dim.setDuration(200);
        dim.setInterpolator(new DecelerateInterpolator());
        dim.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            mRoot.setBackgroundColor(Math.round(0x68 * f) << 24);
        });
        dim.start();

        mCard.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(200)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void dismissAnimated() {
        if (mClosing) return;
        mClosing = true;
        setBlurRadius(0);
        ValueAnimator dim = ValueAnimator.ofFloat(1f, 0f);
        dim.setDuration(150);
        dim.setInterpolator(new AccelerateInterpolator());
        dim.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            mRoot.setBackgroundColor(Math.round(0x68 * f) << 24);
        });
        dim.start();

        mCard.animate()
                .alpha(0f).scaleX(0.96f).scaleY(0.96f)
                .setDuration(150)
                .setInterpolator(new AccelerateInterpolator())
                .withEndAction(() -> {
                    setBlurRadius(0);
                    finish();
                    overridePendingTransition(0, 0);
                }).start();
    }

    @Override
    public void onBackPressed() {
        if (!mGenerating) dismissAnimated();
    }

    @Override
    protected void onDestroy() {
        mGenerating = false;
        mHandler.removeCallbacks(mTimerRunnable);
        if (mSpinnerView != null) mSpinnerView.stop();
        super.onDestroy();
    }

    /** Restrained WeChat-style thin rotating progress arc. */
    private static final class CleanSpinnerView extends View {
        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private float mAngle = 0f;
        private ValueAnimator mAnim;

        CleanSpinnerView(Context ctx, boolean light) {
            super(ctx);
            float sw = ctx.getResources().getDisplayMetrics().density * 3f;
            mTrackPaint.setStyle(Paint.Style.STROKE);
            mTrackPaint.setStrokeWidth(sw);
            mTrackPaint.setColor(light ? 0x1A000000 : 0x22FFFFFF);

            mArcPaint.setStyle(Paint.Style.STROKE);
            mArcPaint.setStrokeCap(Paint.Cap.ROUND);
            mArcPaint.setStrokeWidth(sw);
            mArcPaint.setColor(ThemeManager.WECHAT_GREEN);
        }

        void start() {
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

        void stop() {
            if (mAnim != null) { mAnim.cancel(); mAnim = null; }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float pad = mArcPaint.getStrokeWidth();
            mRect.set(pad, pad, getWidth() - pad, getHeight() - pad);
            canvas.drawOval(mRect, mTrackPaint);
            canvas.drawArc(mRect, mAngle, 95f, false, mArcPaint);
        }
    }
}
