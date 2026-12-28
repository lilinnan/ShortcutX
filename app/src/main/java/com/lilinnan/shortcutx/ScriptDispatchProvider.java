package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptStore;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Receives shortcut trigger dispatches from MainHook inside system_server via ContentResolver.call(),
 * then immediately hands off execution to ScriptRunnerService (foreground service + WakeLock)
 * so HyperOS SmartPower / Doze never freezes the process mid-script.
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
        if (getContext() != null) {
            try {
                FridaHub.ensureReceiver(getContext());
            } catch (Throwable t) {
                Log.e(TAG, "FridaHub receiver init failed: " + t.getMessage());
            }
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_RUN_SCRIPT.equals(method) || getContext() == null) {
            return null;
        }
        String triggerAction = extras != null ? extras.getString(EXTRA_TRIGGER_ACTION, "") : "";
        boolean isScreenLocked = extras != null && extras.getBoolean(EXTRA_SCREEN_LOCKED, false);
        String passedFg = extras != null ? extras.getString(EXTRA_FOREGROUND_APP, "") : "";
        String requestedId = arg == null ? "" : arg;

        ScriptStore.markHookActive(getContext());
        Log.i(TAG, "Dispatch -> ScriptRunnerService: trigger=" + triggerAction + ", fn=" + requestedId);

        Intent svc = new Intent(getContext(), ScriptRunnerService.class);
        svc.putExtra(ScriptRunnerService.EXTRA_TRIGGER_ACTION, triggerAction);
        svc.putExtra(ScriptRunnerService.EXTRA_REQUESTED_ID, requestedId);
        svc.putExtra(ScriptRunnerService.EXTRA_SCREEN_LOCKED, isScreenLocked);
        svc.putExtra(ScriptRunnerService.EXTRA_FG_APP, passedFg);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                getContext().startForegroundService(svc);
            } else {
                getContext().startService(svc);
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

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri == null || getContext() == null) {
            throw new FileNotFoundException("null uri");
        }
        String path = uri.getPath();
        if (path != null && path.startsWith("/frida_script/")) {
            String rawPkg = path.substring("/frida_script/".length());
            String safePkg = FridaScriptReceiver.sanitizePkg(rawPkg);
            if (safePkg.isEmpty() || safePkg.contains("..") || safePkg.contains("/")) {
                throw new FileNotFoundException("invalid pkg: " + rawPkg);
            }
            File file = FridaScriptReceiver.getScriptCacheFile(getContext(), safePkg);
            if (!file.exists() || !file.isFile()) {
                throw new FileNotFoundException("script file not found: " + safePkg);
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        throw new FileNotFoundException("unsupported uri: " + uri);
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
