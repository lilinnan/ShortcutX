package com.shortcutx;

import android.app.Activity;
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
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.data.ShortcutTriggers;
import com.shortcutx.data.TriggerRuleStore;
import com.shortcutx.ui.AuroraBackgroundView;
import com.shortcutx.ui.GlassDialog;
import com.shortcutx.ui.NavIconView;
import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.UiKit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import eightbitlab.com.blurview.BlurTarget;
import eightbitlab.com.blurview.BlurView;

/**
 * WeChat × Liquid Glass rule editor for a single hardware shortcut trigger.
 * - Grouped translucent glass lists with pressed darkening feedback
 * - Unified single "添加" action for both Whitelist/Overrides and Blacklist (choose app / floating capture / manual)
 * - Direct receiver for ActivityCaptureService floating capture results
 */
public class TriggerConfigActivity extends Activity {

    public static final String EXTRA_ACTION = "trigger_action";

    private static final int REQ_PICK_APP_OVERRIDE = 2001;
    private static final int REQ_PICK_APP_BLACKLIST = 2002;

    private static final int MODE_DEFAULT = 0;
    private static final int MODE_SCRIPT = 1;
    private static final int MODE_MENU = 2;

    private String mAction;
    private String mLabel;
    private boolean mLight;
    private ScriptApi mApi;
    private LinearLayout mContent;
    private TextView mTitleView;
    private int mMode = MODE_DEFAULT;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        mAction = getIntent().getStringExtra(EXTRA_ACTION);
        if (TextUtils.isEmpty(mAction)) {
            finish();
            return;
        }
        mLabel = ShortcutTriggers.getLabel(mAction);
        mLight = ThemeManager.isLight(this);
        mApi = new ScriptApi(this);
        UiKit.configureEdgeToEdge(this, mLight);

        syncModeFromBinding();

        FrameLayout root = new FrameLayout(this);
        BlurTarget blurTarget = new BlurTarget(this);

        AuroraBackgroundView bg = new AuroraBackgroundView(this);
        blurTarget.addView(bg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);

