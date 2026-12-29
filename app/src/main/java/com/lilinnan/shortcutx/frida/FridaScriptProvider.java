package com.lilinnan.shortcutx.frida;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.lilinnan.shortcutx.FridaHub;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Dedicated ContentProvider for authenticated, one-time Frida script provisioning.
 *
 * <ul>
 *   <li>Completely decoupled from {@link com.lilinnan.shortcutx.ScriptDispatchProvider}
 *       (which strictly handles {@code system_server} shortcut dispatch).</li>
 *   <li>Enforces per-package rate limiting and a strict pending-download cap to prevent DoS
 *       flooding via {@code FRIDA_NEED_SCRIPT}.</li>
 *   <li>Binds each 30s one-time nonce URI to the target package's real installed {@code appId}
 *       and immediately unlinks the temp file after {@link #openFile} returns the fd.</li>
 *   <li>Records the verified {@code (pkg, processName) -> dataDir} mapping only after Binder
 *       UID authentication succeeds.</li>
 * </ul>
 */
public class FridaScriptProvider extends ContentProvider {

    public static final String AUTHORITY = FridaProtocol.FRIDA_PROVIDER_AUTHORITY;

    private static final String TAG = "ShortcutX-FridaProv";
    private static final String CACHE_DIR_NAME = "frida_scripts";
    private static final long NONCE_TTL_MS = 30_000L;
    private static final int PER_USER_RANGE = 100_000;
    private static final int MAX_PENDING_DOWNLOADS = 64;
    /** Per-package pending quota so one App can never evict another App's pending handshake. */
    private static final int MAX_PENDING_PER_PKG = 2;
    private static final int RATE_LIMIT_MAX_PER_WINDOW = 12;
    private static final long RATE_LIMIT_WINDOW_MS = 10_000L;
    public static final String CALL_REQUEST_SCRIPT = "request_script";
    /** Lightweight handshake re-bind after the ShortcutX process restarts (no script compile/disk). */
    public static final String CALL_REBIND = "rebind";

    private static final class PendingScriptDownload {
        final int allowedAppId;
        final String pkg;
        final String processName;
        final String dataDir;
        final File file;
        final Uri uri;
        final long expireAt;

        PendingScriptDownload(int allowedAppId, String pkg, String processName,
                              String dataDir, File file, Uri uri, long expireAt) {
            this.allowedAppId = allowedAppId;
            this.pkg = pkg;
            this.processName = processName;
            this.dataDir = dataDir;
            this.file = file;
            this.uri = uri;
            this.expireAt = expireAt;
        }
    }

    public static final class ProvisionResult {
        public final boolean hasScript;
        public final Uri scriptUri;
        public final int scriptSize;
        public final boolean early;
        public final String token;
        public final String moduleApk;
        public final String gadgetMeta;
        public final ArrayList<String> processes;
        public final String error;

        ProvisionResult(boolean hasScript, Uri scriptUri, int scriptSize, boolean early,
                        String token, String moduleApk, String gadgetMeta,
                        ArrayList<String> processes, String error) {
            this.hasScript = hasScript;
            this.scriptUri = scriptUri;
            this.scriptSize = scriptSize;
            this.early = early;
            this.token = token;
            this.moduleApk = moduleApk;
            this.gadgetMeta = gadgetMeta;
            this.processes = processes;
            this.error = error;
        }
    }

    private static final Map<String, PendingScriptDownload> PENDING_DOWNLOADS = new ConcurrentHashMap<>();
    /** Separate buckets: unauthenticated broadcast requests can never exhaust authenticated provider quota. */
    private static final Map<String, Deque<Long>> RATE_BUCKETS_AUTH = new ConcurrentHashMap<>();
    private static final Map<String, Deque<Long>> RATE_BUCKETS_BCAST = new ConcurrentHashMap<>();
    private static final int RATE_LIMIT_BCAST_MAX_PER_WINDOW = 3;
    private static final SecureRandom RNG = new SecureRandom();
    private static volatile String sCachedGadgetMeta;

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        sProviderContext = ctx;
        if (ctx != null) {
            try {
                FridaHub.ensureInitialized(ctx);
            } catch (Throwable t) {
                Log.e(TAG, "FridaHub init failed: " + t.getMessage());
            }
            clearAllScriptCacheFiles(ctx);
        }
        return true;
    }

    /**
     * Authenticated provider RPC used by the injected target runtime (preferred over the
     * exported broadcast handshake). Verifies the caller's real UID via Binder and returns the
     * one-time script as an unlinked {@link ParcelFileDescriptor} so no {@code grantUriPermission}
     * (and no later revoke leak) is ever required.
     */
    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (CALL_REBIND.equals(method)) {
            return handleRebindCall(extras);
        }
        if (!CALL_REQUEST_SCRIPT.equals(method)) {
            return super.call(method, arg, extras);
        }
        Bundle out = new Bundle();
        out.putBoolean("hasScript", false);
        out.putBoolean("cleanupRuntime", false);
        Context ctx = getContext();
        if (ctx == null || extras == null) {
            out.putString("error", "provider unavailable");
            return out;
        }
        final int callingUid = Binder.getCallingUid();
        final String requestedPkg = FridaProtocol.safeTrim(extras.getString("pkg"));
        if (!FridaProtocol.isValidPackageName(requestedPkg)) {
            out.putString("error", "invalid pkg");
            return out;
        }
        if (!isAuthorizedCaller(ctx, callingUid, requestedPkg)) {
            Log.w(TAG, "Rejected request_script from uid=" + callingUid + " claiming " + requestedPkg);
            out.putString("error", "unauthorized");
            return out;
        }
        final int callerUserId = callingUid / PER_USER_RANGE;
        // Run the rest under ShortcutX's own identity: system service calls (PackageManager,
        // provider/state bookkeeping) must not be checked against the calling target App's
        // restricted permissions / package visibility.
        final long ident = Binder.clearCallingIdentity();
        try {
            return handleRequestScript(ctx, extras, requestedPkg, callerUserId);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static boolean isAuthorizedCaller(Context ctx, int callingUid, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return false;
        try {
            String[] callerPkgs = ctx.getPackageManager().getPackagesForUid(callingUid);
            if (callerPkgs != null) {
                for (String p : callerPkgs) {
                    if (pkg.equals(p)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Executes {@code request_script} under ShortcutX's calling identity. */
    private Bundle handleRequestScript(Context ctx, Bundle extras, String requestedPkg, int callerUserId) {
        Bundle out = new Bundle();
        out.putBoolean("hasScript", false);
        out.putBoolean("cleanupRuntime", false);
        String processName = extras.getString("processName");
        String dataDir = extras.getString("dataDir");
        String socketPath = extras.getString("socketPath");
        IBinder targetBinder = null;
        try {
            targetBinder = extras.getBinder(FridaProtocol.BINDER_KEY_TARGET);
        } catch (Throwable ignored) {
        }
        ProvisionResult pr = provisionOneTimeScript(
                ctx, requestedPkg, processName, dataDir, socketPath, true);
        out.putString("pkg", requestedPkg);
        out.putString("process", FridaProtocol.normalizeProcessName(requestedPkg, processName));
        if (pr.processes != null && !pr.processes.isEmpty()) {
            out.putStringArrayList("processes", pr.processes);
        }
        boolean noError = pr.error == null || pr.error.isEmpty();
        if (!noError) {
            out.putString("error", pr.error);
        }
        if (!pr.hasScript || pr.scriptUri == null) {
            // Only explicitly request runtime cleanup when the host positively confirmed there are
            // no owner scripts AND no declared processes for this package on a clean response.
            boolean cleanup = noError && (pr.processes == null || pr.processes.isEmpty());
            out.putBoolean("cleanupRuntime", cleanup);
            return out;
        }
        String nonce = pr.scriptUri.getLastPathSegment();
        PendingScriptDownload entry = nonce == null ? null : PENDING_DOWNLOADS.remove(nonce);
        if (entry == null || !entry.file.isFile()) {
            out.putString("error", "script cache missing");
            return out;
        }
        try {
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(
                    entry.file, ParcelFileDescriptor.MODE_READ_ONLY);
            // Unlink immediately: the open fd keeps the content alive for the authenticated caller.
            deleteQuietly(entry.file);
            if (entry.dataDir != null && !entry.dataDir.isEmpty()) {
                FridaHub.recordEndpointDataDir(ctx, entry.pkg, entry.processName, entry.dataDir);
            }
            out.putBoolean("hasScript", true);
            out.putParcelable("scriptPfd", pfd);
            // Release our local fd shortly after Binder duplicates it to the caller.
            try {
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(() -> closeQuietlyPfd(pfd), 5000L);
            } catch (Throwable ignored) {
            }
            out.putInt("scriptSize", pr.scriptSize);
            out.putBoolean("early", pr.early);
            out.putString("token", pr.token);
            out.putString("moduleApk", pr.moduleApk);
            out.putString("gadgetMeta", pr.gadgetMeta);

            // A-1: register the target's IBinder with linkToDeath and return a per-endpoint host
            // Binder for direct bidirectional IPC + synchronous sx.callSync (no broadcast/Root).
            if (targetBinder != null) {
                String regDir = entry.dataDir != null && !entry.dataDir.isEmpty()
                        ? entry.dataDir : FridaProtocol.defaultPayloadDir(requestedPkg, entry.processName);
                IBinder hostBinder = FridaBinderChannel.createHostBinder(
                        ctx, requestedPkg, entry.processName, callerUserId, pr.token);
                FridaEndpointRegistry.registerTargetBinder(
                        ctx, requestedPkg, entry.processName, regDir,
                        targetBinder, hostBinder, callerUserId);
                out.putBinder(FridaProtocol.BINDER_KEY_HOST, hostBinder);
            }
        } catch (Throwable t) {
            releasePending(entry);
            Log.e(TAG, "open script pfd failed for " + requestedPkg, t);
            out.putString("error", String.valueOf(t.getMessage()));
        }
        return out;
    }

    /**
     * R2-3: lightweight Binder re-bind used after ShortcutX process restarts. Verifies the
     * caller UID, package name and bridge token, then registers the target IBinder and returns a
     * fresh host Binder without compiling/writing any script to disk.
     */
    private Bundle handleRebindCall(Bundle extras) {
        Bundle out = new Bundle();
        out.putBoolean("rebound", false);
        Context ctx = getContext();
        if (ctx == null || extras == null) {
            out.putString("error", "provider unavailable");
            return out;
        }
        final int callingUid = Binder.getCallingUid();
        final String pkg = FridaProtocol.safeTrim(extras.getString("pkg"));
        if (!FridaProtocol.isValidPackageName(pkg)) {
            out.putString("error", "invalid pkg");
            return out;
        }
        if (!isAuthorizedCaller(ctx, callingUid, pkg)) {
            Log.w(TAG, "Rejected rebind from uid=" + callingUid + " claiming " + pkg);
            out.putString("error", "unauthorized");
            return out;
        }
        final int callerUserId = callingUid / PER_USER_RANGE;
        final long ident = Binder.clearCallingIdentity();
        try {
            String token = extras.getString("token");
            String stored = FridaStore.getBridgeToken(ctx, pkg);
            if (stored == null || !FridaProtocol.tokenEquals(stored, token)) {
                out.putString("error", "invalid token");
                return out;
            }
            IBinder targetBinder = null;
            try {
                targetBinder = extras.getBinder(FridaProtocol.BINDER_KEY_TARGET);
            } catch (Throwable ignored) {
            }
            if (targetBinder == null) {
                out.putString("error", "missing binder");
                return out;
            }
            String processName = FridaProtocol.normalizeProcessName(pkg, extras.getString("processName"));
            String verifiedDir = verifyAppScopedPath(pkg, extras.getString("dataDir"));
            String regDir = verifiedDir != null ? verifiedDir : FridaProtocol.defaultPayloadDir(pkg, processName);
            IBinder hostBinder = FridaBinderChannel.createHostBinder(
                    ctx, pkg, processName, callerUserId, stored);
            FridaEndpointRegistry.registerTargetBinder(
                    ctx, pkg, processName, regDir, targetBinder, hostBinder, callerUserId);
            out.putBoolean("rebound", true);
            out.putString("pkg", pkg);
            out.putString("process", processName);
            out.putString("token", stored);
            out.putBinder(FridaProtocol.BINDER_KEY_HOST, hostBinder);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return out;
    }

    /**
     * Compiles {@code pkg}'s Frida payload for {@code rawProcess} and creates a single-use nonce
     * URI bound strictly to {@code pkg}'s real installed {@code appId}.
     */
    public static ProvisionResult provisionOneTimeScript(
            Context ctx,
            String pkg,
            String rawProcess,
            String rawDataDir,
            String rawSocketPath
    ) {
        return provisionOneTimeScript(ctx, pkg, rawProcess, rawDataDir, rawSocketPath, false);
    }

    public static ProvisionResult provisionOneTimeScript(
            Context ctx,
            String pkg,
            String rawProcess,
            String rawDataDir,
            String rawSocketPath,
            boolean authenticated
    ) {
        if (!FridaProtocol.isValidPackageName(pkg)) {
            return new ProvisionResult(false, null, 0, false, null, null, null, null, "invalid pkg");
        }
        String safePkg = pkg.trim();

        if (!allowProvisionRate(safePkg, authenticated)) {
            Log.w(TAG, "Rate-limited FRIDA_NEED_SCRIPT for " + safePkg);
            return new ProvisionResult(false, null, 0, false, null, null, null, null, "rate limited");
        }

        int allowedAppId = resolveInstalledAppId(ctx, safePkg);
        if (allowedAppId <= 0) {
            return new ProvisionResult(false, null, 0, false, null, null, null, null,
                    "package not installed: " + safePkg);
        }

        String safeProcess = FridaProtocol.normalizeProcessName(safePkg, rawProcess);
        String verifiedDataDir = verifyAppScopedPath(safePkg, rawDataDir);
        String verifiedSocketPath = verifyAppScopedPath(safePkg, rawSocketPath);

        pruneExpiredAndCapDownloads();

        FridaStore.BuiltPayload payload;
        try {
            payload = FridaStore.buildPayload(ctx, safePkg, safeProcess, verifiedDataDir, verifiedSocketPath);
        } catch (Throwable t) {
            Log.e(TAG, "buildPayload failed for " + safePkg + " (" + safeProcess + ")", t);
            return new ProvisionResult(false, null, 0, false, null, null, null, null,
                    String.valueOf(t.getMessage()));
        }

        if (payload == null) {
            return new ProvisionResult(false, null, 0, false, null, null, null, null, null);
        }

        ArrayList<String> procs = payload.declaredProcesses.isEmpty()
                ? null : new ArrayList<>(payload.declaredProcesses);

        if (payload.fullScript == null || payload.fullScript.isEmpty()) {
            return new ProvisionResult(false, null, 0, false, null, null, null, procs, null);
        }

        try {
            String nonce = newNonce();
            File dir = new File(ctx.getCacheDir(), CACHE_DIR_NAME);
            if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            File outFile = new File(dir, nonce + ".js");
            File tmp = new File(dir, nonce + ".js." + android.os.Process.myPid()
                    + "." + System.nanoTime() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(payload.fullScript.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            if (!tmp.renameTo(outFile)) {
                // POSIX rename(2) atomically replaces existing targets; never delete-then-rename.
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IllegalStateException("无法写入脚本缓存文件");
            }

            Uri scriptUri = Uri.parse("content://" + AUTHORITY + "/frida_script/" + nonce);
            PendingScriptDownload pending = new PendingScriptDownload(
                    allowedAppId, safePkg, safeProcess, verifiedDataDir,
                    outFile, scriptUri, System.currentTimeMillis() + NONCE_TTL_MS);
            evictOldestForPackage(safePkg);
            PENDING_DOWNLOADS.put(nonce, pending);

            return new ProvisionResult(
                    true,
                    scriptUri,
                    payload.fullScript.length(),
                    payload.early,
                    FridaStore.getBridgeToken(ctx, safePkg),
                    ctx.getApplicationInfo().sourceDir,
                    getGadgetMeta(ctx),
                    procs,
                    null
            );
        } catch (Throwable t) {
            Log.e(TAG, "Failed writing one-time Frida script for " + safePkg, t);
            return new ProvisionResult(false, null, 0, false, null, null, null, procs,
                    String.valueOf(t.getMessage()));
        }
    }

    private static boolean allowProvisionRate(String pkg, boolean authenticated) {
        long now = System.currentTimeMillis();
        Map<String, Deque<Long>> buckets = authenticated ? RATE_BUCKETS_AUTH : RATE_BUCKETS_BCAST;
        int max = authenticated ? RATE_LIMIT_MAX_PER_WINDOW : RATE_LIMIT_BCAST_MAX_PER_WINDOW;
        Deque<Long> bucket = buckets.computeIfAbsent(pkg, k -> new ArrayDeque<>());
        synchronized (bucket) {
            while (!bucket.isEmpty() && (now - bucket.peekFirst()) > RATE_LIMIT_WINDOW_MS) {
                bucket.pollFirst();
            }
            if (bucket.size() >= max) {
                return false;
            }
            bucket.addLast(now);
            return true;
        }
    }

    private static int resolveInstalledAppId(Context ctx, String pkg) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            if (ai != null && ai.uid > 0) {
                return ai.uid % PER_USER_RANGE;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static String verifyAppScopedPath(String pkg, String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) return null;
        String d = rawPath.trim();
        while (d.endsWith("/") && d.length() > 1) d = d.substring(0, d.length() - 1);
        if (!d.startsWith("/") || d.contains("..") || d.contains("\n") || d.contains("\r")) return null;
        if (!d.contains("/" + pkg + "/")) return null;
        return d;
    }

    private static String getGadgetMeta(Context ctx) {
        String cached = sCachedGadgetMeta;
        if (cached != null) return cached;
        try (ZipFile zip = new ZipFile(ctx.getApplicationInfo().sourceDir)) {
            ZipEntry e = zip.getEntry(FridaRuntime.GADGET_APK_ENTRY);
            if (e != null) {
                cached = e.getSize() + ":" + e.getCrc();
                sCachedGadgetMeta = cached;
                return cached;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** Drops the oldest pending entry that belongs to {@code pkg} (per-package quota). */
    private static void evictOldestForPackage(String pkg) {
        while (true) {
            int count = 0;
            String oldestKey = null;
            long oldestExpire = Long.MAX_VALUE;
            for (Map.Entry<String, PendingScriptDownload> e : PENDING_DOWNLOADS.entrySet()) {
                if (!pkg.equals(e.getValue().pkg)) continue;
                count++;
                if (e.getValue().expireAt < oldestExpire) {
                    oldestExpire = e.getValue().expireAt;
                    oldestKey = e.getKey();
                }
            }
            if (count < MAX_PENDING_PER_PKG || oldestKey == null) break;
            PendingScriptDownload evicted = PENDING_DOWNLOADS.remove(oldestKey);
            if (evicted != null) releasePending(evicted);
        }
    }

    private static void pruneExpiredAndCapDownloads() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PendingScriptDownload>> it = PENDING_DOWNLOADS.entrySet().iterator();
        while (it.hasNext()) {
            PendingScriptDownload item = it.next().getValue();
            if (now > item.expireAt || item.file == null || !item.file.exists()) {
                it.remove();
                releasePending(item);
            }
        }
        // Hard cap to prevent unbounded disk/memory growth under broadcast spam
        while (PENDING_DOWNLOADS.size() >= MAX_PENDING_DOWNLOADS) {
            String oldestKey = null;
            long oldestExpire = Long.MAX_VALUE;
            for (Map.Entry<String, PendingScriptDownload> e : PENDING_DOWNLOADS.entrySet()) {
                if (e.getValue().expireAt < oldestExpire) {
                    oldestExpire = e.getValue().expireAt;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) break;
            PendingScriptDownload evicted = PENDING_DOWNLOADS.remove(oldestKey);
            if (evicted != null) releasePending(evicted);
        }
    }

    private static void releasePending(PendingScriptDownload item) {
        if (item == null) return;
        deleteQuietly(item.file);
        if (item.uri != null && item.pkg != null) {
            try {
                Context ctx = sProviderContext;
                if (ctx != null) {
                    ctx.revokeUriPermission(item.pkg, item.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static void closeQuietlyPfd(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }

    /** Sets when the provider is created so static helpers can revoke URI grants. */
    private static volatile Context sProviderContext;

    /** Clears pending downloads for only the given packages (used when deleting one script). */
    public static void clearScriptCacheForPackages(Context context, Set<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) return;
        Iterator<Map.Entry<String, PendingScriptDownload>> it = PENDING_DOWNLOADS.entrySet().iterator();
        while (it.hasNext()) {
            PendingScriptDownload item = it.next().getValue();
            if (pkgs.contains(item.pkg)) {
                it.remove();
                releasePending(item);
            }
        }
    }

    public static void clearAllScriptCacheFiles(Context context) {
        if (context == null) return;
        for (PendingScriptDownload item : PENDING_DOWNLOADS.values()) {
            releasePending(item);
        }
        PENDING_DOWNLOADS.clear();
        File dir = new File(context.getCacheDir(), CACHE_DIR_NAME);
        if (!dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) deleteQuietly(f);
            }
        }
    }

    private static String newNonce() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context ctx = getContext();
        if (uri == null || ctx == null) {
            throw new FileNotFoundException("null uri");
        }
        String path = uri.getPath();
        if (path != null && path.startsWith("/frida_script/")) {
            String nonce = path.substring("/frida_script/".length()).trim();
            if (!nonce.matches("^[a-f0-9]{32}$")) {
                throw new FileNotFoundException("invalid script nonce");
            }
            PendingScriptDownload entry = PENDING_DOWNLOADS.remove(nonce);
            if (entry == null) {
                throw new FileNotFoundException("script nonce expired or already consumed");
            }
            int callingUid = Binder.getCallingUid();
            int callingAppId = callingUid % PER_USER_RANGE;
            if (callingAppId != entry.allowedAppId || System.currentTimeMillis() > entry.expireAt) {
                releasePending(entry);
                Log.w(TAG, "Rejected unauthorized script openFile uid=" + callingUid
                        + " expectedAppId=" + entry.allowedAppId + " pkg=" + entry.pkg);
                throw new SecurityException("Unauthorized script access");
            }
            if (!entry.file.exists() || !entry.file.isFile()) {
                releasePending(entry);
                throw new FileNotFoundException("script file missing");
            }
            // Run state bookkeeping and grant revocation under ShortcutX's own identity:
            // openFile runs on a Binder thread whose calling UID is the target App, and AMS may
            // reject revokeUriPermission issued under that identity (SecurityException).
            final long ident = Binder.clearCallingIdentity();
            try {
                // Record verified (pkg, processName) -> dataDir only after Binder UID authenticates the real App
                if (entry.dataDir != null && !entry.dataDir.isEmpty()) {
                    FridaHub.recordEndpointDataDir(ctx, entry.pkg, entry.processName, entry.dataDir);
                }
                ParcelFileDescriptor pfd = ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY);
                // Immediately unlink so zero plaintext tokens/scripts remain on ShortcutX cache disk.
                deleteQuietly(entry.file);
                // Revoke the one-time URI grant immediately so AMS permission records never accumulate.
                try {
                    ctx.revokeUriPermission(entry.pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
                return pfd;
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        }
        throw new FileNotFoundException("unsupported uri: " + uri);
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
