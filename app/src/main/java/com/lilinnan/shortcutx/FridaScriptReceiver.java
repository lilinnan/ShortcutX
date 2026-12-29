package com.lilinnan.shortcutx;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaScriptBuilder;

/**
 * Manifest-exported receiver for target-App → ShortcutX Frida bridge traffic:
 * <ul>
 *   <li>{@code FRIDA_NEED_SCRIPT}: triggers {@link ScriptDispatchProvider#provisionOneTimeScript}
 *       and sends an explicit broadcast strictly targeted to {@code pkg} with a single-use,
 *       appId-bound nonce {@code content://} URI and {@code FLAG_GRANT_READ_URI_PERMISSION}
 *       (bypasses Android 11+ Package Visibility while preventing cross-App token/script theft);</li>
 *   <li>{@code FRIDA_EVENT}: receives lifecycle/log/notify events even if ShortcutX was cold;</li>
 *   <li>{@code FRIDA_CALLBACK}: receives reverse callbacks ({@code sx.emit} / {@code sx.call} /
 *       {@code sx.callSync}), waking up ShortcutX and dispatching to {@link FridaHub}.</li>
 * </ul>
 */
public class FridaScriptReceiver extends BroadcastReceiver {

    private static final String TAG = "ShortcutX-FridaScript";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        final String action = intent.getAction();
        final Context app = context.getApplicationContext();

        if (FridaScriptBuilder.ACTION_EVENT.equals(action)) {
            FridaHub.handleEventIntent(app, intent);
            return;
        }

        if (FridaScriptBuilder.ACTION_CALLBACK.equals(action)) {
            final PendingResult pending = goAsync();
            FridaHub.handleCallbackIntent(app, intent, pending);
            return;
        }

        if (!FridaScriptBuilder.ACTION_NEED_SCRIPT.equals(action)) {
            return;
        }

        final String pkg = intent.getStringExtra("pkg");
        final String reqId = intent.getStringExtra("reqId");
        final String processName = intent.getStringExtra("processName");
        final String dataDir = intent.getStringExtra("dataDir");
        if (pkg == null || pkg.trim().isEmpty()
                || FridaScriptBuilder.SHORTCUTX_PACKAGE.equals(pkg.trim())) {
            return;
        }
        final String safePkg = pkg.trim();
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                ScriptDispatchProvider.ProvisionResult pr =
                        ScriptDispatchProvider.provisionOneTimeScript(app, safePkg, processName, dataDir);

                Intent reply = new Intent(FridaScriptBuilder.ACTION_SCRIPT);
                reply.setPackage(safePkg);
                reply.putExtra("reqId", reqId == null ? "" : reqId);
                reply.putExtra("pkg", safePkg);
                if (pr.processes != null && !pr.processes.isEmpty()) {
                    reply.putStringArrayListExtra("processes", pr.processes);
                }
                if (pr.error != null && !pr.error.isEmpty()) {
                    reply.putExtra("error", pr.error);
                }
                if (pr.hasScript && pr.scriptUri != null) {
                    try {
                        app.grantUriPermission(safePkg, pr.scriptUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable t) {
                        Log.w(TAG, "grantUriPermission failed for " + safePkg + ": " + t.getMessage());
                    }
                    reply.putExtra("hasScript", true);
                    reply.putExtra("scriptUri", pr.scriptUri.toString());
                    reply.putExtra("scriptSize", pr.scriptSize);
                    reply.putExtra("early", pr.early);
                    reply.putExtra("token", pr.token);
                    reply.putExtra("moduleApk", pr.moduleApk);
                    reply.putExtra("gadgetMeta", pr.gadgetMeta);
                    reply.setClipData(ClipData.newRawUri("frida_script", pr.scriptUri));
                    reply.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } else {
                    reply.putExtra("hasScript", false);
                }
                reply.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                app.sendBroadcast(reply);
                Log.i(TAG, "One-time Frida script reply sent to " + safePkg
                        + " hasScript=" + pr.hasScript + " size=" + pr.scriptSize);
            } catch (Throwable t) {
                Log.e(TAG, "reply failed for " + safePkg, t);
            } finally {
                try {
                    pending.finish();
                } catch (Throwable ignored) {
                }
            }
        }, "shortcutx-frida-reply").start();
    }
}
