package com.shortcutx.ui;

import android.os.Bundle;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.rosemoe.sora.lang.EmptyLanguage;
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager;
import io.github.rosemoe.sora.lang.analysis.SimpleAnalyzeManager;
import io.github.rosemoe.sora.lang.completion.CompletionItem;
import io.github.rosemoe.sora.lang.completion.CompletionItemKind;
import io.github.rosemoe.sora.lang.completion.CompletionPublisher;
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem;
import io.github.rosemoe.sora.lang.styling.CodeBlock;
import io.github.rosemoe.sora.lang.styling.MappedSpans;
import io.github.rosemoe.sora.lang.styling.Styles;
import io.github.rosemoe.sora.lang.styling.TextStyle;
import io.github.rosemoe.sora.text.CharPosition;
import io.github.rosemoe.sora.text.ContentReference;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;

/**
 * Custom JavaScript language definition for Sora Editor with syntax highlighting
 * and full autocomplete for every ShortcutX `api.*` method, global, and header tag.
 */
public class JsEditorLanguage extends EmptyLanguage {

    private static final String[][] COMPLETION_ENTRIES = {
            // Feedback & UI
            {"api.toast", "api.toast(\"\")", "弹出 Toast 提示"},
            {"api.log", "api.log(\"\")", "写入运行日志"},
            {"api.notify", "api.notify(\"标题\", \"内容\")", "发送系统通知"},
            {"api.alert", "api.alert(\"标题\", \"内容\")", "弹出提示弹窗（免悬浮窗权限）"},
            {"api.choose", "api.choose(\"请选择\", [\"选项1\", \"选项2\"])", "弹出单级选择菜单返回索引"},
            {"api.menu", "api.menu(\"标题\", [{ title: \"明细\", type: \"form\", onConfirm: \"back\", fields: [{ key: \"name\", title: \"名称\", type: \"input\" }, { key: \"price\", title: \"价格\", type: \"decimal\" }] }], { confirmText: \"确认保存\", cancelText: \"取消\", confirmValue: \"submit\", confirmDisabled: false, confirmDisabledReason: \"\", showCancel: true, keepOpen: false, popToDepth: 1, navPath: [] })", "弹出无限级自定义列表弹窗；keepOpen:true 重调时默认退回根页并刷新，可用 popToDepth(1=根,2=第2层) 或 navPath:['子菜单标题'] 精准停留在指定层级"},
            {"api.menuEx", "api.menuEx(\"标题\", [{ type: \"header\", title: \"分组\" }, { title: \"明细\", type: \"form\", fields: [{ key: \"name\", title: \"名称\", type: \"input\" }] }, { type: \"divider\" }], { buttons: [{ text: \"删除\", bg: \"#FA5151\", action: \"event\", value: \"del\" }, { text: \"取消\", action: \"cancel\" }, { text: \"保存\", bg: \"#07C160\", action: \"confirm\" }], keepOpen: true, popToDepth: 1, showBreadcrumb: false, showSelectedCount: true, cancelOnTouchOutside: false })", "弹出无限级自定义列表弹窗，支持自定义 buttons 数组(1/2/3+个按钮，支持 text/bg/textColor/bold/action:confirm|cancel|back|close|event/value/disabled/disabledReason)、type: header/divider/form(默认不显示 N 项角标)/select/image/input/multi/switch/slider/date/time/datetime/color/rating、cancelOnTouchOutside、富文本、multi 数组 defaultValue、showSelectedCount、showBreadcrumb/showPath、keepOpen/popToDepth/navPath/interceptBack/onCancel，返回 JSON"},
            {"api.updateMenu", "api.updateMenu(\"新标题\", items, options)", "原地刷新当前已打开的 menu/menuEx 根页面标题、列表与选项（无闪屏）"},
            {"api.closeMenu", "api.closeMenu()", "关闭当前已打开的 menu/menuEx 弹窗（配合 keepOpen: true 使用）"},
            {"api.showLoading", "api.showLoading(\"处理中\", \"请稍候...\")", "弹出非阻塞加载中旋转动画弹窗"},
            {"api.updateLoading", "api.updateLoading(\"正在上传...\")", "实时更新加载弹窗文字（可传第2参数 title）"},
            {"api.hideLoading", "api.hideLoading()", "关闭加载中/进度弹窗"},
            {"api.showProgress", "api.showProgress(\"同步进度\", 100, \"准备中\")", "弹出非阻塞水平进度条弹窗（0..max）"},
            {"api.updateProgress", "api.updateProgress(50, \"已完成一半\")", "实时更新进度条数值与说明（可选第3参数 max）"},
            {"api.hideProgress", "api.hideProgress()", "关闭进度条弹窗"},
            {"api.showResult", "api.showResult(\"已完成\", \"操作成功\", \"success\")", "弹出结果状态卡片（success / error / warn / info）"},
            {"api.showText", "api.showText(\"输出结果\", \"内容\")", "弹出可滚动、带一键复制按钮的等宽文本弹窗"},
            {"api.showImage", "api.showImage(path, \"截图预览\", \"确认发送？\")", "弹出本地图片预览弹窗，点确定返回 true"},
            {"api.countdown", "api.countdown(\"即将执行\", \"3 秒后继续\", 3)", "倒计时自动确认弹窗，点取消返回 false"},
            {"api.form", "api.form(\"填写信息\", [{ key: \"note\", title: \"备注\", type: \"input\", defaultValue: \"\" }])", "单页多字段表单弹窗（支持 input/password/number/decimal/switch/slider），返回 JSON 对象"},
            {"api.sleep", "api.sleep(500)", "延时等待（毫秒）"},
            {"api.vibrate", "api.vibrate(40)", "震动反馈（毫秒）"},
            // Clipboard
            {"api.copyText", "api.copyText(\"\")", "复制文本到剪贴板"},
            {"api.getClipboard", "api.getClipboard()", "读取剪贴板文本"},
            // Screen, Input & Shell
            {"api.shell", "api.shell(\"\")", "以 Root 执行 Shell 命令（App 隔离 mount namespace）"},
            {"api.shellMaster", "api.shellMaster(\"ls /data/data/com.tencent.mm\")", "在全局 mount namespace 执行 Root Shell（su -mm -c，可直接访问其他 App 的 /data/data）"},
            {"api.screenshot", "api.screenshot()", "截图并返回 PNG 路径"},
            {"api.screenshotRegion", "api.screenshotRegion(0, 0, 500, 500)", "区域截图并返回 PNG 路径"},
            {"api.imageToBase64", "api.imageToBase64(path)", "图片转 Base64 字符串"},
            {"api.getForegroundApp", "api.getForegroundApp()", "获取当前前台应用/Activity"},
            {"api.tap", "api.tap(500, 500)", "模拟点击坐标"},
            {"api.swipe", "api.swipe(500, 1500, 500, 500, 300)", "模拟滑动手势"},
            {"api.keyEvent", "api.keyEvent(4)", "模拟按键事件"},
            // App & Share & Network
            {"api.shareImage", "api.shareImage(\"pkg\", \"cls\", path)", "分享图片到指定 App"},
            {"api.shareText", "api.shareText(\"pkg\", \"cls\", text)", "分享文本到指定 App"},
            {"api.openUrl", "api.openUrl(\"https://\")", "打开 URL 或 DeepLink"},
            {"api.startApp", "api.startApp(\"\")", "启动指定包名 App"},
            {"api.startActivity", "api.startActivity(\"\", \"\", \"\")", "启动指定 Activity"},
            {"api.httpGet", "api.httpGet(\"https://\")", "发送 HTTP GET 请求"},
            {"api.httpPost", "api.httpPost(\"https://\", JSON.stringify({}))", "发送 HTTP POST 请求（可选第3参数 headersJson）"},
            {"api.httpUpload", "api.httpUpload(\"https://example.com/upload\", filePath, \"file\", '{\"k\":\"v\"}', '{}')", "multipart/form-data 上传本地文件（formFieldsJson/headersJson 可选）"},
            // System controls
            {"api.setTorch", "api.setTorch(true)", "开关手电筒"},
            {"api.toggleTorch", "api.toggleTorch()", "切换手电筒开关"},
            {"api.setBrightness", "api.setBrightness(128)", "设置屏幕亮度 (1-255)"},
            {"api.setVolume", "api.setVolume(\"music\", 5)", "设置音量"},
            {"api.mediaPlayPause", "api.mediaPlayPause()", "媒体播放/暂停"},
            {"api.mediaNext", "api.mediaNext()", "下一首"},
            {"api.mediaPrev", "api.mediaPrev()", "上一首"},
            {"api.setRotationLock", "api.setRotationLock(true)", "锁定/解锁自动旋转"},
            {"api.setWifi", "api.setWifi(true)", "开关 Wi-Fi"},
            {"api.setData", "api.setData(true)", "开关移动数据"},
            {"api.setDnd", "api.setDnd(true)", "开关勿扰模式"},
            // Storage & Files
            {"api.getSetting", "api.getSetting(\"system\", \"\")", "读取 SettingsProvider"},
            {"api.putSetting", "api.putSetting(\"system\", \"\", \"\")", "写入 SettingsProvider"},
            {"api.storeGet", "api.storeGet(\"key\", \"\")", "读取当前脚本独立存储（prefs.xml）中的键值"},
            {"api.storeSet", "api.storeSet(\"key\", \"value\")", "写入当前脚本独立存储（prefs.xml）中的键值"},
            {"api.readFile", "api.readFile(\"/path\")", "读取文本文件"},
            {"api.writeFile", "api.writeFile(\"/path\", \"text\")", "写入文本文件"},
            {"api.deleteFile", "api.deleteFile(path)", "删除文件"},
            // Advanced Interaction, Device Info, Audio & MIUI Controls
            {"api.confirm", "api.confirm(\"确认\", \"是否继续？\", { buttons: [{ text: \"退出\", bg: \"#FA5151\", action: \"confirm\" }, { text: \"继续编辑\", action: \"cancel\" }] })", "弹出确认框，可选第 3 参数 options 支持 buttons/confirmText/cancelText/cancelOnTouchOutside，返回 true/false（可在 keepOpen 的 menuEx 上层叠加弹出）"},
            {"api.prompt", "api.prompt(\"请输入\", \"提示\", \"\")", "弹出输入框返回文本或 null"},
            {"api.setClipboardImage", "api.setClipboardImage(path)", "复制图片到剪贴板"},
            {"api.getBattery", "api.getBattery()", "获取 {level, charging, temperature}"},
            {"api.getScreenSize", "api.getScreenSize()", "获取 {width, height}"},
            {"api.getBrightness", "api.getBrightness()", "读取当前屏幕亮度"},
            {"api.getVolume", "api.getVolume(\"music\")", "读取指定通道音量"},
            {"api.getWifiSsid", "api.getWifiSsid()", "获取当前 Wi-Fi SSID"},
            {"api.isAppInstalled", "api.isAppInstalled(\"\")", "判断应用是否安装"},
            {"api.getAppName", "api.getAppName(\"\")", "获取应用名称"},
            {"api.speak", "api.speak(\"\")", "TTS 语音播报"},
            {"api.playBeep", "api.playBeep()", "播放提示音"},
            {"api.expandNotifications", "api.expandNotifications()", "下拉通知栏"},
            {"api.expandQuickSettings", "api.expandQuickSettings()", "下拉控制中心"},
            {"api.lockScreen", "api.lockScreen()", "立即息屏锁屏"},
            {"api.forceStopApp", "api.forceStopApp(\"\")", "强制停止指定应用"},
            {"api.openAppInfo", "api.openAppInfo(\"\")", "打开应用详情设置页"},
            {"api.inputText", "api.inputText(\"\")", "向当前光标输入文本"},
            {"api.runScript", "api.runScript(\"脚本名或ID\")", "调用其他脚本"},
            // Fun & Utility APIs (v0.8.0)
            {"api.getCurrentAppPackage", "api.getCurrentAppPackage()", "获取当前前台纯包名"},
            {"api.getOrientation", "api.getOrientation()", "返回 portrait 或 landscape"},
            {"api.isHeadsetConnected", "api.isHeadsetConnected()", "是否已连接耳机/蓝牙音频"},
            {"api.getBluetoothDevices", "api.getBluetoothDevices()", "查看已连接蓝牙设备"},
            {"api.getDateTime", "api.getDateTime(\"yyyy-MM-dd HH:mm\")", "格式化当前时间"},
            {"api.getIpAddress", "api.getIpAddress()", "获取局域网 IPv4 地址"},
            {"api.screenshotToGallery", "api.screenshotToGallery()", "截屏并保存到系统相册"},
            {"api.launchLastApp", "api.launchLastApp()", "切回上一个应用"},
            {"api.setAlarm", "api.setAlarm(7, 30, \"起床\")", "创建系统闹钟"},
            {"api.startTimer", "api.startTimer(300, \"泡茶\")", "启动系统倒计时（秒）"},
            {"api.vibratePattern", "api.vibratePattern([0, 60, 80, 120])", "自定义震动节奏"},
            {"api.pickApp", "api.pickApp()", "弹出应用选择器返回包名"},
            {"api.openAiChat", "api.openAiChat(\"你好\")", "调用 OpenAI 兼容大模型（第2参数 imagePath 可选）"},
            {"api.hash", "api.hash(\"SHA-256\", \"text\")", "计算哈希摘要"},
            {"api.base64Encode", "api.base64Encode(\"\")", "Base64 编码"},
            {"api.base64Decode", "api.base64Decode(\"\")", "Base64 解码"},
            {"api.urlEncode", "api.urlEncode(\"\")", "URL 编码"},
            {"api.urlDecode", "api.urlDecode(\"\")", "URL 解码"},
            // Extended v0.11.0 APIs
            {"api.getImageSize", "api.getImageSize(path)", "获取图片 {width, height}"},
            {"api.resizeImage", "api.resizeImage(path, 1080)", "按最大宽度压缩图片"},
            {"api.cropCenter", "api.cropCenter(path, 0.8, 0.5)", "按中心比例裁剪图片"},
            {"api.getActiveNotifications", "api.getActiveNotifications()", "读取当前通知栏摘要"},
            {"api.cancelAllNotifications", "api.cancelAllNotifications()", "清除本 App 全部通知"},
            {"api.killBackgroundApps", "api.killBackgroundApps()", "一键清理后台进程"},
            {"api.getInstalledApps", "api.getInstalledApps()", "获取已安装应用列表"},
            {"api.pressHome", "api.pressHome()", "模拟按下 Home 键"},
            {"api.pressBack", "api.pressBack()", "模拟按下返回键"},
            {"api.openRecents", "api.openRecents()", "打开最近任务列表"},
            {"api.wakeScreen", "api.wakeScreen()", "唤醒屏幕"},
            {"api.toggleSplitScreen", "api.toggleSplitScreen()", "触发分屏"},
            {"api.isScreenOn", "api.isScreenOn()", "判断屏幕是否点亮"},
            {"api.isScreenLocked", "api.isScreenLocked()", "判断是否处于锁屏"},
            {"api.isCharging", "api.isCharging()", "判断是否正在充电"},
            {"api.isAirplaneMode", "api.isAirplaneMode()", "判断是否飞行模式"},
            {"api.setAirplaneMode", "api.setAirplaneMode(true)", "开关飞行模式"},
            {"api.isBluetoothOn", "api.isBluetoothOn()", "判断蓝牙是否开启"},
            {"api.setBluetooth", "api.setBluetooth(true)", "开关蓝牙"},
            {"api.isWifiOn", "api.isWifiOn()", "判断 Wi-Fi 是否开启"},
            {"api.getFreeStorageMB", "api.getFreeStorageMB()", "获取剩余存储空间 (MB)"},
            {"api.getMemoryInfo", "api.getMemoryInfo()", "获取内存 {availMB, totalMB, lowMemory}"},
            {"api.timestamp", "api.timestamp()", "当前毫秒时间戳"},
            {"api.uuid", "api.uuid()", "生成随机 UUID"},
            {"api.randomInt", "api.randomInt(1, 100)", "生成指定范围随机整数"},
            {"api.sleepUntil", "api.sleepUntil(\"08:30\")", "等待到指定时间 HH:mm"},
            {"api.fileExists", "api.fileExists(path)", "判断文件是否存在"},
            {"api.getFileSize", "api.getFileSize(path)", "获取文件大小（字节）"},
            {"api.listDir", "api.listDir(path)", "列出目录内容"},
            {"api.playAudio", "api.playAudio(path)", "播放本地音频文件"},
            {"api.setClipboardHtml", "api.setClipboardHtml(\"label\", \"<b>hi</b>\", \"hi\")", "写入 HTML 富文本剪贴板"},
            {"api.openSettings", "api.openSettings(\"wifi\")", "打开系统设置子页面"},
            // Geek / Power-User v0.12.0 APIs
            {"api.setScreenTimeout", "api.setScreenTimeout(60000)", "设置亮屏超时（毫秒）"},
            {"api.getScreenTimeout", "api.getScreenTimeout()", "获取亮屏超时（毫秒）"},
            {"api.getRefreshRate", "api.getRefreshRate()", "获取当前屏幕刷新率 (Hz)"},
            {"api.setRefreshRate", "api.setRefreshRate(120)", "设置屏幕刷新率 (Hz)"},
            {"api.setDarkMode", "api.setDarkMode(true)", "开关系统深色模式"},
            {"api.ping", "api.ping(\"223.5.5.5\")", "Ping 检测连通性"},
            {"api.isNetworkAvailable", "api.isNetworkAvailable()", "是否有可用网络"},
            {"api.getNetworkType", "api.getNetworkType()", "返回 wifi/mobile/none"},
            {"api.isMediaPlaying", "api.isMediaPlaying()", "当前是否在播放媒体"},
            {"api.isDeviceMuted", "api.isDeviceMuted()", "是否静音或震动模式"},
            {"api.setRingerMode", "api.setRingerMode(\"vibrate\")", "normal/vibrate/silent"},
            {"api.getLightSensor", "api.getLightSensor()", "读取环境光传感器 (lux)"},
            {"api.regexMatch", "api.regexMatch(\"\\\\d+\", text)", "正则提取首个匹配"},
            {"api.regexReplace", "api.regexReplace(\"a\", \"b\", text)", "正则替换"},
            {"api.parseUrl", "api.parseUrl(url)", "解析 URL 为 {scheme,host,path,query}"},
            {"api.jsonPretty", "api.jsonPretty(str)", "格式化 JSON 字符串"},
            {"api.openCamera", "api.openCamera()", "启动相机"},
            {"api.dial", "api.dial(\"10086\")", "打开拨号盘"},
            {"api.copyCurrentActivity", "api.copyCurrentActivity()", "复制当前前台包名"},
            {"api.reboot", "api.reboot()", "重启设备"},
            {"api.softReboot", "api.softReboot()", "软重启 system_server"},
            // Frida 扩展（按脚本独立隔离：files/<scriptId>/frida_<pkg>.js，独立方法表）
            {"api.fridaCheck", "api.fridaCheck()", "Frida 运行时环境自检（返回 JSON）"},
            {"api.fridaSetScript", "api.fridaSetScript(\"com.example.app\", handlerScript)", "保存当前脚本专属的目标 App Frida 扩展（frida_<pkg>.js，重启目标 App 生效）"},
            {"api.fridaGetScript", "api.fridaGetScript(\"com.example.app\")", "读取当前脚本专属的目标 App Frida 扩展"},
            {"api.fridaRemoveScript", "api.fridaRemoveScript(\"com.example.app\")", "删除当前脚本专属的目标 App Frida 扩展及令牌"},
            {"api.fridaStatus", "api.fridaStatus(\"com.example.app\")", "查看当前脚本在目标 App 的注入状态与方法列表（自动校验 pidof）"},
            {"api.fridaList", "api.fridaList()", "列出当前脚本已配置的全部目标 App Frida 扩展"},
            {"api.fridaCall", "api.fridaCall(\"com.example.app\", \"funcName\", JSON.stringify([1, 2]), 5000)", "调用当前脚本在目标 App 独立方法表内的处理函数（返回 JSON）"},
            // Frida 注入脚本内（目标 App 进程）全局函数
            {"sxExport", "sxExport(\"name\", function () {\n    \n})", "注入脚本内注册处理函数"},
            {"sxNotify", "sxNotify(\"\")", "注入脚本内向 ShortcutX 发送通知"},
            {"sxLog", "sxLog(\"\")", "注入脚本内写入 logcat 日志"},
            // Globals
            {"triggerAction", "triggerAction", "当前触发的快捷键 action"},
            {"functionId", "functionId", "当前脚本唯一 ID"},
            {"isScreenLocked", "isScreenLocked", "触发时是否锁屏"},
            {"foregroundApp", "foregroundApp", "触发时前台应用信息"},
            {"sharedText", "ctx.sharedText", "分享目标触发：分享进来的文本"},
            {"sharedFiles", "ctx.sharedFiles", "分享目标触发：分享文件/图片的本地路径数组"},
            {"sharedMime", "ctx.sharedMime", "分享目标触发：分享内容的 MIME 类型"},
            // Header comments
            {"@name", "@name ", "脚本名称（写在顶部注释中）"},
            {"@description", "@description ", "脚本描述（写在顶部注释中）"},
            {"main", "function main(ctx) {\n    \n}", "脚本入口函数（优先执行）"},
            // JS keywords
            {"var", "var ", "JS 变量声明"},
            {"let", "let ", "JS 块级变量声明"},
            {"const", "const ", "JS 常量声明"},
            {"function", "function name() {\n    \n}", "函数定义"},
            {"if", "if () {\n    \n}", "条件分支"},
            {"else", "else {\n    \n}", "否则分支"},
            {"for", "for (var i = 0; i < len; i++) {\n    \n}", "循环"},
            {"try", "try {\n    \n} catch (e) {\n    api.log(e);\n}", "异常捕获"},
            {"api.storeRemove", "api.storeRemove(\"key\")", "删除当前脚本独立存储（prefs.xml）中的指定键"},
            {"api.storeClear", "api.storeClear()", "清空当前脚本独立存储（prefs.xml）的全部键值"},
            {"api.storeKeys", "api.storeKeys()", "返回当前脚本独立存储（prefs.xml）的全部键名（JSON 数组字符串）"},
            {"function main", "function main(ctx) {\n    \n}", "脚本主入口函数"},
            {"function settings", "function settings(ctx) {\n    \n}", "可选脚本自定义设置入口（在脚本列表/编辑器 ··· 菜单中点击「脚本设置」触发）"},
            {"return", "return ", "返回值"},
            {"true", "true", "布尔值"},
            {"false", "false", "布尔值"},
            {"null", "null", "空值"}
    };

