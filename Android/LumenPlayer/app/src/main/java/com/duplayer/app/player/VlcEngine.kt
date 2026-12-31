package com.duplayer.app.player

import com.duplayer.app.ui.I18n
import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.SystemClock
import android.view.ViewGroup
import com.duplayer.app.data.AspectMode
import com.duplayer.app.data.MediaFormats
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.PlayerSettings
import com.duplayer.app.data.TrackInfo
import com.duplayer.app.player.turbo.TurboCore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import android.widget.Toast
import com.duplayer.app.usb.UsbAudioSources
import com.duplayer.app.usb.UsbExclusiveController
import com.musicplayer.usbexclusive.model.RouteTier
import com.musicplayer.usbexclusive.model.VolumeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * DuPlayer / LibVLC 3.6 全格式解码引擎。
 *
 * v3.0 关键修复：
 * 1) 字幕：attachViews 第 3 个参数必须为 true 才会创建字幕 Surface，否则 VLC 报
 *    "can't get Subtitles Surface" 且外挂字幕不显示；字幕统一在 Media 打开前 addSlave。
 * 2) 后台 / SAF 往返：Activity 退到后台会销毁 SurfaceView 的 surface，此时 setVideoTrack(-1)
 *    并不能停掉解码器，VLC 会每帧重试创建 vout（"video output creation failed" 洪泛 +
 *    "no frame!"），回前台即黑屏。改为后台用 :no-video 重开同一媒体（音频连续、零视频解码），
 *    回前台再「重绑定 surface + 保留进度重开」恢复画面。
 * 3) 导入字幕：只记录路径，与回前台恢复合并成一次 reopen（防抖），由 openMedia 挂载 slave，
 *    彻底避免播放中调用 native addSlave。
 * 4) 画中画：保存 VLCVideoLayout 引用并让 attach 幂等，PiP 进出不再重建 Surface。
 * 5) 纯音频模式 / 镜像 / 自定义 10 段 EQ 均保留原有实现。
 *
 * v3.5：彻底修复「音频 → 视频」概率性黑屏，视频输出统一走 [startVideoOutput] +
 * [ensureVideoOut] 一套机制（详见这两个函数的注释）。
 */
class VlcEngine(private val context: Context, private var settings: PlayerSettings) {

