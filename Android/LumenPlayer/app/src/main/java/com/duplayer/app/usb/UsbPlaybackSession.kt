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
    private val onLost: (item: MediaItem?, positionMs: Long, reason: String, allowFallback: Boolean) -> Unit,
    private val onNotice: (String) -> Unit,
    private val onReportUpdated: ((OutputSessionReport) -> Unit)? = null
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
    private var lastReportedBlocker: String? = "__unset__"
    private var lastReportedBitPerfect: Boolean? = null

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
        lastReportedBlocker = "__unset__"
        lastReportedBitPerfect = null
        this.item = item
        lastPosMs = startMs.coerceAtLeast(0L)
        durationMs = item.duration
        onOpening(item, startMs)
        startJob = scope.launch {
            val eng = ctl.awaitEngine(3500L)
            if (myToken != token) return@launch
            if (eng == null) {
                fail(item, startMs, I18n.l("USB 独占服务启动失败", "USB exclusive service failed to start"), allowFallback = true)
                return@launch
            }
            if (!eng.canHandleExclusiveNow()) {
                val st = eng.uiState.value
                val inCallOrIncompatible = !st.isAudioModeCompatible
                val why = st.audioModeNote ?: st.lastError ?: when {
                    st.connectedDac == null -> I18n.l("未检测到外接 USB DAC", "No USB DAC connected")
                    st.needsUsbPermission -> I18n.l("尚未授予 USB DAC 权限，请在设置页点击请求 USB 权限", "USB DAC permission not granted")
                    else -> I18n.l("USB DAC 输出未就绪（系统未识别到 USB 音频输出设备）", "USB DAC output not ready")
                }
                fail(item, startMs, why, allowFallback = !inCallOrIncompatible)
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
                fail(item, startMs, e.message ?: I18n.l("打开音频源失败", "Failed to open audio source"), allowFallback = true)
                return@launch
            }
            val result = eng.playSource(source, startMs)
            if (myToken != token) return@launch
            result.onSuccess { report ->
                active = true
                durationMs = source.durationMs.takeIf { it > 0L } ?: item.duration
                lastPosMs = eng.currentPositionMs()
                lastReportedBlocker = report.bitPerfectBlocker
                lastReportedBitPerfect = report.isStrictlyBitPerfect
                onStarted(report, durationMs, lastPosMs)
                startTicker(eng, myToken)
                val enc = report.formattedRate()
                val bpText = when {
                    report.isStrictlyBitPerfect && report.bitPerfectBlocker == null -> I18n.l("已验证位完美", "verified bit-perfect")
                    report.bitPerfectBlocker == "unverifiable" -> I18n.l("平台管理(不可验证)", "platform-managed (unverifiable)")
                    report.routeTier == com.musicplayer.usbexclusive.model.RouteTier.USB_DIRECT -> I18n.l("总线审计中", "auditing bus")
                    else -> I18n.l("非位完美", "not bit-perfect")
                }
                onNotice(I18n.l(
                    "USB 独占已开启：${report.routeTier.displayName} · $enc · $bpText",
                    "USB exclusive active: ${report.routeTier.displayName} · $enc · $bpText"
                ))
            }.onFailure { e ->
                if (myToken == token) {
                    fail(item, startMs, e.message ?: I18n.l("USB 独占打开失败", "USB exclusive open failed"), allowFallback = true)
                }
            }
        }
        return true
    }

    private fun fail(item: MediaItem?, startMs: Long, reason: String, allowFallback: Boolean) {
        active = false
        ticker?.cancel()
        ticker = null
        if (allowFallback) {
            onNotice(I18n.l(
                "USB 独占不可用：$reason；已回退系统播放（非位完美）",
                "USB exclusive unavailable: $reason; using system playback (not bit-perfect)"
            ))
        } else {
            onNotice(I18n.l(
                "USB 独占已暂停：$reason（不会自动外放）",
                "USB exclusive paused: $reason (speaker playback blocked)"
            ))
        }
        onLost(item, startMs.coerceAtLeast(0L), reason, allowFallback)
    }

    private fun startTicker(eng: com.musicplayer.usbexclusive.engine.UsbExclusiveAudioEngine, myToken: Int) {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive && myToken == token) {
                val st = eng.uiState.value
                val rep = st.activeReport
                if (rep != null &&
                    (rep.bitPerfectBlocker != lastReportedBlocker || rep.isStrictlyBitPerfect != lastReportedBitPerfect)
                ) {
                    lastReportedBlocker = rep.bitPerfectBlocker
                    lastReportedBitPerfect = rep.isStrictlyBitPerfect
                    onReportUpdated?.invoke(rep)
                }
                if (rep == null && !st.isPlaying) {
                    if (active) {
                        active = false
                        // 播放中途 USB 会话中断（拔出 DAC / 来电 / 焦点丢失 / 音频模式切换）：
                        // 绝不自动切回 LibVLC 用手机扬声器外放，只安全暂停并通知用户！
                        val why = st.audioModeNote ?: st.lastError
                            ?: I18n.l("USB 独占会话已暂停（DAC 拔出或被系统抢占）", "USB exclusive paused (DAC detached or preempted)")
                        onNotice(why)
                        onLost(item, lastPosMs, why, false)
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
