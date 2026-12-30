package com.lilinnan.shortcutx.api;

import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.provider.Settings;

import com.lilinnan.shortcutx.AppPowerManager;
import com.lilinnan.shortcutx.ScreenshotFileProvider;
import com.lilinnan.shortcutx.ScriptEngine;
import com.lilinnan.shortcutx.core.RootShell;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.RhinoBridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Application launching, sharing, inspection, script chaining, and HyperOS background power policy APIs
 * exposed as {@code api.app}.
 */
public final class AppApi {

    private final ApiHost mHost;

    public AppApi(ApiHost host) {
        this.mHost = host;
    }

    // =========================================================================
    // Launching, Sharing & Intents
    // =========================================================================

    public boolean start(String packageName) {
        mHost.awaitKeepAlive(packageName);
        try {
            Intent intent = mHost.context.getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null) {
                mHost.log("app.start: no launch intent for " + packageName);
                return false;
            }
            if (intent.getComponent() != null) {
                String out = mHost.shell("am start -n '" + intent.getComponent().flattenToShortString() + "' -f 0x10000000");
                if (out.contains("Error")) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    mHost.context.startActivity(intent);
                }
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mHost.context.startActivity(intent);
            }
            return true;
        } catch (Throwable t) {
            mHost.log("app.start error: " + t.getMessage());
            return false;
        }
    }

    public boolean startActivity(String action, String packageName, String className) {
        mHost.awaitKeepAlive(packageName);
        try {
            Intent intent = (action != null && !action.isEmpty()) ? new Intent(action) : new Intent();
            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    intent.setComponent(new ComponentName(packageName, className));
                } else {
                    intent.setPackage(packageName);
                }
            }
            if (intent.getComponent() != null) {
                String out = mHost.shell("am start -n '" + intent.getComponent().flattenToShortString() + "' -f 0x10000000");
                if (out.contains("Error")) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    mHost.context.startActivity(intent);
                }
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mHost.context.startActivity(intent);
            }
            return true;
        } catch (Throwable t) {
            mHost.log("app.startActivity error: " + t.getMessage());
            return false;
        }
    }

    public boolean openUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String safe = url.replace("'", "'\\''");
        String out = mHost.shell("am start -a android.intent.action.VIEW -d '" + safe + "' -f 0x10000000");
        return !out.contains("Error");
    }

    /**
     * Queries installed Activities matching an Intent filter without manual PackageManager reflection.
     *
     * <p>{@code opts}: {@code { action?: string, data?: string, type?: string, category?: string }}.
     * Returns native JS array {@code [{ packageName, className, label }]}.</p>
     */
    public Object queryActivities(Object optsRaw) {
        JSONArray arr = new JSONArray();
        try {
            JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
            String action = opts != null ? opts.optString("action", "").trim() : "";
            String data = opts != null ? opts.optString("data", "").trim() : "";
            String type = opts != null ? opts.optString("type", "").trim() : "";
            String category = opts != null ? opts.optString("category", "").trim() : "";

            Intent intent = action.isEmpty() ? new Intent() : new Intent(action);
            if (!data.isEmpty() && !type.isEmpty()) {
                intent.setDataAndType(Uri.parse(data), type);
            } else if (!data.isEmpty()) {
                intent.setData(Uri.parse(data));
            } else if (!type.isEmpty()) {
                intent.setType(type);
            }
            if (!category.isEmpty()) {
                intent.addCategory(category);
            }

            PackageManager pm = mHost.context.getPackageManager();
            List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
            for (ResolveInfo ri : list) {
                if (ri == null || ri.activityInfo == null) continue;
                JSONObject o = new JSONObject();
                o.put("packageName", ri.activityInfo.packageName);
                o.put("className", ri.activityInfo.name);
                o.put("label", String.valueOf(ri.loadLabel(pm)));
                arr.put(o);
            }
        } catch (Throwable t) {
            mHost.log("app.queryActivities error: " + t.getMessage());
        }
        return mHost.toJs(arr);
    }

    /**
     * Launches an Android Intent (with optional explicit component, MIME/data, extras, or system chooser).
     *
     * <p>{@code opts}: {@code { action?: string, data?: string, type?: string, packageName?: string,
     * className?: string, extras?: { [key]: string|number|boolean }, chooserTitle?: string, flags?: number }}.</p>
     */
    public boolean startIntent(Object optsRaw) {
        try {
            JSONObject opts = RhinoBridge.toJsonObject(optsRaw);
            if (opts == null) return false;
            String action = opts.optString("action", "").trim();
            String data = opts.optString("data", "").trim();
            String type = opts.optString("type", "").trim();
            String pkg = opts.optString("packageName", "").trim();
            String cls = opts.optString("className", "").trim();
            String chooserTitle = opts.optString("chooserTitle", "").trim();

            if (!pkg.isEmpty()) {
                mHost.awaitKeepAlive(pkg);
            }

            Intent intent = action.isEmpty() ? new Intent() : new Intent(action);
            if (!data.isEmpty() && !type.isEmpty()) {
                intent.setDataAndType(Uri.parse(data), type);
            } else if (!data.isEmpty()) {
                intent.setData(Uri.parse(data));
            } else if (!type.isEmpty()) {
                intent.setType(type);
            }

            if (!pkg.isEmpty()) {
                if (!cls.isEmpty()) {
                    intent.setComponent(new ComponentName(pkg, cls));
                } else {
                    intent.setPackage(pkg);
                }
            }

            JSONObject extras = opts.optJSONObject("extras");
            if (extras != null) {
                Iterator<String> it = extras.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = extras.opt(k);
                    if (v instanceof Boolean) intent.putExtra(k, (Boolean) v);
                    else if (v instanceof Integer) intent.putExtra(k, (Integer) v);
                    else if (v instanceof Long) intent.putExtra(k, (Long) v);
                    else if (v instanceof Double) intent.putExtra(k, (Double) v);
                    else if (v != null && v != JSONObject.NULL) intent.putExtra(k, String.valueOf(v));
                }
            }

            int extraFlags = opts.optInt("flags", 0);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | extraFlags);

            Intent target = chooserTitle.isEmpty()
                    ? intent
                    : Intent.createChooser(intent, chooserTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mHost.context.startActivity(target);
            return true;
        } catch (Throwable t) {
            mHost.log("app.startIntent error: " + t.getMessage());
            return false;
        }
    }

    public void openSettings(String page) {
        String action = Settings.ACTION_SETTINGS;
        String p = page == null ? "" : page.toLowerCase(Locale.ROOT);
        switch (p) {
            case "wifi": action = Settings.ACTION_WIFI_SETTINGS; break;
            case "bluetooth": action = Settings.ACTION_BLUETOOTH_SETTINGS; break;
            case "display": action = Settings.ACTION_DISPLAY_SETTINGS; break;
            case "sound": action = Settings.ACTION_SOUND_SETTINGS; break;
            case "battery": action = Settings.ACTION_BATTERY_SAVER_SETTINGS; break;
            case "app": action = Settings.ACTION_APPLICATION_SETTINGS; break;
            case "dev": action = Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS; break;
            case "locale": action = Settings.ACTION_LOCALE_SETTINGS; break;
        }
        mHost.shell("am start -a " + action + " -f 0x10000000");
    }

    public void openInfo(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        mHost.shell("am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d 'package:"
                + packageName.replace("'", "'\\''") + "' -f 0x10000000");
    }

    public void openCamera() {
        mHost.shell("am start -a android.media.action.STILL_IMAGE_CAMERA -f 0x10000000");
    }

    public void dial(String number) {
        if (number == null || number.trim().isEmpty()) return;
        mHost.shell("am start -a android.intent.action.DIAL -d 'tel:" + number.replace("'", "'\\''") + "' -f 0x10000000");
    }

    public boolean shareText(String packageName, String className, String text) {
        try {
            StringBuilder cmd = new StringBuilder("am start -a android.intent.action.SEND -t text/plain -f 0x10000000");
            cmd.append(" --es android.intent.extra.TEXT ").append(RootShell.quote(text == null ? "" : text));
            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    cmd.append(" -n ").append(RootShell.quote(packageName + "/" + className));
                } else {
                    cmd.append(" -p ").append(RootShell.quote(packageName));
                }
            }
            RootShell.Result r = RootShell.exec(false, cmd.toString(), 10_000L, mHost.processTracker());
            return r.isOk() && !r.output.contains("Error");
        } catch (Throwable t) {
            mHost.log("app.shareText error: " + t.getMessage());
            return false;
        }
    }

    public boolean shareImage(String packageName, String className, String filePath) {
        if (filePath == null || filePath.trim().isEmpty()) {
            mHost.log("app.shareImage: empty filePath");
            return false;
        }
        try {
            File file = new File(filePath);
            if (!file.exists()) {
                mHost.log("app.shareImage: file does not exist: " + filePath);
                return false;
            }
            Uri contentUri = ScreenshotFileProvider.getUriForFile(file);

            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("image/png");
            intent.putExtra(Intent.EXTRA_STREAM, contentUri);
            intent.setClipData(ClipData.newUri(mHost.context.getContentResolver(), "screenshot", contentUri));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    intent.setComponent(new ComponentName(packageName, className));
                } else {
                    intent.setPackage(packageName);
                }
                mHost.context.grantUriPermission(packageName, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }

            StringBuilder cmd = new StringBuilder();
            cmd.append("am start -a android.intent.action.SEND -t image/png");
            cmd.append(" --eu android.intent.extra.STREAM ").append(RootShell.quote(contentUri.toString()));
            cmd.append(" --grant-read-uri-permission -f 0x10000001");
            if (packageName != null && !packageName.isEmpty()) {
                if (className != null && !className.isEmpty()) {
                    cmd.append(" -n ").append(RootShell.quote(packageName + "/" + className));
                } else {
                    cmd.append(" -p ").append(RootShell.quote(packageName));
                }
            }
            RootShell.Result r = RootShell.exec(false, cmd.toString(), 10_000L, mHost.processTracker());
            mHost.log("app.shareImage am start: " + r.output);
            if (!r.isOk() || r.output.contains("Error")) {
                mHost.context.startActivity(intent);
            }
            return true;
        } catch (Throwable t) {
            mHost.log("app.shareImage error: " + t.getMessage());
            return false;
        }
    }

    // =========================================================================
    // Process, Foreground & App Discovery
    // =========================================================================

    public void forceStop(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        mHost.shell("am force-stop '" + packageName.replace("'", "'\\''") + "'");
    }

    public void killBackground() {
        mHost.shell("am kill-all");
    }

    public String foreground() {
        String out = mHost.shell("dumpsys activity activities | grep -m 1 -E 'topResumedActivity|mResumedActivity'");
        if (out.isEmpty()) {
            out = mHost.shell("dumpsys window | grep -m 1 mCurrentFocus");
        }
        return out;
    }

    public String current() {
        String raw = foreground();
        if (raw == null || raw.isEmpty()) return "";
        Matcher m = Pattern.compile("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/").matcher(raw);
        return m.find() ? m.group(1) : "";
    }

    public String copyActivity() {
        String pkg = current();
        mHost.root.clipboard.set(pkg);
        return pkg;
    }

    public void last() {
        mHost.shell("input keyevent 187 && sleep 0.12 && input keyevent 187");
    }

    public boolean installed(String packageName) {
        try {
            mHost.context.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public String name(String packageName) {
        try {
            PackageManager pm = mHost.context.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)));
        } catch (Throwable ignored) {
            return packageName;
        }
    }

    /** Returns launchable installed apps as a native JS array of {@code { name, packageName }}. */
    public Object list() {
        JSONArray arr = new JSONArray();
        try {
            PackageManager pm = mHost.context.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            for (ResolveInfo ri : apps) {
                JSONObject o = new JSONObject();
                o.put("name", String.valueOf(ri.loadLabel(pm)));
                o.put("packageName", ri.activityInfo.packageName);
                arr.put(o);
            }
        } catch (Throwable t) {
            mHost.log("app.list error: " + t.getMessage());
        }
        return mHost.toJs(arr);
    }

    public String pick() {
        try {
            PackageManager pm = mHost.context.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
            Collections.sort(apps, (a, b) ->
                    String.valueOf(a.loadLabel(pm)).compareToIgnoreCase(String.valueOf(b.loadLabel(pm))));
            String[] labels = new String[apps.size()];
            String[] pkgs = new String[apps.size()];
            for (int i = 0; i < apps.size(); i++) {
                pkgs[i] = apps.get(i).activityInfo.packageName;
                labels[i] = apps.get(i).loadLabel(pm) + " (" + pkgs[i] + ")";
            }
            int idx = mHost.root.ui.choose("选择应用", labels, new JSONObject().put("searchable", true));
            return (idx >= 0 && idx < pkgs.length) ? pkgs[idx] : "";
        } catch (Throwable t) {
            mHost.log("app.pick error: " + t.getMessage());
            return "";
        }
    }

    public boolean runScript(String nameOrId) {
        if (nameOrId == null || nameOrId.isEmpty()) return false;
        ScriptItem target = ScriptStore.findById(mHost.context, nameOrId);
        if (target == null) {
            for (ScriptItem s : ScriptStore.getAll(mHost.context)) {
                if (nameOrId.equals(s.name)) {
                    target = s;
                    break;
                }
            }
        }
        if (target == null) {
            mHost.log("app.runScript: not found " + nameOrId);
            return false;
        }
        if (target.isModule) {
            mHost.log("app.runScript: refused to run module script " + target.id + " (use require() instead)");
            return false;
        }
        ScriptEngine.RunResult res = ScriptEngine.executeSync(mHost.context, "runScript", target.id, false, "");
        return res.ok;
    }

    // =========================================================================
    // HyperOS / Android Background Power Policy & Keep-Alive
    // =========================================================================

    public Object getPowerPolicy(String packageName) {
        return mHost.toJs(AppPowerManager.getAppPowerPolicy(mHost.context, packageName));
    }

    public boolean setPowerPolicy(String packageName, String policy) {
        return AppPowerManager.setAppPowerPolicy(mHost.context, packageName, policy, null);
    }

    public boolean setPowerPolicy(String packageName, String policy, int delayMin) {
        return AppPowerManager.setAppPowerPolicy(mHost.context, packageName, policy, delayMin > 0 ? delayMin : null);
    }

    public boolean isNoRestrict(String packageName) {
        return AppPowerManager.isNoRestrict(mHost.context, packageName);
    }

    public boolean setNoRestrict(String packageName, boolean noRestrict) {
        return AppPowerManager.setAppPowerPolicy(mHost.context, packageName,
                noRestrict ? AppPowerManager.POLICY_NO_RESTRICT : AppPowerManager.POLICY_MIUI_AUTO, null);
    }

    public Object noRestrictList() {
        JSONArray arr = new JSONArray();
        for (String pkg : AppPowerManager.getNoRestrictApps(mHost.context)) {
            arr.put(pkg);
        }
        return mHost.toJs(arr);
    }

    public Object acquireKeepAlive(String packageName) {
        JSONObject snap = AppPowerManager.acquireKeepAlive(mHost.context, mHost.runToken, packageName);
        return snap == null ? null : mHost.toJs(snap);
    }

    public boolean restoreKeepAlive(Object snapshotOrPackage) {
        if (RhinoBridge.isNullOrUndefined(snapshotOrPackage)) return false;
        if (snapshotOrPackage instanceof CharSequence) {
            return AppPowerManager.restoreKeepAlive(mHost.context, null, snapshotOrPackage.toString());
        }
        JSONObject snap = RhinoBridge.toJsonObject(snapshotOrPackage);
        return AppPowerManager.restoreKeepAlive(mHost.context, snap, null);
    }

    public boolean thaw(String packageName) {
        return AppPowerManager.thawApp(mHost.context, packageName);
    }
}
