package com.lilinnan.shortcutx;

import androidx.activity.ComponentActivity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.data.AiConfigStore;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.ui.AuroraBackgroundView;
import com.lilinnan.shortcutx.ui.GlassDialog;
import com.lilinnan.shortcutx.ui.JsEditorLanguage;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;
import com.lilinnan.shortcutx.ui.liquid.HeaderAction;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassHost;
import com.lilinnan.shortcutx.ui.liquid.LiquidIcon;
import com.lilinnan.shortcutx.ui.liquid.SubpageShellController;

import java.util.ArrayList;
import java.util.List;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;
import io.github.rosemoe.sora.widget.schemes.SchemeDarcula;

/**
 * Full-screen WeChat × Liquid Glass script editor powered by Sora Editor.
 * Supports light/dark mode, real-time api.* completion, AI edit, live console, and .js export.
 */
public class ScriptEditorActivity extends BaseActivity {

    public static final String EXTRA_SCRIPT_ID = "script_id";
    public static final String EXTRA_ERROR_LINE = "error_line";
    public static final String EXTRA_FRIDA_PKG = "frida_pkg";
    public static final String EXTRA_FRIDA_OWNER_SCRIPT_ID = "frida_owner_script_id";
    private static final int REQ_EXPORT_JS = 2001;
    private static final int REQ_AI_EDIT = 2002;

    private boolean mLight;
    private String mScriptId;
    private String mFridaPkg;
    private String mFridaOwnerScriptId;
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
        mLight = ThemeManager.isLight(this);
        UiKit.configureEdgeToEdge(this, mLight);

        String fridaPkg = getIntent().getStringExtra(EXTRA_FRIDA_PKG);
        if (fridaPkg != null && !fridaPkg.trim().isEmpty()) {
            mFridaPkg = fridaPkg.trim();
        }
        String fridaOwner = getIntent().getStringExtra(EXTRA_FRIDA_OWNER_SCRIPT_ID);
        if (fridaOwner != null && !fridaOwner.trim().isEmpty()) {
            mFridaOwnerScriptId = fridaOwner.trim();
        }
        String incomingId = getIntent().getStringExtra(EXTRA_SCRIPT_ID);
        int jumpLine = getIntent().getIntExtra(EXTRA_ERROR_LINE, -1);
        ScriptItem existing = (mFridaPkg == null && incomingId != null)
                ? ScriptStore.findById(this, incomingId) : null;
        if (mFridaPkg != null) {
            mScriptId = mFridaOwnerScriptId != null ? mFridaOwnerScriptId : "";
            mIsBuiltIn = false;
            String cur = mFridaOwnerScriptId != null
                    ? com.lilinnan.shortcutx.frida.FridaStore.getScriptForOwner(this, mFridaOwnerScriptId, mFridaPkg)
                    : null;
            mIsNew = cur == null;
        } else if (existing != null) {
            mScriptId = existing.id;
            mIsBuiltIn = existing.builtIn;
            mSourceUrl = existing.sourceUrl == null ? "" : existing.sourceUrl;
            mIsNew = false;
        } else {
            mScriptId = ScriptStore.newGeneratedId();
            mIsBuiltIn = false;
            mIsNew = true;
        }

        FrameLayout contentRoot = new FrameLayout(this);
        contentRoot.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setPadding(0, 0, 0, 0);

        mEditor = new CodeEditor(this);
        mEditor.setTypefaceText(Typeface.MONOSPACE);
        mEditor.setTextSize(14f);
        mEditor.setTabWidth(4);
        mEditor.setLineNumberEnabled(true);
        mEditor.setPinLineNumber(true);
        mEditor.setWordwrap(false);
        mEditor.setEditorLanguage(new JsEditorLanguage());
        mEditor.setColorScheme(buildEditorScheme(mLight));

