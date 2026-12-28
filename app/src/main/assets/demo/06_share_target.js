// @name 分享内容处理（分享目标）
// @description 在任意 App 点分享 → 用 ShortcutX 脚本处理，可读取分享文本/图片/文件

function main(ctx) {
    var text = ctx.sharedText || "";
    var files = ctx.sharedFiles || [];
    api.log("分享触发: text=" + text + ", mime=" + ctx.sharedMime + ", files=" + files.length);
    if (files.length > 0) {
        api.toast("收到文件: " + files[0]);
        // 例如：把分享的图片发给钱迹 AI 记账
        // api.app.shareImage("com.mutangtech.qianji", "com.mutangtech.qianji.auto.ocr.OcrShareActivity", files[0]);
    } else if (text) {
        api.clipboard.set(text);
        api.toast("已复制分享文本: " + text.substring(0, Math.min(20, text.length())));
    } else {
        api.toast("没有收到分享内容");
    }
}
