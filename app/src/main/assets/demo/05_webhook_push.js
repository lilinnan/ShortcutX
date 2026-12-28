// @name Webhook / Bark 推送
// @description 发送 HTTP POST JSON 请求到自定义接口

function main(ctx) {
    var url = "https://httpbin.org/post";
    var body = { trigger: ctx.triggerAction, app: ctx.foregroundApp };
    var resp = api.net.post(url, body);
    api.log("响应: " + resp);
    api.device.notify("Webhook 完成", "已推送 " + ctx.triggerAction);
}
