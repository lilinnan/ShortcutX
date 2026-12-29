# ShortcutX Frida 改动第二轮 Code Review 问题清单与修复指南

> 本文档是对第一轮重构（`FRIDA_DESIGN_REVIEW.md` 20 项问题 + `A-1` Binder 通道）改动后的复审结果。
> 首轮大部分问题已修复且架构方向正确，但在热重载、清理保护、Binder 重连、Service 生命周期及同步回调等细节中发现 **11 项必须/应当修复的新引入或遗留问题**（7 项高危 `Must Fix` + 4 项中低危 `Should Fix`）。

> **修复状态（2026-12-30）**：本清单 11 项（7 Must Fix + 4 Should Fix）及 3 项收尾建议已全部修复，并通过真机验证（热重载卸载顺序、大回包同步回调、宿主强杀后懒 rebind、异步回调 Service 复用等）。

---

## 一、修复进度 Checklist

### 高危（Must Fix，合并前必须修复）
- [x] **R2-1**：热重载卸载顺序反转——`v1` 的 `onUnload` 在 `v2` 执行之后才运行，直接拆掉 `v2` 新装的 Hook
- [x] **R2-2**：握手返回临时错误时误删整个目标 App `shortcutx/` 目录（含 40MB Gadget 与用户 `sx.store` 数据）
- [x] **R2-3**：`onHostBinderDied` 在 ShortcutX 退出 1 秒后集体冷拉宿主并白白编译写盘 280KB 脚本再丢弃，且失败 5 次后永久无法恢复 Binder
- [x] **R2-4**：`ScriptRunnerService.tryDispatchFridaCallback` 与 `mStopRunnable` 存在 TOCTOU 竞态（误杀回调），且复用服务未续期 WakeLock
- [x] **R2-5**：`FridaEndpointRegistry.getTargetBinder` 未检查 `st.injected`，Gadget 加载失败后正向 RPC 走 `FLAG_ONEWAY` 静默丢帧并干等满超时
- [x] **R2-6**：`sx.callSync` 经 Binder 大回包失败会回退广播导致**非幂等重复执行**，且 `awaitSyncCallbackReply` 异常/拒绝分支卡死 Binder 线程至满超时
- [x] **R2-7**：`FridaScriptProvider.call()` 缺少 `Binder.clearCallingIdentity()`，且 `userId` 应直接取内核 `callingUid / 100000`

### 中低危（Should Fix）
- [x] **R2-8**：性能回退——`FridaStore.isNonBlankScriptFile()` 导致每次反向回调鉴权整文件读盘，且 `hasEarlyDirective`/`listDeclaredProcesses` 重复读两遍
- [x] **R2-9**：Binder 模式已生效时，`frida_bridge.js` 的 20s 心跳未跳过 `_binderTransport`，仍每 20s 唤醒目标进程与宿主
- [x] **R2-10**：多进程/双开收尾不一致——`statusJson` 对纯子进程返回矛盾状态、`resetPackageState` 未释放 Binder、双开仅同步/清理单用户目录
- [x] **R2-11**：`ScriptEngine.detectCallbackHint` 正则剥注释会误伤含 `"/*"` 的字符串字面量；大负载 PFD 读写直接 `new Thread` 缺池化

---

## 二、高危问题详解（Must Fix）

### R2-1：热重载卸载顺序反转，旧脚本 `onUnload` 直接破坏新脚本 Hook

- **涉及文件**：
  - `app/src/main/assets/frida_bridge.js`（L907-L946）
- **现状与根因**：
  - 当前 `_loadOwnerEntry` 流程为：
    1. 语法编译 `new Function('sx', entry.code)`；
    2. **先执行新脚本 `v2`**；
    3. **再执行旧脚本 `v1` 的 `prevHooks`（`onUnload`）**。
  - 在 Frida 实战中，`sx.onUnload` 最核心的用途是恢复 Hook（如 `Foo.bar.implementation = null`、`Interceptor.revert(addr)`）：
    - `v2` 先装上新 Hook（若是 `Interceptor.replace` 甚至会因 `v1` 尚未 revert 而直接报错 `already replaced`）；
    - 随后 `v1` 的 `onUnload` 运行，把 `Foo.bar.implementation` 置 `null`，**当场把 `v2` 刚装好的 Hook 卸载掉**。
