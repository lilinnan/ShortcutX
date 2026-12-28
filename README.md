# ShortcutX

基于 **MIUI / HyperOS** 系统框架（`miui-services.jar` → `com.miui.server.input.util.ShortCutActionsUtils#triggerFunction`）的 **Xposed / LSPosed** 快捷键自定义模块。

内置 **Mozilla Rhino ES6** 脚本引擎、**Sora Editor** 代码编辑器、**Kyant0/AndroidLiquidGlass** 克制磨砂玻璃（Liquid Glass）UI、**AI 脚本工作室**、**Frida 注入（调用其他 App 功能）**以及 **150+ 个模块化系统/自动化 API**，可为任意物理按键或手势绑定高度自定义的 JavaScript 逻辑。

- **包名**：`com.lilinnan.shortcutx`
- **当前版本**：`v1.0.0`（`versionCode = 100`）
- **开源协议**：[MIT License](LICENSE)
- **实机验证**：`Xiaomi/madrid`（Android 17 / API 37 / HyperOS `OS4.0.100.1.XEOCNXM`）
- **Hook 目标**：包名 `android`（`system_server`），类 `com.miui.server.input.util.ShortCutActionsUtils`，方法 `triggerFunction(String, String, Bundle, boolean, String)`（兼容旧版 4 参重载）

---

## 核心特性

### 1. 精准拦截与高级触发规则
- **双模式 SettingsProvider 拦截**：
  - **直接模式**：向原生 `Settings.System` key 写入 `shortcutx_*` 或 `shortcutx:*`。
  - **覆盖模式**（UI 默认）：写入 `Settings.System["shortcutx_" + action]`，兼容 `MiAiKeyRuleV2`（AI 键）、`VolumeDownKeyRule` 等会校验原生值的规则。
- **根源过滤松手事件**：自动拦截并忽略 `power_up` / `extra_key_action == 1` 的抬手事件，解决长按电源键配置为小爱同学时触发两次的问题。
- **快捷键级高级规则**：
  - **锁屏保护开关**：按快捷键单独控制是否允许锁屏触发。
  - **前台 App / Activity 专属分流**：优先匹配精确的 `包名/Activity`（支持 `pkg/.SubActivity` 简写），未命中再回退到包名规则。
  - **快捷键级黑名单**：支持在指定 App 或 Activity 中完全不触发该快捷键。
  - **可视化多合一快捷菜单**：勾选多个脚本，按下即弹出毛玻璃选择菜单。
- **App / Activity 选择器**：
  - `AppPickerActivity.java`：带真实图标、包名、实时搜索、桌面/全部应用切换、以及 Activity 列表点选（已声明 `QUERY_ALL_PACKAGES`）。
  - `ActivityCaptureService.java`：可拖拽悬浮胶囊，切到任意目标页面点击即可自动捕获精确的 `包名/Activity`。

### 2. 强制 `function main(ctx)` 脚本规范 & Rhino 引擎
- 每个脚本必须定义入口函数 **`function main(ctx)`**，方便自由拆分辅助函数模块：
  ```javascript
  // @name 示例脚本
  // @description 截取当前屏幕并发送到钱迹 AI 记账

  function main(ctx) {
      api.log("触发: " + ctx.triggerAction + ", 锁屏: " + ctx.isScreenLocked);
      var path = api.screen.capture();
      if (path) {
          api.app.shareImage(
              "com.mutangtech.qianji",
              "com.mutangtech.qianji.auto.ocr.OcrShareActivity",
              path
          );
      }
  }
  ```
- `ctx` 包含：`triggerAction`、`functionId`、`isScreenLocked`、`foregroundApp`；通过系统分享面板触发（`triggerAction == "share"`）时还包含 `sharedText`（分享文本）、`sharedMime`（MIME）、`sharedFiles`（分享文件/图片已复制到 App 缓存的本地路径数组）。
- **分享目标**：任意 App 点「分享」→ 选择「用 ShortcutX 脚本处理」→ 勾选要运行的脚本即可把分享内容交给脚本处理（支持 `ACTION_SEND` 文本/图片/任意文件与 `ACTION_SEND_MULTIPLE` 多文件）。
- 脚本元数据通过顶部注释 `// @name ...` 与 `// @description ...` 自动解析，脚本 ID 由系统自动生成（`shortcutx_fn_<8位UUID>`）。
- 引擎基于 **Mozilla Rhino `1.7.15`（`VERSION_ES6` 解释模式）**，支持 ES5/大部分 ES6 标准 API（`JSON`、`Math`、`Date`、`RegExp`、`Map`、`Set`、箭头函数、模板字符串、`let/const` 等）。

