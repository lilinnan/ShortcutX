package com.lilinnan.shortcutx.frida.target;

import android.content.Context;
import android.os.Process;
import android.system.Os;
import android.util.Log;

import com.lilinnan.shortcutx.frida.FridaProtocol;
import com.lilinnan.shortcutx.frida.FridaScriptBuilder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Target-process file, marker, Gadget binary, and secret-free static runtime cache manager.
 *
 * <p>Caches both {@code libfrida-gadget.so} (40MB) and the secret-free static runtime script
 * ({@code frida_java_bridge.js} + {@code frida_bridge.js}, 286KB) on disk with CRC/size metadata,
 * so steady-state cold starts perform zero APK extraction and zero script writes, while never
 * writing any token or user script to disk.</p>
 */
final class FridaGadgetLoader {

    private static final String TAG = "[ShortcutX-Frida] ";
    static final String LIB_BASE = "libfrida-gadget";
    private static final String GADGET_META_FILE = LIB_BASE + ".so.meta";
    private static final String RUNTIME_META_FILE = LIB_BASE + ".script.so.meta";
    private static final long MAX_BRIDGE_LOG_BYTES = 512 * 1024;

    private FridaGadgetLoader() {
    }

    static File resolveRootDir(Context context) {
        return new File(context.getFilesDir(), FridaProtocol.DATA_DIR_NAME);
    }

