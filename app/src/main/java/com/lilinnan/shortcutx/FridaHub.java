package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.data.ScriptStore;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.lilinnan.shortcutx.frida.FridaRuntime;
import com.lilinnan.shortcutx.frida.FridaScriptBuilder;
import com.lilinnan.shortcutx.frida.FridaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * ShortcutX host-process hub for the per-script isolated bidirectional Frida bridge:
 * <ul>
 *   <li><b>Forward RPC (ShortcutX &rarr; Target App)</b>: sends {@code FRIDA_CMD} explicit
 *       broadcast with lightweight {@code ack} + single-fetch {@code replyFile} pointer for large
 *       payloads, eliminating unnecessary {@code su} polling storms. Falls back to per-command
 *       file mailbox + doorbell broadcast when frozen or &gt; 180KB.</li>
 *   <li><b>Reverse Callback &amp; RPC (Target App &rarr; ShortcutX)</b>: receives
 *       {@code FRIDA_CALLBACK} via {@link FridaScriptReceiver}, verifies both {@code bridgeToken}
 *       and {@code ownerToken}, delivers to non-destructive {@code waitEvent}/{@code subscribe}
 *       queues, skips redundant Rhino boots when an {@code emit} is consumed by a waiter with no
 *       callback handler, executes handlers on a bounded pool, detects synchronous AB-BA re-entry
 *       deadlocks, and replies without duplicate {@code su} writes.</li>
 *   <li><b>Hot Reload &amp; Multi-User</b>: supports live {@code __reload} without restarting the
 *       target App and tracks each package's runtime-reported {@code dataDir} and {@code pid}.</li>
 * </ul>
 */
public final class FridaHub {

    private static final String TAG = "ShortcutX-FridaHub";
    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final long ALIVE_WINDOW_MS = 30_000;
    private static final long FAST_ACK_WAIT_MS = 400;
    private static final long SU_POLL_INITIAL_MS = 500;
    private static final long SU_POLL_MAX_MS = 1000;
    private static final int MAX_CONCURRENT_CALLBACKS_PER_OWNER = 8;
    private static final int MAX_WAITER_QUEUE_SIZE = 128;
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final Pattern SAFE_CB_FILE_PATTERN = Pattern.compile("^cb_[a-zA-Z0-9_-]{1,64}\\.json$");
    private static final Pattern SAFE_REPLY_FILE_PATTERN = Pattern.compile("^reply_[a-zA-Z0-9_-]{1,64}\\.json$");

    private static final class Pending {
        final String pkg;
        final String token;
        final AtomicBoolean acked = new AtomicBoolean(false);
        final CountDownLatch ackOrResultLatch = new CountDownLatch(1);
        final CountDownLatch resultLatch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();

        Pending(String pkg, String token) {
            this.pkg = pkg;
            this.token = token;
        }

        void markAck() {
            if (acked.compareAndSet(false, true)) {
                ackOrResultLatch.countDown();
            }
        }

        void complete(String resp) {
            if (result.compareAndSet(null, resp)) {
                acked.set(true);
                ackOrResultLatch.countDown();
                resultLatch.countDown();
            }
        }
    }

    private static final class CallbackRequest {
        final String ownerScriptId;
        final String pkg;
        final String bridgeToken;
        final String action;
        final String mode; // "call" or "emit"
        final boolean sync;
        final String callId;
        final String argsJson;
        final int timeoutMs;
        final boolean consumedByWaiter;

        CallbackRequest(String ownerScriptId, String pkg, String bridgeToken, String action,
                        String mode, boolean sync, String callId, String argsJson,
                        int timeoutMs, boolean consumedByWaiter) {
            this.ownerScriptId = ownerScriptId;
            this.pkg = pkg;
            this.bridgeToken = bridgeToken;
            this.action = action;
            this.mode = mode;
            this.sync = sync;
            this.callId = callId;
            this.argsJson = argsJson;
            this.timeoutMs = timeoutMs;
            this.consumedByWaiter = consumedByWaiter;
        }
    }

    /**
     * Non-destructive event waiter: matching events are selectively extracted without discarding
     * unmatched events for other actions.
     */
    private static final class EventWaiter {
        final String key;
        final String runToken;
        final String ownerScriptId;
        final String pkg;
        final String boundFilter; // non-empty for explicit subscribe(pkg, filter), empty for shared waitEvent
        final ReentrantLock lock = new ReentrantLock();
        final Condition notEmpty = lock.newCondition();
        final LinkedList<JSONObject> events = new LinkedList<>();
        volatile boolean closed = false;

        EventWaiter(String key, String runToken, String ownerScriptId, String pkg, String boundFilter) {
            this.key = key;
            this.runToken = runToken;
            this.ownerScriptId = ownerScriptId;
            this.pkg = pkg;
            this.boundFilter = boundFilter == null ? "" : boundFilter.trim();
        }

        boolean acceptsAction(String action) {
            if (boundFilter.isEmpty() || "*".equals(boundFilter)) return true;
            return boundFilter.equals(action);
        }

        boolean offer(JSONObject evt) {
            String act = evt.optString("action", "");
            if (!acceptsAction(act)) return false;
            lock.lock();
            try {
                if (closed) return false;
                if (events.size() >= MAX_WAITER_QUEUE_SIZE) {
                    events.removeFirst();
                }
                events.addLast(evt);
                notEmpty.signalAll();
                return true;
            } finally {
                lock.unlock();
            }
        }

        JSONObject pollMatching(String filter, long timeoutMs) throws InterruptedException {
            String eff = (filter == null || filter.trim().isEmpty()) ? boundFilter : filter.trim();
            long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            lock.lock();
            try {
                while (!closed) {
                    JSONObject found = removeFirstMatchingLocked(eff);
                    if (found != null) return found;
                    if (nanos <= 0L) return null;
                    nanos = notEmpty.awaitNanos(nanos);
                }
                return null;
            } finally {
                lock.unlock();
            }
        }

        private JSONObject removeFirstMatchingLocked(String filter) {
            boolean matchAny = filter == null || filter.isEmpty() || "*".equals(filter);
            Iterator<JSONObject> it = events.iterator();
            while (it.hasNext()) {
                JSONObject e = it.next();
                if (matchAny || filter.equals(e.optString("action", ""))) {
                    it.remove();
                    return e;
                }
            }
            return null;
        }

