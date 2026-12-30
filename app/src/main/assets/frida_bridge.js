// ==== ShortcutX Bidirectional Frida Bridge (Unified 2-Hop Architecture) ====
// 运行在目标 App 进程内：libfrida-gadget.so (Frida 17) + frida-java-bridge 7.x（LGPL-2.0）
// 架构要点：
//   1. 本静态运行时不含任何令牌或用户代码，按 CRC 本地缓存复用；用户脚本与令牌经 s.sock 首帧 bootstrap 纯内存下发。
//   2. 进程内 Java (frida.target) <-> JS (Gadget) 唯一通道：全双工长度前缀 JSON Unix Domain Socket (s.sock)。
//   3. 跨进程 (Target Java <-> ShortcutX) 唯一通道：UID 鉴权的双向 Binder (+ 大载荷瞬时 PFD 管道)，
//      无广播回退、无 inbox/outbox/cb_inbox 文件信箱、无 20s 心跳、sx.callSync 零阻塞宿主 Binder 线程。
//   4. 每个属主脚本获得冻结的隔离 sx 命名空间：sx.export / sx.emit / sx.call / sx.callSync / sx.store / sx.onUnload / sx.log / sx.notify

// 1. 注入 frida-java-bridge（全局挂载 Java，保持所有用户脚本的标准 Frida 用法）
try {
    (function () {
        /*__SX_JAVA_BRIDGE__*/
    })();
} catch (e) {
    try { console.log('[ShortcutX] frida-java-bridge load error: ' + e); } catch (ignored) {}
}

