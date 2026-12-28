# 购物 AI 分摊记账（ShortcutX × 钱迹）

基于 **ShortcutX**（Android / HyperOS Xposed 快捷键自动化模块）与 **Frida 隔离注入** 的购物订单 AI 分摊记账脚本。支持 **系统分享图片** 或 **快捷键截屏** 触发，全程在 ShortcutX 弹窗内完成识别、编辑、预览与保存，直接调用钱迹（`com.mutangtech.qianji`）进程内原生逻辑上传订单图片并写入账单触发云同步。

> 本 README 面向后续接手调试与维护的开发者 / AI，记录了当前架构、环境信息、硬性约束、部署命令与常见故障排查。

---

## 1. 文件结构

```text
D:\AntigravityProjects\QianJi\
├── shopping_ai_qianji.js    # 主脚本（ShortcutX ID: shortcutx_shopping_ai_qianji，~78KB）
├── qianji_frida_handler.js  # 钱迹专属 Frida 扩展（按脚本隔离，~20KB）
├── tmp/                     # 本地逆向与 API 文档快照（qianji.apk / qianji_src / docs_v*.json）
└── README.md                # 本文档
```

两个脚本**严格分离、互不内嵌**：
- `shopping_ai_qianji.js` 运行在 ShortcutX 的 **Rhino 1.7.15（VERSION_ES6 解释模式）** 中。
- `qianji_frida_handler.js` 隔离保存在 ShortcutX 的 `files/shortcutx_shopping_ai_qianji/frida_com.mutangtech.qianji.js`，通过 `ContentProvider.openFile`（`ParcelFileDescriptor`）流式下发到钱迹进程（**已无 Binder 512KB / ~9KB 体积限制**，HTTP 单次请求体上限 8MB）。

---

## 2. 运行环境与关键参数

| 项目 | 值 |
| --- | --- |
| 测试设备 | `ddec6a46`（Android / HyperOS，已 Root） |
| ADB 路径 | `D:\AntigravityProjects\SniperSiege\tools\platform-tools\adb.exe` |
| 反编译工具 | `D:\AntigravityProjects\SniperSiege\tools\`（`jadx` 1.5.7 / JDK 17） |
| ShortcutX 包名 | `com.lilinnan.shortcutx`（**曾变更过包名**，原为 `com.shortcutx`） |
| ShortcutX API | `http://127.0.0.1:18765`（需 `adb forward tcp:18765 tcp:18765`） |
| ShortcutX 版本 | `0.23.0`（支持 13 命名空间 API、`api.ui.*`、`excludeFromScreenshot`、`acquireKeepAlive`） |
| 钱迹包名 / 版本 | `com.mutangtech.qianji` / `4.5.7`（`versionCode=1296`） |
| 主脚本 ID | `shortcutx_shopping_ai_qianji` |

---

## 3. 核心架构与数据流

### `main(ctx)` 执行流程
1. **锁屏检查** → 立即弹出 `{ excludeFromScreenshot: true }` 的加载框（`api.ui.loading`），消除延迟感知。
2. **获取图片（必须在唤醒钱迹前执行，防止截到钱迹界面）**：
   - 系统分享触发（`ctx.triggerAction === "share"` / `ctx.sharedFiles[0]`）直接使用分享文件；
   - 快捷键触发调用 `api.screen.capture()`（自动透明穿透 `excludeFromScreenshot: true` 弹窗，无黑块）。
3. **后台保活（`try ... finally`）**：
   - 调用 `api.app.acquireKeepAlive("com.mutangtech.qianji")` 快照原状并临时放开 HyperOS PowerKeeper 省电策略（`noRestrict` + `MILLET` + `standby-bucket active` + Doze 白名单 + `appops allow` + 立即解冻）。
   - 无论正常完成、取消、报错还是提前退出，均在 `finally` 里调 `api.app.restoreKeepAlive(snap)` 恢复原状态。
4. **图片压缩** → `api.screen.resizeImage(path, maxWidth)`（默认 `1280`，可设为 `1080` / `1600` / `原图`）。
5. **确保 Frida 就绪**：
   - 调用 `api.app.thaw(QJ_PKG)`；若 `pidof` 为空则发后台广播 `AutoRecordGetBillInfoReceiver` 冷唤醒（**纯后台，不拉起钱迹 UI**）。
