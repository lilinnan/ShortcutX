package com.shortcutx.ui;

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

import com.shortcutx.ApiServer;
import com.shortcutx.ApiServerService;
import com.shortcutx.MainActivity;
import com.shortcutx.ScriptApi;
import com.shortcutx.data.AiConfigStore;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.frida.FridaStore;

import org.json.JSONArray;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;

/**
 * Tab 3: Pure WeChat Settings × Liquid Glass.
 * Grouped frosted glass cells, zero paragraphs, instant toggles and quiet inline expansions.
 */
public final class SettingsTabRenderer {

    private boolean mExpandAi = false;
    private boolean mExpandApi = false;
    private boolean mExpandEnv = false;
    private boolean mExpandExt = false;

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        // Group 1: Appearance & AI
        LinearLayout g1 = UiKit.makeGroupCard(activity, light);

        // Dark mode instant switch
        LinearLayout themeRow = new LinearLayout(activity);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        themeRow.setGravity(Gravity.CENTER_VERTICAL);
        themeRow.setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 13), UiKit.dp(activity, 16), UiKit.dp(activity, 13));
        UiKit.applyPressEffect(themeRow, light);
        TextView themeTitle = new TextView(activity);
        themeTitle.setText("深色模式");
        themeTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        themeTitle.setTextColor(ThemeManager.textPrimary(light));
        themeRow.addView(themeTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        FrameLayout sw = UiKit.makeToggleSwitch(activity, light, !light);
        themeRow.addView(sw);
        themeRow.setOnClickListener(v -> activity.setLightTheme(!light));
        g1.addView(themeRow);

        g1.addView(UiKit.makeInsetDivider(activity, light));

        // AI Model row + inline form
        boolean hasKey = !AiConfigStore.getApiKey(activity).isEmpty();
        LinearLayout aiRow = UiKit.makeListRow(
                activity, light,
                "AI 模型", null,
                hasKey ? AiConfigStore.getModel(activity) : "未配置",
                hasKey ? ThemeManager.textSecondary(light) : ThemeManager.textMuted(light),
                true
        );
        aiRow.setOnClickListener(v -> {
            mExpandAi = !mExpandAi;
            activity.refreshCurrentTab();
        });
        g1.addView(aiRow);
        if (mExpandAi) {
            g1.addView(UiKit.makeInsetDivider(activity, light));
            g1.addView(buildAiInlineForm(activity, light));
        }

        container.addView(g1);

        // Group 2: Local API & Backup
        LinearLayout g2 = UiKit.makeGroupCard(activity, light);

        boolean apiRunning = ApiServer.isRunning();
        LinearLayout apiRow = UiKit.makeListRow(
                activity, light,
                "本机 API", null,
                apiRunning ? ":" + ApiServer.PORT : "已关闭",
                apiRunning ? ThemeManager.accent(light) : ThemeManager.textMuted(light),
                true
        );
        apiRow.setOnClickListener(v -> {
            mExpandApi = !mExpandApi;
            activity.refreshCurrentTab();
        });
        g2.addView(apiRow);
        if (mExpandApi) {
            g2.addView(UiKit.makeInsetDivider(activity, light));
            g2.addView(buildApiInlineForm(activity, light));
        }

        g2.addView(UiKit.makeInsetDivider(activity, light));

        LinearLayout expRow = UiKit.makeListRow(activity, light, "导出备份", null, null, 0, true);
        expRow.setOnClickListener(v -> activity.openExportBackupPicker());
        g2.addView(expRow);

        g2.addView(UiKit.makeInsetDivider(activity, light));

        LinearLayout impRow = UiKit.makeListRow(activity, light, "恢复备份", null, null, 0, true);
        impRow.setOnClickListener(v -> activity.openImportBackupPicker());
        g2.addView(impRow);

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

        JSONArray extApps = FridaStore.listPackages(activity);
        LinearLayout extRow = UiKit.makeListRow(
                activity, light,
                "扩展状态", null,
                extApps.length() == 0 ? "无" : extApps.length() + " 项",
                ThemeManager.textMuted(light),
                true
        );
        extRow.setOnClickListener(v -> {
            mExpandExt = !mExpandExt;
            activity.refreshCurrentTab();
        });
        g3.addView(extRow);
        if (mExpandExt) {
            g3.addView(UiKit.makeInsetDivider(activity, light));
            g3.addView(buildExtInlineList(activity, light, extApps));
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

    private View buildAiInlineForm(MainActivity activity, boolean light) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 12), UiKit.dp(activity, 16), UiKit.dp(activity, 14));

        final EditText urlInput = UiKit.makeInput(activity, light, "API URL", AiConfigStore.getUrl(activity), false);
        final EditText keyInput = UiKit.makeInput(activity, light, "API Key", AiConfigStore.getApiKey(activity), true);
        final EditText modelInput = UiKit.makeInput(activity, light, "模型名称", AiConfigStore.getModel(activity), false);
        final EditText timeoutInput = UiKit.makeInput(activity, light, "超时（秒）",
                String.valueOf(AiConfigStore.getTimeoutSec(activity)), false);
        timeoutInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText sysInput = UiKit.makeInput(activity, light, "系统提示词（可选）", AiConfigStore.getSystemPrompt(activity), false);
        sysInput.setSingleLine(false);
        sysInput.setMinLines(2);

        // Concise preset strip
        String[][] presets = {
                {"DeepSeek", "https://api.deepseek.com/chat/completions", "deepseek-chat"},
                {"OpenAI", "https://api.openai.com/v1/chat/completions", "gpt-4o-mini"},
                {"Gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.5-flash"},
                {"硅基流动", "https://api.siliconflow.cn/v1/chat/completions", "Qwen/Qwen2.5-VL-72B-Instruct"}
        };
        LinearLayout pRow = new LinearLayout(activity);
        pRow.setOrientation(LinearLayout.HORIZONTAL);
        pRow.setPadding(0, 0, 0, UiKit.dp(activity, 10));
        for (int i = 0; i < presets.length; i++) {
            final String[] p = presets[i];
            TextView chip = UiKit.makeSmallChip(activity, p[0], ThemeManager.textPrimary(light),
                    ThemeManager.subtleFill(light), ThemeManager.cardStroke(light));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(i == 0 ? 0 : UiKit.dp(activity, 5), 0, 0, 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                urlInput.setText(p[1]);
                modelInput.setText(p[2]);
            });
            pRow.addView(chip);
        }
        box.addView(pRow);

        box.addView(fieldLabel(activity, light, "接口地址"));
        box.addView(urlInput);
        box.addView(fieldLabel(activity, light, "API Key"));
        box.addView(keyInput);
        box.addView(fieldLabel(activity, light, "模型"));
        box.addView(modelInput);
        box.addView(fieldLabel(activity, light, "超时（秒）"));
        box.addView(timeoutInput);
        box.addView(fieldLabel(activity, light, "系统提示词"));
        box.addView(sysInput);

        final TextView status = new TextView(activity);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setTextColor(ThemeManager.textMuted(light));
        status.setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 8));
        box.addView(status);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView saveBtn = UiKit.makeActionPill(activity, "保存", 0xFFFFFFFF, ThemeManager.WECHAT_GREEN, 0);
        saveBtn.setOnClickListener(v -> {
            saveAi(activity, urlInput, keyInput, modelInput, sysInput, timeoutInput);
            Toast.makeText(activity, "已保存", Toast.LENGTH_SHORT).show();
            activity.refreshCurrentTab();
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.setMargins(0, 0, UiKit.dp(activity, 8), 0);
        btnRow.addView(saveBtn, b1);

        TextView testBtn = UiKit.makeActionPill(activity, "测试连接",
                ThemeManager.textPrimary(light), ThemeManager.subtleFill(light), ThemeManager.cardStroke(light));
        testBtn.setOnClickListener(v -> {
            saveAi(activity, urlInput, keyInput, modelInput, sysInput, timeoutInput);
            status.setText("测试中...");
            status.setTextColor(ThemeManager.textMuted(light));
            final long t0 = System.currentTimeMillis();
            Executors.newSingleThreadExecutor().execute(() -> {
                final String resp = activity.getApi().openAiChat("请只回复 OK", "");
                final long ms = System.currentTimeMillis() - t0;
                activity.runOnUiThread(() -> {
                    if (resp != null && !resp.isEmpty() && !resp.startsWith("请先")
                            && !resp.startsWith(ScriptApi.AI_ERROR_PREFIX)) {
                        status.setText("连接成功（" + ms + " ms）");
                        status.setTextColor(ThemeManager.accent(light));
                    } else {
                        status.setText("连接失败：" + (resp == null || resp.isEmpty() ? "请检查配置" : resp));
                        status.setTextColor(ThemeManager.DANGER);
                    }
                });
            });
        });
        btnRow.addView(testBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(btnRow);
        return box;
    }

    private void saveAi(
            MainActivity activity, EditText url, EditText key, EditText model, EditText sys, EditText timeout
    ) {
        AiConfigStore.save(activity,
                url.getText().toString(),
                key.getText().toString(),
                model.getText().toString(),
                sys.getText().toString());
        try {
            AiConfigStore.setTimeoutSec(activity, Integer.parseInt(timeout.getText().toString().trim()));
        } catch (Throwable ignored) {
        }
    }

    private View buildApiInlineForm(MainActivity activity, boolean light) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 12), UiKit.dp(activity, 16), UiKit.dp(activity, 14));

        TextView addr = new TextView(activity);
        addr.setText("127.0.0.1:" + ApiServer.PORT);
        addr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        addr.setTextColor(ThemeManager.textMuted(light));
        addr.setPadding(0, 0, 0, UiKit.dp(activity, 8));
        box.addView(addr);

        final EditText tokenInput = UiKit.makeInput(activity, light, "访问令牌（可选）", ApiServer.getToken(activity), false);
        box.addView(tokenInput);

        boolean running = ApiServer.isRunning();
        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView toggleBtn = UiKit.makeActionPill(
                activity,
                running ? "停止服务" : "启动服务",
                running ? ThemeManager.DANGER : 0xFFFFFFFF,
                running ? 0x18FA5151 : ThemeManager.WECHAT_GREEN,
                0
        );
        toggleBtn.setOnClickListener(v -> {
            ApiServer.setToken(activity, tokenInput.getText().toString());
            boolean enable = !ApiServer.isRunning();
            ApiServer.setEnabled(activity, enable);
            if (enable) ApiServerService.start(activity);
            else ApiServerService.stop(activity);
            Toast.makeText(activity, enable ? "已启动" : "已停止", Toast.LENGTH_SHORT).show();
            activity.refreshCurrentTab();
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.setMargins(0, 0, UiKit.dp(activity, 8), 0);
        btnRow.addView(toggleBtn, b1);

        TextView saveBtn = UiKit.makeActionPill(activity, "保存令牌",
                ThemeManager.textPrimary(light), ThemeManager.subtleFill(light), ThemeManager.cardStroke(light));
        saveBtn.setOnClickListener(v -> {
            ApiServer.setToken(activity, tokenInput.getText().toString());
            Toast.makeText(activity, "已保存", Toast.LENGTH_SHORT).show();
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(btnRow);
        return box;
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
                (rootOk != null && rootOk) ? ThemeManager.accent(light) : ThemeManager.DANGER,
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
                Toast.makeText(activity, "已开启", Toast.LENGTH_SHORT).show();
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

    private View buildExtInlineList(MainActivity activity, boolean light, JSONArray apps) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);

        if (apps.length() == 0) {
            TextView empty = new TextView(activity);
            empty.setText("暂无已配置扩展");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setTextColor(ThemeManager.textMuted(light));
            empty.setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 12), UiKit.dp(activity, 16), UiKit.dp(activity, 12));
            box.addView(empty);
            return box;
        }

        for (int i = 0; i < apps.length(); i++) {
            try {
                if (i > 0) box.addView(UiKit.makeInsetDivider(activity, light));
                final String pkg = apps.getJSONObject(i).getString("pkg");
                long updatedAt = apps.getJSONObject(i).optLong("updatedAt", 0);
                boolean alive = activity.isFridaAlive(pkg);
                String appName = pkg;
                try {
                    appName = String.valueOf(activity.getPackageManager().getApplicationLabel(
                            activity.getPackageManager().getApplicationInfo(pkg, 0)));
                } catch (Throwable ignored) {
                }
                String timeStr = updatedAt > 0
                        ? new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(updatedAt))
                        : "";
                LinearLayout row = UiKit.makeListRow(
                        activity, light,
                        appName, pkg + (timeStr.isEmpty() ? "" : " · " + timeStr),
                        alive ? "运行中" : "未运行",
                        alive ? ThemeManager.accent(light) : ThemeManager.textMuted(light),
                        true
                );
                row.setOnClickListener(v -> activity.editFridaExtensionScript(pkg));
                row.setOnLongClickListener(v -> {
                    GlassDialog.showConfirm(activity, "移除配置", "确定移除 " + pkg + " ？", "移除", true, () -> {
                        FridaStore.removeScript(activity, pkg);
                        activity.refreshCurrentTab();
                    });
                    return true;
                });
                box.addView(row);
            } catch (Throwable ignored) {
            }
        }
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
