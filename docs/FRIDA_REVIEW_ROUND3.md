# ShortcutX Frida 子系统第三轮 Code Review 问题清单与修复思路

> 本文档是在前两轮重构与修复（`FRIDA_DESIGN_REVIEW.md`、`FRIDA_REVIEW_ROUND2.md`）基础上的第三轮全量 Code Review 结果。
> 本轮共识别出 **5 项高危问题（Must Fix）**、**6 项中危问题（Should Fix）** 以及 **7 项低危/性能/健壮性优化项**，以下逐项给出根因分析、修复思路与验收标准，供开发人员对照修改。

> **修复状态（2026-12-30）**：本清单全部 18 项（R3-1 ~ R3-18）及复审中发现的收尾细节均已修复完成。

---

## 一、修复进度 Checklist

### 高危（Must Fix）
- [x] **R3-1**：ShortcutX 覆盖更新（不重启手机）后，`sModulePath` 指向已删除的旧 APK 路径导致全量目标 App 注入失败
- [x] **R3-2**：Binder 模式下 `alive.json` 从未落盘，宿主重启后 0~60s 内状态误判离线且无法发现子进程热重载
- [x] **R3-3**：热重载发生语法错误或顶层运行异常时外层仍返回 `ok: true`，UI 与多进程重载误报成功
- [x] **R3-4**：跨脚本隔离绕过——普通脚本调用 `api.frida.call(pkg, "__reload", ...)` 可卸载/覆盖同 App 内其他脚本
- [x] **R3-5**：`handleRequestScript` 与未鉴权广播共用 `PENDING_DOWNLOADS`（单包配额=2），并发多进程或伪造广播可驱逐合法握手

### 中危（Should Fix）
- [x] **R3-6**：纯子进程 `// @early` 标记在主进程启动握手时被误删
- [x] **R3-7**：`rebind` 将 `st.injected` 复位为 `false`，导致瞬态离线与 Binder 通道退化
- [x] **R3-8**：`System.load` 失败后 `sActiveBridge`、接收器、线程与明文 `.script.so` 全部泄漏残留
- [x] **R3-9**：HyperOS 双开（User 0 / User 999 共存）多处路由与文件目录解析丢失 `userId`
- [x] **R3-10**：Binder PFD 管道缺少读取上限（OOM 风险），且同步大回包采用 5 秒延迟关闭 `readEnd` 易阻塞写线程
- [x] **R3-11**：`FridaCallbackDispatcher.ACTIVE_SYNC_DEADLINES` 存在 `ConcurrentHashMap` 移除竞态

### 低危与性能/健壮性优化（Nice to Fix）
- [x] **R3-12**：反向回调鉴权每次抢全局锁并从磁盘重新解析 `internal.xml`（R2-8 性能优化遗漏）
- [x] **R3-13**：脚本删除/移除时的 `.early`/`.processes` 同步与待下载缓存清理遗漏
- [x] **R3-14**：非首发加载包（`!isFirstApplication`）经 `normalizeProcessName` 误判为主进程并尝试注入
- [x] **R3-15**：`MainActivity.openFridaExtensionManager` 每次刷新新建单线程池且未 `shutdown()` 导致线程泄漏
- [x] **R3-16**：`ScriptEngine` 静态扫描未处理正则字面量及 `var/const onFrida = ...` 表达式写法
- [x] **R3-17**：目标进程崩溃触发 `linkToDeath` 时未快速失败在途 `FridaRpcClient.PENDING`
- [x] **R3-18**：广播回包异常回退写盘后未补发 `replyFile` 通知 + 两个微小细节（`pruneOldOutboxFiles` 空扫与 `_txQueue` 队头保护）

---

## 二、高危问题详解（Must Fix）

### R3-1：ShortcutX 覆盖更新后，`sModulePath` 失效导致全部目标 App 注入失败

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L342-L343, L1604-L1616）
- **现状与根因**：
  1. `MainHook.initZygote` 在开机 Zygote 初始化阶段捕获了旧版 APK 路径 `sModulePath`。Android 11+ 覆盖安装 ShortcutX 时，系统会将新 APK 安装至新的随机目录 `/data/app/~~<newRand>==/com.lilinnan.shortcutx-.../base.apk` 并删除旧目录。
  2. `startInjector` 无条件优先采用 `sModulePath` 而未检查其文件是否仍然存在。
  3. `extractGadget` 在比对本地 `libfrida-gadget.so` 和 `.so.meta` 之前，先直接执行 `new ZipFile(moduleApk)`；结果即便目标目录里的 Gadget 早已解压且版本完全一致，也会因为打开已删除的旧 APK 直接抛出 `FileNotFoundException` 中断注入。
