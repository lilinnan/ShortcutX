// 钱迹 (com.mutangtech.qianji) 专属 Frida 注入脚本（按脚本隔离）
// 功能：
//   1. getClassMap(force)  - 按 versionCode 缓存 + 全量特征探测抗混淆类映射
//   2. ping()              - 校验登录状态与 userId
//   3. getMeta(bookId?)    - 读取真实账本、资产账户与分类树
//   4. getUploadToken()    - 读取/同步刷新七牛上传凭证（使用自建缓存，不依赖钱迹内部 prefs 混淆名）
//   5. uploadImage(fp, fk) - 复用钱迹原生 UploadManager.syncPut 上传图片到七牛
//   6. saveBills(payload)  - 写入 Bill、更新资产余额、发送本地通知并触发云同步

sxLog("qj_handler_loaded");

var KNOWN_VERSION_CODE = 1296; // 钱迹 4.5.7

// 默认类映射（4.5.7 / 1296），升级后 versionCode 变化会自动触发 probe() 重新探测并持久化缓存
var DEFAULT_CLS = {
    userMgr: "ib.b",
    bookMgr: "fe.k",
    volleyHelper: "vl.a",
    reqBuilder: "il.c",
    uploadFactory: "ml.c",
    syncMgr: "hh.c",
    billHelper: "com.mutangtech.qianji.data.db.dbhelper.o",
    catHelper: "com.mutangtech.qianji.data.db.dbhelper.t",
    assetHelper: "com.mutangtech.qianji.data.db.dbhelper.b",
    bookHelper: "com.mutangtech.qianji.data.db.dbhelper.p",
    // 可选事件/工具类（缺失时自动降级，不影响主流程）
    idUtil: "db.h",
    billEvent: "se.c",
    eventBus: "ie.a"
};

// 核心必需键（全部验证通过才视为可用映射）
var REQUIRED_KEYS = [
    "userMgr",
    "bookMgr",
    "volleyHelper",
    "reqBuilder",
    "uploadFactory",
    "syncMgr",
    "billHelper",
    "catHelper",
    "assetHelper",
    "bookHelper"
];

var CLS = copyMap(DEFAULT_CLS);
var CLS_META = { versionCode: 0, versionName: "", source: "init" };

/* ==================== 工具函数 ==================== */

function copyMap(a, b) {
    var out = {};
    var k;
    if (a) for (k in a) out[k] = a[k];
    if (b) for (k in b) out[k] = b[k];
    return out;
}

function runInJava(fn) {
    var res = null;
    Java.perform(function () {
        try {
            res = fn();
        } catch (e) {
            sxLog("qj_err: " + e);
            res = { ok: false, error: String(e) };
        }
    });
    return res;
}

function toNum(v) {
    if (v === null || v === undefined) return 0;
    if (typeof v === "number") return v;
    if (typeof v === "object") {
        if (typeof v.longValue === "function") return Number(v.longValue());
        if (typeof v.doubleValue === "function") return Number(v.doubleValue());
        if (typeof v.intValue === "function") return Number(v.intValue());
    }
    return Number(String(v));
}

function getAppContext() {
    try {
        var ctx = Java.use("android.app.ActivityThread").currentApplication();
        if (ctx) return ctx;
    } catch (e) {}
    try {
        return Java.use("oa.a").a();
    } catch (e2) {
        return null;
    }
}

function getPrefs(name) {
    var ctx = getAppContext();
    return ctx ? ctx.getSharedPreferences(name, 0) : null;
}

function getAppVersion() {
    try {
        var ctx = getAppContext();
        if (!ctx) return { code: 0, name: "" };
        var pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
        return {
            code: toNum(pi.versionCode.value),
            name: String(pi.versionName.value || "")
        };
    } catch (e) {
        return { code: 0, name: "" };
    }
}

/* ==================== 抗混淆特征探测与缓存 ==================== */

function isClassMapValid(map) {
    for (var i = 0; i < REQUIRED_KEYS.length; i++) {
        var k = REQUIRED_KEYS[i];
        if (!map[k]) return false;
        try {
            Java.use(map[k]);
        } catch (e) {
            return false;
        }
    }
    return true;
}

