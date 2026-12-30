package com.musicplayer.usbexclusive.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import java.util.concurrent.Executors

/**
 * 音频模式与音频焦点守卫：
 *
 * 1. 确保 USB 独占输出**仅在音频播放模式（AudioManager.MODE_NORMAL）**下运行；
 *    一旦进入来电、通话、VoIP 语音/视频会议（MODE_RINGTONE / MODE_IN_CALL / MODE_IN_COMMUNICATION），
 *    立即回调释放 USB 独占，避免抢占通话声卡或引起 App 异常。
 * 2. 独占播放期间申请 AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE，通知其他 App 静音让路；
 *    同时设置 setWillPauseWhenDucked(true)，保证位完美模式下**绝不做软件闪避（duck）增益**！
 */
class AudioModeAndFocusGuard(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onAudioModeChanged(isCompatible: Boolean, reason: String?)
        fun onFocusLost(permanent: Boolean)
        fun onFocusLostTransientCanDuck()
        fun onFocusGained()
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val modeExecutor = Executors.newSingleThreadExecutor()

    private var modeListenerRegistered = false
    private var activeFocusRequest: AudioFocusRequest? = null

    private val modeChangedListener = AudioManager.OnModeChangedListener { mode ->
        val compatible = (mode == AudioManager.MODE_NORMAL)
        val note = if (compatible) null else describeIncompatibleMode(mode)
        if (!compatible) {
            BitPerfectLogger.w("检测到非纯音频播放模式：$note，将自动暂停/释放 USB 独占")
        } else {
            BitPerfectLogger.i("音频模式已恢复为 MODE_NORMAL（可启用 USB 独占）")
        }
        listener.onAudioModeChanged(compatible, note)
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                BitPerfectLogger.i("已重新获得音频焦点 AUDIOFOCUS_GAIN")
                listener.onFocusGained()
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                BitPerfectLogger.w("永久失去音频焦点 AUDIOFOCUS_LOSS，释放 USB 独占")
                listener.onFocusLost(permanent = true)
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                BitPerfectLogger.w("暂时失去音频焦点 AUDIOFOCUS_LOSS_TRANSIENT，暂停独占输出")
                listener.onFocusLost(permanent = false)
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // 位完美路径禁止软件压低音量(duck)，交给上层决定暂停或忽略
                BitPerfectLogger.w("收到 AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK（位完美模式禁止软件增益闪避）")
                listener.onFocusLostTransientCanDuck()
            }
        }
    }

    fun startMonitoring() {
        if (modeListenerRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.addOnModeChangedListener(modeExecutor, modeChangedListener)
            modeListenerRegistered = true
        }
    }

    fun stopMonitoring() {
        if (modeListenerRegistered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.removeOnModeChangedListener(modeChangedListener) }
            modeListenerRegistered = false
        }
        abandonFocus()
    }

    fun isAudioModeCompatible(): Boolean = audioManager.mode == AudioManager.MODE_NORMAL

    fun currentModeNote(): String? {
        val m = audioManager.mode
        return if (m == AudioManager.MODE_NORMAL) null else describeIncompatibleMode(m)
    }

    /**
     * 申请音频焦点。
     * @param exclusive true 使用 AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE（独占播放，要求系统其他声音让路）；
     *                  false 使用标准 AUDIOFOCUS_GAIN（系统默认混音模式）。
     */
    fun requestFocus(exclusive: Boolean): Boolean {
        abandonFocus()
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val focusGain = if (exclusive) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
        } else {
            AudioManager.AUDIOFOCUS_GAIN
        }

        val req = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(attrs)
            // 位完美路径严格禁止系统强制软件 duck
            .setWillPauseWhenDucked(true)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()

        val res = audioManager.requestAudioFocus(req)
        return when (res) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                activeFocusRequest = req
                BitPerfectLogger.i("音频焦点申请成功 (exclusive=$exclusive)")
                true
            }

            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                activeFocusRequest = req
                BitPerfectLogger.w("音频焦点申请被延迟 (DELAYED)")
                false
            }

            else -> {
                BitPerfectLogger.w("音频焦点申请被拒绝 (res=$res)")
                false
            }
        }
    }

    fun abandonFocus() {
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(req) }
        BitPerfectLogger.i("已归还音频焦点")
    }

    private fun describeIncompatibleMode(mode: Int): String = when (mode) {
        AudioManager.MODE_RINGTONE -> "当前为来电振铃模式，仅纯音频模式下支持 USB 独占"
        AudioManager.MODE_IN_CALL -> "当前为电话通话模式，USB 独占已自动暂停/释放"
        AudioManager.MODE_IN_COMMUNICATION -> "当前为语音/视频通话(VoIP)模式，USB 独占已自动暂停/释放"
        else -> "当前音频模式($mode)非 MODE_NORMAL，暂不支持 USB 独占"
    }
}
