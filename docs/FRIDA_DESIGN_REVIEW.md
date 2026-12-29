# ShortcutX Frida 子系统设计问题清单与修复指南

> 本文档面向负责修复与重构的开发人员，系统梳理当前 ShortcutX Frida 双向桥接子系统中存在的 **20 项具体缺陷/不合理设计** 及 **1 项跨进程通信架构演进方案（A-1）**，每项均附精确代码位置、根因分析、修复方向与验收标准。

> **修复状态（2026-12-30）**：20 项缺陷与 A-1 架构改造已全部完成代码修复，并通过 HyperOS 真机验证（Binder 双向通道、大负载 PFD、同步回调、linkToDeath、懒重绑、热重载回滚）。

---

## 目录

- [一、总览与执行进度清单](#一总览与执行进度清单)
- [二、P0：高危 Bug 与核心稳定性缺陷](#二p0高危-bug-与核心稳定性缺陷)
- [三、P1：安全性、多进程、并发与性能设计缺陷](#三p1安全性多进程并发与性能设计缺陷)
- [四、P2：边界问题、资源清理与可维护性](#四p2边界问题资源清理与可维护性)
- [五、架构演进项（A-1）：跨进程通信 Binder 化](#五架构演进项a-1跨进程通信-binder-化)
- [六、建议排期与落地顺序](#六建议排期与落地顺序)

---

## 一、总览与执行进度清单

### P0（高危 Bug / 稳定性）
- [x] **P0-1**：`FridaRootShell.batchPidof` 按首个 `:` 拆分导致所有子进程（`pkg:suffix`）永远判死并清空状态
- [x] **P0-2**：`FridaEndpointRegistry` 35s 内存窗口与 60s `alive.json`/无心跳脱节，空闲 35s 即误报离线
- [x] **P0-3**：主/子进程并发解压 40MB `libfrida-gadget.so` 踩踏同一 `.tmp` 文件，且多处先 `delete` 再 `renameTo` 破坏原子性
- [x] **P0-4**：`ScriptRunnerService` 无参 `stopSelf()` 竞态误杀在途回调，且线程池拒绝任务导致内存泄漏与挂死
- [x] **P0-5**：`frida_bridge.js` 中 `__reload` 跳过 `ack`，耗时 >450ms 误触发 Root 写盘回退与轮询
- [x] **P0-6**：`FridaScriptReceiver` 调用 `grantUriPermission` 只授权不回收，持续泄漏系统 AMS 权限记录

### P1（安全 / 多进程 / 并发 / 性能）
- [x] **P1-1**：反向回调每次起停前台服务 + 重跑整份 `script.js` 顶层 + 2 次同步读盘
- [x] **P1-2**：Unix Socket 断连/队列满静默丢帧，`replyFile` 失败时干等满超时
- [x] **P1-3**：`FRIDA_NEED_SCRIPT` 导出无发送方校验，易受任意第三方 App 跨包 DoS
- [x] **P1-4**：删除单个脚本时清空全局 `PENDING_DOWNLOADS`，误杀其他 App 正在进行的握手
- [x] **P1-5**：子进程 `.processes` 缺少预同步（先有鸡还是先有蛋），且握手超时后 `sStarted` 永不重试
- [x] **P1-6**：仅子进程的 `// @early` 会被误删，且首次 40MB 解压易超过 1800ms 等待上限
- [x] **P1-7**：热重载失败无回滚，旧 handler 被清空且残留半截坏状态
- [x] **P1-8**：HyperOS 双开（User 0 vs User 999）端点键冲突 + `listJson`/UI/REST 热重载遗漏子进程

### P2（边界 / 清理 / 体验）
- [x] **P2-1**：`FridaRuntime` 中 `LockSupport.park()` 无意义常驻线程 + 死静态字段
- [x] **P2-2**：移除脚本后目标 App 私有目录残留 40MB `libfrida-gadget.so` 与 `store/<owner>.json`
- [x] **P2-3**：`ACTIVE_SYNC_ENDPOINTS` 在目标端超时后仍误杀正向调用；`sx.callSync` 缺少主线程防护
- [x] **P2-4**：空脚本写入导致 `statusJson` 与 `hasOwnerScript` / `call()` 状态自相矛盾
- [x] **P2-5**：`FridaEventBroker` 已被 waiter 消费后仍重复触发 `onFrida` + 无 `runToken` 订阅泄漏
- [x] **P2-6**：JS 侧 `_posix.writeAtomic` 固定 `.tmp` 并发冲突；`readFile` 超 16MB 静默返回空串
- [x] **P2-7**：HTTP API `args: null` 解析异常 + 编辑器缺少热重载入口

### 架构演进（中长期根治）
- [x] **A-1**：跨进程通道从 `Broadcast + su 文件兜底` 升级为 `ContentProvider + 双向 IBinder + linkToDeath + ParcelFileDescriptor`

---

## 二、P0：高危 Bug 与核心稳定性缺陷

### P0-1：`batchPidof` 按首个 `:` 拆分导致所有子进程永远判死

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRootShell.java`（L211-L231）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L193-L197）
- **现状与根因**：
  - `batchPidof` 拼接的 shell 输出为 `echo '<proc>':$p`，当进程名为子进程 `com.foo.app:tools` 时，输出行是 `com.foo.app:tools:12345`。
  - Java 侧用 `line.indexOf(':')` 取第一个冒号拆分，得到 `procName = "com.foo.app"`、`pids = "tools:12345"`，`Integer.parseInt` 抛异常被吞。
  - 结果 `runningPids.get("com.foo.app:tools")` 恒为 `null`；只要 `suAvailable == true`，`FridaEndpointRegistry.isAliveChecked` 就会调用 `clearRuntimeState` 主动清除原本正常的子进程内存存活态。
  - 此外，当同一进程在双开（User 0 / User 999）下有多个 PID 时，仅取 `pids.split("\\s+")[0]` 也容易与目标 `alive.json` 中的 `filePid` 失配。
- **修复方向**：
  1. 将 shell 输出分隔符改为进程名中合法字符集之外的字符（如 `\t` 或 `=`，例如 `echo '<proc>'="$p"`），并用 `lastIndexOf('=')` 或明确分隔符解析。
  2. 将返回值改为 `Map<String, List<Integer>>`（或 `Set<Integer>`），`checkAliveFile` 判断 `filePid` 是否在运行 PID 集合中，而不是仅比对第一个 PID。
- **验收标准**：
  - 对配置了 `// @process :tools` 的目标 App，`api.frida.status("com.foo.app:tools")` 在 Root 开启时准确返回 `alive: true` 与正确的 `pid`。

---

### P0-2：存活窗口（35s）与心跳机制脱节，空闲 35 秒即误报离线

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L33, L178-L268）
  - `app/src/main/assets/frida_bridge.js`（L979-L982）
- **现状与根因**：
  - `FridaEndpointRegistry.ALIVE_WINDOW_MS = 35_000L`，但 `frida_bridge.js` 只在启动/重连/重载时发一次 `hello` 广播，没有周期心跳，仅每 **60 秒** 写一次 `alive.json`。
  - 目标 App 空闲 35 秒后：
    1. UI 调用的 `FridaHub.isAlive()` 与 `checkJson()` 中的 `countActiveEndpoints()` 全部误报离线（`false` / `0`）；
    2. Root 不可用时 `isAliveChecked()` 退化为 `isAliveInMemory()`，同样误报离线；
    3. Root 可用时 `checkAliveFile()` 把 `st.lastSeenMs` 更新为文件内的旧 `ts`（最多落后 59.9s），导致刚检查完 `isAliveInMemory()` 依然是 `false`，下次继续重复 fork `su`。
- **修复方向**：
  - **短期方案**：
    1. `checkAliveFile()` 在确认 PID 存活且 `alive.json` 有效后，用 `System.currentTimeMillis()`（而非旧 `ts`）刷新 `st.lastSeenMs`；
    2. 区分“确认存活”与“确认死亡”：如果 `isAliveInMemory()` 已超过 35s，UI/状态查询应异步触发轻量校验（或 `__ping` 探测），而不是直接按 35s 窗口硬判离线。
  - **根本方案**：执行 **A-1**，通过 Binder `IBinder.linkToDeath()` 由内核在进程死亡瞬间通知宿主，彻底移除 35s 窗口和 60s 写盘。
- **验收标准**：
  - 目标 App 注入后静置 2 分钟不发任何 RPC，UI 状态徽章、`api.frida.status()`、`FridaHub.checkJson()` 均稳定显示在线，且不反复触发 `su` 读取 `alive.json`。

---

### P0-3：主/子进程并发解压 40MB `libfrida-gadget.so` 文件踩踏 + 非原子先删后改名

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L387-L390, L456, L495, L1045-L1102）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L189-L195）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L314-L320, L367-L372）
- **现状与根因**：
  - 主进程与子进程冷启动时并发执行 `extractGadget(moduleApk, rootLib, expectedGadgetMeta)`，两者共用同一临时路径 `rootDir/libfrida-gadget.so.tmp`（以及 `libfrida-gadget.so.meta.tmp`），互相覆盖/截断会导致 `.so` 文件损坏、`UnsatisfiedLinkError` 或 SIGSEGV。
  - 项目中所有 `writeAtomic` / `extractGadget` / `setScriptForOwner` 在 `tmp.renameTo(target)` 之前都主动调用了 `if (target.exists()) target.delete()`。在 Linux/Android 同文件系统上，`rename(2)` 本身是原子的；先 `delete` 反而人为制造了目标文件瞬间不存在的竞态窗口。
- **修复方向**：
  1. 在 `extractGadget` 中对 `new File(rootDir, ".extract.lock")` 使用 `FileChannel.lock()` 做跨进程互斥；获取锁后重新校验 `target.isFile() && metaEquals`，命中则直接跳过解压。
  2. 所有临时文件名加入进程与唯一后缀（如 `target.getName() + "." + Process.myPid() + "." + System.nanoTime() + ".tmp"`）。
  3. 移除所有 `renameTo` 之前的 `target.delete()`（或改用 `android.system.Os.rename(tmp.getPath(), target.getPath())`），确保严格原子覆盖。
- **验收标准**：
  - 目标 App 主进程与多个子进程同时冷启动，多次反复测试不出现 `.so` 损坏或 `FileNotFoundException`；升级 ShortcutX APK 后多进程并发更新 Gadget 正常。

---

### P0-4：`ScriptRunnerService` 无参 `stopSelf()` 竞态误杀在途回调，且拒绝任务泄漏

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/ScriptRunnerService.java`（L71-L119, L269-L289）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L229-L253）
- **现状与根因**：
  - `ScriptRunnerService.maybeStop()` 直接在工作线程调用无参 `stopSelf()`，而非主线程 `stopSelfResult(lastStartId)`。当任务 A 刚把 `mActiveTasks` 减为 0 触发 `stopSelf()`，同时任务 B 的 `onStartCommand` 刚到达时，服务销毁进入 `onDestroy()` 并执行 `mExecutor.shutdownNow()`，直接中断任务 B。
  - `ScriptRunnerService.submitTask()` 捕获 `RejectedExecutionException` 后直接静默返回，未清理 `FridaCallbackDispatcher.PENDING_CALLBACKS` 中的 `taskId`，也未给 `sx.call` 回传错误，导致内存泄漏且目标端死等超时。
- **修复方向**：
  1. 在 `ScriptRunnerService` 中记录主线程最新 `mLastStartId`，任务数归零后通过主线程 `Handler` 延迟短暂宽限期（如 2~3 秒）再检查 `mActiveTasks.get() == 0`，满足条件时调用 `stopSelfResult(mLastStartId)`。
  2. 仅在 `stopSelfResult` 返回 `true` 或真正销毁时释放 WakeLock；对被 `RejectedExecutionException` 拒绝的 Frida 回调任务，新增 `FridaCallbackDispatcher.failCallbackTask(app, taskId, reason)` 及时移除记录并回传错误 JSON。
- **验收标准**：
  - 目标 App 高频并发发送 20 次 `sx.call`，无一次被 `InterruptedException` 误杀，全部在超时内收到明确返回结果（成功或限流错误）。

---

### P0-5：`__reload` 跳过 `ack`，超过 450ms 误触发 Root 回退写盘与轮询

- **涉及文件**：
  - `app/src/main/assets/frida_bridge.js`（L909-L911）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L251-L273）
- **现状与根因**：
  - `frida_bridge.js` 在 `_processCmd` 中写有 `if (!isBuiltin) { _sendFrame({ type: 'ack', id: id }); }`。
  - `__reload` 属于 builtin，但它会同步执行用户 `onUnload()` 与新脚本顶层代码（例如 `Java.perform` 初始化），耗时很容易超过 `FAST_ACK_WAIT_MS = 450ms`。
  - 宿主在 450ms 未收到 `ack`，会误以为广播丢包，立刻 fork `su` 将整个重载脚本包写入 `inbox/cmd_<id>.json` 并开启 500ms~1000ms 周期轮询。
- **修复方向**：
  - 在 `frida_bridge.js` 中对 `__reload` 同样在执行前立即发送 `{ type: 'ack', id: id }`（改为 `if (!isBuiltin || name === '__reload')`）。
- **验收标准**：
  - 在用户 Frida 脚本顶层模拟耗时 800ms 后调用 `api.frida.reload(pkg)`，抓日志确认不再触发 `writeCmdFileViaRoot` 或 `su` 轮询。

---

### P0-6：`grantUriPermission` 只授权不回收，持续泄漏系统 AMS 权限记录

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/FridaScriptReceiver.java`（L91）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L263-L286, L316-L356）
- **现状与根因**：
  - 每次目标 App 启动下发一次性 nonce URI 时都调用 `app.grantUriPermission(safePkg, pr.scriptUri, FLAG_GRANT_READ_URI_PERMISSION)`，但从未调用 `revokeUriPermission`。
  - 显式调用 `Context.grantUriPermission` 会在 `ActivityManagerService` 中保留直到关机，随着目标 App 反复启动会不断积累无效的死 URI 授权条目。
- **修复方向**：
  1. 优先测试仅依赖 `reply.setClipData(...) + Intent.FLAG_GRANT_READ_URI_PERMISSION`（隐式随 Intent 生命周期自动回收）；
  2. 如在特定 HyperOS/Android 版本上仍需显式 `grantUriPermission`，务必在 `FridaScriptProvider.openFile()` 打开 fd 后以及 `pruneExpiredAndCapDownloads()` / `clearAllScriptCacheFiles()` 清理条目时同步调用 `ctx.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)`。
- **验收标准**：
  - 目标 App 重启 10 次后，执行 `adb shell dumpsys activity permissions | grep com.lilinnan.shortcutx.frida.provider`，无残留的历史 nonce URI 授权。

---

## 三、P1：安全性、多进程、并发与性能设计缺陷

### P1-1：反向回调每次起停前台服务 + 重跑整份 `script.js` 顶层 + 2 次同步读盘

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L220-L246）
  - `app/src/main/java/com/lilinnan/shortcutx/ScriptEngine.java`（L109-L117, L481-L492）
  - `app/src/main/java/com/lilinnan/shortcutx/data/ScriptStore.java`（L329-L335）
- **现状与根因**：
  - 每次 `sx.emit` / `sx.call` 都会调用 `startForegroundService(ScriptRunnerService)`（通知栏反复闪动、反复申请/释放 WakeLock、Android 12+ 容易触发 FGS 启动限制）。
  - `hasCallbackHandlerHint` 和 `executeFridaCallbackSync` 各自调用一次 `synchronized` 的 `ScriptStore.findById()` 从磁盘读 `script.js` 和 `meta.json`。
  - 只要代码里存在 `api.frida.on(`（哪怕写在 `main()` 里，或者只监听了 `"foo"` 却收到了 `"bar"` 的 `emit`），就会完整拉起 FGS + 新建 Rhino Scope + 从头执行整份顶层代码，最后发现没有匹配 handler 白跑一趟；同时顶层副作用反复触发，且回调之间无法共享内存状态。
- **修复方向**：
  1. 在 `ScriptEngine` 的 `CompiledEntry` 中同时缓存源码 `code`、文件时间戳/版本号以及**静态提取的显式监听 action 列表 + 是否有通配 `*` / `onFrida`**（在 `ScriptStore.upsert`/`delete` 时主动失效缓存），彻底消除每次回调的磁盘读取，并在 `INTAKE` 阶段直接过滤未监听的 `emit`。
  2. 将 `ScriptRunnerService` 改为可复用的短保活模式（见 P0-4 空闲延迟退出），且当 ShortcutX 进程已处于活跃状态或 `ScriptRunnerService` 已在运行时不再重复 `startForegroundService`。
  3. 在文档与 Lint 提示中明确 `api.frida.on` 必须写在顶层且顶层代码应保持无副作用；若需要跨回调共享状态，推荐走 `api.store`。
- **验收标准**：
  - 目标 App 发送未注册的 `sx.emit("noise", {})` 时，ShortcutX 不启动 `ScriptRunnerService`、不进入 Rhino；高频 `sx.emit`（5 次/秒）期间通知栏不闪烁、无重复磁盘读取。

---

### P1-2：Unix Socket 断连/队列满静默丢帧，`replyFile` 失败干等满超时

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L608-L613, L698-L710）
  - `app/src/main/assets/frida_bridge.js`（L318-L343）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRpcClient.java`（L155-L171）
- **现状与根因**：
  - Java 侧 `mOutbound.take()` 和 JS 侧 `_txQueue.shift()` 都是在写入 Socket 成功前就把消息移出队列，写异常/重连时在途帧永久丢失。
  - 队列满（Java 512 / JS 256）时直接丢弃队首最旧消息，可能丢弃 `hello` / `reply` / `cmd` 等关键帧且不报错。
  - 宿主收到大回包 `replyFile` 后立即调用 `p.markAck()`，若随后 `REPLY_IO_EXECUTOR` 饱和拒绝或 `FridaRootShell.readAndDeleteFile` 失败返回 `null`，调用方不会收到失败通知，会一直阻塞到完整的 `timeoutMs`（最长 120s）。
- **修复方向**：
  1. Java/JS 发送线程均改为先 `peek()`，仅在 `write`+`flush` 成功后才 `remove()`/`shift()`；重连成功后自动续发队首未发帧。
  2. 队列满时按优先级淘汰：优先丢弃 `log` / `event(log)` 类帧，保护 `cmd` / `reply` / `cb_reply` / `hello` 帧。
  3. `FridaRpcClient` 处理 `replyFile` 时，若提交线程池被拒或 `readAndDeleteFile` 返回空，直接调用 `p.complete(errorJson("读取大回包文件失败..."))` 立即唤醒调用线程。
- **验收标准**：
  - 模拟大回包（>200KB）且 Root 读失败时，`api.frida.call` 在 1 秒内明确返回错误，而非阻塞到超时；Socket 断连瞬间正在发送的 RPC 帧重连后不丢失。

---

### P1-3：`FRIDA_NEED_SCRIPT` 导出无发送方校验，易受任意第三方 App 跨包 DoS

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/FridaScriptReceiver.java`（L66-L73）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L125-L133, L272-L286）
- **现状与根因**：
  - `FridaScriptReceiver` 在 `AndroidManifest.xml` 中为 `exported="true"` 且无任何权限保护。
  - 恶意 App 可伪造 `pkg="com.target.app"` 连续发 12 次广播耗尽目标包的 `RATE_BUCKETS`（10 秒内无法加载脚本），或伪造多个已安装包名发满全局 `MAX_PENDING_DOWNLOADS = 64` 驱逐所有合法 App 的待下载 nonce。
- **修复方向**：
  - **推荐方案（与 A-1 兼容）**：将握手入口从 `FridaScriptReceiver` 迁移至 `FridaScriptProvider.call("request_script", ...)`，在 Provider 内直接通过 `Binder.getCallingUid()` + `PackageManager.getPackagesForUid(uid)` 校验调用方真实身份，从根源消灭伪造与跨包 DoS。
  - **过渡兜底**：若短期保留广播握手，将 `PENDING_DOWNLOADS` 改为按 `pkg` 独立限额（例如每包最多 2 条、新请求仅覆盖同包旧请求），避免单包/恶意包驱逐全局队列。
- **验收标准**：
  - 外部第三方 App 无法通过发送广播导致其他目标 App 无法获取脚本。

---

### P1-4：删除单个脚本时清空全局 `PENDING_DOWNLOADS`，误杀其他 App 握手

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/data/ScriptStore.java`（L395）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaScriptProvider.java`（L295-L309）
- **现状与根因**：
  - `ScriptStore.delete(context, id)` 调用了 `FridaScriptProvider.clearAllScriptCacheFiles(context)`，把所有包的在途 nonce 全部清空并删除缓存文件。
- **修复方向**：
  - 删除脚本目录前先收集该脚本关联的包名集合 `affectedPkgs`，新增 `FridaScriptProvider.clearScriptCacheForPackages(context, affectedPkgs)` 仅清理受影响包的待下载记录。
- **验收标准**：
  - 删除脚本 A 时，正在进行启动握手的无关 App B 不受影响。

---

### P1-5：子进程 `.processes` 缺少预同步，且握手超时后 `sStarted` 永不重试

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L135-L143, L341-L353）
  - `app/src/main/java/com/lilinnan/shortcutx/FridaHub.java`（L121-L138）
- **现状与根因**：
  - 子进程是否注入完全依赖本地 `rootDir/.processes` 文件，但该文件只在**主进程**启动握手后由主进程写入，没有类似 `.early` 的 Root 预同步。若子进程（如 `:push`/`:service`）先于主进程启动，或用户修改 `@process` 后只重启了子进程，子进程会被直接跳过。
  - 当 ShortcutX 冷启动较慢导致 `requestScriptViaBroadcast` 超过 `FETCH_TIMEOUT_MS = 3500ms` 返回 `null` 时，`sStarted` 已是 `true`，该进程终身不会再次尝试握手。
- **修复方向**：
  1. 在 `FridaHub` / `FridaRootShell` 增加 `syncProcessesMarkerAsync(context, pkg)`，在 `FridaStore.setScriptForOwner` / `removeScriptForOwner` 时与 `.early` 一并预同步 `.processes`。
  2. `requestScriptViaBroadcast` 返回 `null` 时增加有限次退避重试（如间隔 1.5s、3s 重试 2 次），仅在收到明确 `hasScript=false` 或重试耗尽后才退出。
- **验收标准**：
  - 新配置 `// @process :tools` 后，即使 `:tools` 子进程先于主进程启动也能成功注入；ShortcutX 处于完全停止状态时，目标 App 冷启动也能在重试后完成注入。

---

### P1-6：仅子进程的 `// @early` 会被误删，且首次 40MB 解压易超过 1800ms

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L665-L668）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L83, L156-L169）
- **现状与根因**：
  - `FridaStore.hasEarlyDirective(context, pkg)` 内部调用 `buildOwnerBundle(context, pkg, pkg, early, null)`，写死了按**主进程名 `pkg`** 过滤。如果某脚本写了 `// @early` 且只针对子进程（`// @process :tools`），`matchesProcess` 返回 `false`，导致 `syncEarlyMarkerAsync` 误删 `.early`。
  - `READY_TIMEOUT_MS = 1800ms` 覆盖了广播握手 + 脚本下载 + 首次解压 40MB `libfrida-gadget.so` + `System.load` 全链路，首次启动几乎必然超时，`Application.onCreate()` 会在 Gadget 加载前就已执行。
- **修复方向**：
  1. `hasEarlyDirective(context, pkg)` 改为扫描该 `pkg` 下所有非空扩展脚本的 `HeaderDirectives`（不按进程过滤），或将 `.early` 改为按进程目录存放（`dataDir/.early`）。
  2. 在 `Application.onCreate` 的 `beforeHookedMethod` 中，若检测到本地 `libfrida-gadget.so` 尚不存在（首次解压），将 `ready.await` 上限放宽至 5000ms（仍在 Android Application ANR 阈值内）。
- **验收标准**：
  - 仅配置 `// @early` + `// @process :tools` 的脚本保存后，`rootDir/.early` 正确保留；首次启动开启 `@early` 时，目标进程能在 `Application.onCreate()` 前完成注入。

---

### P1-7：热重载失败无回滚，旧 handler 被清空且残留半截坏状态

- **涉及文件**：
  - `app/src/main/assets/frida_bridge.js`（L806-L829）
- **现状与根因**：
  - `_loadOwnerEntry` 在编译和执行 `entry.code` 之前就调用了 `_runUnloadHooks(ownerId)` 并清空 `_tables[ownerId]`。若新代码存在语法错误或执行中途抛异常，旧的正常 handler 已被清空，异常发生前注册的部分 handler 还会残留在 `_tables[ownerId]` 中。
- **修复方向**：
  1. 先调用 `var fn = new Function('sx', entry.code);` 做语法预编译，失败直接返回错误，完全不触动旧状态。
  2. 传入临时沙箱表（`stagingTable` / `stagingUnload`）执行或先备份旧表；执行抛异常时执行已注册的 `stagingUnload` 清理副作用并回滚（或明确清空不留半截注册项，避免处于不确定态）。
- **验收标准**：
  - 热重载一段存在语法错误或运行时异常的扩展脚本后，返回明确 `ok: false` 错误，且不会在 `_tables` 中残留半截注册的方法；语法错误场景下原已注册方法仍可正常调用。

---

### P1-8：HyperOS 双开（User 0 vs User 999）端点冲突 + 子进程列表/热重载遗漏

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEndpointRegistry.java`（L99, L104-L115）
  - `app/src/main/java/com/lilinnan/shortcutx/FridaHub.java`（L199-L227）
  - `app/src/main/java/com/lilinnan/shortcutx/ApiServer.java`（L404）
- **现状与根因**：
  - `FridaEndpointRegistry` 仅以 `pkg|processName` 为键，缺少 `userId`。HyperOS 双开（User 0 与 User 999）同时运行同一应用时，会互相覆盖 `pid`、`dataDir` 和 `tablesJson`。
  - `FridaHub.listJson()` 只构造主进程 `Target(pkg, pkg, false)`，纯子进程脚本在列表接口和 UI 中永远显示离线、无 handlers。
  - `ApiServer` 的 `PUT /api/scripts/{id}/frida/{pkg}` 带 `reload: true` 时仅重载主进程，遗漏已注入的子进程。
- **修复方向**：
  1. 在 `hello` / `EndpointState` 中记录 `userId`（可从 `dataDir` `/data/user/<uid>/...` 或 `Process.myUserHandle()` 获取），端点键扩展或按 `userId` 隔离记录。
  2. `FridaHub.listJson()` 遍历 `FridaEndpointRegistry` 中属于该 `pkg` 的所有端点，汇总 `alive`（任一活跃即 true）并附带 `processes: [{process, alive, pid, handlers}, ...]`。
  3. `FridaHub.reload` 当 `target.explicitProcess == false` 时，自动查找该 `pkg` 下所有已活跃端点逐一热重载并汇总结果。
- **验收标准**：
  - 纯子进程脚本在 `api.frida.list()` 与 UI 列表中正确显示在线和导出方法；`PUT .../frida/{pkg}` 带 `reload: true` 可同时重载主进程与活跃子进程。

---

## 四、P2：边界问题、资源清理与可维护性

### P2-1：`FridaRuntime` 无意义常驻挂起线程与死静态字段

- **涉及文件**：`app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L89-L90, L411-L413）
- **问题**：`System.load(loadLib)` 后用 `while (!Thread.currentThread().isInterrupted()) LockSupport.park()` 永久挂起 `shortcutx-frida-inject` 线程（Frida Gadget 内部已有独立 native 线程，不需要保留 Java 加载线程）；`sIpcThread` / `sIpcReceiver` 写入后从未被读取或注销。
- **修复方向**：删除 `LockSupport.park()` 循环让加载线程正常结束；清理无用的静态字段（或保留强引用字段并加清晰注释说明防 GC 意图）。

---

### P2-2：移除脚本后目标 App 私有目录残留 40MB `libfrida-gadget.so` 与 `store/`

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaRuntime.java`（L354-L359）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L387-L396）
- **问题**：移除某应用的全部 Frida 扩展脚本后，目标 App 私有目录中的 `files/shortcutx/libfrida-gadget.so`（约 40MB）、`.config.so`、`store/<owner>.json` 永远不会清理。
- **修复方向**：当主进程启动握手收到 `hasScript=false` 且 `processes` 为空时，由 `FridaRuntime` 自动删除 `rootDir` 下的 `libfrida-gadget.so`、`.config.so`、`*.meta`、`.early`、`.processes` 及子进程硬链接；并在 `removeScriptForOwner` 触发热重载 tombstone（`remove: true`）时顺带支持清理或提供显式清理选项。

---

### P2-3：`ACTIVE_SYNC_ENDPOINTS` 超时后仍误杀正向调用；`sx.callSync` 缺主线程保护

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L78, L106-L111, L281-L285）
  - `app/src/main/assets/frida_bridge.js`（L696-L725）
- **问题**：
  - 宿主未记录目标端 `sx.callSync` 的超时截止时间；即便目标端 3s 后早已超时退出，只要宿主回调还在跑（比如 15s 的 AI 请求），`ACTIVE_SYNC_ENDPOINTS` 仍 >0，拒绝所有其他脚本的 `api.frida.call`。
  - 目标端在 App 主线程调用 `sx.callSync` 会阻塞 UI 导致 ANR，当前既无警告也无超时上限收紧。
- **修复方向**：
  1. 将 `ACTIVE_SYNC_ENDPOINTS` 改为记录有效截止时间戳集合（`now + timeoutMs`），仅在存在未过期的 sync 调用时拒绝重入。
  2. `frida_bridge.js` 中 `sx.callSync` 检测 `Looper.myLooper() === Looper.getMainLooper()` 时打印明显告警日志（或收紧默认超时上限）。

---

### P2-4：空脚本写入导致 `statusJson` 与 `hasOwnerScript` / `call()` 自相矛盾

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaStore.java`（L194-L197, L343-L374, L420-L443）
  - `app/src/main/java/com/lilinnan/shortcutx/FridaHub.java`（L155-L169）
- **问题**：调用 `setScriptForOwner(ctx, id, pkg, "")` 会写入 0 字节文件并生成令牌，`statusJson()` 返回 `configured: true`，`listPackagesForOwner()` 也会列出，但 `hasOwnerScript()` 检查 `f.length() > 0` 返回 `false`，导致 `api.frida.call()` 报“未配置扩展脚本”。
- **修复方向**：在 `setScriptForOwner` 中禁止写入纯空白代码（抛出 `IllegalArgumentException("Frida 扩展脚本内容不能为空")`），并统一 `listPackagesForOwner`、`getScriptForOwner`、`hasOwnerScript` 的非空判断标准。

---

### P2-5：`FridaEventBroker` 双重消费与无 `runToken` 订阅泄漏

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaCallbackDispatcher.java`（L217-L223）
  - `app/src/main/java/com/lilinnan/shortcutx/frida/FridaEventBroker.java`（L152-L165）
- **问题**：
  - `sx.emit` 已被 `api.frida.subscribe`/`waitEvent` 消费（`consumedByWaiter = true`）后，只要脚本同时定义了 `api.frida.on` 或 `onFrida`，仍会再次拉起回调执行一次（`consumedByWaiter` 在命中 handler 时被完全忽略）。
  - 在无 `runToken` 上下文中调用 `createSubscription` 且未手动 `close()` 时，对应的 `EventWaiter` 永久滞留在静态 `WAITERS` Map 中。
- **修复方向**：
  1. 明确文档语义：若希望 `subscribe` 独占消费，可在 `subscribe(pkg, action, exclusive)` 中支持独占标记，独占命中后跳过 `onFrida` 派发；
  2. 为 `EventWaiter` 记录 `lastActiveMs`，在 `deliver`/`createSubscription` 时顺手清理超过空闲 TTL（如 5 分钟）的 `adhoc_` 订阅。

---

### P2-6：JS 侧 `_posix.writeAtomic` 固定 `.tmp` 并发冲突；`readFile` 超限静默返回空串

- **涉及文件**：`app/src/main/assets/frida_bridge.js`（L195-L220）
- **问题**：
  - `_posix.writeAtomic` 固定使用 `path + '.tmp'`，多线程 Hook 并发调 `sx.store.set` 或与定时器写 `alive.json` 冲突。
  - `_posix.readFile` 在文件超过 `_MAX_FRAME`（16MB）时返回 `''`（空串）而非 `null`，调用方无法区分“空文件”与“超限失败”。
- **修复方向**：将临时文件名改为 `path + '.' + _newId('tmp') + '.tmp'`；`size > _MAX_FRAME` 时返回 `null` 并记录 `_posix.log` 错误。

---

### P2-7：HTTP API `args: null` 解析异常 + 编辑器缺少热重载入口

- **涉及文件**：
  - `app/src/main/java/com/lilinnan/shortcutx/ApiServer.java`（L433, L444）
  - `app/src/main/java/com/lilinnan/shortcutx/ScriptEditorActivity.java`（L303-L322, L500-L510）
- **问题**：
  - `POST /api/scripts/{id}/frida/{pkg}/call` 和 `/callback` 使用 `body.has("args") ? body.opt("args").toString() : "[]"`，当请求体传 `{"args": null}` 时会得到字符串 `"null"`，导致 `new JSONArray("null")` 报错。
  - `ScriptEditorActivity` 编辑 Frida 扩展保存时提示“已保存（重启目标 App 生效）”，且菜单里没有直接调用 `FridaHub.reload` 的热重载入口。
- **修复方向**：
  - `ApiServer` 改为 `!body.isNull("args") ? body.opt("args").toString() : "[]"`；
  - `ScriptEditorActivity` 菜单增加“热重载到目标 App”选项（若目标在线可直接提示热重载成功/失败）。

---

## 五、架构演进项（A-1）：跨进程通信 Binder 化

### 当前架构痛点
- 进程内（`FridaRuntime` ↔ `frida_bridge.js`）已经是干净的全双工 Unix Domain Socket，但**跨进程（ShortcutX ↔ `FridaRuntime`）仍是 `Broadcast` + `180KB` 截断 + `450ms` 超时转 Root `su` 写文件 + `1.5s` 目录轮询 + `su pidof` 存活检测**。
- 这套跨进程混合通道是 **P0-1、P0-2、P0-6、P1-3** 以及频繁 fork `su`、高延迟的根源。

### 推荐重构设计
1. **单步认证握手**：目标 App 启动时直接调用 `ContentResolver.call(FRIDA_PROVIDER_AUTHORITY, "handshake", ...)`，携带一个本进程创建的匿名 `IBinder`（`Messenger` 或自定义 `Binder`）以及 `processName`、`dataDir`、`socketPath`。
2. **内核级鉴权**：`FridaScriptProvider` 直接通过 `Binder.getCallingUid()` + `PackageManager.getPackagesForUid()` 验证真实包名和 `userId`，一次返回脚本 `ParcelFileDescriptor`（通过 `Bundle.putParcelable`）及宿主通信 `IBinder`。
3. **内核级存活检测**：宿主在 `FridaEndpointRegistry` 中持有目标 `IBinder` 并注册 `linkToDeath(DeathRecipient)`，目标进程退出/被杀的瞬间立即清理端点状态，**彻底移除 `ALIVE_WINDOW_MS`、`60s alive.json` 写盘、`su pidof` 与 `1.5s inbox` 轮询**。
4. **全双工 Binder + PFD 传输大负载**：
   - 小负载（<=180KB）直接走双向 `IBinder.transact()`（同步/异步）；
   - 大负载（>180KB）通过 `ParcelFileDescriptor.createPipe()` / `MemoryFile` 直接跨进程传递 fd，**零磁盘 I/O、零 Root `su` 依赖**；
   - `sx.callSync` 直接走同步 Binder 调用（通过 `FridaRuntime` 转发），**彻底移除 `cb_inbox` 10ms 轮询**。
5. **降级兼容**：仅在跨用户（如 HyperOS 双开 User 999 无法直接连 User 0 ContentProvider）场景下保留现有广播/Root 通道作为可选兜底。

---

## 六、建议排期与落地顺序

| 阶段 | 包含项目 | 目标 | 预计风险 |
| :--- | :--- | :--- | :--- |
| **第一阶段（紧急止血）** | `P0-1`、`P0-3`、`P0-4`、`P0-5`、`P0-6`、`P1-4`、`P1-6`、`P1-7`、`P2-1`、`P2-4`、`P2-6`、`P2-7` | 修复所有明确 Bug、竞态崩溃、AMS 权限泄漏与热重载回滚 | 低（局部改动，接口不变） |
| **第二阶段（多进程与回调优化）** | `P0-2`（短期）、`P1-1`、`P1-2`、`P1-5`、`P1-8`、`P2-2`、`P2-3`、`P2-5` | 补齐子进程/双开闭环、消除回调 FGS 抖动与丢帧问题、清理 40MB 残留 | 中（涉及缓存失效与状态结构调整） |
| **第三阶段（架构减重）** | `A-1`（连带根治 `P0-2` 与 `P1-3`） | 跨进程通道升级为 Binder + `linkToDeath` + PFD，大幅精简代码并摆脱 Root 强依赖 | 中高（协议升级，需回归测试各 Android/HyperOS 版本） |
