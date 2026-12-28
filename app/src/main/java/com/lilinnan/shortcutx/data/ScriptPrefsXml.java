package com.lilinnan.shortcutx.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Xml;

import com.lilinnan.shortcutx.ScriptApi;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-script isolated key-value storage backed by {@code files/<scriptId>/prefs.xml}
 * using the standard Android {@code <map><string name="...">...</string></map>} format.
 */
public final class ScriptPrefsXml {

    private static final String PREFS_FILE_NAME = "prefs.xml";
    private static final ConcurrentHashMap<String, Map<String, String>> CACHE = new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();

    private ScriptPrefsXml() {}

    public static String sanitizeId(String scriptId) {
        if (scriptId == null) return "";
        String s = scriptId.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return "";
        return s;
    }

    public static File getScriptDir(Context context, String scriptId) {
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return null;
        return new File(context.getFilesDir(), safe);
    }

    public static File getPrefsFile(Context context, String scriptId) {
        File dir = getScriptDir(context, scriptId);
        if (dir == null) return null;
        return new File(dir, PREFS_FILE_NAME);
    }

    public static String get(Context context, String scriptId, String key, String defaultValue) {
        if (key == null) return defaultValue;
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return defaultValue;
        synchronized (LOCK) {
            Map<String, String> map = loadLocked(context, safe);
            return map.containsKey(key) ? map.get(key) : defaultValue;
        }
    }

    public static void put(Context context, String scriptId, String key, String value) {
        if (key == null) return;
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return;
        synchronized (LOCK) {
            Map<String, String> map = loadLocked(context, safe);
            if (value == null) {
                map.remove(key);
            } else {
                map.put(key, value);
            }
            saveLocked(context, safe, map);
        }
    }

    public static void remove(Context context, String scriptId, String key) {
        if (key == null) return;
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return;
        synchronized (LOCK) {
            Map<String, String> map = loadLocked(context, safe);
            if (map.remove(key) != null) {
                saveLocked(context, safe, map);
            }
        }
    }

    public static void clear(Context context, String scriptId) {
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return;
        synchronized (LOCK) {
            Map<String, String> map = new LinkedHashMap<>();
            CACHE.put(safe, map);
            File prefsFile = getPrefsFile(context, safe);
            if (prefsFile != null && prefsFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                prefsFile.delete();
            }
        }
    }

    public static List<String> keys(Context context, String scriptId) {
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return new ArrayList<>();
        synchronized (LOCK) {
            Map<String, String> map = loadLocked(context, safe);
            return new ArrayList<>(map.keySet());
        }
    }

    public static void evictCache(String scriptId) {
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return;
        synchronized (LOCK) {
            CACHE.remove(safe);
        }
    }

    /**
     * Migrates legacy {@code shared_prefs/shortcutx_kv_<scriptId>.xml} into
     * {@code files/<scriptId>/prefs.xml} and removes the legacy SharedPreferences file.
     */
    public static void migrateFromSharedPrefs(Context context, String scriptId) {
        String safe = sanitizeId(scriptId);
        if (safe.isEmpty()) return;
        String prefName = ScriptApi.PREF_KV_PREFIX + scriptId;
        try {
            File legacyXml = new File(new File(context.getApplicationInfo().dataDir, "shared_prefs"), prefName + ".xml");
            SharedPreferences sp = context.getSharedPreferences(prefName, Context.MODE_PRIVATE);
            Map<String, ?> legacyAll = sp.getAll();
            if (!legacyAll.isEmpty()) {
                synchronized (LOCK) {
                    Map<String, String> current = loadLocked(context, safe);
                    for (Map.Entry<String, ?> entry : legacyAll.entrySet()) {
                        String k = entry.getKey();
                        Object v = entry.getValue();
                        if (k != null && !current.containsKey(k)) {
                            current.put(k, v == null ? "" : String.valueOf(v));
                        }
                    }
                    saveLocked(context, safe, current);
                }
            }
            if (!legacyAll.isEmpty() || legacyXml.exists()) {
                sp.edit().clear().commit();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    context.deleteSharedPreferences(prefName);
                }
                if (legacyXml.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    legacyXml.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Map<String, String> loadLocked(Context context, String safeId) {
        Map<String, String> cached = CACHE.get(safeId);
        if (cached != null) {
            return cached;
        }
        Map<String, String> map = new LinkedHashMap<>();
        File file = getPrefsFile(context, safeId);
        if (file != null && file.exists() && file.canRead()) {
            try (FileInputStream fis = new FileInputStream(file)) {
                XmlPullParser parser = Xml.newPullParser();
                parser.setInput(fis, StandardCharsets.UTF_8.name());
                int event = parser.getEventType();
                String currentName = null;
                String currentTag = null;
                StringBuilder textBuf = null;
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        String tag = parser.getName();
                        if ("string".equals(tag)) {
                            currentTag = tag;
                            currentName = parser.getAttributeValue(null, "name");
                            textBuf = new StringBuilder();
                        } else if ("int".equals(tag) || "long".equals(tag)
                                || "float".equals(tag) || "boolean".equals(tag)) {
                            String name = parser.getAttributeValue(null, "name");
                            String val = parser.getAttributeValue(null, "value");
                            if (name != null) {
                                map.put(name, val == null ? "" : val);
                            }
                        }
                    } else if (event == XmlPullParser.TEXT) {
                        if (textBuf != null) {
                            textBuf.append(parser.getText());
                        }
                    } else if (event == XmlPullParser.END_TAG) {
                        if ("string".equals(parser.getName()) && "string".equals(currentTag)) {
                            if (currentName != null && textBuf != null) {
                                map.put(currentName, textBuf.toString());
                            }
                            currentName = null;
                            currentTag = null;
                            textBuf = null;
                        }
                    }
                    event = parser.next();
                }
            } catch (Throwable ignored) {
            }
        }
        CACHE.put(safeId, map);
        return map;
    }

    private static void saveLocked(Context context, String safeId, Map<String, String> map) {
        File dir = getScriptDir(context, safeId);
        if (dir == null) return;
        if (!dir.exists() && !dir.mkdirs()) return;

        File target = new File(dir, PREFS_FILE_NAME);
        File tmp = new File(dir, PREFS_FILE_NAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            XmlSerializer ser = Xml.newSerializer();
            ser.setOutput(fos, StandardCharsets.UTF_8.name());
            ser.startDocument(StandardCharsets.UTF_8.name(), true);
            ser.text("\n");
            ser.startTag(null, "map");
            ser.text("\n");
            for (Map.Entry<String, String> entry : map.entrySet()) {
                if (entry.getKey() == null) continue;
                ser.text("    ");
                ser.startTag(null, "string");
                ser.attribute(null, "name", entry.getKey());
                ser.text(entry.getValue() == null ? "" : entry.getValue());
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
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return;
        }

        if (!tmp.renameTo(target)) {
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(target);
        }
    }
}
