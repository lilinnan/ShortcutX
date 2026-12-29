---
name: shortcutx-script
description: 在电脑端为 ShortcutX（Android / HyperOS 的 Xposed 快捷键自动化模块）生成、部署、调试 Rhino JavaScript 脚本及配套的 Frida 双向注入扩展脚本。当用户要求编写 ShortcutX 脚本、给物理按键/手势绑定自定义功能、用脚本控制手机（截屏、通知、剪贴板、发钱迹、HTTP、系统设置、打开 App、Frida 双向 Hook/回调等），或需要通过 ShortcutX 本机 HTTP API 创建/运行/调试脚本时使用。
---

# ShortcutX 脚本生成（PC 端）

ShortcutX 的脚本是运行在 **Mozilla Rhino 1.7.15（VERSION_ES6 解释模式）** 里的 JavaScript，
通过全局对象 `api`（5 个顶层基础方法 + 13 个模块化命名空间：`api.ui` / `api.app` / `api.screen` / `api.net` / `api.ai` / `api.store` / `api.fs` / `api.clipboard` / `api.device` / `api.media` / `api.shell` / `api.frida` / `api.util`）调用 150+ 个宿主能力。手机端的 ShortcutX 暴露了本机 HTTP JSON API
（`127.0.0.1:18765`），可以用 `adb forward` 映射到电脑上直接创建、运行、调试脚本。

> 若当前任务涉及 **Frida 注入脚本（`frida_<pkg>.js`）、目标 App 反向回调 ShortcutX、抗混淆类探测、或 Android 17 / HyperOS 冻结排障**，请务必先阅读同目录下的专题指南：[references/frida-scripting.md](references/frida-scripting.md)。

## 第 1 步：连通手机上的 ShortcutX API

```bash
adb forward tcp:18765 tcp:18765
curl -s http://127.0.0.1:18765/api/ping
```

期望返回 `{"ok":true,"app":"ShortcutX","version":"...","port":18765,...}`。

如果连不上，按顺序尝试：
1. `adb devices` 确认设备在线且已授权 USB 调试。
2. 拉起 App（会自动启动 API 服务）：`adb shell am start -n com.lilinnan.shortcutx/.MainActivity`，等 2 秒重试。
3. 仍失败：请用户在手机 ShortcutX 的「设置 → 本机 API」确认状态为已开启、令牌为空或告诉令牌。
   - 调试包可直接读取令牌：`adb shell run-as com.lilinnan.shortcutx cat shared_prefs/shortcutx_api.xml`
4. 设置了令牌时，所有请求加 `-H "X-ShortcutX-Token: <token>"`（或 URL 加 `?token=<token>`）。

> adb 不在 PATH 时，可让用户提供 adb.exe 的完整路径（常见于 Android SDK 的 `platform-tools/adb.exe`）。
> 在 Windows Git Bash / PowerShell 下，中文/引号较多的 JSON 请先写入 UTF-8（无 BOM）临时文件再 `curl --data-binary @file.json`，或直接用 `Invoke-RestMethod` / Python 发送。

## 第 2 步：拉取权威 API 文档

```bash
curl -s http://127.0.0.1:18765/api/docs > docs.json
python -c "import json;print(json.load(open('docs.json',encoding='utf-8'))['docs'])"
```

- **只能使用 `/api/docs` 里列出的 `api.<module>.*` 方法**（旧版扁平顶层方法如 `api.screenshot` / `api.httpGet` / `api.storeGet` / `sxExport` 已全部移除，不做兼容），签名、参数顺序、返回值以文档为准。
- 默认 `/api/docs` 是给普通脚本的精简文档（不含 Frida 注入）。当用户明确要求编写/调试 Frida 扩展脚本时，拉取完整文档：`http://127.0.0.1:18765/api/docs?full=1`，并阅读 [references/frida-scripting.md](references/frida-scripting.md)。
- 需要示例可看模板：`curl -s http://127.0.0.1:18765/api/templates`

## 第 3 步：按规范编写脚本

