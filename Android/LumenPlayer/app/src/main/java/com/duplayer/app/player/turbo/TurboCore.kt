package com.duplayer.app.player.turbo

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.duplayer.app.data.MediaItem
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Turbo 直出内核（v3.15 稳定性重写）。
 *
 * 链路仍然是「MediaExtractor → MediaCodec → Surface 直出」，不经过 libVLC：
 * - 视频样本直接读进 codec 输入缓冲，不再先拷进固定 12MB 暂存区；
 * - 背压只限制「继续喂输入」，输出端每轮必须 drain，避免解码器缓冲占满后自锁；
 * - 音频最多持有一个未写完的 codec 输出缓冲，AudioTrack 写不进去时不再无限合并内存；
 * - 进度用「系统单调时钟 + 有音频时以实际播放头校准」的混合时钟，所有状态集中加锁；
 * - seek 后以 AudioTrack flush 后的真实播放头重新建立基线，不假设它一定归零；
 * - Surface 暂时销毁只停视频解码，不在 null Surface 上 configure 新解码器。
 *
 * 输出策略是「宁丢不卡，但绝不永久黑屏」：明显迟到的帧可以丢，然而只要超过 250ms
 * 没有上过一帧，就强制显示当前最新帧。这样超高码率设备即使解不到 60fps，也会稳定
 * 出画并跟上主时钟，而不是把每一帧都判迟到后全黑。
 *
 * 只做「能播、流畅、可拖动、可暂停、可倍速、可镜像、可小窗」；
 * 字幕 / 多音轨 / EQ 仍走 libVLC。不可恢复错误只回调上层降级，不让进程崩溃。
 */
