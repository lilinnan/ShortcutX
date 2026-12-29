// ==== ShortcutX Bidirectional Frida Bridge (Framed Full-Duplex Unix Socket Architecture) ====
// 运行在目标 App 进程内：libfrida-gadget.so (Frida 17) + frida-java-bridge 7.x（LGPL-2.0）
// 架构要点：
//   1. 私有外层闭包封装，不向 globalThis 暴露令牌、方法表或内部工具。
//   2. 进程内 Java (FridaRuntime) <-> JS (Gadget) 采用全双工长度前缀 JSON Unix Domain Socket 通信：
//      - 零 inbox / cb_inbox 磁盘 I/O，零 opendir / dirent 偏移量硬编码
//      - 零每次 RPC 的 Java.perform sendBroadcast 开销（统一由编译期 Java 端发送广播）
//   3. 支持按属主脚本增量热重载（replaceAll=false 时仅卸载并重载指定 owner，不干扰其他脚本）。
//   4. 每个脚本通过冻结的专属 sx 对象交互：sx.export / sx.emit / sx.call / sx.callSync / sx.store / sx.onUnload / sx.log / sx.notify

// 1. 注入 frida-java-bridge（全局挂载 Java，保持所有用户脚本的标准 Frida 用法）
try {
    (function () {
        /*__SX_JAVA_BRIDGE__*/
    })();
} catch (e) {
    try { console.log('[ShortcutX] frida-java-bridge load error: ' + e); } catch (ignored) {}
}

