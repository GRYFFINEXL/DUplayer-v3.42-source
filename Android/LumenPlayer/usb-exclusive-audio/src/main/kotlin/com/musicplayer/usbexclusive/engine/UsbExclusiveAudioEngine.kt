package com.musicplayer.usbexclusive.engine

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Build
import com.musicplayer.usbexclusive.backend.AAudioExclusiveBackend
import com.musicplayer.usbexclusive.backend.Api34BitPerfectBackend
import com.musicplayer.usbexclusive.backend.AudioTrackHiResBackend
import com.musicplayer.usbexclusive.backend.DopPacker
import com.musicplayer.usbexclusive.backend.ExclusiveAudioBackend
import com.musicplayer.usbexclusive.backend.UsbDirectBackend
import com.musicplayer.usbexclusive.config.DsdModePreference
import com.musicplayer.usbexclusive.config.SafeVolumePolicy
import com.musicplayer.usbexclusive.config.UsbExclusivePreferences
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.DsdMode
import com.musicplayer.usbexclusive.model.ExclusiveAudioException
import com.musicplayer.usbexclusive.model.ExclusiveErrorCode
import com.musicplayer.usbexclusive.model.OutputSessionReport
import com.musicplayer.usbexclusive.model.RoutePreference
import com.musicplayer.usbexclusive.model.RouteTier
import com.musicplayer.usbexclusive.model.SampleType
import com.musicplayer.usbexclusive.model.UsbDacInfo
import com.musicplayer.usbexclusive.model.UsbExclusiveUiState
import com.musicplayer.usbexclusive.model.VolumeMode
import com.musicplayer.usbexclusive.source.AudioSampleSource
import com.musicplayer.usbexclusive.source.ResamplingPcmSource
import com.musicplayer.usbexclusive.usb.UsbHotplugMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.asCoroutineDispatcher
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * USB 独占输出（Bit-Perfect）核心调度引擎。
 *
 * 职责：
 * - 单例或由宿主机 Service 持有，提供统一 [uiState] StateFlow 给设置页/播放页观察。
 * - 默认关闭（[UsbExclusivePreferences.isExclusiveEnabled] = false），关闭时完全不影响宿主机原有播放链路。
 * - 开启后按分层策略执行 probe-request-verify 与自动降级：
 *   1. Android 14+ 官方 `AudioMixerAttributes(MIXER_BEHAVIOR_BIT_PERFECT)` 或
 *      真·全局硬件独占 `USB Direct (usbdevfs)`（依 [RoutePreference] 排序）
 *   2. C++ NDK `AAudio EXCLUSIVE + LOW_LATENCY`
 *   3. `AudioTrack` 原生 24-bit packed / 32-bit 回退
 * - 切歌时自动按歌曲原生采样率/位深重建输出流（让 DAC 屏显码率随歌跳动）。
 * - 严格禁止在 bit-perfect 路径插入 SRC、EQ、淡入淡出或软件增益；仅当 DAC 无硬件音量且允许回退时
 *   在 PCM 流上应用软件增益并在 UI 明确警示“当前非完全位完美”。
 * - 完整处理热插拔、音频模式切换（来电/VoIP 自动让路）、音频焦点丢失与退出释放。
 */
class UsbExclusiveAudioEngine(context: Context) {

