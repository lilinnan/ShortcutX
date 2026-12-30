# ShortcutX Script Runtime, API & MCP Reference (JDK-Style)

> **Target Platform:** Android 15+ (API 35+) · HyperOS · Mozilla Rhino 1.7.15 (ES6 Interpreted Mode)

---

## 1. Script Header Annotations

Placed in consecutive `//` comments at the top of `script.js` (within the first 40 lines):

| Annotation | Alias | Description |
| :--- | :--- | :--- |
| `// @name <title>` | — | Display name of the script or module. |
| `// @description <text>` | `// @desc` | Short description shown in UI and MCP `list_scripts`. |
| `// @module` | `// @module true` | Declares a **reusable module script**. Modules **cannot be run standalone** and are hidden from shortcut trigger pickers; import them strictly by module ID via `require("<moduleId>")`. |
| `// @reentrant` | `// @concurrent`, `// @allowConcurrent` | Allows **concurrent re-entry** of the same script (each run receives its own `runToken`, independent dialog Activity, and Recents card). Without this annotation, triggering an already-running script is rejected with a toast. |
| `// @keepAlive <pkg1, pkg2>` | `// @unfreeze`, `// @noRestrict` | Declares target packages to keep alive and thaw automatically while the script runs. Framework snapshots HyperOS PowerKeeper / Millet / DeviceIdle / StandbyBucket / AppOps before `main(ctx)` / `settings(ctx)`, and restores them automatically on exit, error, or Stop (reference-counted across concurrent scripts). |

### Example: Module Script (`// @module`)

```js
// @name 通用格式化模块
// @description 提供金额格式化与 URL 提取辅助函数
// @module

function formatYuan(cents) {
    return "¥" + (Number(cents || 0) / 100).toFixed(2);
}

function extractFirstUrl(text) {
    var m = /https?:\/\/[^\s<>"'`]+/i.exec(String(text || ""));
    return m ? m[0] : "";
}

module.exports = {
    formatYuan: formatYuan,
    extractFirstUrl: extractFirstUrl
};
```

### Example: Consumer Script (`require` + `@keepAlive` + `onStop`)

```js
// @name 示例下载与记账脚本
// @description 演示模块导入、框架保活与停止清理钩子
// @keepAlive com.mutangtech.qianji

var fmt = require("shortcutx_fmt_utils"); // 仅支持按模块 ID 导入

function main(ctx) {
    var tmpFile = "/sdcard/Download/demo.tmp";
    api.onStop(function () {
        api.fs.delete(tmpFile);
        api.log("已清理未完成临时文件");
    });

    var dl = api.net.download("https://example.com/demo.mp4", "/sdcard/Download", {
        uniqueName: true,
        headers: { "User-Agent": "Mozilla/5.0" },
        onProgress: function (p) {
            api.log("进度: " + p.percent + "%");
            return !api.isStopped();
        }
    });
    api.toast(dl.ok ? ("下载完成: " + dl.fileName) : ("失败: " + dl.error));
}

function onStop(ctx) {
    api.log("收到停止通知，执行收尾清理");
}
```

---

## 2. Script Execution Lifecycle & UI Behavior

- **Entry points**:
  - `function main(ctx)` — Required for normal scripts. `ctx = { triggerAction, functionId, isScreenLocked, foregroundApp, sharedText, sharedMime, sharedFiles }`.
  - `function settings(ctx)` — Optional script settings dialog invoked from the script menu.
  - `function onStop(ctx)` / `api.onStop(fn)` — Optional cleanup hooks executed within a 3-second cleanup window when the user taps **「停止」** on the notification or calls MCP `stop_script`.
- **Recent Tasks & UI Restore**:
  - Script dialog windows (`api.ui.*`) appear in Android **Recent Tasks** with the dialog title.
  - If a script with open UI goes to the background, tapping the running notification restores its UI immediately.
  - Re-triggering an already running script displays a Toast notifying the user that the script is running.

---

## 3. MCP Integration (Model Context Protocol)

ShortcutX exposes a standard **Streamable HTTP MCP Server** (`JSON-RPC 2.0`, protocol `2025-03-26` / `2024-11-05`) on `http://127.0.0.1:18765/mcp` protected by an auto-generated Bearer Token.

