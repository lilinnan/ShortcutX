// @name Frida 调用其他 App 功能
// @description 在脚本菜单「Frida 扩展脚本」中为目标 App 配置注入脚本后，即可在此调用

var PKG = "com.example.app";

function main(ctx) {
    // 启动目标 App，等待注入脚本就绪
    api.app.start(PKG);
    for (var i = 0; i < 20; i++) {
        var st = api.frida.status(PKG);
        if (st && st.alive) break;
        api.sleep(300);
    }

    // 调用目标 App 进程内已导出的 sxExport 方法（返回值已是原生 JS 对象）
    var r = api.frida.call(PKG, "ping", [], 5000);
    api.log("调用结果: " + JSON.stringify(r));
    api.toast(r && r.ok ? String(r.result) : String(r && r.error));
}
