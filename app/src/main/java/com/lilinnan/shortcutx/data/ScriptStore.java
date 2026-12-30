package com.lilinnan.shortcutx.data;

import com.lilinnan.shortcutx.ScriptApi;
import com.lilinnan.shortcutx.ScriptEngine;
import com.lilinnan.shortcutx.frida.FridaStore;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;

import com.lilinnan.shortcutx.R;
import com.lilinnan.shortcutx.ShareTargetActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Stores user-defined and built-in JavaScript shortcut functions, execution logs,
 * last hook heartbeat, and provides JSON backup/restore + built-in script templates.
 */
public final class ScriptStore {

    private static final String PREF_SCRIPTS = "shortcutx_scripts";
    private static final String KEY_SEEDED = "seeded_v1";
    private static final String ASSETS_SCRIPTS_DIR = "scripts";
    private static final String KEY_LAST_HOOK_TS = "last_hook_ts";
    private static final String KEY_SHARE_ENABLED_IDS = "share_enabled_ids";
    public static final String SCRIPT_FILE_NAME = "script.js";
    public static final String META_FILE_NAME = "meta.json";
    private static final Pattern SETTINGS_FN_PATTERN = Pattern.compile("\\bfunction\\s+settings\\s*\\(");

    private static final String PREF_LOGS = "shortcutx_logs";
    private static final String KEY_LOGS_JSON = "logs_json";
    private static final int MAX_LOGS = 120;

