# ShortcutX 双向 Frida 脚本开发与排障指南

本文沉淀 ShortcutX 双向 Frida 桥接框架的**架构契约、双端 API、抗混淆最佳实践，以及在 Android 17 / HyperOS 实机踩出的关键深坑**，供编写或调试 `frida_<pkg>.js` 与宿主 `script.js` 联动逻辑时直接参考。

---

## 1. 运行架构与隔离模型

### 1.1 多脚本共注入隔离与安全模型
- 每个 ShortcutX 脚本（`<scriptId>`）可以为任意多个目标 App 分别维护独立的注入脚本 `frida_<pkg>.js`。
- 当**多个 ShortcutX 脚本同时注入同一个目标 App** 时，框架（`FridaStore` + `FridaScriptBuilder` + `assets/frida_bridge.js`）会把整个桥接内核封装在私有外层闭包内（不向 `globalThis` 暴露 `__SX_CONFIG`、Token、方法表或 POSIX 工具），并给每个属主脚本注入冻结的专属 `sx` 命名空间对象：
  - **方法表隔离**：私有 `_tables[scriptId][method]`，不同脚本导出同名方法（如 `ping`）互不冲突。
  - **存储隔离**：`sx.store` 落在目标 App 真实私有目录 `<filesDir>/shortcutx/store/<scriptId>.json`（完整兼容多用户与 HyperOS 应用双开 `user 999`），清 App 缓存不丢失。
  - **鉴权一次性脚本分发**：目标 App 通过显式广播 `FRIDA_NEED_SCRIPT` 发起握手（兼容 Android 11+ Package Visibility 限制，无需目标 App 声明 `<queries>`），ShortcutX 由独立的 `FridaScriptProvider`（含限流与容量上限防 DoS）仅向目标包名发送附带 `FLAG_GRANT_READ_URI_PERMISSION` 的**一次性、appId 绑定、读取即 unlink 删除**的随机 nonce URI；目标 App 加载完脚本收到首次 `hello` 帧后也会自动删除磁盘上的 `libfrida-gadget.script.so`，不留明文令牌与代码。
  - **多进程严格路由**：宿主状态与广播均按 `(pkg, processName)` 复合键隔离；所有宿主 API（`call`/`status`/`reload`/`subscribe`/`waitEvent`）默认访问主进程，传入 `"com.example.app:tools"` 可精准路由到指定子进程，主/子进程互不干扰。
  - **按属主隔离热重载**：`api.frida.reload(pkg)` 仅卸载并重载当前调用方脚本（`replaceAll: false`），不干扰同一目标 App 内其他脚本的状态与 Hook。

### 1.2 目标 App 目录布局
```text
<targetAppFilesDir>/shortcutx/  (普通用户为 /data/user/0/<pkg>/files/shortcutx，双开为 /data/user/999/...)
├── libfrida-gadget.so          # arm64-v8a Frida 17 Gadget（size+CRC32 校验；子进程目录通过硬链接零空间复用）
├── libfrida-gadget.so.meta     # 解压完整性校验元数据
├── libfrida-gadget.config.so   # 指向 script.so
├── libfrida-gadget.script.so   # 启动临时文件，首次 hello 就绪后自动删除
├── s.sock                      # 进程内全双工长度前缀 JSON Unix Domain Socket（路径超 96 字节自动降级至 cacheDir）
├── inbox/                      # 仅作 >180KB 或冻结兜底信箱（由 Java 端消费，常规 RPC 零写盘）
├── outbox/                     # 大载荷回包 & 大体积反向回调参数溢出文件（>180KB 自动走文件避免 Binder 上限）
├── cb_inbox/                   # 仅用于同步阻塞 sx.callSync 的回包文件（异步 sx.call 直接走 s.sock 零写盘）
├── store/                      # 按脚本隔离的持久化 KV（<scriptId>.json）
├── alive.json                  # 60s 低频心跳兜底：{ ts, pid, pkg, process, dir, tables }
├── bridge.log                  # 桥接运行日志
├── .early                      # 仅当某注入脚本顶部含 `// @early` 时存在
├── .processes                  # 仅当脚本顶部含 `// @process` 时缓存的目标进程声明
└── proc_<suffix>/              # 多进程 App 命中的子进程独立运行目录
```

### 1.3 顶部指令：`// @early` 与 `// @process`（必须写在文件前 25 行注释块内）
- **默认模式（推荐）**：`FridaRuntime` 仅注入 64 位进程（`Process.is64Bit()`）的主进程，在 `Application.onCreate` 中**不阻塞**，异步拉取脚本并等待主线程首帧空闲后再 `System.load(libfrida-gadget.so)`，且 Hook 触发后立即 `unhook` 零残留开销。
- **早期 Hook 模式**：仅当必须拦截 `Application.onCreate` 阶段逻辑时，在 `frida_<pkg>.js` 顶部注释区加入：
  ```javascript
  // @early
  ```
  保存或移除脚本时 `FridaStore` 会自动预同步 `.early` 标记（有 Root 时首次重启即生效）。
