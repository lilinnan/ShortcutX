package com.shortcutx;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.TimePicker;
import android.widget.Toast;

import com.shortcutx.ui.NavIconView;
import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.UiKit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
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
    public static final String TYPE_COLOR = "color";
    public static final String TYPE_RATING = "rating";

    /** Generous cycle guard for JSON/JS parser (no practical limit on nesting). */
    public static final int MAX_PARSE_DEPTH = 64;

    private static final int[] COLOR_PRESETS = {
            0xFF07C160, 0xFF10B981, 0xFF0EA5E9, 0xFF3B82F6,
            0xFF6366F1, 0xFF8B5CF6, 0xFFEC4899, 0xFFFA5151,
            0xFFFA9D3B, 0xFFFACC15, 0xFF64748B, 0xFF191919
    };

    public static final class MenuNode {
        public String type = TYPE_ITEM;
        public String title;
        public String subtitle;
        public String rightText;
        public String value;
        public String key;
        public String defaultValue;
        public String hint;
        public String format;
        public String unit;
        public boolean multiline = true;
        public double min = 0;
        public double max = 100;
        public double step = 1;
        public boolean hasMin = false;
        public boolean hasMax = false;
        public List<String> options;
        public List<MenuNode> children;

        public boolean isInteractiveLeaf() {
            return !TYPE_ITEM.equals(type);
        }
    }

    private static final class LevelFrame {
        final String title;
        final List<MenuNode> items;

        LevelFrame(String title, List<MenuNode> items) {
            this.title = title;
            this.items = items;
        }
    }

    private static final Map<String, PendingResult> PENDING = new ConcurrentHashMap<>();

    public static final class PendingResult {
        public final CountDownLatch latch = new CountDownLatch(1);
        public final AtomicInteger choice = new AtomicInteger(-1);
        public volatile String text = null;
        public volatile List<MenuNode> menuRoots = null;
    }

    public static PendingResult register(String reqId) {
        PendingResult pr = new PendingResult();
        PENDING.put(reqId, pr);
        return pr;
    }

    public static PendingResult registerMenu(String reqId, List<MenuNode> roots) {
        PendingResult pr = new PendingResult();
        pr.menuRoots = roots;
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
        mRoot.setOnClickListener(v -> finishWithAnimation(-1));

        mCard = new LinearLayout(this);
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setBackground(UiKit.glassSurface(this,
                mLight ? 0xF5FFFFFF : 0xF21B1D21,
                mLight ? 0xEEF4F5F7 : 0xF2141619,
                ThemeManager.cardStroke(mLight), 18));
        UiKit.applyRoundedOutline(mCard, UiKit.dp(this, 18));
        mCard.setClickable(true);

        if (MODE_TREE_MENU.equals(mode)) {
            buildTreeMenuContent(title == null || title.isEmpty() ? "请选择" : title);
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
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 18), UiKit.dp(this, 20), UiKit.dp(this, 12));
        mCard.addView(titleView);

        if (MODE_CHOOSE.equals(mode) && items != null) {
            mCard.addView(fullDivider());
            ScrollView scroll = new ScrollView(this);
            scroll.setVerticalScrollBarEnabled(false);
            LinearLayout list = new LinearLayout(this);
            list.setOrientation(LinearLayout.VERTICAL);

            for (int i = 0; i < items.length; i++) {
                if (i > 0) list.addView(fullDivider());
                final int idx = i;
                TextView row = new TextView(this);
                row.setText(items[i]);
                row.setTextColor(ThemeManager.textPrimary(mLight));
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                row.setGravity(Gravity.CENTER);
                row.setPadding(UiKit.dp(this, 16), UiKit.dp(this, 14), UiKit.dp(this, 16), UiKit.dp(this, 14));
                UiKit.applyPressEffect(row, mLight);
                row.setOnClickListener(v -> finishWithAnimation(idx));
                list.addView(row);
            }
            scroll.addView(list);
            int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.52f);
            mCard.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, items.length > 7 ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT));

            mCard.addView(fullDivider());
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1));
            mCard.addView(cancelBtn);
        } else if (MODE_CONFIRM.equals(mode)) {
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(ThemeManager.textSecondary(mLight));
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setGravity(Gravity.CENTER);
            msgView.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 18));
            mCard.addView(msgView);

            mCard.addView(fullDivider());
            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(0));
            btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            btnRow.addView(verticalDivider());
            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> finishWithAnimation(1));
            btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            mCard.addView(btnRow);
        } else if (MODE_PROMPT.equals(mode)) {
            final EditText input = makeStyledInput(
                    getIntent().getStringExtra(EXTRA_HINT),
                    getIntent().getStringExtra(EXTRA_DEFAULT),
                    false, false, false);
            LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            inLp.setMargins(UiKit.dp(this, 18), 0, UiKit.dp(this, 18), UiKit.dp(this, 16));
            mCard.addView(input, inLp);

            mCard.addView(fullDivider());
            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1, null));
            btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            btnRow.addView(verticalDivider());
            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> finishWithAnimation(1, input.getText().toString()));
            btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            mCard.addView(btnRow);
        } else {
            ScrollView msgScroll = new ScrollView(this);
            TextView msgView = new TextView(this);
            msgView.setText(message == null ? "" : message);
            msgView.setTextColor(ThemeManager.textSecondary(mLight));
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msgView.setLineSpacing(UiKit.dp(this, 3), 1f);
            msgView.setPadding(UiKit.dp(this, 20), 0, UiKit.dp(this, 20), UiKit.dp(this, 18));
            msgScroll.addView(msgView);
            mCard.addView(msgScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            mCard.addView(fullDivider());
            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> finishWithAnimation(0));
            mCard.addView(okBtn);
        }
    }

    // =========================================================================
    // Unlimited-Depth Tree Menu & Rich Format Pickers
    // =========================================================================

    private void buildTreeMenuContent(String rootTitle) {
        PendingResult pr = peekPending(mReqId);
        List<MenuNode> roots = (pr != null && pr.menuRoots != null) ? pr.menuRoots : new ArrayList<>();
        mTreeStack.clear();
        mTreeStack.add(new LevelFrame(rootTitle, roots));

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
        mTreeBackWrap.setOnClickListener(v -> popTreeLevel());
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

    private void renderTreeFooter(boolean confirmMode, final Runnable onConfirm) {
        mTreeFooter.removeAllViews();
        if (confirmMode) {
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> {
                hideKeyboard(mActiveTreeInput);
                finishWithAnimation(-1, null);
            });
            mTreeFooter.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            mTreeFooter.addView(verticalDivider());
            TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
            okBtn.setOnClickListener(v -> {
                hideKeyboard(mActiveTreeInput);
                if (onConfirm != null) onConfirm.run();
            });
            mTreeFooter.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> finishWithAnimation(-1, null));
            mTreeFooter.addView(cancelBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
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
        mTreeTitleView.setText(frame.title);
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
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) mTreeListContainer.addView(UiKit.makeInsetDivider(this, mLight));
                final MenuNode node = items.get(i);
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
                    row.setOnClickListener(v -> finishWithTreePick(node, String.valueOf(!checked), null));
                    mTreeListContainer.addView(row);
                    continue;
                }

                String rightPreview = buildRightPreview(node);
                boolean showArrow = hasSub || node.isInteractiveLeaf();
                LinearLayout row = UiKit.makeListRow(
                        this, mLight,
                        node.title == null ? "" : node.title,
                        node.subtitle,
                        rightPreview,
                        ThemeManager.textMuted(mLight),
                        showArrow
                );
                row.setOnClickListener(v -> {
                    if (node.isInteractiveLeaf()) {
                        enterInteractiveStep(node);
                    } else if (hasSub) {
                        mTreeStack.add(new LevelFrame(node.title, node.children));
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

        renderTreeFooter(false, null);
        capScrollHeight(items != null && items.size() > 7);
        mTreeScroll.scrollTo(0, 0);
        animateTreeContainer(animDir);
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
            case TYPE_COLOR:
                renderColorStep(node);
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
        renderTreeFooter(true, () -> {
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
        renderTreeFooter(true, () -> {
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
        renderTreeFooter(true, () -> {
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
        renderTreeFooter(true, () -> {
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
        renderTreeFooter(true, () -> finishWithTreePick(node, formatNum(min + currentIdx[0] * step), null));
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
                        selected.contains(label) ? "✓" : "",
                        ThemeManager.accent(mLight), false
                );
                row.setOnClickListener(v -> {
                    if (selected.contains(label)) selected.remove(label);
                    else selected.add(label);
                    TextView mark = (TextView) row.getChildAt(row.getChildCount() - 1);
                    if (mark != null) mark.setText(selected.contains(label) ? "✓" : "");
                });
                mTreeListContainer.addView(row);
            }
        }

        capScrollHeight(opts.size() > 7);
        renderTreeFooter(true, () -> {
            JSONArray arr = new JSONArray();
            for (String s : selected) arr.put(s);
            finishWithTreePick(node, arr.toString(), arr);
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
        renderTreeFooter(true, () -> {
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
        renderTreeFooter(true, () -> finishWithTreePick(node, String.valueOf(chosen[0]), null));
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
        if (animDir != 0) {
            float startX = animDir > 0 ? UiKit.dp(this, 22) : -UiKit.dp(this, 22);
            mTreeListContainer.setAlpha(0f);
            mTreeListContainer.setTranslationX(startX);
            mTreeListContainer.animate()
                    .alpha(1f).translationX(0f)
                    .setDuration(150)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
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

    private void popTreeLevel() {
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

    private void finishWithTreePick(MenuNode node, String value, JSONArray selectedArr) {
        String title = node.title == null ? "" : node.title;
        String safeVal = value == null ? "" : value;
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

            JSONArray path = new JSONArray();
            for (int i = 1; i < mTreeStack.size(); i++) {
                path.put(mTreeStack.get(i).title);
            }
            path.put(title);
            obj.put("path", path);
            finishWithAnimation(1, obj.toString());
        } catch (Throwable t) {
            finishWithAnimation(1, safeVal);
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
        if (mEditingNode != null || mTreeStack.size() > 1) {
            popTreeLevel();
            return;
        }
        finishWithAnimation(-1);
    }

    @Override
    protected void onDestroy() {
        deliverIfNeeded();
        super.onDestroy();
    }
}