    private static final Pattern PATTERN_TOKEN = Pattern.compile(
            "(//[^\\n]*)|" +
            "(\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*')|" +
            "(\\b\\d+(?:\\.\\d+)?\\b)|" +
            "(\\b(?:var|let|const|function|return|if|else|for|while|do|switch|case|break|continue|try|catch|finally|throw|new|typeof|true|false|null|undefined)\\b)|" +
            "(\\b(?:api|triggerAction|functionId|isScreenLocked|foregroundApp)\\b)"
    );

    private final SimpleAnalyzeManager<Void> mAnalyzeManager = new SimpleAnalyzeManager<Void>() {
        @Override
        protected Styles analyze(StringBuilder text, Delegate<Void> delegate) {
            Styles styles = new Styles();
            String source = text.toString();
            String[] lines = source.split("\\n", -1);
            MappedSpans.Builder spans = new MappedSpans.Builder(lines.length);

            for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
                if (delegate.isCancelled()) {
                    return styles;
                }
                String line = lines[lineIdx];
                Matcher m = PATTERN_TOKEN.matcher(line);
                int lastEnd = 0;
                while (m.find()) {
                    if (m.start() > lastEnd) {
                        spans.addIfNeeded(lineIdx, lastEnd, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL));
                    }
                    int color;
                    if (m.group(1) != null) {
                        color = EditorColorScheme.COMMENT;
                    } else if (m.group(2) != null || m.group(3) != null) {
                        color = EditorColorScheme.LITERAL;
                    } else if (m.group(4) != null) {
                        color = EditorColorScheme.KEYWORD;
                    } else {
                        color = EditorColorScheme.FUNCTION_NAME;
                    }
                    spans.addIfNeeded(lineIdx, m.start(), TextStyle.makeStyle(color));
                    lastEnd = m.end();
                }
                if (lastEnd < line.length() || lastEnd == 0) {
                    spans.addIfNeeded(lineIdx, lastEnd, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL));
                }
                spans.determine(lineIdx);
            }
            spans.addNormalIfNull();
            styles.spans = spans.build();
            styles.blocks = new ArrayList<CodeBlock>();
            return styles;
        }
    };

    @NonNull
    @Override
    public AnalyzeManager getAnalyzeManager() {
        return mAnalyzeManager;
    }

    @Override
    public int getInterruptionLevel() {
        return INTERRUPTION_LEVEL_SLIGHT;
    }

    @Override
    public void requireAutoComplete(
            @NonNull ContentReference content,
            @NonNull CharPosition position,
            @NonNull CompletionPublisher publisher,
            @NonNull Bundle extraArguments
    ) {
        String prefix = extractPrefix(content, position);
        String lower = prefix.toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return;
        }
        List<CompletionItem> items = new ArrayList<>();

        for (String[] entry : COMPLETION_ENTRIES) {
            String label = entry[0];
            String commit = entry[1];
            String desc = entry[2];
            String labelLower = label.toLowerCase(Locale.ROOT);
            boolean match;
            if (lower.equals("api.")) {
                match = labelLower.startsWith("api.");
            } else {
                match = labelLower.startsWith(lower);
            }
            if (match) {
                SimpleCompletionItem item = new SimpleCompletionItem(
                        label,
                        desc,
                        prefix.length(),
                        commit
                ).kind(label.startsWith("api.")
                        ? CompletionItemKind.Method
                        : label.startsWith("@")
                        ? CompletionItemKind.Property
                        : CompletionItemKind.Keyword);
                items.add(item);
            }
        }
        publisher.addItems(items);
    }

    /**
     * Generates a single-source-of-truth API reference string for the AI script generator
     * directly from COMPLETION_ENTRIES so every api.* method stays in sync automatically.
     */
    public static String buildAiApiDocs() {
        StringBuilder sb = new StringBuilder();
        for (String[] entry : COMPLETION_ENTRIES) {
            if (entry[0].startsWith("api.") && !isFridaEntry(entry[0])) {
                sb.append("- ").append(entry[1]).append(" : ").append(entry[2]).append('\n');
            }
        }
        return sb.toString();
    }

    /** 完整 API 文档（包含 Frida 注入相关 API 与全局符号），供 HTTP API /api/docs?full=1 使用。 */
    public static String buildAllApiDocs() {
        StringBuilder sb = new StringBuilder();
        for (String[] entry : COMPLETION_ENTRIES) {
            if (entry[0].startsWith("api.") || entry[0].startsWith("sx")) {
                sb.append("- ").append(entry[1]).append(" : ").append(entry[2]).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Frida 注入相关 API（api.frida* 以及注入脚本内的 sxExport/sxNotify/sxLog）不提供给 AI 生成：
     * AI 在 App 内无法获知其他 App 的源码/类结构，无法写出可用的注入处理脚本，仅在编辑器补全中保留供手动使用。
     */
    private static boolean isFridaEntry(String label) {
        return label != null && (label.startsWith("api.frida")
                || "sxExport".equals(label) || "sxNotify".equals(label) || "sxLog".equals(label));
    }

    private String extractPrefix(ContentReference content, CharPosition pos) {
        int line = pos.line;
        int col = pos.column;
        String lineText = content.getLine(line).toString();
        int end = Math.min(col, lineText.length());
        int start = end;
        while (start > 0) {
            char c = lineText.charAt(start - 1);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '@') {
                start--;
            } else {
                break;
            }
        }
        return lineText.substring(start, end);
    }
}
