package com.duplayer.app.player

import com.duplayer.app.ui.I18n
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.session.MediaSession
import android.os.Build
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import com.duplayer.app.MainActivity
import com.duplayer.app.R

/**
 * 下拉状态栏媒体控制：封面 / 标题 / 进度 / 播放暂停 / 上一首 / 下一首。
 * 使用 framework MediaSession + Notification.MediaStyle，零新增依赖。
 */
object MediaNotification {
    const val CHANNEL = "duplayer_playback"
    const val ACTION_PLAY = "com.duplayer.app.NOTIFY_PLAY"
    const val ACTION_PREV = "com.duplayer.app.NOTIFY_PREV"
    const val ACTION_NEXT = "com.duplayer.app.NOTIFY_NEXT"
    /** 点通知正文回到播放页（音频离开播放页后仍在播时使用） */
    const val EXTRA_OPEN_PLAYER = "com.duplayer.app.EXTRA_OPEN_PLAYER"

    private var session: MediaSessionCompat? = null
    private var lastTitle = ""
    // v3.4：metadata 只在「标题 / 封面对象 / 时长」变化时重建。
    // setPlaybackState 仍然每次都设（进度条要动），避免每 2s 把整份 metadata + 封面
    // 跨 Binder 重新投递给系统媒体控件与通知栏。
    private var lastArt: Bitmap? = null
    private var lastDuration = -1L

    fun ensure(ctx: Context) {
        if (session != null) return
        val appCtx = ctx.applicationContext
        session = MediaSessionCompat(appCtx, "DuPlayer").apply {
            isActive = true
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { send(appCtx, ACTION_PLAY) }
                override fun onPause() { send(appCtx, ACTION_PLAY) }
                override fun onSkipToPrevious() { send(appCtx, ACTION_PREV) }
                override fun onSkipToNext() { send(appCtx, ACTION_NEXT) }
            })
        }
        createChannel(appCtx)
    }

    private fun createChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL, I18n.l("播放控制"), NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = I18n.l("音乐与视频播放控制")
                    setShowBadge(false)
                })
            }
        }
    }

    fun update(
        ctx: Context, title: String, subtitle: String, playing: Boolean,
        position: Long, duration: Long, art: Bitmap?, hasPrev: Boolean, hasNext: Boolean
    ) {
        ensure(ctx)
        val s = session ?: return
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SEEK_TO
            )
            .setState(
                if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                position.coerceAtLeast(0), 1f
            )
            .build()
        s.setPlaybackState(state)
        // metadata（含大图封面）只在变化时重建：跨 Binder 传输 Bitmap 是本对象最贵的操作
        if (lastTitle != title || lastArt !== art || lastDuration != duration) {
            s.setMetadata(MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration.coerceAtLeast(0))
                .apply { if (art != null) putBitmap(MediaMetadataCompat.METADATA_KEY_ART, art) }
                .build())
            lastTitle = title
            lastArt = art
            lastDuration = duration
        }

        val open = PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_OPEN_PLAYER, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun pi(action: String, req: Int) = PendingIntent.getBroadcast(ctx, req,
            Intent(action).setPackage(ctx.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val small = R.drawable.ic_stat_play
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(small)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSubText(if (duration > 0) "${fmt(position)} / ${fmt(duration)}" else fmt(position))
            .setContentIntent(open)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply {
                if (art != null) setLargeIcon(art)
                addAction(NotificationCompat.Action(
                    android.R.drawable.ic_media_previous, I18n.l("上一首"), pi(ACTION_PREV, 1)))
                addAction(NotificationCompat.Action(
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    if (playing) I18n.l("暂停") else I18n.l("播放"), pi(ACTION_PLAY, 2)))
                addAction(NotificationCompat.Action(
                    android.R.drawable.ic_media_next, I18n.l("下一首"), pi(ACTION_NEXT, 3)))
                setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(s.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2))
            }
            .build()
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(1001, b)
        } catch (_: Throwable) {}
    }

    fun hide(ctx: Context) {
        // 收起时清掉去重基准：下次开播即使标题/时长恰好相同也必须重建 metadata
        lastTitle = ""
        lastArt = null
        lastDuration = -1L
        try {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(1001)
        } catch (_: Throwable) {}
        // 不释放 session：播放器内频繁切换页面时重复 release/重建会丢媒体按钮焦点
    }

    private fun send(ctx: Context, action: String) {
        try {
            ctx.sendBroadcast(Intent(action).setPackage(ctx.packageName))
        } catch (_: Throwable) {}
    }

    private fun fmt(ms: Long): String {
        val t = (ms / 1000).coerceAtLeast(0)
        return "${t / 60}:${"%02d".format(t % 60)}"
    }
}
