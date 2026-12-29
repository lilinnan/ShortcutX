package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.content.SharedPreferences;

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
 * Registry of live injected Frida endpoints keyed strictly by {@code (pkg, processName)}.
 *
 * <ul>
 *   <li>Eliminates main/child-process metadata collisions: {@code com.foo} and {@code com.foo:tools}
 *       each maintain independent {@code pid}, {@code dataDir}, {@code lastSeenMs}, and {@code tables}.</li>
 *   <li>Persists verified {@code endpointKey -> dataDir} mappings across ShortcutX restarts so
 *       HyperOS Dual Apps ({@code /data/user/999/...}) and child process paths survive process death.</li>
 *   <li>Non-destructive liveness verification: if {@code su} is temporarily unavailable or times out,
 *       cached in-memory broadcast liveness is preserved rather than falsely wiped.</li>
 * </ul>
 */
public final class FridaEndpointRegistry {

    private static final String PREF_DIRS = "shortcutx_frida_dirs";
    private static final String KEY_DIRS_JSON = "endpoint_dirs";
    private static final long ALIVE_WINDOW_MS = 35_000L;
    private static final long ALIVE_FILE_WINDOW_MS = 90_000L;

    public static final class EndpointState {
        public final String pkg;
        public final String processName;
        public volatile long lastSeenMs;
        public volatile int pid;
        public volatile String dataDir;
        public volatile String tablesJson;

        EndpointState(String pkg, String processName) {
            this.pkg = pkg;
            this.processName = processName;
        }
    }

    private static final Map<String, EndpointState> ENDPOINTS = new ConcurrentHashMap<>();
    private static final Object DIR_PREF_LOCK = new Object();
    private static volatile boolean sDirsLoaded = false;