6. **读取真实元数据** → `callFrida("getMeta", [preferredBookId])` 返回 `{ userId, currentBook, books, assets, categoryTree }`。
7. **AI 视觉识别** → `api.ai.chat(prompt, workPath)`（内置 OpenAI 兼容模型，支持自定义提示词与重试；失败仅弹 Toast `"AI 识别失败"`，无商品仅弹 Toast `"未识别到商品"`）。
8. **金额分摊** → 按各商品 `priceCents` 使用**最大余数法**以整数分精确分摊 `paidCents`，严格保证各条之和等于实付金额。
9. **交互编辑（`reviewLoop`）** → 单窗口持久化会话 `api.ui.open(...)` + `dlg.push` / `dlg.pop` / `dlg.popTo` / `dlg.patch`。
10. **图片上传与保存（纯 Frida，无 DB/MMKV/force-stop 兜底）**：
    - 通过 `api.shell.execMaster` 将压缩图片复制到 `/data/data/com.mutangtech.qianji/cache/sx_up_<key>.jpg`（`chown` + `chmod 600`）；
    - 调用 `callFrida("uploadImage", [stagedPath, fileKey], 35000)`，在钱迹进程内复用原生 `UploadManager.syncPut(...)` 上传七牛并在 `finally` 删除临时文件；
    - 调用 `callFrida("saveBills", [payload], 15000)` 写入 `Bill`（含 `IMAGES = [imageKey]`、`STATUS = 2`）、用整数分更新 `user_asset` 余额、发送本地通知并触发 `SyncMgr.startPush(ctx)` 云同步。

### `settings(ctx)` 独立设置入口
- 优先读取 `api.store.get("cached_asset_names", "[]")`，**0ms 秒开设置弹窗**，不阻塞唤醒钱迹。
- 与主流程「设置」子页共用 `buildSettingsPage` / `handleSettingsFlowEvent`。
- 「刷新钱迹资产列表」会临时 `acquireKeepAlive` → `ensureFridaReady` → `getMeta` → 更新缓存 → `restoreKeepAlive`。

---

## 4. Frida 扩展脚本（`qianji_frida_handler.js`）

### 导出方法（`sxExport`）
| 方法 | 参数 | 说明 |
| --- | --- | --- |
| `getClassMap(force)` | `boolean` | 返回 `{ ok, meta: { versionCode, versionName, source }, cls }`；`force=true` 强制重新全量特征探测 |
| `ping()` | 无 | 返回 `{ ok, isLogin, userId, clsSource }` |
| `getMeta(preferredBookId?)` | `number?` | 读取全部账本、资产账户与目标账本支出分类树 |
| `getUploadToken()` | 无 | 优先读自建缓存 `SharedPreferences("shortcutx_qj_tok")`；过期则通过 Volley `il.c.buildSyncStringRequest().e(RequestFuture, 8000)` 同步刷新 |
| `uploadImage(filePath, fileKey?)` | `string, string?` | 内部确保 Token 有效后，调钱迹原生 `ml.c.INSTANCE.value.buildUploadManager(1).syncPut(file, key, token, null)` 上传，并在 `finally` 删除 `file` |
| `saveBills(payload)` | `object` | `{ bookId, assetId, assetName, timeSec, imageKey, items: [{ name, money, categoryId, remark }] }` |

### 关键踩坑记录（修改时务必注意）
1. **钱迹 `common/uploadtoken` 接口参数与返回字段**：
   - 参数名是 **`uid`**（`wa.c.PARAM_USER_ID`），**不是** `userid`（传错会返回 `ec:8888 抱歉,该账号不存在`）。
   - 返回 JSON 中 Token 在 **`data.v`**（不是 `data.token`），过期时间戳在 Token 的 Base64 策略 JSON 的 `deadline` 字段里。
   - 请求必须走钱迹进程内（含 `JNIHelper.requestId` / `JNIHelper.a` 签名头和 `utoken`）。
2. **为什么不用 `Java.registerClass` + `CountDownLatch` 调 `pf.a.getUploadToken`**：
   - 实测挂 `xl.d` 回调在 Volley 超时后仍不触发，导致盲等 `CountDownLatch`。改用 **`RequestFuture.newFuture()` + `il.c.buildSyncStringRequest()`** 同步执行后稳定 `<1s` 返回并能拿到真实 Volley 异常。
3. **Frida `SharedPreferences` 重载**：
   - `getLong(String, long)` / `putLong(String, long)` 必须传 **原始 JS 数字**（`0` / `exp`），传 `java.lang.Long.valueOf(...)` 会报重载不匹配。
