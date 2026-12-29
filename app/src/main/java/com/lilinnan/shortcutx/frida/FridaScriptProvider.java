package com.lilinnan.shortcutx.frida;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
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
    private static final int RATE_LIMIT_MAX_PER_WINDOW = 12;
    private static final long RATE_LIMIT_WINDOW_MS = 10_000L;

    private static final class PendingScriptDownload {
        final int allowedAppId;
        final String pkg;
        final String processName;
        final String dataDir;
        final File file;
        final long expireAt;

        PendingScriptDownload(int allowedAppId, String pkg, String processName,
                              String dataDir, File file, long expireAt) {
            this.allowedAppId = allowedAppId;
            this.pkg = pkg;
            this.processName = processName;
            this.dataDir = dataDir;
            this.file = file;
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
    private static final Map<String, Deque<Long>> RATE_BUCKETS = new ConcurrentHashMap<>();
    private static final SecureRandom RNG = new SecureRandom();
    private static volatile String sCachedGadgetMeta;

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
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
        if (!FridaProtocol.isValidPackageName(pkg)) {
            return new ProvisionResult(false, null, 0, false, null, null, null, null, "invalid pkg");
        }
        String safePkg = pkg.trim();

        if (!allowProvisionRate(safePkg)) {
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
            File tmp = new File(dir, nonce + ".js.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(payload.fullScript.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            if (!tmp.renameTo(outFile)) {
                if (outFile.exists()) //noinspection ResultOfMethodCallIgnored
                    outFile.delete();
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(outFile);
            }

            PENDING_DOWNLOADS.put(nonce, new PendingScriptDownload(
                    allowedAppId, safePkg, safeProcess, verifiedDataDir,
                    outFile, System.currentTimeMillis() + NONCE_TTL_MS));

            Uri scriptUri = Uri.parse("content://" + AUTHORITY + "/frida_script/" + nonce);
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

    private static boolean allowProvisionRate(String pkg) {
        long now = System.currentTimeMillis();
        Deque<Long> bucket = RATE_BUCKETS.computeIfAbsent(pkg, k -> new ArrayDeque<>());
        synchronized (bucket) {
            while (!bucket.isEmpty() && (now - bucket.peekFirst()) > RATE_LIMIT_WINDOW_MS) {
                bucket.pollFirst();
            }
            if (bucket.size() >= RATE_LIMIT_MAX_PER_WINDOW) {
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

    private static void pruneExpiredAndCapDownloads() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PendingScriptDownload>> it = PENDING_DOWNLOADS.entrySet().iterator();
        while (it.hasNext()) {
            PendingScriptDownload item = it.next().getValue();
            if (now > item.expireAt) {
                it.remove();
                deleteQuietly(item.file);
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
            if (evicted != null) deleteQuietly(evicted.file);
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    public static void clearAllScriptCacheFiles(Context context) {
        if (context == null) return;
        for (PendingScriptDownload item : PENDING_DOWNLOADS.values()) {
            deleteQuietly(item.file);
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
                deleteQuietly(entry.file);
                Log.w(TAG, "Rejected unauthorized script openFile uid=" + callingUid
                        + " expectedAppId=" + entry.allowedAppId + " pkg=" + entry.pkg);
                throw new SecurityException("Unauthorized script access");
            }
            if (!entry.file.exists() || !entry.file.isFile()) {
                throw new FileNotFoundException("script file missing");
            }
            // Record verified (pkg, processName) -> dataDir only after Binder UID authenticates the real App
            if (entry.dataDir != null && !entry.dataDir.isEmpty()) {
                FridaHub.recordEndpointDataDir(ctx, entry.pkg, entry.processName, entry.dataDir);
            }
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY);
            // Immediately unlink so zero plaintext tokens/scripts remain on ShortcutX cache disk.
            deleteQuietly(entry.file);
            return pfd;
        }
        throw new FileNotFoundException("unsupported uri: " + uri);
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