### 3. 专业代码编辑器（Sora Editor）
- 基于 `io.github.Rosemoe.sora-editor:editor:0.23.6` 打造的纯代码全屏编辑器 `ScriptEditorActivity.java`。
- 支持语法高亮、固定行号、撤销/重做、符号快捷栏、导出 `.js`、以及**底部迷你运行控制台**（耗时 `ms`、`api.log()` 输出、报错自动跳行）。
- 实时自动补全覆盖全部 **120+ 个 `api.*` 方法**（严格前缀匹配，支持点选工具栏 `api.` 主动触发补全）。
- 运行日志 Tab 点击带行号的异常记录可直接跳转到编辑器对应行。

### 4. AI 脚本工作室（与脚本存储完全隔离）
- 独立 **「设置」** Tab 配置 OpenAI 兼容接口（内置 **DeepSeek V3 / R1**、OpenAI、Gemini 兼容、SiliconFlow 一键预设），支持连通性测试；AI 请求有独立超时：连接 15 秒、响应等待默认 120 秒（可在设置中调整 10–600 秒）、总超时上限 = 连接 + 响应，超时 / HTTP 错误统一返回 `【AI错误】...` 明确原因。
- **安全隔离**：AI 配置存储在独立的私有 `AiConfigStore.java`（`shortcutx_ai_config`），脚本调用 `api.store.get()` **无法读取** API Key。
- **单一数据源同步**：`JsEditorLanguage.java` 的 `buildAiApiDocs()` 直接从补全表生成完整 API 清单注入 AI 提示词。
- 支持在 **「脚本」** Tab 点 **`✦ AI 生成`** 新建脚本，以及在**编辑页面**点 **`✦ AI`** 直接修改当前脚本（均配备旋转极光光环 + 呼吸星芒动画）。

### 5. 后台防冻结与免悬浮窗弹窗
- **临时前台服务保活**：`ScriptRunnerService.java` 在执行脚本期间临时 `startForeground()`（`specialUse` + `IMPORTANCE_MIN` 静默通知）并持有 `PARTIAL_WAKE_LOCK`，防止等待 AI 响应或播报 TTS 时被 HyperOS `SmartPower` / Doze 冻结，执行完立即自动退出。
- **免悬浮窗权限声明式弹窗引擎（`api.ui`）**：`OverlayDialogActivity.java` + `com.lilinnan.shortcutx.dialog.*` 提供新一代声明式组件树与会话式弹窗引擎，支持 `center`/`bottom`/`top`/`fullscreen` 形态、多实例弹窗栈叠加、28+ 组件自由混排、原地 `patch`/`render`、多页 `push`/`pop` 以及 `api.ui.alert/confirm/prompt/choose/sheet/pick/multiPick/form/loading/progress/result/text/image/countdown` 快捷方法。
- **后台启动 Activity 绕过 BAL**：`shareImage` / `shareText` / `openUrl` / `startApp` / `startActivity` 优先通过 `su -c am start` 拉起，退出 App 后也能稳定拉起钱迹等第三方应用。