function probeClasses(baseMap) {
    var found = copyMap(baseMap);
    var loaded = [];
    try {
        loaded = Java.enumerateLoadedClassesSync();
    } catch (e) {
        sxLog("probe enumerate error: " + e);
        return found;
    }

    var DBHELPER_PREFIX = "com.mutangtech.qianji.data.db.dbhelper.";
    var MODEL_ASSET = "com.mutangtech.qianji.data.model.AssetAccount";
    var MODEL_BILL = "com.mutangtech.qianji.data.model.Bill";
    var MODEL_BOOK = "com.mutangtech.qianji.data.model.Book";

    for (var i = 0; i < loaded.length; i++) {
        var name = loaded[i];
        if (!name || name[0] === "[") continue;
        if (
            name.indexOf("android.") === 0 ||
            name.indexOf("androidx.") === 0 ||
            name.indexOf("java.") === 0 ||
            name.indexOf("javax.") === 0 ||
            name.indexOf("kotlin.") === 0 ||
            name.indexOf("com.google.") === 0 ||
            name.indexOf("com.qiniu.") === 0
        ) {
            continue;
        }

        try {
            var jc = Java.use(name).class;
            var methods = jc.getDeclaredMethods();
            var isDbHelper = name.indexOf(DBHELPER_PREFIX) === 0;

            var hasLoginUid = false;
            var hasUserToken = false;
            var hasIsLogin = false;

            for (var j = 0; j < methods.length; j++) {
                var md = methods[j];
                var mn = String(md.getName());
                var pt = md.getParameterTypes();
                var rt = String(md.getReturnType().getName());

                // UserManager (ib.b)
                if (mn === "getLoginUserID" && pt.length === 0 && rt === "java.lang.String") hasLoginUid = true;
                if (mn === "getUserToken" && pt.length === 0 && rt === "java.lang.String") hasUserToken = true;
                if (mn === "isLogin" && pt.length === 0 && rt === "boolean") hasIsLogin = true;

                // BookManager (fe.k)
                if (mn === "isFakeDefaultBook" && pt.length === 1 && String(pt[0].getName()) === MODEL_BOOK) {
                    found.bookMgr = name;
                }

                // VolleyHelper (vl.a)
                if (mn === "getRequestQueue" && pt.length === 0 && rt === "com.android.volley.RequestQueue") {
                    found.volleyHelper = name;
                }

                // SyncRequestBuilder (il.c)
                if (mn === "buildSyncStringRequest" && pt.length === 0) {
                    found.reqBuilder = name;
                }

                // Qiniu UploadManager Factory (ml.c)
                if (mn === "buildUploadManager" && pt.length === 1 && String(pt[0].getName()) === "int" &&
                    rt === "com.qiniu.android.storage.UploadManager") {
                    found.uploadFactory = name;
                }

                // SyncMgr (hh.c)
                if (mn === "startPush" && pt.length === 1 && String(pt[0].getName()) === "android.content.Context") {
                    found.syncMgr = name;
                }

                // DB Helpers
                if (isDbHelper) {
                    if (mn === "saveOrUpdateBill" && pt.length === 1 && String(pt[0].getName()) === MODEL_BILL) {
                        found.billHelper = name;
                    }
                    if (mn === "getByType" && pt.length === 5 && String(pt[0].getName()) === "java.lang.String" &&
                        String(pt[1].getName()) === "long") {
                        found.catHelper = name;
                    }
                    if (mn === "findByName" && pt.length === 2 && rt === MODEL_ASSET) {
                        found.assetHelper = name;
                    }
                    if (mn === "findById" && pt.length === 2 && rt === MODEL_BOOK) {
                        found.bookHelper = name;
                    }
                }
            }

            if (hasLoginUid && hasUserToken && hasIsLogin) {
                found.userMgr = name;
            }
        } catch (e2) {
            // 忽略无法反射的类
        }
    }
    return found;
}

