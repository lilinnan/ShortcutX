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
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.DialogApi;

import org.mozilla.javascript.Scriptable;

import java.util.Calendar;

/**
 * Modular host API exposed to JavaScript scripts as the global object {@code api}.
 *
 * <p>Top-level primitives: {@link #log}, {@link #toast}, {@link #sleep}, {@link #sleepUntil},
 * {@link #getScriptId}.</p>
 *
 * <p>Domain namespaces: {@link #ui}, {@link #app}, {@link #screen}, {@link #net}, {@link #ai},
 * {@link #store}, {@link #fs}, {@link #clipboard}, {@link #device}, {@link #media},
 * {@link #shell}, {@link #frida}, {@link #util}.</p>
 */
public class ScriptApi {

    private static final String TAG = "ShortcutX-Script";
    /** Unified prefix returned by {@code api.ai.chat} on error so callers can distinguish errors from model output. */
    public static final String AI_ERROR_PREFIX = "【AI错误】";
    /** Legacy SharedPreferences prefix cleaned up when deleting a script's storage. */
    public static final String PREF_KV_PREFIX = "shortcutx_kv_";

    private final Context mContext;
    private final String mScriptId;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** Declarative dialog engine ({@code api.ui.*}). */
    public final DialogApi ui;
    /** App launch, sharing, inspection, script chaining, and HyperOS power policy ({@code api.app.*}). */
    public final AppApi app;
    /** Screen capture, display info, touch/key automation, and image helpers ({@code api.screen.*}). */
    public final ScreenApi screen;
    /** HTTP requests, file upload, network diagnostics, and URL parsing ({@code api.net.*}). */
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
        this(context, null, null, null);
    }

    public ScriptApi(Context context, String scriptId) {
        this(context, scriptId, null, null);
    }

    public ScriptApi(Context context, String scriptId, String runToken, Scriptable scope) {
        this.mContext = context.getApplicationContext();
        this.mScriptId = (scriptId == null || scriptId.trim().isEmpty()) ? null : scriptId.trim();

        ApiHost host = new ApiHost(this.mContext, this.mScriptId, runToken, scope, this);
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

    public String getScriptId() {
        return mScriptId == null ? "" : mScriptId;
    }

    // =========================================================================
    // Top-level Primitives
    // =========================================================================

    public void toast(final String message) {
        final String text = message == null ? "" : message;
        mMainHandler.post(() -> Toast.makeText(mContext, text, Toast.LENGTH_SHORT).show());
    }

    public void log(String message) {
        String text = message == null ? "" : message;
        Log.i(TAG, text);
        ScriptStore.appendLog(mContext, text);
    }

    public void sleep(long ms) {
        try {
            Thread.sleep(Math.max(0, ms));
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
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
        } catch (Throwable t) {
            log("sleepUntil error: " + t.getMessage());
        }
    }
}