    data class State(
        val playing: Boolean = false,
        val buffering: Boolean = false,
        val opening: Boolean = false,
        val error: String? = null,
        val decodeMode: String = I18n.l("硬解优先"),
        val length: Long = 0L,
        val time: Long = 0L,
        val audioOnly: Boolean = false,
        val mirror: Boolean = false,
        /** 解码内核代次：切换 Turbo↔libVLC 时 +1，UI 用它重建渲染层（v3.13） */
        val kernelGen: Int = 0
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    var onEndReached: (() -> Unit)? = null


    // ===== v3.38: USB exclusive (Bit-perfect) session =====
    private var usbSession: com.duplayer.app.usb.UsbPlaybackSession? = null
    private var usbControllerRef: com.duplayer.app.usb.UsbExclusiveController? = null
    @Volatile private var usbActive = false
    private var usbDurationMs = 0L
    private var usbLastPosMs = 0L

    fun hasUsbSession(): Boolean = usbSession != null

    fun isUsbActive(): Boolean = usbActive

    fun usbController(): com.duplayer.app.usb.UsbExclusiveController? = usbControllerRef

    fun onUsbExclusiveTurnedOn() {
        val cur = currentItem ?: return
        if (cur.isVideo || usbActive) return
        val playing = _state.value.playing || runCatching { player.isPlaying }.getOrDefault(false)
        if (!playing) return
        val pos = getTime()
        play(cur, if (pos > 3000L) pos else 0L)
    }

    fun attachUsbController(controller: com.duplayer.app.usb.UsbExclusiveController) {
        usbControllerRef = controller
        controller.onTrackCompleted = { mainHandler.post { onEndReached?.invoke() } }
        controller.onOutputSettingsChanged = { mainHandler.post { reapplyUsbOutputSettings() } }
        controller.onExclusiveRouteReady = { mainHandler.post { onExclusiveRouteReady() } }
        usbSession = com.duplayer.app.usb.UsbPlaybackSession(
            context = context,
            controllerProvider = { usbControllerRef },
            onOpening = { item, startMs ->
                cancelRestore()
                cancelSurfaceWait()
                cancelVideoOpenGuard()
                stopWatchdog()
                if (turbo != null) {
                    runCatching { turbo?.release() }
                    turbo = null
                    turboActive = false
                    turboSurfaceGen++
                    turboView = null
                    turboSurfaceView = null
                    turboTextureView = null
                }
                backgroundSuspended = false
                videoDisabled = false
                currentItem = item
                currentStartMs = startMs
                lastKnownPosMs = startMs
                sessionActive = true
                extraSubtitle = null
                runCatching { player.stop() }
                releaseMedia()
                _state.value = State(
                    opening = true, buffering = true,
                    decodeMode = I18n.l("USB 独占", "USB exclusive"),
                    length = if (item.duration > 0) item.duration else _state.value.length,
                    time = startMs, audioOnly = audioOnly, mirror = mirror,
                    kernelGen = _state.value.kernelGen
                )
            },
            onStarted = { report, durationMs, positionMs ->
                usbActive = true
                usbDurationMs = durationMs
                usbLastPosMs = positionMs
                lastKnownPosMs = positionMs
                _state.value = _state.value.copy(
                    playing = true, buffering = false, opening = false, error = null,
                    decodeMode = usbDecodeLabel(report),
                    length = durationMs, time = positionMs
                )
            },
            onProgress = { positionMs, playing ->
                if (usbActive) {
                    usbLastPosMs = positionMs
                    lastKnownPosMs = positionMs
                    val cur = _state.value
                    if (cur.playing != playing || cur.buffering || cur.opening) {
                        _state.value = cur.copy(
                            playing = playing,
                            buffering = false,
                            opening = false
                        )
                    }
                }
            },
            onLost = { item, positionMs, _, allowFallback -> handleUsbLost(item, positionMs, allowFallback) },
            onNotice = { msg ->
                runCatching { Toast.makeText(context.applicationContext, msg, Toast.LENGTH_LONG).show() }
            },
            onReportUpdated = { report ->
                if (usbActive) {
                    val label = usbDecodeLabel(report)
                    if (_state.value.decodeMode != label) {
                        _state.value = _state.value.copy(decodeMode = label)
                    }
                }
            }
        )
    }

    private fun usbDecodeLabel(report: com.musicplayer.usbexclusive.model.OutputSessionReport): String = when (report.routeTier) {
        com.musicplayer.usbexclusive.model.RouteTier.USB_DIRECT -> when {
            report.isStrictlyBitPerfect && report.bitPerfectBlocker == null ->
                I18n.l("USB Direct·位完美", "USB Direct·bit-perfect")
            report.volumeMode == com.musicplayer.usbexclusive.model.VolumeMode.SOFTWARE_FALLBACK ->
                I18n.l("USB Direct·软音量", "USB Direct·SW vol")
            else ->
                I18n.l("USB Direct", "USB Direct")
        }
        com.musicplayer.usbexclusive.model.RouteTier.API34_BIT_PERFECT ->
            I18n.l("API34·平台位完美", "API34·platform BP")
        com.musicplayer.usbexclusive.model.RouteTier.AAUDIO_EXCLUSIVE ->
            I18n.l("AAudio·非全局", "AAudio·app-level")
        com.musicplayer.usbexclusive.model.RouteTier.AUDIOTRACK_HIRES ->
            I18n.l("AudioTrack Hi-Res", "AudioTrack Hi-Res")
        else -> I18n.l("USB 输出", "USB output")
    }

    private fun handleUsbLost(item: MediaItem?, positionMs: Long, allowFallback: Boolean) {
        usbActive = false
        usbDurationMs = 0L
        if (positionMs > 0L) lastKnownPosMs = positionMs
        if (!allowFallback || item == null || item.isVideo) {
            wantPlaying = false
            _state.value = _state.value.copy(playing = false, buffering = false, opening = false)
            return
        }
        cancelRestore()
        doPlay(item, if (positionMs > 3000L) positionMs else 0L, null)
    }

    /** USB DAC 插入/授权/系统输出就绪后，把当前音频曲目重新接入独占链路（热插拔自动恢复）。 */
    fun onExclusiveRouteReady() {
        if (usbControllerRef?.isEnabledPref() != true) return
        val session = usbSession ?: return
        if (session.active || session.isBusy()) return
        val cur = session.item ?: currentItem ?: return
        if (cur.isVideo) return
        val pos = if (session.lastPosMs > 1000L) session.lastPosMs else lastKnownPosMs
        if (!_state.value.playing && currentItem == null) return
        play(cur, if (pos > 1000L) pos else 0L)
    }

    fun onUsbExclusiveTurnedOff() {
        val session = usbSession ?: return
        if (!session.active && !session.isBusy()) return
        val cur = session.item ?: currentItem
        val pos = session.lastPosMs
        val wasPlaying = _state.value.playing
        usbActive = false
        usbDurationMs = 0L
        session.stop("用户关闭 USB 独占开关")
        if (cur != null && !cur.isVideo) {
            cancelRestore()
            doPlay(cur, if (pos > 3000L) pos else 0L, null)
            if (!wasPlaying) {
                mainHandler.postDelayed({
                    if (!usbActive && _state.value.playing) runCatching { player.pause() }
                }, 450L)
            }
        }
    }

    /** 用户在设置页修改 DSD 模式 / 输出采样率后立即重开当前曲目，使新设置实时生效。 */
    fun reapplyUsbOutputSettings() {
        val session = usbSession ?: return
        val cur = session.item ?: currentItem ?: return
        if (cur.isVideo) return
        if (!session.active && !session.isBusy()) return
        val pos = session.currentPositionMs()
        val wasPlaying = _state.value.playing
        usbActive = false
        usbDurationMs = 0L
        session.stop("USB 输出设置已变更", release = true)
        play(cur, if (pos > 1000L) pos else 0L)
        if (!wasPlaying) {
            mainHandler.postDelayed({
                if (!usbActive && _state.value.playing) runCatching { player.pause() }
            }, 450L)
        }
    }

    private fun applyUsbVolume(v: Int) {
        val eng = usbControllerRef?.engineOrNull() ?: return
        val report = eng.uiState.value.activeReport ?: return
        val frac = v.coerceIn(0, 100) / 100f
        if (report.volumeMode == com.musicplayer.usbexclusive.model.VolumeMode.SYSTEM_DEVICE_VOLUME) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val target = (frac * max).toInt().coerceIn(0, max)
            runCatching { am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0) }
        } else {
            // 硬件音量 / 软件回退统一走持久化用户音量，跨切歌不重置
            eng.setUserVolume(frac)
        }
    }

    lateinit var libVLC: LibVLC
        private set
    lateinit var player: MediaPlayer
        private set

    private var currentMedia: Media? = null
    private var currentAfd: AssetFileDescriptor? = null
    private var attached = false
    private var attachedLayout: VLCVideoLayout? = null
    private var currentItem: MediaItem? = null
    private var currentStartMs = 0L
    /**
     * 最近一次读到的可信进度（v3.12）。
     * `player.time` 在「刚 stop / media 刚赋值还没起播 / 后台挂起中」会返回 0，
     * 拿 0 去 reopen 就是从 0 重播 —— 这正是「音频模式退桌面再切回视频偶发从头播」的根因。
     */
    private var lastKnownPosMs = 0L
    /**
     * 一次性「起播位置校验」目标（v3.12）。
     * 部分容器（webm/mkv）对 `:start-time` 支持不稳定，重开后可能直接回到 0；
     * 记下本次重开该到的位置，Playing 后核对一次，明显偏早才补一次 seek。
     */
    private var verifyStartMs = 0L
    private var softwareRetry = false
    private var extraSubtitle: String? = null
    /** v3.21：在线解析播放时源站要求的 Referer / UA（CDN 防盗链），本地文件为空 */
    var networkReferer: String = ""
    var networkUserAgent: String = ""
    private var currentRate = 1f
    private var currentVolume = 100
    private var audioOnly = false
    private var mirror = false
    private var backgroundSuspended = false
    private var videoDisabled = false
    private var savedVideoTrack = -1
    /**
     * 当前这条 media 是不是用 `:no-video` 打开的（纯音频模式 / 退后台挂起用）。
     * 这种 media 在 libVLC 里根本没有创建视频输出，靠 setVideoTrack() 是**永远救不回来**的，
     * 只能带视频重新打开。旧代码的恢复逻辑要求 `decodedPictures() > 0` 才触发重开，
     * 而 :no-video 的媒体解码帧恒为 0，于是「切回视频」直接卡在这个门槛上 →
     * 正是「音频模式退桌面再回来切视频，画面全黑」的根因。
     */
    private var mediaOpenedNoVideo = false
    /**
     * 是否还有一条“活着的”播放会话（doPlay 置 true，stop 置 false）。
     * 视频播完按返回后引擎已 stop，但 currentItem 还留着；此时在设置里切换解码内核
     * 会拿旧 item 重新起播 —— 表现就是「刚看完的视频又重播一两秒」。
     */
    private var sessionActive = false
    /**
     * 本次播放锁定的解码模式（v3.18）。
     *
     * 用户选哪个就整条片子用哪个，播放过程中**绝不**再按码率/丢帧情况自动换内核。
     * 之前的「软解·自动回退」会在 4K 高码率片播放中来回切换（软解↔硬解↔Turbo），
     * 每次切换都要重建解码器和视频输出，表现就是卡顿、黑屏、声音丢失。
     */
    private var sessionMode: Int = -1
    /** Turbo 起播失败降级过一次：标签要如实显示，不能继续假装是 Turbo */
    private var turboFallback = false
    /** 内核切换令牌：连续切换时只让最后一次生效 */
    private var kernelSwitchToken = 0
    /** 音频打开判定令牌：连续点不同音频时只认最后一次 */
    private var audioCheckToken = 0
    /** 音频打开看门狗：8s 还没进入 playing 就判定文件不可用（v3.17） */
    private var audioGuardItemId = -1L
    // ---- v3.22：QuickTime 一次性兼容链路 ----
    /**
     * MOV 专用档位：0 = avformat 解封装 + MediaCodec 硬解，1 = avformat 解封装 + ffmpeg 全核软解。
     * 只允许 0→1 一次，绝不升级、绝不回环、绝不把 MOV 塞给 Turbo。
     * v3.21 的多级 advanceRoute 会把「黑屏 / 有声无画 / 卡顿」反复重启成所有解码方式轮播，
     * 这正是用户看到的「自动切换所有解码方式但完全播不了」，本版彻底移除。
     */
    private var movStage = 0
    /** 视频打开看门狗：只挂在 stage 0，触发一次后永久取消 */
    private var videoOpenToken = 0
    private var videoOpenRunnable: Runnable? = null

    // ---------------- v3.13 Turbo 直出内核 ----------------
    private var turbo: TurboCore? = null
    /** 当前这条媒体正在用 Turbo 内核（libVLC 完全没参与） */
    private var turboActive = false
    private var turboView: View? = null
    private var turboSurfaceView: SurfaceView? = null
    private var turboTextureView: TextureView? = null
    /** 这些 item 试过 Turbo 且失败，本次会话不再重试，避免反复闪断 */
    private val turboFailed = HashSet<String>()
    private var turboSurfaceGen = 0
    private var turboSurfaceRef: Surface? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var restoreRunnable: Runnable? = null
    private var videoSurfaceView: SurfaceView? = null
    private var videoTextureView: TextureView? = null
    private var pipActive = false
    // 待补偿的起始位置：MP3 等无索引音频的 :start-time 在 demux 阶段会失效
    private var pendingSeekMs = 0L
    // v3.31：用户刚拖到的目标位置。libVLC 的 setTime 是异步的，拖完立刻按 Home 时
    // player.time 仍是旧位置甚至 0；resumePosition() 在 seek 落地前优先用它。
    private var userSeekTargetMs = -1L
    private var userSeekAtMs = 0L
    // v3.31：后台 :no-video 重开后的「应在位置」锚点 + 校验令牌。
    // :start-time 在部分容器上被忽略，后台会直接从 0 开始播（= 音频模式退桌面「从头再播」）。
    private var bgResumeAnchorMs = 0L
    private var bgResumeGuardSeq = 0
    // v3.6：seek 后置校验（冷门编码 seek 挂死时自动切软解，单次播放只做一次）
    private var seekGuardSeq = 0
    private var seekSoftOnce = false
    // 播放序号：延迟执行的任务（等 surface / 等 Stopped / 出画面校验）在期间又切了条目时直接作废
    // VLC 事件回调线程也会读取它，用于把 EndReached / Error 安全地转投主线程；必须 volatile。
    @Volatile private var playSeq = 0
    // VLC 回调线程只做「投递」，不在回调线程里碰 native；用这两个闸门合并同一瞬间的重复事件。
    private val endDispatchPending = AtomicBoolean(false)
    private val errorDispatchPending = AtomicBoolean(false)
    // 视频输出（vout）自愈预算：同一播放序号内最多 3 次（2 次轻量重开 + 1 次彻底重建）
    private var repairBudget = 0
    // 等 surface 真正就绪的轮询任务（事件驱动，非固定延时）
    private var surfaceWaitRunnable: Runnable? = null
    private var surfaceWaitGen = 0
    // ---- v3.6：surface 生命周期 + 帧停滞看门狗 ----
    // 手机小窗（PiP）/ 息屏 / 任务切换时 SurfaceView 的 Surface 会被系统销毁再重建，
    // 而 libVLC 的 AWindow 只在 surfaceCreated 那一瞬间登记一次：那一刻 Surface 还没
    // isValid（或事件顺序抖动）就会被静默丢弃，此后不再有任何回调 → 永久黑屏。
    // 这里自己挂一个 SurfaceHolder.Callback，在 surface 真正可用后重新登记并自愈。
    private var holderCallback: SurfaceHolder.Callback? = null
    private var hookedSurfaceView: SurfaceView? = null
    private var surfaceGen = 0
    private var surfaceShownBase = -1L
    private var lastRepairAt = 0L
    private var hostResumed = true
    // 看门狗：只在「确实在播 + 画面不再前进」时介入，正常播放永远不触发
    private var watchdog: Runnable? = null
    private var wdShown = -1L
    private var wdStall = 0
    private var wdDecoded = -1L
    private var wdPosition = -1L
    private var wdSurfaceGen = -1L

    // ================= v3.40：PiP / Surface 丢失统一恢复状态机 =================
    // 四套 UI、Turbo 与 libVLC 两条解码路径共用同一份状态机与策略，
    // 所有延迟任务都带（播放会话 ID + Surface generation + 任务 token）三重校验。
    private val pipMachine = PiPStateMachine()
    private val blackDetector = BlackScreenDetector(stallLimit = 2, renderStallLimit = 2)
    private val recoveryPolicy = RecoveryPolicy()
    private val recoveryLog = CopyOnWriteArrayList<String>()
    private var wantPlaying = false
    private var lastErrorWasRecovery = false
    private var surfaceEpoch = 0L
    private var lastRecoveryReason = ""
    private var pendingRecovery: PendingRecovery? = null
    private var recoveryVerifyRunnable: Runnable? = null
    /** 恢复任务运行号：只用于「本轮恢复的超时/升级」身份校验。
     *  不能用 RecoveryGuard（含 surfaceGen/taskToken）校验超时：恢复动作本身会创建新 Surface、
     *  推进 surfaceEpoch 并让旧 guard 失效，那样会把还没结束的恢复任务误当成过期任务丢弃，
     *  pendingRecovery 永远清不掉 → 后续恢复全被「already in flight」挡住。 */
    private var recoveryRunId = 0L

    private data class PendingRecovery(
        val level: RecoveryLevel,
        val baselineRendered: Long,
        val deadlineMs: Long,
        val guard: RecoveryGuard,
        val runId: Long,
        val sessionId: Long
    )

    // ---- Turbo Surface 监管 ----
    private var turboSurfaceControlRef: Any? = null
    private var turboSurfaceInvalidSinceMs = 0L
    private var turboWaitTicks = 0
    private var turboLayoutRebuildTried = false
    private var turboTextureSurface: Surface? = null
    private var turboLastBoundEpoch = 0L
    private var turboLastBindAtMs = 0L

    // ---- libVLC Surface 监管 ----
    private var vlcSurfaceValid = false
    private var vlcSurfaceRef: Surface? = null
    private var vlcSurfaceInvalidSinceMs = 0L
    private var vlcWaitTicks = 0
    private var vlcSettleRunnable: Runnable? = null
    private var vlcSettleToken = 0
    private var vlcEnded = false

    /**
     * 诊断日志开关：默认 false（release 不留高频日志）。
     * 复现「小窗黑屏」时临时改 true，adb logcat -s DUVOUT 即可看到
     * Surface 事件、帧数采样与自愈动作的完整链路。
     */
    private val diag = false

    private fun dlog(msg: String) {
        if (!diag) return
        android.util.Log.d("DUVOUT", msg)
    }

    /** 锁屏时 Surface 会销毁但 Activity 仍处于 PiP：不能把息屏等待当成故障升级。 */
    private fun isScreenInteractive(): Boolean = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        pm?.isInteractive != false
    }.getOrDefault(true)

    /** PiP/Surface 恢复日志：始终写入 logcat（标签 DuPiP）+ 内存环形缓冲，供现场诊断/验收导出。 */
    private fun logRecovery(event: String) {
        val line = "[${SystemClock.elapsedRealtime()}] s=${pipMachine.currentSessionId()} " +
            "phase=${pipMachine.currentPhase()} gen=$surfaceEpoch $event"
        android.util.Log.i("DuPiP", line)
        recoveryLog.add(line)
        while (recoveryLog.size > 120) recoveryLog.removeAt(0)
    }

    /** 新的 Surface 代次：同时让状态机作废依赖旧 Surface 的延迟任务。 */
    private fun nextSurfaceEpoch(): Long {
        surfaceEpoch++
        surfaceGen++
        pipMachine.onSurfaceChanged(surfaceEpoch)
        return surfaceEpoch
    }

    /** 播放会话内可查询的恢复记录（最近 120 条）。 */
    fun recoveryLogSnapshot(): List<String> = recoveryLog.toList()

    /** 当前播放会话 ID（切换视频/停止后变化）。 */
    fun currentSessionId(): Long = pipMachine.currentSessionId()
    fun currentPlaybackPhase(): PlaybackPhase = pipMachine.currentPhase()
    fun isInPipFlow(): Boolean = pipMachine.isInPipFlow()

    /** 用户最新操作（暂停/恢复/拖动/切内核）后，旧延迟恢复任务必须作废。 */
    private fun noteUserOperation(kind: String) {
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        pendingRecovery = null
        recoveryRunId++
        pipMachine.onUserOperation()
        lastRecoveryReason = kind
        blackDetector.reset()
        wdStall = 0
        wdShown = -1L
        wdDecoded = -1L
        wdPosition = -1L
        logRecovery("userOp=$kind (stale recovery tasks invalidated)")
    }

    /** 画面实际恢复出帧：唯一可信的成功判据（不是 isPlaying）。 */
    private fun markVideoRecovered(source: String, rendered: Long, decoded: Long) {
        val wasPending = pendingRecovery
        val wasRecovering = pipMachine.currentPhase() == PlaybackPhase.RECOVERING_VIDEO ||
            pipMachine.currentPhase() == PlaybackPhase.RESTORING_SURFACE
        pendingRecovery = null
        recoveryRunId++
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        recoveryPolicy.onHealthy()
        wdStall = 0
        wdShown = rendered
        wdDecoded = decoded
        wdSurfaceGen = surfaceEpoch
        blackDetector.reset()
        if (wasPending != null || wasRecovering) {
            pipMachine.onRecoverySucceeded()
            logRecovery("RECOVERED via $source rendered=$rendered decoded=$decoded " +
                "level=${wasPending?.level?.label ?: "watchdog"}")
        }
    }

    /** 五级恢复执行入口：受 RecoveryPolicy 节流/升级约束，绝不并发、绝不无限重试。 */
    private fun runRecoveryStep(level: RecoveryLevel, reason: String, guard: RecoveryGuard) {
        if (!pipMachine.isGuardCurrent(guard)) {
            logRecovery("skip stale recovery ${level.label} reason=$reason")
            return
        }
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        val now = SystemClock.elapsedRealtime()
        recoveryPolicy.onAttempt(level, now)
        val rendered = if (turboActive) turbo?.renderedFrames ?: 0L else shownPictures().coerceAtLeast(0L)
        val decoded = if (turboActive) turbo?.decodedFrames ?: 0L else decodedPictures().coerceAtLeast(0L)
        val timeout = when (level) {
            RecoveryLevel.REBIND_SURFACE -> 1_500L
            RecoveryLevel.REBIND_OUTPUT -> 2_000L
            RecoveryLevel.REBUILD_DECODER -> 2_500L
            RecoveryLevel.REBUILD_PLAYER_OUTPUT -> 3_500L
            RecoveryLevel.FALLBACK_LIBVLC -> 4_000L
        }
        pipMachine.onRecoveringVideo()
        // onRecoveringVideo 会推进 taskToken：这里必须重新取当前 guard，
        // 否则超时任务会把自己当成「过期任务」直接跳过，导致停在某一级永远不升级。
        val activeGuard = pipMachine.captureGuard()
        logRecovery("RECOVERY L${level.level} ${level.label} start reason=$reason " +
            "surface=${if (turboActive) turbo?.surfaceDiagnostics() else vlcSurfaceSummary()} " +
            "rendered=$rendered decoded=$decoded")
        val runId = ++recoveryRunId
        val sessionId = pipMachine.currentSessionId()
        pendingRecovery = PendingRecovery(level, rendered, now + timeout, activeGuard, runId, sessionId)
        armRecoveryDeadline(level, rendered, timeout, runId, sessionId, reason)

        when (level) {
            RecoveryLevel.REBIND_SURFACE -> {
                // 第一级：重新获取并绑定 Surface（等新 Surface 有效后才交给内核）
                if (turboActive) {
                    turboWaitTicks = 0
                    ensureTurboSurfaceBound("recover-L1", force = true)
                } else {
                    ensureVlcSurfaceBound("recover-L1")
                }
            }
            RecoveryLevel.REBIND_OUTPUT -> {
                // 第二级：重新绑定视频输出目标
                if (turboActive) {
                    val ok = turbo?.reassertOutput() == true
                    if (!ok) ensureTurboSurfaceBound("recover-L2", force = true)
                } else {
                    runCatching { player.updateVideoSurfaces() }
                    applyVideoState()
                    applyAspect()
                }
            }
            RecoveryLevel.REBUILD_DECODER -> {
                // 第三级：只重建视频解码器，音频会话与时钟保持不动
                if (turboActive) {
                    val ok = turbo?.reassertOutput() == true
                    if (!ok) ensureTurboSurfaceBound("recover-L3", force = true)
                } else {
                    rebuildVlcRendererOnce("recover-L3")
                }
            }
            RecoveryLevel.REBUILD_PLAYER_OUTPUT -> {
                // 第四级：重建当前播放器的视频输出
                if (turboActive) rebuildTurboSurfaceView("recover-L4")
                else rebuildVlcInstance("recover-L4")
            }
            RecoveryLevel.FALLBACK_LIBVLC -> {
                // 第五级：切到备用 libVLC 解码路径（保持进度与播放状态）
                if (turboActive) {
                    val at = turbo?.positionMs()?.takeIf { it > 0 } ?: resumePosition()
                    logRecovery("FALLBACK libVLC at=${at}ms session=${pipMachine.currentSessionId()}")
                    fallbackFromTurbo("pip-recovery", -1, currentItem, at, silent = true)
                } else {
                    // libVLC 已是最后路径：报明确错误，不再假装播放正常
                    failPlaybackExplicitly("视频画面持续无法恢复")
                }
            }
        }
    }

    private fun armRecoveryDeadline(
        level: RecoveryLevel,
        baselineRendered: Long,
        timeoutMs: Long,
        runId: Long,
        sessionId: Long,
        reason: String
    ) {
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            recoveryVerifyRunnable = null
            val p = pendingRecovery ?: return@Runnable
            if (p.runId != runId) return@Runnable
            if (!pipMachine.isSessionCurrent(sessionId)) { pendingRecovery = null; return@Runnable }
            if (currentItem == null || audioOnly || backgroundSuspended) { pendingRecovery = null; return@Runnable }
            val renderedNow = if (turboActive) turbo?.renderedFrames ?: 0L else shownPictures().coerceAtLeast(0L)
            if (renderedNow > baselineRendered) {
                markVideoRecovered("L${level.level}", renderedNow,
                    if (turboActive) turbo?.decodedFrames ?: 0L else decodedPictures().coerceAtLeast(0L))
                return@Runnable
            }
            // 这一级在超时内没有换来任何新帧：记录失败并升级
            pendingRecovery = null
            recoveryPolicy.onAttemptFailed(level, SystemClock.elapsedRealtime())
            logRecovery("RECOVERY L${level.level} timeout reason=$reason next=${recoveryPolicy.currentLevel().label}")
            // 恢复动作可能已推进 Surface 代次：用同一会话的最新 guard 申请下一级，不能因旧 guard 失效而停住
            whenDecision(reason, pipMachine.captureGuard())
        }
        recoveryVerifyRunnable = r
        mainHandler.postDelayed(r, timeoutMs)
    }

    /** 向 RecoveryPolicy 申请下一次动作；冷却中则排一个延迟任务。 */
    private fun whenDecision(reason: String, guard: RecoveryGuard) {
        if (!pipMachine.isGuardCurrent(guard)) return
        val now = SystemClock.elapsedRealtime()
        when (val d = recoveryPolicy.nextDecision(now, reason)) {
            is RecoveryDecision.Attempt -> runRecoveryStep(d.level, reason, guard)
            is RecoveryDecision.Wait -> {
                recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable {
                    recoveryVerifyRunnable = null
                    whenDecision(reason, guard)
                }
                recoveryVerifyRunnable = r
                mainHandler.postDelayed(r, d.retryAfterMs.coerceAtLeast(50L))
            }
            is RecoveryDecision.Exhausted -> {
                logRecovery("RECOVERY EXHAUSTED reason=$reason policy=${recoveryPolicy.currentLevel().label}")
                if (turboActive && !turboFailed.contains(turboKey(currentItem ?: return))) {
                    // Turbo 还有备用 libVLC 路径可用：最后尝试一次回退
                    val at = turbo?.positionMs()?.takeIf { it > 0 } ?: resumePosition()
                    fallbackFromTurbo("recovery exhausted", -1, currentItem, at, silent = true)
                } else {
                    failPlaybackExplicitly("视频画面持续无法恢复，请重试或切换解码模式")
                }
            }
        }
    }

    /** 持续无法恢复时必须给出明确错误，不能黑屏假装播放。 */
    private fun failPlaybackExplicitly(message: String) {
        logRecovery("FAILED explicit error: $message")
        pendingRecovery = null
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        stopWatchdog()
        if (turboActive) runCatching { turbo?.pause() }
        else runCatching { player.pause() }
        pipActive = false
        pipMachine.resetToNormal()
        wantPlaying = false
        lastErrorWasRecovery = true
        _state.value = _state.value.copy(
            playing = false, buffering = false, opening = false,
            error = I18n.l(message, "Video output could not be restored, please retry or switch decoder")
        )
    }

    init { build() }

    companion object {
        /** 等渲染 surface 真正就绪的最长时间：正常 1~3 帧（<50ms），这里只做极端兜底 */
        private const val SURFACE_WAIT_MS = 1500L
        /** attach 后等一拍再决定是否「保留进度重开」：让同一帧里的 play() 先接手 */
        private const val ATTACH_RESUME_GUARD_MS = 200L
        /** 看门狗采样周期：2s 读一次 VLC 统计（纯计数读取，无解码开销） */
        private const val WD_INTERVAL_MS = 2000L
        /** 连续多少个采样周期 displayedPictures 不前进判定为「黑屏」 */
        private const val WD_STALL_LIMIT = 3
        /** 单次播放最多自愈次数，避免坏文件无限重建 */
        private const val REPAIR_MAX = 3
        /** 起播看门狗：超时即升级兼容链路，缩短到 2.8s 保证「秒响应」 */
        private const val MOV_OPEN_GUARD_MS = 2800L
        /**
         * v3.28：4K / 大体积 MOV 的起播看门狗。iPhone 4K60 的 moov 在文件尾，数 GB 的文件
         * libVLC 要先 seek 到尾部读索引，再初始化 10bit HEVC 硬解，首帧经常超过 2.8s；
         * 这时降级只会换成 ffmpeg 软解（4K60 更跑不动），不如多等一会儿。
         */
        private const val MOV_OPEN_GUARD_HEAVY_MS = 7000L
    }

    private fun build() {
        // 冷启动时必须同步持久化设置：否则 mirror / audioOnly 只在用户当场改动后才生效
        mirror = settings.mirrorFlip
        audioOnly = settings.audioOnlyMode
        val subRel = (620f / settings.subtitleSize.coerceIn(12, 80)).toInt().coerceIn(8, 48)
        // v3.4：省电模式原来是「顶到 4~8 线程」，在 8 核机上把 CPU 全打满（发热主因之一）。
        // 改为限核：核数一半，夹在 2..4；用户显式设置线程数时永远尊重用户值；
        // 0 表示交给 libVLC 自适应（ffmpeg 默认 = 核数）。
        val threads = when {
            settings.decoderThreads > 0 -> settings.decoderThreads
            settings.powerSave -> (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            else -> 0
        }
        val args = ArrayList<String>().apply {
            add("--no-video-title-show")
            add("--avcodec-threads=$threads")
            // 解码跟不上时只丢「迟到帧」，不跳解码帧：
            // 之前的 --skip-frames 会让高码率软解出现整块马赛克/撕裂（实测 45Mbps H.264 必现）
            add("--drop-late-frames")
            add("--file-caching=${settings.cacheMs}")
            // v3.21：在线播放至少 3s 网络缓冲；补源站 UA 与断线重连，减少卡顿和 CDN 403
            add("--network-caching=${(settings.cacheMs * 3).coerceAtLeast(3000)}")
            add("--http-user-agent=" + com.duplayer.app.data.OnlineResolver.UA)
            add("--http-reconnect")
            add("--clock-jitter=0")
            add("--clock-synchro=0")
            add("--audio-time-stretch")
            add("--sub-autodetect-file")
            add("--sub-autodetect-fuzzy=3")
            if (settings.skipLoopFilter) add("--avcodec-skiploopfilter=4")
            add("--freetype-rel-fontsize=$subRel")
            add("--freetype-color=${settings.subtitleColor and 0xFFFFFF}")
            add("--freetype-background-opacity=${settings.subtitleBg}")
            add("--freetype-background-color=0")
            add("--freetype-outline-thickness=3")
            add("--sub-margin=${settings.subtitleMargin}")
            if (settings.forceSoftware) add("--avcodec-hw=none")
        }
        libVLC = LibVLC(context, args)
        player = MediaPlayer(libVLC)
        player.setEventListener(MediaPlayer.EventListener { event ->
            try {
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        // 严禁在 VLC 回调线程里调用 player.length / player.* / addSlave：
                        // 会与 vout 渲染线程死锁，表现为 ANR、黑屏、闪退。
                        // 时长由 LengthChanged 事件更新，其余 native 参数统一在 onPlayingReady() 主线程执行。
                        _state.value = _state.value.copy(
                            playing = true, buffering = false, opening = false, error = null
                        )
                    }
                    MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped ->
                        _state.value = _state.value.copy(playing = false, buffering = false)
                    MediaPlayer.Event.Opening ->
                        _state.value = _state.value.copy(opening = true, buffering = true)
                    MediaPlayer.Event.Buffering -> {
                        // 只在状态真的翻转时写 State，过滤 VLC 的高频 0/100 抖动
                        val b = event.buffering < 99.5f
                        if (b != _state.value.buffering)
                            _state.value = _state.value.copy(buffering = b)
                    }
                    MediaPlayer.Event.LengthChanged -> {
                        if (event.lengthChanged > 0 && event.lengthChanged != _state.value.length)
                            _state.value = _state.value.copy(length = event.lengthChanged)
                    }
                    MediaPlayer.Event.TimeChanged -> Unit
                    // Event.Vout 只代表「vout 建起来了」，不能拿它判定「画面真的在显示」。
                    // 但它是「重新贴比例 / 重绑 surface」的最佳时机：PiP 进出、音频模式切回视频、
                    // 比例切换都会重建 vout，而 libVLC 的 setVideoScale 只对当前 vout 生效。
                    MediaPlayer.Event.Vout -> schedulePostVoutSync()
                    // 进度由 PlayerScreen 轮询 engine.getTime() + 通知栏直接读 player.time。
                    // 绝不把 VLC 4Hz 的 time 写进 State：PlayerScreen 在顶层 collectAsState()
                    // 整个 State，写 time 会让整棵播放页（玻璃材质/Slider/AnimatedVisibility）
                    // 每 250ms 重组一次，是持续发热与掉帧的主因。State.time 无任何消费方。
                    MediaPlayer.Event.EndReached -> {
                        // 播完不是黑屏：看门狗据此跳过帧停滞判定。
                        vlcEnded = true
                        // 绝不在 VLC 回调线程里直接触发切歌/重播：回调方会 stop/play，
                        // 与当前回调栈互等时就是卡死。这里只投递到主线程，并核对播放代次。
                        val seq = playSeq
                        if (endDispatchPending.compareAndSet(false, true)) {
                            mainHandler.post {
                                endDispatchPending.set(false)
                                if (seq != playSeq) return@post
                                onEndReached?.invoke()
                            }
                        }
                    }
                    MediaPlayer.Event.EncounteredError -> {
                        // 同上：错误重试会 stop/release/open/play，必须回主线程再执行。
                        val seq = playSeq
                        if (errorDispatchPending.compareAndSet(false, true)) {
                            mainHandler.post {
                                errorDispatchPending.set(false)
                                if (seq != playSeq) return@post
                                handleError()
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        })
        attached = false
        attachedLayout = null
        videoDisabled = false
    }

    /** 由 UI 在 Playing 之后于主线程调用，集中执行所有 native 参数下发 */
    /**
     * vout 建立后的补偿（v3.9）。
     * libVLC 的 `setVideoScale/setAspectRatio` 只作用于「当前已存在的 vout」，
     * 在起播、PiP 进出、音频→视频切回时 vout 刚重建，之前贴的比例全部丢失 ——
     * 表现为「所有比例都无效」「小窗回到全屏后长宽比不对」。
     * 这里在 Vout 事件后补一次，并且只在主线程做 native 调用（VLC 回调线程禁止）。
     */
    private var postVoutSeq = 0
    private fun schedulePostVoutSync() {
        val seq = ++postVoutSeq
        mainHandler.postDelayed({
            if (seq != postVoutSeq) return@postDelayed
            if (currentItem?.isVideo != true) return@postDelayed
            if (audioOnly || backgroundSuspended) return@postDelayed
            runCatching { player.updateVideoSurfaces() }
            applyAspect()
            // 有些机型 vout 首帧还没 ready，再补一次（幂等，代价极低）
            mainHandler.postDelayed({
                if (seq != postVoutSeq) return@postDelayed
                if (currentItem?.isVideo != true) return@postDelayed
                if (audioOnly || backgroundSuspended) return@postDelayed
                applyAspect()
            }, 320L)
        }, 150L)
    }

    fun onPlayingReady() {
        if (turboActive) { applyTurboAspect(); return }
        // 回调线程不再读 player.length；统在主线程补一次，防止个别容器漏发 LengthChanged。
        val lengthNow = runCatching { player.length.coerceAtLeast(0) }.getOrDefault(0)
        if (lengthNow > 0 && lengthNow != _state.value.length) {
            _state.value = _state.value.copy(length = lengthNow)
        }
        applyDelayAndEq()
        applySubtitleSelection()
        applyAspect()
        // 从后台/文件选择器返回时 surface 可能刚重建，刷新一次 vout 绑定，避免黑屏
        runCatching { player.updateVideoSurfaces() }
        runCatching { player.rate = currentRate }
        runCatching { player.volume = currentVolume }
        // 音频续播补偿：VLC 对 MP3 / 无索引音频的 :start-time 常在 demux 阶段失效
        // （实测进度已保存 24.7s，但重开回到 0:02）。Playing 后于主线程补一次 seek，
        // 仅在偏差明显时执行，视频与不含续播位置的播放完全不受影响。
        val want = pendingSeekMs
        if (want > 0) {
            pendingSeekMs = 0
            val now = safeTime()
            if (kotlin.math.abs(now - want) > 1500) {
                runCatching { player.setTime(want) }
                _state.value = _state.value.copy(time = want)
            }
        }
        // 视频续播校验：`：start-time` 在 webm/mkv 上不保证生效，重开后可能回到 0。
        // 只在「明显比目标更早」时补一次 seek，正常起播（now≈目标）完全不受影响。
        val verify = verifyStartMs
        if (verify > 3000) {
            verifyStartMs = 0
            val now = safeTime()
            if (now + 3000 < verify) {
                runCatching { player.setTime(verify) }
                _state.value = _state.value.copy(time = verify)
            }
        }
    }

    fun updateSettings(s: PlayerSettings) {
        // USB 独占播放中：严禁 EQ/音效/重建干扰数字通路，只同步界面状态
        if (usbActive) {
            settings = s
            audioOnly = s.audioOnlyMode
            mirror = s.mirrorFlip
            _state.value = _state.value.copy(audioOnly = audioOnly, mirror = mirror)
            return
        }
        val wasAudioOnly = audioOnly
        val wasMirror = mirror
        val wasKernel = settings.decodeMode
        val wasSubtitle = settings
        settings = s
        audioOnly = s.audioOnlyMode
        mirror = s.mirrorFlip
        _state.value = _state.value.copy(audioOnly = audioOnly, mirror = mirror)
        // v3.13：解码内核被切换 → 整条链路换引擎重开（保进度）
        if (wasKernel != settings.decodeMode) {
            val old = wasKernel
            mainHandler.post { switchKernel(old) }
            return
        }
        // v3.21：字幕整套功能即时生效。
        // 旧实现只在 onPlayingReady() 做一次轨道选择，改开关 / 字号 / 颜色 / 背景 /
        // 边距 / 延迟 / 自动匹配后要等下一次换片才生效，表现为「字幕设置全都没用」。
        // freetype-* 属于 media 级参数，统一走既有防抖恢复在开媒体前重新挂载，
        // 绝不在播放中调用 native addSlave（本项目实测崩溃 / 黑屏高发点）。
        if (wasSubtitle.subtitleEnabled != s.subtitleEnabled ||
            wasSubtitle.subtitleSize != s.subtitleSize ||
            wasSubtitle.subtitleColor != s.subtitleColor ||
            wasSubtitle.subtitleBg != s.subtitleBg ||
            wasSubtitle.subtitleMargin != s.subtitleMargin ||
            wasSubtitle.subtitleDelayMs != s.subtitleDelayMs ||
            wasSubtitle.subtitleAutoMatch != s.subtitleAutoMatch) {
            // Turbo 直出内核下 libVLC 的 player 完全没参与，绝不碰它的 spu / vout
            if (!turboActive) {
                runCatching { setSubtitleDelay(s.subtitleDelayMs) }
                if (!s.subtitleEnabled) runCatching { player.setSpuTrack(-1) }
                else applySubtitleSelection()
                scheduleRestore()
            }
        }
        // Turbo 会话里不要去碰 libVLC 的视频轨/自愈链路
        if (turboActive) {
            applyAspect()
            turbo?.setVideoActive(!audioOnly && !backgroundSuspended)
            // v3.20：Turbo 的「音频模式 → 视频模式」只改 videoActive 时，视频 extractor
            // 可能还停在切音频那一刻的位置，且 codecSurface 没换。延迟强制重建一次视频输出，
            // 保证「点音频模式再切回来」立刻有画面（不再需要返回重进）。
            if (wasAudioOnly && !audioOnly) {
                mainHandler.postDelayed({
                    if (turboActive && !audioOnly && !backgroundSuspended) {
                        turbo?.reassertOutput()
                        applyTurboAspect()
                    }
                }, 260L)
            }
            return
        }
        applyDelayAndEq()
        applyAspect()
        val toggled = wasAudioOnly != audioOnly
        if (!toggled) applyVideoState()
        if (toggled) {
            if (audioOnly) {
                // 进入纯音频：只关视频轨，不重建媒体
                applyVideoState()
            } else {
                // v3.20 关键修复：音频模式 → 视频模式一律「带视频重新打开媒体」。
                // 旧方案靠 setVideoTrack(id) 补轨，再用 shownPictures() > 0 判定有没有画面；
                // shownPictures 是整条 media 的「累计显示帧数」，切音频前早已 > 0，
                // 校验会被历史值骗过去，永远不触发自愈 → 黑屏，只能返回再点开。
                // 现在统一走 startVideoOutput：等 surface 就绪 → 重绑 → 开媒体 → 出帧校验。
                cancelRestore()
                cancelSurfaceWait()
                videoDisabled = false
                savedVideoTrack = -1
                mediaOpenedNoVideo = false
                reopen(atMs = resumePosition(), rebindSurface = true)
            }
        }
        if (wasMirror != mirror) {
            // 镜像会换渲染器（SurfaceView <-> TextureView），新 vout 需要重新贴比例；
            // 否则关掉镜像后竖屏画面会被按上一次的 scale 拉伸/裁剪。
            scheduleVideoRestore("mirror")
        }
        // 渲染层切换（SurfaceView <-> TextureView）由 UI 侧 key(mirror) 重建 VLCVideoLayout 完成，
        // 引擎只在 attach() 里按新渲染器重绑 + 保留进度重开。
        // 这里若再 reopen 一次，会和 UI 的重建叠成「同一 layout 挂两种渲染器」，实测会卡死/黑屏。
        if (wasMirror != mirror) applyMirror(mirror)
    }

    fun rebuild(s: PlayerSettings, layout: VLCVideoLayout? = null) {
        if (usbActive) {
            updateSettings(s)
            return
        }
        settings = s
        audioOnly = s.audioOnlyMode
        mirror = s.mirrorFlip
        cancelSurfaceWait()
        stopWatchdog()
        try { player.stop() } catch (_: Throwable) {}
        try { player.detachViews() } catch (_: Throwable) {}
        releaseMedia()
        try { player.release(); libVLC.release() } catch (_: Throwable) {}
        build()
        _state.value = _state.value.copy(audioOnly = audioOnly, mirror = mirror)
        layout?.let { attach(it) }
    }

    /**
     * 绑定新的渲染 layout。
     *
     * v3.5 统一机制（[startVideoOutput] 的前置）：
     * 1) 音频 → 视频：此时 VideoSurface 才刚创建，surface 一定还没就绪。这里先 attach 一次把
     *    VLC 的子 View（surface_video / texture_video）真正 inflate 出来，真正的「绑定 + 开媒体」
     *    交给 [startVideoOutput] 在 surface 有效之后完成；
     * 2) 镜像开关 / 从设置页返回 / PiP 往返：Compose 会换一个全新的 VLCVideoLayout，
     *    必须彻底断开旧 vout，并在新 surface 就绪后保留进度重开，否则画面停在旧 surface 上
     *    （表现为卡死、下一个视频也黑）。
     */
    fun attach(layout: VLCVideoLayout) {
        if (attached && attachedLayout === layout) return
        // v3.13：Turbo 内核只用自己的一块 SurfaceView，不碰 libVLC 的 attachViews
        if (wantTurbo()) {
            installTurboViews(layout)
            if (turboActive) {
                turbo?.setVideoActive(!audioOnly && !backgroundSuspended)
                mainHandler.post { applyTurboAspect() }
                if (watchdog == null) startWatchdog(playSeq)
            }
            return
        }
        val wasVideoActive = currentItem?.isVideo == true &&
            (wantPlaying || _state.value.playing || runCatching { player.isPlaying }.getOrDefault(false))
        val wasPlaying = wantPlaying || _state.value.playing
        val at = safeTime()
        val shownBaseAt = shownPictures()
        bindViews(layout)
        val attachGuard = pipMachine.captureGuard()
        if (wasVideoActive && at > 0) {
            // 先让新 layout 自己接管已有 vout（hookSurface 会在 Surface 有效后
            // updateVideoSurfaces）。只有到守卫时间点仍没有新帧，才保留进度重开，
            // 避免 PiP 中 Compose 换 layout 时平白打断音频。
            // 播放页重新进入组合时会紧接着调用 play()（LaunchedEffect 里 delay(100)），
            // 那种情况下这里必须让位，否则会连开两次媒体，中间闪一下黑屏空窗。
            // 注意：这里不能提前 ++playSeq。否则只是换 layout、原有看门狗还挂着时
            // 会被误判成「已换播放代次」而永久停止，后续黑屏就没人发现了。
            val seqAt = playSeq
            val itemAt = currentItem
            mainHandler.postDelayed({
                if (seqAt != playSeq) return@postDelayed        // 已被 play()/reopen() 接手
                if (!pipMachine.isGuardCurrent(attachGuard)) return@postDelayed
                if (itemAt == null || currentItem?.id != itemAt.id) return@postDelayed
                // 新的播放请求正在打开媒体：不能再插一次 startVideoOutput，否则同一视频会被重开两次
                val stNow = _state.value
                if (stNow.opening || stNow.buffering) return@postDelayed
                if (mediaOpenedNoVideo) {
                    startVideoOutput(++playSeq, currentItem ?: return@postDelayed, at,
                        rebind = true, pauseWhenReady = !wasPlaying)
                    return@postDelayed
                }
                val nowShown = shownPictures()
                if (nowShown >= 0 && nowShown > shownBaseAt) return@postDelayed
                if (pendingRecovery != null) return@postDelayed
                startVideoOutput(++playSeq, currentItem ?: return@postDelayed, at,
                    rebind = true, pauseWhenReady = !wasPlaying)
            }, ATTACH_RESUME_GUARD_MS)
        }
    }

    /**
     * Compose 回收旧 layout 时调用：只解绑自己，避免误伤新 attach 的 layout。
     * v3.40：PiP 窗口显示/退出过渡期间，Compose 因重组更换 layout 是正常现象，
     * 此时绝不能 stop 视频解码或释放播放器——只做「解绑旧视图、保留输出会话」，
     * 新 layout attach 后会自动重新铺 Surface 并重建视频输出。
     */
    fun detachIfCurrent(layout: VLCVideoLayout) {
        if (attachedLayout !== layout) return
        if (pipActive || pipMachine.isInPipFlow()) {
            unbindLayoutKeepOutput(layout)
            return
        }
        detach()
    }

    /** PiP 期间更换 layout：只解绑视图，视频解码/音频/进度/时钟全部保留。 */
    private fun unbindLayoutKeepOutput(layout: VLCVideoLayout) {
        logRecovery("layout released during PiP: keep decoder/audio alive")
        if (turboActive) {
            val old = turboView
            runCatching { (old?.parent as? ViewGroup)?.removeView(old) }
            turboSurfaceGen++
            turboView = null
            turboSurfaceView = null
            turboTextureView = null
            turboSurfaceRef = null
            turboSurfaceControlRef = null
            val oldTex = turboTextureSurface
            turboTextureSurface = null
            val epoch = nextSurfaceEpoch()
            turboLastBoundEpoch = epoch
            // 只释放旧 Surface 的视频解码器，等解码器解绑完成后再 release 旧 Texture Surface
            val core = turbo
            if (core != null) {
                core.setSurface(null, mirror, epoch) { oldTex?.let { runCatching { it.release() } } }
            } else {
                oldTex?.let { runCatching { it.release() } }
            }
            turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
            turboWaitTicks = 0
            attached = false
            attachedLayout = null
        } else {
            unhookSurface()
            cancelVlcSettle()
            cancelSurfaceWait()
            vlcSurfaceValid = false
            vlcSurfaceRef = null
            vlcSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
            vlcWaitTicks = 0
            runCatching { player.detachViews() }
            attached = false
            attachedLayout = null
            videoSurfaceView = null
            videoTextureView = null
        }
    }

    /** 统一绑定：字幕 Surface 始终启用；镜像态改用 TextureView（普通 View，可翻转）。
     *  正常态仍用高性能 SurfaceView，保证大码率片流畅。
     *  v3.40：绝不 removeAllViews（会破坏 VLCVideoLayout 原生子 View），只清理旧的 Surface 监听。 */
    private fun bindViews(layout: VLCVideoLayout) {
        // 只丢掉自己对 Turbo View 的引用；VLCVideoLayout 的子 View 由 libVLC 自己管理，
        // 在这里 removeAllViews() 会把它的 surface View 摘掉，导致 vout 创建失败（黑屏）。
        turboSurfaceGen++
        // 从 Turbo 切回 libVLC 时，旧的 Turbo SurfaceView 还挂在这块 layout 上，
        // 只摘掉我们自己加进去的那个具体 View，不动 layout 里的其它子 View。
        runCatching {
            turboView?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        }
        turboView = null
        turboSurfaceView = null
        turboTextureView = null
        turboSurfaceRef = null
        turboSurfaceControlRef = null
        turboTextureSurface?.let { runCatching { it.release() } }
        turboTextureSurface = null
        unhookSurface()
        cancelVlcSettle()
        vlcSurfaceValid = false
        vlcSurfaceRef = null
        vlcSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
        try {
            // 已绑定过才 detach，避免对刚 attach 的渲染器重复 detachViews 误删新 vout。
            if (attached || attachedLayout != null) runCatching { player.detachViews() }
            player.attachViews(layout, null, true, mirror)
            attached = true
            attachedLayout = layout
            videoSurfaceView = findVideoSurface(layout)
            videoTextureView = findTextureView(layout)
            // v3.6：接管 surface 生命周期，PiP / 回前台时 Surface 重建后能自动重新登记
            videoSurfaceView?.let { hookSurface(it) }
            // 新布局（或重建后的渲染器）就是一个新 Surface 代次
            nextSurfaceEpoch()
            applyMirror()
            // 复用一块「已经有效」的 Surface 时不会再收到 surfaceCreated：主动确认一次
            if (surfaceReady()) {
                val g = surfaceGen
                mainHandler.post {
                    if (g == surfaceGen && surfaceReady()) waitVlcSurfaceReady(g, "already-ready")
                }
            }
        } catch (_: Throwable) { attached = false }
    }

    /**
     * 监听 SurfaceView 的 Surface 生命周期。
     *
     * v3.40 重写：
     *  - surfaceCreated：不立刻登记；轮询到 surface.isValid && 宽高 > 0 后才登记 AWindow；
     *  - surfaceChanged：更新 Surface 代次并重新确认输出；
     *  - surfaceDestroyed：立即标记输出失效并作废等待任务，绝不继续使用已销毁的 Surface；
     *    不移除 libVLC 的 AWindow / 不反复 detachViews，等新 Surface 有效后重新登记。
     */
    private fun hookSurface(sv: SurfaceView) {
        if (hookedSurfaceView === sv && holderCallback != null) return
        unhookSurface()
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                if (hookedSurfaceView !== sv) return
                nextSurfaceEpoch()
                val gen = surfaceGen
                vlcSurfaceValid = false
                vlcSurfaceRef = null
                vlcSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                vlcWaitTicks = 0
                logRecovery("vlc surfaceCreated gen=$gen")
                waitVlcSurfaceReady(gen, "created")
            }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (hookedSurfaceView !== sv) return
                nextSurfaceEpoch()
                val gen = surfaceGen
                val s = runCatching { h.surface }.getOrNull()
                val valid = s != null && s.isValid && width > 0 && height > 0
                val refChanged = s !== vlcSurfaceRef || vlcSurfaceRef?.isValid != true
                vlcSurfaceRef = s
                vlcSurfaceValid = valid
                if (valid) {
                    vlcSurfaceInvalidSinceMs = 0L
                    vlcWaitTicks = 0
                    logRecovery("vlc surfaceChanged gen=$gen size=${width}x$height refChanged=$refChanged")
                    waitVlcSurfaceReady(gen, "changed")
                } else {
                    vlcSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                    cancelVlcSettle()
                    logRecovery("vlc surfaceChanged gen=$gen invalid size=${width}x$height")
                }
            }
            override fun surfaceDestroyed(h: SurfaceHolder) {
                if (hookedSurfaceView !== sv) return
                nextSurfaceEpoch()
                val gen = surfaceGen
                vlcSurfaceValid = false
                vlcSurfaceRef = null
                vlcSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                vlcWaitTicks = 0
                vlcSettleToken++
                logRecovery("vlc surfaceDestroyed gen=$gen -> output invalid")
            }
        }
        holderCallback = cb
        hookedSurfaceView = sv
        runCatching { sv.holder.addCallback(cb) }
    }

    private fun unhookSurface() {
        val sv = hookedSurfaceView
        val cb = holderCallback
        runCatching { if (sv != null && cb != null) sv.holder.removeCallback(cb) }
        hookedSurfaceView = null
        holderCallback = null
    }

    /** VLC 统计里「vout 真正显示过的帧数」，黑屏判定的唯一可信依据 */
    private fun shownPictures(): Long =
        runCatching { currentMedia?.stats?.displayedPictures?.toLong() ?: -1L }.getOrDefault(-1L)

    private fun decodedPictures(): Long =
        runCatching { currentMedia?.stats?.decodedVideo?.toLong() ?: -1L }.getOrDefault(-1L)

    private fun currentVlcSurface(): Surface? =
        runCatching { videoSurfaceView?.holder?.surface }.getOrNull()

    private fun vlcSurfaceSummary(): String =
        "vlcSurfaceValid=$vlcSurfaceValid ref=${vlcSurfaceRef != null} refValid=${vlcSurfaceRef?.isValid == true} " +
            "ready=${surfaceReady()} gen=$surfaceEpoch waitTicks=$vlcWaitTicks attached=$attached"

    private fun cancelVlcSettle() {
        vlcSettleToken++
    }

    /**
     * SurfaceCreated / Changed 后等待 Surface 真正有效（轮询真实状态，不靠固定延时），
     * 有效后重新向 libVLC 登记 AWindow，并在接下来最多 2s 内轮询 displayedPictures 增量：
     * 有新帧才认为恢复成功；持续无新帧才交给统一恢复策略，不打断正常画面。
     */
    private fun waitVlcSurfaceReady(gen: Int, source: String) {
        cancelVlcSettle()
        val token = vlcSettleToken
        val sessionAt = pipMachine.currentSessionId()
        val deadline = SystemClock.elapsedRealtime() + SURFACE_WAIT_MS
        val poll = object : Runnable {
            override fun run() {
                if (token != vlcSettleToken || gen != surfaceGen) return
                if (!attached) return
                if (!surfaceReady()) {
                    if (SystemClock.elapsedRealtime() < deadline) {
                        mainHandler.postDelayed(this, 40L)
                    }
                    return
                }
                val s = currentVlcSurface()
                vlcSurfaceRef = s
                vlcSurfaceValid = true
                vlcSurfaceInvalidSinceMs = 0L
                vlcWaitTicks = 0
                runCatching { player.updateVideoSurfaces() }
                applyVideoState()
                applyAspect()
                logRecovery("vlc surface ready ($source) gen=$gen")
                val base = shownPictures()
                val baseDecoded = decodedPictures()
                surfaceShownBase = base
                vlcSettleWait(gen, token, sessionAt, base, baseDecoded.coerceAtLeast(0L), source)
            }
        }
        mainHandler.post(poll)
    }

    private fun vlcSettleWait(gen: Int, token: Int, sessionAt: Long, base: Long, baseDecoded: Long, source: String) {
        val item = currentItem ?: return
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        val poll = object : Runnable {
            override fun run() {
                if (token != vlcSettleToken || gen != surfaceGen) return
                if (!pipMachine.isSessionCurrent(sessionAt)) return
                if (currentItem?.id != item.id || !item.isVideo || audioOnly || backgroundSuspended) return
                val shownNow = shownPictures()
                val decodedNow = decodedPictures()
                val playing = wantPlaying || _state.value.playing ||
                    runCatching { player.isPlaying }.getOrDefault(false)
                if (!playing || _state.value.buffering || vlcEnded) {
                    wdStall = 0
                    wdShown = shownNow
                    return
                }
                if (shownNow > base) {
                    markVideoRecovered("vlc-$source", shownNow, decodedNow.coerceAtLeast(0L))
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now >= deadline) {
                    // 只有「确实解出了新帧却没上屏」才判定输出丢失；
                    // 如果解码器自己还没产出新帧，交给帧停滞看门狗判定，避免误重建。
                    val decodedAdvanced = baseDecoded < 0L || decodedNow > baseDecoded
                    if (decodedNow > 0L && decodedAdvanced) {
                        logRecovery("vlc settle no new frame gen=$gen decoded $baseDecoded->$decodedNow shown=$shownNow")
                        requestRecovery("vlc-$source-no-frames")
                    }
                    return
                }
                mainHandler.postDelayed(this, 120L)
            }
        }
        mainHandler.postDelayed(poll, 120L)
    }

    /** 第一级恢复：确认当前 Surface 有效并重新登记。 */
    private fun ensureVlcSurfaceBound(reason: String): Boolean {
        if (!attached || !surfaceReady()) return false
        val s = currentVlcSurface()
        vlcSurfaceRef = s
        vlcSurfaceValid = true
        vlcSurfaceInvalidSinceMs = 0L
        runCatching { player.updateVideoSurfaces() }
        applyVideoState()
        applyAspect()
        logRecovery("vlc ensureSurface reason=$reason")
        return true
    }

    /** 第三级恢复：只重建 libVLC 的渲染器绑定与视频输出（不重建 libVLC 实例）。 */
    private fun rebuildVlcRendererOnce(reason: String) {
        val layout = attachedLayout ?: return
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        val at = resumePosition()
        val playing = wantPlaying
        val seq = ++playSeq
        cancelVlcSettle()
        logRecovery("vlc rebuild renderer reason=$reason at=$at playing=$playing")
        runCatching { player.stop() }
        releaseMedia()
        bindViews(layout)
        startVideoOutput(seq, item, at, rebind = false, pauseWhenReady = !playing)
    }

    /** 第四级恢复：完整重建 libVLC 实例，保留进度/播放状态/解码档位/字幕/镜像。 */
    private fun rebuildVlcInstance(reason: String) {
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        val at = resumePosition()
        val playing = wantPlaying
        val layout = attachedLayout
        val seq = ++playSeq
        logRecovery("vlc rebuild instance reason=$reason at=$at playing=$playing")
        cancelVlcSettle()
        cancelSurfaceWait()
        stopWatchdog()
        try { player.stop() } catch (_: Throwable) {}
        try { player.detachViews() } catch (_: Throwable) {}
        unhookSurface()
        releaseMedia()
        try { player.setEventListener(null) } catch (_: Throwable) {}
        try { player.release(); libVLC.release() } catch (_: Throwable) {}
        build()
        vlcSurfaceValid = false
        vlcSurfaceRef = null
        _state.value = _state.value.copy(audioOnly = audioOnly, mirror = mirror)
        if (layout != null) bindViews(layout)
        if (layout == null) return
        startVideoOutput(seq, item, at, rebind = false, pauseWhenReady = !playing)
    }

    /** 从恢复策略发起一次判定（统一入口，防并发）。 */
    private fun requestRecovery(reason: String) {
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        if (!hostResumed && !pipActive && !pipMachine.isInPipFlow()) return
        if (pendingRecovery != null) {
            logRecovery("recovery already in flight, skip request reason=$reason")
            return
        }
        val guard = pipMachine.captureGuard()
        whenDecision(reason, guard)
    }

    /**
     * 轻量恢复入口（保留原函数名给既有调用点）：统一走 RecoveryPolicy 的逐级恢复，
     * 不再有「repairBudget 达到上限就永久黑屏」的旧逻辑。
     */
    private fun softRepair(reason: String) {
        requestRecovery("soft:$reason")
    }

    /** 彻底恢复入口：直接重建 libVLC 实例（策略第 4 级 / 用户手动重试使用）。 */
    private fun heavyRepair() {
        rebuildVlcInstance("heavy")
    }

    /**
     * 帧停滞看门狗（v3.40 重写）：
     *  - Surface 无效时不再 return 放弃监控：进入等待恢复状态，每轮主动检测 SurfaceView
     *    当前 holder.surface / surfaceControl 与 Surface 代次，有效后自动重新绑定；
     *  - 综合播放状态、进度、解码帧、渲染帧、Surface 有效性/代次、MediaCodec 错误、连续丢帧；
     *  - 正常暂停 / 播完 / 缓冲不会误判为黑屏；
     *  - 失败后按 1→5 级逐级恢复，限制频率、防并发、带会话与 Surface 代次校验。
     */
    private fun startWatchdog(seq: Int) {
        // 只重置看门狗自己的帧基线，不清掉正在进行的恢复任务/deadline：
        // 三级/四级恢复会重开媒体并再次进入这里，pending 超时必须继续有效。
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
        wdShown = -1L
        wdDecoded = -1L
        wdPosition = -1L
        wdStall = 0
        wdSurfaceGen = -1L
        blackDetector.reset()
        val r = object : Runnable {
            override fun run() {
                if (seq != playSeq) { watchdog = null; return }
                watchdog = this
                if (turboActive) turboWatchdogTick() else libVlcWatchdogTick(seq)
                mainHandler.postDelayed(this, WD_INTERVAL_MS)
            }
        }
        watchdog = r
        mainHandler.postDelayed(r, 4200L)
    }

    private fun turboSurfaceFingerprint(): Any? {
        val sv = turboSurfaceView ?: return null
        return runCatching { sv.surfaceControl }.getOrNull()
    }

    /**
     * 主动检测并绑定 Turbo 的当前 Surface（不依赖系统一定回调）：
     * 比较 holder.surface 引用、isValid、SurfaceControl 指纹与内核里记录的代次。
     * TextureView 则在 SurfaceTexture 可用时创建/复用 Surface。
     */
    private fun ensureTurboSurfaceBound(reason: String, force: Boolean = false): Boolean {
        val core = turbo ?: return false
        val tv = turboTextureView
        val sv = turboSurfaceView
        val surface: Surface?
        val fingerprint: Any?
        if (tv != null) {
            val st = runCatching { tv.surfaceTexture }.getOrNull() ?: return false
            var sf = turboTextureSurface
            if (sf == null || !sf.isValid) {
                sf?.let { runCatching { it.release() } }
                sf = runCatching { Surface(st) }.getOrNull() ?: return false
                turboTextureSurface = sf
            }
            surface = sf
            fingerprint = st
        } else if (sv != null) {
            val sf = runCatching { sv.holder?.surface }.getOrNull()
            if (sf == null || !sf.isValid) {
                if (turboSurfaceInvalidSinceMs == 0L) turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                return false
            }
            val sc = runCatching { sv.surfaceControl }.getOrNull()
            if (sc != null && !runCatching { sc.isValid }.getOrDefault(true)) {
                if (turboSurfaceInvalidSinceMs == 0L) turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                return false
            }
            surface = sf
            fingerprint = sc
        } else {
            return false
        }

        val oldRef = turboSurfaceRef
        val oldFp = turboSurfaceControlRef
        val refChanged = oldRef !== surface || oldRef?.isValid != true
        val fpChanged = fingerprint != null && oldFp != null && fingerprint !== oldFp
        val coreValid = core.hasValidSurface()
        val coreMatches = core.codecMatchesSurface()
        val coreGenOutdated = core.currentSurfaceGeneration() != turboLastBoundEpoch
        val needBind = force || refChanged || fpChanged || !coreValid || !coreMatches || coreGenOutdated
        if (!needBind) return true

        turboSurfaceRef = surface
        turboSurfaceControlRef = fingerprint
        turboSurfaceInvalidSinceMs = 0L
        turboWaitTicks = 0
        val epoch = nextSurfaceEpoch()
        turboLastBoundEpoch = epoch
        turboLastBindAtMs = SystemClock.elapsedRealtime()
        logRecovery("turbo bindSurface reason=$reason epoch=$epoch refChanged=$refChanged " +
            "fpChanged=$fpChanged force=$force coreValid=$coreValid coreMatches=$coreMatches")
        core.setSurface(surface, tv != null, epoch)
        mainHandler.post { applyTurboAspect() }
        return true
    }

    /**
     * 第四级恢复（Turbo）：在现有 layout 里只替换 Turbo 自己的渲染 View，
     * 不动 VLCVideoLayout 原生子 View、不重建音频、不重置进度。
     */
    private fun rebuildTurboSurfaceView(reason: String) {
        val layout = attachedLayout ?: return
        val core = turbo ?: return
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        val pos = core.positionMs().takeIf { it > 0 } ?: resumePosition()
        logRecovery("turbo rebuild render view reason=$reason at=$pos audioKeep=true")
        val old = turboView
        runCatching { (old?.parent as? ViewGroup)?.removeView(old) }
        turboView = null
        turboSurfaceView = null
        turboTextureView = null
        turboSurfaceControlRef = null
        turboSurfaceRef = null
        turboSurfaceGen++          // 旧 View 的回调全部作废
        val oldTex = turboTextureSurface
        turboTextureSurface = null
        val epoch = nextSurfaceEpoch()
        turboLastBoundEpoch = epoch
        turboLastBindAtMs = SystemClock.elapsedRealtime()
        // 通知内核当前输出失效并释放旧视频解码器；解码器解绑后再释放旧 Texture Surface，避免 UAF
        core.setSurface(null, mirror, epoch) { oldTex?.let { runCatching { it.release() } } }
        installTurboViews(layout, replacing = true)
        turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
        turboWaitTicks = 0
    }

    private fun turboWatchdogTick() {
        val core = turbo ?: return
        val item = currentItem ?: return
        val alive = item.isVideo && !audioOnly && !backgroundSuspended &&
            (hostResumed || pipActive) && core.isPrepared()
        if (!alive) {
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!isScreenInteractive()) {
            // 锁屏/息屏：保留播放会话与音频，只清等待计时，解锁后再检测/重绑
            turboSurfaceInvalidSinceMs = 0L
            turboWaitTicks = 0
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            return
        }

        // 1) Surface 监管：Surface 无效/丢失时进入等待恢复，继续每轮主动检测，绝不 return 放弃
        if (attachedLayout == null || turboView == null) {
            // PiP 中 Compose 正在换 layout：没有渲染 View 不是故障，等新 layout attach 后再计时升级
            turboSurfaceInvalidSinceMs = now
            turboWaitTicks = 0
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            return
        }
        val bound = ensureTurboSurfaceBound("watchdog")
        val surfValid = core.hasValidSurface()
        val codecOk = core.codecMatchesSurface()
        if (!bound || !surfValid || (core.isPlaying() && !codecOk)) {
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            if (turboSurfaceInvalidSinceMs == 0L) turboSurfaceInvalidSinceMs = now
            turboWaitTicks++
            if (turboWaitTicks == 1) {
                logRecovery("turbo surface WAIT ${core.surfaceDiagnostics()}")
            }
            // Surface 有效但 codec 未绑上：给 applySurfaceInternal 一点时间；超时后请策略升级
            if (surfValid && !codecOk && now - turboLastBindAtMs > 900L && pendingRecovery == null) {
                if (turboWaitTicks >= 2) requestRecovery("turbo-codec-not-bound")
                else core.reassertOutput()
            }
            val waited = now - turboSurfaceInvalidSinceMs
            val activelyPlaying = core.isPlaying() || pendingRecovery != null
            if (activelyPlaying && waited >= 2_500L && turboWaitTicks >= 2) {
                if (!turboLayoutRebuildTried && waited < 7_000L) {
                    turboLayoutRebuildTried = true
                    logRecovery("turbo surface invalid ${waited}ms -> rebuild render view (L4)")
                    rebuildTurboSurfaceView("surface-wait")
                } else if (waited >= 7_000L) {
                    logRecovery("turbo surface still invalid ${waited}ms -> fallback libVLC (L5)")
                    val at = core.positionMs().takeIf { it > 0 } ?: resumePosition()
                    fallbackFromTurbo("surface-wait-timeout", -1, currentItem, at, silent = true)
                }
            }
            return
        }
        if (turboWaitTicks > 0 || turboLayoutRebuildTried) {
            logRecovery("turbo surface OK ticks=$turboWaitTicks rebuilt=$turboLayoutRebuildTried " +
                core.surfaceDiagnostics())
            turboWaitTicks = 0
            turboLayoutRebuildTried = false
            turboSurfaceInvalidSinceMs = 0L
        }

        // 2) 暂停 / 播完：不是黑屏，清零所有停滞判定
        if (!core.isPlaying()) {
            wdStall = 0
            wdShown = core.renderedFrames
            wdDecoded = core.decodedFrames
            wdPosition = core.positionMs()
            blackDetector.reset()
            return
        }

        val rendered = core.renderedFrames
        val decoded = core.decodedFrames
        val pos = core.positionMs()
        if (wdShown >= 0 && rendered > wdShown) {
            if (pendingRecovery != null || pipMachine.currentPhase() == PlaybackPhase.RECOVERING_VIDEO ||
                pipMachine.currentPhase() == PlaybackPhase.RESTORING_SURFACE
            ) {
                markVideoRecovered("turbo-frames", rendered, decoded)
            } else {
                wdShown = rendered
                wdDecoded = decoded
                wdPosition = pos
                if (recoveryPolicy.recordCount() > 0) recoveryPolicy.onHealthy()
            }
        }

        val sample = DetectionSample(
            playing = core.isPlaying(),
            buffering = false,
            ended = !core.isPrepared(),
            positionMs = pos,
            decodedFrames = decoded,
            renderedFrames = rendered,
            surfaceValid = core.hasValidSurface(),
            surfaceGen = core.currentSurfaceGeneration(),
            decoderHealthy = core.hasValidOutputSurface(),
            codecError = core.hasRecentCodecError(),
            consecutiveDroppedFrames = core.consecutiveDroppedFrames,
            inPipOrRecovering = pipMachine.currentPhase().inPipFlow || pendingRecovery != null,
            nowMs = now
        )
        val cause = blackDetector.onSample(sample)
        when (cause) {
            BlackScreenCause.OUTPUT_LOST -> requestRecovery("turbo-output-lost")
            BlackScreenCause.DECODER_STALL -> requestRecovery("turbo-decoder-stall")
            BlackScreenCause.NONE -> {
                if (wdShown < 0) wdShown = rendered
                if (wdDecoded < 0) wdDecoded = decoded
                if (wdPosition < 0) wdPosition = pos
            }
            else -> { /* USER_PAUSED / ENDED / BUFFERING / SURFACE_INVALID：不误判 */ }
        }
    }

    private fun libVlcWatchdogTick(seq: Int) {
        val item = currentItem
        val alive = item?.isVideo == true && !audioOnly && !backgroundSuspended &&
            (hostResumed || pipActive) && attachedLayout != null
        if (diag) dlog("wd tick seq=$seq shown=${shownPictures()} dec=${decodedPictures()} " +
            "stall=$wdStall host=$hostResumed pip=$pipActive attached=$attached")
        if (!alive) {
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!isScreenInteractive()) {
            vlcSurfaceInvalidSinceMs = 0L
            vlcWaitTicks = 0
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            return
        }

        // 播完不是黑屏
        val len = _state.value.length
        val pos = safeTime()
        val ended = vlcEnded || (len > 1000L && pos >= len - 500L)
        if (ended) {
            wdStall = 0; wdShown = -1L
            return
        }
        // 暂停不是黑屏
        val playing = wantPlaying && (_state.value.playing ||
            runCatching { player.isPlaying }.getOrDefault(false))
        if (!playing) {
            wdStall = 0
            wdShown = shownPictures()
            wdDecoded = decodedPictures()
            wdPosition = pos
            blackDetector.reset()
            return
        }
        // 网络缓冲不是黑屏
        if (_state.value.buffering) {
            wdStall = 0
            blackDetector.reset()
            return
        }

        // PiP 期间 SystemUI 可能无回调直接换窗口 Surface：每轮主动重登记一次（纯计数调用）
        if (pipActive) runCatching { player.updateVideoSurfaces() }

        // Surface 无效：进入等待恢复状态，不退出监控，等新 Surface 有效后重新登记
        if (!surfaceReady()) {
            wdStall = 0; wdShown = -1L; wdDecoded = -1L; wdPosition = -1L
            if (vlcSurfaceInvalidSinceMs == 0L) vlcSurfaceInvalidSinceMs = now
            vlcWaitTicks++
            if (vlcWaitTicks == 1) logRecovery("vlc surface WAIT ${vlcSurfaceSummary()}")
            val waited = now - vlcSurfaceInvalidSinceMs
            if (waited >= 2_500L && vlcWaitTicks >= 2) {
                if (!turboLayoutRebuildTried && waited < 7_000L) {
                    turboLayoutRebuildTried = true
                    logRecovery("vlc surface invalid ${waited}ms -> rebuild renderer (L3)")
                    rebuildVlcRendererOnce("surface-wait")
                } else if (waited >= 7_000L) {
                    failPlaybackExplicitly("视频画面输出 Surface 持续无效，请重试或重新打开")
                }
            } else if (surfaceReady()) {
                ensureVlcSurfaceBound("watchdog-wait")
            }
            return
        }
        if (vlcWaitTicks > 0 || turboLayoutRebuildTried) {
            logRecovery("vlc surface OK ticks=$vlcWaitTicks rebuilt=$turboLayoutRebuildTried")
            vlcWaitTicks = 0
            turboLayoutRebuildTried = false
            vlcSurfaceInvalidSinceMs = 0L
        }
        vlcSurfaceValid = true
        vlcSurfaceRef = currentVlcSurface()

        val shownRaw = shownPictures()
        val decodedRaw = decodedPictures()
        if (shownRaw < 0L || decodedRaw < 0L) {
            // 媒体尚未给出统计：先当作基线，不误判
            return
        }
        val shown = shownRaw
        val decoded = decodedRaw
        if (wdShown >= 0 && shown > wdShown) {
            if (pendingRecovery != null || pipMachine.currentPhase() == PlaybackPhase.RECOVERING_VIDEO ||
                pipMachine.currentPhase() == PlaybackPhase.RESTORING_SURFACE
            ) {
                markVideoRecovered("vlc-frames", shown, decoded)
            } else {
                wdShown = shown
                wdDecoded = decoded
                wdPosition = pos
                if (recoveryPolicy.recordCount() > 0) recoveryPolicy.onHealthy()
            }
        }
        val sample = DetectionSample(
            playing = true,
            buffering = _state.value.buffering,
            ended = ended,
            positionMs = pos,
            decodedFrames = decoded,
            renderedFrames = shown,
            surfaceValid = true,
            surfaceGen = surfaceEpoch,
            decoderHealthy = true,
            codecError = false,
            consecutiveDroppedFrames = 0,
            inPipOrRecovering = pipMachine.currentPhase().inPipFlow || pendingRecovery != null,
            nowMs = now
        )
        val cause = blackDetector.onSample(sample)
        when (cause) {
            BlackScreenCause.OUTPUT_LOST -> requestRecovery("vlc-output-lost")
            BlackScreenCause.DECODER_STALL -> requestRecovery("vlc-decoder-stall")
            BlackScreenCause.NONE -> {
                if (wdShown < 0) wdShown = shown
                if (wdDecoded < 0) wdDecoded = decoded
                if (wdPosition < 0) wdPosition = pos
            }
            else -> { /* 暂停 / 播完 / 缓冲：不误判 */ }
        }
    }

    private fun stopWatchdog() {
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        pendingRecovery = null
        recoveryRunId++
        wdShown = -1L
        wdDecoded = -1L
        wdPosition = -1L
        wdStall = 0
        blackDetector.reset()
    }

    /** 供 UI 在 PiP 进出 / 回到前台时主动确认一次画面（内部会按需自愈） */
    fun setHostResumed(on: Boolean) { hostResumed = on }

    private fun findVideoSurface(v: View): SurfaceView? {
        if (v is SurfaceView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findVideoSurface(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun findTextureView(v: View): TextureView? {
        if (v is TextureView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findTextureView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /**
     * 渲染 surface 是否「真的可用」：libVLC 的 AWindow#setSurface 要求
     * surface.isValid()（并且该 slot 的 native Surface 仍为空）才登记，
     * 否则会把新 surface 静默吞掉 —— 这正是「进度在走、Event.Vout 已触发、画面全黑」的来源。
     * 因此必须等到 isValid 且已有真实尺寸再 attach，让登记走确定路径。
     */
    private fun surfaceReady(): Boolean {
        if (!attached) return false
        val tv = videoTextureView
        if (tv != null) {
            return runCatching { tv.isAvailable && tv.width > 0 && tv.height > 0 }
                .getOrDefault(false)
        }
        val sv = videoSurfaceView ?: return false
        return runCatching {
            val s = sv.holder?.surface
            s != null && s.isValid && sv.width > 0 && sv.height > 0
        }.getOrDefault(false)
    }

    /** 取消「等 surface」的轮询 */
    private fun cancelSurfaceWait() {
        surfaceWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        surfaceWaitRunnable = null
        surfaceWaitGen++
    }

    /**
     * 等视频渲染 surface 真正就绪后执行 [action]（事件驱动：每帧轮询真实状态，不是死等固定延时）。
     * 最长等 [timeoutMs]；超时也照常执行，避免极端情况下卡住播放（后续 ensureVideoOut 兜底）。
     */
    private fun withReadySurface(timeoutMs: Long, action: () -> Unit) {
        cancelSurfaceWait()
        val gen = surfaceWaitGen
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val poll = object : Runnable {
            override fun run() {
                if (gen != surfaceWaitGen) return
                if (surfaceReady() || SystemClock.elapsedRealtime() >= deadline) {
                    surfaceWaitRunnable = null
                    surfaceWaitGen++
                    action()
                    return
                }
                mainHandler.postDelayed(this, 32L)
            }
        }
        surfaceWaitRunnable = poll
        mainHandler.post(poll)
    }

    /**
     * 镜像：对视频 TextureView 做 View 层 scaleX(-1)。
     * 实测两条路都无效：Compose graphicsLayer / SurfaceView.scaleX 对 VLC 的独立
     * Surface 不生效；video-filter=transform 在 Android vout（含强制软解）下也被绕过。
     * TextureView 是普通 View，走 View.draw 变换，scaleX(-1) 一定生效。
     * 字幕 SurfaceView 不翻转，保持可读。
     */
    fun applyMirror(on: Boolean = mirror) {
        val target = if (on) -1f else 1f
        if (turboActive) {
            runCatching { turboTextureView?.scaleX = target }
            return
        }
        val v: View? = videoTextureView ?: attachedLayout?.let { findTextureView(it) }
            ?: videoSurfaceView
        try {
            if (v != null && v.scaleX != target) { v.scaleX = target; v.invalidate() }
        } catch (_: Throwable) {}
    }

    /**
     * 画中画小窗必须持续有画面：禁止任何 :no-video 挂起/释放播放器。
     * v3.40：进入 PiP 不停止视频解码、不切 :no-video；只确认当前 Surface 仍绑定，
     * 无效时进入等待状态由看门狗继续巡检，绝不发起盲目的 reopen。
     */
    fun setPipActive(on: Boolean) {
        pipActive = on
        if (!on) return
        hostResumed = true
        cancelRestore()
        if (turboActive) {
            backgroundSuspended = false
            videoDisabled = false
            turbo?.setVideoActive(!audioOnly)
            val core = turbo
            val bound = ensureTurboSurfaceBound("pip-active")
            if (bound && core != null && core.isPlaying() && !core.hasValidOutputSurface()) {
                // 只有在 Surface 有效、解码器没绑上时补一次；不打断正常出帧
                core.reassertOutput()
            }
            return
        }
        if (backgroundSuspended || videoDisabled || mediaOpenedNoVideo) {
            backgroundSuspended = false
            videoDisabled = false
            scheduleRestore()
        } else {
            ensureVlcSurfaceBound("pip-active")
        }
    }

    fun detach() {
        cancelSurfaceWait()
        cancelVlcSettle()
        cancelRestore()
        stopWatchdog()
        pendingRecovery = null
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        pipMachine.onUserOperation()
        if (turbo != null) {
            // 离开播放页：只停视频解码，音频继续；旧 Texture Surface 等解码器解绑后再 release
            val epoch = nextSurfaceEpoch()
            turboLastBoundEpoch = epoch
            val oldTex = turboTextureSurface
            turboTextureSurface = null
            turbo?.setSurface(null, mirror, epoch) { oldTex?.let { runCatching { it.release() } } }
            turbo?.setVideoActive(false)
            turboSurfaceGen++
            turboSurfaceRef = null
            turboSurfaceControlRef = null
            turboView = null
            turboSurfaceView = null
            turboTextureView = null
        } else {
            turboTextureSurface?.let { runCatching { it.release() } }
            turboTextureSurface = null
        }
        try { player.detachViews() } catch (_: Throwable) {}
        unhookSurface()
        vlcSurfaceValid = false
        vlcSurfaceRef = null
        attached = false
        attachedLayout = null
        videoSurfaceView = null
        videoTextureView = null
        if (!pipMachine.isInPipFlow()) pipMachine.resetToNormal()
    }

    /**
     * 主动确认一次画面（v3.6 legacy 入口，v3.40 统一转给 verifyPipSurface）：
     * 不盲目重建解码器；只有 Surface 无效/代次不匹配/画面确实停滞时才触发逐级恢复。
     */
    fun reassertVideo() {
        verifyPipSurface("reassertVideo")
    }

    /** 进入 PiP 前（MainActivity.enterPip 调用）：切到 ENTERING_PIP，保留当前解码与 Surface。 */
    fun onPipEntering(): Boolean {
        val item = currentItem ?: return false
        if (!item.isVideo || audioOnly) return false
        val g = pipMachine.onEnterPipRequested() ?: return false
        logRecovery("PIP_ENTERING token=${g.taskToken} surface=${if (turboActive) turbo?.surfaceDiagnostics() else vlcSurfaceSummary()}")
        return true
    }

    /** enterPictureInPictureMode 返回 false/抛异常时回滚 ENTERING_PIP，避免状态机卡死。 */
    fun onPipEnterCanceled() {
        if (pipMachine.currentPhase() == PlaybackPhase.ENTERING_PIP) {
            pipMachine.resetToNormal()
            pipActive = false
            logRecovery("PIP enter canceled -> NORMAL_PLAYBACK")
        }
    }

    /** onPictureInPictureModeChanged(true)：PiP 窗口已显示，确认视频输出保持有效。 */
    fun onPipEntered() {
        if (!pipMachine.onPipEntered()) {
            logRecovery("onPipEntered ignored in phase=${pipMachine.currentPhase()}")
            return
        }
        pipActive = true
        hostResumed = true
        backgroundSuspended = false
        cancelRestore()
        setPipActive(true)
        logRecovery("PIP_ACTIVE ${if (turboActive) turbo?.surfaceDiagnostics() else vlcSurfaceSummary()}")
        verifyPipSurface("pip-entered")
        // 必须在 surface 绑定之后捕获 guard，避免 ensureTurboSurfaceBound 递增 surfaceGen/taskToken 把延迟复检作废
        val g = pipMachine.captureGuard()
        mainHandler.postDelayed({
            if (pipMachine.isGuardCurrent(g)) verifyPipSurface("pip-entered+900", g)
        }, 900L)
    }

    /** onPictureInPictureModeChanged(false) 的第一步：进入 EXITING_PIP，开始窗口恢复。 */
    fun onPipExiting(): RecoveryGuard? {
        if (pipMachine.onPipExiting() == null) return null
        logRecovery("PIP_EXITING start")
        pipActive = false
        hostResumed = true
        cancelRestore()
        if (turboActive) {
            val core = turbo
            if (core != null) {
                core.setVideoActive(!audioOnly)
                val bound = ensureTurboSurfaceBound("pip-exit")
                if (bound && core.isPlaying() && core.hasValidSurface() && !core.hasValidOutputSurface()) {
                    core.reassertOutput()
                }
            }
        } else {
            if (backgroundSuspended || mediaOpenedNoVideo || videoDisabled) {
                backgroundSuspended = false
                videoDisabled = false
                scheduleRestore()
            } else {
                ensureVlcSurfaceBound("pip-exit")
                // 不用固定的 900ms reopen：新 Surface 就绪回调 + verify + 看门狗按真实新帧决定是否恢复
            }
        }
        // 关键修复：ensureTurboSurfaceBound / ensureVlcSurfaceBound 可能递增 surfaceGen 与 taskToken，
        // 必须在其之后重新捕获 guard，否则所有延迟确认与随后的 onPipExited(g) 都会被误判过期，
        // 导致 pipMachine 永久卡在 EXITING_PIP 死锁状态。
        val g = pipMachine.captureGuard()
        for ((delay, reason) in listOf(360L to "pip-exit-360", 1100L to "pip-exit-1100")) {
            mainHandler.postDelayed({
                if (!pipMachine.isSessionCurrent(g.sessionId)) return@postDelayed
                if (pipActive) return@postDelayed
                if (pipMachine.isGuardCurrent(g) ||
                    pipMachine.currentPhase() == PlaybackPhase.EXITING_PIP
                ) {
                    verifyPipSurface(reason)
                }
            }, delay)
        }
        return g
    }

    /** 退出 PiP 的最后一步：若期间没有重新进入 PiP，过渡收尾回 NORMAL_PLAYBACK。 */
    fun onPipExited(guard: RecoveryGuard? = null) {
        val targetSession = guard?.sessionId ?: pipMachine.currentSessionId()
        if (!pipMachine.isSessionCurrent(targetSession)) {
            logRecovery("onPipExited ignored: stale session")
            return
        }
        if (pipActive) return
        pipActive = false
        hostResumed = true
        mainHandler.postDelayed({
            if (!pipMachine.isSessionCurrent(targetSession)) return@postDelayed
            if (pipActive) return@postDelayed
            if (pipMachine.currentPhase() == PlaybackPhase.EXITING_PIP) {
                pipMachine.onPipExitSettled(targetSession)
                logRecovery("PIP exit settled -> ${pipMachine.currentPhase()}")
            }
        }, 1_400L)
    }

    /**
     * 确认当前画面是否真的在出帧（非破坏性）：
     *  - 只在 Surface 失效 / 解码器未绑定 / 持续无新帧时才请求恢复；
     *  - 健康时只做 updateVideoSurfaces / applyAspect，不重建解码器、不打断音频。
     */
    fun verifyPipSurface(reason: String, guard: RecoveryGuard? = null) {
        if (guard != null && !pipMachine.isGuardCurrent(guard)) {
            logRecovery("verify skip stale ($reason)")
            return
        }
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        if (turboActive) {
            val core = turbo ?: return
            val bound = ensureTurboSurfaceBound(reason)
            if (bound && core.hasValidSurface()) {
                if (core.isPlaying() && !core.hasValidOutputSurface()) {
                    core.reassertOutput()
                }
                val g = guard ?: pipMachine.captureGuard()
                val base = core.renderedFrames
                val baseDecoded = core.decodedFrames
                mainHandler.postDelayed({
                    if (!pipMachine.isGuardCurrent(g)) return@postDelayed
                    if (!core.isPlaying() || backgroundSuspended) return@postDelayed
                    // 只有解码器确实产出新帧、但渲染帧没动（OUTPUT_LOST）才请求恢复；
                    // 解码器自己没出帧交给看门狗的综合采样，避免慢解码误判。
                    if (core.renderedFrames <= base && core.decodedFrames > baseDecoded &&
                        core.hasValidSurface()
                    ) {
                        logRecovery("verify($reason): decoded ${baseDecoded}->${core.decodedFrames} but rendered=$base")
                        requestRecovery("verify-$reason")
                    }
                }, 1_000L)
            }
            return
        }
        if (!surfaceReady()) {
            // Surface 还没回来：看门狗进入等待状态；这里不盲重开
            logRecovery("verify($reason): vlc surface not ready, wait")
            return
        }
        ensureVlcSurfaceBound(reason)
        val guardNow = guard ?: pipMachine.captureGuard()
        val shown = shownPictures()
        val shownDecoded = decodedPictures()
        if (shown >= 0) {
            val token = ++vlcSettleToken
            vlcSettleWait(surfaceGen, token, pipMachine.currentSessionId(), shown,
                shownDecoded.coerceAtLeast(0L), reason)
        }
        if (guard != null) {
            mainHandler.postDelayed({
                if (pipMachine.isGuardCurrent(guardNow)) {
                    val st = _state.value
                    if (st.playing && !st.buffering && !audioOnly && !backgroundSuspended &&
                        pendingRecovery == null
                    ) {
                        // 仍然没有新帧则由看门狗继续判定；若已经处于 EXITING 超时，主动确认一次
                        if (vlcWaitTicks == 0 && !vlcEnded) {
                            val nowShown = shownPictures()
                            if (nowShown >= 0 && nowShown <= shown && decodedPictures() > 0) {
                                logRecovery("verify($reason): still no frame -> request recovery")
                                requestRecovery("verify-$reason")
                            }
                        }
                    }
                }
            }, 1_200L)
        }
    }

    /**
     * 退到后台（含系统文件选择器）：用 :no-video 重开同一媒体，音频不中断、视频解码彻底停止。
     * 实测：仅 setVideoTrack(-1) 时，surface 被销毁后 VLC 会持续每帧重试创建 vout，
     * 3 秒内即可产生上百条 video output creation failed / no frame!，回前台必然黑屏且发热。
     * 回前台不在这里处理，由 onHostResumed() 统一恢复。
     */
    fun setBackgroundSuspended(on: Boolean) {
        if (on) {
            // PiP 小窗仍可见，绝不能停视频；纯音频条目 / 视频的「纯音频模式」本来就没有视频输出，
            // 也不需要走 :no-video 重开。旧逻辑会先把 backgroundSuspended 置 true，
            // 导致听歌退后台再回来被 onHostResumed() 误重开一次（进度回跳 + 音频打嗝）。
            if (pipActive || pipMachine.isInPipFlow() || audioOnly) return
            val item = currentItem ?: return
            if (!item.isVideo) return
        }
        if (turboActive) {
            // Turbo：只停视频解码，音频继续（两个 extractor 各自独立，互不影响）
            if (backgroundSuspended == on) return
            backgroundSuspended = on
            bgResumeGuardSeq++
            if (on) {
                hostResumed = false
                recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
                recoveryVerifyRunnable = null
                pendingRecovery = null
                pipMachine.onUserOperation()
                wdStall = 0
                wdShown = -1L
                blackDetector.reset()
            }
            turbo?.setVideoActive(!on && !audioOnly)
            return
        }
        if (backgroundSuspended == on) return
        if (!on) {
            // 作废尚未触发的后台进度校准回调，避免恢复后又被旧目标拉走
            bgResumeGuardSeq++
            backgroundSuspended = false
            return
        }
        val item = currentItem ?: return
        if (!item.isVideo) return
        backgroundSuspended = true
        hostResumed = false
        stopWatchdog()
        cancelSurfaceWait()
        val at = resumePosition()
        val wasPlaying = try { player.isPlaying } catch (_: Throwable) { true }
        try { player.stop() } catch (_: Throwable) {}
        releaseMedia()
        currentStartMs = at
        lastKnownPosMs = at
        // v3.31：这次重开的目标位置记成锚点；seek 目标已经被 at 吸收，可以作废
        userSeekTargetMs = -1L
        bgResumeAnchorMs = if (at > 3000L) at else 0L
        // 无论目标是否 >3s 都推进代次，旧一轮挂在 0.6/1.5/3.2s 的回调立即失效
        val guardSeq = ++bgResumeGuardSeq
        try {
            val media = openMedia(item, soft = softwareRetry || settings.forceSoftware, forceNoVideo = true)
            currentMedia = media
            player.media = media
            if (wasPlaying) {
                player.play()
                armBackgroundResumeGuard(item, at, guardSeq)
            }
        } catch (_: Throwable) {}
    }

    /**
     * v3.31：后台 :no-video 重开后核对进度。
     * `:start-time` 在 mkv / webm / 无索引容器上可能被忽略，导致音频模式一退桌面就从 0 重播
     * （reopen() 里有 verifyStartMs 兜底，但后台挂起这条路径过去没有）。
     * 不依赖 UI 的 onPlayingReady：引擎自己在 0.6 / 1.5 / 3.2 秒各核对一次，
     * 仅当明显比目标更早时补一次 setTime，正常起播（位置≈目标）完全不受影响。
     */
    private fun armBackgroundResumeGuard(item: MediaItem, target: Long, seq: Int) {
        if (target <= 3000L) return
        for (delayMs in longArrayOf(600L, 1500L, 3200L)) {
            mainHandler.postDelayed({
                if (seq != bgResumeGuardSeq) return@postDelayed
                if (currentItem?.id != item.id || !backgroundSuspended) return@postDelayed
                val now = try { player.time } catch (_: Throwable) { return@postDelayed }
                if (now + 3000L < target) {
                    runCatching { player.setTime(target) }
                }
            }, delayMs)
        }
    }

    /**
     * 从后台 / 系统文件选择器返回前台：只在非 PiP 流程时调用。
     * v3.40：不再无条件 setVideoActive/reassert 造成重复重建；进入等待状态后
     * 由 Surface 监管 + 看门狗在真实新帧出现时判定成功。
     */
    fun onHostResumed() {
        hostResumed = true
        bgResumeGuardSeq++
        if (turboActive) {
            backgroundSuspended = false
            turbo?.setVideoActive(!audioOnly)
            mainHandler.post { if (turboActive) applyTurboAspect() }
            if (!audioOnly) {
                val g = pipMachine.captureGuard()
                mainHandler.postDelayed({
                    if (pipMachine.isGuardCurrent(g) && turboActive && !backgroundSuspended &&
                        turbo?.isPlaying() == true && turbo?.hasValidOutputSurface() != true
                    ) {
                        ensureTurboSurfaceBound("hostResumed")
                        if (turbo?.hasValidSurface() == true) turbo?.reassertOutput()
                    }
                }, 320L)
            }
            return
        }
        if (!backgroundSuspended && restoreRunnable == null) {
            if (!audioOnly && currentItem?.isVideo == true) ensureVlcSurfaceBound("hostResumed")
            return
        }
        backgroundSuspended = false
        scheduleRestore()
        scheduleVideoRestore("resume")
    }

    /**
     * 恢复视频输出（v3.10）。
     * 场景：音频模式↔视频、后台挂起回前台、镜像切换回普通渲染。
     * 这些路径都会让 vout 被销毁，`videoDisabled` 状态也可能过期；
     * 这里统一做「补轨 → 重贴 surface/比例 → 900ms 校验 → 仍黑就保留进度重开」。
     */
    fun scheduleVideoRestore(reason: String) {
        if (turboActive) return
        val item = currentItem ?: return
        if (!item.isVideo) return
        if (audioOnly || backgroundSuspended) return
        val at = resumePosition()
        val seqAt = playSeq
        val guard = pipMachine.captureGuard()
        // v3.20：同样改用「调度之后的帧增量」。旧写法 shownPictures() > 0 对
        // 「先播过一段再切音频/进小窗」的会话 100% 为真，黑屏永远不会被发现。
        val shownBaseAt = shownPictures()
        mainHandler.postDelayed({
            if (currentItem?.id != item.id) return@postDelayed
            if (audioOnly || backgroundSuspended) return@postDelayed
            if (!pipMachine.isGuardCurrent(guard)) return@postDelayed
            applyVideoState()
            runCatching { player.updateVideoSurfaces() }
            applyAspect()
        }, 100L)
        mainHandler.postDelayed({
            if (currentItem?.id != item.id) return@postDelayed
            if (audioOnly || backgroundSuspended) return@postDelayed
            if (seqAt != playSeq) return@postDelayed
            if (!pipMachine.isGuardCurrent(guard)) return@postDelayed
            // ① 这条媒体是用 :no-video 打开的（纯音频 / 后台挂起）→ 视频输出压根没建过，
            //    setVideoTrack 救不回来，必须带视频重开一次。
            if (mediaOpenedNoVideo) {
                dlog("videoRestore(${reason}): media has no video → reopen with video")
                reopen(atMs = if (at > 0) at else currentStartMs, rebindSurface = true)
                return@postDelayed
            }
            if (!runCatching { player.isPlaying }.getOrDefault(false)) return@postDelayed
            if (decodedPictures() <= 0) return@postDelayed
            if (shownPictures() > shownBaseAt) return@postDelayed
            dlog("videoRestore(${reason}): still black → reopen")
            reopen(atMs = if (at > 0) at else currentStartMs, rebindSurface = true)
        }, 900L)
    }

    /**
     * 防抖调度：回前台、导入字幕都走这里，只会执行一次
     * 「等 surface 就绪 → 重绑 → 保留进度重开」（复用统一视频输出机制）。
     * openMedia 会在媒体打开前把 extraSubtitle / 同名 SRT 挂成 slave，字幕轨一定可用。
     */
    private fun scheduleRestore(attempt: Int = 0) {
        restoreRunnable?.let { mainHandler.removeCallbacks(it) }
        // v3.12：记下调度时的播放代次。回前台后用户可能马上操作（比如立刻关掉音频模式），
        // 那次操作已经 reopen 过（playSeq 变了），这里就不能再拿一个「刚重开、time=0」
        // 的进度去覆盖一次 —— 那会表现为「偶发从 0 开始播」。
        val seqAt = playSeq
        val restoreGuard = pipMachine.captureGuard()
        val r = Runnable {
            restoreRunnable = null
            if (seqAt != playSeq) return@Runnable
            if (!pipMachine.isGuardCurrent(restoreGuard)) return@Runnable
            if (currentItem == null || attachedLayout == null) return@Runnable
            backgroundSuspended = false
            videoDisabled = false
            savedVideoTrack = -1
            reopen(atMs = resumePosition(), rebindSurface = true)
        }
        restoreRunnable = r
        mainHandler.postDelayed(r, 120L)
    }

    private fun cancelRestore() {
        restoreRunnable?.let { mainHandler.removeCallbacks(it) }
        restoreRunnable = null
    }

    /** 视频/音频模式与后台状态统一在这里落地 */
    private fun applyVideoState() {
        if (currentItem?.isVideo != true) return
        if (backgroundSuspended) return   // 后台已切 :no-video，不要再动视频轨
        val disable = audioOnly
        if (disable && !videoDisabled) {
            try { savedVideoTrack = player.videoTrack } catch (_: Throwable) { savedVideoTrack = -1 }
            runCatching { player.setVideoTrack(-1) }
            videoDisabled = true
        } else if (!disable && videoDisabled) {
            val id = if (savedVideoTrack >= 0) savedVideoTrack
                     else videoTracks().firstOrNull { it.id >= 0 }?.id ?: 0
            runCatching { player.setVideoTrack(id) }
            videoDisabled = false
            val l = attachedLayout
            if (l != null && !attached) {
                runCatching { bindViews(l) }
            }
            // v3.9：切回视频轨后 vout 需要重新建立。这里立刻补一次 surface + 比例，
            // 400ms 后仍不出帧就走上层自愈（否则就是用户遇到的「切回视频概率黑屏」）。
            // v3.20：判据必须是「本次切换之后的帧数增量」，不能用累计值 > 0 ——
            // 切音频之前画面已经播过，累计值恒 > 0，会把黑屏误判成正常。
            val genAt = surfaceGen
            val itemAt = currentItem
            val shownBaseAt = shownPictures()
            mainHandler.postDelayed({
                if (currentItem?.id != itemAt?.id) return@postDelayed
                if (audioOnly || backgroundSuspended) return@postDelayed
                runCatching { player.updateVideoSurfaces() }
                applyAspect()
            }, 120L)
            mainHandler.postDelayed({
                if (currentItem?.id != itemAt?.id) return@postDelayed
                if (audioOnly || backgroundSuspended) return@postDelayed
                if (genAt != surfaceGen) return@postDelayed
                if (!runCatching { player.isPlaying }.getOrDefault(false)) return@postDelayed
                if (decodedPictures() <= 0) return@postDelayed
                if (shownPictures() > shownBaseAt) return@postDelayed
                // 切换之后没有新帧上屏 → 典型 vout 丢失，直接重贴/按需重开
                reassertVideo()
            }, 700L)
        }
    }

    // ---------- 打开媒体 ----------
    private fun openMedia(item: MediaItem, soft: Boolean, forceNoVideo: Boolean = false): Media {
        // v3.22 根因修复：libVLC 3.6 的 Java/native 层都没有 content:// access 模块
        // （AAR 中无 "content://" 字符串），把 content:// Uri 直接传给 Media() 只会永远 opening。
        // v3.21 的「恢复链路」恰恰跳过 afd 改传 Uri，一进恢复就必然黑屏，再被看门狗反复重启。
        // 现在任何档位都先拿 AssetFileDescriptor，按 declaredLength 选可 seek 的构造器：
        //   >=0 → fd + offset + length；-1 → 裸 fd（VLC 用 lseek 自己量长度，可回读尾部 moov）。
        val quickTime = MediaFormats.isQuickTime(context, item)
        var afd: AssetFileDescriptor? = null
        try { afd = context.contentResolver.openAssetFileDescriptor(Uri.parse(item.uri), "r") }
        catch (_: Throwable) {}
        val readablePath = item.path.isNotEmpty() && File(item.path).canRead()
        val media = when {
            quickTime && readablePath -> Media(libVLC, item.path)
            afd != null && afd.declaredLength >= 0 -> Media(libVLC, afd)
            afd != null -> Media(libVLC, afd.parcelFileDescriptor.fileDescriptor)
            readablePath -> Media(libVLC, item.path)
            else -> Media(libVLC, Uri.parse(item.uri))
        }
        currentAfd = afd
        // v3.6：冷门编码自动软解。命中（VP9/VP8/AV1/VC-1/MPEG-4、OGG/Vorbis/Opus/WMA/APE/DTS…）
        // 就直接关掉硬解，不用用户去设置里手动勾「强制软件解码」；未命中的片完全走原硬解路径。
        val autoSoftName = if (settings.autoSoftDecode) CodecProbe.riskyCodecName(context, item) else null
        val autoSoft = autoSoftName != null
        if (autoSoft) {
            softwareRetry = true   // 让后续自愈 / 重开也保持在软解，不会再弹回硬解
            _state.value = _state.value.copy(decodeMode = I18n.l("软解·自动 $autoSoftName"))
        }
        val softAll = soft || autoSoft || sessionWantsSoftware()
        // 自定义内核「软件解码」必须真正落到 avcodec-hw=none；旧逻辑只认 forceSoftware，
        // 导致 decodeMode=1 时仍建立 MediaCodec 硬解，且标签与实际行为不一致。
        val estimatedBps = if (item.duration > 0 && item.size > 0) item.size * 8_000L / item.duration else 0L
        val highLoad = item.size >= 200L * 1024 * 1024 || estimatedBps > 20_000_000L
        // v3.17：硬件加速四档（仅 libVLC 内核；Turbo 直出固定是 MediaCodec→Surface）
        //   0 自动      —— 交给 libVLC 按编码自动选，等价旧行为
        //   1 禁用      —— 强制 none，等同纯软解
        //   2 解码加速  —— 强制 MediaCodec 解码，但不走 Direct Rendering（画面经一次拷贝）
        //   3 完全加速  —— MediaCodec + Direct Rendering（零拷贝直出到 Surface）
        val hwLevel = settings.hwAccelLevel.coerceIn(0, 3)
        // stage 1 才固定走 ffmpeg 软解；stage 0 保持 MediaCodec 硬解（10bit HEVC 软解必卡）。
        val recoverySoft = quickTime && movStage > 0
        val hwBase = settings.hardwareDecode && !settings.forceSoftware && !softAll && !recoverySoft
        val hw = hwBase && hwLevel != 1
        val forceHw = hw && (hwLevel == 2 || hwLevel == 3)
        media.setHWDecoderEnabled(hw, forceHw)
        if (hw && hwLevel == 2) {
            media.addOption(":avcodec-hw=mediacodec")
            // 关掉 Direct Rendering：部分机型 DR 与字幕/镜像叠加会丢帧，这里做“保守解码加速”
            media.addOption(":mediacodec-dr=0")
        } else if (hw && hwLevel == 3) {
            media.addOption(":avcodec-hw=mediacodec")
            media.addOption(":mediacodec-dr")
        }
        media.addOption(":no-video-title-show")
        // v3.21：在线解析播放 —— 防盗链 Referer / UA + 流畅度参数（仅对 http(s) 源生效）
        if (item.uri.startsWith("http", true)) {
            media.addOption(":network-caching=3000")
            media.addOption(":http-reconnect")
            media.addOption(":clock-jitter=0")
            media.addOption(":clock-synchro=0")
            media.addOption(":no-input-fast-seek")
            if (networkReferer.isNotEmpty()) media.addOption(":http-referrer=$networkReferer")
            if (networkUserAgent.isNotEmpty()) media.addOption(":http-user-agent=$networkUserAgent")
        }
        media.addOption(":sub-autodetect-fuzzy=3")
        media.addOption(":freetype-rel-fontsize=${(620f / settings.subtitleSize.coerceIn(12, 80)).toInt().coerceIn(8, 48)}")
        media.addOption(":freetype-color=${settings.subtitleColor and 0xFFFFFF}")
        media.addOption(":freetype-background-opacity=${settings.subtitleBg}")
        media.addOption(":sub-margin=${settings.subtitleMargin}")
        if (settings.skipLoopFilter) media.addOption(":avcodec-skiploopfilter=4")
        if (softAll || settings.forceSoftware || hwLevel == 1 || recoverySoft) {
            media.addOption(":avcodec-hw=none")
            // 软解统一开 ffmpeg 快速解码（跳过非必要规范检查），显著降低高码率片的解码耗时
            media.addOption(":avcodec-fast")
            // 全核解码：软解 4K 高码率时线程数直接决定能不能跟上
            media.addOption(":avcodec-threads=0")
            // 超高码率/超大文件：跳环路滤波是 H.264 软解最大的一笔性能收益
            if (highLoad) media.addOption(":avcodec-skiploopfilter=4")
        }
        if (quickTime) {
            // 从第一次起播就用 avformat demux：VLC 自带 mp4 demux 对 ftyp qt  / 尾部 moov /
            // hvc1 的样本表兼容性差，avformat 走可 seek 的 fd access 能直接读到文件尾索引。
            // 注意 avformat-format 是 mux 专用选项，传进来只会产生 unknown-option 警告，已移除。
            media.addOption(":demux=avformat")
            media.addOption(":no-input-fast-seek")
            media.addOption(":clock-jitter=0")
            media.addOption(":clock-synchro=0")
            media.addOption(":file-caching=1500")
            if (movStage > 0) {
                // 唯一一次降级：硬解明确失败 / 起播超时后，ffmpeg 全核软解 + 大缓存 + 丢帧 +
                // 跳环路滤波，专治高码率 4K60/10bit 解码跟不上导致的「有声无画 / 极卡」。
                media.addOption(":avcodec-fast")
                media.addOption(":avcodec-threads=0")
                media.addOption(":file-caching=3000")
                media.addOption(":network-caching=3000")
                media.addOption(":drop-late-frames")
                media.addOption(":avcodec-skiploopfilter=4")
            }
        }
        if (currentStartMs > 0) media.addOption(":start-time=${currentStartMs / 1000}")

        // 大体积 / 高码率片自适应：加大缓存、跳环路滤波、允许丢帧，
        // 避免解码跟不上导致的卡顿、黑屏与 vout 反复重建
        val large = item.size >= 200L * 1024 * 1024
        if (large) {
            media.addOption(":file-caching=1500")
            media.addOption(":network-caching=3000")
            media.addOption(":avcodec-skiploopfilter=4")
            media.addOption(":drop-late-frames")
            media.addOption(":clock-jitter=0")
            media.addOption(":clock-synchro=0")
        } else {
            // QuickTime 的 moov 常在尾部，缓存太小会在索引就绪前反复饿死 demux；
            // 这里保证不被上面的通用值覆盖（同名选项后者生效）。
            val cache = if (quickTime) maxOf(1500, settings.cacheMs) else settings.cacheMs
            media.addOption(":file-caching=$cache")
        }
        // 软解档固定 3s 缓存：10bit 高码率片解码耗时长，缓存不足会持续卡顿。
        if (quickTime && movStage > 0) media.addOption(":file-caching=3000")
        // 无索引音频（MP3 等）用 fast-seek 会让起始位置跳转失准；视频仍保留以降低卡顿。
        // v3.20：QuickTime 例外，尾部 moov 与 fast-seek 冲突，见上方 :no-input-fast-seek。
        if (item.isVideo && !quickTime) media.addOption(":input-fast-seek")
        // 镜像由 TextureView 的 View 层翻转实现（bindViews 按 mirror 选渲染层），
        // 不再走 VLC 滤镜链：Android vout 下滤镜被绕过，且软解会拖慢高码率片。
        // 纯音频模式 / 后台省电：直接从源头不创建视频解码器（最省电，且不会重试 vout）。
        // 画中画期间禁止挂起，否则小窗循环重播会变纯音频而黑屏。
        val noVideo = audioOnly || forceNoVideo || (backgroundSuspended && !pipActive)
        if (noVideo) {
            media.addOption(":no-video")
            if (item.isVideo) videoDisabled = true   // 关键：让 applyVideoState 知道视频轨是关的
        } else if (item.isVideo) {
            videoDisabled = false                    // 正常开视频：清掉上一次纯音频留下的脏状态
        }
        mediaOpenedNoVideo = noVideo && item.isVideo

        // 外挂字幕：去重后以高优先级 slave 加入，全部放在 media 打开之前
        val subs = linkedSetOf<String>()
        if (settings.subtitleAutoMatch && item.subtitle.isNotEmpty())
            prepareSubtitle(item.subtitle)?.let { subs.add(it) }
        extraSubtitle?.let { prepareSubtitle(it)?.let { p -> subs.add(p) } }
        subs.forEach { p ->
            runCatching {
                media.addSlave(IMedia.Slave(
                    IMedia.Slave.Type.Subtitle, 4, Uri.fromFile(File(p)).toString()
                ))
            }
        }
        return media
    }

    private fun prepareSubtitle(path: String): String? = try {
        val f = File(path)
        if (!f.canRead() || f.length() == 0L) null
        else if (f.absolutePath.startsWith(context.filesDir.absolutePath)) f.absolutePath
        else {
            val dir = File(context.filesDir, "subtitles").apply { mkdirs() }
            val out = File(dir, "auto_" + f.name.replace(Regex("[^a-zA-Z0-9._\\-]"), "_"))
            if (!out.exists() || out.length() != f.length()) f.copyTo(out, true)
            out.absolutePath
        }
    } catch (_: Throwable) { null }

    fun play(item: MediaItem, startMs: Long = 0L, extraSub: String? = null) {
        wantPlaying = true
        lastErrorWasRecovery = false
        vlcEnded = false
        val session = usbSession
        if (session != null) {
            if (item.isVideo) {
                if (session.active || session.isBusy()) {
                    usbActive = false
                    usbDurationMs = 0L
                    session.stop("切换到视频播放")
                }
            } else if (usbControllerRef?.isEnabledPref() == true) {
                if (session.start(item, startMs)) return
                usbActive = false
            } else if (session.active || session.isBusy()) {
                usbActive = false
                usbDurationMs = 0L
                session.stop("开关已关闭")
            }
        }
        cancelRestore()
        if (item.isVideo) {
            doPlay(item, startMs, extraSub)
            return
        }
        // v3.18：音频在播放页内做一次「能不能打开」的快速判定（几十毫秒），
        // 只有确实打不开/没有音轨才显示错误；判定通过立刻正常起播。
        // 这样既不会再出现「正常音频点不动」，也不会把损坏文件丢给 libVLC 卡死播放页。
        val token = ++audioCheckToken
        _state.value = _state.value.copy(
            opening = true, buffering = true, error = null,
            time = startMs,
            length = if (item.duration > 0) item.duration else _state.value.length
        )
        Thread {
            val err = runCatching { MediaGuard.checkAudio(context, item) }.getOrNull()
            mainHandler.post {
                if (token != audioCheckToken) return@post
                if (err == null) {
                    doPlay(item, startMs, extraSub)
                } else {
                    currentItem = item
                    sessionActive = false
                    runCatching { player.stop() }
                    _state.value = _state.value.copy(
                        opening = false, buffering = false, playing = false,
                        error = err, time = 0L
                    )
                }
            }
        }.start()
    }

    /**
     * 统一的播放入口。
     *
     * 视频必须走 [startVideoOutput]：只有等渲染 surface 真正可用之后再 attachViews + 打开媒体，
     * 才能绕开 libVLC AWindow 那条「surface 还没建好就开始等待回调」的脆弱时序
     * （音频 → 视频切换时它会把新 surface 静默吞掉，Event.Vout 照触发、进度照走、画面全黑，
     *  而且会污染后续所有视频，只能重启 App 才恢复）。
     */
    private fun doPlay(item: MediaItem, startMs: Long, extraSub: String?) {
        cancelSurfaceWait()
        sessionActive = true
        sessionMode = settings.decodeMode
        turboFallback = false
        if (!item.isVideo) armAudioOpenGuard(item)
        // 不要在后台循环重播时清掉挂起标志：回前台要靠它触发画面恢复
        val sameItem = currentItem?.id == item.id && currentItem?.type == item.type
        // 单文件循环 / 重新播放同一片时保留手动导入的字幕，避免字幕轨突然消失
        val keptSub = extraSub ?: if (sameItem) extraSubtitle else null
        if (turboActive || turbo != null) {
            runCatching { turbo?.release() }
            turbo = null
            turboActive = false
            turboSurfaceGen++
            turboSurfaceRef = null
        }
        val seq = ++playSeq
        repairBudget = 0
        lastRepairAt = 0L
        stopWatchdog()
        // v3.40：新的播放会话——作废旧会话全部延迟恢复任务；若仍在 PiP 窗口内
        //（例如 PiP 中 Turbo 降级到 libVLC），状态机保持在 PIP_ACTIVE。
        pipMachine.newPlaybackSession()
        if (pipActive) pipMachine.onPipEntered()
        vlcEnded = false
        lastErrorWasRecovery = false
        turboLayoutRebuildTried = false
        turboWaitTicks = 0
        vlcWaitTicks = 0
        turboSurfaceInvalidSinceMs = 0L
        vlcSurfaceInvalidSinceMs = 0L
        turboSurfaceRef = null
        turboSurfaceControlRef = null
        turboLastBoundEpoch = 0L
        recoveryPolicy.resetSession()
        blackDetector.reset()
        // 立刻 stop 掉上一条（音频时用户点了视频要马上静音），后续打开交给 startVideoOutput
        try { player.stop() } catch (_: Throwable) {}
        currentItem = item
        // v3.32：后台从通知栏把「视频」切到「纯音频」时，旧视频留下的挂起标记必须清掉，
        // 否则回前台会误走 scheduleRestore() 把正在听的音频重开一次。视频切视频保留标记。
        if (!item.isVideo) backgroundSuspended = false
        currentStartMs = startMs
        lastKnownPosMs = startMs
        verifyStartMs = 0L
        pendingSeekMs = if (startMs > 3000) startMs else 0L
        // v3.31：换条目 / 重新起播，旧的 seek 目标与后台锚点一律作废
        userSeekTargetMs = -1L
        bgResumeAnchorMs = 0L
        bgResumeGuardSeq++
        extraSubtitle = keptSub
        softwareRetry = false
        // 同条目重开（单文件循环 / 降级重开 / 回前台）保留已定的档位；只有换条目归零。
        if (!sameItem) movStage = 0
        cancelVideoOpenGuard()
        seekGuardSeq++
        seekSoftOnce = false
        videoDisabled = false
        savedVideoTrack = -1
        // 只在 stage 0 挂一次起播看门狗；降级后永久取消，杜绝反复重启造成的卡顿。
        // v3.28：本条目要走 Turbo 时不挂 —— 这条看门狗是给 libVLC 链路用的，Turbo 的
        // prepare 最长 3.5s，看门狗 2.8s 就触发会在 Turbo 还没出结果时把 libVLC 软解拉起来，
        // 两条内核同时抢 Surface。Turbo 失败回退到 libVLC 后会重新走 doPlay，那时再挂。
        if (item.isVideo && !audioOnly && movStage == 0 &&
            !wantTurbo(item) && MediaFormats.isQuickTime(context, item)
        ) armVideoOpenGuard(item)
        _state.value = State(
            opening = true, buffering = true,
            decodeMode = decodeLabel(),
            length = item.duration, time = startMs,
            audioOnly = audioOnly, mirror = mirror,
            // v3.19：必须沿用当前代次。原来这里重置为 0，切换内核刚 +1 又被抹回去，
            // Compose 的 key(mirror, gen) 来回重建渲染层，最终 attach 与 detach 交错 → 黑屏卡死。
            kernelGen = _state.value.kernelGen
        )
        if (item.isVideo && !audioOnly) {
            if (wantTurbo(item)) { startTurbo(seq, item, startMs); return }
            startVideoOutput(seq, item, startMs, rebind = true)
            return
        }
        // 音频 / 纯音频模式：不需要 surface，直接开媒体
        runCatching { openAndPlay(item, startMs, soft = false) }
            .onFailure { e ->
                _state.value = _state.value.copy(
                    opening = false, buffering = false,
                    error = I18n.l("打开失败", "Open failed") + ": " + (e.message ?: I18n.l("未知错误", "Unknown error"))
                )
            }
    }

    /**
     * 视频输出的唯一启动路径（v3.5 统一机制）。
     *
     * 顺序：等 surface 真正就绪 → 重绑渲染 view（必须在 surface 有效之后，AWindow 才会登记）
     *      → 打开媒体并 play → 出画面校验（[ensureVideoOut]）。
     * 全部由真实状态驱动，没有任何「猜时间」的固定延时。
     */
    private fun startVideoOutput(
        seq: Int,
        item: MediaItem,
        atMs: Long,
        rebind: Boolean,
        pauseWhenReady: Boolean = false
    ) {
        // v3.19：Turbo → libVLC 时，旧 layout 上挂的是 Turbo 的 SurfaceView，
        // surfaceReady() 依赖 libVLC 的 videoSurfaceView，未重绑前永远是 false，
        // 会白等满 SURFACE_WAIT_MS（1.5s 黑屏）。需要重绑就先绑再等。
        if (rebind && seq == playSeq) {
            attachedLayout?.let { layout ->
                runCatching { player.stop() }
                runCatching { bindViews(layout) }
            }
        }
        withReadySurface(SURFACE_WAIT_MS) {
            if (seq != playSeq) return@withReadySurface
            if (currentItem?.id != item.id || currentItem?.type != item.type) return@withReadySurface
            val layout = attachedLayout
            if (layout != null && !attached) {
                try { player.stop() } catch (_: Throwable) {}
                bindViews(layout)
            }
            currentStartMs = atMs
            runCatching { openAndPlay(item, atMs, soft = softwareRetry || settings.forceSoftware) }
                .onFailure { e ->
                    _state.value = _state.value.copy(
                        opening = false, buffering = false,
                        error = I18n.l("打开失败", "Open failed") + ": " + (e.message ?: I18n.l("未知错误", "Unknown error"))
                    )
                    return@withReadySurface
                }
            if (pauseWhenReady || !wantPlaying) runCatching { player.pause() }
            ensureVideoOut(seq)
            startWatchdog(seq)
        }
    }

    /** 打开媒体并开始播放（唯一实现，所有路径复用，避免各处再写一套） */
    private fun openAndPlay(item: MediaItem, atMs: Long, soft: Boolean) {
        currentStartMs = atMs
        vlcEnded = false
        releaseMedia()
        val media = openMedia(item, soft = soft)
        currentMedia = media
        player.media = media
        player.play()
    }

    /**
     * 出画面校验（v3.5 统一自愈机制）。
     *
     * libVLC 把「视频输出建起来了」(Event.Vout) 与实际「画面真的在显示」分开两件事：
     * 黑屏时 Vout 事件照样触发、progress 照走、video output creation failed 还是 0。
     * 唯一可信的判据是媒体统计里的 displayedPictures（vout 真正显示的帧数）。
     * 起播 900ms 后开始采样：若「确实在播且已解出视频帧」但 displayedPictures 仍为 0，
     * 说明画面没落到可见 surface 上，走一次 vout 重建；若还没解出帧（起播慢 / 文件不支持）
     * 则最多再等 4×320ms，绝不误触发重建。
     */
    private fun ensureVideoOut(seq: Int) {
        mainHandler.postDelayed({ checkVideoOut(seq, 0) }, 900L)
    }

    private fun checkVideoOut(seq: Int, attempt: Int) {
        if (seq != playSeq) return
        val item = currentItem ?: return
        if (!item.isVideo || audioOnly || backgroundSuspended) return
        val stats = runCatching { currentMedia?.stats }.getOrNull()
        val shown = stats?.displayedPictures ?: -1
        val decoded = stats?.decodedVideo ?: -1
        if (shown > 0) return                       // 有画面，正常
        val playing = _state.value.playing || runCatching { player.isPlaying }.getOrDefault(false)
        if (attempt < 4 && (!playing || decoded <= 0)) {
            // 还没起播、或还没解出任何视频帧：再等一会儿，别急着判定黑屏
            mainHandler.postDelayed({ checkVideoOut(seq, attempt + 1) }, 320L)
            return
        }
        // decodedVideo==0 说明解码器根本没出过帧（文件不支持 / 坏文件），这不是 vout 的问题，
        // 重建视频输出也没用。v3.22：不再从这里触发任何链路切换，由起播看门狗单点决策。
        if (decoded <= 0) return
        // v3.6：先用轻量自愈（保留进度重开），仍无效由看门狗升级为彻底重建
        softRepair("ensure")
    }

    /**
     * 保留当前进度重新打开（字幕/镜像/音频模式/回前台等选项变化时使用）。
     * 视频统一走 [startVideoOutput]（等 surface 就绪再重绑再开），
     * 音频直接重开即可（不涉及 vout）。
     */
    fun reopen(
        atMs: Long = safeTime(),
        rebindSurface: Boolean = false,
        pauseWhenReady: Boolean = false
    ) {
        val item = currentItem ?: return
        currentStartMs = atMs
        // v3.8：视频重开由 vout 重新起播，不需要补偿；音频（尤其 OGG/Opus）的
        // :start-time 在 demux 阶段经常被忽略，必须靠 onPlayingReady 里的二次 seek 补上，
        // 否则「拖动进度条 → 重开 → 又回到 0」看起来就是进度条完全拖不动。
        pendingSeekMs = if (item.isVideo) 0L else atMs
        vlcEnded = false
        // 视频记一个起播校验点（仅重开且位置够大时），Playing 后核对是否真的落在该位置
        verifyStartMs = if (item.isVideo && atMs > 3000) atMs else 0L
        val seq = ++playSeq
        _state.value = _state.value.copy(
            error = null, buffering = true, opening = true, time = atMs,
            audioOnly = audioOnly, mirror = mirror
        )
        if (item.isVideo && !audioOnly) {
            cancelSurfaceWait()
            startVideoOutput(seq, item, atMs, rebind = true,
                pauseWhenReady = pauseWhenReady || !wantPlaying)
            return
        }
        if (rebindSurface) { try { player.stop() } catch (_: Throwable) {} }
        runCatching { openAndPlay(item, atMs, soft = softwareRetry || settings.forceSoftware) }
            .onSuccess {
                if (pauseWhenReady || !wantPlaying) runCatching { player.pause() }
                startWatchdog(seq)
            }
            .onFailure { e -> _state.value = _state.value.copy(error = I18n.l("重新打开失败：${e.message}")) }
    }

    /**
     * v3.22：QuickTime 唯一一次降级，0→1，之后永不切换。
     * 保留进度、重绑渲染层、永久取消起播看门狗；不改变用户已选的解码偏好。
     * v3.28：这条链路只属于 libVLC。MOV 会先尝试 Turbo；Turbo 失败回退到 libVLC 后
     * `turboFailed` 已记账，不会再回头去试 Turbo，所以这里依旧「只降一次、不回环」。
     */
    private fun downgradeMov(reason: String): Boolean {
        val item = currentItem ?: return false
        if (!item.isVideo || audioOnly || backgroundSuspended) return false
        if (movStage != 0 || !MediaFormats.isQuickTime(context, item)) return false
        val at = resumePosition()
        dlog("mov downgrade $reason -> soft")
        movStage = 1
        softwareRetry = true
        cancelVideoOpenGuard()
        _state.value = _state.value.copy(
            error = null, buffering = true, opening = true, time = at,
            decodeMode = I18n.l("兼容模式·软解")
        )
        reopen(atMs = at, rebindSurface = true)
        return true
    }

    private fun handleError() {
        val item = currentItem ?: return
        // iPhone MOV 的硬解失败不要走普通软解重试，直接用专用档位重开一次。
        if (downgradeMov("mov-error")) return
        // 用户已经明确选软解 / 已软解重试过：再走一次相同链路只会延迟报错并多闪一次黑屏。
        if (!softwareRetry && !sessionWantsSoftware() &&
            settings.hardwareDecode && !settings.forceSoftware
        ) {
            softwareRetry = true
            val resume = safeTime()
            _state.value = _state.value.copy(
                error = null, buffering = true, decodeMode = I18n.l("软解重试中"), time = resume
            )
            try {
                releaseMedia()
                currentStartMs = resume
                val media = openMedia(item, soft = true)
                currentMedia = media
                player.media = media
                player.play()
                _state.value = _state.value.copy(decodeMode = I18n.l("软解"))
                return
            } catch (_: Throwable) {}
        }
        _state.value = _state.value.copy(
            playing = false, opening = false, buffering = false,
            error = I18n.l("此文件无法解码，可在设置中切换解码模式后重试")
        )
    }

    fun retrySoftware() {
        val item = currentItem ?: return
        // v3.40：如果是「视频输出持续无法恢复」的明确错误，用户点重试应当重新尝试恢复，
        // 而不是走旧的软解重试（后者在 Turbo 路径会直接 return，永远恢复不了）。
        if (lastErrorWasRecovery) {
            lastErrorWasRecovery = false
            recoveryPolicy.onUserRetry()
            pipMachine.onUserOperation()
            wantPlaying = true
            _state.value = _state.value.copy(error = null, playing = true, buffering = false, opening = false)
            if (turboActive) {
                turboLayoutRebuildTried = false
                turboWaitTicks = 0
                turboSurfaceInvalidSinceMs = 0L
                ensureTurboSurfaceBound("user-retry", force = true)
                if (turbo?.hasValidSurface() == true) turbo?.reassertOutput()
                startWatchdog(playSeq)
            } else if (item.isVideo && !audioOnly) {
                _state.value = _state.value.copy(opening = true, buffering = true)
                mainHandler.post { rebuildVlcInstance("user-retry") }
            }
            return
        }
        if (turboActive) return
        if (item.isVideo && !audioOnly) {
            // 非恢复类错误也可能已经把图形链路弄坏：保留进度重建实例并沿用用户当前解码偏好
            recoveryPolicy.onUserRetry()
            wantPlaying = true
            _state.value = _state.value.copy(error = null, opening = true, buffering = true)
            mainHandler.post { rebuildVlcInstance("retry") }
            return
        }
        val resume = safeTime()
        softwareRetry = true
        releaseMedia()
        currentStartMs = resume
        vlcEnded = false
        _state.value = _state.value.copy(error = null, buffering = true, decodeMode = I18n.l("软解"))
        try {
            val media = openMedia(item, soft = true)
            currentMedia = media
            player.media = media
            player.play()
        } catch (e: Throwable) {
            _state.value = _state.value.copy(error = I18n.l("重试失败：${e.message}"))
        }
    }

    private fun safeTime(): Long = try {
        val t = player.time.coerceAtLeast(0)
        if (t > 0) lastKnownPosMs = t
        t
    } catch (_: Throwable) { 0 }

    /**
     * 恢复/重开时该用的进度（v3.12）。
     * 优先当前进度；当前进度不可信（0，正在重开）时退回最近可信值，最后才用开播位置。
     * 绝不返回「有记录却用 0」这种结果，否则就是从 0 重播。
     */
    private fun resumePosition(): Long {
        val now = safeTime()
        // v3.31：拖完进度条马上退桌面 → setTime 还没落地，此刻 player.time 是旧位置（或 0）。
        // seek 发起 2.5s 内且实际位置离目标很远，就以用户拖到的目标为准。
        val st = userSeekTargetMs
        if (st >= 0L) {
            if (SystemClock.uptimeMillis() - userSeekAtMs <= 2500L) {
                if (kotlin.math.abs(now - st) > 4000L) return st
            } else {
                userSeekTargetMs = -1L
            }
        }
        // v3.31：后台重开后 :start-time 被忽略时，player.time 是从 0 数起的小值，
        // 不能把它当成「当前进度」去覆盖真实进度；追上锚点之前一律用锚点。
        val anchor = bgResumeAnchorMs
        if (anchor > 3000L) {
            if (now + 3000L >= anchor) bgResumeAnchorMs = 0L else return anchor
        }
        if (now > 0) return now
        if (lastKnownPosMs > 0) return lastKnownPosMs
        return currentStartMs.coerceAtLeast(0)
    }
    /** 供通知栏切歌校验：避免后台重复驱动引擎 */
    fun currentItemKey(): String? = currentItem?.let { "${it.id}_${it.type}" }

    @Volatile private var activeUiPlayToken: Int = -1

    /** 记录当前 UI 会话对应的 playToken，区分「新建会话」与「从首页/设置返回同一活跃会话」。 */
    fun markSessionToken(token: Int) { activeUiPlayToken = token }

    /** 判断引擎是否正在运行完全相同的 (item, playToken) 会话，避免返回播放页时误重播。 */
    fun isSessionActive(item: MediaItem, token: Int): Boolean {
        if (token < 0 || activeUiPlayToken != token) return false
        if (currentItemKey() != "${item.id}_${item.type}") return false
        val s = _state.value
        return sessionActive || s.playing || s.opening || s.buffering || usbActive || turboActive
    }

    fun clearError() { _state.value = _state.value.copy(error = null) }
    /** 本会话是否明确要求软件解码（自定义内核=软件解码，或尚未起播但设置即为软解）。 */
    private fun sessionWantsSoftware(): Boolean =
        sessionMode == 1 || (sessionMode < 0 && settings.decodeMode == 1)

    fun decodeLabel(): String = when {
        turboActive -> I18n.l("Turbo·硬解")
        // MOV 已进入 libVLC 软解档：以「兼容模式」为准（v3.28 起排在「Turbo 不可用」之前，
        // 否则 Turbo 失败回退后的 MOV 软解档会一直显示「Turbo 不可用」）
        currentItem?.let { MediaFormats.isQuickTime(context, it) } == true && movStage > 0 ->
            I18n.l("兼容模式·软解")
        // 用户选了 Turbo 且还没降级：起播阶段就显示 Turbo，别先闪一下「硬解优先」
        turboFallback -> I18n.l("Turbo 不可用·已降级")
        sessionMode == 2 && currentItem?.isVideo == true -> I18n.l("Turbo·硬解")
        softwareRetry || settings.forceSoftware || sessionWantsSoftware() -> I18n.l("软解")
        settings.hardwareDecode -> I18n.l("硬解优先")
        else -> I18n.l("软解")
    }

    // ---------- 播放控制 ----------
    fun togglePlay() {
        if (usbActive) {
            if (_state.value.playing) pause() else resume()
            return
        }
        if (turboActive) {
            // Turbo 的播放状态由内核异步切换；同时更新 StateFlow，
            // 否则底部按钮和中央播放键会一直停在旧状态。
            val next = turbo?.isPlaying() != true
            wantPlaying = next
            noteUserOperation(if (next) "toggle-resume" else "toggle-pause")
            if (next) turbo?.resume() else turbo?.pause()
            _state.value = _state.value.copy(playing = next)
            return
        }
        val next = !runCatching { player.isPlaying }.getOrDefault(false)
        wantPlaying = next
        if (next) vlcEnded = false
        noteUserOperation(if (next) "toggle-resume" else "toggle-pause")
        if (next) player.play() else player.pause()
        _state.value = _state.value.copy(playing = next)
    }
    fun pause() {
        wantPlaying = false
        noteUserOperation("pause")
        if (usbActive) {
            usbSession?.pause()
            _state.value = _state.value.copy(playing = false)
            return
        }
        if (turboActive) { turbo?.pause(); _state.value = _state.value.copy(playing = false); return }
        if (player.isPlaying) player.pause()
        _state.value = _state.value.copy(playing = false)
    }
    fun resume() {
        wantPlaying = true
        vlcEnded = false
        noteUserOperation("resume")
        if (usbActive) {
            usbSession?.resume()
            _state.value = _state.value.copy(playing = true)
            return
        }
        if (turboActive) { turbo?.resume(); _state.value = _state.value.copy(playing = true); return }
        if (!player.isPlaying) player.play()
        _state.value = _state.value.copy(playing = true)
    }
    fun setSpeed(v: Float) {
        currentRate = v.coerceIn(0.25f, 4f)
        if (turboActive) { turbo?.setSpeed(currentRate); return }
        runCatching { player.rate = currentRate }
    }
    fun seek(ms: Long) {
        val target = ms.coerceAtLeast(0)
        vlcEnded = false
        noteUserOperation("seek")
        if (usbActive) {
            val session = usbSession
            usbLastPosMs = target
            lastKnownPosMs = target
            _state.value = _state.value.copy(time = target)
            session?.seek(target)
            return
        }
        if (turboActive) {
            val len = getLength()
            val actual = if (len > 0) {
                target.coerceAtMost(len - 200L).coerceAtLeast(0L)
            } else target
            turbo?.seekTo(actual)
            lastKnownPosMs = actual
            _state.value = _state.value.copy(time = actual)
            return
        }
        // 先清掉上一次的拖动（连续拖动只保留最后一次判定）
        val seq = ++seekGuardSeq
        val item = currentItem
        // v3.31：记下用户目标，后台挂起 / 回前台恢复时不会拿到 seek 落地前的旧时间
        userSeekTargetMs = target
        userSeekAtMs = SystemClock.uptimeMillis()
        bgResumeAnchorMs = 0L
        bgResumeGuardSeq++
        lastKnownPosMs = target
        runCatching { player.setTime(target) }
        // v3.8：OGG/Opus 这类无索引音频，第一次 setTime 经常被 demux 直接忽略
        // （返回成功但位置不动）。这里 500ms 后检查一次，偏得远就再补一刀。
        if (item != null && !item.isVideo) {
            mainHandler.postDelayed({
                if (seq != seekGuardSeq) return@postDelayed
                if (currentItem?.id != item.id) return@postDelayed
                val now = safeTime()
                if (kotlin.math.abs(now - target) > 2500L) {
                    runCatching { player.setTime(target) }
                }
            }, 500L)
        }
        armSeekGuard(target)
    }
    fun seekBy(deltaMs: Long) {
        // Turbo 下 libVLC 的 player.time 恒为 0，必须用引擎统一进度做相对快进/后退。
        val base = if (turboActive) getTime()
            else runCatching { player.time }.getOrDefault(0L)
        seek((base + deltaMs).coerceAtLeast(0L))
    }

    /**
     * seek 后置校验（v3.6）：OGG/Vorbis/Opus 这类冷门音频在硬解/旧容器解析路径下，
     * 「退出再进入 + 拖进度条」会让整条播放线程挂住 —— 位置不动、进度条也拖不动，只能杀进程。
     * 这里在 seek 后 1.5s 采样一次：位置离目标还差 5s 以上、且 0.3s 内完全没前进，
     * 判定 seek 没生效，直接切软解并按目标位置重开（单次播放只做一次，不会来回弹）。
     */
    private fun armSeekGuard(target: Long) {
        val seq = ++seekGuardSeq
        val itemAt = currentItem ?: return
        val isAudio = !itemAt.isVideo
        mainHandler.postDelayed({
            if (seq != seekGuardSeq) return@postDelayed
            val item = currentItem ?: return@postDelayed
            if (currentItem?.id != item.id) return@postDelayed
            if (seekSoftOnce) return@postDelayed
            if (_state.value.buffering) return@postDelayed
            if (!runCatching { player.isPlaying }.getOrDefault(false)) return@postDelayed
            val first = safeTime()
            // 目标偏差阈值：音频 2.5s（Opus 允许有少量偏差），视频 5s
            val tolerance = if (isAudio) 2500L else 5000L
            if (kotlin.math.abs(first - target) <= tolerance) return@postDelayed
            if (isAudio) {
                // 音频再给一次机会：有些 OGG/Opus 在 500ms 后才会真正跳过去
                mainHandler.postDelayed({
                    if (seq != seekGuardSeq) return@postDelayed
                    if (currentItem?.id != item.id) return@postDelayed
                    val second = safeTime()
                    if (kotlin.math.abs(second - target) <= tolerance) return@postDelayed
                    seekSoftOnce = true
                    // 不切软解（Opus 本来就没有硬解），直接按目标位置重开 + pendingSeek 补偿
                    reopen(atMs = target, rebindSurface = false)
                }, 700L)
                return@postDelayed
            }
            if (softwareRetry || settings.forceSoftware) return@postDelayed
            mainHandler.postDelayed({
                if (seq != seekGuardSeq) return@postDelayed
                if (currentItem?.id != item.id) return@postDelayed
                if (seekSoftOnce) return@postDelayed
                val second = safeTime()
                if (kotlin.math.abs(second - first) > 1500L) return@postDelayed // 在走，只是慢
                seekSoftOnce = true
                // v3.18：只按原解码方式重开，不再自动切软解（切一次要重建整条链路，
                // 用户看到的就是「拖动后卡住、声音没了、画面又回来」）。
                reopen(atMs = target, rebindSurface = false)
            }, 320L)
        }, if (isAudio) 600L else 1500L)
    }
    fun setVolume(v: Int) {
        currentVolume = v.coerceIn(0, 200)
        if (usbActive) {
            applyUsbVolume(currentVolume)
            return
        }
        if (turboActive) { turbo?.setVolume(currentVolume); return }
        runCatching { player.volume = currentVolume }
    }
    fun getVolume(): Int = if (turboActive) currentVolume
        else try { player.volume } catch (_: Throwable) { currentVolume }
    fun getTime(): Long {
        if (usbActive) {
            val pos = usbSession?.currentPositionMs() ?: usbLastPosMs
            usbLastPosMs = pos
            return pos
        }
        if (turboActive) {
            // Turbo 的时钟已经保证单调、可回到 0；不能再把合法的 0 替换成旧位置，
            // 否则拖到开头会显示上一次进度，进度条也失去已播放段。
            val p = turbo?.positionMs() ?: lastKnownPosMs
            lastKnownPosMs = p
            return p
        }
        // v3.32：拖动进度条后，libVLC 的 player.time 往往还会返回旧位置几百毫秒。
        // 旧实现直接透传旧值，UI 就会「先弹回旧进度、过一会再跳到目标」；Android 的
        // SeekBar 还会因此把 controlValue 拉回去，手感很卡。这里在 seek 未落稳前顶住目标值。
        val pending = userSeekTargetMs
        if (pending >= 0L) {
            val rawNow = try { player.time.coerceAtLeast(0) } catch (_: Throwable) { 0L }
            val elapsed = SystemClock.uptimeMillis() - userSeekAtMs
            val landed = kotlin.math.abs(rawNow - pending) <= 2500L
            if (!landed && elapsed <= 2500L) return pending
            userSeekTargetMs = -1L
            if (landed) {
                if (rawNow > 0) lastKnownPosMs = rawNow
                return rawNow
            }
        }
        val raw = safeTime()
        // v3.12：切音频/视频轨的瞬间 player.time 会短暂返回 0，直接透给 UI 就是进度条
        // 「跳回 0:00」。播放中且已有可信位置时先用它顶住，下一拍自然回落到真实值。
        if (raw > 0) return raw
        if (_state.value.playing && lastKnownPosMs > 3000) return lastKnownPosMs
        return raw
    }
    fun getLength(): Long {
        if (usbActive) {
            val d = usbDurationMs.takeIf { it > 0L } ?: usbSession?.durationMs ?: 0L
            return if (d > 0L) d else _state.value.length
        }
        if (turboActive) {
            val d = turbo?.durationMs() ?: 0L
            return if (d > 0) d else _state.value.length
        }
        return try { player.length.coerceAtLeast(0) } catch (_: Throwable) { 0 }
    }

    // ---------- 画面比例 ----------
    /**
     * 应用画面比例（v3.11 重写）。
     *
     * 旧实现有两个致命错误，导致「所有比例都点了没反应 / 画面被裁切拉长」：
     *
     * 1. `setScale(1f)` —— libVLC 里 scale 是「相对原始像素的倍率」，**0 才表示自适应**。
     *    写 1f 等于把画面固定成 100% 原始像素，于是 SurfaceView 被按比例缩放后画面纹丝不动，
     *    看起来就是「点了比例没反应」。libVLC 自己在 changeMediaPlayerLayout() 里复位用的就是 0f。
     * 2. 只调 `setVideoScale()` 而不设 `aspect-ratio` —— libVLC 的 DAR 只在「视频尺寸未知」时
     *    写过一次（写的是当时的窗口比例），之后一直沿用。切换 16:9 / 填充 时窗口变了、DAR 没变，
     *    画面就被按旧 DAR 拉伸/加黑边。这里每次显式下发一次 DAR 覆盖它。
     *
     * 顺序必须是：scale 归零 → setVideoScale（内部会重算子 View 尺寸，字幕层跟着走）→ 写 DAR → 叠 zoom。
     */
    fun applyAspect(mode: AspectMode = AspectMode.from(settings.aspect), zoom: Float = settings.zoom) {
        if (turboActive) { applyTurboAspect(mode, zoom); return }
        val seq = ++aspectSeq
        applyAspectNow(mode, zoom)
        // vout 刚建/刚重建时第一次调用会落空（frame 尺寸还是 0），220ms 后补一次
        mainHandler.postDelayed({
            if (seq != aspectSeq) return@postDelayed
            applyAspectNow(mode, zoom)
        }, 220L)
    }

    private fun applyAspectNow(mode: AspectMode, zoom: Float) {
        if (currentItem?.isVideo != true) return
        if (audioOnly || backgroundSuspended || videoDisabled) return
        val layout = attachedLayout ?: return
        if (layout.width <= 0 || layout.height <= 0) return
        runCatching {
            // ① 0 = 自适应（1f 是「100% 原始像素」，会把比例锁死）
            player.setScale(0f)
            // ② 交给 libVLC 重算子 View 尺寸：BEST_FIT 留黑边、FIT_SCREEN 裁切铺满、固定比例缩放
            player.setVideoScale(MediaPlayer.ScaleType.valueOf(mode.scaleType))
            // ③ 覆盖 libVLC 残留的旧 DAR（"frame" = 拉伸到当前视图，即「填充」）
            player.setAspectRatio(
                when {
                    mode.dar == null -> null
                    mode.dar == "frame" -> "${layout.width}:${layout.height}"
                    else -> mode.dar
                }
            )
            // ④ 用户缩放最后叠加（1 = 不缩放）
            if (zoom != 1f) player.setScale(zoom)
        }
    }

    private var aspectSeq = 0

    // ---------- 字幕 ----------
    /**
     * 导入外挂字幕：只记录路径，与「从文件选择器返回前台」合并为一次防抖恢复。
     * 恢复时 openMedia 会在媒体打开前 addSlave，字幕轨必然存在；
     * 全程不在播放中调用 native addSlave，也不在 surface 未就绪时创建 vout。
     */
    fun addSubtitle(path: String): Boolean {
        val p = prepareSubtitle(path) ?: return false
        extraSubtitle = p
        if (turboActive) {
            fallbackFromTurbo("subtitle-requested", silent = true)
            return true
        }
        scheduleRestore()
        return true
    }

    fun clearSubtitle() {
        extraSubtitle = null
        // 只关闭字幕轨，不重开媒体，避免不必要的 vout 重建
        if (!turboActive) runCatching { player.setSpuTrack(-1) }
    }

    fun currentSubtitle(): String? = extraSubtitle

    fun spuTracks(): List<TrackInfo> = if (turboActive) emptyList() else try {
        player.spuTracks?.map { TrackInfo(it.id, it.name) } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    fun setSpuTrack(id: Int) {
        if (turboActive) {
            if (id >= 0) fallbackFromTurbo("subtitle-track", silent = true)
            return
        }
        runCatching { player.setSpuTrack(id) }
    }

    fun setSubtitleEnabled(on: Boolean) {
        if (turboActive) {
            if (on) fallbackFromTurbo("subtitle-enabled", silent = true)
            return
        }
        try {
            if (!on) player.setSpuTrack(-1)
            else {
                val first = spuTracks().firstOrNull { it.id >= 0 }
                if (first != null) player.setSpuTrack(first.id)
                else reopen()   // 轨道未生成时重新打开媒体，让 openMedia 挂载字幕
            }
        } catch (_: Throwable) {}
    }

    private fun applySubtitleSelection() {
        // 只在主线程做轨道选择；字幕挂载一律在 openMedia 阶段完成，
        // 播放中 addSlave 是 libVLC 崩溃/黑屏的高发点，彻底禁用。
        if (!settings.subtitleEnabled) runCatching { player.setSpuTrack(-1) }
        else runCatching {
            val tracks = spuTracks()
            if (tracks.none { it.id >= 0 }) {
                // 有外挂字幕但轨道尚未枚举出来：稍后再由 UI 刷新一次轨道列表即可
            } else if (tracks.count { it.id >= 0 } == 1) {
                player.setSpuTrack(tracks.first { it.id >= 0 }.id)
            }
        }
    }

    fun setSubtitleDelay(ms: Long) { runCatching { player.setSpuDelay(ms * 1000) } }

    // ---------- 音轨 / 均衡器 ----------
    fun audioTracks(): List<TrackInfo> = try {
        player.audioTracks?.map { TrackInfo(it.id, it.name) } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    fun setAudioTrack(id: Int) { runCatching { player.setAudioTrack(id) } }

    fun videoTracks(): List<TrackInfo> = try {
        player.videoTracks?.map { TrackInfo(it.id, it.name) } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    fun eqPresets(): List<String> = try {
        (0 until MediaPlayer.Equalizer.getPresetCount()).map {
            MediaPlayer.Equalizer.getPresetName(it) ?: I18n.l("预设 $it")
        }
    } catch (_: Throwable) { emptyList() }

    fun eqBandCount(): Int = try { MediaPlayer.Equalizer.getBandCount() } catch (_: Throwable) { 0 }
    fun eqBandFreq(i: Int): Float = try { MediaPlayer.Equalizer.getBandFrequency(i) }
                                    catch (_: Throwable) { 0f }

    private fun applyDelayAndEq() {
        runCatching { player.setAudioDelay(settings.audioDelayMs * 1000) }
        runCatching { player.setSpuDelay(settings.subtitleDelayMs * 1000) }
        runCatching {
            if (settings.eqCustom) {
                val eq = MediaPlayer.Equalizer.create() ?: return@runCatching
                val parts = settings.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                for (i in 0 until eqBandCount()) {
                    eq.setAmp(i, parts.getOrElse(i) { 0f }.coerceIn(-20f, 20f))
                }
                eq.setPreAmp(settings.eqPreamp.coerceIn(-20f, 20f))
                player.setEqualizer(eq)
            } else {
                val p = settings.eqPreset
                if (p in 0 until MediaPlayer.Equalizer.getPresetCount()) {
                    player.setEqualizer(MediaPlayer.Equalizer.createFromPreset(p))
                } else player.setEqualizer(null)
            }
        }
    }

    fun applyEqNow() = applyDelayAndEq()

    // ---------- 资源 ----------
    // ================= v3.13 Turbo 直出内核 =================
    //
    // 与 libVLC 完全并行的一条链路：只在「用户选了 Turbo + 是视频 + 非纯音频」时启用。
    // 一旦 Turbo 初始化失败（解码器建不起来 / 硬解不支持该 profile），立刻回退 libVLC，
    // 并把这个条目记进 turboFailed，本次会话不再反复尝试。

    private fun turboKey(item: MediaItem) = "${item.id}_${item.type}"

    private fun wantTurbo(item: MediaItem? = currentItem): Boolean {
        val mode = if (sessionMode >= 0) sessionMode else settings.decodeMode
        if (mode != 2) return false
        val it = item ?: return false
        if (!it.isVideo || audioOnly) return false
        // v3.28：QuickTime / iPhone MOV 允许走 Turbo（MediaExtractor → MediaCodec 直出）。
        //
        // v3.20 之所以禁止，是因为分片 MP4 的「虚拟窗口」会改坏 MOV 绝对偏移的样本表；
        // 该风险现在由 FragmentedMp4.probe() 按 `ftyp qt  ` 直接返回 null 彻底隔离，
        // MOV 走的是普通 fd 数据源，与 Google 相册 / ExoPlayer 播 iPhone 视频是同一条路径。
        // 此前 MOV 被强制塞给 libVLC：4K60 HEVC 10bit 在 libVLC 里一旦没走上硬解就落到
        // ffmpeg 软解，手机上必然跑不满 60fps（有声无画 / 极卡）。
        //
        // 不会重演 v3.21 的「内核轮播」：Turbo 失败只会记进 turboFailed 并回退一次 libVLC，
        // 回退后 wantTurbo() 恒为 false，MOV 再走 v3.22 的 movStage 0→1 确定性链路。
        return !turboFailed.contains(turboKey(it))
    }

    private fun turboCallback(): TurboCore.Callback = object : TurboCore.Callback {
        override fun onPrepared(lengthMs: Long, width: Int, height: Int, fps: Float) {
            _state.value = _state.value.copy(
                opening = false, buffering = false, playing = true, error = null,
                length = if (lengthMs > 0) lengthMs else _state.value.length,
                decodeMode = I18n.l("Turbo·硬解")
            )
            mainHandler.post { applyTurboAspect() }
        }

        override fun onProgress(timeMs: Long) {
            if (timeMs > 0) lastKnownPosMs = timeMs
            _state.value = _state.value.copy(time = timeMs)
        }

        override fun onEnded() {
            // Turbo 的结束回调来自解码线程，统一回主线程再驱动下一首/重播。
            mainHandler.post {
                if (!turboActive) return@post
                _state.value = _state.value.copy(playing = false, buffering = false)
                onEndReached?.invoke()
            }
        }

        override fun onError(reason: String) {
            mainHandler.post { fallbackFromTurbo(reason) }
        }
    }

    /** 在现有 VLCVideoLayout 里铺 Turbo 的渲染 View；镜像态用 TextureView 才能翻转 */
    private fun installTurboViews(layout: VLCVideoLayout, replacing: Boolean = false) {
        // v3.19：同一块 layout 已经装过 Turbo 的渲染 View 就直接复用。
        // v3.40：仍然禁止 removeAllViews（会误删 VLCVideoLayout 的原生子 View）；
        // 换 layout / 第四级恢复时只摘掉我们自己这个 Turbo View，再铺一块新的。
        val existing = turboView
        if (!replacing && attached && attachedLayout === layout && existing != null &&
            existing.parent === layout
        ) return
        val oldParent = existing?.parent as? ViewGroup
        if (existing != null && oldParent != null && !replacing) {
            runCatching { oldParent.removeView(existing) }
        }
        // 只清掉 libVLC 的渲染视图（如果当前是 libVLC 路径）；不动 layout 的其它子 View
        if (videoSurfaceView != null || videoTextureView != null || vlcSurfaceRef != null) {
            runCatching { player.detachViews() }
        }
        val gen = ++turboSurfaceGen
        // 旧 Surface 立即作废；等内核视频解码器解绑完成后再 release 旧 Texture Surface
        val oldTex = turboTextureSurface
        turboTextureSurface = null
        val existingCore = turbo
        if (existingCore != null) {
            val epoch = nextSurfaceEpoch()
            turboLastBoundEpoch = epoch
            turboLastBindAtMs = SystemClock.elapsedRealtime()
            existingCore.setSurface(null, mirror, epoch) { oldTex?.let { runCatching { it.release() } } }
        } else {
            oldTex?.let { runCatching { it.release() } }
        }
        turboSurfaceRef = null
        turboSurfaceControlRef = null
        turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
        turboWaitTicks = 0
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        if (mirror) {
            val tv = TextureView(context).apply { scaleX = -1f }
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    if (gen != turboSurfaceGen) return
                    mainHandler.post { waitTurboSurfaceAndBind(gen, "textureAvailable") }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    if (gen != turboSurfaceGen) return
                    mainHandler.post { applyTurboAspect() }
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    if (gen != turboSurfaceGen) return true
                    val epoch = nextSurfaceEpoch()
                    turboSurfaceRef = null
                    turboSurfaceControlRef = null
                    turboLastBoundEpoch = epoch
                    turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                    turboWaitTicks = 0
                    val staleTex = turboTextureSurface
                    turboTextureSurface = null
                    val c = turbo
                    if (c != null) {
                        c.setSurface(null, true, epoch) { staleTex?.let { runCatching { it.release() } } }
                    } else {
                        staleTex?.let { runCatching { it.release() } }
                    }
                    logRecovery("turbo texture destroyed gen=$gen -> output invalid")
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            layout.addView(tv, lp)
            turboTextureView = tv
            turboSurfaceView = null
            turboView = tv
        } else {
            val sv = SurfaceView(context)
            sv.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    if (gen != turboSurfaceGen) return
                    mainHandler.post { waitTurboSurfaceAndBind(gen, "surfaceCreated") }
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                    if (gen != turboSurfaceGen) return
                    mainHandler.post { onTurboSurfaceChanged(gen) }
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    if (gen != turboSurfaceGen) return
                    val epoch = nextSurfaceEpoch()
                    turboSurfaceRef = null
                    turboSurfaceControlRef = null
                    turboLastBoundEpoch = epoch
                    turboSurfaceInvalidSinceMs = SystemClock.elapsedRealtime()
                    turboWaitTicks = 0
                    // 立即标记当前输出失效并释放旧视频解码器；音频与进度继续；不 detachViews
                    turbo?.setSurface(null, false, epoch)
                    logRecovery("turbo surfaceDestroyed gen=$gen -> output invalid")
                }
            })
            layout.addView(sv, lp)
            turboSurfaceView = sv
            turboTextureView = null
            turboView = sv
        }
        attached = true
        attachedLayout = layout
    }

    /** SurfaceCreated 后轮询到真正有效再绑定（不是盲信回调瞬间的 Surface）。 */
    private fun waitTurboSurfaceAndBind(gen: Int, reason: String, attempt: Int = 0) {
        if (gen != turboSurfaceGen) return
        if (ensureTurboSurfaceBound(reason)) {
            applyTurboAspect()
            return
        }
        if (attempt * 25L < SURFACE_WAIT_MS) {
            mainHandler.postDelayed({ waitTurboSurfaceAndBind(gen, reason, attempt + 1) }, 25L)
        }
    }

    /** SurfaceChanged 后重新确认输出：Surface 对象/Control 变了就重绑；没变则验证帧是否继续。 */
    private fun onTurboSurfaceChanged(gen: Int) {
        if (gen != turboSurfaceGen) return
        applyTurboAspect()
        val core = turbo ?: return
        // 没有 SurfaceControl 指纹可用的 ROM：Surface 回调本身就是「窗口可能已换」的唯一信号，
        // 必须强制换一个 generation 重建绑定（不能只比较 Surface 对象引用）。
        val noFingerprint = turboSurfaceView?.let {
            runCatching { it.surfaceControl }.getOrNull()
        } == null
        val bound = ensureTurboSurfaceBound("surfaceChanged", force = noFingerprint)
        if (!bound) {
            waitTurboSurfaceAndBind(gen, "surfaceChanged")
            return
        }
        if (!core.isPlaying() || core.hasValidOutputSurface().not()) return
        // 输出绑定正常时不做额外重建，只做一次非破坏的「解出帧但没上屏」确认；
        // 普通小窗缩放/转屏不会因此触发解码器重建。
        val guard = pipMachine.captureGuard()
        val baseRendered = core.renderedFrames
        val baseDecoded = core.decodedFrames
        mainHandler.postDelayed({
            if (!pipMachine.isGuardCurrent(guard)) return@postDelayed
            if (gen != turboSurfaceGen) return@postDelayed
            if (!core.isPlaying()) return@postDelayed
            if (core.renderedFrames <= baseRendered && core.decodedFrames > baseDecoded) {
                logRecovery("turbo surfaceChanged output lost: decoded ${baseDecoded}->${core.decodedFrames} rendered=$baseRendered")
                requestRecovery("turbo-surface-changed")
            }
        }, 900L)
    }

    private fun turboSurfaceReady(): Boolean = when {
        turboTextureView != null -> turboTextureView?.surfaceTexture != null
        turboSurfaceView != null -> turboSurfaceView?.holder?.surface?.isValid == true
        else -> false
    }

    /**
     * 启动 Turbo（v3.19 修）：
     *
     * 切换内核时 `switchKernel()` 会先解绑旧渲染层，新的 VLCVideoLayout 要等 Compose
     * 下一帧才创建并回调 attach()。旧实现只要 `attachedLayout == null` 就立刻
     * `turboFailed + startVideoOutput` —— 表现就是「明明选的是 Turbo，左上角却变成硬解」。
     * 这里和新版 libVLC 路径一样：最多等 [SURFACE_WAIT_MS]，等到 layout 再铺 SurfaceView。
     */
    private fun startTurbo(seq: Int, item: MediaItem, atMs: Long) {
        waitLayoutForTurbo(seq, item, atMs, 0)
    }

    private fun waitLayoutForTurbo(seq: Int, item: MediaItem, atMs: Long, attempt: Int) {
        if (seq != playSeq) return
        if (currentItem?.id != item.id) return
        val layout = attachedLayout
        if (layout == null) {
            if (attempt * 32L < SURFACE_WAIT_MS) {
                mainHandler.postDelayed({ waitLayoutForTurbo(seq, item, atMs, attempt + 1) }, 32L)
            } else {
                dlog("turbo: no layout after ${SURFACE_WAIT_MS}ms, fallback")
                turboFailed.add(turboKey(item))
                turboFallback = true
                _state.value = _state.value.copy(decodeMode = I18n.l("Turbo 不可用·已降级"))
                startVideoOutput(seq, item, atMs, rebind = true)
            }
            return
        }
        installTurboViews(layout)
        waitTurboSurface(seq, item, atMs, 0)
    }

    private fun waitTurboSurface(seq: Int, item: MediaItem, atMs: Long, attempt: Int) {
        if (seq != playSeq) return
        if (currentItem?.id != item.id) return
        if (!turboSurfaceReady() && attempt < 80) {
            mainHandler.postDelayed({ waitTurboSurface(seq, item, atMs, attempt + 1) }, 25L)
            return
        }
        val core = turbo ?: TurboCore(context, turboCallback()).also { turbo = it }
        // v3.40：统一用 ensureTurboSurfaceBound 交接（带 Surface generation）。
        // 即使 SurfaceView 复用了同一个 Surface 对象 / 没有再次回调 surfaceCreated，
        // 也会按最新代次绑定；Surface 无效时 prepare 会失败并走降级，不会在 null 上建 codec。
        ensureTurboSurfaceBound("prepare")
        // prepare 里要做 MediaExtractor/MediaCodec 初始化，绝不能占主线程
        Thread {
            val ok = try { core.prepare(item, atMs) } catch (_: Throwable) { false }
            mainHandler.post {
                if (seq != playSeq) return@post
                if (currentItem?.id != item.id) return@post
                if (!ok || !core.isPrepared()) {
                    dlog("turbo prepare failed → fallback")
                    fallbackFromTurbo("prepare failed", seq, item, atMs, silent = true)
                    return@post
                }
                turboActive = true
                runCatching { core.setSpeed(currentRate) }
                runCatching { core.setVolume(currentVolume) }
                runCatching { core.setVideoActive(!audioOnly && !backgroundSuspended) }
                if (!wantPlaying) runCatching { core.pause() }
                _state.value = _state.value.copy(
                    opening = false, buffering = false, playing = wantPlaying, error = null,
                    length = if (core.durationMs() > 0) core.durationMs() else item.duration,
                    time = atMs, decodeMode = I18n.l("Turbo·硬解")
                )
                applyTurboAspect()
                // v3.20：Turbo 也需要帧停滞看门狗（小窗 / 音频模式往返后的黑屏自愈）
                startWatchdog(seq)
            }
        }.start()
    }

    /**
     * Turbo 失败 → 回退 libVLC（保留进度）。
     * silent=true 表示是我们主动放弃（初始化失败），不需要再弹提示。
     */
    private fun fallbackFromTurbo(
        reason: String,
        seqIn: Int = -1,
        itemIn: MediaItem? = null,
        atIn: Long = -1L,
        silent: Boolean = false
    ) {
        val item = itemIn ?: currentItem ?: return
        val at = when {
            atIn >= 0 -> atIn
            else -> {
                val p = runCatching { turbo?.positionMs() ?: 0L }.getOrDefault(0L)
                if (p > 0) p else resumePosition()
            }
        }
        dlog("turbo fallback($reason) at=$at")
        logRecovery("turbo fallback libVLC reason=$reason at=$at wantPlaying=$wantPlaying")
        turboFailed.add(turboKey(item))
        pendingRecovery = null
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        runCatching { turbo?.release() }
        turbo = null
        turboActive = false
        turboSurfaceGen++
        turboView = null
        turboSurfaceView = null
        turboTextureView = null
        turboSurfaceRef = null
        turboSurfaceControlRef = null
        turboTextureSurface?.let { runCatching { it.release() } }
        turboTextureSurface = null
        turboLayoutRebuildTried = false
        turboWaitTicks = 0
        turboLastBoundEpoch = 0L
        // 让 UI 换一块全新的 VLCVideoLayout（和镜像切换同一套机制），
        // 避免在旧 layout 上混挂两种渲染器 —— 那是黑屏的直接原因。
        attached = false
        attachedLayout = null
        turboFallback = true
        _state.value = _state.value.copy(
            playing = false, opening = true, buffering = true,
            decodeMode = I18n.l("Turbo 不可用·已降级"),
            kernelGen = _state.value.kernelGen + 1
        )
        // 等新 layout attach 之后再用标准入口重开（与用户手动点播同一条路径）
        mainHandler.postDelayed({
            if (currentItem?.id != item.id) return@postDelayed
            doPlay(item, at, extraSubtitle)
        }, 160L)
        if (!silent) runCatching { }
    }

    /** 用户手动切换内核：换一块新渲染层再重开（与镜像/降级同一套机制，最稳） */

    /** v3.22：QuickTime stage 0 的唯一一次起播兜底；触发后立即永久失效。 */
    private fun armVideoOpenGuard(item: MediaItem) {
        cancelVideoOpenGuard()
        val token = ++videoOpenToken
        val r = Runnable {
            videoOpenRunnable = null
            if (token != videoOpenToken) return@Runnable
            val st = _state.value
            if (!sessionActive || currentItem?.id != item.id) return@Runnable
            if (st.error != null || turboActive || movStage != 0) return@Runnable
            // 「已进 Playing 但一帧都没显示」也算失败：Event.Playing 只代表时钟跑了。
            val shown = runCatching { currentMedia?.stats?.displayedPictures }.getOrNull() ?: 0
            if (st.playing && shown > 0) return@Runnable
            dlog("open guard timeout → single soft downgrade")
            downgradeMov("open-timeout")
        }
        videoOpenRunnable = r
        val heavy = maxOf(item.width, item.height) >= 3000 ||
            item.size >= 512L * 1024 * 1024
        mainHandler.postDelayed(r, if (heavy) MOV_OPEN_GUARD_HEAVY_MS else MOV_OPEN_GUARD_MS)
    }

    private fun cancelVideoOpenGuard() {
        videoOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        videoOpenRunnable = null
        videoOpenToken++
    }

    /** 音频打开看门狗：libVLC 对损坏文件可能停在 opening，这里兜底成可见错误。 */
    private fun armAudioOpenGuard(item: MediaItem) {
        val id = item.id
        audioGuardItemId = id
        mainHandler.postDelayed({
            if (audioGuardItemId != id) return@postDelayed
            val st = _state.value
            if (currentItem?.id == id && sessionActive && st.opening && !st.playing &&
                st.error == null
            ) {
                dlog("audio open timeout: ${item.name}")
                _state.value = st.copy(
                    opening = false, buffering = false,
                    error = MediaGuard.ERR_CORRUPT_AUDIO
                )
                runCatching { player.stop() }
            }
        }, 8_000L)
    }

    /**
     * 用户手动切换内核（v3.19 重写）。
     *
     * 旧实现的两个硬伤：
     *  1) `player.stop()` / `releaseMedia()` / Turbo 线程回收全在主线程 —— 4K 片源上能阻塞
     *     几百毫秒到数秒，表现就是「一切换就完全卡死，进度条也不动」；
     *  2) 拆完立刻 `doPlay()`，而 `doPlay()` 会把 `kernelGen` 重置成 0，刚 +1 的代次被抹掉，
     *     Compose 的 key(mirror, gen) 反复重建渲染层，attach/detach 交错 → 永久黑屏。
     *
     * 现在：立即更新 UI（标签 + 代次 + 缓冲态），拆解放后台线程，最后回主线程统一走 doPlay。
     * 连续切换用 [kernelSwitchToken] 只让最后一次生效。
     */
    private fun switchKernel(oldMode: Int = settings.decodeMode) {
        val item = currentItem
        // 会话已经结束（看完返回 / 已 stop）：只记住新内核，绝不拿旧条目重新起播。
        // 否则就是「在设置里切换解码，刚才那个视频又重播一两秒」。
        if (item == null || !sessionActive) {
            sessionMode = settings.decodeMode
            softwareRetry = false
            movStage = 0
            turboFallback = false
            _state.value = _state.value.copy(
                kernelGen = _state.value.kernelGen + 1,
                decodeMode = decodeLabel()
            )
            return
        }
        val at = runCatching {
            val candidates = listOf(
                if (turboActive) (turbo?.positionMs() ?: 0L) else 0L,
                safeTime(),
                lastKnownPosMs,
                resumePosition()
            ).filter { it > 0 }
            var p = candidates.maxOrNull() ?: 0L
            val len = _state.value.length
            if (len > 1500 && p > len - 500) p = (len - 1500).coerceAtLeast(0L)
            p
        }.getOrDefault(resumePosition())

        noteUserOperation("switchKernel")
        sessionMode = settings.decodeMode
        // 手动切换内核视为一次全新的解码选择：清掉上一轮自动降级/软解重试标记，
        // 否则「软解重试过 → 手动切回硬解」仍会沿用 softwareRetry=true 继续软解。
        softwareRetry = false
        movStage = 0
        turboFailed.clear()
        turboFallback = false
        val token = ++kernelSwitchToken
        val fromTurbo = turboActive

        // 立刻反馈：标题标签直接变到目标内核，用户不会再看到「选了 Turbo 还是硬解」
        val needNewLayout = fromTurbo || settings.decodeMode == 2 ||
            (oldMode == 2) || (oldMode != settings.decodeMode && oldMode == 2)
        _state.value = _state.value.copy(
            playing = false, opening = true, buffering = true, error = null,
            time = at, decodeMode = decodeLabel(),
            // 只有跨 Turbo 才需要重建渲染层；硬解↔软解共用同一块 VLCVideoLayout，
            // 跟着换代次反而会触发多余的 attach/detach 竞态。
            kernelGen = _state.value.kernelGen + if (needNewLayout) 1 else 0
        )

        // 硬解 ↔ 软解（0 ↔ 1）：两条都是 libVLC，只是初始化参数不同。
        // 不拆 player / 不换 Surface，直接带进度重开，切换时间从 2s 级降到几百毫秒。
        if (oldMode != 2 && settings.decodeMode != 2 && !fromTurbo) {
            mainHandler.post {
                if (token != kernelSwitchToken) return@post
                runCatching { turbo?.release() }
                turbo = null
                reopen(atMs = at, rebindSurface = true)
            }
            return
        }

        Thread {
            if (fromTurbo) {
                // Turbo 的 release() 会 join 解码线程，4K 上可能几百毫秒，必须离开主线程
                runCatching { turbo?.release() }
                turbo = null
            }
            runCatching { player.stop() }
            releaseMedia()
            mainHandler.post {
                if (token != kernelSwitchToken) return@post
                if (currentItem?.id != item.id) return@post
                turboActive = false
                turboSurfaceGen++
                turboView = null
                turboSurfaceView = null
                turboTextureView = null
                turboSurfaceRef = null
                // v3.19：这里不能把 attached/attachedLayout 置空。
                // 代次在切换开始时就 +1 了，Compose 已经（或马上）attach 新 layout；
                // 这里再置空，后面的 startTurbo/startVideoOutput 会永远等不到 layout → 黑屏。
                // 旧渲染器由 installTurboViews / bindViews 各自清理。
                doPlay(item, at, extraSubtitle)
            }
        }.start()
    }

    /** Turbo 的画面比例：没有 libVLC 的 setVideoScale，只能自己算 View 尺寸 */
    private fun applyTurboAspect(
        mode: AspectMode = AspectMode.from(settings.aspect),
        zoom: Float = settings.zoom
    ) {
        val v = turboView ?: return
        val layout = attachedLayout ?: return
        val vw = turbo?.videoWidth() ?: 0
        val vh = turbo?.videoHeight() ?: 0
        val cw = layout.width
        val ch = layout.height
        if (vw <= 0 || vh <= 0 || cw <= 0 || ch <= 0) return

        var w: Int
        var h: Int
        if (mode == AspectMode.FILL) {
            w = cw; h = ch
        } else if (mode == AspectMode.ORIGINAL) {
            w = vw; h = vh
        } else {
            val r = when (mode) {
                AspectMode.R_16_9 -> 16f / 9f
                AspectMode.R_4_3 -> 4f / 3f
                AspectMode.R_16_10 -> 16f / 10f
                AspectMode.R_235_1 -> 2.35f
                AspectMode.R_221_1 -> 2.21f
                else -> vw.toFloat() / vh.toFloat()
            }
            val fitW = minOf(cw.toFloat(), ch * r)
            val coverW = maxOf(cw.toFloat(), ch * r)
            val w0 = if (mode == AspectMode.FIT_SCREEN) coverW else fitW
            w = w0.toInt()
            h = (w0 / r).toInt()
        }
        if (zoom != 1f) {
            w = (w * zoom).toInt()
            h = (h * zoom).toInt()
        }
        w = w.coerceAtLeast(2)
        h = h.coerceAtLeast(2)
        val lp = (v.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            v.layoutParams = lp
        }
    }

    fun releaseMedia() {
        try { currentMedia?.release() } catch (_: Throwable) {}
        currentMedia = null
        try { currentAfd?.close() } catch (_: Throwable) {}
        currentAfd = null
    }

    fun stop() {
        if (usbActive || usbSession?.isBusy() == true) {
            val pos = usbLastPosMs
            usbActive = false
            usbDurationMs = 0L
            usbSession?.stop("停止播放")
            _state.value = _state.value.copy(time = pos)
        }
        audioCheckToken++
        kernelSwitchToken++
        userSeekTargetMs = -1L
        bgResumeAnchorMs = 0L
        bgResumeGuardSeq++
        cancelVideoOpenGuard()
        movStage = 0
        cancelRestore()
        cancelSurfaceWait()
        stopWatchdog()
        if (turbo != null) {
            runCatching { turbo?.release() }
            turbo = null
            turboActive = false
            turboSurfaceGen++
            turboView = null
            turboSurfaceView = null
            turboTextureView = null
            turboSurfaceRef = null
            turboSurfaceControlRef = null
            turboTextureSurface?.let { runCatching { it.release() } }
            turboTextureSurface = null
        }
        backgroundSuspended = false
        sessionActive = false
        activeUiPlayToken = -1
        wantPlaying = false
        lastErrorWasRecovery = false
        vlcEnded = false
        pipActive = false
        pendingRecovery = null
        recoveryVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        recoveryVerifyRunnable = null
        pipMachine.resetToNormal()
        blackDetector.reset()
        recoveryPolicy.resetSession()
        try { player.stop() } catch (_: Throwable) {}
        releaseMedia()
        _state.value = _state.value.copy(playing = false, buffering = false, opening = false)
    }

    fun release() {
        if (usbActive || usbSession?.isBusy() == true) {
            usbActive = false
            usbDurationMs = 0L
            usbSession?.stop("引擎释放")
        }
        usbSession?.shutdown()
        usbSession = null
        cancelRestore()
        cancelSurfaceWait()
        stopWatchdog()
        detach()
        mainHandler.removeCallbacksAndMessages(null)
        // v3.31：Activity.onDestroy 在主线程调用本函数。4K / 损坏文件 / 网络流上
        // player.stop() + player.release() + libVLC.release() 可能阻塞数百毫秒到数秒，
        // 放在主线程就是「退出时卡死 / ANR」。视图解绑（必须主线程）已在上面完成，
        // 其余纯 native 清理丢到后台线程（stop() 本身已被 leavePlayer() 证明可在后台调用）。
        val cleaner = Thread({
            runCatching { stop() }
            try { player.setEventListener(null) } catch (_: Throwable) {}
            try { player.release() } catch (_: Throwable) {}
            try { libVLC.release() } catch (_: Throwable) {}
        }, "du-engine-release")
        cleaner.isDaemon = true
        cleaner.start()
    }
}
