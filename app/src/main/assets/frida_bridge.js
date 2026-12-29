// ==== ShortcutX Bidirectional Frida Bridge ====
// 运行在目标 App 进程内：libfrida-gadget.so (Frida 17) + frida-java-bridge 7.x（LGPL-2.0）
// 整个桥接内核封装于私有闭包内，不向 globalThis 暴露令牌、方法表或内部工具。
// 每个脚本通过冻结的专属 sx 对象交互：sx.export / sx.emit / sx.call / sx.callSync / sx.store / sx.onUnload / sx.log / sx.notify

// 1. 注入 frida-java-bridge（全局挂载 Java，保持所有用户脚本的标准 Frida 用法）
try {
    (function () {
        /*__SX_JAVA_BRIDGE__*/
    })();
} catch (e) {
    try { console.log('[ShortcutX] frida-java-bridge load error: ' + e); } catch (ignored) {}
}

// 2. 私有闭包封装：配置、POSIX、事件驱动 IPC、双向 RPC、热重载与按脚本隔离的 sx.* 命名空间
(function (_cfg, _initialOwners) {
    'use strict';

    var _PKG = _cfg.pkg;
    var _PROC = _cfg.process || _PKG;
    var _TOKEN = _cfg.token;
    var _DIR = _cfg.dir;
    var _INBOX = _cfg.inboxDir;
    var _OUTBOX = _cfg.outboxDir;
    var _CB_INBOX = _cfg.cbInboxDir;
    var _STORE_DIR = _cfg.storeDir;
    var _IPC_SOCK = _cfg.ipcSocket;
    var _INLINE_LIMIT = _cfg.inlineLimit;

    // -------------------------------------------------------------------------
    // 纯原生 POSIX 工具（零 JVM / 零 GC / 早于 Java 桥即可写 bridge.log）
    // -------------------------------------------------------------------------
    var _posix = (function () {
        var inited = false;
        var openFn = null, readFn = null, writeFn = null, closeFn = null;
        var lseekFn = null, unlinkFn = null, renameFn = null, usleepFn = null;
        var strlenFn = null, getpidFn = null;
        var opendirFn = null, readdirFn = null, closedirFn = null;
        var logPath = _DIR + '/bridge.log';

        function resolve(name) {
            try {
                if (typeof Module.findGlobalExportByName === 'function') {
                    var p = Module.findGlobalExportByName(name);
                    if (p) return p;
                }
            } catch (e) {}
            try {
                if (typeof Module.findExportByName === 'function') {
                    var p2 = Module.findExportByName(null, name);
                    if (p2) return p2;
                }
            } catch (e) {}
            try {
                return Module.getGlobalExportByName(name);
            } catch (e) {}
            return null;
        }

        function init() {
            if (inited) return openFn !== null;
            inited = true;
            try {
                var po = resolve('open'), pr = resolve('read'), pw = resolve('write'), pc = resolve('close');
                var pl = resolve('lseek'), pu = resolve('unlink'), prn = resolve('rename'), pus = resolve('usleep');
                var ps = resolve('strlen'), pp = resolve('getpid');
                var pod = resolve('opendir'), prd = resolve('readdir'), pcd = resolve('closedir');
                if (po) openFn = new NativeFunction(po, 'int', ['pointer', 'int', 'int']);
                if (pr) readFn = new NativeFunction(pr, 'long', ['int', 'pointer', 'size_t']);
                if (pw) writeFn = new NativeFunction(pw, 'long', ['int', 'pointer', 'size_t']);
                if (pc) closeFn = new NativeFunction(pc, 'int', ['int']);
                if (pl) lseekFn = new NativeFunction(pl, 'int64', ['int', 'int64', 'int']);
                if (pu) unlinkFn = new NativeFunction(pu, 'int', ['pointer']);
                if (prn) renameFn = new NativeFunction(prn, 'int', ['pointer', 'pointer']);
                if (pus) usleepFn = new NativeFunction(pus, 'int', ['uint']);
                if (ps) strlenFn = new NativeFunction(ps, 'size_t', ['pointer']);
                if (pp) getpidFn = new NativeFunction(pp, 'int', []);
                if (pod) opendirFn = new NativeFunction(pod, 'pointer', ['pointer']);
                if (prd) readdirFn = new NativeFunction(prd, 'pointer', ['pointer']);
                if (pcd) closedirFn = new NativeFunction(pcd, 'int', ['pointer']);
            } catch (e) {}
            return openFn !== null;
        }

        function writeAll(fd, buf, len) {
            var off = 0;
            while (off < len) {
                var n = Number(writeFn(fd, buf.add(off), len - off));
                if (n <= 0) return false;
                off += n;
            }
            return true;
        }

        function byteLen(p, str) {
            if (strlenFn) return Number(strlenFn(p));
            var len = 0;
            for (var i = 0; i < str.length; i++) {
                var c = str.charCodeAt(i);
                if (c < 0x80) len += 1;
                else if (c < 0x800) len += 2;
                else if (c >= 0xD800 && c <= 0xDBFF) { len += 4; i++; }
                else len += 3;
            }
            return len;
        }

        return {
            log: function (text) {
                try {
                    if (!init() || !writeFn || !closeFn) return;
                    var str = String(text) + '\n';
                    var p = Memory.allocUtf8String(str);
                    var len = byteLen(p, str);
                    var fd = openFn(Memory.allocUtf8String(logPath), 0x441, 0x1A4);
                    if (fd >= 0) {
                        writeAll(fd, p, len);
                        closeFn(fd);
                    }
                } catch (e) {}
            },
            unlink: function (path) {
                try {
                    if (!init() || !unlinkFn) return -1;
                    return unlinkFn(Memory.allocUtf8String(String(path)));
                } catch (e) {
                    return -1;
                }
            },
            writeAtomic: function (path, text) {
                try {
                    if (!init() || !writeFn || !closeFn || !renameFn) return false;
                    var tmpPath = String(path) + '.tmp';
                    var str = String(text);
                    var p = Memory.allocUtf8String(str);
                    var len = byteLen(p, str);
                    var fd = openFn(Memory.allocUtf8String(tmpPath), 0x241, 0x1A4);
                    if (fd < 0) return false;
                    var ok = writeAll(fd, p, len);
                    closeFn(fd);
                    if (!ok) {
                        if (unlinkFn) unlinkFn(Memory.allocUtf8String(tmpPath));
                        return false;
                    }
                    return renameFn(Memory.allocUtf8String(tmpPath), Memory.allocUtf8String(String(path))) === 0;
                } catch (e) {
                    return false;
                }
            },
            readFile: function (path) {
                try {
                    if (!init() || !readFn || !closeFn || !lseekFn) return null;
                    var pPath = Memory.allocUtf8String(String(path));
                    var fd = openFn(pPath, 0, 0);
                    if (fd < 0) return null;
                    try {
                        var size = Number(lseekFn(fd, 0, 2));
                        if (size <= 0 || size > 16 * 1024 * 1024) return '';
                        lseekFn(fd, 0, 0);
                        var buf = Memory.alloc(size + 1);
                        var total = 0;
                        while (total < size) {
                            var n = Number(readFn(fd, buf.add(total), size - total));
                            if (n <= 0) break;
                            total += n;
                        }
                        buf.add(total).writeU8(0);
                        return buf.readUtf8String(total);
                    } finally {
                        closeFn(fd);
                    }
                } catch (e) {
                    return null;
                }
            },
            readAndUnlink: function (path) {
                var txt = this.readFile(path);
                if (txt !== null) this.unlink(path);
                return txt;
            },
            sleepMs: function (ms) {
                try {
                    if (init() && usleepFn) {
                        usleepFn(Math.max(1, ms | 0) * 1000);
                        return;
                    }
                } catch (e) {}
                var end = Date.now() + Math.max(1, ms | 0);
                while (Date.now() < end) {}
            },
            getpid: function () {
                try {
                    return (init() && getpidFn) ? getpidFn() : 0;
                } catch (e) {
                    return 0;
                }
            },
            listDir: function (dirPath, prefix, suffix) {
                var out = [];
                try {
                    if (!init() || !opendirFn || !readdirFn || !closedirFn) return out;
                    var dp = opendirFn(Memory.allocUtf8String(String(dirPath)));
                    if (dp.isNull()) return out;
                    try {
                        var ent;
                        while (!(ent = readdirFn(dp)).isNull()) {
                            // Linux arm64 struct dirent: d_ino(8) + d_off(8) + d_reclen(2) + d_type(1) => d_name at offset 19
                            var name = ent.add(19).readUtf8String();
                            if (!name || name === '.' || name === '..') continue;
                            if (prefix && name.indexOf(prefix) !== 0) continue;
                            if (suffix && name.slice(-suffix.length) !== suffix) continue;
                            out.push(name);
                        }
                    } finally {
                        closedirFn(dp);
                    }
                } catch (e) {}
                return out;
            }
        };
    })();

    var _tables = Object.create(null);
    var _unloadHooks = Object.create(null);
    var _handlersDirty = false;
    var _cbPending = Object.create(null);
    var _cbPendingCount = 0;
    var _idSeq = 0;
    var _inExportDepth = 0;
    var _lastActivityMs = Date.now();
    var _socketReady = false;

    function _newId(prefix) {
        _idSeq = (_idSeq + 1) & 0x7fffffff;
        var r = Math.floor(Math.random() * 0x100000000).toString(16);
        return (prefix || 'c') + '_' + Date.now().toString(36) + '_' + _idSeq.toString(36) + '_' + r;
    }

    function _log(owner, msg) {
        var prefix = owner ? ('[' + owner + '] ') : '';
        var text = prefix + String(msg);
        _posix.log('[log] ' + text);
        try { console.log('[ShortcutX] ' + text); } catch (e) {}
        try {
            Java.perform(function () {
                Java.use('android.util.Log').i('ShortcutX-Frida', _PKG + ': ' + text);
            });
        } catch (e) {}
    }

    function _sendBroadcast(action, extras) {
        var ok = false;
        Java.perform(function () {
            var AT = Java.use('android.app.ActivityThread');
            var app = AT.currentApplication();
            if (app === null) return;
            var ctx = app.getApplicationContext();
            if (ctx === null) return;
            var Intent = Java.use('android.content.Intent');
            var i = Intent.$new(String(action));
            i.setPackage(_cfg.shortcutxPkg);
            i.addFlags(32); // Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            for (var k in extras) {
                if (!Object.prototype.hasOwnProperty.call(extras, k)) continue;
                var v = extras[k];
                if (typeof v === 'boolean') {
                    i.putExtra.overload('java.lang.String', 'boolean').call(i, k, v);
                } else if (typeof v === 'number') {
                    i.putExtra.overload('java.lang.String', 'int').call(i, k, v | 0);
                } else {
                    i.putExtra.overload('java.lang.String', 'java.lang.String').call(
                        i, k, String(v === undefined || v === null ? '' : v)
                    );
                }
            }
            ctx.sendBroadcast(i);
            ok = true;
        });
        return ok;
    }

    function _sendEvent(type, data) {
        try {
            return _sendBroadcast(_cfg.actionEvent, {
                pkg: _PKG,
                token: _TOKEN,
                type: String(type),
                data: String(data === undefined ? '' : data)
            });
        } catch (e) {
            _log('', 'sendEvent error: ' + e);
            return false;
        }
    }

    function _writeText(path, text) {
        if (_posix.writeAtomic(path, text)) return true;
        var wrote = false;
        Java.perform(function () {
            var File = Java.use('java.io.File');
            var FileOutputStream = Java.use('java.io.FileOutputStream');
            var JString = Java.use('java.lang.String');
            var tmp = File.$new(path + '.tmp');
            var dst = File.$new(path);
            var fos = FileOutputStream.$new(tmp);
            try {
                fos.write.overload('[B').call(fos, JString.$new(String(text)).getBytes('UTF-8'));
                fos.flush();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(dst)) {
                dst.delete();
                tmp.renameTo(dst);
            }
            wrote = true;
        });
        return wrote;
    }

    // -------------------------------------------------------------------------
    // 反向回调核心（目标 App -> ShortcutX）
    // -------------------------------------------------------------------------
    function _normalizeArgs(args) {
        if (args === undefined || args === null) return [];
        if (Array.isArray(args)) return args;
        return [args];
    }

    function _sendCallbackPacket(owner, ownerToken, mode, sync, action, argsArr, callId, timeoutMs) {
        var argsJson;
        try { argsJson = JSON.stringify(argsArr); } catch (e) { argsJson = '[]'; }
        var extras = {
            pkg: _PKG,
            token: _TOKEN,
            owner: String(owner),
            ownerToken: String(ownerToken),
            mode: String(mode),
            sync: !!sync,
            action: String(action || ''),
            callId: String(callId || ''),
            timeoutMs: Number(timeoutMs || 0)
        };
        if (argsJson.length > _INLINE_LIMIT) {
            var fileName = 'cb_' + (callId || _newId('e')) + '.json';
            _writeText(_OUTBOX + '/' + fileName, argsJson);
            extras.payloadFile = fileName;
        } else {
            extras.args = argsJson;
        }
        return _sendBroadcast(_cfg.actionCallback, extras);
    }

    function _emitHost(owner, ownerToken, action, data) {
        try {
            var act = String(action || '').trim();
            if (!act) return false;
            var arr = data === undefined ? [] : [data];
            return _sendCallbackPacket(owner, ownerToken, 'emit', false, act, arr, _newId('e'), 0);
        } catch (e) {
            _log(owner, 'sx.emit error: ' + e);
            return false;
        }
    }

    function _invokeHost(owner, ownerToken, action, args, timeoutMs, cb) {
        if (typeof args === 'function') {
            cb = args;
            args = [];
            timeoutMs = 15000;
        } else if (typeof timeoutMs === 'function') {
            cb = timeoutMs;
            timeoutMs = 15000;
        }
        var act = String(action || '').trim();
        var to = Number(timeoutMs || 0);
        if (!(to > 0)) to = 15000;
        if (to < 200) to = 200;
        if (to > 120000) to = 120000;
        var callId = _newId('cb');
        _lastActivityMs = Date.now();
        var p = new Promise(function (resolve) {
            if (!act) {
                resolve({ id: callId, ok: false, error: '回调方法名不能为空' });
                return;
            }
            var argsArr = _normalizeArgs(args);
            _cbPending[callId] = { resolve: resolve, deadline: Date.now() + to };
            _cbPendingCount++;
            try {
                var sent = _sendCallbackPacket(owner, ownerToken, 'call', false, act, argsArr, callId, to);
                if (!sent) {
                    delete _cbPending[callId];
                    _cbPendingCount = Math.max(0, _cbPendingCount - 1);
                    resolve({ id: callId, ok: false, error: '发送反向回调广播失败（Application 尚未就绪）' });
                } else {
                    _scheduleQuickCheck();
                }
            } catch (e) {
                delete _cbPending[callId];
                _cbPendingCount = Math.max(0, _cbPendingCount - 1);
                resolve({ id: callId, ok: false, error: String(e && e.message ? e.message : e) });
            }
        });
        if (typeof cb === 'function') {
            p.then(function (r) {
                try { cb(r); } catch (eCb) { _log(owner, 'sx.call cb error: ' + eCb); }
            });
        }
        return p;
    }

    function _invokeHostSync(owner, ownerToken, action, args, timeoutMs) {
        var act = String(action || '').trim();
        var callId = _newId('cbs');
        if (!act) return { id: callId, ok: false, error: '回调方法名不能为空' };
        if (_inExportDepth > 0) {
            return {
                id: callId,
                ok: false,
                error: '禁止在 sx.export 同步执行期间调用 sx.callSync（会阻塞 Frida 事件循环导致死锁），请改用异步 sx.call 并返回 Promise'
            };
        }
        var to = Number(timeoutMs || 0);
        if (!(to > 0)) to = 8000;
        if (to < 200) to = 200;
        if (to > 60000) to = 60000;
        var argsArr = _normalizeArgs(args);
        try {
            var sent = _sendCallbackPacket(owner, ownerToken, 'call', true, act, argsArr, callId, to);
            if (!sent) return { id: callId, ok: false, error: '发送反向回调广播失败（Application 尚未就绪）' };
        } catch (e) {
            return { id: callId, ok: false, error: String(e && e.message ? e.message : e) };
        }
        var replyPath = _CB_INBOX + '/reply_' + callId + '.json';
        var deadline = Date.now() + to;
        while (Date.now() < deadline) {
            var raw = _posix.readAndUnlink(replyPath);
            if (raw !== null && raw.length > 0) {
                try { return JSON.parse(raw); }
                catch (eParse) { return { id: callId, ok: false, error: '解析 ShortcutX 返回值失败: ' + eParse }; }
            }
            _posix.sleepMs(10);
        }
        return { id: callId, ok: false, error: '等待 ShortcutX 同步回调超时 (' + to + 'ms)' };
    }

    // -------------------------------------------------------------------------
    // 按脚本隔离的持久化 KV 存储（<storeDir>/<owner>.json）
    // -------------------------------------------------------------------------
    function _createOwnerStore(ownerId) {
        var safeName = String(ownerId || 'default').replace(/[^a-zA-Z0-9._-]/g, '_');
        var storePath = _STORE_DIR + '/' + safeName + '.json';
        var cache = null;

        function load() {
            if (cache !== null) return cache;
            cache = {};
            try {
                var raw = _posix.readFile(storePath);
                if (raw && raw.length > 0) {
                    var parsed = JSON.parse(raw);
                    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) cache = parsed;
                }
            } catch (e) {
                cache = {};
            }
            return cache;
        }

        function persist() {
            try {
                return _writeText(storePath, JSON.stringify(load()));
            } catch (e) {
                _log(ownerId, 'sx.store persist error: ' + e);
                return false;
            }
        }

        return Object.freeze({
            get: function (key, defaultValue) {
                var k = String(key);
                var m = load();
                if (Object.prototype.hasOwnProperty.call(m, k)) return m[k];
                return defaultValue !== undefined ? defaultValue : null;
            },
            set: function (key, value) {
                var k = String(key);
                var m = load();
                m[k] = value === undefined ? null : value;
                return persist();
            },
            remove: function (key) {
                var k = String(key);
                var m = load();
                if (!Object.prototype.hasOwnProperty.call(m, k)) return false;
                delete m[k];
                return persist();
            },
            clear: function () {
                cache = {};
                _posix.unlink(storePath);
                return true;
            },
            keys: function () {
                return Object.keys(load());
            },
            all: function () {
                var m = load();
                var copy = {};
                for (var k in m) {
                    if (Object.prototype.hasOwnProperty.call(m, k)) copy[k] = m[k];
                }
                return copy;
            }
        });
    }

    // -------------------------------------------------------------------------
    // 为每个属主脚本构造冻结的隔离 sx 命名空间
    // -------------------------------------------------------------------------
    function _createOwnerApi(ownerId, ownerToken) {
        _tables[ownerId] = _tables[ownerId] || Object.create(null);
        _unloadHooks[ownerId] = _unloadHooks[ownerId] || [];
        var ownerStore = _createOwnerStore(ownerId);
        return Object.freeze({
            pkg: _PKG,
            process: _PROC,
            owner: ownerId,
            store: ownerStore,
            export: function (name, fn) {
                if (typeof fn !== 'function') throw new Error('sx.export 第二个参数必须是函数');
                _tables[ownerId][String(name)] = fn;
                _handlersDirty = true;
            },
            onUnload: function (fn) {
                if (typeof fn === 'function') {
                    _unloadHooks[ownerId].push(fn);
                }
            },
            call: function (action, args, timeoutMs, cb) {
                return _invokeHost(ownerId, ownerToken, action, args, timeoutMs, cb);
            },
            callSync: function (action, args, timeoutMs) {
                return _invokeHostSync(ownerId, ownerToken, action, args, timeoutMs);
            },
            emit: function (action, data) {
                return _emitHost(ownerId, ownerToken, action, data);
            },
            log: function (msg) {
                _log(ownerId, msg);
            },
            notify: function (text) {
                _sendEvent('notify', String(text));
            }
        });
    }

    // -------------------------------------------------------------------------
    // 属主脚本加载与热重载
    // -------------------------------------------------------------------------
    function _runUnloadHooks(ownerId) {
        var hooks = _unloadHooks[ownerId];
        if (!hooks || hooks.length === 0) return;
        for (var i = 0; i < hooks.length; i++) {
            try { hooks[i](); }
            catch (e) { _log(ownerId, 'onUnload error: ' + e); }
        }
        _unloadHooks[ownerId] = [];
    }

    function _loadOwnerEntry(entry) {
        if (!entry || !entry.owner || typeof entry.code !== 'string') return { ok: false, error: 'invalid entry' };
        var ownerId = String(entry.owner);
        var ownerToken = String(entry.ownerToken || '');
        _runUnloadHooks(ownerId);
        _tables[ownerId] = Object.create(null);
        _unloadHooks[ownerId] = [];
        try {
            var fn = new Function('sx', entry.code);
            fn(_createOwnerApi(ownerId, ownerToken));
            return { ok: true, owner: ownerId, handlers: Object.keys(_tables[ownerId]) };
        } catch (e) {
            var errMsg = String(e && e.stack ? (e + '\n' + e.stack) : e);
            _log(ownerId, 'frida ext error: ' + errMsg);
            return { ok: false, owner: ownerId, error: errMsg };
        }
    }

    function _reloadOwners(entries, replaceAll) {
        var list = Array.isArray(entries) ? entries : [];
        if (replaceAll) {
            var nextSet = Object.create(null);
            for (var i = 0; i < list.length; i++) {
                if (list[i] && list[i].owner) nextSet[String(list[i].owner)] = true;
            }
            var oldOwners = Object.keys(_tables);
            for (var j = 0; j < oldOwners.length; j++) {
                var o = oldOwners[j];
                if (!nextSet[o]) {
                    _runUnloadHooks(o);
                    delete _tables[o];
                    delete _unloadHooks[o];
                }
            }
        }
        var results = [];
        for (var k = 0; k < list.length; k++) {
            results.push(_loadOwnerEntry(list[k]));
        }
        _handlersDirty = true;
        _writeAliveNative();
        _trySendHello();
        return { reloaded: results.length, results: results };
    }

    // -------------------------------------------------------------------------
    // 内置系统指令 & 正向指令分发核心（ShortcutX -> 目标 App）
    // -------------------------------------------------------------------------
    var _builtins = {
        __ping: function () { return 'pong'; },
        __list: function (owner) {
            return (owner && _tables[owner]) ? Object.keys(_tables[owner]) : [];
        },
        __reload: function (_owner, args) {
            var payload = (args && args.length > 0) ? args[0] : null;
            if (!payload || typeof payload !== 'object') {
                throw new Error('__reload 缺少脚本包参数');
            }
            return _reloadOwners(payload.owners, !!payload.replaceAll);
        }
    };

    var _processCmd = (function () {
        var handledOrder = [];
        var handledSet = Object.create(null);
        var sentOutbox = [];

        function markHandled(id) {
            if (handledSet[id]) return false;
            handledSet[id] = true;
            handledOrder.push(id);
            if (handledOrder.length > 256) {
                var old = handledOrder.shift();
                delete handledSet[old];
            }
            return true;
        }

        function sendAck(id) {
            try {
                _sendBroadcast(_cfg.actionReply, {
                    pkg: _PKG,
                    token: _TOKEN,
                    id: id,
                    ack: true
                });
            } catch (e) {}
        }

        function sendReply(id, resp) {
            var tooLarge = resp.length > _INLINE_LIMIT;
            if (tooLarge) {
                var fileName = 'reply_' + id + '.json';
                var outPath = _OUTBOX + '/' + fileName;
                try {
                    _writeText(outPath, resp);
                    sentOutbox.push({ path: outPath, ts: Date.now() });
                } catch (eFile) {
                    _log('', 'reply file error: ' + eFile);
                }
                // 发送极小文件指针广播，让宿主精准单次读取，避免 250ms 轮询风暴
                try {
                    _sendBroadcast(_cfg.actionReply, {
                        pkg: _PKG,
                        token: _TOKEN,
                        id: id,
                        replyFile: fileName
                    });
                } catch (eSend) {
                    _log('', 'reply file-pointer broadcast error: ' + eSend);
                }
            } else {
                var sent = false;
                try {
                    sent = _sendBroadcast(_cfg.actionReply, {
                        pkg: _PKG,
                        token: _TOKEN,
                        id: id,
                        resp: resp
                    });
                } catch (eSend2) {
                    _log('', 'reply broadcast error: ' + eSend2);
                }
                // 仅当广播发送失败时才回退落盘，避免每次调用无谓写盘
                if (!sent) {
                    var fallbackPath = _OUTBOX + '/reply_' + id + '.json';
                    try {
                        _writeText(fallbackPath, resp);
                        sentOutbox.push({ path: fallbackPath, ts: Date.now() });
                    } catch (eFallback) {}
                }
            }
            var now = Date.now();
            while (sentOutbox.length > 0 && (now - sentOutbox[0].ts > 60000 || sentOutbox.length > 64)) {
                _posix.unlink(sentOutbox.shift().path);
            }
        }

        function encodeOk(id, result) {
            if (result === undefined) result = null;
            try { return JSON.stringify({ id: id, ok: true, result: result }); }
            catch (e2) { return JSON.stringify({ id: id, ok: true, result: String(result) }); }
        }

        function encodeErr(id, err) {
            return JSON.stringify({ id: id, ok: false, error: String(err && err.message ? err.message : err) });
        }

        return function (id, method, argsJson, owner) {
            id = String(id || '');
            if (!id || !markHandled(id)) return;
            _lastActivityMs = Date.now();
            var name = String(method || '');
            owner = String(owner || '');
            var args;
            try {
                args = JSON.parse(String(argsJson || '[]'));
                if (!Array.isArray(args)) args = [args];
            } catch (eArgs) {
                args = [];
            }
            var fn = null;
            var isBuiltin = false;
            if (name.indexOf('__') === 0 && Object.prototype.hasOwnProperty.call(_builtins, name)) {
                isBuiltin = true;
                fn = function () { return _builtins[name](owner, args); };
            } else if (owner
                && Object.prototype.hasOwnProperty.call(_tables, owner)
                && Object.prototype.hasOwnProperty.call(_tables[owner], name)) {
                fn = _tables[owner][name];
            }
            if (typeof fn !== 'function') {
                sendReply(id, JSON.stringify({ id: id, ok: false, error: '目标 App 内未注册处理函数: ' + name }));
                return;
            }
            // 先回 ACK：告知宿主指令已受理执行中，防止长耗时函数触发无意义 su 轮询风暴
            if (!isBuiltin) {
                sendAck(id);
            }
            try {
                _inExportDepth++;
                var result;
                try {
                    result = isBuiltin ? fn() : fn.apply(null, args);
                } finally {
                    _inExportDepth--;
                }
                if (result && typeof result.then === 'function') {
                    result.then(
                        function (val) { sendReply(id, encodeOk(id, val)); },
                        function (err) { sendReply(id, encodeErr(id, err)); }
                    );
                } else {
                    sendReply(id, encodeOk(id, result));
                }
            } catch (e) {
                sendReply(id, encodeErr(id, e));
            }
        };
    })();

    // -------------------------------------------------------------------------
    // 事件驱动主循环：Unix Domain Socket 0ms 唤醒 + 自适应低频兜底 + 心跳 + GC
    // -------------------------------------------------------------------------
    var _helloSent = false;
    var _lastPollErr = '';
    var _lastHelloTryMs = 0;
    var _lastAliveMs = 0;
    var _lastGcMs = 0;
    var _tickTimer = null;
    var INBOX_DIRTY = _INBOX + '/' + _cfg.dirtyFile;
    var CB_INBOX_DIRTY = _CB_INBOX + '/' + _cfg.dirtyFile;

    function _snapshotTables() {
        var out = {};
        var owners = Object.keys(_tables);
        for (var i = 0; i < owners.length; i++) {
            var o = owners[i];
            out[o] = Object.keys(_tables[o]);
        }
        return out;
    }

    function _countAllHandlers() {
        var n = 0;
        var owners = Object.keys(_tables);
        for (var i = 0; i < owners.length; i++) n += Object.keys(_tables[owners[i]]).length;
        return n;
    }

    function _writeAliveNative() {
        var payload = JSON.stringify({
            ts: Date.now(),
            pid: _posix.getpid(),
            pkg: _PKG,
            process: _PROC,
            dir: _DIR,
            tables: _snapshotTables()
        });
        _posix.writeAtomic(_DIR + '/alive.json', payload);
    }

    function _trySendHello() {
        try {
            var ok = _sendEvent('hello', JSON.stringify({
                pid: _posix.getpid(),
                process: _PROC,
                dir: _DIR,
                socketReady: _socketReady,
                tables: _snapshotTables()
            }));
            if (ok) {
                if (!_helloSent) {
                    _log('', 'bridge ready for ' + _PKG + ' (proc=' + _PROC
                        + ', handlers=' + _countAllHandlers() + ', ipc=' + (_socketReady ? 'unix-socket' : 'adaptive-poll') + ')');
                }
                _helloSent = true;
                _handlersDirty = false;
            }
        } catch (e) {}
    }

    function _drainInbox() {
        var list = _posix.listDir(_INBOX, 'cmd_', '.json');
        if (list.length === 0) return;
        list.sort();
        for (var j = 0; j < list.length; j++) {
            var fullPath = _INBOX + '/' + list[j];
            var txt = _posix.readAndUnlink(fullPath);
            if (!txt) continue;
            try {
                var req = JSON.parse(txt);
                if (req && String(req.token) === _TOKEN && req.id) {
                    _processCmd(
                        String(req.id),
                        String(req.method || ''),
                        String(req.argsJson || '[]'),
                        String(req.owner || '')
                    );
                }
            } catch (eCmd) {
                _log('', 'cmd parse error: ' + eCmd);
            }
        }
    }

    function _pollCallbackReplies(now) {
        if (_cbPendingCount <= 0) return;
        _posix.unlink(CB_INBOX_DIRTY);
        var keys = Object.keys(_cbPending);
        for (var i = 0; i < keys.length; i++) {
            var cid = keys[i];
            var entry = _cbPending[cid];
            if (!entry) continue;
            var raw = _posix.readAndUnlink(_CB_INBOX + '/reply_' + cid + '.json');
            if (raw !== null && raw.length > 0) {
                delete _cbPending[cid];
                _cbPendingCount = Math.max(0, _cbPendingCount - 1);
                var parsed;
                try { parsed = JSON.parse(raw); }
                catch (ep) { parsed = { id: cid, ok: false, error: '解析 ShortcutX 返回值失败: ' + ep }; }
                try { entry.resolve(parsed); } catch (er) {}
            } else if (now >= entry.deadline) {
                delete _cbPending[cid];
                _cbPendingCount = Math.max(0, _cbPendingCount - 1);
                try { entry.resolve({ id: cid, ok: false, error: '等待 ShortcutX 回调超时' }); } catch (er2) {}
            }
        }
    }

    function _gcOldFiles() {
        if (_cbPendingCount === 0) {
            _posix.unlink(CB_INBOX_DIRTY);
            var leftovers = _posix.listDir(_CB_INBOX, 'reply_', '.json');
            for (var i = 0; i < leftovers.length; i++) {
                _posix.unlink(_CB_INBOX + '/' + leftovers[i]);
            }
        }
    }

    function _handleWakeSignal() {
        _lastActivityMs = Date.now();
        try {
            _posix.unlink(INBOX_DIRTY);
            _drainInbox();
            _pollCallbackReplies(Date.now());
        } catch (e) {
            _log('', 'wake signal error: ' + e);
        }
    }

    function _startUnixSocketDoorbell() {
        if (!_IPC_SOCK || typeof Socket === 'undefined' || typeof Socket.listen !== 'function') return;
        try {
            _posix.unlink(_IPC_SOCK);
            Socket.listen({ family: 'unix', type: 'path', path: _IPC_SOCK }).then(function (listener) {
                _socketReady = true;
                function acceptNext() {
                    listener.accept().then(function (conn) {
                        try { conn.close(); } catch (ec) {}
                        _handleWakeSignal();
                        acceptNext();
                    }).catch(function () {
                        // listener closed or transient error; fallback timer remains active
                    });
                }
                acceptNext();
            }).catch(function (e) {
                _log('', 'unix socket doorbell unavailable, using adaptive poll: ' + e);
            });
        } catch (e2) {
            _log('', 'unix socket init error: ' + e2);
        }
    }

    function _scheduleTick(delayMs) {
        if (_tickTimer !== null) {
            clearTimeout(_tickTimer);
            _tickTimer = null;
        }
        _tickTimer = setTimeout(function () {
            _tickTimer = null;
            _tick();
        }, delayMs);
    }

    function _scheduleQuickCheck() {
        _scheduleTick(40);
    }

    function _computeNextDelay(now) {
        if (_cbPendingCount > 0) return _socketReady ? 200 : 40;
        if (!_helloSent || _handlersDirty) return 500;
        if (_socketReady) {
            // 事件驱动已就绪：稳态仅每 1500ms 低频检查一次（兼顾 Root 直写兜底与心跳）
            return 1500;
        }
        // 无 socket 降级：活跃后 3 秒内 40ms，空闲退避到 500ms，大幅降低后台唤醒
        return (now - _lastActivityMs < 3000) ? 40 : 500;
    }

    function _tick() {
        var now = Date.now();
        try {
            if (_posix.unlink(INBOX_DIRTY) === 0) {
                _lastActivityMs = now;
                _drainInbox();
            }
            if (_cbPendingCount > 0) {
                _pollCallbackReplies(now);
            }
            if ((!_helloSent || _handlersDirty) && (now - _lastHelloTryMs >= 500)) {
                _lastHelloTryMs = now;
                _trySendHello();
            }
            if (now - _lastAliveMs >= 10000) {
                _lastAliveMs = now;
                _writeAliveNative();
            }
            if (now - _lastGcMs >= 60000) {
                _lastGcMs = now;
                _gcOldFiles();
            }
        } catch (e2) {
            var m2 = String(e2 && e2.message ? e2.message : e2);
            if (m2 !== _lastPollErr) {
                _lastPollErr = m2;
                _log('', 'loop error: ' + m2);
            }
        }
        _scheduleTick(_computeNextDelay(Date.now()));
    }

    // -------------------------------------------------------------------------
    // 启动桥接并加载初始属主脚本
    // -------------------------------------------------------------------------
    _startUnixSocketDoorbell();

    if (Array.isArray(_initialOwners)) {
        for (var idx = 0; idx < _initialOwners.length; idx++) {
            _loadOwnerEntry(_initialOwners[idx]);
        }
    }

    setTimeout(function () {
        try { _writeAliveNative(); } catch (e) {}
        try { _trySendHello(); } catch (e) {}
        try { _drainInbox(); } catch (e) {}
        _tick();
    }, 30);
})(/*__SX_CONFIG__*/, /*__SX_OWNER_BUNDLE__*/);
