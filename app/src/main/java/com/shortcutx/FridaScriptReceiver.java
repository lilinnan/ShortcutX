package com.shortcutx;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.shortcutx.frida.FridaScriptBuilder;
import com.shortcutx.frida.FridaStore;

/**
 * Manifest receiver that hands the configured Frida handler script to a target App process
 * running {@link FridaRuntime} (injected through LSPosed). The target App asks via an explicit
 * {@code FRIDA_NEED_SCRIPT} broadcast and gets the built script back through the
 * {@code FRIDA_SCRIPT} broadcast.
 */
public class FridaScriptReceiver extends BroadcastReceiver {

    private static final String TAG = "ShortcutX-FridaScript";
    private static final int MAX_SCRIPT_CHARS = 480_000;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !FridaScriptBuilder.ACTION_NEED_SCRIPT.equals(intent.getAction())) {
            return;
        }
        final Context app = context.getApplicationContext();
        final String pkg = intent.getStringExtra("pkg");
        final String reqId = intent.getStringExtra("reqId");
        if (pkg == null || pkg.isEmpty() || FridaScriptBuilder.SHORTCUTX_PACKAGE.equals(pkg)) {
            return;
        }
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                Intent reply = new Intent(FridaScriptBuilder.ACTION_SCRIPT);
                reply.setPackage(pkg);
                reply.putExtra("reqId", reqId == null ? "" : reqId);
                reply.putExtra("pkg", pkg);
                String fullScript = null;
                try {
                    fullScript = FridaStore.buildFullScript(app, pkg);
                } catch (Throwable t) {
                    Log.e(TAG, "buildFullScript failed for " + pkg, t);
                }
                if (fullScript != null && fullScript.length() > MAX_SCRIPT_CHARS) {
                    Log.w(TAG, "Script too large for " + pkg + ": " + fullScript.length());
                    reply.putExtra("hasScript", false);
                    reply.putExtra("error", "注入脚本过大（" + fullScript.length() + " 字符），请精简到 200KB 以内");
                } else if (fullScript != null) {
                    reply.putExtra("hasScript", true);
                    reply.putExtra("script", fullScript);
                    reply.putExtra("token", FridaStore.getToken(app, pkg));
                    reply.putExtra("moduleApk", app.getApplicationInfo().sourceDir);
                } else {
                    reply.putExtra("hasScript", false);
                }
                reply.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                app.sendBroadcast(reply);
                Log.i(TAG, "Script reply sent to " + pkg + " hasScript=" + (fullScript != null));
            } catch (Throwable t) {
                Log.e(TAG, "reply failed for " + pkg, t);
            } finally {
                try {
                    pending.finish();
                } catch (Throwable ignored) {
                }
            }
        }, "shortcutx-frida-reply").start();
    }
}