// 2. 私有闭包封装
(function (_cfg, _initialOwners) {
    'use strict';

    var _PKG = _cfg.pkg;
    var _PROC = _cfg.process || _PKG;
    var _TOKEN = _cfg.token;
    var _DIR = _cfg.dir;
    var _OUTBOX = _cfg.outboxDir;
    var _CB_INBOX = _cfg.cbInboxDir;
    var _STORE_DIR = _cfg.storeDir;
    var _IPC_SOCK = _cfg.ipcSocket;
    var _INLINE_LIMIT = _cfg.inlineLimit || 180000;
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
    // 最小化 POSIX 文件工具（仅用于 sx.store、alive.json、bridge.log 及 sx.callSync）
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
                    // Unique temp name prevents concurrent writers (multi-thread hooks, timers) from clobbering.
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
                    return renameFn(Memory.allocUtf8String(tmpPath), Memory.allocUtf8String(String(path))) === 0;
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
                            // Distinguish "empty file" from "too large" failure: return null (not '').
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
            },
            readAndUnlink: function (path) {
                var txt = this.readFile(path);
                if (txt !== null) this.unlink(path);
                return txt;
            },
            sleepMs: function (ms) {
                var sec = Math.max(1, ms | 0) / 1000.0;
                try {
                    if (typeof Thread !== 'undefined' && typeof Thread.sleep === 'function') {
                        Thread.sleep(sec);
                        return;
                    }
                } catch (e) {}
                var end = Date.now() + Math.max(1, ms | 0);
                while (Date.now() < end) {}
            }
        };
    })();

    var _pid = (typeof Process !== 'undefined' && typeof Process.id === 'number') ? Process.id : 0;
    var _tables = Object.create(null);
    var _unloadHooks = Object.create(null);
    var _cbPending = Object.create(null);
    var _idSeq = 0;
    var _inExportDepth = 0;

    // -------------------------------------------------------------------------
    // 全双工长度前缀 JSON Unix Domain Socket 通道（JS <-> FridaRuntime Java）
    // -------------------------------------------------------------------------
    var _activeConn = null;
    var _txQueue = [];
    var _txFlushing = false;
    var _listener = null;
    var _socketReady = false;
    // A-1: set by Java via {type:'transport', binder:true} when the host IBinder is active.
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
            if (o && o.type === 'event'
                && (o.eventType === 'log' || o.eventType === 'heartbeat')) return true;
        } catch (e) {}
        return false;
    }

    function _enqueueTx(json) {
        if (_txQueue.length >= 256) {
            // Prefer dropping low-value log/heartbeat frames; otherwise fall back to oldest.
            var dropIdx = -1;
            for (var i = 0; i < _txQueue.length; i++) {
                if (_isDroppableTx(_txQueue[i])) { dropIdx = i; break; }
            }
            if (dropIdx < 0) dropIdx = 0;
            _txQueue.splice(dropIdx, 1);
        }
        _txQueue.push(json);
    }

    function _flushTx() {
        if (_txFlushing || !_activeConn || _txQueue.length === 0) return;
        _txFlushing = true;
        var conn = _activeConn;
        // Peek head; only remove after the write completes so an in-flight frame survives reconnect.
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
            // Keep payload at queue head; it will be resent when the socket reconnects.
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
                        // Re-send hello whenever Java bridge connects / reconnects
                        _sendHello();
                        _flushTx();
                        acceptNext();
                    }).catch(function () {
                        // Reset state and automatically re-arm server instead of getting stuck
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

    function _writeAliveNative() {
        // With a live host IBinder (linkToDeath), alive.json is no longer needed as a liveness
        // fallback; skip the periodic flash write entirely.
        if (_binderTransport) return;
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
            try { _writeAliveNative(); } catch (e) {}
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
                + ', handlers=' + _countAllHandlers() + ', ipc=framed-unix-socket)');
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

    /**
     * Synchronous reverse RPC for legacy Java Hook call sites.
     * Sends the broadcast synchronously on the calling thread (so it does not depend on Frida's
     * async microtask queue) and waits for FridaRuntime to drop the reply into cb_inbox.
     */
    function _sendSyncCallbackBroadcast(owner, ownerToken, action, argsJson, callId, timeoutMs) {
        var ok = false;
        Java.perform(function () {
            var AT = Java.use('android.app.ActivityThread');
            var app = AT.currentApplication();
            if (app === null) return;
            var ctx = app.getApplicationContext();
            if (ctx === null) return;
            var Intent = Java.use('android.content.Intent');
            var i = Intent.$new('com.lilinnan.shortcutx.action.FRIDA_CALLBACK');
            i.setPackage(_cfg.shortcutxPkg);
            i.addFlags(32); // FLAG_INCLUDE_STOPPED_PACKAGES
            var putStr = i.putExtra.overload('java.lang.String', 'java.lang.String');
            putStr.call(i, 'pkg', _PKG);
            putStr.call(i, 'process', _PROC);
            putStr.call(i, 'token', _TOKEN);
            putStr.call(i, 'owner', String(owner));
            putStr.call(i, 'ownerToken', String(ownerToken));
            putStr.call(i, 'mode', 'call');
            putStr.call(i, 'action', String(action));
            putStr.call(i, 'callId', String(callId));
            i.putExtra.overload('java.lang.String', 'boolean').call(i, 'sync', true);
            i.putExtra.overload('java.lang.String', 'int').call(i, 'timeoutMs', timeoutMs | 0);
            if (argsJson.length > _INLINE_LIMIT) {
                var fileName = 'cb_' + callId + '.json';
                _posix.writeAtomic(_OUTBOX + '/' + fileName, argsJson);
                putStr.call(i, 'payloadFile', fileName);
            } else {
                putStr.call(i, 'args', argsJson);
            }
            ctx.sendBroadcast(i);
            ok = true;
        });
        return ok;
    }

    var _runtimeClass = undefined; // undefined = unresolved, null = not found
    function _resolveRuntimeClass() {
        if (_runtimeClass !== undefined) return _runtimeClass;
        var name = 'com.lilinnan.shortcutx.frida.FridaRuntime';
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

        // A-1: direct synchronous Binder transaction to ShortcutX (no broadcast, no cb_inbox polling).
        try {
            var binderResp = null;
            Java.perform(function () {
                var RT = _resolveRuntimeClass();
                if (RT === null) return;
                try {
                    var out = RT.callHostSync(
                        String(owner), String(ownerToken), act, argsJson, callId, to | 0);
                    if (out !== null && out !== undefined) binderResp = String(out);
                } catch (eCall) {
                    _log(owner, 'sx.callSync binder error: ' + eCall);
                }
            });
            if (binderResp !== null) {
                try { return JSON.parse(binderResp); }
                catch (eParseBinder) {
                    return { id: callId, ok: false, error: '解析 ShortcutX 返回值失败: ' + eParseBinder };
                }
            }
        } catch (eBinder) {}

        // Fallback for cross-user / no-Binder endpoints: legacy broadcast + cb_inbox file polling.
        try {
            if (!_sendSyncCallbackBroadcast(owner, ownerToken, act, argsJson, callId, to)) {
                return { id: callId, ok: false, error: '发送同步反向回调失败（Application 尚未就绪）' };
            }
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
        // 1) Syntax pre-compile first: on syntax error leave the previous script state untouched.
        var fn;
        try {
            fn = new Function('sx', entry.code);
        } catch (eSyntax) {
            var syntaxMsg = String(eSyntax && eSyntax.stack ? (eSyntax + '\n' + eSyntax.stack) : eSyntax);
            _log(ownerId, 'frida ext syntax error: ' + syntaxMsg);
            return { ok: false, owner: ownerId, error: syntaxMsg };
        }
        // 2) Tear down v1 BEFORE installing v2: sx.onUnload typically reverts Java hooks
        // (implementation = null / Interceptor.revert), which would otherwise rip out v2's hooks.
        _runUnloadHooks(ownerId);
        // 3) Execute v2 into a staging table; commit only if top-level execution succeeds.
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
            // v1 is already torn down and v2 failed midway: leave a clean unregistered state.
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
        _writeAliveNative();
        _sendHello();
        return { reloaded: results.length, replaceAll: !!replaceAll, results: results };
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
            return _reloadOwners(payload.owners, !!payload.replaceAll);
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
            // __reload also acknowledges before executing: it runs user onUnload() + new top-level code
            // which can exceed the host's 450ms fast-ack window and wrongly trigger Root fallback.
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
                if (result && typeof result.then === 'function') {
                    result.then(
                        function (val) { _sendFrame({ type: 'reply', id: id, resp: encodeOk(id, val) }); },
                        function (err) { _sendFrame({ type: 'reply', id: id, resp: encodeErr(id, err) }); }
                    );
                } else {
                    _sendFrame({ type: 'reply', id: id, resp: encodeOk(id, result) });
                }
            } catch (e) {
                _sendFrame({ type: 'reply', id: id, resp: encodeErr(id, e) });
            }
        };
    })();

    function _handleHostFrame(msg) {
        if (!msg || typeof msg !== 'object') return;
        if (msg.type === 'transport') {
            _binderTransport = !!msg.binder;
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
    // 启动全双工 Socket 服务并加载初始属主脚本
    // -------------------------------------------------------------------------
    _startUnixSocketServer();

    if (Array.isArray(_initialOwners)) {
        for (var idx = 0; idx < _initialOwners.length; idx++) {
            _loadOwnerEntry(_initialOwners[idx]);
        }
    }

    setTimeout(function () {
        try { _writeAliveNative(); } catch (e) {}
        if (_activeConn) _sendHello();
    }, 30);

    // 20s 心跳：经 Unix Socket 通知 Java -> 宿主刷新 lastSeenMs（远小于 35s 存活窗口），
    // 避免目标 App 空闲 35 秒后被误判离线。
    setInterval(function () {
        // Binder transport uses kernel linkToDeath for liveness; no heartbeat wakeups needed.
        if (_activeConn && !_binderTransport) {
            _sendFrame({ type: 'event', eventType: 'heartbeat', data: '' });
        }
    }, 20000);

    // 低频 60s 刷新 alive.json（仅作宿主重启后通过 su 重建元数据的兜底，极大降低闪存写放大）
    setInterval(function () {
        try { _writeAliveNative(); } catch (e) {}
    }, 60000);
})(/*__SX_CONFIG__*/, /*__SX_OWNER_BUNDLE__*/);
