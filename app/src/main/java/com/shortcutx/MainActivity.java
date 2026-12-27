package com.shortcutx;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import eightbitlab.com.blurview.BlurTarget;
import eightbitlab.com.blurview.BlurView;

public class MainActivity extends Activity {

    private static final int REQ_IMPORT_JS = 1001;
    private static final int REQ_EXPORT_BACKUP = 1002;
    private static final int REQ_IMPORT_BACKUP = 1003;
    private static final int REQ_PICK_APP = 1004;
    private static final int REQ_PICK_TRIGGER_BLACKLIST = 1006;

    private String mPendingRuleAction = null;
    private String mPendingTriggerBlacklistAction = null;

    private static final int COLOR_ACCENT = 0xFF3B82F6;
    private static final int COLOR_SUCCESS = 0xFF10B981;
    private static final int COLOR_WARN = 0xFFF59E0B;
    private static final int COLOR_DANGER = 0xFFEF4444;

    private static final Pattern LOG_ERROR_PATTERN =
            Pattern.compile("\\[(shortcutx_[a-zA-Z0-9_]+)\\].*?第\\s*(\\d+)\\s*行");

    private boolean mLight = false;
    private int mCurrentTab = 0; // 0 = Triggers, 1 = Scripts, 2 = Logs
    private String mTriggerSearch = "";
    private String mScriptSearch = "";
    private Boolean mRootGranted = null;

    private AuroraBackgroundView mAurora;
    private BlurView mHeaderBlur;
    private BlurView mDockBlur;
    private TextView mTitleView;
    private TextView mSubtitleView;
    private TextView mThemeBtn;
    private TextView[] mTabButtons;
    private LinearLayout mContentContainer;
    private ScrollView mScrollView;
    private View mHeaderBottomLine;
    private ScriptApi mApi;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        mLight = ThemeManager.isLight(this);
        configureEdgeToEdge();

        mApi = new ScriptApi(this);
        ScriptStore.ensureSeeded(this);
        checkRootAsync();

        FrameLayout root = new FrameLayout(this);