### 7. Frida 注入：调用其他 App 的功能（LSPosed 进程内运行时）
- 思路参考 [com.fuck.iab (FKIAB)](https://github.com/Xposed-Modules-Repo/com.fuck.iab)：**不重打包、不卸载目标 App**，由 LSPosed 作用域把 ShortcutX 的代码加载进目标 App 进程，再把内置的 `libfrida-gadget.so`（Frida 17.32.3，arm64）解压到目标 App 私有 `code_cache/shortcutx_frida/` 并 `System.load()`。
- Frida 17 起不再内置 Java 桥，项目已内联编译好的 `frida-java-bridge 7.1.0`（`assets/frida_java_bridge.js`），注入脚本中可直接 `Java.use(...)` / `Interceptor` / `NativeFunction`。
- 目标 App 启动时通过显式广播 `FRIDA_NEED_SCRIPT` → ShortcutX `FridaScriptReceiver` 获取该包的注入脚本；
- 通信链路全程使用显式广播 + 文件信箱双通道（目标 App **无需 INTERNET 权限**）：
  - **前台快路径**：`FRIDA_CMD` 广播 → 脚本执行 → `FRIDA_REPLY` 广播，每次调用带随机令牌校验；
  - **后台兜底（HyperOS Greezer / Android 14+ 会拦截发往后台应用的广播）**：ShortcutX 通过 Root（`su --mount-master`，绕过应用独立挂载命名空间）写入目标 App 的 `code_cache/shortcutx_frida/cmd.json`，注入脚本每 70ms 轮询并写回 `reply_<id>.json`，同时每 5 秒写 `alive.json` 心跳；
  - 脚本内 `sxExport("名字", fn)` 注册处理函数，`sxNotify()` 弹通知/写日志，`sxLog()` 写日志；早期加载错误写入 `code_cache/shortcutx_frida/bridge.log`。
- 目标 App 退到后台后只要进程还存活即可继续 `api.frida.call`；若 App 被划掉/强杀或息屏深度冻结，请先 `api.app.start(pkg)` 再调用。
- AI 脚本生成（`AiGenerateActivity` / `buildAiApiDocs()`）**不包含** Frida 相关 API：AI 在 App 内无法获取其他 App 的源码/类结构，`api.frida.*` 与 `sxExport/sxNotify/sxLog` 仅在编辑器中保留补全供手动编写。
- 使用前提：在 **LSPosed / Vector 管理器**中把目标 App 勾选进 **ShortcutX 的作用域**（默认作用域仍为 `android`/系统框架，不影响现有快捷键 Hook）；修改脚本后需重启目标 App 生效。

### 6. 克制磨砂玻璃 UI（Liquid Glass）& 导航体验
- 基于 **Jetpack Compose + `io.github.kyant0:backdrop` + `capsule`** 的悬浮实时模糊底栏与顶栏，结合 `AuroraBackgroundView` 呈现沉稳克制的**浅色雪白 / 深色黑曜石**双主题质感。
- **16 套自适应主题色**：在「设置 → 主题色」提供 16 套浅/深色自适应配色（翡翠绿、森林绿、薄荷青、青碧、湖蓝、天青蓝、克莱因蓝、靛青、鸢尾紫、薰衣草、绯红、珊瑚红、琥珀橙、暖金、陶土棕、石墨灰），切换即时生效且全 App（含底部 Tab、开关、滑块、按钮与 `api.ui` 弹窗）统一联动。
- **Fragment + ViewPager2 流畅导航**：四个主页面各自独立持有滚动容器，支持跟手横滑切换与统一的跨页方向滑入动画，并自动保持页面状态（`singleTop` + `onSaveInstanceState`）。
- **统一架构与独立设置页**：全屏页面统一继承 `BaseActivity`（集中管理 edge-to-edge、`WindowInsets.ime` 键盘顶起与主题同步）；「主题色」、「AI 模型」、「本机 API」、「备份与恢复」均拥有独立的二级设置页面。
- 支持 **URL / GitHub / Gist 导入与一键更新**、**导出 `.js`**、**整套 JSON 备份/恢复**、**内置模板**、**搜索过滤**、**反向绑定显示**及**环境状态检测**。

---

## 目录结构

```text
app/src/main/java/com/lilinnan/shortcutx/
├── BaseActivity.java            # 全屏页面基类（统一 edge-to-edge、IME 与主题同步）
├── MainHook.java                # Xposed 入口（system_server Hook + 作用域内其他 App 委托 FridaRuntime）
├── FridaHub.java                # Frida 桥接（ShortcutX 进程侧：广播快路径 + Root 文件信箱兜底 + 调用等待）
├── FridaScriptReceiver.java     # 向目标 App 下发注入脚本（FRIDA_NEED_SCRIPT → FRIDA_SCRIPT）
├── api/                         # 13 个模块化宿主 API（ai/app/clipboard/device/frida/fs/media/net/screen/shell/store/util）
├── data/                        # 脚本、规则、AI 配置存储与触发源清单
├── dialog/                      # 声明式弹窗引擎（api.ui）
├── frida/                       # Frida 运行时与脚本构建/存储
├── ui/
│   ├── ThemeManager.java        # 设计令牌、深浅色与 16 套主题色管理
│   ├── AuroraBackgroundView.java# 极简双主题背景画布
│   ├── LiquidGlassRimDrawable.java # 顶部微弱细边高光表面
│   ├── UiKit.java               # 共享 UI 组件库
│   ├── GlassDialog.java         # 内置毛玻璃菜单/确认/输入弹窗
│   ├── TabPageFragment.java     # 主界面 Fragment 页面容器
│   ├── *TabRenderer.java        # 快捷键 / 脚本 / 日志 / 设置 四栏渲染器
│   ├── JsEditorLanguage.java    # 语法高亮 + 自动补全 + AI API 文档单一数据源
│   └── liquid/                  # Compose Liquid Glass 壳层与交互控件
├── MainActivity.java            # 主界面（FragmentActivity + ViewPager2 + 悬浮玻璃导航栏）
├── SettingsDetailActivity.java  # 独立设置子页（主题色 / AI 模型 / 本机 API / 备份与恢复）
├── TriggerConfigActivity.java   # 快捷键规则编辑页
├── ScriptEditorActivity.java    # Sora Editor 全屏编辑器 + 迷你控制台
├── AiGenerateActivity.java      # AI 生成 / 修改脚本工作室
├── AppPickerActivity.java       # 带图标/搜索的 App & Activity 选择器
├── ActivityCaptureService.java  # 可拖拽悬浮窗捕获当前前台 Activity
├── OverlayDialogActivity.java   # 免权限透明毛玻璃弹窗（api.ui）
├── ScriptDispatchProvider.java  # ContentProvider 接收调度并转发给前台服务
├── ScriptRunnerService.java     # 临时前台服务 + WakeLock + 规则/黑名单路由
├── ScriptEngine.java            # Mozilla Rhino JS 引擎（强制 main(ctx) 入口）
├── ScriptApi.java               # 宿主机 API 聚合入口
└── ScreenshotFileProvider.java  # 截图文件 content:// URI 共享
```

---

## 模块化 API 分类概览（150+）

顶层仅保留 5 个最基础原语：`api.log`、`api.toast`、`api.sleep`、`api.sleepUntil`、`api.getScriptId`；其余按领域归属到 13 个模块化子对象：

| 命名空间 | 代表方法 |
| --- | --- |
| `api.ui` | `open`, `show`, `alert`, `confirm`, `prompt`, `choose`, `sheet`, `pick`, `multiPick`, `form`, `pickDate/Time/DateTime`, `pickColor/Slider/Rating`, `loading`, `progress`, `result`, `text`, `image`, `countdown`, `closeAll` |
| `api.app` | `start`, `startActivity`, `openUrl`, `openSettings`, `openInfo`, `openCamera`, `dial`, `shareText`, `shareImage`, `forceStop`, `killBackground`, `current`, `foreground`, `copyActivity`, `last`, `installed`, `name`, `list`, `pick`, `runScript`, `getPowerPolicy`, `setPowerPolicy`, `isNoRestrict`, `setNoRestrict`, `noRestrictList`, `acquireKeepAlive`, `restoreKeepAlive`, `thaw` |
| `api.screen` | `capture`, `captureRegion`, `captureToGallery`, `size`, `orientation`, `isOn`, `isLocked`, `wake`, `lock`, `tap`, `swipe`, `key`, `inputText`, `home`, `back`, `recents`, `splitScreen`, `expandNotifications`, `expandQuickSettings`, `imageSize`, `resizeImage`, `cropCenter`, `imageToBase64` |
| `api.net` | `get`, `post`, `upload`, `ping`, `isAvailable`, `type`, `ip`, `wifiSsid`, `parseUrl` |
| `api.ai` | `chat` |
| `api.store` | `get`, `set`, `remove`, `clear`, `keys` |
| `api.fs` | `read`, `write`, `delete`, `exists`, `size`, `list` |
| `api.clipboard` | `get`, `set`, `setImage`, `setHtml` |
| `api.device` | `battery`, `isCharging`, `memory`, `freeStorageMB`, `lightSensor`, `torch`, `toggleTorch`, `brightness`, `setBrightness`, `refreshRate`, `setRefreshRate`, `screenTimeout`, `setScreenTimeout`, `setRotationLock`, `setDarkMode`, `setWifi`, `isWifiOn`, `setData`, `setBluetooth`, `isBluetoothOn`, `bluetoothDevices`, `setAirplaneMode`, `isAirplaneMode`, `setDnd`, `vibrate`, `vibratePattern`, `notify`, `notifications`, `cancelNotifications`, `setAlarm`, `startTimer`, `getSetting`, `putSetting`, `reboot`, `softReboot` |
| `api.media` | `playPause`, `next`, `prev`, `isPlaying`, `volume`, `setVolume`, `isMuted`, `setRingerMode`, `isHeadsetConnected`, `speak`, `beep`, `playAudio` |
| `api.shell` | `exec`, `execMaster` |
| `api.frida` | `check`, `setScript`, `getScript`, `removeScript`, `status`, `list`, `call`（注入脚本内：`sxExport`, `sxNotify`, `sxLog`） |
| `api.util` | `now`, `dateTime`, `uuid`, `randomInt`, `hash`, `base64Encode/Decode`, `urlEncode/Decode`, `regexMatch/Replace`, `jsonPretty` |

---

## 支持的快捷键触发源（36 个）

- **单键规则（10）**：`long_press_power_key`, `double_click_power_key`, `five_click_power_key`, `long_press_home_key`, `long_press_back_key`, `long_press_menu_key`, `double_click_home`, `double_click_volume_down`, `long_press_camera_key`, `long_press_shortcut_key`
- **AI 键（3）**：`click_mi_ai_key`, `double_click_mi_ai_key`, `long_press_mi_ai_key`
- **组合键（6）**：`key_combination_power_back`, `key_combination_power_home`, `key_combination_power_menu`, `key_combination_power_volume_down`, `key_combination_volume_down_menu`, `key_combination_menu_back`
- **手势规则（12）**：`back_double_tap`, `back_triple_tap`, `fingerprint_double_tap`, `three_gesture_down`, `three_gesture_up`, `three_gesture_long_press`, `two_gesture_long_press`, `double_knock`, `knock_gesture_v`, `knock_slide_shape`, `knock_vertical_slid`, `knock_long_press_horizontal_slid`
- **其他（5）**：`camera_mr`, `keyboard`, `keyboard_fn`, `proximity_sensor`, `stabilizer`

---

## 构建与部署

```powershell
$env:JAVA_HOME = "<JDK21_PATH>"
$gradle = "<GRADLE_8.10.2_PATH>\bin\gradle.bat"
& $gradle assembleDebug --no-daemon
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### 首次使用清单
1. 在 **LSPosed** 中启用 **ShortcutX**（作用域为 `android` / 系统框架）并软重启一次。
   - 若要使用 Frida 注入调用其他 App 的功能，还需在 LSPosed 作用域中额外勾选那些目标 App。
2. 在 **KernelSU / Magisk** 中授予 `ShortcutX` **Root 权限**（用于截屏、BAL 绕过、`am start` 与系统控制）。
3. 将 `ShortcutX` 的 HyperOS **省电策略** 设为 **无限制**（不是 AOSP 的电池优化白名单）：可直接点击 ShortcutX 首页「环境状态检测」中的「省电限制」标签一键加入（需要 Root），或在系统「应用信息 → 省电策略 → 无限制」中设置。HyperOS 的 GreezeManager 依据系统设置 `MILLET_NO_RESTRICT_APP` 决定是否冻结应用；未加入时，App 退到后台后执行 AI 请求等耗时脚本会被冻结，直到重新打开 App 才继续。并允许通知权限。
4. 若使用 `✦ AI 生成`，前往 **设置** 选择预设（如 DeepSeek）、填入 API Key 并保存。

---

## 开放 API（供 AI / 电脑端接入）

ShortcutX 进程内提供仅监听 `127.0.0.1:18765` 的本机 HTTP JSON API（前台服务 `ApiServerService` 保活，默认启用，可在「设置 → 开放 API」启停/设置访问令牌 `X-ShortcutX-Token`）。

```bash
adb forward tcp:18765 tcp:18765
curl -s http://127.0.0.1:18765/api/ping
```

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/ping` | 健康检查 |
| GET | `/api/docs`（`?full=1` 含 Frida） | API 文档（默认给 AI 的版本**不含** Frida） |
| GET | `/api/templates` | 内置模板 |
| GET / POST | `/api/scripts` | 列出 / 新建脚本 `{name?, description?, code, id?}` |
| GET / PUT / DELETE | `/api/scripts/{id}` | 读取 / 更新 / 删除脚本 |
| POST | `/api/scripts/{id}/run` | 运行已保存脚本并返回 `{ok, elapsedMs, output, error, errorLine}` |
| POST | `/api/run` | 试运行临时脚本（不保存） |
| GET / DELETE | `/api/logs` | 最近日志（`?limit=50`）/ 清空 |

PC 端 Claude Code 技能：`.claude/skills/shortcutx-script/SKILL.md`（自动按规范生成脚本、通过上述 API 部署并试运行调试）。

---

## Frida 注入：调用其他 App 的功能

> 仅用于你拥有或获授权调试的应用。注入会改变目标 App 进程运行环境，请自行确认合规性。

### 工作流程
1. 在 **LSPosed** 中把目标 App 加入 **ShortcutX** 的作用域。
2. 在 ShortcutX 脚本中调用 `api.frida.setScript(pkg, handlerJs)` 保存注入脚本（存于 ShortcutX 私有存储）。
3. 启动目标 App（`api.app.start(pkg)` 或手动打开）：`FridaRuntime` 在 `Application.attachBaseContext` 阶段向 ShortcutX 拉取脚本，将内置 `libfrida-gadget.so` 释放到目标 App 的 `code_cache/shortcutx_frida/` 并加载，脚本随即执行。
4. 在 ShortcutX 脚本中调用 `api.frida.call(pkg, "处理函数名", [参数...], 超时毫秒)`，直接返回原生 JS 对象 `{id, ok, result|error}`。
5. `api.frida.status(pkg)` / `api.frida.list()` 可查看运行状态与已注册处理函数；设置页「Frida 注入」卡片可查看/移除已配置的 App。

### 示例
```javascript
// ===== ShortcutX 侧脚本（function main(ctx) 内）=====
var PKG = "com.example.app";

// ① 注入到目标 App 进程内的 Frida 处理脚本（首次配置 / 修改后需重启目标 App）
var handler = [
    'sxExport("getToken", function () {',
    '    var Util = Java.use("com.example.app.Util");',
    '    return String(Util.getToken());',
    '});',
    'sxExport("callStatic", function (cls, method, sig, args) {',
    '    var C = Java.use(cls);',
    '    var impl = C[method].overload.apply(C[method], sig || []);',
    '    return String(impl.apply(impl, args || []));',
    '});',
    'sxNotify("处理脚本已加载");'
].join("\n");
api.log(JSON.stringify(api.frida.setScript(PKG, handler)));

// ② 启动目标 App，等待注入脚本就绪（hello 事件上报 alive=true）
api.app.start(PKG);
for (var i = 0; i < 20; i++) {
    var st = api.frida.status(PKG);
    if (st && st.alive) break;
    api.sleep(300);
}

// ③ 调用目标 App 内部方法（直接返回原生 JS 对象）
var r = api.frida.call(PKG, "getToken", [], 5000);
api.log("getToken => " + JSON.stringify(r));
```

### 注入脚本可用的全局能力
| 名称 | 说明 |
| --- | --- |
| `Java` | `frida-java-bridge 7.1.0`：`Java.use` / `Java.perform` / `Java.registerClass` / `Java.choose` 等（与常规 Frida Java 脚本一致） |
| `sxExport(name, fn)` | 注册处理函数，参数由 `api.frida.call(pkg, name, args)` 的数组展开传入，返回值需可 `JSON.stringify`（否则回退为 `String(result)`） |
| `sxNotify(text)` | 在 ShortcutX 中弹出 Toast 并写入运行日志 |
| `sxLog(text)` | 写入 logcat（tag `ShortcutX-Frida`）与 `bridge.log` |
| Frida 原生 API | `Interceptor`、`NativeFunction`、`NativePointer`、`Memory`、`Module`、`Process`、`setInterval` 等 |

### 注意事项 / 已知限制
- 仅支持 **arm64-v8a** 设备与目标 App 主进程；目标 App 每次启动都会重新释放并加载 Gadget（等待上限 1.8 秒，超时不影响 App 正常启动；后台 `api.frida.call` 兜底通道需要 ShortcutX 拥有 Root 权限）。
- 注入脚本会在目标 App 的 `Application.onCreate` 之前开始执行；需要 Application 上下文时请按示例通过 `sxExport` 处理函数（启动完成后）再访问。
- 不会修改目标 App 的 APK 或签名；需要给目标 App 配置脚本（`api.frida.setScript`）并在 LSPosed / Vector 作用域中勾选它。
- 目标 App 在后台时：HyperOS Greezer 会拦截发往后台应用的广播，此时自动走 Root 文件信箱通道（延迟约 0.3~0.8 秒）；若目标 App 进程被系统冻结，可先调用 `api.app.acquireKeepAlive(pkg)` / `api.app.thaw(pkg)` 临时放开并解冻，若进程已被杀死则需先 `api.app.start(pkg)` 唤起。
- 若目标 App 有较强的反调试 / Root / Xposed 检测，注入可能被拦截或导致其退出；少数加固 App 可能无法运行脚本。
- 注入脚本（含 Java 桥）通过 `ContentProvider.openFile`（`ParcelFileDescriptor`）以 `content://` URI 流式下发，不受 Binder 512KB 大小限制（HTTP API 单次请求上限 8MB）。

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
