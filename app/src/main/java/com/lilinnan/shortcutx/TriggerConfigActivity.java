package com.lilinnan.shortcutx;

import androidx.activity.ComponentActivity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.ShortcutTriggers;
import com.lilinnan.shortcutx.data.TriggerRuleStore;
import com.lilinnan.shortcutx.ui.AuroraBackgroundView;
import com.lilinnan.shortcutx.ui.GlassDialog;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassHost;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassToggleView;
import com.lilinnan.shortcutx.ui.liquid.SubpageShellController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Clean, zero-lag rule editor for a single hardware shortcut / gesture trigger:
 * - Default action: System Default / Run Script (popup) / Quick Menu (multi-select popup) / Block
 * - Unified App & Page rules (exact Activity > Package > Default)
 * - Lockscreen behavior (follow rules / System Default / Block / Script popup)
 */
public class TriggerConfigActivity extends BaseActivity {

    public static final String EXTRA_ACTION = "trigger_action";
    private static final int REQ_PICK_APP_RULE = 2001;

    private String mAction;
    private String mLabel;
    private boolean mLight;
    private ScriptApi mApi;
    private LinearLayout mContent;
    private SubpageShellController mShell;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mAction = getIntent().getStringExtra(EXTRA_ACTION);
        if (TextUtils.isEmpty(mAction)) {
            finish();
            return;
        }
        mLabel = ShortcutTriggers.getLabel(mAction);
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
        mContent.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 96), UiKit.dp(this, 14), UiKit.dp(this, 32));
        scroll.addView(mContent);

        contentRoot.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mShell = LiquidGlassHost.attachSubpageShell(
                this,
                contentRoot,
                mLight,
                mLabel,
                this::finish,
                (statusTop, navBottom, imeBottom, imeVisible) -> mContent.setPadding(
                        UiKit.dp(this, 14),
                        statusTop + UiKit.dp(this, 64),
                        UiKit.dp(this, 14),
                        Math.max(navBottom, imeBottom) + UiKit.dp(this, 28)
                )
        );

        renderAll();
        handleCapturedIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null) {
            String act = intent.getStringExtra(EXTRA_ACTION);
            if (!TextUtils.isEmpty(act) && !act.equals(mAction)) {
                mAction = act;
                mLabel = ShortcutTriggers.getLabel(mAction);
                if (mShell != null) mShell.setTitle(mLabel);
                renderAll();
            }
        }
        handleCapturedIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderAll();
    }

    private void handleCapturedIntent(Intent intent) {
        if (intent == null) return;
        final String captured = intent.getStringExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);
        if (TextUtils.isEmpty(captured)) return;
        intent.removeExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);

        final String pkg = captured.contains("/") ? captured.substring(0, captured.indexOf('/')) : captured;
        final boolean hasActivity = captured.contains("/");
        final TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mAction);
        final List<ScriptItem> scripts = ScriptStore.getAll(this);

        if (!hasActivity) {
            pickActionForTarget(rule, scripts, pkg);
            return;
        }
        String[] choices = {"仅此页面\n" + captured, "整个应用\n" + pkg};
        GlassDialog.showMenu(this, "选择生效范围", choices, which -> {
            String key = (which == 0) ? captured : pkg;
            pickActionForTarget(rule, scripts, key);
        });
    }

    private String resolveCurrentDefault(TriggerRuleStore.Rule rule) {
        // Once a rule exists in TriggerRuleStore, trust it as the single source of truth
        // so async Settings.System sync never causes a stale read on the UI thread.
        if (TriggerRuleStore.hasSavedRule(this, mAction)) {
            return rule != null && rule.defaultScriptId != null ? rule.defaultScriptId : "";
        }
        String override = Settings.System.getString(
                getContentResolver(), ShortcutTriggers.OVERRIDE_KEY_PREFIX + mAction);
        if (!TextUtils.isEmpty(override)
                && !"none".equalsIgnoreCase(override)
                && !TriggerRuleStore.MARKER_RULES_ONLY.equals(override)) {
            return override;
        }
        String nativeVal = Settings.System.getString(getContentResolver(), mAction);
        if (nativeVal != null && (nativeVal.startsWith(ShortcutTriggers.CUSTOM_PREFIX) || nativeVal.startsWith("shortcutx:"))) {
            return nativeVal;
        }
        return "";
    }

    private void saveAndSync(TriggerRuleStore.Rule rule) {
        TriggerRuleStore.saveAndSync(this, mApi, mAction, rule);
    }

    private void renderAll() {
        mContent.removeAllViews();
        final TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mAction);
        final List<ScriptItem> scripts = ScriptStore.getAll(this);
        final String currentDef = resolveCurrentDefault(rule);

        boolean isBlock = TriggerRuleStore.SPECIAL_BLOCK.equals(currentDef);
        boolean isMenu = TriggerRuleStore.SPECIAL_MULTI_MENU.equals(currentDef);
        boolean isScript = !isBlock && !isMenu && !TriggerRuleStore.isSystemDefault(currentDef);
        boolean isSysDefault = !isBlock && !isMenu && !isScript;

        // =====================================================================
        // 1. Default Action (Clean single-line rows, popups for Script / Menu)
        // =====================================================================
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "默认触发方式"));
        LinearLayout modeGroup = UiKit.makeGroupCard(this, mLight);

        // 1a. System Default
        LinearLayout sysRow = UiKit.makeListRow(
                this, mLight, "系统默认", null,
                isSysDefault ? "✓" : "", ThemeManager.accent(mLight), false);
        sysRow.setOnClickListener(v -> {
            rule.defaultScriptId = "";
            saveAndSync(rule);
            renderAll();
        });
        modeGroup.addView(sysRow);
        modeGroup.addView(UiKit.makeInsetDivider(this, mLight));

        // 1b. Run Script (popup picker)
        String scriptLabel = isScript ? formatActionLabel(currentDef) : "";
        LinearLayout scriptRow = UiKit.makeListRow(
                this, mLight, "执行脚本", null,
                scriptLabel, ThemeManager.accent(mLight), true);
        scriptRow.setOnClickListener(v -> showPickScriptDialog("选择默认脚本", scripts, isScript ? currentDef : "", chosenId -> {
            rule.defaultScriptId = chosenId;
            saveAndSync(rule);
            renderAll();
        }));
        modeGroup.addView(scriptRow);
        modeGroup.addView(UiKit.makeInsetDivider(this, mLight));

        // 1c. Quick Menu (multi-select popup)
        String menuLabel = isMenu ? ("已选 " + rule.menuScriptIds.size() + " 项") : "";
        LinearLayout menuRow = UiKit.makeListRow(
                this, mLight, "快捷菜单", null,
                menuLabel, ThemeManager.accent(mLight), true);
        menuRow.setOnClickListener(v -> showPickMenuScriptsDialog(rule, scripts));
        modeGroup.addView(menuRow);
        modeGroup.addView(UiKit.makeInsetDivider(this, mLight));

        // 1d. Block (No Response)
        LinearLayout blockRow = UiKit.makeListRow(
                this, mLight, "无响应", null,
                isBlock ? "✓" : "", ThemeManager.DANGER, false);
        blockRow.setOnClickListener(v -> {
            rule.defaultScriptId = TriggerRuleStore.SPECIAL_BLOCK;
            saveAndSync(rule);
            renderAll();
        });
        modeGroup.addView(blockRow);
        mContent.addView(modeGroup);

        // =====================================================================
        // 2. Unified App & Page Rules (Activity > Package > Default)
        // =====================================================================
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "应用与页面规则"));
        LinearLayout appGroup = UiKit.makeGroupCard(this, mLight);

        List<Map.Entry<String, String>> ordered = new ArrayList<>();
        for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
            if (e.getKey().contains("/")) ordered.add(e);
        }
        for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
            if (!e.getKey().contains("/")) ordered.add(e);
        }

        int idx = 0;
        for (Map.Entry<String, String> e : ordered) {
            if (idx++ > 0) appGroup.addView(UiKit.makeInsetDivider(this, mLight));
            final String targetKey = e.getKey();
            final String actionVal = e.getValue();

            LinearLayout row = UiKit.makeListRow(
                    this, mLight,
                    formatTargetDisplay(targetKey),
                    null,
                    formatActionLabel(actionVal),
                    formatActionColor(actionVal),
                    true
            );
            row.setOnClickListener(v -> GlassDialog.showMenu(
                    this,
                    targetKey,
                    new String[]{"修改动作", "删除规则"},
                    which -> {
                        if (which == 0) {
                            pickActionForTarget(rule, scripts, targetKey);
                        } else {
                            rule.appOverrides.remove(targetKey);
                            saveAndSync(rule);
                            renderAll();
                        }
                    }
            ));
            appGroup.addView(row);
        }
        if (idx > 0) appGroup.addView(UiKit.makeInsetDivider(this, mLight));
        appGroup.addView(makeSingleAddRow("+ 添加规则", v -> showAddRulePopup(rule, scripts)));
        mContent.addView(appGroup);

        // =====================================================================
        // 3. Lockscreen Behavior (Official Kyant0 LiquidToggle)
        // =====================================================================
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "锁屏行为"));
        LinearLayout lockGroup = UiKit.makeGroupCard(this, mLight);
        LinearLayout lockRow = new LinearLayout(this);
        lockRow.setOrientation(LinearLayout.HORIZONTAL);
        lockRow.setGravity(Gravity.CENTER_VERTICAL);
        lockRow.setMinimumHeight(UiKit.dp(this, 52));
        lockRow.setClipChildren(false);
        lockRow.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 4), UiKit.dp(this, 6), UiKit.dp(this, 4));
        UiKit.applyPressEffect(lockRow, mLight);
        TextView lockTitle = new TextView(this);
        lockTitle.setText("锁屏时照常执行");
        lockTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        lockTitle.setTextColor(ThemeManager.textPrimary(mLight));
        lockRow.addView(lockTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final LiquidGlassToggleView lockToggle = UiKit.makeToggleSwitch(this, mLight, rule.allowOnLockscreen, checked -> {
            rule.allowOnLockscreen = checked;
            if (!rule.allowOnLockscreen && TextUtils.isEmpty(rule.lockscreenScriptId)) {
                rule.lockscreenScriptId = TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT;
            }
            saveAndSync(rule);
            lockRow.postDelayed(this::renderAll, 200);
        });
        lockRow.addView(lockToggle);
        lockRow.setOnClickListener(v -> {
            boolean next = !lockToggle.isChecked();
            lockToggle.setChecked(next);
            rule.allowOnLockscreen = next;
            if (!rule.allowOnLockscreen && TextUtils.isEmpty(rule.lockscreenScriptId)) {
                rule.lockscreenScriptId = TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT;
            }
            saveAndSync(rule);
            lockRow.postDelayed(this::renderAll, 200);
        });
        lockGroup.addView(lockRow);
        mContent.addView(lockGroup);

        if (!rule.allowOnLockscreen) {
            boolean lockIsSys = TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT.equals(rule.lockscreenScriptId);
            boolean lockIsBlock = TriggerRuleStore.SPECIAL_BLOCK.equals(rule.lockscreenScriptId)
                    || TextUtils.isEmpty(rule.lockscreenScriptId);
            boolean lockIsScript = !lockIsSys && !lockIsBlock
                    && !TriggerRuleStore.SPECIAL_MULTI_MENU.equals(rule.lockscreenScriptId);

            mContent.addView(UiKit.makeSectionHeader(this, mLight, "锁屏触发方式"));
            LinearLayout lsModeGroup = UiKit.makeGroupCard(this, mLight);

            LinearLayout lsSys = UiKit.makeListRow(
                    this, mLight, "系统默认", null,
                    lockIsSys ? "✓" : "", ThemeManager.accent(mLight), false);
            lsSys.setOnClickListener(v -> {
                rule.lockscreenScriptId = TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT;
                saveAndSync(rule);
                renderAll();
            });
            lsModeGroup.addView(lsSys);
            lsModeGroup.addView(UiKit.makeInsetDivider(this, mLight));

            LinearLayout lsBlock = UiKit.makeListRow(
                    this, mLight, "无响应", null,
                    lockIsBlock ? "✓" : "", ThemeManager.DANGER, false);
            lsBlock.setOnClickListener(v -> {
                rule.lockscreenScriptId = TriggerRuleStore.SPECIAL_BLOCK;
                saveAndSync(rule);
                renderAll();
            });
            lsModeGroup.addView(lsBlock);
            lsModeGroup.addView(UiKit.makeInsetDivider(this, mLight));

            String lsScriptName = lockIsScript ? formatActionLabel(rule.lockscreenScriptId) : "";
            LinearLayout lsScript = UiKit.makeListRow(
                    this, mLight, "执行脚本", null,
                    lsScriptName, ThemeManager.accent(mLight), true);
            lsScript.setOnClickListener(v -> showPickScriptDialog(
                    "选择锁屏脚本", scripts, lockIsScript ? rule.lockscreenScriptId : "", chosenId -> {
                        rule.lockscreenScriptId = chosenId;
                        saveAndSync(rule);
                        renderAll();
                    }));
            lsModeGroup.addView(lsScript);
            mContent.addView(lsModeGroup);
        }
    }

    private interface OnScriptChosen {
        void onChosen(String scriptId);
    }

    private void showPickScriptDialog(
            String title, final List<ScriptItem> scripts, String selectedId, final OnScriptChosen callback
    ) {
        if (scripts.isEmpty()) {
            Toast.makeText(this, "暂无可用脚本", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) {
            ScriptItem s = scripts.get(i);
            labels[i] = s.id.equals(selectedId) ? (s.name + "  ✓") : s.name;
        }
        GlassDialog.showMenu(this, title, labels, which -> callback.onChosen(scripts.get(which).id));
    }

    private void showPickMenuScriptsDialog(final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts) {
        if (scripts.isEmpty()) {
            Toast.makeText(this, "暂无可用脚本", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[scripts.size()];
        boolean[] checked = new boolean[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) {
            ScriptItem s = scripts.get(i);
            names[i] = s.name;
            checked[i] = rule.menuScriptIds.contains(s.id);
        }
        GlassDialog.showMultiSelect(this, "选择快捷菜单脚本", names, checked, res -> {
            rule.menuScriptIds.clear();
            for (int i = 0; i < scripts.size(); i++) {
                if (res[i]) rule.menuScriptIds.add(scripts.get(i).id);
            }
            rule.defaultScriptId = rule.menuScriptIds.isEmpty()
                    ? "" : TriggerRuleStore.SPECIAL_MULTI_MENU;
            saveAndSync(rule);
            renderAll();
        });
    }

    private String formatActionLabel(String actionVal) {
        if (TriggerRuleStore.isSystemDefault(actionVal)) return "系统默认";
        if (TriggerRuleStore.isBlock(actionVal)) return "无响应";
        if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(actionVal)) return "快捷菜单";
        ScriptItem sc = ScriptStore.findById(this, actionVal);
        return sc != null ? sc.name : actionVal;
    }

    private int formatActionColor(String actionVal) {
        if (TriggerRuleStore.isSystemDefault(actionVal)) return ThemeManager.textSecondary(mLight);
        if (TriggerRuleStore.isBlock(actionVal)) return ThemeManager.DANGER;
        return ThemeManager.accent(mLight);
    }

    private String formatTargetDisplay(String key) {
        int slash = key.indexOf('/');
        String pkg = slash > 0 ? key.substring(0, slash) : key;
        String appName = pkg;
        try {
            appName = String.valueOf(getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) {
        }
        if (slash > 0 && slash + 1 < key.length()) {
            String cls = key.substring(slash + 1);
            int dot = cls.lastIndexOf('.');
            String shortCls = dot >= 0 && dot + 1 < cls.length() ? cls.substring(dot + 1) : cls;
            return appName + " · " + shortCls;
        }
        return appName;
    }

    private View makeSingleAddRow(String text, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTextColor(ThemeManager.accent(mLight));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 13), UiKit.dp(this, 16), UiKit.dp(this, 13));
        UiKit.applyPressEffect(tv, mLight);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private void showAddRulePopup(final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts) {
        String[] options = {"选择应用", "悬浮捕获当前页面", "手动输入"};
        GlassDialog.showMenu(this, "添加规则", options, which -> {
            if (which == 0) {
                startActivityForResult(new Intent(this, AppPickerActivity.class), REQ_PICK_APP_RULE);
            } else if (which == 1) {
                startFloatingCapture();
            } else {
                showManualTargetDialog(rule, scripts, null);
            }
        });
    }

    private void startFloatingCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Executors.newSingleThreadExecutor().execute(() -> {
                mApi.shell.exec("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow");
                runOnUiThread(() -> {
                    if (Settings.canDrawOverlays(this)) {
                        launchCaptureService();
                    } else {
                        Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show();
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            });
        } else {
            launchCaptureService();
        }
    }

    private void launchCaptureService() {
        Intent svc = new Intent(this, ActivityCaptureService.class);
        svc.putExtra(ActivityCaptureService.EXTRA_TRIGGER_ACTION, mAction);
        svc.putExtra(ActivityCaptureService.EXTRA_CAPTURE_MODE, ActivityCaptureService.MODE_OVERRIDE);
        startService(svc);
        Toast.makeText(this, "切至目标页面点击悬浮窗捕获", Toast.LENGTH_SHORT).show();
        moveTaskToBack(true);
    }

    private void showManualTargetDialog(
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts, String preset
    ) {
        GlassDialog.showInput(this, "添加应用 / 页面", "包名 或 包名/Activity", preset, "下一步", key -> {
            if (!key.isEmpty()) pickActionForTarget(rule, scripts, key.trim());
        });
    }

    private void pickActionForTarget(
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts, final String targetKey
    ) {
        String currentVal = rule.appOverrides.get(targetKey);
        List<String> values = new ArrayList<>();
        List<GlassDialog.MenuSection> sections = new ArrayList<>();

        // Section 1: System / Block actions
        String[] sysItems = {"系统默认", "无响应（屏蔽）"};
        values.add(TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT);
        values.add(TriggerRuleStore.SPECIAL_BLOCK);
        int sysSel = -1;
        if (currentVal != null) {
            if (TriggerRuleStore.isSystemDefault(currentVal)) sysSel = 0;
            else if (TriggerRuleStore.isBlock(currentVal)) sysSel = 1;
        }
        sections.add(new GlassDialog.MenuSection("系统行为", sysItems, sysSel));

        // Section 2: Quick menu (if configured)
        if (!rule.menuScriptIds.isEmpty()) {
            values.add(TriggerRuleStore.SPECIAL_MULTI_MENU);
            int menuSel = TriggerRuleStore.SPECIAL_MULTI_MENU.equals(currentVal) ? 0 : -1;
            sections.add(new GlassDialog.MenuSection(
                    "快捷菜单",
                    new String[]{"快捷菜单（" + rule.menuScriptIds.size() + " 项）"},
                    menuSel));
        }

        // Section 3: Scripts
        if (!scripts.isEmpty()) {
            String[] scriptNames = new String[scripts.size()];
            int scriptSel = -1;
            for (int i = 0; i < scripts.size(); i++) {
                ScriptItem s = scripts.get(i);
                scriptNames[i] = s.name;
                values.add(s.id);
                if (s.id.equals(currentVal)) scriptSel = i;
            }
            sections.add(new GlassDialog.MenuSection("执行脚本", scriptNames, scriptSel));
        }

        GlassDialog.showSectionedMenu(
                this,
                formatTargetDisplay(targetKey),
                sections.toArray(new GlassDialog.MenuSection[0]),
                which -> {
                    rule.appOverrides.put(targetKey, values.get(which));
                    saveAndSync(rule);
                    renderAll();
                }
        );
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        String key = data.getStringExtra(AppPickerActivity.EXTRA_RESULT_KEY);
        if (TextUtils.isEmpty(key)) return;
        if (requestCode == REQ_PICK_APP_RULE) {
            TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mAction);
            pickActionForTarget(rule, ScriptStore.getAll(this), key.trim());
        }
    }
}
