/*
 * 静听 界面逻辑
 *
 * 保持零依赖：状态 + 极简渲染函数（手写 innerHTML 模板）。
 * 播放与网络在原生层，插件在 WebView 沙箱里。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
(function () {
    'use strict';

    var A = window.Android;
    var state = {
        tab: 'home',           // home | search | player | settings
        settings: { shape: 'round', convert: 'off', theme: 'dark', fontScale: 100 },
        query: '',
        results: [],
        resultsType: 'music',
        searching: false,
        queue: [],
        playing: -1,
        playState: 'idle',
        position: 0,
        duration: 0,
        pluginReady: false,
        pluginName: '',
        lyric: '',
        pluginSource: '',
        toast: '',
        historySearch: [],
        favorites: [],
        downloads: [],
        commentTarget: null,   // 当前查看评论的歌曲
        comments: [],
        loadingComments: false,
    };

    var els = {};
    var toastTimer = null;
    var positionTimer = null;
    var lyricLines = [];
    var lyricIndex = -1;

    /* ---------------- 工具 ---------------- */

    function $(sel, root) { return (root || document).querySelector(sel); }

    function esc(s) {
        return String(s == null ? '' : s)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    /** 按设置做简繁转换；转不出来就原样返回 */
    function conv(text) {
        if (!text) return '';
        var mode = state.settings.convert;
        if (mode === 'off') return text;
        try {
            if (!conv._cache) conv._cache = {};
            var c = conv._cache[mode];
            if (!c) {
                if (mode === 's2t' && window.OpenCC) {
                    // cn2t_slim.js 与 t2cn.js 共用 OpenCC 命名空间，按需选用
                    c = window.OpenCC.Converter({ from: 'cn', to: 'tw' });
                } else if (mode === 't2s' && window.OpenCC) {
                    c = window.OpenCC.Converter({ from: 'tw', to: 'cn' });
                }
                if (c) conv._cache[mode] = c;
            }
            return c ? c(text) : text;
        } catch (e) { return text; }
    }

    function fmtTime(sec) {
        sec = Math.max(0, Math.floor(sec || 0));
        var m = Math.floor(sec / 60), s = sec % 60;
        return m + ':' + (s < 10 ? '0' : '') + s;
    }

    function toast(msg) {
        state.toast = msg;
        if (els.toast) {
            els.toast.textContent = msg;
            els.toast.className = 'toast show';
            if (toastTimer) clearTimeout(toastTimer);
            toastTimer = setTimeout(function () {
                els.toast.className = 'toast';
            }, 1600);
        }
    }

    /* ---------------- 设置 ---------------- */

    function loadSettings() {
        if (!A) return;
        try {
            var raw = A.getSettings();
            var s = JSON.parse(raw);
            for (var k in s) if (s.hasOwnProperty(k)) state.settings[k] = s[k];
        } catch (e) {}
    }

    function saveSetting(key, value) {
        if (!A) return;
        if (value === 'true' || value === 'false') value = value === 'true';
        try { A.setSetting(key, String(value)); } catch (e) {}
        state.settings[key] = value;
        if (key === 'shape') applyShape();
        if (key === 'theme') applyTheme();
        if (key === 'fontScale') applyFont();
    }

    function applyShape() {
        var app = $('#app');
        app.className = state.settings.shape === 'square' ? 'shape-square' : 'shape-round';
    }

    function applyTheme() {
        document.body.className = state.settings.theme === 'light' ? 'light' : '';
    }

    function applyFont() {
        document.documentElement.style.fontSize = (state.settings.fontScale || 100) + '%';
    }

    /* ---------------- 插件 ---------------- */

    function pluginCall(method, args) {
        return new Promise(function (resolve, reject) {
            if (!window.JingTingBridge) { reject(new Error('插件桥 unavailable')); return; }
            window.JingTingBridge.call(method, args).then(function (r) {
                resolve(r);
            }).catch(function (e) {
                if (e && e.message) reject(e);
                else reject(new Error(String(e)));
            });
            // 兜底：Android 通道（若 bridge.js 未走）——保持简单，直接走 bridge.js
        });
    }

    function startPlugin() {
        if (!A) return;
        A.pluginInit();
        window.JingTingNative = {
            dispatch: function (event) {
                if (!event || !event.type) return;
                if (event.type === 'reply' && event.id) {
                    // 由 bridge.js 回调；这里处理 load 完成事件
                }
                if (event.type === 'ready') { state.pluginReady = true; }
            },
            onPluginReply: function (id, result) { /* bridge.js 已处理 */ },
            onState: function () { pollState(); },
        };
        // 尝试加载内置插件
        try {
            var has = A.pluginLoad;
            if (has) {
                // 内置示例插件：若存在则加载；没有时不影响用户用自己的
                if (window.MFW_DEMO_PLUGIN) {
                    A.pluginLoad(window.MFW_DEMO_PLUGIN);
                    state.pluginReady = true;
                }
            }
        } catch (e) {}
    }

    function loadPluginSource(source, name) {
        if (!A || !A.pluginLoad) { toast('当前环境不支持插件'); return; }
        window.JingTingBridge.load(source).then(function (info) {
            state.pluginReady = true;
            state.pluginName = (info && info.platform) || name || '插件';
            toast('已加载: ' + state.pluginName);
            render();
        }).catch(function (e) {
            toast('插件加载失败: ' + (e.message || e));
        });
    }

    function doSearch() {
        if (!state.pluginReady) { toast('请先在设置里加载插件'); return; }
        var q = state.query.trim();
        if (!q) return;
        state.searching = true;
        state.results = [];
        render();
        window.JingTingBridge.search(q, 1, 'music').then(function (result) {
            state.searching = false;
            if (result && Array.isArray(result.data)) {
                state.results = result.data.map(function (it, i) {
                    return {
                        title: it.title || '',
                        artist: it.artist || '',
                        album: it.album || '',
                        artwork: it.artwork || '',
                        duration: it.duration || 0,
                        original: it,
                    };
                });
            } else {
                state.results = [];
                toast('没有找到结果');
            }
            state.historySearch = [q].concat(state.historySearch.filter(function (x) { return x !== q; })).slice(0, 5);
            render();
        }).catch(function (e) {
            state.searching = false;
            toast('搜索失败: ' + (e.message || e));
            render();
        });
    }

    /* ---------------- 收藏 ---------------- */

    function loadFavorites() {
        if (!A || !A.favorites) return;
        try {
            var raw = A.favorites();
            var list = JSON.parse(raw || '[]');
            if (Array.isArray(list)) state.favorites = list;
        } catch (e) {}
    }

    function saveFavorites() {
        if (!A || !A.setFavorites) return;
        try { A.setFavorites(JSON.stringify(state.favorites)); } catch (e) {}
    }

    function isFav(item) {
        if (!item) return false;
        return state.favorites.some(function (f) {
            return f.title === item.title && f.artist === item.artist;
        });
    }

    function toggleFavorite(item) {
        if (!item) return;
        var idx = -1;
        for (var i = 0; i < state.favorites.length; i++) {
            var f = state.favorites[i];
            if (f.title === item.title && f.artist === item.artist) { idx = i; break; }
        }
        if (idx >= 0) {
            state.favorites.splice(idx, 1);
            toast('已取消收藏');
        } else {
            state.favorites.unshift({
                title: item.title, artist: item.artist, album: item.album || '',
                artwork: item.artwork || '', duration: item.duration || 0,
                original: item.original || { title: item.title, artist: item.artist, platform: item.platform || '' },
            });
            toast('已收藏');
        }
        saveFavorites();
        render();
    }

    /* ---------------- 下载 ---------------- */

    function refreshDownloads() {
        if (!A || !A.downloadList) return;
        try {
            var list = JSON.parse(A.downloadList() || '[]');
            if (Array.isArray(list)) state.downloads = list;
        } catch (e) {}
    }

    function downloadItem(item) {
        if (!item) return;
        if (!A || !A.download) { toast('当前环境不支持下载'); return; }
        toast('正在获取下载地址…');
        window.JingTingBridge.getMusicUrl(item.original || item).then(function (url) {
            if (!url) { toast('没有可用的下载地址'); return; }
            A.download(url, conv(item.title), conv(item.artist));
            setTimeout(function () { refreshDownloads(); render(); }, 1200);
            render();
        }).catch(function (e) {
            toast('下载失败: ' + (e.message || e));
        });
    }

    /* ---------------- 评论 ---------------- */

    function openComments(item) {
        if (!item) return;
        if (!window.JingTingBridge || !window.JingTingBridge.getComments) { toast('插件不支持评论'); return; }
        state.commentTarget = item;
        state.comments = [];
        state.loadingComments = true;
        state.tab = 'comments';
        render();
        window.JingTingBridge.getComments(item.original || item, 1).then(function (list) {
            state.loadingComments = false;
            state.comments = (list || []).map(function (c) {
                return {
                    nickName: c.nickName || c.userName || '匿名',
                    comment: c.comment || c.content || '',
                    like: c.like || 0,
                    createdAt: c.createdAt || c.createAt || 0,
                };
            });
            render();
        }).catch(function (e) {
            state.loadingComments = false;
            toast('评论加载失败: ' + (e.message || e));
            render();
        });
    }

    /* ---------------- 播放 ---------------- */

    function playIndex(i) {
        if (!state.queue[i]) return;
        state.playing = i;
        state.position = 0;
        state.lyric = '';
        lyricIndex = -1;
        var item = state.queue[i];
        window.JingTingBridge.getMusicUrl(item.original).then(function (url) {
            if (!url) { toast('没有可用的播放地址'); return; }
            if (A) {
                A.play(url, conv(item.title), conv(item.artist), item.artwork || '');
            }
            state.playState = 'buffering';
            render();
            loadLyric(item);
        }).catch(function (e) {
            toast('播放失败: ' + (e.message || e));
        });
    }

    function playMenuItem(item) {
        var list = state.queue;
        var idx = -1;
        for (var i = 0; i < list.length; i++) {
            if (list[i].original === item.original || (list[i].title === item.title && list[i].artist === item.artist)) { idx = i; break; }
        }
        if (idx < 0) {
            state.queue.push({ title: item.title, artist: item.artist, album: item.album || '', artwork: item.artwork || '', original: item.original });
            idx = state.queue.length - 1;
        }
        playIndex(idx);
        state.tab = 'player';
        render();
    }

    function loadLyric(item) {
        if (!window.JingTingBridge || !window.JingTingBridge.getLyric) return;
        window.JingTingBridge.getLyric(item.original).then(function (lrc) {
            if (!lrc) return;
            state.lyric = lrc;
            lyricLines = parseLrc(lrc);
            renderLyric();
        }).catch(function () {});
    }

    function parseLrc(lrc) {
        var lines = [];
        var re = /\[(\d{1,2}):(\d{1,2})(?:[.:](\d{1,3}))?\](.*)/g, m;
        while ((m = re.exec(lrc))) {
            var sec = parseInt(m[1], 10) * 60 + parseInt(m[2], 10) + (m[3] ? parseInt(m[3].padEnd(3, '0').slice(0, 3), 10) / 1000 : 0);
            var text = (m[4] || '').trim();
            if (text) lines.push({ time: sec, text: text });
        }
        lines.sort(function (a, b) { return a.time - b.time; });
        return lines;
    }

    function pollState() {
        if (!A || !A.getState) return;
        try {
            var s = JSON.parse(A.getState());
            if (s.state) state.playState = s.state;
            if (s.position !== undefined) state.position = s.position;
            if (s.duration !== undefined) state.duration = s.duration;
            if (state.tab === 'player') renderPlayerBits();
        } catch (e) {}
    }

    function control(action) {
        if (!A) return;
        A.control(action);
        if (action === 'next') {
            if (state.queue.length) playIndex((state.playing + 1) % state.queue.length);
        } else if (action === 'prev') {
            if (state.queue.length) playIndex((state.playing - 1 + state.queue.length) % state.queue.length);
        } else if (action === 'toggle') {
            state.playState = state.playState === 'playing' ? 'paused' : 'playing';
        }
        render();
    }

    /* ---------------- 渲染 ---------------- */

    function tabBar() {
        var tabs = [
            { id: 'home', ico: '⌂', label: '首页' },
            { id: 'search', ico: '⌕', label: '搜索' },
            { id: 'favorites', ico: '★', label: '收藏' },
            { id: 'downloads', ico: '↓', label: '下载' },
            { id: 'player', ico: '♪', label: '播放' },
            { id: 'settings', ico: '⚙', label: '设置' },
        ];
        if (state.tab === 'comments') {
            tabs = tabs.filter(function (t) { return t.id !== 'settings'; });
        }
        return '<div class="nav">' + tabs.map(function (t) {
            return '<button class="tab ' + (state.tab === t.id ? 'active' : '') +
                '" data-tab="' + t.id + '"><span class="ico">' + t.ico +
                '</span><span>' + t.label + '</span></button>';
        }).join('') + '</div>';
    }

    function renderFavorites() {
        var html = '<div class="topbar"><span class="title">收藏</span><span>' + state.favorites.length + ' 首</span></div>';
        html += '<div class="page">';
        if (!state.favorites.length) {
            html += '<div class="empty"><b>还没有收藏</b>在搜索页播放歌曲后点 ♥ 收藏</div>';
        } else {
            html += '<div class="list">' + state.favorites.map(function (it, i) {
                return '<div class="row" data-fav="' + i + '"><span class="idx">' + (i + 1) +
                    '</span><div class="grow"><div class="t">' + esc(conv(it.title)) +
                    '</div><div class="s">' + esc(conv(it.artist)) + '</div></div>' +
                    '<span class="play-btn" data-fav-unfav="' + i + '">✕</span></div>';
            }).join('') + '</div>';
        }
        html += '</div>';
        return html;
    }

    function renderDownloads() {
        if (A && A.downloadList) {
            try { var l = JSON.parse(A.downloadList() || '[]'); if (Array.isArray(l)) state.downloads = l; } catch (e) {}
        }
        var html = '<div class="topbar"><span class="title">下载</span><span>' + state.downloads.length + ' 个</span></div>';
        html += '<div class="page">';
        if (!state.downloads.length) {
            html += '<div class="empty"><b>还没有下载</b>在搜索页点 ↓ 即可下载</div>';
        } else {
            html += '<div class="list">' + state.downloads.map(function (f, i) {
                var mb = (f.size / 1024 / 1024).toFixed(1);
                return '<div class="row" data-dl="' + i + '"><span class="idx">♪</span><div class="grow">' +
                    '<div class="t">' + esc(conv(f.name)) + '</div><div class="s">' + mb + ' MB · ' + esc(f.name) + '</div></div>' +
                    '<span class="play-btn" data-dl-del="' + i + '">✕</span></div>';
            }).join('') + '</div>';
            html += '<button class="btn ghost" data-action="refresh-downloads" style="width:100%;margin-top:4px">刷新列表</button>';
        }
        html += '</div>';
        return html;
    }

    function renderComments() {
        var item = state.commentTarget;
        var html = '<div class="topbar"><span class="title">评论</span>' +
            '<span class="btn ghost" data-tab="player">返回</span></div>';
        html += '<div class="page">';
        if (item) {
            html += '<div class="card"><h3>' + esc(conv(item.title)) + '</h3>' +
                '<div class="hint">' + esc(conv(item.artist)) + '</div></div>';
        }
        if (state.loadingComments) {
            html += '<div class="empty">评论加载中…</div>';
        } else if (!state.comments.length) {
            html += '<div class="empty"><b>暂无评论</b>该插件未返回评论或歌曲没有评论</div>';
        } else {
            html += '<div class="list">' + state.comments.map(function (c) {
                return '<div class="row" style="align-items:flex-start"><div class="grow">' +
                    '<div class="s" style="color:var(--dim)">' + esc(conv(c.nickName)) +
                    (c.like ? ' · ♥ ' + c.like : '') + '</div>' +
                    '<div class="t" style="white-space:normal;line-height:1.5">' + esc(conv(c.comment)) + '</div>' +
                    '</div></div>';
            }).join('') + '</div>';
        }
        html += '</div>';
        return html;
    }

    function renderHome() {
        var html = '<div class="topbar"><span class="title">静听</span>' +
            '<span>' + (state.pluginReady ? esc(conv(state.pluginName || '插件已就绪')) : '未加载插件') + '</span></div>';
        html += '<div class="page">';
        html += '<div class="card"><h3>开始</h3>' +
            '<button class="btn primary" data-goto="search" style="width:100%">搜索歌曲</button>' +
            '<div class="hint" style="margin-top:8px">在设置里粘贴 MusicFree 插件（JS）即可搜索与播放。</div></div>';
        html += '<div class="card"><h3>我的</h3>' +
            '<div class="row" data-tab="favorites"><span class="idx">★</span><div class="grow"><div class="t">收藏</div>' +
            '<div class="s">' + state.favorites.length + ' 首</div></div><span class="play-btn">›</span></div>' +
            '<div class="row" data-tab="downloads" style="margin-top:4px"><span class="idx">↓</span><div class="grow"><div class="t">下载</div>' +
            '<div class="s">' + state.downloads.length + ' 个</div></div><span class="play-btn">›</span></div></div>';
        if (state.queue.length) {
            html += '<div class="card"><h3>播放队列</h3>' + state.queue.map(function (it, i) {
                return '<div class="row" data-play="' + i + '"><span class="idx">' + (i + 1) +
                    '</span><div class="grow"><div class="t">' + esc(conv(it.title)) +
                    '</div><div class="s">' + esc(conv(it.artist)) + '</div></div>' +
                    '<span class="play-btn">▶</span></div>';
            }).join('') + '</div>';
        }
        html += '</div>';
        return html;
    }

    function renderSearch() {
        var html = '<div class="searchbar">' +
            '<input id="q" placeholder="搜索歌曲 / 歌手" value="' + esc(state.query) + '">' +
            '<button class="btn primary" data-action="search">搜索</button></div>';
        html += '<div class="page">';
        if (state.searching) html += '<div class="empty">搜索中…</div>';
        else if (!state.results.length) {
            html += '<div class="empty"><b>输入关键词开始搜索</b>需要先加载 MusicFree 插件</div>';
        } else {
            html += '<div class="list">' + state.results.map(function (it, i) {
                return '<div class="row" data-result="' + i + '"><span class="idx">' + (i + 1) +
                    '</span><div class="grow"><div class="t">' + esc(conv(it.title)) +
                    '</div><div class="s">' + esc(conv(it.artist)) + (it.album ? ' · ' + esc(conv(it.album)) : '') +
                    '</div></div>' +
                    '<span class="play-btn" data-row-dl="' + i + '">↓</span>' +
                    '<span class="play-btn" data-row-cm="' + i + '">💬</span>' +
                    '<span class="play-btn">▶</span></div>';
            }).join('') + '</div>';
        }
        html += '</div>';
        return html;
    }

    function renderPlayer() {
        var item = state.queue[state.playing];
        var title = item ? conv(item.title) : '未在播放';
        var artist = item ? conv(item.artist) : '选择歌曲开始播放';
        var art = item && item.artwork
            ? '<img src="' + esc(item.artwork) + '" onerror="this.style.display=\'none\'">'
            : '<span style="font-size:26px">♪</span>';
        var pct = state.duration > 0 ? Math.min(100, state.position / state.duration * 100) : 0;
        var icon = state.playState === 'playing' ? '❚❚' : '▶';
        var html = '<div class="topbar"><span class="title">正在播放</span><span>' +
            (state.playState === 'buffering' ? '缓冲中' : '') + '</span></div>';
        html += '<div class="player">';
        html += '<div class="disc ' + (state.playState === 'playing' ? 'playing' : '') + '">' + art + '</div>';
        html += '<div class="now"><div class="title">' + esc(title) + '</div><div class="artist">' + esc(artist) + '</div></div>';
        html += '<div class="lyric" id="lyricBox"></div>';
        html += '<div class="progress"><span id="posText">' + fmtTime(state.position) +
            '</span><div class="bar"><i id="barFill" style="width:' + pct + '%"></i></div><span id="durText">' +
            fmtTime(state.duration) + '</span></div>';
        html += '<div class="controls">' +
            '<button class="small" data-control="prev">⏮</button>' +
            '<button class="big" data-control="toggle">' + icon + '</button>' +
            '<button class="small" data-control="next">⏭</button></div>';
        html += '<div class="controls">' +
            '<button class="small" data-action="fav" title="收藏">' + (isFav(item) ? '♥' : '♡') + '</button>' +
            '<button class="small" data-action="download" title="下载">↓</button>' +
            '<button class="small" data-action="comments" title="评论">💬</button></div>';
        html += '</div>';
        return html;
    }

    function renderSettings() {
        var s = state.settings;
        function seg(key, options) {
            return '<div class="seg">' + options.map(function (o) {
                return '<button class="' + (s[key] === o[0] ? 'on' : '') + '" data-setting="' + key +
                    '" data-value="' + o[0] + '">' + o[1] + '</button>';
            }).join('') + '</div>';
        }
        var html = '<div class="topbar"><span class="title">设置</span><span></span></div>';
        html += '<div class="page settings">';
        html += '<div class="card"><h3>屏幕</h3>' +
            '<div class="opt"><span>屏幕形状</span>' + seg('shape', [['round', '圆屏'], ['square', '方屏']]) + '</div>' +
            '<div class="opt"><span>主题</span>' + seg('theme', [['dark', '深色'], ['light', '浅色']]) + '</div>' +
            '<div class="opt"><span>字号</span>' + seg('fontScale', [[100, '标准'], [115, '大'], [130, '特大']]) + '</div></div>';
        html += '<div class="card"><h3>播放与歌词</h3>' +
            '<div class="opt"><span>简繁转换</span>' + seg('convert', [['off', '关闭'], ['s2t', '简→繁'], ['t2s', '繁→简']]) + '</div>' +
            '<div class="opt"><span>常亮</span>' + seg('keepScreenOn', [['false', '关'], ['true', '开']]) +
            '</div><div class="hint">开启后播放时屏幕保持常亮</div></div>';
        html += '<div class="card"><h3>插件</h3>' +
            '<div class="hint">粘贴 MusicFree 插件 JS 代码（如 LX / 自定义源），加载后可用。</div>' +
            '<textarea id="pluginSrc" placeholder="在此粘贴插件源码..."></textarea>' +
            '<button class="btn primary" data-action="load-plugin" style="width:100%;margin-top:6px">加载插件</button>' +
            '<div class="hint" style="margin-top:6px">已加载: ' + esc(state.pluginReady ? conv(state.pluginName) : '无') + '</div></div>';
        html += '<div class="card"><h3>关于</h3><div class="hint">静听 v1.0.0<br>' +
            '基于 MusicFree 插件协议 · AGPL-3.0</div></div>';
        html += '</div>';
        return html;
    }

    function render() {
        applyShape();
        applyTheme();
        applyFont();
        var app = $('#app');
        var body = '';
        if (state.tab === 'home') body = renderHome();
        else if (state.tab === 'search') body = renderSearch();
        else if (state.tab === 'player') body = renderPlayer();
        else if (state.tab === 'favorites') body = renderFavorites();
        else if (state.tab === 'downloads') body = renderDownloads();
        else if (state.tab === 'comments') body = renderComments();
        else body = renderSettings();
        app.innerHTML = body + tabBar() + '<div class="toast" id="toast">' + esc(state.toast) + '</div>';
        els.toast = $('#toast');
        if (state.tab === 'search') {
            var input = $('#q');
            if (input) {
                input.addEventListener('keydown', function (e) { if (e.key === 'Enter') doSearch(); });
            }
        }
        bind();
        if (state.tab === 'player') renderLyric();
        if (state.toast && state.toast !== '') {
            // 保持已显示提示
            var t = $('#toast');
            if (t) { t.textContent = state.toast; t.className = 'toast show'; }
        }
    }

    function renderLyric() {
        var box = $('#lyricBox');
        if (!box) return;
        if (!lyricLines.length || !state.settings.showLyric) { box.textContent = ''; return; }
        var idx = -1;
        for (var i = 0; i < lyricLines.length; i++) {
            if (lyricLines[i].time <= state.position) idx = i; else break;
        }
        if (idx >= 0) {
            box.innerHTML = '<span class="cur">' + esc(conv(lyricLines[idx].text)) + '</span>';
        } else {
            box.textContent = '';
        }
    }

    function renderPlayerBits() {
        var p = $('#posText'), b = $('#barFill'), d = $('#durText');
        if (p) p.textContent = fmtTime(state.position);
        if (d) d.textContent = fmtTime(state.duration);
        if (b) b.style.width = (state.duration > 0 ? Math.min(100, state.position / state.duration * 100) : 0) + '%';
        renderLyric();
    }

    function bind() {
        var app = $('#app');
        app.querySelectorAll('[data-tab]').forEach(function (b) {
            b.addEventListener('click', function () {
                state.tab = b.getAttribute('data-tab');
                render();
            });
        });
        app.querySelectorAll('[data-goto]').forEach(function (b) {
            b.addEventListener('click', function () {
                state.tab = b.getAttribute('data-goto');
                render();
            });
        });
        app.querySelectorAll('[data-action]').forEach(function (b) {
            b.addEventListener('click', function () {
                var act = b.getAttribute('data-action');
                if (act === 'search') { state.query = ($('#q') || {}).value || ''; doSearch(); }
                if (act === 'fav') {
                    var cur = state.queue[state.playing];
                    if (cur) toggleFavorite(cur);
                }
                if (act === 'download') {
                    var cur2 = state.queue[state.playing];
                    if (cur2) downloadItem(cur2);
                }
                if (act === 'comments') {
                    var cur3 = state.queue[state.playing];
                    if (cur3) openComments(cur3);
                }
                if (act === 'refresh-downloads') {
                    refreshDownloads();
                    render();
                    toast('已刷新');
                }
                if (act === 'load-plugin') {
                    var src = ($('#pluginSrc') || {}).value || '';
                    if (src.trim()) loadPluginSource(src);
                    else toast('请先粘贴插件代码');
                }
            });
        });
        app.querySelectorAll('[data-result]').forEach(function (row) {
            row.addEventListener('click', function () {
                var i = parseInt(row.getAttribute('data-result'), 10);
                var item = state.results[i];
                if (item) playMenuItem(item);
            });
        });
        app.querySelectorAll('[data-play]').forEach(function (row) {
            row.addEventListener('click', function () {
                playIndex(parseInt(row.getAttribute('data-play'), 10));
                state.tab = 'player';
                render();
            });
        });
        app.querySelectorAll('[data-row-dl]').forEach(function (b) {
            b.addEventListener('click', function (ev) {
                ev.stopPropagation();
                var it = state.results[parseInt(b.getAttribute('data-row-dl'), 10)];
                if (it) downloadItem(it);
            });
        });
        app.querySelectorAll('[data-row-cm]').forEach(function (b) {
            b.addEventListener('click', function (ev) {
                ev.stopPropagation();
                var it = state.results[parseInt(b.getAttribute('data-row-cm'), 10)];
                if (it) openComments(it);
            });
        });
        app.querySelectorAll('[data-fav-unfav]').forEach(function (b) {
            b.addEventListener('click', function (ev) {
                ev.stopPropagation();
                var i = parseInt(b.getAttribute('data-fav-unfav'), 10);
                var it = state.favorites[i];
                if (it) { toggleFavorite(it); }
            });
        });
        app.querySelectorAll('[data-fav]').forEach(function (row) {
            row.addEventListener('click', function () {
                var i = parseInt(row.getAttribute('data-fav'), 10);
                var it = state.favorites[i];
                if (!it) return;
                // 收藏项直接加入队列播放
                state.queue.push({ title: it.title, artist: it.artist, album: it.album || '',
                    artwork: it.artwork || '', original: it.original || { title: it.title, artist: it.artist } });
                playIndex(state.queue.length - 1);
                state.tab = 'player';
                render();
            });
        });
        app.querySelectorAll('[data-dl-del]').forEach(function (b) {
            b.addEventListener('click', function (ev) {
                ev.stopPropagation();
                var i = parseInt(b.getAttribute('data-dl-del'), 10);
                var f = state.downloads[i];
                if (!f) return;
                try { if (A && A.downloadDelete) A.downloadDelete(f.name); } catch (e) {}
                refreshDownloads();
                toast('已删除');
                render();
            });
        });
        app.querySelectorAll('[data-dl]').forEach(function (row) {
            row.addEventListener('click', function () {
                var i = parseInt(row.getAttribute('data-dl'), 10);
                var f = state.downloads[i];
                if (!f) return;
                if (A && A.play) {
                    A.play('file://' + f.path, conv(f.name), '', '');
                    state.playState = 'buffering';
                    state.tab = 'player';
                    render();
                }
            });
        });
        app.querySelectorAll('[data-control]').forEach(function (b) {
            b.addEventListener('click', function () {
                control(b.getAttribute('data-control'));
            });
        });
        app.querySelectorAll('[data-setting]').forEach(function (b) {
            b.addEventListener('click', function () {
                var key = b.getAttribute('data-setting');
                var val = b.getAttribute('data-value');
                if (key === 'fontScale') val = parseInt(val, 10);
                saveSetting(key, val);
                render();
            });
        });
    }

    /* ---------------- 启动 ---------------- */

    function start() {
        loadSettings();
        loadFavorites();
        refreshDownloads();
        startPlugin();
        state.tab = 'home';
        render();
        // 轮询播放状态（原生广播在后台时也会触发）
        positionTimer = setInterval(function () {
            pollState();
        }, 500);
        // 初始化时若已有加载的插件
        if (window.JingTingBridge && window.JingTingBridge.info) {
            var info = window.JingTingBridge.info();
            if (info) { state.pluginReady = true; state.pluginName = info.platform || '插件'; }
        }
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', start);
    } else {
        start();
    }

    window.JingTingApp = {
        state: state,
        render: render,
        toast: toast,
        openComments: openComments,
        toggleFavorite: toggleFavorite,
        downloadItem: downloadItem,
        refreshDownloads: refreshDownloads,
    };
})();
