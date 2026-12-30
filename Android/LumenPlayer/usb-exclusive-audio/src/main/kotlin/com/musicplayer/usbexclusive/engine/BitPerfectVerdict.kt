package com.musicplayer.usbexclusive.engine

/**
 * 位完美实时判决（按 USBDAC 的 BitPerfectState / BitPerfectBlocker / payload_audit_latch 模型移植）。
 *
 * USBDAC 的红线：**Bit-perfect, or the reason**。只有全部自身检查通过的 `Verified` 才算位完美；
 * 其余状态必须给出主因，且「丢帧/载荷丢失」是锁存标志，整条流不再恢复为 Verified。
 * 本类为纯 Kotlin，便于 JVM 回归测试；native 层只负责提供总线侧审计计数。
 */
enum class BitPerfectBlocker(val wireName: String, val description: String) {
    NO_STREAM("no_stream", "流未启动或已关闭"),
    LOST_FRAMES("lost_frames", "送往 DAC 的音频在 USB 总线上丢失/欠载；该标志整条流不再清除"),
    FORMAT_CHANGED("format_changed", "DAC 实际运行的采样率或格式与请求不一致"),
    CLOCK_UNVERIFIED("clock_unverified", "DAC 未确认其采样时钟（SET_CUR/GET_CUR 回读校验未通过）"),
    SOFTWARE_GAIN("software_gain", "流内施加了非 1.0 的软件增益/重采样，样本已改变"),
    UNSYNCHRONIZED_ASYNC("unsynchronized_async", "异步端点无反馈端点，只能按标称速率推送（未跟随 DAC 时钟）"),
    FEEDBACK_UNLOCKED("feedback_unlocked", "反馈源尚未建立或已停止提供有效实时节拍"),
    PAYLOAD_UNVERIFIED("payload_unverified", "线上载荷审计尚未看到真实音频，或已丢失"),
    UNKNOWN("unknown", "该流未被验证为位完美");

    companion object {
        fun fromWireName(name: String?): BitPerfectBlocker? =
            if (name == null) null else entries.firstOrNull { it.wireName == name } ?: UNKNOWN
    }
}

/** native 总线审计 + Kotlin 侧格式/增益标志合并后的完整审计快照。 */
data class VerdictAudit(
    val streamRunning: Boolean,
    val clockVerified: Boolean,
    val payloadAudited: Boolean,
    val lostFramesLatched: Boolean,
    val feedbackLocked: Boolean,
    val feedbackEndpointPresent: Boolean,
    val asyncNeedsFeedback: Boolean,
    val formatMatched: Boolean,
    val softwareGainApplied: Boolean,
    val lostFrameCount: Long = 0L,
    val underrunCount: Long = 0L,
    val transferErrors: Long = 0L,
    val payloadBytes: Long = 0L,
    val startupVolumeApplied: Boolean = false,
    val originalVolumeDbX256: Int = 0,
    val currentVolumeDbX256: Int = 0
)

data class BitPerfectVerdict(
    val verified: Boolean,
    val blocker: BitPerfectBlocker?,
    val reason: String,
    val audit: VerdictAudit
) {
    /** 用于设置面板的一行计数摘要（欠载/丢帧/传输错误/总线载荷）。 */
    val counters: String
        get() = "欠载=${audit.underrunCount} 丢帧=${audit.lostFrameCount} 传输错误=${audit.transferErrors} 载荷=${audit.payloadBytes}B" +
            (if (audit.startupVolumeApplied) " | 安全启动音量已应用" else "")

    companion object {
        /**
         * 阻塞原因优先级与 USBDAC 的 BitPerfectBlocker 顺序一致：最严重者排最前。
         */
        fun resolve(audit: VerdictAudit): BitPerfectVerdict {
            val blocker = when {
                !audit.streamRunning -> BitPerfectBlocker.NO_STREAM
                audit.lostFramesLatched -> BitPerfectBlocker.LOST_FRAMES
                !audit.formatMatched -> BitPerfectBlocker.FORMAT_CHANGED
                !audit.clockVerified -> BitPerfectBlocker.CLOCK_UNVERIFIED
                audit.softwareGainApplied -> BitPerfectBlocker.SOFTWARE_GAIN
                audit.asyncNeedsFeedback && !audit.feedbackEndpointPresent -> BitPerfectBlocker.UNSYNCHRONIZED_ASYNC
                audit.feedbackEndpointPresent && !audit.feedbackLocked -> BitPerfectBlocker.FEEDBACK_UNLOCKED
                !audit.payloadAudited -> BitPerfectBlocker.PAYLOAD_UNVERIFIED
                else -> null
            }
            return BitPerfectVerdict(
                verified = blocker == null,
                blocker = blocker,
                reason = blocker?.description ?: "DAC 时钟已校验、格式一致、无丢帧、载荷审计通过：位完美已验证",
                audit = audit
            )
        }

        /**
         * 解析 native 审计数组（见 jni_bridge.cpp nativeUsbDirectGetVerdict）。
         * [0]=streamRunning [1]=clockVerified [2]=payloadAudited [3]=lostFramesLatched
         * [4]=feedbackLocked [5]=feedbackEndpointPresent [6]=asyncNeedsFeedback
         * [7]=lostFrameCount [8]=underrunCount [9]=transferErrors [10]=payloadBytes
         * [11]=startupVolumeApplied [12]=originalVolumeDbX256 [13]=currentVolumeDbX256
         */
        fun fromNative(
            raw: IntArray,
            formatMatched: Boolean,
            softwareGainApplied: Boolean
        ): BitPerfectVerdict {
            fun flag(i: Int) = raw.getOrElse(i) { 0 } != 0
            fun count(i: Int) = raw.getOrElse(i) { 0 }.toLong() and 0xFFFFFFFFL
            val audit = VerdictAudit(
                streamRunning = flag(0),
                clockVerified = flag(1),
                payloadAudited = flag(2),
                lostFramesLatched = flag(3),
                feedbackLocked = flag(4),
                feedbackEndpointPresent = flag(5),
                asyncNeedsFeedback = flag(6),
                formatMatched = formatMatched,
                softwareGainApplied = softwareGainApplied,
                lostFrameCount = count(7),
                underrunCount = count(8),
                transferErrors = count(9),
                payloadBytes = count(10),
                startupVolumeApplied = flag(11),
                originalVolumeDbX256 = raw.getOrElse(12) { 0 },
                currentVolumeDbX256 = raw.getOrElse(13) { 0 }
            )
            return resolve(audit)
        }
    }
}
