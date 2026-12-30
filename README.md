# ShortcutX

基于 **HyperOS / MIUI** 系统框架（`miui-services.jar` → `com.miui.server.input.util.ShortCutActionsUtils#triggerFunction`）的 **Xposed / LSPosed** 快捷键自动化模块（面向 **Android 15+ / API 35+**）。

内置 **Mozilla Rhino ES6** 脚本引擎、**Sora Editor** 代码编辑器、**Material 3 + Kyant0 Liquid Glass** 现代极简界面、**Streamable HTTP MCP 服务器**、**AI 脚本工作室**、**Frida 双向注入运行时**，以及 **160+ 个模块化系统/网络/自动化 API**，可为任意物理按键、手势或系统分享入口绑定可编程的 JavaScript 工作流。

- **包名**：`com.lilinnan.shortcutx`
- **目标平台**：Android 15+（API 35+）/ HyperOS
- **开源协议**：[MIT License](LICENSE)
- **实机验证**：`Xiaomi/madrid`（Android 17 / API 37 / HyperOS `OS4.0.100.1.XEOCNXM`）
- **Hook 目标**：包名 `android`（`system_server`），类 `com.miui.server.input.util.ShortCutActionsUtils`，方法 `triggerFunction`

---

## 核心特性

### 1. 精准拦截与高级触发规则
- **双模式 SettingsProvider 拦截**：
  - **直接模式**：向原生 `Settings.System` key 写入 `shortcutx_*` 或 `shortcutx:*`。
  - **覆盖模式**（默认）：写入 `Settings.System["shortcutx_" + action]`，兼容 `MiAiKeyRuleV2`（AI 键）、`VolumeDownKeyRule` 等校验原生值的规则。
- **过滤抬手误触**：自动忽略 `power_up` / `extra_key_action == 1` 松手事件，避免长按电源键重复触发。
- **快捷键级高级规则**：
  - **锁屏保护开关**：按触发源独立控制是否允许锁屏触发。
  - **前台 App / Activity 专属分流**：优先匹配精确的 `包名/Activity`（支持 `pkg/.SubActivity` 简写），未命中再回退包名规则。
  - **快捷键级黑名单**：在指定 App 或 Activity 中完全屏蔽触发。
  - **可视化多合一快捷菜单**：勾选多个脚本，触发后直接弹出选择菜单。
- **App / Activity 选择器**：`AppPickerActivity`（图标/搜索/Activity 点选）与 `ActivityCaptureService`（悬浮胶囊一键捕获前台 `包名/Activity`）。

### 2. 脚本运行时、模块系统与生命周期
- **头部元信息注解**（放在脚本顶部前 40 行连续 `//` 注释中）：
  - `// @name <名称>`、`// @description <简介>`（别名 `@desc`）
  - `// @module`：将脚本声明为**可复用模块**。模块不可单独运行，通过 CommonJS `exports` / `module.exports` 导出能力，供其他脚本按模块 ID 导入：`var mod = require("模块ID")`。
  - `// @keepAlive <pkg1, pkg2>`（别名 `@unfreeze`、`@noRestrict`）：框架自动托管目标 App 的 HyperOS 省电无限制与解冻（异步启动、按需等待、引用计数，脚本结束/异常/停止时自动精确恢复原状；导入模块声明的 `@keepAlive` 同样自动生效）。
  - `// @reentrant`（别名 `@concurrent`、`@allowConcurrent`）：显式声明允许同一脚本并发重入多开。默认同一脚本禁止重复运行，触发时会提示正在运行；不同脚本天然支持同时运行、同时独立弹窗。
- **标准入口与停止清理**：
  - `function main(ctx)`：普通脚本入口（`ctx` 含 `triggerAction`、`functionId`、`isScreenLocked`、`foregroundApp`、`sharedText`、`sharedMime`、`sharedFiles`）。
  - `function settings(ctx)`：可选脚本设置入口（在脚本菜单「脚本设置」中打开）。
  - `function onStop(ctx)` / `api.onStop(fn)`：用户在通知栏点击「停止」或通过 MCP `stop_script` 停止脚本时触发（3 秒受控清理窗口），框架自动中断睡眠、子进程、HTTP 连接与弹窗，并启用静默停止闸门阻止残留失败/取消弹窗弹出。
