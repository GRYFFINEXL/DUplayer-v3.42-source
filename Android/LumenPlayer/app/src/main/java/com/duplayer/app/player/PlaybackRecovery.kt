package com.duplayer.app.player

/**
 * v3.40：PiP / Surface 丢失恢复的纯 Kotlin 状态机与判定逻辑。
 *
 * 放在这里的东西不依赖 Android Framework，方便在 JVM 单元测试里覆盖：
 *  - 明确的 PiP 生命周期阶段（避免 onPause/onStop 把 PiP 当普通后台）
 *  - 播放会话 ID / Surface generation / 恢复任务 token 三重校验
 *  - 黑屏六类原因判定（暂停 / 播完 / 缓冲 / 解码卡死 / Surface 失效 / 输出丢失）
 *  - 五级恢复策略的节流、超时、升级与「不永久卡死」的退出条件
 */
enum class PlaybackPhase {
    NORMAL_PLAYBACK,
    ENTERING_PIP,
    PIP_ACTIVE,
    EXITING_PIP,
    RESTORING_SURFACE,
    RECOVERING_VIDEO;

    /**
     * 是否处于「PiP 生命周期」：进入中 / 小窗显示中 / 退出过渡中。
     * RESTORING_SURFACE / RECOVERING_VIDEO 可能发生在普通全屏播放里（与 PiP 无关），
     * 不能仅凭这两个阶段就拒绝普通后台挂起——是否算 PiP 由状态机的 pipWindowVisible 决定。
     */
    val inPipFlow: Boolean
        get() = this == ENTERING_PIP || this == PIP_ACTIVE || this == EXITING_PIP
}

enum class RecoveryLevel(val level: Int, val label: String) {
    REBIND_SURFACE(1, "重新获取并绑定 Surface"),
    REBIND_OUTPUT(2, "重新绑定视频输出目标"),
    REBUILD_DECODER(3, "重建视频解码器（保留音频会话）"),
    REBUILD_PLAYER_OUTPUT(4, "重建当前播放器视频输出"),
    FALLBACK_LIBVLC(5, "切换到备用 libVLC 解码路径");

    companion object {
        fun from(level: Int): RecoveryLevel? = values().firstOrNull { it.level == level }
    }
}

enum class BlackScreenCause {
    NONE,
    USER_PAUSED,
    ENDED,
    BUFFERING,
    DECODER_STALL,
    SURFACE_INVALID,
    OUTPUT_LOST
}

/** 一次异步任务/恢复动作的防过期凭证：播放会话 + Surface 代次 + 任务 token。 */
data class RecoveryGuard(
    val sessionId: Long,
    val surfaceGen: Long,
    val taskToken: Long
)

/**
 * PiP 进出与 Surface 恢复的显式状态机。
 *
 * 关键约束：
 *  - 换视频（newPlaybackSession）会作废所有旧 session 的延迟任务；
 *  - Surface 每变化一次 generation +1，并作废依赖旧 Surface 的恢复任务；
 *  - 每次恢复/延迟确认都带 taskToken，用户暂停、拖动、切歌后会递增 token，
 *    旧任务即使晚到也不会覆盖用户最新操作。
 */
class PiPStateMachine {
    private var phase = PlaybackPhase.NORMAL_PLAYBACK
    private var sessionId = 0L
    private var surfaceGen = 0L
    private var taskToken = 0L
    private var pipWindowVisible = false

    @Synchronized
    fun newPlaybackSession(): Long {
        sessionId++
        surfaceGen = 0
        taskToken++
        pipWindowVisible = false
        phase = PlaybackPhase.NORMAL_PLAYBACK
        return sessionId
    }

    @Synchronized fun currentSessionId(): Long = sessionId
    @Synchronized fun currentPhase(): PlaybackPhase = phase
    @Synchronized fun currentSurfaceGen(): Long = surfaceGen
    @Synchronized fun currentTaskToken(): Long = taskToken
    @Synchronized fun isPipWindowVisible(): Boolean = pipWindowVisible
    @Synchronized fun isInPipFlow(): Boolean = phase.inPipFlow || pipWindowVisible

    @Synchronized
    fun captureGuard(): RecoveryGuard = RecoveryGuard(sessionId, surfaceGen, taskToken)

    @Synchronized
    fun nextTaskToken(): Long {
        taskToken++
        return taskToken
    }

