package com.lilinnan.shortcutx;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.lilinnan.shortcutx.api.AiApi;
import com.lilinnan.shortcutx.api.ApiHost;
import com.lilinnan.shortcutx.api.AppApi;
import com.lilinnan.shortcutx.api.ClipboardApi;
import com.lilinnan.shortcutx.api.DeviceApi;
import com.lilinnan.shortcutx.api.FridaApi;
import com.lilinnan.shortcutx.api.FsApi;
import com.lilinnan.shortcutx.api.MediaApi;
import com.lilinnan.shortcutx.api.NetApi;
import com.lilinnan.shortcutx.api.ScreenApi;
import com.lilinnan.shortcutx.api.ShellApi;
import com.lilinnan.shortcutx.api.StoreApi;
import com.lilinnan.shortcutx.api.UtilApi;
import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.DialogApi;

import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;

import java.util.Calendar;

/**
 * Modular host API exposed to JavaScript scripts as the global object {@code api}.
 *
 * <p>Top-level primitives: {@link #log}, {@link #toast}, {@link #sleep}, {@link #sleepUntil},
 * {@link #getScriptId}, {@link #onStop}, {@link #isStopped}.</p>
 *
 * <p>Domain namespaces: {@link #ui}, {@link #app}, {@link #screen}, {@link #net}, {@link #ai},
 * {@link #store}, {@link #fs}, {@link #clipboard}, {@link #device}, {@link #media},
 * {@link #shell}, {@link #frida}, {@link #util}.</p>
 */
public class ScriptApi {

    private static final String TAG = "ShortcutX-Script";
    private static final Handler SHARED_MAIN_HANDLER = new Handler(Looper.getMainLooper());
    /** Unified prefix returned by {@code api.ai.chat} on error so callers can distinguish errors from model output. */
    public static final String AI_ERROR_PREFIX = "【AI错误】";
    /** Legacy SharedPreferences prefix cleaned up when deleting a script's storage. */
    public static final String PREF_KV_PREFIX = "shortcutx_kv_";

    private final Context mContext;
    private final String mScriptId;
    private final ScriptExecution mExecution;

    /** Declarative dialog engine ({@code api.ui.*}). */
    public final DialogApi ui;
    /** App launch, sharing, inspection, script chaining, and HyperOS power policy ({@code api.app.*}). */
    public final AppApi app;
    /** Screen capture, display info, touch/key automation, and image helpers ({@code api.screen.*}). */
    public final ScreenApi screen;
    /** HTTP requests, downloads, file upload, network diagnostics, and URL parsing ({@code api.net.*}). */
    public final NetApi net;
    /** OpenAI-compatible multimodal chat ({@code api.ai.*}). */
    public final AiApi ai;
    /** Per-script isolated KV store ({@code api.store.*}). */
    public final StoreApi store;
    /** Local file I/O ({@code api.fs.*}). */
    public final FsApi fs;
    /** System clipboard text/image/HTML ({@code api.clipboard.*}). */
    public final ClipboardApi clipboard;
    /** Hardware sensors, toggles, haptics, notifications, alarms, and SettingsProvider ({@code api.device.*}). */
    public final DeviceApi device;
    /** Media keys, volume/ringer, TTS, beep, and audio playback ({@code api.media.*}). */
    public final MediaApi media;
    /** Root shell execution ({@code api.shell.*}). */
    public final ShellApi shell;
    /** Per-script isolated Frida injection bridge ({@code api.frida.*}). */
    public final FridaApi frida;
    /** Time, UUID, hash, encoding, regex, and JSON utilities ({@code api.util.*}). */
    public final UtilApi util;

    public ScriptApi(Context context) {
        this(context, null, null, null, null);
    }

    public ScriptApi(Context context, String scriptId) {
        this(context, scriptId, null, null, null);
    }

    public ScriptApi(Context context, String scriptId, String runToken, Scriptable scope) {
        this(context, scriptId, runToken, scope, null);
    }