- **多进程注入**：默认仅注入主进程；如需注入子进程，在顶部注释区声明：
  ```javascript
  // @process :tools, :appbrand0   // 或 * 表示全部进程
  ```
  调用子进程方法时，在宿主侧直接传 `"com.example.app:tools"` 作为包名参数即可。

### 1.4 通信传输机制
- **进程内全双工 Framed Unix Socket（零磁盘 I/O）**：
  - `FridaRuntime`（Java）与 `frida_bridge.js`（Gadget）通过 `s.sock` 建立持久化全双工 `[4B length][UTF-8 JSON]` 帧通道。
  - 正向指令、`ack`、回包、`hello`/事件、异步 `sx.call`、`sx.emit` 均直接走内存 socket 帧，JS 侧不再每次 RPC 触发 `Java.perform` 构造 Intent，也不再写盘或扫目录。
  - 正向调用采用轻量 `ACK` 机制，返回值 >180KB 时通过 `replyFile` 指针单次读取；宿主侧将回包读取、回调接收、回调执行与后台维护拆分到独立线程池，彻底杜绝线程池饥饿死锁。
- **免重启隔离热重载**：修改 `frida_<pkg>.js` 后可直接调用 `api.frida.reload(pkg)` 或 `POST /api/scripts/{id}/frida/{pkg}/reload`，仅触发当前脚本注册的 `sx.onUnload(fn)` 钩子并热加载最新代码。

---

## 2. 目标 App 侧 API：`sx.*`（写在 `frida_<pkg>.js`）

`frida_<pkg>.js` 运行在目标 App 进程的 Frida 17 Gadget（QuickJS/V8）中，可使用 `Java.perform`、`Java.use`、`Java.vm.getEnv()`、`NativeFunction`、`Promise`、`setTimeout` 等 Frida 能力，通过 `sx` 与宿主交互：

| API | 签名与说明 |
| --- | --- |
| `sx.pkg` | 当前目标 App 包名（只读） |
| `sx.process` | 当前注入的目标进程名（只读） |
| `sx.owner` | 当前属主 ShortcutX 脚本 ID（只读） |
| `sx.export(name, fn)` | 注册正向 RPC 方法；`fn(...args)` 可同步返回值，也可返回 `Promise`（自动 resolve/reject 回传） |
| `sx.onUnload(fn)` | 注册热重载/卸载清理钩子，在 `api.frida.reload(pkg)` 重新加载脚本前自动调用 |
| `sx.emit(action, data?)` | 单向通知 ShortcutX（不等待回复），返回是否广播成功 |
| `sx.call(action, args?, timeoutMs?, cb?)` | **异步反向 RPC**（目标 App → ShortcutX），返回 `Promise<{ id, ok, result?, error? }>`（默认超时 15000ms，上限 120000ms） |
| `sx.callSync(action, args?, timeoutMs?)` | **同步阻塞反向 RPC**，直接返回 `{ id, ok, result?, error? }`（默认超时 8000ms，上限 60000ms）。**注意：禁止在 `sx.export` 同步执行栈中调用，且宿主回调中禁止反向同步调用回同 App（框架已内置死锁拦截）** |
| `sx.store.get(key, defaultValue?)` | 读取该脚本专属持久化 KV（支持对象/数组/基础类型） |
| `sx.store.set(key, value)` | 原子写入 `files/shortcutx/store/<scriptId>.json`，返回布尔 |
| `sx.store.remove(key)` | 删除指定键 |
| `sx.store.clear()` | 清空并删除存储文件 |
| `sx.store.keys()` | 返回所有键名数组 |
| `sx.store.all()` | 返回全部 KV 的浅拷贝对象 |
| `sx.log(msg)` | 写入 `bridge.log`（纯 POSIX，不依赖 JVM）并同步输出到 `logcat`（tag `ShortcutX-Frida`） |
| `sx.notify(text)` | 发送 `notify` 事件给 ShortcutX |

