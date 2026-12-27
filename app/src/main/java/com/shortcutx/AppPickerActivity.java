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
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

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
 * Full-screen searchable App & Activity picker with real app icons (Liquid Glass UI).
 * Returns EXTRA_RESULT_KEY = "pkg" or "pkg/ActivityClassName".
 */
public class AppPickerActivity extends Activity {

    public static final String EXTRA_RESULT_KEY = "result_key";

    private static final class AppItem {
        String label;
        String pkg;
        Drawable icon;
        boolean hasLauncher;
    }

    private boolean mLight;
    private boolean mShowAllApps = false;
    private boolean mInActivityMode = false;
    private String mSelectedPkg = "";
    private String mSelectedLabel = "";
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
        configureEdgeToEdge();

        FrameLayout root = new FrameLayout(this);
        BlurTarget blurTarget = new BlurTarget(this);
        blurTarget.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setPadding(dp(14), dp(76), dp(14), dp(12));

        // Search input
        mSearchInput = new EditText(this);
        mSearchInput.setHint("搜索应用名称或包名...");
        mSearchInput.setSingleLine(true);
        mSearchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mSearchInput.setTextColor(ThemeManager.textPrimary(mLight));
        mSearchInput.setHintTextColor(ThemeManager.textMuted(mLight));
        mSearchInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        mSearchInput.setBackground(glassSurface(
                ThemeManager.cardTop(mLight), ThemeManager.cardBottom(mLight),
                ThemeManager.cardStroke(mLight), dp(14)));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.setMargins(0, 0, 0, dp(10));
        contentCol.addView(mSearchInput, sLp);

        mLoadingText = new TextView(this);
        mLoadingText.setText("正在加载已安装应用...");
        mLoadingText.setTextColor(ThemeManager.textSecondary(mLight));
        mLoadingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mLoadingText.setGravity(Gravity.CENTER);
        mLoadingText.setPadding(0, dp(24), 0, dp(24));
        contentCol.addView(mLoadingText);

        mListView = new ListView(this);
        mListView.setDivider(null);
        mListView.setDividerHeight(dp(8));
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
                LinearLayout card = new LinearLayout(AppPickerActivity.this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(12), dp(10), dp(12), dp(10));
                card.setBackground(glassSurface(
                        ThemeManager.cardTop(mLight), ThemeManager.cardBottom(mLight),
                        ThemeManager.cardStroke(mLight), dp(16)));

                if (mInActivityMode) {
                    String item = mFilteredActivities.get(position);
                    LinearLayout col = new LinearLayout(AppPickerActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);

                    TextView tv = new TextView(AppPickerActivity.this);
                    if (item.equals(mSelectedPkg)) {
                        tv.setText("★ 整个 App（不限 Activity）");
                        tv.setTextColor(0xFF3B82F6);
                    } else {
                        int slash = item.indexOf('/');
                        String shortAct = slash >= 0 ? item.substring(slash + 1) : item;
                        if (shortAct.startsWith(mSelectedPkg)) {
                            shortAct = shortAct.substring(mSelectedPkg.length());
                        }
                        tv.setText(shortAct);
                        tv.setTextColor(ThemeManager.textPrimary(mLight));
                    }
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    tv.setTypeface(Typeface.DEFAULT_BOLD);
                    col.addView(tv);

                    TextView sub = new TextView(AppPickerActivity.this);
                    sub.setText(item);
                    sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    sub.setTypeface(Typeface.MONOSPACE);
                    sub.setTextColor(ThemeManager.textMuted(mLight));
                    col.addView(sub);

                    card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                } else {
                    AppItem app = mFilteredApps.get(position);
                    ImageView iv = new ImageView(AppPickerActivity.this);
                    iv.setImageDrawable(app.icon);
                    LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(42), dp(42));
                    ivLp.setMargins(0, 0, dp(12), 0);
                    card.addView(iv, ivLp);

                    LinearLayout col = new LinearLayout(AppPickerActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);

