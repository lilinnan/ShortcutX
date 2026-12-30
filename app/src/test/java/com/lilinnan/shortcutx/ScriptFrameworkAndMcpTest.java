package com.lilinnan.shortcutx;

import com.lilinnan.shortcutx.api.AiApi;
import com.lilinnan.shortcutx.api.ApiDocRegistry;
import com.lilinnan.shortcutx.api.AppApi;
import com.lilinnan.shortcutx.api.ClipboardApi;
import com.lilinnan.shortcutx.api.DeviceApi;
import com.lilinnan.shortcutx.api.FridaApi;
import com.lilinnan.shortcutx.api.FsApi;
import com.lilinnan.shortcutx.api.MediaApi;
import com.lilinnan.shortcutx.api.NetApi;
import com.lilinnan.shortcutx.api.ScreenApi;
import com.lilinnan.shortcutx.api.ShellApi;
import com.lilinnan.shortcutx.api.StoreApi;
import com.lilinnan.shortcutx.api.UtilApi;
import com.lilinnan.shortcutx.core.RootShell;
import com.lilinnan.shortcutx.core.ScriptExecution;
import com.lilinnan.shortcutx.data.ScriptItem;
import com.lilinnan.shortcutx.data.ScriptStore;
import com.lilinnan.shortcutx.dialog.DialogApi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * Unit tests for ShortcutX script framework:
 * - Header metadata parsing (@module, @keepAlive / @unfreeze / @noRestrict)
 * - CommonJS module system (require, caching, circular deps, standalone @module block)
 * - Cooperative script stop & onStop cleanup hook
 * - MCP JSON-RPC 2.0 protocol dispatcher
 * - ApiDocRegistry reflection parity against real Java API classes
 * - RootShell POSIX quoting
 */
public class ScriptFrameworkAndMcpTest {

    // =========================================================================
    // 1. Header Metadata Parsing
    // =========================================================================

    @Test
    public void parseFullHeaderMeta_parsesModuleAndKeepAliveAnnotations() {
        String code = ""
                + "// @name 记账辅助模块\n"
                + "// @description 公共解析工具\n"
                + "// @module\n"
                + "// @keepAlive com.mutangtech.qianji, com.eg.android.AlipayGphone\n"
                + "// @unfreeze com.tencent.mm invalid_pkg_without_dot\n"
                + "// @noRestrict com.mutangtech.qianji\n"
                + "exports.add = function(a, b) { return a + b; };\n";

        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(code, "fallback");
        assertEquals("记账辅助模块", hm.name);
        assertEquals("公共解析工具", hm.description);
        assertTrue(hm.isModule);
        assertFalse(hm.allowReentrant);
        assertEquals(
                Arrays.asList("com.mutangtech.qianji", "com.eg.android.AlipayGphone", "com.tencent.mm"),
                hm.keepAlivePackages
        );

        // ScriptItem constructor automatically derives metadata from code
        ScriptItem item = new ScriptItem("mod_test", hm.name, hm.description, code, false);
        assertTrue(item.isModule);
        assertFalse(item.allowReentrant);
        assertEquals(3, item.keepAlivePackages.size());
    }

    @Test
    public void parseFullHeaderMeta_andReentrantExecutionBehavior() throws Exception {
        String reentrantCode = ""
                + "// @name 并发下载\n"
                + "// @reentrant\n"
                + "function main() { api.sleep(160); api.log('done'); }\n";
        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(reentrantCode, "fallback");
        assertTrue(hm.allowReentrant);
        assertTrue(new ScriptItem("re_1", hm.name, "", reentrantCode, false).allowReentrant);
        assertTrue(ScriptStore.parseFullHeaderMeta("// @concurrent true\nfunction main(){}", "").allowReentrant);
        assertFalse(ScriptStore.parseFullHeaderMeta("// @reentrant false\nfunction main(){}", "").allowReentrant);

        // 1) Non-reentrant script rejects second concurrent invocation with same scriptId
        String singleCode = "// @name 单实例\nfunction main() { api.sleep(200); }\n";
        AtomicReference<ScriptEngine.RunResult> s1 = new AtomicReference<>();
        AtomicReference<ScriptEngine.RunResult> s2 = new AtomicReference<>();
        CountDownLatch sDone = new CountDownLatch(2);
        new Thread(() -> { s1.set(ScriptEngine.executeForTest("test_single_id", singleCode, null, null)); sDone.countDown(); }).start();
        Thread.sleep(50);
        new Thread(() -> { s2.set(ScriptEngine.executeForTest("test_single_id", singleCode, null, null)); sDone.countDown(); }).start();
        assertTrue(sDone.await(3, TimeUnit.SECONDS));
        assertTrue("First single-instance run should succeed", s1.get().ok);
        assertFalse("Second concurrent single-instance run should be rejected", s2.get().ok);
        assertTrue(s2.get().error.contains("正在运行"));

        // 2) @reentrant script allows both concurrent invocations with same scriptId
        AtomicReference<ScriptEngine.RunResult> r1 = new AtomicReference<>();
        AtomicReference<ScriptEngine.RunResult> r2 = new AtomicReference<>();
        CountDownLatch rDone = new CountDownLatch(2);
        new Thread(() -> { r1.set(ScriptEngine.executeForTest("test_reentrant_id", reentrantCode, null, null)); rDone.countDown(); }).start();
        Thread.sleep(40);
        new Thread(() -> { r2.set(ScriptEngine.executeForTest("test_reentrant_id", reentrantCode, null, null)); rDone.countDown(); }).start();
        assertTrue(rDone.await(3, TimeUnit.SECONDS));
        assertTrue("First @reentrant run should succeed: " + r1.get().error, r1.get().ok);
        assertTrue("Second concurrent @reentrant run should also succeed: " + r2.get().error, r2.get().ok);
    }

