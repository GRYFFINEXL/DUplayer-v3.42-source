package com.duplayer.app.data
import com.duplayer.app.ui.I18n

data class MediaItem(
    val id: Long,
    val uri: String,
    val name: String,
    val type: MediaType,
    val duration: Long,
    val size: Long,
    val bucket: String,
    val mime: String,
    val dateAdded: Long,
    val width: Int = 0,
    val height: Int = 0,
    val path: String = "",
    val artist: String = "",
    val album: String = "",
    val subtitle: String = ""
) {
    val isVideo: Boolean get() = type == MediaType.VIDEO
    val durationText: String get() = formatDuration(duration)
    val sizeText: String get() = formatSize(size)
    val quality: String get() = when {
        height >= 4320 -> "8K"
        height >= 2160 -> "4K"
        height >= 1440 -> "2K"
        height >= 1080 -> "1080P"
        height >= 720 -> "720P"
        height > 0 -> "${height}P"
        else -> ""
    }
    val ext: String get() = name.substringAfterLast('.', "").uppercase()
}

enum class MediaType { VIDEO, AUDIO }

/** 封面长按菜单里针对单个文件设置的播放参数 */
data class PlayOptions(
    val startMs: Long? = null,
    val forceSoft: Boolean = false,
    val speed: Float? = null,
    val aspect: String? = null
)

data class Bucket(val name: String, val count: Int, val coverUri: String?)

/** 字幕轨道 / 音轨描述 */
data class TrackInfo(val id: Int, val name: String)

/** 画面比例模式 */
enum class AspectMode(val label: String, val scaleType: String, val dar: String? = null) {
    BEST_FIT("适应", "SURFACE_BEST_FIT"),
    FILL("填充", "SURFACE_FILL", "frame"),
    FIT_SCREEN("铺满", "SURFACE_FIT_SCREEN"),
    R_16_9("16:9", "SURFACE_16_9", "16:9"),
    R_4_3("4:3", "SURFACE_4_3", "4:3"),
    R_16_10("16:10", "SURFACE_16_10", "16:10"),
    R_235_1("2.35:1", "SURFACE_235_1", "235:100"),
    R_221_1("2.21:1", "SURFACE_221_1", "221:100"),
    ORIGINAL("原始", "SURFACE_ORIGINAL");

    companion object {
        fun from(key: String) = entries.firstOrNull { it.name == key } ?: BEST_FIT
    }
}

/** 排序方式 */
enum class SortMode(val label: String) {
    DATE("最近添加"), NAME("名称"), SIZE("大小"), DURATION("时长");
    companion object { fun from(i: Int) = entries.getOrElse(i) { DATE } }
}

fun formatDuration(ms: Long): String {
    if (ms <= 0) return "--:--"
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0) return "—"
    val units = arrayOf("B", "KB", "MB", "GB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "${v.toLong()} ${units[i]}" else "%.1f %s".format(v, units[i])
}

/** v3.24：比例 / 排序枚举的标签本地化（枚举构造参数不动，UI 侧读这个属性） */
val AspectMode.localizedLabel: String get() = com.duplayer.app.ui.I18n.l(label)
val SortMode.localizedLabel: String get() = com.duplayer.app.ui.I18n.l(label)
