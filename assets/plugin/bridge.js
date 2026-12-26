/*
 * 插件桥：Android WebView <-> Kotlin
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
(function (global) {
    'use strict';

    var pending = Object.create(null);
    var seq = 0;
    var loadedInfo = null;

    function post(obj) {
        if (global.JingTing && typeof global.JingTing.postMessage === 'function') {
            global.JingTing.postMessage(JSON.stringify(obj));
            return;
        }
        if (global.JingTing && typeof global.JingTing.post === 'function') {
            global.JingTing.post(JSON.stringify(obj));
            return;
        }
        // 兜底：ReactNativeWebView 风格
        if (global.ReactNativeWebView && global.ReactNativeWebView.postMessage) {
            global.ReactNativeWebView.postMessage(JSON.stringify(obj));
        }
    }

    function request(type, payload) {
        var id = 'q' + (++seq) + Date.now().toString(36);
        return new Promise(function (resolve, reject) {
            pending[id] = { resolve: resolve, reject: reject };
            post({ type: type, id: id, payload: payload || {} });
        });
    }

    /** Kotlin -> JS 入口：处理 reply / httpResult 回传 */
    function handleNative(message) {
        if (!message) return;
        var p = message.payload || {};
        if (message.type === 'reply') {
            var id = message.id || p.id;
            if (id && pending[id]) {
                var pend = pending[id];
                delete pending[id];
                if (p.error) pend.reject(new Error(p.error));
                else pend.resolve(p.result);
            }
            return;
        }
        if (message.type === 'httpResult') {
            var hid = message.id || p.id;
            if (hid && pending[hid]) {
                var h = pending[hid];
                delete pending[hid];
                if (p.error || message.error) h.reject(new Error(p.error || message.error));
                else h.resolve(p);
            }
        }
    }

    function load(source) {
        return request('load', { source: source }).then(function (info) {
            loadedInfo = info;
            return info;
        });
    }

    function call(method, args) {
        return request('call', { method: method, args: args || [] });
    }

    function search(query, page, type) {
        return call('search', [query, page || 1, type || 'music']);
    }

    function getMusicUrl(item) {
        return call('getMediaSource', [item, 'standard']).then(function (result) {
            if (!result) return null;
            if (typeof result === 'string') return result;
            if (result.url) return result.url;
            if (result.source) return result.source;
            const keys = Object.keys(result);
            for (var i = 0; i < keys.length; i++) {
                var v = result[keys[i]];
                if (typeof v === 'string' && /^https?:/.test(v)) return v;
                if (v && typeof v === 'object' && v.url) return v.url;
            }
            return null;
        });
    }

    function getLyric(item) {
        return call('getLyric', [item]).then(function (r) {
            if (!r) return '';
            if (typeof r === 'string') return r;
            return r.rawLrc || r.lrc || '';
        });
    }

    function getTopLists() {
        return call('getTopLists', []);
    }

    function getTopListDetail(item) {
        return call('getTopListDetail', [item, 1]);
    }

    function getComments(item, page) {
        return call('getMusicComments', [item, page || 1]).then(function (r) {
            return (r && r.data) || [];
        });
    }

    global.JingTingBridge = {
        load: load,
        call: call,
        request: request,
        search: search,
        getMusicUrl: getMusicUrl,
        getLyric: getLyric,
        getComments: getComments,
        getTopLists: getTopLists,
        getTopListDetail: getTopListDetail,
        onNative: handleNative,
        info: function () { return loadedInfo; },
    };
})(window);
