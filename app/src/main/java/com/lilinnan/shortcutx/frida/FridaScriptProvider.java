package com.lilinnan.shortcutx.frida;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.lilinnan.shortcutx.FridaHub;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Authenticated {@link ContentProvider} serving exclusively as the Binder handshake &amp; rebind
 * control plane for injected target Apps:
 *
 * <ul>
 *   <li>{@link FridaProtocol#CALL_HANDSHAKE}: verifies kernel {@link Binder#getCallingUid()},
 *       registers the target's {@code targetBinder} with {@code linkToDeath}, returns a
 *       UID-pinned {@code hostBinder} plus the dynamic owner script bundle in memory (inline or
 *       ephemeral PFD pipe — zero ShortcutX cache files, zero URI grants, zero 286KB static
 *       runtime transfer).</li>
 *   <li>{@link FridaProtocol#CALL_REBIND}: lightweight Binder re-establishment after ShortcutX
 *       restarts (kernel UID + {@code bridgeToken} check only).</li>
 * </ul>
 */
public class FridaScriptProvider extends ContentProvider {

    public static final String AUTHORITY = FridaProtocol.FRIDA_PROVIDER_AUTHORITY;

    private static final String TAG = "ShortcutX-FridaProv";
    private static final int PER_USER_RANGE = 100_000;
    private static final int RATE_LIMIT_MAX_PER_WINDOW = 16;
    private static final long RATE_LIMIT_WINDOW_MS = 10_000L;

    private static final Map<String, Deque<Long>> RATE_BUCKETS = new ConcurrentHashMap<>();
    private static volatile String sCachedGadgetMeta;
    private static volatile String sCachedRuntimeMeta;

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            try {
                FridaHub.ensureInitialized(ctx);
            } catch (Throwable t) {
                Log.e(TAG, "FridaHub init failed: " + t.getMessage());
            }
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!FridaProtocol.CALL_REBIND.equals(method) && !FridaProtocol.CALL_HANDSHAKE.equals(method)) {
            return super.call(method, arg, extras);
        }
        return dispatchAuthenticatedCall(getContext(), method, extras);
    }

    private static Bundle dispatchAuthenticatedCall(Context ctx, String method, Bundle extras) {
        if (FridaProtocol.CALL_REBIND.equals(method)) {
            return handleRebindCall(ctx, extras);
        }
        Bundle out = new Bundle();
        out.putBoolean("hasScript", false);
        out.putBoolean("cleanupRuntime", false);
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
            Log.w(TAG, "Rejected handshake from uid=" + callingUid + " claiming " + requestedPkg);
            out.putString("error", "unauthorized");
            return out;
        }
        final int callerUserId = callingUid / PER_USER_RANGE;
        final long ident = Binder.clearCallingIdentity();
        try {
            return handleHandshake(ctx, extras, requestedPkg, callerUserId, callingUid);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static Bundle handleHandshake(Context ctx, Bundle extras, String requestedPkg,
                                          int callerUserId, int callingUid) {
        Bundle out = new Bundle();
        out.putBoolean("hasScript", false);
        out.putBoolean("cleanupRuntime", false);

        if (!allowRate(requestedPkg)) {
            Log.w(TAG, "Rate-limited handshake for " + requestedPkg);
            out.putString("error", "rate limited");
            return out;
        }

        String safeProcess = FridaProtocol.normalizeProcessName(requestedPkg, extras.getString("processName"));
        String verifiedDir = verifyAppScopedPath(requestedPkg, extras.getString("dataDir"));
        IBinder targetBinder = null;
        try {
            targetBinder = extras.getBinder(FridaProtocol.BINDER_KEY_TARGET);
        } catch (Throwable ignored) {
        }

        FridaStore.HandshakePayload hp;
        try {
            hp = FridaStore.buildHandshakePayload(ctx, requestedPkg, safeProcess);
        } catch (Throwable t) {
            Log.e(TAG, "buildHandshakePayload failed for " + requestedPkg + " (" + safeProcess + ")", t);
            out.putString("error", String.valueOf(t.getMessage()));
            return out;
        }

        out.putString("pkg", requestedPkg);
        out.putString("process", safeProcess);
        if (hp == null) {
            out.putBoolean("early", false);
            out.putBoolean("cleanupRuntime", true);
            return out;
        }

        if (!hp.declaredProcesses.isEmpty()) {
            out.putStringArrayList("processes", new ArrayList<>(hp.declaredProcesses));
        }
        out.putBoolean("early", hp.early);

        if (hp.ownerCount <= 0 || hp.ownersJson == null || hp.ownersJson.isEmpty()) {
            boolean cleanup = hp.declaredProcesses.isEmpty();
            out.putBoolean("cleanupRuntime", cleanup);
            return out;
        }

        if (verifiedDir != null && !verifiedDir.isEmpty()) {
            FridaHub.recordEndpointDataDir(ctx, requestedPkg, safeProcess, verifiedDir);
        }

        String bridgeToken = FridaStore.ensureBridgeToken(ctx, requestedPkg);
        out.putBoolean("hasScript", true);
        out.putString("token", bridgeToken);
        out.putString("moduleApk", ctx.getApplicationInfo().sourceDir);
        out.putString("gadgetMeta", getGadgetMeta(ctx));
        out.putString("runtimeMeta", getRuntimeMeta(ctx));

        if (hp.ownersJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT) {
            try {
                final ParcelFileDescriptor pfd = FridaBinderChannel.createReadPipe(
                        hp.ownersJson.getBytes(StandardCharsets.UTF_8));
                out.putParcelable("ownersPfd", pfd);
                try {
                    new Handler(Looper.getMainLooper()).postDelayed(() -> closeQuietlyPfd(pfd), 5000L);
                } catch (Throwable ignored) {
                }
            } catch (Throwable t) {
                Log.e(TAG, "create ownersPfd failed for " + requestedPkg, t);
                out.putBoolean("hasScript", false);
                out.putString("error", String.valueOf(t.getMessage()));
                return out;
            }
        } else {
            out.putString("ownersJson", hp.ownersJson);
        }

        if (targetBinder != null) {
            String regDir = (verifiedDir != null && !verifiedDir.isEmpty())
                    ? verifiedDir : FridaProtocol.defaultPayloadDir(requestedPkg, safeProcess);
            IBinder hostBinder = FridaBinderChannel.createHostBinder(
                    ctx, requestedPkg, safeProcess, callerUserId, callingUid);
            FridaEndpointRegistry.registerTargetBinder(
                    ctx, requestedPkg, safeProcess, regDir,
                    targetBinder, hostBinder, callerUserId, false);
            out.putBinder(FridaProtocol.BINDER_KEY_HOST, hostBinder);
        }
        return out;
    }

    private static Bundle handleRebindCall(Context ctx, Bundle extras) {
        Bundle out = new Bundle();
        out.putBoolean("rebound", false);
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
            String regDir = verifiedDir != null
                    ? verifiedDir : FridaProtocol.defaultPayloadDir(pkg, processName);
            IBinder hostBinder = FridaBinderChannel.createHostBinder(
                    ctx, pkg, processName, callerUserId, callingUid);
            FridaEndpointRegistry.registerTargetBinder(
                    ctx, pkg, processName, regDir, targetBinder, hostBinder, callerUserId, true);
            out.putBoolean("rebound", true);
            out.putString("pkg", pkg);
            out.putString("process", processName);
            out.putBinder(FridaProtocol.BINDER_KEY_HOST, hostBinder);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return out;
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

    private static boolean allowRate(String pkg) {
        long now = System.currentTimeMillis();
        Deque<Long> bucket = RATE_BUCKETS.computeIfAbsent(pkg, k -> new ArrayDeque<>());
        synchronized (bucket) {
            while (!bucket.isEmpty() && (now - bucket.peekFirst()) > RATE_LIMIT_WINDOW_MS) {
                bucket.pollFirst();
            }
            if (bucket.size() >= RATE_LIMIT_MAX_PER_WINDOW) return false;
            bucket.addLast(now);
            return true;
        }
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
            ZipEntry e = zip.getEntry(FridaProtocol.GADGET_APK_ENTRY);
            if (e != null) {
                cached = e.getSize() + ":" + e.getCrc();
                sCachedGadgetMeta = cached;
                return cached;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String getRuntimeMeta(Context ctx) {
        String cached = sCachedRuntimeMeta;
        if (cached != null) return cached;
        try (ZipFile zip = new ZipFile(ctx.getApplicationInfo().sourceDir)) {
            ZipEntry jb = zip.getEntry(FridaProtocol.APK_ASSET_JAVA_BRIDGE_ENTRY);
            ZipEntry br = zip.getEntry(FridaProtocol.APK_ASSET_BRIDGE_ENTRY);
            if (jb != null && br != null) {
                cached = jb.getSize() + ":" + jb.getCrc() + "|" + br.getSize() + ":" + br.getCrc();
                sCachedRuntimeMeta = cached;
                return cached;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void closeQuietlyPfd(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