- **修复思路**：
  1. **缓存命中前置**：在 `extractGadget` 进入文件锁后，先根据宿主传来的 `expectedMeta`（`size:crc`）校验本地 `target` 文件大小与 `GADGET_META_FILE` 内容；若已匹配直接返回，根本不需要打开 APK。
  2. **APK 路径可用性回退**：仅当确实需要解压时再解析 `moduleApk`——优先使用 `sModulePath` 但必须先判断 `new File(sModulePath).isFile()`；若失效（覆盖更新未重启场景），再回退到经过路径合法性校验的 `reply.getString("moduleApk")`（限制前缀为 `/data/app/` 且路径包含 ShortcutX 包名，避免任意路径加载）。
- **验收标准**：
  - 在不重启手机的前提下通过 `adb install -r` 覆盖安装新版 ShortcutX，重启目标 App 后 Frida 仍能正常注入（Gadget 未变化时零解压，Gadget 变化时能从新版 APK 正常重新解压）。

---

### R3-2：Binder 模式下 `alive.json` 从未落盘，宿主重启后 0~60s 误判离线

- **涉及文件**：
  - `app/src/main/assets/frida_bridge.js`（L480-L494, L1072-L1074, L1097-L1112）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L583-L618）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L228-L240）
- **现状与根因**：
  1. 正常启动时 Java 端往往在几毫秒内连上 `s.sock` 并下发 `{type:'transport', binder:true}`，早于 `frida_bridge.js` 的 30ms `setTimeout`，导致 `_writeAliveNative()` 因 `if (_binderTransport) return;` 一次都不执行，`alive.json` 要么不存在，要么保留上次启动的过期 PID。
  2. ShortcutX 进程重启后，`binderDied()` 触发下发 `{type:'transport', binder:false}`，但 `_handleHostFrame` 仅更新了布尔值，未立即补写 `alive.json`，需等待最多 60 秒才由周期定时器落盘。
  3. 在这 0~60 秒内，新启动的 ShortcutX 内存状态为空，`isAliveChecked` 查 `pidof` 后读不到有效 `alive.json`，导致 `status()` / `list()` 误报离线，且 `reload()` 无法发现已存活的子进程。
- **修复思路**：
  1. 区分“**按事件触发的一次性落盘**”与“**60s 周期刷盘**”：启动就绪、`_reloadOwners` 变更方法表、`sx.export` 防抖同步时强制写一次 `alive.json`（单次写入对闪存无负担，也方便 `adb` 排障）；仅 60s `setInterval` 跳过 `_binderTransport === true`。
  2. 在 `_handleHostFrame` 收到 `msg.type === 'transport'` 且 `_binderTransport` 从 `true` 降级为 `false` 时，立即调用一次 `_writeAliveNative()` 刷新最新 `ts` / `pid` / `tables`。
- **验收标准**：
  - 目标 App 走 Binder 正常注入后，强杀并立刻重启 ShortcutX，在 2 秒内调用 `api.frida.status` / `list` / `reload`（含纯子进程场景）均能准确识别在线、PID 与导出方法表。

---

### R3-3：热重载出现语法错误或运行异常时，外层仍返回 `ok: true`

- **涉及文件**：
  - `app/src/main/assets/frida_bridge.js`（L901-L955, L1035-L1038）
  - `app/src/main/java/com/lilinnan/shortcutx/ScriptEditorActivity.java`（L332-L335）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L254-L261）
- **现状与根因**：
  - `_loadOwnerEntry` 捕获语法错误或顶层执行异常后返回 `{ ok: false, error }`；`_reloadOwners` 将结果数组正常返回给 `_processCmd`，后者用 `encodeOk(id, result)` 包成顶层 `{"ok": true, "result": {"reloaded": 1, "results": [{"ok": false, ...}]}}`。
  - 编辑器 UI 和多进程 `FridaRpcClient.reload` 均直接判断外层 `optBoolean("ok", false)`，导致热重载失败时界面仍弹出“热重载成功”，多进程汇总也返回 `ok: true`。
