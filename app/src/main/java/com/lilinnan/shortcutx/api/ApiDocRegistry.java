package com.lilinnan.shortcutx.api;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Single Source of Truth (SSOT) for ShortcutX's JDK-style JavaScript API Reference.
 *
 * <p>Consumed jointly by:</p>
 * <ul>
 *   <li>{@link com.lilinnan.shortcutx.McpServer} ({@code get_api_docs} tool &amp; {@code shortcutx://docs/api} resource)</li>
 *   <li>{@link com.lilinnan.shortcutx.ui.JsEditorLanguage} (Sora Editor autocomplete entries)</li>
 *   <li>Unit tests verifying reflection parity with {@code ScriptApi} and {@code api/*}</li>
 * </ul>
 */
public final class ApiDocRegistry {

    public static final class ParamDoc {
        public final String name;
        public final String type;
        public final boolean optional;
        public final String description;

        public ParamDoc(String name, String type, boolean optional, String description) {
            this.name = name;
            this.type = type;
            this.optional = optional;
            this.description = description;
        }
    }

    public static final class MethodDoc {
        public final String module;
        public final String name;
        public final String signature;
        public final String snippet;
        public final String summary;
        public final List<ParamDoc> params;
        public final String returns;
        public final String notes;
        public final String example;

        public MethodDoc(String module, String name, String signature, String snippet, String summary,
                         List<ParamDoc> params, String returns, String notes, String example) {
            this.module = module;
            this.name = name;
            this.signature = signature;
            this.snippet = snippet;
            this.summary = summary;
            this.params = params == null ? Collections.emptyList() : Collections.unmodifiableList(params);
            this.returns = returns == null ? "void" : returns;
            this.notes = notes == null ? "" : notes;
            this.example = example == null ? "" : example;
        }

        public String fullName() {
            return "root".equals(module) ? ("api." + name) : ("api." + module + "." + name);
        }
    }

    public static final class ModuleDoc {
        public final String id;
        public final String title;
        public final String className;
        public final String summary;
        public final List<MethodDoc> methods;

        public ModuleDoc(String id, String title, String className, String summary, List<MethodDoc> methods) {
            this.id = id;
            this.title = title;
            this.className = className;
            this.summary = summary;
            this.methods = Collections.unmodifiableList(methods);
        }
    }

    private static final List<ModuleDoc> MODULES = buildModules();
    private static final Map<String, ModuleDoc> MODULE_MAP = new LinkedHashMap<>();

    static {
        for (ModuleDoc m : MODULES) {
            MODULE_MAP.put(m.id, m);
        }
    }

    private ApiDocRegistry() {
    }

    public static List<ModuleDoc> allModules() {
        return MODULES;
    }

    public static ModuleDoc findModule(String moduleId) {
        if (moduleId == null) return null;
        return MODULE_MAP.get(moduleId.trim().toLowerCase(Locale.ROOT));
    }

    private static ParamDoc p(String name, String type, boolean optional, String desc) {
        return new ParamDoc(name, type, optional, desc);
    }

    private static MethodDoc m(String mod, String name, String sig, String snippet, String summary,
                               List<ParamDoc> params, String returns, String notes, String example) {
        return new MethodDoc(mod, name, sig, snippet, summary, params, returns, notes, example);
    }

    private static List<ModuleDoc> buildModules() {
        List<ModuleDoc> list = new ArrayList<>();

        // 0. root (api.*)
        list.add(new ModuleDoc("root", "Global Primitives & Lifecycle", "ScriptApi",
                "挂在全局对象 `api` 顶层的基础原语与脚本停止生命周期控制。", Arrays.asList(
                m("root", "log", "void api.log(String message)", "api.log(\"\")",
                        "写入运行日志（同时输出到 Logcat、脚本运行结果与内存环形日志）。",
                        Collections.singletonList(p("message", "string", false, "日志内容")),
                        "void", "日志落盘采用异步合并队列，高频调用不阻塞脚本。", "api.log(\"step 1 ok\");"),
                m("root", "toast", "void api.toast(String message)", "api.toast(\"\")",
                        "在主线程弹出系统短 Toast 提示。",
                        Collections.singletonList(p("message", "string", false, "提示文本")),
                        "void", "", "api.toast(\"已完成\");"),
                m("root", "sleep", "void api.sleep(long ms)", "api.sleep(500)",
                        "阻塞等待指定毫秒数；若用户点击通知栏「停止」，将立即中断唤醒并进入清理流程。",
                        Collections.singletonList(p("ms", "number", false, "等待毫秒数（>=0）")),
                        "void", "Rhino 解释环境无 setTimeout，请使用 api.sleep。", "api.sleep(1000);"),
                m("root", "sleepUntil", "void api.sleepUntil(String hhmm)", "api.sleepUntil(\"08:30\")",
                        "等待至本地时间指定时分（若今天已过则等待至次日），支持被「停止」立即中断。",
                        Collections.singletonList(p("hhmm", "string", false, "24小时制时间，如 \"08:30\"")),
                        "void", "", "api.sleepUntil(\"23:00\");"),
                m("root", "getScriptId", "String api.getScriptId()", "api.getScriptId()",
                        "返回当前脚本的唯一 ID（未保存的临时脚本返回空字符串）。",
                        Collections.emptyList(), "string", "", "var id = api.getScriptId();"),
                m("root", "onStop", "void api.onStop(Function listener)", "api.onStop(function(ctx) { })",
                        "注册脚本停止清理回调。当用户在通知栏点击「停止」或 MCP 调用 stop_script 时，框架会在 3 秒清理窗口内依次执行全部回调及顶层 `function onStop(ctx)`。",
                        Collections.singletonList(p("listener", "function(ctx)", false, "清理函数")),
                        "void", "适合删除临时文件、释放外部资源或记录中断状态。@keepAlive 与 api.ui 弹窗由框架自动清理。",
                        "api.onStop(function(ctx) { api.fs.delete(tmpFile); api.log(\"cleaned\"); });"),
                m("root", "isStopped", "boolean api.isStopped()", "api.isStopped()",
                        "查询当前脚本是否已收到停止请求（长循环或分批任务可主动检测并提前退出）。",
                        Collections.emptyList(), "boolean", "", "while (!api.isStopped()) { ... }")
        )));

        // 1. net
        list.add(new ModuleDoc("net", "HTTP, Streaming Download & Network", "NetApi",
                "完整 HTTP 客户端、流式文件下载（支持进度回调/取消/断点续传/媒体库扫描）、系统 DownloadManager 封装、Multipart 上传与网络诊断。", Arrays.asList(
                m("net", "request", "Object api.net.request(Object opts)",
                        "api.net.request({ url: \"https://...\", method: \"POST\", headers: {}, body: {} })",
                        "执行完整可控的 HTTP 请求，返回包含状态码、最终 URL、响应头、Set-Cookie 数组与响应体的原生 JS 对象。",
                        Collections.singletonList(p("opts", "object", false,
                                "{ url: string, method?: 'GET'|'POST'|'PUT'|'PATCH'|'DELETE', headers?: object, body?: string|object, timeoutMs?: number, connectTimeoutMs?: number, readTimeoutMs?: number, followRedirects?: boolean(default true) }")),
                        "{ ok: boolean, status: number, finalUrl: string, headers: object, setCookies: string[], body: string, error: string }",
                        "支持 HTTP<->HTTPS 跨协议重定向追踪（最多 8 跳），响应头键名统一小写，自动响应脚本停止中断。",
                        "var r = api.net.request({ url: \"https://api.example.com/login\", method: \"POST\", headers: { \"User-Agent\": \"...\" }, body: { a: 1 } });\nif (r.ok) api.log(r.setCookies.join(\"; \"));"),
                m("net", "get", "String api.net.get(String url, [Object headers])", "api.net.get(\"https://...\", {})",
                        "便捷 HTTP GET 请求，直接返回 UTF-8 响应体字符串（失败返回空字符串）。",
                        Arrays.asList(p("url", "string", false, "目标 URL"), p("headers", "object", true, "自定义请求头")),
                        "string", "需要状态码或响应头时请改用 api.net.request。", "var text = api.net.get(\"https://httpbin.org/get\");"),
                m("net", "post", "String api.net.post(String url, Object body, [Object headers])",
                        "api.net.post(\"https://...\", { key: \"val\" }, {})",
                        "便捷 HTTP POST 请求；若 body 为 JS 对象自动序列化为 JSON 且默认带 Content-Type: application/json。",
                        Arrays.asList(p("url", "string", false, "目标 URL"), p("body", "string|object", false, "请求体"), p("headers", "object", true, "自定义请求头")),
                        "string", "", "var text = api.net.post(\"https://httpbin.org/post\", { msg: \"hi\" });"),
                m("net", "head", "Object api.net.head(String url, [Object headers])", "api.net.head(\"https://...\", { Referer: \"...\" })",
                        "探测远程资源的真实大小、MIME 类型、建议文件名与最终重定向 URL；若服务器拒绝 HEAD (403/405) 自动降级为 Range: bytes=0-0 探测。",
                        Arrays.asList(p("url", "string", false, "资源 URL"), p("headers", "object", true, "请求头（如 User-Agent / Referer）")),
                        "{ ok: boolean, status: number, contentLength: number, contentType: string, fileName: string, finalUrl: string, headers: object, error: string }",
                        "替代手写 curl -sIL 探测视频/文件大小。",
                        "var info = api.net.head(videoUrl, { Referer: \"https://www.douyin.com/\" });\napi.log(info.contentLength + \" bytes\");"),
                m("net", "probe", "Object api.net.probe(String url, [Object opts])", "api.net.probe(url, { headers: {}, readTimeoutMs: 15000 })",
                        "带自定义超时参数的远程资源探测（同 head，支持 connectTimeoutMs/readTimeoutMs）。",
                        Arrays.asList(p("url", "string", false, "资源 URL"), p("opts", "object", true, "{ headers?, connectTimeoutMs?, readTimeoutMs? }")),
                        "{ ok, status, contentLength, contentType, fileName, finalUrl, headers, error }", "", ""),
                m("net", "probeAll", "Array api.net.probeAll(Array items, [Object opts])", "api.net.probeAll(urls, { concurrency: 4, onProgress: function(p) {} })",
                        "并发探测多个远程 URL 的大小与元数据（自动 HEAD + Range 降级），大幅缩短批量探测耗时，结果按输入顺序返回。",
                        Arrays.asList(
                                p("items", "Array<string|{url,headers?}>", false, "待探测 URL 列表（字符串或带独立 headers 的对象）"),
                                p("opts", "object", true, "{ headers?: object, concurrency?: number(默认4,最大8), connectTimeoutMs?: number, readTimeoutMs?: number, onProgress?: function({done,total,index,result}) }")),
                        "Array<{ ok, status, contentLength, contentType, fileName, finalUrl, headers, error }>",
                        "onProgress 在脚本主线程安全回调；返回 false 或脚本停止时立即取消剩余探测。",
                        "var infos = api.net.probeAll(urls, { headers: { \"User-Agent\": ua }, onProgress: function(p) { ld.setLoading(\"探测中\", p.done + \"/\" + p.total); } });"),
                m("net", "download", "Object api.net.download(String url, String destPath, [Object opts])",
                        "api.net.download(url, \"/sdcard/Download/video.mp4\", { headers: {}, onProgress: function(p) {} })",
                        "内置流式下载文件到本地路径（若 destPath 为目录则自动从 Content-Disposition/URL 推断文件名）。写入 .part 临时文件完成后原子重命名，自动扫描媒体库。",
                        Arrays.asList(
                                p("url", "string", false, "下载地址"),
                                p("destPath", "string", false, "保存文件绝对路径或目标目录路径"),
                                p("opts", "object", true, "{ headers?: object, method?: string, body?: any, connectTimeoutMs?: number(15000), readTimeoutMs?: number(60000), followRedirects?: boolean(true), overwrite?: boolean(true), uniqueName?: boolean(false), resume?: boolean(false), scanMedia?: boolean(sdcard默认true), onProgress?: function({downloaded,total,percent,speedBps}) }")),
                        "{ ok: boolean, status: number, path: string, fileName: string, size: number, total: number, contentType: string, canceled: boolean, error: string }",
                        "onProgress 返回 false 或脚本收到停止信号时会立即中止下载并清理未完成的 .part（除非 resume:true）。",
                        "var dl = api.net.download(url, \"/sdcard/Download\", {\n  headers: { Referer: \"https://www.douyin.com/\" },\n  uniqueName: true,\n  onProgress: function(p) {\n    dlg.setProgress(p.percent, (p.downloaded / 1048576).toFixed(1) + \" MB\");\n    return !cancelFlag;\n  }\n});"),
                m("net", "systemDownload", "long api.net.systemDownload(String url, [Object opts])",
                        "api.net.systemDownload(url, { subPath: \"video.mp4\", headers: {} })",
                        "提交任务给 Android 系统 DownloadManager（保存至 /sdcard/Download/<subPath>），返回任务 ID（失败返回 0）。",
                        Arrays.asList(p("url", "string", false, "下载地址"), p("opts", "object", true, "{ subPath?, fileName?, title?, mimeType?, headers?, notificationVisibility? }")),
                        "number (downloadId)", "无需脚本自行反射 ActivityThread 获取 DownloadManager。",
                        "var id = api.net.systemDownload(url, { subPath: \"KuKuTool/demo.mp4\", headers: { Referer: ref } });"),
                m("net", "querySystemDownload", "Object api.net.querySystemDownload(long|long[] idOrIds)",
                        "api.net.querySystemDownload([id])",
                        "查询一个或多个系统 DownloadManager 任务进度与状态。",
                        Collections.singletonList(p("idOrIds", "number|number[]", false, "任务 ID 或 ID 数组")),
                        "{ [id]: { id, status, statusText: 'pending'|'running'|'paused'|'successful'|'failed', downloaded, total, localUri, reason } }",
                        "", ""),
                m("net", "cancelSystemDownload", "int api.net.cancelSystemDownload(long|long[] idOrIds)",
                        "api.net.cancelSystemDownload([id])",
                        "取消并删除一个或多个系统 DownloadManager 任务，返回移除数量。",
                        Collections.singletonList(p("idOrIds", "number|number[]", false, "任务 ID 或 ID 数组")),
                        "number", "", ""),
                m("net", "upload", "String api.net.upload(String url, String filePath, [String fileField], [Object formFields], [Object headers])",
                        "api.net.upload(url, path, \"file\", {}, {})",
                        "使用 multipart/form-data 上传本地文件，返回服务端响应体。",
                        Arrays.asList(p("url", "string", false, "上传地址"), p("filePath", "string", false, "本地文件路径"),
                                p("fileField", "string", true, "文件字段名，默认 file"), p("formFields", "object", true, "附加表单字段"), p("headers", "object", true, "请求头")),
                        "string", "", ""),
                m("net", "ping", "boolean api.net.ping(String host)", "api.net.ping(\"1.1.1.1\")",
                        "检测目标主机是否可达（基于 exitCode 判断，安全转义参数）。",
                        Collections.singletonList(p("host", "string", false, "域名或 IP")), "boolean", "", ""),
                m("net", "isAvailable", "boolean api.net.isAvailable()", "api.net.isAvailable()",
                        "检查当前设备是否具备可用网络连接。", Collections.emptyList(), "boolean", "", ""),
                m("net", "type", "String api.net.type()", "api.net.type()",
                        "返回当前网络类型：\"wifi\" | \"mobile\" | \"ethernet\" | \"other\" | \"none\"。",
                        Collections.emptyList(), "string", "", ""),
                m("net", "ip", "String api.net.ip()", "api.net.ip()",
                        "返回本机非回环 IPv4 地址。", Collections.emptyList(), "string", "", ""),
                m("net", "wifiSsid", "String api.net.wifiSsid()", "api.net.wifiSsid()",
                        "通过 dumpsys wifi 读取当前连接的 Wi-Fi SSID。", Collections.emptyList(), "string", "", ""),
                m("net", "parseUrl", "Object api.net.parseUrl(String url)", "api.net.parseUrl(url)",
                        "解析 URL 为原生对象 `{ scheme, host, port, path, query }`。",
                        Collections.singletonList(p("url", "string", false, "待解析 URL")),
                        "{ scheme, host, port, path, query }", "", "")
        )));

        // 2. ui
        list.add(new ModuleDoc("ui", "Declarative Dialog Engine", "DialogApi",
                "单宿主多图层声明式弹窗引擎（同脚本共享同一 OverlayDialogActivity，支持层叠与无缝切换、最近任务可见、后台通知恢复、多页导航栈、实时修改截屏穿透与 28+ 组件自由混排）。", Arrays.asList(
                m("ui", "open", "DialogSession api.ui.open(Object spec)",
                        "api.ui.open({ position: \"center\", title: \"标题\", body: [{ type: \"text\", text: \"内容\" }], footer: [{ id: \"ok\", text: \"确定\", variant: \"primary\" }] })",
                        "打开持久化可编程弹窗会话（非阻塞），返回 DialogSession 句柄（支持 waitEvent/pollEvent/clearEvents/render/patch/push/pop/popTo/getValues/setValue/setTitle/setOptions/setProgress/setLoading/setExcludeFromScreenshot/isExcludeFromScreenshot/isOpen/isClosed/getCloseReason/toast/close）。",
                        Collections.singletonList(p("spec", "object", false, "窗口与首页配置，支持 position:'center'|'bottom'|'top'|'fullscreen', cancelable, interceptClose, dim, excludeFromScreenshot, secure")),
                        "DialogSession", "同一脚本的多次 open/loading/confirm 共享同一宿主 Activity，无闪烁与误杀竞态；loading 也可直接用 dlg.render({ title, cancelable: true, excludeFromScreenshot: false, body, footer }) 原地变形。", ""),
                m("ui", "show", "Object api.ui.show(Object spec)", "api.ui.show({ title: \"标题\", body: [], footer: [] })",
                        "一次性阻塞弹窗，等待用户交互后自动关闭并返回事件对象 `{ type, id, value, pageId, depth, path, values }`（取消返回 null）。",
                        Collections.singletonList(p("spec", "object", false, "弹窗规格")), "object|null", "", ""),
                m("ui", "active", "DialogSession api.ui.active()", "api.ui.active()",
                        "获取当前脚本最顶层正在显示的 DialogSession 句柄（无弹窗时返回 null）。",
                        Collections.emptyList(), "DialogSession|null", "", ""),
                m("ui", "setExcludeFromScreenshot", "boolean api.ui.setExcludeFromScreenshot(boolean exclude)", "api.ui.setExcludeFromScreenshot(false)",
                        "随时动态切换当前最顶层弹窗的截屏可见性/穿透状态（立即更新 SurfaceControl SKIP_SCREENSHOT 与 HyperOS extraFlags）。",
                        Collections.singletonList(p("exclude", "boolean", false, "true=截屏跳过/隐藏，false=截屏可见")), "boolean", "也可在单个 DialogSession 上调用 dlg.setExcludeFromScreenshot(bool) 或 dlg.setOptions({ excludeFromScreenshot })。", ""),
                m("ui", "minimize", "boolean api.ui.minimize()", "api.ui.minimize()",
                        "将当前弹窗任务退到后台（直接回到上一个 App，不关闭脚本；用户可点击通知栏或最近任务随时恢复界面）。",
                        Collections.emptyList(), "boolean", "也可直接调用 dlg.minimize()，并通过 dlg.isForeground() 判断弹窗当前是否在前台。", ""),
                m("ui", "alert", "boolean api.ui.alert(String title, String message, [Object opts])", "api.ui.alert(\"提示\", \"内容\")",
                        "提示弹窗，点确认返回 true。", Arrays.asList(p("title", "string", false, "标题"), p("message", "string", false, "内容"), p("opts", "object", true, "可选样式/按钮文案")), "boolean", "", ""),
                m("ui", "confirm", "boolean api.ui.confirm(String title, String message, [Object opts])", "api.ui.confirm(\"确认\", \"是否继续？\")",
                        "确认弹窗，支持 danger:true 与自定义按钮文案，点确认返回 true。",
                        Arrays.asList(p("title", "string", false, "标题"), p("message", "string", false, "内容"), p("opts", "object", true, "{ confirmText?, cancelText?, danger? }")), "boolean", "", ""),
                m("ui", "prompt", "String api.ui.prompt(String title, [Object opts])", "api.ui.prompt(\"请输入\", { hint: \"内容\" })",
                        "输入弹窗（也支持 prompt(title, hint, defaultValue)），返回字符串或 null。",
                        Arrays.asList(p("title", "string", false, "标题"), p("opts", "object|string", true, "{ hint?, value?, inputType?, required? }")), "string|null", "", ""),
                m("ui", "choose", "int api.ui.choose(String title, Array items, [Object opts])", "api.ui.choose(\"请选择\", [\"A\", \"B\"])",
                        "单选列表弹窗（支持 searchable:true 实时搜索），返回选中索引（取消返回 -1）。",
                        Arrays.asList(p("title", "string", false, "标题"), p("items", "Array<string|object>", false, "选项数组"), p("opts", "object", true, "{ searchable? }")), "number", "", ""),
                m("ui", "sheet", "int api.ui.sheet(String title, Array items, [Object opts])", "api.ui.sheet(\"操作\", [{ title: \"确定\" }])",
                        "底部 ActionSheet 单选菜单，返回选中索引（取消返回 -1）。",
                        Arrays.asList(p("title", "string", false, "标题"), p("items", "Array", false, "菜单项"), p("opts", "object", true, "可选配置")), "number", "", ""),
                m("ui", "pick", "Object api.ui.pick(String title, Array items, [Object opts])", "api.ui.pick(\"请选择\", [{ title: \"餐饮\", value: \"food\" }])",
                        "单选列表，返回 `{ index, title, value }` 或 null。",
                        Arrays.asList(p("title", "string", false, "标题"), p("items", "Array", false, "选项"), p("opts", "object", true, "{ searchable? }")), "{ index, title, value }|null", "", ""),
                m("ui", "multiPick", "String[] api.ui.multiPick(String title, Array items, [Object opts])", "api.ui.multiPick(\"标签\", [\"A\", \"B\"])",
                        "多选列表（支持 style:'list'|'chips', value:[], maxSelect），返回选中值数组或 null。",
                        Arrays.asList(p("title", "string", false, "标题"), p("items", "Array", false, "选项"), p("opts", "object", true, "配置")), "string[]|null", "", ""),
                m("ui", "form", "Object api.ui.form(String title, Array fields, [Object opts])", "api.ui.form(\"表单\", [{ type: \"input\", id: \"k\", label: \"名\" }])",
                        "单页多字段表单，内置校验，返回 `{ [id]: value }` 或 null。",
                        Arrays.asList(p("title", "string", false, "标题"), p("fields", "Array", false, "字段组件列表"), p("opts", "object", true, "配置")), "object|null", "", ""),
                m("ui", "pickDate", "String api.ui.pickDate(String title, [String init], [Object opts])", "api.ui.pickDate(\"日期\")",
                        "日期滚轮选择器，返回日期字符串或 null。", Arrays.asList(p("title", "string", false, "标题"), p("init", "string", true, "初始值"), p("opts", "object", true, "{ format? }")), "string|null", "", ""),
                m("ui", "pickTime", "String api.ui.pickTime(String title, [String init], [Object opts])", "api.ui.pickTime(\"时间\")",
                        "24小时制时间选择器。", Arrays.asList(p("title", "string", false, "标题"), p("init", "string", true, "初始值"), p("opts", "object", true, "{ format? }")), "string|null", "", ""),
                m("ui", "pickDateTime", "String api.ui.pickDateTime(String title, [String init], [Object opts])", "api.ui.pickDateTime(\"日期时间\")",
                        "日期+时间组合选择器。", Arrays.asList(p("title", "string", false, "标题"), p("init", "string", true, "初始值"), p("opts", "object", true, "{ format? }")), "string|null", "", ""),
                m("ui", "pickColor", "String api.ui.pickColor(String title, [String initHex], [Object opts])", "api.ui.pickColor(\"颜色\", \"#2563EB\")",
                        "颜色选择器，返回 #RRGGBB 或 null。", Arrays.asList(p("title", "string", false, "标题"), p("initHex", "string", true, "初始色值"), p("opts", "object", true, "{ presets? }")), "string|null", "", ""),
                m("ui", "pickSlider", "Number api.ui.pickSlider(String title, [Object opts])", "api.ui.pickSlider(\"亮度\", { value: 50, min: 0, max: 100 })",
                        "滑块数值选择器，返回数字或 null。", Arrays.asList(p("title", "string", false, "标题"), p("opts", "object", true, "{ value?, min?, max?, step?, unit? }")), "number|null", "", ""),
                m("ui", "pickRating", "Number api.ui.pickRating(String title, [int init], [Object opts])", "api.ui.pickRating(\"评分\", 5)",
                        "星级评分选择器，返回整数或 null。", Arrays.asList(p("title", "string", false, "标题"), p("init", "number", true, "初始星级"), p("opts", "object", true, "{ max? }")), "number|null", "", ""),
                m("ui", "loading", "DialogSession api.ui.loading(String title, [String message], [Object opts])", "api.ui.loading(\"加载中\", \"请稍候...\")",
                        "非阻塞加载中弹窗，返回 DialogSession 句柄。", Arrays.asList(p("title", "string", false, "标题"), p("message", "string", true, "说明"), p("opts", "object", true, "{ excludeFromScreenshot? }")), "DialogSession", "", ""),
                m("ui", "withLoading", "any api.ui.withLoading(String title, [String message], Function fn, [Object opts])",
                        "api.ui.withLoading(\"正在加载…\", \"请稍候\", function(ld) { return work(); })",
                        "作用域加载弹窗：自动弹出层叠 loading、将 DialogSession 传给 fn(ld) 以便更新文案，并在 finally 中保证关闭（绝不残留加载弹窗），直接返回 fn 的返回值。",
                        Arrays.asList(p("title", "string", false, "标题"), p("message", "string", true, "副文案"), p("fn", "function(ld)", false, "耗时任务回调"), p("opts", "object", true, "窗口配置")),
                        "any (fn return value)", "支持任意耗时操作外包一层，避免界面假死。",
                        "var data = api.ui.withLoading(\"正在解析\", \"请求接口…\", function(ld) {\n  ld.setLoading(\"正在解析\", \"探测大小…\");\n  return fetchAll();\n});"),
                m("ui", "progress", "DialogSession api.ui.progress(String title, int max, [String message], [Object opts])", "api.ui.progress(\"下载中\", 100, \"准备中\")",
                        "非阻塞进度条弹窗，返回 DialogSession 句柄（可用 dlg.setProgress(val, msg) 更新）。",
                        Arrays.asList(p("title", "string", false, "标题"), p("max", "number", false, "最大值"), p("message", "string", true, "副文案"), p("opts", "object", true, "{ excludeFromScreenshot? }")), "DialogSession", "", ""),
                m("ui", "result", "void api.ui.result(String status, String title, [String message], [Object opts])", "api.ui.result(\"success\", \"已完成\", \"保存成功\")",
                        "展示状态结果卡（status: success | error | warn | info）。",
                        Arrays.asList(p("status", "string", false, "success|error|warn|info"), p("title", "string", false, "标题"), p("message", "string", true, "详情"), p("opts", "object", true, "配置")), "void", "", ""),
                m("ui", "text", "void api.ui.text(String title, String content, [Object opts])", "api.ui.text(\"输出\", content)",
                        "等宽可复制长文本预览弹窗。", Arrays.asList(p("title", "string", false, "标题"), p("content", "string", false, "文本"), p("opts", "object", true, "配置")), "void", "", ""),
                m("ui", "image", "boolean api.ui.image(String path, [String title], [String message], [Object opts])", "api.ui.image(path, \"预览\")",
                        "本地图片预览确认弹窗，点确认返回 true。",
                        Arrays.asList(p("path", "string", false, "图片路径"), p("title", "string", true, "标题"), p("message", "string", true, "说明"), p("opts", "object", true, "配置")), "boolean", "", "")
        )));

        // 3. app
        list.add(new ModuleDoc("app", "App Control & HyperOS Power Policy", "AppApi",
                "应用启动、分享、前台识别、脚本链式调用与 HyperOS 省电策略/解冻/保活管理。", Arrays.asList(
                m("app", "start", "boolean api.app.start(String packageName)", "api.app.start(\"com.eg.android.AlipayGphone\")",
                        "启动指定包名应用的主入口 Activity。", Collections.singletonList(p("packageName", "string", false, "应用包名")), "boolean", "", ""),
                m("app", "startActivity", "boolean api.app.startActivity(String action, String pkg, String cls)", "api.app.startActivity(\"\", pkg, cls)",
                        "按 Action / Package / ClassName 启动指定 Activity。",
                        Arrays.asList(p("action", "string", false, "Intent Action"), p("pkg", "string", false, "包名"), p("cls", "string", false, "类名")), "boolean", "", ""),
                m("app", "openUrl", "boolean api.app.openUrl(String url)", "api.app.openUrl(\"https://...\")",
                        "用系统默认应用打开 URL 或 DeepLink Scheme。", Collections.singletonList(p("url", "string", false, "链接或 Scheme")), "boolean", "", ""),
                m("app", "queryActivities", "Array api.app.queryActivities(Object opts)", "api.app.queryActivities({ action: \"android.intent.action.VIEW\", data: \"https://example.com/a.mp4\", type: \"video/mp4\" })",
                        "按 Intent 条件查询已安装的可响应 Activity，返回 `[{ packageName, className, label }]`。",
                        Collections.singletonList(p("opts", "object", false, "{ action?, data?, type?, category? }")),
                        "Array<{ packageName, className, label }>", "无需反射 PackageManager。", ""),
                m("app", "startIntent", "boolean api.app.startIntent(Object opts)", "api.app.startIntent({ action: \"android.intent.action.VIEW\", data: url, type: \"video/*\", chooserTitle: \"选择下载器\" })",
                        "构造并启动自定义 Android Intent，支持显式组件、data/MIME、extras 与系统选择器（chooserTitle）。",
                        Collections.singletonList(p("opts", "object", false, "{ action?, data?, type?, packageName?, className?, extras?: object, chooserTitle?: string, flags?: number }")),
                        "boolean", "自动附加 FLAG_ACTIVITY_NEW_TASK 并等待 @keepAlive。", ""),
                m("app", "openSettings", "void api.app.openSettings(String page)", "api.app.openSettings(\"wifi\")",
                        "打开系统设置页（wifi/bluetooth/display/sound/battery/app/dev/locale）。",
                        Collections.singletonList(p("page", "string", false, "设置子页名")), "void", "", ""),
                m("app", "openInfo", "void api.app.openInfo(String packageName)", "api.app.openInfo(pkg)",
                        "打开指定应用的系统应用详情页。", Collections.singletonList(p("packageName", "string", false, "包名")), "void", "", ""),
                m("app", "openCamera", "void api.app.openCamera()", "api.app.openCamera()", "启动相机。", Collections.emptyList(), "void", "", ""),
                m("app", "dial", "void api.app.dial(String number)", "api.app.dial(\"10086\")", "打开拨号盘并填入号码。",
                        Collections.singletonList(p("number", "string", false, "电话号码")), "void", "", ""),
                m("app", "shareText", "boolean api.app.shareText(String pkg, String cls, String text)", "api.app.shareText(pkg, \"\", text)",
                        "向目标应用分享纯文本。", Arrays.asList(p("pkg", "string", false, "目标包名"), p("cls", "string", false, "目标类名（可空）"), p("text", "string", false, "文本")), "boolean", "", ""),
                m("app", "shareImage", "boolean api.app.shareImage(String pkg, String cls, String filePath)", "api.app.shareImage(pkg, \"\", imgPath)",
                        "通过 FileProvider 向目标应用分享本地图片。",
                        Arrays.asList(p("pkg", "string", false, "目标包名"), p("cls", "string", false, "目标类名（可空）"), p("filePath", "string", false, "图片绝对路径")), "boolean", "", ""),
                m("app", "forceStop", "void api.app.forceStop(String packageName)", "api.app.forceStop(pkg)",
                        "Root 强行停止目标应用。", Collections.singletonList(p("packageName", "string", false, "包名")), "void", "", ""),
                m("app", "killBackground", "void api.app.killBackground()", "api.app.killBackground()", "清理后台可回收进程。", Collections.emptyList(), "void", "", ""),
                m("app", "foreground", "String api.app.foreground()", "api.app.foreground()", "获取当前前台 Activity 原始信息。", Collections.emptyList(), "string", "", ""),
                m("app", "current", "String api.app.current()", "api.app.current()", "获取当前前台应用包名。", Collections.emptyList(), "string", "", ""),
                m("app", "copyActivity", "String api.app.copyActivity()", "api.app.copyActivity()", "复制当前前台包名到剪贴板并返回。", Collections.emptyList(), "string", "", ""),
                m("app", "last", "void api.app.last()", "api.app.last()", "切换回上一个最近应用。", Collections.emptyList(), "void", "", ""),
                m("app", "installed", "boolean api.app.installed(String packageName)", "api.app.installed(pkg)", "判断应用是否已安装。",
                        Collections.singletonList(p("packageName", "string", false, "包名")), "boolean", "", ""),
                m("app", "name", "String api.app.name(String packageName)", "api.app.name(pkg)", "获取应用显示名称。",
                        Collections.singletonList(p("packageName", "string", false, "包名")), "string", "", ""),
                m("app", "list", "Array api.app.list()", "api.app.list()", "返回所有可启动应用数组 `[{ name, packageName }]`。", Collections.emptyList(), "Array<{name,packageName}>", "", ""),
                m("app", "pick", "String api.app.pick()", "api.app.pick()", "弹出可搜索的应用选择列表，返回选中包名（取消返回空串）。", Collections.emptyList(), "string", "", ""),
                m("app", "runScript", "boolean api.app.runScript(String nameOrId)", "api.app.runScript(\"shortcutx_...\")",
                        "按名称或 ID 同步调用另一个非模块脚本；若需复用代码请使用 `@module` + `require()`。",
                        Collections.singletonList(p("nameOrId", "string", false, "脚本 ID 或名称")), "boolean", "不允许用于 @module 脚本。", ""),
                m("app", "getPowerPolicy", "Object api.app.getPowerPolicy(String pkg)", "api.app.getPowerPolicy(pkg)",
                        "查询应用当前 HyperOS 省电策略与冻结状态。", Collections.singletonList(p("pkg", "string", false, "包名")), "object", "", ""),
                m("app", "setPowerPolicy", "boolean api.app.setPowerPolicy(String pkg, String policy, [int delayMin])", "api.app.setPowerPolicy(pkg, \"noRestrict\")",
                        "设置应用 HyperOS 省电策略（noRestrict / miuiAuto / restrictBg / noBg）。",
                        Arrays.asList(p("pkg", "string", false, "包名"), p("policy", "string", false, "策略名"), p("delayMin", "number", true, "restrictBg 分钟数")), "boolean", "", ""),
                m("app", "isNoRestrict", "boolean api.app.isNoRestrict(String pkg)", "api.app.isNoRestrict(pkg)", "判断应用是否处于无限制状态。",
                        Collections.singletonList(p("pkg", "string", false, "包名")), "boolean", "", ""),
                m("app", "setNoRestrict", "boolean api.app.setNoRestrict(String pkg, boolean noRestrict)", "api.app.setNoRestrict(pkg, true)",
                        "快捷开关应用无限制后台策略。", Arrays.asList(p("pkg", "string", false, "包名"), p("noRestrict", "boolean", false, "是否无限制")), "boolean", "", ""),
                m("app", "noRestrictList", "String[] api.app.noRestrictList()", "api.app.noRestrictList()", "返回所有无限制应用包名数组。", Collections.emptyList(), "string[]", "", ""),
                m("app", "acquireKeepAlive", "Object api.app.acquireKeepAlive(String pkg)", "api.app.acquireKeepAlive(pkg)",
                        "手动临时开启无限制并解冻（支持引用计数；推荐直接在脚本头部写 `// @keepAlive pkg1, pkg2` 由框架托管）。",
                        Collections.singletonList(p("pkg", "string", false, "包名")), "object|null", "脚本结束/停止时自动精确恢复原状。", ""),
                m("app", "restoreKeepAlive", "boolean api.app.restoreKeepAlive(Object snapshotOrPkg)", "api.app.restoreKeepAlive(pkg)",
                        "提前恢复临时保活租约。", Collections.singletonList(p("snapshotOrPkg", "object|string", false, "快照对象或包名")), "boolean", "", ""),
                m("app", "thaw", "boolean api.app.thaw(String pkg)", "api.app.thaw(pkg)",
                        "立即解冻被 HyperOS Greezer / cgroup.freeze 冻结的目标应用。",
                        Collections.singletonList(p("pkg", "string", false, "包名")), "boolean", "", "")
        )));

        // 4. screen
        list.add(new ModuleDoc("screen", "Screen Capture, Input & Image", "ScreenApi",
                "截屏（自动避让 excludeFromScreenshot 弹窗）、屏幕几何状态、点击/滑动/按键注入与图片缩放裁剪。", Arrays.asList(
                m("screen", "capture", "String api.screen.capture()", "api.screen.capture()", "截取全屏保存到缓存 PNG 并返回绝对路径。", Collections.emptyList(), "string|null", "", ""),
                m("screen", "captureRegion", "String api.screen.captureRegion(int x, int y, int w, int h)", "api.screen.captureRegion(0, 0, 500, 500)", "截取指定矩形区域并返回 PNG 路径。",
                        Arrays.asList(p("x", "number", false, "左上 X"), p("y", "number", false, "左上 Y"), p("w", "number", false, "宽"), p("h", "number", false, "高")), "string|null", "", ""),
                m("screen", "captureToGallery", "String api.screen.captureToGallery()", "api.screen.captureToGallery()", "截屏并保存到 /sdcard/Pictures/ShortcutX 且通知相册刷新。", Collections.emptyList(), "string", "", ""),
                m("screen", "size", "Object api.screen.size()", "api.screen.size()", "返回屏幕分辨率 `{ width, height }`。", Collections.emptyList(), "{ width, height }", "", ""),
                m("screen", "orientation", "String api.screen.orientation()", "api.screen.orientation()", "返回 \"portrait\" 或 \"landscape\"。", Collections.emptyList(), "string", "", ""),
                m("screen", "isOn", "boolean api.screen.isOn()", "api.screen.isOn()", "屏幕是否点亮。", Collections.emptyList(), "boolean", "", ""),
                m("screen", "isLocked", "boolean api.screen.isLocked()", "api.screen.isLocked()", "是否处于锁屏状态。", Collections.emptyList(), "boolean", "", ""),
                m("screen", "wake", "void api.screen.wake()", "api.screen.wake()", "唤醒屏幕。", Collections.emptyList(), "void", "", ""),
                m("screen", "lock", "void api.screen.lock()", "api.screen.lock()", "锁屏。", Collections.emptyList(), "void", "", ""),
                m("screen", "tap", "void api.screen.tap(int x, int y)", "api.screen.tap(500, 1000)", "模拟点击坐标。",
                        Arrays.asList(p("x", "number", false, "X"), p("y", "number", false, "Y")), "void", "", ""),
                m("screen", "swipe", "void api.screen.swipe(int x1, int y1, int x2, int y2, int durationMs)", "api.screen.swipe(500, 1500, 500, 500, 300)", "模拟滑动。",
                        Arrays.asList(p("x1", "number", false, "起点 X"), p("y1", "number", false, "起点 Y"), p("x2", "number", false, "终点 X"), p("y2", "number", false, "终点 Y"), p("durationMs", "number", false, "时长 ms")), "void", "", ""),
                m("screen", "key", "void api.screen.key(int keyCode)", "api.screen.key(4)", "模拟 Android KeyEvent。", Collections.singletonList(p("keyCode", "number", false, "键码")), "void", "", ""),
                m("screen", "inputText", "void api.screen.inputText(String text)", "api.screen.inputText(\"hello\")", "向当前焦点输入 ASCII 文本。", Collections.singletonList(p("text", "string", false, "文本")), "void", "", ""),
                m("screen", "home", "void api.screen.home()", "api.screen.home()", "按 Home 键。", Collections.emptyList(), "void", "", ""),
                m("screen", "back", "void api.screen.back()", "api.screen.back()", "按返回键。", Collections.emptyList(), "void", "", ""),
                m("screen", "recents", "void api.screen.recents()", "api.screen.recents()", "打开最近任务。", Collections.emptyList(), "void", "", ""),
                m("screen", "splitScreen", "void api.screen.splitScreen()", "api.screen.splitScreen()", "触发分屏。", Collections.emptyList(), "void", "", ""),
                m("screen", "expandNotifications", "void api.screen.expandNotifications()", "api.screen.expandNotifications()", "展开通知栏。", Collections.emptyList(), "void", "", ""),
                m("screen", "expandQuickSettings", "void api.screen.expandQuickSettings()", "api.screen.expandQuickSettings()", "展开控制中心。", Collections.emptyList(), "void", "", ""),
                m("screen", "imageSize", "Object api.screen.imageSize(String filePath)", "api.screen.imageSize(path)", "读取图片尺寸 `{ width, height }`。",
                        Collections.singletonList(p("filePath", "string", false, "图片路径")), "{ width, height }", "", ""),
                m("screen", "resizeImage", "String api.screen.resizeImage(String filePath, int maxWidth)", "api.screen.resizeImage(path, 1280)", "按最大宽度等比缩放并输出为同目录 `_resized.png`（不覆盖原图）。",
                        Arrays.asList(p("filePath", "string", false, "图片路径"), p("maxWidth", "number", false, "最大宽度 px")), "string", "", ""),
                m("screen", "cropCenter", "String api.screen.cropCenter(String filePath, double wr, double hr)", "api.screen.cropCenter(path, 0.8, 0.8)", "中心裁剪并输出为 `_center.png`（不覆盖原图）。",
                        Arrays.asList(p("filePath", "string", false, "图片路径"), p("wr", "number", false, "宽比例 0.05..1"), p("hr", "number", false, "高比例 0.05..1")), "string", "", ""),
                m("screen", "imageToBase64", "String api.screen.imageToBase64(String filePath)", "api.screen.imageToBase64(path)", "读取图片为无换行 Base64 字符串。",
                        Collections.singletonList(p("filePath", "string", false, "图片路径")), "string", "", "")
        )));

        // 5. ai
        list.add(new ModuleDoc("ai", "Multimodal LLM", "AiApi",
                "调用用户在设置中配置的 OpenAI 兼容文本/多模态大模型，自动保护 API Key 不暴露给脚本，支持停止中断。", Arrays.asList(
                m("ai", "chat", "String api.ai.chat(String prompt, [String imagePath])", "api.ai.chat(\"请总结\", imgPath)",
                        "发送文本（或图文多模态）对话请求并返回模型回复文本；失败时返回以 `【AI错误】` 开头的错误说明。",
                        Arrays.asList(p("prompt", "string", false, "用户提示词"), p("imagePath", "string", true, "可选本地图片路径")),
                        "string", "支持视觉模型；超时时间在设置页配置。", "var ans = api.ai.chat(\"识别截图里的金额\", shot);")
        )));

        // 6. store
        list.add(new ModuleDoc("store", "Per-Script Isolated KV Store", "StoreApi",
                "按脚本隔离的持久化键值存储，保存在 `files/<scriptId>/prefs.xml`。", Arrays.asList(
                m("store", "get", "String api.store.get(String key, [String defaultValue])", "api.store.get(\"key\", \"\")", "读取键值。",
                        Arrays.asList(p("key", "string", false, "键名"), p("defaultValue", "string", true, "默认值")), "string", "", ""),
                m("store", "set", "void api.store.set(String key, String value)", "api.store.set(\"key\", \"val\")", "写入字符串键值（传入 null 等价于删除）。",
                        Arrays.asList(p("key", "string", false, "键名"), p("value", "string", false, "值")), "void", "", ""),
                m("store", "remove", "void api.store.remove(String key)", "api.store.remove(\"key\")", "删除指定键。",
                        Collections.singletonList(p("key", "string", false, "键名")), "void", "", ""),
                m("store", "clear", "void api.store.clear()", "api.store.clear()", "清空当前脚本的全部 KV 数据。", Collections.emptyList(), "void", "", ""),
                m("store", "keys", "String[] api.store.keys()", "api.store.keys()", "返回全部已存储键名数组。", Collections.emptyList(), "string[]", "", "")
        )));

        // 7. fs
        list.add(new ModuleDoc("fs", "Local File System", "FsApi",
                "本地文件与目录操作（内置 16MB 文本读取上限与 Root 读取回退）。", Arrays.asList(
                m("fs", "read", "String api.fs.read(String path)", "api.fs.read(\"/sdcard/a.txt\")", "读取 UTF-8 文本文件内容（单次上限 16MB）。",
                        Collections.singletonList(p("path", "string", false, "文件绝对路径")), "string", "", ""),
                m("fs", "write", "boolean api.fs.write(String path, String content)", "api.fs.write(path, text)", "覆写 UTF-8 文本文件（自动创建父目录）。",
                        Arrays.asList(p("path", "string", false, "路径"), p("content", "string", false, "内容")), "boolean", "", ""),
                m("fs", "mkdirs", "boolean api.fs.mkdirs(String path)", "api.fs.mkdirs(\"/sdcard/Download/sub\")", "递归创建目录。",
                        Collections.singletonList(p("path", "string", false, "目录路径")), "boolean", "", ""),
                m("fs", "rename", "boolean api.fs.rename(String fromPath, String toPath)", "api.fs.rename(src, dst)", "重命名或移动文件。",
                        Arrays.asList(p("fromPath", "string", false, "源路径"), p("toPath", "string", false, "目标路径")), "boolean", "", ""),
                m("fs", "delete", "boolean api.fs.delete(String path)", "api.fs.delete(path)", "删除文件或空目录。",
                        Collections.singletonList(p("path", "string", false, "路径")), "boolean", "", ""),
                m("fs", "exists", "boolean api.fs.exists(String path)", "api.fs.exists(path)", "检查路径是否存在。",
                        Collections.singletonList(p("path", "string", false, "路径")), "boolean", "", ""),
                m("fs", "size", "long api.fs.size(String path)", "api.fs.size(path)", "返回文件字节大小（不存在返回 -1）。",
                        Collections.singletonList(p("path", "string", false, "路径")), "number", "", ""),
                m("fs", "list", "String[] api.fs.list(String path)", "api.fs.list(\"/sdcard/Download\")", "列出目录下所有文件名。",
                        Collections.singletonList(p("path", "string", false, "目录路径")), "string[]", "", ""),
                m("fs", "isDir", "boolean api.fs.isDir(String path)", "api.fs.isDir(\"/sdcard/Download\")", "判断路径是否存在且为目录。",
                        Collections.singletonList(p("path", "string", false, "路径")), "boolean", "", ""),
                m("fs", "stat", "Object api.fs.stat(String path)", "api.fs.stat(path)", "读取路径元信息 `{ exists, isDir, isFile, size, lastModified, name, parent }`。",
                        Collections.singletonList(p("path", "string", false, "路径")), "{ exists, isDir, isFile, size, lastModified, name, parent }", "", ""),
                m("fs", "listDirs", "String[] api.fs.listDirs(String path)", "api.fs.listDirs(\"/sdcard/Download\")", "列出目录下所有非隐藏子文件夹名称（按名称排序，零 Shell 开销）。",
                        Collections.singletonList(p("path", "string", false, "目录路径")), "string[]", "", ""),
                m("fs", "listEntries", "Array api.fs.listEntries(String path)", "api.fs.listEntries(\"/sdcard/Download\")", "列出目录下详细条目 `[{ name, path, isDir, size, lastModified }]`（目录在前）。",
                        Collections.singletonList(p("path", "string", false, "目录路径")), "Array<{ name, path, isDir, size, lastModified }>", "", ""),
                m("fs", "uniquePath", "String api.fs.uniquePath(String dir, String fileName)", "api.fs.uniquePath(\"/sdcard/Download\", \"video.mp4\")", "在指定目录中生成不重名的目标文件路径（存在时自动追加 `_2`、`_3`...）。",
                        Arrays.asList(p("dir", "string", false, "目录路径"), p("fileName", "string", false, "文件名")), "string", "", ""),
                m("fs", "scanMedia", "boolean api.fs.scanMedia(String path)", "api.fs.scanMedia(filePath)", "通知 Android 媒体库扫描指定文件，使其立即出现在相册中。",
                        Collections.singletonList(p("path", "string", false, "文件绝对路径")), "boolean", "", "")
        )));

        // 8. clipboard
        list.add(new ModuleDoc("clipboard", "System Clipboard", "ClipboardApi",
                "系统剪贴板文本、图片与 HTML 读写。", Arrays.asList(
                m("clipboard", "get", "String api.clipboard.get()", "api.clipboard.get()", "读取当前剪贴板纯文本。", Collections.emptyList(), "string", "", ""),
                m("clipboard", "set", "void api.clipboard.set(String text)", "api.clipboard.set(text)", "写入纯文本到剪贴板。",
                        Collections.singletonList(p("text", "string", false, "文本")), "void", "", ""),
                m("clipboard", "setImage", "boolean api.clipboard.setImage(String filePath)", "api.clipboard.setImage(imgPath)", "将本地图片写入剪贴板（通过 FileProvider）。",
                        Collections.singletonList(p("filePath", "string", false, "图片绝对路径")), "boolean", "", ""),
                m("clipboard", "setHtml", "void api.clipboard.setHtml(String label, String html, String plainText)", "api.clipboard.setHtml(\"SX\", \"<b>hi</b>\", \"hi\")", "写入 HTML 富文本到剪贴板。",
                        Arrays.asList(p("label", "string", false, "标签"), p("html", "string", false, "HTML"), p("plainText", "string", false, "纯文本回退")), "void", "", "")
        )));

        // 9. device
        list.add(new ModuleDoc("device", "Hardware, Toggles & SettingsProvider", "DeviceApi",
                "电池、内存、存储、传感器、手电筒、屏幕亮度/刷新率、网络开关、震动、通知、闹钟与 SettingsProvider。", Arrays.asList(
                m("device", "battery", "Object api.device.battery()", "api.device.battery()", "返回 `{ level, charging, temperature }`。", Collections.emptyList(), "{ level, charging, temperature }", "", ""),
                m("device", "isCharging", "boolean api.device.isCharging()", "api.device.isCharging()", "是否正在充电。", Collections.emptyList(), "boolean", "", ""),
                m("device", "memory", "Object api.device.memory()", "api.device.memory()", "返回 `{ availMB, totalMB, lowMemory }`。", Collections.emptyList(), "{ availMB, totalMB, lowMemory }", "", ""),
                m("device", "freeStorageMB", "long api.device.freeStorageMB()", "api.device.freeStorageMB()", "返回 /data 可用存储空间（MB）。", Collections.emptyList(), "number", "", ""),
                m("device", "lightSensor", "float api.device.lightSensor()", "api.device.lightSensor()", "读取环境光传感器亮度（lux）。", Collections.emptyList(), "number", "", ""),
                m("device", "torch", "boolean api.device.torch(boolean on)", "api.device.torch(true)", "控制后置闪光灯开关。", Collections.singletonList(p("on", "boolean", false, "开关")), "boolean", "", ""),
                m("device", "toggleTorch", "boolean api.device.toggleTorch()", "api.device.toggleTorch()", "翻转手电筒状态。", Collections.emptyList(), "boolean", "", ""),
                m("device", "brightness", "int api.device.brightness()", "api.device.brightness()", "获取当前屏幕亮度（1..255）。", Collections.emptyList(), "number", "", ""),
                m("device", "setBrightness", "void api.device.setBrightness(int level)", "api.device.setBrightness(128)", "设置手动屏幕亮度（1..255）。", Collections.singletonList(p("level", "number", false, "亮度值")), "void", "", ""),
                m("device", "refreshRate", "float api.device.refreshRate()", "api.device.refreshRate()", "读取当前屏幕刷新率（Hz）。", Collections.emptyList(), "number", "", ""),
                m("device", "setRefreshRate", "void api.device.setRefreshRate(int hz)", "api.device.setRefreshRate(120)", "设置目标屏幕刷新率。", Collections.singletonList(p("hz", "number", false, "刷新率")), "void", "", ""),
                m("device", "screenTimeout", "int api.device.screenTimeout()", "api.device.screenTimeout()", "获取自动息屏时长（ms）。", Collections.emptyList(), "number", "", ""),
                m("device", "setScreenTimeout", "void api.device.setScreenTimeout(int ms)", "api.device.setScreenTimeout(60000)", "设置自动息屏时长（>=15000ms）。", Collections.singletonList(p("ms", "number", false, "毫秒")), "void", "", ""),
                m("device", "setRotationLock", "void api.device.setRotationLock(boolean locked)", "api.device.setRotationLock(true)", "锁定/解锁自动旋转。", Collections.singletonList(p("locked", "boolean", false, "是否锁定")), "void", "", ""),
                m("device", "setDarkMode", "void api.device.setDarkMode(boolean on)", "api.device.setDarkMode(true)", "切换系统深色模式。", Collections.singletonList(p("on", "boolean", false, "是否开启")), "void", "", ""),
                m("device", "setWifi", "void api.device.setWifi(boolean on)", "api.device.setWifi(true)", "开关 Wi-Fi。", Collections.singletonList(p("on", "boolean", false, "开关")), "void", "", ""),
                m("device", "isWifiOn", "boolean api.device.isWifiOn()", "api.device.isWifiOn()", "Wi-Fi 是否开启。", Collections.emptyList(), "boolean", "", ""),
                m("device", "setData", "void api.device.setData(boolean on)", "api.device.setData(true)", "开关移动数据。", Collections.singletonList(p("on", "boolean", false, "开关")), "void", "", ""),
                m("device", "setBluetooth", "void api.device.setBluetooth(boolean on)", "api.device.setBluetooth(true)", "开关蓝牙。", Collections.singletonList(p("on", "boolean", false, "开关")), "void", "", ""),
                m("device", "isBluetoothOn", "boolean api.device.isBluetoothOn()", "api.device.isBluetoothOn()", "蓝牙是否开启。", Collections.emptyList(), "boolean", "", ""),
                m("device", "bluetoothDevices", "String api.device.bluetoothDevices()", "api.device.bluetoothDevices()", "查看已连接蓝牙设备摘要。", Collections.emptyList(), "string", "", ""),
                m("device", "setAirplaneMode", "void api.device.setAirplaneMode(boolean on)", "api.device.setAirplaneMode(false)", "开关飞行模式。", Collections.singletonList(p("on", "boolean", false, "开关")), "void", "", ""),
                m("device", "isAirplaneMode", "boolean api.device.isAirplaneMode()", "api.device.isAirplaneMode()", "飞行模式是否开启。", Collections.emptyList(), "boolean", "", ""),
                m("device", "setDnd", "void api.device.setDnd(boolean on)", "api.device.setDnd(true)", "开关勿扰模式。", Collections.singletonList(p("on", "boolean", false, "开关")), "void", "", ""),
                m("device", "vibrate", "void api.device.vibrate(long ms)", "api.device.vibrate(60)", "单次震动反馈。", Collections.singletonList(p("ms", "number", false, "毫秒")), "void", "", ""),
                m("device", "vibratePattern", "void api.device.vibratePattern(Array msArray)", "api.device.vibratePattern([0, 80, 60, 80])", "按波形数组震动。", Collections.singletonList(p("msArray", "number[]", false, "等待/震动交替毫秒数组")), "void", "", ""),
                m("device", "notify", "void api.device.notify(String title, String text)", "api.device.notify(\"标题\", \"内容\")", "发送系统通知。",
                        Arrays.asList(p("title", "string", false, "标题"), p("text", "string", false, "正文")), "void", "", ""),
                m("device", "notifications", "String api.device.notifications()", "api.device.notifications()", "读取当前状态栏通知摘要。", Collections.emptyList(), "string", "", ""),
                m("device", "cancelNotifications", "void api.device.cancelNotifications()", "api.device.cancelNotifications()", "清除 ShortcutX 发出的全部脚本通知。", Collections.emptyList(), "void", "", ""),
                m("device", "setAlarm", "void api.device.setAlarm(int hour, int minute, String label)", "api.device.setAlarm(7, 30, \"起床\")", "创建闹钟。",
                        Arrays.asList(p("hour", "number", false, "小时"), p("minute", "number", false, "分钟"), p("label", "string", false, "标签")), "void", "", ""),
                m("device", "startTimer", "void api.device.startTimer(int seconds, String label)", "api.device.startTimer(300, \"泡茶\")", "启动倒计时。",
                        Arrays.asList(p("seconds", "number", false, "秒数"), p("label", "string", false, "标签")), "void", "", ""),
                m("device", "getSetting", "String api.device.getSetting(String namespace, String key)", "api.device.getSetting(\"system\", \"screen_brightness\")", "读取 system/secure/global 设置值。",
                        Arrays.asList(p("namespace", "string", false, "system|secure|global"), p("key", "string", false, "设置键名")), "string|null", "", ""),
                m("device", "putSetting", "boolean api.device.putSetting(String namespace, String key, String value)", "api.device.putSetting(\"system\", \"key\", \"val\")", "写入 system/secure/global 设置值（失败自动 Root 回退）。",
                        Arrays.asList(p("namespace", "string", false, "system|secure|global"), p("key", "string", false, "键名"), p("value", "string|null", false, "值（null 删除）")), "boolean", "", ""),
                m("device", "reboot", "void api.device.reboot()", "api.device.reboot()", "重启设备。", Collections.emptyList(), "void", "", ""),
                m("device", "softReboot", "void api.device.softReboot()", "api.device.softReboot()", "软重启 system_server。", Collections.emptyList(), "void", "", "")
        )));

        // 10. media
        list.add(new ModuleDoc("media", "Media, Volume & TTS", "MediaApi",
                "媒体切歌、音量/铃声控制、耳机检测、TTS 语音播报与音频播放。", Arrays.asList(
                m("media", "playPause", "void api.media.playPause()", "api.media.playPause()", "切换媒体播放/暂停。", Collections.emptyList(), "void", "", ""),
                m("media", "next", "void api.media.next()", "api.media.next()", "下一曲。", Collections.emptyList(), "void", "", ""),
                m("media", "prev", "void api.media.prev()", "api.media.prev()", "上一曲。", Collections.emptyList(), "void", "", ""),
                m("media", "isPlaying", "boolean api.media.isPlaying()", "api.media.isPlaying()", "当前是否有音乐正在播放。", Collections.emptyList(), "boolean", "", ""),
                m("media", "volume", "int api.media.volume(String stream)", "api.media.volume(\"music\")", "获取指定音频流音量（music/ring/alarm/call/notification）。",
                        Collections.singletonList(p("stream", "string", false, "流类型")), "number", "", ""),
                m("media", "setVolume", "void api.media.setVolume(String stream, int level)", "api.media.setVolume(\"music\", 8)", "设置音量。",
                        Arrays.asList(p("stream", "string", false, "流类型"), p("level", "number", false, "音量级")), "void", "", ""),
                m("media", "isMuted", "boolean api.media.isMuted()", "api.media.isMuted()", "是否处于静音或震动模式。", Collections.emptyList(), "boolean", "", ""),
                m("media", "setRingerMode", "void api.media.setRingerMode(String mode)", "api.media.setRingerMode(\"vibrate\")", "设置响铃模式（normal/vibrate/silent）。",
                        Collections.singletonList(p("mode", "string", false, "模式")), "void", "", ""),
                m("media", "isHeadsetConnected", "boolean api.media.isHeadsetConnected()", "api.media.isHeadsetConnected()", "检测是否连接有线/蓝牙/USB 耳机。", Collections.emptyList(), "boolean", "", ""),
                m("media", "speak", "void api.media.speak(String text)", "api.media.speak(\"记账完成\")", "中文 TTS 语音播报。",
                        Collections.singletonList(p("text", "string", false, "播报文本")), "void", "", ""),
                m("media", "beep", "void api.media.beep()", "api.media.beep()", "播放短提示音。", Collections.emptyList(), "void", "", ""),
                m("media", "playAudio", "void api.media.playAudio(String path)", "api.media.playAudio(path)", "播放本地音频文件。",
                        Collections.singletonList(p("path", "string", false, "音频文件路径")), "void", "", "")
        )));

        // 11. shell
        list.add(new ModuleDoc("shell", "Root Shell Execution", "ShellApi",
                "统一受控的 Root Shell 执行器（支持超时控制、结构化退出码、安全参数引用与脚本停止时强杀子进程）。", Arrays.asList(
                m("shell", "exec", "String api.shell.exec(String command, [long timeoutMs])", "api.shell.exec(\"id\")",
                        "在应用挂载命名空间执行 `su -c` 并返回输出（默认超时 30s）。",
                        Arrays.asList(p("command", "string", false, "Shell 命令"), p("timeoutMs", "number", true, "超时 ms，默认 30000")), "string", "", ""),
                m("shell", "execMaster", "String api.shell.execMaster(String command, [long timeoutMs])", "api.shell.execMaster(\"ls /data/data\")",
                        "在全局挂载命名空间执行 `su -mm -c` 并返回输出。",
                        Arrays.asList(p("command", "string", false, "Shell 命令"), p("timeoutMs", "number", true, "超时 ms，默认 30000")), "string", "", ""),
                m("shell", "run", "Object api.shell.run(String command, [boolean master], [long timeoutMs])", "api.shell.run(\"pidof com.mutangtech.qianji\", true, 5000)",
                        "结构化执行 Root 命令，返回 `{ ok, exitCode, output, timedOut, canceled, error }`。",
                        Arrays.asList(p("command", "string", false, "命令"), p("master", "boolean", true, "是否使用 -mm"), p("timeoutMs", "number", true, "超时 ms")),
                        "{ ok, exitCode, output, timedOut, canceled, error }", "替代在命令中拼接 `&& echo OK` 判断成功与否。", ""),
                m("shell", "quote", "String api.shell.quote(String s)", "api.shell.quote(path)",
                        "将任意字符串安全转义为 POSIX 单引号 Shell 参数，防止命令注入。",
                        Collections.singletonList(p("s", "string", false, "待转义字符串")), "string", "", "")
        )));

        // 12. frida
        list.add(new ModuleDoc("frida", "Bidirectional Frida Bridge", "FridaApi",
                "按脚本隔离的双向 Frida 注入与 RPC 通道（纯 Binder + 进程内 Unix Socket，支持 @userId 多开寻址、免重启热重载与反向回调）。", Arrays.asList(
                m("frida", "call", "Object api.frida.call(String target, String method, [Array args], [int timeoutMs])",
                        "api.frida.call(\"com.example.app\", \"ping\", [], 5000)",
                        "调用目标 App 内 `sx.export(method, fn)` 导出的函数；target 支持 `pkg`、`pkg:suffix`、`pkg@999`、`pkg:suffix@999`。",
                        Arrays.asList(p("target", "string", false, "目标包名/进程/用户"), p("method", "string", false, "导出方法名"),
                                p("args", "Array", true, "参数数组"), p("timeoutMs", "number", true, "超时 ms")),
                        "{ ok, result?, error?, transport?, elapsedMs? }", "", ""),
                m("frida", "on", "void api.frida.on(String action, Function handler)", "api.frida.on(\"bill_saved\", function(data) { })",
                        "在脚本顶层注册反向回调处理器（接收目标 App 的 `sx.call` / `sx.callSync` / `sx.emit`）；传 `\"*\"` 为通配符。",
                        Arrays.asList(p("action", "string", false, "动作名或 *"), p("handler", "function", false, "处理函数")), "void",
                        "建议在脚本顶层使用字面量 action 名注册，以便框架静态过滤无匹配事件。", ""),
                m("frida", "subscribe", "EventSubscription api.frida.subscribe(String target, [String actionFilter], [boolean exclusive])",
                        "api.frida.subscribe(pkg, \"evt\", true)",
                        "预先创建无竞态事件订阅句柄（返回对象含 `next(timeoutMs)` / `waitEvent(timeoutMs)` / `close()`），脚本结束时自动清理。",
                        Arrays.asList(p("target", "string", false, "目标包名"), p("actionFilter", "string", true, "动作过滤"), p("exclusive", "boolean", true, "独占消费不再触发 onFrida")),
                        "EventSubscription|null", "", ""),
                m("frida", "waitEvent", "Object api.frida.waitEvent(String target, [String action], [int timeoutMs])",
                        "api.frida.waitEvent(pkg, \"done\", 5000)",
                        "阻塞等待目标 App 发出下一条匹配的 `sx.emit` 事件。",
                        Arrays.asList(p("target", "string", false, "目标包名"), p("action", "string|number", true, "动作名或超时 ms"), p("timeoutMs", "number", true, "超时 ms")),
                        "{ pkg, process, userId, action, args, data }|null", "", ""),
                m("frida", "reload", "Object api.frida.reload(String target, [int timeoutMs])", "api.frida.reload(pkg, 5000)",
                        "免重启热重载目标 App 内当前脚本的 Frida 扩展代码。",
                        Arrays.asList(p("target", "string", false, "目标包名"), p("timeoutMs", "number", true, "超时 ms")), "{ ok, reloaded?, error? }", "", ""),
                m("frida", "status", "Object api.frida.status(String target)", "api.frida.status(pkg)",
                        "查询目标 App 的 Frida 注入与 Binder 绑定状态。", Collections.singletonList(p("target", "string", false, "目标包名")), "object", "", ""),
                m("frida", "list", "Object api.frida.list()", "api.frida.list()", "列出当前脚本配置的全部 Frida 扩展及其在线状态。", Collections.emptyList(), "object", "", ""),
                m("frida", "check", "Object api.frida.check()", "api.frida.check()", "检查本机 Gadget 资产与 Frida 运行环境。", Collections.emptyList(), "object", "", ""),
                m("frida", "setScript", "Object api.frida.setScript(String pkg, String jsCode)", "api.frida.setScript(pkg, code)", "保存当前脚本的 Frida 扩展代码。",
                        Arrays.asList(p("pkg", "string", false, "包名"), p("jsCode", "string", false, "扩展源码")), "object", "", ""),
                m("frida", "getScript", "Object api.frida.getScript(String pkg)", "api.frida.getScript(pkg)", "读取当前脚本的 Frida 扩展代码。",
                        Collections.singletonList(p("pkg", "string", false, "包名")), "object", "", ""),
                m("frida", "removeScript", "Object api.frida.removeScript(String pkg)", "api.frida.removeScript(pkg)", "删除当前脚本的 Frida 扩展。",
                        Collections.singletonList(p("pkg", "string", false, "包名")), "object", "", "")
        )));

        // 13. util
        list.add(new ModuleDoc("util", "Utilities, Crypto & Encoding", "UtilApi",
                "时间、UUID、随机数、摘要哈希、Base64/URL 编解码、正则与 JSON 美化。", Arrays.asList(
                m("util", "now", "long api.util.now()", "api.util.now()", "当前毫秒时间戳。", Collections.emptyList(), "number", "", ""),
                m("util", "dateTime", "String api.util.dateTime([String format])", "api.util.dateTime(\"yyyy-MM-dd HH:mm:ss\")", "格式化当前时间。",
                        Collections.singletonList(p("format", "string", true, "SimpleDateFormat 模式")), "string", "", ""),
                m("util", "uuid", "String api.util.uuid()", "api.util.uuid()", "生成随机 UUID v4。", Collections.emptyList(), "string", "", ""),
                m("util", "randomInt", "int api.util.randomInt(int min, int max)", "api.util.randomInt(1, 100)", "生成闭区间 [min, max] 随机整数。",
                        Arrays.asList(p("min", "number", false, "最小值"), p("max", "number", false, "最大值")), "number", "", ""),
                m("util", "hash", "String api.util.hash(String algorithm, String text)", "api.util.hash(\"SHA-256\", text)", "计算 MD5/SHA-1/SHA-256 等十六进制摘要。",
                        Arrays.asList(p("algorithm", "string", false, "算法名"), p("text", "string", false, "原文")), "string", "", ""),
                m("util", "base64Encode", "String api.util.base64Encode(String text)", "api.util.base64Encode(text)", "UTF-8 转 Base64。", Collections.singletonList(p("text", "string", false, "原文")), "string", "", ""),
                m("util", "base64Decode", "String api.util.base64Decode(String b64)", "api.util.base64Decode(b64)", "Base64 转 UTF-8。", Collections.singletonList(p("b64", "string", false, "Base64")), "string", "", ""),
                m("util", "urlEncode", "String api.util.urlEncode(String text)", "api.util.urlEncode(text)", "URL 编码。", Collections.singletonList(p("text", "string", false, "原文")), "string", "", ""),
                m("util", "urlDecode", "String api.util.urlDecode(String text)", "api.util.urlDecode(text)", "URL 解码。", Collections.singletonList(p("text", "string", false, "编码文本")), "string", "", ""),
                m("util", "regexMatch", "String api.util.regexMatch(String pattern, String text)", "api.util.regexMatch(\"\\\\d+\", text)", "返回首个正则匹配结果。",
                        Arrays.asList(p("pattern", "string", false, "正则"), p("text", "string", false, "目标文本")), "string", "", ""),
                m("util", "regexReplace", "String api.util.regexReplace(String pattern, String replacement, String text)", "api.util.regexReplace(\"\\\\s+\", \" \", text)", "正则全局替换。",
                        Arrays.asList(p("pattern", "string", false, "正则"), p("replacement", "string", false, "替换串"), p("text", "string", false, "目标文本")), "string", "", ""),
                m("util", "jsonPretty", "String api.util.jsonPretty(String jsonStr)", "api.util.jsonPretty(str)", "格式化缩进 JSON 字符串。",
                        Collections.singletonList(p("jsonStr", "string", false, "JSON 文本")), "string", "", ""),
                m("util", "formatBytes", "String api.util.formatBytes(long bytes)", "api.util.formatBytes(1048576)", "将字节数格式化为易读单位（B / KB / MB / GB）。",
                        Collections.singletonList(p("bytes", "number", false, "字节数")), "string", "", ""),
                m("util", "formatSpeed", "String api.util.formatSpeed(long bytesPerSec)", "api.util.formatSpeed(speedBps)", "将传输速率格式化为易读网速（如 `8.4 MB/s`）。",
                        Collections.singletonList(p("bytesPerSec", "number", false, "每秒字节数")), "string", "", ""),
                m("util", "sha256Base64", "String api.util.sha256Base64(String text)", "api.util.sha256Base64(secret)", "计算 UTF-8 字符串的原始 32 字节 SHA-256 摘要并输出为 Base64。",
                        Collections.singletonList(p("text", "string", false, "原文")), "string", "", ""),
                m("util", "randomBytesBase64", "String api.util.randomBytesBase64(int length)", "api.util.randomBytesBase64(12)", "使用 SecureRandom 生成指定长度随机字节并编码为 Base64（适合 AES IV/Nonce）。",
                        Collections.singletonList(p("length", "number", false, "字节数")), "string", "", ""),
                m("util", "aesGcmEncrypt", "String api.util.aesGcmEncrypt(String plaintext, String keyBase64, String ivBase64)", "api.util.aesGcmEncrypt(json, keyB64, ivB64)", "使用 AES/GCM/NoPadding (128-bit tag) 加密 UTF-8 文本，返回密文 Base64。",
                        Arrays.asList(p("plaintext", "string", false, "明文"), p("keyBase64", "string", false, "密钥 Base64"), p("ivBase64", "string", false, "IV Base64")), "string", "", ""),
                m("util", "aesCbcDecrypt", "String api.util.aesCbcDecrypt(String cipherBase64, String keyBase64, String ivBase64)", "api.util.aesCbcDecrypt(cipherB64, keyB64, ivB64)", "使用 AES/CBC/PKCS5Padding 解密 Base64 密文并返回 UTF-8 明文。",
                        Arrays.asList(p("cipherBase64", "string", false, "密文 Base64"), p("keyBase64", "string", false, "密钥 Base64"), p("ivBase64", "string", false, "IV Base64")), "string", "", "")
        )));

        return Collections.unmodifiableList(list);
    }

    /** Generates a complete JDK-style Markdown API reference (optionally filtered to a single module). */
    public static String renderMarkdownDoc(String moduleFilter) {
        String filter = moduleFilter == null ? "" : moduleFilter.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        if (filter.isEmpty() || "all".equals(filter) || "headers".equals(filter) || "modules".equals(filter)) {
            sb.append("# ShortcutX Script Runtime & API Reference (Android 15+ / Rhino ES6)\n\n");
            sb.append("## 1. 脚本头部元信息注释\n");
            sb.append("放置在脚本顶部连续的 `//` 注释块中（前 40 行内）：\n");
            sb.append("- `// @name <名称>` — 脚本或模块的显示名称\n");
            sb.append("- `// @description <简介>`（别名 `@desc`）— 功能说明\n");
            sb.append("- `// @module` — 将脚本声明为**可复用模块**。模块脚本**不可单独运行**，需通过 CommonJS `exports` / `module.exports` 导出功能，并由其他脚本使用 `require(\"模块ID\")` 按 ID 导入。\n");
            sb.append("- `// @reentrant`（别名 `@concurrent`、`@allowConcurrent`）— 声明该脚本**允许重入/并发多开**。默认同一脚本禁止并发重复运行；加上此注解后，同一脚本可同时启动多个互不干扰的实例（各自拥有独立弹窗与最近任务卡片）。\n");
            sb.append("- `// @keepAlive <pkg1, pkg2>`（别名 `@unfreeze`、`@noRestrict`）— 声明运行期间需要框架自动保活与解冻的目标应用包名列表；框架会在 `main(ctx)` / `settings(ctx)` 执行前自动开启无限制并解冻，在脚本正常结束、异常或被用户停止时精确恢复原状（支持多脚本引用计数，导入模块声明的 `@keepAlive` 也会自动生效）。\n\n");
            sb.append("## 2. 脚本入口与生命周期\n");
            sb.append("- `function main(ctx)` — 普通脚本**必填**入口；`ctx` 包含 `{ triggerAction, functionId, isScreenLocked, foregroundApp, sharedText, sharedMime, sharedFiles }`。\n");
            sb.append("- `function settings(ctx)` — 可选设置入口（在脚本菜单「脚本设置」中打开）。\n");
            sb.append("- `function onStop(ctx)` / `api.onStop(fn)` — 可选停止清理钩子；用户在通知栏点击「停止」或通过 MCP `stop_script` 停止脚本时触发（3 秒清理窗口）。\n");
            sb.append("- `require(moduleId)` — 按模块 ID 导入模块脚本（返回 `module.exports`，同一运行周期内自动缓存，安全处理循环依赖）。\n");
            sb.append("- 弹窗与后台恢复：`api.ui` 弹窗在系统「最近任务」可见；切到后台后点击正在运行的通知即可恢复界面；重复触发正在运行的脚本会提示用户正在运行。\n\n");
            if ("headers".equals(filter) || "modules".equals(filter)) {
                return sb.toString();
            }
        }

        for (ModuleDoc mod : MODULES) {
            if (!filter.isEmpty() && !"all".equals(filter) && !mod.id.equals(filter)) continue;
            String ns = "root".equals(mod.id) ? "api" : ("api." + mod.id);
            sb.append("## Namespace `").append(ns).append("` — ").append(mod.title)
                    .append(" (`").append(mod.className).append("`)\n");
            sb.append(mod.summary).append("\n\n");
            for (MethodDoc md : mod.methods) {
                sb.append("### `").append(md.signature).append("`\n");
                sb.append(md.summary).append("\n");
                if (!md.params.isEmpty()) {
                    sb.append("- **Parameters:**\n");
                    for (ParamDoc pd : md.params) {
                        sb.append("  - `").append(pd.name).append("` (`").append(pd.type).append("`")
                                .append(pd.optional ? ", optional" : "").append(") — ").append(pd.description).append("\n");
                    }
                }
                sb.append("- **Returns:** `").append(md.returns).append("`\n");
                if (!md.notes.isEmpty()) {
                    sb.append("- **Notes:** ").append(md.notes).append("\n");
                }
                if (!md.example.isEmpty()) {
                    sb.append("```js\n").append(md.example).append("\n```\n");
                }
                sb.append("\n");
            }
        }
        return sb.toString();
    }

    /** Generates editor autocomplete entries `[label, snippet, description]` directly from this registry. */
    public static List<String[]> buildEditorCompletions() {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"require", "var mod = require(\"\");", "导入 @module 模块脚本（返回 module.exports）"});
        rows.add(new String[]{"module.exports", "module.exports = { };", "在 @module 脚本中导出对象或函数"});
        rows.add(new String[]{"function onStop", "function onStop(ctx) {\n    \n}", "脚本被用户点击「停止」时触发的清理钩子"});
        rows.add(new String[]{"// @module", "// @module", "声明当前脚本为模块（不可单独运行，供 require 导入）"});
        rows.add(new String[]{"// @reentrant", "// @reentrant", "声明当前脚本允许并发重入（同一脚本可同时多开运行）"});
        rows.add(new String[]{"// @keepAlive", "// @keepAlive com.example.app", "声明运行期间框架自动解冻保活、结束后自动恢复的包名列表"});
        for (ModuleDoc mod : MODULES) {
            if (!"root".equals(mod.id)) {
                rows.add(new String[]{"api." + mod.id + ".", "api." + mod.id + ".", "【模块】" + mod.summary});
            }
            for (MethodDoc md : mod.methods) {
                rows.add(new String[]{md.fullName(), md.snippet, md.summary});
            }
        }
        return rows;
    }

    /** Compact cheatsheet for AI prompts (token-efficient). */
    public static String buildCompactAiDocs() {
        StringBuilder sb = new StringBuilder();
        sb.append("ShortcutX Rhino ES6 运行时：普通脚本需定义 function main(ctx){}；可选 function settings(ctx){}、function onStop(ctx){} / api.onStop(fn)。\n");
        sb.append("头部注解：// @name、// @description、// @module（声明为模块，不可单独运行，仅支持按模块 ID 用 require(moduleId) 导入）、// @keepAlive pkg1,pkg2（框架自动解冻保活并恢复）。\n");
        for (ModuleDoc mod : MODULES) {
            String ns = "root".equals(mod.id) ? "api" : ("api." + mod.id);
            sb.append("\n[").append(ns).append("] ").append(mod.summary).append('\n');
            for (MethodDoc md : mod.methods) {
                sb.append("  ").append(md.signature).append(" -> ").append(md.returns).append(" // ").append(md.summary).append('\n');
            }
        }
        return sb.toString();
    }

    /** Declarative {@code api.ui} component cheatsheet (authoritative specification). */
    public static String buildUiCheatsheet() {
        return "=== api.ui 声明式弹窗引擎规格速查 ===\n"
                + "1. WindowSpec（api.ui.open / show 顶层）:\n"
                + "   position: 'center'|'bottom'|'top'|'fullscreen' | width: 0..1(比例)或>1(dp)或'full' | maxHeight: 0.15..1(默认0.78)\n"
                + "   dim: 0..1(默认0.45) | radius: dp(默认22) | bgColor/bg | theme: 'auto'|'light'|'dark' | animation: 'scale'|'slide_up'|'slide_down'|'fade'|'none'\n"
                + "   cancelOnTouchOutside(默认true) | cancelOnBack(默认true) | cancelable(同时控两者) | interceptClose(默认false)\n"
                + "   excludeFromScreenshot(默认false: 截屏时自动透明穿透) | secure(默认false: FLAG_SECURE防录屏)\n"
                + "   注意：弹窗 Activity 在系统「最近任务」可见，切到后台后点击正在运行的通知即可恢复界面。\n"
                + "2. PageSpec:\n"
                + "   id | title | subtitle | showBreadcrumb(默认false) | padded(默认true) | hideHeader | preserveScroll\n"
                + "   header: { hidden, align:'start'|'center', showBack:'auto'|true|false, divider, actions:[ButtonSpec] }\n"
                + "   body: Component[]（自由嵌套混排） | footer: ButtonSpec[] 或 { layout:'row'|'column'|'end', divider, buttons:[ButtonSpec] }\n"
                + "3. Event 对象（dlg.waitEvent() / api.ui.show() 直接返回原生 JS 对象，关闭返回 null）:\n"
                + "   { type, id, value, source, pageId, depth, path, values }\n"
                + "   type: 'click' | 'change' | 'submit' | 'back' | 'close_request' | 'timeout'\n"
                + "4. 布局与展示组件：\n"
                + "   column, row, card, grid, tabs, collapsible, text, header, divider, banner, status, kv, tags, image, progress, spinner, countdown\n"
                + "5. 交互与表单控件：\n"
                + "   list(items/searchItems/deepSearch/autoPush), item, button, search(target), input, password, number, decimal, textarea, switch, slider, select, multi, date, time, datetime, color, rating\n"
                + "6. DialogSession 句柄方法：\n"
                + "   waitEvent(timeoutMs?) | render(page) | update(page) | patch(id, props) | push(page) | pop(n?) | popTo(pageIdOrDepth)\n"
                + "   getValues() | setValue(id, val) | getDepth() | getPageId() | getPath() | setTitle(title, subtitle?) | setProgress(cur, label?, max?) | setLoading(text, subtext?) | setExcludeFromScreenshot(bool) | toast(msg) | isOpen() | close()\n";
    }
}