    @Synchronized
    fun isGuardCurrent(g: RecoveryGuard): Boolean =
        g.sessionId == sessionId && g.taskToken == taskToken && g.surfaceGen == surfaceGen

    @Synchronized
    fun isSessionCurrent(session: Long): Boolean = session == sessionId

    /** 供主线程/回调线程上报 Surface 代次；同一代或更旧的代次被忽略。 */
    @Synchronized
    fun onSurfaceChanged(newGen: Long): Boolean {
        if (newGen <= surfaceGen) return false
        surfaceGen = newGen
        // 依赖旧 Surface 的延迟任务立即失效。
        taskToken++
        return true
    }

    @Synchronized
    fun onEnterPipRequested(session: Long? = null): RecoveryGuard? {
        if (session != null && session != sessionId) return null
        if (phase != PlaybackPhase.NORMAL_PLAYBACK) return null
        phase = PlaybackPhase.ENTERING_PIP
        pipWindowVisible = true
        taskToken++
        return captureGuard()
    }

    /** 系统回调 onPictureInPictureModeChanged(true)：兼容手动进入与 Android 12+ 系统自动进入。 */
    @Synchronized
    fun onPipEntered(): Boolean {
        val ok = when (phase) {
            PlaybackPhase.ENTERING_PIP, PlaybackPhase.NORMAL_PLAYBACK -> true
            PlaybackPhase.PIP_ACTIVE -> true
            else -> false
        }
        if (!ok) return false
        phase = PlaybackPhase.PIP_ACTIVE
        pipWindowVisible = true
        taskToken++
        return true
    }

    @Synchronized
    fun onPipExiting(): RecoveryGuard? {
        if (!pipWindowVisible && phase != PlaybackPhase.PIP_ACTIVE &&
            phase != PlaybackPhase.ENTERING_PIP
        ) return null
        phase = PlaybackPhase.EXITING_PIP
        pipWindowVisible = false
        taskToken++
        return captureGuard()
    }

    @Synchronized
    fun onRestoringSurface(session: Long? = null): Boolean {
        if (session != null && session != sessionId) return false
        phase = PlaybackPhase.RESTORING_SURFACE
        taskToken++
        return true
    }

    @Synchronized
    fun onRecoveringVideo(session: Long? = null): Boolean {
        if (session != null && session != sessionId) return false
        phase = PlaybackPhase.RECOVERING_VIDEO
        taskToken++
        return true
    }

    /** 实际新帧已重新输出：这是恢复成功的唯一依据。 */
    @Synchronized
    fun onRecoverySucceeded(session: Long? = null): Boolean {
        if (session != null && session != sessionId) return false
        phase = if (pipWindowVisible) PlaybackPhase.PIP_ACTIVE else PlaybackPhase.NORMAL_PLAYBACK
        taskToken++
        return true
    }

    /** 退出 PiP 的确认流程结束（窗口已经回到全屏，画面由看门狗继续保障）。 */
    @Synchronized
    fun onPipExitSettled(session: Long? = null): Boolean {
        if (session != null && session != sessionId) return false
        pipWindowVisible = false
        if (phase == PlaybackPhase.EXITING_PIP || phase == PlaybackPhase.ENTERING_PIP) {
            phase = PlaybackPhase.NORMAL_PLAYBACK
            taskToken++
            return true
        }
        return false
    }

    @Synchronized
    fun resetToNormal(session: Long? = null) {
        if (session != null && session != sessionId) return
        pipWindowVisible = false
        phase = PlaybackPhase.NORMAL_PLAYBACK
        taskToken++
    }

    /** 用户手动操作（暂停/恢复/拖动/切内核/切歌）：作废所有挂起的恢复任务。 */
    @Synchronized
    fun onUserOperation(): Long {
        taskToken++
        return taskToken
    }

    @Synchronized
    fun forcePhaseForTest(p: PlaybackPhase) {
        phase = p
        if (p == PlaybackPhase.PIP_ACTIVE) pipWindowVisible = true
    }

    @Synchronized
    fun surfaceGenForTest(gen: Long) {
        surfaceGen = gen
    }

    @Synchronized
    fun taskTokenForTest(token: Long) {
        taskToken = token
    }
}