- **修复方案**：
  1. 保持步骤 1：先 `var fn = new Function('sx', entry.code);` 做语法预编译；语法错误直接返回，完全不触发 `prevHooks`、不改动旧表。
  2. 调整步骤 2：**先运行 `_runUnloadHooks(ownerId)` 卸载 `v1` 的所有 Hook 与副作用**。
  3. 调整步骤 3：将 `v2` 执行到临时 `stagingTables` / `stagingHooks`；
     - 若执行成功，将 `_tables[ownerId] = stagingTables`、`_unloadHooks[ownerId] = stagingHooks`；
     - 若执行抛异常，遍历执行 `stagingHooks` 清理 `v2` 的半截 Hook，并将 `_tables[ownerId] = Object.create(null)`、`_unloadHooks[ownerId] = []`（确保处于干净的未注册态，不残留半截坏 handler）。
- **验收标准**：
  - 编写一个在顶层设置 `Foo.bar.implementation = ...` 并在 `sx.onUnload` 中设置 `Foo.bar.implementation = null` 的脚本，连续热重载 3 次后 Hook 依然正常工作；热重载语法错误脚本时旧脚本仍可正常响应。

---

### R2-2：握手遇到临时错误时误删目标 App 整个 `shortcutx/` 目录（含用户 `sx.store` 数据）

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L354-L369）
- **现状与根因**：
  - 当 `FridaScriptProvider` 因临时原因返回失败（例如 `error = "rate limited"`、`"provider unavailable"`、`"buildPayload failed"`）时，`reply.getBoolean("hasScript", false)` 为 `false`，且 `reply.getStringArrayList("processes")` 为 `null`。
  - 当前代码在 L355-L357 仅打印了 `Log.w`，接着在 L358-L369 无条件调用 `cleanupRuntimeDir(rootDir)`，**将 40MB Gadget 及用户持久化在 `files/shortcutx/store/*.json` 中的全部业务数据一次性抹除**。
- **修复方案**：
  1. 严格判断仅在 **无错误且无声明进程** 时才执行清理：
     ```java
     boolean noError = (err == null || err.isEmpty());
     if (noError && (procs == null || procs.isEmpty())) {
         cleanupRuntimeDir(rootDir);
     }
     ```
  2. 建议只在 `reply.getBoolean("cleanupRuntime", false)`（由宿主在明确确认该包已无任何配置脚本时显式下发）为 `true` 时才触发目录删除，避免任何未知错误响应误删数据。
- **验收标准**：
  - 模拟 `request_script` 返回 `error="rate limited", hasScript=false`，目标 App 的 `files/shortcutx/libfrida-gadget.so` 和 `files/shortcutx/store/*.json` 完整保留；真正移除该包全部扩展脚本后重启目标 App 才清理目录。

---

### R2-3：`onHostBinderDied` 集体强拉宿主并浪费编译写盘，且超时后永久无法恢复 Binder

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L649-L685）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L143-L237）
- **现状与根因**：
  - ShortcutX 进程被系统 LMK 回收或用户划掉后台后，所有已注入 App 的 `binderDied()` 在 1 秒后同时调 `ContentResolver.call("request_script")`，造成三个问题：
    1. **集体冷拉宿主**：对抗系统内存回收/用户手动关闭，1 秒后把 ShortcutX 重新拉起；
    2. **白编译白写盘**：`request_script` 会为每个 App 重新编译 280KB 脚本、写临时文件、打开并删除 PFD，结果 `onHostBinderDied` 拿到 `scriptPfd` 后直接 `closeQuietlyPfd(pfd)` 扔掉；
    3. **15 秒后永久降级**：若宿主停机超过 15 秒（5 次退避结束），即便之后用户重新打开 ShortcutX，目标 App 也不会再重绑 `mHostBinder`。
- **修复方案**：
  1. 在 `FridaScriptProvider.call()` 中新增轻量方法 `CALL_REBIND = "rebind"`：校验 `Binder.getCallingUid()` + 包名 + `bridgeToken` 后，直接注册 `targetBinder` 并返回新的 `hostBinder`，**零脚本编译、零磁盘写入**。
  2. 移除 `binderDied()` 后 1 秒主动轮询强拉 ShortcutX 的逻辑，改为**按需懒重连**：
     - 当目标 App 侧收到重启后的宿主发来的第一条广播 `ACTION_CMD` / `ACTION_CALLBACK_REPLY` 时，异步触发一次 `rebind`；
     - 或当目标 App 需要主动向宿主发送 `callback` / `event`（非 heartbeat）且 `mHostBinder == null` 时，先尝试一次 `rebind`（加冷却时间如 30s 防止频繁调用）。
