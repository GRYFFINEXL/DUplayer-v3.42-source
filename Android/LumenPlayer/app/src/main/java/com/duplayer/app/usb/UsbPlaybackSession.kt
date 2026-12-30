package com.duplayer.app.usb

import android.content.Context
import com.duplayer.app.data.MediaItem
import com.duplayer.app.ui.I18n
import com.musicplayer.usbexclusive.model.OutputSessionReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UsbPlaybackSession(
    private val context: Context,
    private val controllerProvider: () -> UsbExclusiveController?,
    private val onOpening: (item: MediaItem, startMs: Long) -> Unit,
    private val onStarted: (report: OutputSessionReport, durationMs: Long, positionMs: Long) -> Unit,
    private val onProgress: (positionMs: Long, playing: Boolean) -> Unit,
    private val onLost: (item: MediaItem?, positionMs: Long, reason: String) -> Unit,
    private val onNotice: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile var active: Boolean = false
        private set
    @Volatile var item: MediaItem? = null
        private set
    @Volatile var durationMs: Long = 0L
        private set
    @Volatile var lastPosMs: Long = 0L

    private var ticker: Job? = null
    private var startJob: Job? = null
    private var token = 0
    private var unsupportedNotifiedFor: String? = null

    private fun engine() = controllerProvider()?.engineOrNull()

    fun accepts(item: MediaItem): Boolean {
        val ctl = controllerProvider() ?: return false
        return !item.isVideo && ctl.isEnabledPref() && UsbAudioSources.isSupported(context, item)
    }

    fun start(item: MediaItem, startMs: Long): Boolean {
        val ctl = controllerProvider() ?: return false
        if (!ctl.isEnabledPref()) return false
        if (item.isVideo) return false
        val myToken = ++token
        startJob?.cancel()
        ticker?.cancel()
        ticker = null
        active = false
        this.item = item
        lastPosMs = startMs.coerceAtLeast(0L)
        durationMs = item.duration
        onOpening(item, startMs)
        startJob = scope.launch {
            val eng = ctl.awaitEngine(3500L)
            if (myToken != token) return@launch
            if (eng == null) {
                fail(item, startMs, I18n.l("USB 独占服务启动失败", "USB exclusive service failed to start"))
                return@launch
            }
            if (!eng.canHandleExclusiveNow()) {
                val st = eng.uiState.value
                val why = st.audioModeNote ?: st.lastError ?: when {
                    st.connectedDac == null -> I18n.l("未检测到外接 USB DAC", "No USB DAC connected")
                    st.needsUsbPermission -> I18n.l("尚未授予 USB DAC 权限，请在设置页点击请求 USB 权限", "USB DAC permission not granted")
                    else -> I18n.l("USB DAC 输出未就绪（系统未识别到 USB 音频输出设备）", "USB DAC output not ready")
                }
                fail(item, startMs, why)
                return@launch
            }
            val opened = withContext(Dispatchers.IO) {
                runCatching { UsbAudioSources.open(context, item) }
            }
            if (myToken != token) {
                opened.getOrNull()?.let { runCatching { it.close() } }
                return@launch
            }
            val source = opened.getOrElse { e ->
                fail(item, startMs, e.message ?: I18n.l("打开音频源失败", "Failed to open audio source"))
                return@launch
            }
            val result = eng.playSource(source, startMs)
            if (myToken != token) return@launch
            result.onSuccess { report ->
                active = true
                durationMs = source.durationMs.takeIf { it > 0L } ?: item.duration
                lastPosMs = eng.currentPositionMs()
                onStarted(report, durationMs, lastPosMs)
                startTicker(eng, myToken)
                val enc = report.formattedRate()
                val bp = if (report.isStrictlyBitPerfect) I18n.l("是", "yes") else I18n.l("否", "no")
                onNotice(I18n.l(
                    "USB 独占已开启：${report.routeTier.displayName} · $enc · BIT_PERFECT=$bp",
                    "USB exclusive active: ${report.routeTier.displayName} · $enc · BIT_PERFECT=$bp"
                ))
            }.onFailure { e ->
                if (myToken == token) fail(item, startMs, e.message ?: I18n.l("USB 独占打开失败", "USB exclusive open failed"))
            }
        }
        return true
    }

    private fun fail(item: MediaItem?, startMs: Long, reason: String) {
        active = false
        ticker?.cancel()
        ticker = null
        onNotice(I18n.l(
            "USB 独占不可用：$reason；已回退系统播放（非位完美）",
            "USB exclusive unavailable: $reason; using system playback (not bit-perfect)"
        ))
        onLost(item, startMs.coerceAtLeast(0L), reason)
    }

    private fun startTicker(eng: com.musicplayer.usbexclusive.engine.UsbExclusiveAudioEngine, myToken: Int) {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive && myToken == token) {
                val st = eng.uiState.value
                if (st.activeReport == null && !st.isPlaying) {
                    if (active) {
                        active = false
                        val why = st.lastError ?: I18n.l("USB 独占会话已结束（DAC 拔出或被系统抢占）", "USB exclusive session ended (DAC detached or preempted)")
                        onLost(item, lastPosMs, why)
                    }
                    break
                }
                val pos = eng.currentPositionMs()
                lastPosMs = pos
                onProgress(pos, st.isPlaying)
                delay(200L)
            }
        }
    }

    fun isBusy(): Boolean = active || startJob?.isActive == true

    fun pause() {
        if (!active) return
        controllerProvider()?.engineOrNull()?.pause()
        onProgress(lastPosMs, false)
    }

    fun resume() {
        if (!active) return
        val eng = controllerProvider()?.engineOrNull() ?: return
        eng.resume()
        onProgress(lastPosMs, true)
    }

    fun seek(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        lastPosMs = target
        onProgress(target, controllerProvider()?.engineOrNull()?.uiState?.value?.isPlaying ?: false)
        val eng = controllerProvider()?.engineOrNull() ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { eng.seekToMs(target) }.getOrDefault(false)
            }
            if (!ok) onNotice(I18n.l("当前文件不支持拖动定位", "Seeking is not supported for this file"))
        }
    }

    fun currentPositionMs(): Long {
        if (!active) return lastPosMs
        return controllerProvider()?.engineOrNull()?.currentPositionMs() ?: lastPosMs
    }

    fun stop(reason: String, release: Boolean = true) {
        token++
        startJob?.cancel()
        startJob = null
        ticker?.cancel()
        ticker = null
        val wasActive = active
        active = false
        if (release && (wasActive || controllerProvider()?.engineOrNull() != null)) {
            controllerProvider()?.releaseSession(reason)
        }
    }

    fun shutdown() {
        stop("会话结束", release = false)
        scope.cancel()
    }
}
