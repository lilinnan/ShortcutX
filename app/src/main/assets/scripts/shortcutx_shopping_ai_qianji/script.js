// @name 购物 AI 分摊记账
// @description 分享图片或截图触发，统一采用单窗口平滑页面栈 + 分组卡片布局；纯 Frida 读取钱迹分类与账户并附带图片直接保存

var QJ_PKG = "com.mutangtech.qianji";
var EMPTY_CATEGORY = { id: -1, name: "", path: "", label: "无分类（当前账本无支出分类）" };

/* ==================== 1. 提示词与本地配置 ==================== */

var DEFAULT_AI_PROMPT = [
    "你是购物订单识别助手。请识别图片（购物小票或外卖、电商订单截图）中的每件商品，以及这一单最终实际支付的金额。",
    "1. 商品名称：只保留能看出是什么东西的简短通用名，去掉品牌、店铺名、产地、品种修饰、规格、重量、数量、包装等信息。",
    "   例如：“青皮熟越南金枕榴莲1个装” → “榴莲”；“盒马 鲜活大闸蟹（母蟹）190g-210g/只” → “大闸蟹”。",
    "   例外：团购套餐（如火锅、烤肉、自助餐等餐厅团购券）写成“店名-套餐名”，店名用常用简称，套餐名只保留核心内容（人数或主菜），去掉营销修饰词。",
    "   例如：“【爆款】海底捞火锅（望京店）超值双人套餐 含锅底+8荤素+饮品” → “海底捞-双人套餐”。",
    "2. 商品价格：优先使用该商品行的“成交价”（也可能叫小计、金额、折后价、实付），即已扣除该商品自身促销、按数量合计后的金额；",
    "   只有订单上没有这类金额时，才用单价 × 数量。",
    "   例如某行“单价 12.5、数量 1、成交价 10.9”，价格填 10.9；“单价 7.2、数量 2、成交价 14.4”，价格填 14.4。",
    "3. 运费、打包费、配送费、服务费，以及整单的优惠券、满减、红包、会员折扣、合计优惠等都不算商品，不要列为商品，也不要自行从商品价格中扣减。",
    "4. 实付金额：这一单最终实际支付的金额，即已经计入运费、打包费等额外费用、扣除所有优惠之后的金额，",
    "   通常对应“实付”“实收”“支付金额”或各支付方式金额之和；现金支付有找零时要减去找零。图片中看不出时填 null。"
].join("\n");

var PROMPT_DEFS = [
    {
        id: "set_custom_prompt",
        storeKey: "custom_prompt",
        title: "自定义商品识别提示词",
        label: "商品识别提示词",
        hint: "商品命名、价格、实付金额等规则",
        defaultText: DEFAULT_AI_PROMPT
    },
    {
        id: "set_custom_category_prompt",
        storeKey: "custom_category_prompt",
        title: "自定义分类匹配提示词",
        label: "分类匹配提示词",
        hint: "例如补充你的个人分类习惯或例外规则",
        defaultText: "分类匹配：请为每件商品从下面的账本支出分类树中选择最合适的一项，有子分类时必须写成 \"父分类/::/子分类\"，无子分类时写 \"父分类\"。"
    },
    {
        id: "set_custom_asset_prompt",
        storeKey: "custom_asset_prompt",
        title: "自定义资产匹配提示词",
        label: "资产匹配提示词",
        hint: "例如“招行尾号1234 -> 信用卡”",
        defaultText: "支付账户匹配：请根据图片中的支付方式（如微信支付、支付宝、某张银行卡尾号、信用卡、京东E卡等），从以下资产账户列表中选择最可能的一项名称；看不出时填 null。"
    },
    {
        id: "set_custom_time_prompt",
        storeKey: "custom_time_prompt",
        title: "自定义交易时间提示词",
        label: "交易时间提示词",
        hint: "交易时间提取规则（仍输出 YYYY-MM-DD HH:mm）",
        defaultText: "交易时间：如图片中有下单/支付时间，格式为 \"YYYY-MM-DD HH:mm\"；看不出时填 null。"
    }
];

function getPromptDef(storeKey) {
    for (var i = 0; i < PROMPT_DEFS.length; i++) {
        if (PROMPT_DEFS[i].storeKey === storeKey) return PROMPT_DEFS[i];
    }
    return null;
}

function getPromptDefById(evId) {
    for (var i = 0; i < PROMPT_DEFS.length; i++) {
        if (PROMPT_DEFS[i].id === evId) return PROMPT_DEFS[i];
    }
    return null;
}

function getPromptValue(storeKey) {
    var custom = String(api.store.get(storeKey, "") || "").trim();
    if (custom) return custom;
    var def = getPromptDef(storeKey);
    return def ? def.defaultText : "";
}

function hasCustomPromptValue(storeKey) {
    return Boolean(String(api.store.get(storeKey, "") || "").trim());
}

function cleanAssetNameList(raw) {
    var arr = raw;
    if (typeof raw === "string") {
        var parsed = parseJsonSafe(raw);
        arr = Array.isArray(parsed) ? parsed : raw.split(",");
    }
    var clean = [];
    if (!Array.isArray(arr)) return clean;
    for (var i = 0; i < arr.length; i++) {
        var s = String(arr[i] || "").trim();
        if (!s || s.indexOf("NativeArray") >= 0 || s.indexOf("[object ") >= 0) continue;
        if (clean.indexOf(s) < 0) clean.push(s);
    }
    return clean;
}

function getCommonAssets() {
    return cleanAssetNameList(parseJsonSafe(api.store.get("common_assets", "[]")));
}

function setCommonAssets(arr) {
    var clean = cleanAssetNameList(arr);
    api.store.set("common_assets", JSON.stringify(clean));
    return clean;
}

function getCachedAssetNames() {
    return cleanAssetNameList(parseJsonSafe(api.store.get("cached_asset_names", "[]")));
}

function saveCachedAssetNames(assets) {
    if (!Array.isArray(assets) || assets.length === 0) return;
    var names = [];
    for (var i = 0; i < assets.length; i++) {
        var nm = String(assets[i].name || "").trim();
        if (nm && names.indexOf(nm) < 0) names.push(nm);
    }
    if (names.length > 0) {
        api.store.set("cached_asset_names", JSON.stringify(names));
    }
}

function getAllAssetNames(meta) {
    var all = (meta && Array.isArray(meta.assets)) ? meta.assets : [];
    var names = [];
    for (var i = 0; i < all.length; i++) {
        var nm = String(all[i].name || "").trim();
        if (nm) names.push(nm);
    }
    return names;
}

function getVisibleAssets(meta) {
    var all = (meta && Array.isArray(meta.assets)) ? meta.assets : [];
    var common = getCommonAssets();
    if (common.length === 0) return all;
    var cMap = {};
    for (var i = 0; i < common.length; i++) cMap[common[i]] = true;
    var out = [];
    for (var j = 0; j < all.length; j++) {
        if (cMap[all[j].name]) out.push(all[j]);
    }
    return out.length > 0 ? out : all;
}

function getDefaultAttachImage() {
    return String(api.store.get("default_attach_image", "true")).toLowerCase() !== "false";
}

function getImageMaxWidth() {
    var raw = String(api.store.get("image_max_width", "1280") || "1280");
    if (raw === "原图" || raw === "0") return 0;
    var n = parseInt(raw, 10);
    return (isNaN(n) || n <= 0) ? 1280 : n;
}

function getImageMaxWidthLabel() {
    var w = getImageMaxWidth();
    return w === 0 ? "原图" : String(w);
}

function getAiMaxRetry() {
    var n = parseInt(String(api.store.get("ai_max_retry", "2") || "2"), 10);
    if (isNaN(n) || n < 1) return 1;
    return n > 3 ? 3 : n;
}

/* ==================== 2. 通用工具函数 ==================== */

function parseJsonSafe(s) {
    if (!s) return null;
    if (typeof s === "object") return s;
    try { return JSON.parse(String(s)); } catch (e) { return null; }
}

function shorten(str, max) {
    if (!str) return "";
    var s = String(str);
    return s.length > max ? s.substring(0, max) + "..." : s;
}

function pad2(n) {
    return n < 10 ? "0" + n : String(n);
}

function toCents(val) {
    if (val === null || val === undefined || String(val).trim() === "") return NaN;
    var cleaned = String(val).replace(/[¥￥,\s]/g, "");
    var n = Number(cleaned);
    return isFinite(n) ? Math.round(n * 100) : NaN;
}

function centsToYuanStr(cents) {
    var abs = Math.abs(Math.round(cents));
    var f = abs % 100;
    return (cents < 0 ? "-" : "") + Math.floor(abs / 100) + "." + (f < 10 ? "0" + f : String(f));
}

function formatCents(cents) {
    return (cents < 0 ? "-¥" : "¥") + centsToYuanStr(Math.abs(cents));
}

function normalizeTimeStr(raw) {
    if (raw) {
        var m = String(raw).trim().match(/(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?:\s+(\d{1,2}):(\d{1,2}))?/);
        if (m) {
            return m[1] + "-" + pad2(Number(m[2])) + "-" + pad2(Number(m[3])) + " " +
                pad2(m[4] ? Number(m[4]) : 12) + ":" + pad2(m[5] ? Number(m[5]) : 0);
        }
    }
    return api.util.dateTime("yyyy-MM-dd HH:mm");
}