- **验收标准**：
  - 手动强停 ShortcutX，已注入的目标 App 不在 1 秒后把它重新拉起；随后重新打开 ShortcutX 并发起一次 `api.frida.call`，目标 App 自动通过轻量 `rebind` 恢复 Binder 通道且不产生任何 `frida_scripts/*.js` 临时编译文件。

---

### R2-4：`ScriptRunnerService.tryDispatchFridaCallback` 与 `mStopRunnable` 存在 TOCTOU 竞态 + WakeLock 未续期

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/ScriptRunnerService.java`（L79-L90, L149-L202）
- **现状与根因**：
  - 竞态时序：
    1. 工作线程进入 `tryDispatchFridaCallback`，检查 `svc != null && !svc.mDestroyed && !svc.mStopRequested` 通过（此时 `mActiveTasks` 仍为 0）；
    2. 主线程 `mStopRunnable` 执行，看到 `mActiveTasks.get() == 0`，调用 `stopSelfResult(startId)` 返回 `true` 并触发 `onDestroy()` → `mExecutor.shutdownNow()`；
    3. 工作线程接着执行 `svc.submitCallbackTask(taskId)`，任务刚提交即被 `shutdownNow()` 强杀或拒绝。
  - 此外，长期通过 `tryDispatchFridaCallback` 复用服务时从未调用 `acquireWakeLock()` 续期，120s 后 WakeLock 过期失效。
- **修复方案**：
  1. 在 `ScriptRunnerService` 中增加锁对象 `private final Object mLifecycleLock = new Object();`：
     - `tryDispatchFridaCallback` 在 `synchronized (svc.mLifecycleLock)` 内检查 `!mDestroyed && !mStopRequested`，**在锁内完成 `mActiveTasks.incrementAndGet()`、取消 `mStopRunnable`、并续期 `acquireWakeLock()`**，退出锁后再向 `mExecutor` 提交（提交异常时回减 `mActiveTasks` 并调 `onRejected`）；
     - `mStopRunnable` 在 `synchronized (mLifecycleLock)` 内检查 `if (mDestroyed || mActiveTasks.get() > 0) return;`，调用 `stopSelfResult(startId)` 为 `true` 时立刻在锁内置 `mStopRequested = true`。
- **验收标准**：
  - 压测回调间隔刚好落在 `IDLE_STOP_GRACE_MS`（2500ms）临界点，连续 50 次不出现回调被中断或 `RejectedExecutionException`。

---

### R2-5：`getTargetBinder` 未检查 `st.injected`，注入失败后正向 RPC 静默丢帧并干等满超时

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L237-L249）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L411-L444）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L1285-L1293）
- **现状与根因**：
  - `FridaScriptProvider.call()` 在目标 App 尚未执行 `extractGadget` / `System.load` 之前就把 `targetBinder` 登记进了 `ENDPOINTS`（此时 `st.injected == false`）。
  - 如果后续解压或 `System.load` 抛异常失败，目标 App 进程依然存活（`linkToDeath` 不触发），`sActiveBridge` 为 `null`。
  - 宿主调用 `api.frida.call()` 时：`getTargetBinder` 仍返回该未就绪的 `targetBinder` → `sendTargetFrame` 以 `FLAG_ONEWAY` 发送成功 → `TargetBinder.onTransact` 因 `sActiveBridge == null` 静默丢弃并返回 `true` → `FridaRpcClient` 认为 `viaBinder == true` 跳过 `ack` 和兜底检查，死等满整个 `timeout` 后返回误导性的“目标进程已受理调用”。
- **修复方案**：
  1. `FridaEndpointRegistry.getTargetBinder` 增加过滤条件：`if (st.targetBinder == null || !st.injected) continue;`（确保至少收到过一次 `hello` 才走 Binder 发送命令）；
  2. 可选加固：`TargetBinder.onTransact` 在 `sActiveBridge == null` 时打告警日志；若 `FridaRuntime.startInjector` 注入失败，主动发一帧失败事件或清空状态通知宿主。
- **验收标准**：
  - 模拟 `System.load` 抛异常后调用 `api.frida.call`，宿主快速识别未就绪并返回“未注入或未运行”提示，不再误报“已受理调用”。

---

### R2-6：`sx.callSync` 经 Binder 大回包异常触发非幂等重复执行 + 异常路径卡死 Binder 线程

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaBinderChannel.java`（L126-L147）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L188-L263, L306-L344）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L870-L919）
  - `app/src/main/assets/frida_bridge.js`（L728-L751）
