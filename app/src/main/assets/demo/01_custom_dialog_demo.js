// @name 全能自定义弹窗（api.ui 示例）
// @description 演示声明式组件树、自由混排、原地 patch 校验、多页 push/pop、弹窗叠加与快捷 API

function main(ctx) {
    var items = [
        { name: "午餐", price: 32.5, on: true },
        { name: "咖啡", price: 18.0, on: true }
    ];

    function buildHome() {
        var total = 0;
        var rows = [];
        for (var i = 0; i < items.length; i++) {
            var it = items[i];
            if (it.on) total += it.price;
            rows.push({
                type: "item", id: "item_" + i,
                title: it.name,
                subtitle: it.on ? "计入合计" : "已排除",
                right: "¥" + it.price.toFixed(2),
                rightColor: it.on ? "primary" : "muted",
                chevron: true
            });
        }
        return {
            id: "home", title: "账单确认", subtitle: "点击条目编辑 · 支持多页与叠加弹窗",
            body: [
                {
                    type: "kv", layout: "row",
                    items: [
                        { label: "合计金额", value: "¥" + total.toFixed(2), color: "primary" },
                        { label: "条目数", value: items.length + " 项" }
                    ]
                },
                { type: "card", children: rows },
                { type: "button", id: "add", text: "+ 添加条目", variant: "outline" }
            ],
            footer: [
                { id: "cancel", text: "取消", variant: "secondary", action: "close" },
                { id: "save", text: "保存", variant: "primary", disabled: total <= 0, disabledReason: "合计需大于 0" }
            ]
        };
    }

    var dlg = api.ui.open({
        position: "center",
        cancelOnTouchOutside: false,
        interceptClose: true,
        page: buildHome()
    });

    var editingIdx = -1;
    while (dlg.isOpen()) {
        var ev = dlg.waitEvent();
        if (!ev) break;
        if (ev.type === "close_request") {
            if (api.ui.confirm("放弃修改？", "当前数据尚未保存", { confirmText: "放弃", danger: true })) {
                dlg.close();
                break;
            }
            continue;
        }
        if (ev.type === "back") {
            dlg.pop();
            continue;
        }
        if (ev.id === "add") {
            var form = api.ui.form("新增条目", [
                { type: "input", id: "name", label: "名称", required: true, hint: "如：交通" },
                { type: "decimal", id: "price", label: "金额", required: true, min: 0, value: "10" },
                { type: "switch", id: "on", title: "计入合计", value: true }
            ]);
            if (form) {
                items.push({ name: form.name, price: parseFloat(form.price) || 0, on: !!form.on });
                dlg.render(buildHome());
            }
        } else if (ev.id.indexOf("item_") === 0) {
            editingIdx = parseInt(ev.id.substring(5), 10);
            var cur = items[editingIdx];
            dlg.push({
                id: "edit", title: "编辑 " + cur.name,
                body: [
                    { type: "input", id: "name", label: "名称", value: cur.name, required: true },
                    { type: "decimal", id: "price", label: "金额", value: String(cur.price), min: 0 },
                    { type: "switch", id: "on", title: "计入合计", value: cur.on }
                ],
                footer: [
                    { id: "del", text: "删除", variant: "danger" },
                    { id: "ok", text: "完成", variant: "primary", action: "submit" }
                ]
            });
        } else if (ev.pageId === "edit" && ev.id === "del") {
            items.splice(editingIdx, 1);
            dlg.pop();
            dlg.render(buildHome());
        } else if (ev.pageId === "edit" && ev.id === "ok") {
            var p = parseFloat(ev.values.price);
            if (isNaN(p) || p < 0) {
                dlg.patch("price", { error: "请输入有效金额" });
                continue;
            }
            items[editingIdx] = { name: ev.values.name, price: p, on: !!ev.values.on };
            dlg.pop();
            dlg.render(buildHome());
        } else if (ev.id === "save") {
            dlg.close();
            api.ui.result("success", "已保存", "共保存 " + items.length + " 条记录");
            break;
        }
    }
}
