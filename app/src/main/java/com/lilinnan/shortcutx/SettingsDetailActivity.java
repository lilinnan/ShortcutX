package com.lilinnan.shortcutx;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;

import com.lilinnan.shortcutx.data.AiConfigStore;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.ShortcutTriggers;
import com.lilinnan.shortcutx.data.TriggerRuleStore;
import com.lilinnan.shortcutx.ui.AuroraBackgroundView;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;
import com.lilinnan.shortcutx.ui.liquid.HeaderAction;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassHost;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassToggleView;
import com.lilinnan.shortcutx.ui.liquid.LiquidViews;
import com.lilinnan.shortcutx.ui.liquid.SubpageShellController;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Dedicated subpage Activity for Settings detail screens:
 * - {@link #PAGE_ACCENT}: Theme accent color picker with live preview
 * - {@link #PAGE_AI}: AI model provider, credentials, and connectivity test
 * - {@link #PAGE_MCP}: Local MCP server toggle, Bearer token, CLI command, and client config
 */
public class SettingsDetailActivity extends BaseActivity {

    public static final String EXTRA_PAGE = "settings_page";
    public static final String PAGE_ACCENT = "accent";
    public static final String PAGE_AI = "ai";
    public static final String PAGE_MCP = "mcp";
    public static final String PAGE_BACKUP = "backup";

    private static final int REQ_EXPORT_BACKUP = 3001;
    private static final int REQ_IMPORT_BACKUP = 3002;

    private String mPage;
    private boolean mLight;
    private ScriptApi mApi;
    private LinearLayout mContent;
    private SubpageShellController mShell;
    private Runnable mHeaderSaveAction;

    public static void open(Context context, String page) {
        Intent intent = new Intent(context, SettingsDetailActivity.class);
        intent.putExtra(EXTRA_PAGE, page);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mPage = getIntent() != null ? getIntent().getStringExtra(EXTRA_PAGE) : null;
        if (mPage == null || mPage.isEmpty()) {
            finish();
            return;
        }

        mLight = ThemeManager.isLight(this);
        mApi = new ScriptApi(this);
        UiKit.configureEdgeToEdge(this, mLight);

        FrameLayout contentRoot = new FrameLayout(this);
        AuroraBackgroundView bg = new AuroraBackgroundView(this);
        contentRoot.addView(bg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);

        mContent = new LinearLayout(this);
        mContent.setOrientation(LinearLayout.VERTICAL);
        mContent.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 14), UiKit.dp(this, 14), UiKit.dp(this, 28));
        scroll.addView(mContent);

        contentRoot.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mShell = LiquidGlassHost.attachSubpageShell(
                this,
                contentRoot,
                mLight,
                pageTitle(),
                this::finish,
                (statusTop, navBottom, imeBottom, imeVisible) -> mContent.setPadding(
                        UiKit.dp(this, 14),
                        UiKit.dp(this, 14),
                        UiKit.dp(this, 14),
                        Math.max(navBottom, imeBottom) + UiKit.dp(this, 24)
                )
        );

        renderPage();
    }

    private String pageTitle() {
        switch (mPage) {
            case PAGE_ACCENT:
                return "主题色";
            case PAGE_AI:
                return "AI 模型";
            case PAGE_MCP:
                return "MCP 服务";
            case PAGE_BACKUP:
                return "备份与恢复";
            default:
                return "设置";
        }
    }

    private void renderPage() {
        mContent.removeAllViews();
        mHeaderSaveAction = null;
        if (PAGE_ACCENT.equals(mPage)) {
            renderAccentPage();
        } else if (PAGE_AI.equals(mPage)) {
            renderAiPage();
        } else if (PAGE_MCP.equals(mPage)) {
            renderMcpPage();
        } else if (PAGE_BACKUP.equals(mPage)) {
            renderBackupPage();
        }
        updateHeaderActions();
        if (mShell != null) mShell.notifyContentChanged();
    }

    private void updateHeaderActions() {
        if (mShell == null) return;
        List<HeaderAction> actions = new ArrayList<>();
        if (mHeaderSaveAction != null) {
            actions.add(HeaderAction.primary("保存", ThemeManager.accent(this, mLight), mHeaderSaveAction));
        }
        mShell.setHeaderActions(actions);
    }

    // =========================================================================
    // Page 1: Theme Accent Color
    // =========================================================================

    private void renderAccentPage() {
        int currentIdx = ThemeManager.getAccentIndex(this);
        int accent = ThemeManager.accent(this, mLight);

        // Live preview card
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "预览"));
        LinearLayout preview = UiKit.makeCard(this, mLight, false);

        LinearLayout previewRow = new LinearLayout(this);
        previewRow.setOrientation(LinearLayout.HORIZONTAL);
        previewRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView previewChip = UiKit.makeSmallChip(
                this,
                ThemeManager.getAccentName(this),
                accent,
                ThemeManager.tabSelectedFill(mLight),
                ThemeManager.tabSelectedStroke(mLight)
        );
        previewChip.setTypeface(Typeface.DEFAULT_BOLD);
        previewRow.addView(previewChip);

        View spacer = new View(this);
        previewRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        LiquidGlassToggleView previewToggle = UiKit.makeToggleSwitch(this, mLight, true);
        previewRow.addView(previewToggle);
        preview.addView(previewRow);

        View gap = new View(this);
        preview.addView(gap, new LinearLayout.LayoutParams(1, UiKit.dp(this, 12)));

        LiquidGlassButtonView previewBtn = LiquidViews.createButton(
                this,
                "主操作按钮",
                LiquidGlassButtonView.VARIANT_PRIMARY,
                mLight,
                42f,
                14.5f,
                true,
                () -> {}
        );
        preview.addView(previewBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mContent.addView(preview);

        // Color palette list
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "预设配色"));
        LinearLayout group = UiKit.makeGroupCard(this, mLight);

        for (int i = 0; i < ThemeManager.ACCENT_NAMES.length; i++) {
            if (i > 0) group.addView(UiKit.makeInsetDivider(this, mLight));
            final int idx = i;
            boolean selected = (idx == currentIdx);
            int color = mLight ? ThemeManager.ACCENT_LIGHT[idx] : ThemeManager.ACCENT_DARK[idx];

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(UiKit.dp(this, 52));
            row.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 12), UiKit.dp(this, 16), UiKit.dp(this, 12));
            UiKit.applyPressEffect(row, mLight);

            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(color);
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(UiKit.dp(this, 22), UiKit.dp(this, 22));
            dlp.rightMargin = UiKit.dp(this, 14);
            row.addView(dot, dlp);

            TextView label = new TextView(this);
            label.setText(ThemeManager.ACCENT_NAMES[idx]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            label.setTextColor(ThemeManager.textPrimary(mLight));
            if (selected) label.setTypeface(Typeface.DEFAULT_BOLD);
            row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (selected) {
                TextView check = new TextView(this);
                check.setText("✓");
                check.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                check.setTypeface(Typeface.DEFAULT_BOLD);
                check.setTextColor(color);
                row.addView(check);
            }

            row.setOnClickListener(v -> {
                ThemeManager.setAccentIndex(this, idx);
                renderPage();
            });
            group.addView(row);
        }
        mContent.addView(group);
    }

    // =========================================================================
    // Page 2: AI Model Configuration
    // =========================================================================

    private void renderAiPage() {
        final EditText urlInput = UiKit.makeInput(this, mLight, "API URL", AiConfigStore.getUrl(this), false);
        final EditText keyInput = UiKit.makeInput(this, mLight, "API Key", AiConfigStore.getApiKey(this), true);
        final EditText modelInput = UiKit.makeInput(this, mLight, "模型名称", AiConfigStore.getModel(this), false);
        final EditText timeoutInput = UiKit.makeInput(this, mLight, "超时（秒）",
                String.valueOf(AiConfigStore.getTimeoutSec(this)), false);
        timeoutInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText sysInput = UiKit.makeInput(this, mLight, "系统提示词（可选）", AiConfigStore.getSystemPrompt(this), false);
        sysInput.setSingleLine(false);
        sysInput.setMinLines(3);

        // Header actions removed: keep save controls anchored at the bottom of the form
        mHeaderSaveAction = null;

        // Provider presets
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "快速预设"));
        String[][] presets = {
                {"DeepSeek", "https://api.deepseek.com/chat/completions", "deepseek-chat"},
                {"OpenAI", "https://api.openai.com/v1/chat/completions", "gpt-4o-mini"},
                {"Gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.5-flash"},
                {"硅基流动", "https://api.siliconflow.cn/v1/chat/completions", "Qwen/Qwen2.5-VL-72B-Instruct"}
        };
        LinearLayout pRow = new LinearLayout(this);
        pRow.setOrientation(LinearLayout.HORIZONTAL);
        pRow.setPadding(0, 0, 0, UiKit.dp(this, 14));
        for (int i = 0; i < presets.length; i++) {
            final String[] p = presets[i];
            TextView chip = UiKit.makeSmallChip(
                    this, p[0],
                    ThemeManager.textPrimary(mLight),
                    ThemeManager.cardTop(mLight),
                    ThemeManager.cardStroke(mLight)
            );
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(i == 0 ? 0 : UiKit.dp(this, 6), 0, 0, 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                urlInput.setText(p[1]);
                modelInput.setText(p[2]);
            });
            pRow.addView(chip);
        }
        mContent.addView(pRow);

        // Credentials & Endpoint Card
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "接口配置"));
        LinearLayout card = UiKit.makeCard(this, mLight, false);
        card.addView(fieldLabel("接口地址"));
        card.addView(urlInput);
        card.addView(fieldLabel("API Key"));
        card.addView(keyInput);
        card.addView(fieldLabel("模型"));
        card.addView(modelInput);
        card.addView(fieldLabel("超时（秒）"));
        card.addView(timeoutInput);
        card.addView(fieldLabel("系统提示词"));
        card.addView(sysInput);
        mContent.addView(card);

        // Test connection card
        final TextView status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setTextColor(ThemeManager.textMuted(mLight));
        status.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 2), UiKit.dp(this, 4), UiKit.dp(this, 12));
        mContent.addView(status);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setClipChildren(false);
        btnRow.setClipToPadding(false);

        LiquidGlassButtonView testBtn = LiquidViews.createButton(
                this,
                "测试连接",
                LiquidGlassButtonView.VARIANT_SECONDARY,
                mLight,
                44f,
                15f,
                true,
                () -> {
                    saveAi(urlInput, keyInput, modelInput, sysInput, timeoutInput);
                    status.setText("正在测试连接...");
                    status.setTextColor(ThemeManager.textMuted(mLight));
                    final long t0 = System.currentTimeMillis();
                    Executors.newSingleThreadExecutor().execute(() -> {
                        final String resp = mApi.ai.chat("请只回复 OK", "");
                        final long ms = System.currentTimeMillis() - t0;
                        runOnUiThread(() -> {
                            if (resp != null && !resp.isEmpty() && !resp.startsWith("请先")
                                    && !resp.startsWith(ScriptApi.AI_ERROR_PREFIX)) {
                                status.setText("连接成功（" + ms + " ms）");
                                status.setTextColor(ThemeManager.accent(this, mLight));
                            } else {
                                status.setText("连接失败：" + (resp == null || resp.isEmpty() ? "请检查配置" : resp));
                                status.setTextColor(ThemeManager.danger(mLight));
                            }
                        });
                    });
                }
        );
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.rightMargin = UiKit.dp(this, 10);
        btnRow.addView(testBtn, tLp);

        LiquidGlassButtonView saveBtn = LiquidViews.createButton(
                this,
                "保存",
                LiquidGlassButtonView.VARIANT_PRIMARY,
                mLight,
                44f,
                15f,
                true,
                () -> {
                    saveAi(urlInput, keyInput, modelInput, sysInput, timeoutInput);
                    Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
                }
        );
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mContent.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void saveAi(EditText url, EditText key, EditText model, EditText sys, EditText timeout) {
        AiConfigStore.save(this,
                url.getText().toString(),
                key.getText().toString(),
                model.getText().toString(),
                sys.getText().toString());
        try {
            AiConfigStore.setTimeoutSec(this, Integer.parseInt(timeout.getText().toString().trim()));
        } catch (Throwable ignored) {
        }
    }

    // =========================================================================
    // Page 3: Local MCP Server (Model Context Protocol)
    // =========================================================================

    private void renderMcpPage() {
        boolean running = McpServer.isRunning();
        final String endpoint = McpServer.getEndpointUrl();
        final String cliCmd = McpServer.getCliStartCommand();
        final String token = McpServer.getOrCreateToken(this);
        final String finalConfig = McpServer.buildClientConfigString(this, true);

        LinearLayout statusGroup = UiKit.makeGroupCard(this, mLight);

        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);
        toggleRow.setMinimumHeight(UiKit.dp(this, 54));
        toggleRow.setClipChildren(false);
        toggleRow.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 6), UiKit.dp(this, 6), UiKit.dp(this, 6));
        UiKit.applyPressEffect(toggleRow, mLight);

        TextView toggleLabel = new TextView(this);
        toggleLabel.setText("启用本机 MCP 服务");
        toggleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        toggleLabel.setTextColor(ThemeManager.textPrimary(mLight));
        toggleRow.addView(toggleLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final LiquidGlassToggleView sw = UiKit.makeToggleSwitch(this, mLight, running, checked -> {
            McpServer.setEnabled(this, checked);
            if (checked) McpServerService.start(this);
            else McpServerService.stop(this);
            toggleRow.postDelayed(this::renderPage, 220);
        });
        toggleRow.addView(sw);
        toggleRow.setOnClickListener(v -> {
            boolean next = !sw.isChecked();
            sw.setChecked(next);
            McpServer.setEnabled(this, next);
            if (next) McpServerService.start(this);
            else McpServerService.stop(this);
            toggleRow.postDelayed(this::renderPage, 220);
        });
        statusGroup.addView(toggleRow);
        statusGroup.addView(UiKit.makeInsetDivider(this, mLight));

        LinearLayout addrRow = UiKit.makeListRow(
                this, mLight,
                "MCP 端点", "Streamable HTTP · JSON-RPC 2.0",
                endpoint,
                running ? ThemeManager.accent(this, mLight) : ThemeManager.textMuted(mLight),
                false
        );
        addrRow.setOnClickListener(v -> copyText("MCP Endpoint", endpoint, "已复制 MCP 地址"));
        statusGroup.addView(addrRow);
        statusGroup.addView(UiKit.makeInsetDivider(this, mLight));

        LinearLayout tokRow = UiKit.makeListRow(
                this, mLight,
                "Bearer 令牌", "默认强制鉴权，防止本地恶意应用越权",
                token,
                ThemeManager.textSecondary(mLight),
                false
        );
        tokRow.setOnClickListener(v -> copyText("MCP Token", token, "已复制令牌"));
        statusGroup.addView(tokRow);
        mContent.addView(statusGroup);

        // One-command CLI startup card
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "命令行启动并获取配置"));
        LinearLayout cliCard = UiKit.makeCard(this, mLight, false);
        TextView cliTv = new TextView(this);
        cliTv.setText(cliCmd);
        cliTv.setTypeface(Typeface.MONOSPACE);
        cliTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        cliTv.setTextColor(ThemeManager.textPrimary(mLight));
        cliTv.setTextIsSelectable(true);
        cliCard.addView(cliTv);
        mContent.addView(cliCard);

        LiquidGlassButtonView copyCliBtn = LiquidViews.createButton(
                this, "复制启动命令", LiquidGlassButtonView.VARIANT_SECONDARY, mLight,
                42f, 14f, true, () -> copyText("ShortcutX MCP CLI", cliCmd, "已复制启动命令")
        );
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.setMargins(0, 0, 0, UiKit.dp(this, 10));
        mContent.addView(copyCliBtn, btnLp);

        // Ready-to-paste MCP Client JSON config card
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "AI Agent MCP 配置（可直接添加）"));
        LinearLayout cfgCard = UiKit.makeCard(this, mLight, false);
        TextView cfgTv = new TextView(this);
        cfgTv.setText(finalConfig);
        cfgTv.setTypeface(Typeface.MONOSPACE);
        cfgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        cfgTv.setTextColor(ThemeManager.textPrimary(mLight));
        cfgTv.setTextIsSelectable(true);
        cfgCard.addView(cfgTv);
        mContent.addView(cfgCard);

        mHeaderSaveAction = null;

        LiquidGlassButtonView copyCfgBtn = LiquidViews.createButton(
                this, "复制 MCP 配置 JSON", LiquidGlassButtonView.VARIANT_PRIMARY, mLight,
                44f, 15f, true, () -> copyText("ShortcutX MCP Config", finalConfig, "已复制 MCP 配置")
        );
        LinearLayout.LayoutParams btnLp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp2.setMargins(0, 0, 0, UiKit.dp(this, 8));
        mContent.addView(copyCfgBtn, btnLp2);

        LiquidGlassButtonView regenBtn = LiquidViews.createButton(
                this, "重置 Bearer 令牌", LiquidGlassButtonView.VARIANT_SECONDARY, mLight,
                42f, 14f, false, () -> {
                    McpServer.regenerateToken(this);
                    Toast.makeText(this, "已重新生成令牌", Toast.LENGTH_SHORT).show();
                    renderPage();
                }
        );
        mContent.addView(regenBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void copyText(String label, String text, String toastMsg) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    // =========================================================================
    // Page 4: Backup & Restore
    // =========================================================================

    private void renderBackupPage() {
        int scriptCount = ScriptStore.getAll(this).size();
        int activeRules = 0;
        for (String action : ShortcutTriggers.all().keySet()) {
            if (TriggerRuleStore.hasAnyActiveRule(TriggerRuleStore.get(this, action))) {
                activeRules++;
            }
        }

        mContent.addView(UiKit.makeSectionHeader(this, mLight, "当前数据"));
        LinearLayout infoGroup = UiKit.makeGroupCard(this, mLight);
        infoGroup.addView(UiKit.makeListRow(
                this, mLight,
                "脚本数量", null,
                scriptCount + " 个",
                ThemeManager.textSecondary(mLight),
                false
        ));
        infoGroup.addView(UiKit.makeInsetDivider(this, mLight));
        infoGroup.addView(UiKit.makeListRow(
                this, mLight,
                "已配置快捷键", null,
                activeRules + " 项",
                ThemeManager.textSecondary(mLight),
                false
        ));
        mContent.addView(infoGroup);

        mContent.addView(UiKit.makeSectionHeader(this, mLight, "备份操作"));
        LinearLayout actGroup = UiKit.makeGroupCard(this, mLight);

        LinearLayout exportRow = UiKit.makeListRow(
                this, mLight,
                "导出备份", "导出脚本、触发规则与应用配置为 JSON",
                null, 0, true
        );
        exportRow.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            i.putExtra(Intent.EXTRA_TITLE, "shortcutx-backup.json");
            startActivityForResult(i, REQ_EXPORT_BACKUP);
        });
        actGroup.addView(exportRow);

        actGroup.addView(UiKit.makeInsetDivider(this, mLight));

        LinearLayout importRow = UiKit.makeListRow(
                this, mLight,
                "恢复备份", "从 JSON 备份文件恢复脚本与规则",
                null, 0, true
        );
        importRow.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_IMPORT_BACKUP);
        });
        actGroup.addView(importRow);
        mContent.addView(actGroup);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_BACKUP) {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os != null) {
                    os.write(ScriptStore.exportBackupJson(this).getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "已导出备份", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Toast.makeText(this, "导出失败", Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            try (InputStream is = getContentResolver().openInputStream(uri);
                 BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line).append('\n');
                int n = ScriptStore.importBackupJson(this, sb.toString(), mApi);
                Toast.makeText(this, "已恢复 " + n + " 项", Toast.LENGTH_SHORT).show();
                renderPage();
            } catch (Throwable t) {
                Toast.makeText(this, "恢复失败", Toast.LENGTH_LONG).show();
            }
        }
    }

    private TextView fieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(ThemeManager.textMuted(mLight));
        tv.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 4), 0, UiKit.dp(this, 4));
        return tv;
    }
}