### 目标 App 侧最小模板

```javascript
sx.log("script loaded in " + sx.pkg);

// 1) 正向导出：供 ShortcutX 调用 api.frida.call(pkg, "ping", [])
sx.export("ping", function () {
    return { ok: true, pkg: sx.pkg, ts: Date.now() };
});

// 2) 异步导出：直接返回 Promise
sx.export("fetchAsync", function (arg) {
    return new Promise(function (resolve) {
        setTimeout(function () {
            resolve({ echo: arg });
        }, 100);
    });
});

// 3) 反向回调：目标 App 主动请求 ShortcutX
Java.perform(function () {
    // 异步回调（推荐）
    sx.call("onHookEvent", [{ from: sx.pkg }], 10000).then(function (res) {
        if (res && res.ok) sx.log("host replied: " + JSON.stringify(res.result));
    });

    // 单向事件推送
    sx.emit("heartbeat", { ts: Date.now() });
});
```

---

## 3. ShortcutX 宿主侧 API：`api.frida.*`（写在 `script.js`）

`script.js` 运行在 Rhino ES6 中（无 `Promise`/`async`/`setTimeout`），所有 `api.frida.*` 方法均直接返回**原生 JS 对象/数组**（无需 `JSON.parse`）。

### 3.1 正向调用、热重载与管理
- `api.frida.call(pkg, method, args?, timeoutMs?)`：`args` 可传原生 JS 数组或 JSON 数组字符串；返回 `{ id?, ok, result?, error? }`。
- `api.frida.reload(pkg, timeoutMs?)`：免重启热重载目标 App 内已保存的 Frida 扩展脚本。
- `api.frida.status(pkg)`：返回 `{ ok, pkg, configured, alive, pid, dataDir, handlers, lastSeenAgoMs, ... }`。
- `api.frida.list()` / `api.frida.check()`。
- `api.frida.setScript(pkg, jsCode)` / `api.frida.getScript(pkg)` / `api.frida.removeScript(pkg)`。

### 3.2 反向回调注册（三层优先级）
当目标 App 调用 `sx.call` / `sx.callSync` / `sx.emit` 时，ShortcutX 会复用编译缓存求值该 `script.js` 的**顶层代码**（**不执行 `main()`**）并按以下优先级派发：
1. 顶层精确匹配：`api.frida.on("actionName", function (a, b) { ... })`（接收展开参数 `...args`，`this` 为事件上下文）
2. 顶层通配匹配：`api.frida.on("*", function (ev) { ... })`（接收单个事件上下文对象 `ev = { pkg, action, mode, callId, args, data }`，`this` 亦为 `ev`）
3. 兜底函数：`function onFrida(ctx) { ... }`

> **硬性注意**：`api.frida.on(...)` 必须写在脚本**顶层作用域**，绝对不要写在 `main()` 里面，否则反向回调触发时不会注册！

### 3.3 运行期等待事件（推荐 `subscribe` 消除先发后等竞态）
```javascript
// 推荐：先预订阅，再触发目标 App，避免事件在 waitEvent 前到达丢失
var sub = api.frida.subscribe(PKG, "scanDone");
try {
    api.frida.call(PKG, "startScan", []);
    var evt = sub.next(10000); // 超时返回 null
} finally {
    sub.close();
}

// 简单等待（已改为非破坏式选择性提取，不丢弃其他 action 的事件）
var evt2 = api.frida.waitEvent(PKG, "scanDone", 10000);
```

