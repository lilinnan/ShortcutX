package com.shortcutx;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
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
import android.view.animation.LinearInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.Executors;

/**
 * Sleek translucent Liquid Glass AI Script Generator modal with:
 * - Styled glass prompt input & quick suggestion chips
 * - Animated rotating aurora glow ring + pulsing sparkle while generating
 * - Cycling status phrases & live elapsed timer
 */
public class AiGenerateActivity extends Activity {

    public static final String EXTRA_EXISTING_CODE = "existing_code";
    public static final String EXTRA_RESULT_CODE = "result_code";

    private FrameLayout mRoot;
    private LinearLayout mCard;
    private LinearLayout mInputSection;
    private LinearLayout mLoadingSection;
    private EditText mPromptInput;
    private TextView mStatusLabel;
    private TextView mTimerLabel;
    private AiOrbView mOrbView;

    private String mExistingCode = null;
    private boolean mEditMode = false;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private long mStartTime = 0L;
    private boolean mGenerating = false;
    private boolean mClosing = false;
    private ScriptApi mApi;

    private static final String[] STATUS_STEPS = {
            "正在理解你的需求...",
            "正在匹配 ShortcutX 120+ API...",
            "正在编写 function main(ctx)...",
            "正在检查 Rhino ES6 兼容性...",
            "马上就好..."
    };

