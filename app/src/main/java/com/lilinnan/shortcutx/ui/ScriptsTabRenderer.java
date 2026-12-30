package com.lilinnan.shortcutx.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.MainActivity;
import com.lilinnan.shortcutx.ScriptEngine;
import com.lilinnan.shortcutx.ScriptRunnerService;
import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.ShortcutTriggers;
import com.lilinnan.shortcutx.dialog.DialogManager;
import com.lilinnan.shortcutx.frida.FridaStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tab 1: Material 3 Scripts & Modules manager.
 * Displays live running state (Stop / Restore UI), {@code @module} library badges, and
 * {@code @keepAlive} indicators cleanly.
 */
public final class ScriptsTabRenderer {

    private static final String[] FILTERS = {"全部", "运行中", "已绑定", "模块", "自定义", "内置"};
    private String mSearch = "";
    private String mFilter = "全部";

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        EditText search = UiKit.makeSearchInput(activity, light, "搜索脚本或模块", mSearch);
        container.addView(search);

        HorizontalScrollView filterScroll = new HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(0, 0, 0, UiKit.dp(activity, 8));
        filterScroll.addView(filterRow);
        container.addView(filterScroll);

        final LinearLayout listHolder = new LinearLayout(activity);
        listHolder.setOrientation(LinearLayout.VERTICAL);
        container.addView(listHolder);

