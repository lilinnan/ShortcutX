package com.lilinnan.shortcutx;

import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewpager2.adapter.FragmentStateAdapter;
import androidx.viewpager2.widget.ViewPager2;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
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

import com.lilinnan.shortcutx.data.AiConfigStore;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.data.ShortcutTriggers;
import com.lilinnan.shortcutx.data.TriggerRuleStore;
import com.lilinnan.shortcutx.ui.AuroraBackgroundView;
import com.lilinnan.shortcutx.ui.GlassDialog;
import com.lilinnan.shortcutx.ui.LogsTabRenderer;
import com.lilinnan.shortcutx.ui.ScriptsTabRenderer;
import com.lilinnan.shortcutx.ui.SettingsTabRenderer;
import com.lilinnan.shortcutx.ui.TabPageFragment;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.TriggersTabRenderer;
import com.lilinnan.shortcutx.ui.UiKit;
import com.lilinnan.shortcutx.ui.liquid.HeaderAction;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassHost;
import com.lilinnan.shortcutx.ui.liquid.LiquidIcon;
import com.lilinnan.shortcutx.ui.liquid.MainShellController;

import java.util.ArrayList;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Main host Activity for ShortcutX.
 * WeChat × Liquid Glass shell: calm frosted top bar with contextual actions,
 * floating glass bottom capsule with crisp vector icons, and modular tab renderers.
 */
public class MainActivity extends BaseActivity {