4. **抗混淆机制（`resolveClasses` + `probeClasses`）**：
   - `Context` 优先用 Android 原生 `ActivityThread.currentApplication()`（不依赖 `oa.a`）。
   - Token 缓存在自建 `SharedPreferences("shortcutx_qj_tok")`（不依赖 `za.c`）。
   - `versionCode` 变化时自动按唯一未混淆方法签名扫描并缓存 10 个核心类到 `SharedPreferences("shortcutx_qj_cls")`：`userMgr`（`ib.b`）、`bookMgr`（`fe.k`）、`volleyHelper`（`vl.a`）、`reqBuilder`（`il.c`）、`uploadFactory`（`ml.c`）、`syncMgr`（`hh.c`）、`billHelper`（`dbhelper.o`）、`catHelper`（`dbhelper.t`）、`assetHelper`（`dbhelper.b`）、`bookHelper`（`dbhelper.p`）。
   - `idUtil`（`db.h`）、`billEvent`（`se.c`）、`eventBus`（`ie.a`）均为可选，缺失时 `try/catch` 安全降级。
5. **反编译已确认（4.5.7 / 1296）**：
   - 钱迹 `ml.c` / `ml.k` 只负责拿着**现成 Token** 上传七牛，不负责获取 Token。
   - `AddBillIntentAct`（`qianji://publicapi/addbill`）不支持附带图片且有 3000ms 冷却，因此必须走 Frida。

---

## 5. UI 规范与用户硬性约束（勿随意改动）

维护时请严格保留以下约定：
- **无 emoji、无副标题、无面包屑**。
- **两层交互规范**：
  - 所有编辑、选择、浏览、设置项均使用 `api.ui.open` + `dlg.push` / `dlg.pop` **单窗口平滑页面栈**（禁止混用 `prompt` / `pick` / `form` / `multiPick` 等叠加窗）；
  - 仅**阻断性确认**（`api.ui.show` / `api.ui.confirm`）与**异步状态**（`loading` / `progress` / `result`）允许叠加弹窗。
- **按钮布局**：
  - 正常操作：左取消（`secondary`），右微信绿确认（`primary`）；
  - **危险/删除操作**（删除商品、退出记账、恢复全部默认提示词）：统一走 `confirmDanger()`，**左红色危险确认（`danger`），右灰色取消（`secondary`）**。
- **业务规则**：
  - **仅原价（成交价）可编辑**，记账金额永远按比例自动分摊且只读展示；
  - 新增/编辑商品成交价必须 `> 0`，否则原地 `dlg.patch(..., { error })` 标红拦截；
  - 根页**系统返回键** = 2 秒双击退出 Toast；**底部「取消」按钮** = 弹出 `confirmDanger`；**点外部遮罩**（`source === "outside"`）忽略；
  - 切换账本时若目标账本无支出分类（如「公积金账本」），必须清空为 `EMPTY_CATEGORY`（`categoryId: -1`）；切换前会提示并严格只从目标账本分类树中匹配；
  - `common_assets` 是**白名单**（常用资产），不是黑名单；4 项提示词均支持自定义，不加 `5./6./7.` 编号前缀；
  - **支付账户**与**常用资产**常驻 `searchable: true`；**选择分类**使用 `list.searchItems` 实现**不跳页、原地搜父分类与全部子分类**；
  - 返回上一级优先用 `dlg.patch(...)` 局部刷新，配合原生 `preserveScroll` 保持滚动位置；
  - AI 失败 / 空商品仅弹 Toast（`"AI 识别失败"` / `"未识别到商品"`，不加「已结束」）；
  - **无 DB / MMKV / `force-stop` 兜底**，Frida 未挂载直接报错提示。

---

## 6. 部署与调试命令（Windows PowerShell 5.1）

### 建立端口转发与连通检查
```powershell
$adb = "D:\AntigravityProjects\SniperSiege\tools\platform-tools\adb.exe"
& $adb forward tcp:18765 tcp:18765
Invoke-RestMethod "http://127.0.0.1:18765/api/ping"
```

