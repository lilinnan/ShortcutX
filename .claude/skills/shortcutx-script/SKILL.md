---
name: shortcutx-script
description: 在电脑端为 ShortcutX（Android / HyperOS 的 Xposed 快捷键自动化模块）生成、部署、调试 Rhino JavaScript 脚本。当用户要求编写 ShortcutX 脚本、给物理按键/手势绑定自定义功能、用脚本控制手机（截屏、通知、剪贴板、发钱迹、HTTP、系统设置、打开 App 等），或需要通过 ShortcutX 本机 HTTP API 创建/运行/调试脚本时使用。
---

# ShortcutX 脚本生成（PC 端）

ShortcutX 的脚本是运行在 **Mozilla Rhino 1.7.15（VERSION_ES6 解释模式）** 里的 JavaScript，
通过全局对象 `api` 调用 130+ 个宿主能力。手机端的 ShortcutX 暴露了本机 HTTP JSON API
（`127.0.0.1:18765`），可以用 `adb forward` 映射到电脑上直接创建、运行、调试脚本。

## 第 1 步：连通手机上的 ShortcutX API

```bash
adb forward tcp:18765 tcp:18765
curl -s http://127.0.0.1:18765/api/ping
```

期望返回 `{"ok":true,"app":"ShortcutX","version":"...","port":18765,...}`。

如果连不上，按顺序尝试：
1. `adb devices` 确认设备在线且已授权 USB 调试。
2. 拉起 App（会自动启动 API 服务）：`adb shell am start -n com.shortcutx/.MainActivity`，等 2 秒重试。
3. 仍失败：请用户在手机 ShortcutX 的「设置 → 本机 API」确认状态为已开启、令牌为空或告诉令牌。
   - 调试包可直接读取令牌：`adb shell run-as com.shortcutx cat shared_prefs/shortcutx_api.xml`
4. 设置了令牌时，所有请求加 `-H "X-ShortcutX-Token: <token>"`（或 URL 加 `?token=<token>`）。

> adb 不在 PATH 时，可让用户提供 adb.exe 的完整路径（常见于 Android SDK 的 `platform-tools/adb.exe`）。
> 在 Windows Git Bash 下，中文/引号较多的 JSON 请先写入临时文件再 `curl --data-binary @file.json`。

## 第 2 步：拉取权威 API 文档

```bash
curl -s http://127.0.0.1:18765/api/docs > docs.json
python -c "import json;print(json.load(open('docs.json',encoding='utf-8'))['docs'])"
```

- **只能使用 `/api/docs` 里列出的 `api.*` 方法**，签名、参数顺序、返回值以文档为准
  （返回 JSON 字符串的方法用 `JSON.parse` 解析）。
- 默认 `/api/docs` 是给 AI 的精简文档（**不包含 Frida 注入** `api.frida*` / `sxExport` 等，
  App 内无法获取其他 App 的源码，不要生成 Frida 注入脚本）。只有用户明确要求且手动编写时才考虑 `?full=1`。
- 需要示例可看模板：`curl -s http://127.0.0.1:18765/api/templates`

## 第 3 步：按规范编写脚本

```javascript
// @name 截图发钱迹 AI
// @description 截取当前屏幕并发送到钱迹 OCR 分享页

function main(ctx) {
    api.log("trigger=" + ctx.triggerAction + " locked=" + ctx.isScreenLocked);
    var path = api.screenshot();
    if (!path) {
        api.toast("截图失败，请确认 Root 已授权");
        return;
    }
    api.shareImage("com.mutangtech.qianji", "com.mutangtech.qianji.auto.ocr.OcrShareActivity", path);
}
```