- **修复思路**：
  - 在目标侧 `_processCmd`（或 `_reloadOwners` 返回结果上增加 `allOk` / 失败摘要），使 `__reload` 在存在任意 `entry.ok === false` 时顶层 `ok` 为 `false` 并附带 `error` 与完整的 `result`（保留每个 owner 的明细，方便调试定位）；
  - 或在宿主侧 `FridaRpcClient.reloadSingle` 解析 `result.results` 统一收敛外层 `ok` 与 `error` 字段，确保 UI、REST API 与脚本调用方拿到的 `ok` 语义完全一致。
- **验收标准**：
  - 故意写入语法错误或顶层 `throw new Error("boom")` 后点击“热重载到目标 App”，返回顶层 `ok: false` 且 UI Toast 正确提示失败，同时语法错误不破坏旧版已注册 Handler。

---

### R3-4：跨脚本隔离绕过——`api.frida.call(pkg, "__reload", ...)` 可影响其他脚本

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L176-L185）
  - `app/src/main/assets/frida_bridge.js`（L971-L977, L1009-L1012）
- **现状与根因**：
  - `FridaRpcClient.call()` 对外暴露给所有 Rhino 脚本，但未限制 `method` 名称不能为 `__reload`。
  - 目标侧 `_builtins.__reload(_owner, args)` 忽略了调用方 `owner`，直接按参数中的 `replaceAll` 和任意 `entry.owner` 执行卸载与重载。
  - 结果脚本 A 只要也配置了同一目标 App 的 Frida 脚本，就可以直接调用 `api.frida.call(pkg, "__reload", [{ owners: [...], replaceAll: true }])`，卸载、覆盖或冒充同进程内的脚本 B。
- **修复思路**：
  - **宿主侧拦截**：在 `FridaRpcClient.call()` 入口禁止调用 `__reload`（或禁止所有 `__` 前缀保留方法，仅显式放行只读的 `__ping` / `__list`），`__reload` 只能由内部 `reloadSingle()` 发起。
  - **目标侧纵深防御**：在 `frida_bridge.js` 的 `_builtins.__reload(owner, args)` 中校验调用方身份——当 `owner !== '__system'` 时，强制 `replaceAll = false`，并过滤/拒绝任何 `entry.owner !== owner` 的重载项。
- **验收标准**：
  - 脚本 A 调用 `api.frida.call(pkg, "__reload", ...)` 被宿主直接拒绝返回错误；即便绕过宿主直接向目标发送带非 `__system` owner 的 `__reload` 帧，也无法影响脚本 B。

---

### R3-5：`handleRequestScript` 与广播路径共用 `PENDING_DOWNLOADS`，高并发或伪造广播可驱逐合法握手

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L200-L220, L379-L384, L443-L459）
- **现状与根因**：
  - `handleRequestScript`（直连 Provider 返回 PFD，压根不使用 nonce URI 和 `openFile`）为了复用逻辑调用了 `provisionOneTimeScript`，先把临时文件放进全局 `PENDING_DOWNLOADS`（单包上限 `MAX_PENDING_PER_PKG = 2`），15 行后再 `remove(nonce)` 打开 PFD。
  - 带来两个竞态：
    1. 多进程 App 同时冷启 3+ 个进程时，进程 3 触发 `evictOldestForPackage` 会删掉进程 1 还没来得及 `remove` 的临时文件，导致进程 1 报错 `script cache missing`；
    2. 第三方未授权 App 发 2 条伪造的 `FRIDA_NEED_SCRIPT` 广播，同样能把目标 App 正在进行的已鉴权 `request_script` 握手条目驱逐删除。
- **修复思路**：
  - 将“**编译脚本并写入临时文件**”抽取为纯内部辅助方法（不写入 `PENDING_DOWNLOADS`、不生成 URI）：
    - `handleRequestScript`（已鉴权直连路径）直接拿临时文件 → `ParcelFileDescriptor.open` → 立即 `unlink` 删除，全程不碰 `PENDING_DOWNLOADS`；
    - 仅 `FridaScriptReceiver`（旧广播降级路径）才生成 nonce URI 并登记到 `PENDING_DOWNLOADS`。