function resolveClasses(force) {
    var ver = getAppVersion();
    var sp = getPrefs("shortcutx_qj_cls");

    // 1. 优先读取同 versionCode 的缓存映射
    if (!force && sp && ver.code > 0 && toNum(sp.getInt("vc", 0)) === ver.code) {
        var cachedJson = String(sp.getString("cj", "") || "");
        if (cachedJson.length > 2) {
            try {
                var parsed = copyMap(DEFAULT_CLS, JSON.parse(cachedJson));
                if (isClassMapValid(parsed)) {
                    CLS = parsed;
                    CLS_META = { versionCode: ver.code, versionName: ver.name, source: "cache" };
                    return CLS;
                }
            } catch (e) {}
        }
    }

    // 2. 如果是已知适配版本且默认映射可用，直接采用并缓存
    if (!force && (ver.code === KNOWN_VERSION_CODE || ver.code === 0) && isClassMapValid(DEFAULT_CLS)) {
        CLS = copyMap(DEFAULT_CLS);
        CLS_META = { versionCode: ver.code, versionName: ver.name, source: "default" };
        if (sp && ver.code > 0) {
            sp.edit().putInt("vc", ver.code).putString("cj", JSON.stringify(CLS)).apply();
        }
        return CLS;
    }

    // 3. 版本升级或强制重探：扫描已加载类并按特征自动匹配
    var probed = probeClasses(DEFAULT_CLS);
    CLS = probed;
    CLS_META = { versionCode: ver.code, versionName: ver.name, source: "probed" };
    if (sp && ver.code > 0 && isClassMapValid(CLS)) {
        sp.edit().putInt("vc", ver.code).putString("cj", JSON.stringify(CLS)).apply();
    }
    return CLS;
}

/* ==================== Token 缓存与同步刷新 ==================== */

function getCachedToken() {
    var sp = getPrefs("shortcutx_qj_tok");
    if (!sp) return { ok: false, expireAt: 0, remainSec: 0 };
    var tok = String(sp.getString("val", "") || "");
    var exp = toNum(sp.getLong("exp", 0));
    var now = Math.floor(Date.now() / 1000);
    if (tok.length > 0 && exp > now + 60) {
        return { ok: true, token: tok, expireAt: exp, remainSec: exp - now, source: "cache" };
    }
    return { ok: false, expireAt: exp, remainSec: exp - now };
}

function parseQiniuDeadline(token) {
    try {
        var parts = String(token).split(":");
        if (parts.length < 3) return 0;
        var b64 = parts[2].replace(/-/g, "+").replace(/_/g, "/");
        while (b64.length % 4 !== 0) b64 += "=";
        var decoded = Java.use("java.lang.String").$new(Java.use("android.util.Base64").decode(b64, 0), "UTF-8");
        var pol = JSON.parse(String(decoded));
        return pol && pol.deadline ? toNum(pol.deadline) : 0;
    } catch (e) {
        return 0;
    }
}

function refreshTokenSync() {
    var TimeUnit = Java.use("java.util.concurrent.TimeUnit");
    var userMgr = Java.use(CLS.userMgr).getInstance();
    if (!userMgr.isLogin()) return { ok: false, error: "未登录" };

    var rq = Java.use(CLS.volleyHelper).getRequestQueue();
    if (!rq) return { ok: false, error: "RequestQueue 未初始化" };

    var future = Java.use("com.android.volley.toolbox.RequestFuture").newFuture();
    var req = Java.use(CLS.reqBuilder).$new()
        .path("common", "uploadtoken")
        .params("uid", String(userMgr.getLoginUserID()))
        .params("dt", "1")
        .buildSyncStringRequest()
        .e(future, 8000);
    if (!req) return { ok: false, error: "创建上传凭证请求失败（网络不可用）" };

    rq.add(req);
    try {
        var raw = String(future.get(10, TimeUnit.SECONDS.value));
        var json = JSON.parse(raw);
        var data = json.data || json;
        var token = data && (data.v || data.token);
        if (token) {
            var tokStr = String(token);
            var exp = toNum(data.expireAt || data.expire_at || 0) || parseQiniuDeadline(tokStr);
            if (!exp) exp = Math.floor(Date.now() / 1000) + 3600;
            var sp = getPrefs("shortcutx_qj_tok");
            if (sp) {
                sp.edit().putString("val", tokStr).putLong("exp", exp).apply();
            }
            return {
                ok: true,
                token: tokStr,
                expireAt: exp,
                remainSec: exp - Math.floor(Date.now() / 1000),
                source: "network"
            };
        }
        return { ok: false, error: "resp=" + raw.substring(0, 180) };
    } catch (e) {
        return { ok: false, error: "sync_err=" + String(e) };
    }
}