- **Rhino `1.7.15`（`VERSION_ES6` 解释模式）**：支持 ES6 常用语法、编译字节码缓存与 CommonJS 模块缓存。

### 3. 免悬浮窗声明式弹窗引擎（`api.ui`）
- **按脚本隔离的单宿主多层栈**：`OverlayDialogActivity` 采用 `documentLaunchMode="intoExisting"` + `shortcutx://dialog/<runToken>`，同一脚本内的连续切换（`loading -> 编辑页`）与叠加弹窗（主弹窗之上叠确认/加载框）复用同一宿主 Activity，零闪烁、无竞态；多个不同脚本并发运行时各自拥有独立窗口与最近任务卡片。
- **全屏压黑与丝滑动画**：全屏覆盖状态栏、挖孔区与底部导航条，首帧提交后同步触发 GPU 缩放上浮入场/退场动画；叠加弹窗自动收窄宽度以呈现清晰主次层级。
- **后台最小化与状态栏直达恢复**：支持 `dlg.minimize()` / `api.ui.minimize()` 将脚本弹窗退回后台（直返上一个 App），通过 `dlg.isForeground()` 感知前后台状态；运行中通知使用直达 Activity `PendingIntent`，点击通知或最近任务卡片均可立即恢复界面。
- **动态截屏可见性**：支持 `excludeFromScreenshot: true` 以及运行时动态 `dlg.setExcludeFromScreenshot(bool)` / `api.ui.setExcludeFromScreenshot(bool)`（实时切换 SurfaceControl `SKIP_SCREENSHOT` 与 HyperOS 窗口标志）。
- **28+ 声明式组件与快捷方法**：支持多页导航栈 `push`/`pop`/`popTo`、`render`/`patch`、`pollEvent`/`clearEvents`、`withLoading` 作用域加载框，以及 `alert`/`confirm`/`prompt`/`choose`/`sheet`/`pick`/`multiPick`/`form`/`pickDate/Time/DateTime`/`pickColor/Slider/Rating`/`loading`/`progress`/`result`/`text`/`image`/`countdown`。

### 4. MCP 协议接入（面向 AI Agent 与电脑端开发）
ShortcutX 内置标准 **Streamable HTTP MCP 服务器**（JSON-RPC 2.0，协议版本 `2025-03-26` / `2024-11-05`，Bearer Token 鉴权，监听 `127.0.0.1:18765/mcp`），取代旧版自定义 REST API：

```bash
adb forward tcp:18765 tcp:18765
adb shell content call --uri content://com.lilinnan.shortcutx.provider --method start_mcp
```

命令会立即拉起 MCP 服务并返回 `url`、`token` 以及可直接粘贴到任意 MCP 客户端（Claude Code / Cursor / Codex 等）的 `mcpConfigJson`：

```json
{
  "mcpServers": {
    "shortcutx": {
      "type": "http",
      "url": "http://127.0.0.1:18765/mcp",
      "headers": {
        "Authorization": "Bearer sx_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
      }
    }
  }
}
```

- **MCP Tools**：`list_scripts`、`get_script`、`save_script`、`delete_script`、`run_script`、`stop_script`、`list_running_scripts`、`run_adhoc`、`get_logs`、`clear_logs`、`get_api_docs`、`list_templates`、`frida_list`、`frida_get_script`、`frida_set_script`、`frida_delete_script`、`frida_reload`、`frida_call`、`frida_simulate_callback`。
- **MCP Resources**：`shortcutx://docs/api`（完整 JDK 风格 API 文档）、`shortcutx://docs/ui`、`shortcutx://scripts`、`shortcutx://logs`。
- 完整 API 手册见 [`docs/API_REFERENCE.md`](docs/API_REFERENCE.md)（与 `ApiDocRegistry.java`、编辑器补全及 MCP `get_api_docs` 单一数据源同步）。

