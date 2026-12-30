package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of live injected Frida endpoints keyed by {@code (pkg, processName, userId)}.
 *
 * <ul>
 *   <li>Maintains independent {@code pid}, {@code dataDir}, {@code targetBinder}, {@code hostBinder},
 *       and exported {@code tables} per {@code (pkg, processName, userId)}.</li>
 *   <li>Uses kernel {@code IBinder.linkToDeath} for instant crash detection and immediately fails
 *       in-flight RPCs targeting the dead endpoint.</li>
 *   <li>Supports on-demand {@link #pokeAndAwaitTargetEndpoint} to re-establish a Binder pair in
 *       milliseconds after ShortcutX restarts without ever keeping persistent data broadcasts.</li>
 * </ul>
 */
public final class FridaEndpointRegistry {

    private static final String PREF_DIRS = "shortcutx_frida_dirs";
    private static final String KEY_DIRS_JSON = "endpoint_dirs";
    private static final long ALIVE_FILE_WINDOW_MS = 90_000L;
    private static final String TAG = "ShortcutX-FridaReg";

    public static final class EndpointState {
        public final String pkg;
        public final String processName;
        public final int userId;
        public volatile long lastSeenMs;
        public volatile int pid;
        public volatile String dataDir;
        public volatile String tablesJson;
        /** Target-side Binder proxy held by host; cleared by linkToDeath on process exit. */
        public volatile IBinder targetBinder;
        /** Strong host-side reference to HostBinder returned to the target process. */
        public volatile IBinder hostBinder;
        /** True once the target reported {@code hello} or completed an authenticated {@code rebind}. */
        public volatile boolean injected;
        volatile IBinder.DeathRecipient targetDeathRecipient;

        EndpointState(String pkg, String processName, int userId) {
            this.pkg = pkg;
            this.processName = processName;
            this.userId = userId;
        }

        public String key() {
            return stateKey(pkg, processName, userId);
        }
    }

    /** Resolved live Binder plus the exact {@code userId} it belongs to. */
    public static final class ResolvedEndpoint {
        public final IBinder binder;
        public final int userId;

        ResolvedEndpoint(IBinder binder, int userId) {
            this.binder = binder;
            this.userId = userId;
        }
    }

    private static final Map<String, EndpointState> ENDPOINTS = new ConcurrentHashMap<>();
    private static final Object DIR_PREF_LOCK = new Object();
    private static final Object BINDER_WAIT_LOCK = new Object();
    private static volatile boolean sDirsLoaded = false;

    private FridaEndpointRegistry() {
    }

    /** Composite key isolating dual-app users: {@code pkg|processName|userId}. */
    private static String stateKey(String pkg, String processName, int userId) {
        return FridaProtocol.endpointKey(pkg, processName, userId);
    }

    /** Derives the Android user id ({@code 0}, {@code 999}, ...) from {@code /data/user/<uid>/...}. */
    public static int parseUserIdFromDataDir(String dataDir) {
        if (dataDir == null) return 0;
        String d = dataDir.trim();
        final String[] prefixes = {"/data/user/", "/data/user_de/"};
        for (String prefix : prefixes) {
            if (d.startsWith(prefix)) {
                int start = prefix.length();
                int slash = d.indexOf('/', start);
                String uidStr = slash > start ? d.substring(start, slash) : d.substring(start);
                try {
                    int uid = Integer.parseInt(uidStr);
                    if (uid >= 0) return uid;
                } catch (Throwable ignored) {
                }
            }
        }
        return 0;
    }

    private static void ensureDirsLoaded(Context context) {
        if (sDirsLoaded || context == null) return;
        synchronized (DIR_PREF_LOCK) {
            if (sDirsLoaded) return;
            try {
                SharedPreferences sp = context.getApplicationContext()
                        .getSharedPreferences(PREF_DIRS, Context.MODE_PRIVATE);
                String raw = sp.getString(KEY_DIRS_JSON, "{}");
                JSONObject obj = new JSONObject(raw == null ? "{}" : raw);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    String dir = obj.optString(key, "");
                    if (dir.isEmpty()) continue;
                    int last = key.lastIndexOf('|');
                    int first = key.indexOf('|');
                    if (first <= 0) continue;
                    String pkg = key.substring(0, first);
                    String proc;
                    int userId = 0;
                    if (last == first) {
                        proc = key.substring(first + 1);
                    } else {
                        proc = key.substring(first + 1, last);
                        try {
                            userId = Integer.parseInt(key.substring(last + 1));
                        } catch (Throwable ignored) {
                        }
                    }
                    EndpointState st = getOrCreate(pkg, proc, userId);
                    if (st.dataDir == null || st.dataDir.isEmpty()) {
                        st.dataDir = dir;
                    }
                }
            } catch (Throwable ignored) {
            }
            sDirsLoaded = true;
        }
    }

    private static void persistDataDir(Context context, String key, String dir) {
        if (context == null || key == null || dir == null) return;
        synchronized (DIR_PREF_LOCK) {
            try {
                SharedPreferences sp = context.getApplicationContext()
                        .getSharedPreferences(PREF_DIRS, Context.MODE_PRIVATE);
                JSONObject obj = new JSONObject(sp.getString(KEY_DIRS_JSON, "{}"));
                if (dir.equals(obj.optString(key, ""))) return;
                obj.put(key, dir);
                sp.edit().putString(KEY_DIRS_JSON, obj.toString()).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private static EndpointState getOrCreate(String pkg, String processName, int userId) {
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        String key = stateKey(safePkg, safeProc, userId);
        return ENDPOINTS.computeIfAbsent(key, k -> new EndpointState(safePkg, safeProc, Math.max(0, userId)));
    }

    public static void recordDataDir(Context context, String pkg, String processName, String dataDir) {
        if (pkg == null || pkg.trim().isEmpty() || dataDir == null || dataDir.trim().isEmpty()) return;
        String d = dataDir.trim();
        if (!d.startsWith("/") || d.contains("..")) return;
        ensureDirsLoaded(context);
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        int userId = parseUserIdFromDataDir(d);
        EndpointState st = getOrCreate(safePkg, safeProc, userId);
        st.dataDir = d;
        persistDataDir(context, st.key(), d);
    }

    public static void registerTargetBinder(Context context, String pkg, String processName,
                                            String dataDir, IBinder targetBinder, IBinder hostBinder,
                                            int explicitUserId, boolean alreadyInjected) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        ensureDirsLoaded(context);
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        String dir = (dataDir != null && dataDir.trim().startsWith("/") && !dataDir.contains(".."))
                ? dataDir.trim() : null;
        int userId = explicitUserId >= 0 ? explicitUserId : parseUserIdFromDataDir(dir);
        EndpointState st = getOrCreate(safePkg, safeProc, userId);
        if (dir != null && !dir.isEmpty()) {
            st.dataDir = dir;
            persistDataDir(context, st.key(), dir);
        }
        synchronized (st) {
            if (st.targetBinder != null && st.targetBinder != targetBinder
                    && st.targetDeathRecipient != null) {
                try {
                    st.targetBinder.unlinkToDeath(st.targetDeathRecipient, 0);
                } catch (Throwable ignored) {
                }
            }
            st.targetBinder = targetBinder;
            st.hostBinder = hostBinder;
            st.injected = alreadyInjected;
            if (alreadyInjected) st.lastSeenMs = System.currentTimeMillis();
            st.targetDeathRecipient = null;
            if (targetBinder != null) {
                Log.i(TAG, "bound target binder " + safePkg + " (" + safeProc + ") user=" + userId
                        + (alreadyInjected ? " (rebind)" : ""));
                final IBinder bound = targetBinder;
                final EndpointState state = st;
                IBinder.DeathRecipient recipient = () -> onTargetBinderDied(state, bound);
                st.targetDeathRecipient = recipient;
                try {
                    targetBinder.linkToDeath(recipient, 0);
                } catch (RemoteException re) {
                    onTargetBinderDied(state, bound);
                } catch (Throwable t) {
                    Log.w(TAG, "linkToDeath failed: " + t.getMessage());
                }
            }
        }
        if (alreadyInjected) {
            notifyBinderWaiters();
        }
    }

    private static void notifyBinderWaiters() {
        synchronized (BINDER_WAIT_LOCK) {
            BINDER_WAIT_LOCK.notifyAll();
        }
    }

    private static void onTargetBinderDied(EndpointState st, IBinder bound) {
        boolean cleared = false;
        synchronized (st) {
            if (st.targetBinder != bound) return;
            st.targetBinder = null;
            st.hostBinder = null;
            st.targetDeathRecipient = null;
            st.injected = false;
            st.lastSeenMs = 0L;
            st.pid = 0;
            st.tablesJson = null;
            cleared = true;
        }
        if (cleared) {
            boolean otherAlive = false;
            for (EndpointState other : ENDPOINTS.values()) {
                if (other == st) continue;
                if (other.pkg.equals(st.pkg) && other.processName.equals(st.processName)
                        && isStateAliveInMemory(other)) {
                    otherAlive = true;
                    break;
                }
            }
            FridaRpcClient.failPendingForEndpoint(
                    st.pkg, st.processName, otherAlive ? st.userId : -1, "Binder 连接已断开");
        }
    }

    public static IBinder getTargetBinder(Context context, String pkg, String processName, int userId) {
        ResolvedEndpoint ep = getTargetEndpoint(context, pkg, processName, userId);
        return ep == null ? null : ep.binder;
    }

    /** Returns the live injected TargetBinder + exact userId, or {@code null}. */
    public static ResolvedEndpoint getTargetEndpoint(Context context, String pkg, String processName, int userId) {
        ensureDirsLoaded(context);
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        if (userId >= 0) {
            EndpointState st = ENDPOINTS.get(stateKey(safePkg, safeProc, userId));
            return (st != null && st.targetBinder != null && st.injected)
                    ? new ResolvedEndpoint(st.targetBinder, st.userId) : null;
        }
        EndpointState best = null;
        for (EndpointState st : ENDPOINTS.values()) {
            if (!st.pkg.equals(safePkg) || !st.processName.equals(safeProc)) continue;
            if (st.targetBinder == null || !st.injected) continue;
            if (best == null || st.lastSeenMs > best.lastSeenMs) best = st;
        }
        return best == null ? null : new ResolvedEndpoint(best.targetBinder, best.userId);
    }

    /**
     * Sends a stateless {@link FridaProtocol#ACTION_REBIND} wake poke to {@code pkg} and waits up
     * to {@code timeoutMs} for the target process to call {@code ContentProvider.call("rebind")}.
     * Used after ShortcutX restarts so the very first RPC recovers the Binder channel in ~5ms.
     */
    public static ResolvedEndpoint pokeAndAwaitTargetEndpoint(
            Context context, String pkg, String processName, int userId, long timeoutMs) {
        ResolvedEndpoint existing = getTargetEndpoint(context, pkg, processName, userId);
        if (existing != null || context == null || pkg == null || pkg.trim().isEmpty()) {
            return existing;
        }
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        sendRebindPoke(context, safePkg, safeProc);

        long deadline = System.currentTimeMillis() + Math.max(50L, timeoutMs);
        synchronized (BINDER_WAIT_LOCK) {
            while (true) {
                ResolvedEndpoint ep = getTargetEndpoint(context, safePkg, safeProc, userId);
                if (ep != null) return ep;
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0L) return null;
                try {
                    BINDER_WAIT_LOCK.wait(Math.min(100L, remain));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    /** Stateless zero-payload poke asking any running injected process of {@code pkg} to rebind. */
    public static void sendRebindPoke(Context context, String pkg, String processName) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return;
        try {
            Intent poke = new Intent(FridaProtocol.ACTION_REBIND);
            poke.setPackage(pkg.trim());
            if (processName != null && !processName.trim().isEmpty()) {
                poke.putExtra("process", FridaProtocol.normalizeProcessName(pkg.trim(), processName));
            }
            context.getApplicationContext().sendBroadcast(poke);
        } catch (Throwable ignored) {
        }
    }

    public static void touchSeen(String pkg, String processName, int userId) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        if (userId >= 0) {
            getOrCreate(pkg, processName, userId).lastSeenMs = System.currentTimeMillis();
            return;
        }
        EndpointState best = findMostRecentState(pkg, processName);
        if (best == null) best = getOrCreate(pkg, processName, 0);
        best.lastSeenMs = System.currentTimeMillis();
    }

    private static EndpointState findMostRecentState(String pkg, String processName) {
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        EndpointState best = null;
        long bestSeen = -1L;
        for (EndpointState st : ENDPOINTS.values()) {
            if (!st.pkg.equals(safePkg) || !st.processName.equals(safeProc)) continue;
            if (st.lastSeenMs >= bestSeen) {
                bestSeen = st.lastSeenMs;
                best = st;
            }
        }
        return best;
    }

    public static boolean recordHello(Context context, String pkg, String processName,
                                      int pid, String dataDir, String tablesJson, int explicitUserId) {
        ensureDirsLoaded(context);
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        int userId = explicitUserId >= 0
                ? explicitUserId
                : ((dataDir != null && !dataDir.trim().isEmpty()) ? parseUserIdFromDataDir(dataDir) : 0);
        EndpointState st = getOrCreate(safePkg, safeProc, userId);
        long now = System.currentTimeMillis();
        long prevSeen = st.lastSeenMs;
        String prevTables = st.tablesJson;

        st.lastSeenMs = now;
        st.injected = true;
        if (pid > 0) st.pid = pid;
        if (dataDir != null && !dataDir.isEmpty()) {
            recordDataDir(context, safePkg, safeProc, dataDir);
        }
        if (tablesJson != null) {
            st.tablesJson = tablesJson;
        }
        notifyBinderWaiters();
        boolean becameAlive = prevSeen == 0L || (now - prevSeen) > 15_000L;
        boolean tablesChanged = tablesJson != null && !tablesJson.equals(prevTables);
        return becameAlive || tablesChanged;
    }

    public static EndpointState getState(Context context, String pkg, String processName) {
        return getState(context, pkg, processName, -1);
    }

    public static EndpointState getState(Context context, String pkg, String processName, int userId) {
        ensureDirsLoaded(context);
        if (pkg == null || pkg.trim().isEmpty()) return null;
        if (userId >= 0) {
            return ENDPOINTS.get(stateKey(pkg, processName, userId));
        }
        return findMostRecentState(pkg, processName);
    }

    public static List<EndpointState> getStates(Context context, String pkg, String processName) {
        ensureDirsLoaded(context);
        List<EndpointState> out = new ArrayList<>();
        if (pkg == null || pkg.trim().isEmpty()) return out;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && st.processName.equals(safeProc)) out.add(st);
        }
        out.sort((a, b) -> Long.compare(b.lastSeenMs, a.lastSeenMs));
        return out;
    }

    public static List<EndpointState> listStatesForPackage(Context context, String pkg) {
        ensureDirsLoaded(context);
        List<EndpointState> out = new ArrayList<>();
        if (pkg == null || pkg.trim().isEmpty()) return out;
        String safePkg = pkg.trim();
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg)) out.add(st);
        }
        out.sort((a, b) -> Long.compare(b.lastSeenMs, a.lastSeenMs));
        return out;
    }

    /** Returns one alive-in-memory state per distinct {@code (processName, userId)} for {@code pkg}. */
    public static List<EndpointState> activeStatesForPackage(Context context, String pkg) {
        ensureDirsLoaded(context);
        List<EndpointState> out = new ArrayList<>();
        if (pkg == null || pkg.trim().isEmpty()) return out;
        String safePkg = pkg.trim();
        List<EndpointState> all = new ArrayList<>();
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && isStateAliveInMemory(st)) all.add(st);
        }
        all.sort((a, b) -> Long.compare(b.lastSeenMs, a.lastSeenMs));
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (EndpointState st : all) {
            if (seen.add(st.processName + "|" + st.userId)) out.add(st);
        }
        return out;
    }

    public static void resetPackageState(Context context, String pkg) {
        ensureDirsLoaded(context);
        if (pkg == null || pkg.trim().isEmpty()) return;
        String safePkg = pkg.trim();
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg)) {
                synchronized (st) {
                    if (st.targetBinder != null && st.targetDeathRecipient != null) {
                        try {
                            st.targetBinder.unlinkToDeath(st.targetDeathRecipient, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                    st.targetDeathRecipient = null;
                    st.targetBinder = null;
                    st.hostBinder = null;
                    st.lastSeenMs = 0L;
                    st.pid = 0;
                    st.tablesJson = null;
                    st.injected = false;
                }
            }
        }
    }

    public static String resolveDataDir(Context context, String pkg, String processName) {
        return resolveDataDir(context, pkg, processName, -1);
    }

    public static String resolveDataDir(Context context, String pkg, String processName, int userId) {
        ensureDirsLoaded(context);
        String safePkg = pkg == null ? "" : pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        EndpointState st = userId >= 0
                ? ENDPOINTS.get(stateKey(safePkg, safeProc, userId))
                : findMostRecentState(safePkg, safeProc);
        if (st != null && st.dataDir != null && !st.dataDir.isEmpty()) {
            return st.dataDir;
        }
        return FridaProtocol.defaultPayloadDir(safePkg, safeProc);
    }

    public static String resolveRootDataDir(Context context, String pkg) {
        return resolveDataDir(context, pkg, pkg, -1);
    }

    public static boolean isEndpointAlive(EndpointState st) {
        return isStateAliveInMemory(st);
    }

    private static boolean isStateAliveInMemory(EndpointState st) {
        if (st == null) return false;
        // Live target IBinder + confirmed injection (hello / rebind) is authoritative via linkToDeath.
        if (st.targetBinder != null && st.injected) return true;
        // After host restart before rebind, alive.json verification sets injected=true + lastSeenMs.
        return st.injected && st.lastSeenMs > 0
                && (System.currentTimeMillis() - st.lastSeenMs) < ALIVE_FILE_WINDOW_MS;
    }

    public static boolean isAliveInMemory(String pkg, String processName) {
        return isAliveInMemory(pkg, processName, -1);
    }

    public static boolean isAliveInMemory(String pkg, String processName, int userId) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        if (userId >= 0) {
            return isStateAliveInMemory(ENDPOINTS.get(stateKey(safePkg, safeProc, userId)));
        }
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && st.processName.equals(safeProc) && isStateAliveInMemory(st)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isAnyAliveInMemoryForPackage(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && isStateAliveInMemory(st)) return true;
        }
        return false;
    }

    public static boolean isAliveChecked(Context context, String pkg, String processName) {
        return isAliveChecked(context, pkg, processName, -1);
    }

    /** Full liveness check combining live Binder, {@code pidof}, and {@code alive.json}. */
    public static boolean isAliveChecked(Context context, String pkg, String processName, int userId) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        ensureDirsLoaded(context);
        if (isAliveInMemory(safePkg, safeProc, userId)) return true;

        FridaRootShell.PidofBatchResult pr = FridaRootShell.batchPidof(Collections.singletonList(safeProc));
        if (pr.suAvailable) {
            List<Integer> runningPids = pr.runningPids.get(safeProc);
            if (runningPids == null || runningPids.isEmpty()) {
                clearRuntimeState(safePkg, safeProc);
                return false;
            }
            List<EndpointState> states = userId >= 0
                    ? Collections.singletonList(getOrCreate(safePkg, safeProc, userId))
                    : getStates(context, safePkg, safeProc);
            if (states.isEmpty()) {
                states = Collections.singletonList(getOrCreate(safePkg, safeProc, 0));
            }
            boolean anyAlive = false;
            for (EndpointState st : states) {
                if (refreshStateFromProcess(context, safePkg, safeProc, st, runningPids)) {
                    anyAlive = true;
                }
            }
            if (anyAlive) {
                // Opportunistically poke the target so Binder re-binds in the background.
                sendRebindPoke(context, safePkg, safeProc);
            }
            return anyAlive;
        }
        return isAliveInMemory(safePkg, safeProc, userId);
    }

    private static boolean refreshStateFromProcess(Context context, String pkg, String processName,
                                                   EndpointState st, List<Integer> runningPids) {
        int chosenPid = runningPids.get(0);
        if (st.pid > 0 && runningPids.contains(st.pid)) chosenPid = st.pid;
        st.pid = chosenPid;
        if (isStateAliveInMemory(st)) return true;
        return checkAliveFile(context, pkg, processName, st, runningPids);
    }

    public static Map<String, Boolean> batchCheckAlive(Context context, List<FridaProtocol.Target> targets) {
        Map<String, Boolean> results = new HashMap<>();
        if (targets == null || targets.isEmpty()) return results;
        ensureDirsLoaded(context);

        List<String> procNames = new ArrayList<>(targets.size());
        for (FridaProtocol.Target t : targets) {
            if (t == null) continue;
            if (isAliveInMemory(t.pkg, t.processName, t.userId)) {
                results.put(t.fullEndpointKey(), true);
                continue;
            }
            if (!procNames.contains(t.processName)) procNames.add(t.processName);
        }
        if (procNames.isEmpty()) return results;
        FridaRootShell.PidofBatchResult pr = FridaRootShell.batchPidof(procNames);
        for (FridaProtocol.Target t : targets) {
            if (t == null) continue;
            String key = t.fullEndpointKey();
            if (results.containsKey(key)) continue;
            if (!pr.suAvailable) {
                results.put(key, isAliveInMemory(t.pkg, t.processName, t.userId));
                continue;
            }
            List<Integer> runningPids = pr.runningPids.get(t.processName);
            if (runningPids == null || runningPids.isEmpty()) {
                clearRuntimeState(t.pkg, t.processName);
                results.put(key, false);
            } else {
                List<EndpointState> states = t.userId >= 0
                        ? Collections.singletonList(getOrCreate(t.pkg, t.processName, t.userId))
                        : getStates(context, t.pkg, t.processName);
                if (states.isEmpty()) {
                    states = Collections.singletonList(getOrCreate(t.pkg, t.processName, 0));
                }
                boolean anyAlive = false;
                for (EndpointState st : states) {
                    if (refreshStateFromProcess(context, t.pkg, t.processName, st, runningPids)) {
                        anyAlive = true;
                    }
                }
                if (anyAlive) sendRebindPoke(context, t.pkg, t.processName);
                results.put(key, anyAlive);
            }
        }
        return results;
    }

    private static void clearRuntimeState(String pkg, String processName) {
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && st.processName.equals(safeProc)) {
                st.lastSeenMs = 0L;
                st.pid = 0;
                st.injected = false;
            }
        }
    }

    private static boolean checkAliveFile(Context context, String pkg, String processName,
                                          EndpointState st, List<Integer> runningPids) {
        try {
            String base = (st.dataDir != null && !st.dataDir.isEmpty())
                    ? st.dataDir
                    : FridaProtocol.defaultPayloadDir(pkg, processName);
            String txt = FridaRootShell.readFile(base + "/alive.json");
            if (txt == null || txt.trim().isEmpty()) return false;
            JSONObject alive = new JSONObject(txt.trim());
            long ts = alive.optLong("ts", 0L);
            int filePid = alive.optInt("pid", 0);
            boolean pidMatchesKnown = runningPids == null || runningPids.isEmpty()
                    || filePid <= 0 || runningPids.contains(filePid);
            boolean fresh = ts > 0 && (System.currentTimeMillis() - ts) < ALIVE_FILE_WINDOW_MS;
            boolean ok = pidMatchesKnown && (fresh || (filePid > 0
                    && (runningPids == null || runningPids.contains(filePid))));
            if (ok) {
                st.lastSeenMs = System.currentTimeMillis();
                st.injected = true;
                if (filePid > 0) st.pid = filePid;
                String dir = alive.optString("dir", "");
                if (!dir.isEmpty()) recordDataDir(context, pkg, processName, dir);
                JSONObject tables = alive.optJSONObject("tables");
                if (tables != null) st.tablesJson = tables.toString();
            }
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    public static JSONArray handlersForState(EndpointState st, String ownerScriptId) {
        JSONArray result = new JSONArray();
        if (ownerScriptId == null || ownerScriptId.isEmpty() || st == null || st.tablesJson == null) {
            return result;
        }
        try {
            JSONObject tables = new JSONObject(st.tablesJson);
            JSONArray own = tables.optJSONArray(ownerScriptId);
            if (own != null) {
                for (int i = 0; i < own.length(); i++) {
                    result.put(own.optString(i, ""));
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    public static int countActiveEndpoints() {
        int n = 0;
        for (EndpointState st : ENDPOINTS.values()) {
            if (isStateAliveInMemory(st)) n++;
        }
        return n;
    }
}
