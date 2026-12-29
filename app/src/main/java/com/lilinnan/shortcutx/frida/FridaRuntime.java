package com.lilinnan.shortcutx.frida;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.system.Os;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Runs INSIDE a target App process (injected by LSPosed when the package is in ShortcutX's scope).
 *
 * <p>Refactored runtime architecture:</p>
 * <ol>
 *   <li>Verifies process-level 64-bit ABI ({@link Process#is64Bit()}), preventing crashes in 32-bit
 *       processes on 64-bit devices.</li>
 *   <li>Immediately unhooks {@code attachBaseContext} / {@code onCreate} once triggered so zero
 *       hook overhead remains on subsequent Activity/Service instantiations.</li>
 *   <li>Requests a one-time, appId-bound script URI from {@link FridaScriptProvider}, validating
 *       URI scheme &amp; authority and preferring the authentic {@code modulePath} from
 *       {@code IXposedHookZygoteInit}.</li>
 *   <li>Hard-links {@code libfrida-gadget.so} from {@code rootDir} into child-process dirs (0 extra
 *       disk space, falling back to extraction if hard-linking is disallowed).</li>
 *   <li>Maintains a full-duplex length-prefixed JSON Unix Domain Socket ({@code s.sock}) between
 *       compiled Java and {@code frida_bridge.js}: zero disk I/O for forward/reverse async IPC,
 *       strict per-process broadcast filtering, automatic deletion of {@code .script.so} on first
 *       {@code hello} frame, and safe {@code sun_path} length fallback.</li>
 * </ol>
 *
 * <p>This class must remain self-contained (no references to ShortcutX host-only classes).</p>
 */
public final class FridaRuntime {

    private static final String TAG = "[ShortcutX-Frida] ";

    /** Entry inside the ShortcutX APK holding the arm64 Frida Gadget runtime. */
    public static final String GADGET_APK_ENTRY = "lib/arm64-v8a/libfrida-gadget.so";
    private static final String LIB_BASE = "libfrida-gadget";
    private static final String DATA_DIR = FridaProtocol.DATA_DIR_NAME;
    private static final String EARLY_MARKER = FridaProtocol.EARLY_MARKER;
    private static final String PROCESSES_MARKER = FridaProtocol.PROCESSES_MARKER;
    private static final String GADGET_META_FILE = LIB_BASE + ".so.meta";
    private static final long FETCH_TIMEOUT_MS = 3500L;
    /** Delays between handshake retries when ShortcutX is cold-starting / unreachable. */
    private static final long[] FETCH_RETRY_DELAYS_MS = {1500L, 3000L};
    private static final long READY_TIMEOUT_MS = 1800L;
    /** Extended wait for the first run where the 40MB gadget still needs extraction. */
    private static final long READY_TIMEOUT_COLD_MS = 5000L;
    private static final long MAX_BRIDGE_LOG_BYTES = 512 * 1024;
    private static final long FALLBACK_INBOX_CHECK_MS = 1500L;
    private static final int MAX_OUTBOUND_FRAMES = 512;

    private static volatile String sModulePath;
    private static final AtomicBoolean sStarted = new AtomicBoolean(false);
    /** A-1: single target-side Binder exported to the host during handshake. */
    private static final TargetBinder sTargetBinder = new TargetBinder();
    /** Active SocketBridge in this process (routes host Binder frames to JS). */
    private static volatile SocketBridge sActiveBridge;
    /** R2-11: bounded daemon pool for PFD pipe read/write tasks (no unbounded raw threads). */
    private static final java.util.concurrent.ThreadPoolExecutor PFD_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    2, 4, 30L, TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64),
                    r -> {
                        Thread t = new Thread(r, "shortcutx-frida-pfd");
                        t.setDaemon(true);
                        return t;
                    });
    static {
        PFD_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private static void executePfd(Runnable task) {
        try {
            PFD_EXECUTOR.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ree) {
            Thread t = new Thread(task, "shortcutx-frida-pfd-fallback");
            t.setDaemon(true);
            t.start();
        }
    }

    private FridaRuntime() {
    }

    /** Called from {@code MainHook.initZygote} to capture the authentic ShortcutX APK path. */
    public static void setModulePath(String path) {
        if (path != null && !path.isEmpty()) {
            sModulePath = path;
        }
    }

    public static void onPackageLoaded(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            if (lpparam == null) return;
            final String pkg = lpparam.packageName;
            if (pkg == null || "android".equals(pkg) || FridaProtocol.SHORTCUTX_PACKAGE.equals(pkg)) {
                return;
            }
            // Check CURRENT process bitness (not device primary ABI!)
            if (!Process.is64Bit()) {
                return;
            }

            final String processName = FridaProtocol.normalizeProcessName(pkg, lpparam.processName);
            final boolean isMainProcess = pkg.equals(processName);
            if (!isMainProcess && !lpparam.isFirstApplication && !processName.startsWith(pkg + ":")) {
                return;
            }

            String appClassName = (lpparam.appInfo != null && lpparam.appInfo.className != null
                    && !lpparam.appInfo.className.isEmpty())
                    ? lpparam.appInfo.className : "android.app.Application";
            Class<?> appClass = XposedHelpers.findClassIfExists(appClassName, lpparam.classLoader);
            if (appClass == null) {
                appClass = XposedHelpers.findClassIfExists("android.app.Application", lpparam.classLoader);
            }
            if (appClass == null) return;

            final CountDownLatch ready = new CountDownLatch(1);
            final AtomicReference<XC_MethodHook.Unhook> attachUnhookRef = new AtomicReference<>();
            final AtomicReference<XC_MethodHook.Unhook> createUnhookRef = new AtomicReference<>();

            XC_MethodHook.Unhook attachUnhook = hookMethodInHierarchy(
                    appClass, "attachBaseContext", new Class<?>[]{Context.class},
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Application)) return;
                            final Context self = (Context) param.thisObject;
                            if (self == null) return;
                            unhookQuietly(attachUnhookRef.getAndSet(null));
                            if (!isMainProcess && !isChildProcessAllowedLocally(self, pkg, processName)) {
                                ready.countDown();
                                unhookQuietly(createUnhookRef.getAndSet(null));
                                return;
                            }
                            if (sStarted.compareAndSet(false, true)) {
                                try {
                                    startInjector(self, pkg, processName, isMainProcess, ready);
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "startInjector error: " + t);
                                    ready.countDown();
                                }
                            }
                        }
                    });
            attachUnhookRef.set(attachUnhook);

            XC_MethodHook.Unhook createUnhook = hookMethodInHierarchy(
                    appClass, "onCreate", new Class<?>[]{},
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Application)) return;
                            unhookQuietly(createUnhookRef.getAndSet(null));
                            try {
                                Context self = (Context) param.thisObject;
                                File rootDir = new File(self.getFilesDir(), DATA_DIR);
                                File earlyFlag = new File(rootDir, EARLY_MARKER);
                                if (!earlyFlag.exists()) return;
                                // First run after install/upgrade must extract the 40MB gadget; give it
                                // a longer window (still comfortably within the Application ANR threshold).
                                File rootLib = new File(rootDir, LIB_BASE + ".so");
                                long waitMs = rootLib.isFile() ? READY_TIMEOUT_MS : READY_TIMEOUT_COLD_MS;
                                ready.await(waitMs, TimeUnit.MILLISECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            createUnhookRef.set(createUnhook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "onPackageLoaded error: " + t);
        }
    }

    private static void unhookQuietly(XC_MethodHook.Unhook unhook) {
        if (unhook != null) {
            try {
                unhook.unhook();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isChildProcessAllowedLocally(Context context, String pkg, String processName) {
        try {
            File marker = new File(new File(context.getFilesDir(), DATA_DIR), PROCESSES_MARKER);
            if (!marker.isFile()) return false;
            String raw = readSmallFileUtf8(marker);
            if (raw == null || raw.trim().isEmpty()) return false;
            for (String line : raw.split("\\r?\\n")) {
                String spec = line.trim();
                if (spec.isEmpty()) continue;
                if ("*".equals(spec) || spec.equals(processName)) return true;
                if (spec.startsWith(":") && processName.equals(pkg + spec)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static File resolveProcessDataDir(Context context, String pkg, String processName, boolean isMainProcess) {
        File root = new File(context.getFilesDir(), DATA_DIR);
        if (isMainProcess) return root;
        String suffix = processName.startsWith(pkg + ":")
                ? processName.substring(pkg.length() + 1) : processName;
        String safe = suffix.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.isEmpty()) safe = "sub";
        return new File(root, "proc_" + safe);
    }

    /**
     * Resolves a Unix Domain Socket path guaranteed to stay within Linux {@code sockaddr_un.sun_path}
     * (108 bytes). Uses {@code <dataDir>/s.sock} normally, falling back to a short hashed path under
     * {@code cacheDir} if the package/process path is unusually long (e.g. Dual Apps + long suffix).
     */
    private static File resolveSafeSocketFile(Context context, File dataDir, String processName) {
        File preferred = new File(dataDir, FridaProtocol.IPC_SOCKET_NAME);
        if (preferred.getAbsolutePath().getBytes(StandardCharsets.UTF_8).length
                <= FridaProtocol.MAX_UNIX_SOCKET_PATH_BYTES) {
            return preferred;
        }
        String hash = shortHash8(processName);
        File fallback = new File(context.getCacheDir(), "sx_" + hash + ".sock");
        return fallback;
    }

    private static String shortHash8(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) sb.append(String.format("%02x", dig[i]));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString((input == null ? 0 : input.hashCode()) & 0x7fffffff);
        }
    }

    private static XC_MethodHook.Unhook hookMethodInHierarchy(
            Class<?> clazz, String name, Class<?>[] params, XC_MethodHook hook) throws NoSuchMethodException {
        Class<?> c = clazz;
        while (c != null) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod(name, params);
                return XposedBridge.hookMethod(m, hook);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(clazz.getName() + "#" + name);
    }

    private static void startInjector(final Context context, final String pkg, final String processName,
                                      final boolean isMainProcess, final CountDownLatch ready) {
        Thread t = new Thread(() -> {
            ParcelFileDescriptor scriptPfd = null;
            try {
                File rootDir = new File(context.getFilesDir(), DATA_DIR);
                File dataDir = resolveProcessDataDir(context, pkg, processName, isMainProcess);
                File socketFile = resolveSafeSocketFile(context, dataDir, processName);

                Bundle reply = requestScriptWithRetry(
                        context, pkg, processName, dataDir.getAbsolutePath(), socketFile.getAbsolutePath());
                if (reply == null) {
                    return;
                }
                String err = reply.getString("error");
                boolean noError = err == null || err.isEmpty();
                if (!noError) {
                    Log.w(TAG, pkg + " (" + processName + ") script error: " + err);
                }
                if (isMainProcess && noError) {
                    ArrayList<String> procs = reply.getStringArrayList("processes");
                    if (rootDir.exists() || (procs != null && !procs.isEmpty())) {
                        if (!rootDir.exists()) //noinspection ResultOfMethodCallIgnored
                            rootDir.mkdirs();
                        updateProcessesMarker(rootDir, procs);
                    }
                }
                if (!reply.getBoolean("hasScript", false)) {
                    if (isMainProcess && noError) {
                        ArrayList<String> procs = reply.getStringArrayList("processes");
                        updateEarlyMarker(rootDir, false);
                        // R2-2: only remove the injected runtime (40MB gadget + user sx.store data)
                        // when the host explicitly confirmed there are no owner scripts/processes.
                        // Transient errors ("rate limited", "provider unavailable", ...) must never
                        // wipe the App's persistent store directory.
                        if (reply.getBoolean("cleanupRuntime", false)
                                && (procs == null || procs.isEmpty())) {
                            cleanupRuntimeDir(rootDir);
                        }
                    }
                    return;
                }

                try {
                    scriptPfd = reply.getParcelable("scriptPfd");
                } catch (Throwable ignored) {
                }
                String scriptUriStr = reply.getString("scriptUri");
                String bridgeToken = reply.getString("token");
                String expectedGadgetMeta = reply.getString("gadgetMeta");
                String moduleApk = (sModulePath != null && !sModulePath.isEmpty())
                        ? sModulePath : reply.getString("moduleApk");
                boolean hasUri = scriptUriStr != null && !scriptUriStr.isEmpty();
                if ((!hasUri && scriptPfd == null)
                        || moduleApk == null || moduleApk.isEmpty()
                        || bridgeToken == null || bridgeToken.isEmpty()) {
                    Log.w(TAG, pkg + " missing script payload, moduleApk, or token");
                    return;
                }
                Uri scriptUri = null;
                if (scriptPfd == null) {
                    scriptUri = Uri.parse(scriptUriStr);
                    if (!"content".equals(scriptUri.getScheme())
                            || !FridaProtocol.FRIDA_PROVIDER_AUTHORITY.equals(scriptUri.getAuthority())) {
                        Log.w(TAG, pkg + " rejected untrusted scriptUri: " + scriptUriStr);
                        return;
                    }
                }

                if (!rootDir.exists() && !rootDir.mkdirs()) {
                    Log.e(TAG, pkg + " cannot create " + rootDir);
                    return;
                }
                if (!dataDir.exists() && !dataDir.mkdirs()) {
                    Log.e(TAG, pkg + " cannot create " + dataDir);
                    return;
                }

                boolean early = reply.getBoolean("early", false);
                if (isMainProcess) {
                    updateEarlyMarker(rootDir, early);
                }

                File inboxDir = ensureCleanSubdir(dataDir, FridaProtocol.SUBDIR_INBOX);
                File outboxDir = ensureCleanSubdir(dataDir, FridaProtocol.SUBDIR_OUTBOX);
                File cbInboxDir = ensureCleanSubdir(dataDir, FridaProtocol.SUBDIR_CB_INBOX);
                File storeDir = ensurePersistentSubdir(dataDir, FridaProtocol.SUBDIR_STORE);
                if (inboxDir == null || outboxDir == null || cbInboxDir == null || storeDir == null) {
                    Log.e(TAG, pkg + " cannot prepare runtime subdirs under " + dataDir);
                    return;
                }
                File bridgeLogFile = new File(dataDir, "bridge.log");
                trimBridgeLog(bridgeLogFile);

                // Extract Gadget once in rootDir; hard-link into child process dataDir to avoid 40MB duplication.
                File rootLib = new File(rootDir, LIB_BASE + ".so");
                extractGadget(moduleApk, rootLib, expectedGadgetMeta);
                File loadLib = isMainProcess ? rootLib : prepareProcessGadgetLink(rootLib, new File(dataDir, LIB_BASE + ".so"));

                writeAtomic(new File(dataDir, LIB_BASE + ".config.so"),
                        FridaScriptBuilder.buildGadgetConfigJson(LIB_BASE).getBytes(StandardCharsets.UTF_8));

                final File scriptTarget = new File(dataDir, LIB_BASE + ".script.so");
                downloadScriptToFile(context, scriptUri, scriptPfd, scriptTarget);
                scriptPfd = null; // consumed & closed inside downloadScriptToFile

                // Set up full-duplex framed Unix socket bridge + process-filtered BroadcastReceiver
                IBinder hostBinder = null;
                try {
                    hostBinder = reply.getBinder(FridaProtocol.BINDER_KEY_HOST);
                } catch (Throwable ignored) {
                }
                final SocketBridge bridge = new SocketBridge(
                        context, pkg, processName, bridgeToken,
                        socketFile, inboxDir, outboxDir, cbInboxDir, bridgeLogFile, scriptTarget,
                        dataDir.getAbsolutePath(), socketFile.getAbsolutePath(), hostBinder);
                sActiveBridge = bridge;
                bridge.registerBroadcastReceiver();

                if (!early) {
                    waitForFirstFrameIdle(1200);
                }
                System.load(loadLib.getAbsolutePath());
                XposedBridge.log(TAG + "frida gadget loaded in " + pkg + " (" + processName + ")");
                bridge.startSocketLoop();
                ready.countDown();
                // Loader thread exits naturally: Frida Gadget runs its own native threads.
            } catch (Throwable e) {
                XposedBridge.log(TAG + "inject failed for " + pkg + " (" + processName + "): " + e);
                XposedBridge.log(e);
            } finally {
                closeQuietlyPfd(scriptPfd);
                ready.countDown();
            }
        }, "shortcutx-frida-inject");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Creates a hard link from {@code rootLib} into a child process directory (0 extra bytes on disk,
     * while preserving {@code proc_<suffix>/libfrida-gadget.so} path so Gadget reads the child's
     * {@code .config.so}). Falls back to file copy if hard-linking is disallowed.
     */
    private static File prepareProcessGadgetLink(File rootLib, File procLib) throws Exception {
        if (procLib.isFile() && procLib.length() == rootLib.length()) {
            try {
                if (Os.stat(rootLib.getAbsolutePath()).st_ino == Os.stat(procLib.getAbsolutePath()).st_ino) {
                    return procLib;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            File linkTmp = uniqueTmpFile(procLib, ".lnk");
            try {
                Os.link(rootLib.getAbsolutePath(), linkTmp.getAbsolutePath());
                renameOrThrow(linkTmp, procLib);
                return procLib;
            } finally {
                if (linkTmp.exists()) //noinspection ResultOfMethodCallIgnored
                    linkTmp.delete();
            }
        } catch (Throwable linkErr) {
            Log.w(TAG, "Os.link failed (" + linkErr.getMessage() + "), copying gadget to " + procLib);
            File tmp = uniqueTmpFile(procLib, ".tmp");
            try (InputStream in = new FileInputStream(rootLib);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } catch (Throwable copyErr) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw copyErr;
            }
            renameOrThrow(tmp, procLib);
            return procLib;
        }
    }

    private static void downloadScriptToFile(Context context, Uri scriptUri,
                                             ParcelFileDescriptor pfd, File scriptTarget) throws Exception {
        InputStream rawIn;
        if (pfd != null) {
            rawIn = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
        } else {
            rawIn = context.getContentResolver().openInputStream(scriptUri);
        }
        if (rawIn == null) {
            closeQuietlyPfd(pfd);
            throw new IllegalStateException("openInputStream returned null for " + scriptUri);
        }
        try (InputStream in = rawIn) {
            File tmp = uniqueTmpFile(scriptTarget, ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
            } catch (Throwable writeErr) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw writeErr;
            }
            renameOrThrow(tmp, scriptTarget);
        } finally {
            closeQuietlyPfd(pfd);
        }
    }

    private static Bundle requestScriptWithRetry(
            Context context, String pkg, String processName, String dataDirPath, String socketPath) {
        for (int attempt = 0; ; attempt++) {
            // Preferred path: authenticated ContentProvider RPC (Binder UID verified, PFD payload,
            // no cross-package broadcast spoofing and no grantUriPermission leak).
            Bundle reply = requestScriptViaProvider(context, pkg, processName, dataDirPath, socketPath);
            if (reply == null) {
                reply = requestScriptViaBroadcast(context, pkg, processName, dataDirPath, socketPath);
            }
            if (reply != null) return reply;
            if (attempt >= FETCH_RETRY_DELAYS_MS.length) {
                Log.w(TAG, pkg + " (" + processName + ") script handshake failed after retries");
                return null;
            }
            try {
                Thread.sleep(FETCH_RETRY_DELAYS_MS[attempt]);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private static Bundle requestScriptViaProvider(
            Context context, String pkg, String processName, String dataDirPath, String socketPath) {
        try {
            Bundle extras = new Bundle();
            extras.putString("pkg", pkg);
            extras.putString("processName", processName);
            extras.putString("dataDir", dataDirPath);
            extras.putString("socketPath", socketPath);
            extras.putBinder(FridaProtocol.BINDER_KEY_TARGET, sTargetBinder);
            Uri authority = Uri.parse("content://" + FridaProtocol.FRIDA_PROVIDER_AUTHORITY);
            return context.getContentResolver().call(authority, "request_script", null, extras);
        } catch (Throwable t) {
            // Cross-user (Dual Apps) or provider unavailable: fall back to the broadcast handshake.
            return null;
        }
    }

    private static Bundle requestScriptViaBroadcast(
            final Context context,
            final String pkg,
            final String processName,
            final String dataDirPath,
            final String socketPath
    ) {
        HandlerThread ht = new HandlerThread("shortcutx-frida-boot");
        ht.setDaemon(true);
        ht.start();
        final Handler handler = new Handler(ht.getLooper());
        final String reqId = randomId();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bundle> holder = new AtomicReference<>();

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null) return;
                if (reqId.equals(i.getStringExtra("reqId")) && pkg.equals(i.getStringExtra("pkg"))) {
                    Bundle extras = i.getExtras();
                    if (extras != null) holder.set(new Bundle(extras));
                    latch.countDown();
                }
            }
        };
        IntentFilter filter = new IntentFilter(FridaProtocol.ACTION_SCRIPT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter, null, handler);
            }
        } catch (Throwable t) {
            Log.e(TAG, "registerReceiver failed in " + pkg, t);
            ht.quitSafely();
            return null;
        }
        try {
            Intent need = new Intent(FridaProtocol.ACTION_NEED_SCRIPT);
            need.setPackage(FridaProtocol.SHORTCUTX_PACKAGE);
            need.putExtra("pkg", pkg);
            need.putExtra("processName", processName);
            need.putExtra("dataDir", dataDirPath);
            need.putExtra("socketPath", socketPath);
            need.putExtra("reqId", reqId);
            need.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(need);
            latch.await(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                context.unregisterReceiver(receiver);
            } catch (Throwable ignored) {
            }
            ht.quitSafely();
        }
        return holder.get();
    }

    /**
     * Full-duplex framed Unix Domain Socket bridge inside the target App process.
     *
     * <p>Java &harr; JS messages travel over {@code s.sock} as {@code [uint32BE len][UTF-8 JSON]}
     * with zero disk I/O and zero {@code Java.perform} broadcast overhead on the JS side.</p>
     */
    private static final class SocketBridge {
        private final Context mAppCtx;
        private final String mPkg;
        private final String mProcessName;
        private final String mBridgeToken;
        private final File mSocketFile;
        private final File mInboxDir;
        private final File mOutboxDir;
        private final File mCbInboxDir;
        private final File mBridgeLogFile;
        private final File mScriptFile;
        private final Object mOutboundLock = new Object();
        /** Frames stay at the head until fully written to the socket (resend on reconnect). */
        private final ArrayDeque<String> mOutbound = new ArrayDeque<>();
        private final AtomicBoolean mScriptDeleted = new AtomicBoolean(false);
        private final String mDataDirPath;
        private final String mSocketPath;
        private volatile Handler mIpcHandler;
        /** A-1: host-side Binder proxy; when non-null all frames bypass broadcast / files. */
        private volatile IBinder mHostBinder;
        private volatile IBinder.DeathRecipient mHostDeathRecipient;
        private volatile boolean mFallbackScheduled = false;
        private volatile String mLastHelloData = "";
        private volatile long mLastRebindAttemptMs = 0L;
        private final AtomicBoolean mRebindInFlight = new AtomicBoolean(false);
        private static final long REBIND_COOLDOWN_MS = 30_000L;

        SocketBridge(Context context, String pkg, String processName, String bridgeToken,
                     File socketFile, File inboxDir, File outboxDir, File cbInboxDir,
                     File bridgeLogFile, File scriptFile,
                     String dataDirPath, String socketPath, IBinder hostBinder) {
            Context app = context.getApplicationContext();
            this.mAppCtx = app != null ? app : context;
            this.mPkg = pkg;
            this.mProcessName = processName;
            this.mBridgeToken = bridgeToken;
            this.mSocketFile = socketFile;
            this.mInboxDir = inboxDir;
            this.mOutboxDir = outboxDir;
            this.mCbInboxDir = cbInboxDir;
            this.mBridgeLogFile = bridgeLogFile;
            this.mScriptFile = scriptFile;
            this.mDataDirPath = dataDirPath;
            this.mSocketPath = socketPath;
            if (hostBinder != null) {
                bindHostBinder(hostBinder, false);
            }
        }

        /** Registers a host Binder proxy with death detection and updates the JS transport mode. */
        void bindHostBinder(IBinder hostBinder, boolean notifyJs) {
            IBinder prev = mHostBinder;
            if (prev != null && prev != hostBinder && mHostDeathRecipient != null) {
                try {
                    prev.unlinkToDeath(mHostDeathRecipient, 0);
                } catch (Throwable ignored) {
                }
            }
            mHostBinder = hostBinder;
            mHostDeathRecipient = null;
            if (hostBinder != null) {
                final IBinder bound = hostBinder;
                IBinder.DeathRecipient recipient = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        if (mHostBinder == bound) {
                            // R2-3: never cold-start/revive ShortcutX automatically here. Stay on
                            // the legacy broadcast channel; lazy rebind happens only when the new
                            // host actually contacts us (broadcast cmd/reply) or we need to send a
                            // non-heartbeat event/callback to it.
                            mHostBinder = null;
                            mLastRebindAttemptMs = 0L;
                            scheduleFallbackInboxCheck();
                            enqueueToJs(transportFrameJson(false));
                        }
                    }
                };
                mHostDeathRecipient = recipient;
                try {
                    hostBinder.linkToDeath(recipient, 0);
                } catch (RemoteException re) {
                    mHostBinder = null;
                } catch (Throwable ignored) {
                }
            }
            if (mHostBinder == null) {
                scheduleFallbackInboxCheck();
            }
            if (notifyJs) {
                enqueueToJs(transportFrameJson(mHostBinder != null));
            }
        }

        private static String transportFrameJson(boolean binder) {
            return "{\"type\":\"transport\",\"binder\":" + binder + "}";
        }

        /**
         * R2-3: lazy, rate-limited lightweight Binder re-bind. Calls provider {@code rebind}
         * (auth + token check only; no script compile/disk writes) instead of {@code request_script}.
         */
        private void triggerLazyRebind() {
            if (mHostBinder != null) return;
            long now = System.currentTimeMillis();
            if (now - mLastRebindAttemptMs < REBIND_COOLDOWN_MS) return;
            if (!mRebindInFlight.compareAndSet(false, true)) return;
            Thread t = new Thread(() -> {
                try {
                    IBinder hb = requestRebindViaProvider();
                    if (hb == null) {
                        // Rate-limit only failures so a successful earlier rebind never blocks
                        // recovery from a subsequent host restart within the cooldown window.
                        mLastRebindAttemptMs = now;
                        return;
                    }
                    mLastRebindAttemptMs = 0L;
                    bindHostBinder(hb, true);
                    try {
                        JSONObject hello = new JSONObject();
                        hello.put("type", "event");
                        hello.put("eventType", "hello");
                        hello.put("data", mLastHelloData == null ? "" : mLastHelloData);
                        sendHostFrame(hello, null);
                    } catch (Throwable ignored) {
                    }
                } finally {
                    mRebindInFlight.set(false);
                }
            }, "shortcutx-frida-rebind");
            t.setDaemon(true);
            t.start();
        }

        private IBinder requestRebindViaProvider() {
            try {
                Bundle extras = new Bundle();
                extras.putString("pkg", mPkg);
                extras.putString("processName", mProcessName);
                extras.putString("dataDir", mDataDirPath);
                extras.putString("socketPath", mSocketPath);
                extras.putString("token", mBridgeToken);
                extras.putBinder(FridaProtocol.BINDER_KEY_TARGET, sTargetBinder);
                Uri authority = Uri.parse("content://" + FridaProtocol.FRIDA_PROVIDER_AUTHORITY);
                Bundle reply = mAppCtx.getContentResolver().call(authority, "rebind", null, extras);
                if (reply == null) return null;
                return reply.getBinder(FridaProtocol.BINDER_KEY_HOST);
            } catch (Throwable t) {
                return null;
            }
        }

        void registerBroadcastReceiver() {
            try {
                HandlerThread ht = new HandlerThread("shortcutx-frida-ipc");
                ht.setDaemon(true);
                ht.start();
                mIpcHandler = new Handler(ht.getLooper());

                BroadcastReceiver recv = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent intent) {
                        if (intent == null || intent.getAction() == null) return;
                        try {
                            String tok = intent.getStringExtra("token");
                            if (!FridaProtocol.tokenEquals(mBridgeToken, tok)) return;
                            // Strict per-process filtering: ignore broadcasts meant for sibling processes
                            String targetProc = FridaProtocol.normalizeProcessName(mPkg, intent.getStringExtra("process"));
                            if (!mProcessName.equals(targetProc)) return;

                            String action = intent.getAction();
                            boolean doorbellOnly = intent.getBooleanExtra("doorbell", false);
                            // A restarted host reaches us over broadcast because it lost our Binder:
                            // lazily upgrade back to the lightweight Binder channel (no host wake).
                            if (mHostBinder == null) triggerLazyRebind();
                            if (FridaProtocol.ACTION_CMD.equals(action)) {
                                if (doorbellOnly) {
                                    drainFallbackInbox();
                                    return;
                                }
                                String id = FridaProtocol.sanitizeId(intent.getStringExtra("id"));
                                if (id == null) return;
                                JSONObject frame = new JSONObject();
                                frame.put("type", "cmd");
                                frame.put("id", id);
                                frame.put("owner", FridaProtocol.safeTrim(intent.getStringExtra("owner")));
                                frame.put("method", FridaProtocol.safeTrim(intent.getStringExtra("method")));
                                String argsJson = intent.getStringExtra("args");
                                frame.put("argsJson", argsJson == null ? "[]" : argsJson);
                                enqueueToJs(frame.toString());
                            } else if (FridaProtocol.ACTION_CALLBACK_REPLY.equals(action)) {
                                if (doorbellOnly) {
                                    drainFallbackCbInbox();
                                    return;
                                }
                                String callId = FridaProtocol.sanitizeId(intent.getStringExtra("callId"));
                                String resp = intent.getStringExtra("resp");
                                if (callId == null || resp == null) return;
                                boolean sync = intent.getBooleanExtra("sync", false) || callId.startsWith("cbs_");
                                if (sync) {
                                    // sx.callSync blocks on a target thread: deliver via atomic file
                                    writeAtomic(new File(mCbInboxDir, "reply_" + callId + ".json"),
                                            resp.getBytes(StandardCharsets.UTF_8), ".br.tmp");
                                } else {
                                    JSONObject frame = new JSONObject();
                                    frame.put("type", "cb_reply");
                                    frame.put("callId", callId);
                                    frame.put("resp", resp);
                                    enqueueToJs(frame.toString());
                                }
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, mProcessName + " ipc onReceive error: " + t.getMessage());
                        }
                    }
                };

                IntentFilter filter = new IntentFilter();
                filter.addAction(FridaProtocol.ACTION_CMD);
                filter.addAction(FridaProtocol.ACTION_CALLBACK_REPLY);
                if (Build.VERSION.SDK_INT >= 33) {
                    mAppCtx.registerReceiver(recv, filter, null, mIpcHandler, Context.RECEIVER_EXPORTED);
                } else {
                    mAppCtx.registerReceiver(recv, filter, null, mIpcHandler);
                }

                // Low-frequency fallback check in case a Root-written inbox file arrived while frozen
                scheduleFallbackInboxCheck();
            } catch (Throwable t) {
                Log.e(TAG, mProcessName + " registerBroadcastReceiver failed: " + t.getMessage());
            }
        }

        private void scheduleFallbackInboxCheck() {
            Handler h = mIpcHandler;
            if (h == null) return;
            // A-1 binder transport active: no 1.5s inbox polling needed (it resumes if host dies).
            if (mHostBinder != null) return;
            if (mFallbackScheduled) return;
            mFallbackScheduled = true;
            h.postDelayed(() -> {
                mFallbackScheduled = false;
                try {
                    drainFallbackInbox();
                } catch (Throwable ignored) {
                } finally {
                    scheduleFallbackInboxCheck();
                }
            }, FALLBACK_INBOX_CHECK_MS);
        }

        /** Host -> target frame (from host Binder) forwarded to JS over the Unix socket. */
        void enqueueHostFrame(String json) {
            if (json != null) enqueueToJs(json);
        }

        /**
         * Sends a JSON frame to the host Binder. When {@code bigField} is non-null the named field
         * is streamed through a ParcelFileDescriptor pipe instead of inline. Returns false when no
         * live host Binder exists or the transaction failed (caller falls back to legacy channels).
         */
        private boolean sendHostFrame(JSONObject frame, String bigField) {
            IBinder hb = mHostBinder;
            if (hb == null || frame == null) return false;
            try {
                if (bigField != null && frame.has(bigField)) {
                    String payload = frame.optString(bigField, "");
                    JSONObject meta = new JSONObject(frame.toString());
                    meta.remove(bigField);
                    meta.put(FridaProtocol.BINDER_PFD_FIELD, bigField);
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    ParcelFileDescriptor readEnd = pipe[0];
                    writePipeAsync(pipe[1], payload.getBytes(StandardCharsets.UTF_8));
                    Parcel data = Parcel.obtain();
                    Parcel replyParcel = Parcel.obtain();
                    try {
                        data.writeString(meta.toString());
                        data.writeParcelable(readEnd, 0);
                        return hb.transact(FridaProtocol.TX_HOST_FRAME_PFD, data, replyParcel, 0);
                    } finally {
                        data.recycle();
                        replyParcel.recycle();
                        closeQuietlyPfd(readEnd);
                    }
                } else {
                    Parcel data = Parcel.obtain();
                    try {
                        data.writeString(frame.toString());
                        return hb.transact(FridaProtocol.TX_HOST_FRAME, data, null, IBinder.FLAG_ONEWAY);
                    } finally {
                        data.recycle();
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, mProcessName + " sendHostFrame failed: " + t.getMessage());
                return false;
            }
        }

        private static String syncBinderErrorJson(String callId, String msg) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", callId == null ? "" : callId);
                o.put("ok", false);
                o.put("error", msg == null ? "" : msg);
                return o.toString();
            } catch (Throwable t) {
                return "{\"ok\":false,\"error\":\"Binder 同步回调传输失败\"}";
            }
        }

        /**
         * A-1 synchronous reverse callback ({@code sx.callSync}) over the host Binder.
         * Blocks the calling JS->Java thread on a synchronous transaction until the host replies.
         * Returns {@code null} ONLY when no Binder transport was ever established (JS may safely
         * fall back to legacy broadcast). Once a transaction is attempted, any transport failure
         * returns an error JSON instead of null so JS never replays a non-idempotent callback.
         */
        String syncCallbackViaBinder(String owner, String ownerToken, String action,
                                     String argsJson, String callId, int timeoutMs) {
            IBinder hb = mHostBinder;
            if (hb == null) return null;
            boolean big = argsJson != null && argsJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
            JSONObject meta = new JSONObject();
            try {
                meta.put("owner", owner == null ? "" : owner);
                meta.put("ownerToken", ownerToken == null ? "" : ownerToken);
                meta.put("action", action == null ? "" : action);
                meta.put("callId", callId == null ? "" : callId);
                meta.put("timeoutMs", timeoutMs);
                if (big) {
                    meta.put(FridaProtocol.BINDER_PFD_FIELD, "argsJson");
                } else {
                    meta.put("argsJson", argsJson == null ? "[]" : argsJson);
                }
            } catch (Throwable t) {
                return null; // nothing sent yet: safe to fall back
            }
            Parcel data = Parcel.obtain();
            Parcel replyParcel = Parcel.obtain();
            ParcelFileDescriptor readEnd = null;
            boolean txAttempted = false;
            try {
                data.writeString(meta.toString());
                if (big) {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    readEnd = pipe[0];
                    writePipeAsync(pipe[1], argsJson.getBytes(StandardCharsets.UTF_8));
                    data.writeParcelable(readEnd, 0);
                }
                txAttempted = true;
                boolean ok = hb.transact(FridaProtocol.TX_HOST_SYNC_CALLBACK, data, replyParcel, 0);
                if (!ok) {
                    return syncBinderErrorJson(callId, "Binder 同步回调传输失败 (transact=false)");
                }
                replyParcel.readException();
                int mode = replyParcel.readInt();
                if (mode == 1) {
                    // R2-6: large sync reply arrives through a PFD pipe, not the Parcel string.
                    ParcelFileDescriptor respPfd = replyParcel.readParcelable(
                            ParcelFileDescriptor.class.getClassLoader());
                    if (respPfd == null) {
                        return syncBinderErrorJson(callId, "Binder 同步回调回包读取失败");
                    }
                    String resp = readPfdFully(respPfd);
                    closeQuietlyPfd(respPfd);
                    if (resp == null) {
                        return syncBinderErrorJson(callId, "Binder 同步回调回包读取失败");
                    }
                    return resp;
                }
                String resp = replyParcel.readString();
                return resp == null ? syncBinderErrorJson(callId, "Binder 同步回调返回空结果") : resp;
            } catch (RemoteException re) {
                return syncBinderErrorJson(callId, "Binder 同步回调传输失败: " + re.getMessage());
            } catch (Throwable t) {
                if (txAttempted) {
                    return syncBinderErrorJson(callId, "Binder 同步回调传输失败: " + t.getMessage());
                }
                return null;
            } finally {
                data.recycle();
                replyParcel.recycle();
                closeQuietlyPfd(readEnd);
            }
        }

        /** True for low-value frames that may be dropped first when the outbound queue is full. */
        private static boolean isDroppableFrame(String json) {
            if (json == null) return false;
            return json.contains("\"type\":\"log\"")
                    || (json.contains("\"type\":\"event\"") && json.contains("\"eventType\":\"heartbeat\""));
        }

        private void enqueueToJs(String json) {
            synchronized (mOutboundLock) {
                if (mOutbound.size() >= MAX_OUTBOUND_FRAMES) {
                    boolean dropped = false;
                    for (java.util.Iterator<String> it = mOutbound.iterator(); it.hasNext(); ) {
                        if (isDroppableFrame(it.next())) {
                            it.remove();
                            dropped = true;
                            break;
                        }
                    }
                    if (!dropped) mOutbound.pollFirst();
                }
                mOutbound.addLast(json);
                mOutboundLock.notifyAll();
            }
        }

        private String peekOutbound(boolean[] interrupted) {
            synchronized (mOutboundLock) {
                while (mOutbound.isEmpty()) {
                    if (Thread.currentThread().isInterrupted()) {
                        interrupted[0] = true;
                        return null;
                    }
                    try {
                        mOutboundLock.wait(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        interrupted[0] = true;
                        return null;
                    }
                }
                return mOutbound.peekFirst();
            }
        }

        private void consumeOutbound(String json) {
            synchronized (mOutboundLock) {
                if (mOutbound.peekFirst() == json) mOutbound.pollFirst();
                mOutboundLock.notifyAll();
            }
        }

        private void drainFallbackInbox() {
            File[] files = mInboxDir.listFiles();
            if (files == null || files.length == 0) return;
            Arrays.sort(files);
            for (File f : files) {
                if (!f.isFile()) continue;
                String name = f.getName();
                if (!name.startsWith("cmd_") || !name.endsWith(".json")) continue;
                String raw = readSmallOrLargeUtf8(f);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                if (raw == null || raw.isEmpty()) continue;
                try {
                    JSONObject req = new JSONObject(raw);
                    if (!FridaProtocol.tokenEquals(mBridgeToken, req.optString("token", ""))) continue;
                    String targetProc = FridaProtocol.normalizeProcessName(mPkg, req.optString("process", mProcessName));
                    if (!mProcessName.equals(targetProc)) continue;
                    String id = FridaProtocol.sanitizeId(req.optString("id", ""));
                    if (id == null) continue;
                    JSONObject frame = new JSONObject();
                    frame.put("type", "cmd");
                    frame.put("id", id);
                    frame.put("owner", req.optString("owner", ""));
                    frame.put("method", req.optString("method", ""));
                    frame.put("argsJson", req.optString("argsJson", "[]"));
                    enqueueToJs(frame.toString());
                    // A root-inbox command also proves the host is alive: lazily restore Binder.
                    if (mHostBinder == null) triggerLazyRebind();
                } catch (Throwable t) {
                    Log.w(TAG, mProcessName + " fallback cmd parse error: " + t.getMessage());
                }
            }
        }

        private void drainFallbackCbInbox() {
            File[] files = mCbInboxDir.listFiles();
            if (files == null || files.length == 0) return;
            for (File f : files) {
                if (!f.isFile()) continue;
                String name = f.getName();
                if (!name.startsWith("reply_") || !name.endsWith(".json")) continue;
                String callId = name.substring("reply_".length(), name.length() - ".json".length());
                // Leave sync replies (cbs_*) on disk for sx.callSync to pick up
                if (callId.startsWith("cbs_")) continue;
                String raw = readSmallOrLargeUtf8(f);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                if (raw == null || raw.isEmpty()) continue;
                try {
                    JSONObject frame = new JSONObject();
                    frame.put("type", "cb_reply");
                    frame.put("callId", callId);
                    frame.put("resp", raw);
                    enqueueToJs(frame.toString());
                    if (mHostBinder == null) triggerLazyRebind();
                } catch (Throwable ignored) {
                }
            }
        }

        void startSocketLoop() {
            Thread loop = new Thread(this::runSocketLoop, "shortcutx-frida-sock");
            loop.setDaemon(true);
            loop.start();
        }

        private void runSocketLoop() {
            long backoffMs = 25L;
            while (!Thread.currentThread().isInterrupted()) {
                LocalSocket sock = null;
                Thread writerThread = null;
                try {
                    if (!mSocketFile.exists()) {
                        Thread.sleep(backoffMs);
                        backoffMs = Math.min(300L, backoffMs + 25L);
                        continue;
                    }
                    sock = new LocalSocket();
                    sock.connect(new LocalSocketAddress(
                            mSocketFile.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
                    backoffMs = 25L;
                    if (mHostBinder == null) drainFallbackInbox();
                    enqueueToJs(transportFrameJson(mHostBinder != null));

                    final LocalSocket activeSock = sock;
                    final DataOutputStream dos = new DataOutputStream(activeSock.getOutputStream());
                    final DataInputStream dis = new DataInputStream(activeSock.getInputStream());

                    writerThread = new Thread(() -> {
                        try {
                            while (!Thread.currentThread().isInterrupted()) {
                                boolean[] interrupted = new boolean[]{false};
                                String msg = peekOutbound(interrupted);
                                if (interrupted[0] || msg == null) break;
                                byte[] bytes = msg.getBytes(StandardCharsets.UTF_8);
                                if (bytes.length > FridaProtocol.MAX_SOCKET_FRAME_BYTES) {
                                    consumeOutbound(msg);
                                    continue;
                                }
                                synchronized (dos) {
                                    dos.writeInt(bytes.length);
                                    dos.write(bytes);
                                    dos.flush();
                                }
                                // Only remove after the write+flush succeeds; on failure the frame
                                // stays at the queue head and is resent after reconnect.
                                consumeOutbound(msg);
                            }
                        } catch (Throwable writeErr) {
                            closeQuietly(activeSock);
                        }
                    }, "shortcutx-frida-sock-tx");
                    writerThread.setDaemon(true);
                    writerThread.start();

                    while (!Thread.currentThread().isInterrupted()) {
                        int len = dis.readInt();
                        if (len <= 0 || len > FridaProtocol.MAX_SOCKET_FRAME_BYTES) {
                            throw new IOException("invalid frame length: " + len);
                        }
                        byte[] payload = new byte[len];
                        dis.readFully(payload);
                        handleJsFrame(new String(payload, StandardCharsets.UTF_8));
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (EOFException eof) {
                    // Gadget socket closed/restarted; reconnect shortly
                } catch (Throwable t) {
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    backoffMs = Math.min(500L, backoffMs * 2L);
                } finally {
                    if (writerThread != null) writerThread.interrupt();
                    closeQuietly(sock);
                }
            }
        }

        private void handleJsFrame(String rawJson) {
            try {
                JSONObject msg = new JSONObject(rawJson);
                String type = msg.optString("type", "");
                if ("ack".equals(type)) {
                    String id = msg.optString("id", "");
                    if (id.isEmpty()) return;
                    JSONObject frame = new JSONObject();
                    frame.put("type", "ack");
                    frame.put("id", id);
                    if (sendHostFrame(frame, null)) return;
                    Intent i = newShortcutxIntent(FridaProtocol.ACTION_REPLY);
                    i.putExtra("id", id);
                    i.putExtra("ack", true);
                    mAppCtx.sendBroadcast(i);
                } else if ("reply".equals(type)) {
                    String id = msg.optString("id", "");
                    String resp = msg.optString("resp", "");
                    if (id.isEmpty()) return;
                    sendReplyToHost(id, resp, msg);
                } else if ("event".equals(type)) {
                    String eventType = msg.optString("eventType", "");
                    String data = msg.optString("data", "");
                    if ("hello".equals(eventType)) {
                        deleteScriptOnceLoaded();
                        mLastHelloData = data;
                    }
                    if (!"heartbeat".equals(eventType) && mHostBinder == null) {
                        triggerLazyRebind();
                    }
                    JSONObject frame = new JSONObject();
                    frame.put("type", "event");
                    frame.put("eventType", eventType);
                    frame.put("data", data);
                    if (sendHostFrame(frame, null)) return;
                    // Heartbeat must never cold-start a stopped ShortcutX process every 20s.
                    Intent i = newShortcutxIntent(FridaProtocol.ACTION_EVENT,
                            !"heartbeat".equals(eventType));
                    i.putExtra("type", eventType);
                    i.putExtra("data", data);
                    mAppCtx.sendBroadcast(i);
                } else if ("callback".equals(type)) {
                    if (mHostBinder == null) triggerLazyRebind();
                    sendCallbackToHost(msg);
                } else if ("log".equals(type)) {
                    String text = msg.optString("text", "");
                    appendBridgeLog(text);
                    Log.i("ShortcutX-Frida", mProcessName + ": " + text);
                }
            } catch (Throwable t) {
                Log.w(TAG, mProcessName + " handleJsFrame error: " + t.getMessage());
            }
        }

        private void deleteScriptOnceLoaded() {
            if (mScriptDeleted.compareAndSet(false, true)) {
                try {
                    if (mScriptFile != null && mScriptFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        mScriptFile.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        private void sendReplyToHost(String id, String resp, JSONObject originalMsg) {
            // A-1: Binder transport first (small inline, large via PFD pipe; zero disk I/O).
            try {
                JSONObject frame = new JSONObject();
                frame.put("type", "reply");
                frame.put("id", id);
                frame.put("resp", resp);
                boolean big = resp.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
                if (sendHostFrame(frame, big ? "resp" : null)) {
                    pruneOldOutboxFiles();
                    return;
                }
            } catch (Throwable ignored) {
            }
            // Legacy broadcast / outbox file fallback.
            if (resp.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT) {
                String fileName = "reply_" + id + ".json";
                try {
                    writeAtomic(new File(mOutboxDir, fileName),
                            resp.getBytes(StandardCharsets.UTF_8), ".out.tmp");
                    Intent i = newShortcutxIntent(FridaProtocol.ACTION_REPLY);
                    i.putExtra("id", id);
                    i.putExtra("replyFile", fileName);
                    mAppCtx.sendBroadcast(i);
                } catch (Throwable t) {
                    Log.w(TAG, mProcessName + " large reply write failed: " + t.getMessage());
                }
            } else {
                try {
                    Intent i = newShortcutxIntent(FridaProtocol.ACTION_REPLY);
                    i.putExtra("id", id);
                    i.putExtra("resp", resp);
                    mAppCtx.sendBroadcast(i);
                } catch (Throwable t) {
                    try {
                        writeAtomic(new File(mOutboxDir, "reply_" + id + ".json"),
                                resp.getBytes(StandardCharsets.UTF_8), ".out.tmp");
                    } catch (Throwable ignored) {
                    }
                }
            }
            pruneOldOutboxFiles();
        }

        private void sendCallbackToHost(JSONObject msg) {
            String owner = msg.optString("owner", "");
            String ownerToken = msg.optString("ownerToken", "");
            String mode = msg.optString("mode", "emit");
            boolean sync = msg.optBoolean("sync", false);
            String action = msg.optString("action", "");
            String callId = msg.optString("callId", "");
            int timeoutMs = msg.optInt("timeoutMs", 0);
            String argsJson = msg.optString("argsJson", "[]");

            // A-1: deliver callback frame over host Binder (large args via PFD pipe).
            boolean bigArgs = argsJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
            if (sendHostFrame(msg, bigArgs ? "argsJson" : null)) {
                return;
            }

            Intent i = newShortcutxIntent(FridaProtocol.ACTION_CALLBACK);
            i.putExtra("owner", owner);
            i.putExtra("ownerToken", ownerToken);
            i.putExtra("mode", mode);
            i.putExtra("sync", sync);
            i.putExtra("action", action);
            i.putExtra("callId", callId);
            i.putExtra("timeoutMs", timeoutMs);

            if (argsJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT) {
                String fileName = "cb_" + (callId.isEmpty() ? randomId() : callId) + ".json";
                try {
                    writeAtomic(new File(mOutboxDir, fileName),
                            argsJson.getBytes(StandardCharsets.UTF_8), ".cb.tmp");
                    i.putExtra("payloadFile", fileName);
                } catch (Throwable t) {
                    Log.w(TAG, mProcessName + " large callback write failed: " + t.getMessage());
                    return;
                }
            } else {
                i.putExtra("args", argsJson);
            }
            try {
                mAppCtx.sendBroadcast(i);
            } catch (Throwable t) {
                Log.w(TAG, mProcessName + " sendCallback broadcast failed: " + t.getMessage());
            }
        }

        private Intent newShortcutxIntent(String action) {
            return newShortcutxIntent(action, true);
        }

        private Intent newShortcutxIntent(String action, boolean includeStopped) {
            Intent i = new Intent(action);
            i.setPackage(FridaProtocol.SHORTCUTX_PACKAGE);
            if (includeStopped) i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra("pkg", mPkg);
            i.putExtra("process", mProcessName);
            i.putExtra("token", mBridgeToken);
            i.putExtra("userId", currentUserId());
            return i;
        }

        private void appendBridgeLog(String text) {
            try {
                trimBridgeLog(mBridgeLogFile);
                try (FileOutputStream fos = new FileOutputStream(mBridgeLogFile, true)) {
                    fos.write(("[log] " + text + "\n").getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
        }

        private void pruneOldOutboxFiles() {
            try {
                File[] files = mOutboxDir.listFiles();
                if (files == null || files.length <= 32) return;
                long cutoff = System.currentTimeMillis() - 60_000L;
                for (File f : files) {
                    if (f.isFile() && f.lastModified() < cutoff) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private static void closeQuietly(LocalSocket sock) {
            if (sock != null) {
                try {
                    sock.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * A-1: called synchronously from JS ({@code sx.callSync}) via frida-java-bridge.
     * Returns the host's JSON response, or {@code null} when no Binder transport is available
     * (JS then falls back to the legacy broadcast + cb_inbox file path).
     */
    public static String callHostSync(String owner, String ownerToken, String action,
                                      String argsJson, String callId, int timeoutMs) {
        SocketBridge bridge = sActiveBridge;
        if (bridge == null) return null;
        return bridge.syncCallbackViaBinder(owner, ownerToken, action, argsJson, callId, timeoutMs);
    }

    /**
     * A-1 target-side Binder exported to the host during handshake. The host pushes
     * {@code cmd} / {@code cb_reply} frames here (small oneway or large PFD pipe).
     */
    private static final class TargetBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == FridaProtocol.TX_TARGET_FRAME) {
                String json = data.readString();
                SocketBridge bridge = sActiveBridge;
                if (bridge == null) {
                    Log.w(TAG, "TargetBinder dropped frame: gadget not ready (bridge=null)");
                } else if (json != null) {
                    bridge.enqueueHostFrame(json);
                }
                return true;
            }
            if (code == FridaProtocol.TX_TARGET_FRAME_PFD) {
                final String meta = data.readString();
                final ParcelFileDescriptor pfd;
                try {
                    pfd = data.readParcelable(ParcelFileDescriptor.class.getClassLoader());
                } catch (Throwable t) {
                    return true;
                }
                final SocketBridge bridge = sActiveBridge;
                if (bridge == null) {
                    Log.w(TAG, "TargetBinder dropped PFD frame: gadget not ready (bridge=null)");
                    closeQuietlyPfd(pfd);
                    return true;
                }
                if (meta != null && pfd != null) {
                    executePfd(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                String payload = readPfdFully(pfd);
                                JSONObject m = new JSONObject(meta);
                                String field = m.optString(FridaProtocol.BINDER_PFD_FIELD, "");
                                if (!field.isEmpty() && payload != null) m.put(field, payload);
                                m.remove(FridaProtocol.BINDER_PFD_FIELD);
                                bridge.enqueueHostFrame(m.toString());
                            } catch (Throwable ignored) {
                            } finally {
                                closeQuietlyPfd(pfd);
                            }
                        }
                    });
                } else {
                    closeQuietlyPfd(pfd);
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private static String readPfdFully(ParcelFileDescriptor pfd) {
        if (pfd == null) return null;
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writePipeAsync(final ParcelFileDescriptor writeEnd, final byte[] bytes) {
        executePfd(() -> {
            try (ParcelFileDescriptor.AutoCloseOutputStream os =
                         new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                os.write(bytes);
                os.flush();
            } catch (Throwable ignored) {
            }
        });
    }

    private static String randomId() {
        byte[] bytes = new byte[8];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static File ensureCleanSubdir(File parent, String name) {
        File sub = new File(parent, name);
        if (!sub.exists() && !sub.mkdirs()) return null;
        File[] children = sub.listFiles();
        if (children != null) {
            for (File f : children) {
                if (f.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        return sub;
    }

    private static File ensurePersistentSubdir(File parent, String name) {
        File sub = new File(parent, name);
        if (!sub.exists() && !sub.mkdirs()) return null;
        return sub;
    }

    private static void trimBridgeLog(File logFile) {
        try {
            if (logFile.isFile() && logFile.length() > MAX_BRIDGE_LOG_BYTES) {
                //noinspection ResultOfMethodCallIgnored
                logFile.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void waitForFirstFrameIdle(long maxWaitMs) {
        final CountDownLatch idle = new CountDownLatch(1);
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper == null) return;
            new Handler(mainLooper).post(() -> {
                try {
                    Looper.myQueue().addIdleHandler(() -> {
                        idle.countDown();
                        return false;
                    });
                } catch (Throwable t) {
                    idle.countDown();
                }
            });
            idle.await(maxWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    private static void updateEarlyMarker(File dir, boolean early) {
        try {
            File marker = new File(dir, EARLY_MARKER);
            if (early) {
                if (!marker.exists()) //noinspection ResultOfMethodCallIgnored
                    marker.createNewFile();
            } else if (marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void updateProcessesMarker(File dir, List<String> processes) {
        try {
            File marker = new File(dir, PROCESSES_MARKER);
            if (processes == null || processes.isEmpty()) {
                if (marker.exists()) //noinspection ResultOfMethodCallIgnored
                    marker.delete();
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (String p : processes) {
                if (p != null && !p.trim().isEmpty()) {
                    sb.append(p.trim()).append('\n');
                }
            }
            writeAtomic(marker, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static void extractGadget(String moduleApk, File target, String expectedMeta) throws Exception {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建目录 " + dir);
        }
        // Cross-process mutual exclusion: main + child processes may cold-start concurrently and
        // all compete to extract the same 40MB gadget into rootDir.
        File lockFile = new File(dir, ".extract.lock");
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = raf.getChannel();
             FileLock ignoredLock = channel.lock()) {
            try (ZipFile zip = new ZipFile(moduleApk)) {
                ZipEntry entry = zip.getEntry(GADGET_APK_ENTRY);
                if (entry == null) {
                    throw new IllegalStateException("ShortcutX APK 缺少 " + GADGET_APK_ENTRY);
                }
                String actualMeta = (expectedMeta != null && !expectedMeta.isEmpty())
                        ? expectedMeta : (entry.getSize() + ":" + entry.getCrc());
                File metaFile = new File(dir, GADGET_META_FILE);
                if (target.isFile() && target.length() == entry.getSize()) {
                    String savedMeta = readSmallFileUtf8(metaFile);
                    if (actualMeta.equals(savedMeta != null ? savedMeta.trim() : "")) {
                        return;
                    }
                }
                File tmp = uniqueTmpFile(target, ".tmp");
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                } catch (Throwable writeErr) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw writeErr;
                }
                // Atomic rename(2) overwrites the target directly: never delete-then-rename.
                renameOrThrow(tmp, target);
                writeAtomic(metaFile, actualMeta.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static File uniqueTmpFile(File target, String suffix) {
        File parent = target.getParentFile();
        String name = target.getName() + "." + Process.myPid() + "." + System.nanoTime() + suffix;
        return parent == null ? new File(name) : new File(parent, name);
    }

    /** Atomically replaces {@code target} via POSIX rename(2); never deletes the target first. */
    private static void renameOrThrow(File tmp, File target) throws IOException {
        if (tmp.renameTo(target)) return;
        try {
            Os.rename(tmp.getAbsolutePath(), target.getAbsolutePath());
            return;
        } catch (Throwable ignored) {
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        throw new IOException("无法原子替换 " + target);
    }

    private static int currentUserId() {
        try {
            return Process.myUid() / 100000;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void closeQuietlyPfd(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }

    /** Removes the injected runtime directory under the target App's private files dir. */
    private static void cleanupRuntimeDir(File dir) {
        if (dir == null) return;
        try {
            File[] children = dir.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (c.isDirectory()) cleanupRuntimeDir(c);
                    //noinspection ResultOfMethodCallIgnored
                    c.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        } catch (Throwable ignored) {
        }
    }

    private static String readSmallFileUtf8(File file) {
        if (file == null || !file.isFile() || file.length() > 64 * 1024) return null;
        return readSmallOrLargeUtf8(file);
    }

    private static String readSmallOrLargeUtf8(File file) {
        if (file == null || !file.isFile() || file.length() > FridaProtocol.MAX_SOCKET_FRAME_BYTES) return null;
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeAtomic(File target, byte[] data) throws Exception {
        writeAtomic(target, data, ".tmp");
    }

    private static void writeAtomic(File target, byte[] data, String tmpSuffix) throws Exception {
        // Unique per process/thread temp name + atomic rename(2) overwrite (no pre-delete window).
        File tmp = uniqueTmpFile(target, tmpSuffix);
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        } catch (Throwable writeErr) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw writeErr;
        }
        renameOrThrow(tmp, target);
    }
}
