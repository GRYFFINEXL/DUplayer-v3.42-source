package com.duplayer.app.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 媒体库扫描结果缓存（v3.17）。
 *
 * 目的：完整访问权限打开后，全盘遍历在部分机器上要十几秒。启动时先用上次的结果把
 * 封面和列表铺出来，再在后台增量刷新，用户不用盯着空白页等。
 *
 * 只缓存展示需要的字段，不缓存 Bitmap（封面仍走 MediaRepository 的 LruCache）。
 * 版本号 + 过滤条件指纹不一致时直接作废，避免设置改动后显示过期结果。
 */
object ScanCache {

    private const val TAG = "LUMEN_SCAN"
    private const val FILE_NAME = "media_scan_cache.json"
    private const val VERSION = 2

    data class Snapshot(
        val items: List<MediaItem>,
        val fingerprint: String,
        val savedAt: Long
    )

    /** 过滤条件指纹：这些开关变了，缓存里的条目就不代表当前设置，必须重扫。 */
    fun fingerprint(settings: PlayerSettings): String = listOf(
        settings.includeZeroDuration,
        settings.scanHiddenFolders,
        settings.scanExtraFormats,
        settings.hideSystemSounds
    ).joinToString("|")

    fun load(context: Context, settings: PlayerSettings): List<MediaItem> {
        if (!File(context.filesDir, FILE_NAME).exists()) return emptyList()
        return try {
            val root = JSONObject(File(context.filesDir, FILE_NAME).readText())
            if (root.optInt("version", 0) != VERSION) return emptyList()
            if (root.optString("fingerprint") != fingerprint(settings)) return emptyList()
            parse(root)
        } catch (e: Exception) {
            Log.w(TAG, "cache load failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * v3.24：紧急兜底读取 —— 不校验过滤指纹，只校验版本。
     *
     * 用户改动了扫描相关设置（含 0 时长 / 隐藏目录 / 补充格式…）后 fingerprint 会变，
     * [load] 会作废缓存返回空；若此刻恰逢 MediaStore 快扫瞬时返回空，界面就整屏空白。
     * 这里专门用于「内存库已被抹空」时先把上一轮结果铺回来，随后 [scan] 会用新设置重扫覆盖，
     * 不会显示过期的最终数据，只避免中间那一帧/那一段空白。
     */
    fun loadAny(context: Context): List<MediaItem> {
        val f = File(context.filesDir, FILE_NAME)
        if (!f.exists()) return emptyList()
        return try {
            val root = JSONObject(f.readText())
            if (root.optInt("version", 0) != VERSION) return emptyList()
            parse(root)
        } catch (e: Exception) {
            Log.w(TAG, "cache loadAny failed: ${e.message}")
            emptyList()
        }
    }

    private fun parse(root: JSONObject): List<MediaItem> {
        return try {
            val arr = root.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<MediaItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val uri = o.optString("uri")
                if (uri.isEmpty()) continue
                out.add(
                    MediaItem(
                        id = o.optLong("id"),
                        uri = uri,
                        name = o.optString("name"),
                        type = if (o.optInt("type") == 1) MediaType.AUDIO else MediaType.VIDEO,
                        duration = o.optLong("duration"),
                        size = o.optLong("size"),
                        bucket = o.optString("bucket"),
                        mime = o.optString("mime"),
                        dateAdded = o.optLong("dateAdded"),
                        width = o.optInt("width"),
                        height = o.optInt("height"),
                        path = o.optString("path"),
                        artist = o.optString("artist"),
                        album = o.optString("album"),
                        subtitle = o.optString("subtitle")
                    )
                )
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "cache load failed: ${e.message}")
            emptyList()
        }
    }

    fun save(context: Context, settings: PlayerSettings, items: List<MediaItem>) {
        if (items.isEmpty()) return
        try {
            val arr = JSONArray()
            for (it in items) {
                arr.put(
                    JSONObject().apply {
                        put("id", it.id)
                        put("uri", it.uri)
                        put("name", it.name)
                        put("type", if (it.isVideo) 0 else 1)
                        put("duration", it.duration)
                        put("size", it.size)
                        put("bucket", it.bucket)
                        put("mime", it.mime)
                        put("dateAdded", it.dateAdded)
                        put("width", it.width)
                        put("height", it.height)
                        put("path", it.path)
                        put("artist", it.artist)
                        put("album", it.album)
                        put("subtitle", it.subtitle)
                    }
                )
            }
            val root = JSONObject().apply {
                put("version", VERSION)
                put("fingerprint", fingerprint(settings))
                put("savedAt", System.currentTimeMillis())
                put("items", arr)
            }
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(root.toString())
            val dst = File(context.filesDir, FILE_NAME)
            if (!tmp.renameTo(dst)) {
                dst.writeText(root.toString())
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "cache save failed: ${e.message}")
        }
    }
}
