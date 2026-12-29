package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.frida.FridaRuntime;
import com.lilinnan.shortcutx.frida.FridaScriptBuilder;
import com.lilinnan.shortcutx.frida.FridaStore;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Authenticated cross-process IPC gateway for ShortcutX:
 * <ul>
 *   <li>{@link #METHOD_RUN_SCRIPT}: strictly accepts calls from {@code system_server} (UID 1000)
 *       or ShortcutX itself, handing execution off to {@link ScriptRunnerService}.</li>
 *   <li>{@link #provisionOneTimeScript}: compiles a target App's Frida payload and issues a
 *       single-use, appId-bound, 30-second nonce URI (used by {@link FridaScriptReceiver} with
 *       {@code FLAG_GRANT_READ_URI_PERMISSION} so Android 11+ Package Visibility never blocks
 *       third-party Apps, while third-party Apps can never read another package's script/tokens).</li>
 *   <li>{@link #openFile}: verifies caller {@code appId} matches the target package's real
 *       {@code appId} (multi-user / HyperOS Dual Apps safe), records verified {@code dataDir},
 *       opens the fd, and immediately unlinks the file from disk.</li>
 * </ul>
 */
public class ScriptDispatchProvider extends ContentProvider {

    public static final String AUTHORITY = "com.lilinnan.shortcutx.provider";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);
    public static final String METHOD_RUN_SCRIPT = "run_script";
    public static final String METHOD_FETCH_FRIDA_SCRIPT = "fetch_frida_script";
    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";
    public static final String EXTRA_SCREEN_LOCKED = "is_screen_locked";
    public static final String EXTRA_FOREGROUND_APP = "foreground_app";
    public static final String EXTRA_DATA_DIR = "data_dir";
    public static final String EXTRA_PROCESS_NAME = "process_name";

    private static final String TAG = "ShortcutX-Dispatch";
    private static final String CACHE_DIR_NAME = "frida_scripts";
    private static final long NONCE_TTL_MS = 30_000L;
    private static final int PER_USER_RANGE = 100_000;

    private static final class PendingScriptDownload {
        final int allowedAppId;
        final String pkg;
        final String dataDir;
        final File file;
        final long expireAt;

        PendingScriptDownload(int allowedAppId, String pkg, String dataDir, File file, long expireAt) {
            this.allowedAppId = allowedAppId;
            this.pkg = pkg;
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
    private static final SecureRandom RNG = new SecureRandom();
    private static volatile String sCachedGadgetMeta;

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            try {
                FridaHub.ensureReceiver(ctx);
            } catch (Throwable t) {
                Log.e(TAG, "FridaHub receiver init failed: " + t.getMessage());
            }
            clearAllScriptCacheFiles(ctx);
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (ctx == null || method == null) return null;

        if (METHOD_FETCH_FRIDA_SCRIPT.equals(method)) {
            return handleFetchFridaScript(ctx, extras);
        }

        if (!METHOD_RUN_SCRIPT.equals(method)) {
            return null;
        }

        int callingUid = Binder.getCallingUid();
        if (callingUid != Process.SYSTEM_UID && callingUid != Process.myUid()) {
            Log.w(TAG, "Rejected unauthorized run_script call from uid=" + callingUid);
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }

        String triggerAction = extras != null ? extras.getString(EXTRA_TRIGGER_ACTION, "") : "";
        boolean isScreenLocked = extras != null && extras.getBoolean(EXTRA_SCREEN_LOCKED, false);
        String passedFg = extras != null ? extras.getString(EXTRA_FOREGROUND_APP, "") : "";
        String requestedId = arg == null ? "" : arg;

        ScriptStore.markHookActive(ctx);
        Log.i(TAG, "Dispatch -> ScriptRunnerService: trigger=" + triggerAction + ", fn=" + requestedId);

        Intent svc = new Intent(ctx, ScriptRunnerService.class);
        svc.putExtra(ScriptRunnerService.EXTRA_TRIGGER_ACTION, triggerAction);
        svc.putExtra(ScriptRunnerService.EXTRA_REQUESTED_ID, requestedId);
        svc.putExtra(ScriptRunnerService.EXTRA_SCREEN_LOCKED, isScreenLocked);
        svc.putExtra(ScriptRunnerService.EXTRA_FG_APP, passedFg);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start ScriptRunnerService: " + t.getMessage(), t);
        }

        Bundle result = new Bundle();
        result.putBoolean("ok", true);
        return result;
    }

    private Bundle handleFetchFridaScript(Context ctx, Bundle extras) {
        final int callingUid = Binder.getCallingUid();
        final String callerPkg = resolveVerifiedCallerPackage(ctx, callingUid);
        Bundle reply = new Bundle();
        if (callerPkg == null || callerPkg.isEmpty()
                || FridaScriptBuilder.SHORTCUTX_PACKAGE.equals(callerPkg)) {
            reply.putBoolean("hasScript", false);
            reply.putString("error", "unverified caller uid=" + callingUid);
            return reply;
        }
        String rawDataDir = extras != null ? extras.getString(EXTRA_DATA_DIR, "") : "";
        String rawProcess = extras != null ? extras.getString(EXTRA_PROCESS_NAME, callerPkg) : callerPkg;
        ProvisionResult pr = provisionOneTimeScript(ctx, callerPkg, rawProcess, rawDataDir);
        if (pr.processes != null && !pr.processes.isEmpty()) {
            reply.putStringArrayList("processes", pr.processes);
        }
        if (pr.error != null) reply.putString("error", pr.error);
        reply.putBoolean("hasScript", pr.hasScript);
        if (pr.hasScript && pr.scriptUri != null) {
            reply.putString("pkg", callerPkg);
            reply.putString("scriptUri", pr.scriptUri.toString());
            reply.putInt("scriptSize", pr.scriptSize);
            reply.putBoolean("early", pr.early);
            reply.putString("token", pr.token);
            reply.putString("moduleApk", pr.moduleApk);
            reply.putString("gadgetMeta", pr.gadgetMeta);
        }
        return reply;
    }

    /**
     * Compiles {@code pkg}'s Frida payload and creates a single-use nonce URI bound strictly to
     * {@code pkg}'s real installed {@code appId}. Only the genuine {@code pkg} process can open
     * the returned URI via {@link #openFile}.
     */
    public static ProvisionResult provisionOneTimeScript(
            Context ctx,
            String pkg,
            String rawProcess,
            String rawDataDir
    ) {
        if (pkg == null || pkg.trim().isEmpty() || FridaScriptBuilder.SHORTCUTX_PACKAGE.equals(pkg.trim())) {
            return new ProvisionResult(false, null, 0, false, null, null, null, null, "invalid pkg");
        }
        String safePkg = pkg.trim();
        int allowedAppId = resolveInstalledAppId(ctx, safePkg);
        if (allowedAppId <= 0) {
            return new ProvisionResult(false, null, 0, false, null, null, null, null, "package not installed: " + safePkg);
        }

        String safeProcess = sanitizeProcessName(safePkg, rawProcess);
        String verifiedDataDir = verifyDataDir(safePkg, rawDataDir);

        pruneExpiredDownloads();

        FridaStore.BuiltPayload payload;
        try {
            payload = FridaStore.buildPayload(ctx, safePkg, safeProcess, verifiedDataDir);
        } catch (Throwable t) {
            Log.e(TAG, "buildPayload failed for " + safePkg + " (" + safeProcess + ")", t);
            return new ProvisionResult(false, null, 0, false, null, null, null, null, String.valueOf(t.getMessage()));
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
                    allowedAppId, safePkg, verifiedDataDir, outFile, System.currentTimeMillis() + NONCE_TTL_MS));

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
            return new ProvisionResult(false, null, 0, false, null, null, null, procs, String.valueOf(t.getMessage()));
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

    private String resolveVerifiedCallerPackage(Context ctx, int callingUid) {
        String[] pkgs = null;
        try {
            pkgs = ctx.getPackageManager().getPackagesForUid(callingUid);
        } catch (Throwable ignored) {
        }
        String cp = null;
        try {
            cp = getCallingPackage();
        } catch (Throwable ignored) {
        }
        if (cp != null && !cp.isEmpty() && pkgs != null) {
            for (String p : pkgs) {
                if (cp.equals(p)) return cp;
            }
            return null;
        }
        if (pkgs != null && pkgs.length == 1) {
            return pkgs[0];
        }
        return null;
    }

    private static String sanitizeProcessName(String pkg, String rawProcess) {
        if (rawProcess == null || rawProcess.trim().isEmpty()) return pkg;
        String p = rawProcess.trim();
        if (p.equals(pkg) || p.startsWith(pkg + ":")) return p;
        return pkg;
    }

    private static String verifyDataDir(String pkg, String rawDataDir) {
        if (rawDataDir == null || rawDataDir.trim().isEmpty()) return null;
        String d = rawDataDir.trim();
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

    private static void pruneExpiredDownloads() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PendingScriptDownload>> it = PENDING_DOWNLOADS.entrySet().iterator();
        while (it.hasNext()) {
            PendingScriptDownload item = it.next().getValue();
            if (now > item.expireAt) {
                it.remove();
                if (item.file != null && item.file.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    item.file.delete();
                }
            }
        }
    }

    public static void clearAllScriptCacheFiles(Context context) {
        if (context == null) return;
        File dir = new File(context.getCacheDir(), CACHE_DIR_NAME);
        if (!dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) //noinspection ResultOfMethodCallIgnored
                    f.delete();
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

    static boolean matchesForeground(String fgRaw, String ruleKey) {
        if (fgRaw.contains(ruleKey)) return true;
        int slash = ruleKey.indexOf('/');
        if (slash > 0 && slash + 1 < ruleKey.length() && ruleKey.charAt(slash + 1) == '.') {
            String pkg = ruleKey.substring(0, slash);
            String full = pkg + "/" + pkg + ruleKey.substring(slash + 1);
            if (fgRaw.contains(full)) return true;
        }
        return false;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri == null || getContext() == null) {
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
                if (entry.file != null && entry.file.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    entry.file.delete();
                }
                Log.w(TAG, "Rejected unauthorized script openFile uid=" + callingUid
                        + " expectedAppId=" + entry.allowedAppId + " pkg=" + entry.pkg);
                throw new SecurityException("Unauthorized script access");
            }
            if (!entry.file.exists() || !entry.file.isFile()) {
                throw new FileNotFoundException("script file missing");
            }
            // Only record dataDir after Binder UID authenticates the genuine target App
            if (entry.dataDir != null && !entry.dataDir.isEmpty()) {
                FridaHub.recordPackageDataDir(entry.pkg, entry.dataDir);
            }
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY);
            // Unlink immediately after opening fd so zero plaintext tokens/scripts remain on disk.
            //noinspection ResultOfMethodCallIgnored
            entry.file.delete();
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
