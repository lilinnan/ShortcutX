// @name 多合一快捷菜单
// @description 底部弹出快捷菜单执行常用动作（钱迹记账/手电筒/扫一扫/播放暂停）

function main(ctx) {
    var idx = api.ui.sheet("快捷操作", [
        { title: "截图发到钱迹 AI", subtitle: "自动截屏并分享 OCR 记账" },
        { title: "切换手电筒" },
        { title: "支付宝扫一扫" },
        { title: "媒体播放 / 暂停" }
    ]);
    if (idx === 0) {
        var p = api.screen.capture();
        if (p) api.app.shareImage("com.mutangtech.qianji", "com.mutangtech.qianji.auto.ocr.OcrShareActivity", p);
    } else if (idx === 1) {
        api.device.toggleTorch();
    } else if (idx === 2) {
        api.app.openUrl("alipays://platformapi/startapp?saId=10000007");
    } else if (idx === 3) {
        api.media.playPause();
    }
}
