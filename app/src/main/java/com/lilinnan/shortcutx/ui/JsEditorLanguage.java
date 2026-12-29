package com.lilinnan.shortcutx.ui;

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
 * and full autocomplete for every modular ShortcutX {@code api.<module>.*} method, global, and header tag.
 */
public class JsEditorLanguage extends EmptyLanguage {

    private static final String[][] COMPLETION_ENTRIES = {
            // Top-level primitives
            {"api.log", "api.log(\"\")", "写入运行日志"},
            {"api.toast", "api.toast(\"\")", "弹出 Toast 提示"},
            {"api.sleep", "api.sleep(500)", "延时等待（毫秒）"},
            {"api.sleepUntil", "api.sleepUntil(\"08:30\")", "等待到指定时间 HH:mm"},
            {"api.getScriptId", "api.getScriptId()", "获取当前脚本唯一 ID"},

            // Namespace prefixes (for clean `api.` autocomplete discovery)
            {"api.ui.", "api.ui.", "【模块】声明式自定义弹窗引擎（open/show/alert/confirm/prompt/choose/sheet/pick/multiPick/form/pickDate/loading/progress/...）"},
            {"api.app.", "api.app.", "【模块】应用启动/分享/前台识别/脚本调用/HyperOS 省电策略与临时保活"},
            {"api.screen.", "api.screen.", "【模块】截屏/屏幕状态/点击滑动按键自动化/图片处理"},
            {"api.net.", "api.net.", "【模块】HTTP GET/POST/文件上传/网络检测/URL 解析"},
            {"api.ai.", "api.ai.", "【模块】OpenAI 兼容多模态大模型对话"},
            {"api.store.", "api.store.", "【模块】当前脚本独立隔离 KV 存储（prefs.xml）"},
            {"api.fs.", "api.fs.", "【模块】本地文件读写/删除/目录列表"},
            {"api.clipboard.", "api.clipboard.", "【模块】系统剪贴板文本/图片/HTML"},
            {"api.device.", "api.device.", "【模块】电池/内存/传感器/手电筒/亮度/网络开关/震动/通知/闹钟/SettingsProvider"},
            {"api.media.", "api.media.", "【模块】媒体切歌/音量/静音/耳机/TTS 语音播报/提示音/音频播放"},
            {"api.shell.", "api.shell.", "【模块】Root Shell 命令执行（exec / execMaster）"},
            {"api.frida.", "api.frida.", "【模块】按脚本隔离的 Frida 注入与目标 App 函数调用"},
            {"api.util.", "api.util.", "【模块】时间/UUID/随机数/哈希/Base64/URL 编解码/正则/JSON 格式化"},

            // =================================================================
            // 1. api.ui — Declarative Dialog Engine
            // =================================================================
            {"api.ui.open", "api.ui.open({ position: \"center\", title: \"标题\", body: [{ type: \"text\", text: \"内容\" }], footer: [{ id: \"ok\", text: \"确定\", variant: \"primary\" }] })", "打开持久化可编程弹窗会话（非阻塞），返回 DialogSession 句柄（支持 waitEvent/render/patch/push/pop/popTo/getValues/setValue/setTitle/setProgress/setLoading/setExcludeFromScreenshot/toast/isOpen/close）；支持 center/bottom/top/fullscreen 形态、interceptClose、excludeFromScreenshot、任意多实例叠加、以及 28+ 组件自由混排"},
            {"api.ui.show", "api.ui.show({ title: \"标题\", body: [{ type: \"text\", text: \"内容\" }], footer: [{ id: \"cancel\", text: \"取消\", action: \"close\" }, { id: \"ok\", text: \"确定\", variant: \"primary\" }] })", "一次性声明式自定义弹窗：阻塞至用户点击按钮/条目/提交/倒计时后自动关闭，直接返回原生 JS 事件对象 {type,id,value,pageId,depth,path,values}（取消返回 null）"},
            {"api.ui.alert", "api.ui.alert(\"提示\", \"内容\")", "弹出提示弹窗（可选第3参数 options: {confirmText, position, ...}），点确认返回 true"},
            {"api.ui.confirm", "api.ui.confirm(\"确认\", \"是否继续？\", { confirmText: \"确定\", cancelText: \"取消\", danger: false })", "弹出确认弹窗（支持 danger:true、自定义 buttons 数组、可在其他弹窗上层叠加），点确认返回 true"},
            {"api.ui.prompt", "api.ui.prompt(\"请输入\", { hint: \"请输入内容\", value: \"\", inputType: \"text\" })", "弹出输入框（支持 hint/value/inputType:text|password|number|decimal|multiline/min/max/required，也支持 prompt(title, hint, defaultValue)），返回文本或 null"},
            {"api.ui.choose", "api.ui.choose(\"请选择\", [\"选项1\", \"选项2\"], { searchable: false })", "弹出单选列表（支持字符串或 {title,subtitle,right,badge,danger,value} 数组、searchable 原生实时搜索），返回索引（取消返回 -1）"},
            {"api.ui.sheet", "api.ui.sheet(\"快捷操作\", [{ title: \"操作1\" }, { title: \"删除\", danger: true }])", "底部弹出 ActionSheet 单选菜单（position:'bottom'），返回索引（取消返回 -1）"},
            {"api.ui.pick", "api.ui.pick(\"请选择\", [{ title: \"餐饮\", value: \"food\" }], { searchable: true })", "单选列表，返回原生 JS 对象 {index, title, value}，取消返回 null"},
            {"api.ui.multiPick", "api.ui.multiPick(\"选择标签\", [\"餐饮\", \"交通\", \"购物\"], { value: [\"餐饮\"], style: \"chips\", maxSelect: 0 })", "多选列表（支持 style:'list'|'chips'、showCount、maxSelect），返回原生 JS 字符串数组，取消返回 null"},
            {"api.ui.form", "api.ui.form(\"填写信息\", [{ type: \"input\", id: \"note\", label: \"备注\", required: true }, { type: \"decimal\", id: \"amount\", label: \"金额\", min: 0 }, { type: \"switch\", id: \"sync\", title: \"自动同步\", value: true }])", "单页多字段表单（支持所有控件与展示组件自由混排 + 内置校验），直接返回原生 JS 对象 {id: value, ...}，取消返回 null"},
            {"api.ui.pickDate", "api.ui.pickDate(\"选择日期\", \"2026-12-28\")", "单字段日期滚轮选择器（可选第3参数 {format:'yyyy-MM-dd', subtitle, confirmText, cancelText}），返回字符串或 null"},
            {"api.ui.pickTime", "api.ui.pickTime(\"选择时间\", \"14:30\")", "单字段 24 小时时间滚轮选择器（可选第3参数 {format:'HH:mm', ...}），返回字符串或 null"},
            {"api.ui.pickDateTime", "api.ui.pickDateTime(\"选择日期时间\", \"2026-12-28 14:30\")", "单字段日期+时间组合滚轮选择器（可选第3参数 {format:'yyyy-MM-dd HH:mm', ...}），返回字符串或 null"},
            {"api.ui.pickColor", "api.ui.pickColor(\"选择颜色\", \"#07C160\")", "单字段色盘+Hex 选择器（可选第3参数 {presets:[...]}），返回 #RRGGBB 或 null"},
            {"api.ui.pickSlider", "api.ui.pickSlider(\"调整数值\", { value: 60, min: 0, max: 100, step: 5, unit: \"%\" })", "单字段滑块+步进选择器，返回原生 JS 数字或 null"},
            {"api.ui.pickRating", "api.ui.pickRating(\"评分\", 5, { max: 5 })", "单字段评分选择器，返回原生整数分值或 null"},
            {"api.ui.loading", "api.ui.loading(\"正在处理\", \"请稍候...\", { excludeFromScreenshot: true })", "弹出非阻塞加载中弹窗（可选第3参数 options 支持 excludeFromScreenshot:true 避免被 api.screen.capture 截到），返回 DialogSession 句柄（可用 dlg.setLoading/close）"},
            {"api.ui.progress", "api.ui.progress(\"执行进度\", 100, \"准备中...\", { excludeFromScreenshot: true })", "弹出非阻塞水平进度条弹窗（可选第4参数 options 支持 excludeFromScreenshot:true），返回 DialogSession 句柄（可用 dlg.setProgress/close）"},
            {"api.ui.result", "api.ui.result(\"success\", \"已完成\", \"操作成功\")", "弹出居中状态结果卡（status: success | error | warn | info）"},
            {"api.ui.text", "api.ui.text(\"输出结果\", \"内容\")", "弹出可滚动、支持选择与一键复制的等宽文本弹窗"},
            {"api.ui.image", "api.ui.image(path, \"图片预览\", \"确认继续？\")", "弹出本地图片预览确认弹窗，点确定返回 true"},
            {"api.ui.countdown", "api.ui.countdown(\"即将执行\", \"3 秒后继续\", 3)", "倒计时自动确认弹窗，倒计时结束或点立即执行返回 true，取消返回 false"},
            {"api.ui.closeAll", "api.ui.closeAll()", "关闭当前脚本打开的全部弹窗"},

            // =================================================================
            // 2. api.app — App Control, Sharing & HyperOS Power Policy
            // =================================================================
            {"api.app.start", "api.app.start(\"com.example.app\")", "启动指定包名 App（优先 root am start 绕过后台限制）"},
            {"api.app.startActivity", "api.app.startActivity(\"\", \"pkg\", \"cls\")", "启动指定 Action / Component Activity"},
            {"api.app.openUrl", "api.app.openUrl(\"https://\")", "打开 URL 或 DeepLink"},
            {"api.app.openSettings", "api.app.openSettings(\"wifi\")", "打开系统设置子页面（wifi/bluetooth/display/sound/battery/app/dev/locale）"},
            {"api.app.openInfo", "api.app.openInfo(\"com.example.app\")", "打开指定应用详情设置页"},
            {"api.app.openCamera", "api.app.openCamera()", "启动系统相机"},
            {"api.app.dial", "api.app.dial(\"10086\")", "打开拨号盘"},
            {"api.app.shareText", "api.app.shareText(\"pkg\", \"cls\", \"文本\")", "分享文本到指定 App/Activity"},
            {"api.app.shareImage", "api.app.shareImage(\"pkg\", \"cls\", path)", "分享图片到指定 App/Activity"},
            {"api.app.forceStop", "api.app.forceStop(\"com.example.app\")", "强制停止指定应用"},
            {"api.app.killBackground", "api.app.killBackground()", "一键清理后台进程（am kill-all）"},
            {"api.app.current", "api.app.current()", "获取当前前台应用纯包名"},
            {"api.app.foreground", "api.app.foreground()", "获取当前前台应用/Activity 原始信息"},
            {"api.app.copyActivity", "api.app.copyActivity()", "复制当前前台包名到剪贴板并返回"},
            {"api.app.last", "api.app.last()", "切回上一个应用"},
            {"api.app.installed", "api.app.installed(\"com.example.app\")", "判断指定应用是否已安装"},
            {"api.app.name", "api.app.name(\"com.example.app\")", "获取指定包名的应用名称"},
            {"api.app.list", "api.app.list()", "获取已安装桌面应用列表，返回原生 JS 数组 [{name, packageName}, ...]"},
            {"api.app.pick", "api.app.pick()", "弹出可搜索的应用选择器，返回选中的包名（取消返回空串）"},
            {"api.app.runScript", "api.app.runScript(\"脚本名或ID\")", "同步调用另一个已保存脚本"},
            {"api.app.getPowerPolicy", "api.app.getPowerPolicy(\"com.example.app\")", "查询指定 App 完整 HyperOS/Android 后台省电与冻结状态，返回原生 JS 对象 {packageName, policy:'noRestrict'|'miuiAuto'|'restrictBg'|'noBg', delayMin, noRestrict, milletNoRestrict, standbyBucket, standbyBucketName, deviceIdleWhitelist, frozen, appOps}"},
            {"api.app.setPowerPolicy", "api.app.setPowerPolicy(\"com.example.app\", \"noRestrict\")", "设置指定 App 的 HyperOS 四档省电策略：'noRestrict'(无限制)|'miuiAuto'(智能限制)|'restrictBg'(后台运行N分钟后关闭，第3参数 delayMin 默认10)|'noBg'(禁止后台运行)，同步更新 PowerKeeper 与 MILLET_NO_RESTRICT_APP"},
            {"api.app.isNoRestrict", "api.app.isNoRestrict(\"com.example.app\")", "查询指定 App 是否处于 HyperOS 省电策略「无限制」状态"},
            {"api.app.setNoRestrict", "api.app.setNoRestrict(\"com.example.app\", true)", "设置指定 App 为无限制(true=noRestrict)或智能限制(false=miuiAuto)"},
            {"api.app.noRestrictList", "api.app.noRestrictList()", "获取 MILLET_NO_RESTRICT_APP 包名列表（原生 JS 字符串数组）"},
            {"api.app.acquireKeepAlive", "api.app.acquireKeepAlive(\"com.example.app\")", "快照原状并临时全链路放开指定 App 后台限制（PowerKeeper 无限制 + MILLET + standby-bucket active + Doze 白名单 + appops allow + 立即解冻），返回原生快照对象；配合 try...finally 调 restoreKeepAlive 恢复（脚本结束自动兜底恢复）"},
            {"api.app.restoreKeepAlive", "api.app.restoreKeepAlive(snapshot)", "按 acquireKeepAlive 返回的快照（或包名字符串）一字不差恢复原省电档位（含 restrictBg 10分钟/noBg 禁止后台）、MILLET、standby-bucket、Doze 白名单与 appops"},
            {"api.app.thaw", "api.app.thaw(\"com.example.app\")", "立即解冻指定 App 进程（cmd greezer thuid + cgroup.freeze=0）"},

            // =================================================================
            // 3. api.screen — Capture, Display, Input & Image Helpers
            // =================================================================
            {"api.screen.capture", "api.screen.capture()", "截取全屏并返回 PNG 路径（自动穿透 excludeFromScreenshot:true 弹窗）"},
            {"api.screen.captureRegion", "api.screen.captureRegion(0, 0, 500, 500)", "区域截图并返回 PNG 路径"},
            {"api.screen.captureToGallery", "api.screen.captureToGallery()", "截屏并保存到系统相册（/sdcard/Pictures/ShortcutX/）"},
            {"api.screen.size", "api.screen.size()", "获取屏幕分辨率，返回原生 JS 对象 {width, height}"},
            {"api.screen.orientation", "api.screen.orientation()", "返回屏幕方向 'portrait' 或 'landscape'"},
            {"api.screen.isOn", "api.screen.isOn()", "判断屏幕是否点亮"},
            {"api.screen.isLocked", "api.screen.isLocked()", "判断是否处于锁屏状态"},
            {"api.screen.wake", "api.screen.wake()", "唤醒屏幕"},
            {"api.screen.lock", "api.screen.lock()", "立即息屏锁屏"},
            {"api.screen.tap", "api.screen.tap(500, 500)", "模拟点击屏幕坐标"},
            {"api.screen.swipe", "api.screen.swipe(500, 1500, 500, 500, 300)", "模拟滑动手势"},
            {"api.screen.key", "api.screen.key(4)", "模拟按键事件（keyCode）"},
            {"api.screen.inputText", "api.screen.inputText(\"\")", "向当前光标输入文本"},
            {"api.screen.home", "api.screen.home()", "模拟按下 Home 键"},
            {"api.screen.back", "api.screen.back()", "模拟按下返回键"},
            {"api.screen.recents", "api.screen.recents()", "打开最近任务列表"},
            {"api.screen.splitScreen", "api.screen.splitScreen()", "触发分屏"},
            {"api.screen.expandNotifications", "api.screen.expandNotifications()", "下拉通知栏"},
            {"api.screen.expandQuickSettings", "api.screen.expandQuickSettings()", "下拉控制中心"},
            {"api.screen.imageSize", "api.screen.imageSize(path)", "获取本地图片尺寸，返回原生 JS 对象 {width, height}"},
            {"api.screen.resizeImage", "api.screen.resizeImage(path, 1080)", "按最大宽度等比压缩图片并返回新路径"},
            {"api.screen.cropCenter", "api.screen.cropCenter(path, 0.8, 0.5)", "按中心比例裁剪图片并返回新路径"},
            {"api.screen.imageToBase64", "api.screen.imageToBase64(path)", "本地图片转 Base64 字符串"},

            // =================================================================
            // 4. api.net — HTTP & Network
            // =================================================================
            {"api.net.get", "api.net.get(\"https://\")", "发送 HTTP GET 请求（可选第2参数 headers 对象或 JSON 字符串）"},
            {"api.net.post", "api.net.post(\"https://\", {})", "发送 HTTP POST 请求（body 支持原生 JS 对象自动序列化或字符串；可选第3参数 headers 对象或 JSON 字符串）"},
            {"api.net.upload", "api.net.upload(\"https://example.com/upload\", filePath, \"file\", { k: \"v\" }, {})", "multipart/form-data 上传本地文件（formFields/headers 均支持原生 JS 对象或 JSON 字符串，可选）"},
            {"api.net.ping", "api.net.ping(\"223.5.5.5\")", "Ping 检测主机连通性"},
            {"api.net.isAvailable", "api.net.isAvailable()", "判断当前是否有可用网络"},
            {"api.net.type", "api.net.type()", "返回当前网络类型：'wifi' | 'mobile' | 'ethernet' | 'other' | 'none'"},
            {"api.net.ip", "api.net.ip()", "获取本机局域网 IPv4 地址"},
            {"api.net.wifiSsid", "api.net.wifiSsid()", "获取当前连接的 Wi-Fi SSID"},
            {"api.net.parseUrl", "api.net.parseUrl(url)", "解析 URL，返回原生 JS 对象 {scheme, host, port, path, query}"},

            // =================================================================
            // 5. api.ai — OpenAI-compatible Chat
            // =================================================================
            {"api.ai.chat", "api.ai.chat(\"你好\")", "调用设置中配置的 OpenAI 兼容大模型（第2参数 imagePath 可选，支持图文多模态；失败返回「【AI错误】...」）"},

            // =================================================================
            // 6. api.store — Per-Script Isolated KV Store
            // =================================================================
            {"api.store.get", "api.store.get(\"key\", \"\")", "读取当前脚本独立存储（prefs.xml）中的键值（第2参数 defaultValue 可选）"},
            {"api.store.set", "api.store.set(\"key\", \"value\")", "写入当前脚本独立存储（prefs.xml）中的键值"},
            {"api.store.remove", "api.store.remove(\"key\")", "删除当前脚本独立存储（prefs.xml）中的指定键"},
            {"api.store.clear", "api.store.clear()", "清空当前脚本独立存储（prefs.xml）的全部键值"},
            {"api.store.keys", "api.store.keys()", "返回当前脚本独立存储（prefs.xml）的全部键名（原生 JS 字符串数组）"},

            // =================================================================
            // 7. api.fs — Local File System
            // =================================================================
            {"api.fs.read", "api.fs.read(\"/path\")", "读取文本文件（无权限时自动回退 Root cat）"},
            {"api.fs.write", "api.fs.write(\"/path\", \"text\")", "写入文本文件（自动创建父目录）"},
            {"api.fs.delete", "api.fs.delete(path)", "删除文件"},
            {"api.fs.exists", "api.fs.exists(path)", "判断文件或目录是否存在"},
            {"api.fs.size", "api.fs.size(path)", "获取文件大小（字节，不存在返回 -1）"},
            {"api.fs.list", "api.fs.list(dirPath)", "列出目录内容（原生 JS 字符串数组）"},

            // =================================================================
            // 8. api.clipboard — System Clipboard
            // =================================================================
            {"api.clipboard.get", "api.clipboard.get()", "读取剪贴板文本"},
            {"api.clipboard.set", "api.clipboard.set(\"\")", "写入纯文本到剪贴板"},
            {"api.clipboard.setImage", "api.clipboard.setImage(path)", "复制本地图片到剪贴板"},
            {"api.clipboard.setHtml", "api.clipboard.setHtml(\"label\", \"<b>hi</b>\", \"hi\")", "写入 HTML 富文本到剪贴板"},

            // =================================================================
            // 9. api.device — Hardware, Toggles, Notifications & Settings
            // =================================================================
            {"api.device.battery", "api.device.battery()", "获取电池状态，返回原生 JS 对象 {level, charging, temperature}"},
            {"api.device.isCharging", "api.device.isCharging()", "判断是否正在充电"},
            {"api.device.memory", "api.device.memory()", "获取系统内存，返回原生 JS 对象 {availMB, totalMB, lowMemory}"},
            {"api.device.freeStorageMB", "api.device.freeStorageMB()", "获取剩余存储空间 (MB)"},
            {"api.device.lightSensor", "api.device.lightSensor()", "读取环境光传感器数值 (lux)"},
            {"api.device.torch", "api.device.torch(true)", "开关后置闪光灯手电筒"},
            {"api.device.toggleTorch", "api.device.toggleTorch()", "切换手电筒开关"},
            {"api.device.brightness", "api.device.brightness()", "读取当前屏幕亮度 (1-255)"},
            {"api.device.setBrightness", "api.device.setBrightness(128)", "设置屏幕亮度 (1-255)"},
            {"api.device.refreshRate", "api.device.refreshRate()", "获取当前屏幕刷新率 (Hz)"},
            {"api.device.setRefreshRate", "api.device.setRefreshRate(120)", "设置屏幕刷新率 (Hz)"},
            {"api.device.screenTimeout", "api.device.screenTimeout()", "获取息屏超时时间（毫秒）"},
            {"api.device.setScreenTimeout", "api.device.setScreenTimeout(60000)", "设置息屏超时时间（毫秒）"},
            {"api.device.setRotationLock", "api.device.setRotationLock(true)", "锁定/解锁自动旋转"},
            {"api.device.setDarkMode", "api.device.setDarkMode(true)", "开关系统深色模式"},
            {"api.device.setWifi", "api.device.setWifi(true)", "开关 Wi-Fi"},
            {"api.device.isWifiOn", "api.device.isWifiOn()", "判断 Wi-Fi 是否开启"},
            {"api.device.setData", "api.device.setData(true)", "开关移动数据"},
            {"api.device.setBluetooth", "api.device.setBluetooth(true)", "开关蓝牙"},
            {"api.device.isBluetoothOn", "api.device.isBluetoothOn()", "判断蓝牙是否开启"},
            {"api.device.bluetoothDevices", "api.device.bluetoothDevices()", "查看已连接蓝牙设备摘要"},
            {"api.device.setAirplaneMode", "api.device.setAirplaneMode(true)", "开关飞行模式"},
            {"api.device.isAirplaneMode", "api.device.isAirplaneMode()", "判断是否处于飞行模式"},
            {"api.device.setDnd", "api.device.setDnd(true)", "开关勿扰模式"},
            {"api.device.vibrate", "api.device.vibrate(40)", "单次震动反馈（毫秒）"},
            {"api.device.vibratePattern", "api.device.vibratePattern([0, 60, 80, 120])", "自定义节奏震动"},
            {"api.device.notify", "api.device.notify(\"标题\", \"内容\")", "发送系统通知"},
            {"api.device.notifications", "api.device.notifications()", "读取当前通知栏摘要"},
            {"api.device.cancelNotifications", "api.device.cancelNotifications()", "清除本 App 全部通知"},
            {"api.device.setAlarm", "api.device.setAlarm(7, 30, \"起床\")", "创建系统闹钟"},
            {"api.device.startTimer", "api.device.startTimer(300, \"泡茶\")", "启动系统倒计时（秒）"},
            {"api.device.getSetting", "api.device.getSetting(\"system\", \"\")", "读取 SettingsProvider（system/secure/global）"},
            {"api.device.putSetting", "api.device.putSetting(\"system\", \"\", \"\")", "写入 SettingsProvider（无权限时自动回退 Root settings put）"},
            {"api.device.reboot", "api.device.reboot()", "重启设备"},
            {"api.device.softReboot", "api.device.softReboot()", "软重启 system_server"},

            // =================================================================
            // 10. api.media — Audio, Volume, TTS & Playback
            // =================================================================
            {"api.media.playPause", "api.media.playPause()", "媒体播放/暂停"},
            {"api.media.next", "api.media.next()", "下一首"},
            {"api.media.prev", "api.media.prev()", "上一首"},
            {"api.media.isPlaying", "api.media.isPlaying()", "判断当前是否在播放媒体"},
            {"api.media.volume", "api.media.volume(\"music\")", "读取指定通道音量（music/ring/alarm/call/notification）"},
            {"api.media.setVolume", "api.media.setVolume(\"music\", 5)", "设置指定通道音量"},
            {"api.media.isMuted", "api.media.isMuted()", "判断是否静音或震动模式"},
            {"api.media.setRingerMode", "api.media.setRingerMode(\"vibrate\")", "设置响铃模式：normal / vibrate / silent"},
            {"api.media.isHeadsetConnected", "api.media.isHeadsetConnected()", "判断是否已连接有线/蓝牙/USB 耳机"},
            {"api.media.speak", "api.media.speak(\"\")", "TTS 语音播报"},
            {"api.media.beep", "api.media.beep()", "播放简短提示音"},
            {"api.media.playAudio", "api.media.playAudio(path)", "播放本地音频文件"},

            // =================================================================
            // 11. api.shell — Root Shell
            // =================================================================
            {"api.shell.exec", "api.shell.exec(\"\")", "以 Root 执行 Shell 命令（App 隔离 mount namespace）"},
            {"api.shell.execMaster", "api.shell.execMaster(\"ls /data/data/com.tencent.mm\")", "在全局 mount namespace 执行 Root Shell（su -mm -c，可直接访问其他 App 的 /data/data）"},

            // =================================================================
            // 12. api.frida — Per-Script Isolated Frida Bridge
            // =================================================================
            {"api.frida.check", "api.frida.check()", "Frida 运行时环境自检（返回原生 JS 对象）"},
            {"api.frida.setScript", "api.frida.setScript(\"com.example.app\", handlerScript)", "保存当前脚本专属的目标 App Frida 扩展（frida_<pkg>.js，重启目标 App 生效，返回原生 JS 对象）"},
            {"api.frida.getScript", "api.frida.getScript(\"com.example.app\")", "读取当前脚本专属的目标 App Frida 扩展（返回原生 JS 对象）"},
            {"api.frida.removeScript", "api.frida.removeScript(\"com.example.app\")", "删除当前脚本专属的目标 App Frida 扩展及令牌（返回原生 JS 对象）"},
            {"api.frida.status", "api.frida.status(\"com.example.app\")", "查看当前脚本在目标 App 的注入状态、PID、真实目录与方法列表（自动校验 pidof，返回原生 JS 对象）"},
            {"api.frida.list", "api.frida.list()", "列出当前脚本已配置的全部目标 App Frida 扩展（批量 pidof 检测，返回原生 JS 对象）"},
            {"api.frida.reload", "api.frida.reload(\"com.example.app\", 5000)", "免重启热重载目标 App 内已保存的 Frida 扩展脚本（触发旧脚本 sx.onUnload 后重新加载，返回原生 JS 对象）"},
            {"api.frida.call", "api.frida.call(\"com.example.app\", \"funcName\", [1, 2], 5000)", "调用当前脚本在目标 App 独立方法表内的处理函数（支持 Promise 异步返回；args 支持原生 JS 数组或 JSON 字符串，返回原生 JS 对象 {id, ok, result|error}）"},
            {"api.frida.on", "api.frida.on(\"actionName\", function (arg1) {\n    return {};\n})", "在脚本顶层注册反向回调处理函数（精确匹配收 ...args，this 为事件上下文；通配 \"*\" 收单个事件对象 ev = {pkg, action, mode, callId, args, data}）"},
            {"api.frida.subscribe", "var sub = api.frida.subscribe(\"com.example.app\", \"eventName\");\n// sub.next(5000) / sub.close()", "预订阅目标 App 通过 sx.emit 推送的事件（在 api.frida.call 之前调用可消除先发后等竞态，不丢弃其他事件，脚本结束自动关闭）"},
            {"api.frida.waitEvent", "api.frida.waitEvent(\"com.example.app\", \"eventName\", 5000)", "在运行中的 main(ctx) 内阻塞等待目标 App 通过 sx.emit 推送的事件（不丢弃不匹配事件；超时返回 null，返回原生 JS 对象 {pkg, owner, action, args, data, ts}）"},

            // =================================================================
            // 13. api.util — Time, Crypto, Encoding & Regex
            // =================================================================
            {"api.util.now", "api.util.now()", "当前毫秒时间戳"},
            {"api.util.dateTime", "api.util.dateTime(\"yyyy-MM-dd HH:mm:ss\")", "格式化当前时间（格式参数可选）"},
            {"api.util.uuid", "api.util.uuid()", "生成随机 UUID"},
            {"api.util.randomInt", "api.util.randomInt(1, 100)", "生成指定闭区间随机整数"},
            {"api.util.hash", "api.util.hash(\"SHA-256\", \"text\")", "计算哈希摘要（MD5/SHA-1/SHA-256 等）"},
            {"api.util.base64Encode", "api.util.base64Encode(\"\")", "Base64 编码"},
            {"api.util.base64Decode", "api.util.base64Decode(\"\")", "Base64 解码"},
            {"api.util.urlEncode", "api.util.urlEncode(\"\")", "URL 编码"},
            {"api.util.urlDecode", "api.util.urlDecode(\"\")", "URL 解码"},
            {"api.util.regexMatch", "api.util.regexMatch(\"\\\\d+\", text)", "正则提取首个匹配"},
            {"api.util.regexReplace", "api.util.regexReplace(\"a\", \"b\", text)", "正则全部替换"},
            {"api.util.jsonPretty", "api.util.jsonPretty(str)", "格式化 JSON 字符串（也支持直接传入 JS 对象）"},

            // Frida 注入脚本内（目标 App 进程）隔离命名空间 sx.*
            {"sx.", "sx.", "【Frida】目标 App 进程内按脚本隔离的双向桥接命名空间"},
            {"sx.export", "sx.export(\"name\", function () {\n    \n})", "注册正向导出函数（支持同步返回值或 Promise）"},
            {"sx.onUnload", "sx.onUnload(function () {\n    \n})", "注册热重载/卸载清理钩子（调用 api.frida.reload 时在重载前自动执行）"},
            {"sx.emit", "sx.emit(\"eventName\", {})", "向所属 ShortcutX 脚本发送单向异步事件（不阻塞目标 App）"},
            {"sx.call", "sx.call(\"actionName\", [], 15000).then(function (res) {\n    \n})", "异步反向调用所属 ShortcutX 脚本逻辑（返回 Promise<{id, ok, result|error}>，不阻塞目标 App 主线程）"},
            {"sx.callSync", "sx.callSync(\"actionName\", [], 8000)", "同步反向调用所属 ShortcutX 脚本逻辑（直接返回 {id, ok, result|error}；禁止在 sx.export 同步路径内调用，仅建议用于目标 App 后台线程）"},
            {"sx.store.", "sx.store.", "【Frida】按脚本隔离的目标 App 内持久化 KV 存储（files/shortcutx/store/<owner>.json）"},
            {"sx.store.get", "sx.store.get(\"key\", null)", "读取持久化键值（支持任意 JSON 值，不存在返回 defaultValue 或 null）"},
            {"sx.store.set", "sx.store.set(\"key\", value)", "原子写入持久化键值（支持字符串/数字/布尔/对象/数组，纯原生 POSIX 无 JNI 开销）"},
            {"sx.store.remove", "sx.store.remove(\"key\")", "删除指定持久化键"},
            {"sx.store.clear", "sx.store.clear()", "清空当前脚本在目标 App 内的全部持久化数据"},
            {"sx.store.keys", "sx.store.keys()", "列出当前脚本已保存的全部键名数组"},
            {"sx.store.all", "sx.store.all()", "返回当前脚本全部持久化键值对象副本"},
            {"sx.notify", "sx.notify(\"\")", "在 ShortcutX 中弹出 Toast 并写入运行日志"},
            {"sx.log", "sx.log(\"\")", "写入目标 App bridge.log 与 logcat 日志"},
            {"sx.pkg", "sx.pkg", "当前注入的目标 App 包名"},
            {"sx.process", "sx.process", "当前注入的目标进程名（多进程 App 可用顶部 // @process 指令配置）"},
            {"sx.owner", "sx.owner", "当前 Frida 扩展所属的 ShortcutX 脚本 ID"},
            // Globals & ctx
            {"function onFrida", "function onFrida(ctx) {\n    // ctx.frida = { pkg, action, mode, callId, args, data }\n}", "可选 Frida 反向回调兜底入口（当未命中 api.frida.on 时调用）"},
            {"triggerAction", "ctx.triggerAction", "当前触发的快捷键 action（系统分享面板触发时为 'share'）"},
            {"functionId", "ctx.functionId", "当前脚本唯一 ID"},
            {"isScreenLocked", "ctx.isScreenLocked", "触发时是否锁屏"},
            {"foregroundApp", "ctx.foregroundApp", "触发时前台应用信息"},
            {"sharedText", "ctx.sharedText", "分享目标触发：分享进来的文本"},
            {"sharedFiles", "ctx.sharedFiles", "分享目标触发：分享文件/图片的本地路径数组"},
            {"sharedMime", "ctx.sharedMime", "分享目标触发：分享内容的 MIME 类型"},
            // Header comments
            {"@name", "@name ", "脚本名称（写在顶部注释中）"},
            {"@description", "@description ", "脚本描述（写在顶部注释中）"},
            {"main", "function main(ctx) {\n    \n}", "脚本入口函数（优先执行）"},
            {"function main", "function main(ctx) {\n    \n}", "脚本主入口函数"},
            {"function settings", "function settings(ctx) {\n    \n}", "可选脚本自定义设置入口（在脚本列表/编辑器 ··· 菜单中点击「脚本设置」触发）"},
            // JS keywords
            {"var", "var ", "JS 变量声明"},
            {"let", "let ", "JS 块级变量声明"},
            {"const", "const ", "JS 常量声明"},
            {"function", "function name() {\n    \n}", "函数定义"},
            {"if", "if () {\n    \n}", "条件分支"},
            {"else", "else {\n    \n}", "否则分支"},
            {"for", "for (var i = 0; i < len; i++) {\n    \n}", "循环"},
            {"try", "try {\n    \n} catch (e) {\n    api.log(e);\n}", "异常捕获"},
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
            "(\\b(?:api|ctx|triggerAction|functionId|isScreenLocked|foregroundApp)\\b)"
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
                // Show direct primitives (`api.log`, ...) and namespace modules (`api.ui.`, `api.app.`, ...)
                if (!labelLower.startsWith("api.")) {
                    match = false;
                } else {
                    String rest = labelLower.substring(4);
                    int nextDot = rest.indexOf('.');
                    match = (nextDot < 0) || (nextDot == rest.length() - 1);
                }
            } else {
                // Exclude namespace stubs when the user has already typed past the namespace dot
                if (labelLower.endsWith(".") && lower.length() >= labelLower.length()) {
                    match = false;
                } else {
                    match = labelLower.startsWith(lower);
                }
            }
            if (match) {
                CompletionItemKind kind;
                if (label.startsWith("api.") && label.endsWith(".")) {
                    kind = CompletionItemKind.Module;
                } else if (label.startsWith("api.")) {
                    kind = CompletionItemKind.Method;
                } else if (label.startsWith("@")) {
                    kind = CompletionItemKind.Property;
                } else {
                    kind = CompletionItemKind.Keyword;
                }
                SimpleCompletionItem item = new SimpleCompletionItem(
                        label,
                        desc,
                        prefix.length(),
                        commit
                ).kind(kind);
                items.add(item);
            }
        }
        publisher.addItems(items);
    }

    /**
     * Generates a single-source-of-truth API reference string for the AI script generator
     * directly from COMPLETION_ENTRIES so every {@code api.<module>.*} method stays in sync automatically.
     */
    public static String buildAiApiDocs() {
        StringBuilder sb = new StringBuilder();
        for (String[] entry : COMPLETION_ENTRIES) {
            String label = entry[0];
            if (label.startsWith("api.") && !label.endsWith(".") && !isFridaEntry(label)) {
                sb.append("- ").append(entry[1]).append(" : ").append(entry[2]).append('\n');
            }
        }
        sb.append('\n').append(buildUiCheatsheet());
        return sb.toString();
    }

    /** 完整 API 文档（包含 Frida 注入相关 API 与全局符号），供 HTTP API /api/docs?full=1 使用。 */
    public static String buildAllApiDocs() {
        StringBuilder sb = new StringBuilder();
        for (String[] entry : COMPLETION_ENTRIES) {
            String label = entry[0];
            if ((label.startsWith("api.") && !label.endsWith("."))
                    || (label.startsWith("sx.") && !label.endsWith("."))
                    || "function onFrida".equals(label)) {
                sb.append("- ").append(entry[1]).append(" : ").append(entry[2]).append('\n');
            }
        }
        sb.append('\n').append(buildUiCheatsheet());
        return sb.toString();
    }

    /** Compact authoritative specification cheatsheet for the {@code api.ui} dialog engine. */
    public static String buildUiCheatsheet() {
        return "=== api.ui 弹窗引擎字段与事件速查 ===\n"
                + "1. WindowSpec（api.ui.open / show 顶层）:\n"
                + "   position: 'center'|'bottom'|'top'|'fullscreen' | width: 0..1(比例)或>1(dp)或'full' | maxHeight: 0.15..1(默认0.78)\n"
                + "   dim: 0..1(默认0.45) | radius: dp(默认22) | bgColor/bg | theme: 'auto'|'light'|'dark' | animation: 'scale'|'slide_up'|'slide_down'|'fade'|'none'\n"
                + "   cancelOnTouchOutside(默认true) | cancelOnBack(默认true) | cancelable(同时控两者) | interceptClose(默认false: true时拦截遮罩/返回键/action:'close'不自动关窗，改为派发事件)\n"
                + "   excludeFromScreenshot(别名hideInScreenshot/skipScreenshot, 默认false: true时调用 api.screen.capture()/captureRegion()/captureToGallery() 自动透明穿透，不截到弹窗也不留黑块，适合先弹 loading 再截屏降低延迟感知) | secure(默认false: 加系统FLAG_SECURE防录屏)\n"
                + "   page: PageSpec（也可直接把 id/title/subtitle/header/body/footer 扁平写在顶层）\n"
                + "2. PageSpec:\n"
                + "   id | title | subtitle | showBreadcrumb(默认false) | padded(默认true) | hideHeader | preserveScroll(默认自动: push/pop/popTo及同pageId的render自动记忆并恢复scrollY，异pageId重置为0)\n"
                + "   header: { hidden, align:'start'|'center', showBack:'auto'|true|false, divider, actions:[ButtonSpec] }\n"
                + "   body: Component[]（自由嵌套混排） | footer: ButtonSpec[] 或 { layout:'row'|'column'|'end', divider, buttons:[ButtonSpec] }\n"
                + "3. Event 对象（dlg.waitEvent() / api.ui.show() 直接返回原生 JS 对象，关闭返回 null）:\n"
                + "   { type, id, value, source, pageId, depth, path, values }\n"
                + "   - type: 'click' | 'change' | 'submit' | 'back'(子页interceptClose) | 'close_request'(根页interceptClose) | 'timeout'\n"
                + "   - source: 'button' | 'item' | 'header' | 'system' | 'outside' | 'input' | 'switch' | 'slider' | 'select' | 'multi' | 'tabs' | 'rating' | 'search' | 'tag' | 'image' | 'countdown'\n"
                + "   - pageId: 当前栈顶页 id | depth: 当前栈深(1=根页) | path: string[](各页 id||title) | values: { [id]: 原生值 }\n"
                + "4. onChange 主动派发规则:\n"
                + "   - tabs 默认 onChange:true；search 无 target 时默认 onChange:true（有 target 时原生零延迟过滤对应 list，默认不发事件）\n"
                + "   - switch / input / slider / select / multi / rating 默认 onChange:false（仅在点击按钮/提交时随 ev.values 汇总；设 onChange:true 后每次变更立即推送 {type:'change'}）\n"
                + "5. ButtonSpec（footer / header.actions / body.button 通用）:\n"
                + "   id | text | icon('close') | variant: 'primary'(微信绿#07C160白字) | 'secondary'(灰底) | 'danger'(#FA5151白字) | 'outline'(绿框) | 'ghost'(透明)\n"
                + "   bg/bgColor | color/textColor | borderColor | bold | radius(默认12) | weight(row占比) | disabled | disabledReason | visible\n"
                + "   action: 'event'(默认) | 'submit'(先校验全部表单项，不通过自动标红并阻止) | 'back'(弹栈) | 'close'(关窗或触发close_request) | close: true(触发后顺便关窗)\n"
                + "   语义色名通用: 'primary'|'accent'|'green'|'success'|'danger'|'error'|'red'|'warn'|'orange'|'info'|'blue'|'link'|'muted'|'secondary'|'text'|'#RRGGBB'|'#AARRGGBB'\n"
                + "6. item / list / card / search 布局与事件契约:\n"
                + "   - 宽度对齐: body 顶层所有块级组件（item/switch/kv/card/list/search/input/decimal/textarea/button 等）统一 100% 占满内容区宽度并对齐左右基准线；独立顶层 item/switch 自动带统一卡片底\n"
                + "   - card 融合: item 与 switch 放入 {type:'card', children:[...]} 时自动去掉各自外框，共用 card 圆角容器、统一内边距与行间细分割线\n"
                + "   - list: 支持 items（兼容 children）、searchItems（可选独立搜索数据源：搜索词为空时展示 items，有搜索词时切换为匹配 searchItems，清空秒回 items）、deepSearch（默认 true：未传 searchItems 且 items 含 children 时，搜索原生递归穿透任意层级子项并自动补上级路径副标题）、autoPush（默认 true；设 false 时保留 children 供深层搜索，但点击父项派发 click 事件交给脚本自行 push）、id、dividers、card、emptyText\n"
                + "   - list 事件契约: 点击列表项时，若条目定义了 id 则派发 ev.id=item.id、ev.value=item.value；若条目无 id 则派发 ev.id=list.id、ev.value=item.value；条目可选 keywords 字段供拼音/别名匹配\n"
                + "   - list 局部刷新: dlg.patch(listId, { items, searchItems?, emptyText? }) 原地替换列表行且绝不重建搜索框（不丢焦点/键盘），适合异步/自定义搜索与 Tab 切列表\n"
                + "   - search: {type:'search', id?, placeholder?, value?, target:'<listId|selectId|multiId>'} 指向对应组件 id 实现零延迟原生实时过滤（也可在 select/multi 上直接设 searchable:true）\n"
                + "   - item 样式: id|title|subtitle|right|badge|badgeColor|checked|chevron|danger|disabled|clickable|value|close|titleColor/color|titleBold/bold|titleItalic|titleUnderline|titleStrike|subtitleColor/Bold/Italic|rightColor/Bold/Italic|children/page（全部文案支持 HTML <b><i><u><s><font color>）\n"
                + "7. 表单控件要点（可用于首页或 dlg.push 子页）:\n"
                + "   - input/password/number/decimal/textarea: 支持 id|label|value|placeholder/hint|required|min|max|maxLength|error|autoFocus(push子页自动拉起键盘)|showClear|minLines|maxLines(textarea滚动不冲突)|onChange\n"
                + "   - select: 支持 id|label|options|value|style('list'|'chips')|searchable|searchHint|onChange(设true点选即派发change)|close\n"
                + "   - multi: 支持 id|label|options|value(数组/逗号)|style('list'|'chips')|showCount(设true自动同步当前页标题为 原标题（已选 N）)|maxSelect|searchable|searchHint|onChange\n"
                + "8. DialogSession 句柄方法:\n"
                + "   waitEvent(timeoutMs?) | render(page) | update(page) | patch(id, props) | push(page) | pop(n?) | popTo(pageIdOrDepth)\n"
                + "   getValues() | setValue(id, val) | getDepth() | getPageId() | getPath() | setTitle(title, subtitle?) | setProgress(cur, label?, max?) | setLoading(text, subtext?) | setExcludeFromScreenshot(bool) | toast(msg) | isOpen() | close()\n"
                + "   注: patch(id, props) 同时适用于 body 组件与 footer/header 按钮（如 text/value/error/disabled/visible/bg/color/variant/title/right/checked）。\n";
    }

    /**
     * Frida 注入相关 API（api.frida.*、注入脚本内的 sx.* 以及 onFrida）不提供给 AI 生成：
     * AI 在 App 内无法获知其他 App 的源码/类结构，无法写出可用的注入处理脚本，仅在编辑器补全中保留供手动使用。
     */
    private static boolean isFridaEntry(String label) {
        return label != null && (label.startsWith("api.frida") || label.startsWith("sx.") || "function onFrida".equals(label));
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