### 5. 现代 Material 3 界面 + Liquid Glass 悬浮底栏
- 采用 **Material 3 / Material You** 色阶体系搭配 **Jetpack Compose + Kyant0 Liquid Glass** 悬浮玻璃底栏，支持浅色 / 深色双主题与 16 套自适应主题色，全 App 与 `api.ui` 弹窗联动生效。
- 四个主 Tab（快捷键 / 脚本 / 日志 / 设置）采用 `Fragment + ViewPager2` 独立滚动容器；脚本详情弹窗集中展示 ID、类型、导入方式、并发重入、框架保活、运行状态与已绑定快捷键。
- 内置 **Sora Editor** 全屏代码编辑器（语法高亮、自动补全、迷你运行控制台、日志错误跳行）与 **AI 脚本工作室**（密钥独立存储，脚本不可访问）。

### 6. Frida 双向注入运行时（纯 Binder + 进程内 Unix Socket）
- 由 LSPosed 作用域加载 `com.lilinnan.shortcutx.frida.target.FridaRuntime` 到目标 64 位 App 进程，释放内置 `libfrida-gadget.so`（Frida 17.32.3，arm64，内联已适配 Android 17 的 `frida-java-bridge 7.1.0`）到目标 App 私有目录（兼容 HyperOS 应用双开 `user 999`）。
- **通信架构**：
  - 跨进程握手与 RPC 统一走 **Binder（`FridaScriptProvider` + `FridaBinderChannel`）**，通过一次性、appId 绑定的 `ParcelFileDescriptor` 流式下发脚本并立即清理，无明文落盘与 512KB 体积限制。
  - 目标进程内 `FridaSocketBridge` 与 `frida_bridge.js` 通过长度前缀 Unix Domain Socket 直连，零常规写盘开销。
- 支持按脚本隔离热重载（`api.frida.reload` + `sx.onUnload`）、多进程/多用户寻址（`pkg:suffix@userId`）、`// @early` 与 `// @process` 指令，以及反向回调（`api.frida.on` / `subscribe` / `waitEvent` / `sx.call` / `sx.emit` / `sx.store`）。

---

## 目录结构

```text
app/src/main/java/com/lilinnan/shortcutx/
├── BaseActivity.java            # 全屏页面基类（统一 edge-to-edge、IME 与主题同步）
├── MainHook.java                # Xposed 入口（system_server 快捷键 Hook + AppsFilter 可见性 + Frida 注入入口）
├── McpServer.java               # Streamable HTTP MCP 服务端（JSON-RPC 2.0）
├── McpServerService.java        # MCP 前台保活服务
├── FridaHub.java                # Frida 宿主门面（RPC、回调调度、端点注册与状态查询）
├── api/                         # 13 个模块化宿主 API + ApiDocRegistry（JDK 风格文档 SSOT）
├── core/                        # RootShell（统一超时/转义/强杀）与 ScriptExecution（协同停止句柄）
├── data/                        # 脚本、规则、AI 配置存储与触发源清单
├── dialog/                      # 声明式弹窗引擎（DialogApi/DialogManager/DialogModalView/DialogSession/DialogRenderer/DialogSpec）
├── frida/                       # 宿主与目标进程双向 Frida 模块（含 frida/target/* 目标端运行时）
├── ui/                          # Material 3 页面渲染器、主题令牌、Sora 编辑器语言与 Liquid Glass 组件
├── MainActivity.java            # 主界面（FragmentActivity + ViewPager2 + 悬浮玻璃导航栏）
├── OverlayDialogActivity.java   # 按 runToken 隔离的免权限弹窗宿主（documentLaunchMode="intoExisting"）
├── ScriptRunnerService.java     # 临时前台服务 + WakeLock + 多脚本独立通知管理
├── ScriptDispatchProvider.java  # ContentProvider（接收快捷键调度与 start_mcp 命令）
├── ScriptEngine.java            # Mozilla Rhino ES6 引擎（@module / @keepAlive / @reentrant / onStop）
└── ScriptApi.java               # 宿主机 API 聚合入口
```

---

## 模块化 API 概览（160+）

顶层原语：`api.log`、`api.toast`、`api.sleep`、`api.sleepUntil`、`api.getScriptId`、`api.onStop`、`api.isStopped`、`require(moduleId)`；其余按领域归属 13 个命名空间（完整参数与返回值见 [`docs/API_REFERENCE.md`](docs/API_REFERENCE.md)）：

