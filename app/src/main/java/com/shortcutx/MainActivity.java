package com.shortcutx;

import android.app.Activity;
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

import com.shortcutx.data.AiConfigStore;
import com.shortcutx.data.ScriptItem;
import com.shortcutx.data.ScriptStore;
import com.shortcutx.data.ShortcutTriggers;
import com.shortcutx.data.TriggerRuleStore;
import com.shortcutx.ui.AuroraBackgroundView;
import com.shortcutx.ui.GlassDialog;
import com.shortcutx.ui.LogsTabRenderer;
import com.shortcutx.ui.NavIconView;
import com.shortcutx.ui.ScriptsTabRenderer;
import com.shortcutx.ui.SettingsTabRenderer;
import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.TriggersTabRenderer;
import com.shortcutx.ui.UiKit;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;

import eightbitlab.com.blurview.BlurTarget;
import eightbitlab.com.blurview.BlurView;

/**
 * Main host Activity for ShortcutX.
 * WeChat × Liquid Glass shell: calm frosted top bar with contextual actions,
 * floating glass bottom capsule with crisp vector icons, and modular tab renderers.
 */
public class MainActivity extends Activity {

    private static final int REQ_IMPORT_JS = 1001;
    private static final int REQ_EXPORT_BACKUP = 1002;
    private static final int REQ_IMPORT_BACKUP = 1003;
    private static final int REQ_PICK_FRIDA_APP = 1004;

    private static final String MIUI_NO_RESTRICT_KEY = "MILLET_NO_RESTRICT_APP";

    private static final String[] TAB_LABELS = {"快捷键", "脚本", "日志", "设置"};
    private static final int[] TAB_ICON_TYPES = {
            NavIconView.ICON_SHORTCUT,
            NavIconView.ICON_SCRIPT,
            NavIconView.ICON_LOG,
            NavIconView.ICON_SETTINGS
    };

    private boolean mLight = false;
    private int mCurrentTab = 0;
    private Boolean mRootGranted = null;
    private String mPendingFridaOwnerScriptId = null;
    private Runnable mFridaDialogRefresher = null;

    private AuroraBackgroundView mAurora;
    private BlurView mHeaderBlur;
    private BlurView mDockBlur;
    private TextView mTitleView;
    private LinearLayout mHeaderActions;
    private LinearLayout[] mTabContainers;
    private NavIconView[] mTabIcons;
    private TextView[] mTabLabels;
    private LinearLayout mContentContainer;
    private ScrollView mScrollView;
    private View mHeaderBottomLine;
    private ScriptApi mApi;

    private final TriggersTabRenderer mTriggersTab = new TriggersTabRenderer();
    private final ScriptsTabRenderer mScriptsTab = new ScriptsTabRenderer();
    private final LogsTabRenderer mLogsTab = new LogsTabRenderer();
    private final SettingsTabRenderer mSettingsTab = new SettingsTabRenderer();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        mLight = ThemeManager.isLight(this);
        UiKit.configureEdgeToEdge(this, mLight);

