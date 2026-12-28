package com.lilinnan.shortcutx.frida;

/**
 * Builds the Frida script that runs inside a target App process (injected there by
 * {@code FridaRuntime} through LSPosed, using the bundled libfrida-gadget.so runtime).
 *
 * <p>Layout of the generated script:</p>
 * <ol>
 *   <li>a tiny native file logger ({@code code_cache/shortcutx_frida/bridge.log}) that works
 *       without the Java bridge, so early load errors are never lost;</li>
 *   <li>frida-java-bridge bundle (defines the global {@code Java} for the Frida 17 runtime);</li>
 *   <li>ShortcutX Frida Bridge bootstrap: registers {@code sxExport(name, fn)} handlers and
 *       receives commands from ShortcutX through two channels:
 *       <ul>
 *         <li>fast path: explicit broadcast {@code FRIDA_CMD} → reply broadcast {@code FRIDA_REPLY};</li>
 *         <li>fallback (HyperOS Greezer blocks broadcasts to background Apps): ShortcutX (root)
 *             writes {@code cmd.json} into {@code code_cache/shortcutx_frida/}, the script polls it
 *             and writes {@code reply_<id>.json} next to it;</li>
 *       </ul>
 *       plus a {@code alive.json} heartbeat read by ShortcutX;</li>
 *   <li>the user's handler script.</li>
 * </ol>
 */
public final class FridaScriptBuilder {

    public static final String ACTION_CMD = "com.lilinnan.shortcutx.action.FRIDA_CMD";
    public static final String ACTION_REPLY = "com.lilinnan.shortcutx.action.FRIDA_REPLY";
    public static final String ACTION_EVENT = "com.lilinnan.shortcutx.action.FRIDA_EVENT";
    public static final String ACTION_NEED_SCRIPT = "com.lilinnan.shortcutx.action.FRIDA_NEED_SCRIPT";
    public static final String ACTION_SCRIPT = "com.lilinnan.shortcutx.action.FRIDA_SCRIPT";
    public static final String SHORTCUTX_PACKAGE = "com.lilinnan.shortcutx";
    public static final String PAYLOAD_DIR_NAME = "shortcutx_frida";

    private FridaScriptBuilder() {
    }

    /** Standard payload directory inside a target App's code cache. */
    public static String payloadDir(String packageName) {
        return "/data/user/0/" + packageName + "/code_cache/" + PAYLOAD_DIR_NAME;
    }