function parseTimeToSec(timeStr) {
    var m = String(timeStr || "").trim().match(/(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?:\s+(\d{1,2}):(\d{1,2}))?/);
    if (!m) return Math.floor(api.util.now() / 1000);
    var d = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), m[4] ? Number(m[4]) : 12, m[5] ? Number(m[5]) : 0, 0);
    var sec = Math.floor(d.getTime() / 1000);
    return (isNaN(sec) || sec < 10000) ? Math.floor(api.util.now() / 1000) : sec;
}

/* ==================== 3. Frida RPC & 钱迹元数据 ==================== */

function acquireQianJiKeepAlive() {
    try {
        var snap = api.app.acquireKeepAlive(QJ_PKG);
        api.log("[保活开启] " + shorten(JSON.stringify(snap), 220));
        return snap;
    } catch (e) {
        api.log("[保活开启失败] " + e);
        return null;
    }
}

function restoreQianJiKeepAlive(snap) {
    try {
        var ok = api.app.restoreKeepAlive(snap || QJ_PKG);
        api.log("[保活恢复] ok=" + ok);
    } catch (e) {
        api.log("[保活恢复失败] " + e);
    }
}

function wakeQianJiProcess() {
    try {
        var thawed = false;
        try { thawed = Boolean(api.app.thaw(QJ_PKG)); } catch (eT) {}
        var pidOut = String(api.shell.execMaster("pidof " + QJ_PKG) || "").trim();
        if (!pidOut) {
            api.shell.execMaster("am broadcast -n " + QJ_PKG + "/.auto.AutoRecordGetBillInfoReceiver -a " + QJ_PKG + ".auto.GET_BILL_INFO --include-stopped-packages >/dev/null 2>&1");
            api.sleep(900);
            pidOut = String(api.shell.execMaster("pidof " + QJ_PKG) || "").trim();
            if (pidOut) {
                try { thawed = Boolean(api.app.thaw(QJ_PKG)); } catch (eT2) {}
            }
        }
        api.log("[后台解冻钱迹] pid=" + (pidOut || "dead") + " thawed=" + thawed);
        return Boolean(pidOut);
    } catch (e) {
        api.log("[后台解冻钱迹异常] " + e);
        return false;
    }
}

function callFrida(funcName, argsArr, timeoutMs) {
    var res = api.frida.call(QJ_PKG, funcName, argsArr || [], timeoutMs || 10000);
    if (!res || typeof res !== "object") {
        res = parseJsonSafe(res);
    }
    if (!res) {
        return { ok: false, error: "Frida 返回无法解析" };
    }
    if (res.result !== undefined) {
        var inner = parseJsonSafe(res.result);
        return inner || res;
    }
    return res;
}

function ensureFridaReady(autoWake) {
    var st = parseJsonSafe(api.frida.status(QJ_PKG));
    api.log("[Frida状态] " + JSON.stringify(st));
    if (st && st.alive) {
        if (autoWake) wakeQianJiProcess();
        return true;
    }
    if (!autoWake || !st || !st.configured) {
        return false;
    }
    wakeQianJiProcess();
    for (var i = 0; i < 8; i++) {
        api.sleep(450);
        if (i === 3) wakeQianJiProcess();
        var p = callFrida("ping", [], 2000);
        if (p && p.ok) {
            api.log("[Frida后台已就绪] 等待 " + ((i + 1) * 450) + "ms");
            return true;
        }
        st = parseJsonSafe(api.frida.status(QJ_PKG));
        if (st && st.alive) {
            api.log("[Frida状态alive] 等待 " + ((i + 1) * 450) + "ms");
            return true;
        }
    }
    return false;
}

function normalizeCategoryTree(tree) {
    var flat = [];
    var byPath = {};
    for (var i = 0; i < tree.length; i++) {
        var p = tree[i];
        var pInfo = { id: p.id, name: p.name, path: p.name, label: p.name };
        flat.push(pInfo);
        byPath[p.name] = pInfo;
        var subs = Array.isArray(p.subs) ? p.subs : [];
        for (var j = 0; j < subs.length; j++) {
            var s = subs[j];
            var path = p.name + "/::/" + s.name;
            var sInfo = { id: s.id, name: s.name, parentName: p.name, path: path, label: p.name + " / " + s.name };
            flat.push(sInfo);
            byPath[path] = sInfo;
            if (!byPath[s.name]) byPath[s.name] = sInfo;
        }
    }
    return { flat: flat, byPath: byPath };
}

function loadQianJiMetaViaFrida(preferredBookId) {
    var r = null;
    for (var attempt = 0; attempt < 2; attempt++) {
        if (attempt > 0) {
            api.log("[Frida getMeta] 第 1 次未响应，尝试唤醒钱迹后重试...");
            wakeQianJiProcess();
            callFrida("ping", [], 4000);
            api.sleep(400);
        }
        r = callFrida("getMeta", [preferredBookId], 10000);
        if (r && r.ok && r.userId) break;
        api.log("[Frida getMeta] 第 " + (attempt + 1) + " 次失败: " + JSON.stringify(r));
        if (r && r.error && String(r.error).indexOf("未登录") >= 0) break;
    }
    if (!r || !r.ok || !r.userId) return null;

    var tree = Array.isArray(r.categoryTree) ? r.categoryTree : [];
    var norm = normalizeCategoryTree(tree);
    var assetsArr = Array.isArray(r.assets) ? r.assets : [];
    saveCachedAssetNames(assetsArr);
    return {
        userId: String(r.userId),
        books: Array.isArray(r.books) ? r.books : [],
        currentBook: r.currentBook || { id: -1, name: "日常账本" },
        assets: assetsArr,
        categoryTree: tree,
        categories: norm.flat,
        categoryByPath: norm.byPath
    };
}

/* ==================== 4. AI 识别与重分类 ==================== */

function formatCategoryTreeLines(tree) {
    var lines = [];
    for (var i = 0; i < tree.length; i++) {
        var p = tree[i];
        var subs = Array.isArray(p.subs) ? p.subs : [];
        if (subs.length > 0) {
            var subNames = [];
            for (var j = 0; j < subs.length; j++) subNames.push(subs[j].name);
            lines.push("- " + p.name + ": [" + subNames.join("、") + "]");
        } else {
            lines.push("- " + p.name);
        }
    }
    return lines;
}

function buildPrompt(meta) {
    var catLines = formatCategoryTreeLines(meta.categoryTree);
    var visibleAssets = getVisibleAssets(meta);
    var assetNames = [];
    for (var k = 0; k < visibleAssets.length; k++) {
        if (visibleAssets[k].currency === "CNY") assetNames.push(visibleAssets[k].name);
    }
    if (assetNames.length === 0) {
        for (var m = 0; m < visibleAssets.length; m++) assetNames.push(visibleAssets[m].name);
    }

    var lines = [];
    lines.push(getPromptValue("custom_prompt"));
    if (catLines.length > 0) {
        lines.push(getPromptValue("custom_category_prompt"));
        lines.push("可选支出分类树：");
        lines.push(catLines.join("\n"));
    } else {
        lines.push("当前账本无支出分类，商品的 category 字段统一填 null。");
    }
    lines.push(getPromptValue("custom_asset_prompt"));
    lines.push("可选资产账户：" + JSON.stringify(assetNames));
    lines.push(getPromptValue("custom_time_prompt"));
    lines.push("请严格只输出一个 JSON 对象，不要解释，不要 markdown 代码块标记，格式如下：");
    lines.push('{"actualPaid":25.50,"account":"微信","time":"2026-12-27 12:30","items":[{"name":"榴莲","price":19.90,"category":"餐饮/::/水果"}]}');
    return lines.join("\n");
}

function normalizeReply(reply) {
    if (reply === null || reply === undefined) return "";
    var s = (typeof reply === "string") ? reply : String(reply);
    s = s.replace(/```[a-zA-Z]*/g, " ").replace(/```/g, " ").trim();
    for (var i = 0; i < 3; i++) {
        if (s.length > 1 && s.charAt(0) === '"' && s.charAt(s.length - 1) === '"') {
            var inner = null;
            try { inner = JSON.parse(s); } catch (e) { inner = null; }
            if (typeof inner === "string") {
                s = inner.trim();
                continue;
            }
            if (inner && typeof inner === "object") {
                return JSON.stringify(inner);
            }
        }
        break;
    }
    return s;
}

function findJsonEnd(text, start) {
    var depth = 0, inStr = false, esc = false;
    for (var i = start; i < text.length; i++) {
        var ch = text.charAt(i);
        if (inStr) {
            if (esc) { esc = false; continue; }
            if (ch === "\\") { esc = true; continue; }
            if (ch === '"') inStr = false;
            continue;
        }
        if (ch === '"') inStr = true;
        else if (ch === "{") depth++;
        else if (ch === "}") {
            depth--;
            if (depth === 0) return i + 1;
        }
    }
    return -1;
}

function extractJson(text) {
    if (!text) return null;
    var idx = text.indexOf("{");
    while (idx >= 0) {
        var end = findJsonEnd(text, idx);
        if (end > idx) {
            try { return JSON.parse(text.substring(idx, end)); } catch (e) {}
        }
        idx = text.indexOf("{", idx + 1);
    }
    return null;
}