        String initialCode;
        if (mFridaPkg != null) {
            String fridaCode = mFridaOwnerScriptId != null
                    ? com.lilinnan.shortcutx.frida.FridaStore.getScriptForOwner(this, mFridaOwnerScriptId, mFridaPkg)
                    : null;
            if (fridaCode != null) {
                initialCode = fridaCode;
            } else {
                initialCode = "// Frida 扩展脚本 · 目标应用: " + mFridaPkg + "\n"
                        + "// 正向调用（ShortcutX -> 目标 App）：api.frida.call(\"" + mFridaPkg + "\", \"ping\")\n"
                        + "// 反向回调（目标 App -> ShortcutX）：sx.emit(\"事件名\", 数据) / sx.call(\"方法名\", [参数], 15000)\n"
                        + "// 所属脚本内用 api.frida.on(\"方法名\", fn) 或 function onFrida(ctx) 接收\n"
                        + "\n"
                        + "sx.export(\"ping\", function () {\n"
                        + "    return { pong: true, pkg: sx.pkg };\n"
                        + "});\n";
            }
        } else if (existing != null) {
            initialCode = existing.code;
            if (!initialCode.contains("@name")) {
                initialCode = "// @name " + existing.name + "\n"
                        + (existing.description.isEmpty() ? "" : "// @description " + existing.description + "\n")
                        + "\n" + initialCode;
            }
        } else {
            initialCode = "// @name 新建脚本\n"
                    + "// @description 脚本说明\n"
                    + "\n"
                    + "function main(ctx) {\n"
                    + "    api.toast(\"触发: \" + ctx.triggerAction);\n"
                    + "}\n";
        }
        mEditor.setText(initialCode);

        contentCol.addView(mEditor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Live console panel (hidden until Run)
        mConsolePanel = new LinearLayout(this);
        mConsolePanel.setOrientation(LinearLayout.VERTICAL);
        mConsolePanel.setBackgroundColor(mLight ? 0xF5F2F2F7 : 0xF50E1014);
        mConsolePanel.setVisibility(View.GONE);

        View consoleTopLine = new View(this);
        consoleTopLine.setBackgroundColor(ThemeManager.divider(mLight));
        mConsolePanel.addView(consoleTopLine, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout consoleTop = new LinearLayout(this);
        consoleTop.setOrientation(LinearLayout.HORIZONTAL);
        consoleTop.setGravity(Gravity.CENTER_VERTICAL);
        consoleTop.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 4));

