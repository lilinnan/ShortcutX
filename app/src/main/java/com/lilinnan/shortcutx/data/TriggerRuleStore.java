package com.lilinnan.shortcutx.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import com.lilinnan.shortcutx.ScriptApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Per-trigger unified rule configuration:
 * <ul>
 *   <li>{@code defaultScriptId}: global fallback action when no app/page rule matches:
 *       {@code ""} / {@link #SPECIAL_SYSTEM_DEFAULT} (system default pass-through),
 *       {@link #SPECIAL_BLOCK} (swallow key silently),
 *       {@link #SPECIAL_MULTI_MENU} (visual multi-script menu), or a specific {@code scriptId}.</li>
 *   <li>{@code allowOnLockscreen} &amp; {@code lockscreenScriptId}: behavior while keyguard is locked
 *       (pass-through to system default, block silently, or run a dedicated script).</li>
 *   <li>{@code appOverrides}: unified per-app / per-Activity rules mapping {@code pkg} or
 *       {@code pkg/Activity} to any action ({@code scriptId}, {@link #SPECIAL_MULTI_MENU},
 *       {@link #SPECIAL_SYSTEM_DEFAULT}, or {@link #SPECIAL_BLOCK}). Activity rules always take
 *       precedence over package rules, which take precedence over {@code defaultScriptId}.</li>
 * </ul>
 *
 * <p>Legacy {@code blacklist} entries are automatically migrated into {@code appOverrides} as
 * {@link #SPECIAL_BLOCK} so existing configs and backups remain 100% compatible.</p>
 */
public final class TriggerRuleStore {

    public static final String SPECIAL_MULTI_MENU = "shortcutx_multi_menu";
    public static final String SPECIAL_SYSTEM_DEFAULT = "__system_default__";
    public static final String SPECIAL_BLOCK = "__block__";
    /** Settings.System marker when a trigger has app/lockscreen rules while default is system default. */
    public static final String MARKER_RULES_ONLY = "shortcutx_rules_only";

    public static final String RULE_KEY_PREFIX = "shortcutx_rule_";
    public static final String LOCKSCREEN_SYS_DEFAULT_PREFIX = "shortcutx_lock_sys_";
    private static final String PREF = "shortcutx_rules";
    private static final ExecutorService SYNC_EXECUTOR = Executors.newSingleThreadExecutor();

    public static class Rule {
        public String defaultScriptId = "";
        public boolean allowOnLockscreen = true;
        public String lockscreenScriptId = "";
        public Map<String, String> appOverrides = new LinkedHashMap<>();
        public List<String> menuScriptIds = new ArrayList<>();
        /** Deprecated: auto-migrated into {@link #appOverrides} with value {@link #SPECIAL_BLOCK}. */
        public List<String> blacklist = new ArrayList<>();
    }

    private TriggerRuleStore() {
    }

    public static boolean isSystemDefault(String actionValue) {
        return actionValue == null || actionValue.trim().isEmpty()
                || "none".equalsIgnoreCase(actionValue.trim())
                || SPECIAL_SYSTEM_DEFAULT.equals(actionValue.trim());
    }

    public static boolean isBlock(String actionValue) {
        return SPECIAL_BLOCK.equals(actionValue);
    }

    /**
     * Returns true if this rule requires {@code MainHook} to intercept or evaluate at least one
     * non-system-default behavior (default script/menu/block, any app/page rule, or lockscreen override).
     */
    public static boolean hasAnyActiveRule(Rule r) {
        if (r == null) return false;
        if (!isSystemDefault(r.defaultScriptId)) return true;
        if (!r.allowOnLockscreen && !isSystemDefault(r.lockscreenScriptId)) return true;
        if (r.appOverrides != null) {
            for (String v : r.appOverrides.values()) {
                if (!isSystemDefault(v)) return true;
            }
        }
        return r.blacklist != null && !r.blacklist.isEmpty();
    }

    public static boolean hasSavedRule(Context context, String action) {
        if (context == null || action == null || action.isEmpty()) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = prefs.getString(action, null);
        return raw != null && !raw.isEmpty();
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
        migrateLegacyBlacklist(rule);
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(action, toJson(rule).toString())
                .apply();
    }

    /**
     * Persists {@code rule} immediately and asynchronously synchronizes the compact snapshot
     * into {@code Settings.System} on a single-threaded FIFO executor (zero UI-thread lag).
     */
    public static void saveAndSync(Context context, ScriptApi api, String action, Rule rule) {
        save(context, action, rule);
        final Context appCtx = context.getApplicationContext();
        final Rule snapshot = fromJson(toJson(rule));
        SYNC_EXECUTOR.execute(() -> syncToSystem(appCtx, api, action, snapshot));
    }

    /**
     * Pushes a rule's runtime snapshot to {@code Settings.System} for {@code MainHook}
     * in a single batched root shell call when direct SettingsProvider write is denied.
     */
    public static void syncToSystem(Context context, ScriptApi api, String action, Rule rule) {
        if (action == null || action.isEmpty()) return;
        ScriptApi writer = api != null ? api : new ScriptApi(context);
        migrateLegacyBlacklist(rule);

        boolean active = hasAnyActiveRule(rule);
        boolean lockPassThrough = !rule.allowOnLockscreen && SPECIAL_SYSTEM_DEFAULT.equals(rule.lockscreenScriptId);

        String lockKey = LOCKSCREEN_SYS_DEFAULT_PREFIX + action;
        String lockVal = lockPassThrough ? "1" : null;
        String ruleKey = RULE_KEY_PREFIX + action;
        String ruleVal = active ? toHookRuleJson(rule).toString() : null;
        String markerKey = ShortcutTriggers.OVERRIDE_KEY_PREFIX + action;
        String markerVal = !active ? "none"
                : (isSystemDefault(rule.defaultScriptId) ? MARKER_RULES_ONLY : rule.defaultScriptId);

        // Try direct ContentResolver first; if denied, execute all 3 updates in ONE single su call
        try {
            android.content.ContentResolver cr = context.getContentResolver();
            Settings.System.putString(cr, lockKey, lockVal);
            Settings.System.putString(cr, ruleKey, ruleVal);
            Settings.System.putString(cr, markerKey, markerVal);
        } catch (Throwable ignored) {
            StringBuilder cmd = new StringBuilder();
            appendSettingCmd(cmd, lockKey, lockVal);
            cmd.append("; ");
            appendSettingCmd(cmd, ruleKey, ruleVal);
            cmd.append("; ");
            appendSettingCmd(cmd, markerKey, markerVal);
            writer.shell.exec(cmd.toString());
        }
    }

    private static void appendSettingCmd(StringBuilder sb, String key, String val) {
        if (val == null) {
            sb.append("settings delete system ").append(key);
        } else {
            sb.append("settings put system ").append(key)
                    .append(" '").append(val.replace("'", "'\\''")).append("'");
        }
    }

    /** Compact JSON read by {@code MainHook} inside {@code system_server}. */
    public static JSONObject toHookRuleJson(Rule r) {
        JSONObject o = new JSONObject();
        try {
            o.put("def", isSystemDefault(r.defaultScriptId) ? SPECIAL_SYSTEM_DEFAULT : r.defaultScriptId);
            o.put("lockAllow", r.allowOnLockscreen);
            String lockFn = r.lockscreenScriptId == null ? "" : r.lockscreenScriptId.trim();
            if (lockFn.isEmpty()) lockFn = SPECIAL_BLOCK;
            o.put("lockFn", lockFn);
            JSONObject rulesObj = new JSONObject();
            if (r.appOverrides != null) {
                for (Map.Entry<String, String> e : r.appOverrides.entrySet()) {
                    String k = e.getKey() == null ? "" : e.getKey().trim();
                    String v = e.getValue() == null ? "" : e.getValue().trim();
                    if (!k.isEmpty()) {
                        rulesObj.put(k, isSystemDefault(v) ? SPECIAL_SYSTEM_DEFAULT : v);
                    }
                }
            }
            o.put("rules", rulesObj);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static void migrateLegacyBlacklist(Rule r) {
        if (r == null || r.blacklist == null || r.blacklist.isEmpty()) return;
        for (String b : r.blacklist) {
            if (b != null) {
                String key = b.trim();
                if (!key.isEmpty() && !r.appOverrides.containsKey(key)) {
                    r.appOverrides.put(key, SPECIAL_BLOCK);
                }
            }
        }
        r.blacklist.clear();
    }

    private static boolean isEmptyRule(Rule r) {
        return isSystemDefault(r.defaultScriptId)
                && r.allowOnLockscreen
                && (r.lockscreenScriptId == null || r.lockscreenScriptId.isEmpty())
                && r.appOverrides.isEmpty()
                && r.menuScriptIds.isEmpty()
                && (r.blacklist == null || r.blacklist.isEmpty());
    }

    /**
     * Removes every binding/config reference to a deleted script and re-syncs {@code Settings.System}.
     */
    public static int removeScriptReferences(Context context, String scriptId) {
        if (context == null || scriptId == null || scriptId.isEmpty()) return 0;
        int cleared = 0;
        SharedPreferences prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        Map<String, ?> all = prefs.getAll();
        java.util.Set<String> actions = new java.util.LinkedHashSet<>(ShortcutTriggers.all().keySet());
        actions.addAll(all.keySet());
        ScriptApi api = new ScriptApi(context);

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
            Iterator<Map.Entry<String, String>> it2 = rule.appOverrides.entrySet().iterator();
            while (it2.hasNext()) {
                if (SPECIAL_MULTI_MENU.equals(it2.next().getValue()) && rule.menuScriptIds.isEmpty()) {
                    it2.remove();
                    changed = true;
                    cleared++;
                }
            }

            if (changed) {
                if (isEmptyRule(rule)) {
                    prefs.edit().remove(action).apply();
                } else {
                    prefs.edit().putString(action, toJson(rule).toString()).apply();
                }
                syncToSystem(context, api, action, rule);
            } else {
                // Also clean any stray Settings.System entry pointing directly to deleted script
                try {
                    String overrideKey = ShortcutTriggers.OVERRIDE_KEY_PREFIX + action;
                    String curOverride = Settings.System.getString(context.getContentResolver(), overrideKey);
                    if (scriptId.equals(curOverride)) {
                        api.device.putSetting("system", overrideKey, "none");
                        api.device.putSetting("system", RULE_KEY_PREFIX + action, null);
                        cleared++;
                    }
                    String curNative = Settings.System.getString(context.getContentResolver(), action);
                    if (scriptId.equals(curNative)) {
                        api.device.putSetting("system", action, null);
                        cleared++;
                    }
                } catch (Throwable ignored) {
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
            o.put("blacklist", new JSONArray());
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
                String v = appObj.optString(k, "");
                if (!k.trim().isEmpty()) {
                    r.appOverrides.put(k.trim(), v);
                }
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
        migrateLegacyBlacklist(r);
        return r;
    }
}