                    TextView tv = new TextView(AppPickerActivity.this);
                    tv.setText(app.label);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    tv.setTypeface(Typeface.DEFAULT_BOLD);
                    tv.setTextColor(ThemeManager.textPrimary(mLight));
                    col.addView(tv);

                    TextView sub = new TextView(AppPickerActivity.this);
                    sub.setText(app.pkg);
                    sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    sub.setTypeface(Typeface.MONOSPACE);
                    sub.setTextColor(ThemeManager.textMuted(mLight));
                    col.addView(sub);

                    card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    TextView arrow = new TextView(AppPickerActivity.this);
                    arrow.setText("›");
                    arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
                    arrow.setTextColor(ThemeManager.textMuted(mLight));
                    card.addView(arrow);
                }
                return card;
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
                enterActivityMode(app);
            }
        });
        contentCol.addView(mListView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        blurTarget.addView(contentCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(blurTarget, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating BlurView top bar
        final BlurView topBlur = new BlurView(this);
        topBlur.setupWith(blurTarget).setBlurRadius(22f).setBlurAutoUpdate(true);
        topBlur.setOverlayColor(ThemeManager.headerOverlay(mLight));
        topBlur.setBackground(glassSurface(
                mLight ? 0x88FFFFFF : 0x2E1E293B,
                mLight ? 0x55F8FAFC : 0x1A0F172A,
                ThemeManager.cardStroke(mLight), 0f));

        final LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(36), dp(12), dp(10));

        TextView backBtn = new TextView(this);
        backBtn.setText("‹ 返回");
        backBtn.setTextColor(ThemeManager.textPrimary(mLight));
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        backBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        backBtn.setBackground(pillDrawable(mLight ? 0x66FFFFFF : 0x22FFFFFF, ThemeManager.cardStroke(mLight)));
        backBtn.setOnClickListener(v -> handleBack());
        topBar.addView(backBtn);

        mTitleView = new TextView(this);
        mTitleView.setText("选择应用");
        mTitleView.setTextColor(ThemeManager.textPrimary(mLight));
        mTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        mTitleView.setPadding(dp(10), 0, dp(6), 0);
        topBar.addView(mTitleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mFilterToggle = new TextView(this);
        mFilterToggle.setText("显示全部");
        mFilterToggle.setTextColor(ThemeManager.textPrimary(mLight));
        mFilterToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mFilterToggle.setPadding(dp(10), dp(5), dp(10), dp(5));
        mFilterToggle.setBackground(pillDrawable(mLight ? 0x66FFFFFF : 0x2AFFFFFF, ThemeManager.cardStroke(mLight)));
        mFilterToggle.setOnClickListener(v -> {
            mShowAllApps = !mShowAllApps;
            mFilterToggle.setText(mShowAllApps ? "仅桌面应用" : "显示全部");
            applyFilter();
        });
        topBar.addView(mFilterToggle);

        topBlur.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(topBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            topBar.setPadding(dp(12), top + dp(8), dp(12), dp(10));
            contentCol.setPadding(dp(14), top + dp(62), dp(14), Math.max(dp(12), bottom + dp(6)));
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
                if (ri.activityInfo != null) {
                    launcherPkgs.add(ri.activityInfo.packageName);
                }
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
        mSelectedLabel = app.label;
        mTitleView.setText(app.label + " · 选择 Activity");
        mFilterToggle.setVisibility(View.GONE);
        mQuery = "";
        mSearchInput.setText("");
        mSearchInput.setHint("搜索 Activity 名称...");

        mAllActivities.clear();
        mAllActivities.add(app.pkg); // First option: whole App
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
            mSearchInput.setHint("搜索应用名称或包名...");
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
        window.getDecorView().setSystemUiVisibility(flags);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
    }

    private GradientDrawable glassSurface(int topColor, int bottomColor, int strokeColor, float radius) {
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{topColor, bottomColor});
        bg.setCornerRadius(radius);
        bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    private GradientDrawable pillDrawable(int fillColor, int strokeColor) {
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
