/*
 * 静听 原生界面（圆屏 / 方屏自适应）
 *
 * 设计要点：
 *  - 圆屏：内容整体内缩到安全区（约 10%），底部导航放在圆心下方
 *  - 方屏/平板：自适应间距
 *  - 支持 首页 / 搜索 / 收藏 / 下载 / 播放 / 设置 六个页面
 *  - 全部用系统控件，不依赖 WebView
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

class NativeUi(private val ctx: Context, private val host: Host) {

    /**
     * 水平分页容器：跟手拖动 + 松手吸附，带过渡动画。
     *
     * - onInterceptTouchEvent 识别横向滑动后接管手势
     * - MOVE 时实时 scrollTo 跟随手指
     * - UP 时按位移比例决定翻页或回弹，用 Scroller 做吸附动画
     */
    private inner class Pager(context: Context) : LinearLayout(context) {
        init {
            clipChildren = true
        }

        private var startX = 0f
        private var startY = 0f
        private var horizontal = false
        private var lyricGesture = false
        private var startScrollX = 0
        private var lastX = 0f
        private var lastTime = 0L
        private var velocity = 0f          // px/s
        private val scroller = android.widget.Scroller(context)
        private val ticker = android.os.Handler(android.os.Looper.getMainLooper())

        private val touchSlop: Int by lazy {
            android.view.ViewConfiguration.get(context).scaledTouchSlop
        }
        private val widthPx: Int get() = resources.displayMetrics.widthPixels

        // 速度阈值（px/s）：快滑即使位移很小也翻页，跟手更顺
        private val minFlingVelocity = 220f

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    lyricGesture = false
                    startX = ev.rawX
                    startY = ev.rawY
                    startScrollX = scrollX
                    lastX = ev.rawX
                    lastTime = ev.eventTime
                    velocity = 0f
                    horizontal = false
                    // 用户再次触摸 → 停掉上次吸附动画
                    scroller.forceFinished(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!horizontal) {
                        val dx = ev.rawX - startX
                        val dy = ev.rawY - startY
                        if (Math.abs(dx) > touchSlop * 1.5f && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                            horizontal = true
                        }
                    }
                }
            }
            return horizontal
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.action) {
                MotionEvent.ACTION_MOVE -> {
                    if (horizontal) {
                        val dt = ev.eventTime - lastTime
                        if (dt > 0) {
                            val v = (ev.rawX - lastX) / (dt / 1000f)
                            velocity = velocity * 0.6f + v * 0.4f
                        }
                        lastX = ev.rawX
                        lastTime = ev.eventTime

                        val dx = ev.rawX - startX
                        val maxScroll = (childCount - 1) * widthPx
                        var target = startScrollX - dx
                        // 首尾页阻尼（负向/超出部分按 0.35 衰减，像 iOS 的橡皮筋）
                        if (target < 0) target *= 0.35f
                        if (target > maxScroll) target = maxScroll + (target - maxScroll) * 0.35f
                        scrollTo(target.toInt().coerceIn(0, maxScroll), 0)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (horizontal) {
                        val dx = ev.rawX - startX
                        val quick = Math.abs(velocity) > minFlingVelocity
                        val targetPage = when {
                            quick && velocity < 0 -> pageIndex + 1
                            quick && velocity > 0 -> pageIndex - 1
                            dx < -widthPx * 0.25f -> pageIndex + 1
                            dx > widthPx * 0.25f -> pageIndex - 1
                            else -> pageIndex
                        }
                        snapTo(targetPage, velocity)
                    }
                    horizontal = false
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (horizontal) snapTo(pageIndex, 0f)
                    horizontal = false
                    lyricGesture = false
                    return true
                }
            }
            return true
        }

        /** 吸附到目标页：按速度给一个更自然的插值时长 */
        private fun snapTo(page: Int, v: Float) {
            val target = page.coerceIn(0, pages.size - 1)
            val targetX = target * widthPx
            val delta = targetX - scrollX
            if (delta == 0) return
            val base = 220f
            val speedFactor = (Math.abs(v) / 2000f).coerceIn(0f, 1f)
            val duration = (base - speedFactor * 90f + Math.abs(delta) * 60f / widthPx).toInt()
                .coerceIn(130, 320)
            scroller.startScroll(scrollX, 0, delta, 0, duration)
            ticker.post(object : Runnable {
                override fun run() {
                    if (scroller.computeScrollOffset()) {
                        scrollTo(scroller.currX, 0)
                        ticker.post(this)
                    } else {
                        if (page != pageIndex) {
                            pageIndex = page
                            rebuildPageAt(page)   // 无动画替换，不闪
                            refreshDots()   // 只更新指示器，不重建整个界面
                            // 滑动切页同样要处理：排行榜加载、进度刷新
                            if (pages.getOrNull(page) == "toplist") {
                                try { host.onEnterTopList() } catch (_: Throwable) { }
                            }
                            progressTicker.removeCallbacks(progressTick)
                            if (pages.getOrNull(page) == "player") progressTicker.post(progressTick)
                            downloadTicker.removeCallbacks(downloadTick)
                            if (pages.getOrNull(page) == "downloads") downloadTicker.post(downloadTick)
                        }
                    }
                }
            })
        }
    }

    interface Host {
        fun show(view: View)
        fun showOverlay(view: View)
        fun hideOverlay()
        fun onSearch(query: String)
        fun onPlay(item: JSONObject)
        fun onPlayInList(item: JSONObject, list: JSONArray)
        fun onToggleFavorite(item: JSONObject)
        fun onDownload(item: JSONObject)
        fun onLoadPlugin(source: String)
        fun onInstallPluginByUrl(url: String)
        fun onPickLocalPlugin()
        fun onControl(action: String)
        fun onSeek(position: Int)
        fun defaultSource(): String
        fun onSetDefaultSource(name: String)
        fun onSetting(key: String, value: String)
        fun onCheckUpdate()
        fun onRefreshDownloads()
        fun onDeleteDownload(index: Int)
        fun onDeleteFavorite(index: Int)
        fun onClearFavorites()
        fun onDeletePlugin(index: Int)
        fun onActivatePlugin(index: Int)
        fun onTogglePlugin(index: Int)
        fun plugins(): JSONArray
        fun isFavorite(item: JSONObject): Boolean
        fun favorites(): JSONArray
        fun downloads(): JSONArray
        fun downloadTasks(): JSONArray
        fun nowPlaying(): JSONObject?
        fun playbackState(): String
        fun playbackPosition(): Int
        fun playbackDuration(): Int
        fun playbackSpeed(): Float
        fun onSpeed(speed: Float)
        fun playbackLoopMode(): Int
        fun onCycleLoop()
        fun onSetLoopMode(mode: Int)
        fun settings(): JSONObject
        fun results(): JSONArray
        fun searchState(): String          // idle | searching | done | fail
        fun searchMessage(): String
        fun searchHasMore(): Boolean
        fun searchMoreLoading(): Boolean
        fun onLoadMoreSearch()
        fun topListItems(): JSONArray
        fun topListSongs(): JSONArray
        fun topListState(): String
        fun topListIndex(): Int
        fun onLoadTopList(index: Int)
        fun onEnterTopList()
        fun sources(): JSONArray          // [{name, enabled}]
        fun currentSource(): String       // 当前搜索源名
        fun onSwitchSource(name: String)  // 切换搜索源（触发重新搜索）
        fun searchHistory(): JSONArray
        fun lyric(): String
        fun lyricLines(): JSONArray
        fun recentPlayed(): JSONArray
        fun onClearSearch()
        fun onExitApp()
        fun onDeleteRecent(index: Int)
        fun onClearRecent()
        fun onDeleteSearchHistory(index: Int)
        fun onClearSearchHistory()
        fun onRemoveFavorite(item: JSONObject)
    }

    private val allPageKeys = listOf(
        "recent", "favorites", "downloads", "toplist", "player", "plugins", "settings", "about")

    /** 页面卡片顺序（首页固定第一位，不参与排序） */
    private fun pageOrderKeys(): List<String> {
        val saved = try { host.settings().optString("pageOrder", "") } catch (_: Throwable) { "" }
        val out = ArrayList<String>()
        for (k in saved.split(",")) {
            val key = k.trim()
            if (key in allPageKeys && !out.contains(key)) out.add(key)
        }
        for (k in allPageKeys) if (!out.contains(k)) out.add(k)
        return out
    }

    private val pages: List<String>
        get() {
            val l = ArrayList<String>()
            l.add("home")
            val showTl = try { host.settings().optBoolean("showToplist", false) } catch (_: Throwable) { false }
            for (k in pageOrderKeys()) {
                if (k == "toplist" && !showTl) continue
                l.add(k)
            }
            return l
        }

    /** 排行榜页显示/隐藏：只插入或移除该子页（位置按页面顺序），不重建整个界面 */
    private fun applyToplistToggle(keepName: String, oldNames: List<String>) {
        try {
            val c = currentContainer ?: run { host.show(build()); return }
            val names = pages
            val keep = keepName
            val w = ctx.resources.displayMetrics.widthPixels
            if (c.childCount == names.size - 1) {
                // 新增 toplist：插入到页序中它应在的位置
                val insertAt = names.indexOf("toplist")
                if (insertAt >= 0) {
                    val page = buildPage(insertAt)
                    page.layoutParams = LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.MATCH_PARENT)
                    c.addView(page, insertAt)
                }
            } else if (c.childCount == names.size + 1) {
                // 移除 toplist：按旧顺序里的位置移除（页序可自定义，不能写死索引）
                val oldIdx = oldNames.indexOf("toplist")
                if (oldIdx >= 0 && oldIdx < c.childCount) c.removeViewAt(oldIdx)
            }
            val newIndex = names.indexOf(keep).coerceAtLeast(0)
            pageIndex = newIndex
            c.scrollTo(newIndex * w, 0)
            refreshDots()
            render()   // 仅原地刷新设置页文字
        } catch (_: Throwable) {
            try { host.show(build()) } catch (_: Throwable) { }
        }
    }

    /** 页面卡片顺序变化：立即重排现有页面视图，保持当前页（如设置）不跳走 */
    private fun applyPageOrderChange(oldNames: List<String>, keepName: String) {
        try {
            val c = currentContainer ?: run { host.show(build()); return }
            val w = ctx.resources.displayMetrics.widthPixels
            val oldViews = HashMap<String, View>()
            for (i in oldNames.indices) {
                val v = c.getChildAt(i) ?: continue
                oldViews[oldNames[i]] = v
            }
            val newNames = pages
            c.removeAllViews()
            for (name in newNames) {
                val v = oldViews[name] ?: buildPage(newNames.indexOf(name))
                v.layoutParams = LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.MATCH_PARENT)
                c.addView(v)
            }
            val newIndex = newNames.indexOf(keepName).coerceAtLeast(0)
            pageIndex = newIndex
            c.scrollTo(newIndex * w, 0)
            refreshDots()
            render()   // 原地刷新设置页内容（保留滚动位置）
        } catch (_: Throwable) {
            try { host.show(build()) } catch (_: Throwable) { }
        }
    }

    /** 设置改变后重建整个界面，并尽量停留在当前页面（pageName 用切换前的名字） */
    fun rebuildPreservingPage(pageName: String? = null) {
        val name = pageName ?: pages.getOrNull(pageIndex) ?: "home"
        var sy = 0
        try {
            val old = currentContainer?.getChildAt(pageIndex)
            if (old is ScrollView) sy = old.scrollY
        } catch (_: Throwable) { }
        pageIndex = pages.indexOf(name).coerceAtLeast(0)
        host.show(build())
        if (sy > 0) {
            progressTicker.post {
                try {
                    val p = currentContainer?.getChildAt(pageIndex)
                    if (p is ScrollView) p.scrollTo(0, sy)
                } catch (_: Throwable) { }
            }
        }
    }
    private var pageIndex = 0
    private var screen: String
        get() = pages[pageIndex]
        set(value) { pageIndex = pages.indexOf(value).coerceAtLeast(0); }

    private var query = ""
    private var pluginText = ""
    private var pluginUrl = ""
    private var showPluginInput = false
    private var currentContainer: LinearLayout? = null
    private var pageDots: LinearLayout? = null
    private var favGroup = 0
    private var playerSeek: android.widget.SeekBar? = null
    private var playerCurLabel: TextView? = null
    private var playerDurLabel: TextView? = null
    private var playerLyricLabel: TextView? = null
    private var playerToggleButton: Button? = null
    private var playerDiscBgView: View? = null
    private var playerCenterDotView: View? = null
    private var playerDurMs: Int = 0
    private var playerDragging = false
    private val lyricOverlayViews = ArrayList<TextView>()
    private var lyricOverlayScroll: ScrollView? = null
    private var lyricOverlaySig: String = ""
    private var panelOverlayRoot: View? = null
    private var favDeleteArmedKey: String = ""
    private var favDeleteArmedAt: Long = 0L
    private val progressTicker = android.os.Handler(android.os.Looper.getMainLooper())
    private val downloadTicker = android.os.Handler(android.os.Looper.getMainLooper())
    private val downloadTick = object : Runnable {
        override fun run() {
            if (pageIndex == pages.indexOf("downloads")) {
                val has = host.downloadTasks().length() > 0
                if (has) { render() }
                downloadTicker.postDelayed(this, 1000)
            }
        }
    }
    private var lastLyricIndex = -2
    private val progressTick = object : Runnable {
        override fun run() {
            if (lyricOverlay) {
                try {
                    val lines = host.lyricLines()
                    if (lines.length() > 0) {
                        val posMs = host.playbackPosition()
                        var li = -1
                        for (i in 0 until lines.length()) {
                            val l = lines.optJSONObject(i) ?: continue
                            if (l.optLong("time") <= posMs) li = i else break
                        }
                        if (li != lastLyricIndex) {
                            lastLyricIndex = li
                            // 歌词变了（刚加载/换歌）才重建；否则只改当前行样式并滚动
                            if (lyricOverlayViews.size != lines.length() || lyricOverlaySig != lyricSig(lines)) {
                                val v = buildLyricsOverlay()
                                lyricOverlayView = v
                                host.showOverlay(v)
                            } else {
                                updateLyricsOverlaySelection(li)
                            }
                        }
                    }
                } catch (_: Throwable) { }
                progressTicker.postDelayed(this, 300)
                return
            }
            if (pageIndex == pages.indexOf("player")) {
                // 歌词行变化 → 只更新歌词文字，不重建页面（避免闪烁与卡顿）
                try {
                    val lines = host.lyricLines()
                    if (lines.length() > 0) {
                        val posMs = host.playbackPosition()
                        var li = -1
                        for (i in 0 until lines.length()) {
                            val l = lines.optJSONObject(i) ?: continue
                            if (l.optLong("time") <= posMs) li = i else break
                        }
                        if (li != lastLyricIndex) {
                            lastLyricIndex = li
                            val lab = playerLyricLabel
                            if (lab != null) {
                                lab.text = lines.optJSONObject(li.coerceAtLeast(0))?.optString("text") ?: ""
                            } else {
                                render()
                                return
                            }
                        }
                    } else if (lastLyricIndex != -2) {
                        lastLyricIndex = -2
                    }
                } catch (_: Throwable) { }
                val sb = playerSeek
                if (sb != null && !playerDragging) {
                    // 真实时长（准备好后才有），用它更新总时长与比例
                    val realDur = try { host.playbackDuration() } catch (_: Throwable) { 0 }
                    if (realDur > 0) {
                        playerDurMs = realDur
                        playerDurLabel?.text = fmt(realDur)
                    }
                    val dur = playerDurMs.coerceAtLeast(1)
                    val p = host.playbackPosition().coerceIn(0, dur)
                    sb.progress = ((p.toLong() * 1000 / dur).toInt()).coerceIn(0, 1000)
                    playerCurLabel?.text = fmt(p)
                }
                progressTicker.postDelayed(this, 300)
            }
        }
    }
    private var showingSources = false
    private var showingDefaultSources = false
    private var showingOrderPanel = false
    private var sourcePanel: LinearLayout? = null
    private var lyricOverlay = false
    private var lyricOverlayView: View? = null

    /** 刷新底部小圆点指示器 */
    private fun refreshDots() {
        val dots = pageDots ?: return
        dots.removeAllViews()
        pages.forEachIndexed { i, _ ->
            val d = View(ctx)
            val size = if (i == pageIndex) 16 else 12
            d.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                leftMargin = 6
                rightMargin = 6
            }
            d.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (i == pageIndex) accent() else c(0x3A))
            }
            dots.addView(d)
        }
    }
    /** 返回上一页；已在首页返回 false，交给系统退出 */
    fun goBack(): Boolean {
        val panel = panelOverlayRoot
        if (panel != null) {
            panelOverlayRoot = null
            closeOverlay(panel)
            return true
        }
        if (lyricOverlay) {
            closeLyrics()
            return true
        }
        if (pageIndex > 0) {
            goTo(pageIndex - 1)
            return true
        }
        return false
    }

    fun attach() {
        host.show(build())
    }

    /**
     * 刷新：只重建当前页内容，复用外层容器，避免整棵视图树被替换造成闪烁。
     */
    /** 重建某一页（导航时刷新，避免看到旧数据） */
    private fun rebuildPageAt(idx: Int) {
        if (idx < 0 || idx >= pages.size) return
        val c = currentContainer ?: return
        try {
            val old = c.getChildAt(idx)
            if (old is ScrollView && swapPageContent(old, idx)) return
        } catch (_: Throwable) { }
        try {
            var saved = 0
            val old = c.getChildAt(idx)
            if (old is ScrollView) saved = old.scrollY
            val page = buildPage(idx)
            page.layoutParams = LinearLayout.LayoutParams(
                ctx.resources.displayMetrics.widthPixels,
                LinearLayout.LayoutParams.MATCH_PARENT)
            if (idx < c.childCount) {
                // 不做淡入：页面替换时先透明再淡入会闪一下
                c.removeViewAt(idx)
                c.addView(page, idx)
                if (saved > 0) page.post { try { page.scrollTo(0, saved) } catch (_: Throwable) { } }
            }
        } catch (_: Throwable) { }
    }

    /** 在当前 ScrollView 内原地换内容：保留滚动位置，避免重建整页导致跳动 */
    private fun swapPageContent(old: ScrollView, idx: Int): Boolean {
        return try {
            val np = buildPage(idx)
            if (np !is ScrollView || np.childCount == 0) return false
            val wrap = np.getChildAt(0)
            np.removeAllViews()
            old.removeAllViews()
            old.addView(wrap)
            true
        } catch (_: Throwable) { false }
    }

    fun render() {
        val c = currentContainer
        if (c == null) { host.show(build()); return }
        val idx = pageIndex

        // 优先原地换内容（不换 ScrollView），滚动位置自然保持，界面不会"震一下"
        var inPlace = false
        try {
            val oldPage = c.getChildAt(idx)
            if (oldPage is ScrollView) inPlace = swapPageContent(oldPage, idx)
        } catch (_: Throwable) { }

        if (!inPlace) {
            // 回退：换整页（少见情况）
            var savedScrollY = 0
            try {
                val oldPage = c.getChildAt(idx)
                if (oldPage is ScrollView) savedScrollY = oldPage.scrollY
            } catch (_: Throwable) { }
            val page = buildPage(idx)
            page.layoutParams = LinearLayout.LayoutParams(
                ctx.resources.displayMetrics.widthPixels,
                LinearLayout.LayoutParams.MATCH_PARENT)
            if (idx < c.childCount) {
                c.removeViewAt(idx)
                c.addView(page, idx)
                c.scrollTo(idx * ctx.resources.displayMetrics.widthPixels, 0)
                if (savedScrollY > 0) {
                    page.post { try { page.scrollTo(0, savedScrollY) } catch (_: Throwable) { } }
                }
            } else {
                host.show(build())
                return
            }
        }
        refreshDots()
        if (pages.getOrNull(idx) == "player") {
            progressTicker.removeCallbacks(progressTick)
            progressTicker.post(progressTick)
        }
        downloadTicker.removeCallbacks(downloadTick)
        if (pages.getOrNull(idx) == "downloads") downloadTicker.post(downloadTick)
    }
    fun setQuery(q: String) { query = q }

    /* ---------------- 尺寸与配色 ---------------- */

    private val isRound: Boolean by lazy {
        try {
            // 系统能明确告诉我们是否圆屏；没有该资源时按尺寸推断
            val sys = ctx.resources.getIdentifier(
                "config_circle_display", "bool", "android")
            if (sys != 0) {
                if (ctx.resources.getBoolean(sys)) return@lazy true
            }
            val dm = ctx.resources.displayMetrics
            val shortSide = minOf(dm.widthPixels, dm.heightPixels)
            val longSide = maxOf(dm.widthPixels, dm.heightPixels)
            val square = longSide - shortSide <= 64
            // 正方形小屏（手表）即视为圆屏；屏幕宽高比接近 1 且短边 < 700px
            square && shortSide < 700
        } catch (_: Throwable) { false }
    }

    /** 屏幕宽度（像素）与密度无关的尺寸辅助 */
    private val density: Float by lazy {
        try { ctx.resources.displayMetrics.density } catch (_: Throwable) { 1f }
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    /** 内容边距：圆屏按屏幕宽度 12% 收进安全区，平板/手机用固定 dp */
    private val pad: Int get() = try {
        val w = ctx.resources.displayMetrics.widthPixels
        // 圆屏：左右留出足够安全区；平板/手机宽松一些
        if (isRound) (w * 0.12f).toInt().coerceAtLeast(dp(8f)) else dp(16f)
    } catch (_: Throwable) { 16 }

    /** 圆屏下更紧凑的间距倍数 */
    private val tight: Float get() = if (isRound) 0.85f else 1f

    private fun c(v: Int) = Color.rgb(v, v, v)

    /** 主题强调色：按设置取色 */
    private fun accent(): Int = try {
        when (host.settings().optString("accent", "blue")) {
            "green" -> Color.rgb(0x35, 0xD0, 0x7F)
            "purple" -> Color.rgb(0xA8, 0x7B, 0xFF)
            "orange" -> Color.rgb(0xFF, 0x9F, 0x43)
            else -> Color.rgb(0x4C, 0x8D, 0xFF)
        }
    } catch (_: Throwable) { Color.rgb(0x4C, 0x8D, 0xFF) }

    /** 背景色：固定深黑（背景自定义选项已移除） */
    private fun bg(): Int = Color.rgb(0x06, 0x06, 0x06)

    /** 强调色上的文字（深色） */
    private fun onAccent() = Color.rgb(0x04, 0x0B, 0x16)

    private fun pill(color: Int, radius: Int = 40): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
        }

    /** 正圆背景（播放按钮用） */
    private fun circle(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    /** 卡片：深色圆角 + 微妙描边，提升层次感 */
    private fun cardBg(): GradientDrawable =
        GradientDrawable().apply {
            setColor(c(0x14))
            cornerRadius = 26f
            setStroke(1, c(0x22))
        }

    /* ---------------- 基础控件 ---------------- */

    /** 文字缩放系数（设置里可调 70-160%） */
    private val textScale: Float
        get() = try {
            val v = host.settings().optInt("textScale", 100)
            (v.coerceIn(70, 160)) / 100f
        } catch (_: Throwable) { 1f }

    private fun label(text: String, size: Float, shade: Int = 0xF3, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = size * textScale
            setTextColor(c(shade))
            gravity = Gravity.CENTER
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.25f)
        }

    /** 单行可滚动文字（跑马灯）：长标题自动滚动，不换行不挤压 */
    private fun marqueeLabel(text: String, size: Float, shade: Int = 0xF3, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = size * textScale
            setTextColor(c(shade))
            gravity = Gravity.START
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            isSelected = true                 // marquee 需要 selected
            marqueeRepeatLimit = -1           // 无限循环
            setHorizontallyScrolling(true)
            setIncludeFontPadding(false)
        }

    private fun btn(text: String, shade: Int = 0x1E, onClick: () -> Unit): Button =
        Button(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(c(0xF3))
            background = pill(c(shade))
            isAllCaps = false
            // 单行 + 自动缩放：避免中文在窄按钮上溢出
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            // 宽屏 / 手表：字号略缩，保证放得下
            setAutoSizeTextTypeUniformWithConfiguration(
                9, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
            setOnClickListener { onClick() }
        }

    private fun primaryBtn(text: String, onClick: () -> Unit): Button =
        btn(text, 0x2E, onClick).apply {
            setTextColor(onAccent())
            background = pill(accent())
        }

    /** 卡片内边距：0=自动（12dp），否则用设置值 */
    private fun cardPad(): Int {
        val v = try { host.settings().optInt("cardPadding", 0) } catch (_: Throwable) { 0 }
        if (v > 0) return dp(v.toFloat())
        // 圆屏更紧凑
        return dp(if (isRound) 9f else 12f)
    }

    private fun card(v: View): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(cardPad(), cardPad(), cardPad(), cardPad())
            addView(v)
        }

    private fun songRow(item: JSONObject, index: Int = -1, queue: JSONArray? = null,
                        onLongPress: (() -> Unit)? = null): View {
        // 默认只显示歌名/歌手；左滑（或长按）在右侧露出圆形操作按钮
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(c(0x14))
            setPadding(dp(12f), dp(10f), dp(8f), dp(10f))
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val title = marqueeLabel(item.optString("title", "未知"), 13f, 0xF3)
        val artist = marqueeLabel(item.optString("artist", ""), 10.5f, 0xA0)
        col.addView(title)
        col.addView(artist)
        box.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 操作区：分隔线 + 圆形按钮（默认隐藏）
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        actions.addView(View(ctx).apply {
            setBackgroundColor(c(0x2A))
            layoutParams = LinearLayout.LayoutParams(dp(1f), dp(26f)).apply { rightMargin = dp(6f) }
        })
        val isFavNow = host.isFavorite(item)
        val fav = btn(if (isFavNow) "♥" else "♡") { host.onToggleFavorite(item) }
        fav.setOnClickListener {
            host.onToggleFavorite(item)
            val now = try { host.isFavorite(item) } catch (_: Throwable) { false }
            fav.text = if (now) "♥" else "♡"
            fav.setTextColor(if (now) accent() else c(0xCC))
        }
        if (isFavNow) fav.setTextColor(accent()) else fav.setTextColor(c(0xCC))
        val dl = btn("↓") { host.onDownload(item) }
        listOf(fav, dl).forEach {
            it.layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { leftMargin = dp(4f) }
            it.textSize = 13f
            it.setPadding(0, 0, 0, 0)
            it.background = circle(c(0x22))
            actions.addView(it)
        }
        box.addView(actions)

        var revealed = false
        fun setRevealed(show: Boolean) {
            revealed = show
            if (show) {
                actions.visibility = View.VISIBLE
                actions.alpha = 0f
                actions.translationX = dp(24f).toFloat()
                actions.animate().alpha(1f).translationX(0f).setDuration(180).start()
            } else {
                actions.animate().alpha(0f).translationX(dp(24f).toFloat()).setDuration(140)
                    .withEndAction { if (!revealed) actions.visibility = View.GONE }.start()
            }
        }
        box.setOnLongClickListener { v ->
            // 长按：轻按回弹，再展开操作（不再用左滑）
            v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }.start()
            if (onLongPress != null) onLongPress.invoke() else setRevealed(!revealed)
            true
        }
        box.setOnClickListener {
            if (queue != null) host.onPlayInList(item, queue) else host.onPlay(item)
            goTo(pages.indexOf("player"))
        }
        return box
    }

    /* ---------------- 页面 ---------------- */

    private fun build(): View {
        // 外层：底部导航 + 可左右滑动的页面容器
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg())
            setPadding(dp(0f), pad, dp(0f), dp(0f))
        }

        // 页面容器（水平分页，带过渡动画）
        val container = Pager(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        pages.forEachIndexed { i, _ ->
            val page = buildPage(i)
            page.layoutParams = LinearLayout.LayoutParams(
                ctx.resources.displayMetrics.widthPixels,
                LinearLayout.LayoutParams.MATCH_PARENT)
            container.addView(page)
        }
        root.addView(container)
        currentContainer = container
        // 定位到当前页（无动画）
        container.post { container.scrollTo(pageIndex * ctx.resources.displayMetrics.widthPixels, 0) }

        // 页面指示器：不占空间的小圆点，代替原来的底部图标栏
        pageDots = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(0f), dp(6f), dp(0f), dp(8f))
        }
        refreshDots()
        root.addView(pageDots)

        return root
    }

    /** 滑动 / 点击切换页面，带过渡动画 */
    fun goTo(index: Int, animate: Boolean = true) {
        val target = index.coerceIn(0, pages.size - 1)
        if (pages.getOrNull(target) == "toplist") {
            try { host.onEnterTopList() } catch (_: Throwable) { }
        }
        val w = ctx.resources.displayMetrics.widthPixels
        if (target != pageIndex) rebuildPageAt(target)
        val c = currentContainer
        if (c != null) {
            if (animate) animateScrollTo(c, target * w) else c.scrollTo(target * w, 0)
        }
        progressTicker.removeCallbacks(progressTick)
        downloadTicker.removeCallbacks(downloadTick)
        if (pages.getOrNull(target) == "downloads") downloadTicker.post(downloadTick)
        if (target == pageIndex) {
            if (pages.getOrNull(target) == "player") progressTicker.post(progressTick)
            return
        }
        pageIndex = target
        refreshDots()
        if (pages.getOrNull(target) == "player") progressTicker.post(progressTick)
    }

    /** 用 Scroller 做平滑吸附：时长按剩余距离计算，离得越远收得越快 */
    private fun animateScrollTo(container: LinearLayout, targetX: Int) {
        val scroller = android.widget.Scroller(ctx)
        val startX = container.scrollX
        val delta = targetX - startX
        if (delta == 0) return
        val duration = (180 + Math.abs(delta) * 140 / ctx.resources.displayMetrics.widthPixels).toInt()
        scroller.startScroll(startX, 0, delta, 0, duration)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val step = object : Runnable {
            override fun run() {
                if (scroller.computeScrollOffset()) {
                    container.scrollTo(scroller.currX, 0)
                    handler.post(this)
                }
            }
        }
        handler.post(step)
    }

    /** 内容最大宽度：平板/横屏时居中，避免行被拉得过宽 */
    private val maxContentWidth: Int by lazy {
        try {
            val dm = ctx.resources.displayMetrics
            minOf(dm.widthPixels, dp(600f))
        } catch (_: Throwable) { 0 }
    }

    private fun buildPage(index: Int): View {
        if (pages.getOrNull(index) != "player") {
            playerSeek = null
            playerCurLabel = null
            playerDragging = false
        }
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, if (isRound) dp(10f) else dp(4f), pad, if (isRound) dp(26f) else dp(10f))
        }
        when (pages[index]) {
            "home" -> buildHome(page)
            "player" -> buildPlayer(page)
            "recent" -> buildRecent(page)
            "favorites" -> buildFavorites(page)
            "downloads" -> buildDownloads(page)
            "toplist" -> buildTopList(page)
            "plugins" -> buildPlugins(page)
            "about" -> buildAbout(page)
            else -> buildSettings(page)
        }
        page.addView(spacer(14))
        // 宽屏时让内容居中且不超过 maxContentWidth
        val wrap = android.widget.FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
            addView(page, android.widget.FrameLayout.LayoutParams(
                if (maxContentWidth > 0) minOf(maxContentWidth,
                    ctx.resources.displayMetrics.widthPixels) else LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        // 给所有可点击元素挂按下反馈（轻微缩小 + 变淡）
        attachPressFeedback(wrap)
        return ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(wrap)
        }
    }

    /** 递归给可点击视图加按下反馈；返回 false 让原来的点击逻辑照常触发 */
    private fun attachPressFeedback(v: android.view.View) {
        if (v.isClickable && v.tag != "jingting_swipe_row") {
            val old = v.getTag(0x7f0f0001)
            if (old == null) {
                v.setTag(0x7f0f0001, "press")
                v.setOnTouchListener { view, ev ->
                    when (ev.actionMasked) {
                        // 只做轻微变淡，不做缩放：缩放会让按钮看起来"震一下"
                        android.view.MotionEvent.ACTION_DOWN -> view.animate()
                            .alpha(0.72f).setDuration(90).start()
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL -> view.animate()
                            .alpha(1f).setDuration(160).start()
                    }
                    false
                }
            }
        }
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) attachPressFeedback(v.getChildAt(i))
        }
    }

    /** 最近收听（独立页面）：可滚动、可删除、可清空 */
    private fun buildRecent(root: LinearLayout) {
        root.addView(label("最近收听", 15f, 0xF3, true))
        root.addView(spacer(4))

        val list = host.recentPlayed()
        if (list.length() == 0) {
            root.addView(label("还没有最近收听记录", 10.5f, 0x7A))
        } else {
            // 管理条：数量 + 清空
            val bar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
            }
            val count = TextView(ctx).apply {
                text = "共 ${list.length()} 首"
                textSize = 10.5f
                setTextColor(c(0x8A))
                background = pill(c(0x1A))
                setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            }
            bar.addView(count)
            val clear = btn("清空") { host.onClearRecent(); render() }
            clear.textSize = 10.5f
            clear.setBackgroundColor(Color.TRANSPARENT)
            clear.setTextColor(c(0xFF6B6B))
            clear.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32f)).apply { leftMargin = dp(8f) }
            bar.addView(clear)
            root.addView(bar)
            root.addView(spacer(6))

            for (i in 0 until list.length()) {
                val it = list.optJSONObject(i) ?: continue
                val box = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                box.addView(songRow(it, queue = list, onLongPress = {
                    box.animate().alpha(0f).setDuration(130).withEndAction {
                        host.onDeleteRecent(i)
                        toast("已删除")
                        render()
                    }.start()
                }), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                root.addView(box)
                root.addView(spacer(5))
            }
        }

        // ---- 搜索历史 ----
        root.addView(spacer(10))
        root.addView(label("搜索历史", 14f, 0xF3, true))
        root.addView(spacer(4))

        val hist = host.searchHistory()
        if (hist.length() == 0) {
            root.addView(label("还没有搜索记录", 10.5f, 0x7A))
            return
        }
        val hbar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
        }
        val hcount = TextView(ctx).apply {
            text = "共 ${hist.length()} 条"
            textSize = 10.5f
            setTextColor(c(0x8A))
            background = pill(c(0x1A))
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        }
        hbar.addView(hcount)
        val hclear = btn("清空") { host.onClearSearchHistory(); render() }
        hclear.textSize = 10.5f
        hclear.setBackgroundColor(Color.TRANSPARENT)
        hclear.setTextColor(c(0xFF6B6B))
        hclear.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(32f)).apply { leftMargin = dp(8f) }
        hbar.addView(hclear)
        root.addView(hbar)
        root.addView(spacer(4))

        for (i in 0 until hist.length()) {
            val q = hist.optString(i)
            if (q.isBlank()) continue
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pill(c(0x14))
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                minimumHeight = dp(50f)
                setOnClickListener {
                    query = q
                    host.onSearch(q)
                    goTo(pages.indexOf("home"))
                }
                setOnLongClickListener { v ->
                    // 长按删除（与最近收听一致，带淡出）
                    v.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(150)
                        .withEndAction {
                            host.onDeleteSearchHistory(i)
                            toast("已删除")
                            render()
                        }.start()
                    true
                }
            }
            row.addView(marqueeLabel(q, 13f, 0xF3), LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            root.addView(spacer(5))
        }
    }

    private fun buildFavorites(root: LinearLayout) {
        root.addView(label("收藏", 15f, 0xF3, true))
        root.addView(spacer(4))

        val list = host.favorites()
        root.addView(spacer(4))
        if (list.length() == 0) {
            root.addView(label("还没有收藏", 11f, 0x7A))
            return
        }
        // 管理条：数量 + 清空
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        }
        val count = TextView(ctx).apply {
            text = "共 ${list.length()} 首"
            textSize = 10.5f
            setTextColor(c(0x8A))
            background = pill(c(0x1A))
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        }
        bar.addView(count)
        root.addView(bar)
        root.addView(spacer(6))

        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            box.addView(songRow(it, queue = list, onLongPress = {
                val key = it.optString("platform") + "|" + it.optString("id") + "|" +
                        it.optString("title") + "|" + it.optString("artist")
                val now = System.currentTimeMillis()
                if (favDeleteArmedKey == key && now - favDeleteArmedAt < 5000) {
                    // 第 2 次长按：删除
                    favDeleteArmedKey = ""
                    box.animate().alpha(0f).setDuration(130).withEndAction {
                        host.onRemoveFavorite(it)
                        toast("已删除收藏")
                        render()
                    }.start()
                } else {
                    // 第 1 次长按：弹出提示（再长按一次删除）
                    favDeleteArmedKey = key
                    favDeleteArmedAt = now
                    toast("再长按一次删除")
                    box.animate().alpha(0.65f).setDuration(120).start()
                    box.postDelayed({
                        if (favDeleteArmedKey == key && favDeleteArmedAt == now) {
                            favDeleteArmedKey = ""
                            box.animate().alpha(1f).setDuration(150).start()
                        }
                    }, 5000)
                }
            }), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(box)
            root.addView(spacer(5))
        }
    }

    private fun buildDownloads(root: LinearLayout) {
        root.addView(label("下载", 15f, 0xF3, true))
        root.addView(spacer(6))

        // 正在下载（带进度条）
        val tasks = host.downloadTasks()
        if (tasks.length() > 0) {
            root.addView(label("正在下载", 11f, 0x8A))
            root.addView(spacer(4))
            for (i in 0 until tasks.length()) {
                val t = tasks.optJSONObject(i) ?: continue
                val title = t.optString("title", "下载中")
                val bytes = t.optLong("bytes", 0)
                val total = t.optLong("total", 0)
                val failed = t.optInt("status", 0) == 16 // DownloadManager.STATUS_FAILED
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = pill(c(0x14))
                    setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                }
                col.addView(label(title, 11f, if (failed) 0xFF6B6B else 0xDD))
                val pct = if (total > 0) ((bytes * 100 / total).toInt()).coerceIn(0, 100) else 0
                val info = if (failed) "下载失败"
                    else if (total > 0) "%.1f / %.1f MB · %d%%".format(bytes / 1048576.0, total / 1048576.0, pct)
                    else "%.1f MB".format(bytes / 1048576.0)
                col.addView(label(info, 9f, 0x88))
                col.addView(spacer(4))
                val pb = android.widget.ProgressBar(ctx, null,
                    android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000
                    progress = if (failed) 0 else (pct * 10)
                    progressTintList = android.content.res.ColorStateList.valueOf(accent())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(8f))
                }
                col.addView(pb)
                root.addView(col)
                root.addView(spacer(5))
            }
            root.addView(spacer(6))
        }

        val list = host.downloads()
        if (list.length() == 0) root.addView(label("还没有下载", 11f, 0x7A))
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val name = item.optString("name", "")
            val mb = "%.1f MB".format(item.optLong("size", 0) / 1024.0 / 1024.0)
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pill(c(0x14))
                setPadding(dp(12f), dp(10f), dp(8f), dp(10f))
                setOnClickListener {
                    host.onPlay(item)
                    goTo(pages.indexOf("player"))
                }
            }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val t = label(name, 12f); t.gravity = Gravity.START
            val s = label(mb, 10f, 0x8A); s.gravity = Gravity.START
            col.addView(t); col.addView(s)
            box.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val del = btn("✕") { host.onDeleteDownload(i) }
            del.layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
            box.addView(del)
            root.addView(box)
            root.addView(spacer(5))
        }
    }

    /** 就地展开/收起音源面板：只改自己，不重建整页，所以不闪 */
    private fun toggleSourcePanel() {
        val panel = sourcePanel ?: return
        showingSources = !showingSources
        if (showingSources) {
            panel.removeAllViews()
            buildSourcePanel(panel)
            panel.visibility = android.view.View.VISIBLE
            panel.alpha = 0f
            panel.animate().alpha(1f).setDuration(160).start()
        } else {
            panel.animate().alpha(0f).setDuration(120).withEndAction {
                panel.removeAllViews()
            }.start()
        }
    }

    /** 构建音源选择面板内容 */
    private fun buildSourcePanel(panel: LinearLayout) {
        val curSrc = host.currentSource()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }

        val srcs = host.sources()
        for (i in 0 until srcs.length()) {
            val it = srcs.optJSONObject(i) ?: continue
            val name = it.optString("name", "")
            if (name.isBlank()) continue
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
                setOnClickListener {
                    showingSources = false
                    host.onSwitchSource(name)
                    panel.removeAllViews()
                    render()
                }
            }
            row.addView(label(if (curSrc == name) "✓ " else "   ", 11f, accent()))
            row.addView(label(name, 11f, if (curSrc == name) 0xF3 else 0xBB),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(row)
        }
        // 直接把所有音源放进页面（页面本身可滚动），避免内层滚动被截断/显示不全
        panel.addView(box, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    /** 设置页默认音源面板：与首页切换同样的展开/收起 */
    private fun toggleDefaultSourcePanel(panel: LinearLayout) {
        showingDefaultSources = !showingDefaultSources
        if (showingDefaultSources) {
            panel.removeAllViews()
            buildDefaultSourcePanel(panel)
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.animate().alpha(1f).setDuration(160).start()
        } else {
            panel.animate().alpha(0f).setDuration(120).withEndAction {
                panel.removeAllViews()
            }.start()
        }
    }

    private fun buildDefaultSourcePanel(panel: LinearLayout) {
        val curDef = host.defaultSource().ifBlank { host.currentSource() }
        val srcs = host.sources()
        if (srcs.length() == 0) {
            panel.addView(label("还没有可用音源，请先到插件页安装", 10f, 0x77))
            return
        }
        for (i in 0 until srcs.length()) {
            val n = srcs.optJSONObject(i)?.optString("name", "") ?: ""
            if (n.isBlank()) continue
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
                background = pill(if (n == curDef) c(0x2A) else c(0x14))
                setOnClickListener {
                    showingDefaultSources = false
                    host.onSetDefaultSource(n)
                    panel.removeAllViews()
                    render()
                }
            }
            row.addView(label(if (n == curDef) "✓ " else "   ", 11f, accent()))
            val nameLabel = label(n, 11.5f, if (n == curDef) 0xF3 else 0xCC)
            nameLabel.gravity = Gravity.START
            nameLabel.maxLines = 2
            row.addView(nameLabel,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            panel.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
        }
    }

    /** 收藏/下载卡片格式：center=居中，classic=原版贴顶 */
    private val centerHomeCards: Boolean
        get() = try { host.settings().optString("homeFormat", "center") == "center" } catch (_: Throwable) { true }

    /** 首页单张卡片（按 key 构建内容），由 buildHome 按顺序拼装 */
    private fun buildHomeCard(key: String, big: Boolean = false): LinearLayout {
        val centerThis = !big && (key == "favorites" || key == "downloads") && centerHomeCards
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(cardPad(), cardPad(), cardPad(), cardPad())
            if (centerThis) gravity = Gravity.CENTER
        }
        when (key) {
            "favorites" -> {
                // 居中大数字 + 首的样式；圆屏等比缩小
                card.addView(label("收藏", if (isRound) 10f else 11f, 0x8A))
                card.addView(spacer(if (isRound) 1 else 2))
                card.addView(label(host.favorites().length().toString(),
                    if (isRound) 14.5f else 20f, 0x4C, true).apply {
                    setTextColor(accent())
                })
                card.addView(label("首", if (isRound) 8.5f else 9.5f, 0x66))
                card.setOnClickListener { goTo(pages.indexOf("favorites")) }
            }
            "downloads" -> {
                card.addView(label("下载", if (isRound) 10f else 11f, 0x8A))
                if (centerThis) {
                    card.addView(spacer(if (isRound) 6 else 8))
                    card.addView(label("↓", if (isRound) 16f else 20f, 0x66))
                    card.addView(spacer(if (isRound) 3 else 4))
                } else {
                    // 原版格式：内容贴顶、图标较小
                    card.addView(spacer(if (isRound) 2 else 4))
                    card.addView(label("↓", if (isRound) 14f else 18f, 0x55))
                }
                card.addView(label("已下载 ${host.downloads().length()} 首",
                    if (isRound) 8.5f else 9.5f, 0x66))
                card.setOnClickListener { goTo(pages.indexOf("downloads")) }
            }
            "toplist" -> {
                card.addView(label("排行榜", if (big) 11.5f else 10.5f, 0x8A))
                card.addView(spacer(2))
                card.addView(label("热门榜单", if (big) 13f else 10f, 0x88))
                if (big) {
                    card.addView(spacer(4))
                    card.addView(label("点击查看榜单", 9.5f, 0x77))
                }
                card.setOnClickListener { goTo(pages.indexOf("toplist")) }
            }
            else -> {
                card.addView(label("最近收听", if (big) 11.5f else 11f, 0x8A))
                card.addView(spacer(4))
                val recentBody = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val recentScroll = ScrollView(ctx).apply {
                    isVerticalScrollBarEnabled = false
                    addView(recentBody)
                }
                card.addView(recentScroll, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                val recentPlayed = host.recentPlayed()
                if (recentPlayed.length() == 0) {
                    recentBody.addView(label("还没有记录", 10f, 0x66))
                } else {
                    // 方屏/平板显示 6 条；圆屏保持 2 条
                    val shown = minOf(recentPlayed.length(), if (isRound) 2 else 6)
                    for (i in 0 until shown) {
                        val it = recentPlayed.optJSONObject(i) ?: continue
                        val rowBox = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        rowBox.addView(compactRow(it.optString("title", ""), it.optString("artist", ""),
                            onClick = {
                                host.onPlayInList(it, recentPlayed)
                                goTo(pages.indexOf("player"))
                            },
                            onLongPress = {
                                rowBox.animate().alpha(0f).setDuration(130).withEndAction {
                                    host.onDeleteRecent(i)
                                    toast("已删除")
                                    render()
                                }.start()
                            }
                        ), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        recentBody.addView(rowBox)
                        recentBody.addView(spacer(3))
                    }
                    // 首页不再提供“清空最近收听”（独立最近收听页仍有清空）
                }
                card.setOnClickListener { goTo(pages.indexOf("recent")) }
            }
        }
        return card
    }

    /** 设置页卡片顺序面板：和默认音源一样点击展开/收起 */
    private fun toggleOrderPanel(panel: LinearLayout) {
        showingOrderPanel = !showingOrderPanel
        if (showingOrderPanel) {
            panel.removeAllViews()
            buildOrderPanel(panel)
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.animate().alpha(1f).setDuration(160).start()
        } else {
            panel.animate().alpha(0f).setDuration(120).withEndAction {
                panel.removeAllViews()
            }.start()
        }
    }

    private fun buildOrderPanel(panel: LinearLayout) {
        val order = pageOrderKeys()
        val names = mapOf("recent" to "最近收听", "favorites" to "收藏",
            "downloads" to "下载", "toplist" to "排行榜", "player" to "播放",
            "plugins" to "插件", "settings" to "设置", "about" to "关于")
        val showTl = host.settings().optBoolean("showToplist", false)
        for (i in order.indices) {
            val key = order[i]
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pill(c(0x12))
                setPadding(dp(8f), dp(5f), dp(4f), dp(5f))
            }
            val sb = StringBuilder(names[key] ?: key)
            if (key == "toplist" && !showTl) sb.append("（需开启显示）")
            val nameLabel = label(sb.toString(), 10.5f, 0xDD)
            nameLabel.gravity = Gravity.START
            nameLabel.maxLines = 2
            row.addView(nameLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val up = btn("↑") {
                if (i > 0) {
                    val oldNames = pages.toList()
                    val keep = pages.getOrNull(pageIndex) ?: "settings"
                    val l = ArrayList(order)
                    val t = l[i]; l[i] = l[i - 1]; l[i - 1] = t
                    host.onSetting("pageOrder", l.joinToString(","))
                    applyPageOrderChange(oldNames, keep)
                }
            }
            up.layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply { leftMargin = dp(2f) }
            up.textSize = 11f
            up.setBackgroundColor(Color.TRANSPARENT)
            up.setTextColor(if (i > 0) c(0xAA) else c(0x33))
            row.addView(up)
            val down = btn("↓") {
                if (i < order.size - 1) {
                    val oldNames = pages.toList()
                    val keep = pages.getOrNull(pageIndex) ?: "settings"
                    val l = ArrayList(order)
                    val t = l[i]; l[i] = l[i + 1]; l[i + 1] = t
                    host.onSetting("pageOrder", l.joinToString(","))
                    applyPageOrderChange(oldNames, keep)
                }
            }
            down.layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f))
            down.textSize = 11f
            down.setBackgroundColor(Color.TRANSPARENT)
            down.setTextColor(if (i < order.size - 1) c(0xAA) else c(0x33))
            row.addView(down)
            panel.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
        }
        panel.addView(spacer(4))
        panel.addView(btn("恢复默认顺序") {
            val oldNames = pages.toList()
            val keep = pages.getOrNull(pageIndex) ?: "settings"
            host.onSetting("pageOrder", "recent,favorites,downloads,toplist,player,plugins,settings,about")
            applyPageOrderChange(oldNames, keep)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(if (isRound) 38f else 34f))
            textSize = 10.5f
        })
    }

    private fun buildHome(root: LinearLayout) {
        // ---- 顶部搜索框 ----
        val searchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(ctx).apply {
            hint = "搜索歌曲 / 歌手"
            setText(query)
            setTextColor(c(0xF3))
            setHintTextColor(c(0x77))
            textSize = 12.5f
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            background = pill(c(0x18))
            maxLines = 1
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        input.setOnEditorActionListener { _, actionId, event ->
            val enterDown = event != null &&
                event.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                event.action == android.view.KeyEvent.ACTION_DOWN
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH || enterDown) {
                query = input.text.toString()
                host.onSearch(query)
                render()
                try {
                    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
                        as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(input.windowToken, 0)
                } catch (_: Throwable) { }
                true
            } else false
        }
        input.layoutParams = LinearLayout.LayoutParams(0, dp(if (isRound) 34f else 38f), 1f)
        val go = btn("⌕") {
            query = input.text.toString()
            host.onSearch(query)
            render()
        }
        go.layoutParams = LinearLayout.LayoutParams(dp(if (isRound) 34f else 38f), dp(if (isRound) 34f else 38f)).apply { leftMargin = dp(4f) }
        go.setTextColor(accent())
        go.setBackgroundColor(Color.TRANSPARENT)
        searchRow.addView(input)
        searchRow.addView(go)

        // 音源行本身可点开切换面板（不再显示倒三角）
        root.addView(searchRow)
        root.addView(spacer(6))

        // 当前音源提示条（小字），点倒三角可切换
        val curSrc = host.currentSource()
        val srcLabel = curSrc.ifBlank { "未选择" }
        val srcRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), 0, dp(4f), dp(4f))
        }
        val srcText = label("音源：$srcLabel", 9.5f, 0x77)
        srcText.gravity = Gravity.START
        srcRow.addView(srcText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        srcRow.addView(label("切换", 9f, 0x55))
        srcRow.setOnClickListener { toggleSourcePanel() }
        root.addView(srcRow)
        root.addView(spacer(4))

        // 音源选择列表（点倒三角展开）：放到 sourcePanel 里，用高度动画表现
        sourcePanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        if (showingSources) buildSourcePanel(sourcePanel!!)
        root.addView(sourcePanel)
        if (showingSources && sourcePanel != null) {
            sourcePanel!!.alpha = 0f
            sourcePanel!!.animate().alpha(1f).setDuration(160).start()
        }
        root.addView(spacer(8))

        // 搜索中 / 搜索结果（有结果时占满主体）
        val results = host.results()
        val searching = host.searchState() == "searching"
        if (searching) {
            root.addView(label("搜索中…", 11f, 0x8A))
            return
        }
        val failMsg = host.searchMessage()
        if (failMsg.isNotBlank()) {
            root.addView(label(failMsg, 10.5f, 0xFF6B6B))
            root.addView(spacer(6))
        }
        if (results.length() > 0) {
            // 结果页：顶部一条"返回主页"，点它清空结果回到三格首页
            val backRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(2f), dp(4f), dp(6f))
                setOnClickListener {
                    host.onClearSearch()
                    render()
                }
            }
            val back = label("‹ 返回主页", 11f, 0xAA)
            back.gravity = Gravity.START
            backRow.addView(back, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            backRow.addView(label("${results.length()} 个结果", 9.5f, 0x77))
            root.addView(backRow)
            root.addView(spacer(2))

            for (i in 0 until results.length()) {
                val it = results.optJSONObject(i) ?: continue
                root.addView(songRow(it, i, results))
                root.addView(spacer(5))
            }
            // 翻页：还有下一页时显示"加载更多"
            if (host.searchMoreLoading()) {
                root.addView(label("加载中…", 11f, 0x8A))
            } else if (host.searchHasMore()) {
                root.addView(spacer(2))
                val more = btn("加载更多") { host.onLoadMoreSearch() }
                more.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42f))
                root.addView(more)
            }
            return
        }

        // ---- 首页卡片：按设置顺序排列（第一张为左侧大卡，其余右侧堆叠） ----
        val screenH = ctx.resources.displayMetrics.heightPixels
        val custom = try { host.settings().optInt("gridsize", 0) } catch (_: Throwable) { 0 }
        val showTlNow = host.settings().optBoolean("showToplist", false)
        val bodyHeight = if (custom > 0) {
            dp(custom.toFloat())
        } else if (isRound) {
            // 圆屏：宽度受限，纵向加大纵深；开启排行榜时右侧三张卡片需要更多高度
            (screenH * (if (showTlNow) 0.90f else 0.60f)).toInt().coerceAtLeast(dp(120f))
        } else {
            dp(260f)
        }
        val orderedKeys = ArrayList<String>().apply {
            add("recent"); add("favorites"); add("downloads")
            if (showTlNow) add("toplist")
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, bodyHeight)
        }
        val firstKey = orderedKeys.firstOrNull() ?: "recent"
        body.addView(buildHomeCard(firstKey, true), LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.MATCH_PARENT, 2f))
        val rightCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 2f)
        }
        val smallKeys = orderedKeys.drop(1)
        for ((idx, key) in smallKeys.withIndex()) {
            rightCol.addView(buildHomeCard(key), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            if (idx < smallKeys.size - 1) rightCol.addView(spacer(6))
        }
        body.addView(rightCol)
        root.addView(body)
        root.addView(spacer(8))

        // ---- 底部播放条（点开进入详细播放页）----
        val item = host.nowPlaying()
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg()
            setPadding(dp(12f), dp(6f), dp(8f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(58f))
            setOnClickListener { if (item != null) goTo(pages.indexOf("player")) }
        }
        val barText = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val t1 = marqueeLabel(
            if (item == null) "未在播放" else item.optString("title", ""),
            12f, if (item == null) 0x88 else 0xF3
        )
        val t2 = marqueeLabel(
            if (item == null) "搜索一首歌开始" else item.optString("artist", ""),
            9.5f, 0x88
        )
        barText.addView(t1)
        barText.addView(t2)
        bar.addView(barText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 首页只放一个播放开关；切歌放到详细播放页
        val playBtn = primaryBtn(if (host.playbackState() == "playing") "❚❚" else "▶") {
            if (item != null) {
                host.onControl("toggle")
                render()
            } else {
                toast("还没有播放歌曲")
            }
        }
        playBtn.layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
        playBtn.textSize = 14f
        playBtn.background = circle(accent())
        bar.addView(playBtn)
        root.addView(bar)          // ← 之前漏了这行，导致播放条从未显示
        root.addView(spacer(8))

        // ---- 退出应用：独立卡片放在最下面 ----
        val exitCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg()
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener { host.onExitApp() }
        }
        val exitIcon = label("✕", 15f, 0x88)
        exitIcon.gravity = Gravity.CENTER
        exitIcon.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(10f)
        }
        exitCard.addView(exitIcon)
        val exitText = label("退出应用", 12f, 0xAA)
        exitText.gravity = Gravity.START
        exitCard.addView(exitText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        exitCard.addView(label("›", 14f, 0x77))
        root.addView(exitCard)
    }

    /** 首页小卡片里的紧凑行 */
    private fun compactRow(title: String, subtitle: String,
                           onLongPress: (() -> Unit)? = null, onClick: () -> Unit): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(c(0x1A))
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            setOnClickListener { onClick() }
            if (onLongPress != null) {
                setOnLongClickListener { v ->
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).withEndAction {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                    }.start()
                    onLongPress.invoke()
                    true
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val a = marqueeLabel(title, 10.5f, 0xE0)
        row.addView(a)
        if (subtitle.isNotBlank()) {
            val b = marqueeLabel(subtitle, 8.5f, 0x77)
            row.addView(b)
        }
        return row
    }

    /** 播放设置面板：循环模式 + 倍速（替换原评论入口） */
    private fun openPlaySettings() {
        try {
            val w = ctx.resources.displayMetrics.widthPixels
            val root = android.widget.FrameLayout(ctx).apply {
                setBackgroundColor(Color.argb(0xB8, 0, 0, 0))
                isClickable = true
                setOnClickListener { closeOverlay(this) }
            }
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg()
                setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                isClickable = true
            }
            root.addView(card, android.widget.FrameLayout.LayoutParams(
                if (isRound) (w * 0.82f).toInt() else minOf(dp(340f), (w * 0.9f).toInt()),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER })

            card.addView(label("播放设置", 14f, 0xF3, true))
            card.addView(spacer(8))

            val loopTitle = label("循环模式", 10f, 0x88)
            loopTitle.gravity = Gravity.START
            card.addView(loopTitle)
            card.addView(spacer(2))
            val loopRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val loopNames = listOf("列表循环", "单曲循环", "顺序播放")
            var curLoop = host.playbackLoopMode()
            val loopButtons = ArrayList<Button>()
            for (mode in 0..2) {
                val b = btn(loopNames[mode]) { }
                b.layoutParams = LinearLayout.LayoutParams(0, dp(if (isRound) 42f else 38f), 1f)
                if (mode == curLoop) { b.setTextColor(onAccent()); b.background = pill(accent()) }
                else { b.setTextColor(c(0xAA)); b.setBackgroundColor(Color.TRANSPARENT) }
                loopButtons.add(b)
                loopRow.addView(b)
            }
            for (mode in 0..2) {
                loopButtons[mode].setOnClickListener {
                    curLoop = mode
                    for (i in loopButtons.indices) {
                        if (i == mode) {
                            loopButtons[i].setTextColor(onAccent())
                            loopButtons[i].background = pill(accent())
                        } else {
                            loopButtons[i].setTextColor(c(0xAA))
                            loopButtons[i].setBackgroundColor(Color.TRANSPARENT)
                        }
                    }
                    host.onSetLoopMode(mode)
                }
            }
            card.addView(loopRow)
            card.addView(spacer(8))

            val speedTitle = label("播放倍速", 10f, 0x88)
            speedTitle.gravity = Gravity.START
            card.addView(speedTitle)
            card.addView(spacer(2))
            val speedRows = if (isRound)
                listOf(listOf(0.75f, 1.0f, 1.25f), listOf(1.5f, 2.0f))
            else listOf(listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f))
            var curSpeed = host.playbackSpeed()
            val speedButtons = ArrayList<Pair<Float, Button>>()
            for (rowItems in speedRows) {
                val sr = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                for (sp in rowItems) {
                    val b = btn(if (sp == 1.0f) "1x" else "${sp}x") { }
                    b.layoutParams = LinearLayout.LayoutParams(0, dp(if (isRound) 40f else 36f), 1f)
                    if (kotlin.math.abs(sp - curSpeed) < 0.01f) {
                        b.setTextColor(accent()); b.background = pill(c(0x2A))
                    } else {
                        b.setTextColor(c(0x99)); b.setBackgroundColor(Color.TRANSPARENT)
                    }
                    speedButtons.add(sp to b)
                    sr.addView(b)
                }
                card.addView(sr)
                card.addView(spacer(3))
            }
            for (pair in speedButtons) {
                val sp = pair.first
                pair.second.setOnClickListener {
                    curSpeed = sp
                    for ((v, b) in speedButtons) {
                        if (kotlin.math.abs(v - sp) < 0.01f) {
                            b.setTextColor(accent()); b.background = pill(c(0x2A))
                        } else {
                            b.setTextColor(c(0x99)); b.setBackgroundColor(Color.TRANSPARENT)
                        }
                    }
                    host.onSpeed(sp)
                }
            }
            card.addView(spacer(6))

            val close = primaryBtn("完成") { closeOverlay(root) }
            close.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(if (isRound) 42f else 38f))
            card.addView(close)

            root.alpha = 0f
            panelOverlayRoot = root
            host.showOverlay(root)
            root.animate().alpha(1f).setDuration(150).start()
            card.scaleX = 0.94f; card.scaleY = 0.94f
            card.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        } catch (_: Throwable) { }
    }

    private fun closeOverlay(root: View) {
        if (panelOverlayRoot === root) panelOverlayRoot = null
        try {
            root.animate().alpha(0f).setDuration(120).withEndAction {
                try { host.hideOverlay() } catch (_: Throwable) { }
            }.start()
        } catch (_: Throwable) {
            try { host.hideOverlay() } catch (_: Throwable) { }
        }
    }

    private fun lyricSig(lines: JSONArray): String {
        val n = lines.length()
        if (n == 0) return "0"
        val first = lines.optJSONObject(0)?.optString("text") ?: ""
        val last = lines.optJSONObject(n - 1)?.optString("text") ?: ""
        return "$n|$first|$last|${first.length + last.length}"
    }

    /** 全屏字幕：只改当前行样式并滚动（不重建界面） */
    private fun updateLyricsOverlaySelection(li: Int) {
        try {
            if (lyricOverlayViews.isEmpty()) return
            val cur = li.coerceIn(0, lyricOverlayViews.size - 1)
            for (i in lyricOverlayViews.indices) {
                val tv = lyricOverlayViews[i]
                tv.textSize = (if (i == cur) 15f else 11f) * textScale
                tv.setTextColor(if (i == cur) accent() else c(0x66))
            }
            val sv = lyricOverlayScroll ?: return
            val cv = lyricOverlayViews[cur]
            sv.smoothScrollTo(0, (cv.top - sv.height / 2 + cv.height / 2).coerceAtLeast(0))
        } catch (_: Throwable) { }
    }

    /** 打开全屏歌词（字幕）：点击播放页歌词进入 */
    private fun openLyrics() {
        try {
            panelOverlayRoot = null
            lyricOverlay = true
            val v = buildLyricsOverlay()
            lyricOverlayView = v
            v.alpha = 0f
            host.showOverlay(v)
            v.animate().alpha(1f).setDuration(180).start()
            progressTicker.removeCallbacks(progressTick)
            progressTicker.post(progressTick)
        } catch (_: Throwable) { lyricOverlay = false }
    }

    /** 关闭全屏字幕，回到播放页 */
    private fun closeLyrics() {
        lyricOverlay = false
        lyricOverlayViews.clear()
        lyricOverlayScroll = null
        progressTicker.removeCallbacks(progressTick)
        val v = lyricOverlayView
        lyricOverlayView = null
        if (v != null) {
            v.animate().alpha(0f).setDuration(120).withEndAction {
                try { host.hideOverlay() } catch (_: Throwable) { }
                progressTicker.post(progressTick)
            }.start()
        } else {
            try { host.hideOverlay() } catch (_: Throwable) { }
            progressTicker.post(progressTick)
        }
    }

    /** 全屏字幕页（圆屏适配：左右留安全区、上下避开圆边；长按返回） */
    private fun buildLyricsOverlay(): View {
        val w = ctx.resources.displayMetrics.widthPixels
        val h = ctx.resources.displayMetrics.heightPixels
        val root = android.widget.FrameLayout(ctx).apply { setBackgroundColor(bg()) }
        lyricOverlayViews.clear()
        lyricOverlayScroll = null

        val lines = host.lyricLines()
        var cur = -1
        try {
            val posMs = host.playbackPosition()
            for (i in 0 until lines.length()) {
                val l = lines.optJSONObject(i) ?: continue
                if (l.optLong("time") <= posMs) cur = i else break
            }
        } catch (_: Throwable) { }
        if (cur < 0) cur = 0

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(10f), 0, dp(10f))
        }
        var curView: View? = null
        if (lines.length() == 0) {
            box.addView(label("暂无歌词", 14f, 0x88))
        } else {
            for (i in 0 until lines.length()) {
                val l = lines.optJSONObject(i) ?: continue
                val text = l.optString("text").ifBlank { "♪" }
                val isCur = i == cur
                val tv = label(text, if (isCur) 15f else 11f, if (isCur) 0xF3 else 0x66)
                tv.gravity = Gravity.CENTER
                tv.maxLines = 2
                if (isCur) {
                    tv.setTextColor(accent())
                    curView = tv
                }
                lyricOverlayViews.add(tv)
                box.addView(tv, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6f); bottomMargin = dp(6f)
                })
            }
        }

        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(box)
        }
        lyricOverlayScroll = scroll
        lyricOverlaySig = lyricSig(lines)
        lastLyricIndex = cur
        val side = if (isRound) (w * 0.16f).toInt() else dp(16f)
        val vert = if (isRound) (h * 0.10f).toInt() else dp(20f)
        root.addView(scroll, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT).apply {
            leftMargin = side; rightMargin = side; topMargin = vert; bottomMargin = vert
        })

        // 长按任意位置返回播放（不再点按/左滑返回；返回按钮已移除）
        val lpHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var lpRunnable: Runnable? = null
        var lpDownX = 0f
        var lpDownY = 0f
        scroll.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lpDownX = ev.rawX
                    lpDownY = ev.rawY
                    lpRunnable?.let { lpHandler.removeCallbacks(it) }
                    val r = Runnable { lpRunnable = null; closeLyrics() }
                    lpRunnable = r
                    lpHandler.postDelayed(r, 550)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(ev.rawX - lpDownX) > dp(14f) ||
                        Math.abs(ev.rawY - lpDownY) > dp(14f)) {
                        lpRunnable?.let { lpHandler.removeCallbacks(it) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lpRunnable?.let { lpHandler.removeCallbacks(it) }
                    lpRunnable = null
                }
            }
            false
        }

        val hint = label("长按任意位置返回播放", 9.5f, 0x55)
        root.addView(hint, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = if (isRound) (h * 0.06f).toInt() else dp(10f)
        })

        // 自动滚到当前行
        scroll.post {
            try {
                val cv = curView
                if (cv != null) {
                    scroll.scrollTo(0, (cv.top - scroll.height / 2 + cv.height / 2).coerceAtLeast(0))
                }
            } catch (_: Throwable) { }
        }
        return root
    }

    private fun buildPlayer(root: LinearLayout) {
        playerLyricLabel = null
        playerDurLabel = null
        playerToggleButton = null
        playerDiscBgView = null
        playerCenterDotView = null
        val item = host.nowPlaying()
        root.addView(label("播放", 15f, 0xF3, true))
        root.addView(spacer(6))

        // ---- 唱片：圆形底盘 + 中心圆点，播放时显示绿色描边 ----
        val discSize = dp(if (isRound) 110f else 150f)
        val disc = android.widget.FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(discSize, discSize).apply {
                gravity = Gravity.CENTER
                topMargin = 4
                bottomMargin = 10
            }
        }
        val discBg = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c(0x14))
                setStroke(2, if (host.playbackState() == "playing") accent() else c(0x2A))
            }
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
        }
        val centerDot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (host.playbackState() == "playing") accent() else c(0x33))
            }
            layoutParams = android.widget.FrameLayout.LayoutParams(dp(22f), dp(22f)).apply { gravity = Gravity.CENTER }
        }
        playerDiscBgView = discBg
        playerCenterDotView = centerDot
        disc.addView(discBg)
        disc.addView(centerDot)
        root.addView(disc)

        if (item == null) {
            root.addView(label("未在播放", 13f, 0x88))
            root.addView(label("在上面搜索一首歌开始播放", 10.5f, 0x66))
            return
        }

        // ---- 标题 / 歌手 ----
        val title = label(item.optString("title", ""), 14f, 0xF3, true)
        title.maxLines = 1
        root.addView(title)
        root.addView(label(item.optString("artist", ""), 11f, 0x99))
        root.addView(spacer(4))

        // ---- 歌词：当前行，点击进入全屏字幕 ----
        val lines = host.lyricLines()
        val lyricBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(c(0x14))
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            setOnClickListener { openLyrics() }
        }
        if (lines.length() > 0) {
            var idx = -1
            val posMs = host.playbackPosition()
            for (i in 0 until lines.length()) {
                val l = lines.optJSONObject(i) ?: continue
                if (l.optLong("time") <= posMs) idx = i else break
            }
            val cur = if (idx >= 0) lines.optJSONObject(idx)?.optString("text") ?: ""
            else lines.optJSONObject(0)?.optString("text") ?: ""
            val lyricLabel = label(cur, 11.5f, 0x4C).apply { setTextColor(accent()) }
            lyricLabel.maxLines = 2
            playerLyricLabel = lyricLabel
            lyricBox.addView(lyricLabel)
            lyricBox.addView(spacer(2))
            lyricBox.addView(label("点击查看全屏字幕", 9f, 0x66))
        } else {
            lyricBox.addView(label("暂无歌词（点击查看字幕）", 10f, 0x66))
        }
        root.addView(lyricBox)
        root.addView(spacer(6))

        // ---- 进度条（可拖动）----
        val pos = host.playbackPosition()
        val realDur0 = try { host.playbackDuration() } catch (_: Throwable) { 0 }
        val dur = if (realDur0 > 0) realDur0 else (item.optInt("duration", 0) * 1000).coerceAtLeast(1)
        val curLabel = label(fmt(pos), 9.5f, 0x77)
        val durLabel = label(fmt(dur), 9.5f, 0x77)
        playerDurLabel = durLabel
        val seek = android.widget.SeekBar(ctx).apply {
            max = 1000
            progress = ((pos.toLong() * 1000 / dur).toInt()).coerceIn(0, 1000)
            progressTintList = android.content.res.ColorStateList.valueOf(accent())
            thumbTintList = android.content.res.ColorStateList.valueOf(accent())
            background = null
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) curLabel.text = fmt((dur.toLong() * value / 1000).toInt())
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {
                playerDragging = true
            }
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                playerDragging = false
                val v = sb?.progress ?: 0
                host.onSeek((dur.toLong() * v / 1000).toInt())
            }
        })
        playerSeek = seek
        playerCurLabel = curLabel
        playerDurMs = dur
        root.addView(seek)
        val timeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 时间标签贴齐进度条两端（原来居中导致看起来比例怪）
        curLabel.gravity = Gravity.START
        durLabel.gravity = Gravity.END
        timeRow.addView(curLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(durLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(timeRow)
        root.addView(spacer(10))

        // ---- 播放控制 ----
        val ctrl = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val prev = btn("⏮") { host.onControl("prev") }
        prev.layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f))
        prev.textSize = 12f
        prev.setTextColor(accent())
        prev.setBackgroundColor(Color.TRANSPARENT)
        val toggle = primaryBtn(if (host.playbackState() == "playing") "❚❚" else "▶") { host.onControl("toggle") }
        playerToggleButton = toggle
        toggle.layoutParams = LinearLayout.LayoutParams(dp(64f), dp(64f))
        toggle.textSize = 16f
        toggle.background = circle(accent())
        val next = btn("⏭") { host.onControl("next") }
        next.layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f))
        next.textSize = 12f
        next.setTextColor(accent())
        next.setBackgroundColor(Color.TRANSPARENT)
        ctrl.addView(prev); ctrl.addView(toggle); ctrl.addView(next)
        root.addView(ctrl)
        root.addView(spacer(4))

        // ---- 收藏 / 下载 / 播放设置 ----
        val extra = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val fav = btn(if (host.isFavorite(item)) "♥" else "♡") { host.onToggleFavorite(item); render() }
        val dl = btn("↓") { host.onDownload(item); toast("已开始下载") }
        val ps = btn("⚙") { openPlaySettings() }
        listOf(fav, dl, ps).forEach {
            it.layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f)
            it.textSize = 13f
            it.setBackgroundColor(Color.TRANSPARENT)
            it.setTextColor(c(0xAA))
            extra.addView(it)
        }
        root.addView(extra)
    }

    /** 当前是否在播放页（状态广播时可只刷新按钮，避免整页重建卡顿） */
    fun isPlayerPage(): Boolean = pages.getOrNull(pageIndex) == "player"

    /** 状态变化时原地刷新播放页的播放按钮/唱片样式，返回是否成功 */
    fun refreshPlayerState(): Boolean {
        return try {
            val btn = playerToggleButton ?: return false
            val playing = host.playbackState() == "playing"
            btn.text = if (playing) "❚❚" else "▶"
            playerDiscBgView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c(0x14))
                setStroke(2, if (playing) accent() else c(0x2A))
            }
            playerCenterDotView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (playing) accent() else c(0x33))
            }
            true
        } catch (_: Throwable) { false }
    }

    /** 歌词加载完成时原地更新当前行，避免重建播放页 */
    fun refreshPlayerLyric(): Boolean {
        return try {
            val lab = playerLyricLabel ?: return false
            val lines = host.lyricLines()
            if (lines.length() == 0) return true
            val posMs = host.playbackPosition()
            var li = -1
            for (i in 0 until lines.length()) {
                val l = lines.optJSONObject(i) ?: continue
                if (l.optLong("time") <= posMs) li = i else break
            }
            lastLyricIndex = li
            lab.text = lines.optJSONObject(li.coerceAtLeast(0))?.optString("text") ?: ""
            true
        } catch (_: Throwable) { false }
    }

    /** 轻量提示 */
    private fun toast(text: String) {
        try {
            android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) { }
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun buildSettings(root: LinearLayout) {
        root.addView(label("设置", 15f, 0xF3, true))
        root.addView(spacer(6))

        // 默认搜索音源（与首页一致的“点击展开选择”，不再平铺全部音源）
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("默认搜索音源", 11f, 0x8A))
            val curDef = host.defaultSource().ifBlank { host.currentSource() }
            val panel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val curRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pill(c(0x14))
                setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
                setOnClickListener { toggleDefaultSourcePanel(panel) }
            }
            val curName = label(
                if (curDef.isBlank()) "未设置（自动用第一个已启用音源）" else curDef,
                11.5f, 0xD0, true
            )
            curName.gravity = Gravity.START
            curName.maxLines = 2
            curRow.addView(curName, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            curRow.addView(label("切换", 9f, 0x99))
            addView(curRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(spacer(2))
            if (showingDefaultSources) buildDefaultSourcePanel(panel)
            addView(panel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }))
        root.addView(spacer(6))

        // 卡片顺序（页面顺序；首页固定第一位；和默认音源一样：点行展开调整）
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("卡片顺序", 11f, 0x8A))
            addView(spacer(2))
            addView(label("首页固定在最前，其余页面可调；调整后立即生效", 9f, 0x66))
            val panel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val order = pageOrderKeys()
            val names = mapOf("recent" to "最近收听", "favorites" to "收藏",
                "downloads" to "下载", "toplist" to "排行榜", "player" to "播放",
                "plugins" to "插件", "settings" to "设置", "about" to "关于")
            val summary = order.joinToString(" › ") { names[it] ?: it }
            val curRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pill(c(0x14))
                setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
                setOnClickListener { toggleOrderPanel(panel) }
            }
            val curName = label(summary, 10f, 0xD0, true)
            curName.gravity = Gravity.START
            curName.maxLines = 2
            curRow.addView(curName, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            curRow.addView(label("调整", 9f, 0x99))
            addView(curRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(spacer(2))
            if (showingOrderPanel) buildOrderPanel(panel)
            addView(panel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }))
        root.addView(spacer(6))

        // 排行榜显示开关（默认隐藏）：整张卡片"点一次切换一次"
        val tpOn = host.settings().optBoolean("showToplist", false)
        val tpToggle = android.view.View.OnClickListener {
            // 必须在设置改变前记住当前页名/旧页序，否则页面列表插入/移除后索引会指错页
            val keep = pages.getOrNull(pageIndex) ?: "settings"
            val oldNames = pages.toList()
            host.onSetting("showToplist", if (tpOn) "false" else "true")
            applyToplistToggle(keep, oldNames)
        }
        val tpInner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("排行榜", 11f, 0x8A))
            addView(spacer(4))
            addView(label(if (tpOn) "已显示（页面里可滑动到）" else "已隐藏（默认）", 10.5f, 0x88))
            addView(spacer(2))
            addView(label(if (tpOn) "点击隐藏" else "点击显示", 9.5f, 0x66))
            setOnClickListener(tpToggle)
        }
        val tpCard = card(tpInner)
        tpCard.setOnClickListener(tpToggle)
        root.addView(tpCard)
        root.addView(spacer(6))

        // 状态栏控制开关（点击切换）：通知栏显示 上一首/播放暂停/下一首
        val ncOn = host.settings().optBoolean("notifyControls", true)
        val ncToggle = android.view.View.OnClickListener {
            host.onSetting("notifyControls", if (ncOn) "false" else "true")
            render()
        }
        val ncInner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("状态栏控制", 11f, 0x8A))
            addView(spacer(4))
            addView(label(
                if (ncOn) "已开启（通知栏可控制上一首/暂停/下一首）" else "已关闭",
                10.5f, 0x88
            ))
            addView(spacer(2))
            addView(label(if (ncOn) "点击关闭" else "点击开启", 9.5f, 0x66))
            setOnClickListener(ncToggle)
        }
        val ncCard = card(ncInner)
        ncCard.setOnClickListener(ncToggle)
        root.addView(ncCard)
        root.addView(spacer(6))

        // 插件添加入口开关（网址 / 本地添加）：点击切换
        val piOn = host.settings().optBoolean("showPluginInstall", true)
        val piToggle = android.view.View.OnClickListener {
            host.onSetting("showPluginInstall", if (piOn) "false" else "true")
            render()
        }
        val piInner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("插件添加入口", 11f, 0x8A))
            addView(spacer(4))
            addView(label(if (piOn) "已显示（网址/本地添加）" else "已隐藏", 10.5f, 0x88))
            addView(spacer(2))
            addView(label(if (piOn) "点击隐藏" else "点击显示", 9.5f, 0x66))
            setOnClickListener(piToggle)
        }
        val piCard = card(piInner)
        piCard.setOnClickListener(piToggle)
        root.addView(piCard)
        root.addView(spacer(6))

        // 外观
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("屏幕形状", 11f, 0x8A))
            val seg = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val cur = host.settings().optString("shape", "round")
            val round = btn("圆屏") { host.onSetting("shape", "round"); render() }
            val square = btn("方屏") { host.onSetting("shape", "square"); render() }
            if (cur == "round") round.setTextColor(accent()) else square.setTextColor(accent())
            round.layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f)
            square.layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f)
            seg.addView(round); seg.addView(square)
            addView(seg)
        }))
        root.addView(spacer(6))

        // 主题个性化：强调色
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("主题色", 11f, 0x8A))
            val cur = host.settings().optString("accent", "blue")
            val colors = listOf("blue" to "蓝", "green" to "绿", "purple" to "紫", "orange" to "橙")
            // 圆屏一行放 4 个太挤：拆成 2 行；平板仍是一行
            val rows = if (isRound) colors.chunked(2) else listOf(colors)
            for (rowItems in rows) {
                val seg = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                for ((k, v) in rowItems) {
                    val b = btn(v) { host.onSetting("accent", k); render() }
                    b.layoutParams = LinearLayout.LayoutParams(0, dp(if (isRound) 44f else 40f), 1f)
                    if (cur == k) {
                        b.setTextColor(onAccent()); b.background = pill(accent())
                    } else {
                        b.setTextColor(c(0xAA)); b.setBackgroundColor(Color.TRANSPARENT)
                    }
                    seg.addView(b)
                }
                addView(seg)
                addView(spacer(2))
            }
        }))
        root.addView(spacer(6))

        // 自定义尺寸
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("自定义", 11f, 0x8A))
            addView(spacer(4))

            val g = try { host.settings().optInt("gridsize", 0) } catch (_: Throwable) { 0 }
            val cp = try { host.settings().optInt("cardPadding", 0) } catch (_: Throwable) { 0 }
            val ts = try { host.settings().optInt("textScale", 100) } catch (_: Throwable) { 100 }

            addView(label("首页格子高度（dp，0=自动）", 10f, 0x77))
            val gInput = EditText(ctx).apply {
                setText(if (g > 0) g.toString() else "")
                hint = "自动"
                textSize = 11f
                setTextColor(c(0xF3))
                setHintTextColor(c(0x77))
                background = pill(c(0x18))
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                maxLines = 1
            }
            addView(gInput)

            addView(spacer(4))
            addView(label("卡片内边距（dp，0=自动）", 10f, 0x77))
            val pInput = EditText(ctx).apply {
                setText(if (cp > 0) cp.toString() else "")
                hint = "自动"
                textSize = 11f
                setTextColor(c(0xF3))
                setHintTextColor(c(0x77))
                background = pill(c(0x18))
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                maxLines = 1
            }
            addView(pInput)

            addView(spacer(4))
            addView(label("文字缩放（70-160%）", 10f, 0x77))
            val tInput = EditText(ctx).apply {
                setText(ts.toString())
                textSize = 11f
                setTextColor(c(0xF3))
                setHintTextColor(c(0x77))
                background = pill(c(0x18))
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                maxLines = 1
            }
            addView(tInput)

            addView(spacer(6))
            addView(primaryBtn("应用") {
                val gv = gInput.text.toString().trim().toIntOrNull()
                val pv = pInput.text.toString().trim().toIntOrNull()
                val tv = tInput.text.toString().trim().toIntOrNull()
                // 范围校验在原生层也会做，这里先给出即时提示
                if (gv != null && gv != 0 && (gv < 40 || gv > 600)) {
                    toast("格子高度需在 40~600 dp 之间")
                } else if (pv != null && pv != 0 && (pv < 0 || pv > 40)) {
                    toast("内边距需在 0~40 dp 之间")
                } else if (tv != null && (tv < 70 || tv > 160)) {
                    toast("文字缩放需在 70~160% 之间")
                } else {
                    if (gv != null) host.onSetting("gridsize", gv.toString())
                    if (pv != null) host.onSetting("cardPadding", pv.toString())
                    if (tv != null) host.onSetting("textScale", tv.toString())
                    toast("已应用")
                    render()
                }
            })
        }))
        root.addView(spacer(6))

        // 简繁转换
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("简繁转换", 11f, 0x8A))
            val seg = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val cur = host.settings().optString("convert", "off")
            listOf("off" to "关闭", "s2t" to "简→繁", "t2s" to "繁→简").forEach { (k, v) ->
                val b = btn(v) { host.onSetting("convert", k); render() }
                b.layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f)
                if (cur == k) b.setTextColor(accent()) else b.setBackgroundColor(Color.TRANSPARENT)
                seg.addView(b)
            }
            addView(seg)
        }))
        root.addView(spacer(6))

        // 表冠调节音量
        val crownOn = try { host.settings().optBoolean("crownVolume", true) } catch (_: Throwable) { true }
        val crownToggle = android.view.View.OnClickListener {
            host.onSetting("crownVolume", if (crownOn) "false" else "true")
            render()
        }
        val crownInner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("表冠调节音量", 11f, 0x8A))
            addView(spacer(4))
            addView(label(if (crownOn) "已开启（转动手表表冠调节媒体音量）" else "已关闭", 10.5f, 0x88))
            addView(spacer(2))
            addView(label(if (crownOn) "点击关闭" else "点击开启", 9.5f, 0x66))
            setOnClickListener(crownToggle)
        }
        val crownCard = card(crownInner)
        crownCard.setOnClickListener(crownToggle)
        root.addView(crownCard)
        root.addView(spacer(6))

        // 收藏/下载卡片格式
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("收藏/下载卡片格式", 11f, 0x8A))
            addView(spacer(4))
            val fmt = try { host.settings().optString("homeFormat", "center") } catch (_: Throwable) { "center" }
            val seg = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val centerBtn = btn("居中") { host.onSetting("homeFormat", "center"); render() }
            val classicBtn = btn("原版") { host.onSetting("homeFormat", "classic"); render() }
            centerBtn.layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f)
            classicBtn.layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f)
            if (fmt == "center") centerBtn.setTextColor(accent()) else classicBtn.setTextColor(accent())
            seg.addView(centerBtn)
            seg.addView(classicBtn)
            addView(seg)
            addView(spacer(3))
            addView(label(if (fmt == "center") "当前：内容居中（新版格式）" else "当前：原版贴顶格式", 9.5f, 0x77))
        }))
        root.addView(spacer(6))

        // 检测更新：请求 GitHub 最新 Release
        val updateCard = card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("检测更新", 11f, 0x8A))
            addView(spacer(4))
            addView(label("从 GitHub 检查是否有新版本", 10.5f, 0x88))
            addView(spacer(2))
            addView(label("点击检测", 9.5f, 0x66))
            setOnClickListener { host.onCheckUpdate() }
        })
        updateCard.setOnClickListener { host.onCheckUpdate() }
        root.addView(updateCard)
        root.addView(spacer(6))

    }

    /** 插件详情浮层（长描述可滚动，避免 Toast 被截断） */
    private fun showPluginDetails(p: JSONObject) {
        try {
            val w = ctx.resources.displayMetrics.widthPixels
            val h = ctx.resources.displayMetrics.heightPixels
            val root = android.widget.FrameLayout(ctx).apply {
                setBackgroundColor(Color.argb(0xB8, 0, 0, 0))
                isClickable = true
                setOnClickListener { closeOverlay(this) }
            }
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg()
                setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                isClickable = true
            }
            root.addView(card, android.widget.FrameLayout.LayoutParams(
                if (isRound) (w * 0.82f).toInt() else minOf(dp(360f), (w * 0.9f).toInt()),
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER })

            val name = p.optString("name", "").ifBlank { p.optString("platform", "插件") }
            card.addView(label(name, 13f, 0xF3, true))
            val meta = buildString {
                val ver = p.optString("version")
                val author = p.optString("author")
                val platform = p.optString("platform")
                if (ver.isNotBlank()) append("v").append(ver)
                if (platform.isNotBlank()) { if (isNotEmpty()) append(" · "); append(platform) }
                if (author.isNotBlank()) { if (isNotEmpty()) append(" · "); append("作者 ").append(author) }
            }
            if (meta.isNotBlank()) card.addView(label(meta, 9.5f, 0x88))
            card.addView(spacer(6))
            val desc = p.optString("description", "").ifBlank { "（没有描述）" }
            val descLabel = label(desc, 10.5f, 0xC8)
            descLabel.gravity = Gravity.START
            val scroll = ScrollView(ctx).apply {
                isVerticalScrollBarEnabled = false
                setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
                addView(descLabel)
            }
            card.addView(scroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (h * 0.42f).toInt().coerceAtLeast(dp(80f))))
            card.addView(spacer(6))
            val close = primaryBtn("关闭") { closeOverlay(root) }
            close.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(if (isRound) 40f else 36f))
            card.addView(close)

            root.alpha = 0f
            panelOverlayRoot = root
            host.showOverlay(root)
            root.animate().alpha(1f).setDuration(150).start()
            card.scaleX = 0.94f; card.scaleY = 0.94f
            card.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        } catch (_: Throwable) { }
    }

    private fun buildPlugins(root: LinearLayout) {
        val list = host.plugins()
        root.addView(label("插件", 15f, 0xF3, true))
        root.addView(spacer(4))
        root.addView(label("已安装 ${list.length()} 个 · 点条目可启用", 10f, 0x77))
        root.addView(spacer(6))

        if (list.length() == 0) {
            root.addView(card(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("还没有插件", 11f, 0x88))
                addView(spacer(4))
                addView(label("在下面输入插件网址，或点「本地添加」选择文件", 10f, 0x77))
            }))
            root.addView(spacer(8))
        }

        // 排序：启用优先，其次按添加时间倒序（新装的靠前）
        val order = ArrayList<Int>()
        for (i in 0 until list.length()) order.add(i)
        order.sortWith(compareByDescending<Int> { list.optJSONObject(it)?.optBoolean("enabled", true) ?: true }
            .thenByDescending { list.optJSONObject(it)?.optLong("time", 0) ?: 0L })

        for (idx in order) {
            val i = idx
            val p = list.optJSONObject(i) ?: continue
            val enabled = p.optBoolean("enabled", true)
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg()
                setPadding(cardPad(), dp(9f), cardPad(), dp(9f))
            }
            val displayName = p.optString("name", "").ifBlank { p.optString("platform", "插件") }
            val name = label(displayName, 12f, if (enabled) 0xF3 else 0x88)
            name.gravity = Gravity.START
            name.maxLines = 2
            card.addView(name)
            val meta = label(
                (if (enabled) "已启用" else "已停用") +
                    (if (p.optString("version").isNotBlank()) " · v" + p.optString("version") else ""),
                9.5f, if (enabled) 0x8A else 0x66
            )
            meta.gravity = Gravity.START
            meta.maxLines = 2
            card.addView(meta)
            card.addView(spacer(6))

            val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            val toggle = btn(if (enabled) "停用" else "启用") { host.onTogglePlugin(i); render() }
            val detail = btn("详情") { showPluginDetails(p) }
            val del = btn("删除") { host.onDeletePlugin(i); render() }
            listOf(toggle, detail, del).forEach {
                it.layoutParams = LinearLayout.LayoutParams(0, dp(if (isRound) 38f else 34f), 1f).apply {
                    leftMargin = dp(3f); rightMargin = dp(3f)
                }
                it.textSize = 10.5f
                it.background = pill(c(0x18))
                it.setTextColor(c(0xAA))
                actions.addView(it)
            }
            toggle.setTextColor(if (enabled) accent() else c(0x88))
            del.setTextColor(c(0xFF6B6B))
            card.addView(actions)
            root.addView(card)
            root.addView(spacer(6))
        }

        root.addView(spacer(8))

        if (!host.settings().optBoolean("showPluginInstall", true)) {
            root.addView(label("插件添加入口已隐藏（设置 → 插件添加入口 可开启）", 9.5f, 0x77))
            return
        }

        // 网址安装：输入插件地址，自动拉取
        root.addView(card(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("插件网址", 10.5f, 0x77))
            val urlInput = EditText(ctx).apply {
                hint = "输入 URL"
                textSize = 11f
                setTextColor(c(0xF3))
                setHintTextColor(c(0x77))
                setText(pluginUrl)
                background = pill(c(0x18))
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                maxLines = 1
            }
            addView(urlInput)
            addView(spacer(4))
            addView(primaryBtn("安装") {
                pluginUrl = urlInput.text.toString().trim()
                if (pluginUrl.isBlank()) {
                    toast("请输入插件地址")
                } else {
                    host.onInstallPluginByUrl(pluginUrl)
                    toast("正在下载插件…")
                }
            })
            addView(spacer(6))
            addView(label("或从本机选择文件安装", 9.5f, 0x77))
            addView(spacer(2))
            addView(btn("本地添加") {
                host.onPickLocalPlugin()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42f))
            })
        }))
        root.addView(spacer(8))

    }

    /** 推荐页：标签 + 歌单列表 */
    /** 排行榜：榜单列表；点榜显示歌曲 */
    private fun buildTopList(root: LinearLayout) {
        root.addView(label("排行榜", 15f, 0xF3, true))
        root.addView(spacer(4))

        val state = host.topListState()
        if (state == "loading") {
            root.addView(label("加载中…", 11f, 0x8A))
            return
        }

        val songs = host.topListSongs()
        if (songs.length() > 0) {
            val idx = host.topListIndex()
            val listName = host.topListItems().optJSONObject(idx)?.optString("title", "") ?: ""
            if (listName.isNotBlank()) {
                root.addView(label(listName, 12f, 0x8A))
                root.addView(spacer(2))
            }
            val back = btn("‹ 返回榜单") {
                host.onLoadTopList(-1)
                render()
            }
            back.textSize = 10.5f
            back.setBackgroundColor(Color.TRANSPARENT)
            back.setTextColor(accent())
            root.addView(back)
            root.addView(spacer(4))
            for (i in 0 until songs.length()) {
                val it = songs.optJSONObject(i) ?: continue
                root.addView(songRow(it, i, songs))
                root.addView(spacer(5))
            }
            return
        }

        val items = host.topListItems()
        if (items.length() == 0) {
            root.addView(label("暂无排行榜，请先在插件页启用插件", 10.5f, 0x77))
            return
        }
        root.addView(label("共 ${items.length()} 个榜单 · 点一个查看歌曲", 10f, 0x77))
        root.addView(spacer(6))
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg()
                setPadding(cardPad(), dp(8f), cardPad(), dp(8f))
                setOnClickListener {
                    host.onLoadTopList(i)
                    render()
                }
            }
            val t = marqueeLabel(it.optString("title", "榜单"), 11.5f)
            box.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(label("›", 14f, 0x88))
            root.addView(box)
            root.addView(spacer(5))
        }
    }

    private fun buildAbout(root: LinearLayout) {
        root.addView(label("关于", 15f, 0xF3, true))
        root.addView(spacer(8))

        // 作者头像：圆形裁剪
        val avatar = android.widget.ImageView(ctx).apply {
            setImageResource(R.drawable.author_avatar)
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        val size = dp(if (isRound) 84f else 96f)
        val shape = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(c(0x14))
        }
        avatar.background = shape
        avatar.clipToOutline = true
        avatar.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        avatar.layoutParams = LinearLayout.LayoutParams(size, size).apply {
            gravity = Gravity.CENTER
            topMargin = 8
            bottomMargin = 8
        }
        root.addView(avatar)

        root.addView(label("静听", 16f, 0xF3, true))
        val verName = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
        } catch (_: Throwable) { "1.0.0" }
        root.addView(label("v$verName", 11f, 0x8A))
        root.addView(spacer(12))
        root.addView(label("作者：念星 (NianXing)", 12f))
        root.addView(spacer(12))
        root.addView(label("兼容 MusicFree 插件协议；\n非官方项目，与 MusicFree 官方及原作者无关。", 10.5f, 0xA8))
        root.addView(spacer(10))
        // 原项目地址只作为文字展示，不做跳转按钮
        val projectUrl = label("开源仓库：\ngithub.com/nianxingAwA/MusicPlayer", 9.5f, 0x77)
        root.addView(label("原项目：github.com/maotoumao/MusicFree", 9f, 0x66))
        projectUrl.setHorizontallyScrolling(false)
        root.addView(projectUrl)
        root.addView(spacer(14))
        // 第三方组件声明入口（AGPL-3.0 要求保留许可与声明）
        val thirdRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(c(0x14))
            setPadding(dp(14f), dp(12f), dp(12f), dp(12f))
            setOnClickListener { showNoticesDialog() }
        }
        val thirdKey = label("第三方组件许可", 12f, 0xF3)
        thirdKey.gravity = Gravity.START
        thirdRow.addView(thirdKey, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        thirdRow.addView(label("›", 16f, 0x8A))
        root.addView(thirdRow)
        root.addView(spacer(8))

        // 开源协议入口：点开查看完整 AGPL-3.0 文本
        val licenseRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(c(0x14))
            setPadding(dp(14f), dp(12f), dp(12f), dp(12f))
            setOnClickListener { showLicenseDialog() }
        }
        val key = label("开源协议 · AGPL-3.0+", 12f, 0xF3)
        key.gravity = Gravity.START
        licenseRow.addView(key, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        licenseRow.addView(label("›", 16f, 0x8A))
        root.addView(licenseRow)
        root.addView(spacer(8))

        root.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(c(0x14))
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            addView(label("免责声明", 11f, 0xF3, true).apply { gravity = Gravity.START })
            addView(spacer(4))
            val text = """本软件为音乐播放工具，仅提供第三方插件的运行环境，不内置、不提供任何音乐内容或插件源。
歌曲的搜索、播放、下载、歌词由用户自行安装的第三方插件提供；相关内容的版权、会员限制、合法性及插件使用风险由用户自行承担。
本软件不保证所有歌曲均可播放，也不保证第三方插件或接口长期可用；因版权、会员、网络、插件变化等原因导致无法播放或内容异常，本软件不承担责任。
请遵守所在地区法律法规及音乐平台服务条款，支持正版音乐。使用本软件即表示你理解并同意以上内容。"""
            addView(label(text, 9.5f, 0x88).apply { gravity = Gravity.START })
        })
        root.addView(spacer(10))
        fromAssetsText("LICENSE.txt")?.let { text ->
            root.addView(label("Copyright (C) 2026 念星；自由软件，不提供任何担保。", 9.5f, 0x8A))
            root.addView(label("对应源代码与许可证随发布页/源码包提供；许可证全文见上方。", 9.5f, 0x88))
        }
        root.addView(spacer(10))
        root.addView(label("第三方组件：OpenCC-js (MIT)、OpenCC 词典数据 (Apache-2.0)、Kotlin (Apache-2.0)", 9.5f, 0x77))
    }

    /** 读取 assets 里的文本（协议全文） */
    private fun fromAssetsText(name: String): String? = try {
        ctx.assets.open(name).bufferedReader().use { it.readText() }
    } catch (_: Throwable) { null }

    /** 第三方许可弹窗：NOTICE + OpenCC-js/OpenCC/Kotlin 许可与署名 */
    private fun showNoticesDialog() {
        val notice = fromAssetsText("NOTICE.txt") ?: ""
        val occ = fromAssetsText("OpenCC-js-LICENSE.txt") ?: ""
        val occAuthors = fromAssetsText("OpenCC-AUTHORS.txt") ?: ""
        val apache = fromAssetsText("Apache-2.0-LICENSE.txt") ?: ""
        val body = buildString {
            append(notice.trim())
            append("\n\n———— OpenCC-js 许可（MIT）————\n\n")
            append(occ.trim())
            append("\n\n———— OpenCC AUTHORS ————\n\n")
            append(occAuthors.trim())
            append("\n\n———— OpenCC 词典数据 / Kotlin 标准库许可（Apache-2.0）————\n\n")
            append(apache.trim())
        }
        val scroll = ScrollView(ctx).apply {
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            addView(label(body, 10f, 0xD0))
        }
        try {
            android.app.AlertDialog.Builder(ctx)
                .setTitle("第三方组件许可")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show()
        } catch (_: Throwable) { }
    }

    /** 协议全文弹窗：只从「关于」页进入，不再单独占一个页面 */
    private fun showLicenseDialog() {
        val text = fromAssetsText("LICENSE.txt") ?: "未找到协议文件"
        val notice = fromAssetsText("NOTICE.txt") ?: ""
        val body = text.trim() + "\n\n———— 第三方组件 ————\n\n" + notice.trim()
        val scroll = ScrollView(ctx).apply {
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            addView(label(body, 10f, 0xD0))
        }
        try {
            android.app.AlertDialog.Builder(ctx)
                .setTitle("开源协议与第三方许可")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show()
        } catch (_: Throwable) { }
    }

    private fun spacer(h: Int) = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(h.toFloat()))
    }
}