    @Test
    public void parseFullHeaderMeta_nonModuleNormalScript() {
        String code = "// @name 普通脚本\n// @desc 描述\nfunction main() {}\n";
        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(code, "fallback");
        assertEquals("普通脚本", hm.name);
        assertEquals("描述", hm.description);
        assertFalse(hm.isModule);
        assertTrue(hm.keepAlivePackages.isEmpty());
    }

    // =========================================================================
    // 2. Module System (require / exports / module.exports / @module guard)
    // =========================================================================

    @Test
    public void scriptEngine_refusesStandaloneModuleExecution() {
        String modCode = "// @name 工具库\n// @module\nexports.ping = function() { return 'pong'; };\n";
        ScriptEngine.RunResult res = ScriptEngine.executeForTest(modCode, null, null);
        assertFalse(res.ok);
        assertNotNull(res.error);
        assertTrue("Expected module error, got: " + res.error, res.error.contains("模块"));
    }

    @Test
    public void scriptEngine_requireLoadsCachesAndSupportsCircularModules() {
        Map<String, ScriptItem> modules = new HashMap<>();
        ScriptItem mathMod = new ScriptItem(
                "mod_math", "数学工具", "math",
                "// @name 数学工具\n// @module\n"
                        + "api.log('math_init');\n"
                        + "exports.add = function(a, b) { return a + b; };\n",
                false
        );
        ScriptItem circA = new ScriptItem(
                "mod_a", "circA", "",
                "// @name circA\n// @module\n"
                        + "exports.name = 'A';\n"
                        + "var b = require('mod_b');\n"
                        + "exports.fromB = b.name;\n",
                false
        );
        ScriptItem circB = new ScriptItem(
                "mod_b", "circB", "",
                "// @name circB\n// @module\n"
                        + "exports.name = 'B';\n"
                        + "var a = require('mod_a');\n"
                        + "exports.fromA = a.name;\n",
                false
        );
        modules.put("mod_math", mathMod);
        modules.put("mod_a", circA);
        modules.put("mod_b", circB);

        ScriptEngine.ModuleResolver resolver = modules::get;

        String mainCode = ""
                + "function main() {\n"
                + "  var m1 = require('mod_math');\n"
                + "  var m2 = require('mod_math');\n"
                + "  var a = require('mod_a');\n"
                + "  api.log('sum=' + m1.add(2, 3));\n"
                + "  api.log('same=' + (m1 === m2));\n"
                + "  api.log('circ=' + a.name + ':' + a.fromB + ':' + require('mod_b').fromA);\n"
                + "}\n";

        ScriptEngine.RunResult res = ScriptEngine.executeForTest(mainCode, resolver, null);
        assertTrue("Expected success, got error: " + res.error, res.ok);
        List<String> lines = Arrays.asList(res.output.split("\n"));
        assertEquals(Arrays.asList("math_init", "sum=5", "same=true", "circ=A:B:A"), lines);

        // Name-based lookup must fail when only IDs are registered
        ScriptEngine.RunResult byName = ScriptEngine.executeForTest(
                "function main() { require('数学工具'); }", resolver, null);
        assertFalse(byName.ok);
        assertTrue(byName.error.contains("未找到模块 ID"));
    }

