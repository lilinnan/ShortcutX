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
import android.os.Process;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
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
    private static final long READY_TIMEOUT_MS = 1800L;
    private static final long MAX_BRIDGE_LOG_BYTES = 512 * 1024;
    private static final long FALLBACK_INBOX_CHECK_MS = 1500L;

    private static volatile String sModulePath;
    private static final AtomicBoolean sStarted = new AtomicBoolean(false);
    private static volatile HandlerThread sIpcThread;
    private static volatile BroadcastReceiver sIpcReceiver;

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
                                File earlyFlag = new File(new File(self.getFilesDir(), DATA_DIR), EARLY_MARKER);
                                if (!earlyFlag.exists()) return;
                                ready.await(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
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
            try {
                File rootDir = new File(context.getFilesDir(), DATA_DIR);
                File dataDir = resolveProcessDataDir(context, pkg, processName, isMainProcess);
                File socketFile = resolveSafeSocketFile(context, dataDir, processName);

                Bundle reply = requestScriptViaBroadcast(
                        context, pkg, processName, dataDir.getAbsolutePath(), socketFile.getAbsolutePath());
                if (reply == null) {
                    return;
                }
                if (isMainProcess) {
                    ArrayList<String> procs = reply.getStringArrayList("processes");
                    if (rootDir.exists() || (procs != null && !procs.isEmpty())) {
                        if (!rootDir.exists()) //noinspection ResultOfMethodCallIgnored
                            rootDir.mkdirs();
                        updateProcessesMarker(rootDir, procs);
                    }
                }
                String err = reply.getString("error");
                if (err != null && !err.isEmpty()) {
                    Log.w(TAG, pkg + " (" + processName + ") script error: " + err);
                }
                if (!reply.getBoolean("hasScript", false)) {
                    if (isMainProcess) {
                        updateEarlyMarker(rootDir, false);
                    }
                    return;
                }

                String scriptUriStr = reply.getString("scriptUri");
                String bridgeToken = reply.getString("token");
                String expectedGadgetMeta = reply.getString("gadgetMeta");
                String moduleApk = (sModulePath != null && !sModulePath.isEmpty())
                        ? sModulePath : reply.getString("moduleApk");
                if (scriptUriStr == null || scriptUriStr.isEmpty()
                        || moduleApk == null || moduleApk.isEmpty()
                        || bridgeToken == null || bridgeToken.isEmpty()) {
                    Log.w(TAG, pkg + " missing scriptUri, moduleApk, or token");
                    return;
                }
                Uri scriptUri = Uri.parse(scriptUriStr);
                if (!"content".equals(scriptUri.getScheme())
                        || !FridaProtocol.FRIDA_PROVIDER_AUTHORITY.equals(scriptUri.getAuthority())) {
                    Log.w(TAG, pkg + " rejected untrusted scriptUri: " + scriptUriStr);
                    return;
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
                downloadScriptToFile(context, scriptUri, scriptTarget);

                // Set up full-duplex framed Unix socket bridge + process-filtered BroadcastReceiver
                final SocketBridge bridge = new SocketBridge(
                        context, pkg, processName, bridgeToken,
                        socketFile, inboxDir, outboxDir, cbInboxDir, bridgeLogFile, scriptTarget);
                bridge.registerBroadcastReceiver();

                if (!early) {
                    waitForFirstFrameIdle(1200);
                }
                System.load(loadLib.getAbsolutePath());
                XposedBridge.log(TAG + "frida gadget loaded in " + pkg + " (" + processName + ")");
                bridge.startSocketLoop();
                ready.countDown();

                // Park cleanly without periodic wakeups; keeps loader thread alive for Gadget.
                while (!Thread.currentThread().isInterrupted()) {
                    LockSupport.park();
                }
            } catch (Throwable e) {
                XposedBridge.log(TAG + "inject failed for " + pkg + " (" + processName + "): " + e);
                XposedBridge.log(e);
            } finally {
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
        if (procLib.exists()) //noinspection ResultOfMethodCallIgnored
            procLib.delete();
        try {
            Os.link(rootLib.getAbsolutePath(), procLib.getAbsolutePath());
            return procLib;
        } catch (Throwable linkErr) {
            Log.w(TAG, "Os.link failed (" + linkErr.getMessage() + "), copying gadget to " + procLib);
            File tmp = new File(procLib.getParentFile(), procLib.getName() + ".tmp");
            try (InputStream in = new FileInputStream(rootLib);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            }
            if (!tmp.renameTo(procLib)) {
                if (procLib.exists()) //noinspection ResultOfMethodCallIgnored
                    procLib.delete();
                if (!tmp.renameTo(procLib)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new IllegalStateException("无法写入 " + procLib);
                }
            }
            return procLib;
        }
    }

    private static void downloadScriptToFile(Context context, Uri scriptUri, File scriptTarget) throws Exception {
        try (InputStream in = context.getContentResolver().openInputStream(scriptUri)) {
            if (in == null) {
                throw new IllegalStateException("openInputStream returned null for " + scriptUri);
            }
            File tmp = new File(scriptTarget.getAbsolutePath() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
            }
            if (!tmp.renameTo(scriptTarget)) {
                if (scriptTarget.exists()) //noinspection ResultOfMethodCallIgnored
                    scriptTarget.delete();
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(scriptTarget);
            }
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
        private final LinkedBlockingQueue<String> mOutbound = new LinkedBlockingQueue<>(512);
        private final AtomicBoolean mScriptDeleted = new AtomicBoolean(false);
        private volatile Handler mIpcHandler;

        SocketBridge(Context context, String pkg, String processName, String bridgeToken,
                     File socketFile, File inboxDir, File outboxDir, File cbInboxDir,
                     File bridgeLogFile, File scriptFile) {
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
        }

        void registerBroadcastReceiver() {
            try {
                HandlerThread ht = new HandlerThread("shortcutx-frida-ipc");
                ht.setDaemon(true);
                ht.start();
                sIpcThread = ht;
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
                sIpcReceiver = recv;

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
            h.postDelayed(() -> {
                try {
                    drainFallbackInbox();
                } catch (Throwable ignored) {
                } finally {
                    scheduleFallbackInboxCheck();
                }
            }, FALLBACK_INBOX_CHECK_MS);
        }

        private void enqueueToJs(String json) {
            if (!mOutbound.offer(json)) {
                mOutbound.poll();
                mOutbound.offer(json);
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
                    drainFallbackInbox();

                    final LocalSocket activeSock = sock;
                    final DataOutputStream dos = new DataOutputStream(activeSock.getOutputStream());
                    final DataInputStream dis = new DataInputStream(activeSock.getInputStream());

                    writerThread = new Thread(() -> {
                        try {
                            while (!Thread.currentThread().isInterrupted()) {
                                String msg = mOutbound.take();
                                byte[] bytes = msg.getBytes(StandardCharsets.UTF_8);
                                if (bytes.length > FridaProtocol.MAX_SOCKET_FRAME_BYTES) continue;
                                synchronized (dos) {
                                    dos.writeInt(bytes.length);
                                    dos.write(bytes);
                                    dos.flush();
                                }
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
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
                    Intent i = newShortcutxIntent(FridaProtocol.ACTION_REPLY);
                    i.putExtra("id", id);
                    i.putExtra("ack", true);
                    mAppCtx.sendBroadcast(i);
                } else if ("reply".equals(type)) {
                    String id = msg.optString("id", "");
                    String resp = msg.optString("resp", "");
                    if (id.isEmpty()) return;
                    sendReplyToHost(id, resp);
                } else if ("event".equals(type)) {
                    String eventType = msg.optString("eventType", "");
                    String data = msg.optString("data", "");
                    if ("hello".equals(eventType)) {
                        deleteScriptOnceLoaded();
                    }
                    Intent i = newShortcutxIntent(FridaProtocol.ACTION_EVENT);
                    i.putExtra("type", eventType);
                    i.putExtra("data", data);
                    mAppCtx.sendBroadcast(i);
                } else if ("callback".equals(type)) {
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

        private void sendReplyToHost(String id, String resp) {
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
            Intent i = new Intent(action);
            i.setPackage(FridaProtocol.SHORTCUTX_PACKAGE);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra("pkg", mPkg);
            i.putExtra("process", mProcessName);
            i.putExtra("token", mBridgeToken);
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
        try (ZipFile zip = new ZipFile(moduleApk)) {
            ZipEntry entry = zip.getEntry(GADGET_APK_ENTRY);
            if (entry == null) {
                throw new IllegalStateException("ShortcutX APK 缺少 " + GADGET_APK_ENTRY);
            }
            String actualMeta = (expectedMeta != null && !expectedMeta.isEmpty())
                    ? expectedMeta : (entry.getSize() + ":" + entry.getCrc());
            File metaFile = new File(target.getParentFile(), GADGET_META_FILE);
            if (target.isFile() && target.length() == entry.getSize()) {
                String savedMeta = readSmallFileUtf8(metaFile);
                if (actualMeta.equals(savedMeta != null ? savedMeta.trim() : "")) {
                    return;
                }
            }
            File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
            try (InputStream in = zip.getInputStream(entry);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            }
            if (target.exists()) //noinspection ResultOfMethodCallIgnored
                target.delete();
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IllegalStateException("无法写入 " + target);
            }
            writeAtomic(metaFile, actualMeta.getBytes(StandardCharsets.UTF_8));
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
        File tmp = new File(target.getParentFile(), target.getName() + tmpSuffix);
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IllegalStateException("无法写入 " + target);
        }
    }
}
