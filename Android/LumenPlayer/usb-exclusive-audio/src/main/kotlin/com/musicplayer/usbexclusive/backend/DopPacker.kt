package com.musicplayer.usbexclusive.backend

/**
 * 纯 Kotlin DoP v1.1 封包器（用于 API 34+ BIT_PERFECT / AAudio / AudioTrack 路径发送 DSD over PCM）。
 *
 * 规范（DoP v1.1）：
 * - 每声道每帧打包 16-bit DSD 数据（2 字节），共占用 24-bit 有效载荷放入 32-bit 小端容器高 3 字节：
 *   byte[0] = 0x00（低 8 位补零）
 *   byte[1] = DSD 后一个采样字节（低 8 位）
 *   byte[2] = DSD 前一个采样字节（中间 8 位，MSB 位于最先到达位）
 *   byte[3] = 交替标记字节 0x05 / 0xFA（最高 8 位）
 * - 也支持 24-bit 紧凑打包（AudioFormat.ENCODING_PCM_24BIT_PACKED，每样本 3 字节）：
 *   byte[0] = DSD 后一个采样字节
 *   byte[1] = DSD 前一个采样字节
 *   byte[2] = 0x05 / 0xFA
 *
 * 重要安全提示：DoP 仅在数字通路零损 bit-perfect 时安全！若经过软件音量/SRC，标记会被破坏并产生全幅值白噪。
 */
class DopPacker(
    private val channels: Int,
    private val lsbFirst: Boolean
) {
    private var markerToggle = 0

    fun reset() {
        markerToggle = 0
    }

    /**
     * 将交错 1-bit DSD 字节 [L0, R0, L1, R1, ...] 打包为 32-bit 小端 DoP 帧（byte[0]=0, byte[3]=marker）。
     * 输入长度必须是 `channels * 2` 的整数倍。
     */
    fun packToPcm32(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        dst: ByteArray,
        dstOffset: Int = 0
    ): Int {
        val groupBytes = channels * 2
        val groups = srcLength / groupBytes
        var s = srcOffset
        var d = dstOffset
        for (g in 0 until groups) {
            val marker: Byte = if ((markerToggle and 1) == 0) 0x05 else 0xFA.toByte()
            markerToggle = markerToggle xor 1
            for (ch in 0 until channels) {
                var b0 = src[s + ch]
                var b1 = src[s + channels + ch]
                if (lsbFirst) {
                    b0 = BIT_REVERSE_LUT[b0.toInt() and 0xFF]
                    b1 = BIT_REVERSE_LUT[b1.toInt() and 0xFF]
                }
                dst[d++] = 0x00
                dst[d++] = b1
                dst[d++] = b0
                dst[d++] = marker
            }
            s += groupBytes
        }
        return d - dstOffset
    }

    /**
     * 将交错 1-bit DSD 字节打包为 24-bit 紧凑 DoP 帧（每样本 3 字节，小端序）。
     */
    fun packToPcm24Packed(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        dst: ByteArray,
        dstOffset: Int = 0
    ): Int {
        val groupBytes = channels * 2
        val groups = srcLength / groupBytes
        var s = srcOffset
        var d = dstOffset
        for (g in 0 until groups) {
            val marker: Byte = if ((markerToggle and 1) == 0) 0x05 else 0xFA.toByte()
            markerToggle = markerToggle xor 1
            for (ch in 0 until channels) {
                var b0 = src[s + ch]
                var b1 = src[s + channels + ch]
                if (lsbFirst) {
                    b0 = BIT_REVERSE_LUT[b0.toInt() and 0xFF]
                    b1 = BIT_REVERSE_LUT[b1.toInt() and 0xFF]
                }
                dst[d++] = b1
                dst[d++] = b0
                dst[d++] = marker
            }
            s += groupBytes
        }
        return d - dstOffset
    }

    companion object {
        private val BIT_REVERSE_LUT = ByteArray(256) { i ->
            var v = i
            var r = 0
            for (bit in 0 until 8) {
                r = (r shl 1) or (v and 1)
                v = v shr 1
            }
            r.toByte()
        }

        fun reverseByte(b: Byte): Byte = BIT_REVERSE_LUT[b.toInt() and 0xFF]
    }
}
