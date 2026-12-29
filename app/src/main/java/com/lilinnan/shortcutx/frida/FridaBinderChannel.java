package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * A-1 host-side Binder channel for the ShortcutX Frida bridge.
 *
 * <ul>
 *   <li>{@link #createHostBinder}: returns a per-endpoint Binder object handed to the target App
 *       during the authenticated {@code ContentProvider.call("request_script")} handshake.
 *       The target invokes it to deliver {@code ack / reply / event / callback} frames directly,
 *       including large payloads through a {@link ParcelFileDescriptor} pipe (zero disk I/O).</li>
 *   <li>{@link #sendTargetFrame}: host &rarr; target push using the target's Binder stored in
 *       {@link FridaEndpointRegistry} (small oneway frames, large payloads via PFD pipe).</li>
 *   <li>{@link #awaitSyncCallbackReply}: synchronous reverse callback used by {@code sx.callSync}
 *       — the target blocks on a Binder transaction while the host executes the callback and writes
 *       the response straight into the reply Parcel (no {@code cb_inbox} polling).</li>
 * </ul>
 */
public final class FridaBinderChannel {

    private static final String TAG = "ShortcutX-FridaBinder";
    /** R2-11: bounded daemon pool for PFD pipe writer tasks. */
    private static final java.util.concurrent.ThreadPoolExecutor PFD_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    2, 4, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64),
                    r -> {
                        Thread t = new Thread(r, "shortcutx-frida-host-pfd");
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
            Thread t = new Thread(task, "shortcutx-frida-host-pfd-fallback");
            t.setDaemon(true);
            t.start();
        }
    }

    private FridaBinderChannel() {
    }

    /** Creates the host Binder for one target endpoint and keeps context for frame dispatch. */
    public static IBinder createHostBinder(Context context, String pkg, String processName,
                                           int userId, String bridgeToken) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        return new HostBinder(app, pkg, processName, userId, bridgeToken);
    }

    /**
     * Host &rarr; target frame push. When {@code bigField} is non-null the named JSON field is
     * stripped from the metadata frame and streamed through a pipe to avoid Binder size limits.
     *
     * @return {@code true} when the frame was delivered to the target's Binder.
     */
    public static boolean sendTargetFrame(Context context, String pkg, String processName,
                                          JSONObject frame, String bigField) {
        if (context == null || frame == null) return false;
        IBinder target = FridaEndpointRegistry.getTargetBinder(context, pkg, processName);
        if (target == null) return false;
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
                Parcel reply = Parcel.obtain();
                try {
                    data.writeString(meta.toString());
                    data.writeParcelable(readEnd, 0);
                    return target.transact(FridaProtocol.TX_TARGET_FRAME_PFD, data, reply, 0);
                } finally {
                    data.recycle();
                    reply.recycle();
                    closeQuietly(readEnd);
                }
            } else {
                Parcel data = Parcel.obtain();
                try {
                    data.writeString(frame.toString());
                    return target.transact(FridaProtocol.TX_TARGET_FRAME, data, null,
                            IBinder.FLAG_ONEWAY);
                } finally {
                    data.recycle();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "sendTargetFrame failed for " + pkg + " (" + processName + "): " + t.getMessage());
            return false;
        }
    }

    private static final class HostBinder extends Binder {
        private final Context mApp;
        private final String mPkg;
        private final String mProcessName;
        private final int mUserId;
        private final String mBridgeToken;

        HostBinder(Context app, String pkg, String processName, int userId, String bridgeToken) {
            mApp = app;
            mPkg = pkg;
            mProcessName = processName;
            mUserId = userId;
            mBridgeToken = bridgeToken;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            try {
                if (code == FridaProtocol.TX_HOST_FRAME) {
                    String json = data.readString();
                    handleIncomingFrame(json, null);
                    return true;
                }
                if (code == FridaProtocol.TX_HOST_FRAME_PFD) {
                    String meta = data.readString();
                    ParcelFileDescriptor pfd = readPfdIfPresent(data, meta);
                    String payload = pfd != null ? readPfdFully(pfd) : null;
                    closeQuietly(pfd);
                    handleIncomingFrame(meta, payload);
                    return true;
                }
                if (code == FridaProtocol.TX_HOST_SYNC_CALLBACK) {
                    String meta = data.readString();
                    ParcelFileDescriptor pfd = readPfdIfPresent(data, meta);
                    String resp;
                    try {
                        resp = handleSyncCallback(meta, pfd);
                    } catch (Throwable t) {
                        resp = "{\"id\":\"\",\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t.getMessage())) + "}";
                    } finally {
                        closeQuietly(pfd);
                    }
                    if (reply != null) {
                        reply.writeNoException();
                        if (resp != null && resp.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT) {
                            // R2-6: large sync reply goes through a PFD pipe to stay under the
                            // 1MB Binder transaction buffer limit.
                            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                            final ParcelFileDescriptor readEnd = pipe[0];
                            writePipeAsync(pipe[1], resp.getBytes(StandardCharsets.UTF_8));
                            reply.writeInt(1);
                            reply.writeParcelable(readEnd, 0);
                            // Keep the host fd valid until Binder marshals the reply; the target
                            // holds its own duplicated fd afterwards.
                            try {
                                new android.os.Handler(android.os.Looper.getMainLooper())
                                        .postDelayed(() -> closeQuietly(readEnd), 5000L);
                            } catch (Throwable ignored) {
                            }
                        } else {
                            reply.writeInt(0);
                            reply.writeString(resp == null ? "" : resp);
                        }
                    }
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "HostBinder onTransact error: " + t.getMessage());
            }
            return super.onTransact(code, data, reply, flags);
        }

        private String token() {
            if (mBridgeToken != null && !mBridgeToken.isEmpty()) return mBridgeToken;
            return FridaStore.getBridgeToken(mApp, mPkg);
        }

        private Intent baseIntent(String action) {
            Intent intent = new Intent(action);
            intent.putExtra("pkg", mPkg);
            intent.putExtra("process", mProcessName);
            intent.putExtra("token", token() == null ? "" : token());
            intent.putExtra("userId", mUserId);
            return intent;
        }

        private void handleIncomingFrame(String json, String pfdPayload) {
            if (json == null) return;
            try {
                JSONObject msg = new JSONObject(json);
                String field = msg.optString(FridaProtocol.BINDER_PFD_FIELD, "");
                if (!field.isEmpty()) {
                    if (pfdPayload != null) msg.put(field, pfdPayload);
                    msg.remove(FridaProtocol.BINDER_PFD_FIELD);
                }
                String type = msg.optString("type", "");
                if ("ack".equals(type) || "reply".equals(type)) {
                    Intent intent = baseIntent(FridaProtocol.ACTION_REPLY);
                    String id = msg.optString("id", "");
                    if (id.isEmpty()) return;
                    intent.putExtra("id", id);
                    if ("ack".equals(type)) {
                        intent.putExtra("ack", true);
                    } else {
                        intent.putExtra("resp", msg.optString("resp", ""));
                    }
                    FridaRpcClient.handleReplyBroadcast(mApp, intent);
                } else if ("event".equals(type)) {
                    Intent intent = baseIntent(FridaProtocol.ACTION_EVENT);
                    intent.putExtra("type", msg.optString("eventType", ""));
                    intent.putExtra("data", msg.optString("data", ""));
                    FridaCallbackDispatcher.handleEventIntent(mApp, intent, null);
                } else if ("callback".equals(type)) {
                    Intent intent = baseIntent(FridaProtocol.ACTION_CALLBACK);
                    intent.putExtra("owner", msg.optString("owner", ""));
                    intent.putExtra("ownerToken", msg.optString("ownerToken", ""));
                    intent.putExtra("mode", msg.optString("mode", "emit"));
                    intent.putExtra("sync", msg.optBoolean("sync", false));
                    intent.putExtra("action", msg.optString("action", ""));
                    intent.putExtra("callId", msg.optString("callId", ""));
                    intent.putExtra("timeoutMs", msg.optInt("timeoutMs", 0));
                    intent.putExtra("args", msg.optString("argsJson", "[]"));
                    FridaCallbackDispatcher.handleCallbackIntent(mApp, intent, null);
                } else if ("log".equals(type)) {
                    Log.i("ShortcutX-Frida", mProcessName + ": " + msg.optString("text", ""));
                }
            } catch (Throwable t) {
                Log.w(TAG, "handleIncomingFrame error for " + mPkg + ": " + t.getMessage());
            }
        }

        private String handleSyncCallback(String meta, ParcelFileDescriptor pfd) {
            int fallbackTimeout = 8000;
            try {
                JSONObject msg = new JSONObject(meta);
                String field = msg.optString(FridaProtocol.BINDER_PFD_FIELD, "");
                String argsJson = msg.optString("argsJson", "[]");
                if (!field.isEmpty() && pfd != null) {
                    argsJson = readPfdFully(pfd);
                }
                if (argsJson == null || argsJson.trim().isEmpty()) argsJson = "[]";
                String owner = FridaProtocol.safeTrim(msg.optString("owner", ""));
                String ownerToken = msg.optString("ownerToken", "");
                String action = FridaProtocol.safeTrim(msg.optString("action", ""));
                String callId = FridaProtocol.safeTrim(msg.optString("callId", ""));
                int timeoutMs = msg.optInt("timeoutMs", fallbackTimeout);
                fallbackTimeout = timeoutMs > 0 ? timeoutMs : fallbackTimeout;
                return FridaCallbackDispatcher.awaitSyncCallbackReply(
                        mApp, mPkg, mProcessName, mUserId, token(),
                        owner, ownerToken, action, callId, timeoutMs, argsJson);
            } catch (Throwable t) {
                Log.w(TAG, "handleSyncCallback error: " + t.getMessage());
                return "{\"id\":\"\",\"ok\":false,\"error\":\"宿主同步回调处理异常\"}";
            }
        }
    }

    private static ParcelFileDescriptor readPfdIfPresent(Parcel data, String meta) {
        try {
            JSONObject m = new JSONObject(meta);
            if (m.optString(FridaProtocol.BINDER_PFD_FIELD, "").isEmpty()) return null;
        } catch (Throwable t) {
            return null;
        }
        try {
            return data.readParcelable(ParcelFileDescriptor.class.getClassLoader());
        } catch (Throwable t) {
            return null;
        }
    }

    static String readPfdFully(ParcelFileDescriptor pfd) {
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

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }
}
