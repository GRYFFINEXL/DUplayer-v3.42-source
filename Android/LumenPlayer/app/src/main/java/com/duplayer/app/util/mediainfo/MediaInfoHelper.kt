package com.duplayer.app.util.mediainfo

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * MediaInfo 读取封装（v3.8 新增，唯一对外入口）。
 *
 * 用官方封装 `io.github.marlboro-advance:mediainfo-android`（MediaInfoLib 的 JNI 封装）：
 * 拿 `contentResolver.openFileDescriptor(uri, "r")` → `detachFd()` → `MediaInfoUtil.getMediaInfoXml(fd, name)`
 * → 解析 XML。整个链路在 [Dispatchers.IO]，主线程/播放线程零阻塞。
 *
 * 失败策略：任何异常（文件损坏、非媒体、fd 打不开、native 库加载失败）都返回 null 并打日志，
 * 调用方显示「无法读取」即可，不影响播放。
 */
object MediaInfoHelper {

    private const val TAG = "MediaInfoHelper"

    /** 读取并解析；失败返回 null（绝不抛出）。 */
    suspend fun read(ctx: Context, item: com.duplayer.app.data.MediaItem): MediaMeta? =
        withContext(Dispatchers.IO) {
            val uri = runCatching { Uri.parse(item.uri) }.getOrNull() ?: return@withContext null
            var pfd: ParcelFileDescriptor? = null
            try {
                pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
                if (pfd == null) {
                    Log.w(TAG, "openFileDescriptor returned null for ${item.uri}")
                    return@withContext null
                }
                val method = getXmlMethod
                if (method == null) {
                    // 库不可用（缺 so / 被裁剪）：fd 还没交出去，正常关闭
                    runCatching { pfd.close() }
                    return@withContext null
                }
                // detachFd 之后 fd 的生命周期就归 MediaInfoLib 了：
                // 它在 Open 里读完后会自己 close（实测再 close 会触发
                // "fdsan: double-close" → SIGABRT）。这里绝对不能再 close。
                val fd = pfd.detachFd()
                val xml = runCatching { (method.invoke(null, fd, item.name) as? String).orEmpty() }
                    .onFailure { Log.w(TAG, "getMediaInfoXml invoke failed: ${it.message}") }
                    .getOrDefault("")
                if (xml.isBlank()) {
                    Log.w(TAG, "empty mediainfo xml for ${item.name}")
                    return@withContext null
                }
                parse(xml)
            } catch (t: Throwable) {
                Log.w(TAG, "read failed for ${item.name}: ${t.javaClass.simpleName} ${t.message}")
                null
            } finally {
                // pfd 已 detach 时 close 只会抛「already detached」，这里只兜没 detach 的分支
                runCatching { pfd?.close() }
            }
        }

    /**
     * 反射调用 `MediaInfoUtil.getMediaInfoXml(int fd, String name)`（@JvmStatic 静态方法）。
     * 找不到类/方法（例如该 ABI 没打进 so）时返回空串，调用方按「读取失败」处理。
     */
    /** 库版本（MediaInfoLib 24.06 这种），拿不到返回 null。 */
    val libraryVersion: String? by lazy {
        runCatching {
            val cls = Class.forName("net.mediaarea.mediainfo.lib.MediaInfoUtil")
            (cls.getMethod("getVersion").invoke(null) as? String)?.trim()?.ifEmpty { null }
        }.getOrNull()
    }