        rebuildFilterTabs(activity, filterRow, listHolder, light);
        renderList(activity, listHolder, light);

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                mSearch = s.toString();
                renderList(activity, listHolder, light);
            }
        });
    }

    private void rebuildFilterTabs(
            MainActivity activity, LinearLayout filterRow, LinearLayout listHolder, boolean light
    ) {
        filterRow.removeAllViews();
        for (final String f : FILTERS) {
            boolean selected = f.equals(mFilter);
            TextView tab = UiKit.makeSmallChip(
                    activity,
                    f,
                    selected ? ThemeManager.accent(light) : ThemeManager.textSecondary(light),
                    selected ? ThemeManager.primaryContainer(light) : ThemeManager.surfaceContainer(light),
                    selected ? ThemeManager.tabSelectedStroke(light) : ThemeManager.outlineVariant(light)
            );
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            if (selected) tab.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, UiKit.dp(activity, 6), 0);
            tab.setLayoutParams(lp);
            tab.setOnClickListener(v -> {
                mFilter = f;
                rebuildFilterTabs(activity, filterRow, listHolder, light);
                renderList(activity, listHolder, light);
            });
            filterRow.addView(tab);
        }
    }

    private void renderList(MainActivity activity, LinearLayout holder, boolean light) {
        holder.removeAllViews();
        String q = mSearch.trim().toLowerCase(Locale.ROOT);

        Map<String, List<String>> scriptBindings = new HashMap<>();
        for (Map.Entry<String, String> e : ShortcutTriggers.all().entrySet()) {
            String bound = activity.getCurrentBinding(e.getKey());
            if (!TextUtils.isEmpty(bound)) {
                List<String> list = scriptBindings.get(bound);
                if (list == null) {
                    list = new ArrayList<>();
                    scriptBindings.put(bound, list);
                }
                list.add(e.getValue());
            }
        }

        List<ScriptItem> matched = new ArrayList<>();
        for (ScriptItem item : ScriptStore.getAll(activity)) {
            List<String> bindings = scriptBindings.get(item.id);
            boolean isBound = bindings != null && !bindings.isEmpty();
            boolean isRunning = ScriptEngine.isRunning(item.id);
            if ("运行中".equals(mFilter) && !isRunning) continue;
            if ("已绑定".equals(mFilter) && !isBound) continue;
            if ("模块".equals(mFilter) && !item.isModule) continue;
            if ("自定义".equals(mFilter) && item.builtIn) continue;
            if ("内置".equals(mFilter) && !item.builtIn) continue;

            if (!q.isEmpty()
                    && !item.name.toLowerCase(Locale.ROOT).contains(q)
                    && !item.description.toLowerCase(Locale.ROOT).contains(q)
                    && !item.code.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            matched.add(item);
        }

        if (matched.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("暂无脚本");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(light));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, UiKit.dp(activity, 40), 0, UiKit.dp(activity, 40));
            holder.addView(empty);
            return;
        }

        LinearLayout group = UiKit.makeGroupCard(activity, light);
        for (int i = 0; i < matched.size(); i++) {
            if (i > 0) group.addView(UiKit.makeInsetDivider(activity, light));
            final ScriptItem item = matched.get(i);
            final List<String> bindings = scriptBindings.get(item.id);
            group.addView(buildScriptRow(activity, item, bindings, light));
        }
        holder.addView(group);
    }

    private View buildScriptRow(
            MainActivity activity, final ScriptItem item, List<String> bindings, boolean light
    ) {
        final ScriptExecution runningExec = ScriptEngine.getActiveExecution(item.id);
        final boolean running = runningExec != null;

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(UiKit.dp(activity, 16), UiKit.dp(activity, 13), UiKit.dp(activity, 12), UiKit.dp(activity, 13));
        UiKit.applyPressEffect(row, light);
        row.setOnClickListener(v -> activity.openScriptEditor(item));
        row.setOnLongClickListener(v -> {
            showScriptMenu(activity, item);
            return true;
        });

        LinearLayout left = new LinearLayout(activity);
        left.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleLine = new LinearLayout(activity);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(activity);
        name.setText(item.name);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setTypeface(running ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        name.setTextColor(running ? ThemeManager.accent(light) : ThemeManager.textPrimary(light));
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (item.isModule) {
            TextView modBadge = UiKit.makeSmallChip(
                    activity, "模块",
                    ThemeManager.link(light),
                    ThemeManager.withAlpha(ThemeManager.link(light), light ? 0x16 : 0x24),
                    ThemeManager.withAlpha(ThemeManager.link(light), 0x33)
            );
            modBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            modBadge.setPadding(UiKit.dp(activity, 6), UiKit.dp(activity, 1), UiKit.dp(activity, 6), UiKit.dp(activity, 1));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMargins(UiKit.dp(activity, 6), 0, 0, 0);
            titleLine.addView(modBadge, blp);
        }
        left.addView(titleLine);

        String sub = null;
        int subColor = ThemeManager.textMuted(light);
        if (running) {
            boolean hasUi = DialogManager.hasActiveDialog(runningExec.runToken);
            sub = hasUi ? "正在运行中 · 点击恢复界面" : "正在后台运行中...";
            subColor = ThemeManager.accent(light);
        } else if (item.isModule) {
            sub = !TextUtils.isEmpty(item.description) ? item.description : ("require(\"" + item.id + "\")");
        } else if (bindings != null && !bindings.isEmpty()) {
            sub = TextUtils.join("、", bindings);
            subColor = ThemeManager.accent(light);
        } else if (!TextUtils.isEmpty(item.description)) {
            sub = item.description;
        }
        if (sub != null) {
            TextView subTv = new TextView(activity);
            subTv.setText(sub);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            subTv.setTextColor(subColor);
            subTv.setMaxLines(1);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            subTv.setPadding(0, UiKit.dp(activity, 2), 0, 0);
            left.addView(subTv);
        }

        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (running) {
            if (DialogManager.hasActiveDialog(runningExec.runToken)) {
                TextView resumeBtn = UiKit.makeSmallChip(
                        activity, "恢复",
                        ThemeManager.accent(light),
                        ThemeManager.primaryContainer(light),
                        ThemeManager.tabSelectedStroke(light)
                );
                resumeBtn.setTypeface(Typeface.DEFAULT_BOLD);
                resumeBtn.setOnClickListener(v -> DialogManager.bringToFront(activity, runningExec.runToken));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.setMargins(0, 0, UiKit.dp(activity, 6), 0);
                row.addView(resumeBtn, rlp);
            }
            TextView stopBtn = UiKit.makeSmallChip(
                    activity, "停止",
                    ThemeManager.danger(light),
                    ThemeManager.dangerContainer(light),
                    ThemeManager.withAlpha(ThemeManager.danger(light), 0x44)
            );
            stopBtn.setTypeface(Typeface.DEFAULT_BOLD);
            stopBtn.setOnClickListener(v -> ScriptEngine.stopScript(runningExec.runToken));
            row.addView(stopBtn);
        } else if (!item.isModule) {
            TextView runBtn = UiKit.makeSmallChip(
                    activity,
                    "运行",
                    ThemeManager.accent(light),
                    ThemeManager.primaryContainer(light),
                    ThemeManager.tabSelectedStroke(light)
            );
            runBtn.setTypeface(Typeface.DEFAULT_BOLD);
            runBtn.setOnClickListener(v -> ScriptRunnerService.startScript(activity, "manual_test", item.id));
            row.addView(runBtn);
        }

        TextView moreBtn = new TextView(activity);
        moreBtn.setText("···");
        moreBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        moreBtn.setTextColor(ThemeManager.textMuted(light));
        moreBtn.setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 6), UiKit.dp(activity, 6), UiKit.dp(activity, 6));
        UiKit.applyPressEffect(moreBtn, null, light, 999);
        moreBtn.setOnClickListener(v -> showScriptMenu(activity, item));
        row.addView(moreBtn);

        return row;
    }

    private void showScriptMenu(MainActivity activity, final ScriptItem item) {
        List<String> opts = new ArrayList<>();
        opts.add("详情");
        opts.add("编辑");
        if (!item.isModule) {
            if (ScriptEngine.isRunning(item.id)) opts.add("停止运行");
            else opts.add("运行");
            if (ScriptStore.hasSettingsFunction(item.code)) opts.add("脚本设置");
            opts.add("Frida 扩展脚本");
            final boolean shareEnabled = ScriptStore.isShareEnabled(activity, item.id);
            opts.add(shareEnabled ? "移除分享入口" : "设为分享入口");
        }
        final boolean hasSource = !TextUtils.isEmpty(item.sourceUrl);
        if (hasSource) opts.add("更新远程脚本");
        if (!item.builtIn) opts.add("删除");

        final boolean shareEnabled = ScriptStore.isShareEnabled(activity, item.id);
        final String[] arr = opts.toArray(new String[0]);
        GlassDialog.showMenu(activity, item.name, arr, which -> {
            String choice = arr[which];
            if ("详情".equals(choice)) {
                showScriptDetail(activity, item);
            } else if ("编辑".equals(choice)) {
                activity.openScriptEditor(item);
            } else if ("运行".equals(choice)) {
                ScriptRunnerService.startScript(activity, "manual_test", item.id);
            } else if ("停止运行".equals(choice)) {
                ScriptEngine.stopScript(item.id);
            } else if ("脚本设置".equals(choice)) {
                ScriptEngine.runSettingsAsync(activity, item.id, res -> activity.runOnUiThread(() -> {
                    if (!res.ok && res.error != null) {
                        Toast.makeText(activity, "设置执行失败: " + res.error, Toast.LENGTH_SHORT).show();
                    }
                }));
            } else if ("Frida 扩展脚本".equals(choice)) {
                activity.openFridaExtensionManager(item);
            } else if ("设为分享入口".equals(choice) || "移除分享入口".equals(choice)) {
                boolean next = !shareEnabled;
                ScriptStore.setShareEnabled(activity, item.id, next);
                Toast.makeText(activity, next ? "已加入系统分享面板" : "已从系统分享面板移除", Toast.LENGTH_SHORT).show();
            } else if ("更新远程脚本".equals(choice)) {
                activity.fetchAndSaveFromUrl(item.sourceUrl, item.id);
            } else if ("删除".equals(choice)) {
                GlassDialog.showConfirm(activity, "删除脚本", "确定删除「" + item.name + "」？", "删除", true, () -> {
                    int cleared = ScriptStore.delete(activity, item.id);
                    if (cleared > 0) {
                        Toast.makeText(activity, "已解除 " + cleared + " 处快捷键绑定", Toast.LENGTH_SHORT).show();
                    }
                    activity.refreshCurrentTab();
                });
            }
        });
    }

    private void showScriptDetail(MainActivity activity, final ScriptItem item) {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"名称", item.name});
        rows.add(new String[]{item.isModule ? "模块 ID" : "脚本 ID", item.id, "mono"});
        String typeStr = item.isModule
                ? (item.builtIn ? "内置模块" : "自定义模块")
                : (item.builtIn ? "内置脚本" : "自定义脚本");
        rows.add(new String[]{"类型", typeStr});
        if (item.isModule) {
            rows.add(new String[]{"导入方式", "require(\"" + item.id + "\")", "mono"});
        }
        if (!TextUtils.isEmpty(item.description)) {
            rows.add(new String[]{"简介", item.description});
        }

        if (item.keepAlivePackages != null && !item.keepAlivePackages.isEmpty()) {
            rows.add(new String[]{"框架保活", TextUtils.join("\n", item.keepAlivePackages), "mono"});
        } else {
            rows.add(new String[]{"框架保活", "未配置"});
        }

        if (!item.isModule) {
            rows.add(new String[]{"并发重入", item.allowReentrant ? "允许（// @reentrant）" : "单实例（默认）"});
            int runningCnt = 0;
            ScriptExecution firstEx = null;
            for (ScriptExecution cur : ScriptEngine.getActiveExecutions()) {
                if (item.id.equals(cur.scriptId)) {
                    if (firstEx == null) firstEx = cur;
                    runningCnt++;
                }
            }
            if (firstEx != null) {
                long sec = Math.max(0L, (System.currentTimeMillis() - firstEx.startTimeMs) / 1000L);
                rows.add(new String[]{"运行状态", runningCnt > 1
                        ? ("正在运行 " + runningCnt + " 个实例（最早已持续 " + sec + "s）")
                        : ("正在运行（已持续 " + sec + "s）")});
            } else {
                rows.add(new String[]{"运行状态", "空闲"});
            }

            List<String> boundNames = new ArrayList<>();
            for (Map.Entry<String, String> e : ShortcutTriggers.all().entrySet()) {
                if (item.id.equals(activity.getCurrentBinding(e.getKey()))) {
                    boundNames.add(e.getValue());
                }
            }
            rows.add(new String[]{"已绑定快捷键", boundNames.isEmpty() ? "未绑定" : TextUtils.join("、", boundNames)});

            List<String> flags = new ArrayList<>();
            if (ScriptStore.isShareEnabled(activity, item.id)) flags.add("系统分享入口");
            if (ScriptStore.hasSettingsFunction(item.code)) flags.add("支持脚本设置");
            rows.add(new String[]{"附加能力", flags.isEmpty() ? "无" : TextUtils.join(" · ", flags)});

            Map<String, String> fridaMap = FridaStore.getAllScriptsForOwner(activity, item.id);
            if (!fridaMap.isEmpty()) {
                rows.add(new String[]{"Frida 扩展目标", TextUtils.join("\n", fridaMap.keySet()), "mono"});
            }
        }

        String code = item.code == null ? "" : item.code;
        int lineCount = code.isEmpty() ? 0 : (code.split("\r?\n", -1).length);
        int byteLen = code.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        String sizeStr = byteLen >= 1024
                ? String.format(Locale.ROOT, "%d 行 · %.1f KB", lineCount, byteLen / 1024.0)
                : String.format(Locale.ROOT, "%d 行 · %d B", lineCount, byteLen);
        rows.add(new String[]{"源码大小", sizeStr});

        if (!TextUtils.isEmpty(item.sourceUrl)) {
            rows.add(new String[]{"远程来源", item.sourceUrl, "mono"});
        }

        final String copyLabel = item.isModule ? "复制 require()" : "复制 ID";
        final String copyPayload = item.isModule ? ("require(\"" + item.id + "\")") : item.id;
        GlassDialog.showDetail(activity, item.isModule ? "模块详情" : "脚本详情", rows, copyLabel, () -> {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(copyLabel, copyPayload));
                Toast.makeText(activity, "已复制: " + copyPayload, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
