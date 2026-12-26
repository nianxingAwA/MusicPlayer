/*
 * 静听 下载器
 *
 * 用系统 DownloadManager 下载播放地址，零额外依赖；
 * 文件名做安全清洗，保存到应用专属目录，避免申请存储权限。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Downloader {
    private const val DIR = "JingTing"

    fun enqueue(context: Context, url: String, title: String, artist: String): Long {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val ext = extensionOf(url)
        val name = buildName(title, artist, ext)
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(title.ifEmpty { "未知歌曲" })
            .setDescription(artist)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_MUSIC, "$DIR/$name")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
        return manager.enqueue(request)
    }

    fun list(context: Context): String {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.let { File(it, DIR) }
        val arr = JSONArray()
        if (dir != null && dir.exists()) {
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                arr.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", f.absolutePath)
                        .put("size", f.length())
                        .put("time", f.lastModified())
                )
            }
        }
        return arr.toString()
    }

    /** 正在下载 / 失败的任务（带已下载与总大小，用于显示进度条） */
    fun activeTasks(context: Context): String {
        val arr = JSONArray()
        try {
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val c = manager.query(null) ?: return arr.toString()
            try {
                while (c.moveToNext()) {
                    val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    if (status != DownloadManager.STATUS_RUNNING &&
                        status != DownloadManager.STATUS_PENDING &&
                        status != DownloadManager.STATUS_FAILED) continue
                    val bytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val title = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: ""
                    arr.put(JSONObject()
                        .put("title", title)
                        .put("bytes", bytes)
                        .put("total", total)
                        .put("status", status))
                }
            } finally { c.close() }
        } catch (_: Throwable) { }
        return arr.toString()
    }

    fun delete(context: Context, name: String): Boolean {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)?.let { File(it, DIR) }
        val target = File(dir, name).canonicalFile
        if (dir == null || target.parentFile?.canonicalFile != dir.canonicalFile) return false
        return target.delete()
    }

    private fun extensionOf(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#')
        val last = clean.substringAfterLast('.', "").lowercase()
        return if (last.length in 2..4 && last.all { it.isLetterOrDigit() }) last else "mp3"
    }

    private fun buildName(title: String, artist: String, ext: String): String {
        val base = (if (artist.isBlank()) title else "$title - $artist")
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_")
            .trim()
            .take(80)
            .ifEmpty { "music_${System.currentTimeMillis()}" }
        return "$base.$ext"
    }
}
