package com.lilinnan.shortcutx.core;

import com.lilinnan.shortcutx.FridaHub;
import com.lilinnan.shortcutx.dialog.DialogManager;

import org.mozilla.javascript.Function;

import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Live execution handle representing one active Rhino script run.
 *
 * <p>Coordinates cooperative stopping across Rhino bytecode instruction hooks, sleeping threads,
 * in-flight {@code su} child processes, HTTP connections/downloads, active {@code api.ui} dialogs,
 * Frida event waiters, and user-registered {@code api.onStop(fn)} cleanup listeners.</p>
 */
public final class ScriptExecution implements RootShell.ProcessTracker {

    /** Internal Error thrown by Rhino instruction observer when a script is stopped by the user. */
    public static final class ScriptStoppedError extends Error {
        public ScriptStoppedError() {
            super("Script stopped by user");
        }
    }

    public final String runToken;
    public final String scriptId;
    public final String scriptName;
    public final boolean isAdhoc;
    public final long startTimeMs;

    private volatile Thread mWorkerThread;
    private final AtomicBoolean mStopRequested = new AtomicBoolean(false);
    private final AtomicBoolean mInCleanup = new AtomicBoolean(false);
    private final AtomicBoolean mCleanupHardAbort = new AtomicBoolean(false);

    private final CopyOnWriteArrayList<Function> mStopCallbacks = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Process> mActiveProcesses = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<HttpURLConnection> mActiveConnections = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> mKeepAliveFutures = new ConcurrentHashMap<>();

    public ScriptExecution(String runToken, String scriptId, String scriptName, boolean isAdhoc) {
        this.runToken = runToken;
        this.scriptId = scriptId;
        this.scriptName = (scriptName == null || scriptName.isEmpty()) ? scriptId : scriptName;
        this.isAdhoc = isAdhoc;
        this.startTimeMs = System.currentTimeMillis();
    }

    public void attachWorkerThread(Thread t) {
        this.mWorkerThread = t;
    }

    public boolean isStopped() {
        return mStopRequested.get();
    }

    /** True when Rhino instruction observer should abort execution immediately. */
    public boolean shouldAbortInstructions() {
        if (mCleanupHardAbort.get()) return true;
        return mStopRequested.get() && !mInCleanup.get();
    }

    public void beginCleanupPhase() {
        mInCleanup.set(true);
        // Clear thread interrupt flag so cleanup I/O (e.g., store/log/Frida call) can proceed briefly.
        Thread.interrupted();
    }

    public void forceAbortCleanup() {
        mCleanupHardAbort.set(true);
        abortActiveResources();
        Thread t = mWorkerThread;
        if (t != null) t.interrupt();
    }

    public void addStopCallback(Function fn) {
        if (fn != null) {
            mStopCallbacks.add(fn);
        }
    }

    public void registerKeepAliveFuture(String pkg, CompletableFuture<Void> future) {
        if (pkg == null || future == null) return;
        String clean = stripPkgQualifier(pkg);
        if (!clean.isEmpty()) {
            mKeepAliveFutures.put(clean, future);
        }
    }

    /**
     * Waits for an in-flight async {@code @keepAlive} setup for {@code pkg} before interacting with
     * that app via Frida or launching it. Returns immediately if already finished or not declared.
     */
    public void awaitKeepAliveForPackage(String pkg) {
        if (pkg == null || mKeepAliveFutures.isEmpty()) return;
        CompletableFuture<Void> f = mKeepAliveFutures.get(stripPkgQualifier(pkg));
        if (f == null || f.isDone()) return;
        try {
            f.get(8, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    /** Waits for all in-flight async {@code @keepAlive} tasks before restoring power policies. */
    public void awaitAllKeepAlive() {
        for (Map.Entry<String, CompletableFuture<Void>> e : mKeepAliveFutures.entrySet()) {
            CompletableFuture<Void> f = e.getValue();
            if (f != null && !f.isDone()) {
                try {
                    f.get(8, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String stripPkgQualifier(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int at = s.indexOf('@');
        if (at >= 0) s = s.substring(0, at);
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        return s.trim();
    }

    public List<Function> snapshotStopCallbacks() {
        return new ArrayList<>(mStopCallbacks);
    }

    /**
     * Signals the script to stop immediately: cancels active HTTP connections, kills in-flight
     * {@code su} processes, closes open dialogs &amp; Frida waiters, and interrupts the worker thread.
     */
    public boolean requestStop() {
        boolean first = mStopRequested.compareAndSet(false, true);
        abortActiveResources();
        DialogManager.closeByRunToken(runToken);
        FridaHub.closeWaitersByRunToken(runToken);
        Thread t = mWorkerThread;
        if (t != null) {
            t.interrupt();
        }
        return first;
    }

    private void abortActiveResources() {
        for (HttpURLConnection conn : mActiveConnections) {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
        for (Process p : mActiveProcesses) {
            try {
                p.destroyForcibly();
            } catch (Throwable ignored) {
            }
        }
    }

    public void trackConnection(HttpURLConnection conn) {
        if (conn == null) return;
        mActiveConnections.add(conn);
        if (shouldAbortInstructions()) {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    public void untrackConnection(HttpURLConnection conn) {
        if (conn != null) mActiveConnections.remove(conn);
    }

    @Override
    public void onStart(Process p) {
        if (p != null) mActiveProcesses.add(p);
    }

    @Override
    public void onEnd(Process p) {
        if (p != null) mActiveProcesses.remove(p);
    }

    @Override
    public boolean isCanceled() {
        return shouldAbortInstructions();
    }
}
