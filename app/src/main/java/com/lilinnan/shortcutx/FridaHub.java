package com.lilinnan.shortcutx;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.lilinnan.shortcutx.frida.FridaCallbackDispatcher;
import com.lilinnan.shortcutx.frida.FridaEndpointRegistry;
import com.lilinnan.shortcutx.frida.FridaEventBroker;
import com.lilinnan.shortcutx.frida.FridaProtocol;
import com.lilinnan.shortcutx.frida.FridaRootShell;
import com.lilinnan.shortcutx.frida.FridaRpcClient;
import com.lilinnan.shortcutx.frida.FridaRuntime;
import com.lilinnan.shortcutx.frida.FridaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Clean facade for the ShortcutX bidirectional Frida host subsystem.
 *
 * <p>Delegates to focused domain components under {@code com.lilinnan.shortcutx.frida}:</p>
 * <ul>
 *   <li>{@link FridaEndpointRegistry}: {@code (pkg, processName)}-keyed state &amp; non-destructive liveness</li>
 *   <li>{@link FridaRpcClient}: forward RPC &amp; per-owner incremental hot-reload</li>
 *   <li>{@link FridaCallbackDispatcher}: reverse callback &amp; off-main-thread event dispatch</li>
 *   <li>{@link FridaEventBroker}: non-destructive {@code subscribe} / {@code waitEvent} pub-sub</li>
 *   <li>{@link FridaRootShell}: cached, timeout-bounded root shell helper</li>
 * </ul>
 */
public final class FridaHub {