        mApi = new ScriptApi(this);
        ScriptStore.ensureSeeded(this);
        ScriptStore.syncShareShortcuts(this);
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
        mContentContainer.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 96), UiKit.dp(this, 14), UiKit.dp(this, 108));
        mScrollView.addView(mContentContainer);

        blurTarget.addView(mScrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        root.addView(blurTarget, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // WeChat-style clean translucent top bar
        mHeaderBlur = new BlurView(this);
        mHeaderBlur.setupWith(blurTarget).setBlurRadius(22f).setBlurAutoUpdate(true);

        final LinearLayout headerInner = new LinearLayout(this);
        headerInner.setOrientation(LinearLayout.HORIZONTAL);
        headerInner.setGravity(Gravity.CENTER_VERTICAL);
        headerInner.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 42), UiKit.dp(this, 14), UiKit.dp(this, 12));

        mTitleView = new TextView(this);
        mTitleView.setText(TAB_LABELS[0]);
        mTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        mTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        headerInner.addView(mTitleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mHeaderActions = new LinearLayout(this);
        mHeaderActions.setOrientation(LinearLayout.HORIZONTAL);
        mHeaderActions.setGravity(Gravity.CENTER_VERTICAL);
        headerInner.addView(mHeaderActions);

        mHeaderBlur.addView(headerInner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        mHeaderBottomLine = new View(this);
        FrameLayout.LayoutParams lineLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lineLp.gravity = Gravity.BOTTOM;
        mHeaderBlur.addView(mHeaderBottomLine, lineLp);

        FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        headerLp.gravity = Gravity.TOP;
        root.addView(mHeaderBlur, headerLp);

        // Floating Liquid Glass bottom capsule dock
        mDockBlur = new BlurView(this);
        mDockBlur.setupWith(blurTarget).setBlurRadius(24f).setBlurAutoUpdate(true);
        UiKit.applyRoundedOutline(mDockBlur, UiKit.dp(this, 28));

        LinearLayout dockInner = new LinearLayout(this);
        dockInner.setOrientation(LinearLayout.HORIZONTAL);
        dockInner.setGravity(Gravity.CENTER_VERTICAL);
        dockInner.setPadding(UiKit.dp(this, 6), UiKit.dp(this, 5), UiKit.dp(this, 6), UiKit.dp(this, 5));

        mTabContainers = new LinearLayout[TAB_LABELS.length];
        mTabIcons = new NavIconView[TAB_LABELS.length];
        mTabLabels = new TextView[TAB_LABELS.length];
        int iconSize = UiKit.dp(this, 21);

        for (int i = 0; i < TAB_LABELS.length; i++) {
            final int index = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(UiKit.dp(this, 4), UiKit.dp(this, 6), UiKit.dp(this, 4), UiKit.dp(this, 6));

            NavIconView icon = new NavIconView(this, TAB_ICON_TYPES[i]);
            tab.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));

            TextView label = new TextView(this);
            label.setText(TAB_LABELS[i]);
            label.setGravity(Gravity.CENTER);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            label.setPadding(0, UiKit.dp(this, 3), 0, 0);
            tab.addView(label);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(UiKit.dp(this, 2), 0, UiKit.dp(this, 2), 0);
            tab.setLayoutParams(lp);
            tab.setOnClickListener(v -> switchTab(index));

            mTabContainers[i] = tab;
            mTabIcons[i] = icon;
            mTabLabels[i] = label;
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
        dockLp.setMargins(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 18));
        root.addView(mDockBlur, dockLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            boolean imeVisible = bottom > UiKit.dp(this, 120);
            headerInner.setPadding(UiKit.dp(this, 18), top + UiKit.dp(this, 11), UiKit.dp(this, 14), UiKit.dp(this, 11));
            mDockBlur.setVisibility(imeVisible ? View.GONE : View.VISIBLE);
            dockLp.setMargins(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), Math.max(UiKit.dp(this, 16), bottom + UiKit.dp(this, 8)));
            mDockBlur.setLayoutParams(dockLp);
            mContentContainer.setPadding(
                    UiKit.dp(this, 14),
                    top + UiKit.dp(this, 60),
                    UiKit.dp(this, 14),
                    imeVisible ? bottom + UiKit.dp(this, 14) : Math.max(UiKit.dp(this, 102), bottom + UiKit.dp(this, 94))
            );
            return insets;
        });

        setContentView(root);
        applyThemeChrome();
        switchTab(0);
        handleCapturedActivityIntent(getIntent());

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

    @Override
    protected void onResume() {
        super.onResume();
        refreshCurrentTab();
        if (mFridaDialogRefresher != null) {
            mFridaDialogRefresher.run();
        }
    }

    private void switchTab(int index) {
        mCurrentTab = index;
        applyThemeChrome();
        mScrollView.scrollTo(0, 0);
        refreshCurrentTab();
    }

    private void rebuildHeaderActions() {
        mHeaderActions.removeAllViews();
        if (mCurrentTab == 1) {
            // Scripts tab: clean "AI" text action + WeChat "+" menu icon
            TextView aiBtn = new TextView(this);
            aiBtn.setText("AI 生成");
            aiBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            aiBtn.setTypeface(Typeface.DEFAULT_BOLD);
            aiBtn.setTextColor(ThemeManager.accent(mLight));
            aiBtn.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
            UiKit.applyPressEffect(aiBtn, null, mLight, 999);
            aiBtn.setOnClickListener(v -> openAiGenerator());
            mHeaderActions.addView(aiBtn);

            FrameLayout plusWrap = new FrameLayout(this);
            int size = UiKit.dp(this, 32);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(size, size);
            plp.setMargins(UiKit.dp(this, 4), 0, 0, 0);
            plusWrap.setLayoutParams(plp);
            UiKit.applyPressEffect(plusWrap,
                    UiKit.pill(this, ThemeManager.subtleFill(mLight), ThemeManager.cardStroke(mLight)),
                    mLight, 999);
            NavIconView plus = new NavIconView(this, NavIconView.ICON_PLUS);
            plus.setIconStyle(ThemeManager.textPrimary(mLight), false);
            int iconSz = UiKit.dp(this, 20);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER);
            plusWrap.addView(plus, ilp);
            plusWrap.setOnClickListener(v -> showScriptsAddMenu());
            mHeaderActions.addView(plusWrap);
        } else if (mCurrentTab == 2) {
            // Logs tab: clean plain text actions
            TextView copyBtn = new TextView(this);
            copyBtn.setText("复制");
            copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            copyBtn.setTextColor(ThemeManager.textPrimary(mLight));
            copyBtn.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
            UiKit.applyPressEffect(copyBtn, null, mLight, 999);
            copyBtn.setOnClickListener(v -> copyAllLogs());
            mHeaderActions.addView(copyBtn);

            TextView clearBtn = new TextView(this);
            clearBtn.setText("清空");
            clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            clearBtn.setTextColor(ThemeManager.DANGER);
            clearBtn.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 6), UiKit.dp(this, 6), UiKit.dp(this, 6));
            UiKit.applyPressEffect(clearBtn, null, mLight, 999);
            clearBtn.setOnClickListener(v -> clearAllLogs());
            mHeaderActions.addView(clearBtn);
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
        mAurora.setLightMode(mLight);
        mTitleView.setText(TAB_LABELS[mCurrentTab]);
        mTitleView.setTextColor(ThemeManager.textPrimary(mLight));
        rebuildHeaderActions();

        mHeaderBlur.setOverlayColor(ThemeManager.headerOverlay(mLight));
        mHeaderBlur.setBackground(UiKit.glassSurface(this,
                mLight ? 0xB8F2F3F5 : 0x55121417,
                mLight ? 0x99F2F3F5 : 0x44121417,
                0, 0));
        mHeaderBottomLine.setBackgroundColor(ThemeManager.divider(mLight));

        mDockBlur.setOverlayColor(ThemeManager.dockOverlay(mLight));
        mDockBlur.setBackground(UiKit.glassSurface(this,
                mLight ? 0xD8FFFFFF : 0x30FFFFFF,
                mLight ? 0xBAFFFFFF : 0x18FFFFFF,
                ThemeManager.cardStroke(mLight), 28));

        int activeColor = ThemeManager.accent(mLight);
        int idleColor = ThemeManager.textSecondary(mLight);
        for (int i = 0; i < mTabContainers.length; i++) {
            boolean selected = (i == mCurrentTab);
            mTabIcons[i].setIconStyle(selected ? activeColor : idleColor, selected);
            mTabLabels[i].setTextColor(selected ? activeColor : idleColor);
            mTabLabels[i].setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            if (selected) {
                UiKit.applyPressEffect(mTabContainers[i],
                        UiKit.pill(this, ThemeManager.tabSelectedFill(mLight), ThemeManager.tabSelectedStroke(mLight)),
                        mLight, 999);
            } else {
                UiKit.applyPressEffect(mTabContainers[i], null, mLight, 999);
            }
        }
    }

    // =========================================================================
    // Public host API called by com.shortcutx.ui.* renderers
    // =========================================================================

    public void refreshCurrentTab() {
        if (mContentContainer == null) return;
        mContentContainer.removeAllViews();
        if (mCurrentTab == 0) {
            mTriggersTab.render(this, mContentContainer, mLight);
        } else if (mCurrentTab == 1) {
            mScriptsTab.render(this, mContentContainer, mLight);
        } else if (mCurrentTab == 2) {
            mLogsTab.render(this, mContentContainer, mLight);
        } else {
            mSettingsTab.render(this, mContentContainer, mLight);
        }
    }

    public void switchToSettings() {
        switchTab(3);
    }

    public void setLightTheme(boolean light) {
        ThemeManager.setLight(this, light);
        mLight = ThemeManager.isLight(this);
        UiKit.configureEdgeToEdge(this, mLight);
        applyThemeChrome();
        refreshCurrentTab();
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
        final List<ScriptItem> tpls = ScriptStore.getTemplates();
        String[] names = new String[tpls.size()];
        for (int i = 0; i < tpls.size(); i++) {
            names[i] = tpls.get(i).name;
        }
        GlassDialog.showMenu(this, "选择模板", names, which -> {
            ScriptItem t = tpls.get(which);
            String id = ScriptStore.newGeneratedId();
            ScriptStore.upsert(this, new ScriptItem(id, t.name, t.description, t.code, false));
            Toast.makeText(this, "已添加 " + t.name, Toast.LENGTH_SHORT).show();
            refreshCurrentTab();
        });
    }

    public void fetchAndSaveFromUrl(final String rawUrl, final String existingId) {
        final String url = ScriptStore.normalizeRemoteUrl(rawUrl);
        Toast.makeText(this, "正在拉取...", Toast.LENGTH_SHORT).show();
        Executors.newSingleThreadExecutor().execute(() -> {
            String code = mApi.httpGet(url);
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
        String raw = readMiuiNoRestrictRaw();
        for (String part : raw.split(",")) {
            if (part.trim().equals(getPackageName())) return true;
        }
        return false;
    }

    /** Appends this package to HyperOS's Greezer no-restrict list (省电策略「无限制」). */
    public boolean addToMiuiNoRestrictList() {
        if (isInMiuiNoRestrictList()) return true;
        String raw = readMiuiNoRestrictRaw().trim();
        String updated = raw.isEmpty() ? getPackageName() : raw + ", " + getPackageName();
        try {
            Process p = new ProcessBuilder("su", "-c",
                    "settings put system " + MIUI_NO_RESTRICT_KEY + " '" + updated.replace("'", "'\\''") + "'")
                    .redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) out.append(line);
            br.close();
            if (p.waitFor() == 0) return true;
            Toast.makeText(this, "写入失败: " + out, Toast.LENGTH_LONG).show();
            return false;
        } catch (Throwable t) {
            Toast.makeText(this, "执行失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    // =========================================================================
    // Internal helpers
    // =========================================================================

    private String readMiuiNoRestrictRaw() {
        try {
            String v = Settings.System.getString(getContentResolver(), MIUI_NO_RESTRICT_KEY);
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    private void checkRootAsync() {
        Executors.newSingleThreadExecutor().execute(() -> {
            String out = mApi.shell("id");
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
            TriggerRuleStore.save(this, action, rule);
            Toast.makeText(this, "已添加规则", Toast.LENGTH_SHORT).show();
            Intent cfg = new Intent(this, TriggerConfigActivity.class);
            cfg.putExtra(TriggerConfigActivity.EXTRA_ACTION, action);
            startActivity(cfg);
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
        final org.json.JSONArray apps = com.shortcutx.frida.FridaStore.listPackagesForOwner(this, ownerId);
        final boolean light = ThemeManager.isLight(this);

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            w.setGravity(Gravity.CENTER);
            w.setDimAmount(0.45f);
            w.setWindowAnimations(0);
        }
        dialog.setCanceledOnTouchOutside(true);

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(UiKit.dp(this, 24), UiKit.dp(this, 24), UiKit.dp(this, 24), UiKit.dp(this, 24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.glassSurface(this,
                light ? 0xF5FFFFFF : 0xF21C1E22,
                light ? 0xEEF5F6F8 : 0xF215171A,
                ThemeManager.cardStroke(light), 22));
        UiKit.applyRoundedOutline(card, UiKit.dp(this, 22));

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
        footer.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 12), UiKit.dp(this, 16), UiKit.dp(this, 16));

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        cancelBtn.setTextColor(ThemeManager.textPrimary(light));
        cancelBtn.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable cancelBg = new android.graphics.drawable.GradientDrawable();
        cancelBg.setCornerRadius(UiKit.dp(this, 12));
        cancelBg.setColor(light ? 0x0F000000 : 0x1AFFFFFF);
        UiKit.applyPressEffect(cancelBtn, cancelBg, light, 12);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        footer.addView(cancelBtn, cLp);

        TextView addBtn = new TextView(this);
        addBtn.setText("添加应用");
        addBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        addBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        addBtn.setTextColor(0xFFFFFFFF);
        addBtn.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable addBg = new android.graphics.drawable.GradientDrawable();
        addBg.setCornerRadius(UiKit.dp(this, 12));
        addBg.setColor(ThemeManager.WECHAT_GREEN);
        UiKit.applyPressEffect(addBtn, addBg, light, 12);
        addBtn.setOnClickListener(v -> {
            dialog.dismiss();
            mPendingFridaOwnerScriptId = ownerId;
            Intent picker = new Intent(this, AppPickerActivity.class);
            picker.putExtra(AppPickerActivity.EXTRA_APP_ONLY, true);
            startActivityForResult(picker, REQ_PICK_FRIDA_APP);
        });
        footer.addView(addBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));

        card.addView(footer);
        wrapper.addView(card);
        dialog.setContentView(wrapper);
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        final Runnable refresher = () -> {
            if (!badgeUpdaters.isEmpty()) {
                Executors.newSingleThreadExecutor().execute(() -> {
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