        mConsoleHeader = new TextView(this);
        mConsoleHeader.setText("输出");
        mConsoleHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mConsoleHeader.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mConsoleHeader.setTextColor(ThemeManager.accent(mLight));
        consoleTop.addView(mConsoleHeader, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeConsole = new TextView(this);
        closeConsole.setText("收起");
        closeConsole.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        closeConsole.setTextColor(ThemeManager.textMuted(mLight));
        closeConsole.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 4), UiKit.dp(this, 6), UiKit.dp(this, 4));
        UiKit.applyPressEffect(closeConsole, null, mLight, 8);
        closeConsole.setOnClickListener(v -> mConsolePanel.setVisibility(View.GONE));
        consoleTop.addView(closeConsole);
        mConsolePanel.addView(consoleTop);

        ScrollView cScroll = new ScrollView(this);
        mConsoleBody = new TextView(this);
        mConsoleBody.setTypeface(Typeface.MONOSPACE);
        mConsoleBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mConsoleBody.setTextColor(ThemeManager.textPrimary(mLight));
        mConsoleBody.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 2), UiKit.dp(this, 14), UiKit.dp(this, 10));
        cScroll.addView(mConsoleBody);
        mConsolePanel.addView(cScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 96)));
        contentCol.addView(mConsolePanel);

        // Quick symbol & undo/redo bar
        View symDivider = new View(this);
        symDivider.setBackgroundColor(ThemeManager.divider(mLight));
        contentCol.addView(symDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        HorizontalScrollView symScroll = new HorizontalScrollView(this);
        symScroll.setHorizontalScrollBarEnabled(false);
        symScroll.setBackgroundColor(mLight ? 0xF2F2F2F7 : 0xF20A0C10);

        LinearLayout symBar = new LinearLayout(this);
        symBar.setOrientation(LinearLayout.HORIZONTAL);
        symBar.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6));

        addSymbolChip(symBar, "撤销", v -> mEditor.undo());
        addSymbolChip(symBar, "重做", v -> mEditor.redo());
        String[] symbols = {"Tab", "api.", "(", ")", "{", "}", "[", "]", "\"", "'", ";", "=", ".", "//", "=>"};
        for (final String sym : symbols) {
            addSymbolChip(symBar, sym, v -> {
                String insert = "Tab".equals(sym) ? "    " : sym;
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
        }
        symScroll.addView(symBar);
        contentCol.addView(symScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentRoot.addView(contentCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        String headerTitle;
        if (mFridaPkg != null) {
            String appLabel = mFridaPkg;
            try {
                appLabel = String.valueOf(getPackageManager().getApplicationLabel(
                        getPackageManager().getApplicationInfo(mFridaPkg, 0)));
            } catch (Throwable ignored) {
            }
            headerTitle = "Frida · " + appLabel;
        } else {
            headerTitle = mIsNew ? "新建脚本" : "编辑";
        }

        SubpageShellController shell = LiquidGlassHost.attachSubpageShell(
                this,
                contentRoot,
                mLight,
                headerTitle,
                this::finish,
                (statusTop, navBottom, imeBottom, imeVisible) -> contentCol.setPadding(
                        0,
                        0,
                        0,
                        Math.max(navBottom, imeBottom)
                )
        );

        List<HeaderAction> headerActions = new ArrayList<>();
        headerActions.add(HeaderAction.text("AI", ThemeManager.textPrimary(mLight), false, () -> {
            if (AiConfigStore.getApiKey(this).isEmpty()) {
                Toast.makeText(this, "请先在「设置 - AI 模型」填写 API Key", Toast.LENGTH_LONG).show();
                return;
            }
            Intent ai = new Intent(this, AiGenerateActivity.class);
            ai.putExtra(AiGenerateActivity.EXTRA_EXISTING_CODE, mEditor.getText().toString());
            startActivityForResult(ai, REQ_AI_EDIT);
        }));
        headerActions.add(HeaderAction.text(mFridaPkg != null ? "状态" : "运行", ThemeManager.accent(mLight), true, () -> {
            if (mFridaPkg != null) {
                mConsolePanel.setVisibility(View.VISIBLE);
                mConsoleHeader.setText("Frida 状态 · " + mFridaPkg);
                mConsoleHeader.setTextColor(ThemeManager.accent(mLight));
                mConsoleBody.setText("正在查询注入状态...");
                mConsoleBody.setTextColor(ThemeManager.textMuted(mLight));
                final String pkg = mFridaPkg;
                final String ownerId = mFridaOwnerScriptId;
                new Thread(() -> {
                    final String status = FridaHub.statusJson(this, ownerId, pkg);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        mConsoleBody.setText(status);
                        mConsoleBody.setTextColor(ThemeManager.textPrimary(mLight));
                    });
                }, "frida-status-check").start();
            } else {
                runWithConsole();
            }
        }));
        headerActions.add(HeaderAction.icon(LiquidIcon.MORE, ThemeManager.textSecondary(mLight), () -> {
            String curCode = mEditor.getText().toString();
            List<String> opts = new ArrayList<>();
            final boolean shareOn = mFridaPkg == null && ScriptStore.isShareEnabled(this, mScriptId);
            if (mFridaPkg != null) {
                opts.add("热重载到目标 App");
                opts.add("移除扩展脚本");
            } else {
                if (ScriptStore.hasSettingsFunction(curCode)) opts.add("脚本设置");
                opts.add(shareOn ? "移除分享入口" : "设为分享入口");
            }
            opts.add("导出 .js 文件");
            opts.add("撤销");
            opts.add("重做");
            final String[] items = opts.toArray(new String[0]);
            GlassDialog.showMenu(this, null, items, which -> {
                String choice = items[which];
                if ("热重载到目标 App".equals(choice)) {
                    saveCurrent(false);
                    final String pkg = mFridaPkg;
                    final String ownerId = mFridaOwnerScriptId;
                    if (pkg == null || ownerId == null) return;
                    mConsolePanel.setVisibility(View.VISIBLE);
                    mConsoleHeader.setText("热重载 · " + pkg);
                    mConsoleHeader.setTextColor(ThemeManager.accent(mLight));
                    mConsoleBody.setText("正在热重载...");
                    mConsoleBody.setTextColor(ThemeManager.textMuted(mLight));
                    new Thread(() -> {
                        final String resp = FridaHub.reload(this, ownerId, pkg, 5000);
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            mConsoleBody.setText(resp);
                            mConsoleBody.setTextColor(ThemeManager.textPrimary(mLight));
                            boolean ok = false;
                            try {
                                ok = new org.json.JSONObject(resp).optBoolean("ok", false);
                            } catch (Throwable ignored) {
                            }
                            Toast.makeText(this, ok ? "热重载成功" : "热重载失败（详见控制台）", Toast.LENGTH_SHORT).show();
                        });
                    }, "frida-hot-reload").start();
                } else if ("移除扩展脚本".equals(choice)) {
                    GlassDialog.showConfirm(this, "移除扩展脚本", "确定移除 " + mFridaPkg + " 的 Frida 扩展脚本？", "移除", true, () -> {
                        if (mFridaOwnerScriptId != null) {
                            com.lilinnan.shortcutx.frida.FridaStore.removeScriptForOwner(this, mFridaOwnerScriptId, mFridaPkg);
                        }
                        Toast.makeText(this, "已移除", Toast.LENGTH_SHORT).show();
                        finish();
                    });
                } else if ("脚本设置".equals(choice)) {
                    saveCurrent(false);
                    ScriptEngine.runSettingsAsync(this, mScriptId, res -> runOnUiThread(() -> {
                        if (!res.ok && res.error != null) {
                            Toast.makeText(this, "设置执行失败: " + res.error, Toast.LENGTH_SHORT).show();
                        }
                    }));
                } else if ("设为分享入口".equals(choice) || "移除分享入口".equals(choice)) {
                    saveCurrent(false);
                    boolean next = !shareOn;
                    ScriptStore.setShareEnabled(this, mScriptId, next);
                    Toast.makeText(this, next ? "已加入系统分享面板" : "已从系统分享面板移除", Toast.LENGTH_SHORT).show();
                } else if ("导出 .js 文件".equals(choice)) {
                    startExportJs();
                } else if ("撤销".equals(choice)) {
                    mEditor.undo();
                } else {
                    mEditor.redo();
                }
            });
        }));
        headerActions.add(HeaderAction.primary("保存", ThemeManager.WECHAT_GREEN, () -> {
            saveCurrent(true);
            finish();
        }));
        shell.setHeaderActions(headerActions);

        if (jumpLine > 0) {
            mEditor.post(() -> jumpToLine(jumpLine));
        }
    }

    private EditorColorScheme buildEditorScheme(boolean light) {
        EditorColorScheme scheme = new SchemeDarcula();
        if (light) {
            scheme.setColor(EditorColorScheme.WHOLE_BACKGROUND, 0xFFF7F8FA);
            scheme.setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, 0xFFF2F2F7);
            scheme.setColor(EditorColorScheme.LINE_DIVIDER, 0x16000000);
            scheme.setColor(EditorColorScheme.LINE_NUMBER, 0xFF8E8E93);
            scheme.setColor(EditorColorScheme.LINE_NUMBER_CURRENT, 0xFF000000);
            scheme.setColor(EditorColorScheme.CURRENT_LINE, 0x1034C759);
            scheme.setColor(EditorColorScheme.TEXT_NORMAL, 0xFF1C1C1E);
            scheme.setColor(EditorColorScheme.KEYWORD, 0xFF248A3D);
            scheme.setColor(EditorColorScheme.LITERAL, 0xFFB45309);
            scheme.setColor(EditorColorScheme.COMMENT, 0xFF8E8E93);
            scheme.setColor(EditorColorScheme.FUNCTION_NAME, 0xFF007AFF);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_BACKGROUND, 0xFFFFFFFF);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_CORNER, 0xFFD1D5DB);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_TEXT_PRIMARY, 0xFF1C1C1E);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_TEXT_SECONDARY, 0xFF6B7280);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_ITEM_CURRENT, 0x1C34C759);
        } else {
            scheme.setColor(EditorColorScheme.WHOLE_BACKGROUND, 0xFF0B0C10);
            scheme.setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, 0xFF06070A);
            scheme.setColor(EditorColorScheme.LINE_DIVIDER, 0x1AFFFFFF);
            scheme.setColor(EditorColorScheme.LINE_NUMBER, 0x668E8E93);
            scheme.setColor(EditorColorScheme.LINE_NUMBER_CURRENT, 0xFFFFFFFF);
            scheme.setColor(EditorColorScheme.CURRENT_LINE, 0x14FFFFFF);
            scheme.setColor(EditorColorScheme.TEXT_NORMAL, 0xFFF2F4F8);
            scheme.setColor(EditorColorScheme.KEYWORD, 0xFF30D158);
            scheme.setColor(EditorColorScheme.LITERAL, 0xFFFFD60A);
            scheme.setColor(EditorColorScheme.COMMENT, 0xFF636366);
            scheme.setColor(EditorColorScheme.FUNCTION_NAME, 0xFF64D2FF);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_BACKGROUND, 0xF51C1C1E);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_CORNER, 0x26FFFFFF);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_TEXT_PRIMARY, 0xFFFFFFFF);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_TEXT_SECONDARY, 0xFF8E8E93);
            scheme.setColor(EditorColorScheme.COMPLETION_WND_ITEM_CURRENT, 0x2830D158);
        }
        return scheme;
    }

    private TextView makeHeaderAction(String text, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 8), UiKit.dp(this, 6));
        UiKit.applyPressEffect(tv, null, mLight, 8);
        return tv;
    }

    private void addSymbolChip(LinearLayout bar, String label, View.OnClickListener onClick) {
        TextView chip = UiKit.makeSmallChip(
                this,
                label,
                ThemeManager.textPrimary(mLight),
                mLight ? 0xE8FFFFFF : 0xD81C1C1E,
                mLight ? 0x10000000 : 0x18FFFFFF
        );
        chip.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, UiKit.dp(this, 6), 0);
        chip.setLayoutParams(lp);
        chip.setOnClickListener(onClick);
        bar.addView(chip);
    }

    private void runWithConsole() {
        saveCurrent(false);
        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(mEditor.getText().toString(), "");
        if (hm.isModule) {
            mConsolePanel.setVisibility(View.VISIBLE);
            mConsoleHeader.setText("无法运行 · 模块脚本");
            mConsoleHeader.setTextColor(ThemeManager.WARN);
            mConsoleBody.setText("此脚本声明了 // @module，无法单独运行。\n请在其他脚本中通过 require(\"" + mScriptId + "\") 导入调用。");
            mConsoleBody.setTextColor(ThemeManager.textSecondary(mLight));
            Toast.makeText(this, "模块脚本无法单独运行", Toast.LENGTH_SHORT).show();
            return;
        }
        mConsolePanel.setVisibility(View.VISIBLE);
        mConsoleHeader.setText("运行中...");
        mConsoleHeader.setTextColor(ThemeManager.WARN);
        mConsoleBody.setText("正在执行...");

        ScriptEngine.executeAsync(this, "editor_test", mScriptId, false, "", res -> runOnUiThread(() -> {
            if (res.ok) {
                mConsoleHeader.setText("完成 · " + res.elapsedMs + " ms");
                mConsoleHeader.setTextColor(ThemeManager.accent(mLight));
                mConsoleBody.setText(res.output == null || res.output.isEmpty() ? "(无输出)" : res.output);
                mConsoleBody.setTextColor(ThemeManager.textPrimary(mLight));
            } else {
                mConsoleHeader.setText("异常 · " + res.elapsedMs + " ms");
                mConsoleHeader.setTextColor(ThemeManager.DANGER);
                String text = res.error == null ? "未知错误" : res.error;
                if (res.output != null && !res.output.isEmpty()) {
                    text += "\n" + res.output;
                }
                mConsoleBody.setText(text);
                mConsoleBody.setTextColor(ThemeManager.DANGER);
                if (res.errorLine > 0) jumpToLine(res.errorLine);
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
            }
            return;
        }
        if (requestCode == REQ_EXPORT_JS && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os != null) {
                    os.write(mEditor.getText().toString().getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "已导出", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Toast.makeText(this, "导出失败", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (mEditor != null) mEditor.release();
        super.onDestroy();
    }

    private void saveCurrent(boolean showToast) {
        String code = mEditor.getText().toString();
        if (mFridaPkg != null) {
            try {
                if (mFridaOwnerScriptId == null) {
                    Toast.makeText(this, "缺少所属脚本 ID，无法保存", Toast.LENGTH_LONG).show();
                    return;
                }
                com.lilinnan.shortcutx.frida.FridaStore.setScriptForOwner(this, mFridaOwnerScriptId, mFridaPkg, code);
                if (showToast) {
                    Toast.makeText(this, "已保存（可点击右上角菜单热重载，或重启目标 App 生效）", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Toast.makeText(this, "保存失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            }
            return;
        }
        ScriptStore.HeaderMeta meta = ScriptStore.parseFullHeaderMeta(code, "未命名脚本");
        ScriptStore.upsert(this, new ScriptItem(
                mScriptId, meta.name, meta.description, code, mIsBuiltIn, mSourceUrl
        ));
        if (showToast) {
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
        }
    }
}
