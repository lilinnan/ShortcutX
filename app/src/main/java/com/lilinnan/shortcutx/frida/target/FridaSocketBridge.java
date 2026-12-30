package com.lilinnan.shortcutx.frida.target;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaProtocol;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.CountDownLatch;

/**
 * In-process full-duplex length-prefixed JSON Unix Domain Socket bridge ({@code s.sock})
 * between compiled Target Java and Frida Gadget JS ({@code frida_bridge.js}).
 *
 * <p>Delivers the initial in-memory {@code bootstrap} owner scripts immediately upon socket
 * connection (zero secrets on disk), signals {@code readyLatch} on the first {@code hello} frame
 * for {@code // @early} synchronization, and relays all runtime frames to {@link FridaHostClient}.</p>
 */
final class FridaSocketBridge {

    private static final String TAG = "[ShortcutX-Frida] ";
    private static final int MAX_OUTBOUND_FRAMES = 512;

    private final String mProcessName;
    private final File mSocketFile;
    private final File mBridgeLogFile;
    private final FridaHostClient mHostClient;
    private final String mBootstrapOwnersJson;
    private final CountDownLatch mReadyLatch;

    private final Object mOutboundLock = new Object();
    private final ArrayDeque<String> mOutbound = new ArrayDeque<>();
    private volatile boolean mShutdown = false;
    private volatile boolean mBootstrapped = false;
    private volatile Thread mLoopThread;
    private volatile LocalSocket mActiveSocket;

    FridaSocketBridge(String processName, File socketFile, File bridgeLogFile,
                      FridaHostClient hostClient, String bootstrapOwnersJson,
                      CountDownLatch readyLatch) {
        this.mProcessName = processName;
        this.mSocketFile = socketFile;
        this.mBridgeLogFile = bridgeLogFile;
        this.mHostClient = hostClient;
        this.mBootstrapOwnersJson = (bootstrapOwnersJson == null || bootstrapOwnersJson.isEmpty())
                ? "[]" : bootstrapOwnersJson;
        this.mReadyLatch = readyLatch;
    }

    void start() {
        if (mShutdown) return;
        Thread loop = new Thread(this::runSocketLoop, "shortcutx-frida-sock");
        loop.setDaemon(true);
        mLoopThread = loop;
        loop.start();
    }

    void shutdown() {
        mShutdown = true;
        closeQuietly(mActiveSocket);
        Thread t = mLoopThread;
        if (t != null) t.interrupt();
        synchronized (mOutboundLock) {
            mOutbound.clear();
            mOutboundLock.notifyAll();
        }
        if (mReadyLatch != null) mReadyLatch.countDown();
    }

    void enqueueTransportState(boolean binderConnected) {
        enqueueToJs("{\"type\":\"transport\",\"binder\":" + binderConnected + "}");
    }

    void enqueueToJs(String json) {
        if (mShutdown || json == null) return;
        synchronized (mOutboundLock) {
            if (mOutbound.size() >= MAX_OUTBOUND_FRAMES) {
                boolean dropped = false;
                for (Iterator<String> it = mOutbound.iterator(); it.hasNext(); ) {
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

    private static boolean isDroppableFrame(String json) {
        return json != null && json.contains("\"type\":\"log\"");
    }

    private String peekOutbound(boolean[] interrupted) {
        synchronized (mOutboundLock) {
            while (mOutbound.isEmpty()) {
                if (mShutdown || Thread.currentThread().isInterrupted()) {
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

    private String buildBootstrapFrame() {
        try {
            JSONObject f = new JSONObject();
            f.put("type", "bootstrap");
            f.put("owners", new JSONArray(mBootstrapOwnersJson));
            return f.toString();
        } catch (Throwable t) {
            return "{\"type\":\"bootstrap\",\"owners\":[]}";
        }
    }

    private void runSocketLoop() {
        long backoffMs = 10L;
        while (!mShutdown && !Thread.currentThread().isInterrupted()) {
            LocalSocket sock = null;
            Thread writerThread = null;
            try {
                if (!mSocketFile.exists()) {
                    Thread.sleep(backoffMs);
                    backoffMs = Math.min(200L, backoffMs + 15L);
                    continue;
                }
                sock = new LocalSocket();
                sock.connect(new LocalSocketAddress(
                        mSocketFile.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
                mActiveSocket = sock;
                backoffMs = 25L;

                enqueueTransportState(mHostClient.isHostConnected());
                if (!mBootstrapped) {
                    enqueueToJs(buildBootstrapFrame());
                }

                final LocalSocket activeSock = sock;
                final DataOutputStream dos = new DataOutputStream(activeSock.getOutputStream());
                final DataInputStream dis = new DataInputStream(activeSock.getInputStream());

                writerThread = new Thread(() -> {
                    try {
                        while (!mShutdown && !Thread.currentThread().isInterrupted()) {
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
                            consumeOutbound(msg);
                        }
                    } catch (Throwable writeErr) {
                        closeQuietly(activeSock);
                    }
                }, "shortcutx-frida-sock-tx");
                writerThread.setDaemon(true);
                writerThread.start();

                while (!mShutdown && !Thread.currentThread().isInterrupted()) {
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
                // Gadget socket closed; reconnect shortly.
            } catch (Throwable t) {
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoffMs = Math.min(500L, backoffMs * 2L);
            } finally {
                if (writerThread != null) {
                    writerThread.interrupt();
                    try {
                        writerThread.join(150);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                closeQuietly(sock);
                if (mActiveSocket == sock) mActiveSocket = null;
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
                mHostClient.sendHostFrame(frame, null);
            } else if ("reply".equals(type)) {
                String id = msg.optString("id", "");
                String resp = msg.optString("resp", "");
                if (id.isEmpty()) return;
                JSONObject frame = new JSONObject();
                frame.put("type", "reply");
                frame.put("id", id);
                frame.put("resp", resp);
                boolean big = resp.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
                mHostClient.sendHostFrame(frame, big ? "resp" : null);
            } else if ("event".equals(type)) {
                String eventType = msg.optString("eventType", "");
                String data = msg.optString("data", "");
                if ("hello".equals(eventType)) {
                    mBootstrapped = true;
                    mHostClient.setLastHelloData(data);
                    if (mReadyLatch != null) mReadyLatch.countDown();
                }
                JSONObject frame = new JSONObject();
                frame.put("type", "event");
                frame.put("eventType", eventType);
                frame.put("data", data);
                if ("hello".equals(eventType) || "notify".equals(eventType) || "log".equals(eventType)) {
                    mHostClient.sendHostFrameWithRebind(frame, null);
                } else {
                    mHostClient.sendHostFrame(frame, null);
                }
            } else if ("callback".equals(type)) {
                String argsJson = msg.optString("argsJson", "[]");
                boolean bigArgs = argsJson.length() > FridaProtocol.INLINE_PAYLOAD_LIMIT;
                mHostClient.sendHostFrameWithRebind(msg, bigArgs ? "argsJson" : null);
            } else if ("log".equals(type)) {
                String text = msg.optString("text", "");
                appendBridgeLog(text);
                Log.i("ShortcutX-Frida", mProcessName + ": " + text);
            }
        } catch (Throwable t) {
            Log.w(TAG, mProcessName + " handleJsFrame error: " + t.getMessage());
        }
    }

    private void appendBridgeLog(String text) {
        try {
            FridaGadgetLoader.trimBridgeLog(mBridgeLogFile);
            try (FileOutputStream fos = new FileOutputStream(mBridgeLogFile, true)) {
                fos.write(("[log] " + text + "\n").getBytes(StandardCharsets.UTF_8));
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