    private final Runnable mTimerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mGenerating) return;
            long elapsed = System.currentTimeMillis() - mStartTime;
            mTimerLabel.setText(String.format("%.1fs", elapsed / 1000.0));
            int idx = (int) Math.min(STATUS_STEPS.length - 1, elapsed / 1800);
            mStatusLabel.setText(STATUS_STEPS[idx]);
            mHandler.postDelayed(this, 100);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        overridePendingTransition(0, 0);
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
        }

        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(0x00000000);
        mRoot.setOnClickListener(v -> {
            if (!mGenerating) dismissAnimated();
        });

        mCard = new LinearLayout(this);
        mCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xF0151C32, 0xF00B1020}
        );
        cardBg.setCornerRadius(dp(26));
        cardBg.setStroke(dp(1), 0x77A78BFA);
        mCard.setBackground(cardBg);
        mCard.setPadding(dp(20), dp(18), dp(20), dp(18));
        mCard.setClickable(true);

        // Header row
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(mEditMode ? "✦ AI 调整脚本" : "✦ AI 脚本工作室");
        title.setTextColor(0xFFF8FAFC);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView modelBadge = new TextView(this);
        modelBadge.setText(AiConfigStore.getModel(this));
        modelBadge.setTextColor(0xFFC4B5FD);
        modelBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        modelBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        modelBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        modelBadge.setBackground(pillBg(0x338B5CF6, 0x77A78BFA));
        header.addView(modelBadge);
        mCard.addView(header);

        // ===== INPUT SECTION =====
        mInputSection = new LinearLayout(this);
        mInputSection.setOrientation(LinearLayout.VERTICAL);
        mInputSection.setPadding(0, dp(12), 0, 0);

        mPromptInput = new EditText(this);
        mPromptInput.setHint(mEditMode
                ? "告诉 AI 你想怎么修改当前脚本...\n例如：加上 try/catch 异常提示，执行前先震动 30ms"
                : "描述你想要的功能...\n例如：锁屏双击切下一首并震动，亮屏时弹出常用快捷菜单");
        mPromptInput.setHintTextColor(0x7794A3B8);
        mPromptInput.setTextColor(0xFFF8FAFC);
        mPromptInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mPromptInput.setMinLines(4);
        mPromptInput.setMaxLines(8);
        mPromptInput.setGravity(Gravity.TOP | Gravity.START);
        mPromptInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(0x33FFFFFF);
        inputBg.setCornerRadius(dp(16));
        inputBg.setStroke(dp(1), 0x44A78BFA);
        mPromptInput.setBackground(inputBg);
        mInputSection.addView(mPromptInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Quick suggestion chips
        TextView chipHint = new TextView(this);
        chipHint.setText("快捷灵感");
        chipHint.setTextColor(0x99CBD5E1);
        chipHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        chipHint.setPadding(dp(2), dp(10), 0, dp(6));
        mInputSection.addView(chipHint);

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        String[][] ideas = mEditMode ? new String[][]{
                {"加错误处理", "给关键操作加上 try/catch，出错时记录日志并弹出 Toast 提示"},
                {"加震动提示", "在脚本开始时震动 30ms，结束时弹出 Toast 提示结果"},
                {"锁屏跳过", "如果 ctx.isScreenLocked 为 true，提示已锁屏并直接 return"},
                {"重构拆分", "把逻辑拆分成清晰的辅助函数，保持功能不变并补全注释"}
        } : new String[][]{
                {"快捷菜单", "弹出快捷菜单，包含：切换手电筒、截图发钱迹AI、支付宝扫一扫、媒体播放/暂停"},
                {"锁屏切歌", "如果锁屏就震动30ms并切下一首，亮屏就播放或暂停媒体"},
                {"AI 识屏问答", "截取当前屏幕，调用 openAiChat 总结屏幕内容并用 alert 弹出显示"},
                {"清理链接", "读取剪贴板，去掉 URL 问号后面的追踪参数并写回剪贴板，弹出 Toast"},
                {"播报时间电量", "获取当前时间和电量百分比，用中文语音播报出来并弹出 Toast"}
        };
        for (final String[] idea : ideas) {
            TextView chip = new TextView(this);
            chip.setText(idea[0]);
            chip.setTextColor(0xFFE2E8F0);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            chip.setBackground(pillBg(0x22FFFFFF, 0x44FFFFFF));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(7), 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                mPromptInput.setText(idea[1]);
                mPromptInput.setSelection(idea[1].length());
            });
            chipRow.addView(chip);
        }
        chipScroll.addView(chipRow);
        mInputSection.addView(chipScroll);

        // Action buttons
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(16), 0, 0);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消");
        cancelBtn.setTextColor(0xFFE2E8F0);
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(dp(12), dp(11), dp(12), dp(11));
        cancelBtn.setBackground(pillBg(0x22FFFFFF, 0x44FFFFFF));
        cancelBtn.setOnClickListener(v -> dismissAnimated());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMargins(0, 0, dp(8), 0);
        btnRow.addView(cancelBtn, cLp);

        TextView genBtn = new TextView(this);
        genBtn.setText("✦ 开始生成");
        genBtn.setTextColor(0xFFFFFFFF);
        genBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        genBtn.setTypeface(Typeface.DEFAULT_BOLD);
        genBtn.setGravity(Gravity.CENTER);
        genBtn.setPadding(dp(12), dp(11), dp(12), dp(11));
        GradientDrawable genBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF6366F1, 0xFFA855F7, 0xFFEC4899}
        );
        genBg.setCornerRadius(dp(999));
        genBtn.setBackground(genBg);
        genBtn.setOnClickListener(v -> startGeneration());
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.8f);
        btnRow.addView(genBtn, gLp);

        mInputSection.addView(btnRow);
        mCard.addView(mInputSection);

        // ===== LOADING ANIMATION SECTION =====
        mLoadingSection = new LinearLayout(this);
        mLoadingSection.setOrientation(LinearLayout.VERTICAL);
        mLoadingSection.setGravity(Gravity.CENTER_HORIZONTAL);
        mLoadingSection.setPadding(0, dp(22), 0, dp(12));
        mLoadingSection.setVisibility(View.GONE);

        mOrbView = new AiOrbView(this);
        mLoadingSection.addView(mOrbView, new LinearLayout.LayoutParams(dp(108), dp(108)));

        mStatusLabel = new TextView(this);
        mStatusLabel.setText(STATUS_STEPS[0]);
        mStatusLabel.setTextColor(0xFFF8FAFC);
        mStatusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        mStatusLabel.setTypeface(Typeface.DEFAULT_BOLD);
        mStatusLabel.setPadding(0, dp(18), 0, dp(4));
        mLoadingSection.addView(mStatusLabel);

        mTimerLabel = new TextView(this);
        mTimerLabel.setText("0.0s");
        mTimerLabel.setTextColor(0xFFA78BFA);
        mTimerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mTimerLabel.setTypeface(Typeface.MONOSPACE);
        mLoadingSection.addView(mTimerLabel);

        mCard.addView(mLoadingSection);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.setMargins(dp(20), dp(24), dp(20), dp(24));
        mRoot.addView(mCard, cardLp);

        setContentView(mRoot);
        playEnterAnimation();
    }

    private void startGeneration() {
        String req = mPromptInput.getText().toString().trim();
        if (req.isEmpty()) {
            Toast.makeText(this, "请先描述你想生成的脚本功能", Toast.LENGTH_SHORT).show();
            return;
        }
        mGenerating = true;
        mStartTime = System.currentTimeMillis();

        // Hide keyboard & crossfade into the glowing aurora AI orb animation
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(mPromptInput.getWindowToken(), 0);

        mInputSection.animate().alpha(0f).setDuration(180).withEndAction(() -> {
            mInputSection.setVisibility(View.GONE);
            mLoadingSection.setAlpha(0f);
            mLoadingSection.setVisibility(View.VISIBLE);
            mLoadingSection.animate().alpha(1f).setDuration(240).start();
            mOrbView.start();
        }).start();

        mHandler.post(mTimerRunnable);

        final String prompt =
                "你是 ShortcutX（Android/HyperOS Xposed + Mozilla Rhino ES6 引擎）的脚本"
                + (mEditMode ? "修改" : "生成") + "助手。\n"
                + "请严格按以下要求只输出完整的 JavaScript 代码，不要输出任何额外解释：\n"
                + "1. 顶部保留或更新注释：\n// @name 简短中文名\n// @description 一句话说明\n"
                + "2. 必须定义入口函数 function main(ctx) { ... }，ctx 包含 triggerAction, functionId, isScreenLocked, foregroundApp；当通过系统分享面板触发（triggerAction == 'share'）时还有 sharedText（分享文本）、sharedMime（MIME）、sharedFiles（本地文件路径数组）。\n"
                + "3. 可拆分辅助函数，代码简洁可靠。\n"
                + "4. 完整可用全局对象 api 的所有方法清单（签名 : 说明）：\n"
                + JsEditorLanguage.buildAiApiDocs()
                + "5. 不要使用 async/await、可选链 ?.、空值合并 ??、console.log、setTimeout。\n"
                + "6. 不要使用 api.frida* 系列 API（Frida 注入需要其他 App 的源码与类结构，无法在 App 内生成）。\n"
                + "7. api.* 返回值已是原生 JS 类型（字符串就是 string，可直接 trim/replace/JSON.parse）；"
                + "不要把字符串再 JSON.stringify（会变成带引号转义的字符串字面量）。"
                + "解析大模型/接口返回的文本前先 String(x).trim() 并去掉 ``` 代码块标记。\n\n"
                + (mEditMode
                    ? "当前脚本代码：\n```javascript\n" + mExistingCode + "\n```\n\n修改要求：\n" + req
                    : "用户需求：\n" + req);

        Executors.newSingleThreadExecutor().execute(() -> {
            final String raw = mApi.openAiChat(prompt, "");
            runOnUiThread(() -> {
                mGenerating = false;
                mHandler.removeCallbacks(mTimerRunnable);
                if (mOrbView != null) mOrbView.stop();

                if (raw == null || raw.trim().isEmpty() || raw.startsWith("请先")
                        || raw.startsWith(ScriptApi.AI_ERROR_PREFIX)) {
                    Toast.makeText(this, raw == null || raw.isEmpty() ? "AI 生成失败，请检查设置与网络" : raw, Toast.LENGTH_LONG).show();
                    // Switch back to input so user can retry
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
                String[] meta = ScriptStore.parseHeaderMeta(code, "AI 生成脚本");
                String id = ScriptStore.newGeneratedId();
                ScriptStore.upsert(this, new ScriptItem(id, meta[0], meta[1], code, false));
                Toast.makeText(this, "✦ 已生成: " + meta[0], Toast.LENGTH_SHORT).show();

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

    private void playEnterAnimation() {
        mRoot.setBackgroundColor(0x00000000);
        mCard.setAlpha(0f);
        mCard.setScaleX(0.90f);
        mCard.setScaleY(0.90f);
        mCard.setTranslationY(dp(20));

        ValueAnimator dim = ValueAnimator.ofArgb(0x00000000, 0x99000000);
        dim.setDuration(240);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(280)
                .setInterpolator(new OvershootInterpolator(1.05f))
                .start();
    }

    private void dismissAnimated() {
        if (mClosing) return;
        mClosing = true;
        ValueAnimator dim = ValueAnimator.ofArgb(0x99000000, 0x00000000);
        dim.setDuration(180);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(0f).scaleX(0.92f).scaleY(0.92f).translationY(dp(12))
                .setDuration(180)
                .setInterpolator(new AccelerateInterpolator())
                .withEndAction(() -> {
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
        if (mOrbView != null) mOrbView.stop();
        super.onDestroy();
    }

    private GradientDrawable pillBg(int fill, int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), stroke);
        return bg;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    /**
     * Custom glowing rotating aurora ring + pulsing 4-point sparkle star (`✦`).
     */
    private static final class AiOrbView extends View {
        private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mStarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mStarPath = new Path();
        private final RectF mRect = new RectF();
        private float mAngle = 0f;
        private float mPulse = 0f;
        private ValueAnimator mRotAnim;
        private ValueAnimator mPulseAnim;

        AiOrbView(Context context) {
            super(context);
            mRingPaint.setStyle(Paint.Style.STROKE);
            mRingPaint.setStrokeCap(Paint.Cap.ROUND);
            mRingPaint.setStrokeWidth(context.getResources().getDisplayMetrics().density * 5f);

            mGlowPaint.setStyle(Paint.Style.FILL);
            mStarPaint.setStyle(Paint.Style.FILL);
            mStarPaint.setColor(0xFFF8FAFC);
        }

        void start() {
            stop();
            mRotAnim = ValueAnimator.ofFloat(0f, 360f);
            mRotAnim.setDuration(1400);
            mRotAnim.setRepeatCount(ValueAnimator.INFINITE);
            mRotAnim.setInterpolator(new LinearInterpolator());
            mRotAnim.addUpdateListener(a -> {
                mAngle = (float) a.getAnimatedValue();
                invalidate();
            });
            mRotAnim.start();

            mPulseAnim = ValueAnimator.ofFloat(0f, 1f);
            mPulseAnim.setDuration(900);
            mPulseAnim.setRepeatMode(ValueAnimator.REVERSE);
            mPulseAnim.setRepeatCount(ValueAnimator.INFINITE);
            mPulseAnim.addUpdateListener(a -> {
                mPulse = (float) a.getAnimatedValue();
                invalidate();
            });
            mPulseAnim.start();
        }

        void stop() {
            if (mRotAnim != null) { mRotAnim.cancel(); mRotAnim = null; }
            if (mPulseAnim != null) { mPulseAnim.cancel(); mPulseAnim = null; }
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mRingPaint.setShader(new SweepGradient(
                    w / 2f, h / 2f,
                    new int[]{0xFF38BDF8, 0xFF6366F1, 0xFFA855F7, 0xFFEC4899, 0xFF38BDF8},
                    null
            ));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - mRingPaint.getStrokeWidth() * 1.4f;

            // Soft inner pulsing glow
            mGlowPaint.setColor(Color.argb((int) (45 + 55 * mPulse), 139, 92, 246));
            canvas.drawCircle(cx, cy, r * (0.72f + 0.14f * mPulse), mGlowPaint);

            // Rotating aurora sweep ring
            canvas.save();
            canvas.rotate(mAngle, cx, cy);
            mRect.set(cx - r, cy - r, cx + r, cy + r);
            canvas.drawOval(mRect, mRingPaint);
            canvas.restore();

            // Pulsing 4-point sparkle star in center
            float sr = r * (0.34f + 0.08f * mPulse);
            float ir = sr * 0.28f;
            mStarPath.reset();
            mStarPath.moveTo(cx, cy - sr);
            mStarPath.quadTo(cx + ir, cy - ir, cx + sr, cy);
            mStarPath.quadTo(cx + ir, cy + ir, cx, cy + sr);
            mStarPath.quadTo(cx - ir, cy + ir, cx - sr, cy);
            mStarPath.quadTo(cx - ir, cy - ir, cx, cy - sr);
            mStarPath.close();
            canvas.drawPath(mStarPath, mStarPaint);
        }
    }
}
