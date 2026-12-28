package com.shortcutx;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.DatePicker;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.TimePicker;
import android.widget.Toast;

import com.shortcutx.ui.NavIconView;
import com.shortcutx.ui.OverlayDialogViews;
import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.UiKit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WeChat × Liquid Glass translucent modal dialog for `api.alert()`, `api.choose()`,
 * `api.confirm()`, `api.prompt()`, and `api.menu()` / `api.menuEx()`
 * (unlimited nesting depth + rich input/picker types: text, password, number,
 * date, time, datetime, slider, switch, multi-select, color, rating).
 */
public class OverlayDialogActivity extends Activity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_REQ_ID = "req_id";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_ITEMS = "items";
    public static final String EXTRA_HINT = "hint";
    public static final String EXTRA_DEFAULT = "default_text";

    public static final String MODE_ALERT = "alert";
    public static final String MODE_CHOOSE = "choose";
    public static final String MODE_CONFIRM = "confirm";
    public static final String MODE_PROMPT = "prompt";
    public static final String MODE_TREE_MENU = "tree_menu";
    public static final String MODE_LOADING = "loading";
    public static final String MODE_PROGRESS = "progress";
    public static final String MODE_RESULT = "result";
    public static final String MODE_TEXT = "text_view";
    public static final String MODE_IMAGE = "image_preview";
    public static final String MODE_COUNTDOWN = "countdown";
    public static final String MODE_FORM = "form";

    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_IMAGE_PATH = "image_path";
    public static final String EXTRA_SECONDS = "seconds";
    public static final String EXTRA_MAX = "max";

    private static final java.util.Map<String, MenuNode> PENDING_CONFIRM_OPTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void setConfirmOptions(String reqId, MenuNode opts) {
        if (reqId != null && opts != null) PENDING_CONFIRM_OPTS.put(reqId, opts);
    }

    public static MenuNode takeConfirmOptions(String reqId) {
        return reqId == null ? null : PENDING_CONFIRM_OPTS.remove(reqId);
    }

    private static volatile WeakReference<OverlayDialogActivity> sActiveLoader = new WeakReference<>(null);
    private static volatile WeakReference<OverlayDialogActivity> sActiveMenu = new WeakReference<>(null);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    /** Live-updates the currently open api.menu/menuEx root list & options in-place (zero flicker). */
    public static void updateActiveMenu(final String title, final List<MenuNode> items, final MenuNode rootOptions) {
        MAIN_HANDLER.post(() -> {
            OverlayDialogActivity act = sActiveMenu.get();
            if (act == null || act.isFinishing() || act.isDestroyed() || act.mTreeStack.isEmpty()) return;
            int oldDepth = act.mTreeStack.size();
            LevelFrame oldRoot = act.mTreeStack.get(0);
            String newTitle = (title != null && !title.isEmpty()) ? title : oldRoot.title;
            List<MenuNode> newItems = items != null ? items : oldRoot.items;
            MenuNode newMeta = rootOptions != null ? rootOptions : oldRoot.meta;
            act.mTreeStack.set(0, new LevelFrame(newTitle, newItems, newMeta));
            if (act.mTreeStack.size() == 1 && act.mEditingNode == null) {
                int newDepth = act.mTreeStack.size();
            int animDir = newDepth < oldDepth ? -1 : (newDepth > oldDepth ? 1 : 0);
            act.renderTreeLevel(animDir);
            }
        });
    }

    /** Re-arms the currently open keepOpen menu for the next user event without reopening the window. */
    public static boolean rearmActiveMenu(final String reqId, final String title,
                                          final List<MenuNode> items, final MenuNode rootOptions) {
        final OverlayDialogActivity act = sActiveMenu.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || act.mClosing) {
            return false;
        }
        MAIN_HANDLER.post(() -> {
            if (act.isFinishing() || act.isDestroyed() || act.mClosing) return;
            act.mReqId = reqId;
            act.mDelivered = false;
            act.mEditingNode = null;
            if (act.mActiveTreeInput != null) {
                act.hideKeyboard(act.mActiveTreeInput);
                act.mActiveTreeInput = null;
            }
            if (act.mTreeStack.isEmpty()) return;

            int oldDepth = act.mTreeStack.size();
            LevelFrame oldRoot = act.mTreeStack.get(0);
            String newTitle = (title != null && !title.isEmpty()) ? title : oldRoot.title;
            List<MenuNode> newItems = items != null ? items : oldRoot.items;
            MenuNode newMeta = rootOptions != null ? rootOptions : oldRoot.meta;
            if (rootOptions != null) {
                act.mKeepOpen = rootOptions.keepOpen;
                act.mInterceptBack = rootOptions.interceptBack;
            }

            // Decide target navigation path inside the refreshed tree
            List<String> targetPath = new ArrayList<>();
            if (rootOptions != null && rootOptions.navPath != null && !rootOptions.navPath.isEmpty()) {
                targetPath.addAll(rootOptions.navPath);
            } else if (rootOptions != null && rootOptions.popToDepth > 1) {
                int maxKeep = Math.min(rootOptions.popToDepth, act.mTreeStack.size());
                for (int i = 1; i < maxKeep; i++) {
                    String t = act.mTreeStack.get(i).title;
                    if (t != null && !t.isEmpty()) targetPath.add(t);
                }
            }
            // Default when neither navPath nor popToDepth>1 is given: reset cleanly to root (depth 1)

            act.mTreeStack.clear();
            act.mTreeStack.add(new LevelFrame(newTitle, newItems, newMeta));

            List<MenuNode> cursor = newItems;
            for (String segment : targetPath) {
                if (cursor == null || segment == null) break;
                MenuNode matched = null;
                for (MenuNode n : cursor) {
                    if (segment.equals(n.title) && !n.isInteractiveLeaf()
                            && n.children != null && !n.children.isEmpty()) {
                        matched = n;
                        break;
                    }
                }
                if (matched == null) break;
                act.mTreeStack.add(new LevelFrame(matched.title, matched.children, matched));
                cursor = matched.children;
            }

            int newDepth = act.mTreeStack.size();
            int animDir = newDepth < oldDepth ? -1 : (newDepth > oldDepth ? 1 : 0);
            act.renderTreeLevel(animDir);
        });
        return true;
    }

    /** Closes the currently open api.menu/menuEx popup cleanly. */
    public static void closeActiveMenu() {
        MAIN_HANDLER.post(() -> {
            OverlayDialogActivity act = sActiveMenu.get();
            sActiveMenu = new WeakReference<>(null);
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                act.mKeepOpen = false;
                act.finishWithAnimation(-1, null);
            }
        });
    }

    public static void updateActiveLoading(final String message, final String title) {
        MAIN_HANDLER.post(() -> {
            OverlayDialogActivity act = sActiveLoader.get();
            if (act == null || act.isFinishing() || act.isDestroyed()) return;
            if (title != null && !title.isEmpty() && act.mLoaderTitle != null) {
                act.mLoaderTitle.setText(title);
            }
            if (message != null && act.mLoaderMsg != null) {
                act.mLoaderMsg.setText(message);
                act.mLoaderMsg.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            }
        });
    }

    public static void updateActiveProgress(final int current, final String message, final int maxOverride) {
        MAIN_HANDLER.post(() -> {
            OverlayDialogActivity act = sActiveLoader.get();
            if (act == null || act.isFinishing() || act.isDestroyed()) return;
            if (maxOverride > 0) act.mProgressMax = maxOverride;
            int max = Math.max(1, act.mProgressMax);
            int cur = Math.max(0, Math.min(max, current));
            if (act.mProgressBar != null) {
                act.mProgressBar.setMax(max);
                act.mProgressBar.setProgress(cur);
            }
            if (act.mProgressPct != null) {
                int pct = Math.round(cur * 100f / max);
                act.mProgressPct.setText(pct + "%");
            }
            if (message != null && act.mLoaderMsg != null) {
                act.mLoaderMsg.setText(message);
                act.mLoaderMsg.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            }
        });
    }

    public static void dismissActiveLoading() {
        MAIN_HANDLER.post(() -> {
            OverlayDialogActivity act = sActiveLoader.get();
            sActiveLoader = new WeakReference<>(null);
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                act.finishWithAnimation(0, null);
            }
        });
    }

    // Supported node types for api.menu / api.menuEx
    public static final String TYPE_ITEM = "item";
    public static final String TYPE_INPUT = "input";
    public static final String TYPE_PASSWORD = "password";
    public static final String TYPE_NUMBER = "number";
    public static final String TYPE_DECIMAL = "decimal";
    public static final String TYPE_DATE = "date";
    public static final String TYPE_TIME = "time";
    public static final String TYPE_DATETIME = "datetime";
    public static final String TYPE_SLIDER = "slider";
    public static final String TYPE_SWITCH = "switch";
    public static final String TYPE_MULTI = "multi";
    public static final String TYPE_SELECT = "select";
    public static final String TYPE_FORM = "form";
    public static final String TYPE_COLOR = "color";
    public static final String TYPE_IMAGE = "image";
    public static final String TYPE_RATING = "rating";
    public static final String TYPE_HEADER = "header";
    public static final String TYPE_DIVIDER = "divider";

    /** Generous cycle guard for JSON/JS parser (no practical limit on nesting). */
    public static final int MAX_PARSE_DEPTH = 64;

    private static final int[] COLOR_PRESETS = {
            0xFF07C160, 0xFF10B981, 0xFF0EA5E9, 0xFF3B82F6,
            0xFF6366F1, 0xFF8B5CF6, 0xFFEC4899, 0xFFFA5151,
            0xFFFA9D3B, 0xFFFACC15, 0xFF64748B, 0xFF191919
    };

    public static final class ButtonSpec {
        public String text = "";
        public String bg;
        public String textColor;
        public Boolean bold;
        public String action = "event"; // confirm | cancel | back | close | event
        public String value = "";
        public boolean disabled = false;
        public String disabledReason = "";
    }

    public static final class MenuNode {
        public String type = TYPE_ITEM;
        public String title;
        public String subtitle;
        public String rightText;
        public String value;
        public String key;
        public String defaultValue;
        public String hint;
        public String imagePath;
        public String format;
        public String unit;
        public String onConfirm;
        public String onCancel;
        public String confirmText;
        public String cancelText;
        public boolean confirmDisabled = false;
        public String confirmDisabledReason;
        public boolean showCancel = true;
        public List<ButtonSpec> buttons;
        public boolean cancelOnTouchOutside = true;
        public boolean keepOpen = false;
        public boolean interceptBack = false;
        public boolean showBreadcrumb = true;
        public boolean showSelectedCount = false;
        public int popToDepth = 0; // 1 = root, 2 = first submenu, etc. (0 = default root)
        public List<String> navPath;
        public boolean multiline = true;
        // Rich text styling (optional; HTML tags like <b>, <i>, <font color="#..."> also work inline)
        public String titleColor;
        public boolean titleBold = false;
        public boolean titleItalic = false;
        public boolean titleUnderline = false;
        public boolean titleStrike = false;
        public String subtitleColor;
        public boolean subtitleBold = false;
        public boolean subtitleItalic = false;
        public String rightColor;
        public boolean rightBold = false;
        public boolean rightItalic = false;
        public boolean checked = false;
        public double min = 0;
        public double max = 100;
        public double step = 1;
        public boolean hasMin = false;
        public boolean hasMax = false;
        public List<String> options;
        public List<MenuNode> fields;
        public List<MenuNode> children;

        public boolean isDecorative() {
            return TYPE_HEADER.equals(type) || TYPE_DIVIDER.equals(type);
        }

        public boolean isInteractiveLeaf() {
            return !TYPE_ITEM.equals(type) && !isDecorative();
        }
    }

    private static final class LevelFrame {
        final String title;
        final List<MenuNode> items;
        final MenuNode meta;

        LevelFrame(String title, List<MenuNode> items, MenuNode meta) {
            this.title = title;
            this.items = items;
            this.meta = meta;
        }
    }

    private static final Map<String, PendingResult> PENDING = new ConcurrentHashMap<>();

    public static final class PendingResult {
        public final CountDownLatch latch = new CountDownLatch(1);
        public final AtomicInteger choice = new AtomicInteger(-1);
        public volatile String text = null;
        public volatile List<MenuNode> menuRoots = null;
        public volatile MenuNode rootOptions = null;
    }

    public static PendingResult register(String reqId) {
        PendingResult pr = new PendingResult();
        PENDING.put(reqId, pr);
        return pr;
    }

    public static PendingResult registerMenu(String reqId, List<MenuNode> roots) {
        return registerMenu(reqId, roots, null);
    }

    public static PendingResult registerMenu(String reqId, List<MenuNode> roots, MenuNode rootOptions) {
        PendingResult pr = new PendingResult();
        pr.menuRoots = roots;
        pr.rootOptions = rootOptions;
        PENDING.put(reqId, pr);
        return pr;
    }

    public static PendingResult peekPending(String reqId) {
        return reqId == null ? null : PENDING.get(reqId);
    }

    public static void finishResult(String reqId, int index) {
        finishResult(reqId, index, null);
    }

    public static void finishResult(String reqId, int index, String text) {
        if (reqId == null) return;
        PendingResult pr = PENDING.remove(reqId);
        if (pr != null) {
            pr.choice.set(index);
            pr.text = text;
            pr.latch.countDown();
        }
    }

    private boolean mLight;
    private String mReqId;
    private boolean mDelivered = false;
    private boolean mClosing = false;
    private int mPendingChoice = -1;
    private String mPendingText = null;
    private FrameLayout mRoot;
    private LinearLayout mCard;

    // Loading / Progress / Countdown state
    private OverlayDialogViews.SpinnerArcView mSpinnerView;
    private TextView mLoaderTitle;
    private TextView mLoaderMsg;
    private ProgressBar mProgressBar;
    private TextView mProgressPct;
    private int mProgressMax = 100;
    private boolean mCancelable = true;
    private boolean mKeepOpen = false;
    private boolean mInterceptBack = false;
    private int mCountdownLeft = 0;
    private Runnable mCountdownTick = null;

    // Unlimited-depth tree navigation state
    private final List<LevelFrame> mTreeStack = new ArrayList<>();
    private FrameLayout mTreeBackWrap;
    private TextView mTreeTitleView;
    private TextView mTreeCrumbView;
    private LinearLayout mTreeListContainer;
    private ScrollView mTreeScroll;
    private LinearLayout mTreeFooter;
    private MenuNode mEditingNode = null;
    private EditText mActiveTreeInput = null;
    private final Map<String, String> mCollectedValues = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        overridePendingTransition(0, 0);
        mLight = ThemeManager.isLight(this);

        Window w = getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
        }

        mReqId = getIntent().getStringExtra(EXTRA_REQ_ID);
        String mode = getIntent().getStringExtra(EXTRA_MODE);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        String message = getIntent().getStringExtra(EXTRA_MESSAGE);
        String[] items = getIntent().getStringArrayExtra(EXTRA_ITEMS);

        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(0x00000000);
        UiKit.attachImePadding(mRoot);
        mRoot.setOnClickListener(v -> {
            if (!mCancelable) return;
            if (!mTreeStack.isEmpty()) {
                MenuNode rootMeta = mTreeStack.get(0).meta;
                if (rootMeta != null && !rootMeta.cancelOnTouchOutside) return;
            }
            finishWithAnimation(-1);
        });

        mCard = new LinearLayout(this);
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setBackground(UiKit.glassSurface(this,
                mLight ? 0xF5FFFFFF : 0xF21B1D21,
                mLight ? 0xEEF4F5F7 : 0xF2141619,
                ThemeManager.cardStroke(mLight), 22));
        UiKit.applyRoundedOutline(mCard, UiKit.dp(this, 22));
        mCard.setClickable(true);

        if (MODE_TREE_MENU.equals(mode)) {
            sActiveMenu = new WeakReference<>(this);
            buildTreeMenuContent(title == null || title.isEmpty() ? "请选择" : title);
        } else if (MODE_LOADING.equals(mode)) {
            mCancelable = false;
            sActiveLoader = new WeakReference<>(this);
            buildLoadingContent(title, message);
        } else if (MODE_PROGRESS.equals(mode)) {
            mCancelable = false;
            sActiveLoader = new WeakReference<>(this);
            mProgressMax = Math.max(1, getIntent().getIntExtra(EXTRA_MAX, 100));
            buildProgressContent(title, message, mProgressMax);
        } else if (MODE_RESULT.equals(mode)) {
            buildResultContent(title, message, getIntent().getStringExtra(EXTRA_STATUS));
        } else if (MODE_TEXT.equals(mode)) {
            buildTextViewContent(title, message);
        } else if (MODE_IMAGE.equals(mode)) {
            buildImagePreviewContent(title, message, getIntent().getStringExtra(EXTRA_IMAGE_PATH));
        } else if (MODE_COUNTDOWN.equals(mode)) {
            buildCountdownContent(title, message, Math.max(1, getIntent().getIntExtra(EXTRA_SECONDS, 3)));
        } else if (MODE_FORM.equals(mode)) {
            buildFormContent(title == null || title.isEmpty() ? "填写信息" : title);
        } else {
            buildSimpleDialogContent(mode, title, message, items);
        }

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.setMargins(UiKit.dp(this, 26), UiKit.dp(this, 28), UiKit.dp(this, 26), UiKit.dp(this, 28));
        mRoot.addView(mCard, cardLp);

        setContentView(mRoot);
        playEnterAnimation();
    }

    private void buildSimpleDialogContent(String mode, String title, String message, String[] items) {
        TextView titleView = new TextView(this);
        titleView.setText(title == null || title.isEmpty() ? "ShortcutX" : title);
        titleView.setTextColor(ThemeManager.textPrimary(mLight));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.START);
        titleView.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 10));
        mCard.addView(titleView);

        if (MODE_CHOOSE.equals(mode) && items != null) {
            ScrollView scroll = new ScrollView(this);
            scroll.setVerticalScrollBarEnabled(false);
            LinearLayout list = new LinearLayout(this);
            list.setOrientation(LinearLayout.VERTICAL);

            for (int i = 0; i < items.length; i++) {
                if (i > 0) list.addView(UiKit.makeInsetDivider(this, mLight));
                final int idx = i;
                TextView row = new TextView(this);
                row.setText(items[i]);
                row.setTextColor(ThemeManager.textPrimary(mLight));
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 14), UiKit.dp(this, 20), UiKit.dp(this, 14));
                UiKit.applyPressEffect(row, mLight);
                row.setOnClickListener(v -> finishWithAnimation(idx));
                list.addView(row);
            }
            scroll.addView(list);
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.52f);
            mCard.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, items.length > 7 ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout footer = makePillFooter();
            TextView cancelBtn = makePillAction("取消", false, false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1));
            footer.addView(cancelBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 44)));
            mCard.addView(footer);
        } else if (MODE_CONFIRM.equals(mode)) {
            MenuNode opts = takeConfirmOptions(mReqId);
            if (opts != null && !opts.cancelOnTouchOutside) {
                mCancelable = false;
            }
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(ThemeManager.textSecondary(mLight));
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setGravity(Gravity.START);
            msgView.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 8));
            mCard.addView(msgView);

            LinearLayout btnRow = makePillFooter();
            if (opts != null && opts.buttons != null && !opts.buttons.isEmpty()) {
                int gap = UiKit.dp(this, 8);
                for (int i = 0; i < opts.buttons.size(); i++) {
                    final ButtonSpec bs = opts.buttons.get(i);
                    final String act = bs.action == null ? "event" : bs.action.trim().toLowerCase(Locale.ROOT);
                    boolean isConfirm = "confirm".equals(act);
                    int defaultBg = isConfirm ? ThemeManager.WECHAT_GREEN : (mLight ? 0x0F000000 : 0x1AFFFFFF);
                    int bgColor = parseColorOr(bs.bg, defaultBg);
                    boolean hasCustomBg = !TextUtils.isEmpty(bs.bg);
                    int defaultFg = (isConfirm || (hasCustomBg && Color.alpha(bgColor) > 160))
                            ? 0xFFFFFFFF : ThemeManager.textPrimary(mLight);
                    int fgColor = parseColorOr(bs.textColor, defaultFg);
                    boolean isBold = bs.bold != null ? bs.bold : isConfirm;

                    TextView btn = new TextView(this);
                    btn.setText(bs.text == null ? "" : bs.text);
                    btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, opts.buttons.size() >= 3 ? 14 : 15);
                    if (isBold) btn.setTypeface(Typeface.DEFAULT_BOLD);
                    btn.setTextColor(fgColor);
                    btn.setGravity(Gravity.CENTER);
                    btn.setMaxLines(1);
                    btn.setEllipsize(TextUtils.TruncateAt.END);
                    android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                    bg.setCornerRadius(UiKit.dp(this, 12));
                    bg.setColor(bgColor);
                    UiKit.applyPressEffect(btn, bg, mLight, 12);
                    btn.setAlpha(bs.disabled ? 0.42f : 1f);
                    btn.setOnClickListener(v -> {
                        if (bs.disabled) {
                            if (!TextUtils.isEmpty(bs.disabledReason)) {
                                Toast.makeText(this, bs.disabledReason, Toast.LENGTH_SHORT).show();
                            }
                            return;
                        }
                        finishWithAnimation(isConfirm ? 1 : 0);
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            opts.buttons.size() == 1 ? ViewGroup.LayoutParams.MATCH_PARENT : 0,
                            UiKit.dp(this, 44),
                            opts.buttons.size() == 1 ? 0f : 1f);
                    if (i < opts.buttons.size() - 1) lp.setMargins(0, 0, gap, 0);
                    btnRow.addView(btn, lp);
                }
            } else {
                String cancelLabel = (opts != null && !TextUtils.isEmpty(opts.cancelText)) ? opts.cancelText : "取消";
                String okLabel = (opts != null && !TextUtils.isEmpty(opts.confirmText)) ? opts.confirmText : "确定";
                TextView cancelBtn = makePillAction(cancelLabel, false, false);
                cancelBtn.setOnClickListener(v -> finishWithAnimation(0));
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
                cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
                btnRow.addView(cancelBtn, cLp);
                TextView okBtn = makePillAction(okLabel, true, false);
                okBtn.setOnClickListener(v -> finishWithAnimation(1));
                btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
            }
            mCard.addView(btnRow);
        } else if (MODE_PROMPT.equals(mode)) {
            final EditText input = makeStyledInput(
                    getIntent().getStringExtra(EXTRA_HINT),
                    getIntent().getStringExtra(EXTRA_DEFAULT),
                    false, false, false);
            LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            inLp.setMargins(UiKit.dp(this, 18), 0, UiKit.dp(this, 18), UiKit.dp(this, 6));
            mCard.addView(input, inLp);

            LinearLayout btnRow = makePillFooter();
            TextView cancelBtn = makePillAction("取消", false, false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1, null));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
            cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
            btnRow.addView(cancelBtn, cLp);
            TextView okBtn = makePillAction("确定", true, false);
            okBtn.setOnClickListener(v -> finishWithAnimation(1, input.getText().toString()));
            btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
            mCard.addView(btnRow);
        } else {
            ScrollView msgScroll = new ScrollView(this);
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(ThemeManager.textSecondary(mLight));
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setLineSpacing(UiKit.dp(this, 3), 1f);
            msgView.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 8));
            msgScroll.addView(msgView);
            mCard.addView(msgScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout footer = makePillFooter();
            TextView okBtn = makePillAction("确定", true, false);
            okBtn.setOnClickListener(v -> finishWithAnimation(0));
            footer.addView(okBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 44)));
            mCard.addView(footer);
        }
    }

    // =========================================================================
    // Loading, Progress, Result, Text Viewer, Image Preview, Countdown, Form
    // =========================================================================

    private void buildLoadingContent(String title, String message) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(UiKit.dp(this, 24), UiKit.dp(this, 28), UiKit.dp(this, 24), UiKit.dp(this, 24));

        mSpinnerView = new OverlayDialogViews.SpinnerArcView(this, mLight);
        body.addView(mSpinnerView, new LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)));
        mSpinnerView.start();

        mLoaderTitle = new TextView(this);
        mLoaderTitle.setText(TextUtils.isEmpty(title) ? "正在处理" : title);
        mLoaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mLoaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mLoaderTitle.setTextColor(ThemeManager.textPrimary(mLight));
        mLoaderTitle.setGravity(Gravity.CENTER);
        mLoaderTitle.setPadding(0, UiKit.dp(this, 16), 0, UiKit.dp(this, 4));
        body.addView(mLoaderTitle);

        mLoaderMsg = new TextView(this);
        mLoaderMsg.setText(message == null ? "" : message);
        mLoaderMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mLoaderMsg.setTextColor(ThemeManager.textMuted(mLight));
        mLoaderMsg.setGravity(Gravity.CENTER);
        mLoaderMsg.setVisibility(TextUtils.isEmpty(message) ? View.GONE : View.VISIBLE);
        body.addView(mLoaderMsg);

        mCard.addView(body);
    }

    private void buildProgressContent(String title, String message, int max) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(UiKit.dp(this, 22), UiKit.dp(this, 22), UiKit.dp(this, 22), UiKit.dp(this, 20));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        mLoaderTitle = new TextView(this);
        mLoaderTitle.setText(TextUtils.isEmpty(title) ? "执行进度" : title);
        mLoaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mLoaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mLoaderTitle.setTextColor(ThemeManager.textPrimary(mLight));
        topRow.addView(mLoaderTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mProgressPct = new TextView(this);
        mProgressPct.setText("0%");
        mProgressPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mProgressPct.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mProgressPct.setTextColor(ThemeManager.accent(mLight));
        topRow.addView(mProgressPct);
        body.addView(topRow);

        mProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgressBar.setMax(max);
        mProgressBar.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            mProgressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(ThemeManager.WECHAT_GREEN));
            mProgressBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(
                    mLight ? 0x1A000000 : 0x24FFFFFF));
        }
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 8));
        barLp.setMargins(0, UiKit.dp(this, 14), 0, UiKit.dp(this, 10));
        body.addView(mProgressBar, barLp);

        mLoaderMsg = new TextView(this);
        mLoaderMsg.setText(message == null ? "" : message);
        mLoaderMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mLoaderMsg.setTextColor(ThemeManager.textMuted(mLight));
        mLoaderMsg.setVisibility(TextUtils.isEmpty(message) ? View.GONE : View.VISIBLE);
        body.addView(mLoaderMsg);

        mCard.addView(body);
    }

    private void buildResultContent(String title, String message, String status) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(UiKit.dp(this, 22), UiKit.dp(this, 24), UiKit.dp(this, 22), UiKit.dp(this, 18));

        OverlayDialogViews.StatusGlyphView glyph = new OverlayDialogViews.StatusGlyphView(this, status);
        body.addView(glyph, new LinearLayout.LayoutParams(UiKit.dp(this, 48), UiKit.dp(this, 48)));

        TextView t = new TextView(this);
        t.setText(TextUtils.isEmpty(title) ? "完成" : title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(mLight));
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, UiKit.dp(this, 14), 0, TextUtils.isEmpty(message) ? 0 : UiKit.dp(this, 6));
        body.addView(t);

        if (!TextUtils.isEmpty(message)) {
            TextView m = new TextView(this);
            m.setText(message);
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            m.setTextColor(ThemeManager.textSecondary(mLight));
            m.setGravity(Gravity.CENTER);
            m.setLineSpacing(UiKit.dp(this, 2), 1f);
            body.addView(m);
        }

        mCard.addView(body);
        LinearLayout footer = makePillFooter();
        TextView okBtn = makePillAction("确定", true, false);
        okBtn.setOnClickListener(v -> finishWithAnimation(1));
        footer.addView(okBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 44)));
        mCard.addView(footer);
    }

    private void buildTextViewContent(String title, final String text) {
        TextView t = new TextView(this);
        t.setText(TextUtils.isEmpty(title) ? "内容" : title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(mLight));
        t.setGravity(Gravity.START);
        t.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 10));
        mCard.addView(t);

        ScrollView scroll = new ScrollView(this);
        TextView body = new TextView(this);
        body.setText(text == null ? "" : text);
        body.setTextIsSelectable(true);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        body.setTextColor(ThemeManager.textPrimary(mLight));
        body.setLineSpacing(UiKit.dp(this, 3), 1f);
        body.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 6), UiKit.dp(this, 20), UiKit.dp(this, 10));
        scroll.addView(body);
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.48f);
        mCard.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (text != null && text.length() > 260) ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = makePillFooter();
        TextView copyBtn = makePillAction("复制", false, false);
        copyBtn.setOnClickListener(v -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("ShortcutX", text == null ? "" : text));
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        btnRow.addView(copyBtn, cLp);
        TextView okBtn = makePillAction("确定", true, false);
        okBtn.setOnClickListener(v -> finishWithAnimation(1));
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
        mCard.addView(btnRow);
    }

    private void buildImagePreviewContent(String title, String message, String imagePath) {
        if (!TextUtils.isEmpty(title)) {
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextColor(ThemeManager.textPrimary(mLight));
            t.setGravity(Gravity.CENTER);
            t.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 16), UiKit.dp(this, 20), UiKit.dp(this, 10));
            mCard.addView(t);
        }

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(UiKit.dp(this, 16), TextUtils.isEmpty(title) ? UiKit.dp(this, 16) : 0,
                UiKit.dp(this, 16), UiKit.dp(this, 14));

        Bitmap bmp = null;
        if (!TextUtils.isEmpty(imagePath)) {
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(imagePath, opts);
                int sample = 1;
                int maxDim = Math.max(opts.outWidth, opts.outHeight);
                while (maxDim / sample > 1280) sample *= 2;
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = sample;
                bmp = BitmapFactory.decodeFile(imagePath, opts);
            } catch (Throwable ignored) {
            }
        }

        if (bmp != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            iv.setAdjustViewBounds(true);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setMaxHeight((int) (getResources().getDisplayMetrics().heightPixels * 0.50f));
            UiKit.applyRoundedOutline(iv, UiKit.dp(this, 12));
            wrap.addView(iv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            TextView err = new TextView(this);
            err.setText("无法加载图片");
            err.setTextColor(ThemeManager.textMuted(mLight));
            err.setGravity(Gravity.CENTER);
            err.setPadding(0, UiKit.dp(this, 28), 0, UiKit.dp(this, 28));
            wrap.addView(err);
        }

        if (!TextUtils.isEmpty(message)) {
            TextView m = new TextView(this);
            m.setText(message);
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            m.setTextColor(ThemeManager.textSecondary(mLight));
            m.setGravity(Gravity.CENTER);
            m.setPadding(0, UiKit.dp(this, 10), 0, 0);
            wrap.addView(m);
        }

        mCard.addView(wrap);
        LinearLayout btnRow = makePillFooter();
        TextView cancelBtn = makePillAction("取消", false, false);
        cancelBtn.setOnClickListener(v -> finishWithAnimation(0));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        btnRow.addView(cancelBtn, cLp);
        TextView okBtn = makePillAction("确定", true, false);
        okBtn.setOnClickListener(v -> finishWithAnimation(1));
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
        mCard.addView(btnRow);
    }

    private void buildCountdownContent(String title, String message, int seconds) {
        mCountdownLeft = seconds;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setPadding(UiKit.dp(this, 22), UiKit.dp(this, 20), UiKit.dp(this, 22), UiKit.dp(this, 18));

        TextView t = new TextView(this);
        t.setText(TextUtils.isEmpty(title) ? "即将执行" : title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(mLight));
        t.setGravity(Gravity.CENTER);
        body.addView(t);

        if (!TextUtils.isEmpty(message)) {
            TextView m = new TextView(this);
            m.setText(message);
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            m.setTextColor(ThemeManager.textSecondary(mLight));
            m.setGravity(Gravity.CENTER);
            m.setPadding(0, UiKit.dp(this, 8), 0, 0);
            body.addView(m);
        }

        final TextView timerTv = new TextView(this);
        timerTv.setText(mCountdownLeft + "s");
        timerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        timerTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerTv.setTextColor(ThemeManager.accent(mLight));
        timerTv.setPadding(0, UiKit.dp(this, 12), 0, 0);
        body.addView(timerTv);
        mCard.addView(body);

        LinearLayout btnRow = makePillFooter();
        TextView cancelBtn = makePillAction("取消", false, false);
        cancelBtn.setOnClickListener(v -> finishWithAnimation(0));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        btnRow.addView(cancelBtn, cLp);
        TextView goBtn = makePillAction("立即执行", true, false);
        goBtn.setOnClickListener(v -> finishWithAnimation(1));
        btnRow.addView(goBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
        mCard.addView(btnRow);

        mCountdownTick = new Runnable() {
            @Override
            public void run() {
                if (mClosing || isFinishing()) return;
                mCountdownLeft--;
                if (mCountdownLeft <= 0) {
                    finishWithAnimation(1);
                } else {
                    timerTv.setText(mCountdownLeft + "s");
                    MAIN_HANDLER.postDelayed(this, 1000);
                }
            }
        };
        MAIN_HANDLER.postDelayed(mCountdownTick, 1000);
    }

    private void buildFormContent(String title) {
        PendingResult pr = peekPending(mReqId);
        List<MenuNode> fields = (pr != null && pr.menuRoots != null) ? pr.menuRoots : new ArrayList<>();

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ThemeManager.textPrimary(mLight));
        t.setGravity(Gravity.CENTER);
        t.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 16), UiKit.dp(this, 20), UiKit.dp(this, 12));
        mCard.addView(t);
        mCard.addView(fullDivider());

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout formBody = new LinearLayout(this);
        formBody.setOrientation(LinearLayout.VERTICAL);
        formBody.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 12), UiKit.dp(this, 18), UiKit.dp(this, 12));

        final List<String> keys = new ArrayList<>();
        final List<Runnable[]> readers = new ArrayList<>();
        final String[] values = new String[fields.size()];

        for (int i = 0; i < fields.size(); i++) {
            final int idx = i;
            final MenuNode f = fields.get(i);
            final String key = !TextUtils.isEmpty(f.key) ? f.key : (TextUtils.isEmpty(f.title) ? "field_" + i : f.title);
            keys.add(key);
            values[i] = f.defaultValue == null ? "" : f.defaultValue;

            if (TYPE_SWITCH.equals(f.type)) {
                final boolean[] state = {parseBool(f.defaultValue, false)};
                values[i] = String.valueOf(state[0]);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
                TextView lbl = new TextView(this);
                lbl.setText(f.title);
                lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                lbl.setTextColor(ThemeManager.textPrimary(mLight));
                row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                final FrameLayout[] swRef = {UiKit.makeToggleSwitch(this, mLight, state[0])};
                row.addView(swRef[0]);
                row.setOnClickListener(v -> {
                    state[0] = !state[0];
                    values[idx] = String.valueOf(state[0]);
                    int trackIdx = row.indexOfChild(swRef[0]);
                    if (trackIdx >= 0) {
                        row.removeViewAt(trackIdx);
                        swRef[0] = UiKit.makeToggleSwitch(this, mLight, state[0]);
                        row.addView(swRef[0], trackIdx);
                    }
                });
                formBody.addView(row);
                readers.add(null);
            } else {
                TextView lbl = new TextView(this);
                lbl.setText(f.title);
                lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                lbl.setTextColor(ThemeManager.textMuted(mLight));
                lbl.setPadding(UiKit.dp(this, 2), UiKit.dp(this, i == 0 ? 0 : 8), 0, UiKit.dp(this, 4));
                formBody.addView(lbl);

                if (TYPE_SLIDER.equals(f.type)) {
                    final double min = f.hasMin ? f.min : 0;
                    final double max = f.hasMax ? f.max : 100;
                    final double step = f.step > 0 ? f.step : 1;
                    final int steps = Math.max(1, (int) Math.round((max - min) / step));
                    final String unit = f.unit == null ? "" : f.unit;
                    double init = min;
                    try { if (!TextUtils.isEmpty(f.defaultValue)) init = Double.parseDouble(f.defaultValue); } catch (Throwable ignored) {}
                    init = Math.max(min, Math.min(max, init));
                    int prog = (int) Math.round((init - min) / step);
                    values[i] = formatNum(min + prog * step);

                    final TextView valTv = new TextView(this);
                    valTv.setText(values[i] + unit);
                    valTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    valTv.setTextColor(ThemeManager.accent(mLight));
                    lbl.setText(f.title + " · " + values[i] + unit);

                    SeekBar bar = new SeekBar(this);
                    bar.setMax(steps);
                    bar.setProgress(prog);
                    bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                            values[idx] = formatNum(min + p * step);
                            lbl.setText(f.title + " · " + values[idx] + unit);
                        }
                        @Override public void onStartTrackingTouch(SeekBar s) {}
                        @Override public void onStopTrackingTouch(SeekBar s) {}
                    });
                    formBody.addView(bar);
                    readers.add(null);
                } else {
                    boolean isPwd = TYPE_PASSWORD.equals(f.type);
                    boolean isNum = TYPE_NUMBER.equals(f.type) || TYPE_DECIMAL.equals(f.type);
                    boolean dec = TYPE_DECIMAL.equals(f.type);
                    final EditText et = makeStyledInput(f.hint, f.defaultValue, isPwd, isNum, dec);
                    if (!isPwd && !isNum && f.multiline && TYPE_INPUT.equals(f.type)) {
                        et.setSingleLine(true);
                    }
                    formBody.addView(et, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    readers.add(new Runnable[]{() -> values[idx] = et.getText().toString()});
                }
            }
        }

        scroll.addView(formBody);
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.54f);
        mCard.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, fields.size() > 4 ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = makePillFooter();
        TextView cancelBtn = makePillAction("取消", false, false);
        cancelBtn.setOnClickListener(v -> finishWithAnimation(-1, null));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
        btnRow.addView(cancelBtn, cLp);
        TextView okBtn = makePillAction("确定", true, false);
        okBtn.setOnClickListener(v -> {
            JSONObject out = new JSONObject();
            for (int i = 0; i < keys.size(); i++) {
                if (readers.get(i) != null) readers.get(i)[0].run();
                try { out.put(keys.get(i), values[i]); } catch (Throwable ignored) {}
            }
            finishWithAnimation(1, out.toString());
        });
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
        mCard.addView(btnRow);
    }

    // =========================================================================
    // Unlimited-Depth Tree Menu & Rich Format Pickers
    // =========================================================================

    private void buildTreeMenuContent(String rootTitle) {
        PendingResult pr = peekPending(mReqId);
        List<MenuNode> roots = (pr != null && pr.menuRoots != null) ? pr.menuRoots : new ArrayList<>();
        MenuNode rootMeta = pr != null ? pr.rootOptions : null;
        mKeepOpen = rootMeta != null && rootMeta.keepOpen;
        mInterceptBack = rootMeta != null && rootMeta.interceptBack;
        mTreeStack.clear();
        mTreeStack.add(new LevelFrame(rootTitle, roots, rootMeta));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10));

        int btnSz = UiKit.dp(this, 36);
        mTreeBackWrap = new FrameLayout(this);
        mTreeBackWrap.setLayoutParams(new LinearLayout.LayoutParams(btnSz, btnSz));
        UiKit.applyPressEffect(mTreeBackWrap, null, mLight, 999);
        NavIconView backIcon = new NavIconView(this, NavIconView.ICON_BACK);
        backIcon.setIconStyle(ThemeManager.textPrimary(mLight), false);
        int iconSz = UiKit.dp(this, 20);
        mTreeBackWrap.addView(backIcon, new FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER));
        mTreeBackWrap.setOnClickListener(v -> popTreeLevel("header"));
        header.addView(mTreeBackWrap);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setGravity(Gravity.CENTER);

        mTreeTitleView = new TextView(this);
        mTreeTitleView.setTextColor(ThemeManager.textPrimary(mLight));
        mTreeTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mTreeTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        mTreeTitleView.setGravity(Gravity.CENTER);
        mTreeTitleView.setMaxLines(1);
        mTreeTitleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mTreeTitleView);

        mTreeCrumbView = new TextView(this);
        mTreeCrumbView.setTextColor(ThemeManager.textMuted(mLight));
        mTreeCrumbView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mTreeCrumbView.setGravity(Gravity.CENTER);
        mTreeCrumbView.setMaxLines(1);
        mTreeCrumbView.setEllipsize(TextUtils.TruncateAt.START);
        mTreeCrumbView.setVisibility(View.GONE);
        titleCol.addView(mTreeCrumbView);

        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(new View(this), new LinearLayout.LayoutParams(btnSz, btnSz));

        mCard.addView(header);
        mCard.addView(fullDivider());

        mTreeScroll = new ScrollView(this);
        mTreeScroll.setVerticalScrollBarEnabled(false);
        mTreeListContainer = new LinearLayout(this);
        mTreeListContainer.setOrientation(LinearLayout.VERTICAL);
        mTreeScroll.addView(mTreeListContainer);
        mCard.addView(mTreeScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mCard.addView(fullDivider());
        mTreeFooter = new LinearLayout(this);
        mTreeFooter.setOrientation(LinearLayout.HORIZONTAL);
        mCard.addView(mTreeFooter, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        renderTreeLevel(0);
    }

    private void renderTreeFooter(boolean confirmMode, MenuNode node, final Runnable onConfirm) {
        mTreeFooter.removeAllViews();
        mTreeFooter.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 10), UiKit.dp(this, 16), UiKit.dp(this, 16));
        final String cancelAction = resolveCancelAction(node);
        final String cancelLabel = (node != null && !TextUtils.isEmpty(node.cancelText))
                ? node.cancelText
                : ("back".equals(cancelAction) ? "返回" : "取消");

        List<ButtonSpec> customBtns = (node != null && node.buttons != null && !node.buttons.isEmpty())
                ? node.buttons
                : ((!mTreeStack.isEmpty() && mTreeStack.get(0).meta != null
                        && mTreeStack.get(0).meta.buttons != null
                        && !mTreeStack.get(0).meta.buttons.isEmpty()
                        && (node == null || node == mTreeStack.get(0).meta))
                    ? mTreeStack.get(0).meta.buttons : null);
        if (customBtns != null && !customBtns.isEmpty()) {
            int gap = UiKit.dp(this, 8);
            for (int i = 0; i < customBtns.size(); i++) {
                final ButtonSpec bs = customBtns.get(i);
                final String act = bs.action == null ? "event" : bs.action.trim().toLowerCase(Locale.ROOT);
                boolean isConfirm = "confirm".equals(act);
                int defaultBg = isConfirm ? ThemeManager.WECHAT_GREEN : (mLight ? 0x0F000000 : 0x1AFFFFFF);
                int bgColor = parseColorOr(bs.bg, defaultBg);
                boolean hasCustomBg = !TextUtils.isEmpty(bs.bg);
                int defaultFg = (isConfirm || (hasCustomBg && Color.alpha(bgColor) > 160))
                        ? 0xFFFFFFFF : ThemeManager.textPrimary(mLight);
                int fgColor = parseColorOr(bs.textColor, defaultFg);
                boolean isBold = bs.bold != null ? bs.bold : isConfirm;

                TextView btn = new TextView(this);
                btn.setText(bs.text == null ? "" : bs.text);
                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, customBtns.size() >= 3 ? 14 : 15);
                if (isBold) btn.setTypeface(Typeface.DEFAULT_BOLD);
                btn.setTextColor(fgColor);
                btn.setGravity(Gravity.CENTER);
                btn.setMaxLines(1);
                btn.setEllipsize(TextUtils.TruncateAt.END);
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setCornerRadius(UiKit.dp(this, 12));
                bg.setColor(bgColor);
                UiKit.applyPressEffect(btn, bg, mLight, 12);
                btn.setAlpha(bs.disabled ? 0.42f : 1f);
                btn.setOnClickListener(v -> {
                    if (bs.disabled) {
                        if (!TextUtils.isEmpty(bs.disabledReason)) {
                            Toast.makeText(this, bs.disabledReason, Toast.LENGTH_SHORT).show();
                        }
                        return;
                    }
                    hideKeyboard(mActiveTreeInput);
                    if ("confirm".equals(act)) {
                        if (onConfirm != null) onConfirm.run();
                    } else if ("cancel".equals(act)) {
                        if ("back".equals(cancelAction)) {
                            popTreeLevel("button");
                        } else if ("intercept".equals(cancelAction) && mKeepOpen) {
                            deliverBackEventToJs("button", "cancel");
                        } else {
                            finishWithAnimation(-1, null);
                        }
                    } else if ("back".equals(act)) {
                        popTreeLevel("button");
                    } else if ("close".equals(act)) {
                        finishWithAnimation(-1, null);
                    } else {
                        JSONObject payload = new JSONObject();
                        try {
                            payload.put("action", "button");
                            payload.put("value", bs.value == null || bs.value.isEmpty() ? bs.text : bs.value);
                            payload.put("title", bs.text == null ? "" : bs.text);
                            payload.put("type", "button");
                            payload.put("depth", mTreeStack.size() + (mEditingNode != null ? 1 : 0));
                            JSONObject vals = new JSONObject();
                            for (java.util.Map.Entry<String, String> e : mCollectedValues.entrySet()) {
                                vals.put(e.getKey(), e.getValue());
                            }
                            payload.put("values", vals);
                        } catch (Throwable ignored) {
                        }
                        finishWithAnimation(1, payload.toString());
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        customBtns.size() == 1 ? ViewGroup.LayoutParams.MATCH_PARENT : 0,
                        UiKit.dp(this, 44),
                        customBtns.size() == 1 ? 0f : 1f);
                if (i < customBtns.size() - 1) lp.setMargins(0, 0, gap, 0);
                mTreeFooter.addView(btn, lp);
            }
            return;
        }

        final boolean showCancel = node == null || node.showCancel;
        if (confirmMode) {
            final String okLabel = (node != null && !TextUtils.isEmpty(node.confirmText))
                    ? node.confirmText : "确定";
            if (showCancel) {
                TextView cancelBtn = makePillAction(cancelLabel, false, false);
                cancelBtn.setOnClickListener(v -> {
                    hideKeyboard(mActiveTreeInput);
                    if ("back".equals(cancelAction)) {
                        popTreeLevel("button");
                    } else if ("intercept".equals(cancelAction) && mKeepOpen) {
                        deliverBackEventToJs("button", "cancel");
                    } else {
                        finishWithAnimation(-1, null);
                    }
                });
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
                cLp.setMargins(0, 0, UiKit.dp(this, 10), 0);
                mTreeFooter.addView(cancelBtn, cLp);
            }
            final boolean disabled = node != null && node.confirmDisabled;
            final String disabledReason = (node != null && !TextUtils.isEmpty(node.confirmDisabledReason))
                    ? node.confirmDisabledReason : "";
            TextView okBtn = makePillAction(okLabel, true, disabled);
            okBtn.setOnClickListener(v -> {
                if (disabled) {
                    if (!disabledReason.isEmpty()) {
                        Toast.makeText(this, disabledReason, Toast.LENGTH_SHORT).show();
                    }
                    return;
                }
                hideKeyboard(mActiveTreeInput);
                if (onConfirm != null) onConfirm.run();
            });
            mTreeFooter.addView(okBtn, new LinearLayout.LayoutParams(
                    showCancel ? 0 : ViewGroup.LayoutParams.MATCH_PARENT,
                    UiKit.dp(this, 44),
                    showCancel ? 1f : 0f));
        } else if (showCancel) {
            TextView cancelBtn = makePillAction(cancelLabel, false, false);
            cancelBtn.setOnClickListener(v -> {
                if ("back".equals(cancelAction)) {
                    popTreeLevel("button");
                } else if ("intercept".equals(cancelAction) && mKeepOpen) {
                    deliverBackEventToJs("button", "cancel");
                } else {
                    finishWithAnimation(-1, null);
                }
            });
            mTreeFooter.addView(cancelBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 44)));
        }
    }

    private String resolveCancelAction(MenuNode node) {
        if (node != null && !TextUtils.isEmpty(node.onCancel)) {
            String a = node.onCancel.trim().toLowerCase(Locale.ROOT);
            if ("back".equals(a) || "close".equals(a) || "intercept".equals(a) || "event".equals(a)) {
                return "event".equals(a) ? "intercept" : a;
            }
        }
        // Inside an interactive step or sub-level, default to going back one level
        if (mEditingNode != null || mTreeStack.size() > 1) return "back";
        return "close";
    }

    private void renderTreeLevel(int animDir) {
        if (mTreeStack.isEmpty()) return;
        mEditingNode = null;
        if (mActiveTreeInput != null) {
            hideKeyboard(mActiveTreeInput);
            mActiveTreeInput = null;
        }

        int depth = mTreeStack.size();
        LevelFrame frame = mTreeStack.get(depth - 1);

        mTreeBackWrap.setVisibility(depth > 1 ? View.VISIBLE : View.INVISIBLE);
        mTreeTitleView.setText(UiKit.parseRichText(frame.title));
        updateBreadcrumb(depth > 1, false);

        mTreeListContainer.removeAllViews();
        List<MenuNode> items = frame.items;
        if (items == null || items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无选项");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(mLight));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 24), UiKit.dp(this, 16), UiKit.dp(this, 24));
            mTreeListContainer.addView(empty);
        } else {
            boolean prevDecorative = true;
            for (int i = 0; i < items.size(); i++) {
                final MenuNode node = items.get(i);
                if (TYPE_DIVIDER.equals(node.type)) {
                    View gap = new View(this);
                    gap.setBackgroundColor(mLight ? 0x0A000000 : 0x12FFFFFF);
                    mTreeListContainer.addView(gap, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 6)));
                    prevDecorative = true;
                    continue;
                }
                if (TYPE_HEADER.equals(node.type)) {
                    if (i > 0 && !prevDecorative) {
                        mTreeListContainer.addView(fullDivider());
                    }
                    TextView hdr = new TextView(this);
                    hdr.setText(UiKit.parseRichText(node.title == null ? "" : node.title));
                    hdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    hdr.setTypeface(Typeface.DEFAULT_BOLD);
                    hdr.setTextColor(ThemeManager.textMuted(mLight));
                    hdr.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 12), UiKit.dp(this, 18), UiKit.dp(this, 5));
                    mTreeListContainer.addView(hdr);
                    prevDecorative = true;
                    continue;
                }
                if (i > 0 && !prevDecorative) mTreeListContainer.addView(UiKit.makeInsetDivider(this, mLight));
                prevDecorative = false;
                final boolean hasSub = !node.isInteractiveLeaf()
                        && node.children != null && !node.children.isEmpty();

                if (TYPE_SWITCH.equals(node.type)) {
                    boolean checked = parseBool(node.defaultValue, false);
                    LinearLayout row = UiKit.makeListRow(
                            this, mLight,
                            node.title == null ? "" : node.title,
                            node.subtitle,
                            null, 0, false
                    );
                    row.addView(UiKit.makeToggleSwitch(this, mLight, checked));
                    row.setOnClickListener(v -> {
                        String nextVal = String.valueOf(!checked);
                        node.defaultValue = nextVal;
                        if (!TextUtils.isEmpty(node.key)) mCollectedValues.put(node.key, nextVal);
                        String act = node.onConfirm == null ? "" : node.onConfirm.trim().toLowerCase(Locale.ROOT);
                        if ("stay".equals(act) || "back".equals(act)) {
                            renderTreeLevel(0);
                        } else {
                            finishWithTreePick(node, nextVal, null);
                        }
                    });
                    mTreeListContainer.addView(row);
                    continue;
                }

                String rightPreview = buildRightPreview(node);
                int rightColor = ThemeManager.textMuted(mLight);
                if (node.checked && (rightPreview == null || rightPreview.isEmpty())) {
                    rightPreview = "✓";
                    rightColor = ThemeManager.accent(mLight);
                }
                boolean showArrow = hasSub || node.isInteractiveLeaf();
                LinearLayout row = UiKit.makeListRow(
                        this, mLight,
                        node.title == null ? "" : node.title,
                        node.subtitle,
                        rightPreview,
                        rightColor,
                        showArrow
                );
                applyNodeRichStyles(row, node);
                row.setOnClickListener(v -> {
                    if (node.isInteractiveLeaf()) {
                        enterInteractiveStep(node);
                    } else if (hasSub) {
                        mTreeStack.add(new LevelFrame(node.title, node.children, node));
                        renderTreeLevel(1);
                    } else {
                        String val = (node.value == null || node.value.isEmpty())
                                ? (node.title == null ? "" : node.title) : node.value;
                        finishWithTreePick(node, val, null);
                    }
                });
                mTreeListContainer.addView(row);
            }
        }

        boolean hasFrameConfirm = frame.meta != null && !TextUtils.isEmpty(frame.meta.confirmText);
        if (hasFrameConfirm) {
            final MenuNode meta = frame.meta;
            renderTreeFooter(true, meta, () -> {
                String val = !TextUtils.isEmpty(meta.value) ? meta.value : meta.confirmText;
                finishWithTreePick(meta, val, null);
            });
        } else {
            renderTreeFooter(false, frame.meta, null);
        }
        final int prevScrollY = mTreeScroll.getScrollY();
        capScrollHeight(items != null && items.size() > 7);
        if (animDir == 0) {
            mTreeScroll.post(() -> mTreeScroll.scrollTo(0, prevScrollY));
        } else {
            mTreeScroll.scrollTo(0, 0);
        }
        animateTreeContainer(animDir);
    }

    private void applyNodeRichStyles(LinearLayout row, MenuNode node) {
        if (row == null || node == null) return;
        if (row.getChildCount() > 0 && row.getChildAt(0) instanceof LinearLayout) {
            LinearLayout left = (LinearLayout) row.getChildAt(0);
            if (left.getChildCount() > 0 && left.getChildAt(0) instanceof TextView) {
                UiKit.applyTextStyle((TextView) left.getChildAt(0),
                        node.titleColor, node.titleBold, node.titleItalic,
                        node.titleUnderline, node.titleStrike);
            }
            if (left.getChildCount() > 1 && left.getChildAt(1) instanceof TextView) {
                UiKit.applyTextStyle((TextView) left.getChildAt(1),
                        node.subtitleColor, node.subtitleBold, node.subtitleItalic,
                        false, false);
            }
        }
        // Right value TextView sits right after `left` when present
        if (row.getChildCount() > 1 && row.getChildAt(1) instanceof TextView) {
            TextView rightTv = (TextView) row.getChildAt(1);
            if (!"›".equals(String.valueOf(rightTv.getText()))) {
                UiKit.applyTextStyle(rightTv,
                        node.rightColor, node.rightBold, node.rightItalic,
                        false, false);
            }
        }
    }

    private String buildRightPreview(MenuNode node) {
        if (node.rightText != null && !node.rightText.isEmpty()) return node.rightText;
        String def = node.defaultValue == null ? "" : node.defaultValue.replace('\n', ' ');
        if (TYPE_PASSWORD.equals(node.type)) return def.isEmpty() ? "" : "••••";
        if (TYPE_SLIDER.equals(node.type)) {
            if (def.isEmpty()) def = formatNum(node.min);
            return def + (node.unit == null ? "" : node.unit);
        }
        if (TYPE_RATING.equals(node.type)) {
            int max = node.hasMax ? (int) node.max : 5;
            return def.isEmpty() ? "" : def + "/" + max;
        }
        if (TYPE_MULTI.equals(node.type)) {
            if (node.options != null) return node.options.size() + " 项";
            return "";
        }
        if (TYPE_FORM.equals(node.type)) {
            return "";
        }
        if (TYPE_IMAGE.equals(node.type)) {
            return "";
        }
        return def;
    }

    private void enterInteractiveStep(final MenuNode node) {
        mEditingNode = node;
        mTreeBackWrap.setVisibility(View.VISIBLE);
        mTreeTitleView.setText(node.title == null ? "设置" : node.title);
        updateBreadcrumb(true, true);
        mTreeListContainer.removeAllViews();

        switch (node.type) {
            case TYPE_DATE:
                renderDateStep(node);
                break;
            case TYPE_TIME:
                renderTimeStep(node);
                break;
            case TYPE_DATETIME:
                renderDateTimeStep(node);
                break;
            case TYPE_SLIDER:
                renderSliderStep(node);
                break;
            case TYPE_MULTI:
                renderMultiStep(node);
                break;
            case TYPE_SELECT:
                renderSelectStep(node);
                break;
            case TYPE_FORM:
                renderFormStep(node);
                break;
            case TYPE_COLOR:
                renderColorStep(node);
                break;
            case TYPE_IMAGE:
                renderImageStep(node);
                break;
            case TYPE_RATING:
                renderRatingStep(node);
                break;
            case TYPE_PASSWORD:
                renderTextStep(node, true, false, false);
                break;
            case TYPE_NUMBER:
                renderTextStep(node, false, true, false);
                break;
            case TYPE_DECIMAL:
                renderTextStep(node, false, true, true);
                break;
            default:
                renderTextStep(node, false, false, false);
                break;
        }

        mTreeScroll.scrollTo(0, 0);
        animateTreeContainer(1);
    }

    private void renderTextStep(final MenuNode node, boolean isPassword, boolean isNumber, boolean allowDecimal) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        final EditText input = makeStyledInput(node.hint, node.defaultValue, isPassword, isNumber, allowDecimal);
        if (!isPassword && !isNumber && node.multiline) {
            input.setSingleLine(false);
            input.setMinLines(2);
            input.setMaxLines(6);
            input.setGravity(Gravity.TOP | Gravity.START);
        }
        mActiveTreeInput = input;
        wrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.END);
        tools.setPadding(0, UiKit.dp(this, 6), 0, 0);

        if (isPassword) {
            final boolean[] shown = {false};
            TextView toggle = makeToolLink("显示密码");
            toggle.setOnClickListener(v -> {
                shown[0] = !shown[0];
                int sel = input.getSelectionEnd();
                input.setInputType(shown[0]
                        ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                        : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
                input.setSelection(Math.max(0, sel));
                toggle.setText(shown[0] ? "隐藏密码" : "显示密码");
            });
            tools.addView(toggle);
        }

        TextView clearLink = makeToolLink("清空");
        clearLink.setOnClickListener(v -> {
            input.setText("");
            input.requestFocus();
        });
        tools.addView(clearLink);
        wrap.addView(tools);

        if (isNumber && (node.hasMin || node.hasMax)) {
            TextView rangeHint = new TextView(this);
            String minS = node.hasMin ? formatNum(node.min) : "-∞";
            String maxS = node.hasMax ? formatNum(node.max) : "+∞";
            rangeHint.setText("范围 " + minS + " ~ " + maxS);
            rangeHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            rangeHint.setTextColor(ThemeManager.textMuted(mLight));
            rangeHint.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 2), 0, 0);
            wrap.addView(rangeHint);
        }

        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        renderTreeFooter(true, node, () -> {
            String text = input.getText().toString();
            if (isNumber && !text.trim().isEmpty()) {
                try {
                    double v = Double.parseDouble(text.trim());
                    if (node.hasMin && v < node.min) {
                        Toast.makeText(this, "不能小于 " + formatNum(node.min), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (node.hasMax && v > node.max) {
                        Toast.makeText(this, "不能大于 " + formatNum(node.max), Toast.LENGTH_SHORT).show();
                        return;
                    }
                } catch (NumberFormatException e) {
                    Toast.makeText(this, "请输入有效数字", Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            finishWithTreePick(node, text, null);
        });

        input.postDelayed(() -> {
            input.requestFocus();
            showKeyboard(input);
        }, 120);
    }

    private void renderDateStep(final MenuNode node) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        final Calendar cal = parseCalendar(node.defaultValue, "yyyy-MM-dd", "yyyy/MM/dd");
        final DatePicker dp = inflateDatePicker();
        dp.init(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH), null);
        wrap.addView(dp, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        renderTreeFooter(true, node, () -> {
            Calendar out = Calendar.getInstance();
            out.set(dp.getYear(), dp.getMonth(), dp.getDayOfMonth(), 0, 0, 0);
            String fmt = TextUtils.isEmpty(node.format) ? "yyyy-MM-dd" : node.format;
            finishWithTreePick(node, formatDate(out.getTime(), fmt), null);
        });
    }

    private void renderTimeStep(final MenuNode node) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        final Calendar cal = parseCalendar(node.defaultValue, "HH:mm:ss", "HH:mm");
        final TimePicker tp = inflateTimePicker();
        tp.setIs24HourView(true);
        setTimePicker(tp, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
        wrap.addView(tp, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        renderTreeFooter(true, node, () -> {
            Calendar out = Calendar.getInstance();
            out.set(Calendar.HOUR_OF_DAY, getTimePickerHour(tp));
            out.set(Calendar.MINUTE, getTimePickerMinute(tp));
            out.set(Calendar.SECOND, 0);
            String fmt = TextUtils.isEmpty(node.format) ? "HH:mm" : node.format;
            finishWithTreePick(node, formatDate(out.getTime(), fmt), null);
        });
    }

    private void renderDateTimeStep(final MenuNode node) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        final Calendar cal = parseCalendar(node.defaultValue,
                "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/MM/dd HH:mm", "yyyy-MM-dd'T'HH:mm");

        final DatePicker dp = inflateDatePicker();
        dp.init(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH), null);
        wrap.addView(dp, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View sep = new View(this);
        sep.setBackgroundColor(ThemeManager.divider(mLight));
        LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        sepLp.setMargins(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 6));
        wrap.addView(sep, sepLp);

        final TimePicker tp = inflateTimePicker();
        tp.setIs24HourView(true);
        setTimePicker(tp, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
        wrap.addView(tp, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mTreeListContainer.addView(wrap);
        capScrollHeight(true);
        renderTreeFooter(true, node, () -> {
            Calendar out = Calendar.getInstance();
            out.set(dp.getYear(), dp.getMonth(), dp.getDayOfMonth(),
                    getTimePickerHour(tp), getTimePickerMinute(tp), 0);
            String fmt = TextUtils.isEmpty(node.format) ? "yyyy-MM-dd HH:mm" : node.format;
            finishWithTreePick(node, formatDate(out.getTime(), fmt), null);
        });
    }

    private void renderSliderStep(final MenuNode node) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        final double min = node.hasMin ? node.min : 0;
        final double max = node.hasMax ? node.max : 100;
        final double step = node.step > 0 ? node.step : 1;
        final int stepsCount = Math.max(1, (int) Math.round((max - min) / step));
        final String unit = node.unit == null ? "" : node.unit;

        double initial = min;
        if (!TextUtils.isEmpty(node.defaultValue)) {
            try {
                initial = Double.parseDouble(node.defaultValue.trim());
            } catch (Throwable ignored) {
            }
        }
        initial = Math.max(min, Math.min(max, initial));
        final int[] currentIdx = {(int) Math.round((initial - min) / step)};

        final TextView readout = new TextView(this);
        readout.setText(formatNum(min + currentIdx[0] * step) + unit);
        readout.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        readout.setTypeface(Typeface.DEFAULT_BOLD);
        readout.setTextColor(ThemeManager.accent(mLight));
        readout.setGravity(Gravity.CENTER);
        readout.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 14));
        wrap.addView(readout);

        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView minusBtn = makeStepperBtn("−");
        final SeekBar bar = new SeekBar(this);
        bar.setMax(stepsCount);
        bar.setProgress(currentIdx[0]);
        TextView plusBtn = makeStepperBtn("+");

        ctrlRow.addView(minusBtn);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        barLp.setMargins(UiKit.dp(this, 6), 0, UiKit.dp(this, 6), 0);
        ctrlRow.addView(bar, barLp);
        ctrlRow.addView(plusBtn);
        wrap.addView(ctrlRow);

        LinearLayout rangeRow = new LinearLayout(this);
        rangeRow.setOrientation(LinearLayout.HORIZONTAL);
        rangeRow.setPadding(UiKit.dp(this, 36), UiKit.dp(this, 4), UiKit.dp(this, 36), 0);
        TextView minTv = new TextView(this);
        minTv.setText(formatNum(min) + unit);
        minTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        minTv.setTextColor(ThemeManager.textMuted(mLight));
        rangeRow.addView(minTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView maxTv = new TextView(this);
        maxTv.setText(formatNum(max) + unit);
        maxTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        maxTv.setTextColor(ThemeManager.textMuted(mLight));
        rangeRow.addView(maxTv);
        wrap.addView(rangeRow);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                currentIdx[0] = progress;
                readout.setText(formatNum(min + progress * step) + unit);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        minusBtn.setOnClickListener(v -> {
            if (currentIdx[0] > 0) bar.setProgress(currentIdx[0] - 1);
        });
        plusBtn.setOnClickListener(v -> {
            if (currentIdx[0] < stepsCount) bar.setProgress(currentIdx[0] + 1);
        });

        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        renderTreeFooter(true, node, () -> finishWithTreePick(node, formatNum(min + currentIdx[0] * step), null));
    }

    private void renderMultiStep(final MenuNode node) {
        final List<String> opts = node.options != null ? node.options : new ArrayList<>();
        final Set<String> selected = new LinkedHashSet<>();
        if (!TextUtils.isEmpty(node.defaultValue)) {
            String raw = node.defaultValue.trim();
            if (raw.startsWith("[")) {
                try {
                    JSONArray arr = new JSONArray(raw);
                    for (int i = 0; i < arr.length(); i++) selected.add(arr.optString(i, ""));
                } catch (Throwable ignored) {
                }
            } else {
                for (String p : raw.split(",")) {
                    if (!p.trim().isEmpty()) selected.add(p.trim());
                }
            }
        }

        final String baseTitle = node.title == null ? "" : node.title;
        final Runnable updateMultiTitle = () -> {
            if (node.showSelectedCount) {
                mTreeTitleView.setText(UiKit.parseRichText(baseTitle + "（已选 " + selected.size() + "）"));
            }
        };
        updateMultiTitle.run();

        if (opts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无可选项");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(mLight));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 24), UiKit.dp(this, 16), UiKit.dp(this, 24));
            mTreeListContainer.addView(empty);
        } else {
            for (int i = 0; i < opts.size(); i++) {
                if (i > 0) mTreeListContainer.addView(UiKit.makeInsetDivider(this, mLight));
                final String label = opts.get(i);
                final LinearLayout row = UiKit.makeListRow(
                        this, mLight, label, null,
                        null, ThemeManager.accent(mLight), false
                );
                final TextView mark = new TextView(this);
                mark.setText(selected.contains(label) ? "✓" : "");
                mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                mark.setTypeface(Typeface.DEFAULT_BOLD);
                mark.setTextColor(ThemeManager.accent(mLight));
                mark.setGravity(Gravity.CENTER);
                mark.setMinWidth(UiKit.dp(this, 22));
                row.addView(mark);
                row.setOnClickListener(v -> {
                    if (selected.contains(label)) selected.remove(label);
                    else selected.add(label);
                    mark.setText(selected.contains(label) ? "✓" : "");
                    updateMultiTitle.run();
                });
                mTreeListContainer.addView(row);
            }
        }

        capScrollHeight(opts.size() > 7);
        renderTreeFooter(true, node, () -> {
            JSONArray arr = new JSONArray();
            for (String s : selected) arr.put(s);
            finishWithTreePick(node, arr.toString(), arr);
        });
    }

    private void renderSelectStep(final MenuNode node) {
        final List<String> opts = node.options != null ? node.options : new ArrayList<>();
        final String current = node.defaultValue == null ? "" : node.defaultValue;

        if (opts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无可选项");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(ThemeManager.textMuted(mLight));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 24), UiKit.dp(this, 16), UiKit.dp(this, 24));
            mTreeListContainer.addView(empty);
        } else {
            for (int i = 0; i < opts.size(); i++) {
                if (i > 0) mTreeListContainer.addView(UiKit.makeInsetDivider(this, mLight));
                final String label = opts.get(i);
                boolean chosen = label.equals(current);
                LinearLayout row = UiKit.makeListRow(
                        this, mLight, label, null,
                        chosen ? "✓" : "",
                        ThemeManager.accent(mLight), false
                );
                row.setOnClickListener(v -> finishWithTreePick(node, label, null));
                mTreeListContainer.addView(row);
            }
        }

        capScrollHeight(opts.size() > 7);
        renderTreeFooter(false, node, null);
    }

    private void renderFormStep(final MenuNode node) {
        final List<MenuNode> fields = node.fields != null ? node.fields : new ArrayList<>();
        LinearLayout formBody = new LinearLayout(this);
        formBody.setOrientation(LinearLayout.VERTICAL);
        formBody.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 12), UiKit.dp(this, 18), UiKit.dp(this, 12));

        addSubtitleIfPresent(formBody, node);

        final List<String> keys = new ArrayList<>();
        final List<Runnable> readers = new ArrayList<>();
        final String[] values = new String[fields.size()];

        for (int i = 0; i < fields.size(); i++) {
            final int idx = i;
            final MenuNode f = fields.get(i);
            final String key = !TextUtils.isEmpty(f.key)
                    ? f.key : (TextUtils.isEmpty(f.title) ? "field_" + i : f.title);
            keys.add(key);
            // Prefer previously collected value so reopening the form preserves edits
            String initVal = mCollectedValues.containsKey(key)
                    ? mCollectedValues.get(key)
                    : (f.defaultValue == null ? "" : f.defaultValue);
            values[i] = initVal;

            if (TYPE_SWITCH.equals(f.type)) {
                final boolean[] state = {parseBool(initVal, false)};
                values[i] = String.valueOf(state[0]);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
                TextView lbl = new TextView(this);
                lbl.setText(f.title);
                lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                lbl.setTextColor(ThemeManager.textPrimary(mLight));
                row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                final FrameLayout[] swRef = {UiKit.makeToggleSwitch(this, mLight, state[0])};
                row.addView(swRef[0]);
                row.setOnClickListener(v -> {
                    state[0] = !state[0];
                    values[idx] = String.valueOf(state[0]);
                    int trackIdx = row.indexOfChild(swRef[0]);
                    if (trackIdx >= 0) {
                        row.removeViewAt(trackIdx);
                        swRef[0] = UiKit.makeToggleSwitch(this, mLight, state[0]);
                        row.addView(swRef[0], trackIdx);
                    }
                });
                formBody.addView(row);
                readers.add(null);
            } else {
                final TextView lbl = new TextView(this);
                lbl.setText(f.title);
                lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                lbl.setTextColor(ThemeManager.textMuted(mLight));
                lbl.setPadding(UiKit.dp(this, 2), UiKit.dp(this, i == 0 ? 0 : 8), 0, UiKit.dp(this, 4));
                formBody.addView(lbl);

                if (TYPE_SLIDER.equals(f.type)) {
                    final double min = f.hasMin ? f.min : 0;
                    final double max = f.hasMax ? f.max : 100;
                    final double step = f.step > 0 ? f.step : 1;
                    final int steps = Math.max(1, (int) Math.round((max - min) / step));
                    final String unit = f.unit == null ? "" : f.unit;
                    double init = min;
                    try {
                        if (!TextUtils.isEmpty(initVal)) init = Double.parseDouble(initVal);
                    } catch (Throwable ignored) {
                    }
                    init = Math.max(min, Math.min(max, init));
                    int prog = (int) Math.round((init - min) / step);
                    values[i] = formatNum(min + prog * step);
                    lbl.setText(f.title + " · " + values[i] + unit);

                    SeekBar bar = new SeekBar(this);
                    bar.setMax(steps);
                    bar.setProgress(prog);
                    bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                            values[idx] = formatNum(min + p * step);
                            lbl.setText(f.title + " · " + values[idx] + unit);
                        }
                        @Override public void onStartTrackingTouch(SeekBar s) {}
                        @Override public void onStopTrackingTouch(SeekBar s) {}
                    });
                    formBody.addView(bar);
                    readers.add(null);
                } else {
                    boolean isPwd = TYPE_PASSWORD.equals(f.type);
                    boolean isNum = TYPE_NUMBER.equals(f.type) || TYPE_DECIMAL.equals(f.type);
                    boolean dec = TYPE_DECIMAL.equals(f.type);
                    final EditText et = makeStyledInput(f.hint, initVal, isPwd, isNum, dec);
                    if (!isPwd && !isNum && !f.multiline) {
                        et.setSingleLine(true);
                    } else if (!isPwd && !isNum) {
                        et.setSingleLine(true);
                    }
                    if (mActiveTreeInput == null) mActiveTreeInput = et;
                    formBody.addView(et, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    readers.add(() -> values[idx] = et.getText().toString());
                }
            }
        }

        mTreeListContainer.addView(formBody);
        capScrollHeight(fields.size() > 4);
        renderTreeFooter(true, node, () -> {
            JSONObject obj = new JSONObject();
            for (int i = 0; i < keys.size(); i++) {
                if (readers.get(i) != null) readers.get(i).run();
                String k = keys.get(i);
                String v = values[i];
                mCollectedValues.put(k, v);
                fields.get(i).defaultValue = v;
                try {
                    obj.put(k, v);
                } catch (Throwable ignored) {
                }
            }
            finishWithTreePick(node, obj.toString(), null);
        });
    }

    private void renderColorStep(final MenuNode node) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        String initialHex = TextUtils.isEmpty(node.defaultValue) ? "#07C160" : node.defaultValue.trim();
        int initialColor = 0xFF07C160;
        try {
            initialColor = Color.parseColor(initialHex);
        } catch (Throwable ignored) {
        }

        final View preview = new View(this);
        preview.setBackground(UiKit.pill(this, initialColor, ThemeManager.divider(mLight)));
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 36));
        pvLp.setMargins(0, 0, 0, UiKit.dp(this, 12));
        wrap.addView(preview, pvLp);

        final EditText hexInput = makeStyledInput("#RRGGBB", String.format(Locale.US, "#%06X", initialColor & 0xFFFFFF),
                false, false, false);
        mActiveTreeInput = hexInput;

        // 2 rows x 6 preset color circles
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            row.setPadding(0, 0, 0, UiKit.dp(this, 10));
            for (int c = 0; c < 6; c++) {
                final int color = COLOR_PRESETS[r * 6 + c];
                View dot = new View(this);
                int sz = UiKit.dp(this, 32);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sz, sz);
                dlp.setMargins(UiKit.dp(this, 6), 0, UiKit.dp(this, 6), 0);
                dot.setBackground(UiKit.pill(this, color, 0x22000000));
                dot.setOnClickListener(v -> {
                    String hex = String.format(Locale.US, "#%06X", color & 0xFFFFFF);
                    hexInput.setText(hex);
                    hexInput.setSelection(hex.length());
                    preview.setBackground(UiKit.pill(this, color, ThemeManager.divider(mLight)));
                });
                row.addView(dot, dlp);
            }
            wrap.addView(row);
        }

        wrap.addView(hexInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        renderTreeFooter(true, node, () -> {
            String hex = hexInput.getText().toString().trim();
            if (!hex.startsWith("#")) hex = "#" + hex;
            try {
                int parsed = Color.parseColor(hex);
                finishWithTreePick(node, String.format(Locale.US, "#%06X", parsed & 0xFFFFFF), null);
            } catch (Throwable t) {
                Toast.makeText(this, "颜色格式应为 #RRGGBB", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void renderImageStep(final MenuNode node) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 12), UiKit.dp(this, 16), UiKit.dp(this, 14));

        String path = !TextUtils.isEmpty(node.imagePath) ? node.imagePath : node.defaultValue;
        Bitmap bmp = null;
        if (!TextUtils.isEmpty(path)) {
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, opts);
                int sample = 1;
                int maxDim = Math.max(opts.outWidth, opts.outHeight);
                while (maxDim / sample > 1280) sample *= 2;
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = sample;
                bmp = BitmapFactory.decodeFile(path, opts);
            } catch (Throwable ignored) {
            }
        }

        if (bmp != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            iv.setAdjustViewBounds(true);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setMaxHeight((int) (getResources().getDisplayMetrics().heightPixels * 0.50f));
            UiKit.applyRoundedOutline(iv, UiKit.dp(this, 12));
            wrap.addView(iv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            TextView err = new TextView(this);
            err.setText("无法加载图片");
            err.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            err.setTextColor(ThemeManager.textMuted(mLight));
            err.setGravity(Gravity.CENTER);
            err.setPadding(0, UiKit.dp(this, 32), 0, UiKit.dp(this, 32));
            wrap.addView(err);
        }

        if (!TextUtils.isEmpty(node.subtitle)) {
            TextView m = new TextView(this);
            m.setText(UiKit.parseRichText(node.subtitle));
            m.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            m.setTextColor(ThemeManager.textSecondary(mLight));
            m.setGravity(Gravity.CENTER);
            m.setPadding(0, UiKit.dp(this, 10), 0, 0);
            wrap.addView(m);
        }

        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        boolean hasConfirm = !TextUtils.isEmpty(node.confirmText);
        if (hasConfirm) {
            renderTreeFooter(true, node, () -> {
                String val = !TextUtils.isEmpty(node.value) ? node.value : (path == null ? "" : path);
                finishWithTreePick(node, val, null);
            });
        } else {
            renderTreeFooter(false, node, null);
        }
    }

    private void renderRatingStep(final MenuNode node) {
        LinearLayout wrap = makeStepPadding();
        addSubtitleIfPresent(wrap, node);

        final int max = node.hasMax ? Math.max(2, Math.min(10, (int) node.max)) : 5;
        int init = 0;
        if (!TextUtils.isEmpty(node.defaultValue)) {
            try {
                init = Integer.parseInt(node.defaultValue.trim());
            } catch (Throwable ignored) {
            }
        }
        final int[] chosen = {Math.max(0, Math.min(max, init))};

        final TextView label = new TextView(this);
        label.setText(chosen[0] > 0 ? chosen[0] + " / " + max : "请选择评分");
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setTextColor(ThemeManager.accent(mLight));
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 14));
        wrap.addView(label);

        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        final TextView[] buttons = new TextView[max];
        for (int i = 0; i < max; i++) {
            final int score = i + 1;
            TextView btn = new TextView(this);
            btn.setText(String.valueOf(score));
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setGravity(Gravity.CENTER);
            int sz = UiKit.dp(this, 36);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
            lp.setMargins(UiKit.dp(this, 4), 0, UiKit.dp(this, 4), 0);
            btn.setLayoutParams(lp);
            buttons[i] = btn;
            btn.setOnClickListener(v -> {
                chosen[0] = score;
                label.setText(score + " / " + max);
                refreshRatingButtons(buttons, score);
            });
            row.addView(btn);
        }
        refreshRatingButtons(buttons, chosen[0]);
        wrap.addView(row);

        mTreeListContainer.addView(wrap);
        capScrollHeight(false);
        renderTreeFooter(true, node, () -> finishWithTreePick(node, String.valueOf(chosen[0]), null));
    }

    private void refreshRatingButtons(TextView[] buttons, int selected) {
        for (int i = 0; i < buttons.length; i++) {
            boolean active = (i + 1) <= selected;
            buttons[i].setTextColor(active ? 0xFFFFFFFF : ThemeManager.textSecondary(mLight));
            buttons[i].setBackground(UiKit.pill(this,
                    active ? ThemeManager.WECHAT_GREEN : ThemeManager.subtleFill(mLight), 0));
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private DatePicker inflateDatePicker() {
        ContextThemeWrapper themed = new ContextThemeWrapper(this,
                mLight ? android.R.style.Theme_DeviceDefault_Light_Dialog
                        : android.R.style.Theme_DeviceDefault_Dialog);
        return (DatePicker) LayoutInflater.from(themed).inflate(R.layout.picker_date_spinner, null, false);
    }

    private TimePicker inflateTimePicker() {
        ContextThemeWrapper themed = new ContextThemeWrapper(this,
                mLight ? android.R.style.Theme_DeviceDefault_Light_Dialog
                        : android.R.style.Theme_DeviceDefault_Dialog);
        return (TimePicker) LayoutInflater.from(themed).inflate(R.layout.picker_time_spinner, null, false);
    }

    private LinearLayout makeStepPadding() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 14), UiKit.dp(this, 18), UiKit.dp(this, 14));
        return wrap;
    }

    private void addSubtitleIfPresent(LinearLayout wrap, MenuNode node) {
        if (!TextUtils.isEmpty(node.subtitle)) {
            TextView sub = new TextView(this);
            sub.setText(node.subtitle);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            sub.setTextColor(ThemeManager.textMuted(mLight));
            sub.setPadding(UiKit.dp(this, 2), 0, UiKit.dp(this, 2), UiKit.dp(this, 8));
            wrap.addView(sub);
        }
    }

    private EditText makeStyledInput(
            String hint, String defaultValue, boolean isPassword, boolean isNumber, boolean allowDecimal
    ) {
        EditText input = new EditText(this);
        input.setHint(TextUtils.isEmpty(hint) ? "请输入" : hint);
        input.setHintTextColor(ThemeManager.textMuted(mLight));
        input.setTextColor(ThemeManager.textPrimary(mLight));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
        input.setBackground(UiKit.glassSurface(this,
                mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                ThemeManager.divider(mLight), 12));
        if (isPassword) {
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        } else if (isNumber) {
            input.setSingleLine(true);
            input.setInputType(allowDecimal
                    ? (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED)
                    : (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED));
        }
        String def = defaultValue == null ? "" : defaultValue;
        input.setText(def);
        input.setSelection(def.length());
        return input;
    }

    private TextView makeToolLink(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(ThemeManager.textMuted(mLight));
        tv.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 4), UiKit.dp(this, 4), UiKit.dp(this, 4));
        UiKit.applyPressEffect(tv, null, mLight, 6);
        return tv;
    }

    private TextView makeStepperBtn(String symbol) {
        TextView tv = new TextView(this);
        tv.setText(symbol);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tv.setTextColor(ThemeManager.textPrimary(mLight));
        tv.setGravity(Gravity.CENTER);
        int sz = UiKit.dp(this, 32);
        tv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        UiKit.applyPressEffect(tv, UiKit.pill(this, ThemeManager.subtleFill(mLight), 0), mLight, 999);
        return tv;
    }

    private void updateBreadcrumb(boolean show, boolean includeTop) {
        if (!show) {
            mTreeCrumbView.setVisibility(View.GONE);
            return;
        }
        if (mEditingNode != null && !mEditingNode.showBreadcrumb) {
            mTreeCrumbView.setVisibility(View.GONE);
            return;
        }
        if (!mTreeStack.isEmpty()) {
            MenuNode rootMeta = mTreeStack.get(0).meta;
            if (rootMeta != null && !rootMeta.showBreadcrumb) {
                mTreeCrumbView.setVisibility(View.GONE);
                return;
            }
            MenuNode topMeta = mTreeStack.get(mTreeStack.size() - 1).meta;
            if (topMeta != null && !topMeta.showBreadcrumb) {
                mTreeCrumbView.setVisibility(View.GONE);
                return;
            }
        }
        int end = includeTop ? mTreeStack.size() : mTreeStack.size() - 1;
        StringBuilder crumb = new StringBuilder();
        for (int i = 0; i < end; i++) {
            if (i > 0) crumb.append(" / ");
            crumb.append(mTreeStack.get(i).title);
        }
        mTreeCrumbView.setText(crumb.toString());
        mTreeCrumbView.setVisibility(crumb.length() > 0 ? View.VISIBLE : View.GONE);
    }

    private void capScrollHeight(boolean cap) {
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.56f);
        ViewGroup.LayoutParams slp = mTreeScroll.getLayoutParams();
        slp.height = cap ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT;
        mTreeScroll.setLayoutParams(slp);
    }

    private void animateTreeContainer(int animDir) {
        mTreeListContainer.animate().cancel();
        if (animDir != 0) {
            float startX = animDir > 0 ? UiKit.dp(this, 18) : -UiKit.dp(this, 18);
            mTreeListContainer.setAlpha(0.88f);
            mTreeListContainer.setTranslationX(startX);
            mTreeListContainer.animate()
                    .alpha(1f).translationX(0f)
                    .setDuration(140)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        } else {
            mTreeListContainer.setAlpha(1f);
            mTreeListContainer.setTranslationX(0f);
        }
    }

    private void showKeyboard(View v) {
        if (v == null) return;
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {
        }
    }

    private void hideKeyboard(View v) {
        if (v == null) return;
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

    private void popTreeLevel(String source) {
        if (mKeepOpen && mInterceptBack && (mEditingNode != null || mTreeStack.size() > 1)) {
            deliverBackEventToJs(source);
            return;
        }
        if (mEditingNode != null) {
            renderTreeLevel(-1);
            return;
        }
        if (mTreeStack.size() > 1) {
            mTreeStack.remove(mTreeStack.size() - 1);
            renderTreeLevel(-1);
        } else {
            finishWithAnimation(-1, null);
        }
    }

    private void deliverBackEventToJs(String source) {
        deliverBackEventToJs(source, "back");
    }

    private void deliverBackEventToJs(String source, String actionName) {
        if (mDelivered) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("action", actionName);
            obj.put("source", source == null ? "unknown" : source);
            obj.put("value", "cancel".equals(actionName) ? "cancel" : "__back__");
            obj.put("type", actionName);
            String curTitle = mEditingNode != null
                    ? (mEditingNode.title == null ? "" : mEditingNode.title)
                    : (mTreeStack.isEmpty() ? "" : mTreeStack.get(mTreeStack.size() - 1).title);
            obj.put("title", curTitle);
            obj.put("depth", mTreeStack.size() + (mEditingNode != null ? 1 : 0));
            if (mEditingNode != null && !TextUtils.isEmpty(mEditingNode.key)) {
                obj.put("key", mEditingNode.key);
            }
            JSONArray path = new JSONArray();
            for (int i = 1; i < mTreeStack.size(); i++) {
                path.put(mTreeStack.get(i).title);
            }
            if (mEditingNode != null && mEditingNode.title != null) {
                path.put(mEditingNode.title);
            }
            obj.put("path", path);
            if (!mCollectedValues.isEmpty()) {
                JSONObject valsObj = new JSONObject();
                for (Map.Entry<String, String> e : mCollectedValues.entrySet()) {
                    valsObj.put(e.getKey(), e.getValue());
                }
                obj.put("values", valsObj);
            }
            mDelivered = true;
            finishResult(mReqId, 1, obj.toString());
        } catch (Throwable t) {
            mDelivered = true;
            finishResult(mReqId, 1, "__back__");
        }
    }

    private void finishWithTreePick(MenuNode node, String value, JSONArray selectedArr) {
        String title = node.title == null ? "" : node.title;
        String safeVal = value == null ? "" : value;

        // Save edited/picked value so returning to parent reflects it immediately
        if (node.isInteractiveLeaf()) {
            node.defaultValue = safeVal;
            if (!TextUtils.isEmpty(node.key)) {
                mCollectedValues.put(node.key, safeVal);
            }
        } else if (!mTreeStack.isEmpty()) {
            // If a leaf item inside a submenu has onConfirm:'back', propagate to parent submenu's key/preview
            LevelFrame current = mTreeStack.get(mTreeStack.size() - 1);
            if (current.meta != null && !TextUtils.isEmpty(current.meta.key)
                    && "back".equals(node.onConfirm == null ? "" : node.onConfirm.trim().toLowerCase(Locale.ROOT))) {
                current.meta.defaultValue = title;
                mCollectedValues.put(current.meta.key, safeVal);
            }
        }

        // Script-defined confirm behavior: "back" returns to parent list, "stay" keeps current step open
        String onConfirm = node.onConfirm == null ? "" : node.onConfirm.trim().toLowerCase(Locale.ROOT);
        if ("back".equals(onConfirm) && (mEditingNode != null || mTreeStack.size() > 1)) {
            if (mEditingNode != null) {
                renderTreeLevel(-1);
            } else {
                popTreeLevel("confirm_back");
            }
            return;
        }
        if ("stay".equals(onConfirm)) {
            return;
        }

        try {
            JSONObject obj = new JSONObject();
            obj.put("value", safeVal);
            obj.put("title", title);
            obj.put("type", node.type);
            if (node.isInteractiveLeaf()) {
                obj.put("text", safeVal);
            }
            String k = (node.key != null && !node.key.isEmpty()) ? node.key : null;
            if (k != null) obj.put("key", k);
            if (selectedArr != null) obj.put("selected", selectedArr);
            if (!mCollectedValues.isEmpty()) {
                JSONObject valsObj = new JSONObject();
                for (Map.Entry<String, String> e : mCollectedValues.entrySet()) {
                    valsObj.put(e.getKey(), e.getValue());
                }
                obj.put("values", valsObj);
            }

            JSONArray path = new JSONArray();
            for (int i = 1; i < mTreeStack.size(); i++) {
                path.put(mTreeStack.get(i).title);
            }
            path.put(title);
            obj.put("path", path);
            String payload = obj.toString();
            if (mKeepOpen) {
                // Keep popup open & deliver event immediately to JS loop
                if (!mDelivered) {
                    mDelivered = true;
                    finishResult(mReqId, 1, payload);
                }
                if (mEditingNode != null) {
                    renderTreeLevel(-1);
                }
            } else {
                finishWithAnimation(1, payload);
            }
        } catch (Throwable t) {
            if (mKeepOpen) {
                if (!mDelivered) {
                    mDelivered = true;
                    finishResult(mReqId, 1, safeVal);
                }
            } else {
                finishWithAnimation(1, safeVal);
            }
        }
    }

    private static Calendar parseCalendar(String raw, String... patterns) {
        Calendar cal = Calendar.getInstance();
        if (raw == null || raw.trim().isEmpty()) return cal;
        String s = raw.trim();
        for (String p : patterns) {
            try {
                Date d = new SimpleDateFormat(p, Locale.US).parse(s);
                if (d != null) {
                    cal.setTime(d);
                    return cal;
                }
            } catch (Throwable ignored) {
            }
        }
        return cal;
    }

    private static String formatDate(Date date, String pattern) {
        try {
            return new SimpleDateFormat(pattern, Locale.US).format(date);
        } catch (Throwable t) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(date);
        }
    }

    private static String formatNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9) return String.valueOf((long) Math.rint(v));
        return String.valueOf(v);
    }

    private static boolean parseBool(String v, boolean fallback) {
        if (v == null || v.trim().isEmpty()) return fallback;
        String s = v.trim().toLowerCase(Locale.ROOT);
        return "true".equals(s) || "1".equals(s) || "on".equals(s) || "yes".equals(s) || "开".equals(s);
    }

    private static void setTimePicker(TimePicker tp, int hour, int minute) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            tp.setHour(hour);
            tp.setMinute(minute);
        } else {
            tp.setCurrentHour(hour);
            tp.setCurrentMinute(minute);
        }
    }

    private static int getTimePickerHour(TimePicker tp) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? tp.getHour() : tp.getCurrentHour();
    }

    private static int getTimePickerMinute(TimePicker tp) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? tp.getMinute() : tp.getCurrentMinute();
    }

    private View fullDivider() {
        View v = new View(this);
        v.setBackgroundColor(ThemeManager.divider(mLight));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    private View verticalDivider() {
        View v = new View(this);
        v.setBackgroundColor(ThemeManager.divider(mLight));
        v.setLayoutParams(new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));
        return v;
    }

    private static int parseColorOr(String hex, int fallback) {
        if (TextUtils.isEmpty(hex)) return fallback;
        try {
            return Color.parseColor(hex.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private LinearLayout makePillFooter() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 12), UiKit.dp(this, 16), UiKit.dp(this, 16));
        return row;
    }

    private TextView makePillAction(String text, boolean primary, boolean disabled) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setGravity(Gravity.CENTER);
        int bgColor;
        int fgColor;
        if (primary) {
            bgColor = ThemeManager.WECHAT_GREEN;
            fgColor = 0xFFFFFFFF;
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            bgColor = mLight ? 0x0F000000 : 0x1AFFFFFF;
            fgColor = ThemeManager.textPrimary(mLight);
        }
        tv.setTextColor(fgColor);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(UiKit.dp(this, 12));
        bg.setColor(bgColor);
        UiKit.applyPressEffect(tv, bg, mLight, 12);
        tv.setAlpha(disabled ? 0.42f : 1f);
        return tv;
    }

    private TextView makeModalAction(String text, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 14), UiKit.dp(this, 12), UiKit.dp(this, 14));
        UiKit.applyPressEffect(tv, mLight);
        return tv;
    }

    private void playEnterAnimation() {
        mRoot.setBackgroundColor(0x00000000);
        mCard.setAlpha(0f);
        mCard.setScaleX(0.95f);
        mCard.setScaleY(0.95f);

        ValueAnimator dim = ValueAnimator.ofArgb(0x00000000, 0x73000000);
        dim.setDuration(190);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(190)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void finishWithAnimation(final int choiceIndex) {
        finishWithAnimation(choiceIndex, null);
    }

    private void finishWithAnimation(final int choiceIndex, final String text) {
        if (mClosing) return;
        mClosing = true;
        mPendingChoice = choiceIndex;
        mPendingText = text;
        ValueAnimator dim = ValueAnimator.ofArgb(0x73000000, 0x00000000);
        dim.setDuration(130);
        dim.addUpdateListener(a -> mRoot.setBackgroundColor((int) a.getAnimatedValue()));
        dim.start();

        mCard.animate()
                .alpha(0f).scaleX(0.96f).scaleY(0.96f)
                .setDuration(130)
                .setInterpolator(new AccelerateInterpolator())
                .withEndAction(() -> {
                    finish();
                    overridePendingTransition(0, 0);
                    deliverIfNeeded();
                })
                .start();
    }

    private void deliverIfNeeded() {
        if (!mDelivered) {
            mDelivered = true;
            finishResult(mReqId, mPendingChoice, mPendingText);
        }
    }

    @Override
    public void onBackPressed() {
        if (!mCancelable) return;
        if (mEditingNode != null || mTreeStack.size() > 1) {
            popTreeLevel("system");
            return;
        }
        if (mKeepOpen && !mTreeStack.isEmpty() && "intercept".equals(resolveCancelAction(mTreeStack.get(0).meta))) {
            deliverBackEventToJs("system", "cancel");
            return;
        }
        finishWithAnimation(-1);
    }

    @Override
    protected void onDestroy() {
        if (mSpinnerView != null) mSpinnerView.stop();
        if (mCountdownTick != null) {
            MAIN_HANDLER.removeCallbacks(mCountdownTick);
            mCountdownTick = null;
        }
        if (sActiveLoader.get() == this) sActiveLoader = new WeakReference<>(null);
        if (sActiveMenu.get() == this) sActiveMenu = new WeakReference<>(null);
        deliverIfNeeded();
        super.onDestroy();
    }
}