    /** R3-15: shared bounded background pool (avoids leaking one thread per UI refresh/action). */
    private static final java.util.concurrent.ExecutorService BG_EXECUTOR =
            Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "shortcutx-main-bg");
                t.setDaemon(true);
                return t;
            });

    private static final int REQ_IMPORT_JS = 1001;
    private static final int REQ_EXPORT_BACKUP = 1002;
    private static final int REQ_IMPORT_BACKUP = 1003;
    private static final int REQ_PICK_FRIDA_APP = 1004;

    private static final String KEY_CURRENT_TAB = "current_tab";
    private static final String[] TAB_LABELS = {"快捷键", "脚本", "日志", "设置"};

    private boolean mLight = false;
    private int mCurrentTab = 0;
    private Boolean mRootGranted = null;
    private String mPendingFridaOwnerScriptId = null;
    private Runnable mFridaDialogRefresher = null;
    private final Runnable mRunStateListener = () -> runOnUiThread(this::refreshAllTabs);

    private AuroraBackgroundView mAurora;
    private MainShellController mShell;
    private ViewPager2 mViewPager;
    private int mLastTopPad = -1;
    private int mLastBottomPad = -1;
    private final TabPageFragment[] mTabFragments = new TabPageFragment[TAB_LABELS.length];
    private ScriptApi mApi;

    private final TriggersTabRenderer mTriggersTab = new TriggersTabRenderer();
    private final ScriptsTabRenderer mScriptsTab = new ScriptsTabRenderer();
    private final LogsTabRenderer mLogsTab = new LogsTabRenderer();
    private final SettingsTabRenderer mSettingsTab = new SettingsTabRenderer();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mLight = mIsLightTheme;
        if (savedInstanceState != null) {
            mCurrentTab = Math.max(0, Math.min(TAB_LABELS.length - 1, savedInstanceState.getInt(KEY_CURRENT_TAB, 0)));
        }

        mApi = new ScriptApi(this);
        ScriptStore.ensureSeeded(this);
        ScriptStore.syncShareShortcuts(this);
        syncAllRulesAsync();
        checkRootAsync();

        FrameLayout contentRoot = new FrameLayout(this);
        mAurora = new AuroraBackgroundView(this);
        contentRoot.addView(mAurora, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mViewPager = new ViewPager2(this);
        mViewPager.setOrientation(ViewPager2.ORIENTATION_HORIZONTAL);
        mViewPager.setOffscreenPageLimit(TAB_LABELS.length - 1);
        mViewPager.setAdapter(new FragmentStateAdapter(this) {
            @Override
            public int getItemCount() {
                return TAB_LABELS.length;
            }

            @Override
            public Fragment createFragment(int position) {
                TabPageFragment f = TabPageFragment.newInstance(position);
                if (mLastTopPad >= 0 && mLastBottomPad >= 0) {
                    f.applyInsetsPadding(mLastTopPad, mLastBottomPad);
                }
                mTabFragments[position] = f;
                return f;
            }
        });
        mViewPager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                if (position != mCurrentTab) {
                    mCurrentTab = position;
                    applyThemeChrome();
                }
            }
        });

        contentRoot.addView(mViewPager, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // Material 3 TopAppBar + Kyant0 Liquid Glass floating bottom dock
        mShell = LiquidGlassHost.attachMainShell(
                this,
                contentRoot,
                mLight,
                mCurrentTab,
                idx -> {
                    if (idx != mCurrentTab) {
                        switchTab(idx);
                    }
                },
                (statusTop, navBottom, imeBottom, imeVisible) -> {
                    int topPad = statusTop + UiKit.dp(this, 68);
                    int bottomPad = imeVisible
                            ? UiKit.dp(this, 14)
                            : (navBottom + UiKit.dp(this, 96));
                    mLastTopPad = topPad;
                    mLastBottomPad = bottomPad;
                    for (TabPageFragment f : findAllTabFragments()) {
                        f.applyInsetsPadding(topPad, bottomPad);
                    }
                }
        );

        if (mCurrentTab != 0) {
            mViewPager.setCurrentItem(mCurrentTab, false);
        }
        applyThemeChrome();
        handleCapturedActivityIntent(getIntent());

        ScriptEngine.addRunStateListener(mRunStateListener);
        com.lilinnan.shortcutx.dialog.DialogManager.addUiStateListener(mRunStateListener);

        if (McpServer.isEnabled(this)) {
            McpServerService.start(this);
        }
    }

    @Override
    protected void onDestroy() {
        ScriptEngine.removeRunStateListener(mRunStateListener);
        com.lilinnan.shortcutx.dialog.DialogManager.removeUiStateListener(mRunStateListener);
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(KEY_CURRENT_TAB, mCurrentTab);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleCapturedActivityIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mLight = ThemeManager.isLight(this);
        UiKit.configureEdgeToEdge(this, mLight);
        applyThemeChrome();
        refreshAllTabs();
        if (mFridaDialogRefresher != null) {
            mFridaDialogRefresher.run();
        }
    }

    private void switchTab(int index) {
        if (index < 0 || index >= TAB_LABELS.length) return;
        int prev = mCurrentTab;
        mCurrentTab = index;
        if (mViewPager != null && mViewPager.getCurrentItem() != index) {
            mViewPager.setCurrentItem(index, false);
            float dir = index > prev ? 1f : -1f;
            float shift = dir * UiKit.dp(this, 44);
            mViewPager.animate().cancel();
            mViewPager.setTranslationX(shift);
            mViewPager.setAlpha(0.86f);
            mViewPager.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(210)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                    .start();
        }
        applyThemeChrome();
    }

    private List<TabPageFragment> findAllTabFragments() {
        List<TabPageFragment> out = new ArrayList<>();
        for (Fragment f : getSupportFragmentManager().getFragments()) {
            if (f instanceof TabPageFragment && f.isAdded()) {
                out.add((TabPageFragment) f);
            }
        }
        return out;
    }

    private void rebuildHeaderActions() {
        List<HeaderAction> actions = new ArrayList<>();
        if (mCurrentTab == 1) {
            actions.add(HeaderAction.text("AI 生成", ThemeManager.accent(mLight), true, this::openAiGenerator));
            actions.add(HeaderAction.icon(LiquidIcon.PLUS, ThemeManager.textPrimary(mLight), this::showScriptsAddMenu));
        } else if (mCurrentTab == 2) {
            actions.add(HeaderAction.text("复制", ThemeManager.textPrimary(mLight), false, this::copyAllLogs));
            actions.add(HeaderAction.text("清空", ThemeManager.danger(mLight), false, this::clearAllLogs));
        }
        if (mShell != null) {
            mShell.setHeaderActions(actions);
        }
    }

    private void showScriptsAddMenu() {
        String[] items = {"新建脚本", "导入本地 .js", "从链接导入", "从模板创建"};
        GlassDialog.showMenu(this, null, items, which -> {
            if (which == 0) openScriptEditor(null);
            else if (which == 1) openFilePickerForJs();
            else if (which == 2) showUrlImportDialog();
            else showTemplatesDialog();
        });
    }

    private void applyThemeChrome() {
        if (mAurora != null) mAurora.setLightMode(mLight);
        if (mShell != null) {
            mShell.setTheme(mLight, ThemeManager.accent(this, mLight));
            mShell.setSelectedTab(mCurrentTab);
            mShell.setTitle(TAB_LABELS[mCurrentTab]);
        }
        rebuildHeaderActions();
    }

    // =========================================================================
    // Public host API called by com.lilinnan.shortcutx.ui.* renderers
    // =========================================================================

    public void renderTabInto(int tabIndex, LinearLayout container) {
        if (container == null) return;
        if (tabIndex == 0) {
            mTriggersTab.render(this, container, mLight);
        } else if (tabIndex == 1) {
            mScriptsTab.render(this, container, mLight);
        } else if (tabIndex == 2) {
            mLogsTab.render(this, container, mLight);
        } else {
            mSettingsTab.render(this, container, mLight);
        }
    }

    public void refreshCurrentTab() {
        for (TabPageFragment f : findAllTabFragments()) {
            if (f.getTabIndex() == mCurrentTab) {
                f.refreshContent();
            }
        }
        if (mShell != null) mShell.notifyContentChanged();
    }

    public void refreshAllTabs() {
        for (TabPageFragment f : findAllTabFragments()) {
            f.refreshContent();
        }
        if (mShell != null) mShell.notifyContentChanged();
    }

    public void switchToSettings() {
        switchTab(3);
    }

    public void setLightTheme(boolean light) {
        ThemeManager.setLight(this, light);
        mLight = ThemeManager.isLight(this);
        UiKit.configureEdgeToEdge(this, mLight);
        applyThemeChrome();
        refreshAllTabs();
    }

    public void setAccentColor(int index) {
        ThemeManager.setAccentIndex(this, index);
        applyThemeChrome();
        refreshAllTabs();
    }

    public ScriptApi getApi() {
        return mApi;
    }

    public Boolean getRootGranted() {
        return mRootGranted;
    }

    public void recheckRoot() {
        checkRootAsync();
    }

    public String getCurrentBinding(String action) {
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

    public void openAiGenerator() {
        if (AiConfigStore.getApiKey(this).isEmpty()) {
            Toast.makeText(this, "请先在「设置 - AI 模型」填写 API Key", Toast.LENGTH_LONG).show();
            switchTab(3);
            return;
        }
        startActivity(new Intent(this, AiGenerateActivity.class));
    }

    public boolean isFridaAlive(String pkg) {
        return FridaHub.isAlive(this, pkg);
    }

    public void openScriptEditor(ScriptItem existing) {
        Intent intent = new Intent(this, ScriptEditorActivity.class);
        if (existing != null) intent.putExtra(ScriptEditorActivity.EXTRA_SCRIPT_ID, existing.id);
        startActivity(intent);
    }

    public void openFilePickerForJs() {
        openDocumentPicker(REQ_IMPORT_JS);
    }

    public void openExportBackupPicker() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, "shortcutx-backup.json");
        startActivityForResult(i, REQ_EXPORT_BACKUP);
    }

    public void openImportBackupPicker() {
        openDocumentPicker(REQ_IMPORT_BACKUP);
    }

    public void showUrlImportDialog() {
        GlassDialog.showInput(this, "从链接导入", "粘贴 GitHub / Gist / Raw .js 链接", null, "导入", url -> {
            if (!url.isEmpty()) fetchAndSaveFromUrl(url, null);
        });
    }

    public void showTemplatesDialog() {
        final List<ScriptItem> tpls = ScriptStore.getTemplates(this);
        String[] names = new String[tpls.size()];
        for (int i = 0; i < tpls.size(); i++) {
            names[i] = tpls.get(i).name;
        }
        GlassDialog.showMenu(this, "选择模板", names, which -> {
            ScriptItem t = tpls.get(which);
            String id = ScriptStore.newGeneratedId();
            ScriptStore.upsert(this, new ScriptItem(id, t.name, t.description, t.code, false));
            refreshCurrentTab();
        });
    }

    public void fetchAndSaveFromUrl(final String rawUrl, final String existingId) {
        final String url = ScriptStore.normalizeRemoteUrl(rawUrl);
        Toast.makeText(this, "正在拉取...", Toast.LENGTH_SHORT).show();
        BG_EXECUTOR.execute(() -> {
            String code = mApi.net.get(url);
            runOnUiThread(() -> {
                if (code == null || code.trim().isEmpty()) {
                    Toast.makeText(this, "下载失败", Toast.LENGTH_LONG).show();
                    return;
                }
                String[] meta = ScriptStore.parseHeaderMeta(code, "远程脚本");
                String id = existingId != null ? existingId : ScriptStore.newGeneratedId();
                ScriptStore.upsert(this, new ScriptItem(id, meta[0], meta[1], code, false, url));
                Toast.makeText(this, (existingId != null ? "已更新 " : "已导入 ") + meta[0], Toast.LENGTH_SHORT).show();
                refreshCurrentTab();
            });
        });
    }

    public void copyAllLogs() {
        List<String> logs = ScriptStore.getLogs(this);
        if (logs.isEmpty()) {
            Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : logs) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        copyToClipboard("ShortcutX 日志", sb.toString());
        Toast.makeText(this, "已复制 " + logs.size() + " 条", Toast.LENGTH_SHORT).show();
    }

    public void clearAllLogs() {
        ScriptStore.clearLogs(this);
        refreshCurrentTab();
    }

    public void copyToClipboard(String label, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text == null ? "" : text));
            }
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show();
        }
    }

    public boolean isInMiuiNoRestrictList() {
        return mApi.app.isNoRestrict(getPackageName());
    }

    /** Appends this package to HyperOS's Greezer no-restrict list (省电策略「无限制」). */
    public boolean addToMiuiNoRestrictList() {
        boolean ok = mApi.app.setNoRestrict(getPackageName(), true);
        if (!ok) {
            Toast.makeText(this, "写入失败，请确认已授予 Root 权限", Toast.LENGTH_LONG).show();
        }
        return ok;
    }

    // =========================================================================
    // Internal helpers
    // =========================================================================

    private void checkRootAsync() {
        BG_EXECUTOR.execute(() -> {
            String out = mApi.shell.exec("id");
            final boolean ok = out != null && out.contains("uid=0");
            runOnUiThread(() -> {
                mRootGranted = ok;
                if (mCurrentTab == 0 || mCurrentTab == 3) refreshCurrentTab();
            });
        });
    }

    private void handleCapturedActivityIntent(Intent intent) {
        if (intent == null) return;
        final String captured = intent.getStringExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);
        final String action = intent.getStringExtra(ActivityCaptureService.EXTRA_TRIGGER_ACTION);
        if (captured == null || captured.isEmpty() || action == null || action.isEmpty()) return;

        intent.removeExtra(ActivityCaptureService.EXTRA_CAPTURED_COMPONENT);
        final TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, action);
        final List<ScriptItem> scripts = ScriptStore.getAll(this);
        String[] sNames = new String[scripts.size()];
        for (int i = 0; i < scripts.size(); i++) sNames[i] = scripts.get(i).name;

        GlassDialog.showMenu(this, "选择脚本 · " + captured, sNames, si -> {
            rule.appOverrides.put(captured, scripts.get(si).id);
            TriggerRuleStore.saveAndSync(this, mApi, action, rule);
            Intent cfg = new Intent(this, TriggerConfigActivity.class);
            cfg.putExtra(TriggerConfigActivity.EXTRA_ACTION, action);
            startActivity(cfg);
        });
    }

    private void syncAllRulesAsync() {
        BG_EXECUTOR.execute(() -> {
            for (String action : ShortcutTriggers.all().keySet()) {
                TriggerRuleStore.Rule rule = TriggerRuleStore.get(this, action);
                if (TriggerRuleStore.hasAnyActiveRule(rule)) {
                    TriggerRuleStore.syncToSystem(this, mApi, action, rule);
                }
            }
        });
    }

    private void openDocumentPicker(int reqCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, reqCode);
    }

    public void openFridaExtensionManager(final ScriptItem script) {
        if (script == null || script.id == null || script.id.isEmpty()) return;
        final String ownerId = script.id;
        final org.json.JSONArray apps = com.lilinnan.shortcutx.frida.FridaStore.listPackagesForOwner(this, ownerId);
        final boolean light = ThemeManager.isLight(this);

        final androidx.activity.ComponentDialog dialog = new androidx.activity.ComponentDialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            w.setGravity(Gravity.CENTER);
            w.setDimAmount(0.52f);
            w.setWindowAnimations(0);
        }
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(this, 24), UiKit.dp(this, 24), UiKit.dp(this, 24), UiKit.dp(this, 24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new com.lilinnan.shortcutx.ui.LiquidGlassRimDrawable(this, light, 28));
        UiKit.applyRoundedOutline(card, UiKit.dp(this, 28));

        // Header
        TextView title = new TextView(this);
        title.setText("Frida 扩展脚本");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(ThemeManager.textPrimary(light));
        title.setGravity(Gravity.START);
        title.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 2));
        card.addView(title);

        TextView subTitle = new TextView(this);
        subTitle.setText(script.name);
        subTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subTitle.setTextColor(ThemeManager.textMuted(light));
        subTitle.setGravity(Gravity.START);
        subTitle.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 10));
        card.addView(subTitle);

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final java.util.List<Runnable> badgeUpdaters = new java.util.ArrayList<>();

        if (apps.length() == 0) {
            TextView empty = new TextView(this);
            empty.setText("尚未添加目标应用");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(light));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 28), UiKit.dp(this, 18), UiKit.dp(this, 28));
            list.addView(empty);
        } else {
            for (int i = 0; i < apps.length(); i++) {
                try {
                    if (i > 0) list.addView(UiKit.makeInsetDivider(this, light));
                    org.json.JSONObject o = apps.getJSONObject(i);
                    final String pkg = o.getString("pkg");
                    String appName = pkg;
                    android.graphics.drawable.Drawable icon = null;
                    try {
                        android.content.pm.ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
                        appName = String.valueOf(getPackageManager().getApplicationLabel(ai));
                        icon = getPackageManager().getApplicationIcon(ai);
                    } catch (Throwable ignored) {
                    }
                    boolean alive = isFridaAlive(pkg);

                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 12), UiKit.dp(this, 16), UiKit.dp(this, 12));
                    UiKit.applyPressEffect(row, light);
                    row.setOnClickListener(v -> {
                        dialog.dismiss();
                        editFridaExtensionScript(ownerId, pkg);
                    });

                    if (icon != null) {
                        android.widget.ImageView iv = new android.widget.ImageView(this);
                        iv.setImageDrawable(icon);
                        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                                UiKit.dp(this, 36), UiKit.dp(this, 36));
                        ivLp.setMargins(0, 0, UiKit.dp(this, 12), 0);
                        row.addView(iv, ivLp);
                    }

                    LinearLayout textCol = new LinearLayout(this);
                    textCol.setOrientation(LinearLayout.VERTICAL);

                    TextView nameTv = new TextView(this);
                    nameTv.setText(appName);
                    nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    nameTv.setTextColor(ThemeManager.textPrimary(light));
                    nameTv.setMaxLines(1);
                    nameTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    textCol.addView(nameTv);

                    TextView pkgTv = new TextView(this);
                    pkgTv.setText(pkg);
                    pkgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    pkgTv.setTextColor(ThemeManager.textMuted(light));
                    pkgTv.setMaxLines(1);
                    pkgTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    pkgTv.setPadding(0, UiKit.dp(this, 2), 0, 0);
                    textCol.addView(pkgTv);

                    row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    // Clean status pill with subtle dot
                    LinearLayout badge = new LinearLayout(this);
                    badge.setOrientation(LinearLayout.HORIZONTAL);
                    badge.setGravity(Gravity.CENTER_VERTICAL);
                    badge.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 3), UiKit.dp(this, 8), UiKit.dp(this, 3));
                    final android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                    bg.setCornerRadius(UiKit.dp(this, 999));
                    badge.setBackground(bg);

                    View dot = new View(this);
                    final android.graphics.drawable.GradientDrawable dotBg = new android.graphics.drawable.GradientDrawable();
                    dotBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                    dot.setBackground(dotBg);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                            UiKit.dp(this, 6), UiKit.dp(this, 6));
                    dlp.setMargins(0, 0, UiKit.dp(this, 5), 0);
                    badge.addView(dot, dlp);

                    final TextView st = new TextView(this);
                    st.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    badge.addView(st);

                    final Runnable applyBadge = () -> {
                        boolean isLive = isFridaAlive(pkg);
                        int dotColor = isLive ? ThemeManager.accent(light) : ThemeManager.textMuted(light);
                        int badgeBg = isLive
                                ? (light ? 0x1607C160 : 0x2407C160)
                                : (light ? 0x10000000 : 0x1AFFFFFF);
                        bg.setColor(badgeBg);
                        dotBg.setColor(dotColor);
                        st.setText(isLive ? "运行中" : "未运行");
                        st.setTextColor(dotColor);
                    };
                    applyBadge.run();

                    badgeUpdaters.add(() -> {
                        final boolean isLive = FridaHub.isAliveChecked(this, pkg);
                        runOnUiThread(() -> {
                            if (!dialog.isShowing()) return;
                            int dotColor = isLive ? ThemeManager.accent(light) : ThemeManager.textMuted(light);
                            int badgeBg = isLive
                                    ? (light ? 0x1607C160 : 0x2407C160)
                                    : (light ? 0x10000000 : 0x1AFFFFFF);
                            bg.setColor(badgeBg);
                            dotBg.setColor(dotColor);
                            st.setText(isLive ? "运行中" : "未运行");
                            st.setTextColor(dotColor);
                        });
                    });

                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    blp.setMargins(UiKit.dp(this, 8), 0, 0, 0);
                    row.addView(badge, blp);

                    list.addView(row);
                } catch (Throwable ignored) {
                }
            }
        }

        if (apps.length() > 4) {
            ScrollView sv = new ScrollView(this);
            sv.addView(list);
            card.addView(sv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 280)));
        } else {
            card.addView(list);
        }

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setClipChildren(false);
        footer.setClipToPadding(false);
        footer.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 12), UiKit.dp(this, 16), UiKit.dp(this, 16));

        com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView cancelBtn = com.lilinnan.shortcutx.ui.liquid.LiquidViews.createButton(
                this, "取消", com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_SECONDARY, light, 44f, 15f, true, dialog::dismiss);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        footer.addView(cancelBtn, cLp);

        com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView addBtn = com.lilinnan.shortcutx.ui.liquid.LiquidViews.createButton(
                this, "添加应用", com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView.VARIANT_PRIMARY, light, 44f, 15f, true, () -> {
                    dialog.dismiss();
                    mPendingFridaOwnerScriptId = ownerId;
                    Intent picker = new Intent(this, AppPickerActivity.class);
                    picker.putExtra(AppPickerActivity.EXTRA_APP_ONLY, true);
                    startActivityForResult(picker, REQ_PICK_FRIDA_APP);
                });
        footer.addView(addBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(footer);
        wrapper.addView(card);
        dialog.setContentView(wrapper);
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        final Runnable refresher = () -> {
            if (!badgeUpdaters.isEmpty()) {
                BG_EXECUTOR.execute(() -> {
                    for (Runnable u : badgeUpdaters) u.run();
                });
            }
        };
        mFridaDialogRefresher = refresher;
        dialog.setOnDismissListener(d -> {
            if (mFridaDialogRefresher == refresher) mFridaDialogRefresher = null;
        });
        dialog.show();
        refresher.run();
    }

    public void editFridaExtensionScript(final String ownerScriptId, final String pkg) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty() || pkg == null || pkg.trim().isEmpty()) return;
        Intent intent = new Intent(this, ScriptEditorActivity.class);
        intent.putExtra(ScriptEditorActivity.EXTRA_FRIDA_OWNER_SCRIPT_ID, ownerScriptId.trim());
        intent.putExtra(ScriptEditorActivity.EXTRA_FRIDA_PKG, pkg.trim());
        startActivity(intent);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_PICK_FRIDA_APP) {
            String raw = data.getStringExtra(AppPickerActivity.EXTRA_RESULT_KEY);
            String ownerId = mPendingFridaOwnerScriptId;
            mPendingFridaOwnerScriptId = null;
            if (raw != null && !raw.trim().isEmpty() && ownerId != null && !ownerId.isEmpty()) {
                int slash = raw.indexOf('/');
                String pkg = slash > 0 ? raw.substring(0, slash) : raw.trim();
                editFridaExtensionScript(ownerId, pkg);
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
                    Toast.makeText(this, "已导出备份", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable t) {
                Toast.makeText(this, "导出失败", Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            String json = readUriText(uri);
            if (json != null) {
                int n = ScriptStore.importBackupJson(this, json, mApi);
                Toast.makeText(this, "已恢复 " + n + " 项", Toast.LENGTH_SHORT).show();
                refreshCurrentTab();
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
        Toast.makeText(this, "已导入 " + meta[0], Toast.LENGTH_SHORT).show();
        refreshCurrentTab();
    }

    private String readUriText(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri);
             BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable t) {
            Toast.makeText(this, "读取失败", Toast.LENGTH_LONG).show();
            return null;
        }
    }
}
