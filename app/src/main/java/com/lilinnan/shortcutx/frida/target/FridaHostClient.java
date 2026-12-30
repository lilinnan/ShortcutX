package com.lilinnan.shortcutx.frida.target;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaProtocol;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Target-side unified Binder client communicating with ShortcutX.
 *
 * <ul>
 *   <li>Performs authenticated {@code ContentProvider.call("request_script" / "rebind")} handshakes.</li>
 *   <li>Holds the {@code HostBinder} proxy (with {@code linkToDeath}) and exports a single
 *       {@code TargetBinder} for Host &rarr; Target frames.</li>
 *   <li>Implements {@link #callHostSync} completely without blocking any ShortcutX Binder thread:
 *       sends a normal oneway {@code callback} frame and awaits a target-side
 *       {@link CompletableFuture} that {@code TargetBinder} completes directly in Java when the
 *       host pushes back {@code cb_reply}.</li>
 *   <li>Listens for the stateless {@link FridaProtocol#ACTION_REBIND} wake poke so a restarted
 *       ShortcutX host re-establishes the Binder pair in ~5ms.</li>
 * </ul>
 */
final class FridaHostClient {

    private static final String TAG = "[ShortcutX-Frida] ";
    private static final long[] HANDSHAKE_RETRY_DELAYS_MS = {1500L, 3000L};
    private static final long REBIND_COOLDOWN_MS = 30_000L;

    private static final TargetBinder sTargetBinder = new TargetBinder();
    private static volatile FridaHostClient sActiveClient;

    private static final ThreadPoolExecutor PFD_EXECUTOR = new ThreadPoolExecutor(
            2, 4, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-pfd");
                t.setDaemon(true);
                return t;
            }
    );

    static {
        PFD_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private final Context mAppCtx;
    private final String mPkg;
    private final String mProcessName;
    private final String mBridgeToken;
    private final String mDataDirPath;
    private final String mSocketPath;

    private final Map<String, CompletableFuture<String>> mPendingSyncCallbacks = new ConcurrentHashMap<>();
    private final AtomicBoolean mRebindInFlight = new AtomicBoolean(false);
    private final Object mRebindSyncLock = new Object();

    private volatile FridaSocketBridge mSocketBridge;
    private volatile IBinder mHostBinder;
    private volatile IBinder.DeathRecipient mHostDeathRecipient;
    private volatile long mLastRebindFailMs = 0L;
    private volatile String mLastHelloData = "";
    private volatile HandlerThread mRebindThread;
    private volatile BroadcastReceiver mRebindReceiver;
    private volatile boolean mShutdown = false;

    FridaHostClient(Context context, String pkg, String processName, String bridgeToken,
                    String dataDirPath, String socketPath, IBinder initialHostBinder) {
        Context app = context.getApplicationContext();
        this.mAppCtx = app != null ? app : context;
        this.mPkg = pkg;
        this.mProcessName = processName;
        this.mBridgeToken = bridgeToken;
        this.mDataDirPath = dataDirPath;
        this.mSocketPath = socketPath;
        if (initialHostBinder != null) {
            bindHostBinder(initialHostBinder, false);
        }
    }

    static Bundle requestHandshakeWithRetry(Context context, String pkg, String processName,
                                            String dataDirPath, String socketPath) {
        Uri authority = Uri.parse("content://" + FridaProtocol.FRIDA_PROVIDER_AUTHORITY);
        for (int attempt = 0; ; attempt++) {
            try {
                Bundle extras = new Bundle();
                extras.putString("pkg", pkg);
                extras.putString("processName", processName);
                extras.putString("dataDir", dataDirPath);
                extras.putString("socketPath", socketPath);
                extras.putBinder(FridaProtocol.BINDER_KEY_TARGET, sTargetBinder);
                Bundle reply = context.getContentResolver().call(
                        authority, FridaProtocol.CALL_HANDSHAKE, null, extras);
                if (reply != null) return reply;
            } catch (Throwable t) {
                Log.w(TAG, pkg + " handshake attempt " + attempt + " failed: " + t.getMessage());
            }
            if (attempt >= HANDSHAKE_RETRY_DELAYS_MS.length) {
                Log.w(TAG, pkg + " (" + processName + ") handshake failed after retries");
                return null;
            }
            try {
                Thread.sleep(HANDSHAKE_RETRY_DELAYS_MS[attempt]);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    static String readOwnersPayload(Bundle reply) {
        if (reply == null) return "[]";
        String inline = reply.getString("ownersJson");
        if (inline != null && !inline.isEmpty()) return inline;
        ParcelFileDescriptor pfd = null;
        try {
            pfd = reply.getParcelable("ownersPfd");
        } catch (Throwable ignored) {
        }
        if (pfd != null) {
            String read = readPfdFully(pfd);
            closeQuietlyPfd(pfd);
            if (read != null && !read.isEmpty()) return read;
        }
        return "[]";
    }

    void attachBridge(FridaSocketBridge bridge) {
        this.mSocketBridge = bridge;
        sActiveClient = this;
        registerRebindReceiver();
    }

    void setLastHelloData(String data) {
        this.mLastHelloData = data == null ? "" : data;
    }

    boolean isHostConnected() {
        return mHostBinder != null;
    }

    void bindHostBinder(IBinder hostBinder, boolean notifyJs) {
        IBinder prev = mHostBinder;
        IBinder.DeathRecipient prevDr = mHostDeathRecipient;
        if (prev != null && prev != hostBinder && prevDr != null) {
            try {
                prev.unlinkToDeath(prevDr, 0);
            } catch (Throwable ignored) {
            }
        }
        mHostBinder = hostBinder;
        mHostDeathRecipient = null;
        if (hostBinder != null) {
            final IBinder bound = hostBinder;
            IBinder.DeathRecipient recipient = () -> {
                if (mHostBinder == bound) {
                    mHostBinder = null;
                    mLastRebindFailMs = 0L;
                    failAllPendingSyncCallbacks("ShortcutX 宿主进程已退出");
                    FridaSocketBridge sb = mSocketBridge;
                    if (sb != null) sb.enqueueTransportState(false);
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
        if (notifyJs) {
            FridaSocketBridge sb = mSocketBridge;
            if (sb != null) sb.enqueueTransportState(mHostBinder != null);
        }
    }

    private void registerRebindReceiver() {
        try {
            HandlerThread ht = new HandlerThread("shortcutx-frida-rebind");
            ht.setDaemon(true);
            ht.start();
            mRebindThread = ht;
            Handler handler = new Handler(ht.getLooper());

            BroadcastReceiver recv = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (mShutdown || intent == null || !FridaProtocol.ACTION_REBIND.equals(intent.getAction())) {
                        return;
                    }
                    String targetProc = intent.getStringExtra("process");
                    if (targetProc != null && !targetProc.trim().isEmpty()) {
                        String norm = FridaProtocol.normalizeProcessName(mPkg, targetProc);
                        if (!mProcessName.equals(norm)) return;
                    }
                    if (mHostBinder == null) {
                        // Host explicitly poked us: reset failure cooldown and rebind now.
                        mLastRebindFailMs = 0L;
                        triggerLazyRebind();
                    }
                }
            };
            mRebindReceiver = recv;
            IntentFilter filter = new IntentFilter(FridaProtocol.ACTION_REBIND);
            mAppCtx.registerReceiver(recv, filter, null, handler, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            Log.w(TAG, mProcessName + " registerRebindReceiver failed: " + t.getMessage());
        }
    }

    /** Lazy, rate-limited async Binder re-establishment (never wakes a stopped host unsolicited). */
    void triggerLazyRebind() {
        if (mShutdown || mHostBinder != null) return;
        long now = System.currentTimeMillis();
        if (now - mLastRebindFailMs < REBIND_COOLDOWN_MS) return;
        if (!mRebindInFlight.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                performRebindSync();
            } finally {
                mRebindInFlight.set(false);
            }
        }, "shortcutx-frida-rebind-rpc");
        t.setDaemon(true);
        t.start();
    }

    /** Synchronously establishes a fresh HostBinder if missing (used by {@link #callHostSync}). */
    private boolean ensureHostBinderSync() {
        if (mHostBinder != null) return true;
        synchronized (mRebindSyncLock) {
            if (mHostBinder != null) return true;
            return performRebindSync();
        }
    }

    private boolean performRebindSync() {
        if (mShutdown) return false;
        try {
            Bundle extras = new Bundle();
            extras.putString("pkg", mPkg);
            extras.putString("processName", mProcessName);
            extras.putString("dataDir", mDataDirPath);
            extras.putString("socketPath", mSocketPath);
            extras.putString("token", mBridgeToken);
            extras.putBinder(FridaProtocol.BINDER_KEY_TARGET, sTargetBinder);
            Uri authority = Uri.parse("content://" + FridaProtocol.FRIDA_PROVIDER_AUTHORITY);
            Bundle reply = mAppCtx.getContentResolver().call(
                    authority, FridaProtocol.CALL_REBIND, null, extras);
            IBinder hb = reply == null ? null : reply.getBinder(FridaProtocol.BINDER_KEY_HOST);
            if (hb == null) {
                mLastRebindFailMs = System.currentTimeMillis();
                return false;
            }
            mLastRebindFailMs = 0L;
            bindHostBinder(hb, true);
            try {
                JSONObject hello = new JSONObject();
                hello.put("type", "event");
                hello.put("eventType", "hello");
                hello.put("data", mLastHelloData);
                sendHostFrame(hello, null);
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            mLastRebindFailMs = System.currentTimeMillis();
            return false;
        }
    }

    /**
     * Sends a JSON frame over {@code HostBinder}. Automatically streams {@code bigField} through
     * an ephemeral PFD pipe when non-null.
     */
    boolean sendHostFrame(JSONObject frame, String bigField) {
        if (mShutdown || frame == null) return false;
        IBinder hb = mHostBinder;
        if (hb == null) return false;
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

    /**
     * Sends a frame to the host, lazily triggering a synchronous rebind first if needed for
     * important outbound frames (callbacks / non-heartbeat events).
     */
    boolean sendHostFrameWithRebind(JSONObject frame, String bigField) {
        if (mHostBinder == null) {
            triggerLazyRebind();
            if (mHostBinder == null && !ensureHostBinderSync()) {
                return false;
            }
        }
        return sendHostFrame(frame, bigField);
    }

    /**
     * Synchronous reverse RPC ({@code sx.callSync}) that holds <strong>zero</strong> ShortcutX
     * Binder threads: sends a normal asynchronous {@code callback} frame and awaits a target-side
     * {@link CompletableFuture} completed directly by {@link TargetBinder} on reply arrival.
     */
    String callHostSync(String owner, String ownerToken, String action,
                        String argsJson, String callId, int timeoutMs) {
        int timeout = timeoutMs <= 0 ? 8000 : Math.max(200, Math.min(60_000, timeoutMs));
        if (callId == null || callId.trim().isEmpty()) {
            return syncErrorJson("", "同步回调 callId 无效");
        }
        if (!ensureHostBinderSync()) {
            return syncErrorJson(callId, "无法连接 ShortcutX 宿主（Binder 通道未建立）");
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        mPendingSyncCallbacks.put(callId, future);
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "callback");
            msg.put("owner", owner == null ? "" : owner);
            msg.put("ownerToken", ownerToken == null ? "" : ownerToken);
            msg.put("mode", "call");
            msg.put("sync", true);
            msg.put("action", action == null ? "" : action);
            msg.put("callId", callId);
            msg.put("timeoutMs", timeout);
            String safeArgs = (argsJson == null || argsJson.isEmpty()) ? "[]" : argsJson;
            msg.put("argsJson", safeArgs);
            boolean big = safeArgs.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
            if (!sendHostFrame(msg, big ? "argsJson" : null)) {
                return syncErrorJson(callId, "发送同步回调帧到 ShortcutX 失败");
            }
            return future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            return syncErrorJson(callId, "等待 ShortcutX 同步回调超时 (" + timeout + "ms)");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return syncErrorJson(callId, "同步回调被中断");
        } catch (Throwable t) {
            return syncErrorJson(callId, "同步回调失败: " + t.getMessage());
        } finally {
            mPendingSyncCallbacks.remove(callId, future);
        }
    }

    /** Routes an incoming Host &rarr; Target frame: intercepts sync callback replies directly in Java. */
    private void onIncomingHostFrame(String json) {
        if (json == null || json.isEmpty()) return;
        if (!mPendingSyncCallbacks.isEmpty() && json.contains("\"cb_reply\"")) {
            try {
                JSONObject obj = new JSONObject(json);
                if ("cb_reply".equals(obj.optString("type", ""))) {
                    String callId = obj.optString("callId", "");
                    CompletableFuture<String> waiter = mPendingSyncCallbacks.remove(callId);
                    if (waiter != null) {
                        waiter.complete(obj.optString("resp", ""));
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        FridaSocketBridge sb = mSocketBridge;
        if (sb != null) {
            sb.enqueueToJs(json);
        }
    }

    private void failAllPendingSyncCallbacks(String reason) {
        for (Map.Entry<String, CompletableFuture<String>> e : mPendingSyncCallbacks.entrySet()) {
            CompletableFuture<String> f = mPendingSyncCallbacks.remove(e.getKey());
            if (f != null) {
                f.complete(syncErrorJson(e.getKey(), reason));
            }
        }
    }

    void shutdown() {
        mShutdown = true;
        if (sActiveClient == this) sActiveClient = null;
        failAllPendingSyncCallbacks("目标桥接已关闭");
        IBinder hb = mHostBinder;
        IBinder.DeathRecipient dr = mHostDeathRecipient;
        mHostBinder = null;
        mHostDeathRecipient = null;
        if (hb != null && dr != null) {
            try {
                hb.unlinkToDeath(dr, 0);
            } catch (Throwable ignored) {
            }
        }
        BroadcastReceiver recv = mRebindReceiver;
        mRebindReceiver = null;
        if (recv != null) {
            try {
                mAppCtx.unregisterReceiver(recv);
            } catch (Throwable ignored) {
            }
        }
        HandlerThread ht = mRebindThread;
        mRebindThread = null;
        if (ht != null) {
            try {
                ht.quitSafely();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class TargetBinder extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == FridaProtocol.TX_TARGET_FRAME) {
                String json = data.readString();
                FridaHostClient client = sActiveClient;
                if (client == null) {
                    Log.w(TAG, "TargetBinder dropped frame: client not ready");
                } else if (json != null) {
                    client.onIncomingHostFrame(json);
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
                final FridaHostClient client = sActiveClient;
                if (client == null) {
                    Log.w(TAG, "TargetBinder dropped PFD frame: client not ready");
                    closeQuietlyPfd(pfd);
                    return true;
                }
                if (meta != null && pfd != null) {
                    executePfd(() -> {
                        try {
                            String payload = readPfdFully(pfd);
                            if (payload == null) return;
                            JSONObject m = new JSONObject(meta);
                            String field = m.optString(FridaProtocol.BINDER_PFD_FIELD, "");
                            if (!field.isEmpty()) m.put(field, payload);
                            m.remove(FridaProtocol.BINDER_PFD_FIELD);
                            client.onIncomingHostFrame(m.toString());
                        } catch (Throwable ignored) {
                        } finally {
                            closeQuietlyPfd(pfd);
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

    private static void executePfd(Runnable task) {
        try {
            PFD_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Thread t = new Thread(task, "shortcutx-frida-pfd-fallback");
            t.setDaemon(true);
            t.start();
        }
    }

    private static String readPfdFully(ParcelFileDescriptor pfd) {
        if (pfd == null) return null;
        final int max = FridaProtocol.MAX_SOCKET_FRAME_BYTES;
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > max) {
                    Log.w(TAG, "readPfdFully exceeded limit " + max + " bytes; stream rejected");
                    return null;
                }
                bos.write(buf, 0, n);
            }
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

    private static void closeQuietlyPfd(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }

    private static String syncErrorJson(String callId, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", callId == null ? "" : callId);
            o.put("ok", false);
            o.put("error", msg == null ? "" : msg);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"同步回调传输失败\"}";
        }
    }
}