    private val getXmlMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            val cls = Class.forName("net.mediaarea.mediainfo.lib.MediaInfoUtil")
            cls.getMethod("getMediaInfoXml", Int::class.javaPrimitiveType, String::class.java)
        }.onFailure { Log.w(TAG, "MediaInfoUtil not available: ${it.message}") }.getOrNull()
    }

    /** 解析 MediaInfo 的 MIXML。字段缺失就是 null，不补默认值，不抛异常。 */
    fun parse(xml: String): MediaMeta? {
        val tracks = ArrayList<Map<String, String>>()
        try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))
            var current: HashMap<String, String>? = null
            var lastName: String? = null
            var trackDepth = -1
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name
                        val cur = current
                        if (name.equals("track", true)) {
                            val fresh = HashMap<String, String>()
                            current = fresh
                            parser.getAttributeValue(null, "type")?.let { fresh["_type"] = it }
                            trackDepth = parser.depth
                            lastName = null
                        } else if (cur != null && parser.depth == trackDepth + 1) {
                            // 轨道下的直接子节点（可能自闭合、可能有嵌套，文本统一在 TEXT 里取）
                            lastName = name
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val cur = current
                        val ln = lastName
                        // XmlPullParser 的 depth 在 START_TAG 时加 1，TEXT 不改变 depth，
                        // 所以子节点文本的 depth 与子节点 START_TAG 相同（trackDepth + 1）
                        if (cur != null && ln != null && parser.depth == trackDepth + 1) {
                            val text = parser.text?.trim().orEmpty()
                            if (text.isNotEmpty()) cur[ln] = text
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name
                        if (name.equals("track", true)) {
                            current?.let { tracks.add(it) }
                            current = null
                            lastName = null
                            trackDepth = -1
                        } else if (parser.depth == trackDepth + 1) {
                            lastName = null
                        }
                    }
                }
                event = parser.next()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "parse xml failed: ${t.message}")
            return null
        }
        if (tracks.isEmpty()) return null

        val general = tracks.firstOrNull { it["_type"].equals("General", true) }
        val video = tracks.firstOrNull { it["_type"].equals("Video", true) }
        val audio = tracks.firstOrNull { it["_type"].equals("Audio", true) }

        // 只取 <Mediainfo version="24.06"> 上的版本；不能抓 <?xml version="1.0"?> 那个
        val version = runCatching {
            val key = "<Mediainfo"
            val i = xml.indexOf(key, ignoreCase = true)
            if (i < 0) return@runCatching null
            val v = xml.indexOf("version=\"", i)
            if (v < 0) return@runCatching null
            val start = v + 9
            val end = xml.indexOf('"', start)
            if (end > start) xml.substring(start, end).trim() else null
        }.getOrNull()

        return MediaMeta(
            container = general?.get("Format") ?: general?.get("Format/String"),
            containerProfile = cleanProfile(general?.get("Format_Profile")),
            fileSize = num(general?.get("FileSize"))?.toLong(),
            durationMs = durationMs(general?.get("Duration") ?: video?.get("Duration")),
            overallBitRate = num(general?.get("OverallBitRate"))?.toLong(),
            videoCodec = video?.get("Format") ?: video?.get("CodecID"),
            width = num(video?.get("Width"))?.toInt(),
            height = num(video?.get("Height"))?.toInt(),
            frameRate = video?.get("FrameRate")?.let { num(it)?.toFloat() }
                ?: video?.get("FrameRate_Original")?.let { num(it)?.toFloat() },
            videoBitRate = num(video?.get("BitRate"))?.toLong()
                ?: num(video?.get("BitRate_Nominal"))?.toLong(),
            videoProfile = cleanProfile(video?.get("Format_Profile")),
            audioCodec = audio?.get("Format") ?: audio?.get("CodecID"),
            channels = num(audio?.get("Channels"))?.toInt(),
            sampleRate = num(audio?.get("SamplingRate"))?.toInt(),
            audioBitRate = num(audio?.get("BitRate"))?.toLong()
                ?: num(audio?.get("BitRate_Nominal"))?.toLong(),
            audioProfile = cleanProfile(audio?.get("Format_Profile")),
            hasVideo = video != null,
            hasAudio = audio != null,
            trackCount = tracks.size,
            libraryVersion = libraryVersion ?: version
        )
    }

    /** 去掉无意义的 profile 值（MediaInfo 对 VP9 会输出 "0"、对某些流输出空/Yes） */
    private fun cleanProfile(raw: String?): String? {
        val v = raw?.trim() ?: return null
        if (v.isEmpty() || v == "0" || v == "-" || v.equals("Yes", true)) return null
        return v
    }

    /** 只取前段数字（MediaInfo 文本型字段会带单位，如 "48.0 kHz" / "2 h 3 min"） */
    private fun num(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val sb = StringBuilder()
        var dot = false
        for (c in raw) {
            when {
                c.isDigit() -> sb.append(c)
                c == '.' && !dot -> { sb.append(c); dot = true }
                c == ',' && !dot -> { sb.append('.'); dot = true }
                sb.isNotEmpty() -> break
            }
        }
        return sb.toString().toDoubleOrNull()
    }

    /** Duration 一般是秒（"123.456"）；带 "h/min/s" 文本时退化为按单位估算 */
    private fun durationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val plain = raw.trim().toDoubleOrNull()
        if (plain != null) return (plain * 1000).toLong().coerceAtLeast(0)
        val h = Regex("(\\d+)\\s*h").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val m = Regex("(\\d+)\\s*min").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val s = Regex("([\\d.]+)\\s*s").find(raw)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val total = h * 3600 + m * 60 + s
        return if (total > 0) (total * 1000).toLong() else null
    }
}
