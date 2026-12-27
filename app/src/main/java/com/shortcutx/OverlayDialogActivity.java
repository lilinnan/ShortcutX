package com.shortcutx;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.shortcutx.ui.NavIconView;
import com.shortcutx.ui.ThemeManager;
import com.shortcutx.ui.UiKit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WeChat × Liquid Glass translucent modal dialog for `api.alert()`, `api.choose()`,
 * `api.confirm()`, `api.prompt()`, `api.menu()` (up to 3-level hierarchical menu),
 * and multi-script shortcut menus.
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

    public static final int MAX_MENU_DEPTH = 3;

    public static final class MenuNode {
        public String title;
        public String subtitle;
        public String rightText;
        public String value;
        public String key;
        public boolean isInput;
        public String defaultValue;
        public String hint;
        public boolean multiline = true;
        public List<MenuNode> children;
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

    // Tree menu navigation state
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
                mCard.addView(scroll, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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

                View vSep = new View(this);
                vSep.setBackgroundColor(ThemeManager.divider(mLight));
                btnRow.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

                TextView okBtn = makeModalAction("确定", ThemeManager.accent(mLight), true);
                okBtn.setOnClickListener(v -> finishWithAnimation(1));
                btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                mCard.addView(btnRow);
            } else if (MODE_PROMPT.equals(mode)) {
                final EditText input = new EditText(this);
                String hint = getIntent().getStringExtra(EXTRA_HINT);
                String defText = getIntent().getStringExtra(EXTRA_DEFAULT);
                input.setHint(hint == null ? "请输入" : hint);
                input.setHintTextColor(ThemeManager.textMuted(mLight));
                input.setTextColor(ThemeManager.textPrimary(mLight));
                input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                input.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
                input.setBackground(UiKit.glassSurface(this,
                        mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                        mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                        ThemeManager.divider(mLight), 10));
                if (defText != null) {
                    input.setText(defText);
                    input.setSelection(defText.length());
                }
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

                View vSep = new View(this);
                vSep.setBackgroundColor(ThemeManager.divider(mLight));
                btnRow.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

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

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.setMargins(UiKit.dp(this, 30), UiKit.dp(this, 28), UiKit.dp(this, 30), UiKit.dp(this, 28));
        mRoot.addView(mCard, cardLp);

        setContentView(mRoot);
        playEnterAnimation();
    }

    // =========================================================================
    // 3-Level Hierarchical Tree Menu
    // =========================================================================

    private void buildTreeMenuContent(String rootTitle) {
        PendingResult pr = peekPending(mReqId);
        List<MenuNode> roots = (pr != null && pr.menuRoots != null) ? pr.menuRoots : new ArrayList<>();
        mTreeStack.clear();
        mTreeStack.add(new LevelFrame(rootTitle, roots));

        // Header bar with left back button + centered title/breadcrumb + balanced right spacer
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

        View rightSpacer = new View(this);
        header.addView(rightSpacer, new LinearLayout.LayoutParams(btnSz, btnSz));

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

    private void renderTreeFooter(boolean editMode, final Runnable onConfirm) {
        mTreeFooter.removeAllViews();
        if (editMode) {
            TextView cancelBtn = makeModalAction("取消", ThemeManager.textSecondary(mLight), false);
            cancelBtn.setOnClickListener(v -> {
                hideKeyboard(mActiveTreeInput);
                finishWithAnimation(-1, null);
            });
            mTreeFooter.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            View vSep = new View(this);
            vSep.setBackgroundColor(ThemeManager.divider(mLight));
            mTreeFooter.addView(vSep, new LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT));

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

        int depth = mTreeStack.size(); // 1..MAX_MENU_DEPTH
        LevelFrame frame = mTreeStack.get(depth - 1);

        mTreeBackWrap.setVisibility(depth > 1 ? View.VISIBLE : View.INVISIBLE);
        mTreeTitleView.setText(frame.title);

        if (depth > 1) {
            StringBuilder crumb = new StringBuilder();
            for (int i = 0; i < depth - 1; i++) {
                if (i > 0) crumb.append(" / ");
                crumb.append(mTreeStack.get(i).title);
            }
            mTreeCrumbView.setText(crumb.toString());
            mTreeCrumbView.setVisibility(View.VISIBLE);
        } else {
            mTreeCrumbView.setVisibility(View.GONE);
        }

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
                final boolean hasSub = !node.isInput
                        && depth < MAX_MENU_DEPTH
                        && node.children != null && !node.children.isEmpty();
                String rightPreview = node.rightText;
                if ((rightPreview == null || rightPreview.isEmpty()) && node.isInput
                        && node.defaultValue != null && !node.defaultValue.isEmpty()) {
                    rightPreview = node.defaultValue.replace('\n', ' ');
                }

                LinearLayout row = UiKit.makeListRow(
                        this, mLight,
                        node.title == null ? "" : node.title,
                        node.subtitle,
                        rightPreview,
                        ThemeManager.textMuted(mLight),
                        hasSub || node.isInput
                );
                row.setOnClickListener(v -> {
                    if (node.isInput) {
                        enterTreeInputStep(node);
                    } else if (hasSub) {
                        mTreeStack.add(new LevelFrame(node.title, node.children));
                        renderTreeLevel(1);
                    } else {
                        finishWithTreePick(node, null);
                    }
                });
                mTreeListContainer.addView(row);
            }
        }

        renderTreeFooter(false, null);

        // Cap ScrollView height cleanly when a level has many items
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.52f);
        ViewGroup.LayoutParams slp = mTreeScroll.getLayoutParams();
        slp.height = (items != null && items.size() > 7) ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT;
        mTreeScroll.setLayoutParams(slp);
        mTreeScroll.scrollTo(0, 0);

        animateTreeContainer(animDir);
    }

    private void enterTreeInputStep(final MenuNode node) {
        mEditingNode = node;
        mTreeBackWrap.setVisibility(View.VISIBLE);
        mTreeTitleView.setText(node.title == null ? "编辑内容" : node.title);

        StringBuilder crumb = new StringBuilder();
        for (int i = 0; i < mTreeStack.size(); i++) {
            if (i > 0) crumb.append(" / ");
            crumb.append(mTreeStack.get(i).title);
        }
        mTreeCrumbView.setText(crumb.toString());
        mTreeCrumbView.setVisibility(View.VISIBLE);

        mTreeListContainer.removeAllViews();
        LinearLayout editorWrap = new LinearLayout(this);
        editorWrap.setOrientation(LinearLayout.VERTICAL);
        editorWrap.setPadding(UiKit.dp(this, 18), UiKit.dp(this, 16), UiKit.dp(this, 18), UiKit.dp(this, 14));

        if (!TextUtils.isEmpty(node.subtitle)) {
            TextView sub = new TextView(this);
            sub.setText(node.subtitle);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            sub.setTextColor(ThemeManager.textMuted(mLight));
            sub.setPadding(UiKit.dp(this, 2), 0, UiKit.dp(this, 2), UiKit.dp(this, 8));
            editorWrap.addView(sub);
        }

        final EditText input = new EditText(this);
        mActiveTreeInput = input;
        input.setHint(TextUtils.isEmpty(node.hint) ? "请输入内容" : node.hint);
        input.setHintTextColor(ThemeManager.textMuted(mLight));
        input.setTextColor(ThemeManager.textPrimary(mLight));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 10), UiKit.dp(this, 12), UiKit.dp(this, 10));
        input.setBackground(UiKit.glassSurface(this,
                mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                mLight ? 0xFFF2F3F5 : 0x1AFFFFFF,
                ThemeManager.divider(mLight), 12));
        if (node.multiline) {
            input.setSingleLine(false);
            input.setMinLines(2);
            input.setMaxLines(6);
            input.setGravity(Gravity.TOP | Gravity.START);
        } else {
            input.setSingleLine(true);
            input.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        }
        String def = node.defaultValue != null ? node.defaultValue : "";
        input.setText(def);
        input.setSelection(def.length());
        editorWrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Quick clear link
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.END);
        tools.setPadding(0, UiKit.dp(this, 6), 0, 0);

        TextView clearLink = new TextView(this);
        clearLink.setText("清空");
        clearLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        clearLink.setTextColor(ThemeManager.textMuted(mLight));
        clearLink.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 4), UiKit.dp(this, 4), UiKit.dp(this, 4));
        UiKit.applyPressEffect(clearLink, null, mLight, 6);
        clearLink.setOnClickListener(v -> {
            input.setText("");
            input.requestFocus();
        });
        tools.addView(clearLink);
        editorWrap.addView(tools);

        mTreeListContainer.addView(editorWrap);

        ViewGroup.LayoutParams slp = mTreeScroll.getLayoutParams();
        slp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        mTreeScroll.setLayoutParams(slp);

        renderTreeFooter(true, () -> finishWithTreePick(node, input.getText().toString()));
        animateTreeContainer(1);

        input.postDelayed(() -> {
            input.requestFocus();
            showKeyboard(input);
        }, 120);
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

    private void finishWithTreePick(MenuNode node, String editedText) {
        String title = node.title == null ? "" : node.title;
        String value;
        if (editedText != null) {
            value = editedText;
        } else {
            value = (node.value == null || node.value.isEmpty()) ? title : node.value;
        }
        try {
            JSONObject obj = new JSONObject();
            obj.put("value", value);
            obj.put("title", title);
            if (editedText != null) {
                obj.put("text", editedText);
                String k = (node.key != null && !node.key.isEmpty()) ? node.key : node.value;
                if (k != null && !k.isEmpty()) obj.put("key", k);
            }
            JSONArray path = new JSONArray();
            for (int i = 1; i < mTreeStack.size(); i++) {
                path.put(mTreeStack.get(i).title);
            }
            path.put(title);
            obj.put("path", path);
            finishWithAnimation(1, obj.toString());
        } catch (Throwable t) {
            finishWithAnimation(1, value);
        }
    }

    // =========================================================================
    // Shared modal chrome & animations
    // =========================================================================

    private View fullDivider() {
        View v = new View(this);
        v.setBackgroundColor(ThemeManager.divider(mLight));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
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
