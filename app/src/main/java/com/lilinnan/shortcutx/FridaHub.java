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

    public static String createEventSubscription(String runToken, String ownerScriptId,
                                                 String target, String actionFilter, boolean exclusive) {
        return FridaEventBroker.createSubscription(runToken, ownerScriptId, target, actionFilter, exclusive);
    }

    public static void failCallbackTask(Context context, String taskId, String reason) {
        FridaCallbackDispatcher.failCallbackTask(context, taskId, reason);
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
        syncMarkersAsync(context, pkg);
    }

    /**
     * Best-effort async pre-sync of both {@code .early} and {@code .processes} markers via Root so
     * enabling {@code // @early} / {@code // @process :tools} takes effect even when a child process
     * starts before the main process.
     */
    public static void syncMarkersAsync(Context context, String pkg) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return;
        final String trimmedPkg = pkg.trim();
        final Context app = context.getApplicationContext();
        try {
            MAINTENANCE_EXECUTOR.execute(() -> {
                try {
                    boolean early = FridaStore.hasEarlyDirective(app, trimmedPkg);
                    java.util.List<String> processes = FridaStore.listDeclaredProcesses(app, trimmedPkg);
                    for (String rootDir : runtimeRootDirs(app, trimmedPkg)) {
                        FridaRootShell.syncEarlyMarker(rootDir, early);
                        FridaRootShell.syncProcessesMarker(rootDir, processes);
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    /**
     * R2-10: all known runtime root dirs for {@code pkg} across users (User 0 + Dual Apps User 999),
     * falling back to the default root dir when no endpoint state has been recorded yet.
     */
    private static java.util.List<String> runtimeRootDirs(Context app, String pkg) {
        java.util.LinkedHashSet<String> dirs = new java.util.LinkedHashSet<>();
        String marker = "/files/" + FridaProtocol.DATA_DIR_NAME;
        // Include every recorded endpoint state (main or child process, User 0 or User 999):
        // child-process dataDirs look like <root>/proc_<suffix>, so strip back to the root dir.
        for (FridaEndpointRegistry.EndpointState st : FridaEndpointRegistry.listStatesForPackage(app, pkg)) {
            String d = st.dataDir;
            if (d == null || d.isEmpty()) continue;
            int idx = d.indexOf(marker);
            if (idx > 0) {
                int end = idx + marker.length();
                dirs.add(d.length() > end && d.charAt(end) == '/' ? d.substring(0, end) : d);
            }
        }
        dirs.add(FridaEndpointRegistry.resolveRootDataDir(app, pkg));
        return new ArrayList<>(dirs);
    }

    /**
     * Best-effort async cleanup of the target App's injected runtime directory (40MB gadget,
     * config, markers, subprocess links, store) once no owner script targets {@code pkg} anymore.
     */
    public static void cleanupPackageRuntimeAsync(Context context, String pkg) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return;
        final String trimmedPkg = pkg.trim();
        final Context app = context.getApplicationContext();
        try {
            MAINTENANCE_EXECUTOR.execute(() -> {
                try {
                    for (String rootDir : runtimeRootDirs(app, trimmedPkg)) {
                        FridaRootShell.cleanupTargetRuntime(rootDir);
                    }
                    FridaEndpointRegistry.resetPackageState(app, trimmedPkg);
                } catch (Throwable ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** Memory-only liveness check (safe on UI thread). */
    public static boolean isAlive(Context context, String rawTarget) {
        FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
        if (t == null) return false;
        if (t.explicitProcess) return FridaEndpointRegistry.isAliveInMemory(t.pkg, t.processName);
        return FridaEndpointRegistry.isAliveInMemory(t.pkg, t.processName)
                || FridaEndpointRegistry.isAnyAliveInMemoryForPackage(t.pkg);
    }

    /** Full liveness check off UI thread. */
    public static boolean isAliveChecked(Context context, String rawTarget) {
        FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
        return t != null && isAliveChecked(context, t);
    }

    private static boolean isAliveChecked(Context context, FridaProtocol.Target t) {
        if (!t.explicitProcess && FridaEndpointRegistry.isAnyAliveInMemoryForPackage(t.pkg)) {
            return true;
        }
        if (FridaEndpointRegistry.isAliveChecked(context, t.pkg, t.processName)) return true;
        if (t.explicitProcess) return false;
        // Package-level target: also consider active child-process endpoints (e.g. scripts
        // configured only with `// @process :tools`).
        for (FridaEndpointRegistry.EndpointState st
                : FridaEndpointRegistry.listStatesForPackage(context, t.pkg)) {
            if (st.processName.equals(t.processName)) continue;
            if (FridaEndpointRegistry.isAliveChecked(context, t.pkg, st.processName)) return true;
        }
        return false;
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

            boolean alive = t != null && isAliveChecked(context, t);
            FridaEndpointRegistry.EndpointState st = t == null ? null
                    : FridaEndpointRegistry.getState(context, pkg, proc);
            // R2-10: package-level target with only child process alive (e.g. :tools): fall back to
            // the first alive child endpoint so pid / lastSeen / handlers are not contradictory.
            if (alive && t != null && !t.explicitProcess
                    && (st == null || !FridaEndpointRegistry.isEndpointAlive(st))) {
                for (FridaEndpointRegistry.EndpointState cand
                        : FridaEndpointRegistry.listStatesForPackage(context, pkg)) {
                    if (FridaEndpointRegistry.isEndpointAlive(cand)) {
                        st = cand;
                        break;
                    }
                }
            }
            long now = System.currentTimeMillis();
            out.put("alive", alive);
            out.put("pid", (alive && st != null) ? st.pid : 0);
            out.put("dataDir", t == null ? "" : FridaEndpointRegistry.resolveDataDir(context, pkg, proc));
            out.put("lastSeenAgoMs", (st == null || st.lastSeenMs <= 0)
                    ? -1 : Math.max(0, now - st.lastSeenMs));
            out.put("handlers", st == null ? new JSONArray()
                    : FridaEndpointRegistry.handlersForState(st, ownerScriptId));
            JSONArray procArr = new JSONArray();
            if (t != null) {
                java.util.LinkedHashSet<String> procNames = new java.util.LinkedHashSet<>();
                if (t.explicitProcess) {
                    procNames.add(proc);
                } else {
                    procNames.add(pkg);
                    for (FridaEndpointRegistry.EndpointState cand
                            : FridaEndpointRegistry.listStatesForPackage(context, pkg)) {
                        procNames.add(cand.processName);
                    }
                }
                for (String pname : procNames) {
                    FridaEndpointRegistry.EndpointState ps =
                            FridaEndpointRegistry.getState(context, pkg, pname);
                    boolean pAlive = ps != null && FridaEndpointRegistry.isEndpointAlive(ps);
                    if (pname.equals(proc) && t.explicitProcess) pAlive = alive;
                    JSONObject po = new JSONObject();
                    po.put("process", pname);
                    po.put("alive", pAlive);
                    po.put("pid", (pAlive && ps != null) ? ps.pid : 0);
                    po.put("userId", ps == null ? 0 : ps.userId);
                    po.put("lastSeenAgoMs", (ps == null || ps.lastSeenMs <= 0)
                            ? -1 : Math.max(0, now - ps.lastSeenMs));
                    JSONArray ph = FridaEndpointRegistry.handlersForState(ps, ownerScriptId);
                    if (ph.length() > 0) po.put("handlers", ph);
                    procArr.put(po);
                }
            }
            out.put("processes", procArr);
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

            // Collect every distinct process name per package: main process plus all child-process
            // endpoints known to the registry, so child-only scripts report online too.
            Map<String, java.util.LinkedHashSet<String>> procNamesByPkg = new java.util.LinkedHashMap<>();
            List<FridaProtocol.Target> targets = new ArrayList<>();
            for (int i = 0; i < packages.length(); i++) {
                String pkg = packages.getJSONObject(i).getString("pkg");
                java.util.LinkedHashSet<String> procs = new java.util.LinkedHashSet<>();
                procs.add(pkg);
                for (FridaEndpointRegistry.EndpointState st
                        : FridaEndpointRegistry.listStatesForPackage(context, pkg)) {
                    procs.add(st.processName);
                }
                procNamesByPkg.put(pkg, procs);
                for (String proc : procs) {
                    targets.add(new FridaProtocol.Target(pkg, proc, !proc.equals(pkg)));
                }
            }
            Map<String, Boolean> aliveMap = FridaEndpointRegistry.batchCheckAlive(context, targets);
            long now = System.currentTimeMillis();

            for (int i = 0; i < packages.length(); i++) {
                JSONObject p = packages.getJSONObject(i);
                String pkg = p.getString("pkg");
                java.util.LinkedHashSet<String> procs = procNamesByPkg.get(pkg);
                boolean anyAlive = false;
                int mainPid = 0;
                int firstAlivePid = 0;
                long latestSeen = -1L;
                JSONArray mainHandlers = null;
                JSONArray firstAliveHandlers = null;
                JSONArray procArr = new JSONArray();
                for (String proc : procs) {
                    String key = FridaProtocol.endpointKey(pkg, proc);
                    boolean alive = Boolean.TRUE.equals(aliveMap.get(key));
                    FridaEndpointRegistry.EndpointState st = FridaEndpointRegistry.getState(context, pkg, proc);
                    long seen = (st == null || st.lastSeenMs <= 0) ? -1 : Math.max(0, now - st.lastSeenMs);
                    int pid = (alive && st != null) ? st.pid : 0;
                    JSONArray handlers = FridaEndpointRegistry.handlersForState(st, ownerScriptId);
                    JSONObject procObj = new JSONObject();
                    procObj.put("process", proc);
                    procObj.put("alive", alive);
                    procObj.put("pid", pid);
                    procObj.put("userId", st == null ? 0 : st.userId);
                    procObj.put("lastSeenAgoMs", seen);
                    if (handlers.length() > 0) procObj.put("handlers", handlers);
                    procArr.put(procObj);
                    if (seen >= 0 && (latestSeen < 0 || seen < latestSeen)) latestSeen = seen;
                    if (alive) {
                        anyAlive = true;
                        if (firstAlivePid == 0) {
                            firstAlivePid = pid;
                            if (firstAliveHandlers == null || firstAliveHandlers.length() == 0) {
                                firstAliveHandlers = handlers;
                            }
                        }
                    }
                    if (pkg.equals(proc)) {
                        if (alive) mainPid = pid;
                        mainHandlers = handlers;
                    }
                }
                p.put("alive", anyAlive);
                p.put("pid", mainPid != 0 ? mainPid : firstAlivePid);
                p.put("lastSeenAgoMs", latestSeen);
                p.put("processes", procArr);
                JSONArray handlers = (mainHandlers != null && mainHandlers.length() > 0)
                        ? mainHandlers
                        : (firstAliveHandlers != null ? firstAliveHandlers : new JSONArray());
                if (handlers.length() > 0) p.put("handlers", handlers);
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
            out.put("binderChannel", true);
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