```javascript
// @name 截图发钱迹 AI
// @description 截取当前屏幕并发送到钱迹 OCR 分享页

function main(ctx) {
    api.log("trigger=" + ctx.triggerAction + " locked=" + ctx.isScreenLocked);
    var path = api.screen.capture();
    if (!path) {
        api.toast("截图失败，请确认 Root 已授权");
        return;
    }
    api.app.shareImage("com.mutangtech.qianji", "com.mutangtech.qianji.auto.ocr.OcrShareActivity", path);
}
```

硬性规则：
- 顶部注释 `// @name 简短中文名` 和 `// @description 一句话说明`（App 列表和备份会用到）。
- 必须定义入口函数 `function main(ctx) { ... }`；没有 `main` 会报错。已移除 `init(ctx)`。
- 可选设置函数 `function settings(ctx) { ... }`：用户可在脚本列表或编辑器 `···` 菜单点击 **「脚本设置」** 运行，搭配 `api.ui.form` / `api.ui.open` 管理当前脚本自己的配置。
- **脚本独立目录与持久化空间**：每个脚本独立存储于 `/data/data/com.lilinnan.shortcutx/files/<scriptId>/`（包含 `script.js`、`meta.json`、`prefs.xml`、`internal.xml`、`frida_<pkg>.js`）。`api.store.get / set / remove / clear / keys` 自动隔离在专属 `prefs.xml` 内（`api.store.keys()` 直接返回原生 JS 字符串数组），`internal.xml` 仅框架内部使用（脚本不可访问）；删除脚本时自动删除整个目录。
- **Frida 双向扩展按脚本隔离**（详见 [references/frida-scripting.md](references/frida-scripting.md)）：
  - 每个脚本可通过菜单「Frida 扩展脚本」或 HTTP REST API（`GET/PUT/DELETE /api/scripts/{id}/frida/{pkg}`、`POST /api/scripts/{id}/frida/{pkg}/reload`、`POST /api/scripts/{id}/frida/{pkg}/call`、`POST /api/scripts/{id}/frida/{pkg}/callback`）为多个目标 App 分别维护 `frida_<pkg>.js`；修改后可直接调 `api.frida.reload(pkg)` 或 `POST .../reload` 按当前脚本增量热重载（不干扰同 App 内其他脚本）。
  - 目标 App 内通过私有闭包封装的冻结命名空间 `sx.*`（`sx.export` / `sx.onUnload` / `sx.emit` / `sx.call` / `sx.callSync` / `sx.store.{get,set,remove,clear,keys,all}` / `sx.log` / `sx.notify` / `sx.pkg` / `sx.process` / `sx.owner`）双向通信；进程内通过 `s.sock` 全双工长度前缀 JSON Unix Domain Socket 直连（零常规写盘），并兼容多用户 / HyperOS 应用双开。
  - 宿主侧按 `(pkg, processName)` 路由（支持传入 `"com.example.app:tools"` 调用指定子进程），通过顶层 `api.frida.on(action, fn)`（精确匹配收 `...args`）、`api.frida.on("*", fn)`（通配收单个事件对象 `ev`）或兜底 `function onFrida(ctx)` 接收目标 App 主动反向回调（复用编译缓存与共享原型，ShortcutX 被杀也能自动拉起），或用 `api.frida.subscribe(pkg, action?)` / `api.frida.waitEvent(pkg, action?, timeoutMs?)` 在运行中等待事件。
  - 顶部前 25 行注释支持指令：`// @early`（启动早期同步注入，默认非阻塞延迟到首帧 Idle）与 `// @process :tools` / `// @process *`（多进程 App 隔离注入指定子进程）。