function callAiJsonWithRetry(prompt, imagePath, maxTry, validator, onRetry) {
    for (var i = 0; i < maxTry; i++) {
        if (i > 0 && onRetry) onRetry(i + 1);
        var raw = "";
        try {
            raw = imagePath ? api.ai.chat(prompt, imagePath) : api.ai.chat(prompt);
        } catch (e) {
            api.log("AI 调用异常(" + (i + 1) + "): " + e);
            api.sleep(500);
            continue;
        }
        var cleaned = normalizeReply(raw);
        api.log("AI 原始响应(" + (i + 1) + "): " + shorten(cleaned, 300));
        var obj = extractJson(cleaned);
        if (obj && (!validator || validator(obj))) {
            return obj;
        }
        api.sleep(400);
    }
    return null;
}

function reclassifyItemsForBook(state, meta) {
    if (!state.items || state.items.length === 0) return;
    if (!meta.categoryTree || meta.categoryTree.length === 0 || !meta.categories || meta.categories.length === 0) {
        for (var zi = 0; zi < state.items.length; zi++) {
            state.items[zi].categoryId = EMPTY_CATEGORY.id;
            state.items[zi].categoryPath = EMPTY_CATEGORY.path;
            state.items[zi].categoryLabel = EMPTY_CATEGORY.label;
        }
        api.log("[切换账本] 目标账本「" + meta.currentBook.name + "」无支出分类，已清空原分类");
        return;
    }

    var catLines = formatCategoryTreeLines(meta.categoryTree);
    var itemNames = [];
    for (var k = 0; k < state.items.length; k++) {
        itemNames.push({ idx: k, name: state.items[k].name });
    }
    var prompt = getPromptValue("custom_category_prompt") + "\n" +
        "注意：只能从目标账本分类树里选，绝对不要输出列表外的分类！\n" +
        "目标账本支出分类树：\n" + catLines.join("\n") + "\n" +
        "商品列表：" + JSON.stringify(itemNames) + "\n" +
        "只输出 JSON 对象，不要解释，不要 markdown 代码块标记，格式：{\"categories\":[\"父分类/::/子分类\"]}，数组顺序与商品列表严格一致。";

    var obj = callAiJsonWithRetry(prompt, "", 2, function (o) {
        return Array.isArray(o.categories);
    }, null);
    api.log("[切换账本AI重分类] " + shorten(JSON.stringify(obj), 240));

    var pickedCats = (obj && Array.isArray(obj.categories)) ? obj.categories : [];
    for (var mi = 0; mi < state.items.length; mi++) {
        var mc = matchCategory(meta, pickedCats[mi] ? String(pickedCats[mi]) : "");
        state.items[mi].categoryId = mc.id;
        state.items[mi].categoryPath = mc.path;
        state.items[mi].categoryLabel = mc.label;
    }
}

/* ==================== 5. 金额分摊与账单状态 ==================== */

function allocateCents(priceCents, paidCents) {
    var n = priceCents.length;
    if (n === 0) return [];
    var total = 0;
    var i;
    for (i = 0; i < n; i++) total += priceCents[i];
    if (total === 0) {
        var out0 = [];
        for (i = 0; i < n; i++) out0.push(0);
        return out0;
    }
    var parts = [];
    var sumBase = 0;
    for (i = 0; i < n; i++) {
        var exact = paidCents * priceCents[i];
        var base = Math.floor(exact / total);
        parts.push({ i: i, base: base, rem: exact - base * total });
        sumBase += base;
    }
    var left = paidCents - sumBase;
    var order = parts.slice().sort(function (a, b) {
        if (b.rem !== a.rem) return b.rem - a.rem;
        if (priceCents[b.i] !== priceCents[a.i]) return priceCents[b.i] - priceCents[a.i];
        return a.i - b.i;
    });
    for (var k = 0; left > 0; k = (k + 1) % order.length, left--) {
        order[k].base += 1;
    }
    var res = [];
    for (i = 0; i < n; i++) res.push(parts[i].base);
    return res;
}

function recalcState(state) {
    var prices = [];
    var origSum = 0;
    for (var i = 0; i < state.items.length; i++) {
        var pc = isNaN(state.items[i].priceCents) ? 0 : Math.max(0, state.items[i].priceCents);
        prices.push(pc);
        origSum += pc;
    }
    if (!isNaN(state.paidCents) && state.paidCents >= 0 && origSum > 0 && state.items.length > 0) {
        var shares = allocateCents(prices, state.paidCents);
        for (var j = 0; j < state.items.length; j++) {
            state.items[j].actualCents = shares[j];
        }
    } else {
        for (var m = 0; m < state.items.length; m++) {
            state.items[m].actualCents = prices[m];
        }
    }
}

function matchCategory(meta, rawCat) {
    if (!meta || !Array.isArray(meta.categories) || meta.categories.length === 0) {
        return EMPTY_CATEGORY;
    }
    if (rawCat) {
        var s = String(rawCat).trim();
        if (meta.categoryByPath[s]) return meta.categoryByPath[s];
        var norm = s.replace(/\s*[/／>]\s*/g, "/::/");
        if (meta.categoryByPath[norm]) return meta.categoryByPath[norm];
        for (var i = 0; i < meta.categories.length; i++) {
            var c = meta.categories[i];
            if (s === c.name || s.indexOf(c.name) >= 0) return c;
        }
    }
    return meta.categories[0];
}

function matchAsset(meta, rawName) {
    var pool = getVisibleAssets(meta);
    if (pool.length === 0) pool = (meta && Array.isArray(meta.assets)) ? meta.assets : [];

    var candidates = [];
    if (rawName) candidates.push(String(rawName).trim());
    var lastAcc = String(api.store.get("last_account", "") || "").trim();
    if (lastAcc) candidates.push(lastAcc);

    for (var ci = 0; ci < candidates.length; ci++) {
        var target = candidates[ci];
        var i;
        for (i = 0; i < pool.length; i++) {
            if (pool[i].name === target) return pool[i];
        }
        for (i = 0; i < pool.length; i++) {
            if (target.indexOf(pool[i].name) >= 0 || pool[i].name.indexOf(target) >= 0) {
                return pool[i];
            }
        }
    }
    return pool.length > 0 ? pool[0] : { id: -1, name: "", currency: "CNY" };
}

function buildState(aiResult, meta, imagePath) {
    var items = [];
    var rawItems = Array.isArray(aiResult.items) ? aiResult.items : [];
    for (var i = 0; i < rawItems.length; i++) {
        var it = rawItems[i];
        if (!it) continue;
        var nm = String(it.name || ("商品" + (i + 1))).trim();
        var pc = toCents(it.price);
        if (isNaN(pc) || pc < 0) pc = 0;
        var cat = matchCategory(meta, it.category);
        items.push({
            name: nm,
            priceCents: pc,
            actualCents: pc,
            categoryId: cat.id,
            categoryPath: cat.path,
            categoryLabel: cat.label,
            remark: ""
        });
    }

    var paidCents = toCents(aiResult.actualPaid);
    var asset = matchAsset(meta, aiResult.account);
    var state = {
        imagePath: imagePath,
        attachImage: getDefaultAttachImage(),
        items: items,
        paidCents: isNaN(paidCents) ? NaN : paidCents,
        assetId: asset.id,
        assetName: asset.name,
        timeStr: normalizeTimeStr(aiResult.time)
    };
    recalcState(state);
    return state;
}

function computeSummary(state) {
    var origSum = 0;
    var actSum = 0;
    var zeroItems = [];
    for (var i = 0; i < state.items.length; i++) {
        origSum += state.items[i].priceCents;
        actSum += state.items[i].actualCents;
        if (state.items[i].actualCents <= 0) zeroItems.push(state.items[i].name);
    }
    var diff = origSum - actSum;
    var diffLabel = "差额";
    var diffValue = "¥0.00";
    var diffColor = "muted";
    if (!isNaN(state.paidCents) && origSum > 0) {
        if (diff > 0) {
            diffLabel = "优惠";
            diffValue = formatCents(diff);
            diffColor = "primary";
        } else if (diff < 0) {
            diffLabel = "额外费用";
            diffValue = formatCents(-diff);
            diffColor = "warn";
        }
    }
    var canSave = state.items.length > 0 && actSum > 0 && zeroItems.length === 0;
    var disabledReason = canSave
        ? ""
        : (state.items.length === 0
            ? "请先添加至少 1 件商品"
            : (actSum <= 0 ? "合计金额为 ¥0.00，无法保存" : ("「" + zeroItems[0] + "」金额为 ¥0.00，请修改或删除")));
    return {
        origSum: origSum,
        actSum: actSum,
        diffLabel: diffLabel,
        diffValue: diffValue,
        diffColor: diffColor,
        canSave: canSave,
        disabledReason: disabledReason
    };
}

/* ==================== 6. UI 页面构建（全分组 card + 全平滑子页） ==================== */

