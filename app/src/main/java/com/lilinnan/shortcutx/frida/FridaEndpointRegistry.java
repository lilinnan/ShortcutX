package com.lilinnan.shortcutx.frida;

import android.content.Context;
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
 *   <li>Eliminates main/child-process metadata collisions: {@code com.foo} and {@code com.foo:tools}
 *       each maintain independent {@code pid}, {@code dataDir}, {@code lastSeenMs}, and {@code tables}.</li>
 *   <li>Isolates HyperOS Dual Apps (User 0 vs User 999) by deriving {@code userId} from the target
 *       {@code dataDir} ({@code /data/user/<uid>/...}) so simultaneous instances never overwrite
 *       each other's endpoint state.</li>
 *   <li>Persists verified endpoint {@code dataDir} mappings across ShortcutX restarts.</li>
 *   <li>Non-destructive liveness verification: if {@code su} is temporarily unavailable or times out,
 *       cached in-memory liveness is preserved rather than falsely wiped.</li>
 * </ul>
 */
public final class FridaEndpointRegistry {

    private static final String PREF_DIRS = "shortcutx_frida_dirs";
    private static final String KEY_DIRS_JSON = "endpoint_dirs";
    private static final long ALIVE_WINDOW_MS = 35_000L;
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
        /** A-1: target-side Binder proxy held by host; cleared by linkToDeath on process exit. */
        public volatile IBinder targetBinder;
        /** Strong host-side reference to HostBinder returned to the target process. */
        public volatile IBinder hostBinder;
        /** True once the target reported {@code hello} over any live channel. */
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

    private static final Map<String, EndpointState> ENDPOINTS = new ConcurrentHashMap<>();
    private static final Object DIR_PREF_LOCK = new Object();
    private static volatile boolean sDirsLoaded = false;

    private FridaEndpointRegistry() {
    }

