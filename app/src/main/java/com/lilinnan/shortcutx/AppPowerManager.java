package com.lilinnan.shortcutx;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.provider.Settings;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Root-powered HyperOS / Android background power policy & temporary keep-alive manager.
 *
 * <p>Supports all 4 official HyperOS PowerKeeper policies ({@code userTable.bgControl}):</p>
 * <ul>
 *   <li>{@code "noRestrict"} — 无限制</li>
 *   <li>{@code "miuiAuto"} — 智能限制（推荐）</li>
 *   <li>{@code "restrictBg"} — 后台运行 N 分钟后关闭（默认 10 分钟，{@code bgDelayMin}）</li>
 *   <li>{@code "noBg"} — 禁止后台运行</li>
 * </ul>
 *
 * <p>Batches Root shell commands per operation for low latency, thaws both HyperOS Greezer
 * and parent/child cgroup v2 {@code cgroup.freeze} nodes, and automatically restores any
 * un-released keep-alive leases when a script finishes.</p>
 */
public final class AppPowerManager {

    public static final String MIUI_NO_RESTRICT_KEY = "MILLET_NO_RESTRICT_APP";
    public static final String POLICY_NO_RESTRICT = "noRestrict";
    public static final String POLICY_MIUI_AUTO = "miuiAuto";
    public static final String POLICY_RESTRICT_BG = "restrictBg";
    public static final String POLICY_NO_BG = "noBg";

    private static final String PK_AUTH_URI = "content://com.miui.powerkeeper.configure";
    private static final String PK_USER_TABLE_URI = PK_AUTH_URI + "/userTable";
    private static final String[] MONITORED_OPS = {
            "RUN_IN_BACKGROUND",
            "RUN_ANY_IN_BACKGROUND",
            "WAKE_LOCK"
    };

    private static final Object LOCK = new Object();
    private static final Pattern PKG_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+$");
    private static final Pattern BG_CONTROL_PAT = Pattern.compile("bgControl=([^,\\s]+)");
    private static final Pattern BG_DELAY_PAT = Pattern.compile("bgDelayMin=([^,\\s]+)");

    private static final Map<String, ActiveLease> ACTIVE_LEASES = new ConcurrentHashMap<>();

    private static final class ActiveLease {
        final String runToken;
        final JSONObject snapshot;

        ActiveLease(String runToken, JSONObject snapshot) {
            this.runToken = runToken;
            this.snapshot = snapshot;
        }
    }

    private static final class PolicySnapshot {
        boolean pkExists = false;
        String bgControl = POLICY_MIUI_AUTO;
        Integer delayMin = null;
        boolean milletNoRestrict = false;
        int standbyBucket = -1;
        boolean deviceIdleWhitelist = false;
        boolean frozen = false;
        JSONObject appOps = new JSONObject();
    }

    private AppPowerManager() {
    }

    public static boolean isValidPackage(String pkg) {
        return pkg != null && !pkg.trim().isEmpty() && PKG_PATTERN.matcher(pkg.trim()).matches();
    }

