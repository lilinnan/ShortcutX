// 钱迹 (com.mutangtech.qianji) 专属 Frida 注入脚本（按脚本隔离）
// 功能：
//   1. getClassMap(force)  - 按 versionCode 缓存 + 全量特征探测抗混淆类映射
//   2. ping()              - 校验登录状态与 userId
//   3. getMeta(bookId?)    - 读取真实账本、资产账户与分类树
//   4. getUploadToken()    - 读取/同步刷新七牛上传凭证（使用自建缓存，不依赖钱迹内部 prefs 混淆名）
//   5. uploadImage(fp, fk) - 复用钱迹原生 UploadManager.syncPut 上传图片到七牛
//   6. saveBills(payload)  - 写入 Bill、更新资产余额、发送本地通知并触发云同步

sx.log("qj_handler_loaded");

var KNOWN_VERSION_CODE = 1298; // 钱迹 4.5.8

// 默认类映射（4.5.8 / 1298），升级后 versionCode 变化会自动触发 probe() 重新探测并持久化缓存
var DEFAULT_CLS = {
    userMgr: "kb.b",
    bookMgr: "he.k",
    volleyHelper: "xl.a",
    reqBuilder: "kl.c",
    uploadFactory: "ol.c",
    syncMgr: "jh.c",
    billHelper: "com.mutangtech.qianji.data.db.dbhelper.o",
    catHelper: "com.mutangtech.qianji.data.db.dbhelper.t",
    assetHelper: "com.mutangtech.qianji.data.db.dbhelper.b",
    bookHelper: "com.mutangtech.qianji.data.db.dbhelper.p",
    // 可选事件/工具类（缺失时自动降级，不影响主流程）
    idUtil: "db.h",
    billEvent: "ue.c",
    eventBus: "ke.a"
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
            sx.log("qj_err: " + e);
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

/* ==================== 抗混淆特征探测与缓存（零 GlobalRef 纯 JNI 反射） ==================== */

function getAppClassLoader() {
    var ctx = getAppContext();
    return ctx ? ctx.getClassLoader() : null;
}

function loadClassNoInit(name, cl) {
    if (!name) return null;
    try {
        var JClass = Java.use("java.lang.Class");
        return cl ? JClass.forName(name, false, cl) : JClass.forName(name);
    } catch (e) {
        return null;
    }
}

function isClassMapValid(map) {
    var cl = getAppClassLoader();
    for (var i = 0; i < REQUIRED_KEYS.length; i++) {
        var k = REQUIRED_KEYS[i];
        if (!map[k]) return false;
        if (!loadClassNoInit(map[k], cl)) return false;
    }
    return true;
}

function collectCandidateClassNames(cl, env) {
    var DBHELPER_PREFIX = "com.mutangtech.qianji.data.db.dbhelper.";
    var FAST_OBF_RE = /^[a-z]{1,2}\.[a-z]$/;
    var BROAD_OBF_RE = /^[a-z]{1,3}\.[a-zA-Z0-9_]+$/;
    var seen = {};
    var priority = [];
    var secondary = [];

    function maybeAdd(name) {
        if (!name || seen[name]) return;
        if (name.indexOf("$") >= 0) return;
        if (name.indexOf(DBHELPER_PREFIX) === 0 || FAST_OBF_RE.test(name)) {
            seen[name] = true;
            priority.push(name);
        } else if (BROAD_OBF_RE.test(name)) {
            seen[name] = true;
            secondary.push(name);
        }
    }

    // 1. 优先从 BaseDexClassLoader.pathList.dexElements 枚举全量 DEX 类名（使用纯 JNI 零 GlobalRef）
    try {
        if (cl) {
            var BaseDexCL = Java.use("dalvik.system.BaseDexClassLoader");
            var pathListField = BaseDexCL.class.getDeclaredField("pathList");
            pathListField.setAccessible(true);
            var pathList = pathListField.get(cl);
            if (pathList) {
                var dexElementsField = pathList.getClass().getDeclaredField("dexElements");
                dexElementsField.setAccessible(true);
                var elements = dexElementsField.get(pathList);
                var JArray = Java.use("java.lang.reflect.Array");
                var len = JArray.getLength(elements);
                var DexFile = Java.use("dalvik.system.DexFile");

                var enumCls = env.findClass("java/util/Enumeration");
                var hasMoreMid = env.getMethodId(enumCls, "hasMoreElements", "()Z");
                var nextElemMid = env.getMethodId(enumCls, "nextElement", "()Ljava/lang/Object;");
                var callBool0 = env.vaMethod("uint8", []);
                var callObj0 = env.vaMethod("pointer", []);

                for (var i = 0; i < len; i++) {
                    var elem = JArray.get(elements, i);
                    if (!elem) continue;
                    var dfField = elem.getClass().getDeclaredField("dexFile");
                    dfField.setAccessible(true);
                    var df = dfField.get(elem);
                    if (!df) continue;
                    var entries = Java.cast(df, DexFile).entries();
                    var entriesPtr = entries.$h;
                    while (callBool0(env.handle, entriesPtr, hasMoreMid) !== 0) {
                        var strPtr = callObj0(env.handle, entriesPtr, nextElemMid);
                        if (!strPtr.isNull()) {
                            maybeAdd(env.stringFromJni(strPtr));
                            env.deleteLocalRef(strPtr);
                        }
                    }
                }
                env.deleteLocalRef(enumCls);
            }
        }
    } catch (eDex) {
        sx.log("dex enumerate fallback: " + eDex);
    }

    // 2. 兜底合并已加载类（仅按白名单过滤）
    if (priority.length === 0 && secondary.length === 0) {
        try {
            var loaded = Java.enumerateLoadedClassesSync();
            for (var j = 0; j < loaded.length; j++) {
                maybeAdd(loaded[j]);
            }
        } catch (eLoaded) {
            sx.log("loaded enumerate error: " + eLoaded);
        }
    }
    return { priority: priority, secondary: secondary };
}

function hasAllRequired(map) {
    for (var i = 0; i < REQUIRED_KEYS.length; i++) {
        if (!map[REQUIRED_KEYS[i]]) return false;
    }
    return true;
}

function probeClasses(baseMap) {
    var tStart = Date.now();
    var cl = getAppClassLoader();
    var env = Java.vm.getEnv();
    var found = {};
    var buckets = collectCandidateClassNames(cl, env);
    sx.log("probe priority=" + buckets.priority.length + " secondary=" + buckets.secondary.length);

    var DBHELPER_PREFIX = "com.mutangtech.qianji.data.db.dbhelper.";
    var MODEL_ASSET = "com.mutangtech.qianji.data.model.AssetAccount";
    var MODEL_BILL = "com.mutangtech.qianji.data.model.Bill";
    var MODEL_BOOK = "com.mutangtech.qianji.data.model.Book";
    var TARGET_METHODS = {
        getLoginUserID: 1,
        getUserToken: 1,
        isLogin: 1,
        isFakeDefaultBook: 1,
        getRequestQueue: 1,
        buildSyncStringRequest: 1,
        buildUploadManager: 1,
        startPush: 1,
        onAddBill: 1,
        sendEmptyAction: 1,
        saveOrUpdateBill: 1,
        getByType: 1,
        findByName: 1,
        findById: 1
    };

    var clPtr = cl ? cl.$h : NULL;
    var jClassCls = env.findClass("java/lang/Class");
    var jMethodCls = env.findClass("java/lang/reflect/Method");
    var forNameMid = env.getStaticMethodId(jClassCls, "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
    var getDeclaredMethodsMid = env.getMethodId(jClassCls, "getDeclaredMethods", "()[Ljava/lang/reflect/Method;");
    var getDeclaredFieldMid = env.getMethodId(jClassCls, "getDeclaredField", "(Ljava/lang/String;)Ljava/lang/reflect/Field;");
    var clsGetNameMid = env.getMethodId(jClassCls, "getName", "()Ljava/lang/String;");
    var mGetNameMid = env.getMethodId(jMethodCls, "getName", "()Ljava/lang/String;");
    var mGetParamTypesMid = env.getMethodId(jMethodCls, "getParameterTypes", "()[Ljava/lang/Class;");
    var mGetReturnTypeMid = env.getMethodId(jMethodCls, "getReturnType", "()Ljava/lang/Class;");

    var callForName = env.staticVaMethod("pointer", ["pointer", "uint8", "pointer"]);
    var callObj0 = env.vaMethod("pointer", []);
    var callObj1 = env.vaMethod("pointer", ["pointer"]);

    function jniClassName(clsPtr) {
        if (clsPtr.isNull()) return "";
        var sPtr = callObj0(env.handle, clsPtr, clsGetNameMid);
        if (!env.exceptionOccurred().isNull()) { env.exceptionClear(); return ""; }
        if (sPtr.isNull()) return "";
        var s = env.stringFromJni(sPtr);
        env.deleteLocalRef(sPtr);
        return s;
    }

    function scanList(list) {
        for (var i = 0; i < list.length; i++) {
            var name = list[i];
            if (env.pushLocalFrame(64) !== 0) continue;
            try {
                var nameStr = env.newStringUtf(name);
                var jcPtr = callForName(env.handle, jClassCls, forNameMid, nameStr, 0, clPtr);
                if (!env.exceptionOccurred().isNull() || jcPtr.isNull()) {
                    env.exceptionClear();
                    continue;
                }
                var methodsPtr = callObj0(env.handle, jcPtr, getDeclaredMethodsMid);
                if (!env.exceptionOccurred().isNull() || methodsPtr.isNull()) {
                    env.exceptionClear();
                    continue;
                }
                var mLen = env.getArrayLength(methodsPtr);
                var isDbHelper = name.indexOf(DBHELPER_PREFIX) === 0;

                var hasLoginUid = false;
                var hasUserToken = false;
                var hasIsLogin = false;

                for (var j = 0; j < mLen; j++) {
                    var mdPtr = env.getObjectArrayElement(methodsPtr, j);
                    if (mdPtr.isNull()) continue;
                    var mnPtr = callObj0(env.handle, mdPtr, mGetNameMid);
                    if (!env.exceptionOccurred().isNull() || mnPtr.isNull()) {
                        env.exceptionClear();
                        env.deleteLocalRef(mdPtr);
                        continue;
                    }
                    var mn = env.stringFromJni(mnPtr);
                    env.deleteLocalRef(mnPtr);
                    if (!TARGET_METHODS[mn]) {
                        env.deleteLocalRef(mdPtr);
                        continue;
                    }

                    if (env.pushLocalFrame(32) === 0) {
                        try {
                            var ptPtr = callObj0(env.handle, mdPtr, mGetParamTypesMid);
                            if (!env.exceptionOccurred().isNull()) { env.exceptionClear(); ptPtr = NULL; }
                            var ptLen = ptPtr.isNull() ? 0 : env.getArrayLength(ptPtr);
                            var rtPtr = callObj0(env.handle, mdPtr, mGetReturnTypeMid);
                            if (!env.exceptionOccurred().isNull()) { env.exceptionClear(); rtPtr = NULL; }
                            var rt = jniClassName(rtPtr);
                            var p0 = ptLen > 0 ? jniClassName(env.getObjectArrayElement(ptPtr, 0)) : "";
                            var p1 = ptLen > 1 ? jniClassName(env.getObjectArrayElement(ptPtr, 1)) : "";

                            // UserManager (4.5.7: ib.b)
                            if (mn === "getLoginUserID" && ptLen === 0 && rt === "java.lang.String") hasLoginUid = true;
                            if (mn === "getUserToken" && ptLen === 0 && rt === "java.lang.String") hasUserToken = true;
                            if (mn === "isLogin" && ptLen === 0 && rt === "boolean") hasIsLogin = true;

                            // BookManager (4.5.7: fe.k)
                            if (mn === "isFakeDefaultBook" && ptLen === 1 && p0 === MODEL_BOOK) {
                                found.bookMgr = name;
                            }

                            // VolleyHelper (4.5.7: vl.a)
                            if (mn === "getRequestQueue" && ptLen === 0 && rt === "com.android.volley.RequestQueue") {
                                found.volleyHelper = name;
                            }

                            // SyncRequestBuilder (4.5.7: il.c)
                            if (mn === "buildSyncStringRequest" && ptLen === 0) {
                                found.reqBuilder = name;
                            }

                            // Qiniu UploadManager Factory (4.5.7: ml.c)
                            if (mn === "buildUploadManager" && ptLen === 1 && p0 === "int" &&
                                rt === "com.qiniu.android.storage.UploadManager") {
                                found.uploadFactory = name;
                            }

                            // SyncMgr (4.5.7: hh.c)
                            if (mn === "startPush" && ptLen === 1 && p0 === "android.content.Context") {
                                found.syncMgr = name;
                            }

                            // 可选：BillEvent (4.5.7: se.c) & EventBus (4.5.7: ie.a)
                            if (mn === "onAddBill" && ptLen === 2 && p0 === MODEL_BILL && p1 === "boolean") {
                                found.billEvent = name;
                            }
                            if (mn === "sendEmptyAction" && ptLen === 1 && p0 === "java.lang.String") {
                                var fNameStr = env.newStringUtf("ACTION_ASSET_CHANGED_LOCAL");
                                var fPtr = callObj1(env.handle, jcPtr, getDeclaredFieldMid, fNameStr);
                                if (!env.exceptionOccurred().isNull()) {
                                    env.exceptionClear();
                                } else if (!fPtr.isNull()) {
                                    found.eventBus = name;
                                }
                            }

                            // DB Helpers
                            if (isDbHelper) {
                                if (mn === "saveOrUpdateBill" && ptLen === 1 && p0 === MODEL_BILL) {
                                    found.billHelper = name;
                                }
                                if (mn === "getByType" && ptLen === 5 && p0 === "java.lang.String" && p1 === "long") {
                                    found.catHelper = name;
                                }
                                if (mn === "findByName" && ptLen === 2 && rt === MODEL_ASSET) {
                                    found.assetHelper = name;
                                }
                                if (mn === "findById" && ptLen === 2 && rt === MODEL_BOOK) {
                                    found.bookHelper = name;
                                }
                            }
                        } finally {
                            env.popLocalFrame(NULL);
                        }
                    }
                    env.deleteLocalRef(mdPtr);
                }

                if (hasLoginUid && hasUserToken && hasIsLogin) {
                    found.userMgr = name;
                }
            } catch (e2) {
                if (!env.exceptionOccurred().isNull()) env.exceptionClear();
            } finally {
                env.popLocalFrame(NULL);
            }
            if (hasAllRequired(found) && found.billEvent && found.eventBus) {
                break;
            }
        }
    }

    try {
        scanList(buckets.priority);
        if (!hasAllRequired(found) && buckets.secondary.length > 0) {
            scanList(buckets.secondary);
        }
    } finally {
        env.deleteLocalRef(jClassCls);
        env.deleteLocalRef(jMethodCls);
    }
    sx.log("probe done in " + (Date.now() - tStart) + "ms found=" + Object.keys(found).length);
    return copyMap(baseMap, found);
}

function resolveClasses(force) {
    var ver = getAppVersion();

    // 1. 优先读取同 versionCode 的 sx.store 隔离持久化缓存
    if (!force && ver.code > 0) {
        var cached = sx.store.get("cls_cache");
        if (cached && toNum(cached.vc) === ver.code && cached.cls && typeof cached.cls === "object") {
            var parsed = copyMap(DEFAULT_CLS, cached.cls);
            if (isClassMapValid(parsed)) {
                CLS = parsed;
                CLS_META = { versionCode: ver.code, versionName: ver.name, source: "cache" };
                return CLS;
            }
        }
    }

    // 2. 如果是已知适配版本且默认映射可用，直接采用并持久化到 sx.store
    if (!force && (ver.code === KNOWN_VERSION_CODE || ver.code === 0) && isClassMapValid(DEFAULT_CLS)) {
        CLS = copyMap(DEFAULT_CLS);
        CLS_META = { versionCode: ver.code, versionName: ver.name, source: "default" };
        if (ver.code > 0) {
            sx.store.set("cls_cache", { vc: ver.code, cls: CLS });
        }
        return CLS;
    }

    // 3. 版本升级或强制重探：全量 DEX 纯 JNI 反射特征匹配并缓存
    var probed = probeClasses(DEFAULT_CLS);
    CLS = probed;
    CLS_META = { versionCode: ver.code, versionName: ver.name, source: "probed" };
    if (ver.code > 0 && isClassMapValid(CLS)) {
        sx.store.set("cls_cache", { vc: ver.code, cls: CLS });
    }
    return CLS;
}

/* ==================== Token 缓存与同步刷新 ==================== */

function getCachedToken() {
    var cached = sx.store.get("qiniu_tok");
    if (!cached || typeof cached !== "object") return { ok: false, expireAt: 0, remainSec: 0 };
    var tok = String(cached.val || "");
    var exp = toNum(cached.exp || 0);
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
            sx.store.set("qiniu_tok", { val: tokStr, exp: exp });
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

sx.export("getClassMap", function (force) {
    return runInJava(function () {
        resolveClasses(Boolean(force));
        return { ok: isClassMapValid(CLS), meta: CLS_META, cls: CLS };
    });
});

sx.export("ping", function () {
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

sx.export("getMeta", function (preferredBookId) {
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

sx.export("getUploadToken", function () {
    return runInJava(function () {
        resolveClasses(false);
        var cached = getCachedToken();
        return cached.ok ? cached : refreshTokenSync();
    });
});

sx.export("uploadImage", function (filePath, fileKey) {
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

sx.export("saveBills", function (payload) {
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