    public static String build(String packageName, String token, String javaBridgeJs, String userJs) {
        String dir = payloadDir(packageName);
        StringBuilder sb = new StringBuilder(8192 + (javaBridgeJs == null ? 0 : javaBridgeJs.length())
                + (userJs == null ? 0 : userJs.length()));
        sb.append("// ==== ShortcutX Frida Bridge (auto-generated) ====\n");
        sb.append("// 运行在目标 App 进程内：libfrida-gadget.so (Frida 17) + frida-java-bridge 7.x（LGPL-2.0）\n");
        sb.append("// 处理函数：sxExport(\"名称\", function (参数...) { return 结果; })\n");
        sb.append("// ShortcutX 侧调用：api.frida.call(\"包名\", \"名称\", [参数...])\n");
        appendRawLogger(sb, packageName);

        // 1. java bridge
        sb.append("try {\n(function () {\n");
        sb.append(javaBridgeJs == null ? "" : javaBridgeJs);
        sb.append("\n})();\n} catch (e) {\n");
        sb.append("  __sxRawLog('frida-java-bridge load error: ' + e + (e && e.stack ? '\\n' + e.stack : ''));\n");
        sb.append("}\n");

        // 2. bridge + user script
        sb.append("try {\n");
        sb.append("var __SX_PKG = ").append(jsString(packageName)).append(";\n");
        sb.append("var __SX_TOKEN = ").append(jsString(token)).append(";\n");
        sb.append("var __SX_DIR = ").append(jsString(dir)).append(";\n");
        sb.append("var __sx_handlers = {};\n");
        sb.append("var __sx_tables = {};\n");
        sb.append("var sxExport = function (name, fn) {\n");
        sb.append("  if (typeof fn !== 'function') throw new Error('sxExport 第二个参数必须是函数');\n");
        sb.append("  __sx_handlers[String(name)] = fn;\n");
        sb.append("};\n");
        sb.append("var sxLog = function (msg) {\n");
        sb.append("  var text = String(msg);\n");
        sb.append("  __sxRawLog('[log] ' + text);\n");
        sb.append("  try { console.log('[ShortcutX] ' + text); } catch (e) {}\n");
        sb.append("  try {\n");
        sb.append("    Java.perform(function () {\n");
        sb.append("      Java.use('android.util.Log').i('ShortcutX-Frida', __SX_PKG + ': ' + text);\n");
        sb.append("    });\n");
        sb.append("  } catch (e) {}\n");
        sb.append("};\n");
        sb.append("var sxSendEvent = function (type, data) {\n");
        sb.append("  try {\n");
        sb.append("    var AT = Java.use('android.app.ActivityThread');\n");
        sb.append("    var app = AT.currentApplication();\n");
        sb.append("    if (app === null) return;\n");
        sb.append("    var ctx = app.getApplicationContext();\n");
        sb.append("    var Intent = Java.use('android.content.Intent');\n");
        sb.append("    var i = Intent.$new('").append(ACTION_EVENT).append("');\n");
        sb.append("    i.setPackage('").append(SHORTCUTX_PACKAGE).append("');\n");
        sb.append("    i.putExtra('pkg', __SX_PKG);\n");
        sb.append("    i.putExtra('token', __SX_TOKEN);\n");
        sb.append("    i.putExtra('type', String(type));\n");
        sb.append("    i.putExtra('data', String(data === undefined ? '' : data));\n");
        sb.append("    ctx.sendBroadcast(i);\n");
        sb.append("  } catch (e) { sxLog('sendEvent error: ' + e); }\n");
        sb.append("};\n");
        sb.append("var sxNotify = function (text) { sxSendEvent('notify', String(text)); };\n");
        sb.append("var __sxWriteText = function (path, text) {\n");
        sb.append("  var FileOutputStream = Java.use('java.io.FileOutputStream');\n");
        sb.append("  var JString = Java.use('java.lang.String');\n");
        sb.append("  var fos = FileOutputStream.$new(path);\n");
        sb.append("  try {\n");
        sb.append("    fos.write.overload('[B').call(fos, JString.$new(String(text)).getBytes('UTF-8'));\n");
        sb.append("    fos.flush();\n");
        sb.append("  } finally { fos.close(); }\n");
        sb.append("};\n");
        sb.append("__sx_handlers['__ping'] = function () { return 'pong'; };\n");
        sb.append("__sx_handlers['__list'] = function () { return Object.keys(__sx_handlers); };\n");

        // command processing core (shared by broadcast receiver and cmd.json poller)
        sb.append("var __sxProcessCmd = (function () {\n");
        sb.append("  var lastHandledId = '';\n");
        sb.append("  function dispatch(req) {\n");
        sb.append("    var id = req.id;\n");
        sb.append("    var name = String(req.method);\n");
        sb.append("    var owner = req.owner ? String(req.owner) : '';\n");
        sb.append("    var args = req.args || [];\n");
        sb.append("    var fn = null;\n");
        sb.append("    if (name.indexOf('__') === 0 && Object.prototype.hasOwnProperty.call(__sx_handlers, name)) {\n");
        sb.append("      fn = __sx_handlers[name];\n");
        sb.append("    } else if (owner && Object.prototype.hasOwnProperty.call(__sx_tables, owner) && Object.prototype.hasOwnProperty.call(__sx_tables[owner], name)) {\n");
        sb.append("      fn = __sx_tables[owner][name];\n");
        sb.append("    } else if (!owner && Object.prototype.hasOwnProperty.call(__sx_handlers, name)) {\n");
        sb.append("      fn = __sx_handlers[name];\n");
        sb.append("    }\n");
        sb.append("    if (typeof fn !== 'function') {\n");
        sb.append("      return JSON.stringify({ id: id, ok: false, error: '目标 App 内未注册处理函数: ' + name });\n");
        sb.append("    }\n");
        sb.append("    try {\n");
        sb.append("      var result = fn.apply(null, args);\n");
        sb.append("      if (result === undefined) result = null;\n");
        sb.append("      try {\n");
        sb.append("        return JSON.stringify({ id: id, ok: true, result: result });\n");
        sb.append("      } catch (e2) {\n");
        sb.append("        return JSON.stringify({ id: id, ok: true, result: String(result) });\n");
        sb.append("      }\n");
        sb.append("    } catch (e) {\n");
        sb.append("      return JSON.stringify({ id: id, ok: false, error: String(e && e.message ? e.message : e) });\n");
        sb.append("    }\n");
        sb.append("  }\n");
        sb.append("  function writeFile(path, text) { __sxWriteText(path, text); }\n");
        sb.append("  return function (id, method, argsJson, owner) {\n");
        sb.append("    id = String(id || '');\n");
        sb.append("    if (id === '' || id === lastHandledId) return;\n");
        sb.append("    lastHandledId = id;\n");
        sb.append("    var args;\n");
        sb.append("    try { args = JSON.parse(String(argsJson || '[]')); } catch (eArgs) { args = []; }\n");
        sb.append("    var resp = dispatch({ id: id, method: String(method || ''), owner: String(owner || ''), args: args });\n");
        sb.append("    try { writeFile(__SX_DIR + '/reply_' + id + '.json', resp); } catch (eFile) { sxLog('reply file error: ' + eFile); }\n");
        sb.append("    try {\n");
        sb.append("      var AT = Java.use('android.app.ActivityThread');\n");
        sb.append("      var app = AT.currentApplication();\n");
        sb.append("      if (app !== null) {\n");
        sb.append("        var c = app.getApplicationContext();\n");
        sb.append("        var Intent = Java.use('android.content.Intent');\n");
        sb.append("        var reply = Intent.$new('").append(ACTION_REPLY).append("');\n");
        sb.append("        reply.setPackage('").append(SHORTCUTX_PACKAGE).append("');\n");
        sb.append("        reply.putExtra('pkg', __SX_PKG);\n");
        sb.append("        reply.putExtra('token', __SX_TOKEN);\n");
        sb.append("        reply.putExtra('id', id);\n");
        sb.append("        reply.putExtra('resp', resp);\n");
        sb.append("        c.sendBroadcast(reply);\n");
        sb.append("      }\n");
        sb.append("    } catch (eSend) { sxLog('reply broadcast error: ' + eSend); }\n");
        sb.append("  };\n");
        sb.append("})();\n");

        sb.append("(function () {\n");
        sb.append("  var initialized = false;\n");
        sb.append("  var lastErr = '';\n");
        sb.append("  var lastPollErr = '';\n");
        sb.append("  function readCmdFile() {\n");
        sb.append("    var File = Java.use('java.io.File');\n");
        sb.append("    var f = File.$new(__SX_DIR + '/cmd.json');\n");
        sb.append("    if (!f.exists()) return null;\n");
        sb.append("    var FileReader = Java.use('java.io.FileReader');\n");
        sb.append("    var BufferedReader = Java.use('java.io.BufferedReader');\n");
        sb.append("    var br = BufferedReader.$new(FileReader.$new(f));\n");
        sb.append("    try {\n");
        sb.append("      var sb = Java.use('java.lang.StringBuilder').$new();\n");
        sb.append("      var line;\n");
        sb.append("      while ((line = br.readLine()) !== null) sb.append.overload('java.lang.String').call(sb, String(line));\n");
        sb.append("      return String(sb.toString());\n");
        sb.append("    } finally { br.close(); }\n");
        sb.append("  }\n");
        sb.append("  function snapshotTables() {\n");
        sb.append("    var out = {};\n");
        sb.append("    var owners = Object.keys(__sx_tables);\n");
        sb.append("    for (var i = 0; i < owners.length; i++) {\n");
        sb.append("      var o = owners[i];\n");
        sb.append("      out[o] = Object.keys(__sx_tables[o]);\n");
        sb.append("    }\n");
        sb.append("    return out;\n");
        sb.append("  }\n");
        sb.append("  function countAllHandlers() {\n");
        sb.append("    var n = Object.keys(__sx_handlers).length;\n");
        sb.append("    var owners = Object.keys(__sx_tables);\n");
        sb.append("    for (var i = 0; i < owners.length; i++) {\n");
        sb.append("      n += Object.keys(__sx_tables[owners[i]]).length;\n");
        sb.append("    }\n");
        sb.append("    return n;\n");
        sb.append("  }\n");
        sb.append("  function writeAlive() {\n");
        sb.append("    __sxWriteText(__SX_DIR + '/alive.json', JSON.stringify({ ts: Date.now(), handlers: Object.keys(__sx_handlers), tables: snapshotTables() }));\n");
        sb.append("  }\n");
        sb.append("  function initInner() {\n");
        sb.append("      if (initialized) return;\n");
        sb.append("      var AT = Java.use('android.app.ActivityThread');\n");
        sb.append("      var app = AT.currentApplication();\n");
        sb.append("      if (app === null) return;\n");
        sb.append("      var ctx = app.getApplicationContext();\n");
        sb.append("      if (ctx === null) return;\n");
        sb.append("      var Intent = Java.use('android.content.Intent');\n");
        sb.append("      var IntentFilter = Java.use('android.content.IntentFilter');\n");
        sb.append("      var BroadcastReceiver = Java.use('android.content.BroadcastReceiver');\n");
        sb.append("      var BuildVersion = Java.use('android.os.Build$VERSION');\n");
        sb.append("      var Receiver = Java.registerClass({\n");
        sb.append("        name: 'com.lilinnan.shortcutx.frida.CmdReceiver',\n");
        sb.append("        superClass: BroadcastReceiver,\n");
        sb.append("        methods: {\n");
        sb.append("          onReceive: {\n");
        sb.append("            returnType: 'void',\n");
        sb.append("            argumentTypes: ['android.content.Context', 'android.content.Intent'],\n");
        sb.append("            implementation: function (c, intent) {\n");
        sb.append("              try {\n");
        sb.append("                if (String(intent.getStringExtra('token')) !== __SX_TOKEN) return;\n");
        sb.append("                var id = String(intent.getStringExtra('id'));\n");
        sb.append("                var method = String(intent.getStringExtra('method'));\n");
        sb.append("                var owner = String(intent.getStringExtra('owner') || '');\n");
        sb.append("                var argsJson = String(intent.getStringExtra('args') || '[]');\n");
        sb.append("                Java.perform(function () { __sxProcessCmd(id, method, argsJson, owner); });\n");
        sb.append("              } catch (e) { sxLog('cmd handler error: ' + e); }\n");
        sb.append("            }\n");
        sb.append("          }\n");
        sb.append("        }\n");
        sb.append("      });\n");
        sb.append("      var recv = Receiver.$new();\n");
        sb.append("      var filter = IntentFilter.$new('").append(ACTION_CMD).append("');\n");
        sb.append("      var sdk = BuildVersion.SDK_INT.value;\n");
        sb.append("      if (sdk >= 33) {\n");
        sb.append("        ctx.registerReceiver.overload('android.content.BroadcastReceiver', 'android.content.IntentFilter', 'int').call(ctx, recv, filter, 2);\n");
        sb.append("      } else {\n");
        sb.append("        ctx.registerReceiver.overload('android.content.BroadcastReceiver', 'android.content.IntentFilter', 'java.lang.String', 'android.os.Handler').call(ctx, recv, filter, null, null);\n");
        sb.append("      }\n");
        sb.append("      initialized = true;\n");
        sb.append("      sxLog('bridge ready for ' + __SX_PKG + ' (handlers=' + countAllHandlers() + ')');\n");
        sb.append("      var beat = function () {\n");
        sb.append("        Java.perform(function () {\n");
        sb.append("          try { writeAlive(); } catch (e) { sxLog('alive write error: ' + e); }\n");
        sb.append("          try { sxSendEvent('hello', JSON.stringify({ handlers: Object.keys(__sx_handlers), tables: snapshotTables() })); } catch (e) {}\n");
        sb.append("        });\n");
        sb.append("      };\n");
        sb.append("      beat();\n");
        sb.append("      setInterval(beat, 5000);\n");
        sb.append("  }\n");
        sb.append("  function init() {\n");
        sb.append("    Java.perform(function () {\n");
        sb.append("      try { initInner(); } catch (e) { var m = String(e && e.message ? e.message : e); if (m !== lastErr) { lastErr = m; sxLog('init error: ' + m + (e && e.stack ? ' | ' + e.stack : '')); } }\n");
        sb.append("    });\n");
        sb.append("  }\n");
        sb.append("  setInterval(function () {\n");
        sb.append("    if (!initialized) { try { init(); } catch (e) {} return; }\n");
        sb.append("    Java.perform(function () {\n");
        sb.append("      try {\n");
        sb.append("        var txt = readCmdFile();\n");
        sb.append("        if (txt) {\n");
        sb.append("          var req = JSON.parse(txt);\n");
        sb.append("          if (req && String(req.token) === __SX_TOKEN && req.id) {\n");
        sb.append("            __sxProcessCmd(String(req.id), String(req.method), String(req.argsJson || '[]'), String(req.owner || ''));\n");
        sb.append("          }\n");
        sb.append("        }\n");
        sb.append("      } catch (e2) { var m2 = String(e2 && e2.message ? e2.message : e2); if (m2 !== lastPollErr) { lastPollErr = m2; sxLog('poll error: ' + m2); } }\n");
        sb.append("    });\n");
        sb.append("  }, 70);\n");
        sb.append("})();\n");
        sb.append("\n// ==== 用户注入脚本 ====\n");
        sb.append(userJs == null ? "" : userJs);
        sb.append("\n} catch (e) {\n");
        sb.append("  __sxRawLog('inject script error: ' + e + (e && e.stack ? '\\n' + e.stack : ''));\n");
        sb.append("}\n");
        return sb.toString();
    }