function buildSettingsPage(allAssetNames, pageId, includeRefresh, includeCloseBtn) {
    var commonList = getCommonAssets();
    var commonRight = commonList.length > 0 ? ("已选 " + commonList.length + " 个") : "默认全部";

    var assetCard = [
        { type: "item", id: "set_common_assets", title: "常用资产", right: commonRight, chevron: true }
    ];
    if (includeRefresh) {
        assetCard.push({
            type: "item",
            id: "set_refresh_assets",
            title: "刷新钱迹资产列表",
            right: (Array.isArray(allAssetNames) && allAssetNames.length > 0) ? (allAssetNames.length + " 个") : "未拉取",
            chevron: true
        });
    }

    var promptCard = [];
    for (var i = 0; i < PROMPT_DEFS.length; i++) {
        var def = PROMPT_DEFS[i];
        promptCard.push({
            type: "item",
            id: def.id,
            title: def.title,
            right: hasCustomPromptValue(def.storeKey) ? "已自定义" : "默认",
            chevron: true
        });
    }
    promptCard.push({
        type: "item",
        id: "set_reset_prompt",
        title: "恢复全部默认提示词",
        danger: true
    });

    var uploadCard = [
        {
            type: "switch",
            id: "set_default_attach_image",
            title: "默认附带订单图片",
            value: getDefaultAttachImage(),
            onChange: true
        },
        {
            type: "item",
            id: "set_image_max_width",
            title: "图片压缩宽度",
            right: getImageMaxWidthLabel(),
            chevron: true
        },
        {
            type: "item",
            id: "set_ai_max_retry",
            title: "AI 识别重试次数",
            right: String(getAiMaxRetry()),
            chevron: true
        }
    ];

    return {
        id: pageId || "settings",
        title: "设置",
        body: [
            { type: "header", title: "资产" },
            { type: "card", children: assetCard },
            { type: "header", title: "提示词" },
            { type: "card", children: promptCard },
            { type: "header", title: "识别与上传" },
            { type: "card", children: uploadCard }
        ],
        footer: [
            includeCloseBtn
                ? { id: "settings_done", text: "完成", variant: "primary" }
                : { id: "page_back", text: "返回", variant: "secondary" }
        ]
    };
}

function buildCommonAssetsSubPage(allAssetNames) {
    return {
        id: "set_page_common_assets",
        title: "常用资产",
        body: [
            {
                type: "multi",
                id: "common_assets_multi",
                options: allAssetNames,
                value: getCommonAssets(),
                style: "list",
                showCount: true,
                searchable: true,
                searchHint: "搜索资产..."
            }
        ],
        footer: [
            { id: "page_back", text: "返回", variant: "secondary" },
            { id: "set_common_save", text: "保存", variant: "primary" }
        ]
    };
}

function buildPromptEditSubPage(def) {
    return {
        id: "set_page_prompt",
        title: def.title,
        body: [
            {
                type: "textarea",
                id: "prompt_textarea",
                value: getPromptValue(def.storeKey),
                hint: def.hint,
                minLines: 6,
                maxLines: 14,
                autoFocus: true
            }
        ],
        footer: [
            { id: "page_back", text: "返回", variant: "secondary" },
            { id: "set_prompt_reset_one", text: "恢复默认", variant: "outline" },
            { id: "set_prompt_save", text: "保存", variant: "primary" }
        ]
    };
}

function buildMaxWidthSubPage() {
    return {
        id: "set_page_max_width",
        title: "图片压缩宽度",
        body: [
            {
                type: "select",
                id: "max_width_select",
                options: ["1080", "1280", "1600", "原图"],
                value: getImageMaxWidthLabel(),
                style: "list",
                onChange: true
            }
        ],
        footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
    };
}

function buildAiRetrySubPage() {
    return {
        id: "set_page_ai_retry",
        title: "AI 识别重试次数",
        body: [
            {
                type: "select",
                id: "ai_retry_select",
                options: ["1", "2", "3"],
                value: String(getAiMaxRetry()),
                style: "list",
                onChange: true
            }
        ],
        footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
    };
}

function buildHomePage(state, meta) {
    var sum = computeSummary(state);
    var paidDisp = isNaN(state.paidCents) ? "未识别（点击填写）" : formatCents(state.paidCents);

    var billCard = [
        { type: "item", id: "edit_paid", title: "实付金额", right: paidDisp, chevron: true },
        { type: "item", id: "edit_account", title: "支付账户", right: state.assetName || "未选择", chevron: true }
    ];
    if (meta.books && meta.books.length > 1) {
        billCard.push({ type: "item", id: "open_books", title: "当前账本", right: meta.currentBook.name, chevron: true });
    }
    billCard.push({ type: "item", id: "edit_time", title: "账单时间", right: state.timeStr, chevron: true });
    billCard.push({
        type: "switch",
        id: "toggle_attach_image",
        title: "附带订单图片到账单",
        value: !!state.attachImage,
        onChange: true
    });

    var itemCard = [];
    for (var i = 0; i < state.items.length; i++) {
        var it = state.items[i];
        itemCard.push({
            type: "item",
            id: "item_" + i,
            title: (i + 1) + ". " + it.name,
            right: formatCents(it.actualCents),
            chevron: true
        });
    }
    itemCard.push({ type: "item", id: "add_item", title: "新增商品", chevron: true });

    var moreCard = [
        { type: "item", id: "preview_image", title: "预览订单截图", chevron: true },
        { type: "item", id: "open_settings", title: "设置", chevron: true }
    ];

    return {
        id: "home",
        title: "购物记账 · " + meta.currentBook.name,
        body: [
            {
                type: "kv",
                layout: "row",
                items: [
                    { label: "记账合计", value: formatCents(sum.actSum), color: "primary" },
                    { label: sum.diffLabel, value: sum.diffValue, color: sum.diffColor },
                    { label: "商品数", value: state.items.length + " 条" }
                ]
            },
            { type: "header", title: "账单信息" },
            { type: "card", children: billCard },
            { type: "header", title: "商品明细" },
            { type: "card", children: itemCard },
            { type: "header", title: "更多" },
            { type: "card", children: moreCard }
        ],
        footer: [
            { id: "cancel", text: "取消", variant: "secondary" },
            {
                id: "save",
                text: sum.canSave ? ("确认保存(" + state.items.length + "条)") : "确认保存",
                variant: "primary",
                disabled: !sum.canSave,
                disabledReason: sum.disabledReason
            }
        ]
    };
}

function buildPaidSubPage(state) {
    return {
        id: "page_paid",
        title: "实付金额",
        body: [
            {
                type: "decimal",
                id: "paid_input",
                label: "实付金额（元）",
                value: isNaN(state.paidCents) ? "" : centsToYuanStr(state.paidCents),
                hint: "留空表示按商品原价合计",
                min: 0,
                showClear: true,
                autoFocus: true
            }
        ],
        footer: [
            { id: "page_back", text: "返回", variant: "secondary" },
            { id: "paid_save", text: "确定", variant: "primary" }
        ]
    };
}

function buildAccountSubPage(assetOpts, currentName) {
    return {
        id: "page_account",
        title: "支付账户",
        body: [
            {
                type: "select",
                id: "account_select",
                options: assetOpts,
                value: currentName || "",
                style: "list",
                searchable: true,
                searchHint: "搜索支付账户...",
                onChange: true
            }
        ],
        footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
    };
}

function buildBookPage(meta) {
    var rows = [];
    for (var bi = 0; bi < meta.books.length; bi++) {
        var bk = meta.books[bi];
        var bNode = { type: "item", id: "book_" + bk.id, title: bk.name };
        if (bk.id === meta.currentBook.id) {
            bNode.bold = true;
            bNode.checked = true;
        }
        rows.push(bNode);
    }
    return {
        id: "books",
        title: "选择账本",
        body: [{ type: "card", children: rows }],
        footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
    };
}

function buildTimeSubPage(timeStr) {
    return {
        id: "page_time",
        title: "账单时间",
        body: [
            { type: "datetime", id: "time_input", value: timeStr }
        ],
        footer: [
            { id: "page_back", text: "返回", variant: "secondary" },
            { id: "time_save", text: "确定", variant: "primary" }
        ]
    };
}

function buildAddItemSubPage() {
    return {
        id: "page_add_item",
        title: "新增商品",
        body: [
            { type: "input", id: "new_name", label: "商品名称", value: "", hint: "简短商品名称", autoFocus: true },
            { type: "decimal", id: "new_price", label: "成交价（元）", value: "", hint: "必须大于 0", min: 0 },
            { type: "input", id: "new_remark", label: "备注（可选）", value: "", hint: "会拼在商品名后" }
        ],
        footer: [
            { id: "page_back", text: "返回", variant: "secondary" },
            { id: "add_item_submit", text: "添加", variant: "primary" }
        ]
    };
}