| 命名空间 | 代表方法 |
| --- | --- |
| `api.net` | `request`, `get`, `post`, `head`, `probe`, `probeAll`, `download`, `systemDownload`, `querySystemDownload`, `cancelSystemDownload`, `upload`, `ping`, `isAvailable`, `type`, `ip`, `wifiSsid`, `parseUrl` |
| `api.ui` | `open`, `show`, `active`, `withLoading`, `minimize`, `setExcludeFromScreenshot`, `alert`, `confirm`, `prompt`, `choose`, `sheet`, `pick`, `multiPick`, `form`, `pickDate/Time/DateTime`, `pickColor/Slider/Rating`, `loading`, `progress`, `result`, `text`, `image`, `countdown`, `closeAll` |
| `api.app` | `start`, `startActivity`, `openUrl`, `queryActivities`, `startIntent`, `openSettings`, `openInfo`, `openCamera`, `dial`, `shareText`, `shareImage`, `forceStop`, `killBackground`, `current`, `foreground`, `copyActivity`, `last`, `installed`, `name`, `list`, `pick`, `runScript`, `getPowerPolicy`, `setPowerPolicy`, `isNoRestrict`, `setNoRestrict`, `noRestrictList`, `acquireKeepAlive`, `restoreKeepAlive`, `thaw` |
| `api.fs` | `read`, `write`, `mkdirs`, `rename`, `delete`, `exists`, `size`, `list`, `isDir`, `stat`, `listDirs`, `listEntries`, `uniquePath`, `scanMedia` |
| `api.screen` | `capture`, `captureRegion`, `captureToGallery`, `size`, `orientation`, `isOn`, `isLocked`, `wake`, `lock`, `tap`, `swipe`, `key`, `inputText`, `home`, `back`, `recents`, `splitScreen`, `expandNotifications`, `expandQuickSettings`, `imageSize`, `resizeImage`, `cropCenter`, `imageToBase64` |
| `api.shell` | `exec`, `execMaster`, `run`, `quote` |
| `api.util` | `now`, `dateTime`, `uuid`, `randomInt`, `hash`, `base64Encode/Decode`, `urlEncode/Decode`, `regexMatch/Replace`, `jsonPretty`, `formatBytes`, `formatSpeed`, `sha256Base64`, `randomBytesBase64`, `aesGcmEncrypt`, `aesCbcDecrypt` |
| `api.ai` | `chat` |
| `api.store` | `get`, `set`, `remove`, `clear`, `keys` |
| `api.clipboard` | `get`, `set`, `setImage`, `setHtml` |
| `api.device` | `battery`, `isCharging`, `memory`, `freeStorageMB`, `lightSensor`, `torch`, `toggleTorch`, `brightness`, `setBrightness`, `refreshRate`, `setRefreshRate`, `screenTimeout`, `setScreenTimeout`, `setRotationLock`, `setDarkMode`, `setWifi`, `isWifiOn`, `setData`, `setBluetooth`, `isBluetoothOn`, `bluetoothDevices`, `setAirplaneMode`, `isAirplaneMode`, `setDnd`, `vibrate`, `vibratePattern`, `notify`, `notifications`, `cancelNotifications`, `setAlarm`, `startTimer`, `getSetting`, `putSetting`, `reboot`, `softReboot` |
| `api.media` | `playPause`, `next`, `prev`, `isPlaying`, `volume`, `setVolume`, `isMuted`, `setRingerMode`, `isHeadsetConnected`, `speak`, `beep`, `playAudio` |
| `api.frida` | `check`, `setScript`, `getScript`, `removeScript`, `status`, `list`, `reload`, `call`, `on`, `subscribe`, `waitEvent`（注入脚本内：`sx.export`, `sx.onUnload`, `sx.emit`, `sx.call`, `sx.callSync`, `sx.store.*`, `sx.notify`, `sx.log`, `sx.pkg`, `sx.process`, `sx.owner`） |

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
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### 首次使用清单
1. 在 **LSPosed / Vector** 中启用 **ShortcutX**（作用域勾选 `android` / 系统框架；如需 Frida 注入其他 App，再勾选对应目标 App）并重启。
2. 在 **KernelSU / Magisk** 中授予 `ShortcutX` **Root 权限**。
3. 将 `ShortcutX` 的 HyperOS **省电策略** 设为 **无限制**，并授予通知权限。
4. 如需使用 AI 功能，前往「设置 → AI 模型」选择预设并填写 API Key。

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
