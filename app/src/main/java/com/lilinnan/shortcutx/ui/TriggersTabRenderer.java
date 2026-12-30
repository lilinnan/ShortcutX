package com.lilinnan.shortcutx.ui;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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

import com.lilinnan.shortcutx.MainActivity;
import com.lilinnan.shortcutx.ScriptEngine;
import com.lilinnan.shortcutx.TriggerConfigActivity;
import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.ShortcutTriggers;
import com.lilinnan.shortcutx.data.TriggerRuleStore;
import com.lilinnan.shortcutx.dialog.DialogManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tab 0: Clean Shortcuts overview with optional status warning / live running-script controls.
 */
public final class TriggersTabRenderer {

    private String mSearch = "";
    private String mCategory = ShortcutTriggers.CAT_ALL;

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        renderIssueBannerIfNeeded(activity, container, light);
        renderRunningBannerIfNeeded(activity, container, light);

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

    /** Only renders a compact actionable banner when Root / MIUI background / notification setup is missing. */
    private void renderIssueBannerIfNeeded(MainActivity activity, LinearLayout container, boolean light) {
        Boolean rootOk = activity.getRootGranted();
        boolean bgOk = activity.isInMiuiNoRestrictList();
        NotificationManager nm = (NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
        boolean notifOk = nm == null || nm.areNotificationsEnabled();

        String title;
        String desc;
        Runnable onFix;
        if (rootOk != null && !rootOk) {
            title = "未获取 Root 权限";
            desc = "部分功能（保活/Root Shell/Frida 唤醒）需要 Root，点此重试";
            onFix = activity::recheckRoot;
        } else if (!bgOk) {
            title = "建议设为后台无限制";
            desc = "防止 HyperOS 查杀或冻结快捷键后台服务，点此一键配置";
            onFix = () -> {
                if (activity.addToMiuiNoRestrictList()) {
                    activity.refreshCurrentTab();
                } else {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(i);
                }
            };
        } else if (!notifOk) {
            title = "通知权限未开启";
            desc = "开启后可在通知栏一键停止脚本或恢复后台弹窗";
            onFix = () -> {
                Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
                activity.startActivity(i);
            };
        } else {
            return;
        }

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(activity, 14);
        card.setPadding(pad, UiKit.dp(activity, 12), pad, UiKit.dp(activity, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(UiKit.dp(activity, 16));
        bg.setColor(ThemeManager.surfaceContainerLow(light));
        bg.setStroke(UiKit.dp(activity, 1), ThemeManager.warn(light));
        card.setBackground(bg);
        UiKit.applyPressEffect(card, bg, light, 16);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, UiKit.dp(activity, 10));
        card.setLayoutParams(lp);
        card.setOnClickListener(v -> onFix.run());

        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.warn(light));
        card.addView(t);

        TextView d = new TextView(activity);
        d.setText(desc);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        d.setTextColor(ThemeManager.textSecondary(light));
        d.setPadding(0, UiKit.dp(activity, 3), 0, 0);
        card.addView(d);

        container.addView(card);
    }

    private void renderRunningBannerIfNeeded(MainActivity activity, LinearLayout container, boolean light) {
        List<ScriptExecution> active = ScriptEngine.getActiveExecutions();
        if (active.isEmpty()) return;

        LinearLayout card = UiKit.makeCard(activity, light, true);
        for (int i = 0; i < active.size(); i++) {
            final ScriptExecution ex = active.get(i);
            if (i > 0) card.addView(UiKit.makeDivider(activity, light));

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, UiKit.dp(activity, 2), 0, UiKit.dp(activity, 2));

            LinearLayout left = new LinearLayout(activity);
            left.setOrientation(LinearLayout.VERTICAL);
            TextView t = new TextView(activity);
            t.setText("运行中 · " + ex.scriptName);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.accent(light));
            left.addView(t);

            long sec = Math.max(0L, (System.currentTimeMillis() - ex.startTimeMs) / 1000L);
            boolean hasUi = DialogManager.hasActiveDialog(ex.runToken);
            TextView sub = new TextView(activity);
            sub.setText(hasUi ? ("已运行 " + sec + "s · 有活跃弹窗界面") : ("已运行 " + sec + "s"));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            sub.setTextColor(ThemeManager.textSecondary(light));
            left.addView(sub);
            row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (hasUi) {
                TextView resumeBtn = UiKit.makeSmallChip(
                        activity, "恢复",
                        ThemeManager.accent(light),
                        ThemeManager.surfaceContainerLow(light),
                        ThemeManager.activeCardStroke(light)
                );
                resumeBtn.setTypeface(Typeface.DEFAULT_BOLD);
                resumeBtn.setOnClickListener(v -> DialogManager.bringToFront(activity, ex.runToken));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, 0, UiKit.dp(activity, 6), 0);
                row.addView(resumeBtn, lp);
            }