function buildItemEditPage(item, itemIdx, draft) {
    var nameVal = (draft && draft.name !== undefined) ? draft.name : item.name;
    var priceVal = (draft && draft.priceText !== undefined) ? draft.priceText : centsToYuanStr(item.priceCents);
    var remarkVal = (draft && draft.remark !== undefined) ? draft.remark : (item.remark || "");

    return {
        id: "item_edit",
        title: "编辑商品 " + (itemIdx + 1),
        body: [
            {
                type: "kv",
                layout: "row",
                items: [
                    { label: "记账金额（自动分摊）", value: formatCents(item.actualCents), color: "primary" },
                    { label: "原价（成交价）", value: formatCents(item.priceCents) }
                ]
            },
            { type: "input", id: "ei_name", label: "商品名称", value: nameVal, hint: "简短商品名称" },
            { type: "decimal", id: "ei_price", label: "原价（成交价）", value: priceVal, hint: "修改后自动按比例重算记账金额", min: 0 },
            { type: "input", id: "ei_remark", label: "备注（可选）", value: remarkVal, hint: "会拼在商品名后" },
            {
                type: "card",
                children: [
                    { type: "item", id: "ei_category", title: "选择分类", right: item.categoryLabel, chevron: true }
                ]
            }
        ],
        footer: [
            { id: "ei_delete", text: "删除", variant: "danger" },
            { id: "ei_done", text: "完成", variant: "primary" }
        ]
    };
}

function buildCategoryParentPage(meta, selectedCatId) {
    var listItems = [];
    var searchItems = [];
    var selStr = (selectedCatId !== undefined && selectedCatId !== null) ? String(selectedCatId) : "";
    for (var i = 0; i < meta.categoryTree.length; i++) {
        var p = meta.categoryTree[i];
        var subs = Array.isArray(p.subs) ? p.subs : [];
        if (subs.length > 0) {
            var hasSel = String(p.id) === selStr;
            for (var j = 0; !hasSel && j < subs.length; j++) {
                if (String(subs[j].id) === selStr) hasSel = true;
            }
            var parentNode = { type: "item", id: "catp_" + i, value: "catp_" + i, title: p.name, chevron: true };
            if (hasSel) {
                parentNode.bold = true;
                parentNode.right = "已选";
                parentNode.rightColor = "#16A34A";
            }
            listItems.push(parentNode);
        } else {
            var leafNode = { type: "item", id: "cats_" + p.id, value: "cats_" + p.id, title: p.name };
            if (String(p.id) === selStr) {
                leafNode.bold = true;
                leafNode.checked = true;
            }
            listItems.push(leafNode);
        }
    }

    // 构建扁平全量搜索数据源（包含父分类与全部子分类），搜索时原地切换展示，清空秒回一级目录
    var cats = Array.isArray(meta.categories) ? meta.categories : [];
    for (var k = 0; k < cats.length; k++) {
        var c = cats[k];
        var sNode = {
            type: "item",
            id: "cats_" + c.id,
            value: "cats_" + c.id,
            title: c.label,
            keywords: c.name + (c.parentName ? (" " + c.parentName) : "")
        };
        if (String(c.id) === selStr) {
            sNode.bold = true;
            sNode.checked = true;
        }
        searchItems.push(sNode);
    }

    var body = [];
    if (searchItems.length > 6) {
        body.push({ type: "search", id: "cat_search", placeholder: "搜索分类（含子分类）...", target: "cat_parent_list" });
    }
    if (listItems.length > 0) {
        body.push({
            type: "list",
            id: "cat_parent_list",
            items: listItems,
            searchItems: searchItems,
            emptyText: "未找到匹配分类"
        });
    } else {
        body.push({ type: "text", text: "当前账本暂无支出分类" });
    }
    return {
        id: "cat_parent",
        title: "选择分类",
        body: body,
        footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
    };
}

function buildCategoryChildPage(parentCat, selectedCatId) {
    var listItems = [];
    var selStr = (selectedCatId !== undefined && selectedCatId !== null) ? String(selectedCatId) : "";

    var pItem = { type: "item", id: "cats_" + parentCat.id, value: "cats_" + parentCat.id, title: parentCat.name + "（父分类）" };
    if (String(parentCat.id) === selStr) {
        pItem.bold = true;
        pItem.checked = true;
    }
    listItems.push(pItem);

    var subs = Array.isArray(parentCat.subs) ? parentCat.subs : [];
    for (var j = 0; j < subs.length; j++) {
        var sItem = { type: "item", id: "cats_" + subs[j].id, value: "cats_" + subs[j].id, title: subs[j].name };
        if (String(subs[j].id) === selStr) {
            sItem.bold = true;
            sItem.checked = true;
        }
        listItems.push(sItem);
    }

    var body = [];
    if (listItems.length > 8) {
        body.push({ type: "search", id: "cat_child_search", placeholder: "搜索子分类...", target: "cat_child_list" });
    }
    body.push({ type: "list", id: "cat_child_list", items: listItems });
    return {
        id: "cat_child",
        title: parentCat.name,
        body: body,
        footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
    };
}

/* ==================== 7. 共享设置子页事件引擎 & 独立设置入口 ==================== */

function confirmDanger(title, message, confirmText, cancelText) {
    // 危险操作弹窗：红色确认按钮固定在左侧，取消按钮在右侧，防止误触
    var ev = api.ui.show({
        position: "center",
        cancelOnTouchOutside: false,
        title: title,
        body: [
            { type: "text", text: message }
        ],
        footer: [
            { id: "confirm", text: confirmText || "确定", variant: "danger" },
            { id: "cancel", text: cancelText || "取消", variant: "secondary" }
        ]
    });
    return Boolean(ev && ev.id === "confirm");
}

function handleSettingsFlowEvent(dlg, ev, evId, ctxObj) {
    // 1) 从设置页进入各平滑子页
    if (evId === "set_common_assets") {
        var names = ctxObj.getAssetNames();
        if (!Array.isArray(names) || names.length === 0) {
            api.toast("请点击「刷新钱迹资产列表」拉取");
            return true;
        }
        dlg.push(buildCommonAssetsSubPage(names));
        return true;
    }

    var pDef = getPromptDefById(evId);
    if (pDef) {
        ctxObj.editingPromptDef = pDef;
        dlg.push(buildPromptEditSubPage(pDef));
        return true;
    }

    if (evId === "set_image_max_width") {
        dlg.push(buildMaxWidthSubPage());
        return true;
    }

    if (evId === "set_ai_max_retry") {
        dlg.push(buildAiRetrySubPage());
        return true;
    }

    if (evId === "set_default_attach_image") {
        var dNext = (ev && ev.value !== undefined && ev.value !== null) ? Boolean(ev.value) : !getDefaultAttachImage();
        api.store.set("default_attach_image", dNext ? "true" : "false");
        api.toast("下次默认" + (dNext ? "附带图片" : "不附带图片"));
        return true;
    }

    if (evId === "set_reset_prompt") {
        var okReset = confirmDanger("恢复默认提示词", "确定要将全部 4 项提示词恢复为默认设置吗？", "恢复默认", "取消");
        if (okReset) {
            for (var j = 0; j < PROMPT_DEFS.length; j++) {
                api.store.remove(PROMPT_DEFS[j].storeKey);
                dlg.patch(PROMPT_DEFS[j].id, { right: "默认" });
            }
            api.toast("已恢复全部默认提示词");
        }
        return true;
    }

    if (evId === "set_refresh_assets" && ctxObj.onRefreshAssets) {
        ctxObj.onRefreshAssets();
        return true;
    }

    // 2) 各设置子页内的保存 / 选中动作（pop 后仅用 dlg.patch 局部更新，避免整页重绘丢失滚动位置）
    if (evId === "set_common_save") {
        var valsC = (ev.values && typeof ev.values === "object") ? ev.values : dlg.getValues();
        var rawSel = valsC ? valsC.common_assets_multi : [];
        var savedCommon = setCommonAssets(rawSel);
        if (ctxObj.state && ctxObj.meta && savedCommon.length > 0 && savedCommon.indexOf(ctxObj.state.assetName) < 0) {
            var nextAsset = matchAsset(ctxObj.meta, "");
            ctxObj.state.assetId = nextAsset.id;
            ctxObj.state.assetName = nextAsset.name;
            ctxObj.accountChanged = true;
        }
        api.toast(savedCommon.length > 0 ? ("已更新常用资产（" + savedCommon.length + " 个）") : "已清空常用资产（默认全部）");
        dlg.pop();
        dlg.patch("set_common_assets", { right: savedCommon.length > 0 ? ("已选 " + savedCommon.length + " 个") : "默认全部" });
        return true;
    }

    if (evId === "set_prompt_save" && ctxObj.editingPromptDef) {
        var defS = ctxObj.editingPromptDef;
        var valsP = (ev.values && typeof ev.values === "object") ? ev.values : dlg.getValues();
        var txt = String(valsP && valsP.prompt_textarea !== undefined ? valsP.prompt_textarea : "").trim();
        if (!txt) {
            api.store.remove(defS.storeKey);
            api.toast("已恢复默认" + defS.label);
        } else {
            api.store.set(defS.storeKey, txt);
            api.toast("已保存自定义" + defS.label);
        }
        ctxObj.editingPromptDef = null;
        dlg.pop();
        dlg.patch(defS.id, { right: hasCustomPromptValue(defS.storeKey) ? "已自定义" : "默认" });
        return true;
    }

    if (evId === "set_prompt_reset_one" && ctxObj.editingPromptDef) {
        var defR = ctxObj.editingPromptDef;
        api.store.remove(defR.storeKey);
        api.toast("已恢复默认" + defR.label);
        ctxObj.editingPromptDef = null;
        dlg.pop();
        dlg.patch(defR.id, { right: "默认" });
        return true;
    }

    if (evId === "max_width_select" && ev.value !== undefined && ev.value !== null) {
        var wVal = String(ev.value).trim();
        if (wVal) {
            api.store.set("image_max_width", wVal);
            api.toast("图片压缩宽度已设为：" + wVal);
        }
        dlg.pop();
        dlg.patch("set_image_max_width", { right: getImageMaxWidthLabel() });
        return true;
    }

    if (evId === "ai_retry_select" && ev.value !== undefined && ev.value !== null) {
        var rVal = String(ev.value).trim();
        if (rVal) {
            api.store.set("ai_max_retry", rVal);
            api.toast("AI 重试次数已设为：" + rVal);
        }
        dlg.pop();
        dlg.patch("set_ai_max_retry", { right: String(getAiMaxRetry()) });
        return true;
    }

    return false;
}