    @Test
    public void scriptEngine_requireMissingModuleFailsCleanly() {
        String code = "function main() { require('does_not_exist'); }\n";
        ScriptEngine.RunResult res = ScriptEngine.executeForTest(code, ref -> null, null);
        assertFalse(res.ok);
        assertTrue(res.error.contains("未找到模块"));
    }

    // =========================================================================
    // 3. Cooperative Stop & onStop Cleanup Hook
    // =========================================================================

    @Test
    public void scriptEngine_stopInterruptsInfiniteLoopAndRunsOnStopCleanup() throws Exception {
        String code = ""
                + "api.onStop(function(ctx) {\n"
                + "  api.log('cb_cleanup:' + ctx.triggerAction + ':' + api.isStopped());\n"
                + "});\n"
                + "function onStop(ctx) {\n"
                + "  api.log('fn_cleanup:' + ctx.triggerAction);\n"
                + "}\n"
                + "function main() {\n"
                + "  api.log('started');\n"
                + "  var i = 0;\n"
                + "  while (true) { i++; }\n"
                + "}\n";

        final ScriptExecution[] holder = new ScriptExecution[1];
        final AtomicReference<ScriptEngine.RunResult> resultRef = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);

        Thread worker = new Thread(() -> {
            resultRef.set(ScriptEngine.executeForTest(code, null, holder));
            done.countDown();
        }, "test-stop-worker");
        worker.start();

        long deadline = System.currentTimeMillis() + 2000;
        while (holder[0] == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertNotNull("ScriptExecution handle should be populated", holder[0]);
        Thread.sleep(80);
        holder[0].requestStop();

        assertTrue("Worker should stop promptly", done.await(4, TimeUnit.SECONDS));
        ScriptEngine.RunResult res = resultRef.get();
        assertNotNull(res);
        assertFalse("Stopped script should report ok=false", res.ok);
        assertTrue("Stopped script should set stopped=true", res.stopped);
        assertTrue("Output should contain started: " + res.output, res.output.contains("started"));
        assertTrue("Output should run api.onStop callback: " + res.output,
                res.output.contains("cb_cleanup:test:true"));
        assertTrue("Output should run function onStop: " + res.output,
                res.output.contains("fn_cleanup:test"));
    }

    // =========================================================================
    // 4. MCP JSON-RPC 2.0 Protocol Dispatcher
    // =========================================================================

    @Test
    public void mcpServer_initializeToolsListDocsAndResourcesWork() throws Exception {
        // 1. initialize
        JSONObject initReq = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "initialize")
                .put("params", new JSONObject().put("protocolVersion", "2025-03-26"));
        McpServer.DispatchResult initRes = McpServer.dispatchJsonRpc(null, initReq);
        assertNotNull(initRes.response);
        assertNotNull(initRes.sessionId);
        JSONObject initResult = initRes.response.getJSONObject("result");
        assertEquals("2025-03-26", initResult.getString("protocolVersion"));
        assertEquals("shortcutx", initResult.getJSONObject("serverInfo").getString("name"));

