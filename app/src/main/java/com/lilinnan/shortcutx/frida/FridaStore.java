package com.lilinnan.shortcutx.frida;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;
import android.util.Xml;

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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persistent store for per-package Frida handler scripts (stored in ShortcutX's private
 * SharedPreferences, isolated from the Rhino script KV store).
 *
 * <p>Each configured package gets a random bridge token, which is embedded in the script
 * pushed to the target App and verified on every command/reply broadcast.</p>
 */
public final class FridaStore {

    private static final String TAG = "ShortcutX-FridaStore";
    private static final String PREF = "shortcutx_frida_scripts";
    private static final String KEY_PACKAGES = "packages";
    private static final String ASSET_JAVA_BRIDGE = "frida_java_bridge.js";
    /** Reserved per-script XML for internal framework data (tokens, future flags; never exposed to JS). */
    public static final String INTERNAL_FILE_NAME = "internal.xml";
    private static final String KEY_TOKEN_PREFIX = "frida_token.";
    /** Filename prefix for per-script Frida extensions: {@code frida_<pkg>.js}. */
    public static final String EXT_FILE_PREFIX = "frida_";

    private static final Object LOCK = new Object();
    private static String sJavaBridgeCache;

    private FridaStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static JSONObject readAll(Context context) {
        try {
            String raw = prefs(context).getString(KEY_PACKAGES, "{}");
            return new JSONObject(raw == null ? "{}" : raw);
        } catch (Throwable t) {
            Log.e(TAG, "readAll failed", t);
            return new JSONObject();
        }
    }

    private static void writeAll(Context context, JSONObject obj) {
        prefs(context).edit().putString(KEY_PACKAGES, obj.toString()).commit();
    }