// 2. 私有闭包封装（不向 globalThis 暴露任何内部状态）
(function (_cfg) {
    'use strict';

    var _PKG = _cfg.pkg;
    var _PROC = _cfg.process || _PKG;
    var _DIR = _cfg.dir;
    var _STORE_DIR = _cfg.storeDir;
    var _IPC_SOCK = _cfg.ipcSocket;
    var _MAX_FRAME = _cfg.maxFrameBytes || (16 * 1024 * 1024);

    // -------------------------------------------------------------------------
    // 纯 JS UTF-8 编解码（兼容 QuickJS / V8，不依赖 TextEncoder/TextDecoder）
    // -------------------------------------------------------------------------
    function _utf8Encode(str) {
        var s = String(str);
        var out = [];
        for (var i = 0; i < s.length; i++) {
            var c = s.charCodeAt(i);
            if (c < 0x80) {
                out.push(c);
            } else if (c < 0x800) {
                out.push(0xC0 | (c >> 6), 0x80 | (c & 0x3F));
            } else if (c >= 0xD800 && c <= 0xDBFF && i + 1 < s.length) {
                var c2 = s.charCodeAt(i + 1);
                if (c2 >= 0xDC00 && c2 <= 0xDFFF) {
                    var cp = ((c - 0xD800) << 10) + (c2 - 0xDC00) + 0x10000;
                    out.push(
                        0xF0 | (cp >> 18),
                        0x80 | ((cp >> 12) & 0x3F),
                        0x80 | ((cp >> 6) & 0x3F),
                        0x80 | (cp & 0x3F)
                    );
                    i++;
                    continue;
                }
                out.push(0xEF, 0xBF, 0xBD);
            } else {
                out.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 0x3F), 0x80 | (c & 0x3F));
            }
        }
        return new Uint8Array(out);
    }

    function _utf8Decode(bytes) {
        var u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
        var len = u8.length;
        var chunks = [];
        var part = '';
        var i = 0;
        while (i < len) {
            var b0 = u8[i++];
            if (b0 < 0x80) {
                part += String.fromCharCode(b0);
            } else if ((b0 & 0xE0) === 0xC0 && i < len) {
                part += String.fromCharCode(((b0 & 0x1F) << 6) | (u8[i++] & 0x3F));
            } else if ((b0 & 0xF0) === 0xE0 && i + 1 < len) {
                part += String.fromCharCode(
                    ((b0 & 0x0F) << 12) | ((u8[i++] & 0x3F) << 6) | (u8[i++] & 0x3F)
                );
            } else if ((b0 & 0xF8) === 0xF0 && i + 2 < len) {
                var cp = ((b0 & 0x07) << 18)
                    | ((u8[i++] & 0x3F) << 12)
                    | ((u8[i++] & 0x3F) << 6)
                    | (u8[i++] & 0x3F);
                cp -= 0x10000;
                part += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
            } else {
                part += '\uFFFD';
            }
            if (part.length >= 4096) {
                chunks.push(part);
                part = '';
            }
        }
        if (part.length > 0) chunks.push(part);
        return chunks.length === 1 ? chunks[0] : chunks.join('');
    }

    // -------------------------------------------------------------------------
    // 最小化 POSIX 文件工具（仅用于 sx.store、alive.json、bridge.log 与 s.sock 清理）
    // -------------------------------------------------------------------------
    var _posix = (function () {
        var inited = false;
        var openFn = null, readFn = null, writeFn = null, closeFn = null;
        var lseekFn = null, unlinkFn = null, renameFn = null, strlenFn = null;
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
                var pl = resolve('lseek'), pu = resolve('unlink'), prn = resolve('rename'), ps = resolve('strlen');
                if (po) openFn = new NativeFunction(po, 'int', ['pointer', 'int', 'int']);
                if (pr) readFn = new NativeFunction(pr, 'long', ['int', 'pointer', 'size_t']);
                if (pw) writeFn = new NativeFunction(pw, 'long', ['int', 'pointer', 'size_t']);
                if (pc) closeFn = new NativeFunction(pc, 'int', ['int']);
                if (pl) lseekFn = new NativeFunction(pl, 'int64', ['int', 'int64', 'int']);
                if (pu) unlinkFn = new NativeFunction(pu, 'int', ['pointer']);
                if (prn) renameFn = new NativeFunction(prn, 'int', ['pointer', 'pointer']);
                if (ps) strlenFn = new NativeFunction(ps, 'size_t', ['pointer']);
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
            return _utf8Encode(str).length;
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
                    var tmpPath = String(path) + '.' + _newId('tmp') + '.tmp';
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
                    if (renameFn(Memory.allocUtf8String(tmpPath), Memory.allocUtf8String(String(path))) !== 0) {
                        if (unlinkFn) unlinkFn(Memory.allocUtf8String(tmpPath));
                        return false;
                    }
                    return true;
                } catch (e) {
                    return false;
                }
            },
            readFile: function (path) {
                try {
                    if (!init() || !readFn || !closeFn || !lseekFn) return null;
                    var fd = openFn(Memory.allocUtf8String(String(path)), 0, 0);
                    if (fd < 0) return null;
                    try {
                        var size = Number(lseekFn(fd, 0, 2));
                        if (size <= 0) return '';
                        if (size > _MAX_FRAME) {
                            try { this.log('[err] readFile too large (' + size + ' > ' + _MAX_FRAME + '): ' + path); } catch (eLog) {}
                            return null;
                        }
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
            }
        };
    })();

    var _pid = (typeof Process !== 'undefined' && typeof Process.id === 'number') ? Process.id : 0;
    var _tables = Object.create(null);
    var _unloadHooks = Object.create(null);
    var _cbPending = Object.create(null);
    var _idSeq = 0;
    var _inExportDepth = 0;
    var _bootstrapped = false;

    // -------------------------------------------------------------------------
    // 全双工长度前缀 JSON Unix Domain Socket 通道（JS <-> FridaSocketBridge）
    // -------------------------------------------------------------------------
    var _activeConn = null;
    var _txQueue = [];
    var _txFlushing = false;
    var _listener = null;
    var _socketReady = false;
    var _binderTransport = false;

    function _newId(prefix) {
        _idSeq = (_idSeq + 1) & 0x7fffffff;
        var r = Math.floor(Math.random() * 0x100000000).toString(16);
        return (prefix || 'c') + '_' + Date.now().toString(36) + '_' + _idSeq.toString(36) + '_' + r;
    }

    function _buildFrameBuffer(jsonStr) {
        var body = _utf8Encode(jsonStr);
        var len = body.length;
        var frame = new Uint8Array(4 + len);
        frame[0] = (len >>> 24) & 0xFF;
        frame[1] = (len >>> 16) & 0xFF;
        frame[2] = (len >>> 8) & 0xFF;
        frame[3] = len & 0xFF;
        frame.set(body, 4);
        return frame.buffer;
    }

    function _writeBuffer(output, buf) {
        if (typeof output.writeAll === 'function') {
            return output.writeAll(buf);
        }
        var total = buf.byteLength;
        var off = 0;
        function step() {
            if (off >= total) return Promise.resolve();
            var slice = off === 0 ? buf : buf.slice(off);
            return output.write(slice).then(function (n) {
                if (!n || n <= 0) throw new Error('socket write closed');
                off += n;
                return step();
            });
        }
        return step();
    }

    function _isDroppableTx(json) {
        try {
            var o = JSON.parse(json);
            if (o && o.type === 'log') return true;
            if (o && o.type === 'event' && o.eventType === 'log') return true;
        } catch (e) {}
        return false;
    }

    function _enqueueTx(json) {
        if (_txQueue.length >= 256) {
            var start = (_txFlushing && _txQueue.length > 1) ? 1 : 0;
            var dropIdx = -1;
            for (var i = start; i < _txQueue.length; i++) {
                if (_isDroppableTx(_txQueue[i])) { dropIdx = i; break; }
            }
            if (dropIdx < 0) dropIdx = start;
            _txQueue.splice(dropIdx, 1);
        }
        _txQueue.push(json);
    }

    function _flushTx() {
        if (_txFlushing || !_activeConn || _txQueue.length === 0) return;
        _txFlushing = true;
        var conn = _activeConn;
        var payload = _txQueue[0];
        var buf = _buildFrameBuffer(payload);
        _writeBuffer(conn.output, buf).then(function () {
            if (_activeConn !== conn) return;
            if (_txQueue.length > 0 && _txQueue[0] === payload) {
                _txQueue.shift();
            }
            _txFlushing = false;
            if (_txQueue.length > 0) {
                _flushTx();
            }
        }).catch(function () {
            if (_activeConn !== conn) return;
            _txFlushing = false;
            try { conn.close(); } catch (e) {}
            _activeConn = null;
        });
    }

    function _sendFrame(obj) {
        var json;
        try { json = JSON.stringify(obj); } catch (e) { return false; }
        _enqueueTx(json);
        _flushTx();
        return true;
    }

    function _readExact(input, size) {
        if (typeof input.readAll === 'function') {
            return input.readAll(size);
        }
        var out = new Uint8Array(size);
        var off = 0;
        function step() {
            if (off >= size) return Promise.resolve(out.buffer);
            return input.read(size - off).then(function (ab) {
                if (!ab || ab.byteLength === 0) throw new Error('EOF');
                var chunk = new Uint8Array(ab);
                out.set(chunk, off);
                off += chunk.length;
                return step();
            });
        }
        return step();
    }

    function _startReadLoop(conn) {
        function nextFrame() {
            if (_activeConn !== conn) return;
            _readExact(conn.input, 4).then(function (hdrBuf) {
                if (_activeConn !== conn) return;
                var h = new Uint8Array(hdrBuf);
                var len = ((h[0] << 24) | (h[1] << 16) | (h[2] << 8) | h[3]) >>> 0;
                if (len === 0 || len > _MAX_FRAME) {
                    throw new Error('invalid frame len: ' + len);
                }
                return _readExact(conn.input, len);
            }).then(function (bodyBuf) {
                if (!bodyBuf || _activeConn !== conn) return;
                var raw = _utf8Decode(bodyBuf);
                try {
                    _handleHostFrame(JSON.parse(raw));
                } catch (ep) {
                    _log('', 'host frame parse error: ' + ep);
                }
                nextFrame();
            }).catch(function () {
                if (_activeConn === conn) {
                    _activeConn = null;
                    try { conn.close(); } catch (ec) {}
                }
            });
        }
        nextFrame();
    }

    function _startUnixSocketServer() {
        if (!_IPC_SOCK || typeof Socket === 'undefined' || typeof Socket.listen !== 'function') {
            _posix.log('[err] Socket.listen unavailable in this Frida runtime');
            return;
        }
        try {
            if (_listener) {
                try { _listener.close(); } catch (ec) {}
                _listener = null;
            }
            _posix.unlink(_IPC_SOCK);
            Socket.listen({ family: 'unix', type: 'path', path: _IPC_SOCK }).then(function (listener) {
                _listener = listener;
                _socketReady = true;
                function acceptNext() {
                    listener.accept().then(function (conn) {
                        if (_activeConn && _activeConn !== conn) {
                            try { _activeConn.close(); } catch (eOld) {}
                        }
                        _activeConn = conn;
                        _txFlushing = false;
                        _startReadLoop(conn);
                        if (_bootstrapped) {
                            _sendHello();
                        }
                        _flushTx();
                        acceptNext();
                    }).catch(function () {
                        _socketReady = false;
                        if (_listener === listener) {
                            _listener = null;
                            try { listener.close(); } catch (eClose) {}
                            setTimeout(_startUnixSocketServer, 500);
                        }
                    });
                }
                acceptNext();
            }).catch(function (e) {
                _socketReady = false;
                _posix.log('[err] Socket.listen failed on ' + _IPC_SOCK + ': ' + e);
                setTimeout(_startUnixSocketServer, 1000);
            });
        } catch (e2) {
            _socketReady = false;
            _posix.log('[err] Socket.listen init error: ' + e2);
            setTimeout(_startUnixSocketServer, 1000);
        }
    }

    function _log(owner, msg) {
        var prefix = owner ? ('[' + owner + '] ') : '';
        var text = prefix + String(msg);
        try { console.log('[ShortcutX] ' + text); } catch (e) {}
        if (_activeConn) {
            _sendFrame({ type: 'log', text: text });
        } else {
            _posix.log('[log] ' + text);
        }
    }

    function _sendEvent(type, data) {
        return _sendFrame({
            type: 'event',
            eventType: String(type),
            data: String(data === undefined ? '' : data)
        });
    }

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

    function _writeAliveNative(force) {
        if (_binderTransport && !force) return;
        var payload = JSON.stringify({
            ts: Date.now(),
            pid: _pid,
            pkg: _PKG,
            process: _PROC,
            dir: _DIR,
            tables: _snapshotTables()
        });
        _posix.writeAtomic(_DIR + '/alive.json', payload);
    }

    var _helloLogged = false;
    var _syncTablesTimer = null;
    function _scheduleTablesSync() {
        if (_syncTablesTimer !== null) {
            clearTimeout(_syncTablesTimer);
        }
        _syncTablesTimer = setTimeout(function () {
            _syncTablesTimer = null;
            try { _writeAliveNative(true); } catch (e) {}
            if (_activeConn) _sendHello();
        }, 300);
    }

    function _sendHello() {
        var ok = _sendEvent('hello', JSON.stringify({
            pid: _pid,
            process: _PROC,
            dir: _DIR,
            framedSocket: true,
            socketReady: _socketReady,
            tables: _snapshotTables()
        }));
        if (ok && !_helloLogged) {
            _helloLogged = true;
            _log('', 'bridge ready for ' + _PKG + ' (proc=' + _PROC
                + ', handlers=' + _countAllHandlers() + ', ipc=binder+unix-socket)');
        }
    }

    // -------------------------------------------------------------------------
    // 反向回调核心（目标 App -> ShortcutX）
    // -------------------------------------------------------------------------
    function _normalizeArgs(args) {
        if (args === undefined || args === null) return [];
        if (Array.isArray(args)) return args;
        return [args];
    }

    function _emitHost(owner, ownerToken, action, data) {
        try {
            var act = String(action || '').trim();
            if (!act) return false;
            var arr = data === undefined ? [] : [data];
            var argsJson;
            try { argsJson = JSON.stringify(arr); } catch (e) { argsJson = '[]'; }
            return _sendFrame({
                type: 'callback',
                owner: String(owner),
                ownerToken: String(ownerToken),
                mode: 'emit',
                sync: false,
                action: act,
                callId: _newId('e'),
                timeoutMs: 0,
                argsJson: argsJson
            });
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

        var p = new Promise(function (resolve) {
            if (!act) {
                resolve({ id: callId, ok: false, error: '回调方法名不能为空' });
                return;
            }
            var argsJson;
            try { argsJson = JSON.stringify(_normalizeArgs(args)); } catch (e) { argsJson = '[]'; }

            var timer = setTimeout(function () {
                if (_cbPending[callId]) {
                    delete _cbPending[callId];
                    resolve({ id: callId, ok: false, error: '等待 ShortcutX 回调超时 (' + to + 'ms)' });
                }
            }, to);

            _cbPending[callId] = { resolve: resolve, timer: timer };
            var sent = _sendFrame({
                type: 'callback',
                owner: String(owner),
                ownerToken: String(ownerToken),
                mode: 'call',
                sync: false,
                action: act,
                callId: callId,
                timeoutMs: to,
                argsJson: argsJson
            });
            if (!sent) {
                clearTimeout(timer);
                delete _cbPending[callId];
                resolve({ id: callId, ok: false, error: '发送反向回调帧失败' });
            }
        });
        if (typeof cb === 'function') {
            p.then(function (r) {
                try { cb(r); } catch (eCb) { _log(owner, 'sx.call cb error: ' + eCb); }
            });
        }
        return p;
    }

    var _runtimeClass = undefined;
    function _resolveRuntimeClass() {
        if (_runtimeClass !== undefined) return _runtimeClass;
        var name = 'com.lilinnan.shortcutx.frida.target.FridaRuntime';
        try {
            _runtimeClass = Java.use(name);
            return _runtimeClass;
        } catch (e1) {}
        try {
            var loaders = Java.enumerateClassLoadersSync();
            for (var i = 0; i < loaders.length; i++) {
                try {
                    var cf = Java.ClassFactory.get(loaders[i]);
                    var cls = cf.use(name);
                    if (cls !== null && cls !== undefined) {
                        _runtimeClass = cls;
                        return cls;
                    }
                } catch (e2) {}
            }
        } catch (e3) {}
        _runtimeClass = null;
        return null;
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
        try {
            Java.perform(function () {
                var Looper = Java.use('android.os.Looper');
                var cur = Looper.myLooper();
                var main = Looper.getMainLooper();
                if (cur !== null && main !== null && cur.equals(main)) {
                    _log(owner, '[WARN] sx.callSync 正在主线程调用，会阻塞 UI 甚至触发 ANR；请改到子线程调用或改用异步 sx.call');
                }
            });
        } catch (eWarn) {}
        var argsJson;
        try { argsJson = JSON.stringify(_normalizeArgs(args)); } catch (e) { argsJson = '[]'; }

        var binderResp = null;
        try {
            Java.perform(function () {
                var RT = _resolveRuntimeClass();
                if (RT === null) return;
                var out = RT.callHostSync(
                    String(owner), String(ownerToken), act, argsJson, callId, to | 0);
                if (out !== null && out !== undefined) binderResp = String(out);
            });
        } catch (eCall) {
            return { id: callId, ok: false, error: 'sx.callSync 调用失败: ' + eCall };
        }
        if (binderResp === null) {
            return { id: callId, ok: false, error: '无法定位 FridaRuntime 桥接类，同步回调不可用' };
        }
        try {
            return JSON.parse(binderResp);
        } catch (eParse) {
            return { id: callId, ok: false, error: '解析 ShortcutX 返回值失败: ' + eParse };
        }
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
                return _posix.writeAtomic(storePath, JSON.stringify(load()));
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
                _scheduleTablesSync();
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
    // 属主脚本加载与增量/全量热重载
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

    function _unloadOwner(ownerId) {
        _runUnloadHooks(ownerId);
        delete _tables[ownerId];
        delete _unloadHooks[ownerId];
    }

    function _loadOwnerEntry(entry) {
        if (!entry || !entry.owner) return { ok: false, error: 'invalid entry' };
        var ownerId = String(entry.owner);
        if (entry.remove) {
            _unloadOwner(ownerId);
            return { ok: true, owner: ownerId, removed: true, handlers: [] };
        }
        if (typeof entry.code !== 'string') return { ok: false, owner: ownerId, error: 'invalid code' };
        var ownerToken = String(entry.ownerToken || '');
        var fn;
        try {
            fn = new Function('sx', entry.code);
        } catch (eSyntax) {
            var syntaxMsg = String(eSyntax && eSyntax.stack ? (eSyntax + '\n' + eSyntax.stack) : eSyntax);
            _log(ownerId, 'frida ext syntax error: ' + syntaxMsg);
            return { ok: false, owner: ownerId, error: syntaxMsg };
        }
        _runUnloadHooks(ownerId);
        var stagingTables = Object.create(null);
        var stagingHooks = [];
        _tables[ownerId] = stagingTables;
        _unloadHooks[ownerId] = stagingHooks;
        try {
            fn(_createOwnerApi(ownerId, ownerToken));
        } catch (e) {
            for (var i = 0; i < stagingHooks.length; i++) {
                try { stagingHooks[i](); }
                catch (eUnload) { _log(ownerId, 'staging onUnload error: ' + eUnload); }
            }
            _tables[ownerId] = Object.create(null);
            _unloadHooks[ownerId] = [];
            var errMsg = String(e && e.stack ? (e + '\n' + e.stack) : e);
            _log(ownerId, 'frida ext error: ' + errMsg);
            return { ok: false, owner: ownerId, error: errMsg };
        }
        return { ok: true, owner: ownerId, handlers: Object.keys(_tables[ownerId]) };
    }

    function _reloadOwners(entries, replaceAll) {
        var list = Array.isArray(entries) ? entries : [];
        if (replaceAll) {
            var nextSet = Object.create(null);
            for (var i = 0; i < list.length; i++) {
                if (list[i] && list[i].owner && !list[i].remove) nextSet[String(list[i].owner)] = true;
            }
            var oldOwners = Object.keys(_tables);
            for (var j = 0; j < oldOwners.length; j++) {
                var o = oldOwners[j];
                if (!nextSet[o]) _unloadOwner(o);
            }
        }
        var results = [];
        for (var k = 0; k < list.length; k++) {
            results.push(_loadOwnerEntry(list[k]));
        }
        _writeAliveNative(true);
        _sendHello();
        var allOk = true;
        var errs = [];
        for (var r = 0; r < results.length; r++) {
            if (!results[r] || results[r].ok === false) {
                allOk = false;
                errs.push((results[r] && results[r].owner ? results[r].owner + ': ' : '') +
                    String((results[r] && results[r].error) || '加载失败'));
            }
        }
        var out = { ok: allOk, reloaded: results.length, replaceAll: !!replaceAll, results: results };
        if (!allOk) out.error = errs.join('; ');
        return out;
    }

    // -------------------------------------------------------------------------
    // 内置系统指令 & 正向/反向帧路由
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
            var owner = String(_owner || '');
            var entries = Array.isArray(payload.owners) ? payload.owners : [];
            var replaceAll = !!payload.replaceAll;
            if (owner !== '__system') {
                var own = [];
                for (var i = 0; i < entries.length; i++) {
                    var e = entries[i];
                    if (e && String(e.owner || '') === owner && owner.length > 0) own.push(e);
                }
                entries = own;
                replaceAll = false;
            }
            return _reloadOwners(entries, replaceAll);
        }
    };

    var _processCmd = (function () {
        var handledOrder = [];
        var handledSet = Object.create(null);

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
                _sendFrame({
                    type: 'reply',
                    id: id,
                    resp: JSON.stringify({ id: id, ok: false, error: '目标进程 [' + _PROC + '] 内未注册处理函数: ' + name })
                });
                return;
            }
            if (!isBuiltin || name === '__reload') {
                _sendFrame({ type: 'ack', id: id });
            }
            try {
                _inExportDepth++;
                var result;
                try {
                    result = isBuiltin ? fn() : fn.apply(null, args);
                } finally {
                    _inExportDepth--;
                }
                function sendResult(val) {
                    if (isBuiltin && name === '__reload' && val && val.ok === false) {
                        var failResp = {
                            id: id,
                            ok: false,
                            error: String(val.error || '热重载失败'),
                            result: val
                        };
                        try {
                            _sendFrame({ type: 'reply', id: id, resp: JSON.stringify(failResp) });
                        } catch (eSer) {
                            _sendFrame({ type: 'reply', id: id, resp: encodeErr(id, val.error || '热重载失败') });
                        }
                        return;
                    }
                    _sendFrame({ type: 'reply', id: id, resp: encodeOk(id, val) });
                }
                if (result && typeof result.then === 'function') {
                    result.then(
                        function (val) { sendResult(val); },
                        function (err) { _sendFrame({ type: 'reply', id: id, resp: encodeErr(id, err) }); }
                    );
                } else {
                    sendResult(result);
                }
            } catch (e) {
                _sendFrame({ type: 'reply', id: id, resp: encodeErr(id, e) });
            }
        };
    })();

    function _handleHostFrame(msg) {
        if (!msg || typeof msg !== 'object') return;
        if (msg.type === 'bootstrap') {
            if (_bootstrapped) {
                _sendHello();
                return;
            }
            _bootstrapped = true;
            var list = Array.isArray(msg.owners) ? msg.owners : [];
            for (var idx = 0; idx < list.length; idx++) {
                _loadOwnerEntry(list[idx]);
            }
            try { _writeAliveNative(true); } catch (eAlive) {}
            _sendHello();
        } else if (msg.type === 'transport') {
            var wasBinder = _binderTransport;
            _binderTransport = !!msg.binder;
            if (wasBinder && !_binderTransport) {
                try { _writeAliveNative(true); } catch (eDown) {}
            }
        } else if (msg.type === 'cmd') {
            _processCmd(msg.id, msg.method, msg.argsJson, msg.owner);
        } else if (msg.type === 'cb_reply') {
            var cid = String(msg.callId || '');
            var entry = _cbPending[cid];
            if (!entry) return;
            delete _cbPending[cid];
            clearTimeout(entry.timer);
            var parsed;
            try { parsed = JSON.parse(String(msg.resp || '{}')); }
            catch (ep) { parsed = { id: cid, ok: false, error: '解析 ShortcutX 返回值失败: ' + ep }; }
            try { entry.resolve(parsed); } catch (er) {}
        }
    }

    // -------------------------------------------------------------------------
    // 启动全双工 Socket 服务，等待 Java 侧通过首帧 bootstrap 注入内存属主脚本
    // -------------------------------------------------------------------------
    _startUnixSocketServer();

    // 仅在宿主断开（_binderTransport === false）时 60s 低频刷新 alive.json 兜底
    setInterval(function () {
        try { _writeAliveNative(false); } catch (e) {}
    }, 60000);
})(/*__SX_CONFIG__*/);