function settings(ctx) {
    // 优先读取本地缓存，0ms 秒开设置弹窗；全部二级配置均在当前弹窗内平滑跳转
    var allAssetNames = getCachedAssetNames();
    var dlg = api.ui.open({
        position: "center",
        cancelOnTouchOutside: false,
        interceptClose: true,
        page: buildSettingsPage(allAssetNames, "settings_root", true, true)
    });

    var sCtx = {
        state: null,
        meta: null,
        editingPromptDef: null,
        getAssetNames: function () { return allAssetNames; },
        refreshSettings: function () {
            dlg.render(buildSettingsPage(allAssetNames, "settings_root", true, true));
        },
        onRefreshAssets: function () {
            var loadDlg = api.ui.loading("刷新资产列表", "正在后台连接钱迹...");
            var okRef = false;
            var keepSnap = null;
            try {
                keepSnap = acquireQianJiKeepAlive();
                if (ensureFridaReady(true)) {
                    var preferredBookId = parseInt(api.store.get("default_book_id", "-1"), 10);
                    var meta = loadQianJiMetaViaFrida(preferredBookId);
                    if (meta && Array.isArray(meta.assets) && meta.assets.length > 0) {
                        saveCachedAssetNames(meta.assets);
                        allAssetNames = getCachedAssetNames();
                        okRef = true;
                    }
                }
            } catch (eRef) {
                api.log("[刷新资产失败] " + eRef);
            } finally {
                restoreQianJiKeepAlive(keepSnap);
            }
            loadDlg.close();
            api.toast(okRef ? ("已刷新 " + allAssetNames.length + " 个资产") : "未连接到钱迹，请确认 Frida 已挂载");
            if (okRef) {
                dlg.patch("set_refresh_assets", { right: allAssetNames.length + " 个" });
            }
        }
    };

    while (dlg.isOpen()) {
        var ev = dlg.waitEvent();
        if (!ev) break;
        var evType = ev.type ? String(ev.type) : "";
        var evId = ev.id ? String(ev.id) : "";
        var evSrc = ev.source ? String(ev.source) : "";
        var evDepth = (ev.depth !== undefined && ev.depth !== null) ? Number(ev.depth) : Number(dlg.getDepth() || 1);

        if (evType === "close_request" && evSrc === "outside") continue;

        if (evType === "back" || evType === "close_request" || evId === "page_back") {
            if (evDepth > 1) {
                sCtx.editingPromptDef = null;
                dlg.pop();
                continue;
            }
            dlg.close();
            return;
        }
        if (evId === "settings_done") {
            dlg.close();
            return;
        }

        handleSettingsFlowEvent(dlg, ev, evId, sCtx);
    }
}

/* ==================== 8. 主编辑交互循环（全平滑页面栈） ==================== */

