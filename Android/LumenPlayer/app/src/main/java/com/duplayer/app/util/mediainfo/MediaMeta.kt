package com.duplayer.app.util.mediainfo
import com.duplayer.app.ui.I18n

/**
 * MediaInfo 解析出来的元数据（v3.8 新增）。
 *
 * 只保留展示需要的字段，全部可空 —— 文件缺轨、字段缺失、容器不标准时对应项就是 null，
 * UI 显示「—」，绝不因为某个字段没解析出来就抛异常。
 */
data class MediaMeta(
    // 容器 / 文件
    val container: String? = null,
    val containerProfile: String? = null,
    val fileSize: Long? = null,
    val durationMs: Long? = null,
    val overallBitRate: Long? = null,
    // 视频
    val videoCodec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val videoBitRate: Long? = null,
    val videoProfile: String? = null,
    // 音频
    val audioCodec: String? = null,
    val channels: Int? = null,
    val sampleRate: Int? = null,
    val audioBitRate: Long? = null,
    val audioProfile: String? = null,
    // 其它
    val hasVideo: Boolean = false,
    val hasAudio: Boolean = false,
    val trackCount: Int = 0,
    val libraryVersion: String? = null
) {
    val resolutionText: String
        get() = if (width != null && height != null && width > 0 && height > 0) "${width}×${height}" else "—"

    val frameRateText: String
        get() = frameRate?.takeIf { it > 0f }?.let {
            val s = if (it % 1f < 0.001f) String.format("%.0f", it) else String.format("%.3f", it)
            "$s fps"
        } ?: "—"

    val durationText: String
        get() = durationMs?.takeIf { it > 0 }?.let { ms ->
            val total = ms / 1000
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            if (h > 0) String.format("%d:%02d:%02d", h, m, s)
            else String.format("%02d:%02d", m, s)
        } ?: "—"

    val overallBitRateText: String get() = bitRateText(overallBitRate)
    val videoBitRateText: String get() = bitRateText(videoBitRate)
    val audioBitRateText: String get() = bitRateText(audioBitRate)

    val sampleRateText: String
        get() = sampleRate?.takeIf { it > 0 }?.let {
            if (it % 1000 == 0) "${it / 1000} kHz" else String.format("%.1f kHz", it / 1000f)
        } ?: "—"

    val channelsText: String
        get() = channels?.takeIf { it > 0 }?.let {
            when (it) {
                1 -> I18n.l("1（单声道）")
                2 -> I18n.l("2（立体声）")
                6 -> "6（5.1）"
                8 -> "8（7.1）"
                else -> "$it"
            }
        } ?: "—"

    val fileSizeText: String get() = fileSize?.takeIf { it > 0 }?.let { com.duplayer.app.data.formatSize(it) } ?: "—"

    private fun bitRateText(bps: Long?): String {
        if (bps == null || bps <= 0) return "—"
        return when {
            bps >= 1_000_000 -> String.format("%.2f Mb/s", bps / 1_000_000f)
            else -> String.format("%.0f kb/s", bps / 1000f)
        }
    }
}