            TextView stopBtn = UiKit.makeSmallChip(
                    activity, "停止",
                    ThemeManager.danger(light),
                    ThemeManager.dangerContainer(light),
                    ThemeManager.withAlpha(ThemeManager.danger(light), 0x44)
            );
            stopBtn.setTypeface(Typeface.DEFAULT_BOLD);
            stopBtn.setOnClickListener(v -> ScriptEngine.stopScript(ex.runToken));
            row.addView(stopBtn);
            card.addView(row);
        }
        container.addView(card);
    }

    private void rebuildCategoryTabs(
            MainActivity activity, LinearLayout catRow, LinearLayout listHolder, boolean light
    ) {
        catRow.removeAllViews();
        for (final String cat : ShortcutTriggers.CATEGORIES) {
            boolean selected = cat.equals(mCategory);
            TextView tab = UiKit.makeSmallChip(
                    activity,
                    cat,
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
            boolean hasSaved = TriggerRuleStore.hasSavedRule(activity, action);
            TriggerRuleStore.Rule rule = TriggerRuleStore.get(activity, action);
            String bound = hasSaved ? rule.defaultScriptId : activity.getCurrentBinding(action);
            boolean isActive = TriggerRuleStore.hasAnyActiveRule(rule)
                    || (!hasSaved && !TextUtils.isEmpty(bound)
                    && !"none".equalsIgnoreCase(bound)
                    && !TriggerRuleStore.MARKER_RULES_ONLY.equals(bound));
            RowData data = new RowData(action, label, bound, rule, isActive);
            if (isActive) activeRows.add(data);
            else otherRows.add(data);
        }

        if (!activeRows.isEmpty()) {
            holder.addView(UiKit.makeSectionHeader(activity, light, "已配置快捷键"));
            LinearLayout group = UiKit.makeGroupCard(activity, light);
            for (int i = 0; i < activeRows.size(); i++) {
                if (i > 0) group.addView(UiKit.makeInsetDivider(activity, light));
                group.addView(buildTriggerRow(activity, activeRows.get(i), light));
            }
            holder.addView(group);
        }

        if (!otherRows.isEmpty()) {
            holder.addView(UiKit.makeSectionHeader(activity, light, activeRows.isEmpty() ? "全部快捷键" : "未配置快捷键"));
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
        String def = d.bound;
        int ruleCount = d.rule.appOverrides.size();
        if (TriggerRuleStore.SPECIAL_BLOCK.equals(def)) {
            value = ruleCount > 0 ? ("无响应 +" + ruleCount) : "无响应";
            valueColor = ThemeManager.danger(light);
        } else if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(def)) {
            value = ruleCount > 0 ? ("快捷菜单 +" + ruleCount) : "快捷菜单";
            valueColor = ThemeManager.accent(light);
        } else if (!TriggerRuleStore.isSystemDefault(def) && !TriggerRuleStore.MARKER_RULES_ONLY.equals(def)) {
            ScriptItem matched = ScriptStore.findById(activity, def);
            String name = matched != null ? matched.name : def;
            value = ruleCount > 0 ? (name + " +" + ruleCount) : name;
            valueColor = ThemeManager.accent(light);
        } else if (ruleCount > 0) {
            value = "指定应用 (" + ruleCount + ")";
            valueColor = ThemeManager.accent(light);
        } else {
            value = "默认";
            valueColor = ThemeManager.textMuted(light);
        }

        LinearLayout row = UiKit.makeListRow(activity, light, d.label, null, value, valueColor, true);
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