- **分享入口**：用户可在脚本列表或编辑器 `···` 菜单点「设为分享入口」。在系统分享面板点击「用 ShortcutX 脚本处理」时，仅开启 1 个脚本会直接运行，开启多个则弹出只包含已开启脚本的选择列表（支持 Direct Share 的原生面板也会同步显示）。
- `ctx` 字段：`triggerAction`（触发的快捷键 action；从系统分享面板触发时为 `"share"`）、`functionId`、`isScreenLocked`（布尔）、`foregroundApp`（触发时前台信息字符串）、`sharedText`（分享文本）、`sharedMime`（分享 MIME）、`sharedFiles`（分享文件/图片的本地路径数组）。用户可在任意 App 点「分享」选择「用 ShortcutX 脚本处理」来执行脚本并拿到分享内容。
- **新一代声明式弹窗引擎 `api.ui`（免悬浮窗权限、支持多实例叠加、直接返回原生 JS 对象，无需 `JSON.parse`，脚本退出自动清理残留弹窗）**：
  - **Core 核心层（全场景自由自定义）**：
    - `var dlg = api.ui.open(spec)`：打开持久化可编程弹窗，返回 `DialogSession` 句柄；
    - `var ev = api.ui.show(spec)`：一次性自定义弹窗，点按钮/条目/提交/倒计时后自动关闭并返回原生事件对象（取消返回 `null`）；
    - `api.ui.closeAll()`：一键关闭当前脚本打开的全部弹窗。
  - **窗口配置（`spec` 顶层字段）**：
    - `position`: `"center"`（居中毛玻璃卡片） | `"bottom"`（底部抽屉 BottomSheet） | `"top"` | `"fullscreen"`
    - `width`: 比例（如 `0.92`）或固定 dp（如 `320`）或 `"full"`；`maxHeight`: 屏幕比例（默认 `0.78`）；`dim`: 遮罩透明度（默认 `0.45`）；`radius`: 圆角 dp（默认 `22`）；`bgColor`；`theme`: `"auto"|"light"|"dark"`；`animation`: `"scale"|"slide_up"|"slide_down"|"fade"|"none"`
    - `cancelOnTouchOutside` / `cancelOnBack` / `cancelable`；`interceptClose: true`（拦截遮罩/返回键/关闭按钮，改为派发 `{ type: "close_request" }` 或 `{ type: "back" }` 事件由 JS 决定，完美实现二次确认/防误触）；`excludeFromScreenshot: true`（别名 `hideInScreenshot` / `skipScreenshot`，调用 `api.screen.capture()` / `captureRegion()` / `captureToGallery()` 时自动透明穿透，不截到弹窗也不留黑块，适合先弹 `loading` 再截屏降低用户延迟感知）；`secure: true`（加系统 `FLAG_SECURE` 防录屏/最近任务预览）
    - `page`（也可直接扁平写在顶层）：`{ id?, title?, subtitle?, showBreadcrumb?, padded?, header?: { hidden?, align?, showBack?, divider?, actions?: [...] }, body: [...], footer?: [...] | { layout: "row"|"column"|"end", divider?, buttons: [...] } }`
  - **28+ 声明式组件（`body` 任意嵌套与自由混排）**：
    - 布局容器：`column`（`children, gap, padding, bg, radius`）、`row`（子项支持 `weight`/`width`）、`card`（圆角分组卡片，纯列表项自动带细分割线）、`grid`（`columns, gap, children`）、`tabs`（分段选项卡）、`collapsible`（可折叠面板）
    - 展示与媒体：`text`（富文本 `<b><i><u><s><font color>` + `mono/selectable/copyable/size/color/align`）、`header`、`divider`（`style: "line"|"inset"|"space"`）、`banner`（`status: info|success|warn|error`）、`status`（居中状态图标卡）、`kv`（键值行或 `layout:"row"` 横向指标卡）、`tags`（自动换行标签/徽章组，支持可点击）、`image`（`path`/`base64`/`fit`/`height`/`caption`/`clickable`）、`progress`（`value/max/label/showPercent/indeterminate`）、`spinner`（`text/subtext/inline`）、`countdown`（`seconds/format`，结束自动派发 `timeout`）
    - 交互与表单控件（带 `id`/`key` 自动实时汇总到 `ev.values`；所有顶层块级组件 100% 等宽对齐，`item`/`switch` 放入 `card` 内自动去框融合）：`list`（支持 `items`/`children`、独立搜索源 `searchItems`、默认开启 `deepSearch` 原生穿透任意层级 `children` 搜索并自动补路径副标题、`autoPush: false` 交由脚本控跳转、条目可选 `keywords` 拼音/别名匹配、`dlg.patch(listId, { items })` 局部无失焦更新；点击条目若条目有 `id` 则 `ev.id=item.id`、否则 `ev.id=list.id`，均带 `ev.value=item.value`）、`item`（支持 `title/subtitle/right/badge/badgeColor/checked/chevron/danger/disabled/clickable/value/close/keywords/autoPush`、`titleColor/color`、`titleBold/bold`、`titleItalic`、`titleUnderline`、`titleStrike`、`subtitleColor/Bold/Italic`、`rightColor/Bold/Italic` 及声明式 `children`/`page` 自动推入子页）、`button`（`variant: primary` 微信绿 `#07C160` | `secondary` | `danger` `#FA5151` | `outline` | `ghost`，均支持 `bg`/`bgColor`、`color`/`textColor`、`borderColor`、`bold`、`radius`、`weight`、`disabled`、`disabledReason`、`action: event|submit|back|close`）、`input`/`password`/`number`/`decimal`/`textarea`（支持 `required/min/max/error/showClear/autoFocus` 推入子页自动拉起键盘/`minLines`/`maxLines`/`onChange`）、`switch`、`slider`（`min/max/step/unit/showStepper`）、`select`（`style: "list"|"chips"`, `searchable`, `searchHint`, `onChange: true` 点选即返回）、`multi`（`style: "list"|"chips"`, `showCount: true` 自动同步更新当前页标题为 `原标题（已选 N）`, `searchable`, `searchHint`, `maxSelect`，返回原生数组）、`date`/`time`/`datetime`（原生滚轮选择器）、`color`（色盘+Hex）、`rating`、`search`（`target: "<listId|selectId|multiId>"` 原生即时过滤）
    - **`onChange` 派发规则**：`tabs` 默认 `onChange: true`；`search` 无 `target` 时默认 `onChange: true`；`switch`/`input`/`slider`/`select`/`multi`/`rating` 默认 `onChange: false`（仅在点按钮/提交时随 `ev.values` 汇总，设 `onChange: true` 才会每次变动主动推送 `{ type: "change" }`）。
  - **`DialogSession` 句柄方法**：
    - `dlg.waitEvent(timeoutMs?)`：阻塞等待下一事件，返回原生 JS 对象 `{ type: "click"|"change"|"submit"|"back"|"close_request"|"timeout", id, value, source: "button"|"item"|"header"|"system"|"outside"|控件类型, pageId, depth, path, values }`，窗口关闭返回 `null`
    - `dlg.render(pageSpec)` / `dlg.update(pageSpec)`：原地刷新当前页（同 `pageId` 默认保留滚动位置，异 `pageId` 回到顶部，支持 `preserveScroll` 显式覆写）
    - `dlg.patch(id, props)`：按组件或按钮 `id` 零闪烁原地增量更新（支持 body 组件、`list` 的 `{ items, searchItems, emptyText }` 局部更新以及 footer/header 按钮：`text/value/error/disabled/visible/bg/bgColor/color/textColor/variant/bold/title/right/checked` 等）
    - `dlg.push(pageSpec)` / `dlg.pop(count?)` / `dlg.popTo(pageIdOrDepth)`：多页导航栈平滑切换（原生自动记忆每一页的 `scrollY`，返回上一页精准恢复原位）
    - `dlg.getDepth()` / `dlg.getPageId()` / `dlg.getPath()`：同步查询当前真实导航栈状态（无需脚本镜像维护 `navStack`！）
    - `dlg.getValues()` / `dlg.setValue(id, val)` / `dlg.setTitle(title, subtitle?)` / `dlg.setProgress(cur, label?, max?)` / `dlg.setLoading(text, subtext?)` / `dlg.toast(msg)` / `dlg.isOpen()` / `dlg.close()`
  - **Sugar 快捷层（一行搞定常见场景，全部基于 Core 引擎）**：
    - `api.ui.alert(title, message, options?)` → `boolean`
    - `api.ui.confirm(title, message, options?)` → `boolean`（支持 `{ confirmText, cancelText, danger, buttons }`，可直接叠加在已有弹窗上方）
    - `api.ui.prompt(title, hintOrOptions?, defaultValue?)` → `string | null`
    - `api.ui.choose(title, items, options?)` / `api.ui.sheet(title, items, options?)` → 索引 `number`（`-1` 取消；支持 `{ searchable: true }`）
    - `api.ui.pick(title, items, options?)` → `{ index, title, value } | null`
    - `api.ui.multiPick(title, items, options?)` → `string[] | null`
    - `api.ui.form(title, fields, options?)` → `{ key: value, ... } | null`（支持所有控件与展示组件混排 + 校验）
    - `api.ui.pickDate(title, defaultValue?, options?)` / `api.ui.pickTime(...)` / `api.ui.pickDateTime(...)` → 格式化时间字符串或 `null`
    - `api.ui.pickColor(title, defaultHex?, options?)` → `"#RRGGBB" | null`
    - `api.ui.pickSlider(title, { value, min, max, step, unit })` → `number | null`
    - `api.ui.pickRating(title, defaultScore?, { max })` → `number | null`
    - `api.ui.loading(title, message?, options?)` → `DialogSession`（非阻塞，`setLoading()` / `close()`；支持 `{ excludeFromScreenshot: true }`）
    - `api.ui.progress(title, max?, message?, options?)` → `DialogSession`（非阻塞，`setProgress(cur, label?, max?)` / `close()`；支持 `{ excludeFromScreenshot: true }`）
    - `api.ui.result(status, title, message?, options?)` → `boolean`
    - `api.ui.text(title, content, options?)` → `boolean`（带一键复制）
    - `api.ui.image(path, title?, message?, options?)` → `boolean`
    - `api.ui.countdown(title, message, seconds, options?)` → `boolean`
