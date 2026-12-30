package com.lilinnan.shortcutx.ui;

import android.os.Bundle;

import androidx.annotation.NonNull;

import com.lilinnan.shortcutx.api.ApiDocRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.rosemoe.sora.lang.EmptyLanguage;
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager;
import io.github.rosemoe.sora.lang.analysis.SimpleAnalyzeManager;
import io.github.rosemoe.sora.lang.completion.CompletionItem;
import io.github.rosemoe.sora.lang.completion.CompletionItemKind;
import io.github.rosemoe.sora.lang.completion.CompletionPublisher;
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem;
import io.github.rosemoe.sora.lang.styling.CodeBlock;
import io.github.rosemoe.sora.lang.styling.MappedSpans;
import io.github.rosemoe.sora.lang.styling.Styles;
import io.github.rosemoe.sora.lang.styling.TextStyle;
import io.github.rosemoe.sora.text.CharPosition;
import io.github.rosemoe.sora.text.ContentReference;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;

/**
 * Custom JavaScript language definition for Sora Editor with syntax highlighting and autocomplete
 * driven directly by {@link ApiDocRegistry} (single source of truth).
 */
public class JsEditorLanguage extends EmptyLanguage {

    private static final String[][] EXTRA_ENTRIES = {
            // Frida target-process sx.* helpers
            {"sx.", "sx.", "【Frida】目标 App 进程内按脚本隔离的双向桥接命名空间"},
            {"sx.export", "sx.export(\"name\", function () {\n    \n})", "注册正向导出函数（支持同步返回值或 Promise）"},
            {"sx.onUnload", "sx.onUnload(function () {\n    \n})", "注册热重载/卸载清理钩子"},
            {"sx.emit", "sx.emit(\"eventName\", {})", "向所属 ShortcutX 脚本发送单向异步事件"},
            {"sx.call", "sx.call(\"actionName\", [], 15000).then(function (res) {\n    \n})", "异步反向调用宿主脚本"},
            {"sx.callSync", "sx.callSync(\"actionName\", [], 8000)", "同步反向调用宿主脚本"},
            {"sx.store.get", "sx.store.get(\"key\", null)", "读取目标 App 内隔离持久化键值"},
            {"sx.store.set", "sx.store.set(\"key\", value)", "写入目标 App 内隔离持久化键值"},
            {"sx.notify", "sx.notify(\"\")", "在 ShortcutX 弹出 Toast 并写日志"},
            {"sx.log", "sx.log(\"\")", "写入目标 App bridge.log"},
            // Entry functions, globals & header annotations
            {"function main", "function main(ctx) {\n    \n}", "脚本主入口函数（必填）"},
            {"function settings", "function settings(ctx) {\n    \n}", "可选脚本设置入口函数"},
            {"function onFrida", "function onFrida(ctx) {\n    \n}", "可选 Frida 反向回调兜底入口"},
            {"@name", "@name ", "脚本或模块显示名称（顶部注释）"},
            {"@description", "@description ", "脚本简介（顶部注释）"},
            {"@module", "@module", "声明为模块脚本（不可单独运行，供 require 导入）"},
            {"@keepAlive", "@keepAlive ", "声明运行期间框架自动保活/解冻的包名列表"},
            {"triggerAction", "ctx.triggerAction", "触发快捷键 action（分享触发为 'share'）"},
            {"functionId", "ctx.functionId", "当前脚本 ID"},
            {"isScreenLocked", "ctx.isScreenLocked", "触发时是否锁屏"},
            {"foregroundApp", "ctx.foregroundApp", "触发时前台应用"},
            {"sharedText", "ctx.sharedText", "系统分享文本"},
            {"sharedFiles", "ctx.sharedFiles", "系统分享文件路径数组"},
            {"sharedMime", "ctx.sharedMime", "系统分享 MIME"},
            // JS keywords
            {"var", "var ", "JS 变量声明"},
            {"let", "let ", "JS 块级变量声明"},
            {"const", "const ", "JS 常量声明"},
            {"function", "function name() {\n    \n}", "函数定义"},
            {"if", "if () {\n    \n}", "条件分支"},
            {"else", "else {\n    \n}", "否则分支"},
            {"for", "for (var i = 0; i < len; i++) {\n    \n}", "循环"},
            {"try", "try {\n    \n} catch (e) {\n    api.log(e);\n}", "异常捕获"},
            {"return", "return ", "返回值"},
            {"true", "true", "布尔值"},
            {"false", "false", "布尔值"},
            {"null", "null", "空值"}
    };

    private static volatile List<String[]> sAllCompletions;

