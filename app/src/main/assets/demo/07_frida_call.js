// @name Frida 双向调用与反向回调示例
// @description 演示 ShortcutX -> 目标 App 正向 RPC（api.frida.call）与目标 App -> ShortcutX 反向回调（api.frida.on / onFrida / waitEvent）

var PKG = "com.example.app";

// =========================================================================
// 1. 反向回调处理（目标 App 内调用 sx.call / sx.callSync / sx.emit 时自动触发）
//    即使 ShortcutX 处于后台或已停止，也会被自动拉起并执行，支持并发与重入
// =========================================================================
api.frida.on("askHost", function (text) {
    // this 绑定为事件上下文：{ pkg, action, mode, callId, args, data }
    api.log("收到来自 " + this.pkg + " 的反向调用: " + text);
    return {
        reply: "ShortcutX 已收到: " + text,
        time: api.util.dateTime()
    };
});

api.frida.on("onEvent", function (payload) {
    api.toast("收到目标 App 事件: " + JSON.stringify(payload));
});

// 可选：未命中 api.frida.on 时的兜底统一回调入口
function onFrida(ctx) {
    api.log("兜底回调: " + ctx.frida.pkg + " #" + ctx.frida.action);
    return { ok: true, action: ctx.frida.action };
}

// =========================================================================
// 2. 正向调用（快捷键触发 main）
// =========================================================================
function main(ctx) {
    // 启动目标 App，等待注入脚本就绪
    api.app.start(PKG);
    for (var i = 0; i < 20; i++) {
        var st = api.frida.status(PKG);
        if (st && st.alive) break;
        api.sleep(300);
    }

    // 调用目标 App 进程内通过 sx.export 注册的方法（支持同步或 Promise 返回值）
    var r = api.frida.call(PKG, "ping", [], 5000);
    api.log("正向调用结果: " + JSON.stringify(r));
    api.toast(r && r.ok ? String(r.result) : String(r && r.error));
}
