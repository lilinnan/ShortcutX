package com.lilinnan.shortcutx;

import android.animation.ValueAnimator;
import androidx.activity.ComponentActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.dialog.DialogManager;
import com.lilinnan.shortcutx.dialog.DialogRenderer;
import com.lilinnan.shortcutx.dialog.DialogSession;
import com.lilinnan.shortcutx.dialog.DialogSpec;
import com.lilinnan.shortcutx.dialog.DialogStyle;
import com.lilinnan.shortcutx.ui.NavIconView;
import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thin translucent modal host Activity for the ShortcutX declarative dialog engine ({@code api.ui}).
 *
 * <p>Supports unlimited stacked instances, multiple window presentations
 * ({@code center}, {@code bottom} sheet, {@code top}, {@code fullscreen}),
 * multi-page navigation stack ({@code push}/{@code pop}/{@code popTo}),
 * live in-place {@code render}/{@code patch}, and zero-permission overlay presentation.</p>
 */
public class OverlayDialogActivity extends ComponentActivity implements DialogSession.Host, DialogRenderer.EventSink {

    public static final String EXTRA_SESSION_ID = "session_id";

    private DialogSession mSession;
    private DialogSpec.WindowSpec mWin;
    private boolean mLight;
    private boolean mClosing = false;
    private boolean mHiddenForScreenshot = false;
    private int mCurrentBlurRadius = 0;
    private ValueAnimator mDimAnimator;

    private FrameLayout mRoot;
    private LinearLayout mCard;
    private LinearLayout mHeaderContainer;
    private FrameLayout mHeaderBackWrap;
    private TextView mHeaderTitle;
    private TextView mHeaderSub;
    private LinearLayout mHeaderActions;
    private View mHeaderDivider;
    private MaxHeightScrollView mBodyScroll;
    private FrameLayout mBodyHost;
    private View mFooterDivider;
    private LinearLayout mFooterContainer;

    private static final class PageEntry {
        DialogSpec.PageSpec spec;
        int scrollY;

        PageEntry(DialogSpec.PageSpec spec) {
            this.spec = spec;
        }
    }

    private final List<PageEntry> mPageStack = new ArrayList<>();
    private final Map<String, DialogRenderer.ComponentBinding> mChromeBindings = new LinkedHashMap<>();
    private String mTitleSuffix = "";
    private DialogRenderer mRenderer;
    private DialogRenderer.RenderedPage mRendered;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        overridePendingTransition(0, 0);

        String sessionId = getIntent() != null ? getIntent().getStringExtra(EXTRA_SESSION_ID) : null;
        mSession = DialogManager.get(sessionId);
        if (mSession == null || !mSession.isOpen()) {
            finish();
            overridePendingTransition(0, 0);
            return;
        }
        mWin = mSession.spec;

        if ("light".equals(mWin.theme)) mLight = true;
        else if ("dark".equals(mWin.theme)) mLight = false;
        else mLight = ThemeManager.isLight(this);

        configureWindow();
        DialogManager.registerActivity(this);

        mRenderer = new DialogRenderer(this, mLight, this);
        buildShellLayout();
        setContentView(mRoot);

        mPageStack.clear();
        mPageStack.add(new PageEntry(mWin.initialPage != null ? mWin.initialPage : new DialogSpec.PageSpec()));
        renderCurrentPage(0, 0);

