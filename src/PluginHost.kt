/*
 * 静听 插件宿主
 *
 * 用隐藏 WebView 执行 MusicFree 插件（CommonJS 模块），
 * 网络请求经 [HttpProxy] 代发，规避跨域并统一超时/缓存。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class PluginHost(private val context: Context, private val onEvent: (JSONObject) -> Unit) {

    private var webView: WebView? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val pending = ConcurrentHashMap<String, JSONObject>()
    private val seq = AtomicInteger(0)
    @Volatile private var ready = false
    @Volatile private var lastError = ""
    private var queue = ArrayList<JSONObject>()

    @SuppressLint("SetJavaScriptEnabled")
    fun start() {
        // WebView 必须在有 Looper 的主线程创建；从插件下载线程等后台线程调用时转到主线程
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { start() }
            return
        }
        // 已经创建过就不要再建第二个（旧 JS 桥会重复调用 start）
        if (webView != null) return
        val wv = try {
            WebView(context)
        } catch (e: Throwable) {
            lastError = "WebView 创建失败: " + (e.message ?: e.javaClass.simpleName)
            return
        }
        try {
            webView = wv
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.mediaPlaybackRequiresUserGesture = false
            wv.settings.blockNetworkImage = true
            wv.settings.loadsImagesAutomatically = false
            // 需要 file:///android_asset 加载 host.html（部分机型设为 false 会加载失败）
            wv.settings.allowFileAccess = true
            wv.settings.allowContentAccess = false
            wv.addJavascriptInterface(JsBridge(), "JingTing")
            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    try {
                        if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            lastError = "JS 错误: " + m.message()
                        }
                    } catch (_: Throwable) { }
                    return true
                }
            }
            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    return null
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    try {
                        lastError = "页面加载失败: " + (error.description ?: "") +
                            " (" + (request.url?.toString() ?: "") + ")"
                    } catch (_: Throwable) { }
                }
                override fun onPageFinished(view: WebView, url: String?) {
                    // 页面加载完了但沙箱没发 ready → 多半是沙箱 JS 没跑起来
                    if (!ready && lastError.isBlank()) lastError = "宿主页已加载，但沙箱未就绪"
                }
            }
            wv.loadUrl("file:///android_asset/plugin/host.html")
        } catch (e: Throwable) {
            lastError = "WebView 初始化失败: " + (e.message ?: e.javaClass.simpleName)
            try { wv.destroy() } catch (_: Throwable) { }
            webView = null
        }
    }

    fun runOnMain(block: () -> Unit) = main.post(block)

    /** 宿主页/沙箱是否已就绪（诊断用） */
    fun isReady(): Boolean = ready

    /** 最近一次错误（WebView 创建/加载/JS 报错），用于诊断 */
    fun lastError(): String = lastError

    /** 暴露 WebView 以便宿主把它挂到窗口（部分设备 detached 时不执行 JS） */
    fun webViewOrNull(): WebView? = webView

    /** 加载插件源码（带 id 与 payload，与 host.js 的约定一致） */
    fun loadSource(source: String, onLoaded: ((JSONObject) -> Unit)? = null) {
        val id = "load" + seq.incrementAndGet()
        if (onLoaded != null) pending[id] = JSONObject().put("cb", onLoaded)
        val msg = JSONObject()
            .put("type", "load")
            .put("id", id)
            .put("payload", JSONObject().put("source", source))
        send(msg)
    }

    /** 切换当前插件（按 platform） */
    fun setActive(platform: String, reply: ((JSONObject) -> Unit)? = null) {
        call("setActive", JSONArray().put(platform), reply ?: { })
    }

    /** 调用插件方法 */
    fun call(method: String, args: JSONArray, reply: (JSONObject) -> Unit) {
        val id = "c" + seq.incrementAndGet()
        pending[id] = JSONObject().put("cb", reply)
        val msg = JSONObject()
            .put("type", "call")
            .put("id", id)
            .put("payload", JSONObject().put("method", method).put("args", args))
        send(msg)
    }

    private fun send(msg: JSONObject) {
        main.post {
            val wv = webView ?: return@post
            if (!ready) {
                queue.add(msg)
                return@post
            }
            val js = "window.JingTingHost && window.JingTingHost.onNative(" + msg.toString() + ")"
            wv.evaluateJavascript(js, null)
        }
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun postMessage(raw: String) {
            try {
                val obj = JSONObject(raw)
                val type = obj.optString("type")
                when (type) {
                    "ready" -> {
                        // 不要在这里再调 postReady()：postReady 会再发一次 ready，
                        // 形成 "ready → postReady → ready → …" 的无限循环，把主线程刷爆。
                        if (!ready) {
                            ready = true
                            main.post {
                                val wv = webView ?: return@post
                                queue.forEach { msg ->
                                    wv.evaluateJavascript("window.JingTingHost && window.JingTingHost.onNative(" + msg.toString() + ")", null)
                                }
                                queue.clear()
                            }
                        }
                    }
                    "http" -> handleHttp(obj)
                    "reply" -> {
                        val id = obj.optString("id")
                        // 插件的返回值不一定是对象：getTopLists 就返回数组。
                        // 之前直接 optJSONObject 会把数组丢掉 → 排行榜永远为空。
                        val raw = obj.opt("payload")
                        val payload = when (raw) {
                            is JSONObject -> raw
                            is JSONArray -> JSONObject().put("data", raw)
                            // 兼容直接返回 URL 字符串的插件
                            is String -> if (raw.startsWith("http://") || raw.startsWith("https://"))
                                JSONObject().put("url", raw) else JSONObject()
                            else -> JSONObject()
                        }
                        // 错误回复把 error 塞进 payload，回调方才能知道失败了
                        val err = obj.optString("error", "")
                        if (err.isNotBlank() && !payload.has("error")) payload.put("error", err)
                        val cb = pending.remove(id)
                        if (cb != null) {
                            main.post { (cb.opt("cb") as? (JSONObject) -> Unit)?.invoke(payload) }
                        }
                        onEvent(obj)
                    }
                }
            } catch (e: Exception) {
                onEvent(JSONObject().put("type", "error").put("message", e.message ?: "bridge error"))
            }
        }
    }

    private fun handleHttp(obj: JSONObject) {
        val id = obj.optString("id")
        val payload = obj.optJSONObject("payload") ?: return
        val url = payload.optString("url")
        val method = payload.optString("method", "GET")
        val headers = payload.optJSONObject("headers")
        val body = payload.optString("body", null)
        io.execute {
            try {
                val type = payload.optString("type", "text")
                val result = HttpProxy.request(url, method, headers, body, type)
                // 注意：字段名必须是 payload（沙箱按 payload 读取）
                send(JSONObject().put("type", "httpResult").put("id", id).put("payload", result))
            } catch (e: Exception) {
                send(JSONObject().put("type", "httpResult").put("id", id)
                    .put("payload", JSONObject().put("error", e.message ?: "http error")))
            }
        }
    }

    fun destroy() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { destroy() }
            return
        }
        webView?.destroy()
        webView = null
        io.shutdownNow()
    }
}
