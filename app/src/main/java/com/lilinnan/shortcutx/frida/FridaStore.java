package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.os.Process;
import android.util.Log;
import android.util.Xml;

import com.lilinnan.shortcutx.FridaHub;
import com.lilinnan.shortcutx.data.ScriptStore;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Persistent per-script isolated store for Frida extension scripts and authentication tokens.
 *
 * <p>Single source of truth: every Frida extension lives at {@code files/<scriptId>/frida_<pkg>.js}.</p>
 *
 * <p>All write/remove operations automatically validate package names (rejecting ShortcutX itself)
 * and schedule {@code .early} marker pre-sync so callers (UI, REST API, Rhino API, backup restore)
 * stay consistent without duplicating side effects.</p>
 *
 * <p>Header directives supported inside the first 25 lines of {@code frida_<pkg>.js}:</p>
 * <ul>
 *   <li>{@code // @early}: synchronize Gadget load before {@code Application.onCreate}</li>
 *   <li>{@code // @process <spec>}: comma-separated target process names/suffixes (e.g. {@code :tools},
 *       {@code com.pkg:push}, or {@code *}); defaults to main process only.</li>
 * </ul>
 */
public final class FridaStore {

    private static final String TAG = "ShortcutX-FridaStore";
    private static final String PREF = "shortcutx_frida_scripts";
    private static final String KEY_BRIDGE_TOKENS = "bridge_tokens";
    /** Reserved per-script XML for internal framework data (tokens, future flags; never exposed to JS). */
    public static final String INTERNAL_FILE_NAME = "internal.xml";
    private static final String KEY_TOKEN_PREFIX = "frida_token.";
    /** Filename prefix for per-script Frida extensions: {@code frida_<pkg>.js}. */
    public static final String EXT_FILE_PREFIX = "frida_";

    private static final Object LOCK = new Object();
    private static final SecureRandom RNG = new SecureRandom();
    private static String sJavaBridgeCache;
    private static String sBridgeTemplateCache;
    private static JSONObject sBridgeTokensCache;

    public static final class BuiltPayload {
        public final String fullScript;
        public final boolean early;
        public final List<String> declaredProcesses;
        public final int ownerCount;

        BuiltPayload(String fullScript, boolean early, List<String> declaredProcesses, int ownerCount) {
            this.fullScript = fullScript;
            this.early = early;
            this.declaredProcesses = declaredProcesses;
            this.ownerCount = ownerCount;
        }
    }

    public static final class HeaderDirectives {
        public boolean early = false;
        public final List<String> processes = new ArrayList<>();
    }

    private FridaStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static JSONObject readBridgeTokensLocked(Context context) {
        if (sBridgeTokensCache != null) return sBridgeTokensCache;
        try {
            String raw = prefs(context).getString(KEY_BRIDGE_TOKENS, "{}");
            sBridgeTokensCache = new JSONObject(raw == null ? "{}" : raw);
        } catch (Throwable t) {
            Log.e(TAG, "readBridgeTokens failed", t);
            sBridgeTokensCache = new JSONObject();
        }
        return sBridgeTokensCache;
    }

    private static void writeBridgeTokensLocked(Context context, JSONObject obj) {
        sBridgeTokensCache = obj;
        prefs(context).edit().putString(KEY_BRIDGE_TOKENS, obj.toString()).commit();
    }

    /** Constant-time token comparison. */
    public static boolean tokenEquals(String a, String b) {
        return FridaProtocol.tokenEquals(a, b);
    }

    /** Returns the persistent per-package bridge token, or {@code null} if not issued. */
    public static String getBridgeToken(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String safePkg = pkg.trim();
        synchronized (LOCK) {
            String tok = readBridgeTokensLocked(context).optString(safePkg, "");
            return tok.isEmpty() ? null : tok;
        }
    }

    /** Returns (or generates and persists) the per-package bridge token. */
    public static String ensureBridgeToken(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String safePkg = pkg.trim();
        synchronized (LOCK) {
            JSONObject tokens = readBridgeTokensLocked(context);
            String existing = tokens.optString(safePkg, "");
            if (!existing.isEmpty()) return existing;
            String tok = newToken();
            try {
                tokens.put(safePkg, tok);
                writeBridgeTokensLocked(context, tokens);
            } catch (Exception ignored) {
            }
            return tok;
        }
    }

    /** Removes a package's bridge token if no owner script still references {@code pkg}. */
    public static void cleanupOrphanBridgeToken(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        String safePkg = pkg.trim();
        if (hasAnyOwnerForPackage(context, safePkg)) return;
        synchronized (LOCK) {
            JSONObject tokens = readBridgeTokensLocked(context);
            if (tokens.has(safePkg)) {
                tokens.remove(safePkg);
                writeBridgeTokensLocked(context, tokens);
            }
        }
    }

    /** Cleans up all bridge tokens whose target packages no longer have any configured owner scripts. */
    public static void pruneOrphanBridgeTokens(Context context) {
        Set<String> active = listAllConfiguredPackages(context);
        List<String> removedPkgs = new ArrayList<>();
        synchronized (LOCK) {
            JSONObject tokens = readBridgeTokensLocked(context);
            Iterator<String> it = tokens.keys();
            while (it.hasNext()) {
                String p = it.next();
                if (!active.contains(p)) {
                    removedPkgs.add(p);
                }
            }
            if (!removedPkgs.isEmpty()) {
                for (String p : removedPkgs) tokens.remove(p);
                writeBridgeTokensLocked(context, tokens);
            }
        }
        for (String p : removedPkgs) {
            FridaHub.cleanupPackageRuntimeAsync(context, p);
        }
    }

    public static boolean verifyBridgeToken(Context context, String pkg, String token) {
        return tokenEquals(getBridgeToken(context, pkg), token);
    }

    public static boolean verifyOwnerToken(Context context, String ownerScriptId, String pkg, String ownerToken) {
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty()) return false;
        if (!hasOwnerScript(context, ownerScriptId, pkg)) return false;
        return tokenEquals(getOwnerToken(context, ownerScriptId, pkg), ownerToken);
    }

    /**
     * R2-8: cheap stat-only non-empty check. {@link #setScriptForOwner} rejects blank scripts,
     * so reverse-callback auth no longer re-reads the whole extension file from disk.
     */
    private static boolean isNonBlankScriptFile(File f) {
        return f != null && f.isFile() && f.length() > 0;
    }

    public static boolean hasOwnerScript(Context context, String ownerScriptId, String pkg) {
        return isNonBlankScriptFile(getOwnerScriptFile(context, ownerScriptId, pkg));
    }

    public static File getOwnerInternalFile(Context context, String scriptId) {
        File dir = ScriptStore.getScriptDir(context, scriptId);
        return dir == null ? null : new File(dir, INTERNAL_FILE_NAME);
    }

    public static String getOwnerToken(Context context, String scriptId, String pkg) {
        if (scriptId == null || scriptId.trim().isEmpty() || pkg == null || pkg.trim().isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            Map<String, String> map = readTokensXmlLocked(getOwnerInternalFile(context, scriptId));
            String t = map.get(KEY_TOKEN_PREFIX + pkg.trim());
            return (t == null || t.isEmpty()) ? null : t;
        }
    }

    private static String ensureOwnerToken(Context context, String scriptId, String pkg) {
        String key = KEY_TOKEN_PREFIX + pkg.trim();
        synchronized (LOCK) {
            File f = getOwnerInternalFile(context, scriptId);
            Map<String, String> map = readTokensXmlLocked(f);
            String existing = map.get(key);
            if (existing != null && !existing.isEmpty()) return existing;
            String tok = newToken();
            map.put(key, tok);
            writeTokensXmlLocked(f, map);
            return tok;
        }
    }

    private static void removeOwnerToken(Context context, String scriptId, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return;
        synchronized (LOCK) {
            File f = getOwnerInternalFile(context, scriptId);
            Map<String, String> map = readTokensXmlLocked(f);
            if (map.remove(KEY_TOKEN_PREFIX + pkg.trim()) != null) {
                if (map.isEmpty()) {
                    if (f != null && f.exists()) //noinspection ResultOfMethodCallIgnored
                        f.delete();
                } else {
                    writeTokensXmlLocked(f, map);
                }
            }
        }
    }

    private static Map<String, String> readTokensXmlLocked(File file) {
        Map<String, String> map = new LinkedHashMap<>();
        if (file == null || !file.exists() || !file.canRead()) return map;
        try (FileInputStream fis = new FileInputStream(file)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(fis, StandardCharsets.UTF_8.name());
            int event = parser.getEventType();
            String currentName = null;
            StringBuilder buf = null;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "string".equals(parser.getName())) {
                    currentName = parser.getAttributeValue(null, "name");
                    buf = new StringBuilder();
                } else if (event == XmlPullParser.TEXT && buf != null) {
                    buf.append(parser.getText());
                } else if (event == XmlPullParser.END_TAG && "string".equals(parser.getName())) {
                    if (currentName != null && buf != null) {
                        map.put(currentName, buf.toString());
                    }
                    currentName = null;
                    buf = null;
                }
                event = parser.next();
            }
        } catch (Throwable ignored) {
        }
        return map;
    }

    private static void writeTokensXmlLocked(File target, Map<String, String> map) {
        if (target == null) return;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return;
        File tmp = uniqueTmpFile(target);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            XmlSerializer ser = Xml.newSerializer();
            ser.setOutput(fos, StandardCharsets.UTF_8.name());
            ser.startDocument(StandardCharsets.UTF_8.name(), true);
            ser.text("\n");
            ser.startTag(null, "map");
            ser.text("\n");
            for (Map.Entry<String, String> e : map.entrySet()) {
                ser.text("    ");
                ser.startTag(null, "string");
                ser.attribute(null, "name", e.getKey());
                ser.text(e.getValue() == null ? "" : e.getValue());
                ser.endTag(null, "string");
                ser.text("\n");
            }
            ser.endTag(null, "map");
            ser.text("\n");
            ser.endDocument();
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            if (tmp.exists()) //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            return;
        }
        // POSIX rename(2) atomically replaces the target; never delete the target first.
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static File uniqueTmpFile(File target) {
        File parent = target.getParentFile();
        String name = target.getName() + "." + Process.myPid() + "." + System.nanoTime() + ".tmp";
        return parent == null ? new File(name) : new File(parent, name);
    }

    public static File getOwnerScriptFile(Context context, String scriptId, String pkg) {
        if (scriptId == null || scriptId.trim().isEmpty() || pkg == null || pkg.trim().isEmpty()) {
            return null;
        }
        File dir = ScriptStore.getScriptDir(context, scriptId);
        if (dir == null) return null;
        String safePkg = pkg.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safePkg.isEmpty() || ".".equals(safePkg) || "..".equals(safePkg)) return null;
        return new File(dir, EXT_FILE_PREFIX + safePkg + ".js");
    }

    /**
     * Validates {@code pkg}, saves a per-script Frida extension at {@code files/<scriptId>/frida_<pkg>.js},
     * ensures both tokens, and schedules {@code .early} marker sync.
     */
    public static void setScriptForOwner(Context context, String scriptId, String pkg, String jsCode) throws Exception {
        String trimmedPkg = pkg == null ? "" : pkg.trim();
        if (FridaProtocol.SHORTCUTX_PACKAGE.equals(trimmedPkg)) {
            throw new IllegalArgumentException("不能注入 ShortcutX 自身");
        }
        if (!FridaProtocol.isValidPackageName(trimmedPkg)) {
            throw new IllegalArgumentException("无效的目标应用包名: " + trimmedPkg);
        }
        String code = jsCode == null ? "" : jsCode;
        if (code.trim().isEmpty()) {
            throw new IllegalArgumentException("Frida 扩展脚本内容不能为空");
        }
        File target = getOwnerScriptFile(context, scriptId, trimmedPkg);
        if (target == null) {
            throw new IllegalArgumentException("无效的 scriptId 或包名");
        }
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建目录: " + dir);
        }
        File tmp = uniqueTmpFile(target);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(code.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        } catch (Throwable writeErr) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw writeErr;
        }
        // POSIX rename(2) atomically replaces the target; never delete the target first.
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IllegalStateException("无法写入扩展脚本: " + target);
        }
        ensureOwnerToken(context, scriptId, trimmedPkg);
        ensureBridgeToken(context, trimmedPkg);
        FridaHub.syncMarkersAsync(context, trimmedPkg);
    }

    public static String getScriptForOwner(Context context, String scriptId, String pkg) {
        File f = getOwnerScriptFile(context, scriptId, pkg);
        if (f == null || !f.exists() || !f.isFile()) return null;
        String code = readFileUtf8(f);
        if (code == null || code.trim().isEmpty()) return null;
        return code;
    }

    /**
     * Removes a per-script Frida extension, its owner token, any orphan bridge token,
     * and schedules {@code .early} marker sync.
     */
    public static boolean removeScriptForOwner(Context context, String scriptId, String pkg) {
        String trimmedPkg = pkg == null ? "" : pkg.trim();
        File f = getOwnerScriptFile(context, scriptId, trimmedPkg);
        removeOwnerToken(context, scriptId, trimmedPkg);
        boolean deleted = f != null && f.exists() && f.delete();
        if (!trimmedPkg.isEmpty()) {
            cleanupOrphanBridgeToken(context, trimmedPkg);
            if (hasAnyOwnerForPackage(context, trimmedPkg)) {
                FridaHub.syncMarkersAsync(context, trimmedPkg);
            } else {
                // Last owner script removed: clean the target App's injected runtime dir.
                FridaHub.cleanupPackageRuntimeAsync(context, trimmedPkg);
            }
        }
        return deleted;
    }

    /** Returns map of {@code pkg -> jsCode} for all Frida extensions owned by {@code scriptId} (used for backup). */
    public static Map<String, String> getAllScriptsForOwner(Context context, String scriptId) {
        Map<String, String> out = new LinkedHashMap<>();
        File dir = ScriptStore.getScriptDir(context, scriptId);
        if (dir == null || !dir.isDirectory()) return out;
        File[] files = dir.listFiles();
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (!name.startsWith(EXT_FILE_PREFIX) || !name.endsWith(".js")) continue;
            String pkg = name.substring(EXT_FILE_PREFIX.length(), name.length() - 3);
            if (pkg.isEmpty()) continue;
            if (f.length() <= 0) continue;
            String code = readFileUtf8(f);
            if (code != null && !code.trim().isEmpty()) {
                out.put(pkg, code);
            }
        }
        return out;
    }

    /** Lists all Frida extension scripts owned by {@code scriptId} ({@code files/<scriptId>/frida_<pkg>.js}). */
    public static JSONArray listPackagesForOwner(Context context, String scriptId) {
        JSONArray arr = new JSONArray();
        File dir = ScriptStore.getScriptDir(context, scriptId);
        if (dir == null || !dir.isDirectory()) return arr;
        File[] files = dir.listFiles();
        if (files == null) return arr;
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (!name.startsWith(EXT_FILE_PREFIX) || !name.endsWith(".js")) continue;
            String pkg = name.substring(EXT_FILE_PREFIX.length(), name.length() - 3);
            if (pkg.isEmpty()) continue;
            if (!isNonBlankScriptFile(f)) continue;
            JSONObject out = new JSONObject();
            try {
                out.put("pkg", pkg);
                out.put("updatedAt", f.lastModified());
                out.put("scriptLength", f.length());
                arr.put(out);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    public static boolean hasAnyOwnerForPackage(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        String safePkg = pkg.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        File filesDir = context.getFilesDir();
        if (filesDir == null || !filesDir.isDirectory()) return false;
        File[] scriptDirs = filesDir.listFiles();
        if (scriptDirs == null) return false;
        for (File sd : scriptDirs) {
            if (!sd.isDirectory()) continue;
            File f = new File(sd, EXT_FILE_PREFIX + safePkg + ".js");
            if (isNonBlankScriptFile(f)) return true;
        }
        return false;
    }

    public static Set<String> listAllConfiguredPackages(Context context) {
        Set<String> pkgs = new LinkedHashSet<>();
        File filesDir = context.getFilesDir();
        if (filesDir != null && filesDir.isDirectory()) {
            File[] scriptDirs = filesDir.listFiles();
            if (scriptDirs != null) {
                for (File sd : scriptDirs) {
                    if (!sd.isDirectory()) continue;
                    File[] files = sd.listFiles();
                    if (files == null) continue;
                    for (File f : files) {
                        if (!f.isFile()) continue;
                        String name = f.getName();
                        if (name.startsWith(EXT_FILE_PREFIX) && name.endsWith(".js")
                                && isNonBlankScriptFile(f)) {
                            String pkg = name.substring(EXT_FILE_PREFIX.length(), name.length() - 3);
                            if (!pkg.isEmpty()) pkgs.add(pkg);
                        }
                    }
                }
            }
        }
        return pkgs;
    }

    /** Counts distinct target packages that have at least one owner Frida extension configured. */
    public static int countConfiguredPackages(Context context) {
        return listAllConfiguredPackages(context).size();
    }

    /**
     * Parses header directives ({@code // @early}, {@code // @process ...}) strictly from the
     * leading comment block of a user Frida extension script (first 25 lines).
     */
    public static HeaderDirectives parseHeaderDirectives(String code) {
        HeaderDirectives d = new HeaderDirectives();
        if (code == null || code.isEmpty()) return d;
        String[] lines = code.split("\\r?\\n");
        int limit = Math.min(lines.length, 25);
        for (int i = 0; i < limit; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (!line.startsWith("//")) break;
            String comment = line.substring(2).trim();
            if ("@early".equals(comment) || comment.startsWith("@early ")) {
                d.early = true;
            } else if (comment.startsWith("@process")) {
                String rest = comment.substring(8).trim();
                for (String part : rest.split("[,\\s]+")) {
                    String p = part.trim();
                    if (!p.isEmpty() && !d.processes.contains(p)) {
                        d.processes.add(p);
                    }
                }
            }
        }
        return d;
    }

    /** Returns true if {@code processName} matches a script's {@code @process} declarations. */
    public static boolean matchesProcess(String pkg, String processName, List<String> declared) {
        String proc = FridaProtocol.normalizeProcessName(pkg, processName);
        if (declared == null || declared.isEmpty()) {
            return proc.equals(pkg);
        }
        for (String spec : declared) {
            if ("*".equals(spec)) return true;
            if (spec.equals(proc)) return true;
            if (spec.startsWith(":") && proc.equals(pkg + spec)) return true;
            if ("main".equalsIgnoreCase(spec) && proc.equals(pkg)) return true;
        }
        return false;
    }

    /**
     * Builds the per-owner bundle array ({@code [{owner, ownerToken, code}, ...]}) for {@code pkg}
     * filtered to {@code processName}.
     */
    public static JSONArray buildOwnerBundle(
            Context context,
            String pkg,
            String processName,
            boolean[] outEarly,
            Set<String> outAllProcesses
    ) {
        JSONArray owners = new JSONArray();
        if (pkg == null) return owners;
        String trimmedPkg = pkg.trim();
        String safePkg = trimmedPkg.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safePkg.isEmpty()) return owners;

        File filesDir = context.getFilesDir();
        if (filesDir == null || !filesDir.isDirectory()) return owners;
        File[] scriptDirs = filesDir.listFiles();
        if (scriptDirs == null) return owners;
        Arrays.sort(scriptDirs, Comparator.comparing(File::getName));

        for (File sd : scriptDirs) {
            if (!sd.isDirectory()) continue;
            File extFile = new File(sd, EXT_FILE_PREFIX + safePkg + ".js");
            if (!extFile.exists() || !extFile.isFile()) continue;
            String code = readFileUtf8(extFile);
            if (code == null || code.trim().isEmpty()) continue;

            HeaderDirectives dir = parseHeaderDirectives(code);
            if (outAllProcesses != null) {
                if (dir.processes.isEmpty()) {
                    outAllProcesses.add(trimmedPkg);
                } else {
                    outAllProcesses.addAll(dir.processes);
                }
            }
            // The .early marker lives in the shared rootDir, so ANY script requesting @early
            // (even one targeting only a child process) must keep it enabled for every process.
            if (dir.early && outEarly != null && outEarly.length > 0) {
                outEarly[0] = true;
            }
            if (!matchesProcess(trimmedPkg, processName, dir.processes)) {
                continue;
            }
            String ownerId = sd.getName();
            String ownerToken = ensureOwnerToken(context, ownerId, trimmedPkg);
            try {
                JSONObject item = new JSONObject();
                item.put("owner", ownerId);
                item.put("ownerToken", ownerToken);
                item.put("code", code);
                owners.put(item);
            } catch (Exception ignored) {
            }
        }
        return owners;
    }

    /**
     * Builds a single-owner bundle entry for isolated incremental hot-reload so reloading Script A
     * never disrupts Script B inside the same target App.
     *
     * <p>If {@code ownerScriptId} no longer has a script matching {@code processName}, returns a
     * tombstone entry ({@code {owner, remove: true}}) so the target App unloads only that owner.</p>
     */
    public static JSONArray buildSingleOwnerBundle(
            Context context,
            String ownerScriptId,
            String pkg,
            String processName
    ) {
        JSONArray arr = new JSONArray();
        if (ownerScriptId == null || ownerScriptId.trim().isEmpty() || pkg == null || pkg.trim().isEmpty()) {
            return arr;
        }
        String trimmedOwner = ownerScriptId.trim();
        String trimmedPkg = pkg.trim();
        String code = getScriptForOwner(context, trimmedOwner, trimmedPkg);
        boolean matches = false;
        if (code != null && !code.trim().isEmpty()) {
            HeaderDirectives dir = parseHeaderDirectives(code);
            matches = matchesProcess(trimmedPkg, processName, dir.processes);
        }
        try {
            JSONObject item = new JSONObject();
            item.put("owner", trimmedOwner);
            if (matches) {
                item.put("ownerToken", ensureOwnerToken(context, trimmedOwner, trimmedPkg));
                item.put("code", code);
            } else {
                item.put("remove", true);
            }
            arr.put(item);
        } catch (Exception ignored) {
        }
        return arr;
    }

    /**
     * Builds the complete bidirectional payload for {@code pkg} and {@code processName} using the
     * target App's real {@code baseDir} and validated {@code ipcSocketPath}.
     */
    public static BuiltPayload buildPayload(
            Context context,
            String pkg,
            String processName,
            String baseDir,
            String ipcSocketPath
    ) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String trimmedPkg = pkg.trim();
        boolean[] earlyFlag = new boolean[]{false};
        Set<String> allProcs = new LinkedHashSet<>();
        JSONArray owners = buildOwnerBundle(context, trimmedPkg, processName, earlyFlag, allProcs);
        if (owners.length() == 0 && allProcs.isEmpty()) {
            return null;
        }
        if (owners.length() == 0) {
            return new BuiltPayload(null, false, new ArrayList<>(allProcs), 0);
        }
        String bridgeToken = ensureBridgeToken(context, trimmedPkg);
        String fullScript = FridaScriptBuilder.build(
                trimmedPkg,
                processName,
                baseDir,
                ipcSocketPath,
                bridgeToken,
                loadBridgeTemplate(context),
                loadJavaBridge(context),
                owners
        );
        return new BuiltPayload(fullScript, earlyFlag[0], new ArrayList<>(allProcs), owners.length());
    }

    /**
     * Checks if any configured script for {@code pkg} requests {@code // @early}.
     * Scans every non-empty owner file regardless of its {@code @process} filter, so a script
     * targeting only a child process (e.g. {@code // @early} + {@code // @process :tools}) is
     * not deleted from {@code .early} by the main-process handshake.
     */
    public static boolean hasEarlyDirective(Context context, String pkg) {
        if (context == null || pkg == null || pkg.trim().isEmpty()) return false;
        String trimmedPkg = pkg.trim();
        String safePkg = trimmedPkg.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safePkg.isEmpty()) return false;
        File filesDir = context.getFilesDir();
        if (filesDir == null || !filesDir.isDirectory()) return false;
        File[] scriptDirs = filesDir.listFiles();
        if (scriptDirs == null) return false;
        for (File sd : scriptDirs) {
            if (sd == null || !sd.isDirectory()) continue;
            File extFile = new File(sd, EXT_FILE_PREFIX + safePkg + ".js");
            if (extFile.length() <= 0) continue;
            // Single read: check blank + parse directives from the same string.
            String code = readFileUtf8(extFile);
            if (code == null || code.trim().isEmpty()) continue;
            if (parseHeaderDirectives(code).early) return true;
        }
        return false;
    }

    /**
     * Lists all process specs declared by owner scripts of {@code pkg} (no process filtering),
     * used to pre-sync the target App's {@code .processes} marker via Root.
     */
    public static List<String> listDeclaredProcesses(Context context, String pkg) {
        List<String> out = new ArrayList<>();
        if (context == null || pkg == null || pkg.trim().isEmpty()) return out;
        String trimmedPkg = pkg.trim();
        String safePkg = trimmedPkg.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safePkg.isEmpty()) return out;
        File filesDir = context.getFilesDir();
        if (filesDir == null || !filesDir.isDirectory()) return out;
        File[] scriptDirs = filesDir.listFiles();
        if (scriptDirs == null) return out;
        Set<String> specs = new LinkedHashSet<>();
        boolean anyScript = false;
        for (File sd : scriptDirs) {
            if (sd == null || !sd.isDirectory()) continue;
            File extFile = new File(sd, EXT_FILE_PREFIX + safePkg + ".js");
            if (extFile.length() <= 0) continue;
            // Single read: check blank + parse directives from the same string.
            String code = readFileUtf8(extFile);
            if (code == null || code.trim().isEmpty()) continue;
            anyScript = true;
            HeaderDirectives dir = parseHeaderDirectives(code);
            if (dir.processes.isEmpty()) {
                specs.add(trimmedPkg);
            } else {
                specs.addAll(dir.processes);
            }
        }
        if (anyScript && specs.isEmpty()) specs.add(trimmedPkg);
        out.addAll(specs);
        return out;
    }

    private static String readFileUtf8(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.e(TAG, "readFileUtf8 failed: " + file, t);
            return null;
        }
    }

    /** Reads the bidirectional bridge template from {@code assets/frida_bridge.js} (cached). */
    public static String loadBridgeTemplate(Context context) {
        synchronized (LOCK) {
            if (sBridgeTemplateCache != null) return sBridgeTemplateCache;
            sBridgeTemplateCache = readAssetUtf8(context, FridaProtocol.ASSET_BRIDGE_TEMPLATE,
                    "// frida_bridge.js asset missing\n");
            return sBridgeTemplateCache;
        }
    }

    /** Reads the compiled frida-java-bridge bundle bundled as an asset (cached). */
    public static String loadJavaBridge(Context context) {
        synchronized (LOCK) {
            if (sJavaBridgeCache != null) return sJavaBridgeCache;
            sJavaBridgeCache = readAssetUtf8(context, FridaProtocol.ASSET_JAVA_BRIDGE,
                    "// frida-java-bridge asset missing\n");
            return sJavaBridgeCache;
        }
    }

    private static String readAssetUtf8(Context context, String assetName, String fallback) {
        try {
            AssetManager am = context.getApplicationContext().getAssets();
            try (InputStream in = am.open(assetName)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load " + assetName, t);
            return fallback;
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