    public ScriptApi(Context context, String scriptId, String runToken, Scriptable scope, ScriptExecution execution) {
        this.mContext = context.getApplicationContext();
        this.mScriptId = (scriptId == null || scriptId.trim().isEmpty()) ? null : scriptId.trim();
        this.mExecution = execution;

        ApiHost host = new ApiHost(this.mContext, this.mScriptId, runToken, scope, this, execution);
        this.ui = new DialogApi(this.mContext, this, runToken, scope);
        this.shell = new ShellApi(host);
        this.store = new StoreApi(host);
        this.fs = new FsApi(host);
        this.clipboard = new ClipboardApi(host);
        this.util = new UtilApi();
        this.net = new NetApi(host);
        this.screen = new ScreenApi(host);
        this.ai = new AiApi(host);
        this.app = new AppApi(host);
        this.device = new DeviceApi(host);
        this.media = new MediaApi(host);
        this.frida = new FridaApi(host);
    }

    /** Lightweight static Toast helper without constructing a full {@link ScriptApi}. */
    public static void showToast(Context context, String message) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final String text = message == null ? "" : message;
        SHARED_MAIN_HANDLER.post(() -> Toast.makeText(app, text, Toast.LENGTH_SHORT).show());
    }

    public String getScriptId() {
        return mScriptId == null ? "" : mScriptId;
    }

    // =========================================================================
    // Top-level Primitives & Stop Lifecycle
    // =========================================================================

    /**
     * Registers a cleanup listener invoked when the user clicks "停止" in the notification or calls
     * {@code stop_script} via MCP. Multiple listeners may be registered; all run in registration
     * order inside a bounded cleanup window before the script exits.
     */
    public void onStop(Object fn) {
        if (mExecution != null && fn instanceof Function) {
            mExecution.addStopCallback((Function) fn);
        }
    }

    /** Returns {@code true} once the user has requested this script run to stop. */
    public boolean isStopped() {
        return mExecution != null && mExecution.isStopped();
    }

    /**
     * Internal stop-gate helper: {@code true} after Stop is requested and BEFORE entering the
     * {@code onStop} cleanup window (used to silently suppress post-stop dialogs and toasts
     * without throwing extra exceptions that would skip JS {@code finally} blocks).
     */
    public boolean isStoppingOutsideCleanup() {
        return mExecution != null && mExecution.shouldAbortInstructions();
    }

    public void toast(final String message) {
        if (isStoppingOutsideCleanup()) return;
        showToast(mContext, message);
    }

    public void log(String message) {
        String text = message == null ? "" : message;
        Log.i(TAG, text);
        ScriptStore.appendLog(mContext, text);
    }

    public void sleep(long ms) {
        long remain = Math.max(0L, ms);
        if (remain == 0L) {
            if (mExecution != null && mExecution.shouldAbortInstructions()) {
                throw new ScriptExecution.ScriptStoppedError();
            }
            return;
        }
        try {
            Thread.sleep(remain);
        } catch (InterruptedException ie) {
            if (mExecution != null && mExecution.shouldAbortInstructions()) {
                throw new ScriptExecution.ScriptStoppedError();
            }
            Thread.currentThread().interrupt();
        }
        if (mExecution != null && mExecution.shouldAbortInstructions()) {
            throw new ScriptExecution.ScriptStoppedError();
        }
    }

    public void sleepUntil(String hhmm) {
        try {
            String[] parts = hhmm.trim().split(":");
            int th = Integer.parseInt(parts[0]);
            int tm = Integer.parseInt(parts[1]);
            Calendar target = Calendar.getInstance();
            target.set(Calendar.HOUR_OF_DAY, th);
            target.set(Calendar.MINUTE, tm);
            target.set(Calendar.SECOND, 0);
            target.set(Calendar.MILLISECOND, 0);
            long diff = target.getTimeInMillis() - System.currentTimeMillis();
            if (diff <= 0) diff += 24L * 60L * 60L * 1000L;
            sleep(diff);
        } catch (ScriptExecution.ScriptStoppedError sse) {
            throw sse;
        } catch (Throwable t) {
            log("sleepUntil error: " + t.getMessage());
        }
    }
}