/* ==================== 导出方法 ==================== */

sxExport("getClassMap", function (force) {
    return runInJava(function () {
        resolveClasses(Boolean(force));
        return { ok: isClassMapValid(CLS), meta: CLS_META, cls: CLS };
    });
});

sxExport("ping", function () {
    return runInJava(function () {
        resolveClasses(false);
        var userMgr = Java.use(CLS.userMgr).getInstance();
        return {
            ok: true,
            isLogin: userMgr.isLogin(),
            userId: userMgr.getLoginUserID() ? String(userMgr.getLoginUserID()) : "",
            clsSource: CLS_META.source
        };
    });
});

sxExport("getMeta", function (preferredBookId) {
    return runInJava(function () {
        resolveClasses(false);
        var userMgr = Java.use(CLS.userMgr).getInstance();
        if (!userMgr.isLogin()) return { ok: false, error: "未登录" };

        var uid = String(userMgr.getLoginUserID());
        var curBookId = toNum(Java.use(CLS.bookMgr).getInstance().getCurrentBookId());
        var targetBookId = (preferredBookId !== undefined && preferredBookId !== null && String(preferredBookId) !== "")
            ? Number(preferredBookId)
            : curBookId;

        var BookCls = Java.use("com.mutangtech.qianji.data.model.Book");
        var AssetCls = Java.use("com.mutangtech.qianji.data.model.AssetAccount");
        var CatCls = Java.use("com.mutangtech.qianji.data.model.Category");

        var bookList = Java.use(CLS.bookHelper).$new().listAll(uid, false, 1);
        var books = [];
        var hasTarget = false;
        var curBookName = "日常账本";
        for (var i = 0; i < bookList.size(); i++) {
            var bk = Java.cast(bookList.get(i), BookCls);
            var bid = toNum(bk.getBookId());
            var bname = String(bk.getName() || "");
            books.push({ id: bid, name: bname });
            if (bid === targetBookId) {
                hasTarget = true;
                curBookName = bname;
            }
        }
        if (!hasTarget && books.length > 0) {
            targetBookId = books[0].id;
            curBookName = books[0].name;
        }

        var assetList = Java.use(CLS.assetHelper).$new().listAll(uid, 0, false, -1, -1);
        var assets = [];
        for (var j = 0; j < assetList.size(); j++) {
            var ac = Java.cast(assetList.get(j), AssetCls);
            assets.push({
                id: toNum(ac.getId()),
                name: String(ac.getName() || ""),
                type: toNum(ac.getType()),
                currency: String(ac.getCurrency() || "CNY"),
                money: toNum(ac.getMoney())
            });
        }

        var catList = Java.use(CLS.catHelper).$new().getByType(uid, targetBookId, 0, false, true);
        var tree = [];
        for (var k = 0; k < catList.size(); k++) {
            var cat = Java.cast(catList.get(k), CatCls);
            var subs = [];
            var subList = cat.getSubList();
            if (subList) {
                for (var x = 0; x < subList.size(); x++) {
                    var sc = Java.cast(subList.get(x), CatCls);
                    subs.push({ id: toNum(sc.getId()), name: String(sc.getName() || "") });
                }
            }
            tree.push({ id: toNum(cat.getId()), name: String(cat.getName() || ""), subs: subs });
        }

        return {
            ok: true,
            userId: uid,
            currentBook: { id: targetBookId, name: curBookName },
            books: books,
            assets: assets,
            categoryTree: tree
        };
    });
});

sxExport("getUploadToken", function () {
    return runInJava(function () {
        resolveClasses(false);
        var cached = getCachedToken();
        return cached.ok ? cached : refreshTokenSync();
    });
});