硬性规则：
- 顶部注释 `// @name 简短中文名` 和 `// @description 一句话说明`（App 列表和备份会用到）。
- 必须定义入口函数 `function main(ctx) { ... }`；没有 `main` 会报错。已移除 `init(ctx)`。
- 可选设置函数 `function settings(ctx) { ... }`：用户可在脚本列表或编辑器 `···` 菜单点击 **「脚本设置」** 运行，搭配 `api.menuEx` / `api.form` 管理当前脚本自己的配置。
- **脚本独立目录与持久化空间**：每个脚本独立存储于 `/data/data/com.shortcutx/files/<scriptId>/`（包含 `script.js`、`meta.json`、`prefs.xml`、`internal.xml`、`frida_<pkg>.js`）。`api.storeGet / storeSet / storeRemove / storeClear / storeKeys` 自动隔离在专属 `prefs.xml` 内，`internal.xml` 仅框架内部使用（脚本不可访问）；删除脚本时自动删除整个目录。
- **Frida 扩展脚本按脚本隔离**：每个脚本可通过菜单「Frida 扩展脚本」或 HTTP REST API（`GET/PUT/DELETE /api/scripts/{id}/frida/{pkg}`、`POST /api/scripts/{id}/frida/{pkg}/call`）为多个目标 App 分别维护 `frida_<pkg>.js`。目标 App 内通过独立方法表 `__sx_tables[scriptId][method]` 完全隔离，无方法名前缀，同名函数互不覆盖。
- **分享入口**：用户可在脚本列表或编辑器 `···` 菜单点「设为分享入口」。在系统分享面板点击「用 ShortcutX 脚本处理」时，仅开启 1 个脚本会直接运行，开启多个则弹出只包含已开启脚本的选择列表（支持 Direct Share 的原生面板也会同步显示）。
- `ctx` 字段：`triggerAction`（触发的快捷键 action；从系统分享面板触发时为 `"share"`）、`functionId`、`isScreenLocked`（布尔）、`foregroundApp`（触发时前台信息字符串）、`sharedText`（分享文本）、`sharedMime`（分享 MIME）、`sharedFiles`（分享文件/图片的本地路径数组）。用户可在任意 App 点「分享」选择「用 ShortcutX 脚本处理」来执行脚本并拿到分享内容。
- **`api.confirm(title, message, options?)`**：支持可选第 3 参数 `{ buttons?, confirmText?, cancelText?, cancelOnTouchOutside? }`（可在 `keepOpen: true` 的 `menuEx` 上层直接叠加弹出，不会关掉底层主弹窗）；`action: "confirm"` 返回 `true`，其余返回 `false`。
- 无限级弹窗菜单：`api.menu(title, items)` / `api.menuEx(title, items)` 支持**无限层级**列表跳转与多种交互控件（`type`）：
  - `item`（默认）：普通选项或带 `children`/`items` 的子菜单（无限嵌套）
  - `header`（别名 `section`/`group`）：不可点击的小号分组标题，用于同页视觉分块
  - `divider`（别名 `separator`/`line`）：同页分割带，用于分隔不同功能区
  - `input` / `text`：文本输入框（`defaultValue`, `hint`, `multiline`）
  - `password`：密码输入框（带显示/隐藏切换）
  - `number` / `integer` / `decimal`：数字/小数输入（`min`, `max`, `defaultValue`, `hint`）
  - `date`：日期滚轮选择器（`defaultValue` 如 `"2026-12-27"`，可选 `format`，默认 `yyyy-MM-dd`）
  - `time`：24 小时时间滚轮选择器（`defaultValue` 如 `"14:30"`，可选 `format`，默认 `HH:mm`）
  - `datetime`：日期+时间组合滚轮选择器（`defaultValue` 如 `"2026-12-27 14:30"`，可选 `format`，默认 `yyyy-MM-dd HH:mm`）
  - `slider` / `range`：滑块（`min`, `max`, `step`, `unit`, `defaultValue`）
  - `switch` / `toggle` / `bool`：开关项（`defaultValue: "true"/"false"`，点击翻转并返回新值；设 `onConfirm: "stay"` 可原地切换不关闭）
  - `select` / `radio` / `single`：单选子页面（`options: [...]`, `defaultValue`），点击进入当前弹窗内的单选列表页，选中后配合 `onConfirm: "back"` 自动更新上级预览并返回上一级，无需关闭重开！
  - `form`：同页多字段表单子页面（`fields: [...]`，支持 `input`/`password`/`number`/`decimal`/`switch`/`slider`），直接在当前弹窗内平滑切换到多字段编辑页；点确定且 `onConfirm: "back"` 时会把所有字段键值自动合并进 `values` 并返回上一级！
  - `multi` / `checkbox`：多选列表（`options: [...]`, `defaultValue` 为逗号分隔或数组；`menuEx` 额外返回 `selected` 数组）
  - `color`：颜色选择（预设色盘 + `#RRGGBB` 输入）
  - `image` / `img` / `photo`：弹窗内图片预览子页（`path` / `imagePath` / `src`，可选 `subtitle` 说明与 `confirmText`），点返回平滑滑回上一级，零关窗闪烁
  - `rating` / `rate`：评分选择（`max` 默认 5，`defaultValue`）
  - `menu` 返回选中/编辑后的字符串（取消返回 `""`），`menuEx` 返回 JSON `{"value","title","type","path","key?","text?","selected?","values?"}`（取消返回 `""`）。支持连续串联调用 `choose` / `menu` / `menuEx` / `confirm` / `prompt`。
  - **根页面与子菜单底部按钮栏（第 3 参数 `options`）**：
    - `api.menu(title, items, options?)` / `api.menuEx(title, items, options?)` 支持第 3 参数 `{ confirmText?, cancelText?, confirmValue?, confirmDisabled?, confirmDisabledReason?, showCancel?, buttons?, cancelOnTouchOutside?, keepOpen?, interceptBack?, popToDepth?, navPath?, onCancel?, showBreadcrumb?, showPath?, showSelectedCount? }`；
    - **`buttons: [...]`（支持 1 / 2 / 3+ 个完全自定义底部按钮）**：每项 `{ text, bg?, textColor?, bold?, action?: "confirm"|"cancel"|"back"|"close"|"event", value?, disabled?, disabledReason? }`。`bg` / `textColor` 支持任意十六进制色值（如 `"#07C160"` / `"#FA5151"` / `"#1AFFFFFF"`），完全自由定义按钮数量、顺序与配色。
    - **`cancelOnTouchOutside: false`**（别名 `dismissOnTouchOutside` / `cancelable`）：点击弹窗外部遮罩不关闭弹窗（不影响系统返回键及 `interceptBack`）。
    - **`type: "form"`** 默认不再在右侧自动显示 `N 项` 角标（需要时自行传 `right`）。
    - **`showBreadcrumb: false`**（别名 `showPath: false`）：隐藏子页标题下方自动渲染的上级路径面包屑（可在根 `options`、子页节点或叶子节点上配置）。
    - **`showSelectedCount: true`**：用于 `type: "multi"` 多选页，勾选/取消时顶部标题实时显示 `原标题（已选 N）`；`multi` 的 `defaultValue` 原生支持 JS 数组、JSON 数组字符串及逗号分隔字符串。
    - **`interceptBack: true`**（需配合 `keepOpen: true`）：用户在子级或编辑页点左上角返回、底部「返回」或系统返回键时不再静默退栈，而是向 JS 返回 `{ action: "back", source: "header"|"button"|"system", value: "__back__", type: "back", title, depth, path, key?, values? }`，由 JS 决定退回上一层（`popToDepth: ev.depth - 1`）、留在当前层或关闭。
    - **`onCancel: "intercept"`**（配合 `keepOpen: true`）：根页面点「取消」或系统返回键也**不关闭窗口**，而是向 JS 返回 `{ action: "cancel", source: "button"|"system", value: "cancel", type: "cancel", depth: 1, values }`，便于实现无闪烁「再按一次返回退出」；真正退出时调用 `api.closeMenu()`。
    - **`keepOpen: true`（推荐用于动态重算/实时分摊/校验流程）**：点击任意叶子项、提交 `form` 或点确认按钮时**窗口不关闭**，直接返回事件 JSON 给 JS；JS 重算后再次调用 `api.menuEx(newTitle, newItems, { ..., keepOpen: true })` 会**原地无缝刷新**并等待下一次操作（默认退回第 1 层根页；可传 **`popToDepth: 2`** 按当前层数保留并刷新对应子页，或传 **`navPath: ["商品1", "分类"]`** 按标题精准定位到刷新后的指定子页！）。最后调 `api.closeMenu()` 关闭弹窗（用户点取消/点外部则自动关闭并返回 `""`）。
    - **`confirmDisabled: true` + `confirmDisabledReason`**：底部确认按钮置灰，用户点击时弹出 Toast 说明原因。
    - **富文本与样式**：`title` / `subtitle` / `right` 均自动支持轻量 HTML（`<b>加粗</b>`、`<i>斜体</i>`、`<u>下划线</u>`、`<s>删除线</s>`、`<font color="#07C160">变色</font>`、`<small>`/`<big>`）；也可直接传节点字段：`checked`（右侧渲染原生绿色 `✓`）、`color`/`bold`/`italic`/`underline`/`strike`、`titleColor`/`titleBold`/`titleItalic`、`subtitleColor`/`subtitleBold`/`subtitleItalic`、`rightColor`/`rightBold`/`rightItalic`。
    - **`menuEx` 返回约定**：`type: "form"` 暂存进 `values` 时为**扁平写入** `values[field.key] = value`；也可调用 `api.updateMenu(title, items, options?)` 原地无闪屏刷新。
  - **自定义确定/取消行为**（任意节点可选字段）：
    - `onConfirm`: `"close"`（默认，关闭并返回） | `"back"`（暂存新值并更新上级列表右侧预览，返回上一级继续配置，最后由提交项统一通过 `values` 对象带回全部已改值） | `"stay"`（开关原地翻转不关闭）
    - `onCancel`: `"back"`（子级/编辑页默认：返回上一级，按钮自动显示「返回」） | `"close"`（根级默认：关闭整个弹窗，按钮显示「取消」）
    - `confirmText` / `cancelText`: 自定义底部按钮文字。