function reviewLoop(state, meta) {
    var dlg = api.ui.open({
        position: "center",
        cancelOnTouchOutside: false,
        interceptClose: true,
        page: buildHomePage(state, meta)
    });

    var lastBackTime = 0;
    var editingIdx = -1;
    var editDraft = null;

    function curPage() {
        return String(dlg.getPageId() || "home");
    }

    function refreshCurrent() {
        var p = curPage();
        if (p === "home") {
            editingIdx = -1;
            editDraft = null;
            dlg.render(buildHomePage(state, meta));
        } else if (p === "item_edit" && state.items[editingIdx]) {
            dlg.render(buildItemEditPage(state.items[editingIdx], editingIdx, editDraft));
        } else if (p === "settings") {
            dlg.render(buildSettingsPage(getAllAssetNames(meta), "settings", false, false));
        }
    }

    var settingsCtx = {
        state: state,
        meta: meta,
        editingPromptDef: null,
        accountChanged: false,
        getAssetNames: function () { return getAllAssetNames(meta); },
        onRefreshAssets: null
    };

    while (dlg.isOpen()) {
        var ev = dlg.waitEvent();
        if (!ev) break;
        var evType = ev.type ? String(ev.type) : "";
        var evId = ev.id ? String(ev.id) : "";
        var evSrc = ev.source ? String(ev.source) : "";
        var evDepth = (ev.depth !== undefined && ev.depth !== null) ? Number(ev.depth) : Number(dlg.getDepth() || 1);
        var evPage = ev.pageId ? String(ev.pageId) : curPage();
        api.log("[UI事件] type=" + evType + " id=" + evId + " page=" + evPage + " depth=" + evDepth + " src=" + evSrc);

        // 点外部遮罩直接忽略
        if (evType === "close_request" && evSrc === "outside") {
            continue;
        }

        // 子页平滑回退（不做无谓整页 render，保留上一级滚动位置）/ 根页系统返回双击退出
        if (evType === "back" || evType === "close_request" || evId === "page_back") {
            if (evDepth > 1) {
                if (evPage === "set_page_prompt") settingsCtx.editingPromptDef = null;
                dlg.pop();
                var landed = curPage();
                if (landed === "home") {
                    editingIdx = -1;
                    editDraft = null;
                    if (settingsCtx.accountChanged) {
                        settingsCtx.accountChanged = false;
                        dlg.patch("edit_account", { right: state.assetName || "未选择" });
                    }
                }
                continue;
            }
            var nowMs = api.util.now();
            if (nowMs - lastBackTime > 2000) {
                lastBackTime = nowMs;
                api.toast("再按一次返回退出记账");
                continue;
            }
            dlg.close();
            return "cancel";
        }

        lastBackTime = 0;

        // 底部取消按钮：叠加红色危险确认弹窗（确认在左、取消在右）
        if (evId === "cancel") {
            var okExit = confirmDanger("退出记账", "确定要放弃当前识别结果并退出吗？", "退出记账", "继续编辑");
            if (okExit) {
                dlg.close();
                return "cancel";
            }
            continue;
        }

        // 底部确认保存按钮
        if (evId === "save") {
            var sumCheck = computeSummary(state);
            if (!sumCheck.canSave) {
                api.toast(sumCheck.disabledReason || "无法保存");
                continue;
            }
            dlg.close();
            return "save";
        }

        // ---- 首页入口 -> 全部平滑 push ----
        if (evId === "edit_paid") {
            dlg.push(buildPaidSubPage(state));
            continue;
        }

        if (evId === "edit_account") {
            var visibleAssets = getVisibleAssets(meta);
            var assetOpts = [];
            for (var ai = 0; ai < visibleAssets.length; ai++) assetOpts.push(visibleAssets[ai].name);
            if (assetOpts.length === 0) {
                api.toast("暂无可选资产账户");
                continue;
            }
            dlg.push(buildAccountSubPage(assetOpts, state.assetName));
            continue;
        }

        if (evId === "open_books") {
            dlg.push(buildBookPage(meta));
            continue;
        }

        if (evId === "edit_time") {
            dlg.push(buildTimeSubPage(state.timeStr));
            continue;
        }

        if (evId === "toggle_attach_image") {
            state.attachImage = (ev.value !== undefined && ev.value !== null) ? Boolean(ev.value) : !state.attachImage;
            continue;
        }

        if (evId === "add_item") {
            dlg.push(buildAddItemSubPage());
            continue;
        }

        if (evId === "preview_image") {
            dlg.push({
                id: "preview_image",
                title: "预览订单截图",
                body: [{ type: "image", path: state.imagePath }],
                footer: [{ id: "page_back", text: "返回", variant: "secondary" }]
            });
            continue;
        }

        if (evId === "open_settings") {
            dlg.push(buildSettingsPage(getAllAssetNames(meta), "settings", false, false));
            continue;
        }

        // ---- 实付金额子页 ----
        if (evId === "paid_save") {
            var valsPaid = (ev.values && typeof ev.values === "object") ? ev.values : dlg.getValues();
            var pTrim = String(valsPaid && valsPaid.paid_input !== undefined ? valsPaid.paid_input : "").trim();
            if (pTrim === "") {
                state.paidCents = NaN;
            } else {
                var pc = toCents(pTrim);
                if (isNaN(pc) || pc < 0) {
                    dlg.patch("paid_input", { error: "请输入有效的金额" });
                    continue;
                }
                state.paidCents = pc;
            }
            recalcState(state);
            dlg.pop();
            refreshCurrent();
            continue;
        }

        // ---- 支付账户子页（onChange 点选即返回 + 局部 patch） ----
        if (evId === "account_select" && ev.value !== undefined && ev.value !== null) {
            var pickedAcc = String(ev.value).trim();
            var vis = getVisibleAssets(meta);
            for (var aj = 0; aj < vis.length; aj++) {
                if (vis[aj].name === pickedAcc) {
                    state.assetId = vis[aj].id;
                    state.assetName = vis[aj].name;
                    api.store.set("last_account", state.assetName);
                    break;
                }
            }
            dlg.pop();
            dlg.patch("edit_account", { right: state.assetName || "未选择" });
            continue;
        }

        // ---- 账单时间子页 ----
        if (evId === "time_save") {
            var valsT = (ev.values && typeof ev.values === "object") ? ev.values : dlg.getValues();
            if (valsT && valsT.time_input) {
                state.timeStr = normalizeTimeStr(valsT.time_input);
            }
            dlg.pop();
            dlg.patch("edit_time", { right: state.timeStr });
            continue;
        }

        // ---- 新增商品子页 ----
        if (evId === "add_item_submit") {
            var nf = (ev.values && typeof ev.values === "object") ? ev.values : dlg.getValues();
            var npc = toCents(nf ? nf.new_price : "");
            if (isNaN(npc) || npc <= 0) {
                dlg.patch("new_price", { error: "成交价必须大于 0" });
                continue;
            }
            var newNm = String(nf && nf.new_name !== undefined ? nf.new_name : "").trim() || ("商品" + (state.items.length + 1));
            var defCat = matchCategory(meta, "");
            state.items.push({
                name: newNm,
                priceCents: npc,
                actualCents: npc,
                categoryId: defCat.id,
                categoryPath: defCat.path,
                categoryLabel: defCat.label,
                remark: String(nf && nf.new_remark !== undefined ? nf.new_remark : "").trim()
            });
            recalcState(state);
            api.toast("已添加「" + newNm + "」并自动重新分摊");
            dlg.pop();
            refreshCurrent();
            continue;
        }

        // ---- 设置及其全部平滑子页 ----
        if (handleSettingsFlowEvent(dlg, ev, evId, settingsCtx)) {
            continue;
        }

        // ---- 切换账本子页 ----
        if (evId.indexOf("book_") === 0) {
            var newBookId = parseInt(evId.substring(5), 10);
            if (newBookId === meta.currentBook.id) {
                dlg.pop();
                continue;
            }
            dlg.pop();
            var bLoad = api.ui.loading("切换账本", "正在加载分类树...");
            var newMeta = loadQianJiMetaViaFrida(newBookId);
            if (newMeta && newMeta.userId) {
                meta.currentBook = newMeta.currentBook;
                meta.categoryTree = newMeta.categoryTree;
                meta.categories = newMeta.categories;
                meta.categoryByPath = newMeta.categoryByPath;
                api.store.set("default_book_id", String(newBookId));
                if (state.items.length > 0) {
                    bLoad.setLoading("切换账本", "AI 正在按新账本重新匹配分类...");
                    reclassifyItemsForBook(state, meta);
                }
                bLoad.close();
                api.toast("已切换账本为：" + meta.currentBook.name + "（已重新匹配分类）");
            } else {
                bLoad.close();
                api.ui.result("error", "切换失败", "未能加载该账本分类树。");
            }
            refreshCurrent();
            continue;
        }

        // ---- 点击商品进入直编子页 ----
        if (evId.indexOf("item_") === 0) {
            var idx = parseInt(evId.substring(5), 10);
            if (state.items[idx]) {
                editingIdx = idx;
                editDraft = null;
                dlg.push(buildItemEditPage(state.items[idx], idx, null));
            }
            continue;
        }

        // ---- 商品编辑子页 ----
        if (evPage === "item_edit" && state.items[editingIdx]) {
            var curIt = state.items[editingIdx];
            var vals = (ev.values && typeof ev.values === "object") ? ev.values : dlg.getValues();

            if (evId === "ei_delete") {
                var delName = curIt.name;
                var okDel = confirmDanger("删除商品", "确定要删除「" + delName + "」吗？删除后将自动重新分摊。", "删除", "取消");
                if (!okDel) {
                    continue;
                }
                state.items.splice(editingIdx, 1);
                recalcState(state);
                editingIdx = -1;
                editDraft = null;
                dlg.pop();
                refreshCurrent();
                api.toast("已删除「" + delName + "」");
                continue;
            }

            if (evId === "ei_category") {
                if (vals) {
                    editDraft = {
                        name: vals.ei_name !== undefined ? String(vals.ei_name) : curIt.name,
                        priceText: vals.ei_price !== undefined ? String(vals.ei_price) : centsToYuanStr(curIt.priceCents),
                        remark: vals.ei_remark !== undefined ? String(vals.ei_remark) : (curIt.remark || "")
                    };
                }
                dlg.push(buildCategoryParentPage(meta, curIt.categoryId));
                continue;
            }

            if (evId === "ei_done") {
                var newName = String(vals && vals.ei_name !== undefined ? vals.ei_name : curIt.name).trim();
                if (!newName) {
                    dlg.patch("ei_name", { error: "商品名称不能为空" });
                    continue;
                }
                var rawP = vals && vals.ei_price !== undefined ? vals.ei_price : centsToYuanStr(curIt.priceCents);
                var vpc = toCents(rawP);
                if (isNaN(vpc) || vpc <= 0) {
                    dlg.patch("ei_price", { error: "成交价必须大于 0" });
                    continue;
                }
                var priceChanged = vpc !== curIt.priceCents;
                curIt.name = newName;
                curIt.priceCents = vpc;
                if (vals && vals.ei_remark !== undefined) {
                    curIt.remark = String(vals.ei_remark).trim();
                }
                var doneIdx = editingIdx;
                editingIdx = -1;
                editDraft = null;
                dlg.pop();
                if (priceChanged) {
                    recalcState(state);
                    refreshCurrent();
                } else {
                    dlg.patch("item_" + doneIdx, { title: (doneIdx + 1) + ". " + curIt.name });
                }
                continue;
            }
            continue;
        }

        // ---- 分类选择子页（支持同页 searchItems 原生搜父+子分类） ----
        var catKey = (evId === "cat_parent_list" || evId === "cat_child_list")
            ? (ev.value !== undefined && ev.value !== null ? String(ev.value) : "")
            : evId;

        if (catKey.indexOf("catp_") === 0 && state.items[editingIdx]) {
            var pIdx = parseInt(catKey.substring(5), 10);
            var pCat = meta.categoryTree[pIdx];
            if (pCat) {
                dlg.push(buildCategoryChildPage(pCat, state.items[editingIdx].categoryId));
            }
            continue;
        }

        if (catKey.indexOf("cats_") === 0 && state.items[editingIdx]) {
            var catIdStr = catKey.substring(5);
            for (var ci = 0; ci < meta.categories.length; ci++) {
                if (String(meta.categories[ci].id) === catIdStr) {
                    state.items[editingIdx].categoryId = meta.categories[ci].id;
                    state.items[editingIdx].categoryPath = meta.categories[ci].path;
                    state.items[editingIdx].categoryLabel = meta.categories[ci].label;
                    api.toast("已将「" + state.items[editingIdx].name + "」分类改为：" + meta.categories[ci].label);
                    break;
                }
            }
            dlg.popTo("item_edit");
            dlg.patch("ei_category", { right: state.items[editingIdx].categoryLabel });
            continue;
        }
    }

    return "cancel";
}

/* ==================== 9. 上传图片 & Frida 保存到钱迹 ==================== */