        void close() {
            lock.lock();
            try {
                closed = true;
                events.clear();
                notEmpty.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private static final class SuResult {
        final int code;
        final String out;

        SuResult(int code, String out) {
            this.code = code;
            this.out = out;
        }
    }

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static final Map<String, CallbackRequest> PENDING_CALLBACKS = new ConcurrentHashMap<>();
    private static final Map<String, Semaphore> OWNER_SEMAPHORES = new ConcurrentHashMap<>();
    private static final Map<String, EventWaiter> EVENT_WAITERS = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_SEEN = new ConcurrentHashMap<>();
    private static final Map<String, Integer> PIDS = new ConcurrentHashMap<>();
    private static final Map<String, String> TABLES = new ConcurrentHashMap<>();
    private static final Map<String, String> PKG_DATA_DIRS = new ConcurrentHashMap<>();

    /** Tracks active synchronous reverse callbacks on the current thread to prevent AB-BA deadlocks. */
    private static final ThreadLocal<String> ACTIVE_SYNC_CALLBACK_PKG = new ThreadLocal<>();

    /** Bounded executor for reverse callbacks and async file reads (prevents unbounded thread OOM). */
    private static final ExecutorService CALLBACK_EXECUTOR = new ThreadPoolExecutor(
            2, 8, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "shortcutx-frida-cb");
                t.setDaemon(true);
                return t;
            }
    );

    private static boolean sReceiverRegistered = false;
    private static BroadcastReceiver sReceiver;

    private FridaHub() {
    }

    /** Records a target App's real runtime data directory (multi-user / HyperOS Dual Apps safe). */
    public static void recordPackageDataDir(String pkg, String dataDir) {
        if (pkg == null || pkg.trim().isEmpty() || dataDir == null || dataDir.trim().isEmpty()) return;
        String d = dataDir.trim();
        if (d.startsWith("/") && !d.contains("..")) {
            PKG_DATA_DIRS.put(pkg.trim(), d);
        }
    }

    /** Registers the dynamic reply receiver (manifest receiver handles EVENT & CALLBACK). */
    static synchronized void ensureReceiver(final Context context) {
        if (sReceiverRegistered) return;
        final Context app = context.getApplicationContext();
        sReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                try {
                    handleReplyBroadcast(app, intent);
                } catch (Throwable t) {
                    Log.e(TAG, "onReceive error", t);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(FridaScriptBuilder.ACTION_REPLY);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(sReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(sReceiver, filter);
            }
            sReceiverRegistered = true;
        } catch (Throwable t) {
            Log.e(TAG, "registerReceiver failed", t);
        }
    }

    private static void handleReplyBroadcast(Context app, Intent intent) {
        if (intent == null || !FridaScriptBuilder.ACTION_REPLY.equals(intent.getAction())) return;
        final String pkg = intent.getStringExtra("pkg");
        final String token = intent.getStringExtra("token");
        if (pkg == null || pkg.isEmpty() || !FridaStore.verifyBridgeToken(app, pkg, token)) {
            Log.w(TAG, "Ignored reply broadcast with invalid token from " + pkg);
            return;
        }
        final String id = intent.getStringExtra("id");
        if (id == null || id.isEmpty()) return;
        LAST_SEEN.put(pkg, System.currentTimeMillis());

        final Pending p = PENDING.get(id);
        if (p == null || !p.pkg.equals(pkg) || !FridaStore.tokenEquals(p.token, token)) return;

        // Lightweight ACK: target App confirmed receipt and started executing the handler
        if (intent.getBooleanExtra("ack", false)) {
            p.markAck();
            return;
        }

        // Large-payload pointer: read reply file once via root on worker thread
        final String replyFile = safeTrim(intent.getStringExtra("replyFile"));
        if (!replyFile.isEmpty()) {
            if (!SAFE_REPLY_FILE_PATTERN.matcher(replyFile).matches()) {
                Log.w(TAG, "Ignored unsafe replyFile: " + replyFile);
                return;
            }
            p.markAck();
            try {
                CALLBACK_EXECUTOR.execute(() -> {
                    String path = outboxDir(pkg) + "/" + replyFile;
                    String content = readAndDeleteTextViaRoot(path);
                    if (content != null && !content.isEmpty()) {
                        p.complete(content.trim());
                    }
                });
            } catch (RejectedExecutionException ree) {
                Log.w(TAG, "CALLBACK_EXECUTOR saturated for replyFile read");
            }
            return;
        }

        String resp = intent.getStringExtra("resp");
        if (resp != null) {
            p.complete(resp);
        }
    }

    /** Called by manifest-exported {@link FridaScriptReceiver} on {@code FRIDA_EVENT}. */
    static void handleEventIntent(Context app, Intent intent) {
        if (intent == null || !FridaScriptBuilder.ACTION_EVENT.equals(intent.getAction())) return;
        String pkg = intent.getStringExtra("pkg");
        String token = intent.getStringExtra("token");
        if (pkg == null || pkg.isEmpty() || !FridaStore.verifyBridgeToken(app, pkg, token)) {
            Log.w(TAG, "Ignored event broadcast with invalid token from " + pkg);
            return;
        }
        String type = intent.getStringExtra("type");
        String data = intent.getStringExtra("data");
        Long prevSeen = LAST_SEEN.get(pkg);
        LAST_SEEN.put(pkg, System.currentTimeMillis());
        if ("hello".equals(type)) {
            String oldTables = TABLES.get(pkg);
            try {
                JSONObject obj = new JSONObject(data == null ? "{}" : data);
                JSONObject tables = obj.optJSONObject("tables");
                if (tables != null) TABLES.put(pkg, tables.toString());
                int pid = obj.optInt("pid", 0);
                if (pid > 0) PIDS.put(pkg, pid);
                String dir = obj.optString("dir", "");
                if (!dir.isEmpty()) recordPackageDataDir(pkg, dir);
            } catch (Throwable ignored) {
            }
            boolean becameAlive = prevSeen == null || (System.currentTimeMillis() - prevSeen) > 15_000;
            String curTables = TABLES.get(pkg);
            if (becameAlive || (curTables != null && !curTables.equals(oldTables))) {
                ScriptStore.appendLog(app, "Frida 注入脚本已就绪 [" + pkg + "]");
            }
        } else if ("notify".equals(type)) {
            final String text = data == null ? "" : data;
            ScriptStore.appendLog(app, "Frida 通知 [" + pkg + "]: " + text);
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Toast.makeText(app, "Frida[" + pkg + "]: " + text, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            });
        } else if ("log".equals(type)) {
            ScriptStore.appendLog(app, "Frida [" + pkg + "]: " + (data == null ? "" : data));
        }
    }