    private FridaEndpointRegistry() {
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
                Iterator<String> it = obj.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    String dir = obj.optString(key, "");
                    int sep = key.indexOf('|');
                    if (sep > 0 && !dir.isEmpty()) {
                        String pkg = key.substring(0, sep);
                        String proc = key.substring(sep + 1);
                        EndpointState st = getOrCreate(pkg, proc);
                        if (st.dataDir == null || st.dataDir.isEmpty()) {
                            st.dataDir = dir;
                        }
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

    private static EndpointState getOrCreate(String pkg, String processName) {
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        String key = FridaProtocol.endpointKey(safePkg, safeProc);
        return ENDPOINTS.computeIfAbsent(key, k -> new EndpointState(safePkg, safeProc));
    }

    public static void recordDataDir(Context context, String pkg, String processName, String dataDir) {
        if (pkg == null || pkg.trim().isEmpty() || dataDir == null || dataDir.trim().isEmpty()) return;
        String d = dataDir.trim();
        if (!d.startsWith("/") || d.contains("..")) return;
        ensureDirsLoaded(context);
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        EndpointState st = getOrCreate(safePkg, safeProc);
        st.dataDir = d;
        persistDataDir(context, FridaProtocol.endpointKey(safePkg, safeProc), d);
    }

    public static void touchSeen(String pkg, String processName) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        EndpointState st = getOrCreate(pkg, processName);
        st.lastSeenMs = System.currentTimeMillis();
    }

    /**
     * Records a {@code hello} handshake event for {@code (pkg, processName)}.
     * Returns {@code true} if the endpoint just became alive or its exported handler table changed.
     */
    public static boolean recordHello(Context context, String pkg, String processName,
                                      int pid, String dataDir, String tablesJson) {
        ensureDirsLoaded(context);
        EndpointState st = getOrCreate(pkg, processName);
        long now = System.currentTimeMillis();
        long prevSeen = st.lastSeenMs;
        String prevTables = st.tablesJson;

        st.lastSeenMs = now;
        if (pid > 0) st.pid = pid;
        if (dataDir != null && !dataDir.isEmpty()) {
            recordDataDir(context, pkg, processName, dataDir);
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
        return ENDPOINTS.get(FridaProtocol.endpointKey(pkg, processName));
    }

    public static String resolveDataDir(Context context, String pkg, String processName) {
        ensureDirsLoaded(context);
        String safePkg = pkg == null ? "" : pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        EndpointState st = ENDPOINTS.get(FridaProtocol.endpointKey(safePkg, safeProc));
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

    /** Fast memory-only liveness check (safe on UI thread). */
    public static boolean isAliveInMemory(String pkg, String processName) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        EndpointState st = ENDPOINTS.get(FridaProtocol.endpointKey(pkg, processName));
        return st != null && st.lastSeenMs > 0 && (System.currentTimeMillis() - st.lastSeenMs) < ALIVE_WINDOW_MS;
    }

    /**
     * Full liveness check combining {@code pidof}, in-memory broadcast activity, and {@code alive.json}.
     * Call off UI thread. Never wipes in-memory liveness if {@code su} itself is unavailable.
     */
    public static boolean isAliveChecked(Context context, String pkg, String processName) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        String safeProc = FridaProtocol.normalizeProcessName(safePkg, processName);
        ensureDirsLoaded(context);

        FridaRootShell.PidofBatchResult pr = FridaRootShell.batchPidof(Collections.singletonList(safeProc));
        if (pr.suAvailable) {
            Integer runningPid = pr.runningPids.get(safeProc);
            if (runningPid == null || runningPid <= 0) {
                clearRuntimeState(safePkg, safeProc);
                return false;
            }
            EndpointState st = getOrCreate(safePkg, safeProc);
            st.pid = runningPid;
            if (isAliveInMemory(safePkg, safeProc)) return true;
            return checkAliveFile(context, safePkg, safeProc, runningPid);
        }
        // Root unavailable or timed out: preserve broadcast-proven liveness instead of falsely clearing
        return isAliveInMemory(safePkg, safeProc);
    }

    /** Batched liveness check for multiple targets in a single {@code su} call. */
    public static Map<String, Boolean> batchCheckAlive(Context context, List<FridaProtocol.Target> targets) {
        Map<String, Boolean> results = new HashMap<>();
        if (targets == null || targets.isEmpty()) return results;
        ensureDirsLoaded(context);

        List<String> procNames = new ArrayList<>(targets.size());
        for (FridaProtocol.Target t : targets) {
            if (t != null) procNames.add(t.processName);
        }
        FridaRootShell.PidofBatchResult pr = FridaRootShell.batchPidof(procNames);
        for (FridaProtocol.Target t : targets) {
            if (t == null) continue;
            String key = t.endpointKey();
            if (!pr.suAvailable) {
                results.put(key, isAliveInMemory(t.pkg, t.processName));
                continue;
            }
            Integer runningPid = pr.runningPids.get(t.processName);
            if (runningPid == null || runningPid <= 0) {
                clearRuntimeState(t.pkg, t.processName);
                results.put(key, false);
            } else {
                EndpointState st = getOrCreate(t.pkg, t.processName);
                st.pid = runningPid;
                boolean alive = isAliveInMemory(t.pkg, t.processName)
                        || checkAliveFile(context, t.pkg, t.processName, runningPid);
                results.put(key, alive);
            }
        }
        return results;
    }

    private static void clearRuntimeState(String pkg, String processName) {
        EndpointState st = ENDPOINTS.get(FridaProtocol.endpointKey(pkg, processName));
        if (st != null) {
            st.lastSeenMs = 0L;
            st.pid = 0;
        }
    }

    private static boolean checkAliveFile(Context context, String pkg, String processName, int expectedPid) {
        try {
            String path = resolveDataDir(context, pkg, processName) + "/alive.json";
            String txt = FridaRootShell.readFile(path);
            if (txt == null || txt.trim().isEmpty()) return false;
            JSONObject alive = new JSONObject(txt.trim());
            long ts = alive.optLong("ts", 0L);
            int filePid = alive.optInt("pid", 0);
            boolean pidMatches = expectedPid <= 0 || filePid <= 0 || filePid == expectedPid;
            boolean fresh = ts > 0 && (System.currentTimeMillis() - ts) < ALIVE_FILE_WINDOW_MS;
            // If PID matches the live running process, trust alive.json even across 60s refresh intervals
            boolean ok = pidMatches && (fresh || (expectedPid > 0 && filePid == expectedPid));
            if (ok) {
                EndpointState st = getOrCreate(pkg, processName);
                st.lastSeenMs = Math.max(st.lastSeenMs, ts > 0 ? ts : System.currentTimeMillis());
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
        JSONArray result = new JSONArray();
        if (ownerScriptId == null || ownerScriptId.isEmpty()) return result;
        EndpointState st = getState(context, pkg, processName);
        if (st == null || st.tablesJson == null) return result;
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
        long now = System.currentTimeMillis();
        for (EndpointState st : ENDPOINTS.values()) {
            if (st.lastSeenMs > 0 && (now - st.lastSeenMs) < ALIVE_WINDOW_MS) n++;
        }
        return n;
    }
}
