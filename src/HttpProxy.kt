/*
 * 静听 HTTP 代理
 *
 * 给插件沙箱代发请求：不依赖第三方库，处理重定向与超时。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

object HttpProxy {
    private const val TIMEOUT = 15000

    fun request(url: String, method: String, headers: JSONObject?, body: String? = null,
                responseType: String = "text"): JSONObject {
        var target = url
        var redirects = 0
        while (redirects < 5) {
            val conn = (URL(target).openConnection() as HttpURLConnection)
            conn.requestMethod = if (method == "POST") "POST" else "GET"
            conn.connectTimeout = TIMEOUT
            conn.readTimeout = TIMEOUT
            conn.instanceFollowRedirects = false
            // 原版（RN + axios/OkHttp）默认不带自定义 UA。
            // 这里用通用 Android WebView UA，避免被源站风控按"非浏览器 UA"拦下。
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 12; wv) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Version/4.0 Chrome/120.0.0.0 Mobile Safari/537.36"
            )
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            // 先设插件带来的请求头（连接发起前才能设），再开 doOutput
            headers?.let { h ->
                val keys = h.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    conn.setRequestProperty(k, h.optString(k))
                }
            }
            var hasContentType = false
            headers?.let { h ->
                val keys = h.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.equals("Content-Type", true)) hasContentType = true
                }
            }
            if (body != null && body.isNotEmpty()) {
                conn.doOutput = true
                if (!hasContentType) conn.setRequestProperty("Content-Type", "application/json")
            }
            // 必须先写 body 再读响应码：设置 doOutput 后访问 responseCode 会立刻发起请求，
            // 那时 body 还没写进去 → POST 变成空 body（插件搜索全部失效的根因）。
            if (body != null && body.isNotEmpty()) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) break
                target = URIHelper.resolve(target, location)
                redirects++
                continue
            }
            val stream: InputStream = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
            val bytes = readAll(stream)
            val text = String(bytes, Charsets.UTF_8)
            val result = JSONObject()
                .put("status", code)
                .put("body", text)
                .put("contentType", conn.contentType ?: "")
                .put("status", code)
            if (responseType == "base64") {
                result.put("bodyBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            }
            conn.disconnect()
            return result
        }
        throw IllegalStateException("too many redirects")
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

object URIHelper {
    fun resolve(base: String, location: String): String {
        return try {
            val b = java.net.URI(base)
            b.resolve(location).toString()
        } catch (e: Exception) {
            if (location.startsWith("http")) location else base
        }
    }
}