- **验收标准**：
  - 目标 App 并发冷启 4 个进程同时发起 `request_script`，同时外部持续发送伪造 `FRIDA_NEED_SCRIPT` 广播，4 个进程的直连握手 100% 成功且互不驱逐。

---

## 三、中危问题详解（Should Fix）

### R3-6：纯子进程 `// @early` 标记在主进程启动握手时被误删

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L696-L698）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L207-L214）
  - `app/src/main/java/com/lilinnan/shortcutx/FridaScriptReceiver.java`（L114-L120）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L321-L324）
- **现状与根因**：
  - `FridaStore.hasEarlyDirective` 明确设计为“包内任意脚本（含仅针对子进程的脚本）声明 `@early` 都需保留共享目录的 `.early`”。
  - 但当包内只有 `// @early` + `// @process :tools` 脚本时，主进程握手走到 `FridaStore.buildPayload` 的 `owners.length() == 0` 分支，此处硬编码返回 `early = false`（忽略了前面已算出的 `earlyFlag[0]`）；Provider/Receiver 也没在 `!hasScript` 分支回传 `early`；`FridaRuntime` 更是直接 `updateEarlyMarker(rootDir, false)` 把 `.early` 删除。
- **修复思路**：
  - `buildPayload` 在 `owners.length() == 0` 分支返回 `earlyFlag[0]`；
  - Provider 与 Receiver 无论 `hasScript` 真假（只要无错误）都透传 `early` 字段；
  - `FridaRuntime` 在 `!hasScript && isMainProcess && noError` 分支改为 `updateEarlyMarker(rootDir, reply.getBoolean("early", false))`（仅当 `cleanupRuntime == true` 时清理整个目录）。
- **验收标准**：
  - 仅配置 `// @early` + `// @process :tools` 后重启目标 App 主进程，`<rootDir>/.early` 保持存在，子进程启动能正常等待早注入。

---

### R3-7：`rebind` 将 `st.injected` 复位为 `false`，造成瞬态离线与 Binder 退化

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L304-L306）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L194-L216）
- **现状与根因**：
  - `registerTargetBinder` 为防 R2-5（`request_script` 后 `System.load` 失败）固定将 `st.injected = false`。
  - 但 `handleRebindCall` 的调用方已经是注入成功、运行中且通过 `bridgeToken` 校验的 `SocketBridge`，将其重置为 `false` 会在 `rebind` 到异步 `hello` 落入 `INTAKE_EXECUTOR` 期间造成误判离线与通道退化；若 `hello` 碰巧被队列丢弃，新绑定的 Binder 会永久无法被 `getTargetBinder` 使用。
- **修复思路**：
  - 给 `registerTargetBinder` 增加 `boolean alreadyInjected` 参数：`handleRequestScript` 传 `false`，`handleRebindCall` 传 `true` 并刷新 `st.lastSeenMs`。
- **验收标准**：
  - ShortcutX 重启后触发 `rebind`，无需等待后续 `hello` 异步完成，紧接着的下一次 `api.frida.call` 即直接命中 Binder 通道。

---

### R3-8：`System.load` 失败后的资源泄漏与明文 `.script.so` 残留

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L379-L405）
- **现状与根因**：
  - `startInjector` 在 `System.load(loadLib)` 之前就设置了 `sActiveBridge = bridge` 并调用 `bridge.registerBroadcastReceiver()`（注册广播 + 启动 `HandlerThread` + 开启 1.5s 轮询）。
  - 一旦 `System.load` 抛异常，这些资源全部不会被回收，`sActiveBridge` 保持非空导致 `TargetBinder` 的空指针保护失效，且刚下载的 `libfrida-gadget.script.so`（含明文 `bridgeToken`、`ownerToken` 及用户代码）因为永远收不到 `hello` 而长期留在磁盘上。
- **修复思路**：
  - 给 `SocketBridge` 增加 `shutdown()` 方法（注销 `BroadcastReceiver`、退出 `HandlerThread`、取消 `mHostBinder` 的 `unlinkToDeath`）；
  - 在 `startInjector` 的 `catch` 分支（或根据 `loaded` 标志在 `finally` 中）：若 `System.load` 未成功，立刻删除 `scriptTarget`、置空 `sActiveBridge` 并调用 `bridge.shutdown()`。
