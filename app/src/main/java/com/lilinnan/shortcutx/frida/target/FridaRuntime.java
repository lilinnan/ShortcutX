package com.lilinnan.shortcutx.frida.target;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaProtocol;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Slim Xposed entry point running inside a hooked target App process.
 *
 * <p>Strictly isolated in {@code com.lilinnan.shortcutx.frida.target} (only references shared
 * {@link FridaProtocol} and {@link com.lilinnan.shortcutx.frida.FridaScriptBuilder}; never
 * touches ShortcutX host-only classes). Delegates to focused components:</p>
 * <ul>
 *   <li>{@link FridaGadgetLoader}: APK Gadget &amp; secret-free static runtime cache</li>
 *   <li>{@link FridaHostClient}: authenticated Binder channel &amp; zero-host-block {@code callHostSync}</li>
 *   <li>{@link FridaSocketBridge}: in-process full-duplex {@code s.sock} &amp; in-memory {@code bootstrap}</li>
 * </ul>
 */
public final class FridaRuntime {

    private static final String TAG = "[ShortcutX-Frida] ";
    private static final long READY_TIMEOUT_MS = 1800L;
    private static final long READY_TIMEOUT_COLD_MS = 5000L;

    private static volatile String sModulePath;
    private static final AtomicBoolean sStarted = new AtomicBoolean(false);
    private static volatile FridaHostClient sHostClient;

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
            if (!lpparam.isFirstApplication) {
                return;
            }
            String rawProcName = lpparam.processName == null ? "" : lpparam.processName.trim();
            if (!rawProcName.isEmpty() && !pkg.equals(rawProcName) && !rawProcName.startsWith(pkg + ":")) {
                return;
            }
            if (!Process.is64Bit()) {
                return;
            }