- 模块化命名空间速查：
  - **顶层基础方法**：`api.log(msg)` / `api.toast(msg)` / `api.sleep(ms)` / `api.sleepUntil("HH:mm")` / `api.getScriptId()`
  - **`api.net`**：`get(url, headers?)`、`post(url, body, headers?)`（`body`/`headers` 支持原生 JS 对象或字符串）、`upload(url, filePath, fileField, formFields?, headers?)`、`ping`、`isAvailable`、`type`、`ip`、`wifiSsid`、`parseUrl`
  - **`api.shell`**：`exec(cmd)`（App 隔离 mount namespace）；若需访问其他 App 的 `/data/data/<pkg>`，请改用 `execMaster(cmd)`（`su -mm -c`）
  - **`api.ai`**：`chat(prompt, imagePath?)`（支持单参数文本或双参数图文多模态）
  - **`api.app`（HyperOS 四档省电策略与临时保活，需 Root）**：
    - `api.app.getPowerPolicy(pkg)` → 原生 JS 对象 `{ packageName, policy, delayMin, noRestrict, milletNoRestrict, standbyBucket, standbyBucketName, deviceIdleWhitelist, frozen, appOps }`
    - `api.app.setPowerPolicy(pkg, policy, delayMin?)` → `boolean`（四档：`noRestrict` / `miuiAuto` / `restrictBg` / `noBg`，同步写入 PowerKeeper + `MILLET_NO_RESTRICT_APP`）
    - `api.app.isNoRestrict(pkg)` / `api.app.setNoRestrict(pkg, true|false)` / `api.app.noRestrictList()`
    - `var snap = api.app.acquireKeepAlive(pkg)` + `api.app.restoreKeepAlive(snap)`（推荐 `try ... finally` 包裹：临时全链路放开并立即解冻，结束时按原快照精确还原；脚本异常退出框架亦会自动兜底恢复；调用 `api.frida.call` 前强烈推荐包裹使用）
    - `api.app.thaw(pkg)` → 立即解冻进程（Greezer + cgroup v2）