### 宿主侧标准模板（含 HyperOS 防冻结保活）

```javascript
// @name 示例双向脚本
// @description 演示正向调用（含保活解冻）与反向回调

var PKG = "com.example.app";

// 顶层注册反向回调（ShortcutX 后台/停止状态也能被自动拉起执行）
api.frida.on("askHost", function (payload) {
    api.log("收到来自 " + this.pkg + " 的请求: " + JSON.stringify(payload));
    return { accepted: true, time: api.util.dateTime() };
});

function main(ctx) {
    // 调用前临时保活 + 解冻目标 App，finally 精准还原原始省电策略
    var snap = api.app.acquireKeepAlive(PKG);
    try {
        var st = api.frida.status(PKG);
        if (!st || !st.alive) {
            api.app.start(PKG);
            for (var i = 0; i < 20; i++) {
                api.sleep(300);
                st = api.frida.status(PKG);
                if (st && st.alive) break;
            }
        }
        var r = api.frida.call(PKG, "ping", [], 5000);
        if (!r || !r.ok) {
            api.toast("调用失败: " + (r ? r.error : "无响应"));
            return;
        }
        api.log("结果: " + JSON.stringify(r.result));
    } finally {
        api.app.restoreKeepAlive(snap);
    }
}
```

---

## 4. 部署与排障手册（PC 端 HTTP + ADB）

### 4.1 推荐开发工作流
1. **本地语法校验**：先用 `node --check frida_<pkg>.js` 排除语法错误再推送。
2. **推送 Frida 注入脚本**：
   ```bash
   # PUT /api/scripts/{id}/frida/{pkg}  Body: {"code": "..."}
   curl -s -X PUT -H "Content-Type: application/json" --data-binary @frida_payload.json \
     http://127.0.0.1:18765/api/scripts/<id>/frida/<pkg>
   ```
3. **重启目标 App 使注入生效**：
   ```bash
   adb shell am force-stop <pkg>
   adb shell monkey -p <pkg> -c android.intent.category.LAUNCHER 1
   ```
4. **直接测正向 RPC**：
   ```bash
   curl -s -X POST -H "Content-Type: application/json" \
     -d '{"method":"ping","args":[],"timeoutMs":5000}' \
     http://127.0.0.1:18765/api/scripts/<id>/frida/<pkg>/call
   ```
5. **免目标 App 本地联调宿主反向回调**：
   ```bash
   curl -s -X POST -H "Content-Type: application/json" \
     -d '{"action":"askHost","args":[{"hello":1}],"mode":"call"}' \
     http://127.0.0.1:18765/api/scripts/<id>/frida/<pkg>/callback
   ```

### 4.2 排障三板斧
遇到“无响应 / 5000ms 超时 / 未注册方法”时，按顺序检查这 3 个文件：

```bash
# 1) 看脚本是否加载、有无 JS 异常或用户日志
adb shell 'su -c "tail -n 50 /data/user/0/<pkg>/files/shortcutx/bridge.log"'

# 2) 看当前 pid、心跳时间 ts 及各 scriptId 导出的方法表
adb shell 'su -c "cat /data/user/0/<pkg>/files/shortcutx/alive.json"'

# 3) 看指令是否滞留在 inbox 未被消费（多半是目标进程已被冻结）
adb shell 'su -c "ls -la /data/user/0/<pkg>/files/shortcutx/inbox /data/user/0/<pkg>/files/shortcutx/outbox"'
```

---

## 5. 实机血泪深坑与工程最佳实践

### 坑 1：HyperOS 后台冻结（`do_freezer_trap`）导致 `call` 超时
- **现象**：`bridge.log` 正常显示 `bridge ready`，但 `inbox/cmd_*.json` 堆积不被消费，`alive.json` 的 `ts` 停止刷新；`ps -o PID,STAT,WCHAN:20,NAME -p <pid>` 看到 `WCHAN = do_freezer_trap`。
- **原因**：HyperOS 锁屏或 App 退后台几秒后会通过 cgroup v2（`/sys/fs/cgroup/apps/uid_<uid>/pid_<pid>/cgroup.freeze`）冻结整个进程，Frida 的 35ms 事件循环完全挂起。
- **解法**：
  - 宿主 `script.js` 在 `api.frida.call` 外层统一用 `api.app.acquireKeepAlive(pkg)` + `try/finally` + `api.app.restoreKeepAlive(snap)` 包裹。
  - 在电脑端手动调试解冻时，注意 cgroup v2 的 `cgroup.freeze` 会从父级 `uid_<uid>` 继承到子级 `pid_<pid>`，必须确认父子两级都为 `0`（或直接 `am start` 切回前台）。

