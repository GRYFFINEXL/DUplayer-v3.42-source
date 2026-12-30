package com.musicplayer.usbexclusive.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.musicplayer.usbexclusive.engine.UsbExclusiveAudioEngine
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.UsbExclusiveUiState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 前台保活服务（Foreground Service, mediaPlayback）：
 *
 * - 后台/锁屏/切换 App 时保持 USB 独占不被省电策略杀掉（配合 Partial WakeLock）。
 * - 通知栏实时显示当前实际路线、实际采样率/位深与是否位完美。
 * - 用户滑掉任务（onTaskRemoved）或点击通知“关闭独占并退出”或销毁服务时，
 *   完整释放 USB 设备、归还内核驱动与音频焦点，恢复系统音频路由。
 */
class UsbExclusivePlaybackService : LifecycleService() {

    inner class LocalBinder : Binder() {
        val service: UsbExclusivePlaybackService get() = this@UsbExclusivePlaybackService
        val engine: UsbExclusiveAudioEngine get() = this@UsbExclusivePlaybackService.engine
    }

    private val binder = LocalBinder()
    lateinit var engine: UsbExclusiveAudioEngine
        private set

    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()

        engine = UsbExclusiveAudioEngine(this)
        engine.startMonitoring()

        acquireWakeLock()
        startForegroundCompat(buildNotification(engine.uiState.value))

        lifecycleScope.launch {
            engine.uiState.collectLatest { state ->
                notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
            }
        }
        BitPerfectLogger.i("UsbExclusivePlaybackService 已启动（前台保活就绪）")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_AND_RELEASE -> {
                BitPerfectLogger.i("收到停止并释放独占命令")
                lifecycleScope.launch {
                    engine.releaseExclusiveSession(reason = "用户从通知栏停止", keepEnabledFlag = true)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                if (engine.uiState.value.isPlaying) engine.pause() else engine.resume()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 用户从多任务划掉 App：无论是否正在播放，都完整释放独占并停止服务，避免 USB DAC 残留占用
        lifecycleScope.launch {
            engine.releaseExclusiveSession(reason = "用户划掉 App 任务", keepEnabledFlag = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        engine.shutdown()
        releaseWakeLock()
        BitPerfectLogger.i("UsbExclusivePlaybackService 已销毁，USB 独占与音频路由已全部恢复")
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun buildNotification(state: UsbExclusiveUiState): Notification {
        val report = state.activeReport
        val title = when {
            report != null && report.isStrictlyBitPerfect -> "Bit-perfect 独占输出中"
            report != null -> "${report.routeTier.displayName}"
            state.enabled -> "USB 独占已就绪"
            else -> "系统默认音频输出"
        }
        val text = when {
            report != null -> "${report.formattedRate()} · ${report.volumeMode.displayName}"
            state.connectedDac != null -> "已连接：${state.connectedDac.productName}"
            else -> "未检测到外接 USB DAC"
        }

        val stopIntent = Intent(this, UsbExclusivePlaybackService::class.java).apply {
            action = ACTION_STOP_AND_RELEASE
        }
        val stopPending = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = Intent(this, UsbExclusivePlaybackService::class.java).apply {
            action = ACTION_TOGGLE_PAUSE
        }
        val togglePending = PendingIntent.getService(
            this,
            102,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(
                if (state.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (state.isPlaying) "暂停" else "播放",
                togglePending
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "释放独占", stopPending)
            .build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "USB 独占高保真播放",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "在后台/锁屏期间保持 USB DAC 独占输出并显示实际采样率与位完美状态"
            setSound(null, null)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:UsbExclusiveWakeLock").apply {
            setReferenceCounted(false)
            acquire(8 * 60 * 60 * 1000L) // 最长 8 小时安全兜底
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        const val CHANNEL_ID = "usb_exclusive_playback_channel"
        const val NOTIFICATION_ID = 41001
        const val ACTION_STOP_AND_RELEASE = "com.musicplayer.usbexclusive.ACTION_STOP_AND_RELEASE"
        const val ACTION_TOGGLE_PAUSE = "com.musicplayer.usbexclusive.ACTION_TOGGLE_PAUSE"

        fun start(context: Context) {
            val intent = Intent(context, UsbExclusivePlaybackService::class.java)
            context.startForegroundService(intent)
        }

        fun stopAndRelease(context: Context) {
            val intent = Intent(context, UsbExclusivePlaybackService::class.java).apply {
                action = ACTION_STOP_AND_RELEASE
            }
            context.startService(intent)
        }
    }
}