- **Rhino ES6 限制（仅针对 `script.js` 宿主脚本）**：可用 `var/let/const`、箭头函数、模板字符串、`JSON`、`Map/Set`、`for...of`；
  **禁止** `async/await`、可选链 `?.`、空值合并 `??`、`console.log`、`setTimeout`、`Promise`、ES2020+ 新语法。
  等待用 `api.sleep(毫秒)`；写日志用 `api.log()`。
  > 区分：`frida_<pkg>.js` 运行在目标 App 的 Frida Gadget（QuickJS/V8）里，支持 `Promise`、`setTimeout`、Frida `Java.perform`/`NativeFunction`，但不提供宿主 `api.*`。
- 脚本是同步顺序执行的；网络请求用 `api.net.get/post/upload`（同步阻塞）。
- `api.*` 返回值已是原生 JS 类型（结构化返回值直接为 JS 对象/数组，字符串就是 `string`，可直接 `trim/replace/JSON.parse`）；**不要把字符串再 `JSON.stringify`**（会变成外层带引号、内部 `\"` 转义的字符串字面量）；解析大模型/接口返回的 JSON 文本前先 `String(x).trim()` 并去掉 ``` 代码块标记；`typeof x === "object"` 兜底只应用于真正的 JS 对象，不要对字符串返回值做 `JSON.stringify`。
- 不要凭空编造 `api.*` 方法——拿不准就重新查 `/api/docs`。
- 涉及 `api.device.reboot` / `api.device.softReboot` / `api.fs.delete` / `api.app.forceStop` / `api.app.killBackground`
  / `api.device.setAirplaneMode` 等破坏性或影响系统状态的调用，先向用户确认再生成/运行。

## 第 4 步：部署与调试（HTTP API）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/ping` | 健康检查 |
| GET | `/api/docs`（`?full=1` 含 Frida） | API 文档 |
| GET | `/api/templates` | 内置模板 |
| GET | `/api/scripts` | 列出全部脚本 |
| POST | `/api/scripts` | 新建：`{name?, description?, code, id?, overwrite?}`，返回 `id` |
| GET | `/api/scripts/{id}` | 读取单个脚本 |
| PUT | `/api/scripts/{id}` | 更新：`{name?, description?, code?}` |
| DELETE | `/api/scripts/{id}` | 删除脚本 |
| POST | `/api/scripts/{id}/run` | 运行已保存脚本：`{triggerAction?, foregroundApp?, isScreenLocked?}` |
| POST | `/api/run` | 试运行临时脚本（不保存）：`{code, triggerAction?, foregroundApp?, isScreenLocked?}` |
| GET/PUT/DELETE | `/api/scripts/{id}/frida/{pkg}` | 读取 / 写入（`{code, reload?}`）/ 删除该脚本针对某目标 App 的 Frida 注入脚本 |
| POST | `/api/scripts/{id}/frida/{pkg}/reload` | 免重启热重载目标 App 内已保存的 Frida 扩展脚本：`{timeoutMs?}` |
| POST | `/api/scripts/{id}/frida/{pkg}/call` | 正向调用目标 App 导出的 `sx.export` 方法：`{method, args?, timeoutMs?}` |
| POST | `/api/scripts/{id}/frida/{pkg}/callback` | 模拟目标 App 触发宿主侧反向回调（本地联调 `api.frida.on`/`onFrida`）：`{action, args?, mode?}` |
| GET | `/api/logs?limit=50&scriptId=&level=` | 最近运行日志（兼容 `logs: string[]`，新增结构化 `items: [{time,scriptId,level,message,raw}]`，支持按 `scriptId`/`level` 过滤） |
| DELETE | `/api/logs` | 清空日志 |

