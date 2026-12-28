package com.lilinnan.shortcutx.data;

import com.lilinnan.shortcutx.ScriptApi;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Build;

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
    private static final String KEY_SCRIPTS_JSON = "scripts_json";
    private static final String KEY_SEEDED = "seeded_v2";
    private static final String KEY_MIGRATED_FILES = "migrated_files_v1";
    private static final String KEY_LAST_HOOK_TS = "last_hook_ts";
    private static final String KEY_INIT_HASH_PREFIX = "init_hash_";
    private static final String KEY_SHARE_ENABLED_IDS = "share_enabled_ids";
    public static final String SCRIPT_FILE_NAME = "script.js";
    public static final String META_FILE_NAME = "meta.json";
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
            + "    var path = api.screen.capture();\n"
            + "    api.log(path ? \"截图成功: \" + path : \"截图失败\");\n"
            + "    return path;\n"
            + "}\n"
            + "\n"
            + "function sendToQianji(path) {\n"
            + "    var ok = api.app.shareImage(\n"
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
                "全能自定义弹窗（api.ui 示例）",
                "演示声明式组件树、自由混排、原地 patch 校验、多页 push/pop、弹窗叠加与快捷 API",
                "// @name 全能自定义弹窗\n"
                + "// @description 演示新一代 api.ui 弹窗引擎：自由混排、实时重算、原地校验与多页跳转\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var items = [\n"
                + "        { name: \"午餐\", price: 32.5, on: true },\n"
                + "        { name: \"咖啡\", price: 18.0, on: true }\n"
                + "    ];\n"
                + "\n"
                + "    function buildHome() {\n"
                + "        var total = 0;\n"
                + "        var rows = [];\n"
                + "        for (var i = 0; i < items.length; i++) {\n"
                + "            var it = items[i];\n"
                + "            if (it.on) total += it.price;\n"
                + "            rows.push({\n"
                + "                type: \"item\", id: \"item_\" + i,\n"
                + "                title: it.name,\n"
                + "                subtitle: it.on ? \"计入合计\" : \"已排除\",\n"
                + "                right: \"¥\" + it.price.toFixed(2),\n"
                + "                rightColor: it.on ? \"primary\" : \"muted\",\n"
                + "                chevron: true\n"
                + "            });\n"
                + "        }\n"
                + "        return {\n"
                + "            id: \"home\", title: \"账单确认\", subtitle: \"点击条目编辑 · 支持多页与叠加弹窗\",\n"
                + "            body: [\n"
                + "                {\n"
                + "                    type: \"kv\", layout: \"row\",\n"
                + "                    items: [\n"
                + "                        { label: \"合计金额\", value: \"¥\" + total.toFixed(2), color: \"primary\" },\n"
                + "                        { label: \"条目数\", value: items.length + \" 项\" }\n"
                + "                    ]\n"
                + "                },\n"
                + "                { type: \"card\", children: rows },\n"
                + "                { type: \"button\", id: \"add\", text: \"+ 添加条目\", variant: \"outline\" }\n"
                + "            ],\n"
                + "            footer: [\n"
                + "                { id: \"cancel\", text: \"取消\", variant: \"secondary\", action: \"close\" },\n"
                + "                { id: \"save\", text: \"保存\", variant: \"primary\", disabled: total <= 0, disabledReason: \"合计需大于 0\" }\n"
                + "            ]\n"
                + "        };\n"
                + "    }\n"
                + "\n"
                + "    var dlg = api.ui.open({\n"
                + "        position: \"center\",\n"
                + "        cancelOnTouchOutside: false,\n"
                + "        interceptClose: true,\n"
                + "        page: buildHome()\n"
                + "    });\n"
                + "\n"
                + "    var editingIdx = -1;\n"
                + "    while (dlg.isOpen()) {\n"
                + "        var ev = dlg.waitEvent();\n"
                + "        if (!ev) break;\n"
                + "        if (ev.type === \"close_request\") {\n"
                + "            if (api.ui.confirm(\"放弃修改？\", \"当前数据尚未保存\", { confirmText: \"放弃\", danger: true })) {\n"
                + "                dlg.close();\n"
                + "                break;\n"
                + "            }\n"
                + "            continue;\n"
                + "        }\n"
                + "        if (ev.type === \"back\") {\n"
                + "            dlg.pop();\n"
                + "            continue;\n"
                + "        }\n"
                + "        if (ev.id === \"add\") {\n"
                + "            var form = api.ui.form(\"新增条目\", [\n"
                + "                { type: \"input\", id: \"name\", label: \"名称\", required: true, hint: \"如：交通\" },\n"
                + "                { type: \"decimal\", id: \"price\", label: \"金额\", required: true, min: 0, value: \"10\" },\n"
                + "                { type: \"switch\", id: \"on\", title: \"计入合计\", value: true }\n"
                + "            ]);\n"
                + "            if (form) {\n"
                + "                items.push({ name: form.name, price: parseFloat(form.price) || 0, on: !!form.on });\n"
                + "                dlg.render(buildHome());\n"
                + "            }\n"
                + "        } else if (ev.id.indexOf(\"item_\") === 0) {\n"
                + "            editingIdx = parseInt(ev.id.substring(5), 10);\n"
                + "            var cur = items[editingIdx];\n"
                + "            dlg.push({\n"
                + "                id: \"edit\", title: \"编辑 \" + cur.name,\n"
                + "                body: [\n"
                + "                    { type: \"input\", id: \"name\", label: \"名称\", value: cur.name, required: true },\n"
                + "                    { type: \"decimal\", id: \"price\", label: \"金额\", value: String(cur.price), min: 0 },\n"
                + "                    { type: \"switch\", id: \"on\", title: \"计入合计\", value: cur.on }\n"
                + "                ],\n"
                + "                footer: [\n"
                + "                    { id: \"del\", text: \"删除\", variant: \"danger\" },\n"
                + "                    { id: \"ok\", text: \"完成\", variant: \"primary\", action: \"submit\" }\n"
                + "                ]\n"
                + "            });\n"
                + "        } else if (ev.pageId === \"edit\" && ev.id === \"del\") {\n"
                + "            items.splice(editingIdx, 1);\n"
                + "            dlg.pop();\n"
                + "            dlg.render(buildHome());\n"
                + "        } else if (ev.pageId === \"edit\" && ev.id === \"ok\") {\n"
                + "            var p = parseFloat(ev.values.price);\n"
                + "            if (isNaN(p) || p < 0) {\n"
                + "                dlg.patch(\"price\", { error: \"请输入有效金额\" });\n"
                + "                continue;\n"
                + "            }\n"
                + "            items[editingIdx] = { name: ev.values.name, price: p, on: !!ev.values.on };\n"
                + "            dlg.pop();\n"
                + "            dlg.render(buildHome());\n"
                + "        } else if (ev.id === \"save\") {\n"
                + "            dlg.close();\n"
                + "            api.ui.result(\"success\", \"已保存\", \"共保存 \" + items.length + \" 条记录\");\n"
                + "            break;\n"
                + "        }\n"
                + "    }\n"
                + "}\n",
                false
        ));
        templates.add(new ScriptItem(
                "",
                "多合一快捷菜单",
                "底部弹出毛玻璃菜单，一键选择钱迹记账/手电筒/扫一扫/截图",
                "// @name 多合一快捷菜单\n"
                + "// @description 底部弹出快捷菜单执行常用动作\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    var idx = api.ui.sheet(\"快捷操作\", [\n"
                + "        { title: \"截图发到钱迹 AI\", subtitle: \"自动截屏并分享 OCR 记账\" },\n"
                + "        { title: \"切换手电筒\" },\n"
                + "        { title: \"支付宝扫一扫\" },\n"
                + "        { title: \"媒体播放 / 暂停\" }\n"
                + "    ]);\n"
                + "    if (idx === 0) {\n"
                + "        var p = api.screen.capture();\n"
                + "        if (p) api.app.shareImage(\"com.mutangtech.qianji\", \"com.mutangtech.qianji.auto.ocr.OcrShareActivity\", p);\n"
                + "    } else if (idx === 1) {\n"
                + "        api.device.toggleTorch();\n"
                + "    } else if (idx === 2) {\n"
                + "        api.app.openUrl(\"alipays://platformapi/startapp?saId=10000007\");\n"
                + "    } else if (idx === 3) {\n"
                + "        api.media.playPause();\n"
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
                + "    var text = api.clipboard.get();\n"
                + "    if (!text) {\n"
                + "        api.toast(\"剪贴板为空\");\n"
                + "    } else {\n"
                + "        var cleaned = text.replace(/\\?[^\\s#]+/g, \"\");\n"
                + "        api.clipboard.set(cleaned);\n"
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
                + "    api.device.vibrate(30);\n"
                + "    if (ctx.isScreenLocked) {\n"
                + "        api.media.next();\n"
                + "        api.toast(\"下一首\");\n"
                + "    } else {\n"
                + "        api.media.playPause();\n"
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
                + "    var body = { trigger: ctx.triggerAction, app: ctx.foregroundApp };\n"
                + "    var resp = api.net.post(url, body);\n"
                + "    api.log(\"响应: \" + resp);\n"
                + "    api.device.notify(\"Webhook 完成\", \"已推送 \" + ctx.triggerAction);\n"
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
                + "        // api.app.shareImage(\"com.mutangtech.qianji\", \"com.mutangtech.qianji.auto.ocr.OcrShareActivity\", files[0]);\n"
                + "    } else if (text) {\n"
                + "        api.clipboard.set(text);\n"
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
                "先在脚本菜单「Frida 扩展脚本」为目标 App 指定注入脚本，再在 main 中调用",
                "// @name Frida 调用其他 App 功能\n"
                + "// @description 在脚本菜单「Frida 扩展脚本」中为目标 App 配置注入脚本后，即可在此调用\n"
                + "\n"
                + "var PKG = \"com.example.app\";\n"
                + "\n"
                + "function main(ctx) {\n"
                + "    // 启动目标 App，等待注入脚本就绪\n"
                + "    api.app.start(PKG);\n"
                + "    for (var i = 0; i < 20; i++) {\n"
                + "        var st = api.frida.status(PKG);\n"
                + "        if (st && st.alive) break;\n"
                + "        api.sleep(300);\n"
                + "    }\n"
                + "\n"
                + "    // 调用目标 App 进程内已导出的 sxExport 方法（返回值已是原生 JS 对象）\n"
                + "    var r = api.frida.call(PKG, \"ping\", [], 5000);\n"
                + "    api.log(\"调用结果: \" + JSON.stringify(r));\n"
                + "    api.toast(r && r.ok ? String(r.result) : String(r && r.error));\n"
                + "}\n",
                false
        ));
        return templates;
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
                        .setIntent(launch);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    b.setPerson(new android.app.Person.Builder().setName(label).build());
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    b.setLongLived(true);
                }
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