    private static List<String[]> getAllCompletions() {
        List<String[]> cached = sAllCompletions;
        if (cached != null) return cached;
        List<String[]> merged = new ArrayList<>(ApiDocRegistry.buildEditorCompletions());
        for (String[] row : EXTRA_ENTRIES) merged.add(row);
        sAllCompletions = merged;
        return merged;
    }

    private static final Pattern PATTERN_TOKEN = Pattern.compile(
            "(//[^\\n]*)|" +
            "(\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*')|" +
            "(\\b\\d+(?:\\.\\d+)?\\b)|" +
            "(\\b(?:var|let|const|function|return|if|else|for|while|do|switch|case|break|continue|try|catch|finally|throw|new|typeof|true|false|null|undefined)\\b)|" +
            "(\\b(?:api|ctx|require|module|exports|triggerAction|functionId|isScreenLocked|foregroundApp)\\b)"
    );

    private final SimpleAnalyzeManager<Void> mAnalyzeManager = new SimpleAnalyzeManager<Void>() {
        @Override
        protected Styles analyze(StringBuilder text, Delegate<Void> delegate) {
            Styles styles = new Styles();
            String source = text.toString();
            String[] lines = source.split("\\n", -1);
            MappedSpans.Builder spans = new MappedSpans.Builder(lines.length);

            for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
                if (delegate.isCancelled()) {
                    return styles;
                }
                String line = lines[lineIdx];
                Matcher m = PATTERN_TOKEN.matcher(line);
                int lastEnd = 0;
                while (m.find()) {
                    if (m.start() > lastEnd) {
                        spans.addIfNeeded(lineIdx, lastEnd, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL));
                    }
                    int color;
                    if (m.group(1) != null) {
                        color = EditorColorScheme.COMMENT;
                    } else if (m.group(2) != null || m.group(3) != null) {
                        color = EditorColorScheme.LITERAL;
                    } else if (m.group(4) != null) {
                        color = EditorColorScheme.KEYWORD;
                    } else {
                        color = EditorColorScheme.FUNCTION_NAME;
                    }
                    spans.addIfNeeded(lineIdx, m.start(), TextStyle.makeStyle(color));
                    lastEnd = m.end();
                }
                if (lastEnd < line.length() || lastEnd == 0) {
                    spans.addIfNeeded(lineIdx, lastEnd, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL));
                }
                spans.determine(lineIdx);
            }
            spans.addNormalIfNull();
            styles.spans = spans.build();
            styles.blocks = new ArrayList<CodeBlock>();
            return styles;
        }
    };

    @NonNull
    @Override
    public AnalyzeManager getAnalyzeManager() {
        return mAnalyzeManager;
    }

    @Override
    public int getInterruptionLevel() {
        return INTERRUPTION_LEVEL_SLIGHT;
    }

    @Override
    public void requireAutoComplete(
            @NonNull ContentReference content,
            @NonNull CharPosition position,
            @NonNull CompletionPublisher publisher,
            @NonNull Bundle extraArguments
    ) {
        String prefix = extractPrefix(content, position);
        String lower = prefix.toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) return;

        List<CompletionItem> items = new ArrayList<>();
        for (String[] entry : getAllCompletions()) {
            String label = entry[0];
            String commit = entry[1];
            String desc = entry[2];
            String labelLower = label.toLowerCase(Locale.ROOT);
            boolean match;
            if (lower.equals("api.")) {
                if (!labelLower.startsWith("api.")) {
                    match = false;
                } else {
                    String rest = labelLower.substring(4);
                    int nextDot = rest.indexOf('.');
                    match = (nextDot < 0) || (nextDot == rest.length() - 1);
                }
            } else {
                match = labelLower.startsWith(lower) || labelLower.contains(lower);
            }
            if (match) {
                CompletionItemKind kind = label.endsWith(".")
                        ? CompletionItemKind.Module
                        : (label.startsWith("api.") || label.startsWith("sx.")
                                ? CompletionItemKind.Method : CompletionItemKind.Keyword);
                SimpleCompletionItem item = new SimpleCompletionItem(label, desc, prefix.length(), commit);
                item.kind(kind);
                items.add(item);
            }
        }
        for (CompletionItem it : items) {
            publisher.addItem(it);
        }
    }

    private String extractPrefix(ContentReference content, CharPosition pos) {
        int line = pos.line;
        int col = pos.column;
        String lineText = content.getLine(line).toString();
        int end = Math.min(col, lineText.length());
        int start = end;
        while (start > 0) {
            char c = lineText.charAt(start - 1);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '@') {
                start--;
            } else {
                break;
            }
        }
        return lineText.substring(start, end);
    }
}