    /** Dedicated lock & in-memory ring buffer so {@code api.log} never blocks script file I/O. */
    private static final Object LOG_LOCK = new Object();
    private static java.util.ArrayDeque<String> sLogRing;
    private static final java.util.concurrent.atomic.AtomicBoolean sLogFlushScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.ExecutorService LOG_WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "shortcutx-log-writer");
                t.setDaemon(true);
                return t;
            });

    /** Parsed header metadata extracted from leading {@code //} annotations of a script. */
    public static final class HeaderMeta {
        public final String name;
        public final String description;
        public final boolean isModule;
        public final boolean allowReentrant;
        public final List<String> keepAlivePackages;

        public HeaderMeta(String name, String description, boolean isModule, List<String> keepAlivePackages) {
            this(name, description, isModule, false, keepAlivePackages);
        }

        public HeaderMeta(String name, String description, boolean isModule, boolean allowReentrant, List<String> keepAlivePackages) {
            this.name = name == null ? "" : name;
            this.description = description == null ? "" : description;
            this.isModule = isModule;
            this.allowReentrant = allowReentrant;
            this.keepAlivePackages = keepAlivePackages == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(keepAlivePackages);
        }
    }

    /**
     * Parses leading header annotations from a script:
     * <ul>
     *   <li>{@code // @name <title>}</li>
     *   <li>{@code // @description <desc>} or {@code // @desc <desc>}</li>
     *   <li>{@code // @module} (or {@code // @module true}) — marks a reusable module script</li>
     *   <li>{@code // @reentrant} (aliases: {@code @concurrent}, {@code @allowConcurrent}) — allows concurrent re-entry of the same script</li>
     *   <li>{@code // @keepAlive <pkg1, pkg2>} (aliases: {@code @unfreeze}, {@code @noRestrict})</li>
     * </ul>
     */
    public static HeaderMeta parseFullHeaderMeta(String code, String fallbackName) {
        String name = fallbackName == null ? "" : fallbackName;
        String desc = "";
        boolean isModule = false;
        boolean allowReentrant = false;
        java.util.LinkedHashSet<String> keepAlive = new java.util.LinkedHashSet<>();
        if (code != null) {
            String[] lines = code.split("\\r?\\n");
            int limit = Math.min(lines.length, 40);
            for (int i = 0; i < limit; i++) {
                String line = lines[i].trim();
                if (line.startsWith("//")) {
                    String comment = line.substring(2).trim();
                    if (comment.startsWith("@name")) {
                        String val = comment.substring(5).trim();
                        if (!val.isEmpty()) name = val;
                    } else if (comment.startsWith("@description")) {
                        desc = comment.substring(12).trim();
                    } else if (comment.startsWith("@desc")) {
                        desc = comment.substring(5).trim();
                    } else if (comment.equals("@module") || comment.startsWith("@module ") || comment.startsWith("@module\t")) {
                        String val = comment.length() > 7 ? comment.substring(7).trim() : "";
                        isModule = val.isEmpty() || "true".equalsIgnoreCase(val) || "1".equals(val) || "yes".equalsIgnoreCase(val);
                    } else if (matchesBoolTag(comment, "@reentrant")
                            || matchesBoolTag(comment, "@concurrent")
                            || matchesBoolTag(comment, "@allowConcurrent")) {
                        allowReentrant = parseBoolTagValue(comment);
                    } else if (comment.startsWith("@keepAlive") || comment.startsWith("@keepalive")
                            || comment.startsWith("@unfreeze") || comment.startsWith("@noRestrict")) {
                        int sp = comment.indexOf(' ');
                        int tb = comment.indexOf('\t');
                        int cut = (sp >= 0 && tb >= 0) ? Math.min(sp, tb) : Math.max(sp, tb);
                        if (cut > 0) {
                            String rawPkgs = comment.substring(cut + 1).trim();
                            for (String part : rawPkgs.split("[,;\\s]+")) {
                                String p = part.trim();
                                if (p.matches("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")) {
                                    keepAlive.add(p);
                                }
                            }
                        }
                    }
                } else if (!line.isEmpty()) {
                    break;
                }
            }
        }
        return new HeaderMeta(name, desc, isModule, allowReentrant, new ArrayList<>(keepAlive));
    }

    private static boolean matchesBoolTag(String comment, String tag) {
        if (comment.equalsIgnoreCase(tag)) return true;
        if (comment.length() > tag.length() && comment.regionMatches(true, 0, tag, 0, tag.length())) {
            char next = comment.charAt(tag.length());
            return next == ' ' || next == '\t';
        }
        return false;
    }

    private static boolean parseBoolTagValue(String comment) {
        int sp = comment.indexOf(' ');
        int tb = comment.indexOf('\t');
        int cut = (sp >= 0 && tb >= 0) ? Math.min(sp, tb) : Math.max(sp, tb);
        String val = cut > 0 ? comment.substring(cut + 1).trim() : "";
        return val.isEmpty() || "true".equalsIgnoreCase(val) || "1".equals(val) || "yes".equalsIgnoreCase(val);
    }

    public static String[] parseHeaderMeta(String code, String fallbackName) {
        HeaderMeta hm = parseFullHeaderMeta(code, fallbackName);
        return new String[]{hm.name, hm.description};
    }

    public static boolean isModuleScript(String code) {
        return parseFullHeaderMeta(code, "").isModule;
    }

    public static List<String> parseKeepAlivePackages(String code) {
        return parseFullHeaderMeta(code, "").keepAlivePackages;
    }

    private static final String ASSETS_DEMO_DIR = "demo";

    public static List<ScriptItem> getTemplates(Context context) {
        List<ScriptItem> templates = new ArrayList<>();
        if (context == null) return templates;
        android.content.res.AssetManager am = context.getAssets();
        String[] files;
        try {
            files = am.list(ASSETS_DEMO_DIR);
        } catch (Exception e) {
            return templates;
        }
        if (files == null) return templates;
        java.util.Arrays.sort(files, String::compareToIgnoreCase);
        for (String name : files) {
            if (name == null || !name.endsWith(".js")) continue;
            String code = readAssetUtf8(am, ASSETS_DEMO_DIR + "/" + name);
            if (code == null || code.trim().isEmpty()) continue;
            String fallback = name.substring(0, name.length() - 3);
            String[] meta = parseHeaderMeta(code, fallback);
            templates.add(new ScriptItem("", meta[0], meta[1], code, false));
        }
        return templates;
    }

    private static String readAssetUtf8(android.content.res.AssetManager am, String assetPath) {
        try (java.io.InputStream is = am.open(assetPath);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
    public static boolean hasSettingsFunction(String code) {
        return code != null && SETTINGS_FN_PATTERN.matcher(code).find();
    }

    public static File getScriptDir(Context context, String scriptId) {
        return ScriptPrefsXml.getScriptDir(context, scriptId);
    }

    public static File getScriptFile(Context context, String scriptId) {
        File dir = getScriptDir(context, scriptId);
        return dir == null ? null : new File(dir, SCRIPT_FILE_NAME);
    }

    public static File getMetaFile(Context context, String scriptId) {
        File dir = getScriptDir(context, scriptId);
        return dir == null ? null : new File(dir, META_FILE_NAME);
    }

    public static File getPrefsFile(Context context, String scriptId) {
        return ScriptPrefsXml.getPrefsFile(context, scriptId);
    }

    /** Deletes the script's isolated KV storage (`files/<scriptId>/prefs.xml` and any legacy pref). */
    public static void clearScriptStorage(Context context, String scriptId) {
        if (scriptId == null || scriptId.isEmpty()) return;
        ScriptPrefsXml.clear(context, scriptId);
        ScriptPrefsXml.evictCache(scriptId);
        String prefName = ScriptApi.PREF_KV_PREFIX + scriptId;
        try {
            context.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit().clear().commit();
            context.deleteSharedPreferences(prefName);
        } catch (Throwable ignored) {
        }
    }

    public static Set<String> getShareEnabledIds(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE);
        Set<String> raw = p.getStringSet(KEY_SHARE_ENABLED_IDS, null);
        return raw == null ? new HashSet<>() : new HashSet<>(raw);
    }

    public static boolean isShareEnabled(Context context, String scriptId) {
        return scriptId != null && getShareEnabledIds(context).contains(scriptId);
    }

    public static void setShareEnabled(Context context, String scriptId, boolean enabled) {
        if (scriptId == null || scriptId.isEmpty()) return;
        Set<String> set = getShareEnabledIds(context);
        if (enabled) set.add(scriptId);
        else set.remove(scriptId);
        context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_SHARE_ENABLED_IDS, set)
                .apply();
        syncShareShortcuts(context);
    }

    /** Publishes enabled scripts as Direct Share targets via Android ShortcutManager. */
    public static void syncShareShortcuts(Context context) {
        try {
            ShortcutManager sm = context.getSystemService(ShortcutManager.class);
            if (sm == null) return;
            Set<String> enabled = getShareEnabledIds(context);
            Set<String> cat = Collections.singleton("com.lilinnan.shortcutx.category.SHARE_TARGET");
            List<ShortcutInfo> infos = new ArrayList<>();
            int max = Math.max(1, sm.getMaxShortcutCountPerActivity());
            int rank = 0;
            for (ScriptItem item : getAll(context)) {
                if (!enabled.contains(item.id)) continue;
                if (infos.size() >= max) break;
                String label = (item.name == null || item.name.isEmpty()) ? item.id : item.name;
                Intent launch = new Intent(context, ShareTargetActivity.class);
                launch.setAction(Intent.ACTION_SEND);
                launch.setType("*/*");
                launch.putExtra(ShareTargetActivity.EXTRA_DIRECT_SCRIPT_ID, item.id);
                ShortcutInfo.Builder b = new ShortcutInfo.Builder(context, "share_" + item.id)
                        .setShortLabel(label)
                        .setLongLabel(label)
                        .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                        .setCategories(cat)
                        .setRank(rank++)
                        .setIntent(launch)
                        .setPerson(new android.app.Person.Builder().setName(label).build())
                        .setLongLived(true);
                infos.add(b.build());
            }
            sm.setDynamicShortcuts(infos);
        } catch (Throwable ignored) {
        }
    }

    public static void markHookActive(Context context) {
        context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_HOOK_TS, System.currentTimeMillis())
                .apply();
    }

    public static long getLastHookTimestamp(Context context) {
        return context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_HOOK_TS, 0L);
    }

    public static String normalizeRemoteUrl(String url) {
        if (url == null) return "";
        String trimmed = url.trim();
        // Convert github.com/user/repo/blob/branch/file -> raw.githubusercontent.com/user/repo/branch/file
        if (trimmed.contains("github.com/") && trimmed.contains("/blob/")) {
            trimmed = trimmed.replace("https://github.com/", "https://raw.githubusercontent.com/")
                    .replace("/blob/", "/");
        }
        return trimmed;
    }

    public static String newGeneratedId() {
        return ShortcutTriggers.CUSTOM_PREFIX + "fn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    public static synchronized void ensureSeeded(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_SEEDED, false)) {
            return;
        }
        // Dynamically seed every built-in script directory inside assets/scripts/<scriptId>/
        seedScriptsFromAssets(context);
        prefs.edit().putBoolean(KEY_SEEDED, true).commit();
    }

    private static void seedScriptsFromAssets(Context context) {
        android.content.res.AssetManager am = context.getAssets();
        String[] folders;
        try {
            folders = am.list(ASSETS_SCRIPTS_DIR);
        } catch (Exception e) {
            return;
        }
        if (folders == null) return;
        File filesDir = context.getFilesDir();
        if (filesDir == null) return;
        for (String folder : folders) {
            if (folder == null || folder.trim().isEmpty()) continue;
            String assetFolderPath = ASSETS_SCRIPTS_DIR + "/" + folder;
            String[] entries;
            try {
                entries = am.list(assetFolderPath);
            } catch (Exception e) {
                continue;
            }
            if (entries == null || entries.length == 0) continue;
            File targetDir = new File(filesDir, folder);
            if (!targetDir.exists() && !targetDir.mkdirs()) continue;
            for (String fileName : entries) {
                if (fileName == null || fileName.isEmpty()) continue;
                File outFile = new File(targetDir, fileName);
                // Do not overwrite user-modified files if the script folder already existed
                if (outFile.exists()) continue;
                copyAssetFile(am, assetFolderPath + "/" + fileName, outFile);
            }
        }
    }

    private static void copyAssetFile(android.content.res.AssetManager am, String assetPath, File outFile) {
        try (java.io.InputStream is = am.open(assetPath);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
        } catch (Exception ignored) {
        }
    }

    public static synchronized List<ScriptItem> getAll(Context context) {
        ensureSeeded(context);
        List<ScriptItem> result = new ArrayList<>();
        File filesDir = context.getFilesDir();
        if (filesDir == null || !filesDir.exists()) return result;
        File[] children = filesDir.listFiles();
        if (children == null) return result;
        for (File dir : children) {
            if (!dir.isDirectory()) continue;
            ScriptItem item = readScriptFromDir(dir);
            if (item != null) {
                result.add(item);
            }
        }
        Collections.sort(result, (a, b) -> {
            if (a.builtIn != b.builtIn) return a.builtIn ? -1 : 1;
            return a.id.compareToIgnoreCase(b.id);
        });
        return result;
    }

    /** Returns only runnable scripts (excluding {@code @module} library scripts). */
    public static List<ScriptItem> getRunnableScripts(Context context) {
        List<ScriptItem> out = new ArrayList<>();
        for (ScriptItem item : getAll(context)) {
            if (!item.isModule) out.add(item);
        }
        return out;
    }

    public static synchronized ScriptItem findById(Context context, String id) {
        if (id == null || id.trim().isEmpty()) return null;
        ensureSeeded(context);
        File dir = getScriptDir(context, id);
        if (dir == null || !dir.isDirectory()) return null;
        return readScriptFromDir(dir);
    }

    public static synchronized void saveAll(Context context, List<ScriptItem> items) {
        Set<String> keepIds = new HashSet<>();
        if (items != null) {
            for (ScriptItem item : items) {
                if (item == null || item.id == null || item.id.trim().isEmpty()) continue;
                writeScriptToDir(context, item, null);
                keepIds.add(ScriptPrefsXml.sanitizeId(item.id));
            }
        }
        File filesDir = context.getFilesDir();
        if (filesDir != null && filesDir.exists()) {
            File[] children = filesDir.listFiles();
            if (children != null) {
                for (File dir : children) {
                    if (!dir.isDirectory()) continue;
                    File js = new File(dir, SCRIPT_FILE_NAME);
                    if (js.exists() && !keepIds.contains(dir.getName())) {
                        ScriptPrefsXml.evictCache(dir.getName());
                        ScriptEngine.evictCompiledCache(dir.getName());
                        deleteRecursive(dir);
                        FridaStore.invalidateOwnerTokenCache(dir.getName());
                    }
                }
            }
        }
    }

    public static synchronized void upsert(Context context, ScriptItem item) {
        if (item == null || item.id == null || item.id.trim().isEmpty()) return;
        ensureSeeded(context);
        writeScriptToDir(context, item, null);
        ScriptEngine.evictCompiledCache(item.id);
    }

    /**
     * Deletes the script folder (`files/<scriptId>/`) and clears every shortcut binding / rule
     * reference, compiled cache entry, and orphan Frida bridge tokens/cache files.
     *
     * @return number of cleared binding references
     */
    public static synchronized int delete(Context context, String id) {
        if (id == null || id.trim().isEmpty()) return 0;
        ensureSeeded(context);
        ScriptEngine.evictCompiledCache(id);
        // Collect this owner's target packages BEFORE deleting its files so only the affected
        // packages' pending handshakes are cleared (never other Apps' in-flight downloads).
        Set<String> affectedFridaPkgs = new HashSet<>();
        try {
            affectedFridaPkgs.addAll(FridaStore.getAllScriptsForOwner(context, id).keySet());
        } catch (Throwable ignored) {
        }
        clearScriptStorage(context, id);
        File dir = getScriptDir(context, id);
        if (dir != null && dir.exists()) {
            deleteRecursive(dir);
        }
        FridaStore.invalidateOwnerTokenCache(id);
        try {
            FridaStore.pruneOrphanBridgeTokens(context);
            // R3-13: packages still owned by other scripts must re-sync .early/.processes markers
            // (the deleted script may have been the only one declaring @early / @process).
            for (String p : affectedFridaPkgs) {
                if (FridaStore.hasAnyOwnerForPackage(context, p)) {
                    com.lilinnan.shortcutx.FridaHub.syncMarkersAsync(context, p);
                }
            }
        } catch (Throwable ignored) {
        }
        setShareEnabled(context, id, false);
        try {
            return TriggerRuleStore.removeScriptReferences(context, id);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static ScriptItem readScriptFromDir(File dir) {
        File jsFile = new File(dir, SCRIPT_FILE_NAME);
        if (!jsFile.exists() || !jsFile.isFile()) return null;
        String code = readFileUtf8(jsFile);
        if (code == null) code = "";
        JSONObject meta = readMetaJson(new File(dir, META_FILE_NAME));
        String fallbackId = dir.getName();
        String[] header = parseHeaderMeta(code, fallbackId);
        if (meta != null) {
            String id = meta.optString("id", fallbackId);
            if (id.isEmpty()) id = fallbackId;
            String name = meta.optString("name", header[0]);
            if (name.isEmpty()) name = header[0];
            String desc = meta.optString("description", header[1]);
            boolean builtIn = meta.optBoolean("builtIn", false);
            String sourceUrl = meta.optString("sourceUrl", "");
            return new ScriptItem(id, name, desc, code, builtIn, sourceUrl);
        }
        return new ScriptItem(fallbackId, header[0], header[1], code, false, "");
    }

    private static void writeScriptToDir(Context context, ScriptItem item, String overrideInitHash) {
        File dir = getScriptDir(context, item.id);
        if (dir == null) return;
        if (!dir.exists() && !dir.mkdirs()) return;

        File jsFile = new File(dir, SCRIPT_FILE_NAME);
        writeFileAtomic(jsFile, item.code == null ? "" : item.code);

        File metaFile = new File(dir, META_FILE_NAME);
        JSONObject existing = readMetaJson(metaFile);
        JSONObject meta = new JSONObject();
        try {
            meta.put("id", item.id);
            meta.put("name", item.name == null ? "" : item.name);
            meta.put("description", item.description == null ? "" : item.description);
            meta.put("builtIn", item.builtIn);
            meta.put("sourceUrl", item.sourceUrl == null ? "" : item.sourceUrl);
            String hashToKeep = overrideInitHash != null
                    ? overrideInitHash
                    : (existing != null ? existing.optString("initHash", "") : "");
            if (!hashToKeep.isEmpty()) {
                meta.put("initHash", hashToKeep);
            }
            writeFileAtomic(metaFile, meta.toString(2));
        } catch (Exception ignored) {
        }
        ScriptEngine.evictCompiledCache(item.id);
    }

    private static JSONObject readMetaJson(File file) {
        if (file == null || !file.exists() || !file.isFile()) return null;
        String text = readFileUtf8(file);
        if (text == null || text.trim().isEmpty()) return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static String readFileUtf8(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeFileAtomic(File target, String content) {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(target.getPath() + "." + android.os.Process.myPid()
                + "." + System.nanoTime() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return;
        }
        // POSIX rename(2) atomically replaces the target; never delete the target first.
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public static String exportBackupJson(Context context) {
        try {
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("exportedAt", System.currentTimeMillis());

            JSONArray scriptsArr = new JSONArray();
            for (ScriptItem s : getAll(context)) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                o.put("description", s.description);
                o.put("code", s.code);
                o.put("builtIn", s.builtIn);
                o.put("sourceUrl", s.sourceUrl == null ? "" : s.sourceUrl);
                Map<String, String> fridaMap = FridaStore.getAllScriptsForOwner(context, s.id);
                if (!fridaMap.isEmpty()) {
                    JSONObject fridaObj = new JSONObject();
                    for (Map.Entry<String, String> fe : fridaMap.entrySet()) {
                        fridaObj.put(fe.getKey(), fe.getValue());
                    }
                    o.put("fridaScripts", fridaObj);
                }
                scriptsArr.put(o);
            }
            root.put("scripts", scriptsArr);

            JSONObject rulesObj = new JSONObject();
            for (String action : ShortcutTriggers.all().keySet()) {
                rulesObj.put(action, TriggerRuleStore.toJson(TriggerRuleStore.get(context, action)));
            }
            root.put("rules", rulesObj);
            return root.toString(2);
        } catch (Exception e) {
            return "{}";
        }
    }

    public static int importBackupJson(Context context, String jsonStr, ScriptApi api) {
        int count = 0;
        try {
            JSONObject root = new JSONObject(jsonStr);
            JSONArray scriptsArr = root.optJSONArray("scripts");
            if (scriptsArr != null) {
                for (int i = 0; i < scriptsArr.length(); i++) {
                    JSONObject o = scriptsArr.getJSONObject(i);
                    ScriptItem item = new ScriptItem(
                            o.optString("id", newGeneratedId()),
                            o.optString("name", "未命名脚本"),
                            o.optString("description", ""),
                            o.optString("code", ""),
                            o.optBoolean("builtIn", false),
                            o.optString("sourceUrl", "")
                    );
                    upsert(context, item);
                    JSONObject fridaObj = o.optJSONObject("fridaScripts");
                    if (fridaObj != null) {
                        java.util.Iterator<String> fIt = fridaObj.keys();
                        while (fIt.hasNext()) {
                            String pkg = fIt.next();
                            String fCode = fridaObj.optString(pkg, "");
                            if (!pkg.trim().isEmpty() && !fCode.isEmpty()) {
                                try {
                                    FridaStore.setScriptForOwner(context, item.id, pkg, fCode);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                    count++;
                }
            }
            JSONObject rulesObj = root.optJSONObject("rules");
            if (rulesObj != null) {
                for (String action : ShortcutTriggers.all().keySet()) {
                    JSONObject ro = rulesObj.optJSONObject(action);
                    if (ro != null) {
                        TriggerRuleStore.Rule r = TriggerRuleStore.fromJson(ro);
                        TriggerRuleStore.saveAndSync(context, api, action, r);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return count;
    }

    public static String normalizeId(String rawId) {
        String id = rawId == null ? "" : rawId.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_]", "_");
        if (id.isEmpty()) return newGeneratedId();
        if (!id.startsWith(ShortcutTriggers.CUSTOM_PREFIX)) {
            id = ShortcutTriggers.CUSTOM_PREFIX + id;
        }
        return id;
    }

    private static java.util.ArrayDeque<String> ensureLogRingLocked(Context context) {
        if (sLogRing != null) return sLogRing;
        java.util.ArrayDeque<String> ring = new java.util.ArrayDeque<>(MAX_LOGS);
        if (context != null) {
            try {
                SharedPreferences prefs = context.getApplicationContext()
                        .getSharedPreferences(PREF_LOGS, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_LOGS_JSON, "[]");
                JSONArray arr = new JSONArray(raw);
                int limit = Math.min(arr.length(), MAX_LOGS);
                for (int i = 0; i < limit; i++) {
                    ring.addLast(arr.getString(i));
                }
            } catch (Throwable ignored) {
            }
        }
        sLogRing = ring;
        return ring;
    }

    private static void scheduleLogFlush(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        if (!sLogFlushScheduled.compareAndSet(false, true)) return;
        LOG_WRITER.execute(() -> {
            try {
                try {
                    Thread.sleep(150L); // Coalesce bursts of api.log() into a single disk write
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                sLogFlushScheduled.set(false);
                JSONArray arr = new JSONArray();
                synchronized (LOG_LOCK) {
                    if (sLogRing != null) {
                        for (String s : sLogRing) arr.put(s);
                    }
                }
                app.getSharedPreferences(PREF_LOGS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LOGS_JSON, arr.toString())
                        .apply();
            } catch (Throwable ignored) {
                sLogFlushScheduled.set(false);
            }
        });
    }

    public static void appendLog(Context context, String message) {
        String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
        String line = "[" + ts + "] " + (message == null ? "" : message);
        synchronized (LOG_LOCK) {
            java.util.ArrayDeque<String> ring = ensureLogRingLocked(context);
            ring.addFirst(line);
            while (ring.size() > MAX_LOGS) {
                ring.removeLast();
            }
        }
        scheduleLogFlush(context);
    }

    public static List<String> getLogs(Context context) {
        synchronized (LOG_LOCK) {
            return new ArrayList<>(ensureLogRingLocked(context));
        }
    }

    public static void clearLogs(Context context) {
        synchronized (LOG_LOCK) {
            if (sLogRing == null) sLogRing = new java.util.ArrayDeque<>(MAX_LOGS);
            else sLogRing.clear();
        }
        if (context != null) {
            context.getApplicationContext().getSharedPreferences(PREF_LOGS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LOGS_JSON, "[]")
                    .apply();
        }
    }
}
