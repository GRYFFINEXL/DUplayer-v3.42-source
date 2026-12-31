package com.duplayer.app.usb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.musicplayer.usbexclusive.config.UsbExclusivePreferences
import com.musicplayer.usbexclusive.engine.UsbExclusiveAudioEngine
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.RoutePreference
import com.musicplayer.usbexclusive.model.UsbExclusiveUiState
import com.musicplayer.usbexclusive.service.UsbExclusivePlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 宿主 App 与 USB 独占前台服务/引擎之间的桥接控制器。
 *
 * - 服务仅在用户开启 USB 独占或开启状态下进入播放/设置时启动（前台服务，通知栏常驻显示真实输出链路）。
 * - 关闭开关或退出 App 时完整释放独占、归还 USB DAC 并停止服务。
 */
class UsbExclusiveController(private val appContext: Context) {

    private val prefs = UsbExclusivePreferences(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(
        UsbExclusiveUiState(
            enabled = prefs.isExclusiveEnabled,
            routePreference = prefs.routePreference,
            dsdModePreference = prefs.dsdModePreference,
            sampleRateOverride = prefs.sampleRateOverride
        )
    )
    val uiState: StateFlow<UsbExclusiveUiState> = _uiState.asStateFlow()

    /** 独占曲目自然播放完成时回调（由 VlcEngine 转发到原有 onEndReached 逻辑）。 */
    var onTrackCompleted: (() -> Unit)? = null

    /** DSD 模式 / 输出采样率变更时回调宿主重开当前曲目，使设置立即生效。 */
    var onOutputSettingsChanged: (() -> Unit)? = null

    /** USB DAC 热插入 / 权限授予 / 系统输出就绪后回调宿主重开当前曲目，自动恢复独占。 */
    var onExclusiveRouteReady: (() -> Unit)? = null

    @Volatile
    private var engine: UsbExclusiveAudioEngine? = null

    @Volatile
    private var bound = false

    @Volatile
    private var binding = false

    private var uiCollectJob: Job? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binding = false
            val binder = service as? UsbExclusivePlaybackService.LocalBinder ?: return
            val eng = binder.engine
            engine = eng
            bound = true
            eng.onTrackCompleted = { onTrackCompleted?.invoke() }
            eng.onExclusiveRouteReady = { onExclusiveRouteReady?.invoke() }
            scope.launch {
                uiCollectJob?.cancel()
                uiCollectJob = launch {
                    eng.uiState.collect { st -> _uiState.value = st }
                }
                if (prefs.isExclusiveEnabled) {
                    eng.setExclusiveEnabled(true)
                    // 仅「优先真独占 / 指定真独占」需要 USB 授权；稳定优先模式不夺取接口，
                    // 不弹权限框、也不会因授权缺失导致耳机无声。
                    val needsDirect = prefs.routePreference == RoutePreference.AUTO ||
                        prefs.routePreference == RoutePreference.USB_DIRECT
                    val pendingDac = eng.uiState.value.connectedDac
                    if (needsDirect && pendingDac != null && !pendingDac.hasUsbPermission) {
                        eng.requestUsbPermission()
                    }
                }
            }
            BitPerfectLogger.i("宿主已绑定 USB 独占前台服务")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            BitPerfectLogger.w("USB 独占前台服务连接意外断开")
            bound = false
            binding = false
            engine = null
            _uiState.update { it.copy(isPlaying = false, activeReport = null, lastError = "USB 独占服务已断开") }
        }
    }

    fun isEnabledPref(): Boolean = prefs.isExclusiveEnabled

    fun engineOrNull(): UsbExclusiveAudioEngine? = engine

    // start and bind foreground service (idempotent)
    fun startServiceSafely() {
        if (bound || binding) return
        binding = true
        val ctx = appContext
        val appCtx = ctx.applicationContext
        runCatching {
            UsbExclusivePlaybackService.start(appCtx)
            val ok = appCtx.bindService(
                Intent(appCtx, UsbExclusivePlaybackService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (!ok) {
                binding = false
                BitPerfectLogger.e("bindService 失败，无法绑定 USB 独占服务")
            }
        }.onFailure {
            binding = false
            BitPerfectLogger.e("启动 USB 独占前台服务失败：${it.message}", it)
        }
    }

    suspend fun awaitEngine(timeoutMs: Long = 4000L): UsbExclusiveAudioEngine? {
        engine?.let { return it }
        startServiceSafely()
        return withTimeoutOrNull(timeoutMs) {
            while (engine == null) delay(25)
            engine
        }
    }

    /** 开关切换：开启即启动前台服务；关闭立即释放独占并停止服务。 */
    fun setEnabled(enabled: Boolean) {
        prefs.isExclusiveEnabled = enabled
        _uiState.update { it.copy(enabled = enabled, lastError = null) }
        if (enabled) {
            startServiceSafely()
            scope.launch {
                val eng = awaitEngine(4000L)
                if (eng == null) {
                    _uiState.update { it.copy(lastError = "USB 独占服务启动失败") }
                } else {
                    eng.setExclusiveEnabled(true)
                    // 只有会夺取接口的路线才需要授权；稳定优先模式保持内核驱动绑定，耳机直接可听
                    if (prefs.routePreference == RoutePreference.AUTO ||
                        prefs.routePreference == RoutePreference.USB_DIRECT
                    ) {
                        eng.requestUsbPermission()
                    }
                }
            }
        } else {
            val eng = engine
            _uiState.update { it.copy(enabled = false, isPlaying = false, activeReport = null) }
            scope.launch {
                if (eng != null) {
                    eng.setExclusiveEnabled(false)
                    withTimeoutOrNull(1500L) {
                        while (eng.uiState.value.activeReport != null || eng.uiState.value.isPlaying) delay(25)
                    }
                }
                stopServiceAndUnbind()
            }
        }
    }

    fun setRoutePreference(preference: RoutePreference) {
        prefs.routePreference = preference
        _uiState.update { it.copy(routePreference = preference, lastError = null) }
        scope.launch {
            (engine ?: awaitEngine(2500L))?.setRoutePreference(preference)
        }
    }

    fun requestUsbPermission() {
        scope.launch {
            (engine ?: awaitEngine(2500L))?.requestUsbPermission()
        }
    }

    fun setVolumeDb(db: Float) {
        engine?.setVolumeDb(db)
    }

    fun setSoftwareVolumeGain(gain: Float) {
        engine?.setSoftwareVolumeGain(gain)
    }

    /** 统一用户音量（0..1），跨切歌持久化。 */
    fun setUserVolume(fraction: Float) {
        engine?.setUserVolume(fraction)
    }

    fun userVolumeFraction(): Float = prefs.userVolumeFraction

    fun dsdModePreference(): com.musicplayer.usbexclusive.config.DsdModePreference = prefs.dsdModePreference

    fun setDsdModePreference(mode: com.musicplayer.usbexclusive.config.DsdModePreference) {
        prefs.dsdModePreference = mode
        // 立即更新可观察状态：设置页由 uiState 驱动，不能只读 SharedPreferences（否则点了不重绘）
        _uiState.update { it.copy(dsdModePreference = mode, lastError = null) }
        scope.launch {
            (engine ?: awaitEngine(2500L))?.setDsdModePreference(mode)
            onOutputSettingsChanged?.invoke()
        }
    }

    fun sampleRateOverride(): Int = prefs.sampleRateOverride

    fun setSampleRateOverride(rate: Int) {
        prefs.sampleRateOverride = rate
        _uiState.update { it.copy(sampleRateOverride = prefs.sampleRateOverride, lastError = null) }
        scope.launch {
            (engine ?: awaitEngine(2500L))?.setSampleRateOverride(rate)
            onOutputSettingsChanged?.invoke()
        }
    }

    /** 暂停/切歌/退出播放时释放当前独占会话，但保留开关设置。 */
    fun releaseSession(reason: String) {
        val eng = engine ?: return
        scope.launch {
            runCatching { eng.releaseExclusiveSession(reason = reason, keepEnabledFlag = true) }
                .onFailure { BitPerfectLogger.e("release failed: " + it.message, it) }
        }
    }

    private fun stopServiceAndUnbind() {
        uiCollectJob?.cancel()
        uiCollectJob = null
        val wasBound = bound
        bound = false
        binding = false
        engine = null
        if (wasBound) runCatching { appContext.unbindService(connection) }
        runCatching { appContext.stopService(Intent(appContext, UsbExclusivePlaybackService::class.java)) }
    }

    /** 退出 App（finish）时调用：异步释放独占、归还 DAC、恢复系统路由并停止服务，不阻塞主线程也不清空用户开关偏好。 */
    fun shutdown() {
        val savedEnabled = prefs.isExclusiveEnabled
        val eng = engine
        val wasBound = bound
        uiCollectJob?.cancel()
        uiCollectJob = null
        bound = false
        binding = false
        engine = null
        scope.cancel()
        _uiState.value = UsbExclusiveUiState(
            enabled = savedEnabled,
            routePreference = prefs.routePreference,
            dsdModePreference = prefs.dsdModePreference,
            sampleRateOverride = prefs.sampleRateOverride
        )
        if (eng == null) {
            if (wasBound) runCatching { appContext.unbindService(connection) }
            runCatching { appContext.stopService(Intent(appContext, UsbExclusivePlaybackService::class.java)) }
            BitPerfectLogger.i("宿主已退出：USB 独占服务已停止")
            return
        }
        // 在后台线程执行挂起释放，绝不在 Activity.onDestroy() 主线程 runBlocking 造成 ANR
        Thread({
            try {
                runBlocking {
                    withTimeoutOrNull(1200L) {
                        runCatching { eng.releaseExclusiveSession(reason = "退出 App", keepEnabledFlag = true) }
                    }
                }
                runCatching { eng.shutdown() }
            } finally {
                if (wasBound) runCatching { appContext.unbindService(connection) }
                runCatching { appContext.stopService(Intent(appContext, UsbExclusivePlaybackService::class.java)) }
                BitPerfectLogger.i("宿主已退出：USB 独占资源与前台服务已全部释放")
            }
        }, "du-usb-shutdown").start()
    }

    fun clearError() {
        _uiState.update { it.copy(lastError = null) }
    }
}