- 更多 UI 弹窗 API（均居中毛玻璃样式、免悬浮窗权限）：
  - `api.showLoading(title, message?)` / `api.updateLoading(message, title?)` / `api.hideLoading()`：非阻塞加载动画弹窗
  - `api.showProgress(title, max?, message?)` / `api.updateProgress(current, message?, max?)` / `api.hideProgress()`：非阻塞水平进度条弹窗
  - `api.showResult(title, message, status?)`：状态结果卡（`success` / `error` / `warn` / `info`）
  - `api.showText(title, text)`：可滚动、可一键复制的等宽文本展示框
  - `api.showImage(imagePath, title?, message?)`：本地图片/截图预览确认弹窗，返回布尔值
  - `api.countdown(title, message, seconds)`：倒计时自动执行弹窗，点取消返回 `false`
  - `api.form(title, fields)`：单页多字段表单（`input`/`password`/`number`/`decimal`/`switch`/`slider`），返回 JSON 对象字符串 `{ key: value, ... }`，取消返回 `""`
- 网络与 Shell 补充：
  - `api.httpUpload(url, filePath, fileField, formFieldsJson?, headersJson?)`：原生 `multipart/form-data` 上传文件
  - `api.shell(cmd)` 运行在 App 隔离 mount namespace；若需访问其他 App 的 `/data/data/<pkg>`，请改用 `api.shellMaster(cmd)`（`su -mm -c`）
  - `api.openAiChat(prompt)` 支持单参数调用（第 2 参数 `imagePath` 可选）