    // ---------------------------------------------------------------------
    // Reverse Callback & Reverse RPC (Target App -> ShortcutX)
    // ---------------------------------------------------------------------

    static void handleCallbackIntent(
            final Context app,
            final Intent intent,
            final BroadcastReceiver.PendingResult pendingResult
    ) {
        Runnable task = () -> {
            try {
                if (intent == null) return;
                final String pkg = safeTrim(intent.getStringExtra("pkg"));
                final String bridgeToken = intent.getStringExtra("token");
                final String owner = safeTrim(intent.getStringExtra("owner"));
                final String ownerToken = intent.getStringExtra("ownerToken");
                final String mode = "call".equals(intent.getStringExtra("mode")) ? "call" : "emit";
                final boolean sync = intent.getBooleanExtra("sync", false);
                final String action = safeTrim(intent.getStringExtra("action"));
                final String callId = sanitizeId(intent.getStringExtra("callId"));
                final int timeoutMs = intent.getIntExtra("timeoutMs", 0);
                final String payloadFile = safeTrim(intent.getStringExtra("payloadFile"));
                String argsJson = intent.getStringExtra("args");

                if (pkg.isEmpty() || action.isEmpty()) return;
                if (!FridaStore.verifyBridgeToken(app, pkg, bridgeToken)) {
                    Log.w(TAG, "Rejected callback with invalid bridgeToken from " + pkg);
                    return;
                }
                if (owner.isEmpty() || !FridaStore.verifyOwnerToken(app, owner, pkg, ownerToken)) {
                    Log.w(TAG, "Rejected callback with invalid ownerToken from " + pkg + " owner=" + owner);
                    if ("call".equals(mode) && callId != null) {
                        sendCallbackReply(app, pkg, bridgeToken, callId,
                                callbackErrorJson(callId, "反向回调鉴权失败：脚本未绑定该应用或令牌失效"));
                    }
                    return;
                }

                LAST_SEEN.put(pkg, System.currentTimeMillis());

                if (!payloadFile.isEmpty()) {
                    if (!SAFE_CB_FILE_PATTERN.matcher(payloadFile).matches()) {
                        Log.w(TAG, "Rejected unsafe callback payloadFile: " + payloadFile);
                        if ("call".equals(mode) && callId != null) {
                            sendCallbackReply(app, pkg, bridgeToken, callId,
                                    callbackErrorJson(callId, "非法的回调负载文件名"));
                        }
                        return;
                    }
                    String filePath = outboxDir(pkg) + "/" + payloadFile;
                    String loaded = readAndDeleteTextViaRoot(filePath);
                    argsJson = loaded == null ? "[]" : loaded.trim();
                }
                if (argsJson == null || argsJson.trim().isEmpty()) {
                    argsJson = "[]";
                }

                boolean consumedByWaiter = "emit".equals(mode) && deliverToEventWaiters(owner, pkg, action, argsJson);

                // If an emit was already consumed by an active waitEvent/subscribe waiter and the
                // script declares no reverse callback handlers, skip starting ScriptRunnerService + Rhino.
                if ("emit".equals(mode) && consumedByWaiter
                        && !ScriptEngine.hasCallbackHandlerHint(app, owner)) {
                    return;
                }

                String taskId = newId();
                CallbackRequest req = new CallbackRequest(
                        owner, pkg, bridgeToken, action, mode, sync,
                        callId == null ? "" : callId, argsJson, timeoutMs, consumedByWaiter
                );
                PENDING_CALLBACKS.put(taskId, req);

                Intent svc = new Intent(app, ScriptRunnerService.class);
                svc.putExtra(ScriptRunnerService.EXTRA_FRIDA_CALLBACK_TASK_ID, taskId);
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        app.startForegroundService(svc);
                    } else {
                        app.startService(svc);
                    }
                } catch (Throwable fgsErr) {
                    Log.w(TAG, "startForegroundService blocked for Frida callback, running inline: " + fgsErr.getMessage());
                    executeCallbackTask(app, taskId);
                }
            } catch (Throwable t) {
                Log.e(TAG, "handleCallbackIntent error", t);
            } finally {
                if (pendingResult != null) {
                    try {
                        pendingResult.finish();
                    } catch (Throwable ignored) {
                    }
                }
            }
        };

        try {
            CALLBACK_EXECUTOR.execute(task);
        } catch (RejectedExecutionException ree) {
            Log.w(TAG, "Frida callback queue saturated, dropping callback");
            if (pendingResult != null) {
                try {
                    pendingResult.finish();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Executes one queued reverse callback task (called by {@link ScriptRunnerService} or fallback). */
    public static void executeCallbackTask(Context context, String taskId) {
        if (taskId == null || taskId.isEmpty()) return;
        CallbackRequest req = PENDING_CALLBACKS.remove(taskId);
        if (req == null) return;
        Context app = context.getApplicationContext();

        Semaphore sem = OWNER_SEMAPHORES.computeIfAbsent(
                req.ownerScriptId, k -> new Semaphore(MAX_CONCURRENT_CALLBACKS_PER_OWNER));
        boolean acquired = false;
        String prevSyncPkg = ACTIVE_SYNC_CALLBACK_PKG.get();
        try {
            acquired = sem.tryAcquire(5, TimeUnit.SECONDS);
            if (!acquired) {
                String msg = "脚本 [" + req.ownerScriptId + "] 并发反向回调过多，已限流";
                ScriptStore.appendLog(app, msg);
                if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                    sendCallbackReply(app, req.pkg, req.bridgeToken, req.callId,
                            callbackErrorJson(req.callId, msg));
                }
                return;
            }

            if (req.sync) {
                ACTIVE_SYNC_CALLBACK_PKG.set(req.pkg);
            }

            ScriptEngine.FridaCallbackResult cbRes = ScriptEngine.executeFridaCallbackSync(
                    app, req.ownerScriptId, req.pkg, req.action, req.mode,
                    req.callId, req.argsJson, req.consumedByWaiter);

            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                JSONObject resp = new JSONObject();
                resp.put("id", req.callId);
                resp.put("ok", cbRes.ok);
                if (cbRes.ok) {
                    resp.put("result", cbRes.resultValue == null ? JSONObject.NULL : cbRes.resultValue);
                } else {
                    resp.put("error", cbRes.error == null ? "回调执行失败" : cbRes.error);
                }
                sendCallbackReply(app, req.pkg, req.bridgeToken, req.callId, resp.toString());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                sendCallbackReply(app, req.pkg, req.bridgeToken, req.callId,
                        callbackErrorJson(req.callId, "回调执行被中断"));
            }
        } catch (Throwable t) {
            Log.e(TAG, "executeCallbackTask failed: " + t.getMessage(), t);
            if ("call".equals(req.mode) && !req.callId.isEmpty()) {
                sendCallbackReply(app, req.pkg, req.bridgeToken, req.callId,
                        callbackErrorJson(req.callId, String.valueOf(t.getMessage())));
            }
        } finally {
            if (prevSyncPkg == null) ACTIVE_SYNC_CALLBACK_PKG.remove();
            else ACTIVE_SYNC_CALLBACK_PKG.set(prevSyncPkg);
            if (acquired) sem.release();
        }
    }

    /** Simulates a reverse callback directly (for HTTP API debugging without restarting the target App). */
    public static String simulateCallback(
            Context context,
            String ownerScriptId,
            String pkg,
            String action,
            String mode,
            String argsJson
    ) {
        String normMode = "emit".equals(mode) ? "emit" : "call";
        String normArgs = (argsJson == null || argsJson.trim().isEmpty()) ? "[]" : argsJson.trim();
        String callId = "sim_" + newId();
        boolean consumed = "emit".equals(normMode) && deliverToEventWaiters(ownerScriptId, pkg, action, normArgs);
        ScriptEngine.FridaCallbackResult cbRes = ScriptEngine.executeFridaCallbackSync(
                context.getApplicationContext(), ownerScriptId, pkg, action, normMode, callId, normArgs, consumed);
        JSONObject out = new JSONObject();
        try {
            out.put("id", callId);
            out.put("ok", cbRes.ok);
            out.put("handled", cbRes.handled);
            out.put("elapsedMs", cbRes.elapsedMs);
            if (cbRes.output != null && !cbRes.output.isEmpty()) out.put("output", cbRes.output);
            if (cbRes.ok) {
                out.put("result", cbRes.resultValue == null ? JSONObject.NULL : cbRes.resultValue);
            } else {
                out.put("error", cbRes.error == null ? "" : cbRes.error);
            }
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    /**
     * Sends reverse callback reply back to target App.
     * For payloads &le; 180KB, sends explicit broadcast directly to {@link FridaRuntime}'s off-UI
     * HandlerThread receiver (which writes the file and rings {@code ipc.sock}) without spawning
     * a redundant {@code su} process. Falls back to Root file write + doorbell broadcast only when
     * payload &gt; 180KB or broadcast fails.
     */
    private static void sendCallbackReply(
            final Context app,
            final String pkg,
            final String bridgeToken,
            final String callId,
            final String respJson
    ) {
        if (respJson.length() <= FridaScriptBuilder.INLINE_PAYLOAD_LIMIT) {
            try {
                Intent reply = new Intent(FridaScriptBuilder.ACTION_CALLBACK_REPLY);
                reply.setPackage(pkg);
                reply.putExtra("token", bridgeToken);
                reply.putExtra("pkg", pkg);
                reply.putExtra("callId", callId);
                reply.putExtra("resp", respJson);
                app.sendBroadcast(reply);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "sendCallbackReply broadcast failed, falling back to root: " + t.getMessage());
            }
        }
        if (writeCallbackReplyFileViaRoot(pkg, callId, respJson)) {
            sendDoorbellBroadcast(app, pkg, bridgeToken, FridaScriptBuilder.ACTION_CALLBACK_REPLY);
        }
    }

    private static void sendDoorbellBroadcast(Context app, String pkg, String bridgeToken, String action) {
        try {
            Intent bell = new Intent(action);
            bell.setPackage(pkg);
            bell.putExtra("token", bridgeToken);
            bell.putExtra("pkg", pkg);
            bell.putExtra("doorbell", true);
            app.sendBroadcast(bell);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // Event Waiters & Explicit Subscriptions (non-destructive)
    // ---------------------------------------------------------------------

    private static String sharedWaiterKey(String runToken, String pkg) {
        return "shared::" + runToken + "::" + pkg;
    }

    private static boolean deliverToEventWaiters(String ownerScriptId, String pkg, String action, String argsJson) {
        boolean any = false;
        JSONObject evt = new JSONObject();
        try {
            JSONArray args;
            try {
                args = new JSONArray(argsJson);
            } catch (Throwable t) {
                args = new JSONArray();
            }
            evt.put("pkg", pkg);
            evt.put("owner", ownerScriptId);
            evt.put("action", action);
            evt.put("args", args);
            evt.put("data", args.length() > 0 ? args.opt(0) : JSONObject.NULL);
            evt.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        for (EventWaiter w : EVENT_WAITERS.values()) {
            if (w.pkg.equals(pkg) && w.ownerScriptId.equals(ownerScriptId)) {
                if (w.offer(evt)) {
                    any = true;
                }
            }
        }
        return any;
    }

    /** Registers a pre-emptive event subscription (call before {@code api.frida.call} to avoid races). */
    public static String createEventSubscription(
            String runToken,
            String ownerScriptId,
            String pkg,
            String actionFilter
    ) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty()
                || pkg == null || pkg.trim().isEmpty()) {
            return null;
        }
        String effectiveRunToken = (runToken == null || runToken.isEmpty())
                ? ("adhoc_" + Thread.currentThread().getId()) : runToken;
        String subKey = "sub::" + newId();
        EventWaiter waiter = new EventWaiter(
                subKey, effectiveRunToken, ownerScriptId.trim(), pkg.trim(), actionFilter);
        EVENT_WAITERS.put(subKey, waiter);
        return subKey;
    }

    public static JSONObject waitForSubscription(String subKey, int timeoutMs) {
        if (subKey == null || subKey.isEmpty()) return null;
        EventWaiter waiter = EVENT_WAITERS.get(subKey);
        if (waiter == null) return null;
        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(100, Math.min(120_000, timeoutMs));
        try {
            return waiter.pollMatching(null, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    public static void closeSubscription(String subKey) {
        if (subKey == null || subKey.isEmpty()) return;
        EventWaiter w = EVENT_WAITERS.remove(subKey);
        if (w != null) w.close();
    }

    public static JSONObject waitForEvent(
            String runToken,
            String ownerScriptId,
            String pkg,
            String actionFilter,
            int timeoutMs
    ) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty()) return null;
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String safeOwner = ownerScriptId.trim();
        String safePkg = pkg.trim();
        String effectiveRunToken = (runToken == null || runToken.isEmpty())
                ? ("adhoc_" + Thread.currentThread().getId()) : runToken;
        String key = sharedWaiterKey(effectiveRunToken, safePkg);
        EventWaiter waiter = EVENT_WAITERS.computeIfAbsent(
                key, k -> new EventWaiter(k, effectiveRunToken, safeOwner, safePkg, ""));
        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(100, Math.min(120_000, timeoutMs));
        try {
            return waiter.pollMatching(actionFilter, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (runToken == null || runToken.isEmpty()) {
                EventWaiter removed = EVENT_WAITERS.remove(key);
                if (removed != null) removed.close();
            }
        }
    }

    public static void closeWaitersByRunToken(String runToken) {
        if (runToken == null || runToken.isEmpty()) return;
        Iterator<Map.Entry<String, EventWaiter>> it = EVENT_WAITERS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, EventWaiter> e = it.next();
            if (runToken.equals(e.getValue().runToken)) {
                it.remove();
                e.getValue().close();
            }
        }
    }

    // ---------------------------------------------------------------------
    // Hot Reload & Early Marker Pre-sync
    // ---------------------------------------------------------------------

    /**
     * Hot-reloads all configured owner extensions inside an already-running target App without
     * restarting the App. Calls each script's {@code sx.onUnload} hooks before re-evaluating.
     */
    public static String reload(Context context, String ownerScriptId, String pkg, int timeoutMs) {
        if (pkg == null || pkg.trim().isEmpty()) return errorJson("包名不能为空");
        String trimmedPkg = pkg.trim();
        Context app = context.getApplicationContext();
        String bridgeToken = FridaStore.getBridgeToken(app, trimmedPkg);
        if (bridgeToken == null || bridgeToken.isEmpty()) {
            return errorJson("未找到 " + trimmedPkg + " 的 Frida 通信令牌，请先保存脚本并启动目标 App");
        }
        JSONArray owners = FridaStore.buildOwnerBundle(app, trimmedPkg, trimmedPkg, null, null);
        JSONObject payload = new JSONObject();
        try {
            payload.put("owners", owners);
            payload.put("replaceAll", true);
        } catch (Exception ignored) {
        }
        JSONArray args = new JSONArray();
        args.put(payload);
        String callerOwner = (ownerScriptId == null || ownerScriptId.trim().isEmpty())
                ? "__system" : ownerScriptId.trim();
        return callInternal(app, callerOwner, trimmedPkg, "__reload", args.toString(), timeoutMs, true);
    }

    /**
     * Best-effort async pre-sync of the target App's {@code .early} marker via Root so enabling
     * {@code // @early} takes effect on the very first restart instead of requiring two restarts.
     */
    public static void syncEarlyMarkerAsync(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        final String trimmedPkg = pkg.trim();
        final Context app = context.getApplicationContext();
        try {
            CALLBACK_EXECUTOR.execute(() -> {
                try {
                    boolean early = FridaStore.hasEarlyDirective(app, trimmedPkg);
                    String dir = payloadDir(trimmedPkg);
                    String marker = shQuote(dir + "/.early");
                    String d = shQuote(dir);
                    if (early) {
                        su("[ -d " + d + " ] && (: > " + marker + " && chmod 644 " + marker + ")", null);
                    } else {
                        su("[ -f " + marker + " ] && rm -f " + marker, null);
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // Forward RPC (ShortcutX -> Target App, strictly per-owner isolated)
    // ---------------------------------------------------------------------

    public static String call(Context context, String ownerScriptId, String pkg, String method, String argsJson, int timeoutMs) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty()) {
            return errorJson("请在已保存的脚本中调用 api.frida.call");
        }
        if (pkg == null || pkg.trim().isEmpty()) return errorJson("包名不能为空");
        if (method == null || method.trim().isEmpty()) return errorJson("处理函数名不能为空");
        return callInternal(context, ownerScriptId.trim(), pkg.trim(), method.trim(), argsJson, timeoutMs, false);
    }

    private static String callInternal(
            Context context,
            String ownerScriptId,
            String pkg,
            String method,
            String argsJson,
            int timeoutMs,
            boolean skipOwnerCheck
    ) {
        final Context app = context.getApplicationContext();
        ensureReceiver(app);

        // Guard against AB-BA distributed deadlock: calling back into `pkg` while `pkg` is blocked in sx.callSync
        String syncCallerPkg = ACTIVE_SYNC_CALLBACK_PKG.get();
        if (pkg.equals(syncCallerPkg)) {
            return errorJson("检测到同步重入死锁：目标 App [" + pkg
                    + "] 正阻塞在 sx.callSync 等待当前回调返回，无法再反向调用 api.frida.call(\"" + pkg
                    + "\")；请将目标 App 侧改为异步 sx.call");
        }

        if (!skipOwnerCheck && !FridaStore.hasOwnerScript(app, ownerScriptId, pkg)) {
            return errorJson("当前脚本未配置 " + pkg + " 的 Frida 扩展脚本");
        }
        String bridgeToken = FridaStore.getBridgeToken(app, pkg);
        if (bridgeToken == null || bridgeToken.isEmpty()) {
            return errorJson("未找到 " + pkg + " 的 Frida 通信令牌，请重新保存脚本并重启目标 App");
        }

        String normalizedArgs;
        try {
            normalizedArgs = (argsJson == null || argsJson.trim().isEmpty())
                    ? "[]" : new JSONArray(argsJson.trim()).toString();
        } catch (Throwable t) {
            return errorJson("argsJson 必须是 JSON 数组，例如 \"[1,\\\"abc\\\"]\"");
        }
        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(200, Math.min(120_000, timeoutMs));
        String id = newId();
        Pending pending = new Pending(pkg, bridgeToken);
        PENDING.put(id, pending);
        final long start = System.currentTimeMillis();
        final long deadline = start + timeout;
        try {
            // Fast path: explicit broadcast when payload fits safely inside Binder limit.
            if (normalizedArgs.length() <= FridaScriptBuilder.INLINE_PAYLOAD_LIMIT) {
                try {
                    Intent cmd = new Intent(FridaScriptBuilder.ACTION_CMD);
                    cmd.setPackage(pkg);
                    cmd.putExtra("token", bridgeToken);
                    cmd.putExtra("pkg", pkg);
                    cmd.putExtra("id", id);
                    cmd.putExtra("owner", ownerScriptId);
                    cmd.putExtra("method", method);
                    cmd.putExtra("args", normalizedArgs);
                    app.sendBroadcast(cmd);
                } catch (Throwable t) {
                    Log.w(TAG, "sendBroadcast failed: " + t.getMessage());
                }

                // Wait briefly for either final result OR lightweight ACK
                long waitMs = Math.min(FAST_ACK_WAIT_MS, Math.max(1, deadline - System.currentTimeMillis()));
                pending.ackOrResultLatch.await(waitMs, TimeUnit.MILLISECONDS);
                String resp = pending.result.get();
                if (resp != null) return resp;

                // Target App ACKed receipt -> it's alive and executing; wait cleanly with ZERO su polling!
                if (pending.acked.get()) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining > 0) {
                        pending.resultLatch.await(remaining, TimeUnit.MILLISECONDS);
                    }
                    String finalResp = pending.result.get();
                    if (finalResp != null) return finalResp;
                    // One final fallback check on outbox file in case reply broadcast was dropped
                    String fileResp = readAndDeleteTextViaRoot(outboxDir(pkg) + "/reply_" + id + ".json");
                    if (fileResp != null && !fileResp.isEmpty()) return fileResp.trim();
                    return errorJson("目标 App 已受理调用但 " + timeout + "ms 内未返回结果（处理函数耗时过长，或执行途中被系统冻结）");
                }
            }

            // Fallback / large-payload path: per-command file in inbox/cmd_<id>.json + doorbell + adaptive su poll
            String inbox = inboxDir(pkg);
            String replyPath = outboxDir(pkg) + "/reply_" + id + ".json";
            boolean cmdWritten = writeCmdFileViaRoot(inbox, id, bridgeToken, ownerScriptId, method, normalizedArgs);
            if (cmdWritten) {
                sendDoorbellBroadcast(app, pkg, bridgeToken, FridaScriptBuilder.ACTION_CMD);
            }

            long pollInterval = SU_POLL_INITIAL_MS;
            long nextSuPoll = System.currentTimeMillis() + pollInterval;
            while (System.currentTimeMillis() < deadline) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;

                // If ACK arrives mid-flight, stop su polling and just wait for result broadcast / replyFile pointer
                if (pending.acked.get()) {
                    pending.resultLatch.await(remaining, TimeUnit.MILLISECONDS);
                    String r = pending.result.get();
                    if (r != null) return r;
                    break;
                }

                long waitSlice = Math.min(120, remaining);
                if (pending.resultLatch.await(waitSlice, TimeUnit.MILLISECONDS)) {
                    String r = pending.result.get();
                    if (r != null) return r;
                }

                long now = System.currentTimeMillis();
                if (!pending.acked.get() && (now >= nextSuPoll || now >= deadline)) {
                    String fileResp = readAndDeleteTextViaRoot(replyPath);
                    if (fileResp != null && !fileResp.isEmpty()) {
                        return fileResp.trim();
                    }
                    pollInterval = Math.min(SU_POLL_MAX_MS, pollInterval + 250);
                    nextSuPoll = now + pollInterval;
                }
            }

            String lastCheck = readAndDeleteTextViaRoot(replyPath);
            if (lastCheck != null && !lastCheck.isEmpty()) return lastCheck.trim();

            String hint;
            if (!cmdWritten) {
                hint = "目标 App 未注入或未运行：请先启动目标 App（可调用 api.app.start），并确认已在 LSPosed/Vector 中把 "
                        + pkg + " 加入 ShortcutX 作用域；首次配置脚本后需重启目标 App";
            } else if (isAliveChecked(app, pkg)) {
                hint = "目标 App 已注入但 " + timeout + "ms 内未返回结果（处理函数可能耗时过长，或被系统冻结）";
            } else {
                hint = "目标 App 无响应：请确认目标 App 仍在运行（可调用 api.app.start 重新拉起），且已加入 ShortcutX 作用域";
            }
            return errorJson(hint);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorJson("调用被中断");
        } finally {
            PENDING.remove(id);
        }
    }

    private static String payloadDir(String pkg) {
        String recorded = PKG_DATA_DIRS.get(pkg);
        return (recorded != null && !recorded.isEmpty()) ? recorded : FridaScriptBuilder.defaultPayloadDir(pkg);
    }

    private static String inboxDir(String pkg) {
        return FridaScriptBuilder.inboxDirFromBase(payloadDir(pkg));
    }

    private static String outboxDir(String pkg) {
        return FridaScriptBuilder.outboxDirFromBase(payloadDir(pkg));
    }

    private static String cbInboxDir(String pkg) {
        return FridaScriptBuilder.cbInboxDirFromBase(payloadDir(pkg));
    }

    // ---------------------------------------------------------------------
    // Root file mailbox (per-command atomic files + .dirty marker)
    // ---------------------------------------------------------------------

    private static boolean writeCmdFileViaRoot(String inboxDir, String id, String token, String owner, String method, String argsJson) {
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("id", id);
            cmd.put("token", token);
            cmd.put("owner", owner);
            cmd.put("method", method);
            cmd.put("argsJson", argsJson);
            byte[] payload = cmd.toString().getBytes(StandardCharsets.UTF_8);
            String d = shQuote(inboxDir);
            String tmp = shQuote(inboxDir + "/cmd_" + id + ".su.tmp");
            String dst = shQuote(inboxDir + "/cmd_" + id + ".json");
            String dirty = shQuote(inboxDir + "/" + FridaScriptBuilder.DIRTY_FILE);
            String shell = "[ -d " + d + " ] && cat > " + tmp + " && chmod 644 " + tmp + " && mv -f " + tmp + " " + dst
                    + " && ([ -e " + dirty + " ] || (: > " + dirty + " && chmod 666 " + dirty + "))";
            SuResult r = su(shell, payload);
            if (r.code != 0) Log.w(TAG, "writeCmdFileViaRoot rc=" + r.code + " out=" + r.out);
            return r.code == 0;
        } catch (Throwable t) {
            Log.w(TAG, "writeCmdFileViaRoot failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean writeCallbackReplyFileViaRoot(String pkg, String callId, String respJson) {
        try {
            String dir = cbInboxDir(pkg);
            byte[] payload = respJson.getBytes(StandardCharsets.UTF_8);
            String d = shQuote(dir);
            String tmp = shQuote(dir + "/reply_" + callId + ".su.tmp");
            String dst = shQuote(dir + "/reply_" + callId + ".json");
            String dirty = shQuote(dir + "/" + FridaScriptBuilder.DIRTY_FILE);
            String shell = "[ -d " + d + " ] && cat > " + tmp + " && chmod 644 " + tmp + " && mv -f " + tmp + " " + dst
                    + " && ([ -e " + dirty + " ] || (: > " + dirty + " && chmod 666 " + dirty + "))";
            SuResult r = su(shell, payload);
            return r.code == 0;
        } catch (Throwable t) {
            Log.w(TAG, "writeCallbackReplyFileViaRoot failed: " + t.getMessage());
            return false;
        }
    }

    private static String readTextViaRoot(String path) {
        SuResult r = su("cat " + shQuote(path) + " 2>/dev/null", null);
        if (r.code != 0 || r.out.isEmpty()) return null;
        return r.out;
    }

    private static String readAndDeleteTextViaRoot(String path) {
        String q = shQuote(path);
        SuResult r = su("if [ -f " + q + " ]; then cat " + q + " && rm -f " + q + "; fi", null);
        if (r.code != 0 || r.out.isEmpty()) return null;
        return r.out;
    }

    private static SuResult su(String cmd, byte[] stdin) {
        SuResult r = execSu(new String[]{"su", "--mount-master", "-c", cmd}, stdin);
        if (r.code != 0 && (r.out.contains("unknown option") || r.out.contains("invalid option")
                || r.out.contains("Usage:") || r.out.contains("usage:"))) {
            r = execSu(new String[]{"su", "-c", cmd}, stdin);
        }
        return r;
    }

    private static SuResult execSu(String[] argv, byte[] stdin) {
        Process p = null;
        try {
            p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            try (OutputStream os = p.getOutputStream()) {
                if (stdin != null && stdin.length > 0) {
                    os.write(stdin);
                    os.flush();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            int code = p.waitFor();
            return new SuResult(code, new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new SuResult(-1, "");
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String shQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\\''")) + "'";
    }

    // ---------------------------------------------------------------------
    // Liveness (single and batched)
    // ---------------------------------------------------------------------

    /** Memory-only liveness (safe to call from UI thread). */
    static boolean isAlive(Context context, String pkg) {
        Long ts = LAST_SEEN.get(pkg);
        return ts != null && (System.currentTimeMillis() - ts) < ALIVE_WINDOW_MS;
    }

    /** Liveness check combining process existence (pidof), memory cache, and alive.json (call off UI thread). */
    static boolean isAliveChecked(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim();
        SuResult pr = su("pidof " + shQuote(safePkg), null);
        if (pr.code != 0 || pr.out == null || pr.out.trim().isEmpty()) {
            LAST_SEEN.remove(safePkg);
            PIDS.remove(safePkg);
            return false;
        }
        updatePidFromPidof(safePkg, pr.out);
        if (isAlive(context, safePkg)) return true;
        return checkAliveFile(safePkg);
    }

    /** Batched pidof check for multiple packages in a single {@code su} call. */
    private static Set<String> batchRunningPackages(List<String> pkgs) {
        Set<String> running = new HashSet<>();
        if (pkgs == null || pkgs.isEmpty()) return running;
        StringBuilder cmd = new StringBuilder();
        for (String pkg : pkgs) {
            if (pkg == null || pkg.trim().isEmpty()) continue;
            String q = shQuote(pkg.trim());
            cmd.append("p=$(pidof ").append(q).append(" 2>/dev/null); ")
                    .append("[ -n \"$p\" ] && echo ").append(q).append(":$p; ");
        }
        cmd.append("true");
        SuResult r = su(cmd.toString(), null);
        if (r.out == null || r.out.isEmpty()) return running;
        for (String line : r.out.split("\\r?\\n")) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                String pName = line.substring(0, idx).trim();
                String pids = line.substring(idx + 1).trim();
                if (!pName.isEmpty() && !pids.isEmpty()) {
                    running.add(pName);
                    updatePidFromPidof(pName, pids);
                }
            }
        }
        return running;
    }

    private static void updatePidFromPidof(String pkg, String pidofOut) {
        if (pidofOut == null) return;
        String first = pidofOut.trim().split("\\s+")[0];
        try {
            int pid = Integer.parseInt(first);
            if (pid > 0) PIDS.put(pkg, pid);
        } catch (Throwable ignored) {
        }
    }

    private static boolean checkAliveFile(String pkg) {
        JSONObject alive = readAliveFile(pkg);
        if (alive == null) return false;
        long ts = alive.optLong("ts", 0);
        boolean ok = ts > 0 && (System.currentTimeMillis() - ts) < ALIVE_WINDOW_MS;
        if (ok) {
            LAST_SEEN.put(pkg, ts);
            int pid = alive.optInt("pid", 0);
            if (pid > 0) PIDS.put(pkg, pid);
            String dir = alive.optString("dir", "");
            if (!dir.isEmpty()) recordPackageDataDir(pkg, dir);
            JSONObject tables = alive.optJSONObject("tables");
            if (tables != null) TABLES.put(pkg, tables.toString());
        }
        return ok;
    }

    private static JSONObject readAliveFile(String pkg) {
        try {
            String txt = readTextViaRoot(payloadDir(pkg) + "/alive.json");
            if (txt == null) return null;
            return new JSONObject(txt.trim());
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Status / info JSON
    // ---------------------------------------------------------------------

    public static String statusJson(Context context, String ownerScriptId, String pkg) {
        JSONObject out = new JSONObject();
        try {
            String script = (ownerScriptId != null && !ownerScriptId.isEmpty())
                    ? FridaStore.getScriptForOwner(context, ownerScriptId, pkg) : null;
            java.io.File extFile = (ownerScriptId != null && !ownerScriptId.isEmpty())
                    ? FridaStore.getOwnerScriptFile(context, ownerScriptId, pkg) : null;
            long updatedAt = (extFile != null && extFile.exists()) ? extFile.lastModified() : 0;

            out.put("ok", true);
            out.put("pkg", pkg);
            out.put("configured", script != null);
            out.put("scriptLength", script == null ? 0 : script.length());
            out.put("updatedAt", updatedAt);
            boolean alive = isAliveChecked(context, pkg);
            Long ts = LAST_SEEN.get(pkg);
            Integer pid = PIDS.get(pkg);
            out.put("alive", alive);
            out.put("pid", (alive && pid != null) ? pid : 0);
            out.put("dataDir", payloadDir(pkg));
            out.put("lastSeenAgoMs", ts == null ? -1 : Math.max(0, System.currentTimeMillis() - ts));
            out.put("handlers", handlersForOwner(TABLES.get(pkg), ownerScriptId));
            if (!alive) {
                out.put("hint", "启动目标 App 后注入脚本才会就绪；请确认已在 LSPosed/Vector 中把 " + pkg + " 加入 ShortcutX 作用域");
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private static JSONArray handlersForOwner(String tablesRaw, String ownerScriptId) {
        JSONArray result = new JSONArray();
        if (ownerScriptId == null || ownerScriptId.isEmpty() || tablesRaw == null) return result;
        try {
            JSONObject tables = new JSONObject(tablesRaw);
            JSONArray own = tables.optJSONArray(ownerScriptId);
            if (own != null) {
                for (int i = 0; i < own.length(); i++) {
                    result.put(own.optString(i, ""));
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    public static String listJson(Context context, String ownerScriptId) {
        JSONObject out = new JSONObject();
        try {
            JSONArray packages = (ownerScriptId != null && !ownerScriptId.isEmpty())
                    ? FridaStore.listPackagesForOwner(context, ownerScriptId)
                    : new JSONArray();

            List<String> pkgNames = new ArrayList<>();
            for (int i = 0; i < packages.length(); i++) {
                pkgNames.add(packages.getJSONObject(i).getString("pkg"));
            }
            // Single batched su call instead of N serial su forks
            Set<String> runningSet = batchRunningPackages(pkgNames);

            for (int i = 0; i < packages.length(); i++) {
                JSONObject p = packages.getJSONObject(i);
                String pkg = p.getString("pkg");
                boolean alive;
                if (!runningSet.contains(pkg)) {
                    LAST_SEEN.remove(pkg);
                    PIDS.remove(pkg);
                    alive = false;
                } else {
                    alive = isAlive(context, pkg) || checkAliveFile(pkg);
                }
                p.put("alive", alive);
                Integer pid = PIDS.get(pkg);
                p.put("pid", (alive && pid != null) ? pid : 0);
                Long ts = LAST_SEEN.get(pkg);
                p.put("lastSeenAgoMs", ts == null ? -1 : Math.max(0, System.currentTimeMillis() - ts));
                String tables = TABLES.get(pkg);
                if (tables != null) {
                    p.put("handlers", handlersForOwner(tables, ownerScriptId));
                }
            }
            out.put("ok", true);
            out.put("count", packages.length());
            out.put("apps", packages);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    public static String checkJson(Context context) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
            out.put("abi", abi);
            out.put("arm64", "arm64-v8a".equals(abi));
            long size = -1;
            boolean bridgeAsset = false;
            try (ZipFile zip = new ZipFile(context.getApplicationInfo().sourceDir)) {
                ZipEntry e = zip.getEntry(FridaRuntime.GADGET_APK_ENTRY);
                size = e == null ? -1 : e.getSize();
            }
            try {
                context.getAssets().open("frida_java_bridge.js").close();
                bridgeAsset = true;
            } catch (IOException ignored) {
            }
            out.put("gadgetSize", size);
            out.put("gadgetReady", size > 0);
            out.put("javaBridgeAsset", bridgeAsset);
            out.put("bidirectional", true);
            out.put("hotReload", true);
            out.put("configured", FridaStore.countConfiguredPackages(context));
            out.put("injectedProcesses", LAST_SEEN.size());
            out.put("note", "需要 LSPosed/Vector 作用域包含目标 App；目标 App 启动时通过鉴权 ContentProvider 拉取脚本并加载 libfrida-gadget.so，支持双向 RPC、事件订阅、多进程与热重载");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String sanitizeId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        return SAFE_ID_PATTERN.matcher(s).matches() ? s : null;
    }

    private static String errorJson(String msg) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", msg == null ? "" : msg);
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static String callbackErrorJson(String callId, String msg) {
        JSONObject out = new JSONObject();
        try {
            out.put("id", callId == null ? "" : callId);
            out.put("ok", false);
            out.put("error", msg == null ? "" : msg);
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static String newId() {
        byte[] bytes = new byte[8];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
