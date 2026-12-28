// @name 清理剪贴板链接参数
// @description 去掉 URL 的 ? 追踪参数并写回剪贴板

function main(ctx) {
    var text = api.clipboard.get();
    if (!text) {
        api.toast("剪贴板为空");
    } else {
        var cleaned = text.replace(/\?[^\s#]+/g, "");
        api.clipboard.set(cleaned);
        api.toast("已清理链接参数");
        api.log("原: " + text + " -> 新: " + cleaned);
    }
}