- **验收标准**：
  - 模拟 `System.load` 抛出 `UnsatisfiedLinkError` 后，检查磁盘确认 `libfrida-gadget.script.so` 已被清理，无 `shortcutx-frida-ipc` 残留线程，且 `sActiveBridge == null`。

---

### R3-9：HyperOS 双开（User 0 / User 999 共存）多处路由丢失 `userId`

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L203, L234, L250, L577, L598）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L129-L146, L224-L280）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L250-L263, L354-L366, L389-L410）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaBinderChannel.java`（L78-L82）
  - `app/src/main/assets/frida_bridge.js`（L660-L686）
- **现状与根因**：
  1. `FridaCallbackDispatcher.handleCallbackIntent` 虽然读取了 `userId`，但读 `payloadFile` 调 `outboxDir`、`CallbackRequest` 保存、异步回包调 `sendTargetFrame`、兜底写 `cbInboxDir` 时全部丢弃了 `userId`，导致双开并存时 User 999 的回调负载或回包会串到 User 0。
  2. `FridaRpcClient.handleReplyBroadcast` 读取 `replyFile` 时同样未传入 `intent` 中的 `userId`。
  3. `frida_bridge.js` 的 `_sendSyncCallbackBroadcast` 遗漏写入 `userId` extra（可通过 `Process.getUid() / 100000` 或 `android.os.Process.myUid() / 100000` 获取）。
  4. `FridaEndpointRegistry.activeStatesForPackage` 仅按 `processName` 去重，双开同开时 `reload()` 只热重载其中一个用户。
- **修复思路**：
  - 为 `FridaEndpointRegistry` 的 `resolveDataDir` / `outboxDir` / `cbInboxDir` / `getTargetBinder` 及 `FridaBinderChannel.sendTargetFrame` 提供带 `int userId` 的重载（`userId >= 0` 时精准定位 `stateKey(pkg, proc, userId)`，`< 0` 时保持原“最近活跃”兜底）；
  - `CallbackRequest` 保留 `userId` 并在整个回调读写与回包链路透传；
  - `FridaRpcClient.handleReplyBroadcast` 读 `replyFile` 时透传 `userId`；
  - `_sendSyncCallbackBroadcast` 补充 `userId` extra；
  - `activeStatesForPackage` 改按 `processName + "|" + userId` 去重，使 `reload()` 能覆盖所有在线用户的实例。
- **验收标准**：
  - 同时启动某 App 的主身（User 0）与双开（User 999），双开侧发起 >180KB 回调及异步 `sx.call` / `sx.callSync` 均能精准路由回包不串号；宿主调用 `reload` 两个用户实例均收到热重载。

---

### R3-10：Binder PFD 管道缺少读取上限，且同步大回包采用 5 秒延迟关闭 `readEnd`

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaBinderChannel.java`（L131-L162, L253-L263）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L1473-L1483）
- **现状与根因**：
  1. 宿主侧与目标侧的 `readPfdFully` 均未限制最大读取字节数（Socket 层已有 `MAX_SOCKET_FRAME_BYTES = 16MB`），若对端异常持续写入，会在 Binder 线程把内存撑爆至 OOM。
  2. `FridaBinderChannel` 返回 `TX_HOST_SYNC_CALLBACK` 大回包时，使用 `reply.writeParcelable(readEnd, 0)` 加 `Handler.postDelayed(..., 5000L)` 延迟关闭 `readEnd`。一旦目标进程在读完 >64KB 数据前崩溃，宿主自己仍握着 `readEnd` 5 秒，导致 `writePipeAsync` 的线程卡死在管道写阻塞上满 5 秒才收到 `EPIPE`。
- **修复思路**：
  1. 在两端的 `readPfdFully` 中加入 `FridaProtocol.MAX_SOCKET_FRAME_BYTES` 上限检查，超过上限立即关闭流、打告警日志并返回 `null`；
  2. `TX_HOST_SYNC_CALLBACK` 改为 `reply.writeParcelable(readEnd, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)`（Android 标准返回 fd 语义：写入 Parcel 完成 dup 后立即关闭宿主侧 `readEnd`，移除 5 秒 `postDelayed` 定时关闭）。
