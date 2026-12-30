package com.lilinnan.shortcutx.frida;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class FridaProtocolAndBuilderTest {

    @Test
    public void parseTarget_supportsMainProcessChildProcessAndUserId() {
        FridaProtocol.Target t1 = FridaProtocol.parseTarget("com.example.app");
        assertNotNull(t1);
        assertEquals("com.example.app", t1.pkg);
        assertEquals("com.example.app", t1.processName);
        assertFalse(t1.explicitProcess);
        assertEquals(-1, t1.userId);

        FridaProtocol.Target t2 = FridaProtocol.parseTarget("com.example.app:tools");
        assertNotNull(t2);
        assertEquals("com.example.app", t2.pkg);
        assertEquals("com.example.app:tools", t2.processName);
        assertTrue(t2.explicitProcess);
        assertEquals(-1, t2.userId);

        FridaProtocol.Target t3 = FridaProtocol.parseTarget("com.example.app@999");
        assertNotNull(t3);
        assertEquals("com.example.app", t3.pkg);
        assertEquals("com.example.app", t3.processName);
        assertFalse(t3.explicitProcess);
        assertEquals(999, t3.userId);

        FridaProtocol.Target t4 = FridaProtocol.parseTarget("com.example.app:tools@999");
        assertNotNull(t4);
        assertEquals("com.example.app", t4.pkg);
        assertEquals("com.example.app:tools", t4.processName);
        assertTrue(t4.explicitProcess);
        assertEquals(999, t4.userId);

        assertNull(FridaProtocol.parseTarget(""));
        assertNull(FridaProtocol.parseTarget("com.example.app@"));
        assertNull(FridaProtocol.parseTarget("com.example.app@abc"));
        assertNull(FridaProtocol.parseTarget("com.example.app@-1"));
    }

    @Test
    public void isTrustedModuleApk_enforcesStrictShortcutXPath() {
        assertTrue(FridaProtocol.isTrustedModuleApk(
                "/data/app/~~abc==/com.lilinnan.shortcutx-xyz==/base.apk"));
        assertTrue(FridaProtocol.isTrustedModuleApk(
                "/data/app/com.lilinnan.shortcutx/base.apk"));
        assertFalse(FridaProtocol.isTrustedModuleApk(
                "/data/app/~~abc==/com.lilinnan.shortcutx.evil-xyz==/base.apk"));
        assertFalse(FridaProtocol.isTrustedModuleApk(
                "/data/app/~~abc==/com.lilinnan.shortcutx-xyz==/../other.apk"));
        assertFalse(FridaProtocol.isTrustedModuleApk(
                "/sdcard/com.lilinnan.shortcutx-1/base.apk"));
    }

    @Test
    public void buildStaticRuntime_containsZeroSecretsAndHandlesSpecialRegexChars() throws Exception {
        String tpl = "/*__SX_JAVA_BRIDGE__*/\n(function(c){return c;})(/*__SX_CONFIG__*/);";
        String jb = "var $1 = '\\\\backslashes';";
        String out = FridaScriptBuilder.buildStaticRuntime(
                "com.demo.app", "com.demo.app:tools",
                "/data/user/0/com.demo.app/files/shortcutx/proc_tools",
                "/data/user/0/com.demo.app/files/shortcutx/proc_tools/s.sock",
                tpl, jb);
        assertTrue(out.contains("var $1 = '\\\\backslashes';"));
        assertFalse(out.contains("/*__SX_CONFIG__*/"));
        assertFalse(out.contains("/*__SX_JAVA_BRIDGE__*/"));
        assertFalse(out.contains("\"token\""));
        assertFalse(out.contains("ownerToken"));
        assertFalse(out.contains("outboxDir"));
        assertFalse(out.contains("cbInboxDir"));
    }

    @Test
    public void parseHeaderDirectives_andMatchesProcess() {
        String code = "// header\n// @early\n// @process :tools, com.demo.app:push\nvar x = 1;\n// @process *\n";
        FridaStore.HeaderDirectives d = FridaStore.parseHeaderDirectives(code);
        assertTrue(d.early);
        assertEquals(Arrays.asList(":tools", "com.demo.app:push"), d.processes);

        assertFalse(FridaStore.matchesProcess("com.demo.app", "com.demo.app", d.processes));
        assertTrue(FridaStore.matchesProcess("com.demo.app", "com.demo.app:tools", d.processes));
        assertTrue(FridaStore.matchesProcess("com.demo.app", "com.demo.app:push", d.processes));
        assertTrue(FridaStore.matchesProcess("com.demo.app", "com.demo.app", Collections.emptyList()));
        assertTrue(FridaStore.matchesProcess("com.demo.app", "com.demo.app:any", Collections.singletonList("*")));
    }

    @Test
    public void rootShell_doesNotMisclassifyArbitraryOutputAsSuFailure() {
        assertTrue(FridaRootShell.isSuInvocationFailure(127, ""));
        assertTrue(FridaRootShell.isSuInvocationFailure(126, ""));
        assertTrue(FridaRootShell.isSuInvocationFailure(1, "Permission denied"));
        assertTrue(FridaRootShell.isSuInvocationFailure(1, "su: Permission denied"));
        assertFalse(FridaRootShell.isSuInvocationFailure(0, "Permission denied inside json"));
        assertFalse(FridaRootShell.isSuInvocationFailure(1, "cat: /foo: Permission denied"));
    }

    @Test
    public void normalizeReloadResponse_collapsesPartialFailuresToOkFalse() throws Exception {
        String failed = "{\"id\":\"1\",\"ok\":true,\"result\":{\"reloaded\":1,\"results\":[{\"ok\":false,\"owner\":\"s1\",\"error\":\"SyntaxError\"}]}}";
        JSONObject norm = new JSONObject(FridaRpcClient.normalizeReloadResponse(failed));
        assertFalse(norm.getBoolean("ok"));
        assertTrue(norm.getString("error").contains("SyntaxError"));

        String passed = "{\"id\":\"2\",\"ok\":true,\"result\":{\"reloaded\":1,\"results\":[{\"ok\":true,\"owner\":\"s1\"}]}}";
        JSONObject normOk = new JSONObject(FridaRpcClient.normalizeReloadResponse(passed));
        assertTrue(normOk.getBoolean("ok"));
    }
}