    /** Native (Java-free) append-only logger writing to code_cache/shortcutx_frida/bridge.log. */
    private static void appendRawLogger(StringBuilder sb, String packageName) {
        sb.append("var __sxRawWrite = (function () {\n");
        sb.append("  var state = 0;\n");
        sb.append("  var openFn = null, writeFn = null, closeFn = null, logPath = null;\n");
        sb.append("  function resolve(name) {\n");
        sb.append("    try { if (typeof Module.findGlobalExportByName === 'function') { var p = Module.findGlobalExportByName(name); if (p) return p; } } catch (e) {}\n");
        sb.append("    try { if (typeof Module.findExportByName === 'function') { var p2 = Module.findExportByName(null, name); if (p2) return p2; } } catch (e) {}\n");
        sb.append("    try { return Module.getGlobalExportByName(name); } catch (e) {}\n");
        sb.append("    return null;\n");
        sb.append("  }\n");
        sb.append("  function init() {\n");
        sb.append("    if (state !== 0) return state === 1;\n");
        sb.append("    state = 2;\n");
        sb.append("    try {\n");
        sb.append("      logPath = ").append(jsString(payloadDir(packageName) + "/bridge.log")).append(";\n");
        sb.append("      var po = resolve('open'), pw = resolve('write'), pc = resolve('close');\n");
        sb.append("      if (po === null || pw === null || pc === null) return false;\n");
        sb.append("      openFn = new NativeFunction(po, 'int', ['pointer', 'int', 'int']);\n");
        sb.append("      writeFn = new NativeFunction(pw, 'int', ['int', 'pointer', 'size_t']);\n");
        sb.append("      closeFn = new NativeFunction(pc, 'int', ['int']);\n");
        sb.append("      state = 1;\n");
        sb.append("      return true;\n");
        sb.append("    } catch (e) { return false; }\n");
        sb.append("  }\n");
        sb.append("  return function (text) {\n");
        sb.append("    try {\n");
        sb.append("      if (!init()) return;\n");
        sb.append("      var str = String(text) + '\\n';\n");
        sb.append("      var p = Memory.allocUtf8String(str);\n");
        sb.append("      var len = 0;\n");
        sb.append("      for (var i = 0; i < str.length; i++) {\n");
        sb.append("        var c = str.charCodeAt(i);\n");
        sb.append("        if (c < 0x80) len += 1;\n");
        sb.append("        else if (c < 0x800) len += 2;\n");
        sb.append("        else if (c >= 0xD800 && c <= 0xDBFF) { len += 4; i++; }\n");
        sb.append("        else len += 3;\n");
        sb.append("      }\n");
        sb.append("      var fd = openFn(Memory.allocUtf8String(logPath), 0x441, 0x1A0);\n");
        sb.append("      if (fd >= 0) { writeFn(fd, p, len); closeFn(fd); }\n");
        sb.append("    } catch (e) {}\n");
        sb.append("  };\n");
        sb.append("})();\n");
        sb.append("function __sxRawLog(msg) { __sxRawWrite(msg); }\n");
    }

    /** Gadget configuration: run the embedded script payload next to the library. */
    public static String buildGadgetConfigJson(String libBaseName) {
        return "{\n"
                + "  \"interaction\": {\n"
                + "    \"type\": \"script\",\n"
                + "    \"path\": \"" + libBaseName + ".script.so\"\n"
                + "  }\n"
                + "}\n";
    }

    private static String jsString(String value) {
        if (value == null) return "\"\"";
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
