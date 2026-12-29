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
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Runs INSIDE a target App process (injected by LSPosed because the package is in
 * ShortcutX's scope).
 *
 * <ol>
 *   <li>After {@code Application.attachBaseContext}, synchronously fetches the compiled
 *       bidirectional Frida script from ShortcutX via Binder-authenticated
 *       {@code ContentResolver.call(fetch_frida_script)}, reporting the process's real
 *       {@code filesDir} (multi-user / HyperOS Dual Apps safe) and {@code processName}.</li>
 *   <li>Supports multi-process Apps via {@code // @process} directives (cached locally in
 *       {@code .processes} so non-targeted child processes incur zero IPC overhead, and targeted
 *       child processes get an isolated subdir {@code proc_<suffix>}).</li>
 *   <li>Registers a compiled-Java {@link BroadcastReceiver} on a dedicated {@link HandlerThread}
 *       for {@code FRIDA_CMD} and {@code FRIDA_CALLBACK_REPLY}, atomically writing mailbox files
 *       and ringing the local Unix Domain Socket doorbell ({@code ipc.sock}) to wake the Frida
 *       JS event loop in &lt;1ms without busy polling.</li>
 *   <li>Extracts {@code libfrida-gadget.so} (arm64-v8a) with size+CRC32 verification, writes
 *       config + script, and calls {@code System.load()}.</li>
 * </ol>
 *
 * <p>This class must stay self-contained: it is loaded into third-party App processes.</p>
 */
public final class FridaRuntime {

    private static final String TAG = "[ShortcutX-Frida] ";

    /** Entry inside the ShortcutX APK holding the arm64 Frida Gadget runtime. */
    public static final String GADGET_APK_ENTRY = "lib/arm64-v8a/libfrida-gadget.so";
    /** Library base name inside the target App's files/shortcutx dir (libfrida-gadget.so / .config.so / .script.so). */
    private static final String LIB_BASE = "libfrida-gadget";
    private static final String DATA_DIR = FridaScriptBuilder.DATA_DIR_NAME;
    private static final String EARLY_MARKER = ".early";
    private static final String PROCESSES_MARKER = ".processes";
    private static final String GADGET_META_FILE = LIB_BASE + ".so.meta";
    private static final long FETCH_TIMEOUT_MS = 3500;
    private static final long READY_TIMEOUT_MS = 1800;
    private static final long MAX_BRIDGE_LOG_BYTES = 512 * 1024;

    private static final java.util.concurrent.atomic.AtomicBoolean sStarted =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile HandlerThread sIpcThread;
    private static volatile BroadcastReceiver sIpcReceiver;

    private FridaRuntime() {
    }

    public static void onPackageLoaded(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            if (lpparam == null) return;
            final String pkg = lpparam.packageName;
            if (pkg == null || "android".equals(pkg)
                    || FridaScriptBuilder.SHORTCUTX_PACKAGE.equals(pkg)) {
                return;
            }
            final String processName = (lpparam.processName == null || lpparam.processName.isEmpty())
                    ? pkg : lpparam.processName;
            final boolean isMainProcess = pkg.equals(processName);
            if (!isMainProcess && !lpparam.isFirstApplication) {
                // Non-main process: still allow if `.processes` explicitly targets it (checked after attachBaseContext)
                if (!processName.startsWith(pkg + ":")) {
                    return;
                }
            }

            String appClassName = (lpparam.appInfo != null && lpparam.appInfo.className != null
                    && !lpparam.appInfo.className.isEmpty())
                    ? lpparam.appInfo.className : "android.app.Application";
            Class<?> appClass = XposedHelpers.findClassIfExists(appClassName, lpparam.classLoader);
            if (appClass == null) {
                appClass = XposedHelpers.findClassIfExists("android.app.Application", lpparam.classLoader);
            }
            if (appClass == null) return;

            final java.util.concurrent.CountDownLatch ready =
                    new java.util.concurrent.CountDownLatch(1);

            hookMethodInHierarchy(appClass, "attachBaseContext", new Class<?>[]{Context.class},
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Application)) return;
                            final Context self = (Context) param.thisObject;
                            if (self == null) return;
                            if (!isMainProcess && !isChildProcessAllowedLocally(self, pkg, processName)) {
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

            hookMethodInHierarchy(appClass, "onCreate", new Class<?>[]{},
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof android.app.Application)) return;
                            // Non-blocking by default (0ms launch overhead); only wait before onCreate
                            // when a script explicitly opted into `// @early` (cached as .early marker).
                            try {
                                Context self = (Context) param.thisObject;
                                File earlyFlag = new File(new File(self.getFilesDir(), DATA_DIR), EARLY_MARKER);
                                if (!earlyFlag.exists()) return;
                                ready.await(READY_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "onPackageLoaded error: " + t);
        }
    }

    /** Zero-IPC local check for child processes against `.processes` marker cached by the main process. */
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

    /** Resolve a method declared on the class or any superclass, then hook it. */
    private static void hookMethodInHierarchy(Class<?> clazz, String name, Class<?>[] params,
                                              XC_MethodHook hook) throws NoSuchMethodException {
        Class<?> c = clazz;
        while (c != null) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod(name, params);
                XposedBridge.hookMethod(m, hook);
                return;
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(clazz.getName() + "#" + name);
    }

    private static void startInjector(final Context context, final String pkg, final String processName,
                                      final boolean isMainProcess,
                                      final java.util.concurrent.CountDownLatch ready) {
        Thread t = new Thread(() -> {
            try {
                File rootDir = new File(context.getFilesDir(), DATA_DIR);
                File dataDir = resolveProcessDataDir(context, pkg, processName, isMainProcess);

                Bundle reply = requestScriptViaBroadcast(context, pkg, processName, dataDir.getAbsolutePath());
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
                String scriptUri = reply.getString("scriptUri");
                String bridgeToken = reply.getString("token");
                String moduleApk = reply.getString("moduleApk");
                String expectedGadgetMeta = reply.getString("gadgetMeta");
                if (scriptUri == null || scriptUri.isEmpty()
                        || moduleApk == null || bridgeToken == null || bridgeToken.isEmpty()) {
                    Log.w(TAG, pkg + " missing scriptUri or token");
                    return;
                }
                if (!"arm64-v8a".equalsIgnoreCase(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "")) {
                    Log.w(TAG, "unsupported ABI, Frida runtime is arm64-v8a only");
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
                File inboxDir = ensureCleanSubdir(dataDir, FridaScriptBuilder.SUBDIR_INBOX);
                File outboxDir = ensureCleanSubdir(dataDir, FridaScriptBuilder.SUBDIR_OUTBOX);
                File cbInboxDir = ensureCleanSubdir(dataDir, FridaScriptBuilder.SUBDIR_CB_INBOX);
                File storeDir = ensurePersistentSubdir(dataDir, FridaScriptBuilder.SUBDIR_STORE);
                if (inboxDir == null || outboxDir == null || cbInboxDir == null || storeDir == null) {
                    Log.e(TAG, pkg + " cannot prepare runtime subdirs under " + dataDir);
                    return;
                }
                trimBridgeLog(new File(dataDir, "bridge.log"));

                File ipcSocketFile = new File(dataDir, FridaScriptBuilder.IPC_SOCKET_NAME);
                // Register compiled-Java IPC receiver BEFORE loading gadget so no early messages are missed.
                registerIpcReceiver(context, pkg, bridgeToken, inboxDir, cbInboxDir, ipcSocketFile);

                // Share the extracted libfrida-gadget.so binary in rootDir across processes, while keeping
                // config + script per-process in dataDir.
                File lib = new File(dataDir, LIB_BASE + ".so");
                extractGadget(moduleApk, lib, expectedGadgetMeta);
                writeAtomic(new File(dataDir, LIB_BASE + ".config.so"),
                        FridaScriptBuilder.buildGadgetConfigJson(LIB_BASE).getBytes(StandardCharsets.UTF_8));
                File scriptTarget = new File(dataDir, LIB_BASE + ".script.so");
                try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(scriptUri))) {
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
                // Defer the heavy 40MB libfrida-gadget.so load until the main Looper goes idle
                // (after first Activity frame) unless `// @early` is set, preventing CPU/IO/ART
                // contention during cold startup.
                if (!early) {
                    waitForFirstFrameIdle(1200);
                }
                System.load(lib.getAbsolutePath());
                XposedBridge.log(TAG + "frida gadget loaded in " + pkg + " (" + processName + ")");
                ready.countDown();
                // Keep this loader thread alive: the Gadget runtime schedules its JS timers /
                // callbacks relative to the thread that loaded it, so it must not die here.
                while (true) {
                    try {
                        Thread.sleep(60_000L);
                    } catch (InterruptedException ie) {
                        return;
                    }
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
     * Requests a single-use, appId-bound script URI from ShortcutX via explicit broadcast.
     * Explicit broadcast works across Android 11+ Package Visibility restrictions without requiring
     * {@code <queries>} in the target App's manifest, and the reply carries
     * {@code FLAG_GRANT_READ_URI_PERMISSION} which grants temporary visibility for {@code openInputStream}.
     */
    private static Bundle requestScriptViaBroadcast(
            final Context context,
            final String pkg,
            final String processName,
            final String dataDirPath
    ) {
        Looper.prepare();
        final Looper looper = Looper.myLooper();
        final Handler handler = new Handler(looper);
        final String reqId = randomId();
        final java.util.concurrent.atomic.AtomicReference<Bundle> holder =
                new java.util.concurrent.atomic.AtomicReference<>();

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null) return;
                if (reqId.equals(i.getStringExtra("reqId")) && pkg.equals(i.getStringExtra("pkg"))) {
                    Bundle extras = i.getExtras();
                    if (extras != null) holder.set(new Bundle(extras));
                    if (looper != null) looper.quit();
                }
            }
        };
        IntentFilter filter = new IntentFilter(FridaScriptBuilder.ACTION_SCRIPT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter, null, handler);
            }
        } catch (Throwable t) {
            Log.e(TAG, "registerReceiver failed in " + pkg, t);
            return null;
        }
        try {
            handler.postDelayed(() -> {
                if (looper != null) looper.quit();
            }, FETCH_TIMEOUT_MS);
            Intent need = new Intent(FridaScriptBuilder.ACTION_NEED_SCRIPT);
            need.setPackage(FridaScriptBuilder.SHORTCUTX_PACKAGE);
            need.putExtra("pkg", pkg);
            need.putExtra("processName", processName);
            need.putExtra("dataDir", dataDirPath);
            need.putExtra("reqId", reqId);
            need.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(need);
            Looper.loop();
        } finally {
            try {
                context.unregisterReceiver(receiver);
            } catch (Throwable ignored) {
            }
            try {
                if (looper != null) looper.quit();
            } catch (Throwable ignored) {
            }
        }
        return holder.get();
    }

    private static String randomId() {
        byte[] bytes = new byte[8];
        new java.security.SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /**
     * Registers a pure-Java BroadcastReceiver on a dedicated background HandlerThread to receive
     * {@code FRIDA_CMD} and {@code FRIDA_CALLBACK_REPLY}, drop them atomically into mailbox dirs,
     * and ring the local Unix Domain Socket doorbell ({@code ipc.sock}) to wake the Frida JS loop
     * in &lt;1ms without busy polling.
     */
    private static void registerIpcReceiver(
            final Context context,
            final String pkg,
            final String bridgeToken,
            final File inboxDir,
            final File cbInboxDir,
            final File ipcSocketFile
    ) {
        try {
            HandlerThread ht = new HandlerThread("shortcutx-frida-ipc");
            ht.setDaemon(true);
            ht.start();
            sIpcThread = ht;
            Handler ipcHandler = new Handler(ht.getLooper());

            BroadcastReceiver recv = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null || intent.getAction() == null) return;
                    try {
                        String tok = intent.getStringExtra("token");
                        if (!tokenEquals(bridgeToken, tok)) return;
                        String action = intent.getAction();
                        boolean doorbellOnly = intent.getBooleanExtra("doorbell", false);
                        if (FridaScriptBuilder.ACTION_CMD.equals(action)) {
                            if (doorbellOnly) {
                                ringDoorbell(ipcSocketFile);
                                return;
                            }
                            String id = sanitizeId(intent.getStringExtra("id"));
                            if (id == null) return;
                            String method = intent.getStringExtra("method");
                            String owner = intent.getStringExtra("owner");
                            String argsJson = intent.getStringExtra("args");
                            JSONObject cmd = new JSONObject();
                            cmd.put("id", id);
                            cmd.put("token", bridgeToken);
                            cmd.put("owner", owner == null ? "" : owner);
                            cmd.put("method", method == null ? "" : method);
                            cmd.put("argsJson", argsJson == null ? "[]" : argsJson);
                            writeAtomic(new File(inboxDir, "cmd_" + id + ".json"),
                                    cmd.toString().getBytes(StandardCharsets.UTF_8), ".br.tmp");
                            touchDirty(inboxDir);
                            ringDoorbell(ipcSocketFile);
                        } else if (FridaScriptBuilder.ACTION_CALLBACK_REPLY.equals(action)) {
                            if (doorbellOnly) {
                                ringDoorbell(ipcSocketFile);
                                return;
                            }
                            String callId = sanitizeId(intent.getStringExtra("callId"));
                            String resp = intent.getStringExtra("resp");
                            if (callId == null || resp == null) return;
                            writeAtomic(new File(cbInboxDir, "reply_" + callId + ".json"),
                                    resp.getBytes(StandardCharsets.UTF_8), ".br.tmp");
                            touchDirty(cbInboxDir);
                            ringDoorbell(ipcSocketFile);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, pkg + " ipc onReceive error: " + t.getMessage());
                    }
                }
            };
            sIpcReceiver = recv;

            IntentFilter filter = new IntentFilter();
            filter.addAction(FridaScriptBuilder.ACTION_CMD);
            filter.addAction(FridaScriptBuilder.ACTION_CALLBACK_REPLY);
            Context appCtx = context.getApplicationContext();
            Context regCtx = appCtx != null ? appCtx : context;
            if (Build.VERSION.SDK_INT >= 33) {
                regCtx.registerReceiver(recv, filter, null, ipcHandler, Context.RECEIVER_EXPORTED);
            } else {
                regCtx.registerReceiver(recv, filter, null, ipcHandler);
            }
        } catch (Throwable t) {
            Log.e(TAG, pkg + " registerIpcReceiver failed: " + t.getMessage());
        }
    }

    /** Connects briefly to the in-process Unix domain socket to wake Frida JS's GLib epoll loop. */
    private static void ringDoorbell(File sockFile) {
        if (sockFile == null || !sockFile.exists()) return;
        try (LocalSocket sock = new LocalSocket()) {
            sock.connect(new LocalSocketAddress(
                    sockFile.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
        } catch (Throwable ignored) {
            // Gadget may still be booting or socket unavailable; fallback timer will pick up .dirty
        }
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
        final java.util.concurrent.CountDownLatch idle = new java.util.concurrent.CountDownLatch(1);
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
            idle.await(maxWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    private static void updateEarlyMarker(File dir, boolean early) {
        try {
            File marker = new File(dir, EARLY_MARKER);
            if (early) {
                if (!marker.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    marker.createNewFile();
                }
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

    private static void touchDirty(File dir) {
        try {
            File dirty = new File(dir, FridaScriptBuilder.DIRTY_FILE);
            if (!dirty.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dirty.createNewFile();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String sanitizeId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 64) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return null;
        }
        return s;
    }

    private static boolean tokenEquals(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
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
                    return; // already extracted & CRC verified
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
            if (target.exists() && !target.delete()) {
                // fall through to rename attempt
            }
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
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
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