### One-Command CLI Startup & Client Config

```bash
adb forward tcp:18765 tcp:18765 && adb shell content call --uri content://com.lilinnan.shortcutx.provider --method start_mcp
```

Returns a Bundle containing `url`, `token`, and ready-to-paste `mcpConfigJson`:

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

### Available MCP Tools

| Tool | Description |
| :--- | :--- |
| `list_scripts` / `get_script` / `save_script` / `delete_script` | Manage scripts & `@module` libraries |
| `run_script` / `stop_script` / `list_running_scripts` / `run_adhoc` | Execute, monitor, and stop running scripts |
| `get_logs` / `clear_logs` | Query & clear execution logs |
| `get_api_docs` / `list_templates` | Retrieve live JDK-style API docs & built-in demos |
| `frida_list` / `frida_get_script` / `frida_set_script` / `frida_delete_script` / `frida_reload` / `frida_call` / `frida_simulate_callback` | Full per-script bidirectional Frida lifecycle |

### Available MCP Resources

- `shortcutx://docs/api` — Complete JDK-style Markdown API reference
- `shortcutx://docs/ui` — Declarative `api.ui` component cheatsheet
- `shortcutx://scripts` — Installed scripts & modules JSON index
- `shortcutx://logs` — Recent execution logs

---

## 4. Namespaced JavaScript API (`api.*`)

All structured methods return **native JS objects/arrays** directly (no `JSON.parse` required). Full per-method parameter and return schemas are maintained as a single source of truth in [`ApiDocRegistry.java`](../app/src/main/java/com/lilinnan/shortcutx/api/ApiDocRegistry.java) and served live via MCP `get_api_docs`.

### `api` (Global Primitives — `ScriptApi`)
- `void api.log(String message)` — Write log line (async ring-buffer backed).
- `void api.toast(String message)` — Show short Toast on main thread.
- `void api.sleep(long ms)` — Interruptible sleep (aborts immediately on Stop).
- `void api.sleepUntil(String hhmm)` — Sleep until `HH:mm` local time (interruptible).
- `String api.getScriptId()` — Current saved script ID (empty for ad-hoc).
- `void api.onStop(Function listener)` — Register Stop cleanup callback.
- `boolean api.isStopped()` — Check whether Stop was requested.
- `Object require(String moduleId)` — Import a `@module` script's `module.exports` strictly by its module ID.

### `api.net` (`NetApi`)
- `Object api.net.request(opts)` — `{ url, method?, headers?, body?, timeoutMs?, connectTimeoutMs?, readTimeoutMs?, followRedirects? }` → `{ ok, status, finalUrl, headers, setCookies, body, error }`.
- `String api.net.get(url, [headers])` / `String api.net.post(url, body, [headers])` — Convenience wrappers returning response body text.
- `Object api.net.head(url, [headers])` / `Object api.net.probe(url, [opts])` — Follow redirects + `Range: bytes=0-0` fallback → `{ ok, status, contentLength, contentType, fileName, finalUrl, headers, error }`.
- `Array api.net.probeAll(items, [opts])` — Parallel URL probing (`concurrency: 4`, Rhino-safe `onProgress({ done, total, index, result })`, cooperative cancellation) preserving input order.
- `Object api.net.download(url, destPath, [opts])` — Streaming download with `.part` atomic rename, `headers`, `resume`, `uniqueName`, `overwrite`, `scanMedia`, live smoothed `speedBps`, cooperative cancellation, and `onProgress({ downloaded, total, percent, speedBps })` (return `false` to cancel) → `{ ok, status, path, fileName, size, total, contentType, canceled, error }`.
- `long api.net.systemDownload(url, [opts])` / `Object api.net.querySystemDownload(idOrIds)` / `int api.net.cancelSystemDownload(idOrIds)` — Android `DownloadManager` wrapper.
- `String api.net.upload(url, filePath, [fileField], [formFields], [headers])` — Multipart file upload.
- `boolean api.net.ping(host)` / `boolean api.net.isAvailable()` / `String api.net.type()` / `String api.net.ip()` / `String api.net.wifiSsid()` / `Object api.net.parseUrl(url)`.