        mContent = new LinearLayout(this);
        mContent.setOrientation(LinearLayout.VERTICAL);
        mContent.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 96), UiKit.dp(this, 14), UiKit.dp(this, 32));
        scroll.addView(mContent);

        blurTarget.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(blurTarget, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Clean WeChat top navigation bar
        BlurView topBlur = new BlurView(this);
        topBlur.setupWith(blurTarget).setBlurRadius(22f).setBlurAutoUpdate(true);
        topBlur.setOverlayColor(ThemeManager.headerOverlay(mLight));
        topBlur.setBackground(UiKit.glassSurface(this,
                mLight ? 0xB8F2F3F5 : 0x55121417,
                mLight ? 0x99F2F3F5 : 0x44121417,
                0, 0));

        final LinearLayout topInner = new LinearLayout(this);
        topInner.setOrientation(LinearLayout.HORIZONTAL);
        topInner.setGravity(Gravity.CENTER_VERTICAL);
        topInner.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 42), UiKit.dp(this, 16), UiKit.dp(this, 12));

        FrameLayout backWrap = new FrameLayout(this);
        int backSz = UiKit.dp(this, 36);
        backWrap.setLayoutParams(new LinearLayout.LayoutParams(backSz, backSz));
        UiKit.applyPressEffect(backWrap, null, mLight, 999);
        NavIconView backIcon = new NavIconView(this, NavIconView.ICON_BACK);
        backIcon.setIconStyle(ThemeManager.textPrimary(mLight), false);
        int iconSz = UiKit.dp(this, 22);
        backWrap.addView(backIcon, new FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER));
        backWrap.setOnClickListener(v -> finish());
        topInner.addView(backWrap);

        mTitleView = new TextView(this);
        mTitleView.setText(mLabel);
        mTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        mTitleView.setTextColor(ThemeManager.textPrimary(mLight));
        mTitleView.setPadding(UiKit.dp(this, 4), 0, 0, 0);
        topInner.addView(mTitleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        topBlur.addView(topInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View bottomLine = new View(this);
        bottomLine.setBackgroundColor(ThemeManager.divider(mLight));
        FrameLayout.LayoutParams lineLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lineLp.gravity = Gravity.BOTTOM;
        topBlur.addView(bottomLine, lineLp);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        root.addView(topBlur, topLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            topInner.setPadding(UiKit.dp(this, 8), top + UiKit.dp(this, 10), UiKit.dp(this, 16), UiKit.dp(this, 10));
            mContent.setPadding(UiKit.dp(this, 14), top + UiKit.dp(this, 58), UiKit.dp(this, 14), bottom + UiKit.dp(this, 28));
            return insets;
        });

        setContentView(root);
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
                if (mTitleView != null) mTitleView.setText(mLabel);
                syncModeFromBinding();
                renderAll();
            }
        }
        handleCapturedIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncModeFromBinding();
        renderAll();
    }

    private void handleCapturedIntent(Intent intent) {
        if (intent == null) return;
        final String captured = intent.getStringExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);
        if (TextUtils.isEmpty(captured)) return;
        intent.removeExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);

        final String mode = intent.getStringExtra(ActivityCaptureService.EXTRA_CAPTURE_MODE);
        final String pkg = captured.contains("/") ? captured.substring(0, captured.indexOf('/')) : captured;
        final boolean hasActivity = captured.contains("/");
        final TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mAction);
        final List<ScriptItem> scripts = ScriptStore.getAll(this);

        if (ActivityCaptureService.MODE_BLACKLIST.equals(mode)) {
            if (!hasActivity) {
                addBlacklistEntry(rule, pkg);
                Toast.makeText(this, "已加入黑名单: " + pkg, Toast.LENGTH_SHORT).show();
                return;
            }
            String[] choices = {"仅此页面\n" + captured, "整个应用\n" + pkg};
            GlassDialog.showMenu(this, "加入黑名单", choices, which -> {
                String key = (which == 0) ? captured : pkg;
                addBlacklistEntry(rule, key);
                Toast.makeText(this, "已加入黑名单", Toast.LENGTH_SHORT).show();
            });
        } else {
            if (!hasActivity) {
                pickScriptForTarget(rule, scripts, pkg);
                return;
            }
            String[] choices = {"仅此页面\n" + captured, "整个应用\n" + pkg};
            GlassDialog.showMenu(this, "添加指定页面覆盖", choices, which -> {
                String key = (which == 0) ? captured : pkg;
                pickScriptForTarget(rule, scripts, key);
            });
        }
    }

    private String getCurrentBinding() {
        String override = Settings.System.getString(
                getContentResolver(), ShortcutTriggers.OVERRIDE_KEY_PREFIX + mAction);
        if (!TextUtils.isEmpty(override) && !"none".equalsIgnoreCase(override)) return override;
        String nativeVal = Settings.System.getString(getContentResolver(), mAction);
        if (nativeVal != null && (nativeVal.startsWith(ShortcutTriggers.CUSTOM_PREFIX) || nativeVal.startsWith("shortcutx:"))) {
            return nativeVal;
        }
        return null;
    }

    private void syncLockscreenSystemDefault(TriggerRuleStore.Rule rule) {
        boolean useSys = !rule.allowOnLockscreen
                && TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT.equals(rule.lockscreenScriptId);
        mApi.putSetting("system", TriggerRuleStore.LOCKSCREEN_SYS_DEFAULT_PREFIX + mAction,
                useSys ? "1" : null);
    }

    private void syncModeFromBinding() {
        String bound = getCurrentBinding();
        if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(bound)) {
            mMode = MODE_MENU;
        } else if (!TextUtils.isEmpty(bound) && !"none".equalsIgnoreCase(bound)) {
            mMode = MODE_SCRIPT;
        } else {
            mMode = MODE_DEFAULT;
        }
    }

    private void renderAll() {
        mContent.removeAllViews();
        final TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mAction);
        final List<ScriptItem> scripts = ScriptStore.getAll(this);
        final String currentBound = getCurrentBinding();

        // 1. Trigger mode
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "触发方式"));
        LinearLayout modeGroup = UiKit.makeGroupCard(this, mLight);
        String[] modeNames = {"系统默认", "执行脚本", "快捷菜单"};
        for (int i = 0; i < modeNames.length; i++) {
            final int idx = i;
            if (i > 0) modeGroup.addView(UiKit.makeInsetDivider(this, mLight));
            boolean selected = (mMode == idx);
            LinearLayout row = UiKit.makeListRow(
                    this, mLight,
                    modeNames[i], null,
                    selected ? "✓" : "", ThemeManager.accent(mLight),
                    false
            );
            row.setOnClickListener(v -> {
                mMode = idx;
                if (idx == MODE_DEFAULT) {
                    rule.defaultScriptId = "";
                    TriggerRuleStore.save(this, mAction, rule);
                    mApi.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + mAction, "none");
                    Toast.makeText(this, "已恢复默认", Toast.LENGTH_SHORT).show();
                }
                renderAll();
            });
            modeGroup.addView(row);
        }
        mContent.addView(modeGroup);

        // 1b. Script selector or multi-menu selector
        if (mMode == MODE_SCRIPT) {
            mContent.addView(UiKit.makeSectionHeader(this, mLight, "选择脚本"));
            LinearLayout sGroup = UiKit.makeGroupCard(this, mLight);
            for (int i = 0; i < scripts.size(); i++) {
                if (i > 0) sGroup.addView(UiKit.makeInsetDivider(this, mLight));
                final ScriptItem s = scripts.get(i);
                boolean chosen = s.id.equals(currentBound);
                LinearLayout row = UiKit.makeListRow(
                        this, mLight,
                        s.name, null,
                        chosen ? "✓" : "", ThemeManager.accent(mLight),
                        false
                );
                row.setOnClickListener(v -> {
                    rule.defaultScriptId = s.id;
                    TriggerRuleStore.save(this, mAction, rule);
                    mApi.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + mAction, s.id);
                    Toast.makeText(this, "已绑定 " + s.name, Toast.LENGTH_SHORT).show();
                    renderAll();
                });
                sGroup.addView(row);
            }
            mContent.addView(sGroup);
        } else if (mMode == MODE_MENU) {
            mContent.addView(UiKit.makeSectionHeader(this, mLight, "菜单项（" + rule.menuScriptIds.size() + "）"));
            LinearLayout mGroup = UiKit.makeGroupCard(this, mLight);
            for (int i = 0; i < scripts.size(); i++) {
                if (i > 0) mGroup.addView(UiKit.makeInsetDivider(this, mLight));
                final ScriptItem s = scripts.get(i);
                final boolean checked = rule.menuScriptIds.contains(s.id);
                LinearLayout row = UiKit.makeListRow(
                        this, mLight,
                        s.name, null,
                        checked ? "✓" : "", ThemeManager.accent(mLight),
                        false
                );
                row.setOnClickListener(v -> {
                    if (checked) rule.menuScriptIds.remove(s.id);
                    else rule.menuScriptIds.add(s.id);
                    rule.defaultScriptId = TriggerRuleStore.SPECIAL_MULTI_MENU;
                    TriggerRuleStore.save(this, mAction, rule);
                    mApi.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + mAction,
                            TriggerRuleStore.SPECIAL_MULTI_MENU);
                    renderAll();
                });
                mGroup.addView(row);
            }
            mContent.addView(mGroup);
        }

        // 2. Lockscreen option
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "选项"));
        LinearLayout lockGroup = UiKit.makeGroupCard(this, mLight);
        LinearLayout lockRow = new LinearLayout(this);
        lockRow.setOrientation(LinearLayout.HORIZONTAL);
        lockRow.setGravity(Gravity.CENTER_VERTICAL);
        lockRow.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 13), UiKit.dp(this, 16), UiKit.dp(this, 13));
        UiKit.applyPressEffect(lockRow, mLight);
        TextView lockTitle = new TextView(this);
        lockTitle.setText("锁屏时触发");
        lockTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        lockTitle.setTextColor(ThemeManager.textPrimary(mLight));
        lockRow.addView(lockTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        lockRow.addView(UiKit.makeToggleSwitch(this, mLight, rule.allowOnLockscreen));
        lockRow.setOnClickListener(v -> {
            rule.allowOnLockscreen = !rule.allowOnLockscreen;
            TriggerRuleStore.save(this, mAction, rule);
            syncLockscreenSystemDefault(rule);
            renderAll();
        });
        lockGroup.addView(lockRow);
        mContent.addView(lockGroup);

        // 2b. Lockscreen trigger mode (exact same inline pattern as section 1, no popup, no multi-menu)
        if (!rule.allowOnLockscreen) {
            boolean lockIsScript = !TextUtils.isEmpty(rule.lockscreenScriptId)
                    && !TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT.equals(rule.lockscreenScriptId)
                    && !TriggerRuleStore.SPECIAL_MULTI_MENU.equals(rule.lockscreenScriptId);

            mContent.addView(UiKit.makeSectionHeader(this, mLight, "锁屏触发方式"));
            LinearLayout lsModeGroup = UiKit.makeGroupCard(this, mLight);
            String[] lsModeNames = {"系统默认", "执行脚本"};
            for (int i = 0; i < lsModeNames.length; i++) {
                final int idx = i;
                if (i > 0) lsModeGroup.addView(UiKit.makeInsetDivider(this, mLight));
                boolean selected = (idx == 0) ? !lockIsScript : lockIsScript;
                LinearLayout row = UiKit.makeListRow(
                        this, mLight,
                        lsModeNames[i], null,
                        selected ? "✓" : "", ThemeManager.accent(mLight),
                        false
                );
                row.setOnClickListener(v -> {
                    if (idx == 0) {
                        rule.lockscreenScriptId = TriggerRuleStore.SPECIAL_SYSTEM_DEFAULT;
                        TriggerRuleStore.save(this, mAction, rule);
                        syncLockscreenSystemDefault(rule);
                        Toast.makeText(this, "已设为系统默认（Hook 生效需重启手机）", Toast.LENGTH_SHORT).show();
                    } else if (!lockIsScript && !scripts.isEmpty()) {
                        rule.lockscreenScriptId = scripts.get(0).id;
                        TriggerRuleStore.save(this, mAction, rule);
                        syncLockscreenSystemDefault(rule);
                    }
                    renderAll();
                });
                lsModeGroup.addView(row);
            }
            mContent.addView(lsModeGroup);

            if (lockIsScript) {
                mContent.addView(UiKit.makeSectionHeader(this, mLight, "锁屏执行脚本"));
                LinearLayout lsScriptGroup = UiKit.makeGroupCard(this, mLight);
                for (int i = 0; i < scripts.size(); i++) {
                    if (i > 0) lsScriptGroup.addView(UiKit.makeInsetDivider(this, mLight));
                    final ScriptItem s = scripts.get(i);
                    boolean chosen = s.id.equals(rule.lockscreenScriptId);
                    LinearLayout row = UiKit.makeListRow(
                            this, mLight,
                            s.name, null,
                            chosen ? "✓" : "", ThemeManager.accent(mLight),
                            false
                    );
                    row.setOnClickListener(v -> {
                        rule.lockscreenScriptId = s.id;
                        TriggerRuleStore.save(this, mAction, rule);
                        syncLockscreenSystemDefault(rule);
                        Toast.makeText(this, "锁屏已绑定 " + s.name, Toast.LENGTH_SHORT).show();
                        renderAll();
                    });
                    lsScriptGroup.addView(row);
                }
                mContent.addView(lsScriptGroup);
            }
        }

        // 3. Foreground App / Activity overrides (Whitelist/Override)
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "指定页面覆盖"));
        LinearLayout appGroup = UiKit.makeGroupCard(this, mLight);
        int idx = 0;
        for (Map.Entry<String, String> e : rule.appOverrides.entrySet()) {
            if (idx++ > 0) appGroup.addView(UiKit.makeInsetDivider(this, mLight));
            final String targetKey = e.getKey();
            ScriptItem sc = ScriptStore.findById(this, e.getValue());
            String sName = sc != null ? sc.name : e.getValue();
            LinearLayout row = UiKit.makeListRow(
                    this, mLight,
                    resolveTargetTitle(targetKey),
                    targetKey,
                    sName, ThemeManager.accent(mLight),
                    false
            );
            row.setOnClickListener(v -> GlassDialog.showMenu(this, targetKey, new String[]{"更换脚本", "删除规则"}, which -> {
                if (which == 0) {
                    pickScriptForTarget(rule, scripts, targetKey);
                } else {
                    rule.appOverrides.remove(targetKey);
                    TriggerRuleStore.save(this, mAction, rule);
                    renderAll();
                }
            }));
            appGroup.addView(row);
        }
        if (idx > 0) appGroup.addView(UiKit.makeInsetDivider(this, mLight));
        appGroup.addView(makeSingleAddRow("添加", v -> showAddRulePopup(false, rule, scripts)));
        mContent.addView(appGroup);

        // 4. Blacklist
        mContent.addView(UiKit.makeSectionHeader(this, mLight, "黑名单"));
        LinearLayout blGroup = UiKit.makeGroupCard(this, mLight);
        final List<String> bl = rule.blacklist == null ? new ArrayList<>() : new ArrayList<>(rule.blacklist);
        for (int i = 0; i < bl.size(); i++) {
            if (i > 0) blGroup.addView(UiKit.makeInsetDivider(this, mLight));
            final String entry = bl.get(i);
            LinearLayout row = UiKit.makeListRow(
                    this, mLight,
                    resolveTargetTitle(entry),
                    entry,
                    "移除", ThemeManager.DANGER,
                    false
            );
            row.setOnClickListener(v -> {
                rule.blacklist.remove(entry);
                TriggerRuleStore.save(this, mAction, rule);
                renderAll();
            });
            blGroup.addView(row);
        }
        if (!bl.isEmpty()) blGroup.addView(UiKit.makeInsetDivider(this, mLight));
        blGroup.addView(makeSingleAddRow("添加", v -> showAddRulePopup(true, rule, scripts)));
        mContent.addView(blGroup);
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

    private void showAddRulePopup(
            final boolean isBlacklist,
            final TriggerRuleStore.Rule rule,
            final List<ScriptItem> scripts
    ) {
        String[] options = {"选择应用", "悬浮捕获当前页面", "手动输入"};
        GlassDialog.showMenu(this, isBlacklist ? "添加黑名单" : "添加指定页面覆盖", options, which -> {
            if (which == 0) {
                startActivityForResult(
                        new Intent(this, AppPickerActivity.class),
                        isBlacklist ? REQ_PICK_APP_BLACKLIST : REQ_PICK_APP_OVERRIDE
                );
            } else if (which == 1) {
                startFloatingCapture(isBlacklist
                        ? ActivityCaptureService.MODE_BLACKLIST
                        : ActivityCaptureService.MODE_OVERRIDE);
            } else {
                if (isBlacklist) showManualBlacklistDialog(rule);
                else showManualTargetDialog(rule, scripts, null);
            }
        });
    }

    private String resolveTargetTitle(String key) {
        String pkg = key.contains("/") ? key.substring(0, key.indexOf('/')) : key;
        try {
            return String.valueOf(getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) {
            return key;
        }
    }

    private void startFloatingCapture(final String mode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Executors.newSingleThreadExecutor().execute(() -> {
                mApi.shell("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow");
                runOnUiThread(() -> {
                    if (Settings.canDrawOverlays(this)) {
                        launchCaptureService(mode);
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
            launchCaptureService(mode);
        }
    }

    private void launchCaptureService(String mode) {
        Intent svc = new Intent(this, ActivityCaptureService.class);
        svc.putExtra(ActivityCaptureService.EXTRA_TRIGGER_ACTION, mAction);
        svc.putExtra(ActivityCaptureService.EXTRA_CAPTURE_MODE, mode);
        startService(svc);
        Toast.makeText(this, "切至目标页面点击悬浮窗捕获", Toast.LENGTH_SHORT).show();
        moveTaskToBack(true);
    }

    private void showManualTargetDialog(
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts, String preset
    ) {
        GlassDialog.showInput(this, "添加指定页面", "包名 或 包名/Activity", preset, "下一步", key -> {
            if (!key.isEmpty()) pickScriptForTarget(rule, scripts, key);
        });
    }

    private void pickScriptForTarget(
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts, final String targetKey
    ) {
        String[] sNames = new String[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) sNames[i] = scripts.get(i).name;
        GlassDialog.showMenu(this, targetKey, sNames, si -> {
            rule.appOverrides.put(targetKey, scripts.get(si).id);
            TriggerRuleStore.save(this, mAction, rule);
            Toast.makeText(this, "已添加覆盖规则", Toast.LENGTH_SHORT).show();
            renderAll();
        });
    }

    private void showManualBlacklistDialog(final TriggerRuleStore.Rule rule) {
        GlassDialog.showInput(this, "加入黑名单", "包名 或 包名/Activity", null, "添加", key -> {
            if (!key.isEmpty()) addBlacklistEntry(rule, key);
        });
    }

    private void addBlacklistEntry(TriggerRuleStore.Rule rule, String entry) {
        if (rule.blacklist == null) rule.blacklist = new ArrayList<>();
        if (!rule.blacklist.contains(entry)) {
            rule.blacklist.add(entry);
            TriggerRuleStore.save(this, mAction, rule);
        }
        renderAll();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        String key = data.getStringExtra(AppPickerActivity.EXTRA_RESULT_KEY);
        if (TextUtils.isEmpty(key)) return;
        TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mAction);
        if (requestCode == REQ_PICK_APP_OVERRIDE) {
            pickScriptForTarget(rule, ScriptStore.getAll(this), key);
        } else if (requestCode == REQ_PICK_APP_BLACKLIST) {
            addBlacklistEntry(rule, key);
        }
    }
}