sxExport("uploadImage", function (filePath, fileKey) {
    return runInJava(function () {
        resolveClasses(false);
        var file = Java.use("java.io.File").$new(String(filePath || ""));
        if (!file.exists()) return { ok: false, error: "file_not_found" };

        var tr = getCachedToken();
        if (!tr.ok) tr = refreshTokenSync();
        if (!tr.ok || !tr.token) return tr;

        var key = fileKey
            ? String(fileKey)
            : ("_" + String(Java.use("java.util.UUID").randomUUID().toString()).replace(/-/g, ""));
        try {
            var um = Java.use(CLS.uploadFactory).INSTANCE.value.buildUploadManager(1);
            var ri = um.syncPut(file, key, String(tr.token), null);
            if (ri && ri.isOK()) {
                return { ok: true, key: key, host: String(ri.host.value || "") };
            }
            return {
                ok: false,
                error: ri ? ("qiniu_" + ri.statusCode.value + ":" + ri.error.value) : "no_response"
            };
        } finally {
            try { file.delete(); } catch (eDel) {}
        }
    });
});

function nextBillId() {
    try {
        return Java.use(CLS.idUtil).f();
    } catch (e) {
        return Math.floor(Date.now() * 1000 + Math.random() * 1000);
    }
}

sxExport("saveBills", function (payload) {
    return runInJava(function () {
        resolveClasses(false);
        var d = (typeof payload === "string") ? JSON.parse(payload) : payload;
        var userMgr = Java.use(CLS.userMgr).getInstance();
        if (!userMgr.isLogin()) return { ok: false, error: "未登录" };

        var uid = String(userMgr.getLoginUserID());
        var bookId = Number(d.bookId);
        var timeSec = Number(d.timeSec);
        var assetName = String(d.assetName || "");
        var imageKey = d.imageKey ? String(d.imageKey) : "";
        var items = Array.isArray(d.items) ? d.items : [];

        var BillCls = Java.use("com.mutangtech.qianji.data.model.Bill");
        var billHelper = Java.use(CLS.billHelper).$new();
        var catHelper = Java.use(CLS.catHelper).$new();
        var assetHelper = Java.use(CLS.assetHelper).$new();
        var ArrayList = Java.use("java.util.ArrayList");

        var asset = assetName ? assetHelper.findByName(uid, assetName) : null;
        var nowSec = Math.floor(Date.now() / 1000);
        var billIds = [];
        var totalCents = 0;

        for (var i = 0; i < items.length; i++) {
            var it = items[i];
            var money = Number(it.money);
            if (!(money > 0)) continue;

            var bill = BillCls.$new();
            var bid = nextBillId();
            bill.setBillid(bid);
            bill.setUserid(uid);
            bill.setType(0);
            bill.setBookId(bookId);
            bill.setMoney(money);
            bill.setRemark(String(it.remark || it.name || ""));
            bill.setTimeInSec(timeSec);
            bill.setCreatetimeInSec(nowSec);
            bill.setUpdateTimeInSec(nowSec);

            var cat = catHelper.findById(Number(it.categoryId));
            if (cat) bill.setCategory(cat);
            if (asset) bill.setAsset(asset);
            if (imageKey) {
                var imgList = ArrayList.$new();
                imgList.add(imageKey);
                bill.setImages(imgList);
            }
            bill.setStatus(2);
            billHelper.saveOrUpdateBill(bill);
            try { Java.use(CLS.billEvent).onAddBill(bill, false); } catch (eEv) {}

            billIds.push(String(bid));
            totalCents += Math.round(money * 100);
        }

        if (asset && totalCents > 0) {
            asset.changeMoney(Math.round((toNum(asset.getMoney()) * 100) - totalCents) / 100.0);
            assetHelper.insertOrReplace(asset, false);
            try {
                var eb = Java.use(CLS.eventBus);
                eb.sendEmptyAction(eb.ACTION_ASSET_CHANGED_LOCAL.value);
            } catch (eBus) {}
        }

        var ctx = getAppContext();
        if (ctx && billIds.length > 0) {
            Java.use(CLS.syncMgr).Companion.value.getInstance().startPush(ctx);
        }

        return {
            ok: true,
            savedCount: billIds.length,
            totalMoney: totalCents / 100.0,
            billIds: billIds
        };
    });
});
