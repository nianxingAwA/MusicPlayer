/*
 * 静听 应用入口：全局异常兜底与崩溃日志
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.app.Application
import android.util.Log
import java.io.File

class JingTingApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val dir = File(filesDir, "logs")
                if (!dir.exists()) dir.mkdirs()
                val f = File(dir, "crash.log")
                f.appendText(
                    "\n==== ${System.currentTimeMillis()} ====\n" +
                        Log.getStackTraceString(throwable) + "\n"
                )
            } catch (_: Throwable) { }
            prev?.uncaughtException(thread, throwable)
        }
    }
}