        // 2. notifications/initialized -> 202 empty
        JSONObject notifReq = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "notifications/initialized");
        McpServer.DispatchResult notifRes = McpServer.dispatchJsonRpc(null, notifReq);
        assertNull(notifRes.response);

        // 3. tools/list
        JSONObject listToolsReq = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "tools/list");
        McpServer.DispatchResult listToolsRes = McpServer.dispatchJsonRpc(null, listToolsReq);
        JSONArray tools = listToolsRes.response.getJSONObject("result").getJSONArray("tools");
        Set<String> toolNames = new HashSet<>();
        for (int i = 0; i < tools.length(); i++) {
            toolNames.add(tools.getJSONObject(i).getString("name"));
        }
        assertTrue(toolNames.contains("list_scripts"));
        assertTrue(toolNames.contains("save_script"));
        assertTrue(toolNames.contains("run_script"));
        assertTrue(toolNames.contains("stop_script"));
        assertTrue(toolNames.contains("list_running_scripts"));
        assertTrue(toolNames.contains("get_api_docs"));
        assertTrue(toolNames.contains("frida_call"));

        // 4. tools/call -> get_api_docs(module="net")
        JSONObject docsCall = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 3)
                .put("method", "tools/call")
                .put("params", new JSONObject()
                        .put("name", "get_api_docs")
                        .put("arguments", new JSONObject().put("module", "net")));
        McpServer.DispatchResult docsRes = McpServer.dispatchJsonRpc(null, docsCall);
        String docsText = docsRes.response.getJSONObject("result")
                .getJSONArray("content").getJSONObject(0).getString("text");
        assertTrue(docsText.contains("api.net.download"));
        assertTrue(docsText.contains("api.net.systemDownload"));

        // 5. tools/call -> list_running_scripts
        JSONObject runningCall = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 4)
                .put("method", "tools/call")
                .put("params", new JSONObject().put("name", "list_running_scripts"));
        McpServer.DispatchResult runningRes = McpServer.dispatchJsonRpc(null, runningCall);
        String runningText = runningRes.response.getJSONObject("result")
                .getJSONArray("content").getJSONObject(0).getString("text");
        JSONObject runningJson = new JSONObject(runningText);
        assertTrue(runningJson.has("count"));
        assertTrue(runningJson.has("running"));

        // 6. resources/read -> shortcutx://docs/api
        JSONObject resRead = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 5)
                .put("method", "resources/read")
                .put("params", new JSONObject().put("uri", "shortcutx://docs/api"));
        McpServer.DispatchResult resReadOut = McpServer.dispatchJsonRpc(null, resRead);
        String md = resReadOut.response.getJSONObject("result")
                .getJSONArray("contents").getJSONObject(0).getString("text");
        assertTrue(md.contains("ShortcutX"));
        assertTrue(md.contains("@keepAlive"));
        assertTrue(md.contains("@module"));

        // 7. Unknown method -> -32601
        JSONObject unknownReq = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 6)
                .put("method", "nonexistent/method");
        McpServer.DispatchResult unknownRes = McpServer.dispatchJsonRpc(null, unknownReq);
        assertEquals(-32601, unknownRes.response.getJSONObject("error").getInt("code"));
    }

    // =========================================================================
    // 5. ApiDocRegistry Reflection Parity (JDK Docs Match Real Java Methods)
    // =========================================================================

    @Test
    public void apiDocRegistry_everyDocumentedMethodExistsOnRealApiClass() {
        Map<String, Class<?>> classMap = new HashMap<>();
        classMap.put("root", ScriptApi.class);
        classMap.put("net", NetApi.class);
        classMap.put("ui", DialogApi.class);
        classMap.put("app", AppApi.class);
        classMap.put("device", DeviceApi.class);
        classMap.put("media", MediaApi.class);
        classMap.put("screen", ScreenApi.class);
        classMap.put("clipboard", ClipboardApi.class);
        classMap.put("fs", FsApi.class);
        classMap.put("store", StoreApi.class);
        classMap.put("shell", ShellApi.class);
        classMap.put("ai", AiApi.class);
        classMap.put("util", UtilApi.class);
        classMap.put("frida", FridaApi.class);

        List<ApiDocRegistry.ModuleDoc> modules = ApiDocRegistry.allModules();
        assertEquals("Expected all 14 API modules documented", classMap.size(), modules.size());

        for (ApiDocRegistry.ModuleDoc mod : modules) {
            Class<?> clazz = classMap.get(mod.id);
            assertNotNull("Unknown documented module: " + mod.id, clazz);

            Set<String> realPublicMethods = new HashSet<>();
            for (Method m : clazz.getMethods()) {
                realPublicMethods.add(m.getName());
            }
            for (ApiDocRegistry.MethodDoc md : mod.methods) {
                assertTrue(
                        "Documented method " + md.fullName() + " does not exist on " + clazz.getSimpleName(),
                        realPublicMethods.contains(md.name)
                );
            }
        }
    }

    // =========================================================================
    // 6. RootShell POSIX Quoting
    // =========================================================================

    @Test
    public void rootShell_quoteEscapesMetacharactersSafely() {
        assertEquals("''", RootShell.quote(null));
        assertEquals("''", RootShell.quote(""));
        assertEquals("'hello world'", RootShell.quote("hello world"));
        assertEquals("'a'\\''b'", RootShell.quote("a'b"));
        assertEquals("'$(rm -rf /); echo hi'", RootShell.quote("$(rm -rf /); echo hi"));
    }

    // =========================================================================
    // 7. DialogSession Lifecycle, Dynamic Options & Screenshot Exclusion API
    // =========================================================================

    @Test
    public void dialogSession_updatesOptionsAndExcludeFromScreenshotAndCloseReason() throws Exception {
        com.lilinnan.shortcutx.dialog.DialogSpec.WindowSpec spec =
                com.lilinnan.shortcutx.dialog.DialogSpec.WindowSpec.fromJson(
                        new JSONObject().put("title", "Loading").put("cancelable", false).put("excludeFromScreenshot", true));
        com.lilinnan.shortcutx.dialog.DialogSession session =
                new com.lilinnan.shortcutx.dialog.DialogSession("dlg_test_1", "run_test_1", spec, null);

        assertTrue(session.isOpen());
        assertFalse(session.isClosed());
        assertTrue(session.isExcludeFromScreenshot());
        assertFalse(spec.cancelOnTouchOutside);
        assertFalse(spec.cancelOnBack);
        assertEquals("", session.getCloseReason());

        // Dynamic toggle of excludeFromScreenshot & window options updates spec immediately
        session.setExcludeFromScreenshot(false);
        assertFalse(session.isExcludeFromScreenshot());
        session.setOptions(new JSONObject()
                .put("cancelable", true)
                .put("dim", 0.35)
                .put("excludeFromScreenshot", true));
        assertTrue(spec.cancelOnTouchOutside);
        assertTrue(spec.cancelOnBack);
        assertEquals(0.35f, spec.dim, 0.001f);
        assertTrue(session.isExcludeFromScreenshot());

        // Closing unblocks waitEventRaw() and records closeReason
        session.emitEvent(new JSONObject().put("type", "click").put("id", "btn1"));
        session.emitEvent(new JSONObject().put("type", "click").put("id", "btn2"));
        session.clearEvents();
        assertNull("clearEvents should drain queued events immediately", session.pollEvent());

        session.markClosed(com.lilinnan.shortcutx.dialog.DialogSession.CLOSE_REASON_USER);
        assertFalse(session.isOpen());
        assertTrue(session.isClosed());
        assertEquals("user", session.getCloseReason());
        assertNull(session.waitEventRaw(500));
        assertNull(session.pollEvent());
    }

    @Test
    public void scriptExecution_stopGateBlocksOutsideCleanupAndReopensInCleanup() {
        ScriptExecution exec = new ScriptExecution("tok_gate", "s_gate", "GateTest", false);
        assertFalse(exec.isStopped());
        assertFalse(exec.shouldAbortInstructions());

        exec.requestStop();
        assertTrue(exec.isStopped());
        assertTrue(exec.shouldAbortInstructions());

        exec.beginCleanupPhase();
        assertTrue(exec.isStopped());
        assertFalse("Cleanup window should allow onStop log/toast/cleanup calls", exec.shouldAbortInstructions());

        exec.forceAbortCleanup();
        assertTrue(exec.shouldAbortInstructions());
    }

    @Test
    public void utilApi_formattingAndCryptoPrimitivesRoundTrip() throws Exception {
        UtilApi util = new UtilApi();
        assertEquals("512 B", util.formatBytes(512));
        assertEquals("1.5 KB", util.formatBytes(1536));
        assertEquals("2.5 MB", util.formatBytes((long) (2.5 * 1024 * 1024)));
        assertEquals("1.50 GB", util.formatBytes((long) (1.5 * 1024 * 1024 * 1024)));
        assertEquals("10.0 MB/s", util.formatSpeed(10L * 1024 * 1024));

        String keyB64 = util.sha256Base64("secret-key-material");
        assertEquals(32, java.util.Base64.getDecoder().decode(keyB64).length);

        String iv12 = util.randomBytesBase64(12);
        assertEquals(12, java.util.Base64.getDecoder().decode(iv12).length);
        String gcmCipher = util.aesGcmEncrypt("hello ShortcutX 世界", keyB64, iv12);
        assertNotNull(gcmCipher);
        assertTrue(gcmCipher.length() > 16);

        // Encrypt with AES/CBC/PKCS5Padding and decrypt via util.aesCbcDecrypt
        byte[] keyBytes = java.util.Base64.getDecoder().decode(keyB64);
        byte[] iv16 = new byte[16];
        new java.security.SecureRandom().nextBytes(iv16);
        javax.crypto.Cipher cbc = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        cbc.init(javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                new javax.crypto.spec.IvParameterSpec(iv16));
        String cbcCipherB64 = java.util.Base64.getEncoder().encodeToString(
                cbc.doFinal("{\"title\":\"测试视频\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String decrypted = util.aesCbcDecrypt(cbcCipherB64, keyB64, java.util.Base64.getEncoder().encodeToString(iv16));
        assertEquals("{\"title\":\"测试视频\"}", decrypted);
    }
}