/** 看门狗采样输入：综合播放状态、时钟、解码/渲染计数、Surface 与错误信号。 */
data class DetectionSample(
    val playing: Boolean,
    val buffering: Boolean,
    val ended: Boolean,
    val positionMs: Long,
    val decodedFrames: Long,
    val renderedFrames: Long,
    val surfaceValid: Boolean,
    val surfaceGen: Long,
    val decoderHealthy: Boolean = true,
    val codecError: Boolean = false,
    val consecutiveDroppedFrames: Int = 0,
    val inPipOrRecovering: Boolean = false,
    val nowMs: Long = 0L
)

/**
 * 黑屏检测器：不只看 displayedPictures/renderedFrames 的累计值，
 * 而是综合「是否播放、进度是否推进、解码帧、渲染帧、Surface 有效性/代次、解码器错误、连续丢帧」。
 * 正常暂停、播完、网络缓冲会明确分类并清零停滞计数，绝不误触发恢复。
 */
class BlackScreenDetector(
    private val stallLimit: Int = 2,
    private val renderStallLimit: Int = 2
) {
    private var lastDecoded = -1L
    private var lastRendered = -1L
    private var lastPosition = -1L
    private var lastSurfaceGen = -1L
    private var stallCount = 0
    private var renderStallCount = 0

    fun reset() {
        lastDecoded = -1L
        lastRendered = -1L
        lastPosition = -1L
        lastSurfaceGen = -1L
        stallCount = 0
        renderStallCount = 0
    }

    fun onSample(s: DetectionSample): BlackScreenCause {
        // 以下三类是正常播放状态，不是黑屏：清空所有停滞计数并刷新基线。
        if (s.ended) {
            reset()
            return BlackScreenCause.ENDED
        }
        if (!s.playing) {
            reset()
            return BlackScreenCause.USER_PAUSED
        }
        if (s.buffering) {
            reset()
            return BlackScreenCause.BUFFERING
        }
        if (!s.surfaceValid) {
            // Surface 失效由 Surface 监管流程负责等待/重绑，不计入解码卡死。
            baseline(s, keepStall = false)
            return BlackScreenCause.SURFACE_INVALID
        }
        if (s.surfaceGen != lastSurfaceGen) {
            // Surface 刚换过：给新 Surface 一个完整采样周期再判定。
            baseline(s, keepStall = false)
            lastSurfaceGen = s.surfaceGen
            return BlackScreenCause.NONE
        }
        if (!s.decoderHealthy || s.codecError) {
            baseline(s, keepStall = false)
            stallCount = stallLimit
            return BlackScreenCause.DECODER_STALL
        }

        val decodedProgress = lastDecoded >= 0 && s.decodedFrames > lastDecoded
        val renderedProgress = lastRendered >= 0 && s.renderedFrames > lastRendered
        val positionProgress = lastPosition >= 0 && s.positionMs > lastPosition + 50L

        // 还没有基线：先记录，不判黑屏。
        if (lastDecoded < 0 || lastRendered < 0) {
            baseline(s, keepStall = false)
            lastSurfaceGen = s.surfaceGen
            return BlackScreenCause.NONE
        }

        if (renderedProgress) {
            stallCount = 0
            renderStallCount = 0
            baseline(s, keepStall = true)
            return BlackScreenCause.NONE
        }

        // 解码帧在涨、实际渲染帧不涨 → 视频正常解码但输出画面丢失。
        if (decodedProgress) {
            renderStallCount++
            stallCount = 0
            baseline(s, keepStall = true)
            if (renderStallCount >= renderStallLimit ||
                s.consecutiveDroppedFrames >= renderStallLimit * 8
            ) return BlackScreenCause.OUTPUT_LOST
            return BlackScreenCause.NONE
        }

        // 解码帧与进度都停了（或进度还在走但解码帧不涨）→ 解码器卡死。
        if (positionProgress || !decodedProgress) {
            stallCount++
            baseline(s, keepStall = true)
            if (stallCount >= stallLimit) return BlackScreenCause.DECODER_STALL
        }
        return BlackScreenCause.NONE
    }

    fun currentStallCount(): Int = stallCount
    fun currentRenderStallCount(): Int = renderStallCount

    private fun baseline(s: DetectionSample, keepStall: Boolean) {
        lastDecoded = s.decodedFrames
        lastRendered = s.renderedFrames
        lastPosition = s.positionMs
        if (!keepStall) {
            stallCount = 0
            renderStallCount = 0
        }
    }
}

