package com.lilinnan.shortcutx.dialog;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.javascript.Scriptable;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Live handle to a single modal dialog layer returned to scripts by {@code api.ui.open()},
 * {@code api.ui.loading()}, {@code api.ui.progress()}, and {@code api.ui.active()}.
 *
 * <p>All methods are thread-safe and callable from synchronous Rhino worker threads.
 * Multiple {@code DialogSession} instances belonging to the same script execution share ONE
 * {@link com.lilinnan.shortcutx.OverlayDialogActivity} host (in-window modal layer stack),
 * eliminating multi-Activity launch flicker and task-removal races.</p>
 */
public final class DialogSession {

    public static final String CLOSE_REASON_USER = "user";
    public static final String CLOSE_REASON_SCRIPT = "script";
    public static final String CLOSE_REASON_STOPPED = "stopped";
    public static final String CLOSE_REASON_HOST = "host_closed";

    /** Implemented by {@link DialogModalView} on the UI thread. */
    public interface Host {
        void onRenderPage(DialogSpec.PageSpec page);
        void onPatchComponent(String id, JSONObject props);
        void onPushPage(DialogSpec.PageSpec page);
        void onPopPages(int count);
        void onPopTo(Object target);
        void onSetTitle(String title, String subtitle);
        void onSetValue(String id, Object value);
        void onUpdateOptions(JSONObject opts);
        void onSetExcludeFromScreenshot(boolean exclude);
        JSONObject onReadValues();
        int onGetDepth();
        String onGetPageId();
        JSONArray onGetPath();
        void onShowToast(String message);
        void onMinimizeHost();
        boolean onIsHostForeground();
        void onCloseRequested(boolean immediate);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final JSONObject SENTINEL_CLOSED = new JSONObject();

    public final String id;
    public final String runToken;
    public final DialogSpec.WindowSpec spec;

    private final Scriptable mScope;
    private final CountDownLatch mReadyLatch = new CountDownLatch(1);
    private final AtomicBoolean mClosed = new AtomicBoolean(false);
    private final LinkedBlockingQueue<JSONObject> mEvents = new LinkedBlockingQueue<>();
    private final Queue<Runnable> mPendingUiOps = new ArrayDeque<>();

    private volatile WeakReference<Host> mHostRef = new WeakReference<>(null);
    private volatile JSONObject mLastValues = new JSONObject();
    private volatile String mCloseReason = "";

    public DialogSession(String id, String runToken, DialogSpec.WindowSpec spec, Scriptable scope) {
        this.id = id;
        this.runToken = runToken == null ? "" : runToken;
        this.spec = spec != null ? spec : new DialogSpec.WindowSpec();
        this.mScope = scope;
    }

    // =========================================================================
    // Host Lifecycle (called on Main thread by DialogModalView)
    // =========================================================================

    public void attachHost(Host host) {
        synchronized (mPendingUiOps) {
            mHostRef = new WeakReference<>(host);
            mReadyLatch.countDown();
            if (mClosed.get()) {
                host.onCloseRequested(true);
                mPendingUiOps.clear();
                return;
            }
            while (!mPendingUiOps.isEmpty()) {
                Runnable op = mPendingUiOps.poll();
                if (op != null) op.run();
            }
        }
    }

