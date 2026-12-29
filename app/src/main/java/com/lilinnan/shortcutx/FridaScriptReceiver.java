package com.lilinnan.shortcutx;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaProtocol;
import com.lilinnan.shortcutx.frida.FridaScriptProvider;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Manifest-exported receiver for target-App &rarr; ShortcutX Frida bridge traffic:
 * <ul>
 *   <li>{@code FRIDA_NEED_SCRIPT}: triggers {@link FridaScriptProvider#provisionOneTimeScript}
 *       (with per-package rate limiting and pending-download caps) and sends an explicit broadcast
 *       strictly targeted to {@code pkg} with a single-use, appId-bound nonce {@code content://}
 *       URI and {@code FLAG_GRANT_READ_URI_PERMISSION}.</li>
 *   <li>{@code FRIDA_EVENT}: offloads lifecycle/log/notify events off the main thread.</li>
 *   <li>{@code FRIDA_CALLBACK}: offloads reverse callbacks ({@code sx.emit} / {@code sx.call} /
 *       {@code sx.callSync}) to {@link FridaHub}.</li>
 * </ul>
 */
public class FridaScriptReceiver extends BroadcastReceiver {

    private static final String TAG = "ShortcutX-FridaScript";

    /** Bounded executor for script provisioning handshakes (prevents unbounded thread creation under spam). */
    private static final ExecutorService PROVISION_EXECUTOR = new ThreadPoolExecutor(
            1, 4, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-provision");
                t.setDaemon(true);
                return t;
            }
    );

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        final String action = intent.getAction();
        final Context app = context.getApplicationContext();

        if (FridaProtocol.ACTION_EVENT.equals(action)) {
            final PendingResult pending = goAsync();
            FridaHub.handleEventIntent(app, intent, pending);
            return;
        }

        if (FridaProtocol.ACTION_CALLBACK.equals(action)) {
            final PendingResult pending = goAsync();
            FridaHub.handleCallbackIntent(app, intent, pending);
            return;
        }

        if (!FridaProtocol.ACTION_NEED_SCRIPT.equals(action)) {
            return;
        }

        final String pkg = intent.getStringExtra("pkg");
        final String reqId = intent.getStringExtra("reqId");
        final String processName = intent.getStringExtra("processName");
        final String dataDir = intent.getStringExtra("dataDir");
        final String socketPath = intent.getStringExtra("socketPath");
        if (!FridaProtocol.isValidPackageName(pkg)) {
            return;
        }
        final String safePkg = pkg.trim();
        final PendingResult pending = goAsync();
        try {
            PROVISION_EXECUTOR.execute(() -> {
                try {
                    FridaScriptProvider.ProvisionResult pr =
                            FridaScriptProvider.provisionOneTimeScript(
                                    app, safePkg, processName, dataDir, socketPath);

                    Intent reply = new Intent(FridaProtocol.ACTION_SCRIPT);
                    reply.setPackage(safePkg);
                    reply.putExtra("reqId", reqId == null ? "" : reqId);
                    reply.putExtra("pkg", safePkg);
                    reply.putExtra("process", FridaProtocol.normalizeProcessName(safePkg, processName));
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
                        boolean noError = pr.error == null || pr.error.isEmpty();
                        boolean cleanup = noError && (pr.processes == null || pr.processes.isEmpty());
                        reply.putExtra("cleanupRuntime", cleanup);
                    }
                    reply.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                    app.sendBroadcast(reply);
                    Log.i(TAG, "One-time Frida script reply sent to " + safePkg
                            + " (" + processName + ") hasScript=" + pr.hasScript + " size=" + pr.scriptSize);
                } catch (Throwable t) {
                    Log.e(TAG, "reply failed for " + safePkg, t);
                } finally {
                    try {
                        pending.finish();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "Provision executor saturated, dropping request for " + safePkg);
            try {
                pending.finish();
            } catch (Throwable ignored) {
            }
        }
    }
}