- **Rhino ES6 限制**：可用 `var/let/const`、箭头函数、模板字符串、`JSON`、`Map/Set`、`for...of`；
  **禁止** `async/await`、可选链 `?.`、空值合并 `??`、`console.log`、`setTimeout`、`Promise`、ES2020+ 新语法。
  等待用 `api.sleep(毫秒)`；写日志用 `api.log()`。
- 脚本是同步顺序执行的；网络请求用 `api.httpGet/httpPost`（同步阻塞）。
- `api.*` 返回值已是原生 JS 类型（字符串就是 `string`，可直接 `trim/replace/JSON.parse`）；**不要把字符串再 `JSON.stringify`**（会变成外层带引号、内部 `\"` 转义的字符串字面量）；解析大模型/接口返回的 JSON 文本前先 `String(x).trim()` 并去掉 ``` 代码块标记；`typeof x === "object"` 兜底只应用于真正的 JS 对象，不要对字符串返回值做 `JSON.stringify`。
- 不要凭空编造 `api.*` 方法——拿不准就重新查 `/api/docs`。
- 涉及 `api.reboot` / `api.softReboot` / `api.deleteFile` / `api.forceStopApp` / `api.killBackgroundApps`
  / `api.setAirplaneMode` 等破坏性或影响系统状态的调用，先向用户确认再生成/运行。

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
// 可选一次性初始化（首次运行或代码修改后自动执行一次）
function init(ctx) {
    if (!api.storeGet("note_default", "")) {
        api.storeSet("note_default", "默认内容");
    }
}

// 读取触发上下文
api.log("action=" + ctx.triggerAction + " fg=" + ctx.foregroundApp);

// 弹出单级选择菜单（返回索引，取消返回 -1）
var idx = api.choose("快捷操作", ["选项A", "选项B"]);
if (idx === 0) { /* ... */ }

// 弹出无限级自定义菜单（支持日期/时间/日期时间/文本/密码/数字/滑块/开关/多选/颜色/评分）
var raw = api.menuEx("自定义弹窗", [
    {
        title: "日期与时间",
        children: [
            { title: "选择日期", type: "date", key: "date", defaultValue: "2026-12-27" },
            { title: "选择时间", type: "time", key: "time", defaultValue: "14:30" },
            { title: "日期时间", type: "datetime", key: "dt", defaultValue: "2026-12-27 14:30" }
        ]
    },
    {
        title: "输入与控件",
        children: [
            { title: "自定义备注", type: "input", key: "note", defaultValue: api.storeGet("note_default", "默认内容"), hint: "请输入", multiline: true },
            { title: "金额", type: "decimal", key: "amount", defaultValue: "28.5", min: 0, max: 99999 },
            { title: "亮度", type: "slider", key: "bright", defaultValue: "60", min: 0, max: 100, step: 5, unit: "%" },
            { title: "自动同步", type: "switch", key: "sync", defaultValue: "true" },
            { title: "标签多选", type: "multi", key: "tags", options: ["餐饮", "交通", "购物"], defaultValue: "餐饮" },
            { title: "颜色", type: "color", key: "color", defaultValue: "#07C160" },
            { title: "评分", type: "rating", key: "rate", defaultValue: "4", max: 5 }
        ]
    }
]);
if (raw) {
    var picked = JSON.parse(raw); // { value, title, type, path, key?, text?, selected? }
    api.log(picked.key + " = " + picked.value);
}

// 解析 HTTP JSON
var resp = api.httpGet("https://example.com/api");
try { var data = JSON.parse(resp); api.log(data); } catch (e) { api.log("解析失败: " + e); }

// 持久化变量（跨触发）
var count = parseInt(api.storeGet("count", "0"), 10) + 1;
api.storeSet("count", String(count));
```
