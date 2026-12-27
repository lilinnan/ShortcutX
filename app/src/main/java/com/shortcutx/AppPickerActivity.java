package com.shortcutx;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.shortcutx.ui.AuroraBackgroundView;
import com.shortcutx.ui.NavIconView;
import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.UiKit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;

import eightbitlab.com.blurview.BlurTarget;
import eightbitlab.com.blurview.BlurView;

/**
 * WeChat × Liquid Glass searchable App & Activity picker with flat pressed darkening.
 * Returns EXTRA_RESULT_KEY = "pkg" or "pkg/ActivityClassName".
 */
public class AppPickerActivity extends Activity {

    public static final String EXTRA_RESULT_KEY = "result_key";
    public static final String EXTRA_APP_ONLY = "app_only";

    private static final class AppItem {
        String label;
        String pkg;
        Drawable icon;
        boolean hasLauncher;
    }

    private boolean mLight;
    private boolean mAppOnly = false;
    private boolean mShowAllApps = false;
    private boolean mInActivityMode = false;
    private String mSelectedPkg = "";
    private String mQuery = "";

    private final List<AppItem> mAllApps = new ArrayList<>();
    private final List<AppItem> mFilteredApps = new ArrayList<>();
    private final List<String> mAllActivities = new ArrayList<>();
    private final List<String> mFilteredActivities = new ArrayList<>();

    private TextView mTitleView;
    private TextView mFilterToggle;
    private EditText mSearchInput;
    private ListView mListView;
    private BaseAdapter mAdapter;
    private TextView mLoadingText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        mLight = ThemeManager.isLight(this);
        mAppOnly = getIntent().getBooleanExtra(EXTRA_APP_ONLY, false);
        UiKit.configureEdgeToEdge(this, mLight);