- **验收标准**：
  - 正常 >180KB 同步回包收发无损；超过 16MB 的异常流被安全拦截不 OOM；目标端在读取大回包中途退出时，宿主 `PFD_EXECUTOR` 写线程在毫秒级收到 `EPIPE` 退出。

---

### R3-11：`ACTIVE_SYNC_DEADLINES` 存在 `ConcurrentHashMap` 移除竞态

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L121-L154）
- **现状与根因**：
  - `registerSyncDeadline` 先 `computeIfAbsent` 取 `list` 再 `synchronized (list)` 写入，而 `unregisterSyncDeadline` / `isEndpointBlockedInSyncCallback` 在 `list.isEmpty()` 时调用 `ACTIVE_SYNC_DEADLINES.remove(key, list)`。
  - 若线程 B 拿到旧 `list` 后等待锁、线程 A 刚好清空并把旧 `list` 从 Map 移除，线程 B 最终会把自己的 deadline 写进一个已脱离 Map 的孤立列表，导致后续 `isEndpointBlockedInSyncCallback` 误返 `false`（绕过死锁守卫）。
- **修复思路**：
  - 统一使用 `ACTIVE_SYNC_DEADLINES.compute(key, (k, list) -> ...)` 原子完成“插入”、“过期清理”、“移除并在为空时返回 `null`”，消除锁外 Map 移除竞态。
- **验收标准**：
  - 多线程并发反复执行 `registerSyncDeadline` / `unregisterSyncDeadline` / `isEndpointBlockedInSyncCallback`，不出现活跃 deadline 丢失。

---

## 四、低危缺陷、性能与健壮性优化（Nice to Fix）

### R3-12：反向回调鉴权每次抢全局锁并从磁盘解析 `internal.xml`（R2-8 遗漏）
- **涉及文件**：`app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L186-L238）
- **现状与根因**：R2-8 去掉了 `hasOwnerScript` 读 `frida_<pkg>.js` 的开销，但紧接着 `verifyOwnerToken` 调用的 `getOwnerToken` 仍在每次 `sx.emit` / `sx.call` 时竞争全局 `FridaStore.LOCK` 并从磁盘用 `XmlPullParser` 解析 `internal.xml`。
- **修复思路**：增加类似 `sBridgeTokensCache` 的内存缓存（如 `ConcurrentHashMap<String, Map<String, String>>` 按 `scriptId` 缓存 token 表），在 `ensureOwnerToken`、`removeOwnerToken` 及 `ScriptStore.delete` 时同步更新/失效缓存。

### R3-13：脚本删除/移除时的标记与缓存同步遗漏
- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/data/ScriptStore.java`（L377-L392）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L384-L399）
- **现状与根因**：
  1. `ScriptStore.delete` 删除拥有 `@early` / `@process` 的脚本 A 时，若同一 `pkg` 仍有脚本 B，`pruneOrphanBridgeTokens` 不会清理该包，且未调用 `FridaHub.syncMarkersAsync`，导致目标 App 侧 `.early` / `.processes` 长期残留。
  2. `FridaStore.removeScriptForOwner` 未调用 `FridaScriptProvider.clearScriptCacheForPackages`，30s 窗口内可能遗留刚生成的旧脚本待下载缓存。
- **修复思路**：
  1. `ScriptStore.delete` 遍历 `affectedFridaPkgs`，对仍有属主的包调用 `FridaHub.syncMarkersAsync(context, pkg)`；
  2. `FridaStore.removeScriptForOwner` 与 `setScriptForOwner` 时清理对应 `pkg` 在 `FridaScriptProvider` 的待下载缓存。

