package com.shortcutx.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-trigger advanced rule configuration:
 * - defaultScriptId: bound script ID (or "__menu__" for visual multi-menu)
 * - allowOnLockscreen: whether the trigger executes while keyguard is locked
 * - appOverrides: foreground packageName -> scriptId override
 * - menuScriptIds: scripts shown in the visual multi-choice menu
 */
public final class TriggerRuleStore {

    public static final String SPECIAL_MULTI_MENU = "shortcutx_multi_menu";
    public static final String SPECIAL_SYSTEM_DEFAULT = "__system_default__";
    public static final String LOCKSCREEN_SYS_DEFAULT_PREFIX = "shortcutx_lock_sys_";
    private static final String PREF = "shortcutx_rules";

    public static class Rule {
        public String defaultScriptId = "";
        public boolean allowOnLockscreen = true;
        public String lockscreenScriptId = "";
        public Map<String, String> appOverrides = new LinkedHashMap<>();
        public List<String> menuScriptIds = new ArrayList<>();
        public List<String> blacklist = new ArrayList<>();
    }

    private TriggerRuleStore() {
    }

    public static Rule get(Context context, String action) {
        SharedPreferences prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = prefs.getString(action, null);
        if (raw == null || raw.isEmpty()) {
            return new Rule();
        }
        try {
            return fromJson(new JSONObject(raw));
        } catch (Exception e) {
            return new Rule();
        }
    }

    public static void save(Context context, String action, Rule rule) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(action, toJson(rule).toString())
                .apply();
    }

    private static boolean isEmptyRule(Rule r) {
        return (r.defaultScriptId == null || r.defaultScriptId.isEmpty())
                && r.allowOnLockscreen
                && (r.lockscreenScriptId == null || r.lockscreenScriptId.isEmpty())
                && r.appOverrides.isEmpty()
                && r.menuScriptIds.isEmpty()
                && (r.blacklist == null || r.blacklist.isEmpty());
    }

    /**
     * Removes every binding/config reference to a deleted script:
     * defaultScriptId, appOverrides values, menuScriptIds, plus the matching
     * Settings.System override key ({@code shortcutx_<action>}) and native key.
     * If a trigger rule becomes completely empty it is removed as well.
     *
     * @return number of cleared references (for UI toast / API response)
     */
    public static int removeScriptReferences(Context context, String scriptId) {
        if (context == null || scriptId == null || scriptId.isEmpty()) return 0;
        int cleared = 0;
        SharedPreferences prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        Map<String, ?> all = prefs.getAll();
        java.util.Set<String> actions = new java.util.LinkedHashSet<>(ShortcutTriggers.all().keySet());
        actions.addAll(all.keySet());
        for (String action : actions) {
            Object rawObj = all.get(action);
            String raw = rawObj instanceof String ? (String) rawObj : null;
            boolean hadRule = raw != null && !raw.isEmpty();
            Rule rule;
            if (hadRule) {
                try {
                    rule = fromJson(new JSONObject(raw));
                } catch (Exception e) {
                    rule = new Rule();
                }
            } else {
                rule = new Rule();
            }
            boolean changed = false;
            if (scriptId.equals(rule.defaultScriptId)) {
                rule.defaultScriptId = "";
                changed = true;
                cleared++;
            }
            if (scriptId.equals(rule.lockscreenScriptId)) {
                rule.lockscreenScriptId = "";
                changed = true;
                cleared++;
            }
            Iterator<Map.Entry<String, String>> it = rule.appOverrides.entrySet().iterator();
            while (it.hasNext()) {
                if (scriptId.equals(it.next().getValue())) {
                    it.remove();
                    changed = true;
                    cleared++;
                }
            }
            while (rule.menuScriptIds.remove(scriptId)) {
                changed = true;
                cleared++;
            }
            if (SPECIAL_MULTI_MENU.equals(rule.defaultScriptId) && rule.menuScriptIds.isEmpty()) {
                rule.defaultScriptId = "";
                changed = true;
                cleared++;
            }

            // Clear Settings.System bindings pointing at the deleted script.
            String overrideKey = ShortcutTriggers.OVERRIDE_KEY_PREFIX + action;
            try {
                String curOverride = Settings.System.getString(context.getContentResolver(), overrideKey);
                if (scriptId.equals(curOverride)
                        || (SPECIAL_MULTI_MENU.equals(curOverride) && rule.defaultScriptId.isEmpty())) {
                    Settings.System.putString(context.getContentResolver(), overrideKey, null);
                    cleared++;
                    changed = true;
                }
                String curNative = Settings.System.getString(context.getContentResolver(), action);
                if (scriptId.equals(curNative)) {
                    Settings.System.putString(context.getContentResolver(), action, null);
                    cleared++;
                    changed = true;
                }
            } catch (Throwable ignored) {
            }

            if (changed || hadRule) {
                if (changed && !isEmptyRule(rule)) {
                    prefs.edit().putString(action, toJson(rule).toString()).apply();
                } else if (hadRule && (changed ? isEmptyRule(rule) : isEmptyRule(rule))) {
                    if (isEmptyRule(rule)) prefs.edit().remove(action).apply();
                } else if (changed) {
                    prefs.edit().putString(action, toJson(rule).toString()).apply();
                }
            }
        }
        return cleared;
    }

    public static JSONObject toJson(Rule r) {
        JSONObject o = new JSONObject();
        try {
            o.put("defaultScriptId", r.defaultScriptId == null ? "" : r.defaultScriptId);
            o.put("allowOnLockscreen", r.allowOnLockscreen);
            o.put("lockscreenScriptId", r.lockscreenScriptId == null ? "" : r.lockscreenScriptId);
            JSONObject appObj = new JSONObject();
            for (Map.Entry<String, String> e : r.appOverrides.entrySet()) {
                appObj.put(e.getKey(), e.getValue());
            }
            o.put("appOverrides", appObj);
            JSONArray menuArr = new JSONArray();
            for (String id : r.menuScriptIds) {
                menuArr.put(id);
            }
            o.put("menuScriptIds", menuArr);
            JSONArray blArr = new JSONArray();
            for (String b : r.blacklist) {
                blArr.put(b);
            }
            o.put("blacklist", blArr);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static Rule fromJson(JSONObject o) {
        Rule r = new Rule();
        r.defaultScriptId = o.optString("defaultScriptId", "");
        r.allowOnLockscreen = o.optBoolean("allowOnLockscreen", true);
        r.lockscreenScriptId = o.optString("lockscreenScriptId", "");
        JSONObject appObj = o.optJSONObject("appOverrides");
        if (appObj != null) {
            Iterator<String> it = appObj.keys();
            while (it.hasNext()) {
                String k = it.next();
                r.appOverrides.put(k, appObj.optString(k, ""));
            }
        }
        JSONArray menuArr = o.optJSONArray("menuScriptIds");
        if (menuArr != null) {
            for (int i = 0; i < menuArr.length(); i++) {
                r.menuScriptIds.add(menuArr.optString(i));
            }
        }
        JSONArray blArr = o.optJSONArray("blacklist");
        if (blArr != null) {
            for (int i = 0; i < blArr.length(); i++) {
                String entry = blArr.optString(i, "").trim();
                if (!entry.isEmpty()) r.blacklist.add(entry);
            }
        }
        return r;
    }
}
