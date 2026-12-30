package com.lilinnan.shortcutx.frida;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Non-destructive pub/sub event broker for target-App {@code sx.emit} events consumed by
 * host scripts via {@code api.frida.subscribe(...)} and {@code api.frida.waitEvent(...)}.
 *
 * <p>Supports package-wide ({@code "com.foo.app"}), process-specific ({@code "com.foo.app:tools"}),
 * and user-specific ({@code "com.foo.app@999"}) subscriptions.</p>
 */
public final class FridaEventBroker {

    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final int MAX_WAITER_QUEUE_SIZE = 128;
    private static final long ADHOC_WAITER_IDLE_TTL_MS = 5 * 60_000L;
    private static final SecureRandom RNG = new SecureRandom();

    public static final int DELIVERY_NONE = 0;
    public static final int DELIVERY_CONSUMED = 1;
    /** A subscription with {@code exclusive=true} consumed the event; skip {@code onFrida} dispatch. */
    public static final int DELIVERY_EXCLUSIVE = 2;

    private static final class EventWaiter {
        final String key;
        final String runToken;
        final String ownerScriptId;
        final String pkg;
        /** Non-empty when caller explicitly subscribed to {@code pkg:suffix}; empty matches any process. */
        final String processFilter;
        /** {@code >= 0} when caller explicitly subscribed to {@code @userId}; {@code -1} matches any user. */
        final int userIdFilter;
        final String boundActionFilter;
        final boolean exclusive;
        final ReentrantLock lock = new ReentrantLock();
        final Condition notEmpty = lock.newCondition();
        final LinkedList<JSONObject> events = new LinkedList<>();
        volatile boolean closed = false;
        volatile long lastActiveMs = System.currentTimeMillis();

        EventWaiter(String key, String runToken, String ownerScriptId,
                    String pkg, String processFilter, int userIdFilter,
                    String boundActionFilter, boolean exclusive) {
            this.key = key;
            this.runToken = runToken;
            this.ownerScriptId = ownerScriptId;
            this.pkg = pkg;
            this.processFilter = processFilter == null ? "" : processFilter.trim();
            this.userIdFilter = userIdFilter;
            this.boundActionFilter = boundActionFilter == null ? "" : boundActionFilter.trim();
            this.exclusive = exclusive;
        }

        boolean acceptsProcess(String processName) {
            return processFilter.isEmpty() || processFilter.equals(processName);
        }

        boolean acceptsUser(int userId) {
            return userIdFilter < 0 || userIdFilter == userId;
        }

        boolean acceptsAction(String action) {
            return boundActionFilter.isEmpty() || "*".equals(boundActionFilter)
                    || boundActionFilter.equals(action);
        }

