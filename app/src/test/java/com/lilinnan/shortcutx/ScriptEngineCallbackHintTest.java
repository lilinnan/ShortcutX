package com.lilinnan.shortcutx;

import org.junit.Test;

import static org.junit.Assert.*;

public class ScriptEngineCallbackHintTest {

    @Test
    public void stripJsComments_preservesStringsAndRegexLiterals() {
        String code = ""
                + "var url = \"https://example.com/*not_comment*/\";\n"
                + "var re = /\\/\\*.*?\\*\\//g;\n"
                + "function f() { return\"a\"/2; }\n"
                + "// api.frida.on(\"commentedOut\", function(){});\n"
                + "/* api.frida.on(\"blockCommented\", function(){}); */\n"
                + "api.frida.on(\"realAction\", function() {});\n";

        ScriptEngine.CallbackHint hint = ScriptEngine.detectCallbackHint(code);
        assertTrue(hint.hasAnyHandler);
        assertTrue(hint.accepts("realAction"));
        assertFalse(hint.accepts("commentedOut"));
        assertFalse(hint.accepts("blockCommented"));
        assertFalse(hint.accepts("other"));
    }

    @Test
    public void detectCallbackHint_recognizesOnFridaExpressions() {
        assertTrue(ScriptEngine.detectCallbackHint("function onFrida(ctx) {}").accepts("anything"));
        assertTrue(ScriptEngine.detectCallbackHint("var onFrida = function(ctx) {};").accepts("anything"));
        assertTrue(ScriptEngine.detectCallbackHint("const onFrida = (ctx) => {};").accepts("anything"));
        assertTrue(ScriptEngine.detectCallbackHint("this.onFrida = fn;").accepts("anything"));
        assertFalse(ScriptEngine.detectCallbackHint("function main(ctx) { api.log('hi'); }").hasAnyHandler);
    }
}