            final String processName = FridaProtocol.normalizeProcessName(pkg, lpparam.processName);
            final boolean isMainProcess = pkg.equals(processName);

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
                            unhookQuietly(attachUnhookRef.getAndSet(null));
                            if (!isMainProcess && !FridaGadgetLoader.isChildProcessAllowedLocally(self, pkg, processName)) {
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
                                File rootDir = FridaGadgetLoader.resolveRootDir(self);
                                if (!new File(rootDir, FridaProtocol.EARLY_MARKER).exists()) return;
                                File rootLib = new File(rootDir, FridaGadgetLoader.LIB_BASE + ".so");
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

    /** Called synchronously from {@code frida_bridge.js} ({@code sx.callSync}). */
    public static String callHostSync(String owner, String ownerToken, String action,
                                      String argsJson, String callId, int timeoutMs) {
        FridaHostClient client = sHostClient;
        if (client == null) {
            return "{\"id\":\"" + (callId == null ? "" : callId) + "\",\"ok\":false,\"error\":\"Frida 宿主桥接未就绪\"}";
        }
        return client.callHostSync(owner, ownerToken, action, argsJson, callId, timeoutMs);
    }

    private static void startInjector(final Context context, final String pkg, final String processName,
                                      final boolean isMainProcess, final CountDownLatch ready) {
        Thread t = new Thread(() -> {
            FridaHostClient clientCreated = null;
            FridaSocketBridge bridgeCreated = null;
            boolean gadgetLoaded = false;
            try {
                File rootDir = FridaGadgetLoader.resolveRootDir(context);
                File dataDir = FridaGadgetLoader.resolveProcessDataDir(context, pkg, processName, isMainProcess);
                File socketFile = FridaGadgetLoader.resolveSafeSocketFile(context, dataDir, processName);

                Bundle reply = FridaHostClient.requestHandshakeWithRetry(
                        context, pkg, processName, dataDir.getAbsolutePath(), socketFile.getAbsolutePath());
                if (reply == null) {
                    ready.countDown();
                    return;
                }
                String err = reply.getString("error");
                boolean noError = err == null || err.isEmpty();
                if (!noError) {
                    Log.w(TAG, pkg + " (" + processName + ") handshake error: " + err);
                }
                if (isMainProcess && noError) {
                    ArrayList<String> procs = reply.getStringArrayList("processes");
                    if (rootDir.exists() || (procs != null && !procs.isEmpty())) {
                        if (!rootDir.exists()) //noinspection ResultOfMethodCallIgnored
                            rootDir.mkdirs();
                        FridaGadgetLoader.updateProcessesMarker(rootDir, procs);
                    }
                }
                if (!reply.getBoolean("hasScript", false)) {
                    if (isMainProcess && noError) {
                        ArrayList<String> procs = reply.getStringArrayList("processes");
                        FridaGadgetLoader.updateEarlyMarker(rootDir, reply.getBoolean("early", false));
                        if (reply.getBoolean("cleanupRuntime", false)
                                && (procs == null || procs.isEmpty())) {
                            FridaGadgetLoader.cleanupRuntimeDir(rootDir);
                        }
                    }
                    ready.countDown();
                    return;
                }

                String bridgeToken = reply.getString("token");
                String expectedGadgetMeta = reply.getString("gadgetMeta");
                String expectedRuntimeMeta = reply.getString("runtimeMeta");
                String ownersJson = FridaHostClient.readOwnersPayload(reply);
                String replyModuleApk = reply.getString("moduleApk");
                String moduleApk = null;
                if (sModulePath != null && !sModulePath.isEmpty() && new File(sModulePath).isFile()) {
                    moduleApk = sModulePath;
                } else if (FridaProtocol.isTrustedModuleApk(replyModuleApk) && new File(replyModuleApk).isFile()) {
                    moduleApk = replyModuleApk;
                }
                if (bridgeToken == null || bridgeToken.isEmpty()) {
                    Log.w(TAG, pkg + " handshake missing token");
                    ready.countDown();
                    return;
                }

                FridaGadgetLoader.prepareDirectories(rootDir, dataDir);
                boolean early = reply.getBoolean("early", false);
                if (isMainProcess) {
                    FridaGadgetLoader.updateEarlyMarker(rootDir, early);
                }

                File loadLib = FridaGadgetLoader.ensureGadgetReady(
                        moduleApk, rootDir, dataDir, isMainProcess, expectedGadgetMeta);
                FridaGadgetLoader.ensureStaticRuntime(
                        moduleApk, rootDir, dataDir, pkg, processName, socketFile, expectedRuntimeMeta);

                IBinder hostBinder = null;
                try {
                    hostBinder = reply.getBinder(FridaProtocol.BINDER_KEY_HOST);
                } catch (Throwable ignored) {
                }

                clientCreated = new FridaHostClient(
                        context, pkg, processName, bridgeToken,
                        dataDir.getAbsolutePath(), socketFile.getAbsolutePath(), hostBinder);
                bridgeCreated = new FridaSocketBridge(
                        processName, socketFile, new File(dataDir, "bridge.log"),
                        clientCreated, ownersJson, ready);
                sHostClient = clientCreated;
                clientCreated.attachBridge(bridgeCreated);

                if (!early) {
                    waitForFirstFrameIdle(1200);
                }
                // Remove any stale socket file from a crashed run before Gadget binds s.sock.
                if (socketFile.exists()) //noinspection ResultOfMethodCallIgnored
                    socketFile.delete();

                System.load(loadLib.getAbsolutePath());
                gadgetLoaded = true;
                XposedBridge.log(TAG + "frida gadget loaded in " + pkg + " (" + processName + ")");
                // ready.countDown() will fire when JS finishes in-memory bootstrap and emits hello.
                bridgeCreated.start();
            } catch (Throwable e) {
                if (!gadgetLoaded) {
                    try {
                        if (bridgeCreated != null) bridgeCreated.shutdown();
                    } catch (Throwable ignored) {
                    }
                    try {
                        if (clientCreated != null) clientCreated.shutdown();
                    } catch (Throwable ignored) {
                    }
                    if (sHostClient == clientCreated) sHostClient = null;
                    ready.countDown();
                }
                XposedBridge.log(TAG + "inject failed for " + pkg + " (" + processName + "): " + e);
                XposedBridge.log(e);
            }
        }, "shortcutx-frida-inject");
        t.setDaemon(true);
        t.start();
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

    private static void unhookQuietly(XC_MethodHook.Unhook unhook) {
        if (unhook != null) {
            try {
                unhook.unhook();
            } catch (Throwable ignored) {
            }
        }
    }
}
