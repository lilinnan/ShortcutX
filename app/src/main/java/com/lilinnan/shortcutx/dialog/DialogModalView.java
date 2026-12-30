package com.lilinnan.shortcutx.dialog;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.lilinnan.shortcutx.ui.ThemeManager;
import com.lilinnan.shortcutx.ui.UiKit;
import com.lilinnan.shortcutx.ui.liquid.LiquidGlassButtonView;
import com.lilinnan.shortcutx.ui.liquid.LiquidIcon;
import com.lilinnan.shortcutx.ui.liquid.LiquidViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Self-contained modal dialog layer view hosted inside {@link com.lilinnan.shortcutx.OverlayDialogActivity}.
 *
 * <p>Owns one {@link DialogSession}'s complete lifecycle: dim scrim, rounded card container,
 * multi-page navigation stack ({@code push}/{@code pop}/{@code popTo}/{@code render}/{@code patch}),
 * header/footer chrome bindings, enter/exit animations, and keyboard management. Never finishes
 * the host Activity directly — delegates teardown cleanly via {@link HostCallbacks}.</p>
 */
public final class DialogModalView extends FrameLayout implements DialogSession.Host, DialogRenderer.EventSink {

    public interface HostCallbacks {
        boolean isHostResumed();
        boolean isHostFirstFrameCommitted();
        void onLayerTitleChanged(DialogModalView layer, String title);
        void onLayerFlagsChanged(DialogModalView layer);
        void onLayerClosing(DialogModalView layer, boolean immediate);
        void onLayerClosed(DialogModalView layer);
        void onMinimizeRequested();
    }

    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.18f, 0.95f, 0.25f, 1f);
    private static final PathInterpolator EASE_IN = new PathInterpolator(0.4f, 0f, 1f, 1f);
    private static final float STACKED_EXTRA_SCRIM_ALPHA = 0.22f;

    private static final class PageEntry {
        DialogSpec.PageSpec spec;
        int scrollY;

        PageEntry(DialogSpec.PageSpec spec) {
            this.spec = spec;
        }
    }

    private final DialogSession mSession;
    private final DialogSpec.WindowSpec mWin;
    private final HostCallbacks mCallbacks;
    private final boolean mLight;
    private final boolean mIsStacked;
    private final DialogRenderer mRenderer;

    private final List<PageEntry> mPageStack = new ArrayList<>();
    private final Map<String, DialogRenderer.ComponentBinding> mChromeBindings = new LinkedHashMap<>();

    private View mStackScrim;
    private FrameLayout mCardArea;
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

    private DialogRenderer.RenderedPage mRendered;
    private String mTitleSuffix = "";
    private boolean mClosing = false;
    private boolean mEnterStarted = false;

    public DialogModalView(Context context, DialogSession session, HostCallbacks callbacks, boolean isStacked) {
        super(context);
        this.mSession = session;
        this.mWin = session.spec;
        this.mCallbacks = callbacks;
        this.mIsStacked = isStacked;

        if ("light".equals(mWin.theme)) this.mLight = true;
        else if ("dark".equals(mWin.theme)) this.mLight = false;
        else this.mLight = ThemeManager.isLight(context);

        this.mRenderer = new DialogRenderer(context, mLight, this);

        setBackgroundColor(Color.TRANSPARENT);
        setFitsSystemWindows(false);
        setClickable(true);
        setOnClickListener(v -> handleOutsideTap());

        // Subtle extra full-bleed scrim only when stacked on top of another active layer.
        if (mIsStacked) {
            mStackScrim = new View(context);
            mStackScrim.setBackgroundColor(Color.BLACK);
            mStackScrim.setAlpha(0f);
            addView(mStackScrim, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // Inset-padded container for the card so the card avoids status bar / cutout / IME,
        // while the host scrim & stacked scrim remain 100% edge-to-edge under the status bar.
        mCardArea = new FrameLayout(context);
        mCardArea.setBackgroundColor(Color.TRANSPARENT);
        mCardArea.setOnApplyWindowInsetsListener((v, insets) -> {
            int mask = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime();
            Insets ins = insets.getInsets(mask);
            v.setPadding(ins.left, ins.top, ins.right, ins.bottom);
            return insets;
        });
        addView(mCardArea, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildCardShell();

        mPageStack.add(new PageEntry(mWin.initialPage != null ? mWin.initialPage : new DialogSpec.PageSpec()));
        renderCurrentPage(0, 0);
        mSession.attachHost(this);
        scheduleEnterAnimation();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mCardArea != null) {
            mCardArea.requestApplyInsets();
        }
    }

    public DialogSession getSession() {
        return mSession;
    }

    public boolean isClosing() {
        return mClosing;
    }

    public String getCurrentTitle() {
        DialogSpec.PageSpec p = currentPage();
        return p != null && !TextUtils.isEmpty(p.title) ? p.title : "";
    }

    /** Handles system back press when this layer is topmost on the host. */
    public void handleSystemBack() {
        handleBackAction("system");
    }

    /** Cleans up listeners and timers when detached from the host Activity. */
    public void dispose() {
        if (mStackScrim != null) mStackScrim.animate().cancel();
        if (mCard != null) mCard.animate().cancel();
        if (mRendered != null) {
            mRendered.dispose();
            mRendered = null;
        }
    }

    // =========================================================================
    // Card Shell Construction
    // =========================================================================

    private void buildCardShell() {
        Context ctx = getContext();
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        boolean isBottom = "bottom".equals(mWin.position);
        boolean isTop = "top".equals(mWin.position);
        boolean isFull = "fullscreen".equals(mWin.position);

        mCard = new LinearLayout(ctx);
        mCard.setOrientation(LinearLayout.VERTICAL);
        mCard.setClickable(true);

        int customBg = DialogStyle.parseColor(mWin.bgColor, mLight, 0);
        int radius = isBottom ? Math.max(mWin.radius, 24) : (isFull ? 18 : Math.max(mWin.radius, 22));
        mCard.setBackground(DialogStyle.cardSurface(ctx, mLight, customBg, radius));
        UiKit.applyRoundedOutline(mCard, dp(radius));

        if (isBottom) {
            FrameLayout handleWrap = new FrameLayout(ctx);
            handleWrap.setPadding(0, dp(10), 0, dp(2));
            View bar = new View(ctx);
            bar.setBackground(UiKit.pill(ctx, mLight ? 0x26000000 : 0x38FFFFFF, 0));
            handleWrap.addView(bar, new FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER));
            mCard.addView(handleWrap);
        }

        // Header bar
        mHeaderContainer = new LinearLayout(ctx);
        mHeaderContainer.setOrientation(LinearLayout.HORIZONTAL);
        mHeaderContainer.setGravity(Gravity.CENTER_VERTICAL);
        mHeaderContainer.setPadding(dp(12), dp(14), dp(12), dp(12));

        mHeaderBackWrap = LiquidViews.createCircleIcon(
                ctx, LiquidIcon.BACK, mLight, 30f, 16f, () -> handleBackAction("header"));
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backLp.rightMargin = dp(4);
        mHeaderBackWrap.setLayoutParams(backLp);
        mHeaderContainer.addView(mHeaderBackWrap);

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        mHeaderTitle = new TextView(ctx);
        mHeaderTitle.setTextColor(ThemeManager.textPrimary(mLight));
        mHeaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        mHeaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mHeaderTitle.setMaxLines(2);
        mHeaderTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mHeaderTitle);

        mHeaderSub = new TextView(ctx);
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

        mHeaderActions = new LinearLayout(ctx);
        mHeaderActions.setOrientation(LinearLayout.HORIZONTAL);
        mHeaderActions.setGravity(Gravity.CENTER_VERTICAL);
        mHeaderContainer.addView(mHeaderActions);

        mCard.addView(mHeaderContainer);
        mHeaderDivider = DialogStyle.makeHairline(ctx, mLight);
        mCard.addView(mHeaderDivider);

        // Scrollable body
        int maxBodyPx = (int) (dm.heightPixels * (isFull ? 0.80 : mWin.maxHeightRatio * 0.78));
        mBodyScroll = new MaxHeightScrollView(ctx, maxBodyPx);
        mBodyScroll.setVerticalScrollBarEnabled(false);
        mBodyScroll.setFillViewport(isFull);
        mBodyHost = new FrameLayout(ctx);
        mBodyScroll.addView(mBodyHost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams bodyLp = isFull
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mCard.addView(mBodyScroll, bodyLp);

        // Sticky footer
        mFooterDivider = DialogStyle.makeHairline(ctx, mLight);
        mFooterDivider.setVisibility(View.GONE);
        mCard.addView(mFooterDivider);

        mFooterContainer = new LinearLayout(ctx);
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
            int bm = mIsStacked ? dp(22) : dp(10);
            cardLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            cardLp.setMargins(bm, dp(40), bm, dp(10));
        } else if (isTop) {
            int tm = mIsStacked ? dp(32) : dp(16);
            cardLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            cardLp.setMargins(tm, dp(14), tm, dp(24));
        } else if (isFull) {
            int fm = mIsStacked ? dp(22) : dp(10);
            cardLp.gravity = Gravity.CENTER;
            cardLp.setMargins(fm, dp(10), fm, dp(10));
        } else {
            cardLp.gravity = Gravity.CENTER;
            int hMargin = mWin.widthDp > 0 || mWin.widthRatio > 0 ? 0 : dp(mIsStacked ? 42 : 24);
            cardLp.setMargins(hMargin, dp(24), hMargin, dp(24));
        }
        if (mIsStacked) {
            mCard.setElevation(dp(12));
        }
        mCardArea.addView(mCard, cardLp);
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
        mBodyScroll.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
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

        if (mCallbacks != null && !TextUtils.isEmpty(page.title)) {
            mCallbacks.onLayerTitleChanged(this, page.title);
        }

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
            final EditText target = mRendered.focusInput;
            target.setFocusable(true);
            target.setFocusableInTouchMode(true);
            target.post(() -> {
                target.requestFocus();
                target.setSelection(target.getText() == null ? 0 : target.getText().length());
            });
            target.postDelayed(() -> {
                if (mClosing) return;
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
        Context ctx = getContext();
        if ("close".equalsIgnoreCase(bs.icon)) {
            TextView x = new TextView(ctx);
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
        TextView tv = new TextView(ctx);
        tv.setText(UiKit.parseRichText(bs.text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT, Boolean.TRUE.equals(bs.bold) ? Typeface.BOLD : Typeface.NORMAL);
        tv.setTextColor(DialogStyle.parseColor(bs.color, mLight, ThemeManager.accent(mLight)));
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        UiKit.applyPressEffect(tv, null, mLight, 8);
        tv.setOnClickListener(v -> handleButtonClick(bs, "header"));
        if (!bs.id.isEmpty()) {
            mChromeBindings.put(bs.id, new DialogRenderer.ComponentBinding(tv, false) {
                @Override
                public void patch(JSONObject props) {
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
        Context ctx = getContext();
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
            final LiquidGlassButtonView btn = DialogStyle.createGlassButton(
                    ctx, bs, mLight, compact, fillW, () -> handleButtonClick(bs, "button"));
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
                    @Override
                    public void patch(JSONObject props) {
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
    // User Interactions & Navigation
    // =========================================================================

    private void handleButtonClick(DialogSpec.ButtonSpec bs, String source) {
        if (bs.disabled) {
            if (!TextUtils.isEmpty(bs.disabledReason)) {
                Toast.makeText(getContext(), bs.disabledReason, Toast.LENGTH_SHORT).show();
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
                closeLayer(false, DialogSession.CLOSE_REASON_USER);
            }
            return;
        }
        if ("submit".equals(act) && mRendered != null) {
            String err = mRendered.validateAll();
            if (err != null) {
                Toast.makeText(getContext(), err, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        String evType = "submit".equals(act) ? "submit" : "click";
        Object val = bs.value.isEmpty() ? bs.text : bs.value;
        emitToSession(evType, bs.id, val, source);
        if (bs.close || mWin.closeOnAction) {
            closeLayer(false, DialogSession.CLOSE_REASON_USER);
        }
    }

    private void handleOutsideTap() {
        if (!mWin.cancelOnTouchOutside) return;
        if (mWin.interceptClose) {
            emitToSession("close_request", "outside", null, "outside");
        } else {
            closeLayer(false, DialogSession.CLOSE_REASON_USER);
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
            closeLayer(false, DialogSession.CLOSE_REASON_USER);
        }
    }

    private void emitToSession(String type, String id, Object value, String source) {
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

    private JSONArray buildPathArray() {
        JSONArray arr = new JSONArray();
        for (PageEntry e : mPageStack) {
            arr.put(!e.spec.id.isEmpty() ? e.spec.id : e.spec.title);
        }
        return arr;
    }

    // =========================================================================
    // DialogRenderer.EventSink
    // =========================================================================

    @Override
    public void onEvent(String type, String id, Object value, String source, boolean autoClose) {
        emitToSession(type, id, value, source);
        if (autoClose || (mWin.closeOnAction && ("click".equals(type) || "submit".equals(type) || "timeout".equals(type)))) {
            closeLayer(false, DialogSession.CLOSE_REASON_USER);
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
            Toast.makeText(getContext(), message, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onCopyText(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("ShortcutX", text == null ? "" : text));
                Toast.makeText(getContext(), "已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    // =========================================================================
    // DialogSession.Host (Main thread)
    // =========================================================================

    @Override
    public void onRenderPage(DialogSpec.PageSpec page) {
        if (mClosing || page == null) return;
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
        if (mClosing || id == null || props == null) return;
        DialogRenderer.ComponentBinding b = mRendered != null ? mRendered.bindings.get(id) : null;
        if (b != null) b.patch(props);
        DialogRenderer.ComponentBinding cb = mChromeBindings.get(id);
        if (cb != null) cb.patch(props);
    }

    @Override
    public void onPushPage(DialogSpec.PageSpec page) {
        if (mClosing || page == null) return;
        saveCurrentScrollY();
        mPageStack.add(new PageEntry(page));
        renderCurrentPage(1, 0);
    }

    @Override
    public void onPopPages(int count) {
        if (mClosing || mPageStack.size() <= 1) return;
        int targetSize = Math.max(1, mPageStack.size() - Math.max(1, count));
        while (mPageStack.size() > targetSize) {
            mPageStack.remove(mPageStack.size() - 1);
        }
        PageEntry target = currentEntry();
        renderCurrentPage(-1, target != null ? target.scrollY : 0);
    }

    @Override
    public void onPopTo(Object target) {
        if (mClosing || mPageStack.size() <= 1) return;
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
        if (mClosing) return;
        DialogSpec.PageSpec page = currentPage();
        if (page == null) return;
        if (title != null) page.title = title;
        if (subtitle != null) page.subtitle = subtitle;
        renderHeader(page);
        if (mCallbacks != null && !TextUtils.isEmpty(page.title)) {
            mCallbacks.onLayerTitleChanged(this, page.title);
        }
    }

    @Override
    public void onSetValue(String id, Object value) {
        if (mClosing || mRendered == null) return;
        DialogRenderer.ComponentBinding b = mRendered.bindings.get(id);
        if (b != null) b.writeValue(value);
    }

    @Override
    public void onUpdateOptions(JSONObject opts) {
        if (mClosing) return;
        if (mCallbacks != null) {
            mCallbacks.onLayerFlagsChanged(this);
        }
    }

    @Override
    public void onSetExcludeFromScreenshot(boolean exclude) {
        if (mClosing) return;
        if (mCallbacks != null) {
            mCallbacks.onLayerFlagsChanged(this);
        }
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

    @Override
    public void onShowToast(String message) {
        onToast(message);
    }

    @Override
    public void onMinimizeHost() {
        hideKeyboard();
        if (mCallbacks != null) {
            mCallbacks.onMinimizeRequested();
        }
    }

    @Override
    public boolean onIsHostForeground() {
        return !mClosing && mCallbacks != null && mCallbacks.isHostResumed();
    }

    @Override
    public void onCloseRequested(boolean immediate) {
        closeLayer(immediate, mSession.getCloseReason().isEmpty()
                ? DialogSession.CLOSE_REASON_SCRIPT : mSession.getCloseReason());
    }

    // =========================================================================
    // Animations & Teardown (GPU RenderThread, post-layout for zero-drop frames)
    // =========================================================================

    private String resolveAnim() {
        if (!TextUtils.isEmpty(mWin.animation)) return mWin.animation;
        if ("bottom".equals(mWin.position)) return "slide_up";
        if ("top".equals(mWin.position)) return "slide_down";
        return "scale";
    }

    private void scheduleEnterAnimation() {
        if (mClosing) return;
        final String anim = resolveAnim();
        if ("none".equals(anim)) {
            mEnterStarted = true;
            mCard.setAlpha(1f);
            if (mStackScrim != null) mStackScrim.setAlpha(STACKED_EXTRA_SCRIM_ALPHA);
            return;
        }

        // Set initial hidden/offset state BEFORE Frame 0 draws so there is never a hard flash.
        mCard.setAlpha(0f);
        if ("slide_up".equals(anim)) {
            mCard.setTranslationY(dp(88));
        } else if ("slide_down".equals(anim)) {
            mCard.setTranslationY(-dp(44));
        } else if (!"fade".equals(anim)) {
            mCard.setScaleX(0.88f);
            mCard.setScaleY(0.88f);
            mCard.setTranslationY(dp(24));
        }

        // If host Activity has already committed Frame 0 (e.g. stacked confirm or handoff layer),
        // wait only for this card's own first frame commit so pivot + Compose shaders are warm.
        if (mCallbacks != null && mCallbacks.isHostFirstFrameCommitted()) {
            final Runnable trigger = this::startPendingEnterAnimation;
            mCard.getViewTreeObserver().registerFrameCommitCallback(() -> mCard.postOnAnimation(trigger));
            mCard.postDelayed(trigger, 90);
        }
        // Otherwise OverlayDialogActivity.scheduleSynchronizedInitialEnter() calls
        // startPendingEnterAnimation() in exact VSYNC lockstep with mHostScrim!
    }

    /** Starts the enter animation once if it has not yet started (synchronized with host scrim). */
    public void startPendingEnterAnimation() {
        if (mClosing || mEnterStarted) return;
        mEnterStarted = true;
        final String anim = resolveAnim();
        if (mCard.getWidth() > 0 && mCard.getHeight() > 0) {
            mCard.setPivotX(mCard.getWidth() * 0.5f);
            mCard.setPivotY(mCard.getHeight() * 0.5f);
        }
        if (mStackScrim != null) {
            mStackScrim.animate().cancel();
            mStackScrim.animate()
                    .alpha(STACKED_EXTRA_SCRIM_ALPHA)
                    .setDuration(240)
                    .setInterpolator(EASE_OUT)
                    .start();
        }
        mCard.animate().cancel();
        if ("slide_up".equals(anim)) {
            mCard.animate().alpha(1f).translationY(0f)
                    .setDuration(300).setInterpolator(EASE_OUT).start();
        } else if ("slide_down".equals(anim)) {
            mCard.animate().alpha(1f).translationY(0f)
                    .setDuration(270).setInterpolator(EASE_OUT).start();
        } else if ("fade".equals(anim)) {
            mCard.animate().alpha(1f)
                    .setDuration(240).setInterpolator(EASE_OUT).start();
        } else {
            mCard.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                    .setDuration(300).setInterpolator(EASE_OUT).start();
        }
    }

    private void closeLayer(boolean immediate, String closeReason) {
        if (mClosing) return;
        mClosing = true;
        mEnterStarted = true;
        hideKeyboard();
        mSession.markClosed(closeReason);

        boolean hostResumed = mCallbacks != null && mCallbacks.isHostResumed();
        String anim = resolveAnim();
        boolean instant = immediate || !hostResumed || "none".equals(anim);
        if (mCallbacks != null) {
            mCallbacks.onLayerClosing(this, instant);
        }
        if (instant) {
            dispose();
            if (mCallbacks != null) mCallbacks.onLayerClosed(this);
            return;
        }

        if (mStackScrim != null) {
            mStackScrim.animate().cancel();
            mStackScrim.animate().alpha(0f).setDuration(170).setInterpolator(EASE_IN).start();
        }

        Runnable done = () -> {
            dispose();
            if (mCallbacks != null) mCallbacks.onLayerClosed(this);
        };

        mCard.setPivotX(mCard.getWidth() * 0.5f);
        mCard.setPivotY(mCard.getHeight() * 0.5f);
        mCard.animate().cancel();
        if ("slide_up".equals(anim)) {
            mCard.animate().alpha(0f).translationY(dp(72)).setDuration(200)
                    .setInterpolator(EASE_IN).withEndAction(done).start();
        } else if ("slide_down".equals(anim)) {
            mCard.animate().alpha(0f).translationY(-dp(36)).setDuration(185)
                    .setInterpolator(EASE_IN).withEndAction(done).start();
        } else if ("fade".equals(anim)) {
            mCard.animate().alpha(0f).setDuration(180)
                    .setInterpolator(EASE_IN).withEndAction(done).start();
        } else {
            mCard.animate().alpha(0f).scaleX(0.90f).scaleY(0.90f).translationY(dp(16)).setDuration(190)
                    .setInterpolator(EASE_IN).withEndAction(done).start();
        }
    }

    private void showKeyboard(View v) {
        if (v == null) return;
        try {
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && getWindowToken() != null) {
                imm.hideSoftInputFromWindow(getWindowToken(), 0);
            }
        } catch (Throwable ignored) {
        }
    }

    private int dp(int v) {
        return DialogStyle.dp(getContext(), v);
    }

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