    public boolean awaitReady(long timeoutMs) {
        try {
            return mReadyLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void emitEvent(JSONObject event) {
        if (event == null) return;
        JSONObject vals = event.optJSONObject("values");
        if (vals != null) mLastValues = vals;
        mEvents.offer(event);
    }

    /** Marks this session closed without re-requesting a host animation (used when host dismissed itself). */
    public void markClosed() {
        markClosed(CLOSE_REASON_USER);
    }

    public void markClosed(String reason) {
        if (mClosed.compareAndSet(false, true)) {
            mCloseReason = reason == null ? "" : reason;
            mReadyLatch.countDown();
            mEvents.offer(SENTINEL_CLOSED);
            DialogManager.onSessionClosed(this, false);
        }
    }

    /** Internal close called by DialogManager when stopping a script run (immediate teardown). */
    void forceCloseForStop() {
        if (mClosed.compareAndSet(false, true)) {
            mCloseReason = CLOSE_REASON_STOPPED;
            mReadyLatch.countDown();
            mEvents.offer(SENTINEL_CLOSED);
            MAIN.post(() -> {
                Host h = mHostRef.get();
                if (h != null) h.onCloseRequested(true);
            });
        }
    }

    private void runOnHost(final Consumer<Host> action) {
        if (mClosed.get()) return;
        MAIN.post(() -> {
            if (mClosed.get()) return;
            synchronized (mPendingUiOps) {
                Host h = mHostRef.get();
                if (h != null) {
                    action.accept(h);
                } else if (!mClosed.get()) {
                    mPendingUiOps.offer(() -> {
                        Host attached = mHostRef.get();
                        if (attached != null && !mClosed.get()) {
                            action.accept(attached);
                        }
                    });
                }
            }
        });
    }

    private <T> T callOnHostSync(final Function<Host, T> reader, final T fallback) {
        Host h = mHostRef.get();
        if (h == null || mClosed.get()) return fallback;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            T v = reader.apply(h);
            return v != null ? v : fallback;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        @SuppressWarnings("unchecked")
        final T[] box = (T[]) new Object[]{fallback};
        MAIN.post(() -> {
            try {
                Host active = mHostRef.get();
                if (active != null && !mClosed.get()) {
                    T v = reader.apply(active);
                    if (v != null) box[0] = v;
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return box[0];
    }

    // =========================================================================
    // Public JS API
    // =========================================================================

    /** Returns {@code true} while this dialog layer is open. */
    public boolean isOpen() {
        return !mClosed.get();
    }

    /** Returns {@code true} after this dialog layer has closed. */
    public boolean isClosed() {
        return mClosed.get();
    }

    /** Returns why the dialog closed: {@code "user"}, {@code "script"}, {@code "stopped"}, {@code "host_closed"}, or {@code ""} if still open. */
    public String getCloseReason() {
        return mCloseReason;
    }

    /** Blocks until the next interaction event (default 30 min), returning a native JS object or {@code null} if closed. */
    public Object waitEvent() {
        return waitEvent(30L * 60L * 1000L);
    }

    /** Blocks up to {@code timeoutMs} ms for the next event. Returns {@code {type:"timeout"}} on timeout or {@code null} if closed. */
    public Object waitEvent(long timeoutMs) {
        JSONObject ev = waitEventRaw(timeoutMs);
        return ev == null ? null : RhinoBridge.toJs(ev, mScope);
    }

    /** Non-blocking event poll: immediately returns the next queued event JS object, or {@code null} if none is queued or closed. */
    public Object pollEvent() {
        JSONObject ev = mEvents.poll();
        if (ev == null) return null;
        if (ev == SENTINEL_CLOSED) {
            mEvents.offer(SENTINEL_CLOSED);
            return null;
        }
        return RhinoBridge.toJs(ev, mScope);
    }

    /** Immediately drains any stale queued UI events without blocking. */
    public DialogSession clearEvents() {
        while (true) {
            JSONObject ev = mEvents.poll();
            if (ev == null) break;
            if (ev == SENTINEL_CLOSED) {
                mEvents.offer(SENTINEL_CLOSED);
                break;
            }
        }
        return this;
    }

    /** Internal Java helper returning raw {@link JSONObject} event ({@code null} if closed). */
    public JSONObject waitEventRaw(long timeoutMs) {
        if (mClosed.get() && mEvents.isEmpty()) return null;
        try {
            long wait = timeoutMs <= 0 ? (30L * 60L * 1000L) : timeoutMs;
            JSONObject ev = mEvents.poll(wait, TimeUnit.MILLISECONDS);
            if (ev == null) {
                JSONObject timeout = new JSONObject();
                try {
                    timeout.put("type", "timeout");
                } catch (Throwable ignored) {
                }
                return timeout;
            }
            if (ev == SENTINEL_CLOSED) {
                return null;
            }
            return ev;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Replaces the current top page in-place (preserving scroll position when same page ID).
     * Also accepts optional window options ({@code cancelable}, {@code cancelOnTouchOutside},
     * {@code cancelOnBack}, {@code interceptClose}, {@code dim}, {@code excludeFromScreenshot},
     * {@code secure}) so a loading dialog can smoothly morph into an interactive page in-place!
     */
    public DialogSession render(Object pageSpec) {
        JSONObject obj = RhinoBridge.toJsonObject(pageSpec);
        if (obj == null) return this;
        applyOptionsIfPresent(obj);
        final DialogSpec.PageSpec page = DialogSpec.PageSpec.fromJson(obj);
        runOnHost(h -> h.onRenderPage(page));
        return this;
    }

    /** Alias of {@link #render(Object)}. */
    public DialogSession update(Object pageSpec) {
        return render(pageSpec);
    }

    /**
     * Dynamically updates window/layer options at runtime:
     * {@code { cancelable, cancelOnTouchOutside, cancelOnBack, interceptClose, dim, excludeFromScreenshot, secure }}.
     */
    public DialogSession setOptions(Object rawOptions) {
        JSONObject opts = RhinoBridge.toJsonObject(rawOptions);
        if (opts == null) return this;
        applyOptionsIfPresent(opts);
        return this;
    }

    private void applyOptionsIfPresent(JSONObject opts) {
        boolean hasAny = false;
        if (opts.has("cancelable")) {
            boolean c = opts.optBoolean("cancelable", true);
            spec.cancelOnTouchOutside = c;
            spec.cancelOnBack = c;
            hasAny = true;
        }
        if (opts.has("cancelOnTouchOutside")) {
            spec.cancelOnTouchOutside = opts.optBoolean("cancelOnTouchOutside", spec.cancelOnTouchOutside);
            hasAny = true;
        }
        if (opts.has("cancelOnBack")) {
            spec.cancelOnBack = opts.optBoolean("cancelOnBack", spec.cancelOnBack);
            hasAny = true;
        }
        if (opts.has("interceptClose")) {
            spec.interceptClose = opts.optBoolean("interceptClose", spec.interceptClose);
            hasAny = true;
        }
        if (opts.has("dim")) {
            double d = opts.optDouble("dim", spec.dim);
            if (!Double.isNaN(d)) spec.dim = (float) Math.max(0.0, Math.min(1.0, d));
            hasAny = true;
        }
        if (opts.has("excludeFromScreenshot") || opts.has("hideInScreenshot") || opts.has("skipScreenshot")) {
            spec.excludeFromScreenshot = opts.optBoolean("excludeFromScreenshot",
                    opts.optBoolean("hideInScreenshot",
                            opts.optBoolean("skipScreenshot", spec.excludeFromScreenshot)));
            hasAny = true;
        }
        if (opts.has("secure")) {
            spec.secure = opts.optBoolean("secure", spec.secure);
            hasAny = true;
        }
        if (hasAny) {
            final JSONObject snapshot = opts;
            runOnHost(h -> h.onUpdateOptions(snapshot));
        }
    }

    /** Incrementally patches a component or button by {@code id} without re-rendering the page. */
    public DialogSession patch(final String targetId, Object props) {
        if (targetId == null || targetId.isEmpty()) return this;
        final JSONObject patchObj = RhinoBridge.toJsonObject(props);
        if (patchObj == null) return this;
        runOnHost(h -> h.onPatchComponent(targetId, patchObj));
        return this;
    }

    /** Pushes a new page onto this dialog's navigation stack with a slide-in transition. */
    public DialogSession push(Object pageSpec) {
        JSONObject obj = RhinoBridge.toJsonObject(pageSpec);
        if (obj == null) return this;
        final DialogSpec.PageSpec page = DialogSpec.PageSpec.fromJson(obj);
        runOnHost(h -> h.onPushPage(page));
        return this;
    }

    /** Pops the top page off the navigation stack. */
    public DialogSession pop() {
        return pop(1);
    }

    /** Pops {@code count} pages off the navigation stack (keeps at least the root page). */
    public DialogSession pop(final int count) {
        final int n = Math.max(1, count);
        runOnHost(h -> h.onPopPages(n));
        return this;
    }

    /** Pops back to a specific page {@code id} (string) or stack depth (1 = root). */
    public DialogSession popTo(final Object pageIdOrDepth) {
        if (RhinoBridge.isNullOrUndefined(pageIdOrDepth)) return this;
        runOnHost(h -> h.onPopTo(pageIdOrDepth));
        return this;
    }

    /** Updates the current page's title (and optional subtitle) in-place. */
    public DialogSession setTitle(String title) {
        return setTitle(title, null);
    }

    public DialogSession setTitle(final String title, final String subtitle) {
        runOnHost(h -> h.onSetTitle(title, subtitle));
        return this;
    }

    /** Sets the value of a bound input/control component by {@code id}. */
    public DialogSession setValue(final String targetId, final Object value) {
        if (targetId == null || targetId.isEmpty()) return this;
        final Object normalized = RhinoBridge.toJsonValue(value, 0);
        runOnHost(h -> h.onSetValue(targetId, normalized));
        return this;
    }

    /** Convenience helper for progress dialogs (patches component id {@code "progress"}). */
    public DialogSession setProgress(int current) {
        return setProgress(current, null, -1);
    }

    public DialogSession setProgress(int current, String label) {
        return setProgress(current, label, -1);
    }

    public DialogSession setProgress(int current, String label, int max) {
        JSONObject p = new JSONObject();
        try {
            p.put("value", current);
            if (label != null) p.put("label", label);
            if (max > 0) p.put("max", max);
        } catch (Throwable ignored) {
        }
        runOnHost(h -> h.onPatchComponent("progress", p));
        return this;
    }

    /** Convenience helper for loading dialogs (patches component id {@code "spinner"}). */
    public DialogSession setLoading(String text) {
        return setLoading(text, null);
    }

    public DialogSession setLoading(String text, String subtext) {
        JSONObject p = new JSONObject();
        try {
            if (text != null) p.put("text", text);
            if (subtext != null) p.put("subtext", subtext);
        } catch (Throwable ignored) {
        }
        runOnHost(h -> h.onPatchComponent("spinner", p));
        return this;
    }

    /** Synchronously reads all current form/control values on the active page as a native JS object. */
    public Object getValues() {
        return RhinoBridge.toJs(getValuesRaw(), mScope);
    }

    public JSONObject getValuesRaw() {
        JSONObject vals = callOnHostSync(Host::onReadValues, mLastValues);
        if (vals != null) mLastValues = vals;
        return mLastValues;
    }

    /** Synchronously reads the current navigation stack depth (1 = root, 0 if closed). */
    public int getDepth() {
        return callOnHostSync(Host::onGetDepth, 0);
    }

    /** Synchronously reads the current top page's {@code id} (empty string if unset or closed). */
    public String getPageId() {
        return callOnHostSync(Host::onGetPageId, "");
    }

    /** Synchronously reads the navigation path (each page's {@code id || title}) as a native JS string array. */
    public Object getPath() {
        return RhinoBridge.toJs(callOnHostSync(Host::onGetPath, new JSONArray()), mScope);
    }

    /**
     * Dynamically toggles whether this dialog is excluded from {@code api.screen.capture()} captures
     * (immediately updates both HyperOS native {@code SKIP_SCREENSHOT} and soft-hide state on the live window).
     */
    public DialogSession setExcludeFromScreenshot(final boolean exclude) {
        spec.excludeFromScreenshot = exclude;
        runOnHost(h -> h.onSetExcludeFromScreenshot(exclude));
        return this;
    }

    /** Returns whether screenshot exclusion is currently enabled on this dialog. */
    public boolean isExcludeFromScreenshot() {
        return spec.excludeFromScreenshot;
    }

    /** Shows a brief toast from the dialog context. */
    public DialogSession toast(final String message) {
        if (message == null) return this;
        runOnHost(h -> h.onShowToast(message));
        return this;
    }

    /** Moves the dialog host task to the background (returning to the previous app; restorable via notification or Recents). */
    public DialogSession minimize() {
        runOnHost(Host::onMinimizeHost);
        return this;
    }

    /** Returns {@code true} if the dialog host Activity is currently resumed in the foreground. */
    public boolean isForeground() {
        Boolean v = callOnHostSync(Host::onIsHostForeground, Boolean.FALSE);
        return Boolean.TRUE.equals(v);
    }

    /** Closes this dialog layer cleanly and unblocks any waiting {@link #waitEvent()} calls. */
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mCloseReason = CLOSE_REASON_SCRIPT;
            mReadyLatch.countDown();
            mEvents.offer(SENTINEL_CLOSED);
            DialogManager.onSessionClosed(this, false);
            MAIN.post(() -> {
                Host h = mHostRef.get();
                if (h != null) h.onCloseRequested(false);
            });
        }
    }
}