    /** Dedicated low-priority executor for background maintenance (e.g. .early marker pre-sync). */
    private static final ExecutorService MAINTENANCE_EXECUTOR = new ThreadPoolExecutor(
            0, 2, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-maint");
                t.setDaemon(true);
                return t;
            }
    );

    private FridaHub() {
    }

    public static void ensureInitialized(Context context) {
        if (context == null) return;
        FridaRpcClient.ensureReplyReceiver(context.getApplicationContext());
    }

    public static void recordEndpointDataDir(Context context, String pkg, String processName, String dataDir) {
        FridaEndpointRegistry.recordDataDir(context, pkg, processName, dataDir);
    }

    static void handleEventIntent(Context app, Intent intent, BroadcastReceiver.PendingResult pendingResult) {
        FridaCallbackDispatcher.handleEventIntent(app, intent, pendingResult);
    }

    static void handleCallbackIntent(Context app, Intent intent, BroadcastReceiver.PendingResult pendingResult) {
        FridaCallbackDispatcher.handleCallbackIntent(app, intent, pendingResult);
    }

    public static void executeCallbackTask(Context context, String taskId) {
        FridaCallbackDispatcher.executeCallbackTask(context, taskId);
    }

    public static String simulateCallback(Context context, String ownerScriptId, String target,
                                          String action, String mode, String argsJson) {
        return FridaCallbackDispatcher.simulateCallback(context, ownerScriptId, target, action, mode, argsJson);
    }

    public static String createEventSubscription(String runToken, String ownerScriptId,
                                                 String target, String actionFilter) {
        return FridaEventBroker.createSubscription(runToken, ownerScriptId, target, actionFilter);
    }

    public static JSONObject waitForSubscription(String subKey, int timeoutMs) {
        return FridaEventBroker.waitForSubscription(subKey, timeoutMs);
    }

    public static void closeSubscription(String subKey) {
        FridaEventBroker.closeSubscription(subKey);
    }

    public static JSONObject waitForEvent(String runToken, String ownerScriptId,
                                          String target, String actionFilter, int timeoutMs) {
        return FridaEventBroker.waitForEvent(runToken, ownerScriptId, target, actionFilter, timeoutMs);
    }

    public static void closeWaitersByRunToken(String runToken) {
        FridaEventBroker.closeByRunToken(runToken);
    }

    public static String call(Context context, String ownerScriptId, String target,
                              String method, String argsJson, int timeoutMs) {
        return FridaRpcClient.call(context, ownerScriptId, target, method, argsJson, timeoutMs);
    }

    public static String reload(Context context, String ownerScriptId, String target, int timeoutMs) {
        return FridaRpcClient.reload(context, ownerScriptId, target, timeoutMs);
    }

    /**
     * Best-effort async pre-sync of the target App's {@code .early} marker via Root so enabling
     * {@code // @early} takes effect on the very first restart.
     */
    public static void syncEarlyMarkerAsync(Context context, String pkg) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return;
        final String trimmedPkg = pkg.trim();
        final Context app = context.getApplicationContext();
        try {
            MAINTENANCE_EXECUTOR.execute(() -> {
                try {
                    boolean early = FridaStore.hasEarlyDirective(app, trimmedPkg);
                    String rootDir = FridaEndpointRegistry.resolveRootDataDir(app, trimmedPkg);
                    FridaRootShell.syncEarlyMarker(rootDir, early);
                } catch (Throwable ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** Memory-only liveness check (safe on UI thread). */
    public static boolean isAlive(Context context, String rawTarget) {
        FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
        return t != null && FridaEndpointRegistry.isAliveInMemory(t.pkg, t.processName);
    }

    /** Full liveness check off UI thread. */
    public static boolean isAliveChecked(Context context, String rawTarget) {
        FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
        return t != null && FridaEndpointRegistry.isAliveChecked(context, t.pkg, t.processName);
    }

    public static String statusJson(Context context, String ownerScriptId, String rawTarget) {
        JSONObject out = new JSONObject();
        try {
            FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
            String pkg = t == null ? "" : t.pkg;
            String proc = t == null ? "" : t.processName;

            String script = (ownerScriptId != null && !ownerScriptId.isEmpty() && !pkg.isEmpty())
                    ? FridaStore.getScriptForOwner(context, ownerScriptId, pkg) : null;
            java.io.File extFile = (ownerScriptId != null && !ownerScriptId.isEmpty() && !pkg.isEmpty())
                    ? FridaStore.getOwnerScriptFile(context, ownerScriptId, pkg) : null;
            long updatedAt = (extFile != null && extFile.exists()) ? extFile.lastModified() : 0;

            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("process", proc);
            out.put("configured", script != null);
            out.put("scriptLength", script == null ? 0 : script.length());
            out.put("updatedAt", updatedAt);

            boolean alive = t != null && FridaEndpointRegistry.isAliveChecked(context, pkg, proc);
            FridaEndpointRegistry.EndpointState st = t == null ? null
                    : FridaEndpointRegistry.getState(context, pkg, proc);
            out.put("alive", alive);
            out.put("pid", (alive && st != null) ? st.pid : 0);
            out.put("dataDir", t == null ? "" : FridaEndpointRegistry.resolveDataDir(context, pkg, proc));
            out.put("lastSeenAgoMs", (st == null || st.lastSeenMs <= 0)
                    ? -1 : Math.max(0, System.currentTimeMillis() - st.lastSeenMs));
            out.put("handlers", t == null ? new JSONArray()
                    : FridaEndpointRegistry.handlersForOwner(context, pkg, proc, ownerScriptId));
            if (!alive) {
                out.put("hint", "启动目标 App 后注入脚本才会就绪；请确认已在 LSPosed/Vector 中把 " + pkg + " 加入 ShortcutX 作用域");
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    public static String listJson(Context context, String ownerScriptId) {
        JSONObject out = new JSONObject();
        try {
            JSONArray packages = (ownerScriptId != null && !ownerScriptId.isEmpty())
                    ? FridaStore.listPackagesForOwner(context, ownerScriptId)
                    : new JSONArray();

            List<FridaProtocol.Target> targets = new ArrayList<>(packages.length());
            for (int i = 0; i < packages.length(); i++) {
                String pkg = packages.getJSONObject(i).getString("pkg");
                targets.add(new FridaProtocol.Target(pkg, pkg, false));
            }
            Map<String, Boolean> aliveMap = FridaEndpointRegistry.batchCheckAlive(context, targets);

            for (int i = 0; i < packages.length(); i++) {
                JSONObject p = packages.getJSONObject(i);
                String pkg = p.getString("pkg");
                String key = FridaProtocol.endpointKey(pkg, pkg);
                boolean alive = Boolean.TRUE.equals(aliveMap.get(key));
                FridaEndpointRegistry.EndpointState st = FridaEndpointRegistry.getState(context, pkg, pkg);
                p.put("alive", alive);
                p.put("pid", (alive && st != null) ? st.pid : 0);
                p.put("lastSeenAgoMs", (st == null || st.lastSeenMs <= 0)
                        ? -1 : Math.max(0, System.currentTimeMillis() - st.lastSeenMs));
                JSONArray handlers = FridaEndpointRegistry.handlersForOwner(context, pkg, pkg, ownerScriptId);
                if (handlers.length() > 0) {
                    p.put("handlers", handlers);
                }
            }
            out.put("ok", true);
            out.put("count", packages.length());
            out.put("apps", packages);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    public static String checkJson(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
            out.put("abi", abi);
            out.put("arm64", "arm64-v8a".equals(abi));
            long size = -1;
            boolean bridgeAsset = false;
            try (ZipFile zip = new ZipFile(context.getApplicationInfo().sourceDir)) {
                ZipEntry e = zip.getEntry(FridaRuntime.GADGET_APK_ENTRY);
                size = e == null ? -1 : e.getSize();
            }
            try {
                context.getAssets().open(FridaProtocol.ASSET_JAVA_BRIDGE).close();
                bridgeAsset = true;
            } catch (IOException ignored) {
            }
            out.put("gadgetSize", size);
            out.put("gadgetReady", size > 0);
            out.put("javaBridgeAsset", bridgeAsset);
            out.put("bidirectional", true);
            out.put("framedSocketIpc", true);
            out.put("multiProcess", true);
            out.put("hotReload", true);
            out.put("configured", FridaStore.countConfiguredPackages(context));
            out.put("injectedProcesses", FridaEndpointRegistry.countActiveEndpoints());
            out.put("note", "需要 LSPosed/Vector 作用域包含目标 App；通过独立 FridaScriptProvider 下发一次性脚本并在进程内以全双工 Unix Socket 帧通信，支持多进程路由、事件订阅与按脚本隔离热重载");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }
}
