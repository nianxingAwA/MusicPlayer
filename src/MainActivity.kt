/*
 * 静听 主界面
 *
 * 内置 WebView 承载 UI（src/ui），原生层提供播放、插件沙箱与设置持久化。
 * 适用于手表、手机、平板等各类 Android 设备；界面会按圆屏 / 方屏自适应。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private var webView: WebView? = null
    private var currentItem: JSONObject? = null
    private var searchStateValue: String = "idle"
    private var searchHasMoreValue = false
    private var searchMoreLoadingValue = false
    private var topListItemsValue: JSONArray = JSONArray()
    private var topListSongsValue: JSONArray = JSONArray()
    private var topListStateValue: String = "idle"
    private var topListIndexValue: Int = 0
    private var searchQueryValue = ""
    private var searchTypeValue = "music"
    private var searchSourceValue = ""
    private var searchPageValue = 1
    private val searchSeenKeys = HashSet<String>()
    private var searchMessage: String = ""
    private var currentSourceValue: String = "__all__"
    private var lastQuery: String = ""
    private var searchHistoryValue: JSONArray = JSONArray()
    private var lyricText: String = ""
    private var lyricLines: JSONArray = JSONArray()
    private var recentPlayedValue: JSONArray = JSONArray()
    private var lastResults: JSONArray = JSONArray()
    private var favCache: JSONArray = JSONArray()
    private var dlCache: JSONArray = JSONArray()
    private var pluginHost: PluginHost? = null
    private var pluginHostInitError = ""
    private var receiver: BroadcastReceiver? = null
    private var jsReceiver: BroadcastReceiver? = null
    private var playQueue: JSONArray = JSONArray()
    private var queueIndex: Int = -1
    private var fallbackView: android.view.View? = null
    private var nativeUi: NativeUi? = null
    private var container: android.widget.FrameLayout? = null
    private var pluginLayer: android.widget.FrameLayout? = null
    private var overlayView: android.view.View? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        try { setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC) } catch (_: Throwable) { }
        super.onCreate(savedInstanceState)
        try {
            AppConfig.init(applicationContext)
        } catch (_: Exception) {
            // 配置读取失败不影响启动
        }

        val container = FrameLayout(this)
        this.container = container

        // 启动时读取收藏与下载列表，供原生界面显示
        try { loadFavorites() } catch (_: Throwable) { }
        try { loadRecent() } catch (_: Throwable) { }
        try { loadSearchHistory() } catch (_: Throwable) { }
        // 读取上次/默认选中的搜索音源
        try {
            val saved = getSharedPreferences("jingting_prefs", MODE_PRIVATE)
                .getString("default_source", "") ?: ""
            if (saved.isNotBlank()) currentSourceValue = saved
        } catch (_: Throwable) { }
        try { dlCache = JSONArray(Downloader.list(applicationContext)) } catch (_: Throwable) { }

        // 原生界面：启动即显示，不依赖 WebView
        nativeUi = NativeUi(this, object : NativeUi.Host {
            override fun show(view: android.view.View) {
                overlayView = null
                container.removeAllViews()
                container.addView(view)
            }
            override fun showOverlay(view: android.view.View) {
                try {
                    overlayView?.let { container.removeView(it) }
                    overlayView = view
                    container.addView(view, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                } catch (_: Throwable) { }
            }
            override fun hideOverlay() {
                try {
                    overlayView?.let { container.removeView(it) }
                } catch (_: Throwable) { }
                overlayView = null
            }
            override fun onSearch(query: String) { searchFromNative(query) }
            override fun onPlay(item: JSONObject) {
                // 没有列表上下文：重置队列为单曲
                playQueue = JSONArray().put(item)
                queueIndex = 0
                playFromNative(item)
            }
            override fun onPlayInList(item: JSONObject, list: JSONArray) {
                playQueue = list
                queueIndex = -1
                val t = item.optString("title")
                val a = item.optString("artist")
                val id = item.optString("id")
                for (i in 0 until list.length()) {
                    val it = list.optJSONObject(i) ?: continue
                    if ((t.isNotBlank() && it.optString("title") == t && it.optString("artist") == a) ||
                        (id.isNotBlank() && it.optString("id") == id)) {
                        queueIndex = i
                        break
                    }
                }
                if (queueIndex < 0) queueIndex = 0
                playFromNative(item)
            }
            override fun onToggleFavorite(item: JSONObject) { toggleFavoriteFromNative(item) }
            override fun onDownload(item: JSONObject) { downloadFromNative(item) }
            override fun onLoadPlugin(source: String) { loadPluginFromNative(source) }
            override fun onInstallPluginByUrl(url: String) { installPluginByUrl(url) }
            override fun onPickLocalPlugin() { pickLocalPlugin() }
            override fun onDeletePlugin(index: Int) { deletePluginFromNative(index) }
            override fun onActivatePlugin(index: Int) { activatePluginFromNative(index) }
            override fun onTogglePlugin(index: Int) { togglePluginFromNative(index) }
            override fun plugins(): JSONArray = pluginsArray()
            override fun onControl(action: String) { controlPlayer(action) }
            override fun onSeek(position: Int) {
                try {
                    startService(Intent(applicationContext, PlayerService::class.java)
                        .setAction("SEEK")
                        .putExtra("position", position))
                } catch (_: Throwable) { }
            }
            override fun onSetting(key: String, value: String) { saveSettingFromNative(key, value) }
            override fun defaultSource(): String = try {
                getSharedPreferences("jingting_prefs", MODE_PRIVATE).getString("default_source", "") ?: ""
            } catch (_: Throwable) { "" }
            override fun onSetDefaultSource(name: String) {
                rememberSource(name)
                currentSourceValue = name
                nativeUi?.render()
                try {
                    android.widget.Toast.makeText(applicationContext,
                        "默认音源：$name", android.widget.Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) { }
            }
            override fun onRefreshDownloads() { refreshDownloadsFromNative() }
            override fun onCheckUpdate() { checkForUpdates() }
            override fun onDeleteDownload(index: Int) { deleteDownloadFromNative(index) }
            override fun onDeleteFavorite(index: Int) { deleteFavoriteFromNative(index) }
            override fun onClearFavorites() { clearFavoritesFromNative() }
            override fun isFavorite(item: JSONObject): Boolean = isFav(item)
            override fun favorites(): JSONArray = favoritesArray()
            override fun downloads(): JSONArray = downloadsArray()
            override fun downloadTasks(): JSONArray = try {
                JSONArray(Downloader.activeTasks(applicationContext))
            } catch (_: Throwable) { JSONArray() }
            override fun topListItems(): JSONArray = topListItemsValue
            override fun topListSongs(): JSONArray = topListSongsValue
            override fun topListState(): String = topListStateValue
            override fun topListIndex(): Int = topListIndexValue
            override fun onLoadTopList(index: Int) {
                topListIndexValue = index
                loadTopListDetail(index)
            }
            override fun onEnterTopList() { initTopLists() }
            override fun nowPlaying(): JSONObject? = currentItem
            override fun playbackState(): String = PlayerService.lastState
            override fun playbackPosition(): Int = PlayerService.currentPosition()
            override fun playbackDuration(): Int = PlayerService.currentDuration()
            override fun onSetLoopMode(mode: Int) {
                // 立即更新（界面立刻高亮）
                PlayerService.lastLoopMode = mode
                try {
                    startService(Intent(applicationContext, PlayerService::class.java)
                        .setAction("LOOP_SET")
                        .putExtra("mode", mode))
                } catch (_: Throwable) { }
                nativeUi?.render()
            }
            override fun playbackSpeed(): Float = PlayerService.lastSpeed
            override fun playbackLoopMode(): Int = PlayerService.lastLoopMode
            override fun onCycleLoop() {
                try {
                    startService(Intent(applicationContext, PlayerService::class.java)
                        .setAction("LOOP"))
                } catch (_: Throwable) { }
            }
            override fun onSpeed(speed: Float) {
                // 先立即更新（UI 立刻高亮，不等服务异步处理）
                PlayerService.lastSpeed = speed
                try {
                    startService(Intent(applicationContext, PlayerService::class.java)
                        .setAction("SPEED")
                        .putExtra("speed", speed))
                } catch (_: Throwable) { }
                nativeUi?.render()
            }
            override fun settings(): JSONObject = settingsJson()
            override fun results(): JSONArray = lastResults
            override fun searchState(): String = searchStateValue
            override fun searchMessage(): String = searchMessage
            override fun sources(): JSONArray {
                val out = JSONArray()
                val ps = pluginsArray()
                for (i in 0 until ps.length()) {
                    val p = ps.optJSONObject(i) ?: continue
                    if (!p.optBoolean("enabled", true)) continue
                    val key = p.optString("platform").ifBlank { p.optString("name") }
                    if (key.isNotBlank()) out.put(JSONObject().put("name", key))
                }
                return out
            }
            override fun currentSource(): String = currentSourceValue
            override fun onSwitchSource(name: String) {
                currentSourceValue = name
                rememberSource(name)
                if (lastQuery.isNotBlank()) searchFromNative(lastQuery)
            }
            override fun searchHistory(): JSONArray = searchHistoryValue
            override fun lyric(): String = lyricText
            override fun lyricLines(): JSONArray = lyricLines
            override fun recentPlayed(): JSONArray = recentPlayedValue
            override fun onClearSearch() {
                lastResults = JSONArray()
                searchStateValue = "idle"
                searchHasMoreValue = false
                searchMoreLoadingValue = false
            }
            override fun searchHasMore(): Boolean = searchHasMoreValue
            override fun searchMoreLoading(): Boolean = searchMoreLoadingValue
            override fun onLoadMoreSearch() { loadMoreSearchFromNative() }
            override fun onExitApp() { exitApp() }
            override fun onDeleteRecent(index: Int) { deleteRecent(index) }
            override fun onClearRecent() { clearRecent() }
            override fun onRemoveFavorite(item: JSONObject) {
                val t = item.optString("title")
                val a = item.optString("artist")
                val out = JSONArray()
                for (i in 0 until favCache.length()) {
                    val f = favCache.optJSONObject(i) ?: continue
                    if (f.optString("title") == t && f.optString("artist") == a) continue
                    out.put(f)
                }
                favCache = out
                try {
                    getSharedPreferences("jingting_favorites", MODE_PRIVATE).edit()
                        .putString("list", out.toString()).apply()
                } catch (_: Throwable) { }
                nativeUi?.render()
            }
            override fun onDeleteSearchHistory(index: Int) {
                deleteSearchHistory(index)
                nativeUi?.render()
            }
            override fun onClearSearchHistory() {
                clearSearchHistory()
                nativeUi?.render()
            }
        })
        nativeUi?.attach()

        // 默认完全不创建 WebView；需要网页增强时再懒加载。
        webView = null
        pluginHost = null

        // 插件 WebView 需要附着的容器：有些设备（尤其是手表 ROM）对 detached WebView 不执行 JS
        val rootView = FrameLayout(this)
        rootView.addView(container, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val layer = FrameLayout(this)
        pluginLayer = layer
        rootView.addView(layer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(rootView)

        // Android 13+ 状态栏控制需要通知权限
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val perm = "android.permission.POST_NOTIFICATIONS"
                if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(perm), 9001)
                }
            }
        } catch (_: Throwable) { }

        // 上一首/下一首/播放结束：PlayerService 通过广播通知原生层切歌
        val jsr = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    when (intent?.getStringExtra("action")) {
                        "next" -> playStep(1)
                        "previous" -> playStep(-1)
                        "ended" -> if (playQueue.length() > 1) playStep(1)
                    }
                } catch (_: Throwable) { }
            }
        }
        jsReceiver = jsr
        try {
            val jf = IntentFilter("com.nianxing.jingting.JS_EVENT")
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(jsr, jf, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(jsr, jf)
            }
        } catch (_: Exception) { }

        val filter = IntentFilter(PlayerService.ACTION_STATE)
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    webView?.evaluateJavascript("window.JingTingNative && window.JingTingNative.onState()", null)
                } catch (_: Throwable) { }
                // 播放页只原地刷新按钮/唱片，避免每次状态广播整页重建造成卡顿与滚动中断
                try {
                    if (nativeUi?.isPlayerPage() == true && nativeUi?.refreshPlayerState() == true) {
                        // 已原地更新
                    } else {
                        nativeUi?.render()
                    }
                } catch (_: Throwable) { }
            }
        }
        receiver = r
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(r, filter)
            }
        } catch (_: Exception) {
            // 注册失败时界面仍可用，仅失去播放状态回传
        }
    }

    /** WebView 不可用（手表 / 精简系统）时的原生回退界面 */
    private fun showFallback() {
        if (fallbackView != null) return
        try {
            val box = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(24, 48, 24, 48)
                setBackgroundColor(0xFF07080A.toInt())
            }
            val title = android.widget.TextView(this).apply {
                text = "静听"
                textSize = 15f
                setTextColor(0xFFF3F4F6.toInt())
                gravity = android.view.Gravity.CENTER
            }
            val hint = android.widget.TextView(this).apply {
                text = "当前设备不支持内置界面引擎，已进入精简模式。\n请使用系统浏览器打开插件或检查 WebView 组件是否可用。"
                textSize = 12f
                setTextColor(0xFFA8ADB7.toInt())
                gravity = android.view.Gravity.CENTER
                setPadding(0, 16, 0, 0)
            }
            box.addView(title)
            box.addView(hint)
            fallbackView = box
            setContentView(box)
        } catch (_: Exception) {
            // 连回退界面都无法创建时保持原样
        }
    }

    override fun onBackPressed() {
        // 返回键 / 手势返回：先回到上一页，首页时按设置处理
        try {
            if (nativeUi?.goBack() == true) return
        } catch (_: Throwable) { }
        // 固定不退出：应用只能通过首页「退出应用」按钮离开。
        // 返回手势 / 返回键都只回到后台，播放继续。
        moveTaskToBack(true)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 方向变化时界面由 WebView 自适应，无需重建 Activity
    }

    override fun onResume() {
        super.onResume()
        if (AppConfig.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** 手表表冠：旋转事件调节媒体音量（可在设置关闭），不触发震动反馈 */
    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        try {
            if (AppConfig.crownVolume && ev.action == android.view.MotionEvent.ACTION_SCROLL) {
                val source = ev.source
                val rotary = (source and android.view.InputDevice.SOURCE_ROTARY_ENCODER) != 0
                val round = try { resources.configuration.isScreenRound } catch (_: Throwable) { false }
                if (rotary || round) {
                    val delta = ev.getAxisValue(android.view.MotionEvent.AXIS_SCROLL)
                    if (delta != 0f) {
                        val am = getSystemService(android.content.Context.AUDIO_SERVICE)
                            as android.media.AudioManager
                        am.adjustStreamVolume(
                            android.media.AudioManager.STREAM_MUSIC,
                            if (delta > 0f) android.media.AudioManager.ADJUST_RAISE
                            else android.media.AudioManager.ADJUST_LOWER,
                            android.media.AudioManager.FLAG_SHOW_UI
                        )
                        return true
                    }
                }
            }
        } catch (_: Throwable) { }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onDestroy() {
        receiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        jsReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        try { pluginHost?.destroy() } catch (_: Throwable) { }
        try { webView?.destroy() } catch (_: Throwable) { }
        super.onDestroy()
    }

    /* ---------------- 原生界面回调（不依赖 WebView） ---------------- */

    /** 按需创建插件宿主（WebView 沙箱）；WebView 必须在主线程创建 */
    private fun ensurePluginHost(): PluginHost? {
        // 插件下载等后台线程也可能触发创建：切到主线程，等待创建完成后返回同一个宿主
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val ref = java.util.concurrent.atomic.AtomicReference<PluginHost?>()
            runOnUiThread {
                try { ref.set(ensurePluginHost()) } catch (_: Throwable) { }
                finally { latch.countDown() }
            }
            return try {
                if (latch.await(10, java.util.concurrent.TimeUnit.SECONDS)) ref.get() else null
            } catch (_: Throwable) { null }
        }
        if (pluginHost != null) return pluginHost
        return try {
            val host = PluginHost(this) { event ->
                runOnUiThread {
                    try {
                        webView?.evaluateJavascript(
                            "window.JingTingNative && window.JingTingNative.dispatch(" + event.toString() + ")", null
                        )
                    } catch (_: Throwable) { }
                }
            }
            host.start()
            val wv = host.webViewOrNull()
            if (wv == null) {
                // 不缓存创建失败的宿主，下次操作可以重试
                pluginHostInitError = host.lastError().ifBlank { "WebView 创建失败" }
                return null
            }
            pluginHostInitError = ""
            // 把隐藏 WebView 挂到窗口（很小、透明），确保 JS 能执行
            try {
                wv.alpha = 0f
                val lp = FrameLayout.LayoutParams(2, 2)
                pluginLayer?.addView(wv, lp)
            } catch (_: Throwable) { }
            pluginHost = host
            host
        } catch (e: Throwable) {
            pluginHostInitError = "插件宿主创建失败: " + (e.message ?: e.javaClass.simpleName)
            null
        }
    }

    /**
     * 搜索（1:1 复刻原版 useSearchResults 语义）
     * - 单源：只对当前选中的一个插件调 search(query, page, type)
     * - 分页：isEnd 缺省视为 true（到底）；未到底才取下一页
     * - 去重：platform+id，保留首次出现
     */
    /** 按 platform 或显示名找插件记录 */
    private fun findPluginRecordExact(name: String): JSONObject? {
        if (name.isBlank()) return null
        val ps = pluginsArray()
        for (i in 0 until ps.length()) {
            val pl = ps.optJSONObject(i) ?: continue
            if (pl.optString("platform") == name || pl.optString("name") == name) return pl
        }
        return null
    }

    private fun findPluginRecord(name: String): JSONObject? {
        val ps = pluginsArray()
        for (i in 0 until ps.length()) {
            val pl = ps.optJSONObject(i) ?: continue
            if (pl.optString("platform") == name || pl.optString("name") == name) return pl
        }
        // 没找到就取第一个启用的
        for (i in 0 until ps.length()) {
            val pl = ps.optJSONObject(i) ?: continue
            if (pl.optBoolean("enabled", true)) return pl
        }
        return null
    }

    private fun searchFromNative(query: String) {
        if (query.isBlank()) return
        lastQuery = query
        try {
            val hostOrNull = ensurePluginHost()
            if (hostOrNull == null) {
                searchStateValue = "fail"
                searchMessage = "插件宿主不可用" +
                    (if (pluginHostInitError.isNotBlank()) "：" + pluginHostInitError else "")
                runOnUiThread { nativeUi?.render() }
                return
            }
            val host = hostOrNull

            // 选当前源：currentSourceValue 为空时用第一个启用的插件
            val plugins = pluginsArray()
            var target = currentSourceValue
            var searchType = "music"
            for (i in 0 until plugins.length()) {
                val pl = plugins.optJSONObject(i) ?: continue
                if (!pl.optBoolean("enabled", true)) continue
                val key = pl.optString("platform").ifBlank { pl.optString("name") }
                if (key.isBlank()) continue
                if (target.isBlank() || target == "__all__") target = key
                if (key == target) {
                    var hasMusic = false
                    var hasSheet = false
                    val types = pl.optJSONArray("supportedSearchType")
                    if (types != null) {
                        for (t in 0 until types.length()) {
                            val ty = types.optString(t)
                            if (ty == "music") hasMusic = true
                            if (ty == "sheet") hasSheet = true
                        }
                    }
                    // 默认搜歌曲。不能因为插件支持 sheet 就改成歌单搜索，否则歌单会被当成歌曲去取播放地址而失败。
                    if (!hasMusic && hasSheet) searchType = "sheet"
                    break
                }
            }
            if (target.isBlank()) {
                searchStateValue = "fail"
                searchMessage = "没有可用的插件，请先安装并启用"
                runOnUiThread { nativeUi?.render() }
                return
            }

            searchQueryValue = query
            searchSourceValue = target
            searchTypeValue = searchType
            searchPageValue = 1
            searchHasMoreValue = false
            searchMoreLoadingValue = false
            searchSeenKeys.clear()
            searchStateValue = "searching"
            searchMessage = ""
            lastResults = JSONArray()
            runOnUiThread { nativeUi?.render() }

            // 诊断轨迹：失败时把走到哪一步显示出来，方便定位
            val trace = ArrayList<String>()
            trace.add("hostReady=" + host.isReady())
            fun traceMsg(base: String): String =
                if (trace.isEmpty()) base else base + "[" + trace.joinToString(",") + "]"

            // 超时保护
            val watchdog = android.os.Handler(android.os.Looper.getMainLooper())
            val timeoutRun = Runnable {
                if (searchStateValue == "searching") {
                    searchStateValue = "fail"
                    val hostMsg = try {
                        if (!hostOrNull.isReady() && hostOrNull.lastError().isNotBlank())
                            " · " + hostOrNull.lastError() else ""
                    } catch (_: Throwable) { "" }
                    searchMessage = traceMsg("搜索超时（插件无响应）") + hostMsg
                    runOnUiThread { nativeUi?.render() }
                }
            }
            watchdog.postDelayed(timeoutRun, 15000)

            // 原版：结果按 platform+id 去重（跨页保持）
            val merged = JSONArray()

            fun appendPage(arr: JSONArray) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (!item.has("platform")) item.put("platform", target)
                    val key = target + "|" + item.optString("id") + "|" + item.optString("title")
                    if (searchSeenKeys.add(key)) merged.put(item)
                }
            }

            // 递归取页：page 从 1 起；isEnd 为 true 或到第 3 页就停（避免无限翻页）
            fun fetchPage(page: Int) {
                val started = java.util.concurrent.atomic.AtomicBoolean(false)
                fun request() {
                    if (!started.compareAndSet(false, true)) return
                    host.call("search", JSONArray().put(query).put(page).put(searchType)) { result ->
                        val errMsg = result.optString("error", "")
                        val arr = try {
                            result.optJSONArray("data") ?: result.optJSONArray("list") ?: JSONArray()
                        } catch (_: Throwable) { JSONArray() }
                        appendPage(arr)
                        val isEnd = result.optBoolean("isEnd", true)
                        trace.add("search:${arr.length()}/end=$isEnd" + if (errMsg.isNotBlank()) "/err" else "")
                        runOnUiThread {
                            // 每页回来就刷新，用户不用等全部
                            lastResults = merged
                            searchStateValue = if (merged.length() > 0) "done" else "searching"
                            nativeUi?.render()
                        }
                        // 不再自动翻页：记录还有没有下一页，由「加载更多」触发
                        searchHasMoreValue = !isEnd && arr.length() > 0
                        searchPageValue = page
                        run {
                            watchdog.removeCallbacks(timeoutRun)
                            runOnUiThread {
                                lastResults = merged
                                searchStateValue = if (merged.length() > 0) "done" else "fail"
                                searchMessage = when {
                                    errMsg.isNotBlank() -> "插件返回错误: $errMsg"
                                    merged.length() == 0 -> traceMsg("没有搜到结果（插件无数据，可能被源站限流）")
                                    else -> ""
                                }
                                val hist = JSONArray()
                                hist.put(query)
                                for (i in 0 until searchHistoryValue.length()) {
                                    val q = searchHistoryValue.optString(i)
                                    if (q.isNotBlank() && q != query && hist.length() < 8) hist.put(q)
                                }
                                searchHistoryValue = hist
                                saveSearchHistory(hist)
                                nativeUi?.render()
                            }
                        }
                    }
                }
                request()
            }

            // 切到目标插件再搜索。
            // 坑：索引安装时记录里的 platform 可能是显示名（"酷我音乐"），而沙箱注册表的 key 是
            // 插件声明的 platform（"kuwo"）——setActive(显示名) 会返回 ok:false。
            // 兜底：直接重新加载该插件的源码，让它注册并成为当前插件。
            val switched = java.util.concurrent.atomic.AtomicBoolean(false)
            val targetRecord = findPluginRecord(target)

            fun backfillPlatform(source: String, real: String) {
                if (real.isBlank()) return
                try {
                    val ps = pluginsArray()
                    for (i in 0 until ps.length()) {
                        val pl = ps.optJSONObject(i) ?: continue
                        if (pl.optString("source") == source) {
                            pl.put("platform", real)
                            ps.put(i, pl)
                            break
                        }
                    }
                    savePlugins(ps)
                    currentSourceValue = real
                } catch (_: Throwable) { }
            }

            fun startSearchNow() {
                if (switched.compareAndSet(false, true)) fetchPage(1)
            }

            val recSource = targetRecord?.optString("source") ?: ""
            val recPlatform = targetRecord?.optString("platform") ?: target

            host.setActive(recPlatform) { r ->
                trace.add(if (r.optBoolean("ok", true)) "active:ok" else "active:fail")
                if (r.optBoolean("ok", true)) {
                    // 成功：如果原来用的是显示名，顺手把记录修正
                    if (recPlatform.isNotBlank() && recPlatform != target) backfillPlatform(recSource, recPlatform)
                    startSearchNow()
                } else if (recSource.isNotBlank()) {
                    // setActive 失败：重新加载该插件源（load 会让它注册并成为当前插件）
                    host.loadSource(recSource) { info ->
                        trace.add("reload:" + info.optString("platform", "?"))
                        val real = info.optString("platform", "")
                        if (real.isNotBlank()) backfillPlatform(recSource, real)
                        startSearchNow()
                    }
                } else {
                    startSearchNow()
                }
            }
            // 兜底：2.5 秒内认为它没回包，直接开始搜索（避免永远卡住）
            watchdog.postDelayed({ startSearchNow() }, 2500)
        } catch (_: Exception) {
            searchStateValue = "fail"
            searchMessage = "搜索异常"
            runOnUiThread { nativeUi?.render() }
        }
    }

    /** 搜索翻页：取下一页并追加（去重） */
    private fun loadMoreSearchFromNative() {
        if (searchMoreLoadingValue || !searchHasMoreValue) return
        val q = searchQueryValue
        if (q.isBlank()) return
        val host = ensurePluginHost() ?: return
        searchMoreLoadingValue = true
        runOnUiThread { nativeUi?.render() }
        val page = searchPageValue + 1
        val src = searchSourceValue
        host.call("search", JSONArray().put(q).put(page).put(searchTypeValue)) { result ->
            val errMsg = result.optString("error", "")
            val arr = try {
                result.optJSONArray("data") ?: result.optJSONArray("list") ?: JSONArray()
            } catch (_: Throwable) { JSONArray() }
            val isEnd = result.optBoolean("isEnd", true)
            runOnUiThread {
                val merged = lastResults
                for (i in 0 until arr.length()) {
                    val it = arr.optJSONObject(i) ?: continue
                    if (!it.has("platform")) it.put("platform", src)
                    val key = src + "|" + it.optString("id") + "|" + it.optString("title")
                    if (searchSeenKeys.add(key)) merged.put(it)
                }
                lastResults = merged
                searchPageValue = page
                searchHasMoreValue = !isEnd && arr.length() > 0
                searchMoreLoadingValue = false
                if (errMsg.isNotBlank() && arr.length() == 0) searchMessage = "加载更多失败: $errMsg"
                nativeUi?.render()
            }
        }
    }

    /**
     * 按歌曲自身的 platform 切到对应插件再执行操作。
     * 默认音源只是"新搜索用什么"，播放/歌词/下载必须用歌曲各自来源的插件。
     */
    /** 队列内前后切歌（上一首/下一首） */
    private fun playStep(delta: Int) {
        try {
            if (playQueue.length() <= 1) return
            var ni = queueIndex + delta
            if (ni < 0) ni = playQueue.length() - 1
            if (ni >= playQueue.length()) {
                // 顺序播放：到底就停；其它模式循环
                if (PlayerService.lastLoopMode == 2) return
                ni = 0
            }
            val item = playQueue.optJSONObject(ni) ?: return
            queueIndex = ni
            playFromNative(item)
        } catch (_: Throwable) { }
    }

    /** 设置页「检测更新」：请求 GitHub 最新 Release，比较版本号 */
    private fun checkForUpdates() {
        val current = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
        } catch (_: Throwable) { "0" }
        Thread {
            try {
                val conn = java.net.URL("https://api.github.com/repos/nianxingAwA/MusicPlayer/releases/latest")
                    .openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 12000
                conn.readTimeout = 12000
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "JingTing/$current")
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code !in 200..299) throw java.io.IOException("GitHub 返回 $code")
                val obj = JSONObject(text)
                val tag = obj.optString("tag_name").trim().removePrefix("v").removePrefix("V")
                val notes = obj.optString("body", "").trim()
                val releaseUrl = obj.optString("html_url", "")
                var apkUrl = ""
                obj.optJSONArray("assets")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val a = arr.optJSONObject(i) ?: continue
                        if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url")
                            break
                        }
                    }
                }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (versionCompare(tag, current) > 0) {
                        val msg = buildString {
                            append("当前版本：v").append(current)
                            append("\n最新版本：v").append(tag)
                            if (notes.isNotBlank()) append("\n\n").append(notes.take(1800))
                        }
                        val builder = android.app.AlertDialog.Builder(this)
                            .setTitle("发现新版本 v$tag")
                            .setMessage(msg)
                            .setNegativeButton("关闭", null)
                        val target = apkUrl.ifBlank { releaseUrl }
                        if (target.isNotBlank()) {
                            builder.setPositiveButton("去下载") { _, _ ->
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(target)))
                                } catch (_: Throwable) { }
                            }
                        } else {
                            builder.setPositiveButton("关闭", null)
                        }
                        builder.show()
                    } else {
                        android.app.AlertDialog.Builder(this)
                            .setTitle("检测更新")
                            .setMessage("当前已是最新版本（v$current）")
                            .setPositiveButton("关闭", null)
                            .show()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    android.app.AlertDialog.Builder(this)
                        .setTitle("检测更新")
                        .setMessage("检测失败，请检查网络或稍后重试。\n" + (e.message ?: ""))
                        .setPositiveButton("关闭", null)
                        .show()
                }
            }
        }.start()
    }

    private fun versionCompare(a: String, b: String): Int {
        val pa = a.split(".").map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    private fun withPluginFor(item: JSONObject, block: (PluginHost) -> Unit) {
        try {
            val host = ensurePluginHost() ?: return
            var src = item.optString("platform", "")
            // 收藏/最近收听的老数据可能没有 platform：优先当前源/默认源，避免误用第一个插件
            var rec = findPluginRecordExact(src)
            if (rec == null) {
                val candidates = ArrayList<String>()
                val cur = currentSourceValue
                if (cur.isNotBlank() && cur != "__all__") candidates.add(cur)
                try {
                    val def = getSharedPreferences("jingting_prefs", MODE_PRIVATE)
                        .getString("default_source", "") ?: ""
                    if (def.isNotBlank()) candidates.add(def)
                } catch (_: Throwable) { }
                for (name in candidates) {
                    val r = findPluginRecordExact(name)
                    if (r != null) {
                        rec = r
                        src = r.optString("platform").ifBlank { r.optString("name") }
                        break
                    }
                }
            }
            if (rec == null) rec = findPluginRecord(src)   // 最后兜底：第一个启用插件
            if (src.isBlank()) src = rec?.optString("platform")?.ifBlank { rec?.optString("name") ?: "" } ?: ""
            // 把推断出的 platform 回写到条目，后续歌词/评论等按它找插件
            try { if (item.optString("platform").isBlank() && src.isNotBlank()) item.put("platform", src) } catch (_: Throwable) { }
            val recSource = rec?.optString("source", "") ?: ""
            val real = rec?.optString("platform", "")?.ifBlank { src } ?: src
            // 宿主/插件没回包时不能永远等：3 秒兜底继续（重启后点收藏卡死的关键）
            val called = java.util.concurrent.atomic.AtomicBoolean(false)
            fun proceed() { if (called.compareAndSet(false, true)) block(host) }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ proceed() }, 3000)
            host.setActive(real) { r ->
                if (r.optBoolean("ok", true) || recSource.isBlank()) {
                    proceed()
                } else if (!called.get()) {
                    // 名字对不上：重新加载该插件源，让它注册并成为当前插件
                    host.loadSource(recSource) { proceed() }
                }
            }
        } catch (_: Throwable) { }
    }

    /** 收藏来源不明时：逐个启用插件试 getMediaSource */
    /** 取播放地址的换源兜底：每个插件最多等 6 秒，全部失败回调 null */
    private fun tryOtherPluginsForMediaSource(item: JSONObject, onUrl: (String?) -> Unit) {
        try {
            val ps = pluginsArray()
            var preferred = item.optString("platform")
            for (i in 0 until ps.length()) {
                val p = ps.optJSONObject(i) ?: continue
                if (p.optString("platform") == preferred || p.optString("name") == preferred) {
                    preferred = p.optString("platform").ifBlank { p.optString("name") }
                    break
                }
            }
            val plats = ArrayList<String>()
            if (preferred.isNotBlank()) plats.add(preferred)
            for (i in 0 until ps.length()) {
                val p = ps.optJSONObject(i) ?: continue
                if (!p.optBoolean("enabled", true)) continue
                val plat = p.optString("platform").ifBlank { p.optString("name") }
                if (plat.isNotBlank() && plat != preferred) plats.add(plat)
            }
            if (plats.isEmpty()) { onUrl(null); return }
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            fun finish(u: String?) {
                if (finished.compareAndSet(false, true)) onUrl(u)
            }
            var idx = 0
            fun next() {
                if (finished.get()) return
                if (idx >= plats.size) { finish(null); return }
                val plat = plats[idx++]
                val tmp = JSONObject(item.toString()).put("platform", plat)
                val advanced = java.util.concurrent.atomic.AtomicBoolean(false)
                val mainWd = Runnable { if (advanced.compareAndSet(false, true)) next() }
                main.postDelayed(mainWd, 14000)
                withPluginFor(tmp) { host ->
                    if (advanced.get()) return@withPluginFor
                    getMediaSourceWithQualityFallback(host, tmp, 2500) { u ->
                        if (advanced.get()) return@getMediaSourceWithQualityFallback
                        if (u != null) {
                            if (advanced.compareAndSet(false, true)) {
                                main.removeCallbacks(mainWd)
                                try { item.put("platform", plat) } catch (_: Throwable) { }
                                finish(u)
                            }
                        } else if (advanced.compareAndSet(false, true)) {
                            main.removeCallbacks(mainWd)
                            next()
                        }
                    }
                }
            }
            next()
        } catch (_: Throwable) { onUrl(null) }
    }

    /** 按插件记录查源码地址（用于换源时加载未激活的插件） */
    private fun pluginSourceFor(plat: String): String {
        try {
            val ps = pluginsArray()
            for (i in 0 until ps.length()) {
                val p = ps.optJSONObject(i) ?: continue
                if (p.optString("platform") == plat || p.optString("name") == plat) {
                    return p.optString("source", "")
                }
            }
        } catch (_: Throwable) { }
        return ""
    }

    /** 后台线程用：激活插件；超时或失败返回 false */
    private fun activatePluginForFallback(host: PluginHost, plat: String, timeoutMs: Long = 3000): Boolean {
        return try {
            val latch = java.util.concurrent.CountDownLatch(1)
            val ref = java.util.concurrent.atomic.AtomicReference<JSONObject?>()
            host.setActive(plat) { r -> ref.set(r); latch.countDown() }
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) &&
                ref.get()?.optBoolean("ok", true) != false
        } catch (_: Throwable) { false }
    }

    /** 按歌名到其他已启用音源搜索并尝试取播放地址（直接换源失败后的兜底） */
    private fun searchOtherPluginsForMediaSource(item: JSONObject, onUrl: (String?) -> Unit) {
        val title = item.optString("title").trim()
        if (title.isBlank()) { onUrl(null); return }
        val host = ensurePluginHost() ?: run { onUrl(null); return }
        val preferred = item.optString("platform")
        val ps = pluginsArray()
        val plats = ArrayList<String>()
        // 先试其他音源，当前音源放最后（同源换另一个同歌名版本也可能成功）
        for (i in 0 until ps.length()) {
            val p = ps.optJSONObject(i) ?: continue
            if (!p.optBoolean("enabled", true)) continue
            val plat = p.optString("platform").ifBlank { p.optString("name") }
            if (plat.isNotBlank() && plat != preferred) plats.add(plat)
        }
        if (preferred.isNotBlank()) plats.add(preferred)
        if (plats.isEmpty()) { onUrl(null); return }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + 30000
        Thread {
            try {
                for (plat in plats) {
                    if (System.currentTimeMillis() >= deadline) break
                    var active = activatePluginForFallback(host, plat, 3000)
                    if (!active) {
                        val src = pluginSourceFor(plat)
                        if (src.isBlank()) continue
                        val loadLatch = java.util.concurrent.CountDownLatch(1)
                        host.loadSource(src) { loadLatch.countDown() }
                        if (!loadLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)) continue
                        active = activatePluginForFallback(host, plat, 3000)
                    }
                    if (!active) continue

                    val searchLatch = java.util.concurrent.CountDownLatch(1)
                    val searchRef = java.util.concurrent.atomic.AtomicReference<JSONObject?>()
                    host.call("search", JSONArray().put(title).put(1).put("music")) { r ->
                        searchRef.set(r); searchLatch.countDown()
                    }
                    if (!searchLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)) continue
                    val sr = searchRef.get() ?: continue
                    val arr = sr.optJSONArray("data") ?: sr.optJSONArray("list") ?: continue
                    val pick = pickSearchMatch(item, arr) ?: continue
                    try { pick.put("platform", plat) } catch (_: Throwable) { }

                    var gotUrl: String? = null
                    for (q in qualityOrder) {
                        val srcLatch = java.util.concurrent.CountDownLatch(1)
                        val srcRef = java.util.concurrent.atomic.AtomicReference<JSONObject?>()
                        host.call("getMediaSource", JSONArray().put(pick).put(q)) { r ->
                            srcRef.set(r); srcLatch.countDown()
                        }
                        if (!srcLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)) continue
                        val u = extractUrl(srcRef.get() ?: continue)
                        if (u != null) { gotUrl = u; break }
                    }
                    if (gotUrl != null) {
                        try { item.put("platform", plat) } catch (_: Throwable) { }
                        val finalUrl = gotUrl
                        main.post {
                            if (currentItem === item) onUrl(finalUrl) else onUrl(null)
                        }
                        return@Thread
                    }
                }
            } catch (_: Throwable) { }
            main.post { onUrl(null) }
        }.start()
    }

    private fun normalizeSongText(s: String): String =
        s.lowercase().replace(Regex("[\\s\\p{Punct}·—–_()（）\\[\\]【】《》〈〉，。！？、]"), "")

    private fun pickSearchMatch(original: JSONObject, arr: JSONArray): JSONObject? {
        val title = normalizeSongText(original.optString("title"))
        if (title.isBlank()) return null
        val artist = normalizeSongText(original.optString("artist"))
        var titleOnly: JSONObject? = null
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val t = normalizeSongText(it.optString("title"))
            if (t.isBlank()) continue
            if (!(t == title || t.contains(title) || title.contains(t))) continue
            val a = normalizeSongText(it.optString("artist"))
            if (artist.isBlank() || a.isBlank() || a.contains(artist) || artist.contains(a)) return it
            if (titleOnly == null) titleOnly = it
        }
        return titleOnly
    }

    private fun playFromNative(item: JSONObject) {
        try {
            // 下载条目（有本地 path）：直接播本地文件，不走插件取地址
            val localPath = item.optString("path", "")
            if (localPath.isNotBlank() && try { java.io.File(localPath).exists() } catch (_: Throwable) { false }) {
                val fname = item.optString("name", java.io.File(localPath).name)
                val title = fname.substringBeforeLast('.', fname)
                val local = JSONObject()
                    .put("title", title)
                    .put("artist", "本地文件")
                    .put("path", localPath)
                    .put("local", true)
                currentItem = local
                recordRecentPlayed(local)
                runOnUiThread { nativeUi?.render() }
                startService(
                    Intent(applicationContext, PlayerService::class.java)
                        .setAction("PLAY_URL")
                        .putExtra("url", localPath)
                        .putExtra("title", title)
                        .putExtra("artist", "本地文件")
                        .putExtra("artwork", "")
                )
                return
            }
            // 收藏/最近收听保存的是包装对象 {title, artist, original:{...}}：
            // 播放前展开 original，否则重启后缺少 platform → 用错插件 → 取不到地址
            val inner = item.optJSONObject("original")
            val playItem = if (inner != null) {
                val merged = JSONObject(inner.toString())
                for (k in listOf("title", "artist", "album", "artwork", "duration", "time", "favorite")) {
                    if (!merged.has(k) && item.has(k)) merged.put(k, item.opt(k))
                }
                merged
            } else item
            // 记录当前播放项，播放页才能显示曲目信息
            currentItem = playItem
            recordRecentPlayed(playItem)
            nativeUi?.render()
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            val played = java.util.concurrent.atomic.AtomicBoolean(false)
            val fallbackStarted = java.util.concurrent.atomic.AtomicBoolean(false)
            fun startPlayback(url: String) {
                if (!played.compareAndSet(false, true)) return
                runOnUiThread {
                    loadLyricFromNative(playItem)
                    startService(
                        Intent(applicationContext, PlayerService::class.java)
                            .setAction("PLAY_URL")
                            .putExtra("url", url)
                            .putExtra("title", playItem.optString("title", ""))
                            .putExtra("artist", playItem.optString("artist", ""))
                            .putExtra("artwork", playItem.optString("artwork", ""))
                    )
                }
            }
            fun fallbackOnce() {
                if (!fallbackStarted.compareAndSet(false, true)) return
                runOnUiThread {
                    android.widget.Toast.makeText(applicationContext,
                        "正在尝试其它音源…", android.widget.Toast.LENGTH_SHORT).show()
                }
                tryOtherPluginsForMediaSource(playItem) { alt ->
                    if (alt != null) {
                        startPlayback(alt)
                    } else {
                        // 其他音源不认识当前歌曲对象时，再按歌名逐个搜索匹配
                        searchOtherPluginsForMediaSource(playItem) { alt2 ->
                            if (alt2 != null) {
                                startPlayback(alt2)
                            } else if (!played.get()) {
                                runOnUiThread {
                                    android.widget.Toast.makeText(applicationContext,
                                        "没有获取到播放地址：可能是会员/版权歌曲，或音源无可用地址",
                                        android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                }
            }
            // 音质回退链可能需要十几秒；超时仍兜底换源
            val watchdog = Runnable { fallbackOnce() }
            mainHandler.postDelayed(watchdog, 18000)
            withPluginFor(playItem) { host ->
                getMediaSourceWithQualityFallback(host, playItem, 3500) { url ->
                    mainHandler.removeCallbacks(watchdog)
                    if (url != null) startPlayback(url) else fallbackOnce()
                }
            }
        } catch (_: Exception) { }
    }

    /* ---------------- 排行榜 ---------------- */

    /** 进入排行榜页：拉取 getTopLists()（返回数组，PluginHost 会包成 data） */
    private fun initTopLists() {
        topListStateValue = "loading"
        topListSongsValue = JSONArray()
        runOnUiThread { nativeUi?.render() }
        try {
            val host = ensurePluginHost()
            if (host == null) {
                topListStateValue = "idle"
                runOnUiThread { nativeUi?.render() }
                return
            }
            host.call("getTopLists", JSONArray()) { result ->
                runOnUiThread {
                    val groups = try {
                        result.optJSONArray("data") ?: result.optJSONArray("list") ?: JSONArray()
                    } catch (_: Throwable) { JSONArray() }
                    val flat = JSONArray()
                    for (gi in 0 until groups.length()) {
                        val g = groups.optJSONObject(gi) ?: continue
                        val arr = g.optJSONArray("data") ?: continue
                        for (i in 0 until arr.length()) {
                            val it = arr.optJSONObject(i) ?: continue
                            if (!it.has("group")) it.put("group", g.optString("title", ""))
                            flat.put(it)
                        }
                    }
                    topListItemsValue = flat
                    topListStateValue = "idle"
                    nativeUi?.render()
                }
            }
        } catch (_: Throwable) {
            topListStateValue = "idle"
        }
    }

    /** 点某个榜单：getTopListDetail(item, 1) 取歌曲 */
    private fun loadTopListDetail(index: Int) {
        if (index < 0) {
            topListSongsValue = JSONArray()
            runOnUiThread { nativeUi?.render() }
            return
        }
        val item = topListItemsValue.optJSONObject(index) ?: return
        topListStateValue = "loading"
        runOnUiThread { nativeUi?.render() }
        try {
            val host = ensurePluginHost()
            if (host == null) {
                topListStateValue = "idle"
                return
            }
            host.call("getTopListDetail", JSONArray().put(item).put(1)) { result ->
                runOnUiThread {
                    val songs = try {
                        result.optJSONArray("musicList")
                            ?: result.optJSONObject("data")?.optJSONArray("musicList")
                            ?: result.optJSONArray("data") ?: JSONArray()
                    } catch (_: Throwable) { JSONArray() }
                    topListSongsValue = songs
                    topListStateValue = "idle"
                    nativeUi?.render()
                }
            }
        } catch (_: Throwable) {
            topListStateValue = "idle"
        }
    }

    /** 退出应用：仅关闭界面（播放服务在后台继续，息屏也能播） */
    private fun exitApp() {
        try {
            moveTaskToBack(true)
        } catch (_: Throwable) { }
    }

    private fun deleteRecent(index: Int) {
        try {
            val out = JSONArray()
            for (i in 0 until recentPlayedValue.length()) {
                if (i == index) continue
                recentPlayedValue.opt(i)?.let { out.put(it) }
            }
            recentPlayedValue = out
            getSharedPreferences("jingting_recent", MODE_PRIVATE).edit()
                .putString("list", out.toString()).apply()
        } catch (_: Throwable) { }
    }

    private fun clearRecent() {
        try {
            recentPlayedValue = JSONArray()
            getSharedPreferences("jingting_recent", MODE_PRIVATE).edit()
                .putString("list", "[]").apply()
        } catch (_: Throwable) { }
    }

    /** 记录最近收听（去重，最多 8 条），并持久化 */
    private fun recordRecentPlayed(item: JSONObject) {
        try {
            val title = item.optString("title")
            val out = JSONArray()
            out.put(JSONObject()
                .put("title", title)
                .put("artist", item.optString("artist", ""))
                .put("album", item.optString("album", ""))
                .put("artwork", item.optString("artwork", ""))
                .put("duration", item.optInt("duration", 0))
                .put("original", item))
            for (i in 0 until recentPlayedValue.length()) {
                val r = recentPlayedValue.optJSONObject(i) ?: continue
                if (r.optString("title") == title && r.optString("artist") == item.optString("artist")) continue
                if (out.length() >= 8) break
                out.put(r)
            }
            recentPlayedValue = out
            getSharedPreferences("jingting_recent", MODE_PRIVATE).edit()
                .putString("list", out.toString()).apply()
        } catch (_: Throwable) { }
    }

    private fun loadRecent() {
        try {
            recentPlayedValue = JSONArray(
                getSharedPreferences("jingting_recent", MODE_PRIVATE).getString("list", "[]") ?: "[]")
        } catch (_: Throwable) { recentPlayedValue = JSONArray() }
    }

    /** 请求插件歌词，解析 LRC 时间轴 */
    private fun loadLyricFromNative(item: JSONObject) {
        try {
            lyricText = ""
            lyricLines = JSONArray()
            withPluginFor(item) { host ->
            host.call("getLyric", JSONArray().put(item)) { result ->
                val lrc = try {
                    result.optString("rawLrc").ifBlank {
                        result.optString("lrc").ifBlank { result.optString("lyric") }
                    }
                } catch (_: Throwable) { "" }
                if (lrc.isBlank()) return@call
                lyricText = lrc
                lyricLines = parseLrc(lrc)
                runOnUiThread {
                    // 播放页优先原地改字幕；其他页面等进入播放页时自然会构建
                    if (nativeUi?.isPlayerPage() == true) {
                        if (nativeUi?.refreshPlayerLyric() != true) nativeUi?.render()
                    }
                }
            }
            }
        } catch (_: Throwable) { }
    }

    /** 解析 LRC：[mm:ss.xx] 歌词 */
    private fun parseLrc(lrc: String): JSONArray {
        val arr = JSONArray()
        try {
            val re = Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\](.*)")
            for (line in lrc.split("\n")) {
                val m = re.find(line) ?: continue
                val min = m.groupValues[1].toIntOrNull() ?: 0
                val sec = m.groupValues[2].toIntOrNull() ?: 0
                val ms = m.groupValues[3].padEnd(3, '0').take(3).toIntOrNull() ?: 0
                val text = m.groupValues[4].trim()
                if (text.isBlank()) continue
                arr.put(JSONObject()
                    .put("time", min * 60000 + sec * 1000 + ms)
                    .put("text", text))
            }
        } catch (_: Throwable) { }
        return arr
    }

    private fun extractUrl(result: JSONObject): String? = extractUrlAny(result, 0)

    private fun extractUrlAny(value: Any?, depth: Int): String? {
        if (depth > 6) return null
        when (value) {
            is String -> return if (value.startsWith("http://") || value.startsWith("https://")) value else null
            is JSONArray -> {
                for (i in 0 until value.length()) {
                    val u = extractUrlAny(value.opt(i), depth + 1)
                    if (u != null) return u
                }
            }
            is JSONObject -> {
                // 常见字段优先，避免误取封面/歌词等 URL
                for (k in listOf("url", "source", "src", "playUrl", "play_url", "data", "result", "payload")) {
                    if (value.has(k)) {
                        val u = extractUrlAny(value.opt(k), depth + 1)
                        if (u != null) return u
                    }
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k in listOf("url", "source", "src", "playUrl", "play_url", "data", "result", "payload")) continue
                    if (k.contains("artwork", true) || k.contains("cover", true) || k.contains("pic", true) || k.contains("image", true)) continue
                    val u = extractUrlAny(value.opt(k), depth + 1)
                    if (u != null) return u
                }
            }
        }
        return null
    }

    private val qualityOrder = arrayOf("standard", "high", "super", "low")

    /** 按音质回退链请求 getMediaSource；任一档成功即回调，全部失败回调 null */
    private fun getMediaSourceWithQualityFallback(
        host: PluginHost,
        item: JSONObject,
        perTryMs: Long = 3500,
        onResult: (String?) -> Unit
    ) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var idx = 0
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun attempt() {
            if (finished.get()) return
            if (idx >= qualityOrder.size) {
                if (finished.compareAndSet(false, true)) onResult(null)
                return
            }
            val q = qualityOrder[idx++]
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            val wd = Runnable { if (done.compareAndSet(false, true)) attempt() }
            handler.postDelayed(wd, perTryMs)
            host.call("getMediaSource", JSONArray().put(item).put(q)) { res ->
                if (!done.compareAndSet(false, true)) return@call
                handler.removeCallbacks(wd)
                val u = extractUrl(res)
                if (u != null) {
                    if (finished.compareAndSet(false, true)) onResult(u)
                } else attempt()
            }
        }
        attempt()
    }

    /* ---------------- 插件管理 ---------------- */

    private fun pluginsArray(): JSONArray {
        return try {
            JSONArray(getSharedPreferences("jingting_plugins", MODE_PRIVATE).getString("list", "[]") ?: "[]")
        } catch (_: Throwable) { JSONArray() }
    }

    private fun savePlugins(arr: JSONArray) {
        try {
            getSharedPreferences("jingting_plugins", MODE_PRIVATE).edit()
                .putString("list", arr.toString()).apply()
        } catch (_: Throwable) { }
    }


    /** 从网址安装插件：拉取 JS 源码后按普通插件加载 */
    private fun installPluginByUrl(url: String) {
        if (!url.startsWith("http")) {
            android.widget.Toast.makeText(applicationContext,
                "请输入 http 开头的插件地址", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            try {
                // 用 OkHttp 之外的轻量方式：直接 UrlConnection 拉取
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12; Watch) JingTing")
                var text = conn.inputStream.bufferedReader().use { it.readText() }
                if (text.isBlank()) {
                    conn.errorStream?.bufferedReader()?.use { text = it.readText() }
                }
                conn.disconnect()
                // 1) 单个插件 JS：不要用文本特征判断（混淆插件没有 module.exports 字样）
                if (!text.trimStart().startsWith("{") && !text.trimStart().startsWith("<")) {
                    runOnUiThread {
                        loadPluginFromNative(text, installUrl = url)
                        android.widget.Toast.makeText(applicationContext,
                            "插件下载成功", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }
                // 2) 订阅源索引 JSON：{ plugins: [{ name, url, version, author, ... }] }
                val index = try { JSONObject(text) } catch (_: Throwable) { null }
                val plugins = index?.optJSONArray("plugins")
                if (plugins != null && plugins.length() > 0) {
                    var ok = 0
                    for (i in 0 until plugins.length()) {
                        val p = plugins.optJSONObject(i) ?: continue
                        val pUrl = p.optString("url")
                        if (pUrl.isBlank()) continue
                        try {
                            val c2 = java.net.URL(pUrl).openConnection() as java.net.HttpURLConnection
                            c2.connectTimeout = 15000
                            c2.readTimeout = 15000
                            c2.instanceFollowRedirects = true
                            c2.setRequestProperty("User-Agent",
                                "Mozilla/5.0 (Linux; Android 12; Watch) JingTing")
                            val src = c2.inputStream.bufferedReader().use { it.readText() }
                            c2.disconnect()
                            // 同宽松判断：只要下载成功且不是 HTML 错误页就装
                            val isHtmlPage = src.trimStart().startsWith("<")
                            if (src.isNotBlank() && !isHtmlPage) {
                                installPluginSource(src, p.optString("name", p.optString("platform", "插件")),
                                    pUrl, p.optString("version", ""), p.optString("author", ""),
                                    p.optString("description", ""))
                                ok++
                            }
                        } catch (_: Throwable) { }
                    }
                    runOnUiThread {
                        android.widget.Toast.makeText(applicationContext,
                            "已安装 $ok 个插件", android.widget.Toast.LENGTH_SHORT).show()
                        nativeUi?.render()
                    }
                    return@Thread
                }
                runOnUiThread {
                    android.widget.Toast.makeText(applicationContext,
                        "不是插件 JS 也不是订阅源索引", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    android.widget.Toast.makeText(applicationContext,
                        "下载失败: " + (e.message ?: ""), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }


    /** 安装一个插件：保存源码与订阅源提供的元数据，并加载到沙箱 */
    private fun installPluginSource(source: String, name: String, url: String,
                                    version: String, author: String, description: String) {
        try {
            val arr = pluginsArray()
            var found = -1
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                if (p.optString("source") == source) { found = i; break }
            }
            val rec = JSONObject()
                .put("name", name.ifBlank { "插件" })
                .put("platform", name.ifBlank { "插件" })   // 沙箱注册表的 key
                .put("source", source)
                .put("enabled", true)
                .put("time", System.currentTimeMillis())
                .put("installUrl", url)
                .put("version", version)
                .put("author", author)
                .put("description", description)
            if (found >= 0) arr.put(found, rec) else arr.put(rec)
            savePlugins(arr)
            // 加载插件并把真实 platform（如 kuwo）回填到记录里。
            // 索引安装给的是显示名（酷我音乐），不能当沙箱注册表的 key。
            loadPluginFromNative(source, name, url)
        } catch (_: Throwable) { }
    }

    private fun loadPluginFromNative(source: String, name: String = "", installUrl: String? = null) {
        if (source.isBlank()) return
        // 粘贴进来的是订阅源 JSON（{plugins:[...]}）→ 转去批量安装
        if (source.trimStart().startsWith("{") && source.contains("\"plugins\"")) {
            try {
                val arr = JSONObject(source).optJSONArray("plugins")
                if (arr != null && arr.length() > 0) {
                    Thread {
                        var ok = 0
                        for (i in 0 until arr.length()) {
                            val p = arr.optJSONObject(i) ?: continue
                            val pUrl = p.optString("url")
                            if (pUrl.isBlank()) continue
                            try {
                                val c = java.net.URL(pUrl).openConnection() as java.net.HttpURLConnection
                                c.connectTimeout = 8000
                                c.readTimeout = 8000
                                c.instanceFollowRedirects = true
                                c.setRequestProperty("User-Agent",
                                    "Mozilla/5.0 (Linux; Android 12; Watch) JingTing")
                                val src = c.inputStream.bufferedReader().use { it.readText() }
                                c.disconnect()
                                if (src.isNotBlank() && !src.trimStart().startsWith("<")) {
                                    installPluginSource(src,
                                        p.optString("name", p.optString("platform", "插件")),
                                        pUrl, p.optString("version", ""),
                                        p.optString("author", ""), p.optString("description", ""))
                                    ok++
                                }
                            } catch (_: Throwable) { }
                        }
                        runOnUiThread {
                            android.widget.Toast.makeText(applicationContext,
                                "已安装 $ok 个插件", android.widget.Toast.LENGTH_SHORT).show()
                            nativeUi?.render()
                        }
                    }.start()
                    return
                }
            } catch (_: Throwable) { }
        }
        try {
            val host = ensurePluginHost() ?: return
            // 加载后拿到插件元数据（platform / version / author / description）
            host.loadSource(source) { info ->
                runOnUiThread {
                    try {
                        val arr = pluginsArray()
                        var updated = false
                        for (i in 0 until arr.length()) {
                            val p = arr.optJSONObject(i) ?: continue
                            if (p.optString("source") == source) {
                                // 保留显示名（如"酷我音乐"），只把 platform 回填成插件声明的标识（如 kuwo）
                                val realPlatform = info.optString("platform", "")
                                if (realPlatform.isNotBlank()) p.put("platform", realPlatform)
                                if (p.optString("name").isBlank()) p.put("name", realPlatform.ifBlank { "插件" })
                                p.put("version", info.optString("version", ""))
                                p.put("author", info.optString("author", ""))
                                p.put("description", info.optString("description", ""))
                                // 保存插件支持的搜索类型（原版据此判断能不能搜 music）
                                info.optJSONArray("supportedSearchType")?.let { p.put("supportedSearchType", it) }
                                info.optJSONArray("supportedMethods")?.let { p.put("supportedMethods", it) }
                                arr.put(i, p)
                                updated = true
                                break
                            }
                        }
                        if (!updated) {
                            arr.put(JSONObject()
                                .put("name", info.optString("platform", name.ifBlank { "插件" }))
                                .put("platform", info.optString("platform", name.ifBlank { "插件" }))
                                .put("version", info.optString("version", ""))
                                .put("author", info.optString("author", ""))
                                .put("description", info.optString("description", ""))
                                .put("source", source)
                                .put("enabled", true)
                                .put("time", System.currentTimeMillis())
                                .put("installUrl", installUrl ?: ""))
                        }
                        savePlugins(arr)
                        nativeUi?.render()
                    } catch (_: Throwable) { }
                }
            }
            runOnUiThread { nativeUi?.render() }
        } catch (_: Throwable) { }
    }

    private fun deletePluginFromNative(index: Int) {
        try {
            val arr = pluginsArray()
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                if (i == index) continue
                arr.opt(i)?.let { out.put(it) }
            }
            savePlugins(out)
        } catch (_: Throwable) { }
    }

    private fun togglePluginFromNative(index: Int) {
        try {
            val arr = pluginsArray()
            val p = arr.optJSONObject(index) ?: return
            val now = !p.optBoolean("enabled", true)
            p.put("enabled", now)
            arr.put(index, p)
            savePlugins(arr)
            if (now) {
                // 启用后立即加载到沙箱
                ensurePluginHost()?.loadSource(p.optString("source", ""))
            }
        } catch (_: Throwable) { }
    }

    private fun activatePluginFromNative(index: Int) {
        try {
            val arr = pluginsArray()
            val p = arr.optJSONObject(index) ?: return
            ensurePluginHost()?.loadSource(p.optString("source", ""))
        } catch (_: Throwable) { }
    }


    /* ---------------- 收藏 ---------------- */

    /** 收藏条目：把 original 里的字段并到外层，供界面与播放使用 */
    private fun favoritesArray(): JSONArray {
        val out = JSONArray()
        for (i in 0 until favCache.length()) {
            val f = favCache.optJSONObject(i) ?: continue
            val orig = f.optJSONObject("original")
            val merged = if (orig != null) JSONObject(orig.toString()) else JSONObject()
            for (k in listOf("title", "artist", "album", "artwork", "duration", "time", "favorite")) {
                if (!merged.has(k) && f.has(k)) merged.put(k, f.opt(k))
            }
            // 保留原始字段，歌词/评论等需要
            merged.put("_fav", true)
            out.put(merged)
        }
        return out
    }

    /** 记住默认搜索音源 */
    private fun rememberSource(name: String) {
        try {
            getSharedPreferences("jingting_prefs", MODE_PRIVATE).edit()
                .putString("default_source", name).apply()
        } catch (_: Throwable) { }
    }

    private fun loadSearchHistory() {
        try {
            val raw = getSharedPreferences("jingting_search_history", MODE_PRIVATE)
                .getString("list", "[]") ?: "[]"
            searchHistoryValue = JSONArray(raw)
        } catch (_: Throwable) { searchHistoryValue = JSONArray() }
    }

    private fun saveSearchHistory(arr: JSONArray) {
        try {
            getSharedPreferences("jingting_search_history", MODE_PRIVATE).edit()
                .putString("list", arr.toString()).apply()
        } catch (_: Throwable) { }
    }

    private fun deleteSearchHistory(index: Int) {
        try {
            val out = JSONArray()
            for (i in 0 until searchHistoryValue.length()) {
                if (i == index) continue
                val q = searchHistoryValue.optString(i)
                if (q.isNotBlank()) out.put(q)
            }
            searchHistoryValue = out
            saveSearchHistory(out)
        } catch (_: Throwable) { }
    }

    private fun clearSearchHistory() {
        try {
            searchHistoryValue = JSONArray()
            saveSearchHistory(searchHistoryValue)
        } catch (_: Throwable) { }
    }

    private fun loadFavorites() {
        try {
            val raw = getSharedPreferences("jingting_favorites", MODE_PRIVATE).getString("list", "[]") ?: "[]"
            favCache = JSONArray(raw)
        } catch (_: Throwable) { favCache = JSONArray() }
    }

    private fun isFav(item: JSONObject): Boolean {
        val t = item.optString("title")
        val a = item.optString("artist")
        for (i in 0 until favCache.length()) {
            val f = favCache.optJSONObject(i) ?: continue
            if (f.optString("title") == t && f.optString("artist") == a) return true
        }
        return false
    }

    private fun toggleFavoriteFromNative(item: JSONObject) {
        val t = item.optString("title")
        val a = item.optString("artist")
        var found = -1
        for (i in 0 until favCache.length()) {
            val f = favCache.optJSONObject(i) ?: continue
            if (f.optString("title") == t && f.optString("artist") == a) { found = i; break }
        }
        val out = JSONArray()
        for (i in 0 until favCache.length()) {
            if (i == found) continue
            favCache.opt(i)?.let { out.put(it) }
        }
        if (found < 0) {
            // 保存时补齐 platform：旧数据/外部来源可能没有，重启后就会找不到插件
            val saved = JSONObject(item.toString())
            if (saved.optString("platform").isBlank()) {
                val cur = currentSourceValue
                if (cur.isNotBlank() && cur != "__all__") {
                    val rec = findPluginRecordExact(cur)
                    saved.put("platform", rec?.optString("platform")?.ifBlank { rec.optString("name") }
                        ?: cur)
                }
            }
            out.put(JSONObject()
                .put("title", t)
                .put("artist", a)
                .put("time", System.currentTimeMillis())
                .put("album", item.optString("album", ""))
                .put("artwork", item.optString("artwork", ""))
                .put("duration", item.optInt("duration", 0))
                .put("original", saved))
        }
        favCache = out
        try {
            getSharedPreferences("jingting_favorites", MODE_PRIVATE).edit()
                .putString("list", out.toString()).apply()
        } catch (_: Throwable) { }
        nativeUi?.render()
        // 给一点反馈：加到收藏 / 取消收藏
        try {
            android.widget.Toast.makeText(applicationContext,
                if (found < 0) "已收藏" else "已取消收藏",
                android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) { }
    }

    private fun deleteFavoriteFromNative(index: Int) {
        try {
            val out = JSONArray()
            for (i in 0 until favCache.length()) {
                if (i == index) continue
                favCache.opt(i)?.let { out.put(it) }
            }
            favCache = out
            getSharedPreferences("jingting_favorites", MODE_PRIVATE).edit()
                .putString("list", favCache.toString()).apply()
            nativeUi?.render()
        } catch (_: Throwable) { }
    }

    private fun clearFavoritesFromNative() {
        try {
            favCache = JSONArray()
            getSharedPreferences("jingting_favorites", MODE_PRIVATE).edit()
                .putString("list", "[]").apply()
            nativeUi?.render()
        } catch (_: Throwable) { }
    }

    /* ---------------- 下载 ---------------- */

    private fun downloadsArray(): JSONArray = dlCache

    private fun refreshDownloadsFromNative() {
        try {
            dlCache = JSONArray(Downloader.list(applicationContext))
        } catch (_: Throwable) { }
        nativeUi?.render()
    }

    private fun deleteDownloadFromNative(index: Int) {
        try {
            val item = dlCache.optJSONObject(index) ?: return
            Downloader.delete(applicationContext, item.optString("name"))
            refreshDownloadsFromNative()
        } catch (_: Throwable) { }
    }

    /** 本地添加插件：系统文件选择器选 .js 插件或订阅源 json */
    private fun pickLocalPlugin() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                    "application/javascript", "text/javascript",
                    "text/plain", "application/json", "text/json"
                ))
            }
            startActivityForResult(intent, 7001)
        } catch (_: Throwable) {
            android.widget.Toast.makeText(applicationContext,
                "无法打开文件选择器", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7001 || resultCode != RESULT_OK) return
        try {
            val uri = data?.data ?: return
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
            if (text.isBlank()) {
                android.widget.Toast.makeText(applicationContext,
                    "文件为空", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "本地插件"
            loadPluginFromNative(text, name, uri.toString())
            android.widget.Toast.makeText(applicationContext,
                "已读取本地文件，正在加载插件…", android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            android.widget.Toast.makeText(applicationContext,
                "读取文件失败", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun downloadFromNative(item: JSONObject) {
        try {
            withPluginFor(item) { host ->
            host.call("getMediaSource", JSONArray().put(item).put("standard")) { result ->
                val url = extractUrl(result)
                if (url == null) {
                    runOnUiThread {
                        try {
                            android.widget.Toast.makeText(applicationContext,
                                "没有获取到下载地址", android.widget.Toast.LENGTH_SHORT).show()
                        } catch (_: Throwable) { }
                    }
                    return@call
                }
                runOnUiThread {
                    try {
                        Downloader.enqueue(applicationContext, url,
                            item.optString("title", ""), item.optString("artist", ""))
                        android.widget.Toast.makeText(applicationContext,
                            "开始下载：" + item.optString("title", "歌曲"),
                            android.widget.Toast.LENGTH_SHORT).show()
                        nativeUi?.render()
                    } catch (e: Throwable) {
                        try {
                            android.widget.Toast.makeText(applicationContext,
                                "下载失败：" + (e.message ?: ""),
                                android.widget.Toast.LENGTH_SHORT).show()
                        } catch (_: Throwable) { }
                    }
                }
            }
            }
        } catch (_: Throwable) { }
    }

    /* ---------------- 播放控制与设置 ---------------- */

    private fun controlPlayer(action: String) {
        try {
            val intent = Intent(applicationContext, PlayerService::class.java)
            intent.action = when (action) {
                "next" -> "NEXT"
                "prev" -> "PREV"
                "stop" -> "STOP"
                else -> "TOGGLE"
            }
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } catch (_: Throwable) { }
    }

    private fun saveSettingFromNative(key: String, value: String) {
        try {
            val v: Any = when {
                value == "true" -> true
                value == "false" -> false
                value.toIntOrNull() != null -> value.toInt()
                else -> value
            }
            AppConfig.save(applicationContext, key, v)
            // 主题色变化 → 刷新通知栏背景/图标颜色
            if (key == "accent") {
                try {
                    startService(Intent(applicationContext, PlayerService::class.java)
                        .setAction("REFRESH_NOTIFY"))
                } catch (_: Throwable) { }
            }
            if (key == "notifyControls") {
                // 打开时若无通知权限，先请求
                try {
                    if (value == "true" && android.os.Build.VERSION.SDK_INT >= 33) {
                        val perm = "android.permission.POST_NOTIFICATIONS"
                        if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(arrayOf(perm), 9001)
                        }
                    }
                } catch (_: Throwable) { }
                // 立即刷新通知栏（开关状态变化）
                try {
                    startService(Intent(applicationContext, PlayerService::class.java)
                        .setAction("REFRESH_NOTIFY"))
                } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }
    }

    private fun settingsJson(): JSONObject =
        JSONObject()
            .put("shape", AppConfig.shape)
            .put("convert", AppConfig.convert)
            .put("theme", AppConfig.theme)
            .put("fontScale", AppConfig.fontScale)
            .put("accent", AppConfig.accent)
            .put("bgMode", AppConfig.bgMode)
            .put("gridsize", AppConfig.gridsize)
            .put("cardPadding", AppConfig.cardPadding)
            .put("textScale", AppConfig.textScale)
            .put("showToplist", AppConfig.showToplist)
            .put("notifyControls", AppConfig.notifyControls)
            .put("showPluginInstall", AppConfig.showPluginInstall)
            .put("homeFormat", AppConfig.homeFormat)
            .put("crownVolume", AppConfig.crownVolume)
            .put("pageOrder", AppConfig.pageOrder)

    private inner class Bridge {
        @JavascriptInterface
        fun getSettings(): String {
            val obj = JSONObject()
                .put("shape", AppConfig.shape)
                .put("convert", AppConfig.convert)
                .put("theme", AppConfig.theme)
                .put("fontScale", AppConfig.fontScale)
            .put("accent", AppConfig.accent)
            .put("bgMode", AppConfig.bgMode)
            .put("gridsize", AppConfig.gridsize)
            .put("cardPadding", AppConfig.cardPadding)
            .put("textScale", AppConfig.textScale)
            .put("showToplist", AppConfig.showToplist)
                .put("keepScreenOn", AppConfig.keepScreenOn)
                .put("lowLatency", AppConfig.lowLatency)
                .put("cacheEnabled", AppConfig.cacheEnabled)
                .put("cacheSizeMb", AppConfig.cacheSizeMb)
                .put("showLyric", AppConfig.showLyric)
            return obj.toString()
        }

        @JavascriptInterface
        fun setSetting(key: String, value: String) {
            val v: Any = when {
                value == "true" -> true
                value == "false" -> false
                value.toIntOrNull() != null -> value.toInt()
                else -> value
            }
            // 尺寸类设置做范围校验：超出合理范围拒绝
            if (v is Int) {
                val ok = when (key) {
                    "gridsize" -> v == 0 || v in 40..600        // 0=自动，40~600 dp
                    "cardPadding" -> v == 0 || v in 0..40       // 0=自动，0~40 dp
                    "textScale" -> v in 70..160                 // 文字缩放 70%~160%
                    else -> true
                }
                if (!ok) {
                    runOnUiThread {
                        android.widget.Toast.makeText(applicationContext,
                            "数值超出合理范围，已忽略", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return
                }
            }
            AppConfig.save(applicationContext, key, v)
            if (key == "fontScale" && v is Int) {
                runOnUiThread { webView?.settings?.textZoom = v }
            }
        }

        @JavascriptInterface
        fun play(url: String, title: String, artist: String, artwork: String) {
            val intent = Intent(applicationContext, PlayerService::class.java)
                .putExtra("url", url)
                .putExtra("title", title)
                .putExtra("artist", artist)
                .putExtra("artwork", artwork)
            intent.action = "PLAY_URL"
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        }

        @JavascriptInterface
        fun control(action: String) {
            val intent = Intent(applicationContext, PlayerService::class.java)
            if (action == "play" || action == "pause" || action == "toggle") {
                intent.action = "TOGGLE"
            } else if (action == "next") {
                intent.action = "NEXT"
            } else if (action == "prev") {
                intent.action = "PREV"
            } else if (action == "stop") {
                intent.action = "STOP"
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        }

        @JavascriptInterface
        fun favorites(): String {
            return getSharedPreferences("jingting_favorites", MODE_PRIVATE).getString("list", "[]") ?: "[]"
        }

        @JavascriptInterface
        fun setFavorites(json: String) {
            getSharedPreferences("jingting_favorites", MODE_PRIVATE).edit().putString("list", json).apply()
        }

        @JavascriptInterface
        fun getState(): String {
            val obj = JSONObject()
                .put("state", PlayerService.lastState)
                .put("position", PlayerService.lastPosition)
                .put("duration", PlayerService.lastDuration)
            return obj.toString()
        }

        @JavascriptInterface
        fun pluginInit() {
            pluginHost?.start()
        }

        @JavascriptInterface
        fun pluginLoad(source: String) {
            pluginHost?.loadSource(source)
        }

        @JavascriptInterface
        fun pluginCall(id: String, method: String, args: String) {
            try {
                val arr = JSONArray(args)
                pluginHost?.call(method, arr) { result ->
                    runOnUiThread {
                        webView?.evaluateJavascript(
                            "window.JingTingNative && window.JingTingNative.onPluginReply('$id', " + result.toString() + ")",
                            null
                        )
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    webView?.evaluateJavascript(
                        "window.JingTingNative && window.JingTingNative.onPluginReply('$id', " +
                            JSONObject().put("error", e.message ?: "args error") + ")", null
                    )
                }
            }
        }

        @JavascriptInterface
        fun download(url: String, title: String, artist: String) {
            runOnUiThread {
                try {
                    Downloader.enqueue(applicationContext, url, title, artist)
                    android.widget.Toast.makeText(applicationContext, "已开始下载", android.widget.Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    android.widget.Toast.makeText(applicationContext, "下载失败: " + (e.message ?: ""), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun downloadList(): String = Downloader.list(applicationContext)

        @JavascriptInterface
        fun downloadDelete(name: String): Boolean = Downloader.delete(applicationContext, name)

        @JavascriptInterface
        fun toast(text: String) {
            runOnUiThread {
                android.widget.Toast.makeText(applicationContext, text, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}