class TurboCore(
    private val context: Context,
    private val cb: Callback
) {

    interface Callback {
        fun onPrepared(lengthMs: Long, width: Int, height: Int, fps: Float)
        fun onProgress(timeMs: Long)
        fun onEnded()
        /** 不可恢复（解码器建不起来 / 输出异常）→ 上层回退 libVLC */
        fun onError(reason: String)
    }

    companion object {
        private const val TAG = "TurboCore"

        /** 迟到超过约 1.5 帧（60fps）且最近已经出过画面，才允许丢。 */
        private const val DROP_LATE_US = 80_000L
        /** seek 后的保护窗口：这段时间优先出画，不做迟到丢帧。 */
        private const val SEEK_GRACE_NS = 600_000_000L
        /** 视频输入最多领先主时钟 700ms：高帧率/高码率时给解码器留足流水线。 */
        private const val VIDEO_AHEAD_US = 700_000L
        /** 最近一次出画超过 250ms，下一帧必须显示，避免高负载下永久黑屏。 */
        private const val FORCE_SHOW_GAP_NS = 250_000_000L
        /** 单轮最多排空多少个视频输出：防止一帧极慢时把音频服务饿死。 */
        private const val MAX_VIDEO_DRAIN = 12
        /** AudioTrack 播放头 600ms 不动就判定不可用，改用系统时钟。 */
        private const val AUDIO_STALL_NS = 600_000_000L
        /** 音画时钟偏差超过 1s 时重新锚定，避免一次异常把进度顶到片尾。 */
        private const val MAX_CLOCK_DRIFT_US = 1_000_000L
        /** 正常初始化远低于 1s；缩短超时让不支持的容器更快降级到兼容链路（v3.21 秒响应） */
private const val PREPARE_TIMEOUT_MS = 3_500L
        /** 高于 1080p（约 207 万像素）的画面才值得「宁可试放宽的硬解也不接受软解」。 */
        private const val HEAVY_PIXELS = 2_500_000L
    }

    // ---------------------------------------------------------------- 对外状态

    @Volatile private var playing = false
    @Volatile private var prepared = false
    @Volatile private var released = false
    @Volatile private var lengthUs = 0L
    /**
     * 「显示」宽高（已按旋转交换）。MediaCodec 直出 Surface 时由解码器自己把画面转正，
     * 但 MediaFormat / 输出格式里的 width/height 仍是编码方向：iPhone 竖拍的 4K 视频存成
     * 3840×2160 + rotation=90，不换算的话比例按横屏算，竖屏画面会被压扁。
     */
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var videoRotation = 0
    @Volatile private var videoFps = 0f
    @Volatile private var speed = 1f
    @Volatile private var volume = 100
    @Volatile private var videoActive = true
    @Volatile private var surfaceRef: Surface? = null
    /**
     * 输出 Surface 当前是否可用。切纯音频 / PiP / 旋转时 Surface 先销毁、释放解码器的命令
     * 后到，这中间如果继续把帧提交给已失效的 Surface，解码器会直接进 UNINITIALIZED
     * （日志 err 0xe/14），随后 releaseOutputBuffer 抛 CodecException，整条 Turbo 崩掉。
     * 这里在 setSurface() 里同步置位，step() 立刻停止喂/渲染。
     */
    @Volatile private var outputSurfaceValid = false
    @Volatile private var surfaceGen = 0L
    /** 当前 vCodec 绑定到的 Surface 代次；即使 Surface 对象引用没变，代次变了也必须重建。 */
    @Volatile private var codecSurfaceGen = Long.MIN_VALUE
    /** 拖动指令还没执行时，positionMs() 立即返回目标位置，避免 UI 回跳。 */
    @Volatile private var pendingSeekUs = -1L

    // ---------------------------------------------------------------- 时钟

    private val clockLock = Any()
    private val audioTrackLock = Any()
    @Volatile private var baseMediaUs = 0L
    @Volatile private var anchorNs = System.nanoTime()

    // 以下音频时钟字段只在 clockLock 内读写；audioTrack 生命周期由 audioTrackLock 保护。
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var audioSampleRate = 0
    private var audioChannels = 0
    private var audioPcmEncoding = AudioFormat.ENCODING_PCM_16BIT
    /** 最近一次解码器输出的 PCM 格式：AudioTrack 掉线后据此重建，不至于整条音轨消失。 */
    private var lastPcmFormat: MediaFormat? = null
    private var lastAudioRetryNs = 0L
    private var lastAudioHealthNs = 0L
    private var audioHealthHead = 0L
    private var audioStallSinceNs = 0L
    private var audioClockEnabled = false
    private var audioBaseHead = 0L
    private var audioBaseMediaUs = 0L
    private var lastAudioHead = 0L
    private var lastHeadMoveNs = 0L

    // ---------------------------------------------------------------- 内部资源

    private var afd: android.content.res.AssetFileDescriptor? = null
    private var pfdDup: ParcelFileDescriptor? = null
    private var vExtractor: MediaExtractor? = null
    private var aExtractor: MediaExtractor? = null
    @Volatile private var vCodec: MediaCodec? = null
    private var aCodec: MediaCodec? = null
    private var vFormat: MediaFormat? = null
    private var aFormat: MediaFormat? = null
    @Volatile private var codecSurface: Surface? = null

    /** 分片 MP4 的真实时长 + moof 索引；普通 MP4 为 null。 */
    private var fragmentIndex: FragmentedMp4.Index? = null
    private var fragmentUri: Uri? = null
    private var vDataSource: MediaDataSource? = null
    private var aDataSource: MediaDataSource? = null
    /**
     * 分片 MP4 的窗口基准时间：截断后的虚拟文件里 MediaExtractor 从 0 重新计时，
     * 真实 PTS = extractor.sampleTime + 该值。非分片文件恒为 0。
     */
    @Volatile private var fragmentBaseUs = 0L
    /** 硬件 HEVC Main10 等 profile 初始化失败后，允许本内核降为软件解码一次。 */
    private var videoSoftwareDecoder = false
    private var softwareVideoRetryUsed = false

    @Volatile private var videoEos = false
    @Volatile private var audioEos = false
    private var videoInputDone = false
    private var audioInputDone = false

    /** 音频输出缓冲由 codec 持有到彻底写完，最多一个，绝不复制成无限 ByteArray。 */
    private var pendingAudioIndex = -1
    private var pendingAudioBuffer: ByteBuffer? = null

    /** 最近喂入视频 codec 的 PTS（背压用）；最后一帧输出 PTS（结束判定用）。 */
    private var lastQueuedPtsUs = 0L
    private var lastPtsUs = 0L
    private var lastAudioPtsUs = 0L
    /** 时钟在片尾停留的起点（用于强制收尾） */
    private var endHoldSinceNs = 0L
    /** 连续无效音频时间戳计数（超过阈值才判定音轨结束）。 */
    private var badAudioPts = 0

    /** seek 目标：关键帧到目标之间的旧帧全部丢弃。 */
    private var seekTargetUs = -1L
    private var seekGraceUntilNs = 0L
    private var renderOnce = false
    private var lastRenderedAtNs = 0L

    private val commands = LinkedBlockingQueue<() -> Unit>()
    private val running = AtomicBoolean(false)
    private val failureNotified = AtomicBoolean(false)
    private val cleanupLock = Any()
    private var cleanupDone = false
    private var worker: Thread? = null

    private val cleanup = AtomicBoolean(false)

    // 统计（日志/验收用）
    @Volatile var droppedFrames = 0L
        private set
    @Volatile var renderedFrames = 0L
        private set
    /** 解码器真正 dequeue 出的视频帧数（包含迟到丢掉的），用于区分「没解码」与「解了没显示」。 */
    @Volatile var decodedFrames = 0L
        private set
    /** 连续没有成功上屏的帧数（迟到丢帧 / releaseOutputBuffer 失败都会累加，成功出帧清零）。 */
    @Volatile var consecutiveDroppedFrames = 0
        private set
    /** MediaCodec 错误次数与最近一次错误时间：看门狗用最近 3 秒内的错误判定解码器异常。 */
    @Volatile var codecErrorCount = 0L
        private set
    @Volatile private var lastCodecErrorAtMs = 0L

    fun usesSoftwareVideo(): Boolean = videoSoftwareDecoder
    fun isFragmentedSource(): Boolean = fragmentIndex != null

    // ---------------------------------------------------------------- 对外 API

    /**
     * 准备播放。同步返回是否成功；初始化在内部工作线程执行，最多等待 6s。
     * false 表示此条目无法走 Turbo，上层应保留进度回退 libVLC。
     */
    fun prepare(item: MediaItem, startMs: Long): Boolean {
        if (released || prepared || worker?.isAlive == true) return false
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        running.set(true)
        val t = Thread({ loop() }, "TurboCore").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        worker = t
        commands.offer {
            var result = false
            try {
                result = initInternal(item, startMs)
            } catch (t: Throwable) {
                Log.w(TAG, "init failed: ${t.javaClass.simpleName} ${t.message}", t)
            } finally {
                ok.set(result)
                latch.countDown()
            }
        }
        val done = try {
            latch.await(PREPARE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!done || !ok.get() || released) {
            Log.w(TAG, "prepare failed: done=$done ok=${ok.get()} released=$released")
            release()
            return false
        }
        return true
    }

    /**
     * texture 参数保留给上层镜像语义。本类只使用已经有效的 Surface，
     * 是否 TextureView 由渲染 View 自己决定，不影响 MediaCodec 直出。
     *
     * v3.40：generation 由上层每次 Surface 生命周期事件递增传入。
     * 即使 Surface 对象引用相同、isValid 仍为 true，只要 generation 变了就强制重建
     * MediaCodec 输出绑定——解决「看起来同一个 Surface，底层窗口其实已换」的黑屏。
     */
    @Suppress("UNUSED_PARAMETER")
    fun setSurface(
        surface: Surface?,
        texture: Boolean,
        generation: Long = -1L,
        onDetached: (() -> Unit)? = null
    ) {
        if (released) {
            onDetached?.let { runCatching(it) }
            return
        }
        val gen = if (generation > 0L) maxOf(surfaceGen + 1L, generation) else surfaceGen + 1L
        surfaceGen = gen
        surfaceRef = surface
        val valid = surface != null && surface.isValid
        outputSurfaceValid = valid
        commands.offer {
            try {
                if (gen != surfaceGen || released) return@offer
                try {
                    applySurfaceInternal(surface, gen)
                } catch (t: Throwable) {
                    // Surface 在 configure 期间被系统销毁属于正常生命周期事件：
                    // 只标记输出失效，等下一块有效 Surface 到来时重新绑定，不能当致命错误。
                    if (released || surface == null || !surface.isValid) {
                        outputSurfaceValid = false
                        return@offer
                    }
                    fail("Turbo 视频输出切换失败", t)
                }
            } finally {
                onDetached?.let { runCatching(it) }
            }
        }
    }

    fun play() {
        if (!prepared || released) return
        commands.offer {
            if (!prepared || released) return@offer
            if (playing) {
                startAudioInternal()
                return@offer
            }
            resumeInternal()
        }
    }

    fun pause() {
        if (!prepared || released) return
        commands.offer {
            if (!prepared || released || !playing) return@offer
            val pos = currentMediaUs()
            val now = System.nanoTime()
            synchronized(clockLock) {
                baseMediaUs = pos
                anchorNs = now
                playing = false
                audioClockEnabled = false
            }
            synchronized(audioTrackLock) {
                runCatching { audioTrack?.pause() }
            }
        }
    }

    fun resume() {
        if (!prepared || released) return
        commands.offer {
            if (!prepared || released) return@offer
            if (!playing) resumeInternal() else startAudioInternal()
        }
    }

    fun seekTo(ms: Long) {
        if (released) return
        val target = clampUs(ms.coerceAtLeast(0) * 1000)
        pendingSeekUs = target
        cb.onProgress(target / 1000)
        commands.offer {
            if (released) return@offer
            // 连续拖动时只执行最后一次：中间位置没必要重建分片窗口（那是毫秒级 IO）。
            if (pendingSeekUs != target) return@offer
            try {
                seekInternal(target)
            } catch (t: Throwable) {
                fail("Turbo 拖动失败", t)
            } finally {
                if (pendingSeekUs == target) pendingSeekUs = -1L
            }
        }
    }

    fun setSpeed(v: Float) {
        val target = v.coerceIn(0.25f, 4f)
        if (released) return
        commands.offer {
            if (!prepared || released) return@offer
            val pos = currentMediaUs()
            val now = System.nanoTime()
            synchronized(clockLock) {
                baseMediaUs = pos
                anchorNs = now
                speed = target
                resetAudioClockLocked(pos, now)
            }
            synchronized(audioTrackLock) {
                runCatching {
                    audioTrack?.playbackParams = android.media.PlaybackParams()
                        .setSpeed(target).setPitch(1f)
                }
            }
        }
    }

    fun setVolume(v: Int) {
        volume = v.coerceIn(0, 100)
        synchronized(audioTrackLock) {
            runCatching { audioTrack?.setVolume(volume / 100f) }
        }
    }

    /** 后台 / 纯音频模式：只停视频解码，音频继续走。 */
    fun setVideoActive(on: Boolean) {
        if (released || videoActive == on) return
        videoActive = on
        commands.offer {
            if (released) return@offer
            try {
                applyVideoActiveInternal(on)
            } catch (t: Throwable) {
                val sf = surfaceRef
                if (released || sf == null || !sf.isValid) {
                    outputSurfaceValid = false
                    return@offer
                }
                fail("Turbo 视频轨恢复失败", t)
            }
        }
    }

    /** 当前登记在案、且底层仍然有效的 Surface（不看解码器）。 */
    fun hasValidSurface(): Boolean =
        !released && outputSurfaceValid && surfaceRef?.isValid == true

    /** 当前 vCodec 是否绑定在「最新 Surface + 最新代次」上且 Surface 仍有效。 */
    fun codecMatchesSurface(): Boolean {
        if (released) return false
        if (!videoActive) return true
        val surf = surfaceRef ?: return false
        if (!surf.isValid) return false
        val c = vCodec ?: return false
        val cs = codecSurface ?: return false
        return cs === surf && cs.isValid && codecSurfaceGen == surfaceGen
    }

    /** v3.40：看门狗/上层统一用这个判断输出是否完整（Surface 有效 + 解码器绑定最新代次）。 */
    fun hasValidOutputSurface(): Boolean = hasValidSurface() && codecMatchesSurface()

    /** 最近 3 秒内是否发生过 MediaCodec / 渲染错误。 */
    fun hasRecentCodecError(): Boolean =
        lastCodecErrorAtMs > 0L && SystemClock.elapsedRealtime() - lastCodecErrorAtMs < 3_000L

    fun currentSurfaceGeneration(): Long = surfaceGen

    /** 给日志/验收报告用的完整状态快照。 */
    fun surfaceDiagnostics(): String =
        "surfaceValid=" + (surfaceRef?.isValid == true) +
            " outputValid=$outputSurfaceValid gen=$surfaceGen" +
            " codec=${vCodec != null} codecSame=${codecSurface === surfaceRef}" +
            " codecGen=$codecSurfaceGen codecValid=${codecSurface?.isValid == true}" +
            " videoActive=$videoActive playing=$playing prepared=$prepared" +
            " decoded=$decodedFrames rendered=$renderedFrames dropped=$droppedFrames" +
            " consecDrop=$consecutiveDroppedFrames codecErr=$codecErrorCount"

    /**
     * 强制重建视频解码器并重新定位数据源（第一/二/三级恢复共用）。
     *
     * 绝对不在无效 Surface 上重建：Surface 无效时返回 false，由看门狗进入等待状态，
     * 等新 Surface 有效后调用 setSurface / applyVideoActiveInternal 自动绑定。
     * 音频 codec、AudioTrack 与音频时钟完全不动，因此不会从头播放或音频中断。
     */
    fun reassertOutput(): Boolean {
        if (released || !prepared || !videoActive || vFormat == null) return false
        val surf = surfaceRef
        if (surf == null || !surf.isValid) {
            outputSurfaceValid = false
            return false
        }
        val gen = surfaceGen
        commands.offer {
            if (released || !prepared || !videoActive) return@offer
            val s = surfaceRef
            if (s == null || !s.isValid || s !== surf || gen != surfaceGen || vFormat == null) {
                return@offer
            }
            try {
                val pos = currentMediaUs()
                releaseVideoCodec()
                repositionVideoSource(pos)
                createVideoCodec(s, pos, surfaceGen = gen)
                outputSurfaceValid = true
                renderOnce = true
                lastRenderedAtNs = System.nanoTime()
            } catch (t: Throwable) {
                if (released || !s.isValid) {
                    // 重建途中窗口被销毁：交回看门狗等待新 Surface，不触发降级
                    outputSurfaceValid = false
                    return@offer
                }
                fail("Turbo 视频输出重建失败", t)
            }
        }
        return true
    }

    fun isPlaying(): Boolean = playing
    fun isPrepared(): Boolean = prepared
    fun durationMs(): Long = lengthUs / 1000
    fun positionMs(): Long = currentMediaUs() / 1000
    fun videoWidth(): Int = videoW
    fun videoHeight(): Int = videoH
    fun videoRotation(): Int = videoRotation
    fun frameRate(): Float = videoFps

    fun release() {
        if (released) return
        released = true
        running.set(false)
        prepared = false
        playing = false
        pendingSeekUs = -1L
        commands.offer { }
        val t = worker
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1_800) }
        }
        // 工作线程还在初始化/收尾时由它的 finally 释放，绝不在另一线程同时 stop/release。
        if ((t == null || !t.isAlive) && cleanup.compareAndSet(false, true)) {
            releaseInternal()
        }
        worker = null
    }

    fun notifySeek(ms: Long) {
        val target = clampUs(ms.coerceAtLeast(0) * 1000)
        pendingSeekUs = target
        cb.onProgress(target / 1000)
    }

    fun stats(): String =
        "rendered=$renderedFrames dropped=$droppedFrames pendingAudio=${pendingAudioIndex >= 0}"

    // ---------------------------------------------------------------- 工作线程

    private fun loop() {
        try {
            while (running.get()) {
                try {
                    val idle = !prepared || (!playing && !renderOnce)
                    val cmd = if (idle) {
                        commands.poll(50L, TimeUnit.MILLISECONDS)
                    } else {
                        commands.poll()
                    }
                    if (cmd != null) {
                        cmd()
                        continue
                    }
                    if (released) break
                    if (idle) continue
                    if (!step()) Thread.sleep(2)
                } catch (t: Throwable) {
                    // 某些 4K Main10 硬解会在首个关键帧异步报 CodecException。
                    // 只要还没试过软解，就在本内核内切到软件解码器继续，不把整条
                    // Turbo 链路推回 libVLC（那会表现为更长时间的黑屏/正在解码）。
                    if (trySoftwareVideoRecovery(t)) continue
                    throw t
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "loop error: ${t.javaClass.simpleName} ${t.message}", t)
            fail("Turbo 解码中断：${t.javaClass.simpleName}", t)
        } finally {
            if (released && cleanup.compareAndSet(false, true)) releaseInternal()
        }
    }

    private fun trySoftwareVideoRecovery(t: Throwable): Boolean {
        if (released || !prepared || !videoActive || softwareVideoRetryUsed ||
            vFormat == null || videoSoftwareDecoder
        ) return false
        val codecFailure = t is MediaCodec.CodecException ||
            t is IllegalStateException ||
            (t is IOException && (t.message?.contains("input", true) == true))
        if (!codecFailure) return false
        softwareVideoRetryUsed = true
        val surf = surfaceRef
        if (surf == null || !surf.isValid) return false
        val gen = surfaceGen
        Log.w(TAG, "hardware video decoder failed, retrying software: ${t.javaClass.simpleName}")
        return try {
            val pos = currentMediaUs()
            releaseVideoCodec()
            // v3.32：分片 MP4 的 vExtractor 是窗口虚拟数据源，必须和 applySurfaceInternal/
            // reassertOutput 一样先重定位；旧代码直接 createVideoCodec，会在错误窗口位置取帧，
            // 软解恢复成功后画面时间戳/内容从开头错位。
            repositionVideoSource(pos)
            createVideoCodec(surf, pos, forceSoftware = true, surfaceGen = gen)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "software video retry failed: ${e.javaClass.simpleName} ${e.message}")
            false
        }
    }

    private fun initInternal(item: MediaItem, startMs: Long): Boolean {
        if (released || !running.get()) return false

        val uri = Uri.parse(item.uri)
        fragmentUri = uri
        fragmentIndex = runCatching { FragmentedMp4.probe(context, uri) }.getOrNull()
        var tracks: Pair<Int, Int>? = null
        if (fragmentIndex != null) {
            val t0 = System.currentTimeMillis()
            val picked = runCatching {
                installFragmentExtractors(uri, fragmentIndex!!, 0L)
                selectTracks()
            }.getOrElse { t ->
                Log.w(TAG, "fragment window open failed: ${t.javaClass.simpleName}")
                null
            }
            if (picked != null && (picked.first >= 0 || picked.second >= 0)) {
                tracks = picked
                Log.i(
                    TAG,
                    "fragmented mp4: fragments=${fragmentIndex!!.fragments.size} " +
                        "duration=${fragmentIndex!!.durationUs / 1000}ms " +
                        "probe+open=${System.currentTimeMillis() - t0}ms"
                )
            } else {
                // 畸形 / 不兼容的分片封装：退回到普通文件描述符，保证能播最重要。
                Log.w(TAG, "fragmented index unusable, fall back to plain source")
                fragmentIndex = null
                releaseExtractors()
            }
        }
        if (fragmentIndex == null) {
            installPlainExtractors(uri) || return false
        }

        val resolved = tracks ?: selectTracks()
        val vTrack = resolved.first
        val aTrack = resolved.second
        if (vTrack < 0 && aTrack < 0) {
            Log.w(TAG, "no playable track")
            return false
        }

        if (vTrack >= 0) {
            // v3.28：杜比视界 dvh1/dvhe 轨在平台没有 DV 解码器时，按 HEVC 基础层解。
            remapDolbyVisionIfNeeded()
            videoRotation = readRotation(vFormat)
            applyDisplayDims(
                runCatching { vFormat!!.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0),
                runCatching { vFormat!!.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
            )
            videoFps = runCatching {
                vFormat!!.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
            }.getOrDefault(0f)
        }

        lengthUs = readDurationUs(item)
        fragmentIndex?.durationUs?.takeIf { it > 0 }?.let { probed ->
            if (probed > lengthUs) lengthUs = probed
        }

        // 视频必须是硬解直出；Surface 不合法就交给上层降级，绝不 configure(null)。
        videoSoftwareDecoder = false
        softwareVideoRetryUsed = false
        if (vTrack >= 0) {
            val surf = surfaceRef
            if (surf == null || !surf.isValid) {
                Log.w(TAG, "video surface not ready")
                return false
            }
            // 先问平台：这颗芯片到底有没有能解这个 profile/分辨率的解码器。
            // 没有就立刻交回 libVLC（它可以用 ffmpeg 软解），不要在这里反复 configure
            // 失败、黑屏几秒再崩。
            //
            // v3.28：先严格匹配（含 profile / level / 帧率），匹配不到再放宽到「同 mime + 同
            // profile + 尺寸可用的硬件解码器」。4K60 的 HEVC Main10 是 Level 5.1（实测 x265
            // 输出 level=153，4K30 只有 150），不少机型的 MediaCodec 只声明到 Level 5.0 或
            // 把 4K 帧率上限报成 30，严格匹配直接判「不支持」，实际芯片却能解 —— 这正是
            // 「4K30 能播、4K60 播不了」的典型成因。真解不动由 configure / 首帧异常兜底。
            val declared = resolveVideoDecoderName(vFormat!!)
            if (declared == null) {
                Log.w(
                    TAG,
                    "no decoder declares support for this format " +
                        "(mime=${vFormat?.getString(MediaFormat.KEY_MIME)} " +
                        "size=${videoW}x$videoH rot=$videoRotation profile=" +
                        "${runCatching { vFormat?.getInteger(MediaFormat.KEY_PROFILE) }.getOrNull()} " +
                        "level=" +
                        "${runCatching { vFormat?.getInteger(MediaFormat.KEY_LEVEL) }.getOrNull()})"
                )
                return false
            }
            try {
                createVideoCodec(surf, 0L, forceSoftware = false, surfaceGen = surfaceGen)
            } catch (t: Throwable) {
                // 设备硬解不支持该 profile（典型：4K HEVC Main10）时，初始化阶段就
                // 直接换软解，而不是先黑屏再回退 libVLC。
                Log.w(
                    TAG,
                    "hardware init failed: ${t.javaClass.simpleName} ${t.message}, " +
                        "trying software"
                )
                releaseVideoCodec()
                runCatching { createVideoCodec(surf, 0L, forceSoftware = true, surfaceGen = surfaceGen) }
                    .onFailure { err ->
                        Log.w(TAG, "software init failed: ${err.javaClass.simpleName}")
                        return false
                    }
                softwareVideoRetryUsed = true
            }
        }
        if (aTrack >= 0) {
            val mime = aFormat!!.getString(MediaFormat.KEY_MIME)
                ?: return false
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(aFormat, null, null, 0)
                codec.start()
            } catch (t: Throwable) {
                runCatching { codec.release() }
                throw t
            }
            aCodec = codec
        }

        videoEos = false
        audioEos = false
        videoInputDone = false
        audioInputDone = false
        badAudioPts = 0
        pendingAudioIndex = -1
        pendingAudioBuffer = null
        droppedFrames = 0
        renderedFrames = 0
        decodedFrames = 0
        consecutiveDroppedFrames = 0
        codecErrorCount = 0
        lastCodecErrorAtMs = 0L
        failureNotified.set(false)

        val startUs = clampUs(startMs.coerceAtLeast(0L) * 1000)
        baseMediaUs = startUs
        anchorNs = System.nanoTime()
        lastQueuedPtsUs = startUs
        lastPtsUs = startUs
        lastAudioPtsUs = startUs
        seekTargetUs = if (startUs > 0) startUs else -1L
        seekGraceUntilNs = System.nanoTime() + SEEK_GRACE_NS
        renderOnce = true
        lastRenderedAtNs = System.nanoTime()

        if (startUs > 0) seekInternal(startUs)

        if (released || !running.get()) return false
        prepared = true
        playing = true
        anchorNs = System.nanoTime()
        synchronized(clockLock) {
            resetAudioClockLocked(startUs, anchorNs)
        }
        startAudioInternal()
        cb.onPrepared(
            if (lengthUs > 0) lengthUs / 1000 else item.duration,
            videoW, videoH, videoFps
        )
        return true
    }

    /** 普通文件描述符数据源（非分片，或分片链路不可用时的兜底）。 */
    private fun installPlainExtractors(uri: Uri): Boolean {
        val a = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: return false
        val src = a.parcelFileDescriptor
        if (src == null) {
            runCatching { a.close() }
            return false
        }
        afd = a
        val dupFd = ParcelFileDescriptor.dup(src.fileDescriptor)
        pfdDup = dupFd
        val offset = a.startOffset
        val declared = a.declaredLength
        vExtractor = MediaExtractor().apply {
            if (declared >= 0) setDataSource(src.fileDescriptor, offset, declared)
            else setDataSource(src.fileDescriptor)
        }
        aExtractor = MediaExtractor().apply {
            if (declared >= 0) setDataSource(dupFd.fileDescriptor, offset, declared)
            else setDataSource(dupFd.fileDescriptor)
        }
        return true
    }

    private fun installFragmentExtractors(
        uri: Uri,
        index: FragmentedMp4.Index,
        targetUs: Long
    ) {
        releaseExtractors()
        val start = index.windowStartOffset(targetUs)
        fragmentBaseUs = index.startUsAt(start)
        val vSource = FragmentedMp4.newSource(context, uri, index, start)
        val aSource = FragmentedMp4.newSource(context, uri, index, start)
        try {
            vExtractor = MediaExtractor().apply { setDataSource(vSource) }
            aExtractor = MediaExtractor().apply { setDataSource(aSource) }
            vDataSource = vSource
            aDataSource = aSource
        } catch (t: Throwable) {
            runCatching { vExtractor?.release() }
            runCatching { aExtractor?.release() }
            runCatching { vSource.close() }
            runCatching { aSource.close() }
            vExtractor = null
            aExtractor = null
            throw t
        }
    }

    /**
     * 从两条 extractor 中挑出要播的视频/音频轨并选中；返回索引。
     *
     * v3.28：iPhone 的 MOV 常带多条同类轨（电影效果模式的景深视频轨、空间音频 + 立体声 AAC
     * 并存等），「取第一条」会选到副轨。现在视频取分辨率最大的一条（并列取先出现的），
     * 音频优先取平台确有解码器的一条，都没有时退回第一条，行为与旧版一致。
     */
    private fun selectTracks(): Pair<Int, Int> {
        // v3.32：重定位/重建分片窗口后若某一轨确实不存在，不能沿用上一次的 vFormat/aFormat
        // （旧代码会拿过期 format 去 configure 新 extractor，表现为花屏或 NO_MEMORY）。
        vFormat = null
        aFormat = null
        var vTrack = -1
        var aTrack = -1
        vExtractor?.let { ex ->
            val count = runCatching { ex.trackCount }.getOrDefault(0)
            var bestArea = -1L
            for (i in 0 until count) {
                val f = runCatching { ex.getTrackFormat(i) }.getOrNull() ?: continue
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val w = runCatching { f.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                val h = runCatching { f.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                val area = w.toLong() * h.toLong()
                if (vTrack < 0 || area > bestArea) {
                    vTrack = i
                    vFormat = f
                    bestArea = area
                }
            }
            // 某些分片封装会让 extractor 认为该轨“为空”，selectTrack 直接抛
            // IllegalArgumentException。这里必须吞掉，交给上层决定是否降级，
            // 绝不能让一个畸形容器把整个播放线程带崩。
            if (vTrack >= 0) {
                val ok = runCatching { ex.selectTrack(vTrack) }.onFailure {
                    Log.w(TAG, "selectTrack(video=$vTrack) failed: ${it.javaClass.simpleName}")
                }.isSuccess
                if (!ok) {
                    vTrack = -1
                    vFormat = null
                }
            }
        }
        aExtractor?.let { ex ->
            val count = runCatching { ex.trackCount }.getOrDefault(0)
            var firstAudio = -1
            var firstFormat: MediaFormat? = null
            for (i in 0 until count) {
                val f = runCatching { ex.getTrackFormat(i) }.getOrNull() ?: continue
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue
                if (firstAudio < 0) {
                    firstAudio = i
                    firstFormat = f
                }
                if (aTrack < 0 && hasDecoderFor(f)) {
                    aTrack = i
                    aFormat = f
                }
            }
            if (aTrack < 0 && firstAudio >= 0) {
                aTrack = firstAudio
                aFormat = firstFormat
            }
            if (aTrack >= 0) {
                val ok = runCatching { ex.selectTrack(aTrack) }.onFailure {
                    Log.w(TAG, "selectTrack(audio=$aTrack) failed: ${it.javaClass.simpleName}")
                }.isSuccess
                if (!ok) {
                    aTrack = -1
                    aFormat = null
                }
            }
        }
        return vTrack to aTrack
    }

    // ---------------------------------------------------------------- v3.28：格式归一 / 解码器匹配

    /** 轨道的顺时针旋转角（0/90/180/270）。iPhone 竖拍视频是 3840×2160 + 90。 */
    private fun readRotation(f: MediaFormat?): Int {
        val raw = runCatching { f?.getInteger(MediaFormat.KEY_ROTATION) }.getOrNull() ?: 0
        return ((raw % 360) + 360) % 360
    }

    /** 把编码方向的宽高换算成「显示」宽高；90/270 时交换。 */
    private fun applyDisplayDims(codedW: Int, codedH: Int) {
        if (codedW <= 0 || codedH <= 0) return
        val swap = videoRotation == 90 || videoRotation == 270
        videoW = if (swap) codedH else codedW
        videoH = if (swap) codedW else codedH
    }

    private fun hasDecoderFor(f: MediaFormat): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(f) != null
    }.getOrDefault(true)

    /**
     * 杜比视界轨（`dvh1` / `dvhe` 样本入口，mime = video/dolby-vision）：平台没有 DV 解码器时，
     * 改成 HEVC 基础层来解。Profile 8.x 的基础层本身是 HDR10 / HLG 兼容的标准 HEVC；
     * iPhone 常见的 `hvc1` + dvcC 本来就报 video/hevc，不经过这里。
     * profile / level 的取值域与 HEVC 不同，必须一并去掉，否则匹配和 configure 都会误判。
     */
    private fun remapDolbyVisionIfNeeded() {
        val f = vFormat ?: return
        val mime = f.getString(MediaFormat.KEY_MIME) ?: return
        if (!mime.equals("video/dolby-vision", ignoreCase = true)) return
        if (hasDecoderFor(f)) return
        runCatching {
            f.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
            f.removeKey(MediaFormat.KEY_PROFILE)
            f.removeKey(MediaFormat.KEY_LEVEL)
            Log.i(TAG, "dolby-vision track without DV decoder -> decode as HEVC base layer")
        }
    }

    /**
     * 为视频格式挑解码器：先让平台严格匹配；匹配不到、或只匹配到软件解码器（高分辨率时）再放宽。
     * 严格匹配会把 profile / level / 帧率都和「声明值」比对，而声明值常常比芯片真实能力保守。
     *
     * 注意严格匹配**不一定返回 null**：硬件没声明支持时，平台会退而给出 AOSP 自带的软件解码器
     * （c2.android.*）。8bit 的 4K60 HEVC（iPhone 关闭 HDR 时）就是这样被推去软解的，
     * 所以「严格结果是软件解码器 + 画面 ≥ 250 万像素」也要先试一次放宽的硬件解码器；
     * 1080p 及以下软解本来跑得动，保持旧行为不动。放宽的硬件解码器若真起不来，
     * 上层有 configure 失败 → 软解、运行期 CodecException → 软解两道兜底。
     */
    private fun resolveVideoDecoderName(format: MediaFormat): String? {
        decoderMatchRelaxed = false
        val list = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS) }.getOrNull()
            ?: return null
        val strict = runCatching { list.findDecoderForFormat(format) }.getOrNull()
        if (strict != null && !isSoftwareCodec(strict)) return strict
        val w = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
        val h = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
        val heavy = w.toLong() * h.toLong() >= HEAVY_PIXELS
        if (strict == null || heavy) {
            val relaxed = relaxedHardwareDecoder(list, format)
            if (relaxed != null) {
                decoderMatchRelaxed = true
                Log.i(
                    TAG,
                    "strict match=${strict ?: "none"}, relaxed to hardware decoder: $relaxed"
                )
                return relaxed
            }
        }
        return strict
    }

    /** 最近一次 [resolveVideoDecoderName] 是否靠放宽匹配才找到解码器（只在工作线程读写）。 */
    private var decoderMatchRelaxed = false

    /**
     * 放宽匹配：只要求「同 mime + 尺寸在范围内 + 声明了同一 profile」的**硬件**解码器，
     * 忽略 level、帧率、码率这几个保守声明。10bit（Main10 系）不放宽 profile，
     * 避免把 Main10 码流交给只会 8bit 的解码器。
     */
    private fun relaxedHardwareDecoder(list: MediaCodecList, format: MediaFormat): String? {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        val w = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
        val h = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
        val profile = runCatching { format.getInteger(MediaFormat.KEY_PROFILE) }.getOrNull()
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            if (info.isSoftwareOnly || !info.isHardwareAccelerated) continue
            if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
            if (info.name.endsWith(".secure", ignoreCase = true)) continue   // DRM 专用，不能用于普通播放
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
            val needsSecure = runCatching {
                caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
            }.getOrDefault(false)
            if (needsSecure) continue
            val vc = caps.videoCapabilities ?: continue
            if (w > 0 && h > 0 &&
                !runCatching { vc.isSizeSupported(w, h) }.getOrDefault(false)
            ) continue
            if (profile != null && !profileDeclared(mime, caps, profile)) continue
            return info.name
        }
        return null
    }

    private fun profileDeclared(
        mime: String,
        caps: MediaCodecInfo.CodecCapabilities,
        profile: Int
    ): Boolean {
        val main10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        val main10Hdr10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        val main10Hdr10Plus = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        val acceptable: Set<Int> =
            if (mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) &&
                (profile == main10 || profile == main10Hdr10 || profile == main10Hdr10Plus)
            ) {
                setOf(main10, main10Hdr10, main10Hdr10Plus)
            } else {
                setOf(profile)
            }
        return caps.profileLevels.any { it.profile in acceptable }
    }

    private fun releaseExtractors() {
        runCatching { vExtractor?.release() }
        runCatching { aExtractor?.release() }
        vExtractor = null
        aExtractor = null
        runCatching { vDataSource?.close() }
        runCatching { aDataSource?.close() }
        vDataSource = null
        aDataSource = null
    }

    /** 轨道里没有 duration 时依次查 extractor 缓存和 MediaMetadataRetriever。 */
    private fun readDurationUs(item: MediaItem): Long {
        val direct = mutableListOf<Long>()
        if (vFormat != null) {
            runCatching { vFormat!!.getLong(MediaFormat.KEY_DURATION) }
                .getOrNull()?.takeIf { it > 0 }?.let { direct += it }
        }
        if (aFormat != null) {
            runCatching { aFormat!!.getLong(MediaFormat.KEY_DURATION) }
                .getOrNull()?.takeIf { it > 0 }?.let { direct += it }
        }
        runCatching { vExtractor?.cachedDuration ?: -1L }
            .getOrNull()?.takeIf { it > 0 }?.let { direct += it }
        runCatching { aExtractor?.cachedDuration ?: -1L }
            .getOrNull()?.takeIf { it > 0 }?.let { direct += it }
        // 分片 MP4 的 mvhd duration 常为 0，探测阶段已按 tfdt 算出真实时长。
        // 命中时直接用，避免 MediaMetadataRetriever 再把 5GB 文件顺序啃一遍。
        fragmentIndex?.durationUs?.takeIf { it > 0 }?.let { direct += it }
        if (item.duration > 0) direct += item.duration * 1000
        direct.maxOrNull()?.let { return it }

        var retriever: MediaMetadataRetriever? = null
        var metaAfd: android.content.res.AssetFileDescriptor? = null
        return try {
            metaAfd = context.contentResolver
                .openAssetFileDescriptor(Uri.parse(item.uri), "r")
            retriever = MediaMetadataRetriever()
            if (metaAfd != null) {
                retriever.setDataSource(
                    metaAfd.fileDescriptor, metaAfd.startOffset, metaAfd.length
                )
            } else if (item.path.isNotEmpty()) {
                retriever.setDataSource(item.path)
            } else {
                retriever.setDataSource(context, Uri.parse(item.uri))
            }
            val ms = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            ms.coerceAtLeast(0L) * 1000
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever?.release() }
            runCatching { metaAfd?.close() }
        }
    }

    private fun resumeInternal() {
        val now = System.nanoTime()
        synchronized(clockLock) {
            anchorNs = now
            resetAudioClockLocked(baseMediaUs, now)
            playing = true
        }
        startAudioInternal()
    }

    private fun releaseInternal() {
        synchronized(cleanupLock) {
            if (cleanupDone) return
            cleanupDone = true
        }
        prepared = false
        playing = false
        pendingSeekUs = -1L
        audioClockEnabled = false

        releasePendingAudioOutput()
        runCatching { vCodec?.stop() }
        runCatching { vCodec?.release() }
        runCatching { aCodec?.stop() }
        runCatching { aCodec?.release() }
        vCodec = null
        aCodec = null
        codecSurface = null
        codecSurfaceGen = Long.MIN_VALUE
        outputSurfaceValid = false
        surfaceRef = null

        synchronized(audioTrackLock) {
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
        audioSampleRate = 0
        audioChannels = 0

        releaseExtractors()
        fragmentIndex = null
        fragmentUri = null
        fragmentBaseUs = 0L
        runCatching { pfdDup?.close() }
        pfdDup = null
        runCatching { afd?.close() }
        afd = null
    }

    // ---------------------------------------------------------------- 核心一步

    private fun step(): Boolean {
        val nowNs = System.nanoTime()
        val masterUs = currentMediaUs()
        var worked = false

        // 音频优先（v3.17）：4K/60 高码率时视频解码一次可能占用几十毫秒，若先排空视频，
        // AudioTrack 会持续欠载 —— 表现就是「有画面没声音」。这里先补音频输入、再排音频输出，
        // 视频输出另加单轮上限，保证音频每个循环都能被服务到。
        if (aCodec != null && !audioInputDone && !audioEos && pendingAudioIndex < 0) {
            worked = feedAudio() || worked
        }
        worked = drainAudio() || worked

        // 音轨掉线（设备抢占 / 重建失败）时定期重试，避免整段视频从此没有声音。
        if (aCodec != null && audioTrack == null && lastPcmFormat != null) {
            val now = System.nanoTime()
            if (now - lastAudioRetryNs > 1_000_000_000L) {
                lastAudioRetryNs = now
                runCatching { setupAudioTrackInternal(lastPcmFormat!!) }
                    .onFailure { Log.w(TAG, "audio track retry failed: ${it.javaClass.simpleName}") }
            }
        } else if (aCodec != null && audioTrack != null) {
            checkAudioHealth(nowNs)
        }

        // 背压只拦视频输入；drain 必须每轮执行，否则会形成「等时钟 -> 不解输出」死锁。
        // Surface 已失效时两个都不做：继续提交只会把解码器打成 UNINITIALIZED。
        if (vCodec != null && videoActive && outputSurfaceValid && !videoInputDone && !videoEos &&
            lastQueuedPtsUs - masterUs <= VIDEO_AHEAD_US
        ) {
            worked = feedVideo() || worked
        }
        if (outputSurfaceValid) {
            worked = drainVideo(nowNs, masterUs) || worked
        }

        val vDone = vFormat == null || (videoEos && videoInputDone)
        val aDone = aFormat == null || (audioEos && audioInputDone)
        val endPtsUs = when {
            lastPtsUs > 0 -> lastPtsUs
            lastAudioPtsUs > 0 -> lastAudioPtsUs
            else -> lengthUs
        }
        if (playing && vDone && aDone && pendingAudioIndex < 0 &&
            masterUs >= endPtsUs - 100_000L
        ) {
            endIfDrained()
        } else if (playing && lengthUs > 0 && masterUs >= lengthUs - 150_000L) {
            // 注意：这里必须用真实时长 lengthUs 判断，不能用 endPtsUs（最后一条已解码帧的 pts）。
            // 解码落后时 masterUs 很快会超过 lastPts，用 endPtsUs 会每 1.5s 误判一次片尾。
            // v3.19 兜底：片尾若因为某条轨道没有回报 EOS（部分封装/解码器不给
            // BUFFER_FLAG_END_OF_STREAM），时钟会一直停在 length-50ms，画面还在刷、
            // 进度条却不动，也不会触发下一首/循环。这里持续 1.5s 到片尾就强制收尾。
            if (endHoldSinceNs == 0L) {
                endHoldSinceNs = nowNs
            } else if (nowNs - endHoldSinceNs > 1_500_000_000L) {
                endHoldSinceNs = 0L
                Log.w(TAG, "end fallback: clock pinned at end, force finish")
                endIfDrained()
            }
        } else {
            endHoldSinceNs = 0L
        }
        dbg(masterUs)
        return worked
    }

    private fun endIfDrained() {
        if (!prepared) return
        val at = if (lengthUs > 0) lengthUs else currentMediaUs()
        prepared = false
        playing = false
        synchronized(clockLock) {
            baseMediaUs = at
            anchorNs = System.nanoTime()
            audioClockEnabled = false
        }
        cb.onEnded()
    }

    // ---------------------------------------------------------------- 视频输入 / 输出

    private fun feedVideo(): Boolean {
        val codec = vCodec ?: return false
        val ex = vExtractor ?: return false
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        val buf = codec.getInputBuffer(index)
            ?: throw IOException("video input buffer null")
        buf.clear()

        // 高码率关键帧可能很大：直接读进 codec 缓冲，容量不够就明确降级，
        // 不能截断、丢关键帧或塞入 size=0 / pts=0 的伪样本污染时间轴。
        val sampleSize = ex.sampleSize
        if (sampleSize > buf.capacity()) {
            throw IOException("video sample ${sampleSize}B > input ${buf.capacity()}B")
        }
        val size = ex.readSampleData(buf, 0)
        if (size < 0) {
            codec.queueInputBuffer(
                index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
            )
            videoInputDone = true
            return true
        }
        val rawPtsUs = ex.sampleTime + fragmentBaseUs
        // v3.28：负时间戳（带 edit list / 负 ctts 偏移的 MOV 首帧可能出现）不能丢样本：
        // 丢掉的若是 IDR / 参考帧，后面整段 GOP 都会花屏；钳到 0 照常送进解码器。
        val ptsUs = if (rawPtsUs < 0) {
            Log.w(TAG, "video pts<0: raw=$rawPtsUs size=$size clamp to 0")
            0L
        } else rawPtsUs
        codec.queueInputBuffer(index, 0, size, ptsUs, 0)
        lastQueuedPtsUs = ptsUs
        ex.advance()
        return true
    }

    private fun drainVideo(nowNs: Long, masterUs: Long): Boolean {
        val codec = vCodec ?: return false
        val info = MediaCodec.BufferInfo()
        var worked = false
        var iterations = 0
        // 已经解出来但迟到的一帧：只保留最新的一帧，最后一次性显示。
        // 旧实现把迟到帧直接丢弃、每 250ms 才强制出一帧 —— 高帧率片源会退化成 4fps 幻灯片。
        var latestLate = -1

        while (iterations++ < MAX_VIDEO_DRAIN) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                runCatching {
                    val f = codec.outputFormat
                    val w = f.getInteger(MediaFormat.KEY_WIDTH)
                    val h = f.getInteger(MediaFormat.KEY_HEIGHT)
                    // 输出格式给的仍是编码方向的宽高（解码器把旋转应用在渲染上），按旋转换算成显示方向。
                    applyDisplayDims(w, h)
                }
                worked = true
                continue
            }
            if (index < 0) continue
            worked = true

            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                runCatching { codec.releaseOutputBuffer(index, false) }
                videoEos = true
                break
            }

            decodedFrames++
            val ptsUs = info.presentationTimeUs
            if (ptsUs > lastPtsUs) lastPtsUs = ptsUs
            val frameUs = if (videoFps > 0f) {
                (1_000_000f / videoFps).toLong().coerceIn(8_000L, 100_000L)
            } else {
                40_000L
            }
            val targetUs = seekTargetUs
            if (targetUs >= 0 && ptsUs + frameUs < targetUs) {
                runCatching { codec.releaseOutputBuffer(index, false) }
                droppedFrames++
                consecutiveDroppedFrames++
                continue
            }
            if (targetUs >= 0) seekTargetUs = -1L

            val lateUs = masterUs - ptsUs
            val inGrace = nowNs < seekGraceUntilNs
            val mustShow = renderedFrames == 0L ||
                nowNs - lastRenderedAtNs > FORCE_SHOW_GAP_NS
            // 迟到阈值随帧间隔自适应：60fps 时 3 帧 ≈ 50ms，30fps 时 ≈ 100ms。
            val dropLate = max(DROP_LATE_US, frameUs * 3)
            if (!inGrace && !mustShow && lateUs > dropLate) {
                // 迟到的帧不立刻丢：记住最新的一帧，排空结束后只显示它。
                if (latestLate >= 0) {
                    runCatching { codec.releaseOutputBuffer(latestLate, false) }
                }
                latestLate = index
            } else {
                val renderNs = nowNs + max(0L, ptsUs - masterUs) * 1000
                // 解码器可能因为 Surface 失效被打成 UNINITIALIZED：这里失败只丢这一帧，
                // 不能让 CodecException 把整个会话带走；同时记录错误供看门狗识别。
                val ok = runCatching { codec.releaseOutputBuffer(index, renderNs) }
                    .onFailure {
                        noteCodecError("render failed", it)
                        droppedFrames++
                        consecutiveDroppedFrames++
                    }
                    .isSuccess
                if (ok) {
                    renderedFrames++
                    consecutiveDroppedFrames = 0
                    lastRenderedAtNs = nowNs
                    renderOnce = false
                }
            }
        }

        if (latestLate >= 0) {
            // 直接显示最新帧（不带时间戳），保证解码落后时也有画面，而不是长时间黑屏。
            runCatching { codec.releaseOutputBuffer(latestLate, true) }
                .onSuccess {
                    renderedFrames++
                    consecutiveDroppedFrames = 0
                    lastRenderedAtNs = nowNs
                    renderOnce = false
                    droppedFrames++
                }
                .onFailure {
                    noteCodecError("render latest failed", it)
                    droppedFrames++
                    consecutiveDroppedFrames++
                }
        }
        return worked
    }

    private fun applySurfaceInternal(surface: Surface?, gen: Long) {
        if (released) return
        val valid = surface != null && surface.isValid
        outputSurfaceValid = valid
        // 同一 Surface 引用 + 同一代次且解码器仍活着才可跳过；
        // 对象引用相同但代次变了（底层窗口已换）必须重建。
        if (valid && vCodec != null && codecSurface === surface && codecSurfaceGen == gen &&
            codecSurface?.isValid == true
        ) return

        val posUs = currentMediaUs()
        releaseVideoCodec()
        if (!valid || !videoActive || vFormat == null) return
        // 新 Surface（音频→视频、PiP 往返）同样要先把数据源拉回当前位置。
        repositionVideoSource(posUs)
        createVideoCodec(surface!!, posUs, surfaceGen = gen)
    }

    private fun createVideoCodec(
        surface: Surface,
        posUs: Long,
        forceSoftware: Boolean = false,
        surfaceGen: Long = this.surfaceGen
    ) {
        if (released) throw IOException("released")
        if (!surface.isValid) throw IOException("video surface invalid before configure")
        val format = vFormat ?: throw IOException("video format missing")
        val mime = format.getString(MediaFormat.KEY_MIME)
            ?: throw IOException("video mime missing")

        // 超高码率（4K60 / 100Mbps+）单帧可达数 MB，关键帧更大。解码器默认输入缓冲
        // 常常只有 1MB 左右，样本塞不进去就只能黑屏或报错。按探测到的最大样本预留，
        // 并把请求值限制在 2MB..24MB，避免低码率片源白白多占内存。
        val probeMax = fragmentIndex?.maxSampleBytes ?: 0
        val wantInput = probeMax
            .coerceAtLeast(4 shl 20)
            .coerceAtMost(24 shl 20)
        runCatching {
            val current = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else 0
            if (current < wantInput) {
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, wantInput)
            }
        }

        // v3.28：4K60 这类高帧率片源给解码器一个「实时 + 工作帧率」提示（ExoPlayer 同款做法）。
        // 部分芯片（尤其高通）不给 operating-rate 会按低频档位跑，4K60 Main10 就跟不上。
        // 这只是提示：个别机型处理不当导致 configure 失败时，下面会去掉提示再试一次。
        val rate = when {
            videoFps > 0f -> videoFps
            videoW.toLong() * videoH.toLong() >= 8_000_000L -> 60f
            else -> 0f
        }
        val hinted = !forceSoftware && rate >= 50f
        if (hinted) applyRealtimeHints(format, rate)

        var codecName: String? = null
        var codec = if (forceSoftware) {
            softwareVideoDecoder(mime, format)
                ?: throw IOException("no software decoder for $mime")
        } else {
            // createDecoderByType 只按 MIME 选“默认”解码器，不看 profile/level/分辨率。
            // 4K HEVC Main10 这类格式必须让平台按 format 能力匹配，否则会选中一个
            // 根本不支持该规格的解码器（表现为首个关键帧就报错、黑屏）。
            // v3.28：严格匹配落空时放宽到「同 profile 的硬件解码器」，见 resolveVideoDecoderName。
            val picked = runCatching { resolveVideoDecoderName(format) }.getOrNull()
            if (picked != null) {
                Log.i(TAG, "decoder for format: $picked")
                codecName = picked
                // 放宽命中说明该解码器「声明的 level」低于码流（典型：声明 5.0、码流 5.1）。
                // level 对解码器只是提示，带进 configure 反而可能被 Codec2 当成越界参数拒掉。
                if (decoderMatchRelaxed) runCatching { format.removeKey(MediaFormat.KEY_LEVEL) }
                MediaCodec.createByCodecName(picked)
            } else {
                Log.w(TAG, "no decoder declares support for this format, try default $mime")
                MediaCodec.createDecoderByType(mime)
            }
        }
        try {
            codec.configure(format, surface, null, 0)
            codec.start()
        } catch (t: Throwable) {
            // configure/start 失败时把半初始化的解码器收掉，避免泄漏后再次 configure 报错。
            runCatching { codec.release() }
            if (!hinted) throw t
            Log.w(TAG, "configure with realtime hints failed (${t.javaClass.simpleName}), retry without")
            clearRealtimeHints(format)
            codec = if (codecName != null) MediaCodec.createByCodecName(codecName)
            else MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, surface, null, 0)
                codec.start()
            } catch (t2: Throwable) {
                runCatching { codec.release() }
                throw t2
            }
        }
        if (!surface.isValid) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            throw IOException("video surface invalid after configure")
        }
        vCodec = codec
        codecSurface = surface
        codecSurfaceGen = surfaceGen
        outputSurfaceValid = surface.isValid
        consecutiveDroppedFrames = 0
        videoSoftwareDecoder = forceSoftware || isSoftwareCodec(codec.name)
        videoEos = false
        videoInputDone = false
        lastQueuedPtsUs = posUs
        lastPtsUs = posUs
        seekTargetUs = posUs
        seekGraceUntilNs = System.nanoTime() + SEEK_GRACE_NS
        renderOnce = true
        lastRenderedAtNs = System.nanoTime()
        Log.i(
            TAG,
            "video decoder=${codec.name} software=$videoSoftwareDecoder " +
                "size=${format.getInteger(MediaFormat.KEY_WIDTH)}x" +
                format.getInteger(MediaFormat.KEY_HEIGHT) +
                " maxInput=${runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(0)}" +
                " probeMaxSample=$probeMax"
        )
        runCatching {
            if (fragmentIndex == null) {
                vExtractor?.seekTo(posUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
        }
    }

    private fun applyRealtimeHints(format: MediaFormat, rate: Float) {
        runCatching {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)          // 0 = 实时
            format.setFloat(MediaFormat.KEY_OPERATING_RATE, rate)   // 提示芯片按该帧率拉频
        }
    }

    private fun clearRealtimeHints(format: MediaFormat) {
        runCatching { format.removeKey(MediaFormat.KEY_PRIORITY) }
        runCatching { format.removeKey(MediaFormat.KEY_OPERATING_RATE) }
    }

    private fun isSoftwareCodec(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("software") || n.startsWith("c2.android.") ||
            n.startsWith("omx.google.")
    }

    /** 硬解不支持该 profile 时，找一个真正支持当前 MediaFormat 的软件解码器。 */
    private fun softwareVideoDecoder(mime: String, format: MediaFormat): MediaCodec? {
        val infos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.getOrDefault(emptyArray())
        var fallbackName: String? = null
        for (info in infos) {
            if (info.isEncoder || !info.supportedTypes.any { it.equals(mime, true) }) continue
            if (!isSoftwareCodec(info.name)) continue
            val supported = runCatching {
                info.getCapabilitiesForType(mime).isFormatSupported(format)
            }.getOrDefault(false)
            if (!supported) {
                // 软件解码器的声明上限（常见写成 1920x1080）往往比实际能力保守，
                // 先记下来当最后手段，等确认没有任何“声明支持”的软解再试。
                if (fallbackName == null) fallbackName = info.name
                continue
            }
            val codec = runCatching { MediaCodec.createByCodecName(info.name) }.getOrNull()
            if (codec != null) return codec
        }
        val last = fallbackName ?: return null
        Log.w(TAG, "no software decoder declares support, try $last anyway")
        return runCatching { MediaCodec.createByCodecName(last) }.getOrNull()
    }

    private fun releaseVideoCodec() {
        val c = vCodec
        runCatching { c?.stop() }
        runCatching { c?.release() }
        vCodec = null
        codecSurface = null
        codecSurfaceGen = Long.MIN_VALUE
    }

    private fun applyVideoActiveInternal(on: Boolean) {
        if (!on) {
            releaseVideoCodec()
            outputSurfaceValid = surfaceRef?.isValid == true
            return
        }
        if (vFormat == null) return
        val surf = surfaceRef
        if (surf == null || !surf.isValid) {
            outputSurfaceValid = false
            return
        }
        val gen = surfaceGen
        val needsRebuild = vCodec == null || codecSurface !== surf ||
            codecSurfaceGen != gen || codecSurface?.isValid != true
        if (!needsRebuild) {
            outputSurfaceValid = true
            return
        }
        releaseVideoCodec()
        val pos = currentMediaUs()
        // 音频模式期间视频 extractor 停在「当时读到哪」，与当前播放位置可能差几十秒。
        // 不重新定位就直接建解码器，会把旧位置的数据喂进去：轻则满屏丢帧，重则长时间黑屏。
        repositionVideoSource(pos)
        createVideoCodec(surf, pos, surfaceGen = gen)
    }

    private fun noteCodecError(where: String, t: Throwable) {
        codecErrorCount++
        lastCodecErrorAtMs = SystemClock.elapsedRealtime()
        Log.w(TAG, "$where: ${t.javaClass.simpleName} ${t.message}")
    }

    /** 把视频数据源重新定位到 [posUs]：分片文件换窗口，普通文件走 extractor.seekTo。 */
    private fun repositionVideoSource(posUs: Long) {
        val frag = fragmentIndex
        val fragUri = fragmentUri
        if (frag != null && fragUri != null) {
            runCatching {
                installFragmentExtractors(fragUri, frag, posUs)
                selectTracks()
            }.onFailure {
                Log.w(TAG, "reposition: fragment reopen failed ${it.javaClass.simpleName}")
            }
        } else {
            runCatching {
                vExtractor?.seekTo(posUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
        }
    }

    // ---------------------------------------------------------------- 音频

    private fun feedAudio(): Boolean {
        val codec = aCodec ?: return false
        val ex = aExtractor ?: return false
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        val buf = codec.getInputBuffer(index) ?: return false

        while (true) {
            buf.clear()
            val sampleSize = ex.sampleSize
            if (sampleSize > buf.capacity()) {
                throw IOException("audio sample ${sampleSize}B > input ${buf.capacity()}B")
            }
            val size = ex.readSampleData(buf, 0)
            if (size < 0) {
                codec.queueInputBuffer(
                    index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
                audioInputDone = true
                return true
            }
            val rawPts = ex.sampleTime
            if (rawPts == -1L) {
                // 无效时间戳样本：在同一输入槽原地跳过并读取下一帧，绝不向解码器喂 size=0/pts=0 的空包
                badAudioPts++
                if (badAudioPts <= 3) {
                    Log.w(TAG, "audio pts=-1: size=$size skip#${badAudioPts}")
                }
                ex.advance()
                if (badAudioPts > 200) {
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    audioInputDone = true
                    return true
                }
                continue
            }
            val ptsUs = (rawPts + fragmentBaseUs).coerceAtLeast(0L)
            badAudioPts = 0
            codec.queueInputBuffer(index, 0, size, ptsUs, 0)
            if (vFormat == null) lastAudioPtsUs = ptsUs
            ex.advance()
            return true
        }
    }

    private fun drainAudio(): Boolean {
        val codec = aCodec ?: return false
        var worked = false

        if (pendingAudioIndex >= 0) {
            worked = writePendingAudio() || worked
            if (pendingAudioIndex >= 0) return worked
        }

        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return worked
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // 音轨格式变化（或 seek 后重新协商）时重建 AudioTrack。这里不允许抛出去：
                // 音频重建失败只应该“暂时没声音”，不能把整个 Turbo 会话打死。
                runCatching { setupAudioTrackInternal(codec.outputFormat) }
                    .onFailure {
                        Log.w(TAG, "audio track setup failed: ${it.javaClass.simpleName} ${it.message}")
                        audioTrack = null
                    }
                worked = true
                continue
            }
            if (index < 0) continue
            worked = true

            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                codec.releaseOutputBuffer(index, false)
                audioEos = true
                break
            }
            val out = codec.getOutputBuffer(index)
            if (out == null || info.size <= 0) {
                codec.releaseOutputBuffer(index, false)
                continue
            }
            val start = info.offset.coerceIn(0, out.capacity())
            val end = (info.offset + info.size).coerceIn(start, out.capacity())
            if (end <= start) {
                codec.releaseOutputBuffer(index, false)
                continue
            }
            out.position(start)
            out.limit(end)
            pendingAudioIndex = index
            pendingAudioBuffer = out
            worked = writePendingAudio() || worked
            if (pendingAudioIndex >= 0) break
        }
        return worked
    }

    /**
     * 非阻塞写最多保留一个 codec 输出缓冲。写不完就停在原地等 AudioTrack 腾空间，
     * 不会再申请「旧数据 + 新数据」的大数组。
     */
    /**
     * 音频存活检查（v3.18）。
     *
     * 4K 高码率 / 连续拖动后偶发「有画面没声音」，实测表现为两种：
     *  1) AudioTrack 被系统暂停（playState != PLAYING）→ write 永远返回 0，缓冲区满死；
     *  2) AudioTrack 还活着但播放头不再推进，缓冲一直占着 → 音频输入也拿不到空 buffer。
     * 这里每秒检查一次，发现停摆就重建音轨，声音能自己回来，不用退出重进。
     */
    private fun checkAudioHealth(nowNs: Long) {
        val track = audioTrack ?: return
        if (!playing || audioEos) {
            audioStallSinceNs = 0L
            return
        }
        val state = runCatching { track.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
        if (state != AudioTrack.PLAYSTATE_PLAYING) {
            if (nowNs - lastAudioHealthNs > 500_000_000L) {
                lastAudioHealthNs = nowNs
                Log.w(TAG, "audio track not playing (state=$state), restart")
                runCatching { track.play() }
                runCatching { track.setVolume(volume / 100f) }
                synchronized(clockLock) { resetAudioClockLocked(currentMediaUs(), nowNs) }
            }
            return
        }
        val head = runCatching { track.playbackHeadPosition.toLong() }.getOrDefault(0L)
        if (head != audioHealthHead) {
            audioHealthHead = head
            audioStallSinceNs = 0L
            return
        }
        if (audioStallSinceNs == 0L) {
            audioStallSinceNs = nowNs
            return
        }
        // 播放头 2 秒没动，且输出缓冲被占住 → 音轨实际已经哑了，重建。
        if (nowNs - audioStallSinceNs > 2_000_000_000L) {
            audioStallSinceNs = 0L
            releasePendingAudioOutput()
            dropAudioTrack("head stalled at $head")
        }
    }

    private fun writePendingAudio(): Boolean {
        val index = pendingAudioIndex
        if (index < 0) return false
        val buf = pendingAudioBuffer
        if (buf == null) {
            releasePendingAudioOutput()
            return false
        }
        val track = audioTrack
        if (track == null) {
            // v3.18：AudioTrack 还没建好（或已被系统回收）时只丢这一块并等 step() 重建，
            // 绝不抛异常 —— 原来这里一抛就整条 Turbo 退出，表现正是「有画面没声音」。
            releasePendingAudioOutput()
            return false
        }
        val n = try {
            track.write(buf, buf.remaining(), AudioTrack.WRITE_NON_BLOCKING)
        } catch (t: Throwable) {
            Log.w(TAG, "AudioTrack.write threw ${t.javaClass.simpleName}")
            -1
        }
        if (n < 0) {
            // ERROR_DEAD_OBJECT / ERROR_INVALID_OPERATION：这条音轨已经废了，扔掉重建。
            releasePendingAudioOutput()
            dropAudioTrack("write=$n")
            return false
        }
        if (!buf.hasRemaining()) {
            pendingAudioIndex = -1
            pendingAudioBuffer = null
            runCatching { aCodec?.releaseOutputBuffer(index, false) }
        }
        return n > 0
    }

    /** 丢弃当前 AudioTrack 并由 step() 用最近一次 PCM 格式重建（v3.18）。 */
    private fun dropAudioTrack(reason: String) {
        val dead = audioTrack
        if (dead == null) return
        Log.w(TAG, "drop audio track: $reason")
        audioTrack = null
        synchronized(clockLock) { audioClockEnabled = false }
        runCatching { dead.pause() }
        runCatching { dead.flush() }
        runCatching { dead.release() }
        lastAudioRetryNs = 0L
    }

    private fun releasePendingAudioOutput() {
        val index = pendingAudioIndex
        pendingAudioIndex = -1
        pendingAudioBuffer = null
        if (index >= 0) runCatching { aCodec?.releaseOutputBuffer(index, false) }
    }

    private fun setupAudioTrackInternal(format: MediaFormat) {
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        if (rate <= 0 || channels <= 0) throw IOException("invalid audio format")
        val encoding = runCatching {
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
        }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
        if (rate == audioSampleRate && channels == audioChannels &&
            encoding == audioPcmEncoding && audioTrack != null
        ) return

        val mediaUs = currentMediaUs()
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        synchronized(audioTrackLock) {
            runCatching { audioTrack?.release() }
            audioTrack = null
        }

        val declaredMask = runCatching {
            if (format.containsKey(MediaFormat.KEY_CHANNEL_MASK)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_MASK)
            } else 0
        }.getOrDefault(0)
        val channelMask = if (declaredMask > 0) {
            declaredMask
        } else {
            channelMaskFor(channels)
        }
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 2
        }
        val minBuf = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
        if (minBuf <= 0) throw IOException("AudioTrack min buffer=$minBuf")
        val wanted = minBuf
            .coerceAtLeast(rate / 5 * channels * bytesPerSample)
            .coerceAtMost(8 * 1024 * 1024)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(rate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(wanted * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioSampleRate = rate
        audioChannels = channels
        audioPcmEncoding = encoding
        lastPcmFormat = format
        synchronized(audioTrackLock) {
            audioTrack = track
            track.setVolume(volume / 100f)
            if (speed != 1f) {
                runCatching {
                    track.playbackParams = android.media.PlaybackParams()
                        .setSpeed(speed).setPitch(1f)
                }
            }
        }
        val now = System.nanoTime()
        synchronized(clockLock) {
            baseMediaUs = mediaUs
            anchorNs = now
            resetAudioClockLocked(mediaUs, now)
        }
        if (playing) synchronized(audioTrackLock) { runCatching { track.play() } }
    }

    private fun channelMaskFor(channels: Int): Int = when (channels) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
        else -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
    }

    private fun startAudioInternal() {
        if (!playing || !prepared || audioEos) return
        var track = audioTrack
        if (track == null) {
            // seek / 切模式后 AudioTrack 可能已经被系统回收，用最近一次 PCM 格式重建。
            val fmt = lastPcmFormat ?: return
            runCatching { setupAudioTrackInternal(fmt) }
                .onFailure { Log.w(TAG, "startAudio: rebuild failed ${it.javaClass.simpleName}") }
            track = audioTrack ?: return
        }
        val startedNow = synchronized(audioTrackLock) {
            val active = audioTrack ?: return@synchronized false
            if (active.playState != AudioTrack.PLAYSTATE_PLAYING) {
                runCatching { active.play() }
                runCatching { active.setVolume(volume / 100f) }
                true
            } else false
        }
        if (startedNow) {
            val now = System.nanoTime()
            synchronized(clockLock) {
                resetAudioClockLocked(currentMediaUs(), now)
            }
        }
    }

    // ---------------------------------------------------------------- 时钟 / seek

    /** UI 线程可 4Hz 直接调用：不等待解码、不访问 codec。 */
    private fun currentMediaUs(): Long {
        pendingSeekUs.takeIf { it >= 0 }?.let { return clampUs(it) }
        synchronized(clockLock) {
            val now = System.nanoTime()
            val systemUs = if (playing) {
                val elapsedUs = ((now - anchorNs) / 1000f * speed).toLong()
                clampUs(baseMediaUs + elapsedUs.coerceAtLeast(0L))
            } else {
                clampUs(baseMediaUs)
            }

            if (!playing || !audioClockEnabled ||
                audioSampleRate <= 0 || audioEos
            ) return systemUs

            val head = synchronized(audioTrackLock) {
                val track = audioTrack ?: return@synchronized -1L
                runCatching { track.playbackHeadPosition.toLong() }.getOrDefault(0L)
            }
            if (head < 0L) return systemUs
            if (head != lastAudioHead) {
                lastAudioHead = head
                lastHeadMoveNs = now
            }
            if (lastHeadMoveNs <= 0L ||
                now - lastHeadMoveNs > AUDIO_STALL_NS
            ) {
                // 播放头从未启动/已经停摆：永久切系统时钟直到下一次 play/seek，
                // 绝不拿冻结的 0 当主时钟。
                audioClockEnabled = false
                return systemUs
            }

            val frames = head - audioBaseHead
            if (frames < 0L) {
                // playbackHeadPosition 回绕或设备在 flush 后重置：重建基线，不把旧帧数加进去。
                audioBaseHead = head
                audioBaseMediaUs = systemUs
                return systemUs
            }
            val audioUs = clampUs(
                audioBaseMediaUs + frames * 1_000_000L / audioSampleRate
            )
            if (abs(audioUs - systemUs) > MAX_CLOCK_DRIFT_US) {
                // 只校准锚点，不让 UI 出现一次跳数；视频 PTS 之后继续跟音频走。
                baseMediaUs = audioUs
                anchorNs = now
            }
            return audioUs
        }
    }

    private fun resetAudioClockLocked(mediaUs: Long, nowNs: Long) {
        val track = audioTrack
        audioClockEnabled = track != null && audioSampleRate > 0 && !audioEos
        val head = runCatching { track?.playbackHeadPosition?.toLong() ?: 0L }
            .getOrDefault(0L)
        audioBaseHead = head
        audioBaseMediaUs = mediaUs
        lastAudioHead = head
        lastHeadMoveNs = nowNs
    }

    private fun seekInternal(targetUs: Long) {
        val wasPlaying = playing
        val target = clampUs(targetUs)
        releasePendingAudioOutput()

        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }

        // 分片 MP4：换一条“初始化段 + 目标 moof 起的尾部”虚拟数据源。
        // 这一步把 seek 从“从 0 顺序读 5GB”变成“当前 GOP 内定位”。
        val frag = fragmentIndex
        val fragUri = fragmentUri
        if (frag != null && fragUri != null) {
            val ok = runCatching {
                installFragmentExtractors(fragUri, frag, target)
                val t = selectTracks()
                t.first >= 0 || t.second >= 0
            }.getOrDefault(false)
            if (!ok) {
                // 分片定位失败就退回普通数据源：能播、能拖，比死磕索引重要。
                Log.w(TAG, "fragment seek failed, degrade to plain source")
                fragmentIndex = null
                releaseExtractors()
                runCatching { installPlainExtractors(fragUri) }
                runCatching { selectTracks() }
            }
        }

        if (fragmentIndex == null) {
            // 分片 MP4 的 MediaExtractor.seekTo 是空操作（实测返回 0ms 但帧时间不动），
            // 位置完全由上面的窗口决定，再调 seek 反而可能打乱映射。
            runCatching {
                vExtractor?.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            runCatching {
                aExtractor?.seekTo(target, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
        }
        fragmentBaseUs = if (fragmentIndex != null) fragmentBaseUs else 0L
        // 降级也失败：没有数据源就不要假装在播，交给上层回退。
        if (vFormat != null && vExtractor == null) {
            fail("Turbo 拖动后数据源不可用")
            return
        }
        runCatching { vCodec?.flush() }
        runCatching { aCodec?.flush() }

        videoEos = false
        audioEos = false
        videoInputDone = false
        audioInputDone = false
        badAudioPts = 0
        lastQueuedPtsUs = target
        lastPtsUs = target
        lastAudioPtsUs = target
        seekTargetUs = target
        renderOnce = true
        lastRenderedAtNs = System.nanoTime()

        val now = System.nanoTime()
        seekGraceUntilNs = now + SEEK_GRACE_NS
        // 拖动后重新计音频健康基线，避免拿「上一段的播放头」误判停摆。
        audioHealthHead = -1L
        audioStallSinceNs = 0L
        lastAudioHealthNs = 0L
        synchronized(clockLock) {
            baseMediaUs = target
            anchorNs = now
            playing = wasPlaying
            resetAudioClockLocked(target, now)
        }
        if (wasPlaying) startAudioInternal()
        cb.onProgress(target / 1000)
    }

    private fun clampUs(us: Long): Long {
        if (us <= 0L) return 0L
        val maxUs = if (lengthUs > 0) (lengthUs - 50_000L).coerceAtLeast(0L)
        else Long.MAX_VALUE
        return us.coerceAtMost(maxUs)
    }

    private fun fail(reason: String, t: Throwable? = null) {
        if (released || !failureNotified.compareAndSet(false, true)) return
        prepared = false
        playing = false
        pendingSeekUs = -1L
        Log.w(TAG, "$reason ${t?.javaClass?.simpleName ?: ""} ${t?.message ?: ""}")
        cb.onError(if (t == null) reason else "$reason：${t.javaClass.simpleName}")
    }

    private fun dbg(masterUs: Long) {
        if (!Log.isLoggable(TAG, Log.DEBUG)) return
        val now = System.currentTimeMillis()
        if (now - dbgAt < 1_500L) return
        dbgAt = now
        val head = runCatching { audioTrack?.playbackHeadPosition ?: -1 }
            .getOrDefault(-1)
        Log.d(
            TAG,
            "pos=${masterUs / 1000} len=${lengthUs / 1000} head=$head " +
                "rendered=$renderedFrames dropped=$droppedFrames " +
                "pending=${pendingAudioIndex >= 0} seek=${seekTargetUs / 1000}"
        )
    }

    private var dbgAt = 0L
}
