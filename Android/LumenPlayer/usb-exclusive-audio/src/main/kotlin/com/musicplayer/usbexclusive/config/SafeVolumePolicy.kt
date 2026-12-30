package com.musicplayer.usbexclusive.config

/**
 * USB 独占的「安全音量」策略（纯 Kotlin，便于 JVM 回归测试）。
 *
 * 解决两类真实痛点：
 * 1. 开启独占瞬间音量被自动推到最大（戴耳机时可能爆音伤耳）；
 * 2. 真·全局独占夺取 USB 接口后总线上没有音频载荷，耳机直接没声音。
 *
 * 策略：首样本前落在一个很低但可听的阈值，随后在数秒内缓慢渐入到目标音量；
 * 自动目标有安全上限，用户想更响只能自己一步一步慢慢调。
 */
object SafeVolumePolicy {
    /** 起播瞬间的安全阈值（0..1，软件增益/硬件映射的起点，听得到但绝不刺耳）。 */
    const val STARTUP_FRACTION = 0.08f

    /** 首次使用 / 未保存过用户音量时的默认目标阈值。 */
    const val DEFAULT_FRACTION = 0.25f

    /** 开流自动应用的音量上限；用户手动调节可超过此值，但必须自己逐步调。 */
    const val AUTO_TARGET_CAP_FRACTION = 0.60f

    /** 渐入时长与步进：2.5 秒内分 25 步缓慢抬升，避免突然超强音量。 */
    const val RAMP_DURATION_MS = 2500L
    const val RAMP_STEP_MS = 100L

    /** 硬件 dB 映射区间：把 0..1 映射到 [FLOOR_DB, CEILING_DB] 并再受 DAC 自身范围钳制。 */
    const val FLOOR_DB = -42f
    const val CEILING_DB = -12f

    /** 交还设备给内核驱动时的硬件音量上限（防止关闭独占后系统音量突然回到 0dB 满幅）。 */
    const val HAND_BACK_CAP_DB = -24f

    /** 总线看守：起播后超过该时间仍没有任何真实音频载荷上总线，判定「耳机无声」并自动降级。 */
    const val SILENT_FALLBACK_TIMEOUT_MS = 1600L
    const val WATCHDOG_POLL_MS = 200L

    /** 自动应用（开流/切歌/重连）时的目标音量：绝不自动冲到最大。 */
    fun autoTargetFraction(saved: Float): Float =
        saved.coerceIn(STARTUP_FRACTION, AUTO_TARGET_CAP_FRACTION)

    /** 渐入进度（0..1）。 */
    fun rampProgress(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / RAMP_DURATION_MS.toFloat()).coerceIn(0f, 1f)

    /** 渐入中某一时刻的音量：从 STARTUP 线性缓慢升到 target。 */
    fun rampFraction(elapsedMs: Long, target: Float): Float {
        val t = autoTargetFraction(target).coerceAtLeast(STARTUP_FRACTION)
        val p = rampProgress(elapsedMs)
        return STARTUP_FRACTION + (t - STARTUP_FRACTION) * p
    }

    /** 把 0..1 的用户音量映射到安全的硬件 dB，并受 DAC 实际 min/max 钳制。 */
    fun dbForFraction(fraction: Float, minDb: Float, maxDb: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        val wanted = FLOOR_DB + (CEILING_DB - FLOOR_DB) * f
        return wanted.coerceIn(minOf(minDb, maxDb), maxOf(minDb, maxDb))
    }

    /** 软件回退音量用感知曲线（幅度近似 -20dB 起步），避免线性映射起步就几乎听不见。 */
    fun gainForFraction(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        // f^1.5：0.08→0.023、0.25→0.125、0.6→0.46、1.0→1.0
        return (f * kotlin.math.sqrt(f)).coerceIn(0f, 1f)
    }

    /**
     * 真·全局独占「夺取了接口却不出声」的判定。
     * 只有超时后仍无任何真实载荷、或流已不在运行、或传输错误且无载荷，才触发降级。
     */
    fun shouldFallbackFromSilentDirect(
        elapsedMs: Long,
        streamRunning: Boolean,
        payloadBytes: Long,
        transferErrors: Long
    ): Boolean {
        if (payloadBytes > 0) return false
        if (!streamRunning) return true
        if (transferErrors > 0) return true
        return elapsedMs >= SILENT_FALLBACK_TIMEOUT_MS
    }
}