- **现状与根因**：
  1. **非幂等重复执行**：`TX_HOST_SYNC_CALLBACK` 直接 `reply.writeString(resp)`，没有对 >180KB 回包走 PFD pipe。若回包触发 `TransactionTooLargeException`（或宿主执行中途崩溃），`syncCallbackViaBinder` 捕获 `RemoteException` 返回 `null`，`frida_bridge.js` 误以为无 Binder 通道，**静默回退到旧广播，把已经产生副作用的回调再执行一遍**。
  2. **卡死 Binder 线程至满超时**：`awaitSyncCallbackReply` 注册 `PENDING_SYNC_REPLIES` 后调 `handleCallbackIntent`；一旦 `INTAKE_EXECUTOR` 拒绝执行、或 `verifyBridgeToken` 失败、或 `pkg`/`action` 为空、或 `task` 内部抛异常，都没有去 `complete` 该 `waiter.future`，导致宿主 Binder 线程与目标端一起白卡满整个 `timeout`（最高 60s）。
- **修复方案**：
  1. `TX_HOST_SYNC_CALLBACK` 的 reply Parcel 改为先写 `int mode`（`0` = inline `writeString`，`1` = `writeParcelable(readEnd, 0)` 走 PFD pipe），对 >`INLINE_PAYLOAD_LIMIT` 的同步回包同样通过 pipe 传输。
  2. `FridaRuntime.syncCallbackViaBinder` 区分两种失败：
     - `mHostBinder == null`（根本未建立 Binder）：返回 `null`，允许 JS 回退广播；
     - `hb.transact(...)` 发生 `RemoteException`/异常（请求可能已发出）：直接返回 `{"id":callId,"ok":false,"error":"Binder 同步回调传输失败: ..."}`，**禁止 JS 重放**。
  3. `handleCallbackIntent` 在所有提前退出分支（参数非法、`verifyBridgeToken` 失败、异常、`INTAKE_EXECUTOR` 拒绝）中，若 `sync && callId != null`，立刻调用 `completeSyncWaiter(callId, callbackErrorJson(...))` 唤醒等待的 Binder 线程。
- **验收标准**：
  - `sx.callSync` 返回 500KB JSON 字符串能正常无损接收；
  - 模拟宿主回调鉴权失败或线程池满，`sx.callSync` 在 100ms 内立刻拿到错误 JSON，不阻塞到超时，也不触发二次执行。

---

### R2-7：`FridaScriptProvider.call()` 缺少 `Binder.clearCallingIdentity()` 且 `userId` 未取内核 `callingUid`

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L143-L237）
- **现状与根因**：
  - `call()` 运行在 Binder 线程，调用 `getPackageManager().getApplicationInfo`、记录状态等操作时未调用 `Binder.clearCallingIdentity()`，系统服务会以目标 App（而非 ShortcutX）的权限与包可见性执行检查。
  - L214 从客户端上报的 `regDir` 字符串解析 `userId`，若某些 ROM 路径为 `/data/data/<pkg>/...` 则只能默认得到 `0`，不如内核保证的 `callingUid / PER_USER_RANGE` 权威。
- **修复方案**：
  - 在完成 `callingUid` 与 `requestedPkg` 鉴权后，立即包裹：
    ```java
    final int callerUserId = callingUid / PER_USER_RANGE;
    final long ident = Binder.clearCallingIdentity();
    try {
        // provisionOneTimeScript, recordEndpointDataDir, registerTargetBinder ...
    } finally {
        Binder.restoreCallingIdentity(ident);
    }
    ```
  - 并在 `registerTargetBinder` / `createHostBinder` 中优先使用 `callerUserId`。
- **验收标准**：
  - 无 `QUERY_ALL_PACKAGES` 权限的普通目标 App 调用 `request_script` / `rebind` 均能稳定通过；双开（User 999）若成功直连 Provider，能直接从 `callingUid` 准确识别 `userId = 999`。

---

## 三、中低危问题详解（Should Fix）

### R2-8：性能回退——`FridaStore.isNonBlankScriptFile()` 导致每次反向回调都整文件读盘

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L195-L203, L720-L760）
- **现状与根因**：
  - `verifyOwnerToken` → `hasOwnerScript` → `isNonBlankScriptFile` 会在**每一次**反向回调（`sx.emit`/`sx.call`）鉴权时把整份 `frida_<pkg>.js` 从磁盘完整读入内存；
  - `hasEarlyDirective` 与 `listDeclaredProcesses` 都先调 `isNonBlankScriptFile` 读一遍文件，再调 `readFileUtf8` 读第二遍。