### `api.ui` (`DialogApi`)
- Single-host multi-layer per script (`documentLaunchMode="intoExisting"` with `shortcutx://dialog/<runToken>`): all dialogs opened during one script run share ONE `OverlayDialogActivity` host (zero relaunch flicker, zero task-kill races), while multiple concurrent scripts each get their own independent Activity and Recent Tasks card.
- `DialogSession api.ui.open(spec)` — Persistent programmable dialog session (`waitEvent`, `pollEvent`, `clearEvents`, `render`, `patch`, `push`, `pop`, `popTo`, `getValues`, `setValue`, `setTitle`, `setOptions`, `setProgress`, `setLoading`, `setExcludeFromScreenshot`, `isExcludeFromScreenshot`, `minimize`, `isForeground`, `toast`, `isOpen`, `isClosed`, `getCloseReason`, `close`).
- `any api.ui.withLoading(title, [message], fn, [opts])` — Scoped loading modal: stacks cleanly over active dialogs, passes the `DialogSession` into `fn(ld)` for step updates, and guarantees `ld.close()` in `finally`.
- `boolean api.ui.minimize()` — Moves the active dialog task to the background (`moveTaskToBack(true)`) so the user returns to the underlying app while the script keeps running (restorable via notification or Recent Tasks).
- `DialogSession | null api.ui.active()` — Get the topmost currently open `DialogSession` of this script run.
- `boolean api.ui.setExcludeFromScreenshot(boolean exclude)` — Dynamically toggle screenshot exclusion on the active dialog at runtime (immediately updates `SurfaceControl.setSkipScreenshot` and HyperOS `extraFlags`).
- `Object api.ui.show(spec)` / `closeAll` / `alert` / `confirm` / `prompt` / `choose` / `sheet` / `pick` / `multiPick` / `form` / `pickDate` / `pickTime` / `pickDateTime` / `pickColor` / `pickSlider` / `pickRating` / `loading` / `progress` / `result` / `text` / `image` / `countdown`.

### `api.shell` (`ShellApi`)
- `String api.shell.exec(cmd, [timeoutMs])` / `String api.shell.execMaster(cmd, [timeoutMs])` — Bounded-timeout Root shell (`su -c` / `su -mm -c`), forcibly killed on script Stop.
- `Object api.shell.run(cmd, [master], [timeoutMs])` → `{ ok, exitCode, output, timedOut, canceled, error }`.
- `String api.shell.quote(str)` — POSIX single-quote escaping.

### `api.app`, `api.fs`, `api.util` (Key Additions)
- `api.app.queryActivities({ action?, data?, type?, category? })` / `api.app.startIntent({ action?, data?, type?, packageName?, className?, extras?, chooserTitle?, flags? })` — Query and launch Android Intents without Java reflection.
- `api.fs.isDir(path)` / `api.fs.stat(path)` / `api.fs.listDirs(path)` / `api.fs.listEntries(path)` / `api.fs.uniquePath(dir, fileName)` / `api.fs.scanMedia(path)` — In-process directory inspection, collision-safe path generation, and MediaScanner refresh.
- `api.util.formatBytes(bytes)` / `api.util.formatSpeed(bps)` / `api.util.sha256Base64(text)` / `api.util.randomBytesBase64(len)` / `api.util.aesGcmEncrypt(plain, keyB64, ivB64)` / `api.util.aesCbcDecrypt(cipherB64, keyB64, ivB64)` — Formatting & standard AES-GCM/CBC crypto primitives.

### `api.screen`, `api.ai`, `api.store`, `api.clipboard`, `api.device`, `api.media`, `api.frida`
- Complete per-method parameter/return docs are queryable at any time via MCP tool `get_api_docs(module: "<name>")` or resource `shortcutx://docs/api`.
