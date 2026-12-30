package com.duplayer.app.data

import android.content.Context
import android.net.Uri
import java.util.concurrent.ConcurrentHashMap

/**
 * 容器格式判定（v3.20）。
 *
 * iPhone 拍摄的 QuickTime `.mov` 与 MP4 是两套不同的封装语义：
 * - `ftyp` 主品牌是 `qt  `，`moov` 常在文件尾，样本表里的 `stco/co64` 是绝对文件偏移；
 * - Turbo 内核的「分片窗口虚拟数据源」会把文件头截断重拼，绝对偏移全部失效；
 * - `AssetFileDescriptor` 在部分 ROM 上 declaredLength = -1，libVLC 的 MP4 demux
 *   读不到尾部的 `moov`，表现就是「点了完全没反应 / 一直 opening」。
 *
 * 所以 QuickTime **永远不走分片窗口**（`FragmentedMp4.probe` 按 `qt  ` 品牌返回 null）。
 *
 * v3.28：Turbo 内核对 MOV 重新开放 —— 走的是普通 fd 数据源（MediaExtractor → MediaCodec），
 * 不涉及上述窗口；失败会回退 libVLC 的 avformat 链路（见 VlcEngine.wantTurbo / downgradeMov）。
 */
object MediaFormats {

    private val QT_EXT = setOf("mov", "qt")

    fun isQuickTime(item: MediaItem): Boolean {
        val ext = item.name.substringAfterLast('.', "").lowercase()
        if (ext in QT_EXT) return true
        // 部分 ROM 的 DISPLAY_NAME 不带扩展名，真实路径却带 .mov；补一次兜底，
        // 避免这类 MOV 被误判成普通 MP4 而错过专用兼容链路。
        val pathExt = item.path.substringAfterLast('.', "").lowercase()
        if (pathExt in QT_EXT) return true
        val mime = item.mime.lowercase()
        return mime == "video/quicktime" || mime == "video/x-quicktime" ||
            mime == "application/quicktime"
    }

    fun isQuickTimeName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in QT_EXT

    /**
     * v3.21：iPhone 视频经微信 / 网盘 / 数据线传到 Android 后常被改名成 .mp4 或丢掉
     * DISPLAY_NAME，mime 也被系统改写成 video/mp4，但文件头仍是 `ftyp qt  `。
     * 这类文件只靠名字 / mime 判定会漏掉 QuickTime 专用链路，被 Turbo 分片窗口
     * 改坏绝对样本偏移，表现就是「4K 和 1080P 全部黑屏、切任何解码都无效」。
     * 这里读前 12 字节补一次品牌探测，结果按 MediaStore id 缓存，整个进程只读一次。
     */
    private val brandCache = ConcurrentHashMap<String, Boolean>()

    // v3.32：MediaStore 的内置卷 / 外置卷 / SD 卡可以出现相同 id；旧缓存只按 id 存，
    // 会把另一块卷上的普通 MP4 误判成 QuickTime。key 同时带上 uri。
    private fun brandKey(item: MediaItem): String = "${item.id}|${item.uri}"

    fun isQuickTime(ctx: Context, item: MediaItem): Boolean {
        if (isQuickTime(item)) return true
        if (item.uri.startsWith("http", true)) return false
        val key = brandKey(item)
        brandCache[key]?.let { return it }
        val hit = runCatching {
            ctx.contentResolver.openInputStream(Uri.parse(item.uri))?.use { input ->
                val head = ByteArray(12)
                val n = input.read(head)
                isQuickTimeBrand(head, n)
            } ?: false
        }.getOrDefault(false)
        brandCache[key] = hit
        return hit
    }

    /** 重新扫描 / 媒体库刷新后清掉探测缓存，避免文件被替换后仍用旧结论。 */
    fun clearBrandCache() { brandCache.clear() }

    /** content:// 的 lastPathSegment 有时是数字 ID，扩展名兜底不可靠时看 URI 也认一次。 */
    fun isQuickTimeUri(uri: Uri): Boolean = runCatching {
        isQuickTimeName(uri.lastPathSegment ?: "")
    }.getOrDefault(false)

    /** 读 ftyp 主品牌：`qt  ` = QuickTime Movie（iPhone / 相机 / Final Cut 导出）。 */
    fun isQuickTimeBrand(bytes: ByteArray, length: Int): Boolean {
        if (length < 12) return false
        // 'f','t','y','p' 之后 4 字节是 major_brand
        return bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() &&
            bytes[8] == 'q'.code.toByte() && bytes[9] == 't'.code.toByte() &&
            bytes[10] == ' '.code.toByte() && bytes[11] == ' '.code.toByte()
    }
}