### 坑 2：大范围 DEX 扫类/反射触发 `JNI ERROR: global reference table overflow (max=51200)`
- **现象**：写抗混淆特征探测脚本时，如果在循环里遍历 `DexFile.entries()` 并直接调用 Frida JS 包装器（如 `entries.nextElement()`、`Class.forName(...)`、`cls.getDeclaredMethods()`），运行不到 2 秒就会因为创建超过 51200 个 JNI GlobalRef 直接让目标 App 原生崩溃。
- **解法（三件套）**：
  1. **纯 JNI 零 GlobalRef 扫描**：使用 `var env = Java.vm.getEnv()`，每轮用 `env.pushLocalFrame(N)` / `env.popLocalFrame(ptr(0))` + `env.deleteLocalRef(...)` 直接调原始 JNI（`CallObjectMethod` / `FindClass` / `GetMethodID` / `GetStringUTFChars`），循环全程 0 GlobalRef。
  2. **分层 + 目标方法名预过滤**：先把短混淆包名（如 `/^[a-z]{1,2}\.[a-z]$/`）与已知包前缀放优先队列，仅检查 `TARGET_METHODS` 命中类，全量找齐立刻早停（实测 1 万+ 类可在 ~900ms 内完成）。
  3. **按 `versionCode` 持久化到 `sx.store`**：
     - 切勿每次启动都全量扫类！
     - 模式：`KNOWN_VERSION_CODE` + `DEFAULT_CLS` 兜底；启动时先读 `sx.store.get("cls_cache")` 校验 `versionCode` 一致且所有 `REQUIRED_KEYS` 可加载；只有 App 升级或缓存失效时才执行 `probe()` 并 `sx.store.set("cls_cache", ...)` 落盘；同时导出 `getClassMap(force)` 便于手动强制刷新。
  - 完整参考范例见仓库内的 [frida_com.mutangtech.qianji.js](../../../app/src/main/assets/scripts/shortcutx_shopping_ai_qianji/frida_com.mutangtech.qianji.js)。

### 坑 3：Android 17 (API 37) ART 反射注意事项
- 查类存在性时务必用 **`Class.forName(name, false, classLoader)`（`initialize = false`）**，不要用单参 `Class.forName(name)`，否则会触发大量无关类的 `<clinit>` 静态初始化导致卡顿或崩溃。
- 避免对原始数组类（签名 `[` 开头，如 `[Ljava/lang/String;`）做不必要的字段反射或手动初始化；虽然框架内置的 `frida_java_bridge.js` 已打补丁修复 Android 17 `FindFieldJNI` 空指针崩溃，但用户脚本中自己写反射枚举时同样应跳过以 `[` 开头的类名以及含 `$` 的匿名内部类（除非确有需要）。

### 坑 4：不要把长阻塞操作直接塞在 `sx.export` 同步路径里
- `frida_bridge.js` 运行在 Frida Gadget 的单线程 JS 事件循环上，既处理 `s.sock` 正向指令帧、又处理异步 `sx.call` 回包帧与定时器。
- 超过几秒的重任务（网络请求、大文件上传、全量扫描）应尽量返回 `Promise` 或放到 Java 工作线程回调 resolve，避免阻塞 JS 事件循环导致后续指令与心跳排队超时。

### 坑 5：不要依赖目标 App 内部未公开 SharedPreferences / 文件路径存自己的状态
- 目标 App 每次升级都可能混淆或改名自己的内部 prefs/db 辅助类；任何属于你脚本自己的状态（探测缓存、上次同步游标、开关配置、临时 token 等），一律存到 `sx.store.*`，不要去蹭目标 App 自己的目录或 SharedPreferences。