### 同步主脚本 + Frida 扩展
```powershell
$base = "http://127.0.0.1:18765"

# 1. 部署主脚本
$sCode = [System.IO.File]::ReadAllText("D:\AntigravityProjects\QianJi\shopping_ai_qianji.js", [System.Text.Encoding]::UTF8)
$sBody = @{ id = "shortcutx_shopping_ai_qianji"; name = "购物 AI 分摊记账"; code = $sCode; overwrite = $true } | ConvertTo-Json -Depth 3 -Compress
Invoke-RestMethod "$base/api/scripts" -Method Post -ContentType "application/json; charset=utf-8" -Body ([System.Text.Encoding]::UTF8.GetBytes($sBody))

# 2. 部署隔离 Frida 扩展（修改后需彻底划掉钱迹重开生效）
$fCode = [System.IO.File]::ReadAllText("D:\AntigravityProjects\QianJi\qianji_frida_handler.js", [System.Text.Encoding]::UTF8)
$fBody = @{ code = $fCode } | ConvertTo-Json -Compress
Invoke-RestMethod "$base/api/scripts/shortcutx_shopping_ai_qianji/frida/com.mutangtech.qianji" -Method Put -ContentType "application/json; charset=utf-8" -Body ([System.Text.Encoding]::UTF8.GetBytes($fBody))
```

### 查看运行日志 & 单独调用 Frida RPC
```powershell
# 查看最近日志
(Invoke-RestMethod "http://127.0.0.1:18765/api/logs?limit=30").items | ForEach-Object { "[$($_.time)] $($_.level): $($_.message)" }

# 查看 Frida 注入状态
Invoke-RestMethod "http://127.0.0.1:18765/api/scripts/shortcutx_shopping_ai_qianji/frida"

# 强制重新探测钱迹混淆类（升级钱迹后排查用）
$call = @{ method = "getClassMap"; args = @($true); timeoutMs = 15000 } | ConvertTo-Json -Compress
Invoke-RestMethod "http://127.0.0.1:18765/api/scripts/shortcutx_shopping_ai_qianji/frida/com.mutangtech.qianji/call" -Method Post -ContentType "application/json" -Body $call
```

### 拉取最新 ShortcutX API 文档
```powershell
Invoke-RestMethod "http://127.0.0.1:18765/api/docs?full=1" | ConvertTo-Json -Depth 8 | Out-File "D:\AntigravityProjects\QianJi\tmp\docs_latest.json" -Encoding utf8
```

---

## 7. Rhino 与 ShortcutX 命名空间 API 约束

- **语法限制**：可用 ES6 基础语法（`var/let/const`、箭头函数、模板字符串），**禁止** `async/await`、`?.`、`??`、`console.log`、`setTimeout`、`Promise`。日志用 `api.log()`，延时用 `api.sleep(ms)`。
- **已全面迁移至 13 个命名空间**（旧版顶层扁平方法已移除）：
  - 顶层仅保留：`api.log`、`api.toast`、`api.sleep`、`api.sleepUntil`、`api.getScriptId`
  - 常用命名空间：`api.ui.*`、`api.app.*`、`api.screen.*`、`api.ai.chat`、`api.store.*`、`api.fs.*`、`api.device.*`、`api.shell.execMaster`、`api.frida.*`、`api.util.*`
- **`api.frida.call` / `api.frida.status` / `api.app.getPowerPolicy` / `api.ui.*`** 均直接返回原生 JS 对象/数组，无需 `JSON.parse`。
- **注意**：`POST /api/run` 运行的是**临时脚本上下文**，没有 `shortcutx_shopping_ai_qianji` 的隔离 Frida 扩展；调试 Frida 方法请走 `POST /api/scripts/shortcutx_shopping_ai_qianji/frida/com.mutangtech.qianji/call`。

---

## 8. 常见问题速查

| 现象 | 原因 / 处理 |
| --- | --- |
| 换包名 / 重装 ShortcutX 后内容全丢 | 重新执行第 6 节部署命令；并在手机上重配 LSPosed 作用域（**钱迹 + 系统框架**）、OpenAI Key、分享入口、快捷键及 ShortcutX 自身「无限制」省电策略；最后划掉钱迹重开一次。 |
| 提示「Frida 未挂载」 | 确认 LSPosed / Vector 作用域已勾选「钱迹」并冷重启钱迹；查看 `/api/scripts/shortcutx_shopping_ai_qianji/frida` 的 `handlers`。 |
| 重复分享弹出提示但没出弹窗 | 上一个脚本实例尚未退出，ShortcutX 防重入锁跳过重复触发；关闭上一轮弹窗后再试。 |
| 钱迹大版本升级后报错 | 先调 `getClassMap(true)` 看哪个字段失效；若特征探测未命中，拉取新版钱迹 APK 用 `jadx` 反编译对照 `DEFAULT_CLS` 与 `probeClasses` 更新。 |
| 物理按键（双击音量下/五击电源）不触发 | 属于 ShortcutX 宿主 `system_server` Hook 层问题（非本脚本问题），模块更新后需软重启/重启系统并确认作用域含「系统框架」。 |
