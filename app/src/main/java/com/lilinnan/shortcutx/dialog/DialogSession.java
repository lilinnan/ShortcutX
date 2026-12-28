package com.lilinnan.shortcutx.dialog;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;
import org.mozilla.javascript.Scriptable;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live handle to an active ShortcutX dialog instance returned to JS by {@code api.ui.open()},
 * {@code api.ui.loading()}, and {@code api.ui.progress()}.
 *
 * <p>All methods are thread-safe and callable directly from synchronous Rhino script threads.
 * Event payloads and collected form values are automatically converted to native JS objects.</p>
 */
public final class DialogSession {

    /** Implemented by {@link com.lilinnan.shortcutx.OverlayDialogActivity}. */
    public interface Host {
        void onRenderPage(DialogSpec.PageSpec page);
        void onPatchComponent(String id, JSONObject props);
        void onPushPage(DialogSpec.PageSpec page);
        void onPopPages(int count);
        void onPopTo(Object target);
        void onSetTitle(String title, String subtitle);
        void onSetValue(String id, Object value);
        JSONObject onReadValues();
        int onGetDepth();
        String onGetPageId();
        org.json.JSONArray onGetPath();
        void onShowToast(String message);
        void onCloseRequested();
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

    public DialogSession(String id, String runToken, DialogSpec.WindowSpec spec, Scriptable scope) {
        this.id = id;
        this.runToken = runToken;
        this.spec = spec;
        this.mScope = scope;
    }

    // =========================================================================
    // Host lifecycle (called by OverlayDialogActivity on Main thread)
    // =========================================================================

    public void attachHost(Host host) {
        synchronized (mPendingUiOps) {
            mHostRef = new WeakReference<>(host);
            mReadyLatch.countDown();
            if (mClosed.get()) {
                host.onCloseRequested();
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

    public void markClosed() {
        if (mClosed.compareAndSet(false, true)) {
            mReadyLatch.countDown();
            mEvents.offer(SENTINEL_CLOSED);
            DialogManager.unregister(id);
        }
    }

    private void runOnHost(final java.util.function.Consumer<Host> action) {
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

    // =========================================================================
    // Public JS API
    // =========================================================================

    /** Returns true if the dialog window is still open. */
    public boolean isOpen() {
        return !mClosed.get();
    }

    /** Blocks until the next user interaction event (default max 30 minutes), returning a native JS object or null if closed. */
    public Object waitEvent() {
        return waitEvent(30L * 60L * 1000L);
    }

    /** Blocks up to {@code timeoutMs} milliseconds for the next event. Returns {@code {type:"timeout"}} on timeout or {@code null} if closed. */
    public Object waitEvent(long timeoutMs) {
        JSONObject ev = waitEventRaw(timeoutMs);
        return ev == null ? null : RhinoBridge.toJs(ev, mScope);
    }

    /** Internal Java helper returning raw {@link JSONObject} event (null if closed). */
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

    /** Replaces the top page in-place (preserving scroll position where possible). */
    public DialogSession render(Object pageSpec) {
        JSONObject obj = RhinoBridge.toJsonObject(pageSpec);
        if (obj == null) return this;
        final DialogSpec.PageSpec page = DialogSpec.PageSpec.fromJson(obj);
        runOnHost(h -> h.onRenderPage(page));
        return this;
    }

    /** Alias of {@link #render(Object)}. */
    public DialogSession update(Object pageSpec) {
        return render(pageSpec);
    }

    /** Incrementally patches a component or button by {@code id} without re-rendering the page. */
    public DialogSession patch(final String targetId, Object props) {
        if (targetId == null || targetId.isEmpty()) return this;
        final JSONObject patchObj = RhinoBridge.toJsonObject(props);
        if (patchObj == null) return this;
        runOnHost(h -> h.onPatchComponent(targetId, patchObj));
        return this;
    }

    /** Pushes a new page onto the dialog's navigation stack with a slide-in transition. */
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

    /** Convenience helper for progress dialogs (patches the component with id "progress"). */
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

    /** Convenience helper for loading dialogs (patches the component with id "spinner"). */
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
        JSONObject vals = getValuesRaw();
        return RhinoBridge.toJs(vals, mScope);
    }

    public JSONObject getValuesRaw() {
        Host h = mHostRef.get();
        if (h == null || mClosed.get()) {
            return mLastValues;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            JSONObject v = h.onReadValues();
            if (v != null) mLastValues = v;
            return mLastValues;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final JSONObject[] box = {mLastValues};
        MAIN.post(() -> {
            try {
                Host active = mHostRef.get();
                if (active != null) {
                    JSONObject v = active.onReadValues();
                    if (v != null) {
                        mLastValues = v;
                        box[0] = v;
                    }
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

    /** Synchronously reads the current navigation stack depth (1 = root, 0 if closed). */
    public int getDepth() {
        Host h = mHostRef.get();
        if (h == null || mClosed.get()) return 0;
        if (Looper.myLooper() == Looper.getMainLooper()) return h.onGetDepth();
        final CountDownLatch latch = new CountDownLatch(1);
        final int[] box = {0};
        MAIN.post(() -> {
            try {
                Host active = mHostRef.get();
                if (active != null && !mClosed.get()) box[0] = active.onGetDepth();
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return box[0];
    }

    /** Synchronously reads the current top page's {@code id} (empty string if unset or closed). */
    public String getPageId() {
        Host h = mHostRef.get();
        if (h == null || mClosed.get()) return "";
        if (Looper.myLooper() == Looper.getMainLooper()) return h.onGetPageId();
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] box = {""};
        MAIN.post(() -> {
            try {
                Host active = mHostRef.get();
                if (active != null && !mClosed.get()) {
                    String pid = active.onGetPageId();
                    box[0] = pid == null ? "" : pid;
                }
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return box[0];
    }

    /** Synchronously reads the navigation path (each page's {@code id || title}) as a native JS string array. */
    public Object getPath() {
        Host h = mHostRef.get();
        if (h == null || mClosed.get()) return RhinoBridge.toJs(new org.json.JSONArray(), mScope);
        if (Looper.myLooper() == Looper.getMainLooper()) return RhinoBridge.toJs(h.onGetPath(), mScope);
        final CountDownLatch latch = new CountDownLatch(1);
        final org.json.JSONArray[] box = {new org.json.JSONArray()};
        MAIN.post(() -> {
            try {
                Host active = mHostRef.get();
                if (active != null && !mClosed.get()) {
                    org.json.JSONArray arr = active.onGetPath();
                    if (arr != null) box[0] = arr;
                }
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return RhinoBridge.toJs(box[0], mScope);
    }

    /** Toggles whether this dialog is excluded from {@code api.screenshot()} captures at runtime. */
    public DialogSession setExcludeFromScreenshot(boolean exclude) {
        spec.excludeFromScreenshot = exclude;
        return this;
    }

    /** Shows a brief toast from the dialog context. */
    public DialogSession toast(final String message) {
        if (message == null) return this;
        runOnHost(h -> h.onShowToast(message));
        return this;
    }

    /** Closes this dialog window cleanly and unblocks any waiting {@link #waitEvent()} calls. */
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mReadyLatch.countDown();
            mEvents.offer(SENTINEL_CLOSED);
            DialogManager.unregister(id);
            MAIN.post(() -> {
                Host h = mHostRef.get();
                if (h != null) h.onCloseRequested();
            });
        }
    }
}
