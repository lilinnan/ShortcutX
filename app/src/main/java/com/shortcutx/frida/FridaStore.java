package com.shortcutx.frida;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Iterator;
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
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(pkg);
            return entry == null ? null : entry.optString("token", null);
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

    /** Builds the complete script payload (java bridge + bootstrap + user handlers). */
    public static String buildFullScript(Context context, String pkg) {
        synchronized (LOCK) {
            JSONObject all = readAll(context);
            JSONObject entry = all.optJSONObject(pkg);
            if (entry == null) return null;
            String userJs = entry.optString("script", "");
            String token = entry.optString("token", "");
            return FridaScriptBuilder.build(pkg, token, loadJavaBridge(context), userJs);
        }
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
