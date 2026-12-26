/*
 * 沙箱宿主页面：把插件代码注入隐藏 iframe，并在原生与 iframe 之间转发消息。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
(function (global) {
    'use strict';

    var frame = document.getElementById('sandbox');
    var pending = Object.create(null);
    var seq = 0;
    var ready = false;
    var queued = [];

    function post(message) {
        if (global.JingTing && global.JingTing.postMessage) {
            global.JingTing.postMessage(JSON.stringify(message));
        } else if (global.JingTing && global.JingTing.post) {
            global.JingTing.post(JSON.stringify(message));
        }
    }

    function sendToFrame(message) {
        if (!frame.contentWindow) return;
        frame.contentWindow.postMessage(message, '*');
    }

    function flushQueue() {
        while (queued.length) sendToFrame(queued.shift());
    }

    /** 把 sandbox.js 注入隐藏 iframe（about:blank 无法用 script src 加载） */
    function injectSandbox(source) {
        var doc = frame.contentDocument;
        if (!doc) return false;
        try {
            var script = doc.createElement('script');
            script.textContent = source;
            doc.body.appendChild(script);
            return true;
        } catch (e) { return false; }
    }

    // iframe 内的沙箱发来的 HTTP 请求 / 回复
    global.addEventListener('message', function (event) {
        var data = event.data;
        if (!data || typeof data !== 'object') return;
        var source = event.source;
        if (source !== frame.contentWindow) return;

        if (data.type === 'http') {
            post({ type: 'http', id: data.id, payload: data.payload });
            return;
        }
        if (data.type === 'reply') {
            // 必须把 id 带回去，Kotlin 才能把回包对应到 pending 请求。
            // 沙箱报错时发的是 {type:'reply', id, error}（没有 payload），error 也要转发，
            // 否则 Kotlin 侧拿不到失败原因，界面会一直卡在"搜索中…"。
            var m = { type: 'reply', id: data.id, payload: data.payload };
            if (data.error !== undefined) m.error = data.error;
            post(m);
            return;
        }
        if (data.type === 'ready') {
            ready = true;
            flushQueue();
            post({ type: 'ready', payload: data.payload });
        }
    });

    /** Kotlin 调用入口：注入插件源码 / 调用方法 / 回传 HTTP 结果 */
    global.JingTingHost = {
        load: function (source) {
            var msg = { type: 'load', id: 'load-' + (++seq), payload: { source: source } };
            if (ready) sendToFrame(msg); else queued.push(msg);
        },
        call: function (id, method, args) {
            var msg = { type: 'call', id: id, payload: { method: method, args: args } };
            if (ready) sendToFrame(msg); else queued.push(msg);
        },
        onNative: function (message) {
            if (!message) return;
            var forward = function (msg) {
                if (ready) sendToFrame(msg); else queued.push(msg);
            };
            // 原生 -> 沙箱：load / call / httpResult / reply 一律转发
            if (message.type === 'load') {
                forward({ type: 'load', id: message.id || ('load-' + (++seq)),
                          payload: { source: (message.payload && message.payload.source) || message.source || '' } });
                return;
            }
            if (message.type === 'call') {
                var p = message.payload || {};
                forward({ type: 'call', id: message.id, payload: { method: p.method || message.method, args: message.args || p.args || [] } });
                return;
            }
            if (message.type === 'httpResult') {
                // 必须保留 id，沙箱按 id 认领各自的 HTTP 响应
                forward({ type: 'httpResult', id: message.id, payload: message.payload });
                return;
            }
            if (message.type === 'reply') {
                forward({ type: 'reply', id: message.id, payload: message.payload });
                return;
            }
        },
        postReady: function () {
            post({ type: 'ready' });
        },
    };

    // iframe 是 about:blank，必须把 sandbox.js 的文本注入进去才能执行。
    // 注意：beforeload 时 iframe 已经可访问 contentDocument，不需要等 load 事件，
    // 否则会与宿主 post ready 形成死锁。
    function bootSandbox() {
        // 沙箱源码内联在 host.html 的 #sandbox-src 里，避免额外请求失败
        var el = document.getElementById('sandbox-src');
        if (el && el.textContent) { injectSandbox(el.textContent); return; }
        try {
            var xhr = new XMLHttpRequest();
            xhr.open('GET', 'sandbox.js', true);
            xhr.onload = function () {
                if (xhr.status === 0 || xhr.status === 200) injectSandbox(xhr.responseText);
            };
            xhr.send();
        } catch (e) { }
    }
    if (frame.contentDocument && frame.contentDocument.body) bootSandbox();
    else frame.addEventListener('load', bootSandbox);

    // 不要在这里无条件上报 ready：沙箱还没真正执行时原生会以为已就绪，
    // 之后所有调用都发给空的 iframe → 永远没有回包。ready 由沙箱自己发（见上）。
})(window);