### R3-14：非首发加载包（`!isFirstApplication`）可能误判为主进程
- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L151-L155）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaProtocol.java`（L103-L108）
- **现状与根因**：当目标包作为共享 UID 或插件 APK 加载进其他 App 进程时（`lpparam.isFirstApplication == false`），`lpparam.processName` 为宿主进程名，但 `normalizeProcessName` 对不以 `pkg` 开头的进程名会直接回退返回 `pkg`，导致 `isMainProcess` 误判为 `true` 并绕过 L154 过滤。
- **修复思路**：在 `FridaRuntime.onPackageLoaded` 入口直接拦截 `if (!lpparam.isFirstApplication) return;`。

### R3-15：`MainActivity.openFridaExtensionManager` 每次刷新泄漏一个常驻线程
- **涉及文件**：`app/src/main/java/com/lilinnan/shortcutx/MainActivity.java`（L740-L745）
- **现状与根因**：`refresher` 每次打开弹窗或触发 `onResume` 时都会调用 `Executors.newSingleThreadExecutor().execute(...)` 且从未 `shutdown()`，每次都会永久泄漏一个核心线程。
- **修复思路**：复用共享有界后台线程池（或使用单线程并在 `onDismiss` 时关闭，或交由已有维护线程执行）。

### R3-16：`ScriptEngine` 静态回调扫描的正则与语法边界
- **涉及文件**：`app/src/main/java/com/lilinnan/shortcutx/ScriptEngine.java`（L103-L185）
- **现状与根因**：
  1. `stripJsComments` 未识别 JS 正则字面量，若脚本中含有 `/\/\*/` 等正则，会将后续整段有效代码当作块注释剥掉，导致 `acceptsFridaCallback` 误判 `false` 丢弃 `sx.emit`；
  2. `ON_FRIDA_FN_PATTERN` 仅匹配 `function onFrida(`，未匹配 Rhino 同样支持的 `var/let/const onFrida = ...` 写法。
- **修复思路**：
  1. `stripJsComments` 增加简单的正则字面量前驱判断（根据前一个非空白 token 区分除号 `/` 与正则 `/.../`），跳过正则体内的 `//` 和 `/*`；
  2. 扩展 `ON_FRIDA_FN_PATTERN` 兼容 `(?:var|let|const)\s+onFrida\s*=` 或 `this\.onFrida\s*=`。

### R3-17：目标进程崩溃时未快速失败在途 RPC
- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L239-L249）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L79-L80）
- **现状与根因**：目标 App 崩溃触发内核 `linkToDeath` 后，`onTargetBinderDied` 仅清理了注册表状态，但没有唤醒正在等待该进程回包的 `FridaRpcClient.PENDING`，导致调用方必须干等满 `timeoutMs`（最长 120s）。
- **修复思路**：在 `FridaRpcClient` 暴露包级方法 `failPendingForEndpoint(pkg, processName, reason)`，`onTargetBinderDied` 在确认该 `(pkg, processName)` 无其他存活实例时立刻完成对应 `Pending`，毫秒级返回“目标进程已退出”。

### R3-18：广播回包异常回退写盘缺通知 + 两处微优化
- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L1237, L1246-L1258）
  - `app/src/main/assets/frida_bridge.js`（L330-L340）
- **现状与根因 & 修复思路**：
  1. **回包广播异常缺 `replyFile` 通知**：`sendReplyToHost` 在 `sendBroadcast` 抛异常（如并发 oneway 叠加导致 `TransactionTooLargeException`）后只把回包写入 `mOutboxDir/reply_<id>.json`，没有补发带 `replyFile` 字段的轻量广播；若之前 `ack` 已送达，宿主会一直阻塞到超时才兜底读文件。应在 `catch` 写盘成功后补发一条仅含 `id` + `replyFile` 的小广播（同时建议将 `INLINE_PAYLOAD_LIMIT` 适当收窄，避免并发 oneway UTF-16 超出 508KB 异步缓冲区）。
  2. **Binder 模式免扫 `outbox`**：`FridaRuntime.java` L1237 在 Binder 回包成功分支无需每次调用 `pruneOldOutboxFiles()` 扫目录，移至实际写 `outbox` 的降级分支即可。
  3. **`_txQueue` 满队淘汰保护队头**：`frida_bridge.js` L330-L340 当 `_txFlushing === true` 且队列满 256 淘汰旧帧时，遍历与兜底索引应从 `1` 开始，避免删掉正在发送中的队头帧（或在队头帧与下一帧内容相同时引发误 `shift`）。

---

## 五、建议修复顺序

1. **优先修复（高危核心体验与安全）**：`R3-1` → `R3-2` → `R3-3` → `R3-4` → `R3-5`
2. **次优先（稳定性、多进程/双开与并发安全）**：`R3-6` → `R3-7` → `R3-8` → `R3-10` → `R3-11` → `R3-9`
3. **收尾清理（性能与边缘细节）**：`R3-12` → `R3-13` → `R3-14` → `R3-15` → `R3-16` → `R3-17` → `R3-18`
