package com.shortcutx.ui;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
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
import com.shortcutx.TriggerConfigActivity;
import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.data.ShortcutTriggers;
import com.shortcutx.data.TriggerRuleStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tab 0: WeChat × Liquid Glass shortcuts list.
 * - Silent when environment is healthy; shows a single quiet warning bar only when action is needed
 * - Clean search bar + minimal category tabs
 * - Grouped glass lists: "已配置" on top, remaining triggers below
 */
public final class TriggersTabRenderer {

    private String mSearch = "";
    private String mCategory = ShortcutTriggers.CAT_ALL;

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        renderWarningBannerIfNeeded(activity, container, light);

        EditText search = UiKit.makeSearchInput(activity, light, "搜索快捷键", mSearch);
        container.addView(search);

        HorizontalScrollView catScroll = new HorizontalScrollView(activity);
        catScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout catRow = new LinearLayout(activity);
        catRow.setOrientation(LinearLayout.HORIZONTAL);
        catRow.setPadding(0, 0, 0, UiKit.dp(activity, 8));
        catScroll.addView(catRow);
        container.addView(catScroll);

        final LinearLayout listHolder = new LinearLayout(activity);
        listHolder.setOrientation(LinearLayout.VERTICAL);
        container.addView(listHolder);

        rebuildCategoryTabs(activity, catRow, listHolder, light);
        renderLists(activity, listHolder, light);

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                mSearch = s.toString();
                renderLists(activity, listHolder, light);
            }
        });
    }

    private void renderWarningBannerIfNeeded(MainActivity activity, LinearLayout container, boolean light) {
        Boolean rootOk = activity.getRootGranted();
        boolean bgOk = activity.isInMiuiNoRestrictList();
        NotificationManager nm = (NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
        boolean notifOk = nm == null || nm.areNotificationsEnabled();

        if ((rootOk == null || rootOk) && bgOk && notifOk) {
            return; // Everything healthy — stay quiet
        }

        String msg;
        String actionText;
        View.OnClickListener onClick;
        if (rootOk != null && !rootOk) {
            msg = "未获取 Root 权限，无法写入快捷键";
            actionText = "重试";
            onClick = v -> activity.recheckRoot();
        } else if (!bgOk) {
            msg = "未加入后台无限制，息屏触发可能延迟";
            actionText = "一键修复";
            onClick = v -> {
                if (activity.addToMiuiNoRestrictList()) {
                    Toast.makeText(activity, "已加入后台无限制", Toast.LENGTH_SHORT).show();
                    activity.refreshCurrentTab();
                } else {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(i);
                }
            };
        } else {
            msg = "未开启通知权限，后台执行易被回收";
            actionText = "去开启";
            onClick = v -> {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
                activity.startActivity(i);
            };
        }

        LinearLayout bar = UiKit.makeGroupCard(activity, light);
        LinearLayout row = UiKit.makeListRow(
                activity, light,
                msg, null,
                actionText, ThemeManager.WARN,
                true
        );
        row.setOnClickListener(onClick);
        bar.addView(row);
        container.addView(bar);
    }

    private void rebuildCategoryTabs(
            MainActivity activity, LinearLayout catRow, LinearLayout listHolder, boolean light
    ) {
        catRow.removeAllViews();
        for (final String cat : ShortcutTriggers.CATEGORIES) {
            boolean selected = cat.equals(mCategory);
            TextView tab = new TextView(activity);
            tab.setText(cat);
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
                mCategory = cat;
                rebuildCategoryTabs(activity, catRow, listHolder, light);
                renderLists(activity, listHolder, light);
            });
            catRow.addView(tab);
        }
    }

    private void renderLists(MainActivity activity, LinearLayout holder, boolean light) {
        holder.removeAllViews();
        String q = mSearch.trim().toLowerCase(Locale.ROOT);

        List<RowData> activeRows = new ArrayList<>();
        List<RowData> otherRows = new ArrayList<>();

        for (Map.Entry<String, String> entry : ShortcutTriggers.all().entrySet()) {
            String action = entry.getKey();
            String label = entry.getValue();
            if (!ShortcutTriggers.CAT_ALL.equals(mCategory)
                    && !mCategory.equals(ShortcutTriggers.getCategory(action))) {
                continue;
            }
            if (!q.isEmpty() && !label.toLowerCase(Locale.ROOT).contains(q)
                    && !action.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            String bound = activity.getCurrentBinding(action);
            TriggerRuleStore.Rule rule = TriggerRuleStore.get(activity, action);
            boolean isActive = (!TextUtils.isEmpty(bound) && !"none".equalsIgnoreCase(bound))
                    || !rule.appOverrides.isEmpty()
                    || (rule.blacklist != null && !rule.blacklist.isEmpty());
            RowData data = new RowData(action, label, bound, rule, isActive);
            if (isActive) activeRows.add(data);
            else otherRows.add(data);
        }

        if (!activeRows.isEmpty()) {
            holder.addView(UiKit.makeSectionHeader(activity, light, "已配置"));
            LinearLayout group = UiKit.makeGroupCard(activity, light);
            for (int i = 0; i < activeRows.size(); i++) {
                if (i > 0) group.addView(UiKit.makeInsetDivider(activity, light));
                group.addView(buildTriggerRow(activity, activeRows.get(i), light));
            }
            holder.addView(group);
        }

        if (!otherRows.isEmpty()) {
            holder.addView(UiKit.makeSectionHeader(activity, light, activeRows.isEmpty() ? "快捷键" : "未配置"));
            LinearLayout group = UiKit.makeGroupCard(activity, light);
            for (int i = 0; i < otherRows.size(); i++) {
                if (i > 0) group.addView(UiKit.makeInsetDivider(activity, light));
                group.addView(buildTriggerRow(activity, otherRows.get(i), light));
            }
            holder.addView(group);
        }

        if (activeRows.isEmpty() && otherRows.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("无匹配快捷键");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(light));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, UiKit.dp(activity, 40), 0, UiKit.dp(activity, 40));
            holder.addView(empty);
        }
    }

    private View buildTriggerRow(MainActivity activity, final RowData d, boolean light) {
        String value;
        int valueColor;
        if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(d.bound)) {
            value = "菜单 (" + d.rule.menuScriptIds.size() + ")";
            valueColor = ThemeManager.accent(light);
        } else if (!TextUtils.isEmpty(d.bound) && !"none".equalsIgnoreCase(d.bound)) {
            ScriptItem matched = ScriptStore.findById(activity, d.bound);
            value = matched != null ? matched.name : d.bound;
            valueColor = ThemeManager.accent(light);
        } else {
            value = "默认";
            valueColor = ThemeManager.textMuted(light);
        }

        List<String> tags = new ArrayList<>();
        if (!d.rule.appOverrides.isEmpty()) tags.add(d.rule.appOverrides.size() + " 个应用规则");
        if (d.rule.blacklist != null && !d.rule.blacklist.isEmpty()) tags.add(d.rule.blacklist.size() + " 个黑名单");
        if (d.isActive && !d.rule.allowOnLockscreen) tags.add("仅亮屏");
        String subtitle = tags.isEmpty() ? null : TextUtils.join(" · ", tags);

        LinearLayout row = UiKit.makeListRow(activity, light, d.label, subtitle, value, valueColor, true);
        row.setOnClickListener(v -> {
            Intent i = new Intent(activity, TriggerConfigActivity.class);
            i.putExtra(TriggerConfigActivity.EXTRA_ACTION, d.action);
            activity.startActivity(i);
        });
        return row;
    }

    private static final class RowData {
        final String action;
        final String label;
        final String bound;
        final TriggerRuleStore.Rule rule;
        final boolean isActive;

        RowData(String action, String label, String bound, TriggerRuleStore.Rule rule, boolean isActive) {
            this.action = action;
            this.label = label;
            this.bound = bound;
            this.rule = rule;
            this.isActive = isActive;
        }
    }
}
