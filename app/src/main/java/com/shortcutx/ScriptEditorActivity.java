package com.shortcutx;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import eightbitlab.com.blurview.BlurTarget;
import eightbitlab.com.blurview.BlurView;
import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;
import io.github.rosemoe.sora.widget.schemes.SchemeDarcula;

/**
 * Full-screen pure code editor powered by Sora Editor with:
 * - Header comment metadata parsing (`// @name`, `// @description`)
 * - Real-time autocomplete (including toolbar `api.` trigger)
 * - Mini execution console showing elapsed ms, `api.log()` output & error line jump
 * - Export `.js` file support
 */
public class ScriptEditorActivity extends Activity {

    public static final String EXTRA_SCRIPT_ID = "script_id";
    public static final String EXTRA_ERROR_LINE = "error_line";
    private static final int REQ_EXPORT_JS = 2001;
    private static final int REQ_AI_EDIT = 2002;

    private static final int COLOR_TEXT = 0xFFF8FAFC;
    private static final int COLOR_SUCCESS = 0xFF34D399;
    private static final int COLOR_DANGER = 0xFFF87171;

    private String mScriptId;
    private String mSourceUrl = "";
    private boolean mIsBuiltIn;
    private boolean mIsNew;
    private CodeEditor mEditor;
    private LinearLayout mConsolePanel;
    private TextView mConsoleHeader;
    private TextView mConsoleBody;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        configureEdgeToEdge();

        String incomingId = getIntent().getStringExtra(EXTRA_SCRIPT_ID);
        int jumpLine = getIntent().getIntExtra(EXTRA_ERROR_LINE, -1);
        ScriptItem existing = incomingId != null ? ScriptStore.findById(this, incomingId) : null;
        if (existing != null) {
            mScriptId = existing.id;
            mIsBuiltIn = existing.builtIn;
            mSourceUrl = existing.sourceUrl == null ? "" : existing.sourceUrl;
            mIsNew = false;
        } else {
            mScriptId = ScriptStore.newGeneratedId();
            mIsBuiltIn = false;
            mIsNew = true;
        }

        FrameLayout root = new FrameLayout(this);
        BlurTarget blurTarget = new BlurTarget(this);
        blurTarget.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        final LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setPadding(0, dp(64), 0, 0);

        mEditor = new CodeEditor(this);
        mEditor.setTypefaceText(Typeface.MONOSPACE);
        mEditor.setTextSize(14f);
        mEditor.setTabWidth(4);
        mEditor.setLineNumberEnabled(true);
        mEditor.setPinLineNumber(true);
        mEditor.setWordwrap(false);
        mEditor.setEditorLanguage(new JsEditorLanguage());