function uploadImageToQianJiViaFrida(imagePath, progDlg) {
    var fileKey = "_" + api.util.uuid().replace(/-/g, "").toLowerCase();
    var stagedPath = "/data/data/" + QJ_PKG + "/cache/sx_up_" + fileKey + ".jpg";
    try {
        if (progDlg) progDlg.setProgress(35, "正在将图片交给钱迹上传...");
        var stageCmd =
            "dst='" + stagedPath + "'; src='" + String(imagePath).replace(/'/g, "'\\''") + "'; " +
            "dir='/data/data/" + QJ_PKG + "/cache'; " +
            "uid=$(stat -c %u:%g /data/data/" + QJ_PKG + "); " +
            "cp -f \"$src\" \"$dst\" && chown $uid \"$dst\" && chmod 600 \"$dst\" && echo STAGED_OK";
        var out = String(api.shell.execMaster(stageCmd) || "").trim();
        if (out.indexOf("STAGED_OK") < 0) {
            return { ok: false, error: "复制图片到钱迹缓存失败: " + shorten(out, 120) };
        }

        if (progDlg) progDlg.setProgress(55, "正在通过钱迹上传图片...");
        var ur = callFrida("uploadImage", [stagedPath, fileKey], 35000);
        api.log("[钱迹进程内上传] " + shorten(JSON.stringify(ur), 200));
        if (ur && ur.ok && ur.key) {
            return { ok: true, key: String(ur.key) };
        }
        return { ok: false, error: (ur && ur.error) ? String(ur.error) : "钱迹上传返回为空" };
    } catch (e) {
        return { ok: false, error: String(e) };
    } finally {
        try { api.shell.execMaster("rm -f '" + stagedPath + "'"); } catch (eRm) {}
    }
}

function saveToQianJiViaFrida(state, meta) {
    var progDlg = api.ui.progress("正在保存到钱迹", 100, "正在校验 Frida 连接...");
    try {
        if (!ensureFridaReady(true)) {
            progDlg.close();
            api.ui.result("error", "保存失败", "Frida 连接已断开，请确认钱迹仍在运行且 LSPosed 作用域已勾选。");
            return;
        }

        var imageKey = "";
        if (state.attachImage) {
            progDlg.setProgress(30, "正在准备图片上传...");
            var up = uploadImageToQianJiViaFrida(state.imagePath, progDlg);
            if (up.ok && up.key) {
                imageKey = up.key;
                progDlg.setProgress(70, "图片上传成功，准备写入账单...");
            } else {
                progDlg.close();
                api.log("[图片上传失败] " + up.error);
                var goWithoutImg = api.ui.confirm("图片上传失败", up.error + "\n\n是否不附带图片继续保存账单？", {
                    confirmText: "继续保存",
                    cancelText: "取消",
                    danger: false
                });
                if (!goWithoutImg) {
                    api.toast("已取消保存");
                    return;
                }
                progDlg = api.ui.progress("正在保存到钱迹", 100, "跳过图片，正在写入账单...");
            }
        } else {
            progDlg.setProgress(70, "跳过图片，正在写入账单...");
        }

        var timeSec = parseTimeToSec(state.timeStr);
        var payloadItems = [];
        for (var i = 0; i < state.items.length; i++) {
            var it = state.items[i];
            if (it.actualCents <= 0) continue;
            payloadItems.push({
                name: it.name,
                money: Math.round(it.actualCents) / 100.0,
                categoryId: it.categoryId,
                remark: it.remark ? (it.name + " " + it.remark) : it.name
            });
        }

        progDlg.setProgress(85, "正在写入 " + payloadItems.length + " 条账单并触发同步...");
        var fr = callFrida("saveBills", [{
            bookId: meta.currentBook.id,
            assetId: state.assetId,
            assetName: state.assetName,
            timeSec: timeSec,
            imageKey: imageKey,
            items: payloadItems
        }], 15000);

        progDlg.close();

        if (fr && fr.ok) {
            if (state.assetName) api.store.set("last_account", state.assetName);
            var msg = "账本：" + meta.currentBook.name +
                "\n账户：" + (state.assetName || "无") +
                "\n数量：" + fr.savedCount + " 条" +
                "\n合计：¥" + Number(fr.totalMoney).toFixed(2) +
                "\n图片：" + (imageKey ? "已附带" : "未附带") +
                "\n状态：已触发钱迹云同步";
            api.device.vibrate(40);
            api.ui.result("success", "记账完成", msg);
            api.device.notify("购物 AI 记账完成", "已保存 " + fr.savedCount + " 条，合计 ¥" + Number(fr.totalMoney).toFixed(2));
        } else {
            api.log("[Frida saveBills 失败] " + JSON.stringify(fr));
            api.ui.result("error", "保存失败", "Frida 调用 saveBills 失败：\n" + ((fr && fr.error) ? fr.error : JSON.stringify(fr)));
        }
    } catch (eSave) {
        try { if (progDlg) progDlg.close(); } catch (e0) {}
        api.log("[保存异常] " + eSave);
        api.ui.result("error", "保存异常", String(eSave));
    }
}

/* ==================== 10. 图片获取与主入口 ==================== */

function acquireImage(ctx) {
    var action = (ctx && ctx.triggerAction) ? String(ctx.triggerAction) : "";
    var files = (ctx && ctx.sharedFiles) ? ctx.sharedFiles : null;
    var count = (files && files.length) ? Number(files.length) : 0;
    api.log("[触发来源] action=" + action + " sharedFiles=" + count);

    if (count > 0) {
        var f = String(files[0] || "").trim();
        if (f && api.fs.exists(f)) {
            return { path: f, source: "share" };
        }
        api.ui.result("error", "读取图片失败", "分享的图片文件无法读取：\n" + f);
        return null;
    }
    if (action === "share") {
        api.ui.result("warn", "未收到图片", "从系统分享触发但未收到可读取的图片文件。");
        return null;
    }
    var shot = "";
    try { shot = api.screen.capture(); } catch (e) { api.log("截图异常: " + e); }
    if (!shot) {
        api.ui.result("error", "截图失败", "截图失败，请确认 Root 已授权。");
        return null;
    }
    return { path: String(shot), source: "screenshot" };
}

function main(ctx) {
    if (ctx && ctx.isScreenLocked) {
        api.toast("屏幕已锁定，请先解锁");
        return;
    }

    // 1. 立即弹出带 excludeFromScreenshot 的加载框（0ms 响应感知，截屏时自动透明穿透无黑块）
    var isShare = (ctx && String(ctx.triggerAction || "") === "share") ||
        (ctx && ctx.sharedFiles && Number(ctx.sharedFiles.length) > 0);
    var loadDlg = api.ui.loading(
        "购物 AI 分摊记账",
        isShare ? "正在准备图片..." : "正在截取屏幕...",
        { excludeFromScreenshot: true }
    );

    // 2. 获取图片（必须在唤醒钱迹之前，避免截图截到钱迹界面）
    var imgInfo = acquireImage(ctx);
    if (!imgInfo || !imgInfo.path) {
        try { if (loadDlg) loadDlg.close(); } catch (eImg) {}
        return;
    }

    var meta = null;
    var state = null;
    var keepAliveSnap = null;

    // 3. 临时将钱迹设为无限制并解冻，结束时在 finally 里精确恢复原状
    try {
        loadDlg.setLoading("购物 AI 分摊记账", "正在准备钱迹环境...");
        keepAliveSnap = acquireQianJiKeepAlive();
        try {
            loadDlg.setLoading("购物 AI 分摊记账", "正在压缩图片...");
            var workPath = imgInfo.path;
            var maxWidth = getImageMaxWidth();
            if (maxWidth > 0) {
                try {
                    var resized = api.screen.resizeImage(imgInfo.path, maxWidth);
                    if (resized && api.fs.exists(resized)) workPath = resized;
                } catch (e) {
                    api.log("缩放图片失败，使用原图: " + e);
                }
            }
            api.log("[图片] source=" + imgInfo.source + " path=" + workPath);

            // 3. 纯后台唤醒/解冻并校验 Frida 已挂载（无 DB 兜底）
            loadDlg.setLoading("购物 AI 分摊记账", "正在后台唤醒钱迹（Frida）...");
            if (!ensureFridaReady(true)) {
                loadDlg.close();
                api.ui.result(
                    "error",
                    "Frida 未挂载",
                    "未检测到 Frida 注入到钱迹（" + QJ_PKG + "）。\n\n请确认：\n1. 已在 LSPosed / Vector 的 ShortcutX 模块作用域中勾选「钱迹」\n2. 已冷重启钱迹 App\n\n然后重试。"
                );
                return;
            }

            // 4. 通过 Frida 读取真实账本、分类树、资产列表
            loadDlg.setLoading("购物 AI 分摊记账", "正在读取账本、分类树与账户...");
            var preferredBookId = parseInt(api.store.get("default_book_id", "-1"), 10);
            meta = loadQianJiMetaViaFrida(preferredBookId);
            if (!meta || !meta.userId) {
                loadDlg.close();
                api.ui.result("error", "读取钱迹失败", "Frida getMeta 调用失败，请确认钱迹已登录并查看运行日志。");
                return;
            }
            api.log("[钱迹/Frida] userId=" + meta.userId + " book=" + meta.currentBook.name + " cats=" + meta.categories.length + " assets=" + meta.assets.length);

            // 5. 调用 ShortcutX 内置 AI 视觉识别
            loadDlg.setLoading("购物 AI 分摊记账", "AI 正在识别商品、价格与分类...");
            var prompt = buildPrompt(meta);
            var aiResult = callAiJsonWithRetry(
                prompt,
                workPath,
                getAiMaxRetry(),
                function (o) { return Array.isArray(o.items) || o.actualPaid !== undefined; },
                function (attempt) { loadDlg.setLoading("购物 AI 分摊记账", "AI 正在重试识别（第 " + attempt + " 次）..."); }
            );
            if (!aiResult) {
                loadDlg.close();
                api.toast("AI 识别失败");
                return;
            }
            api.log("[AI结果] " + shorten(JSON.stringify(aiResult), 300));

            // 6. 构建可编辑状态并按比例分摊
            state = buildState(aiResult, meta, workPath);
        } catch (eMain) {
            try { if (loadDlg) loadDlg.close(); } catch (e0) {}
            api.log("[流程异常] " + eMain);
            api.ui.result("error", "处理失败", String(eMain));
            return;
        }

        try { if (loadDlg) loadDlg.close(); } catch (e1) {}

        if (state.items.length === 0) {
            api.toast("未识别到商品");
            return;
        }

        // 7. 弹窗内连续编辑
        var action = reviewLoop(state, meta);
        if (action !== "save") {
            api.toast("已取消记账");
            return;
        }
        if (state.items.length === 0) {
            api.ui.result("warn", "无法保存", "没有可保存的商品记录。");
            return;
        }

        // 8. 上传图片到七牛 + Frida 原生保存与云同步
        saveToQianJiViaFrida(state, meta);
    } finally {
        restoreQianJiKeepAlive(keepAliveSnap);
    }
}