        boolean offer(String processName, int userId, JSONObject evt) {
            if (!acceptsProcess(processName) || !acceptsUser(userId)) return false;
            String act = evt.optString("action", "");
            if (!acceptsAction(act)) return false;
            lock.lock();
            try {
                if (closed) return false;
                lastActiveMs = System.currentTimeMillis();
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
            String eff = (filter == null || filter.trim().isEmpty()) ? boundActionFilter : filter.trim();
            long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            lock.lock();
            try {
                lastActiveMs = System.currentTimeMillis();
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

    private static final Map<String, EventWaiter> WAITERS = new ConcurrentHashMap<>();

    private FridaEventBroker() {
    }

    public static boolean deliver(String ownerScriptId, String pkg, String processName,
                                  int userId, String action, String argsJson) {
        return (deliverWithMode(ownerScriptId, pkg, processName, userId, action, argsJson)
                & DELIVERY_CONSUMED) != 0;
    }

    public static int deliverWithMode(String ownerScriptId, String pkg, String processName,
                                      int userId, String action, String argsJson) {
        sweepIdleAdhocWaiters();
        String safeProc = FridaProtocol.normalizeProcessName(pkg, processName);
        int safeUid = Math.max(0, userId);
        int mode = DELIVERY_NONE;
        JSONObject evt = new JSONObject();
        try {
            JSONArray args;
            try {
                args = new JSONArray(argsJson);
            } catch (Throwable t) {
                args = new JSONArray();
            }
            evt.put("pkg", pkg);
            evt.put("process", safeProc);
            evt.put("userId", safeUid);
            evt.put("owner", ownerScriptId);
            evt.put("action", action);
            evt.put("args", args);
            evt.put("data", args.length() > 0 ? args.opt(0) : JSONObject.NULL);
            evt.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        for (EventWaiter w : WAITERS.values()) {
            if (w.pkg.equals(pkg) && w.ownerScriptId.equals(ownerScriptId)) {
                if (w.offer(safeProc, safeUid, evt)) {
                    mode |= DELIVERY_CONSUMED;
                    if (w.exclusive) mode |= DELIVERY_EXCLUSIVE;
                }
            }
        }
        return mode;
    }

    private static void sweepIdleAdhocWaiters() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, EventWaiter>> it = WAITERS.entrySet().iterator();
        while (it.hasNext()) {
            EventWaiter w = it.next().getValue();
            if (w.runToken != null && w.runToken.startsWith("adhoc_")
                    && (now - w.lastActiveMs) > ADHOC_WAITER_IDLE_TTL_MS) {
                it.remove();
                w.close();
            }
        }
    }

    public static String createSubscription(String runToken, String ownerScriptId,
                                            String rawTarget, String actionFilter) {
        return createSubscription(runToken, ownerScriptId, rawTarget, actionFilter, false);
    }

    public static String createSubscription(String runToken, String ownerScriptId,
                                            String rawTarget, String actionFilter, boolean exclusive) {
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty() || target == null) {
            return null;
        }
        sweepIdleAdhocWaiters();
        String effectiveRunToken = (runToken == null || runToken.isEmpty())
                ? ("adhoc_" + Thread.currentThread().getId()) : runToken;
        String subKey = "sub::" + newId();
        String procFilter = target.explicitProcess ? target.processName : "";
        EventWaiter waiter = new EventWaiter(
                subKey, effectiveRunToken, ownerScriptId.trim(), target.pkg, procFilter,
                target.userId, actionFilter, exclusive);
        WAITERS.put(subKey, waiter);
        return subKey;
    }

    public static JSONObject waitForSubscription(String subKey, int timeoutMs) {
        if (subKey == null || subKey.isEmpty()) return null;
        EventWaiter waiter = WAITERS.get(subKey);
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
        EventWaiter w = WAITERS.remove(subKey);
        if (w != null) w.close();
    }

    public static JSONObject waitForEvent(String runToken, String ownerScriptId,
                                          String rawTarget, String actionFilter, int timeoutMs) {
        FridaProtocol.Target target = FridaProtocol.parseTarget(rawTarget);
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty() || target == null) return null;
        String safeOwner = ownerScriptId.trim();
        String effectiveRunToken = (runToken == null || runToken.isEmpty())
                ? ("adhoc_" + Thread.currentThread().getId()) : runToken;
        String procFilter = target.explicitProcess ? target.processName : "";
        String key = "shared::" + effectiveRunToken + "::" + target.pkg + "::" + procFilter + "::" + target.userId;
        sweepIdleAdhocWaiters();
        EventWaiter waiter = WAITERS.computeIfAbsent(
                key, k -> new EventWaiter(k, effectiveRunToken, safeOwner, target.pkg,
                        procFilter, target.userId, "", false));
        int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(100, Math.min(120_000, timeoutMs));
        try {
            return waiter.pollMatching(actionFilter, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (runToken == null || runToken.isEmpty()) {
                EventWaiter removed = WAITERS.remove(key);
                if (removed != null) removed.close();
            }
        }
    }

    public static void closeByRunToken(String runToken) {
        if (runToken == null || runToken.isEmpty()) return;
        Iterator<Map.Entry<String, EventWaiter>> it = WAITERS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, EventWaiter> e = it.next();
            if (runToken.equals(e.getValue().runToken)) {
                it.remove();
                e.getValue().close();
            }
        }
    }

    private static String newId() {
        byte[] bytes = new byte[8];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