        EditorColorScheme scheme = new SchemeDarcula();
        scheme.setColor(EditorColorScheme.WHOLE_BACKGROUND, 0xCC0B1120);
        scheme.setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, 0xCC070B14);
        scheme.setColor(EditorColorScheme.LINE_DIVIDER, 0x28FFFFFF);
        scheme.setColor(EditorColorScheme.LINE_NUMBER, 0x7794A3B8);
        scheme.setColor(EditorColorScheme.LINE_NUMBER_CURRENT, 0xFFE2E8F0);
        scheme.setColor(EditorColorScheme.CURRENT_LINE, 0x1A60A5FA);
        scheme.setColor(EditorColorScheme.TEXT_NORMAL, 0xFFF1F5F9);
        scheme.setColor(EditorColorScheme.KEYWORD, 0xFFC084FC);
        scheme.setColor(EditorColorScheme.LITERAL, 0xFF6EE7B7);
        scheme.setColor(EditorColorScheme.COMMENT, 0xFF64748B);
        scheme.setColor(EditorColorScheme.FUNCTION_NAME, 0xFF38BDF8);
        scheme.setColor(EditorColorScheme.COMPLETION_WND_BACKGROUND, 0xF0111827);
        scheme.setColor(EditorColorScheme.COMPLETION_WND_CORNER, 0xFF334155);
        scheme.setColor(EditorColorScheme.COMPLETION_WND_TEXT_PRIMARY, 0xFFF8FAFC);
        scheme.setColor(EditorColorScheme.COMPLETION_WND_TEXT_SECONDARY, 0xFF94A3B8);
        scheme.setColor(EditorColorScheme.COMPLETION_WND_ITEM_CURRENT, 0x443B82F6);
        mEditor.setColorScheme(scheme);

        String initialCode;
        if (existing != null) {
            initialCode = existing.code;
            if (!initialCode.contains("@name")) {
                initialCode = "// @name " + existing.name + "\n"
                        + (existing.description.isEmpty() ? "" : "// @description " + existing.description + "\n")
                        + "\n" + initialCode;
            }
        } else {
            initialCode = "// @name 新建脚本\n"
                    + "// @description 在这里描述脚本用途\n"
                    + "\n"
                    + "function main(ctx) {\n"
                    + "    api.toast(\"触发: \" + ctx.triggerAction);\n"
                    + "    helper();\n"
                    + "}\n"
                    + "\n"
                    + "function helper() {\n"
                    + "    api.log(\"自定义脚本运行成功\");\n"
                    + "}\n";
        }
        mEditor.setText(initialCode);

        contentCol.addView(mEditor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ));

        // Mini execution console (hidden until Run is tapped)
        mConsolePanel = new LinearLayout(this);
        mConsolePanel.setOrientation(LinearLayout.VERTICAL);
        mConsolePanel.setBackgroundColor(0xEE070B14);
        mConsolePanel.setVisibility(View.GONE);
        mConsolePanel.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout consoleTop = new LinearLayout(this);
        consoleTop.setOrientation(LinearLayout.HORIZONTAL);
        consoleTop.setGravity(Gravity.CENTER_VERTICAL);

        mConsoleHeader = new TextView(this);
        mConsoleHeader.setText("控制台");
        mConsoleHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mConsoleHeader.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mConsoleHeader.setTextColor(COLOR_SUCCESS);
        consoleTop.addView(mConsoleHeader, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeConsole = new TextView(this);
        closeConsole.setText("收起 ✕");
        closeConsole.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        closeConsole.setTextColor(0xFF94A3B8);
        closeConsole.setPadding(dp(8), dp(2), dp(4), dp(2));
        closeConsole.setOnClickListener(v -> mConsolePanel.setVisibility(View.GONE));
        consoleTop.addView(closeConsole);
        mConsolePanel.addView(consoleTop);

        ScrollView cScroll = new ScrollView(this);
        mConsoleBody = new TextView(this);
        mConsoleBody.setTypeface(Typeface.MONOSPACE);
        mConsoleBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mConsoleBody.setTextColor(0xFFE2E8F0);
        mConsoleBody.setPadding(0, dp(4), 0, 0);
        cScroll.addView(mConsoleBody);
        mConsolePanel.addView(cScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(96)
        ));
        contentCol.addView(mConsolePanel);

        // Quick symbol bar
        HorizontalScrollView symScroll = new HorizontalScrollView(this);
        symScroll.setHorizontalScrollBarEnabled(false);
        symScroll.setBackgroundColor(0xDD0B1120);

        LinearLayout symBar = new LinearLayout(this);
        symBar.setOrientation(LinearLayout.HORIZONTAL);
        symBar.setPadding(dp(8), dp(6), dp(8), dp(6));

        String[] symbols = {"⇥", "api.", "(", ")", "{", "}", "[", "]", "\"", "'", ";", "=", ".", "//", "=>"};
        for (final String sym : symbols) {
            TextView chip = new TextView(this);
            chip.setText(sym);
            chip.setTextColor(COLOR_TEXT);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            chip.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            chip.setPadding(dp(12), dp(6), dp(12), dp(6));
            chip.setBackground(pillDrawable(0x26FFFFFF, 0x44FFFFFF));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lp.setMargins(0, 0, dp(6), 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                String insert = "⇥".equals(sym) ? "    " : sym;
                mEditor.requestFocus();
                mEditor.commitText(insert);
                if ("api.".equals(sym) || ".".equals(sym)) {
                    mEditor.postDelayed(() -> {
                        try {
                            mEditor.getComponent(EditorAutoCompletion.class).requireCompletion();
                        } catch (Throwable ignored) {
                        }
                    }, 80);
                }
            });
            symBar.addView(chip);
        }
        symScroll.addView(symBar);
        contentCol.addView(symScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        blurTarget.addView(contentCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        root.addView(blurTarget, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // Floating BlurView glass toolbar
        final BlurView topBlur = new BlurView(this);
        topBlur.setupWith(blurTarget).setBlurRadius(22f).setBlurAutoUpdate(true);
        topBlur.setOverlayColor(0x330F172A);
        topBlur.setBackground(glassSurface(0x301E293B, 0x1A0F172A, 0x44FFFFFF, 0f));

        final LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(36), dp(10), dp(10));

        TextView backBtn = makeToolbarPill("‹", COLOR_TEXT, 0x22FFFFFF, 0x44FFFFFF);
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        backBtn.setPadding(dp(12), dp(2), dp(12), dp(3));
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn);

        TextView titleView = new TextView(this);
        titleView.setText(mIsNew ? "新建" : "编辑");
        titleView.setTextColor(COLOR_TEXT);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setPadding(dp(8), 0, dp(4), 0);
        topBar.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView undoBtn = makeToolbarPill("↶", COLOR_TEXT, 0x22FFFFFF, 0x33FFFFFF);
        undoBtn.setOnClickListener(v -> mEditor.undo());
        topBar.addView(undoBtn, marginRight(dp(5)));

        TextView redoBtn = makeToolbarPill("↷", COLOR_TEXT, 0x22FFFFFF, 0x33FFFFFF);
        redoBtn.setOnClickListener(v -> mEditor.redo());
        topBar.addView(redoBtn, marginRight(dp(5)));

        TextView aiBtn = makeToolbarPill("✦ AI", 0xFFC4B5FD, 0x338B5CF6, 0x88A78BFA);
        aiBtn.setOnClickListener(v -> {
            if (AiConfigStore.getApiKey(this).isEmpty()) {
                Toast.makeText(this, "请先在「设置」中填入 API Key", Toast.LENGTH_LONG).show();
                return;
            }
            Intent ai = new Intent(this, AiGenerateActivity.class);
            ai.putExtra(AiGenerateActivity.EXTRA_EXISTING_CODE, mEditor.getText().toString());
            startActivityForResult(ai, REQ_AI_EDIT);
        });
        topBar.addView(aiBtn, marginRight(dp(5)));

        TextView exportBtn = makeToolbarPill("导出", COLOR_TEXT, 0x22FFFFFF, 0x44FFFFFF);
        exportBtn.setOnClickListener(v -> startExportJs());
        topBar.addView(exportBtn, marginRight(dp(5)));

        TextView runBtn = makeToolbarPill("运行", COLOR_SUCCESS, 0x2634D399, 0x6634D399);
        runBtn.setOnClickListener(v -> runWithConsole());
        topBar.addView(runBtn, marginRight(dp(5)));

        TextView saveBtn = makeToolbarPill("保存", COLOR_TEXT, 0x773B82F6, 0xAA93C5FD);
        saveBtn.setOnClickListener(v -> {
            saveCurrent(true);
            finish();
        });
        topBar.addView(saveBtn);

        topBlur.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        View divider = new View(this);
        divider.setBackgroundColor(0x33FFFFFF);
        FrameLayout.LayoutParams divLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        );
        divLp.gravity = Gravity.BOTTOM;
        topBlur.addView(divider, divLp);

        root.addView(topBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            topBar.setPadding(dp(10), top + dp(8), dp(10), dp(10));
            contentCol.setPadding(0, top + dp(56), 0, bottom);
            return insets;
        });

        setContentView(root);

        if (jumpLine > 0) {
            mEditor.post(() -> jumpToLine(jumpLine));
        }
    }

    private void runWithConsole() {
        saveCurrent(false);
        mConsolePanel.setVisibility(View.VISIBLE);
        mConsoleHeader.setText("运行中...");
        mConsoleHeader.setTextColor(0xFFFBBF24);
        mConsoleBody.setText("正在执行 " + mScriptId + " ...");

        ScriptEngine.executeAsync(this, "editor_test", mScriptId, false, "", res -> runOnUiThread(() -> {
            if (res.ok) {
                mConsoleHeader.setText("✓ 完成 · " + res.elapsedMs + " ms");
                mConsoleHeader.setTextColor(COLOR_SUCCESS);
                mConsoleBody.setText(res.output == null || res.output.isEmpty() ? "(无日志输出)" : res.output);
                mConsoleBody.setTextColor(0xFFE2E8F0);
            } else {
                mConsoleHeader.setText("✕ 异常 · " + res.elapsedMs + " ms");
                mConsoleHeader.setTextColor(COLOR_DANGER);
                String text = res.error == null ? "未知错误" : res.error;
                if (res.output != null && !res.output.isEmpty()) {
                    text += "\n--- 输出 ---\n" + res.output;
                }
                mConsoleBody.setText(text);
                mConsoleBody.setTextColor(COLOR_DANGER);
                if (res.errorLine > 0) {
                    jumpToLine(res.errorLine);
                }
            }
        }));
    }

    private void jumpToLine(int line1Based) {
        try {
            int maxLine = mEditor.getText().getLineCount() - 1;
            int target = Math.max(0, Math.min(line1Based - 1, maxLine));
            mEditor.jumpToLine(target);
            mEditor.setSelection(target, 0);
        } catch (Throwable ignored) {
        }
    }

    private void startExportJs() {
        String code = mEditor.getText().toString();
        String[] meta = ScriptStore.parseHeaderMeta(code, "script");
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/javascript");
        intent.putExtra(Intent.EXTRA_TITLE, meta[0] + ".js");
        startActivityForResult(intent, REQ_EXPORT_JS);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_AI_EDIT && resultCode == RESULT_OK && data != null) {
            String newCode = data.getStringExtra(AiGenerateActivity.EXTRA_RESULT_CODE);
            if (newCode != null && !newCode.trim().isEmpty()) {
                mEditor.setText(newCode);
                Toast.makeText(this, "✦ AI 调整已应用", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (requestCode == REQ_EXPORT_JS && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os != null) {
                    os.write(mEditor.getText().toString().getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "导出成功", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Toast.makeText(this, "导出失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (mEditor != null) {
            mEditor.release();
        }
        super.onDestroy();
    }

    private void saveCurrent(boolean showToast) {
        String code = mEditor.getText().toString();
        String[] meta = ScriptStore.parseHeaderMeta(code, "未命名脚本");
        ScriptStore.upsert(this, new ScriptItem(mScriptId, meta[0], meta[1], code, mIsBuiltIn, mSourceUrl));
        if (showToast) {
            Toast.makeText(this, "已保存: " + meta[0], Toast.LENGTH_SHORT).show();
        }
    }

    private TextView makeToolbarPill(String text, int textColor, int fillColor, int strokeColor) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        tv.setBackground(pillDrawable(fillColor, strokeColor));
        return tv;
    }

    private LinearLayout.LayoutParams marginRight(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.setMargins(0, 0, px, 0);
        return lp;
    }

    private void configureEdgeToEdge() {
        Window window = getWindow();
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
    }

    private GradientDrawable glassSurface(int topColor, int bottomColor, int strokeColor, float radius) {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{topColor, bottomColor}
        );
        bg.setCornerRadius(radius);
        bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    private GradientDrawable pillDrawable(int fillColor, int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), strokeColor);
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
