package com.lilinnan.shortcutx.api;

import android.content.Context;
import android.content.SharedPreferences;

import com.lilinnan.shortcutx.ScriptApi;
import com.lilinnan.shortcutx.data.ScriptPrefsXml;

import org.json.JSONArray;

/**
 * Per-script isolated persistent KV storage exposed as {@code api.store}.
 * Data is stored in {@code files/<scriptId>/prefs.xml}.
 */
public final class StoreApi {

    private static final String PREF_FALLBACK = "shortcutx_kv";
    private final ApiHost mHost;

    public StoreApi(ApiHost host) {
        this.mHost = host;
    }

    private SharedPreferences fallbackPrefs() {
        String name = (mHost.scriptId != null) ? (ScriptApi.PREF_KV_PREFIX + mHost.scriptId) : PREF_FALLBACK;
        return mHost.context.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    public String get(String key) {
        return get(key, "");
    }

    public String get(String key, String defaultValue) {
        if (mHost.scriptId != null) {
            return ScriptPrefsXml.get(mHost.context, mHost.scriptId, key, defaultValue);
        }
        return fallbackPrefs().getString(key, defaultValue);
    }

    public void set(String key, String value) {
        if (mHost.scriptId != null) {
            ScriptPrefsXml.put(mHost.context, mHost.scriptId, key, value);
            return;
        }
        fallbackPrefs().edit().putString(key, value).apply();
    }

    public void remove(String key) {
        if (mHost.scriptId != null) {
            ScriptPrefsXml.remove(mHost.context, mHost.scriptId, key);
            return;
        }
        fallbackPrefs().edit().remove(key).apply();
    }

    public void clear() {
        if (mHost.scriptId != null) {
            ScriptPrefsXml.clear(mHost.context, mHost.scriptId);
            return;
        }
        fallbackPrefs().edit().clear().apply();
    }

    /** Returns all stored keys as a native JS string array. */
    public Object keys() {
        JSONArray arr = new JSONArray();
        if (mHost.scriptId != null) {
            for (String k : ScriptPrefsXml.keys(mHost.context, mHost.scriptId)) {
                arr.put(k);
            }
        } else {
            for (String k : fallbackPrefs().getAll().keySet()) {
                arr.put(k);
            }
        }
        return mHost.toJs(arr);
    }
}
