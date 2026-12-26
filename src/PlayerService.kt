/*
 * 静听 播放服务
 *
 * 负责 MediaPlayer 播放、MediaSession 与前台服务通知。
 * 队列由 JS 持有，原生只播放当前 URL，遵循 MusicFree「原生零业务」思路。
 *
 * Copyright (C) 2026 念星 (NianXing)
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nianxing.jingting

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class PlayerService : Service() {

    companion object {
        const val ACTION_STATE = "com.nianxing.jingting.STATE"
        const val EXTRA_STATE = "state"
        const val EXTRA_POSITION = "position"
        const val EXTRA_DURATION = "duration"
        const val CHANNEL_ID = "playback"
        const val NOTIFY_ID = 1001

        // 供 MainActivity 读取的状态
        @Volatile var lastState: String = "idle"
        @Volatile var lastPosition: Int = 0
        @Volatile var lastDuration: Int = 0
        @Volatile var lastSpeed: Float = 1f
        // 0=列表循环 1=单曲循环 2=顺序播放
        @Volatile var lastLoopMode: Int = 0

        private const val CUSTOM_ACTION_LOOP = "com.nianxing.jingting.action.LOOP"
        private const val CUSTOM_ACTION_SPEED = "com.nianxing.jingting.action.SPEED"

        @Volatile private var instance: PlayerService? = null

        /** 实时播放位置（播放过程中也会变化，不能只看 lastPosition） */
        fun currentPosition(): Int = try {
            instance?.positionNow() ?: lastPosition
        } catch (_: Throwable) { lastPosition }

        /** 实时总时长 */
        fun currentDuration(): Int = try {
            instance?.durationNow() ?: lastDuration
        } catch (_: Throwable) { lastDuration }
    }

    private var player: MediaPlayer? = null
    private var session: MediaSession? = null
    private var lastTitle: String = ""
    private var lastArtist: String = ""
    private var currentUrl: String = ""
    private var preparing = false
    private var lockReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppConfig.init(applicationContext)
        createChannel()
        session = MediaSession(this, "静听").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { startPlayback() }
                override fun onPause() { pausePlayback() }
                override fun onStop() { stopPlayback() }
                override fun onSkipToNext() { next() }
                override fun onSkipToPrevious() { previous() }
                override fun onSeekTo(pos: Long) { seekTo(pos.toInt()) }
                override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                    when (action) {
                        CUSTOM_ACTION_LOOP -> cycleLoop()
                        CUSTOM_ACTION_SPEED -> cycleSpeed()
                    }
                }
            })
            try {
                setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            } catch (_: Throwable) { }
            isActive = true
        }
        // 锁屏/解锁时刷新 MediaSession 与通知（锁屏只保留上一首/下一首/播放暂停）
        try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    try {
                        refreshNotification()
                        setState(lastState, positionNow(), durationNow())
                    } catch (_: Throwable) { }
                }
            }
            lockReceiver = r
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(r, f)
        } catch (_: Throwable) { }
        setState("idle", 0, 0)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 12 要求 startForegroundService 后 5 秒内必须 startForeground，先兜底
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFY_ID, buildNotification("静听", ""),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFY_ID, buildNotification("静听", ""))
            }
        } catch (_: Exception) { /* 某些 ROM 不允许，忽略 */ }
        when (intent?.action) {
            "PLAY_URL" -> {
                val url = try { intent.getStringExtra("url") ?: return START_NOT_STICKY } catch (_: Exception) { return START_NOT_STICKY }
                val title = intent.getStringExtra("title") ?: ""
                val artist = intent.getStringExtra("artist") ?: ""
                val artwork = intent.getStringExtra("artwork") ?: ""
                currentUrl = url
                lastTitle = title
                lastArtist = artist
                playUrl(url, title, artist, artwork)
            }
            "TOGGLE" -> toggle()
            "NEXT" -> next()
            "PREV" -> previous()
            "PAUSE" -> pausePlayback()
            "STOP" -> stopPlayback()
            "SEEK" -> seekTo(intent.getIntExtra("position", 0))
            "SPEED" -> setSpeed(intent.getFloatExtra("speed", 1f))
            "SPEED_CYCLE" -> cycleSpeed()
            "LOOP_SET" -> {
                lastLoopMode = intent.getIntExtra("mode", 0).coerceIn(0, 2)
                refreshNotification()
                setState(lastState, positionNow(), durationNow())
            }
            "LOOP" -> cycleLoop()
            "REFRESH_NOTIFY" -> {
                try {
                    val n = buildNotification(lastTitle.ifBlank { "静听" }, lastArtist)
                    (getSystemService(NotificationManager::class.java)).notify(NOTIFY_ID, n)
                } catch (_: Throwable) { }
            }
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "播放控制", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun isDeviceLocked(): Boolean = try {
        val km = getSystemService(KeyguardManager::class.java)
        km?.isKeyguardLocked ?: false
    } catch (_: Throwable) { false }

    private fun accentColor(): Int = when (AppConfig.accent) {
        "green" -> Color.rgb(0x35, 0xD0, 0x7F)
        "purple" -> Color.rgb(0xA8, 0x7B, 0xFF)
        "orange" -> Color.rgb(0xFF, 0x9F, 0x43)
        else -> Color.rgb(0x4C, 0x8D, 0xFF)
    }

    /** 循环状态图标：列表 / 单曲 / 顺序（文字图标，实时反映当前模式） */
    private fun loopIconRes(): Int = when (lastLoopMode) {
        1 -> R.drawable.ic_jingting_loop_one
        2 -> R.drawable.ic_jingting_loop_order
        else -> R.drawable.ic_jingting_loop_list
    }

    /** 倍速状态图标：实时显示当前倍率 */
    private fun speedIconRes(): Int {
        val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        val icons = intArrayOf(
            R.drawable.ic_jingting_speed_075, R.drawable.ic_jingting_speed_100,
            R.drawable.ic_jingting_speed_125, R.drawable.ic_jingting_speed_150,
            R.drawable.ic_jingting_speed_200
        )
        var best = 0
        var diff = Float.MAX_VALUE
        for (i in speeds.indices) {
            val d = kotlin.math.abs(speeds[i] - lastSpeed)
            if (d < diff) { diff = d; best = i }
        }
        return icons[best]
    }

    private fun loopLabelText(): String = when (lastLoopMode) {
        1 -> "单曲循环"
        2 -> "顺序播放"
        else -> "列表循环"
    }

    private fun speedLabelText(): String =
        if (lastSpeed == lastSpeed.toInt().toFloat()) "${lastSpeed.toInt()}x" else "${lastSpeed}x"

    private fun cycleLoop() {
        lastLoopMode = (lastLoopMode + 1) % 3
        refreshNotification()
        setState(lastState, positionNow(), durationNow())
    }

    private fun cycleSpeed() {
        val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        val cur = speeds.indexOfFirst { kotlin.math.abs(it - lastSpeed) < 0.01f }
        setSpeed(speeds[(if (cur < 0) 0 else cur + 1) % speeds.size])
    }

    private fun buildNotification(title: String, artist: String): Notification {
        val launch = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggle = PendingIntent.getService(
            this, 1,
            Intent(this, PlayerService::class.java).setAction("TOGGLE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val prev = PendingIntent.getService(
            this, 2,
            Intent(this, PlayerService::class.java).setAction("PREV"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val next = PendingIntent.getService(
            this, 3,
            Intent(this, PlayerService::class.java).setAction("NEXT"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val loopPi = PendingIntent.getService(
            this, 4,
            Intent(this, PlayerService::class.java).setAction("LOOP"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val speedPi = PendingIntent.getService(
            this, 5,
            Intent(this, PlayerService::class.java).setAction("SPEED_CYCLE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val loopLabel = loopLabelText()
        val speedLabel = speedLabelText()
        val locked = isDeviceLocked()
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        builder
            .setContentTitle(if (title.isEmpty()) "静听" else title)
            .setContentText(artist)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(launch)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColor(accentColor())
            .setColorized(true)
        // 状态栏控制开关：只在开启时显示 上一首/播放暂停/下一首
        if (AppConfig.notifyControls) {
            val prevIcon = Icon.createWithResource(this, android.R.drawable.ic_media_previous)
            val toggleIcon = Icon.createWithResource(this,
                if (lastState == "playing") android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play)
            val nextIcon = Icon.createWithResource(this, android.R.drawable.ic_media_next)
            builder
                .addAction(Notification.Action.Builder(prevIcon, "上一首", prev).build())
                .addAction(Notification.Action.Builder(toggleIcon, "播放/暂停", toggle).build())
                .addAction(Notification.Action.Builder(nextIcon, "下一首", next).build())
            if (!locked) {
                builder
                    .addAction(Notification.Action.Builder(
                        Icon.createWithResource(this, loopIconRes()),
                        "循环：" + loopLabel, loopPi).build())
                    .addAction(Notification.Action.Builder(
                        Icon.createWithResource(this, speedIconRes()),
                        "倍速：" + speedLabel, speedPi).build())
            }
            // 媒体样式：系统会把它放进媒体控制区（状态栏/锁屏更明显）
            try {
                val style = Notification.MediaStyle()
                session?.sessionToken?.let { style.setMediaSession(it) }
                style.setShowActionsInCompactView(0, 1, 2)
                builder.setStyle(style)
            } catch (_: Throwable) { }
        }
        return builder.build()
    }

    private fun playUrl(url: String, title: String, artist: String, artwork: String) {
        releasePlayer()
        val mp = MediaPlayer()
        player = mp
        preparing = true
        try {
            mp.setAudioAttributes(
                // 必须走媒体通道：不要再加 FLAG_AUDIBILITY_ENFORCED（会被当成铃声/强制可闻）
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            if (url.startsWith("file://") || url.startsWith("/")) {
                mp.setDataSource(url.removePrefix("file://"))
            } else {
                mp.setDataSource(applicationContext, Uri.parse(url))
            }
            mp.setOnPreparedListener {
                preparing = false
                mp.start()
                try {
                    if (lastSpeed != 1f) mp.playbackParams = mp.playbackParams.setSpeed(lastSpeed)
                } catch (_: Throwable) { }
                session?.isActive = true
                session?.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                        .putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, artwork)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, mp.duration.toLong())
                        .build()
                )
                setState("playing", 0, mp.duration)
                try {
                    // Android 10+ 支持带类型的前台服务；Android 12 起必须带类型
                    val notification = buildNotification(title, artist)
                    if (Build.VERSION.SDK_INT >= 29) {
                        startForeground(NOTIFY_ID, notification,
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    } else {
                        startForeground(NOTIFY_ID, notification)
                    }
                } catch (_: Exception) { /* 通知失败不影响播放 */ }
            }
            mp.setOnCompletionListener {
                if (lastLoopMode == 1) {
                    // 单曲循环：直接重播
                    try { mp.seekTo(0); mp.start(); setState("playing", 0, mp.duration) } catch (_: Throwable) { }
                } else {
                    setState("completed", mp.duration, mp.duration)
                    notifyJs("ended")
                }
            }
            mp.setOnErrorListener { _, what, extra ->
                setState("error", 0, 0)
                notifyJs("error:$what:$extra")
                true
            }
            mp.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) setState("buffering", mp.currentPosition, mp.duration)
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) setState("playing", mp.currentPosition, mp.duration)
                true
            }
            mp.prepareAsync()
            setState("buffering", 0, 0)
        } catch (e: Exception) {
            preparing = false
            setState("error", 0, 0)
            notifyJs("error:" + (e.message ?: "unknown"))
        }
    }

    private fun startPlayback() {
        val mp = player ?: return
        if (!mp.isPlaying) {
            try { mp.start() } catch (_: Exception) {}
            setState("playing", mp.currentPosition, mp.duration)
        }
    }

    private fun pausePlayback() {
        val mp = player ?: return
        if (mp.isPlaying) {
            mp.pause()
            setState("paused", mp.currentPosition, mp.duration)
        }
    }

    private fun stopPlayback() {
        val mp = player
        if (mp != null) {
            try { mp.stop() } catch (_: Exception) {}
            releasePlayer()
        }
        setState("idle", 0, 0)
        stopForeground(true)
    }

    private fun toggle() {
        val mp = player ?: return
        if (mp.isPlaying) pausePlayback() else startPlayback()
    }

    private fun next() {
        // 队列在 JS 层，这里仅通知 JS 切换
        notifyJs("next")
    }

    private fun previous() {
        notifyJs("previous")
    }

    /** 给 MainActivity 的实时查询用 */
    fun positionNow(): Int = try { player?.currentPosition ?: lastPosition } catch (_: Throwable) { lastPosition }
    fun durationNow(): Int = try { player?.duration ?: lastDuration } catch (_: Throwable) { lastDuration }

    /** 重发通知（更新控制按钮上的循环/倍速文字） */
    private fun refreshNotification() {
        try {
            val n = buildNotification(lastTitle.ifBlank { "静听" }, lastArtist)
            (getSystemService(NotificationManager::class.java)).notify(NOTIFY_ID, n)
        } catch (_: Throwable) { }
    }

    /** 设置播放倍速（0.5x - 2.5x） */
    private fun setSpeed(s: Float) {
        try {
            val v = s.coerceIn(0.5f, 2.5f)
            lastSpeed = v
            val mp = player
            if (mp != null) mp.playbackParams = mp.playbackParams.setSpeed(v)
            refreshNotification()
            // 同步 MediaSession 的倍速/自定义动作状态
            setState(lastState, positionNow(), durationNow())
        } catch (_: Throwable) { }
    }

    private fun seekTo(position: Int) {
        player?.let {
            it.seekTo(position)
            setState(if (it.isPlaying) "playing" else "paused", position, it.duration)
        }
    }

    private fun releasePlayer() {
        player?.let {
            try { it.reset() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        player = null
        preparing = false
    }

    private fun setState(state: String, position: Int, duration: Int) {
        lastState = state
        lastPosition = position
        lastDuration = duration
        val pb = PlaybackState.Builder()
        pb.setState(
            when (state) {
                "playing" -> PlaybackState.STATE_PLAYING
                "paused" -> PlaybackState.STATE_PAUSED
                "buffering" -> PlaybackState.STATE_BUFFERING
                "completed" -> PlaybackState.STATE_STOPPED
                "error" -> PlaybackState.STATE_ERROR
                else -> PlaybackState.STATE_NONE
            },
            position.toLong(),
            if (state == "playing") lastSpeed else 0f
        )
        // 只声明锁屏需要的最少动作：上一首 / 播放暂停 / 下一首 / 拖动进度
        // （锁屏不显示循环、倍速等额外按钮；循环/倍速保留在通知的 actions 里）
        pb.setActions(
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO
        )
        // 解锁状态（下拉任务栏）才附加循环/倍速，锁屏只保留标准三键
        if (!isDeviceLocked()) {
            try {
                pb.addCustomAction(PlaybackState.CustomAction.Builder(
                    CUSTOM_ACTION_LOOP, "循环：" + loopLabelText(), loopIconRes()).build())
                pb.addCustomAction(PlaybackState.CustomAction.Builder(
                    CUSTOM_ACTION_SPEED, "倍速：" + speedLabelText(), speedIconRes()).build())
            } catch (_: Throwable) { }
        }
        session?.setPlaybackState(pb.build())
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName))
        if (state != "idle") {
            try { refreshNotification() } catch (_: Throwable) { }
        }
    }

    /** 通知 JS 侧（Activity 在后台时也能收到） */
    private fun notifyJs(action: String) {
        val intent = Intent("com.nianxing.jingting.JS_EVENT")
        intent.setPackage(packageName)
        intent.putExtra("action", action)
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        lockReceiver?.let { try { unregisterReceiver(it) } catch (_: Throwable) { } }
        lockReceiver = null
        releasePlayer()
        session?.release()
        session = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