        mSession.attachHost(this);
        if (mWin.excludeFromScreenshot && DialogManager.isScreenshotInFlight()) {
            setHiddenForScreenshot(true, null);
        } else {
            playEnterAnimation();
        }
    }

    private void configureWindow() {
        Window w = getWindow();
        if (w == null) return;
        if (mWin.secure) {
            w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && mWin.dim > 0.05f) {
            w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            boolean hiddenStart = mWin.excludeFromScreenshot && DialogManager.isScreenshotInFlight();
            int initBlur = hiddenStart ? 0 : 36;
            WindowManager.LayoutParams lp = w.getAttributes();
            if (hiddenStart) lp.alpha = 0f;
            lp.setBlurBehindRadius(initBlur);
            mCurrentBlurRadius = initBlur;
            w.setAttributes(lp);
        }
    }

    private void buildShellLayout() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean isBottom = "bottom".equals(mWin.position);
        boolean isTop = "top".equals(mWin.position);
        boolean isFull = "fullscreen".equals(mWin.position);

        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(0x00000000);
        UiKit.attachImePadding(mRoot);
        mRoot.setOnClickListener(v -> handleOutsideTap());

        mCard = new LinearLayout(this);
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setClickable(true);

        int customBg = DialogStyle.parseColor(mWin.bgColor, mLight, 0);
        int radius = isBottom ? Math.max(mWin.radius, 24) : (isFull ? 18 : Math.max(mWin.radius, 22));
        mCard.setBackground(DialogStyle.cardSurface(this, mLight, customBg, radius));
        UiKit.applyRoundedOutline(mCard, dp(radius));

        // Bottom sheet grabber handle
        if (isBottom) {
            FrameLayout handleWrap = new FrameLayout(this);
            handleWrap.setPadding(0, dp(10), 0, dp(2));
            View bar = new View(this);
            bar.setBackground(UiKit.pill(this, mLight ? 0x26000000 : 0x38FFFFFF, 0));
            handleWrap.addView(bar, new FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER));
            mCard.addView(handleWrap);
        }

        // Header bar
        mHeaderContainer = new LinearLayout(this);
        mHeaderContainer.setOrientation(LinearLayout.HORIZONTAL);
        mHeaderContainer.setGravity(Gravity.CENTER_VERTICAL);
        mHeaderContainer.setPadding(dp(12), dp(14), dp(12), dp(12));

        mHeaderBackWrap = com.lilinnan.shortcutx.ui.liquid.LiquidViews.createCircleIcon(
                this,
                com.lilinnan.shortcutx.ui.liquid.LiquidIcon.BACK,
                mLight,
                30f,
                16f,
                () -> handleBackAction("header")
        );
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backLp.rightMargin = dp(4);
        mHeaderBackWrap.setLayoutParams(backLp);
        mHeaderContainer.addView(mHeaderBackWrap);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        mHeaderTitle = new TextView(this);
        mHeaderTitle.setTextColor(ThemeManager.textPrimary(mLight));
        mHeaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        mHeaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mHeaderTitle.setMaxLines(2);
        mHeaderTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mHeaderTitle);

        mHeaderSub = new TextView(this);
        mHeaderSub.setTextColor(ThemeManager.textMuted(mLight));
        mHeaderSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mHeaderSub.setMaxLines(1);
        mHeaderSub.setEllipsize(TextUtils.TruncateAt.START);
        mHeaderSub.setPadding(0, dp(2), 0, 0);
        mHeaderSub.setVisibility(View.GONE);
        titleCol.addView(mHeaderSub);

        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = dp(6);
        titleLp.rightMargin = dp(6);
        mHeaderContainer.addView(titleCol, titleLp);

        mHeaderActions = new LinearLayout(this);
        mHeaderActions.setOrientation(LinearLayout.HORIZONTAL);
        mHeaderActions.setGravity(Gravity.CENTER_VERTICAL);
        mHeaderContainer.addView(mHeaderActions);

        mCard.addView(mHeaderContainer);
        mHeaderDivider = DialogStyle.makeHairline(this, mLight);
        mCard.addView(mHeaderDivider);

        // Scrollable body with automatic max height cap
        int maxBodyPx = (int) (dm.heightPixels * (isFull ? 0.80 : mWin.maxHeightRatio * 0.78));
        mBodyScroll = new MaxHeightScrollView(this, maxBodyPx);
        mBodyScroll.setVerticalScrollBarEnabled(false);
        mBodyScroll.setFillViewport(isFull);
        mBodyHost = new FrameLayout(this);
        mBodyScroll.addView(mBodyHost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams bodyLp = isFull
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mCard.addView(mBodyScroll, bodyLp);

        // Sticky footer
        mFooterDivider = DialogStyle.makeHairline(this, mLight);
        mFooterDivider.setVisibility(View.GONE);
        mCard.addView(mFooterDivider);

        mFooterContainer = new LinearLayout(this);
        mFooterContainer.setOrientation(LinearLayout.HORIZONTAL);
        mFooterContainer.setVisibility(View.GONE);
        mCard.addView(mFooterContainer);

        // Card position & dimensions
        int cardW;
        if (mWin.widthDp > 0) {
            cardW = Math.min(dp(mWin.widthDp), dm.widthPixels - dp(24));
        } else if (mWin.widthRatio > 0) {
            cardW = (int) Math.round(dm.widthPixels * mWin.widthRatio);
        } else {
            cardW = ViewGroup.LayoutParams.MATCH_PARENT;
        }
        int cardH = isFull ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW, cardH);
        if (isBottom) {
            cardLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            cardLp.setMargins(dp(10), dp(40), dp(10), dp(10));
        } else if (isTop) {
            cardLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            cardLp.setMargins(dp(16), dp(14), dp(16), dp(24));
        } else if (isFull) {
            cardLp.gravity = Gravity.CENTER;
            cardLp.setMargins(dp(10), dp(10), dp(10), dp(10));
        } else {
            cardLp.gravity = Gravity.CENTER;
            int hMargin = mWin.widthDp > 0 || mWin.widthRatio > 0 ? 0 : dp(24);
            cardLp.setMargins(hMargin, dp(24), hMargin, dp(24));
        }
        mRoot.addView(mCard, cardLp);
    }

    // =========================================================================
    // Page Rendering & Chrome
    // =========================================================================

    private PageEntry currentEntry() {
        return mPageStack.isEmpty() ? null : mPageStack.get(mPageStack.size() - 1);
    }

    private DialogSpec.PageSpec currentPage() {
        PageEntry e = currentEntry();
        return e == null ? null : e.spec;
    }

    private void saveCurrentScrollY() {
        PageEntry e = currentEntry();
        if (e != null && mBodyScroll != null) {
            e.scrollY = Math.max(0, mBodyScroll.getScrollY());
        }
    }

    private void restoreScrollY(final int targetY) {
        if (mBodyScroll == null) return;
        final int y = Math.max(0, targetY);
        if (y == 0) {
            mBodyScroll.scrollTo(0, 0);
            return;
        }
        mBodyScroll.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        mBodyScroll.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        mBodyScroll.scrollTo(0, y);
                    }
                });
        mBodyScroll.post(() -> mBodyScroll.scrollTo(0, y));
    }

    private void renderCurrentPage(int animDir, int targetScrollY) {
        DialogSpec.PageSpec page = currentPage();
        if (page == null) return;

        if (mRendered != null) {
            mRendered.dispose();
            mRendered = null;
        }
        mChromeBindings.clear();
        mTitleSuffix = "";

        renderHeader(page);
        mRendered = mRenderer.render(page);
        if (mRendered.focusInput == null) {
            hideKeyboard();
        }
        mBodyHost.removeAllViews();
        mBodyHost.addView(mRendered.bodyRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        renderFooter(page);
        restoreScrollY(targetScrollY);

        if (animDir != 0) {
            float startX = animDir > 0 ? dp(20) : -dp(20);
            mBodyHost.animate().cancel();
            mBodyHost.setAlpha(0.82f);
            mBodyHost.setTranslationX(startX);
            mBodyHost.animate().alpha(1f).translationX(0f)
                    .setDuration(150).setInterpolator(new DecelerateInterpolator()).start();
        } else {
            mBodyHost.setAlpha(1f);
            mBodyHost.setTranslationX(0f);
        }

        if (mRendered.focusInput != null) {
            final android.widget.EditText target = mRendered.focusInput;
            target.setFocusable(true);
            target.setFocusableInTouchMode(true);
            target.post(() -> {
                target.requestFocus();
                target.setSelection(target.getText() == null ? 0 : target.getText().length());
            });
            target.postDelayed(() -> {
                if (mClosing || isFinishing()) return;
                target.requestFocus();
                target.setSelection(target.getText() == null ? 0 : target.getText().length());
                showKeyboard(target);
            }, animDir != 0 ? 180 : 120);
        }
    }

    private void renderHeader(DialogSpec.PageSpec page) {
        int depth = mPageStack.size();
        DialogSpec.HeaderSpec h = page.header != null ? page.header : new DialogSpec.HeaderSpec();
        boolean hide = h.hidden || (h.autoHideWhenRoot && depth <= 1);
        if (hide) {
            mHeaderContainer.setVisibility(View.GONE);
            mHeaderDivider.setVisibility(View.GONE);
            return;
        }
        mHeaderContainer.setVisibility(View.VISIBLE);
        boolean showBack = "true".equals(h.showBack) || ("auto".equals(h.showBack) && depth > 1);
        mHeaderBackWrap.setVisibility(showBack ? View.VISIBLE : View.GONE);

        int align = "center".equals(h.align) ? Gravity.CENTER_HORIZONTAL : Gravity.START;
        mHeaderTitle.setGravity(align);
        mHeaderSub.setGravity(align);
        String fullTitle = page.title + (mTitleSuffix == null ? "" : mTitleSuffix);
        mHeaderTitle.setText(UiKit.parseRichText(fullTitle));
        mHeaderTitle.setVisibility(fullTitle.isEmpty() ? View.GONE : View.VISIBLE);

        String sub = page.subtitle;
        if (sub.isEmpty() && page.showBreadcrumb && depth > 1) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < depth - 1; i++) {
                if (i > 0) sb.append(" / ");
                sb.append(mPageStack.get(i).spec.title);
            }
            sub = sb.toString();
        }
        mHeaderSub.setText(UiKit.parseRichText(sub));
        mHeaderSub.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);

        // Adjust left padding smoothly when back button is absent
        mHeaderContainer.setPadding(showBack ? dp(10) : dp(16), dp(15), dp(12), dp(11));

        mHeaderActions.removeAllViews();
        for (int i = 0; i < h.actions.size(); i++) {
            final DialogSpec.ButtonSpec bs = h.actions.get(i);
            View actView = makeHeaderActionView(bs);
            if (i > 0) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(6);
                mHeaderActions.addView(actView, lp);
            } else {
                mHeaderActions.addView(actView);
            }
        }
        mHeaderDivider.setVisibility(h.divider && (!page.paddedBody || depth > 1) ? View.VISIBLE : View.GONE);
    }

    private View makeHeaderActionView(final DialogSpec.ButtonSpec bs) {
        if ("close".equalsIgnoreCase(bs.icon)) {
            TextView x = new TextView(this);
            x.setText("✕");
            x.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            x.setTextColor(ThemeManager.textMuted(mLight));
            x.setGravity(Gravity.CENTER);
            int sz = dp(32);
            x.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
            UiKit.applyPressEffect(x, null, mLight, 999);
            x.setOnClickListener(v -> handleButtonClick(bs, "header"));
            return x;
        }
        TextView tv = new TextView(this);
        tv.setText(UiKit.parseRichText(bs.text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT, Boolean.TRUE.equals(bs.bold) ? Typeface.BOLD : Typeface.NORMAL);
        tv.setTextColor(DialogStyle.parseColor(bs.color, mLight, ThemeManager.accent(mLight)));
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        UiKit.applyPressEffect(tv, null, mLight, 8);
        tv.setOnClickListener(v -> handleButtonClick(bs, "header"));
        if (!bs.id.isEmpty()) {
            mChromeBindings.put(bs.id, new DialogRenderer.ComponentBinding(tv, false) {
                @Override public void patch(JSONObject props) {
                    super.patch(props);
                    if (props.has("text")) {
                        bs.text = props.optString("text", bs.text);
                        tv.setText(UiKit.parseRichText(bs.text));
                    }
                    if (props.has("disabled")) {
                        bs.disabled = props.optBoolean("disabled", false);
                        tv.setAlpha(bs.disabled ? 0.42f : 1f);
                    }
                }
            });
        }
        return tv;
    }

    private void renderFooter(DialogSpec.PageSpec page) {
        mFooterContainer.removeAllViews();
        DialogSpec.FooterSpec f = page.footer;
        if (f == null || f.buttons.isEmpty()) {
            mFooterContainer.setVisibility(View.GONE);
            mFooterDivider.setVisibility(View.GONE);
            return;
        }
        mFooterDivider.setVisibility(f.divider ? View.VISIBLE : View.GONE);
        mFooterContainer.setVisibility(View.VISIBLE);

        boolean vertical = "column".equals(f.layout);
        boolean endAlign = "end".equals(f.layout);
        mFooterContainer.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        mFooterContainer.setGravity(endAlign ? Gravity.END : Gravity.CENTER_VERTICAL);
        mFooterContainer.setClipChildren(false);
        mFooterContainer.setClipToPadding(false);
        mFooterContainer.setPadding(dp(16), dp(10), dp(16), dp(16));

        boolean compact = !vertical && f.buttons.size() >= 3;
        int gap = dp(compact ? 8 : 10);

        for (int i = 0; i < f.buttons.size(); i++) {
            final DialogSpec.ButtonSpec bs = f.buttons.get(i);
            final boolean fillW = !endAlign;
            final com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView btn = DialogStyle.createGlassButton(
                    this, bs, mLight, compact, fillW, () -> handleButtonClick(bs, "button"));
            btn.setVisibility(bs.visible ? View.VISIBLE : View.GONE);

            LinearLayout.LayoutParams lp;
            if (vertical) {
                lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.topMargin = dp(8);
            } else if (endAlign) {
                lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.leftMargin = gap;
            } else if (f.buttons.size() == 1) {
                lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            } else {
                lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, bs.weight);
                if (i > 0) lp.leftMargin = gap;
            }
            mFooterContainer.addView(btn, lp);

            if (!bs.id.isEmpty()) {
                mChromeBindings.put(bs.id, new DialogRenderer.ComponentBinding(btn, false) {
                    @Override public void patch(JSONObject props) {
                        super.patch(props);
                        if (props.has("text")) bs.text = props.optString("text", bs.text);
                        if (props.has("variant")) bs.variant = props.optString("variant", bs.variant);
                        if (props.has("bg") || props.has("bgColor")) {
                            bs.bg = DialogStyle.firstNonEmpty(props.optString("bg", ""), props.optString("bgColor", ""), bs.bg);
                        }
                        if (props.has("color") || props.has("textColor")) {
                            bs.color = DialogStyle.firstNonEmpty(props.optString("color", ""), props.optString("textColor", ""), bs.color);
                        }
                        if (props.has("borderColor")) bs.borderColor = props.optString("borderColor", bs.borderColor);
                        if (props.has("bold")) bs.bold = props.optBoolean("bold", Boolean.TRUE.equals(bs.bold));
                        if (props.has("disabled")) bs.disabled = props.optBoolean("disabled", bs.disabled);
                        if (props.has("disabledReason")) bs.disabledReason = props.optString("disabledReason", bs.disabledReason);
                        DialogStyle.applyGlassButtonSpec(btn, bs, mLight);
                    }
                });
            }
        }
    }

    // =========================================================================
    // Event Handling & Navigation
    // =========================================================================

    private void handleButtonClick(DialogSpec.ButtonSpec bs, String source) {
        if (bs.disabled) {
            if (!TextUtils.isEmpty(bs.disabledReason)) {
                Toast.makeText(this, bs.disabledReason, Toast.LENGTH_SHORT).show();
            }
            return;
        }
        hideKeyboard();
        String act = bs.action == null ? "event" : bs.action;
        if ("back".equals(act)) {
            handleBackAction(source);
            return;
        }
        if ("close".equals(act)) {
            if (mWin.interceptClose) {
                emitToSession("close_request", bs.id, bs.value.isEmpty() ? bs.text : bs.value, source);
            } else {
                closeAnimated();
            }
            return;
        }
        if ("submit".equals(act) && mRendered != null) {
            String err = mRendered.validateAll();
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        String evType = "submit".equals(act) ? "submit" : "click";
        Object val = bs.value.isEmpty() ? bs.text : bs.value;
        emitToSession(evType, bs.id, val, source);
        if (bs.close || mWin.closeOnAction) {
            closeAnimated();
        }
    }

    private void handleOutsideTap() {
        if (!mWin.cancelOnTouchOutside) return;
        if (mWin.interceptClose) {
            emitToSession("close_request", "outside", null, "outside");
        } else {
            closeAnimated();
        }
    }

    private void handleBackAction(String source) {
        if (mPageStack.size() > 1) {
            if (mWin.interceptClose) {
                emitToSession("back", "back", null, source);
            } else {
                mPageStack.remove(mPageStack.size() - 1);
                PageEntry target = currentEntry();
                renderCurrentPage(-1, target != null ? target.scrollY : 0);
            }
            return;
        }
        if (!mWin.cancelOnBack) return;
        if (mWin.interceptClose) {
            emitToSession("close_request", "back", null, source);
        } else {
            closeAnimated();
        }
    }

    private void emitToSession(String type, String id, Object value, String source) {
        if (mSession == null) return;
        DialogSpec.PageSpec page = currentPage();
        JSONObject ev = new JSONObject();
        try {
            ev.put("type", type);
            ev.put("id", id == null ? "" : id);
            ev.put("value", value == null ? JSONObject.NULL : value);
            ev.put("source", source == null ? "" : source);
            ev.put("pageId", page == null ? "" : page.id);
            ev.put("depth", mPageStack.size());
            ev.put("path", buildPathArray());
            ev.put("values", mRendered != null ? mRendered.collectValues() : new JSONObject());
        } catch (Throwable ignored) {
        }
        mSession.emitEvent(ev);
    }

    // =========================================================================
    // DialogRenderer.EventSink
    // =========================================================================

    @Override
    public void onEvent(String type, String id, Object value, String source, boolean autoClose) {
        emitToSession(type, id, value, source);
        if (autoClose || (mWin.closeOnAction && ("click".equals(type) || "submit".equals(type) || "timeout".equals(type)))) {
            closeAnimated();
        }
    }

    @Override
    public void onPushSubPage(DialogSpec.PageSpec subPage) {
        if (subPage == null) return;
        saveCurrentScrollY();
        mPageStack.add(new PageEntry(subPage));
        renderCurrentPage(1, 0);
    }

    @Override
    public void onTitleSuffix(String suffix) {
        mTitleSuffix = suffix == null ? "" : suffix;
        DialogSpec.PageSpec page = currentPage();
        if (page != null && mHeaderTitle != null) {
            String fullTitle = page.title + mTitleSuffix;
            mHeaderTitle.setText(UiKit.parseRichText(fullTitle));
            mHeaderTitle.setVisibility(fullTitle.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    public void onToast(String message) {
        if (!TextUtils.isEmpty(message)) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onCopyText(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("ShortcutX", text == null ? "" : text));
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    // =========================================================================
    // DialogSession.Host (invoked on Main thread)
    // =========================================================================

    @Override
    public void onRenderPage(DialogSpec.PageSpec page) {
        if (mClosing || isFinishing() || page == null) return;
        if (mPageStack.isEmpty()) {
            mPageStack.add(new PageEntry(page));
            renderCurrentPage(0, 0);
            return;
        }
        PageEntry top = currentEntry();
        boolean samePage = TextUtils.equals(top.spec.id, page.id);
        boolean keepScroll = page.preserveScroll != null ? page.preserveScroll : samePage;
        int savedY = keepScroll ? Math.max(0, mBodyScroll.getScrollY()) : 0;
        top.spec = page;
        top.scrollY = savedY;
        renderCurrentPage(0, savedY);
    }

    @Override
    public void onPatchComponent(String id, JSONObject props) {
        if (mClosing || isFinishing() || id == null || props == null) return;
        DialogRenderer.ComponentBinding b = mRendered != null ? mRendered.bindings.get(id) : null;
        if (b != null) b.patch(props);
        DialogRenderer.ComponentBinding cb = mChromeBindings.get(id);
        if (cb != null) cb.patch(props);
    }

    @Override
    public void onPushPage(DialogSpec.PageSpec page) {
        if (mClosing || isFinishing() || page == null) return;
        saveCurrentScrollY();
        mPageStack.add(new PageEntry(page));
        renderCurrentPage(1, 0);
    }

    @Override
    public void onPopPages(int count) {
        if (mClosing || isFinishing() || mPageStack.size() <= 1) return;
        int targetSize = Math.max(1, mPageStack.size() - Math.max(1, count));
        while (mPageStack.size() > targetSize) {
            mPageStack.remove(mPageStack.size() - 1);
        }
        PageEntry target = currentEntry();
        renderCurrentPage(-1, target != null ? target.scrollY : 0);
    }

    @Override
    public void onPopTo(Object target) {
        if (mClosing || isFinishing() || mPageStack.size() <= 1) return;
        int targetSize = -1;
        if (target instanceof Number) {
            targetSize = Math.max(1, Math.min(mPageStack.size(), ((Number) target).intValue()));
        } else if (target != null) {
            String key = String.valueOf(target);
            for (int i = mPageStack.size() - 1; i >= 0; i--) {
                DialogSpec.PageSpec ps = mPageStack.get(i).spec;
                if (key.equals(ps.id) || key.equals(ps.title)) {
                    targetSize = i + 1;
                    break;
                }
            }
        }
        if (targetSize >= 1 && targetSize < mPageStack.size()) {
            while (mPageStack.size() > targetSize) {
                mPageStack.remove(mPageStack.size() - 1);
            }
            PageEntry entry = currentEntry();
            renderCurrentPage(-1, entry != null ? entry.scrollY : 0);
        }
    }

    @Override
    public void onSetTitle(String title, String subtitle) {
        if (mClosing || isFinishing()) return;
        DialogSpec.PageSpec page = currentPage();
        if (page == null) return;
        if (title != null) page.title = title;
        if (subtitle != null) page.subtitle = subtitle;
        renderHeader(page);
    }

    @Override
    public void onSetValue(String id, Object value) {
        if (mClosing || isFinishing() || mRendered == null) return;
        DialogRenderer.ComponentBinding b = mRendered.bindings.get(id);
        if (b != null) b.writeValue(value);
    }

    @Override
    public JSONObject onReadValues() {
        return mRendered != null ? mRendered.collectValues() : new JSONObject();
    }

    @Override
    public int onGetDepth() {
        return mPageStack.size();
    }

    @Override
    public String onGetPageId() {
        DialogSpec.PageSpec p = currentPage();
        return p == null ? "" : p.id;
    }

    @Override
    public JSONArray onGetPath() {
        return buildPathArray();
    }

    private JSONArray buildPathArray() {
        JSONArray arr = new JSONArray();
        for (PageEntry entry : mPageStack) {
            DialogSpec.PageSpec p = entry.spec;
            arr.put(!TextUtils.isEmpty(p.id) ? p.id : (p.title == null ? "" : p.title));
        }
        return arr;
    }

    @Override
    public void onShowToast(String message) {
        onToast(message);
    }

    @Override
    public void onCloseRequested() {
        closeAnimated();
    }

    // =========================================================================
    // Animations & Lifecycle
    // =========================================================================

    private int dimTargetColor() {
        int alpha = Math.max(0, Math.min(255, Math.round(mWin.dim * 255f)));
        return Color.argb(alpha, 0, 0, 0);
    }

    private String resolveAnim() {
        if (!TextUtils.isEmpty(mWin.animation)) return mWin.animation;
        if ("bottom".equals(mWin.position)) return "slide_up";
        if ("top".equals(mWin.position)) return "slide_down";
        return "scale";
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && !mHiddenForScreenshot && !mClosing && mWin != null && mWin.dim > 0.05f) {
            setBlurRadius(36);
        }
    }

    private void setBlurRadius(int radius) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        int clamped = (mHiddenForScreenshot || (mClosing && radius > mCurrentBlurRadius)) ? 0 : Math.max(0, radius);
        if (clamped == mCurrentBlurRadius) return;
        Window w = getWindow();
        if (w == null) return;
        mCurrentBlurRadius = clamped;
        try {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.setBlurBehindRadius(clamped);
            w.setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private void cancelDimAnimator() {
        if (mDimAnimator != null) {
            mDimAnimator.cancel();
            mDimAnimator = null;
        }
    }

    private void playEnterAnimation() {
        if (mHiddenForScreenshot || mClosing) return;
        cancelDimAnimator();
        String anim = resolveAnim();
        final int targetDim = dimTargetColor();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && mWin.dim > 0.05f) {
            setBlurRadius(36);
        }
        if ("none".equals(anim)) {
            mRoot.setBackgroundColor(targetDim);
            return;
        }
        final int maxAlpha = Color.alpha(targetDim);
        final int rgb = targetDim & 0x00FFFFFF;
        ValueAnimator dim = ValueAnimator.ofFloat(0f, 1f);
        dim.setDuration(190);
        dim.setInterpolator(new DecelerateInterpolator());
        dim.addUpdateListener(a -> {
            if (mHiddenForScreenshot || mClosing) return;
            float f = (float) a.getAnimatedValue();
            mRoot.setBackgroundColor((Math.round(maxAlpha * f) << 24) | rgb);
        });
        mDimAnimator = dim;
        dim.start();

        mCard.setAlpha(0f);
        if ("slide_up".equals(anim)) {
            mCard.setTranslationY(dp(48));
            mCard.animate().alpha(1f).translationY(0f).setDuration(210)
                    .setInterpolator(new DecelerateInterpolator()).start();
        } else if ("slide_down".equals(anim)) {
            mCard.setTranslationY(-dp(36));
            mCard.animate().alpha(1f).translationY(0f).setDuration(200)
                    .setInterpolator(new DecelerateInterpolator()).start();
        } else if ("fade".equals(anim)) {
            mCard.animate().alpha(1f).setDuration(170).start();
        } else {
            mCard.setScaleX(0.95f);
            mCard.setScaleY(0.95f);
            mCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(190)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    private void closeAnimated() {
        if (mClosing) return;
        mClosing = true;
        cancelDimAnimator();
        hideKeyboard();
        // Clear blur immediately on dismiss so blur never lingers after the card closes
        setBlurRadius(0);

        String anim = resolveAnim();
        if ("none".equals(anim)) {
            finish();
            overridePendingTransition(0, 0);
            if (mSession != null) mSession.markClosed();
            return;
        }

        final int targetDim = dimTargetColor();
        final int maxAlpha = Color.alpha(targetDim);
        final int rgb = targetDim & 0x00FFFFFF;
        ValueAnimator dim = ValueAnimator.ofFloat(1f, 0f);
        dim.setDuration(130);
        dim.setInterpolator(new AccelerateInterpolator());
        dim.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            mRoot.setBackgroundColor((Math.round(maxAlpha * f) << 24) | rgb);
        });
        mDimAnimator = dim;
        dim.start();

        Runnable done = () -> {
            cancelDimAnimator();
            setBlurRadius(0);
            finish();
            overridePendingTransition(0, 0);
            if (mSession != null) mSession.markClosed();
        };

        if ("slide_up".equals(anim)) {
            mCard.animate().alpha(0f).translationY(dp(40)).setDuration(140)
                    .setInterpolator(new AccelerateInterpolator()).withEndAction(done).start();
        } else if ("slide_down".equals(anim)) {
            mCard.animate().alpha(0f).translationY(-dp(30)).setDuration(130)
                    .setInterpolator(new AccelerateInterpolator()).withEndAction(done).start();
        } else if ("fade".equals(anim)) {
            mCard.animate().alpha(0f).setDuration(120).withEndAction(done).start();
        } else {
            mCard.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(130)
                    .setInterpolator(new AccelerateInterpolator()).withEndAction(done).start();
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

    private void hideKeyboard() {
        try {
            View cur = getCurrentFocus();
            if (cur != null) {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(cur.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Returns true if this dialog should be transparently excluded from {@code api.screenshot()}. */
    public boolean isExcludeFromScreenshot() {
        return mWin != null && mWin.excludeFromScreenshot;
    }

    /**
     * Temporarily hides or restores the dialog's visual root so {@code screencap} captures the
     * clean underlying App without this overlay or any dim backdrop.
     * Waits 2 VSync frames on hide so SurfaceFlinger has committed the transparent buffer.
     */
    public void setHiddenForScreenshot(boolean hidden, final Runnable onFrameCommitted) {
        if (mRoot == null) {
            if (onFrameCommitted != null) onFrameCommitted.run();
            return;
        }
        mHiddenForScreenshot = hidden;
        if (hidden) {
            cancelDimAnimator();
            if (mCard != null) mCard.animate().cancel();
            Window w = getWindow();
            if (w != null) {
                try {
                    WindowManager.LayoutParams lp = w.getAttributes();
                    lp.alpha = 0f;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        lp.setBlurBehindRadius(0);
                    }
                    mCurrentBlurRadius = 0;
                    w.setAttributes(lp);
                } catch (Throwable ignored) {
                }
            }
            mRoot.setBackgroundColor(0x00000000);
            mRoot.setVisibility(View.INVISIBLE);
            mRoot.invalidate();
            if (onFrameCommitted != null) {
                // Wait 3 VSync frames so WM relayout + SurfaceFlinger commit (alpha=0, blur=0) fully land
                android.view.Choreographer ch = android.view.Choreographer.getInstance();
                ch.postFrameCallback(t1 -> ch.postFrameCallback(t2 -> ch.postFrameCallback(t3 -> onFrameCommitted.run())));
            }
        } else {
            if (mClosing) {
                if (onFrameCommitted != null) onFrameCommitted.run();
                return;
            }
            Window w = getWindow();
            if (w != null) {
                try {
                    WindowManager.LayoutParams lp = w.getAttributes();
                    lp.alpha = 1f;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && mWin.dim > 0.05f) {
                        w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                        lp.setBlurBehindRadius(36);
                        mCurrentBlurRadius = 36;
                    }
                    w.setAttributes(lp);
                } catch (Throwable ignored) {
                }
            }
            mRoot.setBackgroundColor(dimTargetColor());
            if (mCard != null) {
                mCard.setAlpha(1f);
                mCard.setScaleX(1f);
                mCard.setScaleY(1f);
                mCard.setTranslationY(0f);
            }
            mRoot.setVisibility(View.VISIBLE);
            mRoot.invalidate();
            if (onFrameCommitted != null) onFrameCommitted.run();
        }
    }

    @Override
    public void onBackPressed() {
        handleBackAction("system");
    }

    @Override
    protected void onDestroy() {
        cancelDimAnimator();
        if (mRendered != null) {
            mRendered.dispose();
            mRendered = null;
        }
        DialogManager.unregisterActivity(this);
        if (mSession != null) {
            mSession.markClosed();
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return DialogStyle.dp(this, v);
    }

    /** ScrollView that cleanly wraps content up to a maximum pixel height before scrolling. */
    private static final class MaxHeightScrollView extends ScrollView {
        private final int mMaxHeight;

        MaxHeightScrollView(Context context, int maxHeight) {
            super(context);
            mMaxHeight = maxHeight;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxSpec = MeasureSpec.makeMeasureSpec(mMaxHeight, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, maxSpec);
        }
    }
}
