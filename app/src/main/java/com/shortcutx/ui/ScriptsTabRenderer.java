package com.shortcutx.ui;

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

import com.shortcutx.MainActivity;
import com.shortcutx.ScriptEngine;
import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.data.ShortcutTriggers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tab 1: WeChat × Liquid Glass scripts list.
 * Top-right header carries "AI 生成" and "+" menu; list stays ultra-clean and scannable.
 */
public final class ScriptsTabRenderer {

    private static final String[] FILTERS = {"全部", "已绑定", "自定义", "内置"};
    private String mSearch = "";
    private String mFilter = "全部";

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        EditText search = UiKit.makeSearchInput(activity, light, "搜索脚本", mSearch);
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
            TextView tab = new TextView(activity);
            tab.setText(f);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tab.setTextColor(selected ? ThemeManager.accent(light) : ThemeManager.textSecondary(light));
            tab.setPadding(UiKit.dp(activity, 12), UiKit.dp(activity, 6), UiKit.dp(activity, 12), UiKit.dp(activity, 6));
            if (selected) {
                UiKit.applyPressEffect(tab, UiKit.pill(activity, ThemeManager.tabSelectedFill(light), 0), light, 999);
            } else {
                UiKit.applyPressEffect(tab, null, light, 999);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, UiKit.dp(activity, 4), 0);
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
            if ("已绑定".equals(mFilter) && !isBound) continue;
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

        TextView name = new TextView(activity);
        name.setText(item.name);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setTextColor(ThemeManager.textPrimary(light));
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        left.addView(name);

        String sub = null;
        if (bindings != null && !bindings.isEmpty()) {
            sub = TextUtils.join("、", bindings);
        } else if (!TextUtils.isEmpty(item.description)) {
            sub = item.description;
        }
        if (sub != null) {
            TextView subTv = new TextView(activity);
            subTv.setText(sub);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            subTv.setTextColor((bindings != null && !bindings.isEmpty())
                    ? ThemeManager.accent(light) : ThemeManager.textMuted(light));
            subTv.setMaxLines(1);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            subTv.setPadding(0, UiKit.dp(activity, 2), 0, 0);
            left.addView(subTv);
        }

        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView runBtn = new TextView(activity);
        runBtn.setText("运行");
        runBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        runBtn.setTextColor(ThemeManager.accent(light));
        runBtn.setPadding(UiKit.dp(activity, 10), UiKit.dp(activity, 6), UiKit.dp(activity, 10), UiKit.dp(activity, 6));
        UiKit.applyPressEffect(runBtn, null, light, 999);
        runBtn.setOnClickListener(v -> {
            Toast.makeText(activity, "正在运行", Toast.LENGTH_SHORT).show();
            ScriptEngine.executeAsync(activity, "manual_test", item.id);
        });
        row.addView(runBtn);

        TextView moreBtn = new TextView(activity);
        moreBtn.setText("···");
        moreBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        moreBtn.setTextColor(ThemeManager.textMuted(light));
        moreBtn.setPadding(UiKit.dp(activity, 8), UiKit.dp(activity, 6), UiKit.dp(activity, 8), UiKit.dp(activity, 6));
        UiKit.applyPressEffect(moreBtn, null, light, 999);
        moreBtn.setOnClickListener(v -> showScriptMenu(activity, item));
        row.addView(moreBtn);

        return row;
    }

    private void showScriptMenu(MainActivity activity, final ScriptItem item) {
        List<String> opts = new ArrayList<>();
        opts.add("编辑");
        opts.add("运行");
        if (ScriptStore.hasSettingsFunction(item.code)) opts.add("脚本设置");
        if (ScriptStore.hasInitFunction(item.code)) opts.add("执行初始化");
        final boolean shareEnabled = ScriptStore.isShareEnabled(activity, item.id);
        opts.add(shareEnabled ? "移除分享入口" : "设为分享入口");
        final boolean hasSource = !TextUtils.isEmpty(item.sourceUrl);
        if (hasSource) opts.add("更新远程脚本");
        if (!item.builtIn) opts.add("删除");

        final String[] arr = opts.toArray(new String[0]);
        GlassDialog.showMenu(activity, item.name, arr, which -> {
            String choice = arr[which];
            if ("编辑".equals(choice)) {
                activity.openScriptEditor(item);
            } else if ("运行".equals(choice)) {
                Toast.makeText(activity, "正在运行", Toast.LENGTH_SHORT).show();
                ScriptEngine.executeAsync(activity, "manual_test", item.id);
            } else if ("脚本设置".equals(choice)) {
                ScriptEngine.runSettingsAsync(activity, item.id, res -> activity.runOnUiThread(() -> {
                    if (!res.ok && res.error != null) {
                        Toast.makeText(activity, "设置执行失败: " + res.error, Toast.LENGTH_SHORT).show();
                    }
                }));
            } else if ("设为分享入口".equals(choice) || "移除分享入口".equals(choice)) {
                boolean next = !shareEnabled;
                ScriptStore.setShareEnabled(activity, item.id, next);
                Toast.makeText(activity, next ? "已加入系统分享面板" : "已从系统分享面板移除", Toast.LENGTH_SHORT).show();
            } else if ("执行初始化".equals(choice)) {
                Toast.makeText(activity, "正在初始化", Toast.LENGTH_SHORT).show();
                ScriptEngine.runInitAsync(activity, item.id, res -> activity.runOnUiThread(() ->
                        Toast.makeText(activity, res.ok ? "初始化完成" : ("初始化失败: " + res.error),
                                Toast.LENGTH_SHORT).show()));
            } else if ("更新远程脚本".equals(choice)) {
                activity.fetchAndSaveFromUrl(item.sourceUrl, item.id);
            } else if ("删除".equals(choice)) {
                GlassDialog.showConfirm(activity, "删除脚本", "确定删除「" + item.name + "」？", "删除", true, () -> {
                    int cleared = ScriptStore.delete(activity, item.id);
                    String msg = cleared > 0 ? "已删除，并解除 " + cleared + " 处绑定" : "已删除";
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                    activity.refreshCurrentTab();
                });
            }
        });
    }
}
