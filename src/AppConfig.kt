/*
 * 静听 全局配置
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.content.Context
import android.content.SharedPreferences

/**
 * 极简配置存取：全部设置写入单个 SharedPreferences 文件。
 * 不使用数据库 / JSON 序列化库，保持启动轻量。
 */
object AppConfig {
    private const val PREFS = "jingting_prefs"

    var shape: String = "round"          // round | square
    var convert: String = "off"          // off | t2s | s2t
    var theme: String = "dark"           // dark | light
    var fontScale: Int = 100             // 100 - 140
    var keepScreenOn: Boolean = false
    var lowLatency: Boolean = false      // 短缓冲，省流量
    var cacheEnabled: Boolean = true
    var cacheSizeMb: Int = 64
    var showLyric: Boolean = true
    var lastVolume: Float = 0.8f
    // 主题个性化
    var accent: String = "blue"          // blue | green | purple | orange
    var bgMode: String = "black"         // black | deep | gray
    // 自定义尺寸（0 = 自动）
    var gridsize: Int = 0                 // 首页三格高度（dp），0=自动
    var cardPadding: Int = 0              // 卡片内边距（dp），0=自动
    var textScale: Int = 100              // 文字缩放（80-140%）
    var showToplist: Boolean = false      // 显示排行榜页（默认隐藏）
    var notifyControls: Boolean = true    // 状态栏（通知）播放控制
    var showPluginInstall: Boolean = true // 插件页显示 添加插件 入口
    var homeFormat: String = "center"   // center=收藏/下载卡片居中，classic=原版贴顶
    var crownVolume: Boolean = true       // 手表表冠旋转调节媒体音量
    var pageOrder: String = "recent,favorites,downloads,toplist,player,plugins,settings,about" // 页面卡片顺序（首页固定在第一位）

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        shape = p.getString("shape", "round") ?: "round"
        convert = p.getString("convert", "off") ?: "off"
        theme = p.getString("theme", "dark") ?: "dark"
        fontScale = p.getInt("fontScale", 100)
        keepScreenOn = p.getBoolean("keepScreenOn", false)
        lowLatency = p.getBoolean("lowLatency", false)
        cacheEnabled = p.getBoolean("cacheEnabled", true)
        cacheSizeMb = p.getInt("cacheSizeMb", 64)
        showLyric = p.getBoolean("showLyric", true)
        lastVolume = p.getFloat("volume", 0.8f)
        accent = p.getString("accent", "blue") ?: "blue"
        gridsize = p.getInt("gridsize", 0)
        cardPadding = p.getInt("cardPadding", 0)
        textScale = p.getInt("textScale", 100)
        bgMode = p.getString("bgMode", "black") ?: "black"
        showToplist = p.getBoolean("showToplist", false)
        notifyControls = p.getBoolean("notifyControls", true)
        showPluginInstall = p.getBoolean("showPluginInstall", true)
        homeFormat = p.getString("homeFormat", "center") ?: "center"
        crownVolume = p.getBoolean("crownVolume", true)
        pageOrder = p.getString("pageOrder", "recent,favorites,downloads,toplist,player,plugins,settings,about")
            ?: "recent,favorites,downloads,toplist,player,plugins,settings,about"
    }

    fun save(context: Context, key: String, value: Any) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        when (value) {
            is String -> p.edit().putString(key, value).apply()
            is Boolean -> p.edit().putBoolean(key, value).apply()
            is Int -> p.edit().putInt(key, value).apply()
            is Float -> p.edit().putFloat(key, value).apply()
        }
        if (key == "shape") shape = value as String
        if (key == "convert") convert = value as String
        if (key == "theme") theme = value as String
        if (key == "accent") accent = value as String
        if (key == "gridsize") gridsize = value as Int
        if (key == "cardPadding") cardPadding = value as Int
        if (key == "textScale") textScale = value as Int
        if (key == "bgMode") bgMode = value as String
        if (key == "showToplist") showToplist = value as Boolean
        if (key == "notifyControls") notifyControls = value as Boolean
        if (key == "showPluginInstall") showPluginInstall = value as Boolean
        if (key == "homeFormat") homeFormat = value as String
        if (key == "crownVolume") crownVolume = value as Boolean
        if (key == "pageOrder") pageOrder = value as String
    }

    fun isSquare(): Boolean = shape == "square"
}