    /** Saves (or replaces) the handler script for the package. Generates a new bridge token. */
    public static JSONObject setScript(Context context, String pkg, String jsCode) throws Exception {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = new JSONObject();
            entry.put("script", jsCode == null ? "" : jsCode);
            entry.put("token", newToken());
            entry.put("updatedAt", System.currentTimeMillis());
            all.put(pkg, entry);
            writeAll(context, all);
            return entry;
        }
    }

    public static String getScript(Context context, String pkg) {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(pkg);
            return entry == null ? null : entry.optString("script", null);
        }
    }

    public static String getToken(Context context, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
        String safePkg = pkg.trim();
        File filesDir = context.getFilesDir();
        if (filesDir != null && filesDir.isDirectory()) {
            File[] scriptDirs = filesDir.listFiles();
            if (scriptDirs != null) {
                for (File sd : scriptDirs) {
                    if (!sd.isDirectory()) continue;
                    String tok = getOwnerToken(context, sd.getName(), safePkg);
                    if (tok != null && !tok.isEmpty()) return tok;
                }
            }
        }
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(safePkg);
            return entry == null ? null : entry.optString("token", null);
        }
    }

    public static File getOwnerInternalFile(Context context, String scriptId) {
        File dir = ScriptStore.getScriptDir(context, scriptId);
        return dir == null ? null : new File(dir, INTERNAL_FILE_NAME);
    }

    public static String getOwnerToken(Context context, String scriptId, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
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
        File tmp = new File(target.getPath() + ".tmp");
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
        if (!tmp.renameTo(target)) {
            if (target.exists()) //noinspection ResultOfMethodCallIgnored
                target.delete();
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(target);
        }
    }

    public static long getUpdatedAt(Context context, String pkg) {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(pkg);
            return entry == null ? 0 : entry.optLong("updatedAt", 0);
        }
    }

    public static boolean removeScript(Context context, String pkg) {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            if (!all.has(pkg)) return false;
            all.remove(pkg);
            writeAll(context, all);
            return true;
        }
    }

    public static JSONArray listPackages(Context context) {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONArray arr = new JSONArray();
            Iterator<String> it = all.keys();
            while (it.hasNext()) {
                String pkg = it.next();
                JSONObject entry = all.optJSONObject(pkg);
                JSONObject out = new JSONObject();
                try {
                    out.put("pkg", pkg);
                    out.put("updatedAt", entry == null ? 0 : entry.optLong("updatedAt", 0));
                    out.put("scriptLength", entry == null ? 0 : entry.optString("script", "").length());
                    arr.put(out);
                } catch (Exception ignored) {
                }
            }
            return arr;
        }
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

    /** Saves a per-script Frida extension at {@code files/<scriptId>/frida_<pkg>.js} and stores its token in {@code internal.xml}. */
    public static void setScriptForOwner(Context context, String scriptId, String pkg, String jsCode) throws Exception {
        File target = getOwnerScriptFile(context, scriptId, pkg);
        if (target == null) {
            throw new IllegalArgumentException("无效的 scriptId 或包名");
        }
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建目录: " + dir);
        }
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write((jsCode == null ? "" : jsCode).getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) //noinspection ResultOfMethodCallIgnored
                target.delete();
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(target);
        }
        ensureOwnerToken(context, scriptId, pkg);
    }

    public static String getScriptForOwner(Context context, String scriptId, String pkg) {
        File f = getOwnerScriptFile(context, scriptId, pkg);
        if (f == null || !f.exists() || !f.isFile()) return null;
        return readFileUtf8(f);
    }

    public static boolean removeScriptForOwner(Context context, String scriptId, String pkg) {
        File f = getOwnerScriptFile(context, scriptId, pkg);
        removeOwnerToken(context, scriptId, pkg);
        if (f == null || !f.exists()) return false;
        return f.delete();
    }

    /** Lists all Frida extension scripts owned by {@code scriptId} ({@code files/<scriptId>/frida_<pkg>.js}). */
    public static JSONArray listPackagesForOwner(Context context, String scriptId) {
        JSONArray arr = new JSONArray();
        File dir = ScriptStore.getScriptDir(context, scriptId);
        if (dir == null || !dir.isDirectory()) return arr;
        File[] files = dir.listFiles();
        if (files == null) return arr;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (!name.startsWith(EXT_FILE_PREFIX) || !name.endsWith(".js")) continue;
            String pkg = name.substring(EXT_FILE_PREFIX.length(), name.length() - 3);
            if (pkg.isEmpty()) continue;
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

    private static String ensureToken(Context context, String pkg) {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(pkg);
            if (entry != null) {
                String tok = entry.optString("token", "");
                if (!tok.isEmpty()) return tok;
            } else {
                entry = new JSONObject();
            }
            String tok = newToken();
            try {
                entry.put("token", tok);
                all.put(pkg, entry);
                writeAll(context, all);
            } catch (Exception ignored) {
            }
            return tok;
        }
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

    /**
     * Builds the complete script payload (java bridge + bootstrap + all handlers for {@code pkg}).
     * Every per-script file at {@code files/<scriptId>/<pkg>.js} is wrapped in an isolated IIFE
     * whose local {@code sxExport(name, fn)} automatically registers under {@code <scriptId>_<name>}.
     */
    public static String buildFullScript(Context context, String pkg) {
        String safePkg = pkg == null ? "" : pkg.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safePkg.isEmpty()) return null;

        StringBuilder combined = new StringBuilder();
        boolean hasAny = false;

        // 1. Scoped per-script Frida extensions: files/<scriptId>/frida_<pkg>.js
        File filesDir = context.getFilesDir();
        String firstOwnerToken = null;
        if (filesDir != null && filesDir.isDirectory()) {
            File[] scriptDirs = filesDir.listFiles();
            if (scriptDirs != null) {
                for (File sd : scriptDirs) {
                    if (!sd.isDirectory()) continue;
                    File extFile = new File(sd, EXT_FILE_PREFIX + safePkg + ".js");
                    if (!extFile.exists() || !extFile.isFile()) continue;
                    String code = readFileUtf8(extFile);
                    if (code == null || code.trim().isEmpty()) continue;
                    String ownerId = sd.getName();
                    if (firstOwnerToken == null) {
                        firstOwnerToken = ensureOwnerToken(context, ownerId, pkg);
                    }
                    hasAny = true;
                    combined.append("// ==== owner: ").append(ownerId).append(" ====\n");
                    combined.append("try {\n");
                    combined.append("__sx_tables[").append(jsQuote(ownerId)).append("] = __sx_tables[").append(jsQuote(ownerId)).append("] || {};\n");
                    combined.append("(function (sxExport) {\n");
                    combined.append(code);
                    combined.append("\n})(function (name, fn) {\n");
                    combined.append("  if (typeof fn !== 'function') throw new Error('sxExport 第二个参数必须是函数');\n");
                    combined.append("  __sx_tables[").append(jsQuote(ownerId)).append("][String(name)] = fn;\n");
                    combined.append("});\n");
                    combined.append("} catch (e) {\n");
                    combined.append("  __sxRawLog('frida ext error: ' + e + (e && e.stack ? '\\n' + e.stack : ''));\n");
                    combined.append("}\n\n");
                }
            }
        }

        // 2. Legacy global script fallback (if still present in shortcutx_frida_scripts)
        String token;
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(pkg);
            String legacyJs = entry == null ? "" : entry.optString("script", "");
            if (!legacyJs.trim().isEmpty()) {
                hasAny = true;
                combined.append("// ==== legacy global ====\n");
                combined.append(legacyJs).append("\n");
            }
            if (!hasAny) return null;
            token = firstOwnerToken != null
                    ? firstOwnerToken
                    : ((entry != null && !entry.optString("token", "").isEmpty())
                        ? entry.optString("token", "")
                        : ensureToken(context, pkg));
        }

        return FridaScriptBuilder.build(pkg, token, loadJavaBridge(context), combined.toString());
    }

    private static String jsQuote(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    /** Reads the compiled frida-java-bridge bundle bundled as an asset (cached). */
    public static String loadJavaBridge(Context context) {
        synchronized (LOCK) {
            if (sJavaBridgeCache != null) return sJavaBridgeCache;
            try {
                AssetManager am = context.getApplicationContext().getAssets();
                try (InputStream in = am.open(ASSET_JAVA_BRIDGE)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(262144);
                    byte[] buf = new byte[32 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    sJavaBridgeCache = new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Failed to load " + ASSET_JAVA_BRIDGE, t);
                sJavaBridgeCache = "// frida-java-bridge asset missing\n";
            }
            return sJavaBridgeCache;
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