    static File resolveProcessDataDir(Context context, String pkg, String processName, boolean isMainProcess) {
        File root = resolveRootDir(context);
        if (isMainProcess) return root;
        String suffix = processName.startsWith(pkg + ":")
                ? processName.substring(pkg.length() + 1) : processName;
        String safe = suffix.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.isEmpty()) safe = "sub";
        return new File(root, "proc_" + safe);
    }

    static File resolveSafeSocketFile(Context context, File dataDir, String processName) {
        File preferred = new File(dataDir, FridaProtocol.IPC_SOCKET_NAME);
        if (preferred.getAbsolutePath().getBytes(StandardCharsets.UTF_8).length
                <= FridaProtocol.MAX_UNIX_SOCKET_PATH_BYTES) {
            return preferred;
        }
        return new File(context.getCacheDir(), "sx_" + shortHash8(processName) + ".sock");
    }

    static boolean isChildProcessAllowedLocally(Context context, String pkg, String processName) {
        try {
            File marker = new File(resolveRootDir(context), FridaProtocol.PROCESSES_MARKER);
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

    static void updateEarlyMarker(File rootDir, boolean early) {
        try {
            File marker = new File(rootDir, FridaProtocol.EARLY_MARKER);
            if (early) {
                if (!marker.exists()) //noinspection ResultOfMethodCallIgnored
                    marker.createNewFile();
            } else if (marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    static void updateProcessesMarker(File rootDir, List<String> processes) {
        try {
            File marker = new File(rootDir, FridaProtocol.PROCESSES_MARKER);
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

    static void cleanupRuntimeDir(File dir) {
        if (dir == null) return;
        try {
            File[] children = dir.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (c.isDirectory()) cleanupRuntimeDir(c);
                    //noinspection ResultOfMethodCallIgnored
                    c.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        } catch (Throwable ignored) {
        }
    }

    static void prepareDirectories(File rootDir, File dataDir) throws IOException {
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw new IOException("cannot create " + rootDir);
        }
        if (!dataDir.exists() && !dataDir.mkdirs()) {
            throw new IOException("cannot create " + dataDir);
        }
        File storeDir = new File(dataDir, FridaProtocol.SUBDIR_STORE);
        if (!storeDir.exists() && !storeDir.mkdirs()) {
            throw new IOException("cannot create " + storeDir);
        }
        // Best-effort removal of obsolete legacy mailbox directories from older builds.
        cleanupLegacyDirIfPresent(new File(dataDir, "inbox"));
        cleanupLegacyDirIfPresent(new File(dataDir, "outbox"));
        cleanupLegacyDirIfPresent(new File(dataDir, "cb_inbox"));
        trimBridgeLog(new File(dataDir, "bridge.log"));
    }

    private static void cleanupLegacyDirIfPresent(File dir) {
        if (dir.isDirectory()) {
            cleanupRuntimeDir(dir);
        }
    }

    static void trimBridgeLog(File logFile) {
        try {
            if (logFile.isFile() && logFile.length() > MAX_BRIDGE_LOG_BYTES) {
                //noinspection ResultOfMethodCallIgnored
                logFile.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Ensures {@code libfrida-gadget.so} is extracted in {@code rootDir} (checking local CRC/size
     * cache BEFORE opening {@code moduleApk}) and hard-linked into {@code dataDir} for child processes.
     */
    static File ensureGadgetReady(String moduleApk, File rootDir, File dataDir,
                                  boolean isMainProcess, String expectedMeta) throws Exception {
        File rootLib = new File(rootDir, LIB_BASE + ".so");
        extractGadget(moduleApk, rootLib, expectedMeta);
        return isMainProcess
                ? rootLib
                : prepareProcessGadgetLink(rootLib, new File(dataDir, LIB_BASE + ".so"));
    }

    /**
     * Ensures {@code libfrida-gadget.config.so} and the secret-free static runtime
     * {@code libfrida-gadget.script.so} are up to date in {@code dataDir}.
     * Steady-state cold starts hit the meta cache with zero APK open and zero disk writes.
     */
    static void ensureStaticRuntime(String moduleApk, File rootDir, File dataDir,
                                    String pkg, String processName, File socketFile,
                                    String expectedRuntimeMeta) throws Exception {
        File configFile = new File(dataDir, LIB_BASE + ".config.so");
        File scriptFile = new File(dataDir, LIB_BASE + ".script.so");
        File metaFile = new File(dataDir, RUNTIME_META_FILE);

        String cfgSig = shortHash8(pkg + "|" + processName + "|" + dataDir.getAbsolutePath()
                + "|" + socketFile.getAbsolutePath());
        String desiredMeta = (expectedRuntimeMeta != null && !expectedRuntimeMeta.isEmpty())
                ? (expectedRuntimeMeta + "|" + cfgSig) : "";

        if (!desiredMeta.isEmpty() && scriptFile.isFile() && scriptFile.length() > 0 && configFile.isFile()) {
            String saved = readSmallFileUtf8(metaFile);
            if (desiredMeta.equals(saved != null ? saved.trim() : "")) {
                return;
            }
        }

        File lockFile = new File(rootDir, ".runtime.lock");
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = raf.getChannel();
             FileLock ignoredLock = channel.lock()) {
            if (!desiredMeta.isEmpty() && scriptFile.isFile() && scriptFile.length() > 0 && configFile.isFile()) {
                String saved = readSmallFileUtf8(metaFile);
                if (desiredMeta.equals(saved != null ? saved.trim() : "")) {
                    return;
                }
            }
            if (moduleApk == null || !new File(moduleApk).isFile()) {
                throw new IllegalStateException("ShortcutX APK 路径不可用且静态运行时未命中缓存: " + moduleApk);
            }
            String javaBridgeJs;
            String bridgeTemplateJs;
            String actualRuntimeMeta;
            try (ZipFile zip = new ZipFile(moduleApk)) {
                ZipEntry jbEntry = zip.getEntry(FridaProtocol.APK_ASSET_JAVA_BRIDGE_ENTRY);
                ZipEntry brEntry = zip.getEntry(FridaProtocol.APK_ASSET_BRIDGE_ENTRY);
                if (jbEntry == null || brEntry == null) {
                    throw new IllegalStateException("ShortcutX APK 缺少桥接运行时资产");
                }
                javaBridgeJs = readZipEntryUtf8(zip, jbEntry);
                bridgeTemplateJs = readZipEntryUtf8(zip, brEntry);
                actualRuntimeMeta = jbEntry.getSize() + ":" + jbEntry.getCrc()
                        + "|" + brEntry.getSize() + ":" + brEntry.getCrc()
                        + "|" + cfgSig;
            }
            String staticRuntime = FridaScriptBuilder.buildStaticRuntime(
                    pkg, processName, dataDir.getAbsolutePath(), socketFile.getAbsolutePath(),
                    bridgeTemplateJs, javaBridgeJs);
            writeAtomic(configFile, FridaScriptBuilder.buildGadgetConfigJson(LIB_BASE)
                    .getBytes(StandardCharsets.UTF_8));
            writeAtomic(scriptFile, staticRuntime.getBytes(StandardCharsets.UTF_8));
            writeAtomic(metaFile, actualRuntimeMeta.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void extractGadget(String moduleApk, File target, String expectedMeta) throws Exception {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建目录 " + dir);
        }
        File lockFile = new File(dir, ".extract.lock");
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = raf.getChannel();
             FileLock ignoredLock = channel.lock()) {
            File metaFile = new File(dir, GADGET_META_FILE);
            long expectedSize = expectedGadgetSize(expectedMeta);
            if (target.isFile() && expectedMeta != null && !expectedMeta.isEmpty()
                    && (expectedSize <= 0 || target.length() == expectedSize)) {
                String savedMeta = readSmallFileUtf8(metaFile);
                if (expectedMeta.equals(savedMeta != null ? savedMeta.trim() : "")) {
                    return;
                }
            }
            if (moduleApk == null || !new File(moduleApk).isFile()) {
                throw new IllegalStateException("ShortcutX APK 路径已失效且本地 Gadget 未命中缓存: " + moduleApk);
            }
            try (ZipFile zip = new ZipFile(moduleApk)) {
                ZipEntry entry = zip.getEntry(FridaProtocol.GADGET_APK_ENTRY);
                if (entry == null) {
                    throw new IllegalStateException("ShortcutX APK 缺少 " + FridaProtocol.GADGET_APK_ENTRY);
                }
                String actualMeta = entry.getSize() + ":" + entry.getCrc();
                if (target.isFile() && target.length() == entry.getSize()) {
                    String savedMeta = readSmallFileUtf8(metaFile);
                    if (actualMeta.equals(savedMeta != null ? savedMeta.trim() : "")) {
                        return;
                    }
                }
                File tmp = uniqueTmpFile(target, ".tmp");
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                } catch (Throwable writeErr) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw writeErr;
                }
                renameOrThrow(tmp, target);
                writeAtomic(metaFile, actualMeta.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static File prepareProcessGadgetLink(File rootLib, File procLib) throws Exception {
        if (procLib.isFile() && procLib.length() == rootLib.length()) {
            try {
                if (Os.stat(rootLib.getAbsolutePath()).st_ino == Os.stat(procLib.getAbsolutePath()).st_ino) {
                    return procLib;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            File linkTmp = uniqueTmpFile(procLib, ".lnk");
            try {
                Os.link(rootLib.getAbsolutePath(), linkTmp.getAbsolutePath());
                renameOrThrow(linkTmp, procLib);
                return procLib;
            } finally {
                if (linkTmp.exists()) //noinspection ResultOfMethodCallIgnored
                    linkTmp.delete();
            }
        } catch (Throwable linkErr) {
            Log.w(TAG, "Os.link failed (" + linkErr.getMessage() + "), copying gadget to " + procLib);
            File tmp = uniqueTmpFile(procLib, ".tmp");
            try (InputStream in = new FileInputStream(rootLib);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } catch (Throwable copyErr) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw copyErr;
            }
            renameOrThrow(tmp, procLib);
            return procLib;
        }
    }

    private static String readZipEntryUtf8(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry);
             ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(4096, (int) Math.min(entry.getSize(), 512 * 1024)))) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static long expectedGadgetSize(String meta) {
        if (meta == null) return -1;
        int idx = meta.indexOf(':');
        if (idx <= 0) return -1;
        try {
            return Long.parseLong(meta.substring(0, idx).trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String shortHash8(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) sb.append(String.format("%02x", dig[i]));
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString((input == null ? 0 : input.hashCode()) & 0x7fffffff);
        }
    }

    private static File uniqueTmpFile(File target, String suffix) {
        File parent = target.getParentFile();
        String name = target.getName() + "." + Process.myPid() + "." + System.nanoTime() + suffix;
        return parent == null ? new File(name) : new File(parent, name);
    }

    private static void renameOrThrow(File tmp, File target) throws IOException {
        if (tmp.renameTo(target)) return;
        try {
            Os.rename(tmp.getAbsolutePath(), target.getAbsolutePath());
            return;
        } catch (Throwable ignored) {
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        throw new IOException("无法原子替换 " + target);
    }

    private static String readSmallFileUtf8(File file) {
        if (file == null || !file.isFile() || file.length() > 64 * 1024) return null;
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeAtomic(File target, byte[] data) throws Exception {
        File tmp = uniqueTmpFile(target, ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
        } catch (Throwable writeErr) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw writeErr;
        }
        renameOrThrow(tmp, target);
    }
}
