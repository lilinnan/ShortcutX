package com.lilinnan.shortcutx;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import com.lilinnan.shortcutx.frida.FridaCallbackDispatcher;
import com.lilinnan.shortcutx.frida.FridaEndpointRegistry;
import com.lilinnan.shortcutx.frida.FridaEventBroker;
import com.lilinnan.shortcutx.frida.FridaProtocol;
import com.lilinnan.shortcutx.frida.FridaRootShell;
import com.lilinnan.shortcutx.frida.FridaRpcClient;
import com.lilinnan.shortcutx.frida.FridaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * <p>Unified 2-hop transport: cross-process pure bidirectional IBinder (+ ephemeral PFD pipe)
 * paired with in-process full-duplex Unix Domain Socket ({@code s.sock}).</p>
 */
public final class FridaHub {

    /** Single-threaded FIFO executor for background maintenance (strictly serialized marker/cleanup ops). */
    private static final ThreadPoolExecutor MAINTENANCE_EXECUTOR = new ThreadPoolExecutor(
            1, 1, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-maint");
                t.setDaemon(true);
                return t;
            }
    );

    static {
        MAINTENANCE_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private FridaHub() {
    }

    public static void ensureInitialized(Context context) {
        if (context == null) return;
        syncVisiblePackagesAsync(context);
    }

    /**
     * Pushes all configured Frida target package names to {@code Settings.System} so
     * {@code MainHook}'s {@code ComputerEngine#shouldFilterApplication} hook grants
     * {@code FridaScriptProvider} visibility strictly to configured target Apps.
     */
    public static void syncVisiblePackagesAsync(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        try {
            MAINTENANCE_EXECUTOR.execute(() -> syncVisiblePackagesNow(app));
        } catch (RejectedExecutionException ignored) {
        }
    }

    private static void syncVisiblePackagesNow(Context app) {
        try {
            java.util.Set<String> pkgs = FridaStore.listAllConfiguredPackages(app);
            StringBuilder sb = new StringBuilder();
            for (String p : pkgs) {
                if (p == null || p.trim().isEmpty()) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(p.trim());
            }
            String val = sb.length() == 0 ? null : sb.toString();
            try {
                Settings.System.putString(app.getContentResolver(),
                        FridaProtocol.SETTING_FRIDA_VISIBLE_PKGS, val);
            } catch (Throwable ignored) {
                String key = FridaProtocol.SETTING_FRIDA_VISIBLE_PKGS;
                if (val == null) {
                    FridaRootShell.exec("settings delete system " + key, null);
                } else {
                    FridaRootShell.exec("settings put system " + key + " " + FridaRootShell.shQuote(val), null);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void recordEndpointDataDir(Context context, String pkg, String processName, String dataDir) {
        FridaEndpointRegistry.recordDataDir(context, pkg, processName, dataDir);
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

    public static void syncEarlyMarkerAsync(Context context, String pkg) {
        syncMarkersAsync(context, pkg);
    }

    public static void syncMarkersAsync(Context context, String pkg) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return;
        final String trimmedPkg = pkg.trim();
        final Context app = context.getApplicationContext();
        try {
            MAINTENANCE_EXECUTOR.execute(() -> {
                try {
                    boolean early = FridaStore.hasEarlyDirective(app, trimmedPkg);
                    List<String> processes = FridaStore.listDeclaredProcesses(app, trimmedPkg);
                    for (String rootDir : runtimeRootDirs(app, trimmedPkg)) {
                        FridaRootShell.syncEarlyMarker(rootDir, early);
                        FridaRootShell.syncProcessesMarker(rootDir, processes);
                    }
                    syncVisiblePackagesNow(app);
                } catch (Throwable ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private static List<String> runtimeRootDirs(Context app, String pkg) {
        LinkedHashSet<String> dirs = new LinkedHashSet<>();
        String marker = "/files/" + FridaProtocol.DATA_DIR_NAME;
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
                    syncVisiblePackagesNow(app);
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
        if (t.explicitProcess || t.userId >= 0) {
            return FridaEndpointRegistry.isAliveInMemory(t.pkg, t.processName, t.userId);
        }
        return FridaEndpointRegistry.isAliveInMemory(t.pkg, t.processName, -1)
                || FridaEndpointRegistry.isAnyAliveInMemoryForPackage(t.pkg);
    }

    /** Full liveness check off UI thread. */
    public static boolean isAliveChecked(Context context, String rawTarget) {
        FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
        return t != null && isAliveChecked(context, t);
    }

    private static boolean isAliveChecked(Context context, FridaProtocol.Target t) {
        if (!t.explicitProcess && t.userId < 0
                && FridaEndpointRegistry.isAnyAliveInMemoryForPackage(t.pkg)) {
            return true;
        }
        if (FridaEndpointRegistry.isAliveChecked(context, t.pkg, t.processName, t.userId)) return true;
        if (t.explicitProcess) return false;
        for (FridaEndpointRegistry.EndpointState st
                : FridaEndpointRegistry.listStatesForPackage(context, t.pkg)) {
            if (t.userId >= 0 && st.userId != t.userId) continue;
            if (st.processName.equals(t.processName)) continue;
            if (FridaEndpointRegistry.isAliveChecked(context, t.pkg, st.processName, st.userId)) return true;
        }
        return false;
    }

    public static String statusJson(Context context, String ownerScriptId, String rawTarget) {
        JSONObject out = new JSONObject();
        try {
            FridaProtocol.Target t = FridaProtocol.parseTarget(rawTarget);
            String pkg = t == null ? "" : t.pkg;
            String proc = t == null ? "" : t.processName;
            int uidFilter = t == null ? -1 : t.userId;

            String script = (ownerScriptId != null && !ownerScriptId.isEmpty() && !pkg.isEmpty())
                    ? FridaStore.getScriptForOwner(context, ownerScriptId, pkg) : null;
            java.io.File extFile = (ownerScriptId != null && !ownerScriptId.isEmpty() && !pkg.isEmpty())
                    ? FridaStore.getOwnerScriptFile(context, ownerScriptId, pkg) : null;
            long updatedAt = (extFile != null && extFile.exists()) ? extFile.lastModified() : 0;

            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("process", proc);
            if (uidFilter >= 0) out.put("userId", uidFilter);
            out.put("configured", script != null);
            out.put("scriptLength", script == null ? 0 : script.length());
            out.put("updatedAt", updatedAt);

            boolean alive = t != null && isAliveChecked(context, t);
            FridaEndpointRegistry.EndpointState st = t == null ? null
                    : FridaEndpointRegistry.getState(context, pkg, proc, uidFilter);
            if (alive && t != null && !t.explicitProcess
                    && (st == null || !FridaEndpointRegistry.isEndpointAlive(st))) {
                for (FridaEndpointRegistry.EndpointState cand
                        : FridaEndpointRegistry.listStatesForPackage(context, pkg)) {
                    if (uidFilter >= 0 && cand.userId != uidFilter) continue;
                    if (FridaEndpointRegistry.isEndpointAlive(cand)) {
                        st = cand;
                        break;
                    }
                }
            }
            long now = System.currentTimeMillis();
            out.put("alive", alive);
            out.put("pid", (alive && st != null) ? st.pid : 0);
            out.put("userId", st == null ? Math.max(0, uidFilter) : st.userId);
            out.put("dataDir", t == null ? "" : FridaEndpointRegistry.resolveDataDir(context, pkg, proc, uidFilter));
            out.put("lastSeenAgoMs", (st == null || st.lastSeenMs <= 0)
                    ? -1 : Math.max(0, now - st.lastSeenMs));
            out.put("handlers", st == null ? new JSONArray()
                    : FridaEndpointRegistry.handlersForState(st, ownerScriptId));

            JSONArray procArr = new JSONArray();
            if (t != null) {
                Map<String, FridaEndpointRegistry.EndpointState> endpoints = new LinkedHashMap<>();
                for (FridaEndpointRegistry.EndpointState cand
                        : FridaEndpointRegistry.listStatesForPackage(context, pkg)) {
                    if (t.explicitProcess && !cand.processName.equals(proc)) continue;
                    if (uidFilter >= 0 && cand.userId != uidFilter) continue;
                    endpoints.put(cand.key(), cand);
                }
                if (endpoints.isEmpty()) {
                    JSONObject po = new JSONObject();
                    po.put("process", proc);
                    po.put("alive", alive);
                    po.put("pid", 0);
                    po.put("userId", Math.max(0, uidFilter));
                    po.put("lastSeenAgoMs", -1);
                    procArr.put(po);
                } else {
                    for (FridaEndpointRegistry.EndpointState ps : endpoints.values()) {
                        boolean pAlive = FridaEndpointRegistry.isEndpointAlive(ps);
                        JSONObject po = new JSONObject();
                        po.put("process", ps.processName);
                        po.put("alive", pAlive);
                        po.put("pid", pAlive ? ps.pid : 0);
                        po.put("userId", ps.userId);
                        po.put("lastSeenAgoMs", ps.lastSeenMs <= 0 ? -1 : Math.max(0, now - ps.lastSeenMs));
                        JSONArray ph = FridaEndpointRegistry.handlersForState(ps, ownerScriptId);
                        if (ph.length() > 0) po.put("handlers", ph);
                        procArr.put(po);
                    }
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

            Map<String, List<FridaProtocol.Target>> targetsByPkg = new LinkedHashMap<>();
            List<FridaProtocol.Target> allTargets = new ArrayList<>();
            for (int i = 0; i < packages.length(); i++) {
                String pkg = packages.getJSONObject(i).getString("pkg");
                Map<String, FridaProtocol.Target> seen = new LinkedHashMap<>();
                for (FridaEndpointRegistry.EndpointState st
                        : FridaEndpointRegistry.listStatesForPackage(context, pkg)) {
                    FridaProtocol.Target tgt = new FridaProtocol.Target(
                            pkg, st.processName, !st.processName.equals(pkg), st.userId);
                    seen.put(tgt.fullEndpointKey(), tgt);
                }
                if (seen.isEmpty()) {
                    FridaProtocol.Target mainTgt = new FridaProtocol.Target(pkg, pkg, false, 0);
                    seen.put(mainTgt.fullEndpointKey(), mainTgt);
                }
                List<FridaProtocol.Target> list = new ArrayList<>(seen.values());
                targetsByPkg.put(pkg, list);
                allTargets.addAll(list);
            }
            Map<String, Boolean> aliveMap = FridaEndpointRegistry.batchCheckAlive(context, allTargets);
            long now = System.currentTimeMillis();

            for (int i = 0; i < packages.length(); i++) {
                JSONObject p = packages.getJSONObject(i);
                String pkg = p.getString("pkg");
                List<FridaProtocol.Target> pkgTargets = targetsByPkg.get(pkg);
                boolean anyAlive = false;
                int mainPid = 0;
                int firstAlivePid = 0;
                long latestSeen = -1L;
                JSONArray mainHandlers = null;
                JSONArray firstAliveHandlers = null;
                JSONArray procArr = new JSONArray();
                if (pkgTargets != null) {
                    for (FridaProtocol.Target tgt : pkgTargets) {
                        boolean alive = Boolean.TRUE.equals(aliveMap.get(tgt.fullEndpointKey()));
                        FridaEndpointRegistry.EndpointState st =
                                FridaEndpointRegistry.getState(context, pkg, tgt.processName, tgt.userId);
                        long seen = (st == null || st.lastSeenMs <= 0) ? -1 : Math.max(0, now - st.lastSeenMs);
                        int pid = (alive && st != null) ? st.pid : 0;
                        JSONArray handlers = FridaEndpointRegistry.handlersForState(st, ownerScriptId);
                        JSONObject procObj = new JSONObject();
                        procObj.put("process", tgt.processName);
                        procObj.put("alive", alive);
                        procObj.put("pid", pid);
                        procObj.put("userId", Math.max(0, tgt.userId));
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
                        if (pkg.equals(tgt.processName)) {
                            if (alive && mainPid == 0) mainPid = pid;
                            if (mainHandlers == null || mainHandlers.length() == 0) mainHandlers = handlers;
                        }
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
                ZipEntry e = zip.getEntry(FridaProtocol.GADGET_APK_ENTRY);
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
            out.put("pureBinderCrossProcess", true);
            out.put("zeroSecretDiskScript", true);
            out.put("multiProcess", true);
            out.put("hotReload", true);
            out.put("configured", FridaStore.countConfiguredPackages(context));
            out.put("injectedProcesses", FridaEndpointRegistry.countActiveEndpoints());
            out.put("note", "跨进程统一使用 UID 鉴权的双向 Binder（大载荷瞬时 PFD 管道），进程内使用全双工 Unix Socket；静态桥接运行时本地缓存、用户脚本与令牌纯内存下发");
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
