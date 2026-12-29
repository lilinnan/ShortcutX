package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptStore;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

/**
 * Authenticated cross-process IPC gateway strictly for {@code system_server} shortcut dispatch.
 *
 * <p>Accepts {@link #METHOD_RUN_SCRIPT} calls only from {@code system_server} (UID 1000) or
 * ShortcutX itself, handing execution off to {@link ScriptRunnerService}. Frida script
 * provisioning has been separated into {@link com.lilinnan.shortcutx.frida.FridaScriptProvider}.</p>
 */
public class ScriptDispatchProvider extends ContentProvider {

    public static final String AUTHORITY = "com.lilinnan.shortcutx.provider";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);
    public static final String METHOD_RUN_SCRIPT = "run_script";
    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_SCREEN_LOCKED = "is_screen_locked";
    public static final String EXTRA_FOREGROUND_APP = "foreground_app";

    private static final String TAG = "ShortcutX-Dispatch";

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            try {
                FridaHub.ensureInitialized(ctx);
            } catch (Throwable t) {
                Log.e(TAG, "FridaHub init failed: " + t.getMessage());
            }
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (ctx == null || !METHOD_RUN_SCRIPT.equals(method)) return null;

        int callingUid = Binder.getCallingUid();
        if (callingUid != Process.SYSTEM_UID && callingUid != Process.myUid()) {
            Log.w(TAG, "Rejected unauthorized run_script call from uid=" + callingUid);
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }

        String triggerAction = extras != null ? extras.getString(EXTRA_TRIGGER_ACTION, "") : "";
        boolean isScreenLocked = extras != null && extras.getBoolean(EXTRA_SCREEN_LOCKED, false);
        String passedFg = extras != null ? extras.getString(EXTRA_FOREGROUND_APP, "") : "";
        String requestedId = arg == null ? "" : arg;

        ScriptStore.markHookActive(ctx);
        Log.i(TAG, "Dispatch -> ScriptRunnerService: trigger=" + triggerAction + ", fn=" + requestedId);

        Intent svc = new Intent(ctx, ScriptRunnerService.class);
        svc.putExtra(ScriptRunnerService.EXTRA_TRIGGER_ACTION, triggerAction);
        svc.putExtra(ScriptRunnerService.EXTRA_REQUESTED_ID, requestedId);
        svc.putExtra(ScriptRunnerService.EXTRA_SCREEN_LOCKED, isScreenLocked);
        svc.putExtra(ScriptRunnerService.EXTRA_FG_APP, passedFg);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start ScriptRunnerService: " + t.getMessage(), t);
        }

        Bundle result = new Bundle();
        result.putBoolean("ok", true);
        return result;
    }

    static boolean matchesForeground(String fgRaw, String ruleKey) {
        if (fgRaw.contains(ruleKey)) return true;
        int slash = ruleKey.indexOf('/');
        if (slash > 0 && slash + 1 < ruleKey.length() && ruleKey.charAt(slash + 1) == '.') {
            String pkg = ruleKey.substring(0, slash);
            String full = pkg + "/" + pkg + ruleKey.substring(slash + 1);
            if (fgRaw.contains(full)) return true;
        }
        return false;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
