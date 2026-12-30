package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Unified cross-process bidirectional IBinder channel (ShortcutX Host &harr; Target App).
 *
 * <ul>
 *   <li>Every incoming frame on {@code HostBinder} is authenticated by the kernel via
 *       {@link Binder#getCallingUid()} and dispatched directly as typed domain calls to
 *       {@link FridaRpcClient} / {@link FridaCallbackDispatcher} (zero fake {@code Intent}s).</li>
 *   <li>All frames are asynchronous/oneway on the host Binder pool: {@code sx.callSync} blocks
 *       only the target calling thread on a target-side {@code CompletableFuture}, holding
 *       <strong>zero</strong> ShortcutX Binder threads.</li>
 *   <li>Payloads exceeding {@link FridaProtocol#INLINE_PAYLOAD_LIMIT} stream through an ephemeral
 *       {@link ParcelFileDescriptor} pipe with a strict {@link FridaProtocol#MAX_SOCKET_FRAME_BYTES}
 *       cap (zero disk I/O).</li>
 * </ul>
 */
public final class FridaBinderChannel {

    private static final String TAG = "ShortcutX-FridaBinder";

    private static final ThreadPoolExecutor PFD_EXECUTOR = new ThreadPoolExecutor(
            2, 4, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-host-pfd");
                t.setDaemon(true);
                return t;
            }
    );

    static {
        PFD_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    private FridaBinderChannel() {
    }

    private static void executePfd(Runnable task) {
        try {
            PFD_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Thread t = new Thread(task, "shortcutx-frida-host-pfd-fallback");
            t.setDaemon(true);
            t.start();
        }
    }

    /** Creates an authenticated per-endpoint host Binder pinned to {@code expectedCallingUid}. */
    public static IBinder createHostBinder(Context context, String pkg, String processName,
                                           int userId, int expectedCallingUid) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        return new HostBinder(app, pkg, processName, userId, expectedCallingUid);
    }

    /** Creates a readable PFD pipe whose write end is fed asynchronously from {@code bytes}. */
    static ParcelFileDescriptor createReadPipe(byte[] bytes) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        writePipeAsync(pipe[1], bytes);
        return pipe[0];
    }

    /**
     * Host &rarr; target frame push. When {@code bigField} is non-null the named JSON field is
     * stripped from the metadata frame and streamed through a PFD pipe.
     *
     * @return {@code true} when delivered to the target's Binder.
     */
    public static boolean sendTargetFrame(Context context, String pkg, String processName,
                                          int userId, JSONObject frame, String bigField) {
        if (context == null || frame == null) return false;
        IBinder target = FridaEndpointRegistry.getTargetBinder(context, pkg, processName, userId);
        return sendTargetFrameDirect(target, pkg, processName, frame, bigField);
    }

    static boolean sendTargetFrameDirect(IBinder target, String pkg, String processName,
                                         JSONObject frame, String bigField) {
        if (target == null || frame == null) return false;
        try {
            if (bigField != null && frame.has(bigField)) {
                String payload = frame.optString(bigField, "");
                JSONObject meta = new JSONObject(frame.toString());
                meta.remove(bigField);
                meta.put(FridaProtocol.BINDER_PFD_FIELD, bigField);
                ParcelFileDescriptor readEnd = createReadPipe(payload.getBytes(StandardCharsets.UTF_8));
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
        private final int mExpectedCallingUid;

        HostBinder(Context app, String pkg, String processName, int userId, int expectedCallingUid) {
            mApp = app;
            mPkg = pkg;
            mProcessName = processName;
            mUserId = userId;
            mExpectedCallingUid = expectedCallingUid;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == FridaProtocol.TX_HOST_FRAME || code == FridaProtocol.TX_HOST_FRAME_PFD) {
                int callingUid = Binder.getCallingUid();
                if (mExpectedCallingUid > 0 && callingUid != mExpectedCallingUid) {
                    Log.w(TAG, "Rejected HostBinder tx from uid=" + callingUid
                            + " expected=" + mExpectedCallingUid + " pkg=" + mPkg);
                    return false;
                }
                final long ident = Binder.clearCallingIdentity();
                try {
                    if (code == FridaProtocol.TX_HOST_FRAME) {
                        handleIncomingFrame(data.readString(), null);
                    } else {
                        String meta = data.readString();
                        ParcelFileDescriptor pfd = readPfdIfPresent(data, meta);
                        String payload = pfd != null ? readPfdFully(pfd) : null;
                        closeQuietly(pfd);
                        handleIncomingFrame(meta, payload);
                    }
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "HostBinder onTransact error for " + mPkg + ": " + t.getMessage());
                    return true;
                } finally {
                    Binder.restoreCallingIdentity(ident);
                }
            }
            return super.onTransact(code, data, reply, flags);
        }

        private void handleIncomingFrame(String json, String pfdPayload) {
            if (json == null || json.isEmpty()) return;
            try {
                JSONObject msg = new JSONObject(json);
                String field = msg.optString(FridaProtocol.BINDER_PFD_FIELD, "");
                if (!field.isEmpty()) {
                    if (pfdPayload == null) {
                        Log.w(TAG, "Dropped PFD frame with unreadable/oversized payload for " + mPkg);
                        return;
                    }
                    msg.put(field, pfdPayload);
                    msg.remove(FridaProtocol.BINDER_PFD_FIELD);
                }
                String type = msg.optString("type", "");
                if ("ack".equals(type)) {
                    String id = msg.optString("id", "");
                    if (!id.isEmpty()) {
                        FridaRpcClient.onHostAck(mPkg, mProcessName, mUserId, id);
                    }
                } else if ("reply".equals(type)) {
                    String id = msg.optString("id", "");
                    if (!id.isEmpty()) {
                        FridaRpcClient.onHostReply(mPkg, mProcessName, mUserId, id, msg.optString("resp", ""));
                    }
                } else if ("event".equals(type)) {
                    FridaCallbackDispatcher.onHostEvent(
                            mApp, mPkg, mProcessName, mUserId,
                            msg.optString("eventType", ""),
                            msg.optString("data", ""));
                } else if ("callback".equals(type)) {
                    FridaCallbackDispatcher.onHostCallback(
                            mApp, mPkg, mProcessName, mUserId,
                            msg.optString("owner", ""),
                            msg.optString("ownerToken", ""),
                            msg.optString("mode", "emit"),
                            msg.optBoolean("sync", false),
                            msg.optString("action", ""),
                            msg.optString("callId", ""),
                            msg.optInt("timeoutMs", 0),
                            msg.optString("argsJson", "[]"));
                } else if ("log".equals(type)) {
                    Log.i("ShortcutX-Frida", mProcessName + ": " + msg.optString("text", ""));
                }
            } catch (Throwable t) {
                Log.w(TAG, "handleIncomingFrame error for " + mPkg + ": " + t.getMessage());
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

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) return;
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }
}
