package com.lilinnan.shortcutx.ui;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.MainActivity;
import com.lilinnan.shortcutx.McpServer;
import com.lilinnan.shortcutx.SettingsDetailActivity;
import com.lilinnan.shortcutx.data.AiConfigStore;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassToggleView;

/**
 * Tab 3: Pure WeChat Settings × Liquid Glass.
 * Grouped frosted glass cells, zero paragraphs, instant toggles and quiet inline expansions.
 */
public final class SettingsTabRenderer {

    private boolean mExpandEnv = false;

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        // Group 1: Appearance & AI
        LinearLayout g1 = UiKit.makeGroupCard(activity, light);

        // Dark mode instant Kyant0 LiquidToggle switch
        LinearLayout themeRow = new LinearLayout(activity);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        themeRow.setGravity(Gravity.CENTER_VERTICAL);
        themeRow.setMinimumHeight(UiKit.dp(activity, 52));
        themeRow.setClipChildren(false);
        themeRow.setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 4), UiKit.dp(activity, 6), UiKit.dp(activity, 4));
        UiKit.applyPressEffect(themeRow, light);
        TextView themeTitle = new TextView(activity);
        themeTitle.setText("深色模式");
        themeTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        themeTitle.setTextColor(ThemeManager.textPrimary(light));
        themeRow.addView(themeTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final LiquidGlassToggleView sw = UiKit.makeToggleSwitch(activity, light, !light, checked ->
                themeRow.postDelayed(() -> activity.setLightTheme(!checked), 180));
        themeRow.addView(sw);
        themeRow.setOnClickListener(v -> {
            boolean nextDark = !sw.isChecked();
            sw.setChecked(nextDark);
            themeRow.postDelayed(() -> activity.setLightTheme(!nextDark), 180);
        });
        g1.addView(themeRow);

        g1.addView(UiKit.makeInsetDivider(activity, light));

        // Accent Color -> dedicated SettingsDetailActivity page
        LinearLayout accentRow = UiKit.makeListRow(
                activity, light,
                "主题色", null,
                ThemeManager.getAccentName(activity),
                ThemeManager.accent(light),
                true
        );
        accentRow.setOnClickListener(v -> SettingsDetailActivity.open(activity, SettingsDetailActivity.PAGE_ACCENT));
        g1.addView(accentRow);

        g1.addView(UiKit.makeInsetDivider(activity, light));

        // AI Model -> dedicated SettingsDetailActivity page
        boolean hasKey = !AiConfigStore.getApiKey(activity).isEmpty();
        LinearLayout aiRow = UiKit.makeListRow(
                activity, light,
                "AI 模型", null,
                hasKey ? AiConfigStore.getModel(activity) : "未配置",
                hasKey ? ThemeManager.textSecondary(light) : ThemeManager.textMuted(light),
                true
        );
        aiRow.setOnClickListener(v -> SettingsDetailActivity.open(activity, SettingsDetailActivity.PAGE_AI));
        g1.addView(aiRow);

        container.addView(g1);

        // Group 2: Local MCP Server & Backup
        LinearLayout g2 = UiKit.makeGroupCard(activity, light);

        boolean mcpRunning = McpServer.isRunning();
        LinearLayout mcpRow = UiKit.makeListRow(
                activity, light,
                "MCP 服务", "供 AI Agent 读写/调试脚本与 Frida",
                mcpRunning ? "运行中 :" + McpServer.PORT : "已关闭",
                mcpRunning ? ThemeManager.accent(light) : ThemeManager.textMuted(light),
                true
        );
        mcpRow.setOnClickListener(v -> SettingsDetailActivity.open(activity, SettingsDetailActivity.PAGE_MCP));
        g2.addView(mcpRow);

        g2.addView(UiKit.makeInsetDivider(activity, light));

        LinearLayout backupRow = UiKit.makeListRow(activity, light, "备份与恢复", null, null, 0, true);
        backupRow.setOnClickListener(v -> SettingsDetailActivity.open(activity, SettingsDetailActivity.PAGE_BACKUP));
        g2.addView(backupRow);

        container.addView(g2);

        // Group 3: Environment, Extension Status & About
        LinearLayout g3 = UiKit.makeGroupCard(activity, light);

        Boolean rootOk = activity.getRootGranted();
        boolean bgOk = activity.isInMiuiNoRestrictList();
        NotificationManager nm = (NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
        boolean notifOk = nm == null || nm.areNotificationsEnabled();
        boolean allOk = (rootOk != null && rootOk) && bgOk && notifOk;

        LinearLayout envRow = UiKit.makeListRow(
                activity, light,
                "运行环境", null,
                allOk ? "正常" : "需检查",
                allOk ? ThemeManager.accent(light) : ThemeManager.WARN,
                true
        );
        envRow.setOnClickListener(v -> {
            mExpandEnv = !mExpandEnv;
            activity.refreshCurrentTab();
        });
        g3.addView(envRow);
        if (mExpandEnv) {
            g3.addView(UiKit.makeInsetDivider(activity, light));
            g3.addView(buildEnvInlineList(activity, light, rootOk, bgOk, notifOk));
        }

        g3.addView(UiKit.makeInsetDivider(activity, light));

        LinearLayout aboutRow = UiKit.makeListRow(
                activity, light,
                "版本", null,
                "v1.0.0", ThemeManager.textMuted(light),
                false
        );
        g3.addView(aboutRow);

        container.addView(g3);
    }

    private View buildEnvInlineList(
            MainActivity activity, boolean light, Boolean rootOk, boolean bgOk, boolean notifOk
    ) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout r1 = UiKit.makeListRow(
                activity, light,
                "Root 权限", null,
                rootOk == null ? "检测中" : (rootOk ? "已授权" : "未授权"),
                (rootOk != null && rootOk) ? ThemeManager.accent(light) : ThemeManager.danger(light),
                false
        );
        r1.setOnClickListener(v -> activity.recheckRoot());
        box.addView(r1);
        box.addView(UiKit.makeInsetDivider(activity, light));

        LinearLayout r2 = UiKit.makeListRow(
                activity, light,
                "后台无限制", null,
                bgOk ? "已开启" : "点击修复",
                bgOk ? ThemeManager.accent(light) : ThemeManager.WARN,
                !bgOk
        );
        r2.setOnClickListener(v -> {
            if (!bgOk && activity.addToMiuiNoRestrictList()) {
                activity.refreshCurrentTab();
            } else if (!bgOk) {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(i);
            }
        });
        box.addView(r2);
        box.addView(UiKit.makeInsetDivider(activity, light));

        LinearLayout r3 = UiKit.makeListRow(
                activity, light,
                "通知权限", null,
                notifOk ? "已开启" : "去开启",
                notifOk ? ThemeManager.accent(light) : ThemeManager.WARN,
                !notifOk
        );
        r3.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
            activity.startActivity(i);
        });
        box.addView(r3);
        box.addView(UiKit.makeInsetDivider(activity, light));

        boolean hookSeen = ScriptStore.getLastHookTimestamp(activity) > 0;
        LinearLayout r4 = UiKit.makeListRow(
                activity, light,
                "Hook 回调", null,
                hookSeen ? "已连通" : "待触发",
                hookSeen ? ThemeManager.accent(light) : ThemeManager.textMuted(light),
                false
        );
        box.addView(r4);
        return box;
    }

    private TextView fieldLabel(Context ctx, boolean light, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(ThemeManager.textMuted(light));
        tv.setPadding(UiKit.dp(ctx, 2), UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 4));
        return tv;
    }
}