- **修复方案**：
  1. `setScriptForOwner` 已经禁止写入空/空白脚本，因此 `hasOwnerScript` 恢复为轻量 `f.isFile() && f.length() > 0`（或加内存 Set 缓存，在 `setScriptForOwner`/`removeScriptForOwner`/`ScriptStore.delete` 时失效）；
  2. `hasEarlyDirective` 与 `listDeclaredProcesses` 合并为单次 `readFileUtf8` 读取后再判断 `code != null && !code.trim().isEmpty()`；
  3. 同步顺手在 `getAllScriptsForOwner`（L410）过滤空文件，与 `listPackagesForOwner` 口径一致。

---

### R2-9：Binder 通道已生效时，JS 侧 20s 心跳仍在空转唤醒

- **涉及文件**：
  - `app/src/main/assets/frida_bridge.js`（L1105-L1111）
- **现状与根因**：
  - `_writeAliveNative()` 已经判断了 `if (_binderTransport) return;`，但 20s 心跳 `setInterval` 忘记跳过 `_binderTransport`，导致在 Binder + `linkToDeath` 模式下每 20s 仍向宿主发一次 Socket 帧 → Binder 事务 → `INTAKE_EXECUTOR` 任务。
- **修复方案**：
  - 将心跳条件改为 `if (_activeConn && !_binderTransport)`，仅在无 Binder（降级广播模式）时发送 20s 心跳。

---

### R2-10：多进程与双开场景的三处收尾不一致

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/FridaHub.java`（L140-L176, L222-L234）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L342-L355）
- **具体问题与修复**：
  1. **`FridaHub.statusJson` 纯子进程矛盾**：当 `rawTarget = "com.foo"` 且只有子进程 `:tools` 存活时，`isAliveChecked` 返回 `true`，但随后 `getState(pkg, pkg)` 查的是主进程，导致返回 `{ alive: true, pid: 0, handlers: [] }`。应与 `listJson` 保持一致：主进程未活时回退展示首个活跃子进程的 `pid`/`lastSeenAgoMs`/`handlers`，并附带 `processes` 数组。
  2. **`FridaEndpointRegistry.resetPackageState` 未释放 Binder**：删除包脚本后应 `synchronized (st)` 内 `unlinkToDeath` 并将 `st.targetBinder = null; st.hostBinder = null; st.targetDeathRecipient = null;`。
  3. **双开目录同步/清理**：`syncMarkersAsync` 与 `cleanupPackageRuntimeAsync` 应遍历 `FridaEndpointRegistry.getStates(app, trimmedPkg, trimmedPkg)` 中所有已记录 user 的 `dataDir`（若为空则退回默认 `resolveRootDataDir`），同时同步/清理 User 0 与 User 999 目录。

---

### R2-11：正则剥注释误伤字符串字面量 + 大负载 PFD 读写裸开线程

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/ScriptEngine.java`（L92, L126-L147）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaBinderChannel.java`（L266-L275）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L1304-L1321, L1338-L1348）
- **具体问题与修复**：
  1. `JS_COMMENTS_PATTERN`（`//[^\r\n]*|/\*[\s\S]*?\*/`）不识别 JS 字符串边界，若脚本中存在 `"/*"` 或 `"https://..."` 后接 `api.frida.on(...)`，可能误把有效监听代码剥掉导致 `acceptsFridaCallback` 误判 `false`。建议改为一个 ~30 行的字符扫描函数 `stripJsComments(String code)`，正确跳过单引号、双引号、模板字符串与转义符后再剥离 `//` 和 `/* ... */`。
  2. `FridaBinderChannel.writePipeAsync` 与 `FridaRuntime` 的 `TX_TARGET_FRAME_PFD`/`writePipeAsync` 改为复用小型有界守护线程池（如 core=0, max=4, keepAlive=30s），避免突发大负载下无界创建裸线程。

---

## 四、建议修复顺序

1. **立刻修复（高危正确性与数据安全）**：`R2-1` → `R2-2` → `R2-4` → `R2-5` → `R2-6` → `R2-7` → `R2-3`。
2. **顺手补齐（性能与边界收敛）**：`R2-8` → `R2-9` → `R2-10` → `R2-11`。
