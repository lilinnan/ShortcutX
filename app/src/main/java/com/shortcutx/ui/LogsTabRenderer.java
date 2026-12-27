package com.shortcutx.ui;

import android.content.Intent;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.shortcutx.MainActivity;
import com.shortcutx.ScriptEditorActivity;
import com.shortcutx.data.ScriptStore;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tab 2: WeChat × Liquid Glass log list.
 * Top-right header holds "复制" and "清空"; body shows clean filter tabs + unified glass list.
 */
public final class LogsTabRenderer {

    private static final Pattern LOG_ERROR_PATTERN =
            Pattern.compile("\\[(shortcutx_[a-zA-Z0-9_]+)\\].*?第\\s*(\\d+)\\s*行");

    private static final String[] FILTERS = {"全部", "异常", "触发"};
    private String mFilter = "全部";

    public void render(MainActivity activity, LinearLayout container, boolean light) {
        final List<String> allLogs = ScriptStore.getLogs(activity);

        LinearLayout filterBar = new LinearLayout(activity);
        filterBar.setOrientation(LinearLayout.HORIZONTAL);
        filterBar.setGravity(Gravity.CENTER_VERTICAL);
        filterBar.setPadding(0, 0, 0, UiKit.dp(activity, 8));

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
                activity.refreshCurrentTab();
            });
            filterBar.addView(tab);
        }

        List<String> filtered = new ArrayList<>();
        for (String line : allLogs) {
            boolean isErr = isErrorLine(line);
            boolean isTrigger = line.contains("触发") || line.contains("dispatch") || line.contains("trigger");
            if ("异常".equals(mFilter) && !isErr) continue;
            if ("触发".equals(mFilter) && !isTrigger) continue;
            filtered.add(line);
        }

        TextView count = new TextView(activity);
        count.setText(filtered.size() + " 条");
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        count.setTextColor(ThemeManager.textMuted(light));
        count.setGravity(Gravity.END);
        filterBar.addView(count, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        container.addView(filterBar);

        if (filtered.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("暂无日志");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(light));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, UiKit.dp(activity, 40), 0, UiKit.dp(activity, 40));
            container.addView(empty);
            return;
        }

        LinearLayout group = UiKit.makeGroupCard(activity, light);
        for (int i = 0; i < filtered.size(); i++) {
            if (i > 0) group.addView(UiKit.makeInsetDivider(activity, light));
            final String line = filtered.get(i);
            boolean isErr = isErrorLine(line);

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(UiKit.dp(activity, 14), UiKit.dp(activity, 10), UiKit.dp(activity, 14), UiKit.dp(activity, 10));
            UiKit.applyPressEffect(row, light);

            TextView tv = new TextView(activity);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            tv.setLineSpacing(UiKit.dp(activity, 2), 1f);
            tv.setTextColor(isErr ? ThemeManager.DANGER : ThemeManager.textPrimary(light));
            tv.setText(line);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Matcher m = LOG_ERROR_PATTERN.matcher(line);
            if (m.find()) {
                final String scriptId = m.group(1);
                final int errLine = Integer.parseInt(m.group(2));
                TextView jump = new TextView(activity);
                jump.setText("第" + errLine + "行 ›");
                jump.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                jump.setTextColor(ThemeManager.DANGER);
                jump.setPadding(UiKit.dp(activity, 8), UiKit.dp(activity, 4), 0, UiKit.dp(activity, 4));
                jump.setOnClickListener(v -> {
                    Intent intent = new Intent(activity, ScriptEditorActivity.class);
                    intent.putExtra(ScriptEditorActivity.EXTRA_SCRIPT_ID, scriptId);
                    intent.putExtra(ScriptEditorActivity.EXTRA_ERROR_LINE, errLine);
                    activity.startActivity(intent);
                });
                row.addView(jump);
            }

            row.setOnClickListener(v -> {
                activity.copyToClipboard("ShortcutX 日志", line);
                Toast.makeText(activity, "已复制", Toast.LENGTH_SHORT).show();
            });
            group.addView(row);
        }
        container.addView(group);
    }

    private boolean isErrorLine(String line) {
        return line.contains("异常") || line.contains("error") || line.contains("失败") || line.contains("Exception");
    }
}
