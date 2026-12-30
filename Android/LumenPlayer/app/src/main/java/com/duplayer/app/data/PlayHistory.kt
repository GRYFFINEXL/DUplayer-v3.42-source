package com.duplayer.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 播放历史（v3.8 新增）。
 *
 * 只做三件事：进入播放时登记一条、播放中定时刷新进度、看完标记完成。
 * 存储用独立 SharedPreferences + JSON 数组（不碰 SettingsStore 的键空间，
 * 也不动 datastore / 液态玻璃那份配置），最多保留 300 条，按最近播放排序。
 *
 * 与「清除全部播放记录」的关系：`SettingsStore.clearAllPositions()` 清的是**续播进度**，
 * 这里清的是**历史条目**；设置页那个按钮现在两件事一起做（见 SettingsScreen / NeoSettings / FluidSettings）。
 */
object PlayHistory {

    private const val PREF = "play_history_v1"
    private const val KEY_ITEMS = "entries"
    private const val MAX_ENTRIES = 300
    /** 距片尾不足 5s 视为看完 */
    private const val DONE_TAIL_MS = 5000L

    data class Entry(
        val id: Long,
        val type: String,
        val name: String,
        val uri: String,
        val path: String,
        val bucket: String,
        val duration: Long,
        val position: Long,
        val lastPlayed: Long,
        val size: Long,
        val ext: String
    ) {
        val key: String get() = "${id}_$type"
        val completed: Boolean get() = duration > 0 && position >= duration - DONE_TAIL_MS
        val progress: Float
            get() = if (duration <= 0) 0f else (position.toFloat() / duration).coerceIn(0f, 1f)

        /** 还原成可播放的条目：路径为空时引擎会自动走 content URI。 */
        fun toMediaItem(): MediaItem = MediaItem(
            id = id,
            uri = uri,
            name = name,
            type = if (type == "VIDEO") MediaType.VIDEO else MediaType.AUDIO,
            duration = duration,
            size = size,
            bucket = bucket,
            mime = "",
            dateAdded = lastPlayed,
            path = path
        )
    }

    private var prefs: SharedPreferences? = null
    private val map = LinkedHashMap<String, Entry>()
    private var loaded = false
    // v3.32：历史序列化/JSON 拼装放到单独单线程写队列，主线程播放期间只更新内存表，
    // 不再每 6 秒在主线程拼 300 条 JSON；单线程顺序也保证 clear/remove 不会被旧写覆盖。
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "play-history-io").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        if (prefs != null) return
        prefs = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        load()
    }

    @Synchronized
    private fun load() {
        if (loaded) return
        loaded = true
        val raw = prefs?.getString(KEY_ITEMS, null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val e = Entry(
                    id = o.optLong("id"),
                    type = o.optString("type", "VIDEO"),
                    name = o.optString("name", ""),
                    uri = o.optString("uri", ""),
                    path = o.optString("path", ""),
                    bucket = o.optString("bucket", ""),
                    duration = o.optLong("duration", 0L),
                    position = o.optLong("position", 0L),
                    lastPlayed = o.optLong("lastPlayed", 0L),
                    size = o.optLong("size", 0L),
                    ext = o.optString("ext", "")
                )
                if (e.name.isNotEmpty() || e.uri.isNotEmpty()) map[e.key] = e
            }
        } catch (t: Throwable) {
            android.util.Log.w("PlayHistory", "load failed", t)
        }
    }

    @Synchronized
    private fun persist() {
        val p = prefs ?: return
        // 在锁内做不可变快照，JSON 组装与磁盘写入都交给 writer，主线程只承担一次轻量列表拷贝
        val snapshot = map.values.sortedByDescending { it.lastPlayed }.take(MAX_ENTRIES).toList()
        writer.execute {
            try {
                val arr = JSONArray()
                snapshot.forEach { e ->
                    arr.put(JSONObject().apply {
                        put("id", e.id)
                        put("type", e.type)
                        put("name", e.name)
                        put("uri", e.uri)
                        put("path", e.path)
                        put("bucket", e.bucket)
                        put("duration", e.duration)
                        put("position", e.position)
                        put("lastPlayed", e.lastPlayed)
                        put("size", e.size)
                        put("ext", e.ext)
                    })
                }
                p.edit().putString(KEY_ITEMS, arr.toString()).apply()
            } catch (t: Throwable) {
                android.util.Log.w("PlayHistory", "persist failed", t)
            }
        }
    }

    /**
     * 登记 / 刷新一条历史。
     * @param duration 传 0 时保留原有长度（VLC 有时还没报出长度就被调用）。
     */
    @Synchronized
    fun record(item: MediaItem, position: Long, duration: Long) {
        load()
        val key = "${item.id}_${item.type.name}"
        val prev = map[key]
        val dur = when {
            duration > 0 -> duration
            prev != null && prev.duration > 0 -> prev.duration
            else -> item.duration
        }
        val pos = position.coerceAtLeast(0L).let { if (dur > 0) it.coerceAtMost(dur) else it }
        // 同一秒内的重复刷新不写盘，减少 IO
        if (prev != null && kotlin.math.abs(prev.position - pos) < 1000 &&
            kotlin.math.abs(prev.lastPlayed - System.currentTimeMillis()) < 1000
        ) return
        val e = Entry(
            id = item.id,
            type = item.type.name,
            name = item.name,
            uri = item.uri,
            path = item.path,
            bucket = item.bucket,
            duration = dur,
            position = pos,
            lastPlayed = System.currentTimeMillis(),
            size = item.size,
            ext = item.ext
        )
        map[key] = e
        if (map.size > MAX_ENTRIES) {
            val oldest = map.values.minByOrNull { it.lastPlayed } ?: return
            map.remove(oldest.key)
        }
        persist()
    }

    /** 看完 / 播到片尾：直接把进度顶到片尾，历史里显示「已看完」。 */
    @Synchronized
    fun markCompleted(item: MediaItem, duration: Long) {
        load()
        val key = "${item.id}_${item.type.name}"
        val prev = map[key]
        val dur = when {
            duration > 0 -> duration
            prev != null && prev.duration > 0 -> prev.duration
            else -> item.duration
        }
        record(item, if (dur > 0) dur else 0L, dur)
        // v3.32：旧写法 prev != null 就取 prev.duration；若旧记录 duration=0 而
        // item.duration 有值，会把「已看完」标成 0/0（进度条不显示完成）。
    }

    @Synchronized
    fun list(): List<Entry> {
        load()
        return map.values.sortedByDescending { it.lastPlayed }
    }

    @Synchronized
    fun count(): Int {
        load()
        return map.size
    }

    @Synchronized
    fun remove(key: String) {
        load()
        if (map.remove(key) != null) persist()
    }

    @Synchronized
    fun clear() {
        load()
        map.clear()
        val p = prefs ?: return
        // 也排进同一写队列：若直接同步 remove，会被前面尚未落盘的 persist 快照重新写回来
        writer.execute { runCatching { p.edit().remove(KEY_ITEMS).apply() } }
    }
}