    public static String normalizePolicy(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "norestrict":
            case "no_restrict":
            case "unlimited":
            case "unrestricted":
            case "无限制":
                return POLICY_NO_RESTRICT;
            case "miuiauto":
            case "miui_auto":
            case "smart":
            case "auto":
            case "default":
            case "智能限制":
                return POLICY_MIUI_AUTO;
            case "restrictbg":
            case "restrict_bg":
            case "10min":
            case "delay":
            case "后台10分钟":
            case "后台运行10分钟后关闭":
                return POLICY_RESTRICT_BG;
            case "nobg":
            case "no_bg":
            case "forbid":
            case "forbid_bg":
            case "forbidbg":
            case "禁止后台":
            case "禁止后台运行":
                return POLICY_NO_BG;
            default:
                return null;
        }
    }

    // =========================================================================
    // 1. Query & Modify 4-Tier HyperOS Power Policy
    // =========================================================================

    public static boolean isNoRestrict(Context ctx, String packageName) {
        if (!isValidPackage(packageName)) return false;
        String pkg = packageName.trim();
        if (readMilletNoRestrictSet(ctx).contains(pkg)) return true;
        PolicySnapshot snap = querySnapshotBatched(ctx, pkg);
        return POLICY_NO_RESTRICT.equals(snap.bgControl);
    }

    public static List<String> getNoRestrictApps(Context ctx) {
        return new ArrayList<>(readMilletNoRestrictSet(ctx));
    }

    public static JSONObject getAppPowerPolicy(Context ctx, String packageName) {
        JSONObject out = new JSONObject();
        if (!isValidPackage(packageName)) return out;
        String pkg = packageName.trim();
        PolicySnapshot s = querySnapshotBatched(ctx, pkg);
        String effectivePolicy = s.pkExists ? s.bgControl : (s.milletNoRestrict ? POLICY_NO_RESTRICT : POLICY_MIUI_AUTO);

        try {
            out.put("packageName", pkg);
            out.put("policy", effectivePolicy);
            out.put("delayMin", s.delayMin == null ? JSONObject.NULL : s.delayMin);
            out.put("noRestrict", s.milletNoRestrict || POLICY_NO_RESTRICT.equals(effectivePolicy));
            out.put("milletNoRestrict", s.milletNoRestrict);
            out.put("standbyBucket", s.standbyBucket);
            out.put("standbyBucketName", bucketToName(s.standbyBucket));
            out.put("deviceIdleWhitelist", s.deviceIdleWhitelist);
            out.put("frozen", s.frozen);
            out.put("appOps", s.appOps);
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static boolean setAppPowerPolicy(Context ctx, String packageName, String rawPolicy, Integer delayMin) {
        if (!isValidPackage(packageName)) return false;
        String policy = normalizePolicy(rawPolicy);
        if (policy == null) return false;
        String pkg = packageName.trim();

        synchronized (LOCK) {
            boolean pkExists = queryPowerKeeperExists(pkg);
            int uid = resolveUid(ctx, pkg);
            StringBuilder batch = new StringBuilder();
            appendPowerKeeperWriteCmd(batch, pkg, pkExists, policy, delayMin);
            appendMilletWriteCmd(batch, ctx, pkg, POLICY_NO_RESTRICT.equals(policy));
            if (POLICY_NO_RESTRICT.equals(policy) && uid > 0) {
                appendThawCmd(batch, uid);
            }
            return runSuExit(batch.toString()) == 0;
        }
    }

    // =========================================================================
    // 2. Temporary Keep-Alive Lease (Snapshot -> Relax -> Exact Restore)
    // =========================================================================

    public static JSONObject acquireKeepAlive(Context ctx, String runToken, String packageName) {
        if (!isValidPackage(packageName)) return null;
        String pkg = packageName.trim();

        synchronized (LOCK) {
            ActiveLease existing = ACTIVE_LEASES.get(pkg);
            JSONObject snap;
            boolean pkExists;
            if (existing != null) {
                snap = existing.snapshot;
                pkExists = snap.optBoolean("pkExists", true);
            } else {
                PolicySnapshot s = querySnapshotBatched(ctx, pkg);
                pkExists = s.pkExists;
                snap = new JSONObject();
                try {
                    snap.put("packageName", pkg);
                    snap.put("pkExists", s.pkExists);
                    snap.put("policy", s.bgControl);
                    snap.put("delayMin", s.delayMin == null ? JSONObject.NULL : s.delayMin);
                    snap.put("milletNoRestrict", s.milletNoRestrict);
                    snap.put("standbyBucket", s.standbyBucket);
                    snap.put("deviceIdleWhitelist", s.deviceIdleWhitelist);
                    snap.put("appOps", s.appOps);
                } catch (Throwable ignored) {
                }
            }

            int uid = resolveUid(ctx, pkg);
            StringBuilder batch = new StringBuilder();
            appendPowerKeeperWriteCmd(batch, pkg, pkExists, POLICY_NO_RESTRICT, null);
            appendMilletWriteCmd(batch, ctx, pkg, true);
            batch.append("dumpsys deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
            batch.append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ");
            for (String op : MONITORED_OPS) {
                batch.append("appops set ").append(pkg).append(' ').append(op).append(" allow >/dev/null 2>&1; ");
            }
            if (uid > 0) {
                appendThawCmd(batch, uid);
            }
            batch.append("true");
            runSuExit(batch.toString());

            ACTIVE_LEASES.put(pkg, new ActiveLease(runToken == null ? "" : runToken, snap));
            return snap;
        }
    }

    public static boolean restoreKeepAlive(Context ctx, JSONObject snapshot, String fallbackPkg) {
        String pkg = snapshot != null ? snapshot.optString("packageName", "") : "";
        if (pkg.isEmpty() && fallbackPkg != null) pkg = fallbackPkg.trim();
        if (!isValidPackage(pkg)) return false;

        synchronized (LOCK) {
            ActiveLease lease = ACTIVE_LEASES.remove(pkg);
            JSONObject snap = snapshot;
            if ((snap == null || !snap.has("policy")) && lease != null) {
                snap = lease.snapshot;
            }
            if (snap == null) return false;

            String origPolicy = snap.optString("policy", POLICY_MIUI_AUTO);
            Integer origDelay = (snap.has("delayMin") && !snap.isNull("delayMin"))
                    ? snap.optInt("delayMin", 10) : null;
            boolean origMillet = snap.optBoolean("milletNoRestrict", false);
            boolean origWhitelist = snap.optBoolean("deviceIdleWhitelist", false);
            int origBucket = snap.optInt("standbyBucket", -1);
            JSONObject ops = snap.optJSONObject("appOps");

            StringBuilder batch = new StringBuilder();
            appendPowerKeeperWriteCmd(batch, pkg, true, origPolicy, origDelay);
            appendMilletWriteCmd(batch, ctx, pkg, origMillet);
            if (!origWhitelist) {
                batch.append("dumpsys deviceidle whitelist -").append(pkg).append(" >/dev/null 2>&1; ");
            }
            if (origBucket > 0) {
                String bucketArg = bucketToSetArg(origBucket);
                if (!bucketArg.isEmpty()) {
                    batch.append("am set-standby-bucket ").append(pkg).append(' ').append(bucketArg).append(" >/dev/null 2>&1; ");
                }
            }
            if (ops != null) {
                for (String op : MONITORED_OPS) {
                    String origMode = ops.optString(op, "");
                    if (!origMode.isEmpty() && !"allow".equals(origMode)) {
                        batch.append("appops set ").append(pkg).append(' ').append(op).append(' ').append(origMode).append(" >/dev/null 2>&1; ");
                    }
                }
            }
            batch.append("true");
            return runSuExit(batch.toString()) == 0;
        }
    }

    public static void restoreByRunToken(Context ctx, String runToken) {
        if (runToken == null || runToken.isEmpty()) return;
        List<String> pkgs = new ArrayList<>();
        for (Map.Entry<String, ActiveLease> e : ACTIVE_LEASES.entrySet()) {
            if (runToken.equals(e.getValue().runToken)) {
                pkgs.add(e.getKey());
            }
        }
        for (String pkg : pkgs) {
            restoreKeepAlive(ctx, null, pkg);
        }
    }

    public static boolean thawApp(Context ctx, String packageName) {
        if (!isValidPackage(packageName)) return false;
        int uid = resolveUid(ctx, packageName.trim());
        if (uid <= 0) return false;
        StringBuilder batch = new StringBuilder();
        appendThawCmd(batch, uid);
        batch.append("true");
        return runSuExit(batch.toString()) == 0;
    }

    // =========================================================================
    // Batched Shell Builders & Parsers
    // =========================================================================

    private static PolicySnapshot querySnapshotBatched(Context ctx, String pkg) {
        PolicySnapshot s = new PolicySnapshot();
        s.milletNoRestrict = readMilletNoRestrictSet(ctx).contains(pkg);
        int uid = resolveUid(ctx, pkg);

        StringBuilder cmd = new StringBuilder();
        cmd.append("echo '@@PK@@'; ")
                .append("content query --uri ").append(PK_USER_TABLE_URI)
                .append(" --projection pkgName:bgControl:bgDelayMin")
                .append(" --where \"userId=0 AND pkgName='").append(pkg).append("'\" 2>/dev/null; ")
                .append("echo '@@BUCKET@@'; ")
                .append("am get-standby-bucket ").append(pkg).append(" 2>/dev/null; ")
                .append("echo '@@WL@@'; ")
                .append("dumpsys deviceidle whitelist 2>/dev/null | grep -m 1 '^user,").append(pkg).append(",'; ")
                .append("echo '@@OPS@@'; ");
        for (String op : MONITORED_OPS) {
            cmd.append("echo '@@OP:").append(op).append("@@'; ")
                    .append("appops get ").append(pkg).append(' ').append(op).append(" 2>/dev/null; ");
        }
        cmd.append("echo '@@FROZEN@@'; ");
        if (uid > 0) {
            cmd.append("if [ -f /sys/fs/cgroup/apps/uid_").append(uid).append("/cgroup.freeze ] && ")
                    .append("[ \"$(cat /sys/fs/cgroup/apps/uid_").append(uid).append("/cgroup.freeze 2>/dev/null)\" = \"1\" ]; then echo FROZEN; ")
                    .append("elif [ -f /sys/fs/cgroup/uid_").append(uid).append("/cgroup.freeze ] && ")
                    .append("[ \"$(cat /sys/fs/cgroup/uid_").append(uid).append("/cgroup.freeze 2>/dev/null)\" = \"1\" ]; then echo FROZEN; ")
                    .append("else ")
                    .append("for f in /sys/fs/cgroup/apps/uid_").append(uid).append("/pid_*/cgroup.events ")
                    .append("/sys/fs/cgroup/uid_").append(uid).append("/pid_*/cgroup.events; do ")
                    .append("[ -f \"$f\" ] && grep -q 'frozen 1' \"$f\" 2>/dev/null && echo FROZEN && break; ")
                    .append("done; ")
                    .append("for p in $(pidof ").append(pkg).append(" 2>/dev/null); do ")
                    .append("case \"$(cat /proc/$p/wchan 2>/dev/null)\" in *freezer*) echo FROZEN; break;; esac; ")
                    .append("done; fi");
        }

        String out = runSu(cmd.toString());
        if (out == null || out.isEmpty()) return s;

        String pkSec = extractSection(out, "@@PK@@", "@@BUCKET@@");
        if (!pkSec.isEmpty() && !pkSec.contains("No result found")) {
            Matcher mCtrl = BG_CONTROL_PAT.matcher(pkSec);
            if (mCtrl.find()) {
                s.pkExists = true;
                String val = mCtrl.group(1);
                if (!TextUtils.isEmpty(val) && !"NULL".equalsIgnoreCase(val)) s.bgControl = val.trim();
            }
            Matcher mDelay = BG_DELAY_PAT.matcher(pkSec);
            if (mDelay.find()) {
                String d = mDelay.group(1);
                if (!TextUtils.isEmpty(d) && !"NULL".equalsIgnoreCase(d)) {
                    try { s.delayMin = Integer.parseInt(d.trim()); } catch (Throwable ignored) {}
                }
            }
        }

        String bucketSec = extractSection(out, "@@BUCKET@@", "@@WL@@").trim();
        s.standbyBucket = parseStandbyBucket(bucketSec);

        String wlSec = extractSection(out, "@@WL@@", "@@OPS@@").trim();
        s.deviceIdleWhitelist = wlSec.startsWith("user," + pkg + ",");

        String opsSec = extractSection(out, "@@OPS@@", "@@FROZEN@@");
        for (int i = 0; i < MONITORED_OPS.length; i++) {
            String op = MONITORED_OPS[i];
            String startTag = "@@OP:" + op + "@@";
            String endTag = (i + 1 < MONITORED_OPS.length) ? ("@@OP:" + MONITORED_OPS[i + 1] + "@@") : null;
            String opText = extractSection(opsSec, startTag, endTag);
            try {
                s.appOps.put(op, parseAppOpMode(opText, op));
            } catch (Throwable ignored) {
            }
        }

        String frozenSec = extractSection(out, "@@FROZEN@@", null);
        s.frozen = frozenSec.contains("FROZEN");
        return s;
    }

    private static boolean queryPowerKeeperExists(String pkg) {
        String out = runSu("content query --uri " + PK_USER_TABLE_URI
                + " --projection pkgName --where \"userId=0 AND pkgName='" + pkg + "'\" 2>/dev/null");
        return out != null && out.contains("pkgName=" + pkg);
    }

    private static void appendPowerKeeperWriteCmd(StringBuilder cmd, String pkg, boolean exists,
                                                  String policy, Integer delayMin) {
        int delay = (delayMin != null && delayMin > 0) ? delayMin : 10;
        if (exists) {
            cmd.append("content call --uri ").append(PK_AUTH_URI)
                    .append(" --method userTableupdate")
                    .append(" --extra userId:i:0")
                    .append(" --extra pkgName:s:").append(pkg)
                    .append(" --extra bgControl:s:").append(policy);
            if (POLICY_RESTRICT_BG.equals(policy) || (delayMin != null && delayMin > 0)) {
                cmd.append(" --extra bgDelayMin:i:").append(delay);
            }
            cmd.append(" >/dev/null 2>&1; ");
        } else {
            cmd.append("content insert --uri ").append(PK_USER_TABLE_URI)
                    .append(" --bind userId:i:0")
                    .append(" --bind pkgName:s:").append(pkg)
                    .append(" --bind bgControl:s:").append(policy);
            if (POLICY_RESTRICT_BG.equals(policy) || (delayMin != null && delayMin > 0)) {
                cmd.append(" --bind bgDelayMin:i:").append(delay);
            }
            cmd.append(" >/dev/null 2>&1; ");
        }
    }

    private static void appendMilletWriteCmd(StringBuilder cmd, Context ctx, String pkg, boolean include) {
        LinkedHashSet<String> set = readMilletNoRestrictSet(ctx);
        boolean changed = include ? set.add(pkg) : set.remove(pkg);
        if (!changed) return;
        StringBuilder sb = new StringBuilder();
        for (String p : set) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(p);
        }
        String safeVal = sb.toString().replace("'", "'\\''");
        cmd.append("settings put system ").append(MIUI_NO_RESTRICT_KEY).append(" '").append(safeVal).append("' >/dev/null 2>&1; ");
    }

    private static void appendThawCmd(StringBuilder cmd, int uid) {
        // 1. Official HyperOS Greezer thaw (handles network/sensor/wakelock resCtrl + uid freeze)
        cmd.append("cmd greezer thuid ").append(uid).append(" 1000 >/dev/null 2>&1; ");
        // 2. Direct cgroup v2 thaw on BOTH parent uid_X and child pid_Y nodes
        cmd.append("for f in ")
                .append("/sys/fs/cgroup/apps/uid_").append(uid).append("/cgroup.freeze ")
                .append("/sys/fs/cgroup/uid_").append(uid).append("/cgroup.freeze ")
                .append("/sys/fs/cgroup/apps/uid_").append(uid).append("/pid_*/cgroup.freeze ")
                .append("/sys/fs/cgroup/uid_").append(uid).append("/pid_*/cgroup.freeze; ")
                .append("do [ -f \"$f\" ] && echo 0 > \"$f\" 2>/dev/null; done; ");
    }

    private static LinkedHashSet<String> readMilletNoRestrictSet(Context ctx) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        String raw = null;
        if (ctx != null) {
            try {
                raw = Settings.System.getString(ctx.getContentResolver(), MIUI_NO_RESTRICT_KEY);
            } catch (Throwable ignored) {
            }
        }
        if (raw == null) {
            String sh = runSu("settings get system " + MIUI_NO_RESTRICT_KEY);
            if (sh != null && !"null".equalsIgnoreCase(sh.trim())) raw = sh;
        }
        if (raw != null && !raw.trim().isEmpty()) {
            for (String part : raw.split(",")) {
                String p = part.trim();
                if (!p.isEmpty()) set.add(p);
            }
        }
        return set;
    }

    private static String extractSection(String text, String startMarker, String endMarker) {
        if (text == null) return "";
        int s = text.indexOf(startMarker);
        if (s < 0) return "";
        s += startMarker.length();
        int e = (endMarker != null) ? text.indexOf(endMarker, s) : -1;
        return (e >= 0 ? text.substring(s, e) : text.substring(s)).trim();
    }

    private static int parseStandbyBucket(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        String firstLine = raw.split("\\r?\\n")[0].trim();
        try {
            return Integer.parseInt(firstLine);
        } catch (Throwable ignored) {
            switch (firstLine.toLowerCase(Locale.ROOT)) {
                case "active": return 10;
                case "working_set": return 20;
                case "frequent": return 30;
                case "rare": return 40;
                case "restricted": return 45;
                case "never": return 50;
                default: return -1;
            }
        }
    }

    private static String bucketToName(int bucket) {
        if (bucket <= 0) return "unknown";
        if (bucket <= 10) return "active";
        if (bucket <= 20) return "working_set";
        if (bucket <= 30) return "frequent";
        if (bucket <= 40) return "rare";
        if (bucket <= 45) return "restricted";
        return "never";
    }

    private static String bucketToSetArg(int bucket) {
        if (bucket <= 0) return "";
        if (bucket <= 10) return "active";
        if (bucket <= 20) return "working_set";
        if (bucket <= 30) return "frequent";
        if (bucket <= 40) return "rare";
        if (bucket <= 45) return "restricted";
        return String.valueOf(bucket);
    }

    private static String parseAppOpMode(String out, String op) {
        if (out == null || out.isEmpty()) return "default";
        for (String line : out.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(op + ":")) {
                String rest = trimmed.substring(op.length() + 1).trim();
                int semi = rest.indexOf(';');
                if (semi > 0) rest = rest.substring(0, semi).trim();
                int sp = rest.indexOf(' ');
                if (sp > 0) rest = rest.substring(0, sp).trim();
                if (!rest.isEmpty()) return rest.toLowerCase(Locale.ROOT);
            }
        }
        return "default";
    }

    private static int resolveUid(Context ctx, String pkg) {
        if (ctx != null) {
            try {
                ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
                if (ai != null && ai.uid > 0) return ai.uid;
            } catch (Throwable ignored) {
            }
        }
        String out = runSu("pm list packages -U " + pkg);
        if (out != null) {
            String target = "package:" + pkg + " uid:";
            for (String line : out.split("\\r?\\n")) {
                int idx = line.indexOf(target);
                if (idx >= 0) {
                    try {
                        return Integer.parseInt(line.substring(idx + target.length()).trim());
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return -1;
    }

    private static String runSu(String command) {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            process.waitFor();
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static int runSuExit(String command) {
        Process process = null;
        try {
            process = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                while (br.readLine() != null) {
                    // drain
                }
            }
            return process.waitFor();
        } catch (Throwable t) {
            return -1;
        } finally {
            if (process != null) process.destroy();
        }
    }
}
