package com.shortcutx.data;

import com.shortcutx.ScriptApi;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Build;

import com.shortcutx.R;
import com.shortcutx.ShareTargetActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
    private static final String KEY_SCRIPTS_JSON = "scripts_json";
    private static final String KEY_SEEDED = "seeded_v2";
    private static final String KEY_MIGRATED_FILES = "migrated_files_v1";
    private static final String KEY_LAST_HOOK_TS = "last_hook_ts";
    private static final String KEY_INIT_HASH_PREFIX = "init_hash_";
    private static final String KEY_SHARE_ENABLED_IDS = "share_enabled_ids";
    public static final String SCRIPT_FILE_NAME = "script.js";
    public static final String META_FILE_NAME = "meta.json";
    private static final Pattern INIT_FN_PATTERN = Pattern.compile("\\bfunction\\s+init\\s*\\(");
    private static final Pattern SETTINGS_FN_PATTERN = Pattern.compile("\\bfunction\\s+settings\\s*\\(");

    private static final String PREF_LOGS = "shortcutx_logs";
    private static final String KEY_LOGS_JSON = "logs_json";
    private static final int MAX_LOGS = 120;

    public static final String BUILTIN_TOAST_ID = "shortcutx_toast";
    public static final String BUILTIN_QIANJI_AI_ID = "shortcutx_qianji_ai";

    private static final String DEFAULT_TOAST_CODE =
            "// @name 弹出提示 Toast\n"
            + "// @description 拦截快捷键后弹出 Toast，显示触发方式和功能 ID\n"
            + "\n"
            + "function main(ctx) {\n"
            + "    var msg = formatMessage(ctx.triggerAction, ctx.functionId);\n"
            + "    api.log(msg);\n"
            + "    api.toast(\"ShortcutX 拦截成功\\n\" + msg);\n"
            + "}\n"
            + "\n"
            + "function formatMessage(action, id) {\n"
            + "    return \"触发: \" + action + \"\\n功能: \" + id;\n"
            + "}\n";

    private static final String DEFAULT_QIANJI_AI_CODE =
            "// @name 截图发到钱迹 AI\n"
            + "// @description 截取当前屏幕并通过分享发送到钱迹 OcrShareActivity\n"
            + "\n"
            + "function main(ctx) {\n"
            + "    api.log(\"开始执行钱迹 AI 截图识别 (trigger=\" + ctx.triggerAction + \")\");\n"
            + "    var path = captureScreen();\n"
            + "    if (!path) {\n"
            + "        api.toast(\"截图失败，请确认已授予 Root 权限\");\n"
            + "        return;\n"
            + "    }\n"
            + "    var ok = sendToQianji(path);\n"
            + "    api.toast(ok ? \"已发送截图到钱迹 AI 记账\" : \"发送到钱迹失败\");\n"
            + "}\n"
            + "\n"
            + "function captureScreen() {\n"
            + "    var path = api.screenshot();\n"
            + "    api.log(path ? \"截图成功: \" + path : \"截图失败\");\n"
            + "    return path;\n"
            + "}\n"
            + "\n"
            + "function sendToQianji(path) {\n"
            + "    var ok = api.shareImage(\n"
            + "        \"com.mutangtech.qianji\",\n"
            + "        \"com.mutangtech.qianji.auto.ocr.OcrShareActivity\",\n"
            + "        path\n"
            + "    );\n"
            + "    api.log(\"分享到钱迹结果: \" + ok);\n"
            + "    return ok;\n"
            + "}\n";

    public static String[] parseHeaderMeta(String code, String fallbackName) {
        String name = fallbackName;
        String desc = "";
        if (code != null) {
            String[] lines = code.split("\\r?\\n");
            int limit = Math.min(lines.length, 20);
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
                    }
                } else if (!line.isEmpty()) {
                    break;
                }
            }
        }
        return new String[]{name, desc};
    }

    public static List<ScriptItem> getTemplates() {
        List<ScriptItem> templates = new ArrayList<>();
        templates.add(new ScriptItem(
                "",
                "无限级自定义弹窗（全格式示例）",
                "支持无限层级跳转 + 日期/时间/日期时间/文本/密码/数字/滑块/开关/多选/颜色/评分",
                "// @name 无限级自定义弹窗\n"
                + "// @description 演示无限层级列表跳转及多种输入/选择器格式\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var raw = api.menuEx(\"自定义弹窗\", [\n"
                + "        {\n"
                + "            title: \"日期与时间\",\n"
                + "            children: [\n"
                + "                { title: \"选择日期\", type: \"date\", key: \"date\", defaultValue: \"2026-12-27\" },\n"
                + "                { title: \"选择时间\", type: \"time\", key: \"time\", defaultValue: \"14:30\" },\n"
                + "                { title: \"日期时间\", type: \"datetime\", key: \"dt\", defaultValue: \"2026-12-27 14:30\" }\n"
                + "            ]\n"
                + "        },\n"
                + "        {\n"
                + "            title: \"输入与数值\",\n"
                + "            children: [\n"
                + "                { title: \"文本备注\", type: \"input\", key: \"note\", defaultValue: \"午餐 28 元\", hint: \"输入备注\" },\n"
                + "                { title: \"密码输入\", type: \"password\", key: \"pwd\", hint: \"输入密码\" },\n"
                + "                { title: \"金额(小数)\", type: \"decimal\", key: \"amount\", defaultValue: \"28.5\", min: 0, max: 99999 },\n"
                + "                { title: \"亮度滑块\", type: \"slider\", key: \"bright\", defaultValue: \"60\", min: 0, max: 100, step: 5, unit: \"%\" }\n"
                + "            ]\n"
                + "        },\n"
                + "        {\n"
                + "            title: \"更多控件\",\n"
                + "            children: [\n"
                + "                { title: \"自动同步\", type: \"switch\", key: \"sync\", defaultValue: \"true\" },\n"
                + "                { title: \"标签多选\", type: \"multi\", key: \"tags\", options: [\"餐饮\", \"交通\", \"购物\", \"娱乐\"], defaultValue: \"餐饮,交通\" },\n"
                + "                { title: \"主题颜色\", type: \"color\", key: \"color\", defaultValue: \"#07C160\" },\n"
                + "                { title: \"评分\", type: \"rating\", key: \"rate\", defaultValue: \"4\", max: 5 }\n"
                + "            ]\n"
                + "        },\n"
                + "        {\n"
                + "            title: \"四级嵌套示例\",\n"
                + "            children: [{\n"
                + "                title: \"第二级\",\n"
                + "                children: [{\n"
                + "                    title: \"第三级\",\n"
                + "                    children: [\n"
                + "                        { title: \"第四级叶节点\", value: \"level4_ok\" }\n"
                + "                    ]\n"
                + "                }]\n"
                + "            }]\n"
                + "        }\n"
                + "    ]);\n"
                + "    if (!raw) return;\n"
                + "    api.log(raw);\n"
                + "    var res = JSON.parse(raw);\n"
                + "    api.toast(res.title + \" = \" + res.value);\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "多合一快捷菜单",
                "弹出毛玻璃菜单，一键选择钱迹记账/手电筒/扫一扫/截图",
                "// @name 多合一快捷菜单\n"
                + "// @description 弹出选择菜单执行常用动作\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var idx = api.choose(\"快捷操作\", [\"截图发到钱迹 AI\", \"切换手电筒\", \"支付宝扫一扫\", \"媒体播放/暂停\"]);\n"
                + "    if (idx === 0) {\n"
                + "        var p = api.screenshot();\n"
                + "        if (p) api.shareImage(\"com.mutangtech.qianji\", \"com.mutangtech.qianji.auto.ocr.OcrShareActivity\", p);\n"
                + "    } else if (idx === 1) {\n"
                + "        api.toggleTorch();\n"
                + "    } else if (idx === 2) {\n"
                + "        api.openUrl(\"alipays://platformapi/startapp?saId=10000007\");\n"
                + "    } else if (idx === 3) {\n"
                + "        api.mediaPlayPause();\n"
                + "    }\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "清理剪贴板链接参数",
                "去掉 URL 的 ? 追踪参数并写回剪贴板",
                "// @name 清理剪贴板链接参数\n"
                + "// @description 移除剪贴板链接中的追踪参数\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var text = api.getClipboard();\n"
                + "    if (!text) {\n"
                + "        api.toast(\"剪贴板为空\");\n"
                + "    } else {\n"
                + "        var cleaned = text.replace(/\\?[^\\s#]+/g, \"\");\n"
                + "        api.copyText(cleaned);\n"
                + "        api.toast(\"已清理链接参数\");\n"
                + "        api.log(\"原: \" + text + \" -> 新: \" + cleaned);\n"
                + "    }\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "盲操媒体切歌",
                "锁屏时切下一首，亮屏解锁时播放/暂停",
                "// @name 盲操媒体切歌\n"
                + "// @description 锁屏切下一首，解锁播放/暂停\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    api.vibrate(30);\n"
                + "    if (ctx.isScreenLocked) {\n"
                + "        api.mediaNext();\n"
                + "        api.toast(\"下一首\");\n"
                + "    } else {\n"
                + "        api.mediaPlayPause();\n"
                + "        api.toast(\"播放 / 暂停\");\n"
                + "    }\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "Webhook / Bark 推送",
                "发送 HTTP POST 请求到指定接口",
                "// @name Webhook 推送\n"
                + "// @description 发送 HTTP POST JSON 到自定义接口\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var url = \"https://httpbin.org/post\";\n"
                + "    var body = JSON.stringify({ trigger: ctx.triggerAction, app: ctx.foregroundApp });\n"
                + "    var resp = api.httpPost(url, body);\n"
                + "    api.log(\"响应: \" + resp);\n"
                + "    api.notify(\"Webhook 完成\", \"已推送 \" + ctx.triggerAction);\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "分享内容处理（分享目标）",
                "在任意 App 点分享 → 用 ShortcutX 脚本处理，可读取分享文本/图片/文件",
                "// @name 分享内容处理\n"
                + "// @description 接收系统分享面板分享进来的文本/图片/文件并处理\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var text = ctx.sharedText || \"\";\n"
                + "    var files = ctx.sharedFiles || [];\n"
                + "    api.log(\"分享触发: text=\" + text + \", mime=\" + ctx.sharedMime + \", files=\" + files.length);\n"
                + "    if (files.length > 0) {\n"
                + "        api.toast(\"收到文件: \" + files[0]);\n"
                + "        // 例如：把分享的图片发给钱迹 AI 记账\n"
                + "        // api.shareImage(\"com.mutangtech.qianji\", \"com.mutangtech.qianji.auto.ocr.OcrShareActivity\", files[0]);\n"
                + "    } else if (text) {\n"
                + "        api.copyText(text);\n"
                + "        api.toast(\"已复制分享文本: \" + text.substring(0, Math.min(20, text.length())));\n"
                + "    } else {\n"
                + "        api.toast(\"没有收到分享内容\");\n"
                + "    }\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "Frida 调用其他 App 功能",
                "通过 LSPosed 向目标 App 进程注入 Frida 脚本，调用其内部方法/拦截逻辑",
                "// @name Frida 调用其他 App 功能\n"
                + "// @description init 中配置一次目标脚本，main 中按需调用其内部能力\n"
                + "\n"
                + "var PKG = \"com.example.app\";\n"
                + "\n"
                + "// 仅在首次运行、脚本修改后首次运行，或手动点「执行初始化」时执行一次\n"
                + "function init(ctx) {\n"
                + "    // ① 目标 App 进程内运行的 Frida 处理脚本（可用 Java.use / Interceptor 等）\n"
                + "    var handler = [\n"
                + "        'sxExport(\"ping\", function () { return \"pong\"; });',\n"
                + "        'sxExport(\"callStatic\", function (cls, method, sig, args) {',\n"
                + "        '  var C = Java.use(cls);',\n"
                + "        '  var impl = C[method].overload.apply(C[method], sig || []);',\n"
                + "        '  return String(impl.apply(impl, args || []));',\n"
                + "        '});'\n"
                + "    ].join(\"\\n\");\n"
                + "\n"
                + "    // ② 配置注入（前提：已在 LSPosed 中把目标 App 加入 ShortcutX 的作用域）\n"
                + "    api.log(api.fridaSetScript(PKG, handler));\n"
                + "}\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    // ③ 启动目标 App（或手动切到目标 App），等待注入脚本就绪\n"
                + "    api.startApp(PKG);\n"
                + "    for (var i = 0; i < 20; i++) {\n"
                + "        if (api.fridaStatus(PKG).indexOf('\"alive\":true') >= 0) break;\n"
                + "        api.sleep(300);\n"
                + "    }\n"
                + "\n"
                + "    // ④ 调用目标 App 内的方法（示例：调用 com.example.Util.doSomething(String)）\n"
                + "    var r = api.fridaCall(PKG, \"callStatic\", JSON.stringify([\n"
                + "        \"com.example.Util\", \"doSomething\", [\"java.lang.String\"], [\"arg1\"]\n"
                + "    ]), 5000);\n"
                + "    api.log(\"调用结果: \" + r);\n"
                + "    api.toast(r);\n"
                + "}\n",
                false
        ));
        return templates;
    }

    public static boolean hasInitFunction(String code) {
        return code != null && INIT_FN_PATTERN.matcher(code).find();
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.deleteSharedPreferences(prefName);
            }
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return;
        try {
            ShortcutManager sm = context.getSystemService(ShortcutManager.class);
            if (sm == null) return;
            Set<String> enabled = getShareEnabledIds(context);
            Set<String> cat = Collections.singleton("com.shortcutx.category.SHARE_TARGET");
            List<ShortcutInfo> infos = new ArrayList<>();
            int max = Math.max(1, sm.getMaxShortcutCountPerActivity());
            for (ScriptItem item : getAll(context)) {
                if (!enabled.contains(item.id)) continue;
                if (infos.size() >= max) break;
                Intent launch = new Intent(context, ShareTargetActivity.class);
                launch.setAction(Intent.ACTION_SEND);
                launch.setType("*/*");
                launch.putExtra(ShareTargetActivity.EXTRA_DIRECT_SCRIPT_ID, item.id);
                ShortcutInfo.Builder b = new ShortcutInfo.Builder(context, "share_" + item.id)
                        .setShortLabel(item.name == null || item.name.isEmpty() ? item.id : item.name)
                        .setLongLabel(item.name == null || item.name.isEmpty() ? item.id : item.name)
                        .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                        .setCategories(cat)
                        .setIntent(launch);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    b.setLongLived(true);
                }
                infos.add(b.build());
            }
            sm.setDynamicShortcuts(infos);
        } catch (Throwable ignored) {
        }
    }

    public static String computeCodeHash(String code) {
        String s = code == null ? "" : code;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return String.valueOf(s.hashCode());
        }
    }

    public static String getInitHash(Context context, String scriptId) {
        if (scriptId == null || scriptId.isEmpty()) return "";
        ensureMigratedToFiles(context);
        JSONObject meta = readMetaJson(getMetaFile(context, scriptId));
        if (meta != null && meta.has("initHash")) {
            return meta.optString("initHash", "");
        }
        return context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE)
                .getString(KEY_INIT_HASH_PREFIX + scriptId, "");
    }

    public static void setInitHash(Context context, String scriptId, String hash) {
        if (scriptId == null || scriptId.isEmpty()) return;
        ensureMigratedToFiles(context);
        File metaFile = getMetaFile(context, scriptId);
        if (metaFile != null) {
            JSONObject meta = readMetaJson(metaFile);
            if (meta == null) meta = new JSONObject();
            try {
                meta.put("initHash", hash == null ? "" : hash);
                writeFileAtomic(metaFile, meta.toString(2));
            } catch (Exception ignored) {
            }
        }
    }

    public static void clearInitHash(Context context, String scriptId) {
        if (scriptId == null || scriptId.isEmpty()) return;
        File metaFile = getMetaFile(context, scriptId);
        if (metaFile != null && metaFile.exists()) {
            JSONObject meta = readMetaJson(metaFile);
            if (meta != null && meta.has("initHash")) {
                meta.remove("initHash");
                try {
                    writeFileAtomic(metaFile, meta.toString(2));
                } catch (Exception ignored) {
                }
            }
        }
        context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_INIT_HASH_PREFIX + scriptId)
                .apply();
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

    /**
     * One-time automatic migration from legacy {@code shared_prefs/shortcutx_scripts.xml}
     * ({@code scripts_json} + {@code init_hash_*}) and {@code shared_prefs/shortcutx_kv_<id>.xml}
     * into {@code files/<scriptId>/{script.js, meta.json, prefs.xml}}.
     */
    public static synchronized void ensureMigratedToFiles(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_MIGRATED_FILES, false)) {
            return;
        }
        SharedPreferences.Editor editor = prefs.edit();
        String raw = prefs.getString(KEY_SCRIPTS_JSON, null);
        boolean migratedAny = false;
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String id = o.optString("id", "").trim();
                    if (id.isEmpty()) continue;
                    ScriptItem item = new ScriptItem(
                            id,
                            o.optString("name", id),
                            o.optString("description", ""),
                            o.optString("code", ""),
                            o.optBoolean("builtIn", false),
                            o.optString("sourceUrl", "")
                    );
                    String legacyHash = prefs.getString(KEY_INIT_HASH_PREFIX + id, "");
                    writeScriptToDir(context, item, legacyHash);
                    ScriptPrefsXml.migrateFromSharedPrefs(context, id);
                    editor.remove(KEY_INIT_HASH_PREFIX + id);
                    migratedAny = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (migratedAny) {
            editor.putBoolean(KEY_SEEDED, true);
        }
        editor.remove(KEY_SCRIPTS_JSON);
        editor.putBoolean(KEY_MIGRATED_FILES, true);
        editor.commit();
    }

    public static synchronized void ensureSeeded(Context context) {
        ensureMigratedToFiles(context);
        SharedPreferences prefs = context.getSharedPreferences(PREF_SCRIPTS, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_SEEDED, false)) {
            return;
        }
        List<ScriptItem> list = new ArrayList<>();
        list.add(new ScriptItem(
                BUILTIN_TOAST_ID,
                "弹出提示 Toast",
                "拦截快捷键后弹出 Toast，显示触发方式和功能 ID",
                DEFAULT_TOAST_CODE,
                true
        ));
        list.add(new ScriptItem(
                BUILTIN_QIANJI_AI_ID,
                "截图发到钱迹 AI",
                "截取当前屏幕并通过分享发送到钱迹 OcrShareActivity",
                DEFAULT_QIANJI_AI_CODE,
                true
        ));
        for (ScriptItem item : list) {
            writeScriptToDir(context, item, null);
        }
        prefs.edit().putBoolean(KEY_SEEDED, true).apply();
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

    public static synchronized ScriptItem findById(Context context, String id) {
        if (id == null || id.trim().isEmpty()) return null;
        ensureSeeded(context);
        File dir = getScriptDir(context, id);
        if (dir == null || !dir.isDirectory()) return null;
        return readScriptFromDir(dir);
    }

    public static synchronized void saveAll(Context context, List<ScriptItem> items) {
        ensureMigratedToFiles(context);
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
                        deleteRecursive(dir);
                    }
                }
            }
        }
    }

    public static synchronized void upsert(Context context, ScriptItem item) {
        if (item == null || item.id == null || item.id.trim().isEmpty()) return;
        ensureSeeded(context);
        writeScriptToDir(context, item, null);
    }

    /**
     * Deletes the script folder (`files/<scriptId>/`) and clears every shortcut binding / rule reference to it.
     *
     * @return number of cleared binding references
     */
    public static synchronized int delete(Context context, String id) {
        if (id == null || id.trim().isEmpty()) return 0;
        ensureSeeded(context);
        clearScriptStorage(context, id);
        File dir = getScriptDir(context, id);
        if (dir != null && dir.exists()) {
            deleteRecursive(dir);
        }
        clearInitHash(context, id);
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
        File tmp = new File(target.getPath() + ".tmp");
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
        if (!tmp.renameTo(target)) {
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(target);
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
                    count++;
                }
            }
            JSONObject rulesObj = root.optJSONObject("rules");
            if (rulesObj != null) {
                for (String action : ShortcutTriggers.all().keySet()) {
                    JSONObject ro = rulesObj.optJSONObject(action);
                    if (ro != null) {
                        TriggerRuleStore.Rule r = TriggerRuleStore.fromJson(ro);
                        TriggerRuleStore.save(context, action, r);
                        if (r.defaultScriptId != null && !r.defaultScriptId.isEmpty()) {
                            api.putSetting("system", ShortcutTriggers.OVERRIDE_KEY_PREFIX + action, r.defaultScriptId);
                        }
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

    public static synchronized void appendLog(Context context, String message) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_LOGS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_LOGS_JSON, "[]");
        String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
        String line = "[" + ts + "] " + message;
        try {
            JSONArray arr = new JSONArray(raw);
            JSONArray next = new JSONArray();
            next.put(line);
            int limit = Math.min(arr.length(), MAX_LOGS - 1);
            for (int i = 0; i < limit; i++) {
                next.put(arr.getString(i));
            }
            prefs.edit().putString(KEY_LOGS_JSON, next.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public static synchronized List<String> getLogs(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_LOGS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_LOGS_JSON, "[]");
        List<String> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                list.add(arr.getString(i));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static synchronized void clearLogs(Context context) {
        context.getSharedPreferences(PREF_LOGS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LOGS_JSON, "[]")
                .apply();
    }
}