`/run` 返回结构：

```json
{"ok":true,"result":{"ok":true,"elapsedMs":123,"output":"api.log 的输出...","error":"","errorLine":-1}}
```

当 `result.ok` 为 `false` 时，`error` 形如 `"第 5 行: ReferenceError: ..."`，按 `errorLine` 修正代码后重试。

推荐流程（先临时试跑，再保存）：

```bash
# 1) 写 payload（python 生成可避免引号转义问题）
python - <<'PY'
import json
code = '''// @name 测试
// @description 试运行
function main(ctx) {
    api.toast("ShortcutX API 测试 " + ctx.triggerAction);
}
'''
json.dump({"code": code}, open("run.json", "w", encoding="utf-8"), ensure_ascii=False)
PY

# 2) 临时运行验证
curl -s -H "Content-Type: application/json" --data-binary @run.json http://127.0.0.1:18765/api/run

# 3) 保存脚本
python - <<'PY'
import json
code = open("run.json", encoding="utf-8").read()
code = json.loads(code)["code"]
json.dump({"name": "测试", "description": "试运行", "code": code},
          open("create.json", "w", encoding="utf-8"), ensure_ascii=False)
PY
curl -s -H "Content-Type: application/json" --data-binary @create.json http://127.0.0.1:18765/api/scripts

# 4) 运行已保存脚本并查看日志
curl -s -X POST http://127.0.0.1:18765/api/scripts/<id>/run
curl -s "http://127.0.0.1:18765/api/logs?limit=20"
```