sealed class RecoveryDecision {
    data class Attempt(val level: RecoveryLevel, val attemptInLevel: Int) : RecoveryDecision()
    data class Wait(val reason: String, val retryAfterMs: Long) : RecoveryDecision()
    data class Exhausted(val reason: String) : RecoveryDecision()
}

/**
 * 五级恢复策略：限制频率、单级尝试次数、总尝试次数，但不会因为「历史次数到上限」
 * 就把播放器永久留在黑屏假装播放——耗尽后返回 [RecoveryDecision.Exhausted]，
 * 由引擎显示明确错误；用户重新播放/手动重试/画面恢复健康后预算清零。
 */
class RecoveryPolicy(
    private val cooldownMs: Long = 700L,
    private val maxAttemptsPerLevel: Int = 3,
    private val windowMs: Long = 60_000L,
    private val maxTotalAttemptsInWindow: Int = 15
) {
    private data class AttemptRecord(val level: RecoveryLevel, val atMs: Long)

    private val records = ArrayDeque<AttemptRecord>()
    private var lastAttemptAt = Long.MIN_VALUE
    private var currentLevel = RecoveryLevel.REBIND_SURFACE
    private var exhausted = false

    fun resetSession() {
        records.clear()
        lastAttemptAt = Long.MIN_VALUE
        currentLevel = RecoveryLevel.REBIND_SURFACE
        exhausted = false
    }

    /** 画面恢复健康：预算全部清零，下次仍从第一级开始。 */
    fun onHealthy() {
        records.clear()
        lastAttemptAt = Long.MIN_VALUE
        currentLevel = RecoveryLevel.REBIND_SURFACE
        exhausted = false
    }

    /** 用户主动重试/重新播放：给一轮新的预算。 */
    fun onUserRetry() {
        records.clear()
        currentLevel = RecoveryLevel.REBIND_SURFACE
        exhausted = false
    }

    fun currentLevel(): RecoveryLevel = currentLevel
    fun isExhausted(): Boolean = exhausted

    fun nextDecision(nowMs: Long, reason: String): RecoveryDecision {
        if (exhausted) return RecoveryDecision.Exhausted(reason)
        prune(nowMs)
        if (lastAttemptAt != Long.MIN_VALUE && nowMs - lastAttemptAt < cooldownMs) {
            return RecoveryDecision.Wait("cooldown", cooldownMs - (nowMs - lastAttemptAt))
        }
        val inWindow = records.count { nowMs - it.atMs <= windowMs }
        if (inWindow >= maxTotalAttemptsInWindow) {
            exhausted = true
            return RecoveryDecision.Exhausted(reason)
        }
        // 当前级在窗口内次数用尽 → 升级到下一级（不会永久停在某一级）。
        while (true) {
            val sameLevel = records.count {
                it.level == currentLevel && nowMs - it.atMs <= windowMs
            }
            if (sameLevel < maxAttemptsPerLevel) break
            val next = RecoveryLevel.from(currentLevel.level + 1)
            if (next == null) {
                exhausted = true
                return RecoveryDecision.Exhausted(reason)
            }
            currentLevel = next
        }
        val attemptInLevel = records.count {
            it.level == currentLevel && nowMs - it.atMs <= windowMs
        } + 1
        return RecoveryDecision.Attempt(currentLevel, attemptInLevel)
    }

    /** 记录一次已执行的恢复动作；level 是本次实际执行的级别。 */
    fun onAttempt(level: RecoveryLevel, nowMs: Long) {
        records.addLast(AttemptRecord(level, nowMs))
        lastAttemptAt = nowMs
        // 实际执行的是更高级别时，后续从该级别继续往上，不倒回低级。
        if (level.level > currentLevel.level) currentLevel = level
    }

    /** 某一级尝试后等不到新帧：若该级已用满次数，下一轮 nextDecision 会自动升级。 */
    fun onAttemptFailed(level: RecoveryLevel, nowMs: Long) {
        val used = records.count { it.level == level && nowMs - it.atMs <= windowMs }
        if (used >= maxAttemptsPerLevel) {
            val next = RecoveryLevel.from(level.level + 1)
            if (next != null) currentLevel = next
        }
    }

    fun recordCount(): Int = records.size

    private fun prune(nowMs: Long) {
        while (records.isNotEmpty() && nowMs - records.first().atMs > windowMs) {
            records.removeFirst()
        }
    }
}