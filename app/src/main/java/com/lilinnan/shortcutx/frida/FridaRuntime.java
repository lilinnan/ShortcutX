package com.lilinnan.shortcutx.frida;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Runs INSIDE a target App process (injected by LSPosed because the package is in
 * ShortcutX's scope). Mirrors the approach of com.fuck.iab / FKIAB:
 *
 * <ol>
 *   <li>On {@code Application.attachBaseContext}, ask ShortcutX (via explicit broadcast) for the
 *       handler script configured for this package.</li>
 *   <li>If a script exists: extract the bundled {@code libfrida-gadget.so} (Frida 17 runtime) from
 *       the ShortcutX APK into this App's code cache dir, write the gadget config + script next
 *       to it and {@code System.load()} it. No APK repackaging, no signature change.</li>
 *   <li>On {@code Application.onCreate}, wait briefly so the script is evaluated before the App
 *       starts running.</li>
 * </ol>
 *
 * <p>This class must stay self-contained: it is loaded into third-party App processes.</p>
 */
public final class FridaRuntime {

    private static final String TAG = "[ShortcutX-Frida] ";

    /** Entry inside the ShortcutX APK holding the arm64 Frida Gadget runtime. */
    public static final String GADGET_APK_ENTRY = "lib/arm64-v8a/libfrida-gadget.so";
    /** Library base name inside the target App's code cache (libfrida-gadget.so / .config.so / .script.so). */
    private static final String LIB_BASE = "libfrida-gadget";
    private static final String PAYLOAD_DIR = "shortcutx_frida";
    private static final long FETCH_TIMEOUT_MS = 2500;
    private static final long READY_TIMEOUT_MS = 1800;

    private static final java.util.concurrent.atomic.AtomicBoolean sStarted =
            new java.util.concurrent.atomic.AtomicBoolean(false);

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
            if (!lpparam.isFirstApplication) {
                return; // only the main process of the App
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
                        protected void beforeHookedMethod(MethodHookParam param) {
                            // attachBaseContext is declared on ContextWrapper; only care about the Application instance.
                            if (!(param.thisObject instanceof android.app.Application)) return;
                            final Context self = (Context) param.thisObject;
                            if (self != null && sStarted.compareAndSet(false, true)) {
                                try {
                                    startInjector(self, pkg, ready);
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
                            try {
                                ready.await(READY_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "onPackageLoaded error: " + t);
        }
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

    private static void startInjector(final Context context, final String pkg,
                                      final java.util.concurrent.CountDownLatch ready) {
        Thread t = new Thread(() -> {
            try {
                Bundle reply = requestScript(context, pkg);
                if (reply == null) {
                    // Timeout or ShortcutX not reachable: let the App start normally.
                    return;
                }
                String err = reply.getString("error");
                if (err != null && !err.isEmpty()) {
                    Log.w(TAG, pkg + " script error: " + err);
                }
                if (!reply.getBoolean("hasScript", false)) {
                    return;
                }
                String scriptUri = reply.getString("scriptUri");
                String script = reply.getString("script");
                String moduleApk = reply.getString("moduleApk");
                if (((scriptUri == null || scriptUri.isEmpty()) && (script == null || script.isEmpty()))
                        || moduleApk == null) {
                    Log.w(TAG, pkg + " missing script payload");
                    return;
                }
                if (!"arm64-v8a".equalsIgnoreCase(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "")) {
                    Log.w(TAG, "unsupported ABI, Frida runtime is arm64-v8a only");
                    return;
                }
                File dir = new File(context.getCodeCacheDir(), PAYLOAD_DIR);
                if (!dir.exists() && !dir.mkdirs()) {
                    Log.e(TAG, pkg + " cannot create " + dir);
                    return;
                }
                File lib = new File(dir, LIB_BASE + ".so");
                extractGadget(moduleApk, lib);
                writeAtomic(new File(dir, LIB_BASE + ".config.so"),
                        FridaScriptBuilder.buildGadgetConfigJson(LIB_BASE).getBytes(StandardCharsets.UTF_8));
                File scriptTarget = new File(dir, LIB_BASE + ".script.so");
                if (scriptUri != null && !scriptUri.isEmpty()) {
                    try (InputStream in = context.getContentResolver().openInputStream(android.net.Uri.parse(scriptUri))) {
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
                } else {
                    writeAtomic(scriptTarget, script.getBytes(StandardCharsets.UTF_8));
                }
                System.load(lib.getAbsolutePath());
                XposedBridge.log(TAG + "frida gadget loaded in " + pkg);
                // Keep this loader thread alive: the Gadget runtime schedules its JS timers /
                // callbacks relative to the thread that loaded it, so it must not die here.
                ready.countDown();
                while (true) {
                    try {
                        Thread.sleep(60_000L);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            } catch (Throwable e) {
                XposedBridge.log(TAG + "inject failed for " + pkg + ": " + e);
                XposedBridge.log(e);
            } finally {
                ready.countDown();
            }
        }, "shortcutx-frida-inject");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Asks ShortcutX for this package's built script and blocks (via a local Looper) until the
     * reply broadcast arrives or FETCH_TIMEOUT_MS elapses. Returns null on timeout.
     */
    private static Bundle requestScript(final Context context, final String pkg) throws Exception {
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

    private static void extractGadget(String moduleApk, File target) throws Exception {
        try (ZipFile zip = new ZipFile(moduleApk)) {
            ZipEntry entry = zip.getEntry(GADGET_APK_ENTRY);
            if (entry == null) {
                throw new IllegalStateException("ShortcutX APK 缺少 " + GADGET_APK_ENTRY);
            }
            if (target.isFile() && target.length() == entry.getSize()) {
                return; // already extracted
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
                // overwrite via rename is not always possible; fall through to rename attempt
            }
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IllegalStateException("无法写入 " + target);
            }
        }
    }

    private static void writeAtomic(File target, byte[] data) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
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

    private static String randomId() {
        byte[] bytes = new byte[8];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