注意：
- 试运行会**真实执行**脚本（弹 Toast、截图、发请求等都会发生）；有副作用的脚本先和用户确认再 run。
- 保存脚本后，绑定到具体快捷键需要用户在 ShortcutX App 界面（「快捷键」页）里选择该脚本，或由用户自行配置；不要声称已经绑定。
- 用户可能使用中文，脚本内的 Toast/日志文案默认用中文。

## 常见写法速查

```javascript
// 读取触发上下文
api.log("action=" + ctx.triggerAction + " fg=" + ctx.foregroundApp);

// 1) 底部 ActionSheet / 可搜索列表单选
var idx = api.ui.sheet("快捷操作", ["截图记账", "切换手电筒", { title: "重置配置", danger: true }]);
if (idx === 0) { /* ... */ }

// 2) 单页多字段表单（返回值已是原生 JS 对象，无需 JSON.parse）
var data = api.ui.form("记一笔", [
    { type: "decimal", id: "amount", label: "金额", required: true, min: 0, value: "28.5" },
    { type: "select", id: "cat", label: "分类", style: "chips", options: ["餐饮", "交通", "购物"], value: "餐饮" },
    { type: "date", id: "date", label: "日期", value: "2026-12-28" },
    { type: "switch", id: "reimburse", title: "可报销", value: false }
]);
if (data) {
    api.log(data.cat + " ¥" + data.amount + " 报销=" + data.reimburse);
}

// 3) 持久化交互式弹窗（自由混排 + 原地 patch + 多页 push/pop + 叠加确认框）
var dlg = api.ui.open({
    position: "center",
    cancelOnTouchOutside: false,
    interceptClose: true,
    title: "任务面板",
    body: [
        { type: "banner", id: "tip", status: "info", text: "点击开始执行批量同步" },
        { type: "progress", id: "prog", value: 0, max: 100, label: "等待开始" }
    ],
    footer: [
        { id: "cancel", text: "关闭", action: "close" },
        { id: "start", text: "开始", variant: "primary" }
    ]
});
while (dlg.isOpen()) {
    var ev = dlg.waitEvent();
    if (!ev) break;
    if (ev.type === "close_request") {
        if (api.ui.confirm("确认退出？", "任务尚未完成", { danger: true })) {
            dlg.close();
            break;
        }
    } else if (ev.id === "start") {
        dlg.patch("start", { disabled: true, text: "执行中..." });
        for (var p = 20; p <= 100; p += 20) {
            api.sleep(300);
            dlg.patch("prog", { value: p, label: "已完成 " + p + "%" });
        }
        dlg.patch("tip", { status: "success", text: "同步完成！" });
        dlg.patch("start", { disabled: false, text: "重新执行" });
    }
}

// 解析 HTTP JSON
var resp = api.net.get("https://example.com/api");
try { var data = JSON.parse(resp); api.log(data); } catch (e) { api.log("解析失败: " + e); }

// 持久化变量（跨触发）
var count = parseInt(api.store.get("count", "0"), 10) + 1;
api.store.set("count", String(count));
```