        FrameLayout root = new FrameLayout(this);
        BlurTarget blurTarget = new BlurTarget(this);
        blurTarget.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 76), UiKit.dp(this, 14), UiKit.dp(this, 12));

        mSearchInput = UiKit.makeSearchInput(this, mLight, "搜索应用或包名", "");
        contentCol.addView(mSearchInput);

        mLoadingText = new TextView(this);
        mLoadingText.setText("正在加载...");
        mLoadingText.setTextColor(ThemeManager.textMuted(mLight));
        mLoadingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mLoadingText.setGravity(Gravity.CENTER);
        mLoadingText.setPadding(0, UiKit.dp(this, 24), 0, UiKit.dp(this, 24));
        contentCol.addView(mLoadingText);

        // Grouped frosted glass frame wrapping ListView
        FrameLayout listCard = new FrameLayout(this);
        listCard.setBackground(UiKit.glassSurface(this,
                ThemeManager.cardTop(mLight), ThemeManager.cardBottom(mLight),
                ThemeManager.cardStroke(mLight), 16));
        UiKit.applyRoundedOutline(listCard, UiKit.dp(this, 16));

        mListView = new ListView(this);
        mListView.setDivider(new ColorDrawable(ThemeManager.divider(mLight)));
        mListView.setDividerHeight(1);
        mListView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        mListView.setVerticalScrollBarEnabled(false);

        mAdapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return mInActivityMode ? mFilteredActivities.size() : mFilteredApps.size();
            }

            @Override
            public Object getItem(int position) {
                return mInActivityMode ? mFilteredActivities.get(position) : mFilteredApps.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                LinearLayout row = new LinearLayout(AppPickerActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(UiKit.dp(AppPickerActivity.this, 16), UiKit.dp(AppPickerActivity.this, 12),
                        UiKit.dp(AppPickerActivity.this, 14), UiKit.dp(AppPickerActivity.this, 12));
                UiKit.applyPressEffect(row, mLight);
                // Keep ListView item click active while preserving pressed darkening on the row
                row.setClickable(false);

                if (mInActivityMode) {
                    String item = mFilteredActivities.get(position);
                    LinearLayout col = new LinearLayout(AppPickerActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);

                    TextView tv = new TextView(AppPickerActivity.this);
                    if (item.equals(mSelectedPkg)) {
                        tv.setText("整个应用（不限页面）");
                        tv.setTextColor(ThemeManager.accent(mLight));
                        tv.setTypeface(Typeface.DEFAULT_BOLD);
                    } else {
                        int slash = item.indexOf('/');
                        String shortAct = slash >= 0 ? item.substring(slash + 1) : item;
                        if (shortAct.startsWith(mSelectedPkg)) {
                            shortAct = shortAct.substring(mSelectedPkg.length());
                        }
                        tv.setText(shortAct);
                        tv.setTextColor(ThemeManager.textPrimary(mLight));
                    }
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    tv.setMaxLines(1);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(tv);

                    TextView sub = new TextView(AppPickerActivity.this);
                    sub.setText(item);
                    sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    sub.setTypeface(Typeface.MONOSPACE);
                    sub.setTextColor(ThemeManager.textMuted(mLight));
                    sub.setMaxLines(1);
                    sub.setEllipsize(TextUtils.TruncateAt.END);
                    sub.setPadding(0, UiKit.dp(AppPickerActivity.this, 2), 0, 0);
                    col.addView(sub);

                    row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                } else {
                    AppItem app = mFilteredApps.get(position);
                    ImageView iv = new ImageView(AppPickerActivity.this);
                    iv.setImageDrawable(app.icon);
                    LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                            UiKit.dp(AppPickerActivity.this, 38), UiKit.dp(AppPickerActivity.this, 38));
                    ivLp.setMargins(0, 0, UiKit.dp(AppPickerActivity.this, 12), 0);
                    row.addView(iv, ivLp);

                    LinearLayout col = new LinearLayout(AppPickerActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);

                    TextView tv = new TextView(AppPickerActivity.this);
                    tv.setText(app.label);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    tv.setTextColor(ThemeManager.textPrimary(mLight));
                    tv.setMaxLines(1);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(tv);

                    TextView sub = new TextView(AppPickerActivity.this);
                    sub.setText(app.pkg);
                    sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    sub.setTextColor(ThemeManager.textMuted(mLight));
                    sub.setMaxLines(1);
                    sub.setEllipsize(TextUtils.TruncateAt.END);
                    sub.setPadding(0, UiKit.dp(AppPickerActivity.this, 2), 0, 0);
                    col.addView(sub);

                    row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    if (!mAppOnly) {
                        TextView arrow = new TextView(AppPickerActivity.this);
                        arrow.setText("›");
                        arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
                        arrow.setTextColor(ThemeManager.textMuted(mLight));
                        row.addView(arrow);
                    }
                }
                return row;
            }
        };
        mListView.setAdapter(mAdapter);
        mListView.setOnItemClickListener((parent, view, position, id) -> {
            if (mInActivityMode) {
                String resultKey = mFilteredActivities.get(position);
                Intent data = new Intent();
                data.putExtra(EXTRA_RESULT_KEY, resultKey);
                setResult(RESULT_OK, data);
                finish();
            } else {
                AppItem app = mFilteredApps.get(position);
                if (mAppOnly) {
                    Intent data = new Intent();
                    data.putExtra(EXTRA_RESULT_KEY, app.pkg);
                    setResult(RESULT_OK, data);
                    finish();
                } else {
                    enterActivityMode(app);
                }
            }
        });
        listCard.addView(mListView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        contentCol.addView(listCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        blurTarget.addView(contentCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(blurTarget, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // WeChat top BlurView bar
        final BlurView topBlur = new BlurView(this);
        topBlur.setupWith(blurTarget).setBlurRadius(22f).setBlurAutoUpdate(true);
        topBlur.setOverlayColor(ThemeManager.headerOverlay(mLight));
        topBlur.setBackground(UiKit.glassSurface(this,
                mLight ? 0xB8F2F3F5 : 0x55121417,
                mLight ? 0x99F2F3F5 : 0x44121417,
                0, 0));

        final LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 36), UiKit.dp(this, 12), UiKit.dp(this, 10));

        FrameLayout backWrap = new FrameLayout(this);
        int backSz = UiKit.dp(this, 36);
        backWrap.setLayoutParams(new LinearLayout.LayoutParams(backSz, backSz));
        UiKit.applyPressEffect(backWrap, null, mLight, 999);
        NavIconView backIcon = new NavIconView(this, NavIconView.ICON_BACK);
        backIcon.setIconStyle(ThemeManager.textPrimary(mLight), false);
        int iconSz = UiKit.dp(this, 22);
        backWrap.addView(backIcon, new FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER));
        backWrap.setOnClickListener(v -> handleBack());
        topBar.addView(backWrap);

        mTitleView = new TextView(this);
        mTitleView.setText("选择应用");
        mTitleView.setTextColor(ThemeManager.textPrimary(mLight));
        mTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        mTitleView.setPadding(UiKit.dp(this, 4), 0, UiKit.dp(this, 6), 0);
        topBar.addView(mTitleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mFilterToggle = new TextView(this);
        mFilterToggle.setText("全部应用");
        mFilterToggle.setTextColor(ThemeManager.accent(mLight));
        mFilterToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mFilterToggle.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
        UiKit.applyPressEffect(mFilterToggle, null, mLight, 8);
        mFilterToggle.setOnClickListener(v -> {
            mShowAllApps = !mShowAllApps;
            mFilterToggle.setText(mShowAllApps ? "常用应用" : "全部应用");
            applyFilter();
        });
        topBar.addView(mFilterToggle);

        topBlur.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View bottomLine = new View(this);
        bottomLine.setBackgroundColor(ThemeManager.divider(mLight));
        FrameLayout.LayoutParams lineLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lineLp.gravity = Gravity.BOTTOM;
        topBlur.addView(bottomLine, lineLp);

        root.addView(topBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            topBar.setPadding(UiKit.dp(this, 8), top + UiKit.dp(this, 8), UiKit.dp(this, 12), UiKit.dp(this, 8));
            contentCol.setPadding(UiKit.dp(this, 14), top + UiKit.dp(this, 56), UiKit.dp(this, 14), Math.max(UiKit.dp(this, 12), bottom + UiKit.dp(this, 8)));
            return insets;
        });

        setContentView(root);

        mSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                mQuery = s.toString().trim().toLowerCase(Locale.ROOT);
                applyFilter();
            }
        });

        loadAllAppsAsync();
    }

    private void loadAllAppsAsync() {
        Executors.newSingleThreadExecutor().execute(() -> {
            PackageManager pm = getPackageManager();
            Set<String> launcherPkgs = new HashSet<>();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
                if (ri.activityInfo != null) launcherPkgs.add(ri.activityInfo.packageName);
            }

            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            final List<AppItem> result = new ArrayList<>();
            for (ApplicationInfo ai : installed) {
                AppItem item = new AppItem();
                item.pkg = ai.packageName;
                item.label = String.valueOf(pm.getApplicationLabel(ai));
                item.icon = pm.getApplicationIcon(ai);
                item.hasLauncher = launcherPkgs.contains(ai.packageName);
                result.add(item);
            }
            Collections.sort(result, (a, b) -> a.label.compareToIgnoreCase(b.label));

            runOnUiThread(() -> {
                mAllApps.clear();
                mAllApps.addAll(result);
                mLoadingText.setVisibility(View.GONE);
                applyFilter();
            });
        });
    }

    private void enterActivityMode(AppItem app) {
        mInActivityMode = true;
        mSelectedPkg = app.pkg;
        mTitleView.setText(app.label);
        mFilterToggle.setVisibility(View.GONE);
        mQuery = "";
        mSearchInput.setText("");
        mSearchInput.setHint("搜索页面名称");

        mAllActivities.clear();
        mAllActivities.add(app.pkg);
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(app.pkg, PackageManager.GET_ACTIVITIES);
            if (pi.activities != null) {
                List<String> names = new ArrayList<>();
                for (ActivityInfo info : pi.activities) {
                    names.add(app.pkg + "/" + info.name);
                }
                Collections.sort(names);
                mAllActivities.addAll(names);
            }
        } catch (Throwable ignored) {
        }
        applyFilter();
    }

    private void handleBack() {
        if (mInActivityMode) {
            mInActivityMode = false;
            mTitleView.setText("选择应用");
            mFilterToggle.setVisibility(View.VISIBLE);
            mQuery = "";
            mSearchInput.setText("");
            mSearchInput.setHint("搜索应用或包名");
            applyFilter();
        } else {
            finish();
        }
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void applyFilter() {
        if (mInActivityMode) {
            mFilteredActivities.clear();
            for (String s : mAllActivities) {
                if (mQuery.isEmpty() || s.toLowerCase(Locale.ROOT).contains(mQuery)) {
                    mFilteredActivities.add(s);
                }
            }
        } else {
            mFilteredApps.clear();
            for (AppItem item : mAllApps) {
                if (!mShowAllApps && !item.hasLauncher) continue;
                if (mQuery.isEmpty()
                        || item.label.toLowerCase(Locale.ROOT).contains(mQuery)
                        || item.pkg.toLowerCase(Locale.ROOT).contains(mQuery)) {
                    mFilteredApps.add(item);
                }
            }
        }
        mAdapter.notifyDataSetChanged();
    }
}
