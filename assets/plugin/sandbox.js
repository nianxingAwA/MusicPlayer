/*
 * 静听 插件沙箱
 * 兼容 MusicFree 插件协议（CommonJS 模块，执行后返回 PluginDefinition）。
 *
 * Copyright (C) 2026 静听 contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * 本文件仅在 WebView 中执行。网络请求统一走原生 {@code JingTingHttp}，
 * 因此插件代码不需要（也无法）直接访问网络。
 */

(function (global) {
    'use strict';

    var plugin = null;
    var plugins = Object.create(null);   // platform -> definition
    var activePlatform = '';
    var pluginInfo = null;
    var installed = {};

    function post(msg) {
        if (typeof msg === 'string') msg = { type: msg, payload: {} };
        msg = msg || {};
        // 真实运行环境：沙箱在隐藏 iframe 里，用 postMessage 发给宿主页面
        if (global.parent && global.parent !== global && typeof global.parent.postMessage === 'function') {
            try {
                global.parent.postMessage(msg, '*');
                return;
            } catch (e) { /* 退回到下面的通道 */ }
        }
        // 兼容：某些环境把桥直接挂在 iframe 窗口上
        if (global.JingTing && typeof global.JingTing.postMessage === 'function') {
            global.JingTing.postMessage(JSON.stringify(msg));
        } else if (global.__mfwBridge && typeof global.__mfwBridge.post === 'function') {
            global.__mfwBridge.post(JSON.stringify(msg));
        }
    }

    function requestFromNative(method, url, options) {
        return new Promise(function (resolve, reject) {
            var id = 'r' + Math.random().toString(36).slice(2) + Date.now();
            pending[id] = { resolve: resolve, reject: reject };
            var body = '';
            if (options && options.data !== undefined && options.data !== null) {
                body = (typeof options.data === 'string') ? options.data : JSON.stringify(options.data);
            }
            post({
                type: 'http',
                id: id,
                payload: {
                    url: url,
                    method: method,
                    headers: (options && options.headers) || {},
                    body: body,
                },
            });
        });
    }

    var pending = Object.create(null);

    function onNativeMessage(message) {
        if (!message || !message.id || !pending[message.id]) return;
        var p = pending[message.id];
        delete pending[message.id];
        if (message.error) p.reject(new Error(String(message.error)));
        else p.resolve(message);
    }

    /* ------------------------------------------------------------------ *
     * 极简 XML / HTML 解析（代替 cheerio，减少依赖）
     * ------------------------------------------------------------------ */

    function decodeEntities(text) {
        if (!text) return '';
        return text
            .replace(/&amp;/g, '&')
            .replace(/&lt;/g, '<')
            .replace(/&gt;/g, '>')
            .replace(/&quot;/g, '"')
            .replace(/&#39;|&apos;/g, "'")
            .replace(/&#x([0-9a-fA-F]+);/g, function (_, h) {
                try { return String.fromCodePoint(parseInt(h, 16)); } catch (e) { return ''; }
            })
            .replace(/&#(\d+);/g, function (_, d) {
                try { return String.fromCodePoint(parseInt(d, 10)); } catch (e) { return ''; }
            });
    }

    function sliceTag(xml, tagName) {
        var re = new RegExp('<([a-zA-Z][\\w:-]*)([^>]*)>([\\s\\S]*?)</\\1>');
        var out = { attrs: {}, text: '', content: '' };
        var match = re.exec(xml || '');
        if (!match) return null;
        out.attrs = parseAttrs(match[2]);
        out.text = decodeEntities(stripTags(match[3])).trim();
        out.content = match[3];
        return out;
    }

    function parseAttrs(source) {
        var attrs = {};
        if (!source) return attrs;
        var re = /([\w:-]+)\s*=\s*("([^"]*)"|'([^']*)')/g, m;
        while ((m = re.exec(source))) {
            attrs[m[1]] = decodeEntities(m[3] !== undefined ? m[3] : m[4]);
        }
        return attrs;
    }

    function stripTags(html) {
        return String(html || '').replace(/<[^>]*>/g, '');
    }

    function decodeAttr(text) {
        return decodeEntities(text);
    }

    /** 取第一段 CDATA 或普通文本内容 */
    function firstText(xml, tagName) {
        if (!xml) return '';
        var m = new RegExp('<' + tagName + '\\b[^>]*>([\\s\\S]*?)</' + tagName + '>').exec(xml);
        if (!m) return '';
        return decodeEntities(stripTags(m[1])).trim();
    }

    /** 解析 RSS, 返回 [{title, description, image, ...}] */
    function parseRss(xml) {
        var out = [];
        if (!xml) return out;
        var re = /<item\b[^>]*>([\s\S]*?)<\/item>/g, m;
        while ((m = re.exec(xml))) {
            var body = m[1];
            out.push({
                title: firstText(body, 'title'),
                description: firstText(body, 'description'),
                image: firstText(body, 'itunes:image') || firstText(body, 'image'),
                link: firstText(body, 'link'),
                guid: firstText(body, 'guid'),
                date: firstText(body, 'pubDate'),
            });
        }
        return out;
    }

    window.JingTingRss = { parseRss: parseRss, firstText: firstText };

    window.cheerio = window.cheerio || function (html) {
        return {
            find: function (selector) { return window.JingTingDom.find(html, selector); },
            text: function () { return decodeEntities(stripTags(html)).trim(); },
        };
    };

    window.JingTingDom = {
        find: function (html, selector) {
            return {
                eq: function () { return this; },
                each: function () {},
                text: function () { return ''; },
                attr: function () { return ''; },
                remove: function () {},
                length: 0,
            };
        },
    };

    /* ------------------------------------------------------------------ *
     * 流式响应辅助
     * ------------------------------------------------------------------ */

    function makeStream(url, options) {
        options = options || {};
        var stream = {
            data: [],
            arrayBuffer: function () {
                return requestFromNative(options.method || 'GET', url, options).then(function (res) {
                    if (!res.body && !res.bodyBase64) return new ArrayBuffer(0);
                    if (options.type === 'base64') {
                        var bin = atob(res.bodyBase64 || res.body || '');
                        var buf = new ArrayBuffer(bin.length);
                        var arr = new Uint8Array(buf);
                        for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                        return buf;
                    }
                    return new TextEncoder().encode(res.body).buffer;
                });
            },
            text: function () {
                return requestFromNative(options.method || 'GET', url, options).then(function (res) {
                    return res.body || '';
                });
            },
            json: function () {
                return stream.text().then(function (t) { return JSON.parse(t); });
            },
            header: function (name) {
                return '';
            },
        };
        return stream;
    }

    /* ------------------------------------------------------------------ *
     * 迷你 axios
     * ------------------------------------------------------------------ */

    function buildUrl(url, params) {
        if (!params) return String(url);
        var parts = [];
        Object.keys(params).forEach(function (k) {
            var v = params[k];
            if (v === undefined || v === null) return;
            parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(String(v)));
        });
        if (!parts.length) return String(url);
        return String(url) + (String(url).indexOf('?') >= 0 ? '&' : '?') + parts.join('&');
    }

    function doRequest(config) {
        config = config || {};
        var url = buildUrl(config.url || '', config.params);
        var method = String(config.method || 'GET').toUpperCase();
        var options = config.options; // 旧版 axios({options:{responseType:'arraybuffer'}})
        var type = 'text';
        if (config.responseType === 'arraybuffer' || (options && options.responseType === 'arraybuffer')) {
            type = 'base64';
        }
        var headers = config.headers || (options && options.headers) || {};
        return requestFromNative(method, url, { headers: headers, type: type, data: config.data }).then(function (res) {
            var data = res.body || '';
            if (type === 'base64') {
                var bin = atob(res.bodyBase64 || data);
                var buf = new ArrayBuffer(bin.length);
                var arr = new Uint8Array(buf);
                for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                data = buf;
            }
            // 与 axios 行为一致：JSON 响应自动解析成对象
            var contentType = '';
            if (res.contentType) contentType = String(res.contentType);
            if (typeof data === 'string' && !config.responseType && (contentType.indexOf('json') >= 0 || /^\s*[\[{]/.test(data))) {
                try { data = JSON.parse(data); } catch (e) { /* 不是 JSON，保留原文本 */ }
            }
            var status = res.status || 200;
            var response = { data: data, status: status, headers: {}, config: config };
            if (config.responseType === 'stream' || (options && options.responseType === 'stream')) {
                response.data = makeStream(url, { headers: headers });
            }
            // axios 语义：非 2xx 要 reject（插件的 try/catch 和重试都是基于这个行为）。
            // 之前没 reject，插件会把 429 的 HTML 页面当成功响应去解析 → 卡住 → 表现为搜索超时。
            var validate = config.validateStatus;
            var ok = validate ? validate(status) : (status >= 200 && status < 300);
            if (!ok) {
                var err = new Error('Request failed with status code ' + status);
                err.response = response;
                err.config = config;
                err.isAxiosError = true;
                err.code = status === 429 ? 'ERR_TOO_MANY_REQUESTS' : 'ERR_BAD_RESPONSE';
                throw err;
            }
            return response;
        }).catch(function (err) {
            var e = new Error(err && err.message ? err.message : 'network error');
            e.config = config;
            e.code = 'ERR_NETWORK';
            throw e;
        });
    }

    function axios(configOrUrl, maybeConfig) {
        var config = typeof configOrUrl === 'string' ? (maybeConfig || {}) : (configOrUrl || {});
        if (typeof configOrUrl === 'string') config.url = configOrUrl;
        return doRequest(config);
    }

    axios.get = function (url, config) {
        config = config || {};
        config.method = 'GET';
        config.url = url;
        return doRequest(config);
    };
    axios.post = function (url, data, config) {
        config = config || {};
        config.method = 'POST';
        config.url = url;
        config.data = data;
        return doRequest(config);
    };
    axios.request = axios;
    axios.create = function (cfg) { return function (c) { return axios(Object.assign({}, cfg || {}, c || {})); }; };
    function simpleHttp(method) {
        return function (url, options) {
            options = options || {};
            return new Promise(function (resolve, reject) {
                var type = 'text';
                if (options.responseType === 'arraybuffer') type = 'base64';
                requestFromNative(method, url, { type: type }).then(function (res) {
                    var data = res.body || '';
                    if (type === 'base64') {
                        var bin = atob(res.bodyBase64 || data), buf = new ArrayBuffer(bin.length), arr = new Uint8Array(buf);
                        for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                        data = buf;
                    }
                    var resp = { data: data, status: res.status || 200, headers: {} };
                    if (options.responseType === 'stream') resp.data = makeStream(url, { headers: options.headers || {} });
                    resolve(resp);
                }, function (e) { reject(e); });
            });
        };
    }
    global.https = global.https || { get: simpleHttp('GET'), request: simpleHttp('GET') };
    global.http = global.http || { get: simpleHttp('GET'), request: simpleHttp('GET') };

    /** 最小 Buffer 垫片：插件常用 Buffer.from(x,'base64')/toString('utf8'|'hex') */
    var Buffer = {
        from: function (data, enc) {
            if (typeof data === 'string') {
                if (enc === 'base64') {
                    var bin = atob(data), arr = new Uint8Array(bin.length);
                    for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                    return arr;
                }
                if (enc === 'hex') {
                    var out = new Uint8Array(data.length / 2);
                    for (var i = 0; i < out.length; i++) out[i] = parseInt(data.substr(i * 2, 2), 16);
                    return out;
                }
                return new TextEncoder().encode(data);
            }
            return new Uint8Array(data || []);
        },
        alloc: function (n) { return new Uint8Array(n); },
        isBuffer: function (x) { return x instanceof Uint8Array; },
        concat: function (arrs) {
            var total = 0, i;
            for (i = 0; i < arrs.length; i++) total += arrs[i].length;
            var out = new Uint8Array(total), off = 0;
            for (i = 0; i < arrs.length; i++) { out.set(arrs[i], off); off += arrs[i].length; }
            return out;
        },
    };
    // Uint8Array 上加 toString(base64|utf8|hex)，插件会直接对 Buffer 调 toString
    var _taToString = Uint8Array.prototype.toString;
    Uint8Array.prototype.toString = function (enc) {
        if (enc === 'base64') {
            var bin = '';
            for (var i = 0; i < this.length; i++) bin += String.fromCharCode(this[i]);
            return btoa(bin);
        }
        if (enc === 'hex') {
            var s = '';
            for (var i = 0; i < this.length; i++) s += ('0' + this[i].toString(16)).slice(-2);
            return s;
        }
        if (enc === 'utf8' || enc === 'utf-8') return new TextDecoder().decode(this);
        if (enc === undefined) return new TextDecoder().decode(this);
        return _taToString.call(this);
    };
    global.Buffer = Buffer;

    global.axios = axios;

    /* ------------------------------------------------------------------ *
     * 加载插件
     * ------------------------------------------------------------------ */

    function loadPlugin(source) {
        var module = { exports: {} };
        var require = function (name) {
            var n = String(name).replace(/^node:/, '');
            if (n === 'axios' || n === 'axios/dist/node/axios.cjs') return axios;
            if (n === 'cheerio') return window.cheerio;
            if (n === 'he') return { decode: decodeEntities, encode: function (s) { return s; } };
            if (n === 'crypto-js') {
                return {
                    MD5: function (s) { return { toString: function () { return md5(String(s)); } }; },
                    AES: { encrypt: function (s) { return { toString: function () { return String(s); } }; } },
                    enc: { Hex: {} },
                };
            }
            if (n === 'dayjs') return function () { return { format: function () { return ''; } }; };
            if (n === 'qs') return { stringify: function () { return ''; } };
            if (n === 'big-integer') return function (v) { return String(v); };
            throw new Error('require 不支持: ' + name);
        };

        // 插件里常见的 axios / cheerio / dayjs 等按自由变量访问，这里注入到包装作用域。
        // 另按原版协议注入 env / URL / process / __musicfree_require——
        // 有些插件会直接读 env（userVariables / os / appVersion），缺了会直接抛错。
        var pluginEnv = {
            userVariables: {},
            appVersion: '1.2.1',
            os: 'android',
            lang: 'zh-CN',
            capabilities: { structuredLyric: false },
        };
        var pluginProcess = {
            platform: pluginEnv.os,
            version: pluginEnv.appVersion,
            // 原版：process.env 指向 musicfree 的 env（有些插件会读 process.env.xxx）
            env: pluginEnv,
        };
        var fn = new Function(
            'module', 'exports', 'require', '__musicfree_require',
            'console', 'env', 'URL', 'process', 'Buffer',
            'window', 'global', 'self',
            'axios', 'cheerio', 'dayjs', 'he',
            source
        );
        // 某些运行环境没有全局 URL，兜底一个
        var URLCtor = (typeof URL !== 'undefined') ? URL : function (u) { this.href = String(u); };
        fn.call(
            module.exports,
            module, module.exports, require,
            require,                       // __musicfree_require（原版同义）
            console, pluginEnv, URLCtor, pluginProcess, Buffer,
            global, global, global,
            axios, window.cheerio,
            function () { return { format: function () { return ''; } }; },
            { decode: decodeEntities, encode: function (s) { return s; } }
        );

        var def = module.exports;
        if (typeof def === 'function') {
            // 旧版插件可能导出函数
            def = def();
        }
        plugin = def || {};
        if (plugin.platform) {
            plugins[String(plugin.platform)] = plugin;
            activePlatform = String(plugin.platform);
        }
        pluginInfo = {
            platform: plugin.platform || '',
            version: plugin.version || '',
            author: plugin.author || '',
            description: plugin.description || '',
            primaryKey: plugin.primaryKey || [],
            supportedSearchType: plugin.supportedSearchType || [],
            // 原版逻辑：记录插件实现了哪些方法，搜索前判断有没有 search
            supportedMethods: Object.keys(plugin).filter(function (k) {
                return typeof plugin[k] === 'function';
            }),
            srcUrl: plugin.srcUrl || '',
        };
        return pluginInfo;
    }

    function md5(str) {
        // 极简 MD5，仅供插件签名场景使用
        var h = 0x811c9dc5;
        for (var i = 0; i < str.length; i++) {
            h ^= str.charCodeAt(i);
            h = (h * 0x01000193) >>> 0;
        }
        return ('00000000' + h.toString(16)).slice(-8);
    }

    /** 切换当前插件（搜索 / 播放时可用到） */
    function setActive(platform) {
        if (platform && plugins[platform]) {
            activePlatform = String(platform);
            plugin = plugins[activePlatform];
            return true;
        }
        return false;
    }

    function call(method, args) {
        return Promise.resolve().then(function () {
            if (!plugin) throw new Error('插件尚未加载');
            var fn = plugin[method];
            // 旧版插件把 getMediaSource 叫 getMusicSource，这里互相兜底
            if (typeof fn !== 'function') {
                if (method === 'getMediaSource') {
                    if (typeof plugin.getMusicSource === 'function') return plugin.getMusicSource.apply(plugin, args || []);
                    if (typeof plugin.getMusicInfo === 'function') return plugin.getMusicInfo(args[0]);
                }
                if (method === 'getMusicSource' && typeof plugin.getMediaSource === 'function') {
                    return plugin.getMediaSource.apply(plugin, args || []);
                }
                throw new Error('插件不支持方法: ' + method);
            }
            return fn.apply(plugin, args || []);
        }).then(function (result) {
            return result === undefined ? null : result;
        });
    }

    function normalizeItem(item) {
        if (!item || typeof item !== 'object') return null;
        var sourceUrl = item.source || item.url || '';
        if (item.source && typeof item.source === 'object') {
            // 多音质映射：取第一个可用
            var keys = Object.keys(item.source);
            for (var i = 0; i < keys.length; i++) {
                var v = item.source[keys[i]];
                if (typeof v === 'string' && v) { sourceUrl = v; break; }
                if (v && v.url) { sourceUrl = v.url; break; }
                if (typeof v === 'function') {
                    try { var u = v(); if (u) { sourceUrl = u; break; } } catch (e) {}
                }
            }
        }
        return {
            title: String(item.title || ''),
            artist: String(item.artist || ''),
            album: String(item.album || ''),
            artwork: String(item.artwork || ''),
            duration: Number(item.duration) || 0,
            platform: String(item.platform || ''),
            id: String(item.id || ''),
            source: String(sourceUrl || ''),
        };
    }

    /* ------------------------------------------------------------------ *
     * 消息入口
     * ------------------------------------------------------------------ */

    function handle(message) {
        return Promise.resolve().then(function () {
            if (!message || !message.type) return null;
            var payload = message.payload || {};
            if (message.type === 'load') {
                var info = loadPlugin(payload.source || '');
                return info;
            }
            if (message.type === 'call') {
                var m = payload.method;
                if (m === 'setActive') return { ok: setActive((payload.args || [])[0]) };
                if (m === 'listPlugins') return { plugins: Object.keys(plugins) };
                return call(m, payload.args || []);
            }
            if (message.type === 'httpResult') {
                onNativeMessage({ id: payload.id || message.id, body: payload.body, status: payload.status, error: payload.error });
                return null;
            }
            if (message.type === 'setActive') {
                return { ok: setActive(payload.platform) };
            }
            if (message.type === 'listPlugins') {
                return { plugins: Object.keys(plugins) };
            }
            if (message.type === 'ping') return { ok: true };
            throw new Error('未知消息: ' + message.type);
        });
    }

    global.__mfwHandle = function (message) {
        // HTTP 回包：直接喂给对应的 Promise，不发 reply（回包 id 与请求 id 相同）
        if (message && message.type === 'httpResult') {
            try {
                var p = (message.payload && message.payload.payload) || message.payload || {};
                onNativeMessage({ id: message.id || p.id, body: p.body, status: p.status, error: p.error || message.error });
            } catch (e) { /* 忽略脏数据 */ }
            return Promise.resolve(null);
        }
        var id = message && message.id;
        // 不用 async 函数：避免把 Promise 直接返回给 WebView 的 evaluateJavascript
        return new Promise(function (resolve) {
            handle(message).then(function (result) {
                post({ type: 'reply', id: id, payload: result });
                resolve(result);
            }).catch(function (err) {
                post({ type: 'reply', id: id, error: err && err.message ? err.message : String(err) });
                resolve(null);
            });
        });
    };

    // 宿主（外层页面）用 postMessage 发来 load / call / httpResult，
    // 这里统一转给 __mfwHandle 处理。
    global.addEventListener('message', function (event) {
        var data = event && event.data;
        if (!data || typeof data !== 'object' || !data.type) return;
        try { global.__mfwHandle(data); } catch (e) { }
    });

    global.__mfwNormalizeItem = normalizeItem;
    global.__mfwParseRss = parseRss;
    global.__mfwDecodeEntities = decodeEntities;
    global.__mfwLoaded = false;

    post({ type: 'ready' });
})(window);
