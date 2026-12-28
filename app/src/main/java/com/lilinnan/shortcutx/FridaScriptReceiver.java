package com.lilinnan.shortcutx;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaScriptBuilder;
import com.lilinnan.shortcutx.frida.FridaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Manifest receiver that hands the configured Frida handler script to a target App process
 * running {@link FridaRuntime} (injected through LSPosed). Writes the full script to a local
 * cache file and sends only its {@code content://} URI via broadcast to avoid Binder
 * {@code TransactionTooLargeException} (512KB limit).
 */
public class FridaScriptReceiver extends BroadcastReceiver {

    private static final String TAG = "ShortcutX-FridaScript";
    public static final String CACHE_DIR_NAME = "frida_scripts";

    public static String sanitizePkg(String pkg) {
        if (pkg == null) return "";
        return pkg.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    public static File getScriptCacheFile(Context context, String pkg) {
        File dir = new File(context.getCacheDir(), CACHE_DIR_NAME);
        return new File(dir, sanitizePkg(pkg) + ".js");
    }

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
                if (fullScript != null) {
                    File outFile = getScriptCacheFile(app, pkg);
                    File dir = outFile.getParentFile();
                    if (dir != null && !dir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        dir.mkdirs();
                    }
                    File tmp = new File(outFile.getPath() + ".tmp");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(fullScript.getBytes(StandardCharsets.UTF_8));
                        fos.flush();
                    }
                    if (!tmp.renameTo(outFile)) {
                        if (outFile.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            outFile.delete();
                        }
                        //noinspection ResultOfMethodCallIgnored
                        tmp.renameTo(outFile);
                    }
                    String safePkg = sanitizePkg(pkg);
                    Uri scriptUri = Uri.parse("content://" + ScriptDispatchProvider.AUTHORITY + "/frida_script/" + safePkg);
                    try {
                        app.grantUriPermission(pkg, scriptUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable t) {
                        Log.w(TAG, "grantUriPermission failed for " + pkg + ": " + t.getMessage());
                    }
                    reply.putExtra("hasScript", true);
                    reply.putExtra("scriptUri", scriptUri.toString());
                    reply.putExtra("scriptSize", fullScript.length());
                    reply.putExtra("token", FridaStore.getToken(app, pkg));
                    reply.putExtra("moduleApk", app.getApplicationInfo().sourceDir);
                    reply.setClipData(ClipData.newRawUri("frida_script", scriptUri));
                    reply.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } else {
                    reply.putExtra("hasScript", false);
                }
                reply.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                app.sendBroadcast(reply);
                Log.i(TAG, "Script reply sent to " + pkg + " hasScript=" + (fullScript != null)
                        + " size=" + (fullScript == null ? 0 : fullScript.length()));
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
