package com.musicplayer.usbexclusive.backend

import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.OutputSessionReport
import com.musicplayer.usbexclusive.model.RouteTier
import java.io.Closeable

/**
 * 所有输出后端的统一契约（USB Direct / API 34 BIT_PERFECT / AAudio Exclusive / AudioTrack Hi-Res）。
 */
interface ExclusiveAudioBackend : Closeable {
    val tier: RouteTier

    /** 当前实际会话报告（打开后有效）。 */
    val currentReport: OutputSessionReport?

    /** 当设备热拔出、被系统/其他 App 抢占时异步触发。 */
    var onDisconnected: ((reason: String) -> Unit)?

    /**
     * 按文件原生规格打开输出流并执行 probe-request-verify。
     * @throws com.musicplayer.usbexclusive.model.ExclusiveAudioException 明确错误原因，禁止静默冒充成功。
     */
    fun open(spec: AudioSpec): OutputSessionReport

    /** 启动音频输出。 */
    fun start()

    /**
     * 写入原始字节流（PCM 或 DoP/Native DSD 打包后数据）。
     * 在 bit-perfect 模式下严禁在此方法内执行任何软件增益/EQ/SRC/淡入淡出。
     * @return 实际写入字节数；负值表示错误或已断开。
     */
    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size): Int

    /** 暂停播放（保留流尽量减少切歌爆音，或按后端要求释放）。 */
    fun pause()

    /** 清空缓冲并静音尾帧，防切歌/停止爆音。 */
    fun flush()

    /**
     * 设置 DAC 硬件音量（单位 dB）。
     * 返回 true 表示已通过硬件 Feature Unit 生效（数字通路仍 bit-perfect）；
     * 返回 false 表示该后端/DAC 无硬件音量能力。
     */
    fun setHardwareVolumeDb(db: Float): Boolean = false

    /** 静音/取消静音（硬件优先）。 */
    fun setHardwareMute(muted: Boolean): Boolean = false

    /**
     * USBDAC 风格实时位完美审计数组（见 BitPerfectVerdict.fromNative 契约）。
     * 仅 USB Direct 后端能提供自身总线侧验证；其余后端返回 null（如实标注「不可验证」）。
     */
    fun verdictAudit(): IntArray? = null

    /** 把实时判决结果写回当前会话报告，供 UI/日志如实展示。 */
    fun applyVerdict(
        verified: Boolean,
        blocker: String?,
        detail: String?,
        counters: String?
    ) {
        // 默认无自身审计，不伪造位完美
    }

    /**
     * 完整释放输出流、清空独占偏好、归还 USB 设备给系统。
     * 必须保证幂等、可重复调用、不崩溃。
     */
    override fun close()
}