    private val appContext = context.applicationContext
    val preferences = UsbExclusivePreferences(appContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backendMutex = Mutex()

    // 专用高优先级推流线程：熄屏/后台时不被 IO 线程池降优先级，避免 USB 等时传输欠载卡顿
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "usb-excl-feeder").apply { priority = Thread.MAX_PRIORITY }
    }
    private val audioDispatcher = audioExecutor.asCoroutineDispatcher()

    @Volatile
    private var resampledActive = false

    /** 流内是否施加过软件增益/重采样（USBDAC BitPerfectBlocker.SOFTWARE_GAIN / 诚实转换）。 */
    @Volatile
    private var softwareGainApplied = false

    /** USBDAC 风格实时判决轮询（仅 USB Direct 自身可验证链路启动）。 */
    private var verdictJob: Job? = null

    /** 安全音量渐入：从安全阈值缓慢升到目标，绝不瞬间把耳机音量推到最大。 */
    private var volumeRampJob: Job? = null

    /** 出声看守：真独占夺取接口却无音频载荷时，自动归还并降级到系统 USB 输出。 */
    private var outputWatchdogJob: Job? = null

    /** 本次开启开关期间已确认真独占不出声，不再反复夺取接口（关闭再开或改偏好会重置）。 */
    @Volatile
    private var directUsbBlockedForSession = false

    @Volatile
    private var lastVerdictVerified = false

    private var activeBackend: ExclusiveAudioBackend? = null
    private var activeSource: AudioSampleSource? = null
    private var playbackJob: Job? = null
    private var lastPlaybackJob: Job? = null
    private var pausedByFocus = false

    // 精确播放进度跟踪：只在完整写入一个源数据块后累加，避免把未播放的缓冲算进进度
    @Volatile
    private var positionBaseMs: Long = 0L

    @Volatile
    private var positionBytes: Long = 0L

    @Volatile
    private var bytesPerSecond: Long = 0L

    private val _uiState = MutableStateFlow(
        UsbExclusiveUiState(
            enabled = preferences.isExclusiveEnabled,
            routePreference = preferences.routePreference,
            dsdModePreference = preferences.dsdModePreference,
            sampleRateOverride = preferences.sampleRateOverride
        )
    )
    val uiState: StateFlow<UsbExclusiveUiState> = _uiState.asStateFlow()

    /** 当独占模式下完成一首歌播放时回调，宿主机可自动切下一首（支持切歌自动切换采样率）。 */
    var onTrackCompleted: (() -> Unit)? = null

    /** 当用户关闭独占开关或需要回退到宿主机普通播放器时通知。 */
    var onFallbackToSystemPlayer: ((reason: String) -> Unit)? = null

    /** 需要弹出 USB 权限对话框时的可选 UI 提示回调。 */
    var onUsbPermissionNeeded: ((UsbDacInfo) -> Unit)? = null

    /** USB DAC 重新就绪 / 权限刚授予时回调宿主重开当前曲目，完成热插拔自动恢复。 */
    var onExclusiveRouteReady: (() -> Unit)? = null

    @Volatile
    private var lastReadyNotifyMs = 0L

    /** 热插拔会产生多个来源的重复通知，节流避免宿主反复重开同一首歌。 */
    private fun notifyRouteReady() {
        val now = System.currentTimeMillis()
        if (now - lastReadyNotifyMs < 800L) return
        lastReadyNotifyMs = now
        BitPerfectLogger.i("USB 独占输出路线已就绪，通知宿主重开当前曲目")
        onExclusiveRouteReady?.invoke()
    }

    private val usbMonitor = UsbHotplugMonitor(appContext, object : UsbHotplugMonitor.Listener {
        override fun onDacAttached(dac: UsbDacInfo) {
            _uiState.update {
                it.copy(
                    connectedDac = dac,
                    needsUsbPermission = preferences.isExclusiveEnabled &&
                        preferences.routePreference == RoutePreference.USB_DIRECT &&
                        !dac.hasUsbPermission,
                    lastError = null
                )
            }
            if (preferences.isExclusiveEnabled &&
                preferences.routePreference == RoutePreference.USB_DIRECT &&
                !dac.hasUsbPermission
            ) {
                onUsbPermissionNeeded?.invoke(dac)
            }
            // 热插入：若当前没有活动独占会话，通知宿主用新 DAC 重开曲目（自动恢复独占）
            if (preferences.isExclusiveEnabled && activeBackend == null && activeSource == null) {
                notifyRouteReady()
            }
        }

        override fun onAudioDevicesChanged(dac: UsbDacInfo?) {
            val prev = _uiState.value.connectedDac
            _uiState.update {
                it.copy(
                    connectedDac = dac,
                    needsUsbPermission = preferences.isExclusiveEnabled && dac != null &&
                        !dac.hasUsbPermission &&
                        (preferences.routePreference == RoutePreference.AUTO ||
                            preferences.routePreference == RoutePreference.USB_DIRECT)
                )
            }
            if (dac != null && prev?.audioDeviceId != dac.audioDeviceId &&
                preferences.isExclusiveEnabled && activeBackend == null && activeSource == null
            ) {
                notifyRouteReady()
            }
        }

        override fun onDacDetached(dac: UsbDacInfo) {
            BitPerfectLogger.w("USB DAC 拔出，立即安全释放独占资源：${dac.productName}")
            scope.launch {
                releaseExclusiveSession(reason = "USB DAC 已拔出：${dac.productName}", keepEnabledFlag = true)
                _uiState.update {
                    it.copy(
                        connectedDac = null,
                        needsUsbPermission = false,
                        lastError = "USB DAC 已拔出，已自动释放独占并恢复系统音频"
                    )
                }
            }
        }

        override fun onUsbPermissionResult(dac: UsbDacInfo, granted: Boolean) {
            _uiState.update {
                it.copy(
                    connectedDac = dac,
                    needsUsbPermission = !granted,
                    lastError = if (granted) null else "用户拒绝了 USB DAC 权限，将无法使用 USB Direct 真独占（可自动降级）"
                )
            }
            if (granted && preferences.isExclusiveEnabled) {
                if (activeSource != null && _uiState.value.isPlaying) {
                    // 授权成功后自动升级切换到 USB Direct 真独占
                    BitPerfectLogger.i("USB 权限已授予，正在重新打开当前曲目以启用 USB Direct 真独占")
                    reopenCurrentRouteAndRestart()
                } else {
                    BitPerfectLogger.i("USB 权限已授予，通知宿主按新路线重开曲目")
                    notifyRouteReady()
                }
            }
        }

        override fun onAudioBecomingNoisy() {
            scope.launch {
                pause()
            }
        }
    })

    private val focusGuard = AudioModeAndFocusGuard(appContext, object : AudioModeAndFocusGuard.Listener {
        override fun onAudioModeChanged(isCompatible: Boolean, reason: String?) {
            _uiState.update { it.copy(isAudioModeCompatible = isCompatible, audioModeNote = reason) }
            if (!isCompatible && activeBackend != null) {
                scope.launch {
                    releaseExclusiveSession(
                        reason = reason ?: "系统进入非纯音频模式",
                        keepEnabledFlag = true
                    )
                }
            }
        }

        override fun onFocusLost(permanent: Boolean) {
            scope.launch {
                if (permanent) {
                    releaseExclusiveSession(reason = "永久失去音频焦点", keepEnabledFlag = true)
                } else {
                    pausedByFocus = true
                    pause()
                }
            }
        }

        override fun onFocusLostTransientCanDuck() {
            // 位完美路径绝不允许软件增益压低音量，改为暂停
            if (_uiState.value.activeReport?.isStrictlyBitPerfect == true) {
                scope.launch {
                    pausedByFocus = true
                    pause()
                }
            }
        }

        override fun onFocusGained() {
            if (pausedByFocus) {
                pausedByFocus = false
                resume()
            }
        }
    })

    fun startMonitoring() {
        usbMonitor.start()
        focusGuard.startMonitoring()
        val dac = usbMonitor.refresh()
        _uiState.update {
            it.copy(
                connectedDac = dac,
                isAudioModeCompatible = focusGuard.isAudioModeCompatible(),
                audioModeNote = focusGuard.currentModeNote(),
                dsdModePreference = preferences.dsdModePreference,
                sampleRateOverride = preferences.sampleRateOverride,
                needsUsbPermission = preferences.isExclusiveEnabled &&
                    dac != null && !dac.hasUsbPermission &&
                    (preferences.routePreference == RoutePreference.AUTO ||
                        preferences.routePreference == RoutePreference.USB_DIRECT)
            )
        }
        BitPerfectLogger.i(
            "UsbExclusiveAudioEngine 初始化完成 | 开关=${preferences.isExclusiveEnabled} | " +
                "偏好=${preferences.routePreference.name} | SDK=${Build.VERSION.SDK_INT} | " +
                "DAC=${dac?.productName ?: "未连接"}"
        )
    }

    /** 开关“USB 独占输出（Bit-perfect）”。关闭时立即完整归还 USB 设备与系统路由。 */
    fun setExclusiveEnabled(enabled: Boolean) {
        preferences.isExclusiveEnabled = enabled
        // 每次重新开启开关都允许重新尝试真独占；关闭时同样清零，保证下次从干净状态开始
        directUsbBlockedForSession = false
        _uiState.update { it.copy(enabled = enabled, lastError = null) }
        BitPerfectLogger.i("用户切换 USB 独占开关 -> $enabled")

        if (!enabled) {
            scope.launch {
                releaseExclusiveSession(reason = "用户关闭 USB 独占开关", keepEnabledFlag = false)
                onFallbackToSystemPlayer?.invoke("已关闭 USB 独占，恢复系统默认输出")
            }
        } else {
            val dac = usbMonitor.refresh()
            _uiState.update {
                it.copy(
                    connectedDac = dac,
                    needsUsbPermission = dac != null && !dac.hasUsbPermission &&
                        (preferences.routePreference == RoutePreference.USB_DIRECT ||
                            preferences.routePreference == RoutePreference.AUTO)
                )
            }
        }
    }

    fun setRoutePreference(preference: RoutePreference) {
        preferences.routePreference = preference
        // 用户主动改路线 = 愿意重新探测真独占，清掉本次会话的自动降级记忆
        directUsbBlockedForSession = false
        _uiState.update {
            it.copy(
                routePreference = preference,
                dsdModePreference = preferences.dsdModePreference,
                sampleRateOverride = preferences.sampleRateOverride,
                lastError = null
            )
        }
        BitPerfectLogger.i("用户切换输出路线偏好 -> ${preference.name}")

        // 若正在播放独占，立即按新偏好重开当前流
        if (activeSource != null && preferences.isExclusiveEnabled && _uiState.value.isPlaying) {
            reopenCurrentRouteAndRestart()
        }
    }

    /** 设置 DSD 传输模式（AUTO / NATIVE / DOP）。状态流实时反馈；播放中由宿主回调重开当前曲目使其立即生效。 */
    fun setDsdModePreference(mode: DsdModePreference) {
        preferences.dsdModePreference = mode
        _uiState.update { it.copy(dsdModePreference = mode, lastError = null) }
        BitPerfectLogger.i("用户切换 DSD 传输模式 -> ${mode.name}")
    }

    /** 设置输出采样率覆盖（0 = 跟随文件）。状态流实时反馈；播放中由宿主回调重开当前曲目使其立即生效。 */
    fun setSampleRateOverride(rate: Int) {
        preferences.sampleRateOverride = rate
        _uiState.update { it.copy(sampleRateOverride = preferences.sampleRateOverride, lastError = null) }
        BitPerfectLogger.i("用户切换输出采样率 -> ${preferences.sampleRateOverride}Hz")
    }

    /** 主动请求当前已连接 USB DAC 的系统权限弹窗。 */
    fun requestUsbPermission() {
        val device = usbMonitor.findUsbDevice()
        if (device == null) {
            _uiState.update { it.copy(lastError = "未检测到外接 USB DAC") }
            return
        }
        if (usbMonitor.hasPermission(device)) {
            _uiState.update {
                it.copy(
                    connectedDac = usbMonitor.refresh(),
                    needsUsbPermission = false,
                    lastError = null
                )
            }
            return
        }
        usbMonitor.requestPermission(device)
    }

    /**
     * 判断当前是否满足进入 USB 独占播放的条件。
     * 宿主机在起播前可调用此方法决定走本引擎还是原有播放器（如 ExoPlayer）。
     */
    fun canHandleExclusiveNow(): Boolean {
        if (!preferences.isExclusiveEnabled) return false
        if (!focusGuard.isAudioModeCompatible()) return false
        val dac = usbMonitor.refresh() ?: return false
        // 必须真的存在可用的 USB 输出设备（AudioDeviceInfo）或已授权的 USB Direct 句柄，
        // 否则会误落到默认扬声器上并冒充“独占成功”。
        val audioInfo = usbMonitor.findUsbOutputAudioDeviceInfo()
        val usbDevice = usbMonitor.findUsbDevice(dac.deviceName)
        return audioInfo != null || (usbDevice != null && usbMonitor.hasPermission(usbDevice))
    }

    /** 当前曲目播放进度（毫秒），按实际已写入输出端的源字节数精确换算。 */
    fun currentPositionMs(): Long {
        val bps = bytesPerSecond
        if (bps <= 0L) return positionBaseMs.coerceAtLeast(0L)
        val pos = positionBaseMs + (positionBytes * 1000L) / bps
        val dur = activeSource?.durationMs ?: 0L
        return if (dur > 0L) pos.coerceIn(0L, dur) else pos.coerceAtLeast(0L)
    }

    private fun computeBytesPerSecond(spec: AudioSpec): Long {
        return if (spec.isDsd) {
            val bitRate = if (spec.dsdBitRate > 0) spec.dsdBitRate else spec.sampleRate * 16
            (bitRate.toLong() / 8L) * spec.channelCount
        } else {
            val bytesPerSample = (spec.bitDepth / 8).coerceAtLeast(1)
            spec.sampleRate.toLong() * spec.channelCount * bytesPerSample
        }
    }

    /**
     * 使用独占引擎播放指定 [AudioSampleSource]。
     * 切歌时直接再次调用即可，引擎会自动对比采样率/位深并切换 DAC 时钟！
     * @param startOffsetMs 起播偏移（如续播进度），源不支持 seek 时自动从 0 开始。
     */
    suspend fun playSource(source: AudioSampleSource, startOffsetMs: Long = 0L): Result<OutputSessionReport> {
        return runCatching {
            if (!preferences.isExclusiveEnabled) {
                throw ExclusiveAudioException(ExclusiveErrorCode.DISABLED, "USB 独占开关未开启")
            }
            if (!focusGuard.isAudioModeCompatible()) {
                val note = focusGuard.currentModeNote() ?: "当前非纯音频播放模式"
                throw ExclusiveAudioException(ExclusiveErrorCode.AUDIO_MODE_INCOMPATIBLE, note)
            }

            // 停掉上一首推流协程
            stopPlaybackLoopOnly()
            awaitPreviousLoop()

            // 释放旧源
            activeSource?.let { if (it !== source) runCatching { it.close() } }

            // 采样率策略：默认跟随文件（位完美）；手动指定且不同则进入兼容重采样模式（明确非位完美）
            var effective: AudioSampleSource = source
            resampledActive = false
            softwareGainApplied = false
            val override = preferences.sampleRateOverride
            if (override > 0 && !source.spec.isDsd && override != source.spec.sampleRate) {
                effective = ResamplingPcmSource(source, override)
                resampledActive = true
                BitPerfectLogger.w("手动采样率兼容模式：${source.spec.sampleRate}Hz -> ${override}Hz（重采样，非位完美）")
            }
            activeSource = effective

            var appliedStart = startOffsetMs.coerceAtLeast(0L)
            if (appliedStart > 0L) {
                val sought = runCatching { effective.seekToMs(appliedStart) }.getOrDefault(false)
                if (!sought) appliedStart = 0L
            }
            positionBaseMs = appliedStart
            positionBytes = 0L
            bytesPerSecond = computeBytesPerSecond(effective.spec)

            // 申请独占音频焦点，让其他 App 静音/暂停
            focusGuard.requestFocus(exclusive = true)

            // USB 控制传输 / AudioTrack 构建 / 官方混音器属性查询都可能阻塞数百毫秒，
            // 必须在 IO 线程完成，否则从宿主主线程调用会直接 ANR / 点击播放无响应。
            withContext(Dispatchers.IO) {
                val r = reopenForSpec(effective.spec)
                try {
                    startPlaybackLoop(effective, r)
                } catch (t: Throwable) {
                    // 起播红线校验失败时立即释放后端，避免 DAC 被占用不归还
                    stopPlaybackLoopOnly()
                    backendMutex.withLock {
                        activeBackend?.let { runCatching { it.close() } }
                        activeBackend = null
                    }
                    _uiState.update { it.copy(activeReport = null, isPlaying = false) }
                    throw t
                }
                r
            }
        }.onFailure { err ->
            stopPlaybackLoopOnly()
            activeSource?.let { runCatching { it.close() } }
            activeSource = null
            BitPerfectLogger.e("USB 独占起播失败: ${err.message}", err)
            _uiState.update { it.copy(lastError = err.message, isPlaying = false, activeReport = null) }
        }
    }

    fun pause() {
        stopPlaybackLoopOnly()
        activeBackend?.pause()
        _uiState.update { it.copy(isPlaying = false) }
    }

    fun resume() {
        val src = activeSource ?: return
        val backend = activeBackend ?: return
        val report = backend.currentReport ?: return
        if (playbackJob?.isActive == true) return
        if (!focusGuard.isAudioModeCompatible()) {
            _uiState.update { it.copy(lastError = focusGuard.currentModeNote()) }
            return
        }
        focusGuard.requestFocus(exclusive = true)
        val resumeAt = currentPositionMs()
        scope.launch {
            awaitPreviousLoop()
            // 清掉暂停前残留的缓冲，再按记录位置精确重开，防止恢复时先播出旧缓冲
            runCatching { backend.flush() }
            // 暂停期间推流协程被取消，源可能已多读了一个块；恢复前尽量精确 seek 回记录的位置
            if (resumeAt > 0L) runCatching { src.seekToMs(resumeAt) }
            positionBaseMs = resumeAt
            positionBytes = 0L
            runCatching { startPlaybackLoop(src, report) }
                .onFailure { e -> _uiState.update { it.copy(lastError = e.message, isPlaying = false) } }
        }
    }

    /**
     * 定位到指定毫秒（仅对支持 seek 的源生效，例如内置 WAV/DSF/DFF）。
     * 保持当前播放/暂停状态不变。
     */
    suspend fun seekToMs(ms: Long): Boolean {
        val src = activeSource ?: return false
        val backend = activeBackend ?: return false
        val report = backend.currentReport ?: return false
        val target = ms.coerceAtLeast(0L)
        val wasPlaying = _uiState.value.isPlaying
        stopPlaybackLoopOnly()
        awaitPreviousLoop()
        val ok = runCatching { src.seekToMs(target) }.getOrDefault(false)
        if (!ok) {
            // 不支持 seek：从暂停前的位置继续（源已在读取位置，重新累计偏移）
            positionBaseMs = currentPositionMs()
            positionBytes = 0L
            if (wasPlaying) {
                runCatching { startPlaybackLoop(src, report) }
                    .onFailure { _uiState.update { s -> s.copy(lastError = it.message) } }
            }
            return false
        }
        positionBaseMs = target
        positionBytes = 0L
        runCatching { backend.flush() }
        if (wasPlaying) {
            runCatching { startPlaybackLoop(src, report) }
                .onFailure { _uiState.update { s -> s.copy(lastError = it.message, isPlaying = false) } }
        }
        return true
    }

    /**
     * 路线偏好变化 / USB 权限刚授予时：安全重开当前输出流并保持进度与播放状态。
     * 旧实现只调用 reopenForSpec 不停旧推流协程，会继续向已关闭的后端写入。
     */
    private fun reopenCurrentRouteAndRestart() {
        val src = activeSource ?: return
        val wasPlaying = _uiState.value.isPlaying
        val resumeAt = currentPositionMs()
        stopPlaybackLoopOnly()
        scope.launch {
            try {
                awaitPreviousLoop()
                val report = reopenWithPosition(src, resumeAt)
                BitPerfectLogger.i("已按新路线重开输出流（进度 ${resumeAt}ms，继续播放=$wasPlaying）")
                if (wasPlaying) startPlaybackLoop(src, report)
            } catch (t: Throwable) {
                BitPerfectLogger.e("按新路线重开输出流失败：${t.message}", t)
                releaseExclusiveSession(reason = "重开输出流失败：${t.message}", keepEnabledFlag = true)
                _uiState.update { it.copy(lastError = t.message ?: "重开输出流失败") }
            }
        }
    }

    private suspend fun reopenWithPosition(
        src: AudioSampleSource,
        positionMs: Long,
        excludeDirectUsb: Boolean = false
    ): OutputSessionReport {
        if (positionMs > 0L) runCatching { src.seekToMs(positionMs) }
        positionBaseMs = positionMs
        positionBytes = 0L
        return reopenForSpec(src.spec, excludeDirectUsb)
    }

    /** 调节 DAC 硬件音量（单位 dB）。返回 true 表示硬件音量生效（保持位完美）。 */
    fun setVolumeDb(db: Float): Boolean {
        val backend = activeBackend ?: return false
        val report = backend.currentReport ?: return false
        if (report.volumeMode == VolumeMode.DAC_HARDWARE && report.hardwareVolumeInfo.supported) {
            val ok = backend.setHardwareVolumeDb(db)
            if (ok) {
                val hw = report.hardwareVolumeInfo
                val frac = if (hw.maxDb > hw.minDb) ((db - hw.minDb) / (hw.maxDb - hw.minDb)).coerceIn(0f, 1f) else 1f
                preferences.userVolumeFraction = frac
                usbMonitor.currentDac.value?.let {
                    preferences.saveDacVolumeDb(it.vidPidHex, db)
                }
                _uiState.update { it.copy(volumeDb = db) }
            }
            return ok
        }
        return false
    }

    /** 仅当回退软件音量模式时使用（0.0..1.0）。bit-perfect 模式下强行忽略！ */
    fun setSoftwareVolumeGain(gain: Float) {
        val report = _uiState.value.activeReport
        if (report != null && report.volumeMode != VolumeMode.SOFTWARE_FALLBACK) {
            BitPerfectLogger.w("当前为位完美/硬件音量模式，已忽略软件增益设置（防止破坏 bit-perfect）")
            return
        }
        val clamped = gain.coerceIn(0f, 1f)
        preferences.userVolumeFraction = clamped
        _uiState.update { it.copy(softwareVolumeGain = clamped) }
    }

    /** 统一用户音量入口（0..1）：用户自己逐步调节，立即取消自动渐入并按当前策略映射。 */
    fun setUserVolume(fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        preferences.userVolumeFraction = f
        stopVolumeRamp()
        val backend = activeBackend ?: return
        val report = backend.currentReport ?: return
        applyVolumeFraction(backend, report, f)
        _uiState.update {
            it.copy(
                safeVolumeNote = if (f > SafeVolumePolicy.AUTO_TARGET_CAP_FRACTION)
                    "已手动超过安全上限，请继续逐步微调并留意耳机音量"
                else "安全音量：${(f * 100).toInt()}%（手动设定，不会自动增大）"
            )
        }
    }

    /** 把指定音量（0..1）应用到当前后端：硬件 dB 走安全映射，软件回退走感知曲线。 */
    private fun applyVolumeFraction(
        backend: ExclusiveAudioBackend,
        report: OutputSessionReport,
        fraction: Float
    ) {
        when (report.volumeMode) {
            VolumeMode.DAC_HARDWARE -> {
                val hw = report.hardwareVolumeInfo
                if (hw.supported && hw.maxDb > hw.minDb) {
                    val db = SafeVolumePolicy.dbForFraction(fraction, hw.minDb, hw.maxDb)
                    // 后端可能已被降级流程替换，避免向已关闭的 native 句柄写控制传输
                    if (activeBackend === backend) backend.setHardwareVolumeDb(db)
                    _uiState.update { it.copy(volumeDb = db) }
                }
            }
            VolumeMode.SOFTWARE_FALLBACK -> {
                _uiState.update { it.copy(softwareVolumeGain = SafeVolumePolicy.gainForFraction(fraction)) }
            }
            VolumeMode.SYSTEM_DEVICE_VOLUME -> Unit
        }
    }

    /**
     * 开流/切歌时启动安全渐入：首样本前先落在低阈值，2.5 秒内缓慢升到自动目标。
     * 自动目标有上限，绝不把持久化音量或 DAC 原始值直接推到满幅（防戴耳机爆音伤耳）。
     */
    private fun startSafeVolumeRamp(backend: ExclusiveAudioBackend, report: OutputSessionReport) {
        stopVolumeRamp()
        val target = SafeVolumePolicy.autoTargetFraction(preferences.userVolumeFraction)
        applyVolumeFraction(backend, report, SafeVolumePolicy.STARTUP_FRACTION)
        _uiState.update {
            it.copy(
                volumeRamping = true,
                safeVolumeNote = "安全音量：从 ${(SafeVolumePolicy.STARTUP_FRACTION * 100).toInt()}% 缓慢渐入到 " +
                    "${(target * 100).toInt()}%（自动上限 ${(SafeVolumePolicy.AUTO_TARGET_CAP_FRACTION * 100).toInt()}%，可手动慢慢调）"
            )
        }
        volumeRampJob = scope.launch {
            var elapsed = 0L
            while (isActive && elapsed < SafeVolumePolicy.RAMP_DURATION_MS) {
                delay(SafeVolumePolicy.RAMP_STEP_MS)
                elapsed += SafeVolumePolicy.RAMP_STEP_MS
                if (activeBackend !== backend) return@launch
                applyVolumeFraction(backend, report, SafeVolumePolicy.rampFraction(elapsed, target))
            }
            _uiState.update {
                it.copy(
                    volumeRamping = false,
                    safeVolumeNote = "安全音量已稳定在 ${(target * 100).toInt()}%，需要更响请自己逐步调大"
                )
            }
        }
    }

    private fun stopVolumeRamp() {
        volumeRampJob?.cancel()
        volumeRampJob = null
        _uiState.update { it.copy(volumeRamping = false) }
    }

    /** 完整释放独占、停止推流、关闭音频源、归还 USB 设备与音频焦点（幂等）。 */
    suspend fun releaseExclusiveSession(reason: String, keepEnabledFlag: Boolean = true) {
        stopPlaybackLoopOnly()
        awaitPreviousLoop()
        backendMutex.withLock {
            val b = activeBackend
            activeBackend = null
            if (b != null) {
                runCatching { b.flush() }
                runCatching { b.close() }
            }
        }
        activeSource?.let { runCatching { it.close() } }
        activeSource = null
        focusGuard.abandonFocus()
        pausedByFocus = false
        positionBaseMs = 0L
        positionBytes = 0L
        bytesPerSecond = 0L

        _uiState.update {
            it.copy(
                enabled = if (keepEnabledFlag) it.enabled else false,
                isPlaying = false,
                activeReport = null,
                softwareVolumeGain = SafeVolumePolicy.gainForFraction(SafeVolumePolicy.STARTUP_FRACTION),
                volumeRamping = false,
                safeVolumeNote = "独占已释放，下次开流仍从安全阈值缓慢渐入"
            )
        }
        BitPerfectLogger.i("独占会话已完整释放：$reason")
    }

    /** 退出 App / 销毁 Service 时调用。 */
    fun shutdown() {
        stopVerdictMonitor()
        stopOutputWatchdog()
        stopVolumeRamp()
        usbMonitor.stop()
        focusGuard.stopMonitoring()
        val b = activeBackend
        activeBackend = null
        playbackJob?.cancel()
        playbackJob = null
        if (b != null) {
            runCatching { b.flush() }
            runCatching { b.close() }
        }
        activeSource?.let { runCatching { it.close() } }
        activeSource = null
        runCatching { audioExecutor.shutdownNow() }
        BitPerfectLogger.i("UsbExclusiveAudioEngine 已完全关闭并归还资源")
    }

    private fun DirectOutputKind.toRouteTier(): RouteTier? = when (this) {
        DirectOutputKind.DIRECT_USB -> RouteTier.USB_DIRECT
        DirectOutputKind.ANDROID_BIT_PERFECT -> RouteTier.API34_BIT_PERFECT
        DirectOutputKind.AAUDIO_EXCLUSIVE -> RouteTier.AAUDIO_EXCLUSIVE
        DirectOutputKind.ANDROID_STANDARD -> RouteTier.AUDIOTRACK_HIRES
    }

    /** 仅 USB Direct 由 App 自身驱动总线，可周期性给出 Verified / 主因判决。 */
    private fun startVerdictMonitor() {
        verdictJob?.cancel()
        lastVerdictVerified = false
        verdictJob = scope.launch {
            while (isActive) {
                refreshVerdict()
                delay(400L)
            }
        }
    }

    private fun stopVerdictMonitor() {
        verdictJob?.cancel()
        verdictJob = null
    }

    /**
     * 重点修复「开启 USB 独占后耳机直接没有声音」：
     * 真·全局独占会从内核 snd-usb-audio 夺走 USB 接口，一旦 native 等时 URB 未能提交或
     * 总线上没有任何真实音频载荷，系统驱动已解绑、App 又没送出数据，耳机就彻底静音。
     * 这里周期性审计总线载荷，发现「夺走接口却不出声」立即归还并降级到系统 USB 输出路线。
     */
    private fun startOutputWatchdog() {
        stopOutputWatchdog()
        val backend = activeBackend ?: return
        if (backend.tier != RouteTier.USB_DIRECT) return
        val startedAt = System.currentTimeMillis()
        outputWatchdogJob = scope.launch {
            while (isActive) {
                delay(SafeVolumePolicy.WATCHDOG_POLL_MS)
                if (activeBackend !== backend) return@launch
                val raw = backend.verdictAudit()
                val running = raw?.getOrElse(0) { 0 } != 0
                val payload = (raw?.getOrElse(10) { 0 } ?: 0).toLong() and 0xFFFFFFFFL
                val errors = (raw?.getOrElse(9) { 0 } ?: 0).toLong() and 0xFFFFFFFFL
                val elapsed = System.currentTimeMillis() - startedAt
                if (SafeVolumePolicy.shouldFallbackFromSilentDirect(elapsed, running, payload, errors)) {
                    BitPerfectLogger.w(
                        "真·全局独占未出声（载荷=${payload}B 传输错误=$errors 历时=${elapsed}ms），自动归还 USB 接口并降级"
                    )
                    // 交给独立协程执行，避免在本看守协程内取消自己
                    scope.launch {
                        fallbackFromSilentDirect(
                            "真·全局硬件独占夺取 USB 接口后未产生音频载荷（耳机无声），已自动降级到系统 USB 输出"
                        )
                    }
                    return@launch
                }
            }
        }
    }

    private fun stopOutputWatchdog() {
        outputWatchdogJob?.cancel()
        outputWatchdogJob = null
    }

    /** 归还真独占接口，排除 USB Direct 重新开流，保持进度继续播放；全失败则干净释放让宿主回退系统播放。 */
    private suspend fun fallbackFromSilentDirect(reason: String) {
        if (directUsbBlockedForSession) return
        directUsbBlockedForSession = true
        val src = activeSource ?: return
        val wasPlaying = _uiState.value.isPlaying
        val resumeAt = currentPositionMs()
        stopPlaybackLoopOnly()
        awaitPreviousLoop()
        backendMutex.withLock {
            val b = activeBackend
            activeBackend = null
            if (b != null) {
                runCatching { b.flush() }
                runCatching { b.close() } // native 归还 snd-usb-audio，耳机重新可用
            }
        }
        _uiState.update {
            it.copy(
                routeDecisionNote = "已自动降级：真独占不出声 → 官方 BIT_PERFECT / AAudio / AudioTrack（USB 接口已归还系统）",
                safeVolumeNote = "安全音量：降级后仍从低阈值缓慢渐入，不会突然最大声",
                lastError = reason
            )
        }
        try {
            val report = reopenWithPosition(src, resumeAt, excludeDirectUsb = true)
            BitPerfectLogger.i("无声降级成功：${report.routeTier.displayName}，进度 ${resumeAt}ms，继续播放=$wasPlaying")
            if (wasPlaying) startPlaybackLoop(src, report)
        } catch (t: Throwable) {
            BitPerfectLogger.e("无声降级后所有路线均失败：${t.message}", t)
            // 彻底释放并清空状态，宿主 ticker 会回退普通播放器，耳机走系统默认输出
            releaseExclusiveSession(reason = "真独占无声且降级失败：${t.message}", keepEnabledFlag = true)
        }
    }

    /**
     * USBDAC 红线「Bit-perfect, or the reason」：合并 native 总线审计、格式匹配、软件增益，
     * 得到实时判决并写回会话报告，让设置面板的 BIT_PERFECT 与原因随真实链路变化。
     */
    fun refreshVerdict() {
        val backend = activeBackend ?: return
        val raw = backend.verdictAudit() ?: return
        val report = backend.currentReport ?: return
        val gainActive = softwareGainApplied || resampledActive ||
            (report.volumeMode == VolumeMode.SOFTWARE_FALLBACK && _uiState.value.softwareVolumeGain < 0.9999f)
        val formatMatched = report.isSampleRateMatched && report.isBitDepthMatched && !resampledActive
        val verdict = BitPerfectVerdict.fromNative(raw, formatMatched, gainActive)
        val detail = if (verdict.verified) {
            verdict.reason
        } else {
            "${verdict.blocker?.wireName ?: "unknown"}：${verdict.reason}"
        }
        backend.applyVerdict(verdict.verified, verdict.blocker?.wireName, detail, verdict.counters)
        // 以 UI 现有报告为底合并判决，保留 downgradeReason / Unverifiable 等说明不丢
        val base = _uiState.value.activeReport ?: report
        val merged = base.copy(
            isBitPerfect = verdict.verified,
            bitPerfectBlocker = verdict.blocker?.wireName,
            bitPerfectDetail = detail,
            verdictCounters = verdict.counters
        )
        if (merged != base) {
            _uiState.update { it.copy(activeReport = merged) }
        }
        if (verdict.verified != lastVerdictVerified) {
            lastVerdictVerified = verdict.verified
            if (verdict.verified) {
                BitPerfectLogger.i("USBDAC Verified：DAC 时钟已校验、格式一致、无丢帧、载荷审计通过（${verdict.counters}）")
            } else {
                BitPerfectLogger.w("USBDAC 未验证：${verdict.blocker?.wireName} - ${verdict.reason}（${verdict.counters}）")
            }
        }
    }

    /**
     * 核心：按分层路线 + probe-request-verify 打开输出流。
     * 每一层失败原因都会完整记录并传递给下一层报告，绝不静默伪装成功！
     */
    private suspend fun reopenForSpec(
        spec: AudioSpec,
        excludeDirectUsb: Boolean = false
    ): OutputSessionReport = backendMutex.withLock {
        val old = activeBackend
        activeBackend = null
        if (old != null) {
            runCatching { old.flush() }
            runCatching { old.close() }
        }

        val dac = usbMonitor.refresh()
            ?: throw ExclusiveAudioException(
                ExclusiveErrorCode.NO_USB_DAC_CONNECTED,
                "未检测到已连接的 USB DAC"
            )

        val usbDevice = usbMonitor.findUsbDevice(dac.deviceName)
        val audioDeviceInfo: AudioDeviceInfo? = usbMonitor.findUsbOutputAudioDeviceInfo()
        val pref = preferences.routePreference
        val dsdPref = preferences.dsdModePreference
        // 将用户的 Native/DoP 选择真正传递到 USB Direct 与输出规格
        val effectiveSpec = if (spec.isDsd) {
            spec.copy(
                preferredDsdMode = if (dsdPref == DsdModePreference.DOP) DsdMode.DOP else DsdMode.NATIVE_DSD
            )
        } else spec
        val downgradeNotes = mutableListOf<String>()

        // 构建有序候选路线：按 USBDAC OutputSelector / OutputPolicy 决策模型。
        // 修复「开启后没真正独占生效、音质没有变化」的根因：此前 AUTO 稳定优先把 USB Direct
        // 排除在首选之外，实际落到仍在 AudioFlinger 链路内的 AAudio/AudioTrack，DAC 时钟、码率、
        // 硬件音量都不随歌曲变化。现在只要有 DAC 且已授权，USB Direct 就是第一候选；
        // 失败时按 USBDAC 的 Rejection 顺序安全降级并记录每一条被跳过路线的原因，绝不静默伪装。
        val decision = OutputRouteSelector.select(
            SelectorInput(
                exclusiveEnabled = preferences.isExclusiveEnabled,
                preference = pref.name,
                sdkInt = Build.VERSION.SDK_INT,
                hasUsbDac = true, // 上面 refresh() 已确保 DAC 存在
                usbDeviceResolvable = usbDevice != null,
                hasUsbPermission = usbDevice?.let { usbMonitor.hasPermission(it) } ?: false,
                hasUsbAudioDeviceInfo = audioDeviceInfo != null,
                hasHardwareVolume = null, // 硬件音量能力由 native 描述符探测决定
                requireHardwareVolume = true,
                isDsd = effectiveSpec.isDsd,
                dsdModePreference = dsdPref.name,
                allowDirectUsb = !excludeDirectUsb && !directUsbBlockedForSession
            )
        )
        val candidates = decision.ordered.mapNotNull { it.toRouteTier() }.toMutableList()
        if (excludeDirectUsb || directUsbBlockedForSession) {
            // 已确认真独占不出声：本会话不再夺取接口，内核 snd-usb-audio 持续绑定
            candidates.remove(RouteTier.USB_DIRECT)
            downgradeNotes += "本次会话跳过 USB Direct：真独占未产生音频载荷，保持系统 USB 输出（耳机可用）"
        }
        downgradeNotes += decision.rejections.take(4).map { "[${it.kind.name}/${it.reason.name}] ${it.why}" }
        if (decision.needsUsbPermission && !excludeDirectUsb && !directUsbBlockedForSession) {
            onUsbPermissionNeeded?.invoke(dac)
            _uiState.update { it.copy(needsUsbPermission = true) }
        }
        _uiState.update {
            it.copy(
                routeDecisionNote = decision.reason +
                    (if (decision.rejections.isEmpty()) "" else "｜被跳过：" + OutputRouteSelector.formatRejections(decision))
            )
        }
        BitPerfectLogger.i(
            "USB 独占路线决策（USBDAC 模型）：${decision.reason} | 候选=${candidates.map { it.name }} | 保证=${decision.guarantee.name}"
        )

        var lastError: Throwable? = null
        for (tier in candidates) {
            try {
                val backend: ExclusiveAudioBackend = when (tier) {
                    RouteTier.USB_DIRECT -> {
                        if (usbDevice == null) {
                            downgradeNotes += "USB Direct 跳过：未找到 UsbDevice"
                            continue
                        }
                        if (!usbMonitor.hasPermission(usbDevice)) {
                            downgradeNotes += "USB Direct 跳过：尚未获得 USB 权限"
                            onUsbPermissionNeeded?.invoke(dac)
                            _uiState.update { it.copy(needsUsbPermission = true) }
                            continue
                        }
                        UsbDirectBackend(
                            usbMonitor = usbMonitor,
                            targetDevice = usbDevice,
                            preferNativeDsd = dsdPref != DsdModePreference.DOP,
                            allowSoftwareVolumeFallback = preferences.allowSoftwareVolumeFallback
                        )
                    }

                    RouteTier.API34_BIT_PERFECT -> {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || audioDeviceInfo == null) {
                            downgradeNotes += "API 34+ 官方 BIT_PERFECT 跳过：系统版本 < 14 或未找到 AudioDeviceInfo"
                            continue
                        }
                        Api34BitPerfectBackend(appContext, audioDeviceInfo)
                    }

                    RouteTier.AAUDIO_EXCLUSIVE -> {
                        if (audioDeviceInfo == null) {
                            downgradeNotes += "AAudio 跳过：未找到 USB 输出 AudioDeviceInfo（不会落到扬声器冒充成功）"
                            continue
                        }
                        AAudioExclusiveBackend(
                            usbDeviceInfo = audioDeviceInfo,
                            downgradeReason = downgradeNotes.joinToString("；").ifBlank { null }
                        )
                    }

                    RouteTier.AUDIOTRACK_HIRES -> {
                        if (audioDeviceInfo == null) {
                            downgradeNotes += "AudioTrack 跳过：未找到 USB 输出 AudioDeviceInfo"
                            continue
                        }
                        AudioTrackHiResBackend(
                            targetDevice = audioDeviceInfo,
                            overrideTier = RouteTier.AUDIOTRACK_HIRES,
                            bitPerfectConfirmed = false,
                            downgradeReason = downgradeNotes.joinToString("；").ifBlank { null }
                        )
                    }

                    RouteTier.SYSTEM_DEFAULT -> continue
                }

                backend.onDisconnected = { reason ->
                    BitPerfectLogger.w("后端报告断开/被抢占：$reason")
                    scope.launch {
                        releaseExclusiveSession(reason = reason, keepEnabledFlag = true)
                        _uiState.update { it.copy(lastError = reason) }
                    }
                }

                val report = backend.open(effectiveSpec)
                var finalReport = if (report.downgradeReason.isNullOrBlank() && downgradeNotes.isNotEmpty()) {
                    report.copy(downgradeReason = downgradeNotes.joinToString("；"))
                } else {
                    report
                }

                // DSD 模式偏好（对标海贝：可手动 Native / DoP），不满足则明确失败降级并释放后端，绝不冒充
                if (effectiveSpec.isDsd) {
                    val mismatch = when (dsdPref) {
                        DsdModePreference.NATIVE -> finalReport.dsdMode != DsdMode.NATIVE_DSD
                        DsdModePreference.DOP -> finalReport.dsdMode != DsdMode.DOP
                        DsdModePreference.AUTO -> false
                    }
                    if (mismatch) {
                        runCatching { backend.close() }
                        val want = if (dsdPref == DsdModePreference.NATIVE) "Native DSD" else "DoP"
                        throw ExclusiveAudioException(
                            ExclusiveErrorCode.UNSUPPORTED_DSD_MODE,
                            "已选择 $want，但当前 DAC/路线（${tier.displayName}）不支持（实际：${finalReport.dsdMode}）"
                        )
                    }
                }

                // 手动采样率兼容模式：明确标注非位完美
                if (resampledActive) {
                    finalReport = finalReport.copy(
                        isBitPerfect = false,
                        warnings = finalReport.warnings + "手动采样率兼容模式：已重采样到 ${spec.sampleRate}Hz，非位完美"
                    )
                }

                // USBDAC BitPerfectState.Unverifiable：平台管理的路线是否位完美由 Android 决定，
                // App 无法看到总线载荷，如实标注而不是伪装成 Verified。
                if (finalReport.routeTier != RouteTier.USB_DIRECT && finalReport.bitPerfectDetail == null) {
                    finalReport = finalReport.copy(
                        bitPerfectBlocker = "unverifiable",
                        bitPerfectDetail = "平台路线：App 无法验证 USB 总线载荷（USBDAC Unverifiable）"
                    )
                }

                // 必须先绑定 activeBackend 再启动安全音量渐入：
                // applyVolumeFraction 会校验 activeBackend === backend，此前顺序相反导致起播首帧跳过 -40dB 衰减！
                activeBackend = backend
                startSafeVolumeRamp(backend, finalReport)
                _uiState.update {
                    it.copy(
                        activeReport = finalReport,
                        lastError = null,
                        needsUsbPermission = (finalReport.routeTier != RouteTier.USB_DIRECT) &&
                            usbDevice != null && !usbMonitor.hasPermission(usbDevice)
                    )
                }
                return@withLock finalReport
            } catch (t: Throwable) {
                lastError = t
                val msg = "${tier.displayName} 失败: ${t.message}"
                downgradeNotes += msg
                BitPerfectLogger.w(msg)
            }
        }

        throw ExclusiveAudioException(
            ExclusiveErrorCode.STREAM_OPEN_FAILED,
            "所有输出路线均打开失败：${downgradeNotes.joinToString("；")}",
            lastError
        )
    }

    private fun startPlaybackLoop(source: AudioSampleSource, report: OutputSessionReport) {
        val backend = activeBackend ?: return
        val spec = source.spec
        // 安全红线：DSD 必须走 Native DSD 或 DoP；任何“DSD 模式=NONE”的路线都拒绝开播，
        // 绝不把 1-bit DSD 原始字节当 PCM 送进 DAC/扬声器（会变成满幅白噪）。
        if (spec.isDsd && report.dsdMode != DsdMode.NATIVE_DSD && report.dsdMode != DsdMode.DOP) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.UNSUPPORTED_DSD_MODE,
                "当前输出路线（${report.routeTier.displayName}）未提供 DSD 位完美通道，已拒绝播放以避免爆噪"
            )
        }
        backend.start()
        // 只有真·全局硬件独占（USB Direct）由 App 自己驱动总线，才能按 USBDAC 模型实时判决位完美
        if (report.routeTier == RouteTier.USB_DIRECT) {
            startVerdictMonitor()
            startOutputWatchdog() // 夺取接口却不出声时自动归还并降级，避免耳机无声
        } else {
            stopVerdictMonitor()
            stopOutputWatchdog()
        }
        _uiState.update { it.copy(isPlaying = true) }

        val isDoPOverTrack = spec.isDsd &&
            report.dsdMode == DsdMode.DOP &&
            report.routeTier != RouteTier.USB_DIRECT
        val dopPacker = if (isDoPOverTrack) DopPacker(spec.channelCount, spec.dsdLsbFirst) else null

        val readBufSize = when {
            spec.isDsd -> 4096 * spec.channelCount // 确保为 channels*2 整数倍
            spec.sampleRate >= 352_800 -> 65536
            spec.sampleRate >= 176_400 -> 32768
            else -> 16384
        }
        val readBuf = ByteArray(readBufSize)
        val dopOutBuf = if (isDoPOverTrack) {
            val bytesPerSample = if (report.actualBitDepth == 24) 3 else 4
            ByteArray((readBufSize / 2) * bytesPerSample)
        } else {
            ByteArray(0)
        }

        playbackJob = scope.launch(audioDispatcher) {
            // 提升推流线程优先级，熄屏/后台不被降频调度，避免 USB 等时传输欠载卡顿
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            try {
                while (isActive) {
                    val read = source.read(readBuf, 0, readBuf.size)
                    if (read <= 0) {
                        BitPerfectLogger.i("曲目播放完成: ${source.displayTitle}")
                        _uiState.update { it.copy(isPlaying = false) }
                        onTrackCompleted?.invoke()
                        break
                    }

                    val outBytes: ByteArray
                    val outLen: Int
                    if (dopPacker != null) {
                        // DoP over API 34+ BIT_PERFECT（绝不施加软件音量！）
                        outLen = if (report.actualBitDepth == 24) {
                            dopPacker.packToPcm24Packed(readBuf, 0, read, dopOutBuf, 0)
                        } else {
                            dopPacker.packToPcm32(readBuf, 0, read, dopOutBuf, 0)
                        }
                        outBytes = dopOutBuf
                    } else {
                        // 原生位完美通路：不经过任何 SRC / EQ / 淡入淡出！
                        // 仅当设备明确无硬件音量且处于 SOFTWARE_FALLBACK 的 PCM 模式时才应用软件增益
                        val swGain = _uiState.value.softwareVolumeGain
                        if (!spec.isDsd &&
                            report.volumeMode == VolumeMode.SOFTWARE_FALLBACK &&
                            swGain < 0.9999f
                        ) {
                            softwareGainApplied = true // USBDAC: SOFTWARE_GAIN 使样本改变，不再标 Verified
                            applySoftwareGainInPlace(readBuf, read, spec, swGain)
                        }
                        outBytes = readBuf
                        outLen = read
                    }

                    var off = 0
                    while (off < outLen && isActive) {
                        val written = backend.write(outBytes, off, outLen - off)
                        if (written < 0) {
                            BitPerfectLogger.w("音频写入返回负值 ($written)，终止推流循环")
                            return@launch
                        }
                        if (written == 0) {
                            // 非阻塞写暂时满缓冲：让出 1ms，避免忙等烧 CPU / 发热
                            runCatching { Thread.sleep(1L) }
                        } else {
                            off += written
                        }
                    }
                    if (off >= outLen) {
                        positionBytes += read.toLong()
                    }
                }
            } catch (_: CancellationException) {
                // 正常取消
            } catch (t: Throwable) {
                BitPerfectLogger.e("音频推流线程异常: ${t.message}", t)
                _uiState.update { it.copy(lastError = "播放异常：${t.message}", isPlaying = false) }
            }
        }
    }

    private fun stopPlaybackLoopOnly() {
        stopVerdictMonitor()
        stopOutputWatchdog()
        stopVolumeRamp()
        val job = playbackJob
        playbackJob = null
        lastPlaybackJob = job
        job?.cancel()
    }

    /** 等待上一次推流协程真正退出（最多 260ms，覆盖 native 阻塞写 200ms 上限），避免旧写线程与新会话交叠。 */
    private suspend fun awaitPreviousLoop() {
        val old = lastPlaybackJob ?: return
        withTimeoutOrNull(260L) { old.join() }
        if (lastPlaybackJob === old) lastPlaybackJob = null
    }

    /**
     * 仅在无硬件音量且用户允许回退软件音量时调用（UI 会同步警示“当前非完全位完美”）。
     */
    private fun applySoftwareGainInPlace(buf: ByteArray, len: Int, spec: AudioSpec, gain: Float) {
        when (spec.sampleType) {
            SampleType.PCM_FLOAT -> {
                val bb = ByteBuffer.wrap(buf, 0, len).order(ByteOrder.LITTLE_ENDIAN)
                val count = len / 4
                for (i in 0 until count) {
                    val v = bb.getFloat(i * 4) * gain
                    bb.putFloat(i * 4, v)
                }
            }

            SampleType.PCM_INT -> when (spec.bitDepth) {
                16 -> {
                    var i = 0
                    while (i + 1 < len) {
                        val s = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort()
                        val scaled = (s * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        buf[i] = (scaled and 0xFF).toByte()
                        buf[i + 1] = ((scaled shr 8) and 0xFF).toByte()
                        i += 2
                    }
                }

                24 -> {
                    var i = 0
                    while (i + 2 < len) {
                        var s = (buf[i].toInt() and 0xFF) or
                            ((buf[i + 1].toInt() and 0xFF) shl 8) or
                            (buf[i + 2].toInt() shl 16)
                        if ((s and 0x800000) != 0) s = s or -0x1000000
                        val scaled = (s * gain).toInt().coerceIn(-8388608, 8388607)
                        buf[i] = (scaled and 0xFF).toByte()
                        buf[i + 1] = ((scaled shr 8) and 0xFF).toByte()
                        buf[i + 2] = ((scaled shr 16) and 0xFF).toByte()
                        i += 3
                    }
                }

                32 -> {
                    val bb = ByteBuffer.wrap(buf, 0, len).order(ByteOrder.LITTLE_ENDIAN)
                    val count = len / 4
                    for (i in 0 until count) {
                        val s = bb.getInt(i * 4)
                        val scaled = (s.toDouble() * gain).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        bb.putInt(i * 4, scaled.toInt())
                    }
                }
            }

            SampleType.DSD -> Unit // 严禁对 DSD 施加软件增益
        }
    }
}