        BlurTarget blurTarget = new BlurTarget(this);
        mAurora = new AuroraBackgroundView(this);
        blurTarget.addView(mAurora, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mScrollView = new ScrollView(this);
        mScrollView.setClipToPadding(false);
        mScrollView.setVerticalScrollBarEnabled(false);

        mContentContainer = new LinearLayout(this);
        mContentContainer.setOrientation(LinearLayout.VERTICAL);
        mContentContainer.setPadding(dp(16), dp(112), dp(16), dp(104));
        mScrollView.addView(mContentContainer);

        blurTarget.addView(mScrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        root.addView(blurTarget, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // Floating BlurView top header
        mHeaderBlur = new BlurView(this);
        mHeaderBlur.setupWith(blurTarget).setBlurRadius(22f).setBlurAutoUpdate(true);

        final LinearLayout headerInner = new LinearLayout(this);
        headerInner.setOrientation(LinearLayout.HORIZONTAL);
        headerInner.setGravity(Gravity.CENTER_VERTICAL);
        headerInner.setPadding(dp(20), dp(42), dp(20), dp(14));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        mTitleView = new TextView(this);
        mTitleView.setText("ShortcutX");
        mTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        mTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(mTitleView);

        mSubtitleView = new TextView(this);
        mSubtitleView.setText("HyperOS 快捷键引擎 · Liquid Glass");
        mSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mSubtitleView.setPadding(0, dp(2), 0, 0);
        titleCol.addView(mSubtitleView);

        headerInner.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mThemeBtn = new TextView(this);
        mThemeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mThemeBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        mThemeBtn.setOnClickListener(v -> {
            ThemeManager.toggle(this);
            mLight = ThemeManager.isLight(this);
            configureEdgeToEdge();
            applyThemeChrome();
            renderCurrentTab();
        });
        headerInner.addView(mThemeBtn);

        mHeaderBlur.addView(headerInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        mHeaderBottomLine = new View(this);
        FrameLayout.LayoutParams lineLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lineLp.gravity = Gravity.BOTTOM;
        mHeaderBlur.addView(mHeaderBottomLine, lineLp);

        FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        headerLp.gravity = Gravity.TOP;
        root.addView(mHeaderBlur, headerLp);

        // Floating BlurView bottom dock
        mDockBlur = new BlurView(this);
        mDockBlur.setupWith(blurTarget).setBlurRadius(24f).setBlurAutoUpdate(true);
        applyRoundedOutline(mDockBlur, dp(28));

        LinearLayout dockInner = new LinearLayout(this);
        dockInner.setOrientation(LinearLayout.HORIZONTAL);
        dockInner.setGravity(Gravity.CENTER_VERTICAL);
        dockInner.setPadding(dp(6), dp(6), dp(6), dp(6));

        String[] tabNames = {"快捷键", "脚本", "日志", "设置"};
        mTabButtons = new TextView[tabNames.length];
        for (int i = 0; i < tabNames.length; i++) {
            final int index = i;
            TextView tab = new TextView(this);
            tab.setText(tabNames[i]);
            tab.setGravity(Gravity.CENTER);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tab.setPadding(dp(10), dp(11), dp(10), dp(11));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            tab.setLayoutParams(lp);
            tab.setOnClickListener(v -> switchTab(index));
            mTabButtons[i] = tab;
            dockInner.addView(tab);
        }
        mDockBlur.addView(dockInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        final FrameLayout.LayoutParams dockLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        dockLp.gravity = Gravity.BOTTOM;
        dockLp.setMargins(dp(20), 0, dp(20), dp(22));
        root.addView(mDockBlur, dockLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            boolean imeVisible = bottom > dp(120);
            headerInner.setPadding(dp(20), top + dp(12), dp(20), dp(14));
            mDockBlur.setVisibility(imeVisible ? View.GONE : View.VISIBLE);
            dockLp.setMargins(dp(20), 0, dp(20), Math.max(dp(18), bottom + dp(10)));
            mDockBlur.setLayoutParams(dockLp);
            mContentContainer.setPadding(
                    dp(16),
                    top + dp(86),
                    dp(16),
                    imeVisible ? bottom + dp(16) : Math.max(dp(104), bottom + dp(96))
            );
            return insets;
        });

        setContentView(root);
        applyThemeChrome();
        switchTab(0);
        handleCapturedActivityIntent(getIntent());
        // Localhost HTTP API for external AI / PC tooling (enabled by default, toggle in Settings).
        if (ApiServer.isEnabled(this)) {
            ApiServerService.start(this);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleCapturedActivityIntent(intent);
    }

    private void handleCapturedActivityIntent(Intent intent) {
        if (intent == null) return;
        String captured = intent.getStringExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);
        String action = intent.getStringExtra(ActivityCaptureService.EXTRA_TRIGGER_ACTION);
        if (captured != null && !captured.isEmpty() && action != null && !action.isEmpty()) {
            intent.removeExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);
            TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, action);
            pickScriptForTarget(action, rule, ScriptStore.getAll(this), captured);
        }
    }

    private void applyThemeChrome() {
        mAurora.setLightMode(mLight);
        mTitleView.setTextColor(ThemeManager.textPrimary(mLight));
        mSubtitleView.setTextColor(ThemeManager.textSecondary(mLight));
        mThemeBtn.setText(mLight ? "浅色" : "深色");
        mThemeBtn.setTextColor(ThemeManager.textPrimary(mLight));
        mThemeBtn.setBackground(glassPillDrawable(
                mLight ? 0x99FFFFFF : 0x2AFFFFFF,
                mLight ? 0xFFCBD5E1 : 0x55FFFFFF
        ));
        mHeaderBlur.setOverlayColor(ThemeManager.headerOverlay(mLight));
        mHeaderBlur.setBackground(glassSurfaceDrawable(
                mLight ? 0x88FFFFFF : 0x2E1E293B,
                mLight ? 0x55F8FAFC : 0x1A0F172A,
                ThemeManager.cardStroke(mLight), 0f));
        mHeaderBottomLine.setBackgroundColor(ThemeManager.divider(mLight));

        mDockBlur.setOverlayColor(ThemeManager.dockOverlay(mLight));
        mDockBlur.setBackground(glassSurfaceDrawable(
                mLight ? 0xBBFFFFFF : 0x38FFFFFF,
                mLight ? 0x88F1F5F9 : 0x16FFFFFF,
                ThemeManager.cardStroke(mLight), dp(28)));

        for (int i = 0; i < mTabButtons.length; i++) {
            boolean selected = (i == mCurrentTab);
            mTabButtons[i].setTextColor(selected ? ThemeManager.textPrimary(mLight) : ThemeManager.textSecondary(mLight));
            mTabButtons[i].setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            if (selected) {
                mTabButtons[i].setBackground(glassPillDrawable(
                        ThemeManager.tabSelectedFill(mLight),
                        ThemeManager.tabSelectedStroke(mLight)));
            } else {
                mTabButtons[i].setBackgroundColor(Color.TRANSPARENT);
            }
        }
    }

    private void checkRootAsync() {
        Executors.newSingleThreadExecutor().execute(() -> {
            String out = mApi.shell("id");
            final boolean ok = out != null && out.contains("uid=0");
            runOnUiThread(() -> {
                mRootGranted = ok;
                if (mCurrentTab == 0) renderCurrentTab();
            });
        });
    }

    private void configureEdgeToEdge() {
        Window window = getWindow();
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (mLight && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (mLight && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
    }

    private void applyRoundedOutline(View view, final float radius) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius);
            }
        });
        view.setClipToOutline(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderCurrentTab();
    }

    private void switchTab(int index) {
        mCurrentTab = index;
        applyThemeChrome();
        mScrollView.scrollTo(0, 0);
        renderCurrentTab();
    }

    private void renderCurrentTab() {
        mContentContainer.removeAllViews();
        if (mCurrentTab == 0) {
            renderTriggersTab();
        } else if (mCurrentTab == 1) {
            renderScriptsTab();
        } else if (mCurrentTab == 2) {
            renderLogsTab();
        } else {
            renderSettingsTab();
        }
    }

    // =========================================================================
    // TAB 0: Triggers + Environment Status + Search + Per-App & Lockscreen Rules
    // =========================================================================

    private void renderTriggersTab() {
        // Environment status card
        renderStatusCard();

        // Search box
        mContentContainer.addView(makeSearchBox("搜索快捷键名称或 action...", mTriggerSearch, text -> {
            mTriggerSearch = text;
            renderTriggersListOnly();
        }));

        LinearLayout listHolder = new LinearLayout(this);
        listHolder.setOrientation(LinearLayout.VERTICAL);
        listHolder.setTag("triggers_list");
        mContentContainer.addView(listHolder);
        renderTriggersListOnly();
    }

    private void renderTriggersListOnly() {
        LinearLayout holder = mContentContainer.findViewWithTag("triggers_list");
        if (holder == null) return;
        holder.removeAllViews();

        List<ScriptItem> scripts = ScriptStore.getAll(this);
        String q = mTriggerSearch.trim().toLowerCase(Locale.ROOT);

        for (Map.Entry<String, String> entry : ShortcutTriggers.all().entrySet()) {
            final String action = entry.getKey();
            final String label = entry.getValue();
            if (!q.isEmpty() && !label.toLowerCase(Locale.ROOT).contains(q)
                    && !action.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            final String bound = getCurrentBinding(action);
            final TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, action);

            LinearLayout card = makeGlassCard();
            card.setOnClickListener(v -> showTriggerConfigDialog(action, label, bound, rule, scripts));

            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView nameView = new TextView(this);
            nameView.setText(label);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setTextColor(ThemeManager.textPrimary(mLight));
            topRow.addView(nameView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView badge = new TextView(this);
            if (TriggerRuleStore.SPECIAL_MULTI_MENU.equals(bound)) {
                badge.setText("快捷菜单 (" + rule.menuScriptIds.size() + ")");
                badge.setTextColor(0xFFFFFFFF);
                badge.setBackground(glassPillDrawable(0xAA8B5CF6, 0xFFC4B5FD));
            } else if (!TextUtils.isEmpty(bound) && !"none".equalsIgnoreCase(bound)) {
                ScriptItem matched = ScriptStore.findById(this, bound);
                badge.setText(matched != null ? matched.name : bound);
                badge.setTextColor(0xFFFFFFFF);
                badge.setBackground(glassPillDrawable(0xBB3B82F6, 0xFF93C5FD));
            } else {
                badge.setText("系统默认");
                badge.setTextColor(ThemeManager.textSecondary(mLight));
                badge.setBackground(glassPillDrawable(mLight ? 0x220F172A : 0x22FFFFFF, ThemeManager.divider(mLight)));
            }
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            badge.setPadding(dp(11), dp(4), dp(11), dp(4));
            topRow.addView(badge);
            card.addView(topRow);

            StringBuilder meta = new StringBuilder(action);
            if (!rule.allowOnLockscreen) meta.append("  ·  锁屏禁用");
            if (!rule.appOverrides.isEmpty()) meta.append("  ·  ").append(rule.appOverrides.size()).append("个App规则");
            if (rule.blacklist != null && !rule.blacklist.isEmpty()) meta.append("  ·  ").append(rule.blacklist.size()).append("个黑名单");
            TextView keyView = new TextView(this);
            keyView.setText(meta.toString());
            keyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            keyView.setTypeface(Typeface.MONOSPACE);
            keyView.setTextColor(ThemeManager.textMuted(mLight));
            keyView.setPadding(0, dp(5), 0, 0);
            card.addView(keyView);

            holder.addView(card);
        }
    }

    private void renderStatusCard() {
        LinearLayout card = makeGlassCard();
        TextView h = new TextView(this);
        h.setText("环境状态检测");
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setTextColor(ThemeManager.textPrimary(mLight));
        h.setPadding(0, 0, 0, dp(8));
        card.addView(h);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        boolean rootOk = Boolean.TRUE.equals(mRootGranted);
        final boolean noRestrictOk = isInMiuiNoRestrictList();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        boolean notifOk = nm != null && nm.areNotificationsEnabled();
        boolean hookSeen = ScriptStore.getLastHookTimestamp(this) > 0;

        row.addView(makeStatusChip(mRootGranted == null ? "Root..." : (rootOk ? "Root ✓" : "Root ✕"),
                rootOk ? COLOR_SUCCESS : COLOR_DANGER, v -> checkRootAsync()), chipParams());
        row.addView(makeStatusChip(noRestrictOk ? "后台 ✓" : "省电限制",
                noRestrictOk ? COLOR_SUCCESS : COLOR_WARN, v -> {
                    if (isInMiuiNoRestrictList()) {
                        Toast.makeText(this, "已加入 HyperOS 省电「无限制」列表", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    boolean ok = addToMiuiNoRestrictList();
                    if (ok) {
                        Toast.makeText(this, "已加入 HyperOS 省电「无限制」列表", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "加入失败（需要 Root），请在系统「应用信息 → 省电策略」设为无限制", Toast.LENGTH_LONG).show();
                        try {
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Throwable ignored) {
                        }
                    }
                    renderCurrentTab();
                }), chipParams());
        row.addView(makeStatusChip(notifOk ? "通知 ✓" : "通知 ✕",
                notifOk ? COLOR_SUCCESS : COLOR_WARN, v -> {
                    try {
                        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                        startActivity(i);
                    } catch (Throwable ignored) {
                    }
                }), chipParams());
        row.addView(makeStatusChip(hookSeen ? "Hook ✓" : "待触发",
                hookSeen ? COLOR_SUCCESS : COLOR_ACCENT, v ->
                        Toast.makeText(this, hookSeen ? "已收到来自 system_server 的触发回调" : "触发任意已绑定快捷键后会自动标记为 ✓", Toast.LENGTH_SHORT).show()),
                chipParams());

        card.addView(row);
        mContentContainer.addView(card);
    }

    private TextView makeStatusChip(String text, int color, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(color);
        tv.setPadding(dp(6), dp(6), dp(6), dp(6));
        tv.setBackground(glassPillDrawable((color & 0x00FFFFFF) | 0x22000000, (color & 0x00FFFFFF) | 0x66000000));
        tv.setOnClickListener(onClick);
        return tv;
    }

    private LinearLayout.LayoutParams chipParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(0, 0, dp(5), 0);
        return lp;
    }

    private String getCurrentBinding(String action) {
        String override = Settings.System.getString(
                getContentResolver(),
                ShortcutTriggers.OVERRIDE_KEY_PREFIX + action
        );
        if (!TextUtils.isEmpty(override) && !"none".equalsIgnoreCase(override)) {
            return override;
        }
        String nativeVal = Settings.System.getString(getContentResolver(), action);
        if (nativeVal != null && (nativeVal.startsWith(ShortcutTriggers.CUSTOM_PREFIX) || nativeVal.startsWith("shortcutx:"))) {
            return nativeVal;
        }
        return null;
    }

    private void showTriggerConfigDialog(
            final String action,
            final String label,
            final String currentBound,
            final TriggerRuleStore.Rule rule,
            final List<ScriptItem> scripts
    ) {
        String[] actions = {
                "绑定默认脚本",
                "配置多合一快捷菜单 (" + rule.menuScriptIds.size() + "项)",
                "锁屏时允许触发: " + (rule.allowOnLockscreen ? "开启" : "关闭"),
                "前台 App 专属规则 (" + rule.appOverrides.size() + "条)",
                "黑名单（在这些 App/Activity 不触发） (" + (rule.blacklist == null ? 0 : rule.blacklist.size()) + "条)",
                "恢复系统默认（取消拦截）"
        };
        new AlertDialog.Builder(this)
                .setTitle(label + " (" + action + ")")
                .setItems(actions, (d, which) -> {
                    if (which == 0) showBindScriptDialog(action, label, currentBound, rule, scripts);
                    else if (which == 1) showMultiMenuDialog(action, label, rule, scripts);
                    else if (which == 2) {
                        rule.allowOnLockscreen = !rule.allowOnLockscreen;
                        TriggerRuleStore.save(this, action, rule);
                        Toast.makeText(this, "锁屏触发已" + (rule.allowOnLockscreen ? "开启" : "关闭"), Toast.LENGTH_SHORT).show();
                        renderCurrentTab();
                    } else if (which == 3) showAppOverridesDialog(action, label, rule, scripts);
                    else if (which == 4) showTriggerBlacklistDialog(action, label, rule);
                    else {
                        rule.defaultScriptId = "";
                        TriggerRuleStore.save(this, action, rule);
                        mApi.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + action, null);
                        Toast.makeText(this, "已恢复系统默认", Toast.LENGTH_SHORT).show();
                        renderCurrentTab();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showBindScriptDialog(
            final String action, final String label, String currentBound,
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts
    ) {
        String[] options = new String[scripts.size()];
        int checked = -1;
        for (int i = 0; i < scripts.size(); i++) {
            options[i] = scripts.get(i).name;
            if (scripts.get(i).id.equals(currentBound)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择脚本: " + label)
                .setSingleChoiceItems(options, checked, (dialog, which) -> {
                    ScriptItem selected = scripts.get(which);
                    rule.defaultScriptId = selected.id;
                    TriggerRuleStore.save(this, action, rule);
                    mApi.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + action, selected.id);
                    Toast.makeText(this, "已绑定 → " + selected.name, Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                    renderCurrentTab();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showMultiMenuDialog(
            final String action, final String label,
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts
    ) {
        String[] names = new String[scripts.size()];
        final boolean[] checked = new boolean[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) {
            names[i] = scripts.get(i).name;
            checked[i] = rule.menuScriptIds.contains(scripts.get(i).id);
        }
        new AlertDialog.Builder(this)
                .setTitle("多合一快捷菜单: " + label)
                .setMultiChoiceItems(names, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("保存并启用菜单", (d, w) -> {
                    rule.menuScriptIds.clear();
                    for (int i = 0; i < scripts.size(); i++) {
                        if (checked[i]) rule.menuScriptIds.add(scripts.get(i).id);
                    }
                    rule.defaultScriptId = TriggerRuleStore.SPECIAL_MULTI_MENU;
                    TriggerRuleStore.save(this, action, rule);
                    mApi.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + action, TriggerRuleStore.SPECIAL_MULTI_MENU);
                    Toast.makeText(this, "已启用快捷菜单 (" + rule.menuScriptIds.size() + "项)", Toast.LENGTH_SHORT).show();
                    renderCurrentTab();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showTriggerBlacklistDialog(
            final String action, final String label, final TriggerRuleStore.Rule rule
    ) {
        final List<String> bl = rule.blacklist == null ? new ArrayList<>() : new ArrayList<>(rule.blacklist);
        String[] options = new String[bl.size() + 2];
        options[0] = "＋ 选择 App / Activity 加入黑名单";
        options[1] = "＋ 手动输入 包名 或 包名/Activity";
        for (int i = 0; i < bl.size(); i++) {
            options[i + 2] = bl.get(i) + "（点击移除）";
        }
        new AlertDialog.Builder(this)
                .setTitle("快捷键黑名单: " + label)
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        mPendingTriggerBlacklistAction = action;
                        startActivityForResult(new Intent(this, AppPickerActivity.class), REQ_PICK_TRIGGER_BLACKLIST);
                    } else if (which == 1) {
                        final EditText input = new EditText(this);
                        input.setHint("如 com.tencent.mm 或 com.tencent.mm/.ui.LauncherUI");
                        new AlertDialog.Builder(this)
                                .setTitle("添加快捷键黑名单")
                                .setView(input)
                                .setPositiveButton("添加", (d2, w2) -> {
                                    String key = input.getText().toString().trim();
                                    if (!key.isEmpty()) addTriggerBlacklistEntry(action, key);
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    } else {
                        String removed = bl.remove(which - 2);
                        rule.blacklist = bl;
                        TriggerRuleStore.save(this, action, rule);
                        Toast.makeText(this, "已移出黑名单: " + removed, Toast.LENGTH_SHORT).show();
                        renderCurrentTab();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void addTriggerBlacklistEntry(String action, String entry) {
        TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, action);
        if (rule.blacklist == null) rule.blacklist = new ArrayList<>();
        String clean = entry.trim();
        if (!clean.isEmpty() && !rule.blacklist.contains(clean)) {
            rule.blacklist.add(clean);
            TriggerRuleStore.save(this, action, rule);
            Toast.makeText(this, "已加入黑名单: " + clean, Toast.LENGTH_SHORT).show();
        }
        renderCurrentTab();
    }

    private void showAppOverridesDialog(
            final String action, final String label,
            final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts
    ) {
        List<String> keys = new ArrayList<>(rule.appOverrides.keySet());
        String[] items = new String[keys.size() + 3];
        items[0] = "＋ 选择已安装 App";
        items[1] = "＋ 手动输入 包名 或 包名/Activity";
        items[2] = "＋ 悬浮窗捕获其他 App 的 Activity";
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            ScriptItem s = ScriptStore.findById(this, rule.appOverrides.get(key));
            String tag = key.contains("/") ? "[Activity] " : "[App] ";
            items[i + 3] = tag + key + " → " + (s != null ? s.name : rule.appOverrides.get(key)) + "（点击删除）";
        }
        new AlertDialog.Builder(this)
                .setTitle("前台 App / Activity 规则: " + label)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        showPickInstalledAppForRule(action, rule, scripts);
                    } else if (which == 1) {
                        showManualTargetRuleDialog(action, rule, scripts, "");
                    } else if (which == 2) {
                        startActivityCaptureOverlay(action);
                    } else {
                        String key = keys.get(which - 3);
                        rule.appOverrides.remove(key);
                        TriggerRuleStore.save(this, action, rule);
                        Toast.makeText(this, "已删除规则: " + key, Toast.LENGTH_SHORT).show();
                        renderCurrentTab();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void startActivityCaptureOverlay(final String action) {
        if (!Settings.canDrawOverlays(this)) {
            Executors.newSingleThreadExecutor().execute(() -> {
                mApi.shell("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow");
                runOnUiThread(() -> {
                    if (Settings.canDrawOverlays(this)) {
                        launchCaptureService(action);
                    } else {
                        Toast.makeText(this, "请授予悬浮窗权限后再试", Toast.LENGTH_SHORT).show();
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Throwable ignored) {
                        }
                    }
                });
            });
        } else {
            launchCaptureService(action);
        }
    }

    private void launchCaptureService(String action) {
        Intent svc = new Intent(this, ActivityCaptureService.class);
        svc.putExtra(ActivityCaptureService.EXTRA_TRIGGER_ACTION, action);
        startService(svc);
        Toast.makeText(this, "请切换到目标页面，点击悬浮窗「捕获当前页面」", Toast.LENGTH_SHORT).show();
        moveTaskToBack(true);
    }

    private String extractComponent(String raw) {
        if (raw == null) return "";
        Matcher m = Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+/[a-zA-Z0-9_.$]+)").matcher(raw);
        return m.find() ? m.group(1) : "";
    }

    private void showPickInstalledAppForRule(
            final String action, final TriggerRuleStore.Rule rule, final List<ScriptItem> scripts
    ) {
        mPendingRuleAction = action;
        startActivityForResult(new Intent(this, AppPickerActivity.class), REQ_PICK_APP);
    }

    private void showManualTargetRuleDialog(
            final String action, final TriggerRuleStore.Rule rule,
            final List<ScriptItem> scripts, String preset
    ) {
        final EditText input = new EditText(this);
        input.setHint("包名 或 包名/Activity，如 com.tencent.mm/.ui.LauncherUI");
        if (preset != null && !preset.isEmpty()) {
            input.setText(preset);
            input.setSelection(preset.length());
        }
        new AlertDialog.Builder(this)
                .setTitle("指定包名或 Activity")
                .setView(input)
                .setPositiveButton("下一步选脚本", (d, w) -> {
                    String key = input.getText().toString().trim();
                    if (!key.isEmpty()) {
                        pickScriptForTarget(action, rule, scripts, key);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickScriptForTarget(
            final String action, final TriggerRuleStore.Rule rule,
            final List<ScriptItem> scripts, final String targetKey
    ) {
        String[] sNames = new String[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) sNames[i] = scripts.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("在 [" + targetKey + "] 中执行")
                .setItems(sNames, (d, si) -> {
                    rule.appOverrides.put(targetKey, scripts.get(si).id);
                    TriggerRuleStore.save(this, action, rule);
                    Toast.makeText(this, "已添加规则: " + targetKey, Toast.LENGTH_SHORT).show();
                    renderCurrentTab();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // =========================================================================
    // TAB 1: Scripts + URL Import + Templates + Backup/Restore + Reverse Bindings
    // =========================================================================

    private void renderScriptsTab() {
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setPadding(0, 0, 0, dp(8));

        Button newBtn = makeGlassActionButton("＋ 新建", 0xAA3B82F6, 0xFF93C5FD, 0xFFFFFFFF);
        newBtn.setOnClickListener(v -> showScriptEditor(null));
        row1.addView(newBtn, rowBtnParams(0, dp(4)));

        Button aiBtn = makeGlassActionButton("✦ AI 生成", 0xAA8B5CF6, 0xFFC4B5FD, 0xFFFFFFFF);
        aiBtn.setOnClickListener(v -> showAiGenerateDialog());
        row1.addView(aiBtn, rowBtnParams(dp(4), dp(4)));

        Button importBtn = makeGlassActionButton("导入 .js", 0x33FFFFFF, 0x55FFFFFF, ThemeManager.textPrimary(mLight));
        importBtn.setOnClickListener(v -> openImportPicker(REQ_IMPORT_JS));
        row1.addView(importBtn, rowBtnParams(dp(4), 0));
        mContentContainer.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, 0, 0, dp(10));

        Button urlBtn = makeSmallGlassButton("URL 导入", ThemeManager.textPrimary(mLight), 0x2AFFFFFF, ThemeManager.cardStroke(mLight));
        urlBtn.setOnClickListener(v -> showUrlImportDialog());
        row2.addView(urlBtn, smallBtnParams());

        Button tplBtn = makeSmallGlassButton("模板库", ThemeManager.textPrimary(mLight), 0x2AFFFFFF, ThemeManager.cardStroke(mLight));
        tplBtn.setOnClickListener(v -> showTemplatesDialog());
        row2.addView(tplBtn, smallBtnParams());

        Button expBackup = makeSmallGlassButton("导出备份", ThemeManager.textPrimary(mLight), 0x2AFFFFFF, ThemeManager.cardStroke(mLight));
        expBackup.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            i.putExtra(Intent.EXTRA_TITLE, "shortcutx_backup.json");
            startActivityForResult(i, REQ_EXPORT_BACKUP);
        });
        row2.addView(expBackup, smallBtnParams());

        Button impBackup = makeSmallGlassButton("恢复备份", ThemeManager.textPrimary(mLight), 0x2AFFFFFF, ThemeManager.cardStroke(mLight));
        impBackup.setOnClickListener(v -> openImportPicker(REQ_IMPORT_BACKUP));
        row2.addView(impBackup, smallBtnParams());
        mContentContainer.addView(row2);

        mContentContainer.addView(makeSearchBox("搜索脚本名称或描述...", mScriptSearch, text -> {
            mScriptSearch = text;
            renderScriptsListOnly();
        }));

        LinearLayout listHolder = new LinearLayout(this);
        listHolder.setOrientation(LinearLayout.VERTICAL);
        listHolder.setTag("scripts_list");
        mContentContainer.addView(listHolder);
        renderScriptsListOnly();
    }

    private void renderScriptsListOnly() {
        LinearLayout holder = mContentContainer.findViewWithTag("scripts_list");
        if (holder == null) return;
        holder.removeAllViews();

        // Build reverse binding map: scriptId -> list of trigger labels
        Map<String, List<String>> reverseBindings = new HashMap<>();
        for (Map.Entry<String, String> e : ShortcutTriggers.all().entrySet()) {
            String bound = getCurrentBinding(e.getKey());
            if (!TextUtils.isEmpty(bound)) {
                reverseBindings.computeIfAbsent(bound, k -> new ArrayList<>()).add(e.getValue());
            }
        }

        String q = mScriptSearch.trim().toLowerCase(Locale.ROOT);
        for (final ScriptItem item : ScriptStore.getAll(this)) {
            if (!q.isEmpty()
                    && !item.name.toLowerCase(Locale.ROOT).contains(q)
                    && !item.description.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            LinearLayout card = makeGlassCard();

            LinearLayout header = new LinearLayout(this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            TextView nameView = new TextView(this);
            nameView.setText(item.name);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setTextColor(ThemeManager.textPrimary(mLight));
            header.addView(nameView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView idBadge = new TextView(this);
            idBadge.setText(item.builtIn ? "内置" : (item.sourceUrl.isEmpty() ? "自定义" : "远程"));
            idBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            int bc = item.builtIn ? COLOR_SUCCESS : COLOR_ACCENT;
            idBadge.setTextColor(bc);
            idBadge.setBackground(glassPillDrawable((bc & 0x00FFFFFF) | 0x22000000, (bc & 0x00FFFFFF) | 0x66000000));
            idBadge.setPadding(dp(9), dp(3), dp(9), dp(3));
            header.addView(idBadge);
            card.addView(header);

            List<String> boundTo = reverseBindings.get(item.id);
            if (boundTo != null && !boundTo.isEmpty()) {
                TextView boundView = new TextView(this);
                boundView.setText("已绑定: " + TextUtils.join(" / ", boundTo));
                boundView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                boundView.setTextColor(COLOR_ACCENT);
                boundView.setPadding(0, dp(3), 0, 0);
                card.addView(boundView);
            }

            if (!TextUtils.isEmpty(item.description)) {
                TextView descView = new TextView(this);
                descView.setText(item.description);
                descView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                descView.setTextColor(ThemeManager.textSecondary(mLight));
                descView.setPadding(0, dp(4), 0, dp(8));
                card.addView(descView);
            }

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setPadding(0, dp(4), 0, 0);

            Button testBtn = makeSmallGlassButton("测试", COLOR_SUCCESS, 0x2210B981, 0x5510B981);
            testBtn.setOnClickListener(v -> {
                Toast.makeText(this, "正在运行: " + item.name, Toast.LENGTH_SHORT).show();
                ScriptEngine.executeAsync(this, "manual_test", item.id);
            });
            btnRow.addView(testBtn, smallBtnParams());

            Button editBtn = makeSmallGlassButton("编辑", ThemeManager.textPrimary(mLight), 0x26FFFFFF, ThemeManager.cardStroke(mLight));
            editBtn.setOnClickListener(v -> showScriptEditor(item));
            btnRow.addView(editBtn, smallBtnParams());

            if (!item.sourceUrl.isEmpty()) {
                Button updBtn = makeSmallGlassButton("更新", COLOR_ACCENT, 0x223B82F6, 0x553B82F6);
                updBtn.setOnClickListener(v -> fetchAndSaveFromUrl(item.sourceUrl, item.id));
                btnRow.addView(updBtn, smallBtnParams());
            }

            if (!item.builtIn) {
                Button delBtn = makeSmallGlassButton("删除", COLOR_DANGER, 0x22EF4444, 0x55EF4444);
                delBtn.setOnClickListener(v -> {
                    int cleared = ScriptStore.delete(this, item.id);
                    Toast.makeText(this, cleared > 0
                            ? "已删除 " + item.name + "，并清空 " + cleared + " 项相关设置"
                            : "已删除 " + item.name, Toast.LENGTH_SHORT).show();
                    renderCurrentTab();
                });
                btnRow.addView(delBtn, smallBtnParams());
            }
            card.addView(btnRow);
            holder.addView(card);
        }
    }

    private void showAiGenerateDialog() {
        if (AiConfigStore.getApiKey(this).isEmpty()) {
            Toast.makeText(this, "请先在「设置」中填入 API Key", Toast.LENGTH_LONG).show();
            switchTab(3);
            return;
        }
        startActivity(new Intent(this, AiGenerateActivity.class));
    }

    private void generateScriptWithAi(final String requirement) {
        Toast.makeText(this, "AI 正在生成脚本，请稍候...", Toast.LENGTH_SHORT).show();
        final String prompt =
                "你是 ShortcutX（Android/HyperOS Xposed + Mozilla Rhino ES6 引擎）的脚本生成助手。\n"
                + "请严格按以下要求只输出 JavaScript 代码，不要输出任何额外解释：\n"
                + "1. 顶部写注释：\n// @name 简短中文名\n// @description 一句话说明\n"
                + "2. 必须定义入口函数 function main(ctx) { ... }，ctx 包含 triggerAction, functionId, isScreenLocked, foregroundApp；当通过系统分享面板触发（triggerAction == 'share'）时还有 sharedText（分享文本）、sharedMime（MIME）、sharedFiles（本地文件路径数组）。\n"
                + "3. 可拆分辅助函数，代码简洁可靠。\n"
                + "4. 完整可用全局对象 api 的所有方法清单（签名 : 说明）：\n"
                + JsEditorLanguage.buildAiApiDocs()
                + "5. 不要使用 async/await、可选链 ?.、空值合并 ??、console.log、setTimeout。\n"
                + "6. 不要使用 api.frida* 系列 API（Frida 注入需要其他 App 的源码与类结构，无法在 App 内生成）。\n"
                + "7. api.* 返回值已是原生 JS 类型（字符串就是 string，可直接 trim/replace/JSON.parse）；"
                + "不要把字符串再 JSON.stringify（会变成带引号转义的字符串字面量）。"
                + "解析大模型/接口返回的文本前先 String(x).trim() 并去掉 ``` 代码块标记。\n\n"
                + "用户需求：\n" + requirement;

        Executors.newSingleThreadExecutor().execute(() -> {
            String raw = mApi.openAiChat(prompt, "");
            runOnUiThread(() -> {
                if (raw == null || raw.trim().isEmpty() || raw.startsWith("请先")
                        || raw.startsWith(ScriptApi.AI_ERROR_PREFIX)) {
                    Toast.makeText(this, raw == null || raw.isEmpty() ? "AI 生成失败，请检查设置与网络" : raw, Toast.LENGTH_LONG).show();
                    return;
                }
                String code = stripCodeFences(raw);
                String[] meta = ScriptStore.parseHeaderMeta(code, "AI 生成脚本");
                String id = ScriptStore.newGeneratedId();
                ScriptStore.upsert(this, new ScriptItem(id, meta[0], meta[1], code, false));
                Toast.makeText(this, "已生成: " + meta[0], Toast.LENGTH_SHORT).show();
                Intent i = new Intent(this, ScriptEditorActivity.class);
                i.putExtra(ScriptEditorActivity.EXTRA_SCRIPT_ID, id);
                startActivity(i);
            });
        });
    }

    private String stripCodeFences(String text) {
        String s = text.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) {
                s = s.substring(firstNl + 1);
            }
            int lastFence = s.lastIndexOf("```");
            if (lastFence >= 0) {
                s = s.substring(0, lastFence);
            }
        }
        return s.trim() + "\n";
    }

    private void showTemplatesDialog() {
        List<ScriptItem> tpls = ScriptStore.getTemplates();
        String[] names = new String[tpls.size()];
        for (int i = 0; i < tpls.size(); i++) {
            names[i] = tpls.get(i).name + " — " + tpls.get(i).description;
        }
        new AlertDialog.Builder(this)
                .setTitle("从模板创建脚本")
                .setItems(names, (d, which) -> {
                    ScriptItem t = tpls.get(which);
                    String id = ScriptStore.newGeneratedId();
                    ScriptStore.upsert(this, new ScriptItem(id, t.name, t.description, t.code, false));
                    Toast.makeText(this, "已添加模板: " + t.name, Toast.LENGTH_SHORT).show();
                    renderCurrentTab();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showUrlImportDialog() {
        final EditText input = new EditText(this);
        input.setHint("粘贴 GitHub / Gist / Raw .js 链接");
        new AlertDialog.Builder(this)
                .setTitle("从 URL 导入脚本")
                .setView(input)
                .setPositiveButton("下载导入", (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (!url.isEmpty()) {
                        fetchAndSaveFromUrl(url, null);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void fetchAndSaveFromUrl(final String rawUrl, final String existingId) {
        final String url = ScriptStore.normalizeRemoteUrl(rawUrl);
        Toast.makeText(this, "正在拉取远程脚本...", Toast.LENGTH_SHORT).show();
        Executors.newSingleThreadExecutor().execute(() -> {
            String code = mApi.httpGet(url);
            runOnUiThread(() -> {
                if (code == null || code.trim().isEmpty()) {
                    Toast.makeText(this, "下载失败或内容为空", Toast.LENGTH_LONG).show();
                    return;
                }
                String[] meta = ScriptStore.parseHeaderMeta(code, "远程脚本");
                String id = existingId != null ? existingId : ScriptStore.newGeneratedId();
                ScriptStore.upsert(this, new ScriptItem(id, meta[0], meta[1], code, false, url));
                Toast.makeText(this, (existingId != null ? "更新成功: " : "导入成功: ") + meta[0], Toast.LENGTH_SHORT).show();
                renderCurrentTab();
            });
        });
    }

    private void showScriptEditor(final ScriptItem existing) {
        Intent intent = new Intent(this, ScriptEditorActivity.class);
        if (existing != null) intent.putExtra(ScriptEditorActivity.EXTRA_SCRIPT_ID, existing.id);
        startActivity(intent);
    }

    private void openImportPicker(int reqCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, reqCode);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_PICK_APP) {
            String key = data.getStringExtra(AppPickerActivity.EXTRA_RESULT_KEY);
            if (key != null && !key.isEmpty() && mPendingRuleAction != null) {
                TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, mPendingRuleAction);
                pickScriptForTarget(mPendingRuleAction, rule, ScriptStore.getAll(this), key);
            }
            return;
        }
        if (requestCode == REQ_PICK_TRIGGER_BLACKLIST) {
            String key = data.getStringExtra(AppPickerActivity.EXTRA_RESULT_KEY);
            if (key != null && !key.isEmpty() && mPendingTriggerBlacklistAction != null) {
                addTriggerBlacklistEntry(mPendingTriggerBlacklistAction, key);
            }
            return;
        }
        if (data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_IMPORT_JS) {
            importScriptFromUri(uri);
        } else if (requestCode == REQ_EXPORT_BACKUP) {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os != null) {
                    os.write(ScriptStore.exportBackupJson(this).getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "备份导出成功", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Toast.makeText(this, "备份导出失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            String json = readUriText(uri);
            if (json != null) {
                int n = ScriptStore.importBackupJson(this, json, mApi);
                Toast.makeText(this, "已恢复 " + n + " 个脚本与规则", Toast.LENGTH_SHORT).show();
                renderCurrentTab();
            }
        }
    }

    private void importScriptFromUri(Uri uri) {
        String code = readUriText(uri);
        if (code == null) return;
        String fileName = uri.getLastPathSegment();
        if (fileName == null) fileName = "imported";
        if (fileName.contains("/")) fileName = fileName.substring(fileName.lastIndexOf('/') + 1);
        String baseName = fileName.replaceAll("\\.js$", "");
        String[] meta = ScriptStore.parseHeaderMeta(code, baseName);
        ScriptStore.upsert(this, new ScriptItem(ScriptStore.newGeneratedId(), meta[0], meta[1], code, false));
        Toast.makeText(this, "导入成功: " + meta[0], Toast.LENGTH_SHORT).show();
        renderCurrentTab();
    }

    private String readUriText(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri);
             BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable t) {
            Toast.makeText(this, "读取失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return null;
        }
    }

    // =========================================================================
    // TAB 2: Logs (Tap error line to jump directly into ScriptEditorActivity!)
    // =========================================================================

    private void renderLogsTab() {
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setPadding(0, 0, 0, dp(12));

        final List<String> logs = ScriptStore.getLogs(this);

        Button refreshBtn = makeGlassActionButton("刷新", 0xAA3B82F6, 0xFF93C5FD, 0xFFFFFFFF);
        refreshBtn.setOnClickListener(v -> renderCurrentTab());
        topRow.addView(refreshBtn, rowBtnParams(0, dp(4)));

        Button copyAllBtn = makeGlassActionButton("复制全部", 0x2610B981, 0x6610B981, COLOR_SUCCESS);
        copyAllBtn.setEnabled(!logs.isEmpty());
        copyAllBtn.setAlpha(logs.isEmpty() ? 0.5f : 1f);
        copyAllBtn.setOnClickListener(v -> {
            if (logs.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (String line : logs) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            copyToClipboard("ShortcutX 日志", sb.toString());
            Toast.makeText(this, "已复制全部 " + logs.size() + " 条日志", Toast.LENGTH_SHORT).show();
        });
        topRow.addView(copyAllBtn, rowBtnParams(dp(4), dp(4)));

        Button clearBtn = makeGlassActionButton("清空日志", 0x26FFFFFF, ThemeManager.cardStroke(mLight), ThemeManager.textPrimary(mLight));
        clearBtn.setOnClickListener(v -> {
            ScriptStore.clearLogs(this);
            renderCurrentTab();
        });
        topRow.addView(clearBtn, rowBtnParams(dp(4), 0));
        mContentContainer.addView(topRow);

        if (logs.isEmpty()) {
            LinearLayout card = makeGlassCard();
            TextView tv = new TextView(this);
            tv.setText("暂无运行日志。");
            tv.setTextColor(ThemeManager.textMuted(mLight));
            card.addView(tv);
            mContentContainer.addView(card);
            return;
        }

        for (final String line : logs) {
            LinearLayout card = makeGlassCard();
            card.setPadding(dp(12), dp(9), dp(6), dp(9));
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);

            TextView tv = new TextView(this);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            boolean isErr = line.contains("异常") || line.contains("error");
            tv.setTextColor(isErr ? COLOR_DANGER : ThemeManager.textPrimary(mLight));
            tv.setText(line);
            card.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button copyOneBtn = makeSmallGlassButton("复制", ThemeManager.textSecondary(mLight),
                    0x20000000, ThemeManager.cardStroke(mLight));
            copyOneBtn.setMinWidth(dp(48));
            copyOneBtn.setMinimumWidth(dp(48));
            copyOneBtn.setOnClickListener(v -> {
                copyToClipboard("ShortcutX 日志", line);
                Toast.makeText(this, "已复制该条日志", Toast.LENGTH_SHORT).show();
            });
            LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            copyLp.setMargins(dp(6), 0, dp(2), 0);
            card.addView(copyOneBtn, copyLp);

            Matcher m = LOG_ERROR_PATTERN.matcher(line);
            if (m.find()) {
                final String scriptId = m.group(1);
                final int errLine = Integer.parseInt(m.group(2));
                card.setOnClickListener(v -> {
                    Intent i = new Intent(this, ScriptEditorActivity.class);
                    i.putExtra(ScriptEditorActivity.EXTRA_SCRIPT_ID, scriptId);
                    i.putExtra(ScriptEditorActivity.EXTRA_ERROR_LINE, errLine);
                    startActivity(i);
                });
            }
            mContentContainer.addView(card);
        }
    }

    private static final String MIUI_NO_RESTRICT_KEY = "MILLET_NO_RESTRICT_APP";

    private String readMiuiNoRestrictRaw() {
        try {
            String v = Settings.System.getString(getContentResolver(), MIUI_NO_RESTRICT_KEY);
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    private boolean isInMiuiNoRestrictList() {
        String raw = readMiuiNoRestrictRaw();
        for (String part : raw.split(",")) {
            if (part.trim().equals(getPackageName())) return true;
        }
        return false;
    }

    /** Appends this package to HyperOS's Greezer no-restrict list (equivalent to 省电策略「无限制」). */
    private boolean addToMiuiNoRestrictList() {
        if (isInMiuiNoRestrictList()) return true;
        String raw = readMiuiNoRestrictRaw().trim();
        String updated = raw.isEmpty() ? getPackageName() : raw + ", " + getPackageName();
        try {
            Process p = new ProcessBuilder("su", "-c",
                    "settings put system " + MIUI_NO_RESTRICT_KEY + " '" + updated.replace("'", "'\\''") + "'")
                    .redirectErrorStream(true).start();
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) out.append(line);
            br.close();
            int code = p.waitFor();
            if (code == 0) return true;
            Toast.makeText(this, "settings 写入失败: " + out, Toast.LENGTH_LONG).show();
            return false;
        } catch (Throwable t) {
            Toast.makeText(this, "执行失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void copyToClipboard(String label, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text == null ? "" : text));
            }
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    // =========================================================================
    // TAB 3: Settings (AI Configuration, Appearance & About)
    // =========================================================================

    private void renderSettingsTab() {
        // 1. AI Configuration Card
        LinearLayout aiCard = makeGlassCard();

        TextView aiTitle = new TextView(this);
        aiTitle.setText("AI 模型配置（OpenAI 兼容接口）");
        aiTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        aiTitle.setTypeface(Typeface.DEFAULT_BOLD);
        aiTitle.setTextColor(ThemeManager.textPrimary(mLight));
        aiCard.addView(aiTitle);

        TextView aiDesc = new TextView(this);
        aiDesc.setText("配置后，任意 JS 脚本可直接调用 api.openAiChat(prompt, imagePath?)。支持 OpenAI、DeepSeek、Gemini 兼容端点、SiliconFlow、OneAPI 等。");
        aiDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        aiDesc.setTextColor(ThemeManager.textSecondary(mLight));
        aiDesc.setPadding(0, dp(4), 0, dp(12));
        aiCard.addView(aiDesc);

        final EditText urlInput = makeSettingsInput("接口 URL",
                AiConfigStore.DEFAULT_URL,
                AiConfigStore.getUrl(this),
                false);
        aiCard.addView(makeFieldLabel("API URL"));
        aiCard.addView(urlInput);

        final EditText keyInput = makeSettingsInput("API Key",
                "sk-...",
                AiConfigStore.getApiKey(this),
                true);
        aiCard.addView(makeFieldLabel("API Key"));
        aiCard.addView(keyInput);

        final EditText modelInput = makeSettingsInput("模型名称",
                "gpt-4o-mini / deepseek-chat / gemini-2.5-flash",
                AiConfigStore.getModel(this),
                false);
        aiCard.addView(makeFieldLabel("Model"));
        aiCard.addView(modelInput);

        final EditText timeoutInput = makeSettingsInput("AI 超时（秒）",
                "10 - 600，默认 " + AiConfigStore.DEFAULT_TIMEOUT_SEC,
                String.valueOf(AiConfigStore.getTimeoutSec(this)),
                false);
        timeoutInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        aiCard.addView(makeFieldLabel("AI 超时时间（秒；连接超时固定 15 秒）"));
        aiCard.addView(timeoutInput);

        final EditText sysInput = makeSettingsInput("系统提示词（可选）",
                "例如：你是一个精简高效的手机助手，请用中文简短回答。",
                AiConfigStore.getSystemPrompt(this),
                false);
        sysInput.setSingleLine(false);
        sysInput.setMinLines(2);
        aiCard.addView(makeFieldLabel("System Prompt"));
        aiCard.addView(sysInput);

        final TextView testStatus = new TextView(this);
        testStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        testStatus.setTextColor(ThemeManager.textMuted(mLight));
        testStatus.setPadding(0, dp(4), 0, dp(8));
        aiCard.addView(testStatus);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button saveBtn = makeGlassActionButton("保存配置", 0xAA3B82F6, 0xFF93C5FD, 0xFFFFFFFF);
        saveBtn.setOnClickListener(v -> {
            AiConfigStore.save(this,
                    urlInput.getText().toString(),
                    keyInput.getText().toString(),
                    modelInput.getText().toString(),
                    sysInput.getText().toString());
            try {
                AiConfigStore.setTimeoutSec(this, Integer.parseInt(timeoutInput.getText().toString().trim()));
            } catch (Throwable ignored) {
            }
            timeoutInput.setText(String.valueOf(AiConfigStore.getTimeoutSec(this)));
            Toast.makeText(this, "AI 配置已保存", Toast.LENGTH_SHORT).show();
            testStatus.setText("✓ 已保存配置（脚本不可读取此 Key）");
            testStatus.setTextColor(COLOR_SUCCESS);
        });
        btnRow.addView(saveBtn, rowBtnParams(0, dp(6)));

        Button testBtn = makeGlassActionButton("测试连通性", 0x2610B981, 0x6610B981, COLOR_SUCCESS);
        testBtn.setOnClickListener(v -> {
            AiConfigStore.save(this,
                    urlInput.getText().toString(),
                    keyInput.getText().toString(),
                    modelInput.getText().toString(),
                    sysInput.getText().toString());
            try {
                AiConfigStore.setTimeoutSec(this, Integer.parseInt(timeoutInput.getText().toString().trim()));
            } catch (Throwable ignored) {
            }
            testStatus.setText("正在请求模型...");
            testStatus.setTextColor(COLOR_WARN);
            final long t0 = System.currentTimeMillis();
            Executors.newSingleThreadExecutor().execute(() -> {
                final String resp = mApi.openAiChat("请只回复 OK", "");
                final long ms = System.currentTimeMillis() - t0;
                runOnUiThread(() -> {
                    if (resp != null && !resp.isEmpty() && !resp.startsWith("请先")
                            && !resp.startsWith(ScriptApi.AI_ERROR_PREFIX)) {
                        testStatus.setText("✓ 连通成功 (" + ms + " ms): " + resp.trim());
                        testStatus.setTextColor(COLOR_SUCCESS);
                    } else {
                        testStatus.setText("✕ 请求失败 (" + ms + " ms): " + (resp == null || resp.isEmpty() ? "请检查 URL/Key/网络/日志" : resp));
                        testStatus.setTextColor(COLOR_DANGER);
                    }
                });
            });
        });
        btnRow.addView(testBtn, rowBtnParams(dp(6), 0));
        aiCard.addView(btnRow);

        mContentContainer.addView(aiCard);

        // 2. Quick Presets Card
        LinearLayout presetCard = makeGlassCard();
        TextView pTitle = new TextView(this);
        pTitle.setText("常用接口预设（点击一键填入 URL 与模型）");
        pTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pTitle.setTypeface(Typeface.DEFAULT_BOLD);
        pTitle.setTextColor(ThemeManager.textPrimary(mLight));
        pTitle.setPadding(0, 0, 0, dp(8));
        presetCard.addView(pTitle);

        String[][] presets = {
                {"DeepSeek (V3)", "https://api.deepseek.com/chat/completions", "deepseek-chat"},
                {"DeepSeek (R1)", "https://api.deepseek.com/chat/completions", "deepseek-reasoner"},
                {"OpenAI", "https://api.openai.com/v1/chat/completions", "gpt-4o-mini"},
                {"Gemini (兼容)", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.5-flash"},
                {"SiliconFlow", "https://api.siliconflow.cn/v1/chat/completions", "Qwen/Qwen2.5-VL-72B-Instruct"}
        };
        LinearLayout pRow = new LinearLayout(this);
        pRow.setOrientation(LinearLayout.VERTICAL);
        for (final String[] p : presets) {
            TextView row = new TextView(this);
            row.setText(p[0] + "  ·  " + p[2]);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            row.setTextColor(ThemeManager.textPrimary(mLight));
            row.setPadding(dp(12), dp(9), dp(12), dp(9));
            row.setBackground(glassPillDrawable(mLight ? 0x55FFFFFF : 0x22FFFFFF, ThemeManager.cardStroke(mLight)));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, 0, 0, dp(6));
            row.setLayoutParams(rlp);
            row.setOnClickListener(v -> {
                urlInput.setText(p[1]);
                modelInput.setText(p[2]);
                Toast.makeText(this, "已填入 " + p[0] + " 预设，记得填写 API Key 并保存", Toast.LENGTH_SHORT).show();
            });
            pRow.addView(row);
        }
        presetCard.addView(pRow);
        mContentContainer.addView(presetCard);

        // 2.5 Frida 注入托管 Card
        LinearLayout fridaCard = makeGlassCard();
        TextView fTitle = new TextView(this);
        fTitle.setText("Frida 注入（调用其他 App 功能）");
        fTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        fTitle.setTypeface(Typeface.DEFAULT_BOLD);
        fTitle.setTextColor(ThemeManager.textPrimary(mLight));
        fridaCard.addView(fTitle);

        TextView fDesc = new TextView(this);
        fDesc.setText("基于 LSPosed 作用域：目标 App 进程内加载内置 libfrida-gadget.so 执行处理脚本，无需重打包或卸载。"
                + "在脚本中调用 api.fridaSetScript(包名, 脚本) 配置，api.fridaCall(包名, 函数名, 参数) 调用；"
                + "目标 App 需在 LSPosed 中勾选为 ShortcutX 的作用域。");
        fDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fDesc.setTextColor(ThemeManager.textSecondary(mLight));
        fDesc.setPadding(0, dp(4), 0, dp(8));
        fridaCard.addView(fDesc);

        Button fridaRefresh = makeSmallGlassButton("刷新状态", ThemeManager.textPrimary(mLight),
                mLight ? 0x55FFFFFF : 0x22FFFFFF, ThemeManager.cardStroke(mLight));
        fridaRefresh.setOnClickListener(v -> renderCurrentTab());
        LinearLayout fridaTopRow = new LinearLayout(this);
        fridaTopRow.setOrientation(LinearLayout.HORIZONTAL);
        fridaTopRow.setPadding(0, 0, 0, dp(6));
        fridaTopRow.addView(fridaRefresh, smallBtnParams());
        fridaCard.addView(fridaTopRow);

        org.json.JSONArray fridaApps = com.shortcutx.frida.FridaStore.listPackages(this);
        if (fridaApps.length() == 0) {
            TextView fEmpty = new TextView(this);
            fEmpty.setText("尚未配置注入脚本。可在脚本中使用 api.fridaSetScript(包名, 脚本)，或从模板「Frida 调用其他 App 功能」开始。");
            fEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            fEmpty.setTextColor(ThemeManager.textMuted(mLight));
            fridaCard.addView(fEmpty);
        } else {
            for (int i = 0; i < fridaApps.length(); i++) {
                try {
                    final String pkg = fridaApps.getJSONObject(i).getString("pkg");
                    long updatedAt = fridaApps.getJSONObject(i).optLong("updatedAt", 0);
                    boolean alive = FridaHub.isAlive(this, pkg);
                    String handlers = fridaApps.getJSONObject(i).optString("handlers", "");
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(4), dp(6), dp(4), dp(6));
                    TextView info = new TextView(this);
                    String appName = pkg;
                    try {
                        appName = String.valueOf(getPackageManager().getApplicationLabel(
                                getPackageManager().getApplicationInfo(pkg, 0)));
                    } catch (Throwable ignored) {
                    }
                    String timeStr = updatedAt > 0
                            ? new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(updatedAt))
                            : "";
                    info.setText(appName + "  (" + pkg + ")\n"
                            + (alive ? "● 运行中" : "○ 未运行") + " · 更新于 " + timeStr
                            + (handlers.isEmpty() ? "" : "\n处理函数: " + handlers));
                    info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    info.setTextColor(alive ? COLOR_SUCCESS : ThemeManager.textSecondary(mLight));
                    row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    Button removeBtn = makeSmallGlassButton("移除", COLOR_DANGER,
                            0x22EF4444, 0x55EF4444);
                    removeBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                            .setTitle("移除注入脚本")
                            .setMessage("确定删除 " + pkg + " 的注入脚本吗？（重启目标 App 后不再注入）")
                            .setPositiveButton("移除", (d, w) -> {
                                com.shortcutx.frida.FridaStore.removeScript(this, pkg);
                                renderCurrentTab();
                            })
                            .setNegativeButton("取消", null)
                            .show());
                    row.addView(removeBtn);
                    fridaCard.addView(row);
                } catch (Throwable ignored) {
                }
            }
        }
        mContentContainer.addView(fridaCard);

        // 2.6 开放 API（供 AI / 电脑端接入）Card
        LinearLayout apiCard = makeGlassCard();
        TextView apiTitle = new TextView(this);
        apiTitle.setText("开放 API（供 AI / 电脑端接入）");
        apiTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        apiTitle.setTypeface(Typeface.DEFAULT_BOLD);
        apiTitle.setTextColor(ThemeManager.textPrimary(mLight));
        apiCard.addView(apiTitle);

        boolean apiRunning = ApiServer.isRunning();
        TextView apiDesc = new TextView(this);
        apiDesc.setText("仅监听 127.0.0.1:" + ApiServer.PORT + " 的本机 HTTP JSON 接口，用于电脑端 AI 生成、保存、运行、调试脚本：\n"
                + "adb forward tcp:" + ApiServer.PORT + " tcp:" + ApiServer.PORT + "\n"
                + "curl http://127.0.0.1:" + ApiServer.PORT + "/api/ping\n"
                + "接口：/api/docs /api/templates /api/scripts /api/run /api/logs。AI 仅使用 App 内 Rhino api.*（不含 Frida）。\n"
                + "当前状态：" + (apiRunning ? "● 运行中" : "○ 已停止"));
        apiDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        apiDesc.setTextColor(apiRunning ? COLOR_SUCCESS : ThemeManager.textSecondary(mLight));
        apiDesc.setPadding(0, dp(4), 0, dp(8));
        apiCard.addView(apiDesc);

        final EditText tokenInput = makeSettingsInput("API Token", "留空表示不校验（仅本机 127.0.0.1 可访问）",
                ApiServer.getToken(this), false);
        apiCard.addView(makeFieldLabel("访问令牌（可选，请求头 X-ShortcutX-Token）"));
        apiCard.addView(tokenInput);

        LinearLayout apiBtnRow = new LinearLayout(this);
        apiBtnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button apiToggleBtn = makeGlassActionButton(apiRunning ? "停止 API 服务" : "启动 API 服务",
                apiRunning ? 0x22EF4444 : 0xAA3B82F6,
                apiRunning ? 0x55EF4444 : 0xFF93C5FD,
                apiRunning ? COLOR_DANGER : 0xFFFFFFFF);
        apiToggleBtn.setOnClickListener(v -> {
            ApiServer.setToken(MainActivity.this, tokenInput.getText().toString());
            boolean enable = !ApiServer.isRunning();
            ApiServer.setEnabled(MainActivity.this, enable);
            if (enable) {
                ApiServerService.start(MainActivity.this);
            } else {
                ApiServerService.stop(MainActivity.this);
            }
            Toast.makeText(MainActivity.this, enable ? "API 服务已启动" : "API 服务已停止", Toast.LENGTH_SHORT).show();
            renderCurrentTab();
        });
        apiBtnRow.addView(apiToggleBtn, rowBtnParams(0, dp(6)));

        Button apiSaveTokenBtn = makeGlassActionButton("保存令牌", 0x2610B981, 0x6610B981, COLOR_SUCCESS);
        apiSaveTokenBtn.setOnClickListener(v -> {
            ApiServer.setToken(MainActivity.this, tokenInput.getText().toString());
            Toast.makeText(MainActivity.this, "API 令牌已保存", Toast.LENGTH_SHORT).show();
        });
        apiBtnRow.addView(apiSaveTokenBtn, rowBtnParams(dp(6), 0));
        apiCard.addView(apiBtnRow);

        mContentContainer.addView(apiCard);

        // 3. Appearance & About Card
        LinearLayout aboutCard = makeGlassCard();
        TextView aTitle = new TextView(this);
        aTitle.setText("外观与关于");
        aTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        aTitle.setTypeface(Typeface.DEFAULT_BOLD);
        aTitle.setTextColor(ThemeManager.textPrimary(mLight));
        aboutCard.addView(aTitle);

        TextView aBody = new TextView(this);
        aBody.setText("ShortcutX v0.23.0\n当前主题: " + (mLight ? "浅色冰蓝玻璃" : "深色极光毛玻璃") + "（点击右上角按钮切换）\nHook 目标: ShortCutActionsUtils.triggerFunction");
        aBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        aBody.setTextColor(ThemeManager.textSecondary(mLight));
        aBody.setPadding(0, dp(6), 0, 0);
        aboutCard.addView(aBody);
        mContentContainer.addView(aboutCard);
    }

    private TextView makeFieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(ThemeManager.textSecondary(mLight));
        tv.setPadding(dp(2), dp(6), 0, dp(3));
        return tv;
    }

    private EditText makeSettingsInput(String desc, String hint, String value, boolean isPassword) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setTypeface(isPassword ? Typeface.MONOSPACE : Typeface.DEFAULT);
        if (isPassword) {
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setTextColor(ThemeManager.textPrimary(mLight));
        et.setHintTextColor(ThemeManager.textMuted(mLight));
        et.setPadding(dp(12), dp(9), dp(12), dp(9));
        et.setBackground(glassSurfaceDrawable(
                mLight ? 0xAAFFFFFF : 0x22FFFFFF,
                mLight ? 0x77F8FAFC : 0x12FFFFFF,
                ThemeManager.cardStroke(mLight), dp(12)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(4));
        et.setLayoutParams(lp);
        return et;
    }

    // =========================================================================
    // UI Helpers
    // =========================================================================

    private interface OnSearch {
        void onText(String text);
    }

    private EditText makeSearchBox(String hint, String value, final OnSearch cb) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setTextColor(ThemeManager.textPrimary(mLight));
        et.setHintTextColor(ThemeManager.textMuted(mLight));
        et.setPadding(dp(14), dp(9), dp(14), dp(9));
        et.setBackground(glassSurfaceDrawable(
                ThemeManager.cardTop(mLight), ThemeManager.cardBottom(mLight),
                ThemeManager.cardStroke(mLight), dp(14)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        et.setLayoutParams(lp);
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { cb.onText(s.toString()); }
        });
        return et;
    }

    private LinearLayout makeGlassCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassSurfaceDrawable(
                ThemeManager.cardTop(mLight), ThemeManager.cardBottom(mLight),
                ThemeManager.cardStroke(mLight), dp(18)));
        card.setPadding(dp(16), dp(13), dp(16), dp(13));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);
        return card;
    }

    private Button makeGlassActionButton(String text, int bgColor, int strokeColor, int textColor) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setAllCaps(false);
        btn.setBackground(glassPillDrawable(bgColor, strokeColor));
        return btn;
    }

    private Button makeSmallGlassButton(String text, int textColor, int bgColor, int strokeColor) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setTextColor(textColor);
        btn.setAllCaps(false);
        btn.setPadding(dp(12), dp(4), dp(12), dp(4));
        btn.setBackground(glassPillDrawable(bgColor, strokeColor));
        btn.setMinHeight(dp(34));
        btn.setMinimumHeight(dp(34));
        return btn;
    }

    private LinearLayout.LayoutParams rowBtnParams(int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lp.setMargins(left, 0, right, 0);
        return lp;
    }

    private LinearLayout.LayoutParams smallBtnParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        return lp;
    }

    private GradientDrawable glassSurfaceDrawable(int topColor, int bottomColor, int strokeColor, float radius) {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{topColor, bottomColor});
        bg.setCornerRadius(radius);
        bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    private GradientDrawable glassPillDrawable(int fillColor, int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }
}