    /** Composite key isolating dual-app users: {@code pkg|processName|userId}. */
    private static String stateKey(String pkg, String processName, int userId) {
        String p = pkg == null ? "" : pkg.trim();
        String proc = FridaProtocol.normalizeProcessName(p, processName);
        return p + "|" + proc + "|" + Math.max(0, userId);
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
                    // Key format: pkg|processName|userId (legacy keys: pkg|processName without userId)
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

    /**
     * A-1 handshake registration: stores the target's IBinder, attaches a kernel-level
     * {@code linkToDeath} recipient, and keeps the host Binder object strongly referenced.
     */
    public static void registerTargetBinder(Context context, String pkg, String processName,
                                            String dataDir, IBinder targetBinder, IBinder hostBinder) {
        registerTargetBinder(context, pkg, processName, dataDir, targetBinder, hostBinder, -1);
    }

    public static void registerTargetBinder(Context context, String pkg, String processName,
                                            String dataDir, IBinder targetBinder, IBinder hostBinder,
                                            int explicitUserId) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        ensureDirsLoaded(context);
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        String dir = (dataDir != null && dataDir.trim().startsWith("/") && !dataDir.contains(".."))
                ? dataDir.trim() : null;
        // Prefer the kernel-authoritative callingUid / 100000 when supplied by the provider.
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
            st.injected = false;
            st.targetDeathRecipient = null;
            if (targetBinder != null) {
                Log.i(TAG, "bound target binder " + safePkg + " (" + safeProc + ") user=" + userId);
            }
            if (targetBinder != null) {
                final IBinder bound = targetBinder;
                final EndpointState state = st;
                IBinder.DeathRecipient recipient = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        onTargetBinderDied(state, bound);
                    }
                };
                st.targetDeathRecipient = recipient;
                try {
                    targetBinder.linkToDeath(recipient, 0);
                } catch (RemoteException re) {
                    // Already dead
                    onTargetBinderDied(state, bound);
                } catch (Throwable t) {
                    Log.w(TAG, "linkToDeath failed: " + t.getMessage());
                }
            }
        }
    }

    private static void onTargetBinderDied(EndpointState st, IBinder bound) {
        synchronized (st) {
            if (st.targetBinder != bound) return;
            st.targetBinder = null;
            st.hostBinder = null;
            st.targetDeathRecipient = null;
            st.injected = false;
            st.lastSeenMs = 0L;
            st.pid = 0;
            st.tablesJson = null;
        }
    }

    /** Returns the most recently registered live target IBinder for {@code (pkg, processName)}, or null. */
    public static IBinder getTargetBinder(Context context, String pkg, String processName) {
        ensureDirsLoaded(context);
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        EndpointState best = null;
        for (EndpointState st : ENDPOINTS.values()) {
            if (!st.pkg.equals(safePkg) || !st.processName.equals(safeProc)) continue;
            // R2-5: only route over Binder once the target reported hello (gadget actually loaded).
            // Otherwise an injection failure would silently swallow oneway frames until timeout.
            if (st.targetBinder == null || !st.injected) continue;
            if (best == null || st.lastSeenMs > best.lastSeenMs) best = st;
        }
        return best == null ? null : best.targetBinder;
    }

    public static void touchSeen(String pkg, String processName) {
        touchSeen(pkg, processName, -1);
    }

    /**
     * Records activity for {@code (pkg, processName)}. When {@code userId >= 0} the exact endpoint is
     * touched; otherwise the most recently seen endpoint for the pair (or user 0) is touched.
     */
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

    /**
     * Records a {@code hello} handshake event for {@code (pkg, processName)}.
     * Returns {@code true} if the endpoint just became alive or its exported handler table changed.
     */
    public static boolean recordHello(Context context, String pkg, String processName,
                                      int pid, String dataDir, String tablesJson) {
        return recordHello(context, pkg, processName, pid, dataDir, tablesJson, -1);
    }

    public static boolean recordHello(Context context, String pkg, String processName,
                                      int pid, String dataDir, String tablesJson, int explicitUserId) {
        ensureDirsLoaded(context);
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        int userId = (dataDir != null && !dataDir.trim().isEmpty())
                ? parseUserIdFromDataDir(dataDir)
                : Math.max(0, explicitUserId);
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
        boolean becameAlive = prevSeen == 0L || (now - prevSeen) > 15_000L;
        boolean tablesChanged = tablesJson != null && !tablesJson.equals(prevTables);
        return becameAlive || tablesChanged;
    }

    public static EndpointState getState(Context context, String pkg, String processName) {
        ensureDirsLoaded(context);
        if (pkg == null || pkg.trim().isEmpty()) return null;
        return findMostRecentState(pkg, processName);
    }

    /** Returns all endpoint states for {@code (pkg, processName)} across users (most recent first). */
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

    /** Returns every known endpoint state belonging to {@code pkg} (main + child processes, all users). */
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

    /**
     * Returns one alive-in-memory state per distinct process name for {@code pkg} (used to fan out
     * hot-reload to the main process and every active child process).
     */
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
        java.util.HashSet<String> seenProcs = new java.util.HashSet<>();
        for (EndpointState st : all) {
            if (seenProcs.add(st.processName)) out.add(st);
        }
        return out;
    }

    /** Clears liveness/tables for all endpoint states of {@code pkg} (keeps persisted dataDir). */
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
        ensureDirsLoaded(context);
        String safePkg = pkg == null ? "" : pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        EndpointState st = findMostRecentState(safePkg, safeProc);
        if (st != null && st.dataDir != null && !st.dataDir.isEmpty()) {
            return st.dataDir;
        }
        return FridaProtocol.defaultPayloadDir(safePkg, safeProc);
    }

    /** Resolves the root {@code files/shortcutx} directory for {@code pkg} (used for {@code .early}). */
    public static String resolveRootDataDir(Context context, String pkg) {
        return resolveDataDir(context, pkg, pkg);
    }

    public static String inboxDir(Context context, String pkg, String processName) {
        return FridaProtocol.inboxDirFromBase(resolveDataDir(context, pkg, processName));
    }

    public static String outboxDir(Context context, String pkg, String processName) {
        return FridaProtocol.outboxDirFromBase(resolveDataDir(context, pkg, processName));
    }

    public static String cbInboxDir(Context context, String pkg, String processName) {
        return FridaProtocol.cbInboxDirFromBase(resolveDataDir(context, pkg, processName));
    }

    public static boolean isEndpointAlive(EndpointState st) {
        return isStateAliveInMemory(st);
    }

    private static boolean isStateAliveInMemory(EndpointState st) {
        if (st == null) return false;
        // A-1: a live target IBinder (linkToDeath not fired) plus confirmed injection means the
        // process is alive regardless of heartbeat age — kernel notifies us instantly on death.
        if (st.targetBinder != null && st.injected) return true;
        return st.lastSeenMs > 0
                && (System.currentTimeMillis() - st.lastSeenMs) < ALIVE_WINDOW_MS;
    }

    /** Fast memory-only liveness check (safe on UI thread). True if any user's endpoint is alive. */
    public static boolean isAliveInMemory(String pkg, String processName) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && st.processName.equals(safeProc) && isStateAliveInMemory(st)) {
                return true;
            }
        }
        return false;
    }

    /** Fast memory-only check for any endpoint (main or child) of {@code pkg}. */
    public static boolean isAnyAliveInMemoryForPackage(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.pkg.equals(safePkg) && isStateAliveInMemory(st)) return true;
        }
        return false;
    }

    /**
     * Full liveness check combining {@code pidof}, in-memory activity, and {@code alive.json}.
     * Call off UI thread. Never wipes in-memory liveness if {@code su} itself is unavailable.
     */
    public static boolean isAliveChecked(Context context, String pkg, String processName) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        ensureDirsLoaded(context);
        // Recent heartbeat / hello proved liveness: no need to fork su at all.
        if (isAliveInMemory(safePkg, safeProc)) return true;

        FridaRootShell.PidofBatchResult pr = FridaRootShell.batchPidof(Collections.singletonList(safeProc));
        if (pr.suAvailable) {
            List<Integer> runningPids = pr.runningPids.get(safeProc);
            if (runningPids == null || runningPids.isEmpty()) {
                clearRuntimeState(safePkg, safeProc);
                return false;
            }
            List<EndpointState> states = getStates(context, safePkg, safeProc);
            if (states.isEmpty()) {
                states = Collections.singletonList(getOrCreate(safePkg, safeProc, 0));
            }
            boolean anyAlive = false;
            for (EndpointState st : states) {
                if (refreshStateFromProcess(context, safePkg, safeProc, st, runningPids)) {
                    anyAlive = true;
                }
            }
            return anyAlive;
        }
        // Root unavailable or timed out: preserve broadcast-proven liveness instead of falsely clearing
        return isAliveInMemory(safePkg, safeProc);
    }

    private static boolean refreshStateFromProcess(Context context, String pkg, String processName,
                                                   EndpointState st, List<Integer> runningPids) {
        int chosenPid = runningPids.get(0);
        if (st.pid > 0 && runningPids.contains(st.pid)) chosenPid = st.pid;
        st.pid = chosenPid;
        if (isStateAliveInMemory(st)) return true;
        return checkAliveFile(context, pkg, processName, st, runningPids);
    }

    /** Batched liveness check for multiple targets in a single {@code su} call. */
    public static Map<String, Boolean> batchCheckAlive(Context context, List<FridaProtocol.Target> targets) {
        Map<String, Boolean> results = new HashMap<>();
        if (targets == null || targets.isEmpty()) return results;
        ensureDirsLoaded(context);

        List<String> procNames = new ArrayList<>(targets.size());
        for (FridaProtocol.Target t : targets) {
            if (t == null) continue;
            // Targets proven alive by recent heartbeat need no su pidof check.
            if (isAliveInMemory(t.pkg, t.processName)) {
                results.put(t.endpointKey(), true);
                continue;
            }
            if (!procNames.contains(t.processName)) procNames.add(t.processName);
        }
        if (procNames.isEmpty()) return results;
        FridaRootShell.PidofBatchResult pr = FridaRootShell.batchPidof(procNames);
        for (FridaProtocol.Target t : targets) {
            if (t == null) continue;
            String key = t.endpointKey();
            if (results.containsKey(key)) continue;
            if (!pr.suAvailable) {
                results.put(key, isAliveInMemory(t.pkg, t.processName));
                continue;
            }
            List<Integer> runningPids = pr.runningPids.get(t.processName);
            if (runningPids == null || runningPids.isEmpty()) {
                clearRuntimeState(t.pkg, t.processName);
                results.put(key, false);
            } else {
                List<EndpointState> states = getStates(context, t.pkg, t.processName);
                if (states.isEmpty()) {
                    states = Collections.singletonList(getOrCreate(t.pkg, t.processName, 0));
                }
                boolean anyAlive = false;
                for (EndpointState st : states) {
                    if (refreshStateFromProcess(context, t.pkg, t.processName, st, runningPids)) {
                        anyAlive = true;
                    }
                }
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
            String path = base + "/alive.json";
            String txt = FridaRootShell.readFile(path);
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
                // Confirmed alive by PID + alive.json: refresh with local now (not stale file ts),
                // otherwise the next isAliveInMemory() would immediately report offline again.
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

    public static JSONArray handlersForOwner(Context context, String pkg, String processName, String ownerScriptId) {
        return handlersForState(getState(context, pkg, processName), ownerScriptId);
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
