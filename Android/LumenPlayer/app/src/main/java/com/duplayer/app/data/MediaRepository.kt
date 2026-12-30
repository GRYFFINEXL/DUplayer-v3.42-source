package com.duplayer.app.data

import com.duplayer.app.ui.I18n
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.util.Size
import com.duplayer.app.util.StorageAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.zip.CRC32

/**
 * 全机媒体扫描。
 * 三路查询：Video.Media + Audio.Media + Files 兜底（按扩展名补齐系统未识别的容器）。
 * 不再用 DURATION>0 / IS_MUSIC 过滤 —— 那是 MKV/AVI/TS 扫描不出来的根因。
 */
object MediaRepository {

    private val VIDEO_EXT = setOf(
        "mp4", "m4v", "mkv", "avi", "mov", "wmv", "flv", "webm", "ts", "m2ts", "mts",
        "3gp", "3g2", "mpg", "mpeg", "vob", "rm", "rmvb", "asf", "divx", "ogv", "ogm",
        "f4v", "m4p", "qt", "hevc", "h265", "av1", "m3u8", "mpd", "strm", "iso", "dat",
        // v3.32：补齐 VLC 支持但旧白名单遗漏的封装/码流后缀
        "m2v", "m2p", "m2t", "3gpp", "3gp2", "m1v", "m4s", "ivf", "y4m", "mxf",
        "wtv", "dvr-ms", "mj2", "vro", "h264", "264", "265", "xvid"
    )
    private val AUDIO_EXT = setOf(
        "mp3", "m4a", "aac", "flac", "wav", "ogg", "oga", "opus", "wma", "ape", "alac",
        "aiff", "aif", "amr", "mid", "midi", "dsf", "dff", "mp2", "ac3", "dts", "mka", "caf",
        // v3.32：常见无损 / 广播 / 流媒体音频扩展名
        "m4b", "m4r", "mp4a", "3ga", "spx", "ra", "ram", "wv", "tak", "tta", "mpc",
        "mpp", "ofr", "ofs", "mlp", "thd", "eac3", "ec3", "adts", "weba", "dtshd",
        "dtsma", "awb", "aifc", "voc", "au", "snd", "ac4"
    )
    private val SUB_EXT = setOf("srt", "ass", "ssa", "vtt", "sub", "sbv", "txt")

    fun isVideoName(name: String) = VIDEO_EXT.contains(name.substringAfterLast('.', "").lowercase())
    fun isAudioName(name: String) = AUDIO_EXT.contains(name.substringAfterLast('.', "").lowercase())

    /** 扩展名优先，缺失/歧义时用 MediaStore MIME 兜底（例如音频表外的 audio/mp4、无后缀视频）。 */
    private fun mediaTypeFor(name: String, mime: String?): MediaType? {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val m = mime.orEmpty().lowercase(Locale.ROOT)
        if (ext == "mp4" && m.startsWith("audio/")) return MediaType.AUDIO
        if (isVideoName(name)) return MediaType.VIDEO
        if (isAudioName(name)) return MediaType.AUDIO
        if (m.startsWith("video/")) return MediaType.VIDEO
        if (m.startsWith("audio/")) return MediaType.AUDIO
        return null
    }

    /** 系统内置铃声/通知音/UI 音效，默认不混进媒体库（可在设置里关闭过滤） */
    private fun isSystemSound(path: String, bucket: String): Boolean {
        val p = path.lowercase()
        val b = bucket.lowercase()
        return p.contains("/system/") || p.contains("/product/") || p.contains("/vendor/") ||
            p.contains("/ringtones/") || p.contains("/notifications/") ||
            p.contains("/alarms/") || p.contains("/audio/ui/") ||
            b == "ringtones" || b == "notifications" || b == "alarms"
    }

    /** 一次扫描的分块结果：items + 字幕索引 + 是否在时间预算内跑完 */
    data class ScanChunk(
        val items: List<MediaItem>,
        val subs: HashMap<String, String>,
        val completed: Boolean = true
    )

    /**
     * 快扫：只查 MediaStore（Video/Audio/Files 三路）。通常 < 1s，用来先把列表铺出来。
     */
    suspend fun scanMediaStore(context: Context, settings: PlayerSettings): ScanChunk =
        withContext(Dispatchers.IO) {
            val result = ArrayList<MediaItem>()
            result.addAll(scan(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaType.VIDEO, settings))
            try {
                result.addAll(scan(context, MediaStore.Video.Media.INTERNAL_CONTENT_URI,
                    MediaType.VIDEO, settings))
            } catch (_: Exception) {}
            result.addAll(scan(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                MediaType.AUDIO, settings))
            try {
                result.addAll(scan(context, MediaStore.Audio.Media.INTERNAL_CONTENT_URI,
                    MediaType.AUDIO, settings))
            } catch (_: Exception) {}

            val subs = HashMap<String, String>()
            if (settings.scanExtraFormats) {
                try {
                    val extra = scanFiles(context, subs, settings)
                    val known = result.map { it.name.lowercase() }.toHashSet()
                    result.addAll(extra.filter { !known.contains(it.name.lowercase()) })
                } catch (e: Exception) {
                    android.util.Log.w("LUMEN_SCAN", "files scan failed: ${e.message}")
                }
            } else {
                try { collectSubtitles(context, subs) } catch (_: Exception) {}
            }
            ScanChunk(result, subs)
        }

    /**
     * 完整访问模式的全盘扫描（v3.17）：
     * - 4 线程并行遍历，按目录队列推进；
     * - [onProgress] 用「已处理 / (已处理 + 待处理)」报真实进度，UI 可以直接画进度条；
     * - [budgetMs] > 0 时为硬预算，超时就带着已扫到的结果返回，绝不把启动卡在扫描上。
     */
    suspend fun scanFullStorage(
        context: Context,
        settings: PlayerSettings,
        subs: HashMap<String, String>,
        onProgress: ((Float) -> Unit)? = null,
        budgetMs: Long = 0L
    ): ScanChunk = withContext(Dispatchers.IO) {
        if (!StorageAccess.hasAllFilesAccess()) return@withContext ScanChunk(emptyList(), subs)

        val roots = LinkedHashSet<File>()
        fun addRoot(f: File?) {
            if (f != null && f.isDirectory && f.canRead()) roots.add(f)
        }
        runCatching { addRoot(Environment.getExternalStorageDirectory()) }
        runCatching {
            val sm = context.getSystemService(StorageManager::class.java)
            sm?.storageVolumes?.forEach { addRoot(it.directory) }
        }
        runCatching {
            context.getExternalFilesDirs(null).filterNotNull().forEach { appDir ->
                val marker = "${File.separator}Android${File.separator}"
                val p = appDir.absolutePath
                val idx = p.indexOf(marker)
                if (idx > 0) addRoot(File(p.substring(0, idx)))
            }
        }
        if (roots.isEmpty()) return@withContext ScanChunk(emptyList(), subs)

        val out = java.util.Collections.synchronizedList(ArrayList<MediaItem>())
        val dirSeen = java.util.Collections.synchronizedSet(HashSet<String>())
        val fileSeen = java.util.Collections.synchronizedSet(HashSet<String>())
        val subsOut = java.util.Collections.synchronizedMap(subs)
        val queue = java.util.concurrent.ConcurrentLinkedQueue<File>()
        val pending = java.util.concurrent.atomic.AtomicInteger(0)
        val processed = java.util.concurrent.atomic.AtomicInteger(0)
        roots.forEach { queue.add(it); pending.incrementAndGet() }

        val deadline = if (budgetMs > 0L) System.currentTimeMillis() + budgetMs else Long.MAX_VALUE
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val threads = ArrayList<Thread>(workers)

        repeat(workers) {
            threads.add(Thread({
                while (System.currentTimeMillis() < deadline) {
                    val dir = queue.poll()
                    if (dir == null) {
                        if (pending.get() <= 0) return@Thread
                        try { Thread.sleep(4) } catch (_: InterruptedException) { return@Thread }
                        continue
                    }
                    try {
                        val key = dir.absolutePath
                        if (!dirSeen.add(key)) continue
                        val children = runCatching { dir.listFiles() }.getOrNull()
                        if (children != null) {
                            for (f in children) {
                                if (System.currentTimeMillis() >= deadline) break
                                val name = f.name
                                if (name.isBlank()) continue
                                if (!settings.scanHiddenFolders && name.startsWith(".")) continue
                                if (f.isDirectory) {
                                    val path = f.absolutePath
                                    if (path.contains("/Android/data", true) ||
                                        path.contains("/Android/obb", true) ||
                                        name.equals("LOST.DIR", true) ||
                                        name.equals("\$Recycle.Bin", true) ||
                                        name.equals(".Trash", true) ||
                                        name.equals(".thumbnails", true)
                                    ) continue
                                    // v3.32：必须先记账 pending 再入队。反过来时，工作线程可能在 increment 之前
                                    // 就取走并处理完该目录，使 pending 瞬时归零/为负，其他线程误判「队列已空」提前退出。
                                    pending.incrementAndGet()
                                    queue.add(f)
                                    continue
                                }
                                // 先按扩展名过滤，命中媒体才做 isFile/长度等额外 stat，
                                // 全盘几万个非媒体文件时这一步能省掉一半系统调用。
                                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                                if (SUB_EXT.contains(ext)) {
                                    subsOut[name.substringBeforeLast('.').lowercase(Locale.ROOT)] =
                                        f.absolutePath
                                    continue
                                }
                                val type = mediaTypeFor(name, null) ?: continue
                                if (!f.isFile) continue
                                val path = f.absolutePath
                                if (!fileSeen.add(path.lowercase(Locale.ROOT))) continue
                                if (type == MediaType.AUDIO && settings.hideSystemSounds &&
                                    isSystemSound(path, dir.name)
                                ) continue
                                out.add(
                                    MediaItem(
                                        id = fullFileItemId(path),
                                        uri = Uri.fromFile(f).toString(),
                                        name = name,
                                        type = type,
                                        duration = 0L,
                                        size = runCatching { f.length() }.getOrDefault(0L),
                                        bucket = dir.name.ifBlank { I18n.l("其他") },
                                        mime = if (type == MediaType.VIDEO) "video/*" else "audio/*",
                                        dateAdded = runCatching { f.lastModified() / 1000L }
                                            .getOrDefault(0L),
                                        path = path
                                    )
                                )
                            }
                        }
                    } finally {
                        processed.incrementAndGet()
                        pending.decrementAndGet()
                        onProgress?.invoke(
                            processed.get().toFloat() /
                                (processed.get() + pending.get()).coerceAtLeast(1)
                        )
                    }
                }
            }, "media-scan-$it").apply { priority = Thread.MIN_PRIORITY + 1; start() })
        }
        threads.forEach { runCatching { it.join() } }

        val completed = queue.isEmpty() && pending.get() <= 0
        android.util.Log.i(
            "LUMEN_SCAN",
            "full scan: dirs=${processed.get()} files=${out.size} completed=$completed " +
                "cost=${System.currentTimeMillis() - (deadline - budgetMs)}ms"
        )
        ScanChunk(out.toList(), subs, completed)
    }

    /** 合并：MediaStore 条目优先保留，只补它没有的文件（绝对路径 + name|size 双重去重）。 */
    fun merge(base: List<MediaItem>, extra: List<MediaItem>): List<MediaItem> {
        if (extra.isEmpty()) return base
        val paths = base.asSequence().map { it.path }.filter { it.isNotEmpty() }.toHashSet()
        val keys = base.asSequence()
            .map { "${it.name.lowercase(Locale.ROOT)}|${it.size}" }.toHashSet()
        val appended = extra.filter {
            it.path !in paths && "${it.name.lowercase(Locale.ROOT)}|${it.size}" !in keys
        }
        if (appended.isEmpty()) return base
        return base + appended
    }

    /** 去重 + 套字幕 + 排序，扫描各阶段结束后统一调用。 */
    fun arrange(
        items: List<MediaItem>,
        settings: PlayerSettings,
        subs: Map<String, String>
    ): List<MediaItem> {
        val seen = HashSet<String>()
        val distinct = items.filter {
            seen.add("${it.name.lowercase()}|${it.path.ifEmpty { it.uri }}")
        }
        val withSubs = distinct.map { item ->
            val base = item.name.substringBeforeLast('.').lowercase()
            val hit = subs[base] ?: subs.entries.firstOrNull {
                it.key.startsWith(base) || base.startsWith(it.key)
            }?.value
            if (hit != null && item.subtitle.isEmpty()) item.copy(subtitle = hit) else item
        }
        return when (SortMode.from(settings.sortMode)) {
            SortMode.DATE -> withSubs.sortedByDescending { it.dateAdded }
            SortMode.NAME -> withSubs.sortedBy { it.name.lowercase() }
            SortMode.SIZE -> withSubs.sortedByDescending { it.size }
            SortMode.DURATION -> withSubs.sortedByDescending { it.duration }
        }
    }

    /** 兼容旧调用：不设预算地跑完整扫描（设置页「立即重新扫描」用）。 */
    suspend fun scanAll(context: Context, settings: PlayerSettings): List<MediaItem> =
        withContext(Dispatchers.IO) {
            val fast = scanMediaStore(context, settings)
            val subs = fast.subs
            val full = if (StorageAccess.hasAllFilesAccess()) {
                scanFullStorage(context, settings, subs).items
            } else emptyList()
            arrange(merge(fast.items, full), settings, subs)
        }

    private fun scan(
        context: Context, uri: android.net.Uri, type: MediaType, settings: PlayerSettings
    ): List<MediaItem> {
        val list = ArrayList<MediaItem>()
        val isVideo = type == MediaType.VIDEO
        // 音频表没有 width/height 列，混进投影会让 MediaProvider 直接返回空 cursor
        val projection = if (isVideo) arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.ARTIST,
            MediaStore.MediaColumns.ALBUM
        ) else arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.ARTIST,
            MediaStore.MediaColumns.ALBUM
        )
        try {
            // 音频表在部分 ROM / Android 13 上对显式投影敏感，直接用 null 取全部列最稳妥
            context.contentResolver.query(
                uri, if (isVideo) projection else null, null, null,
                if (isVideo) "${MediaStore.MediaColumns.DATE_ADDED} DESC" else null
            )?.use { c ->
                val idx = { col: String -> c.getColumnIndex(col) }
                val idI = idx(MediaStore.MediaColumns._ID)
                val nameI = idx(MediaStore.MediaColumns.DISPLAY_NAME)
                val durI = idx(MediaStore.MediaColumns.DURATION)
                val sizeI = idx(MediaStore.MediaColumns.SIZE)
                val bucketI = idx(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val mimeI = idx(MediaStore.MediaColumns.MIME_TYPE)
                val dateI = idx(MediaStore.MediaColumns.DATE_ADDED)
                val dataI = idx(MediaStore.MediaColumns.DATA)
                val wI = idx(MediaStore.MediaColumns.WIDTH)
                val hI = idx(MediaStore.MediaColumns.HEIGHT)
                val artistI = idx(MediaStore.MediaColumns.ARTIST)
                val albumI = idx(MediaStore.MediaColumns.ALBUM)
                while (c.moveToNext()) {
                    if (idI < 0 || nameI < 0) continue
                    val name = c.getString(nameI) ?: continue
                    if (!settings.includeZeroDuration && c.getLong(if (durI >= 0) durI else 0) <= 0) continue
                    val path = if (dataI >= 0) c.getString(dataI) ?: "" else ""
                    if (!settings.scanHiddenFolders && path.contains("/.")) continue
                    val bucket = if (bucketI >= 0) c.getString(bucketI) ?: I18n.l("其他") else I18n.l("其他")
                    if (!isVideo && settings.hideSystemSounds && isSystemSound(path, bucket)) continue
                    // MediaStore 尚未解析元数据的文件 _size / duration 会是 NULL，
                    // 不能据此丢弃，否则「有的文件扫不出来」。
                    val sz = if (sizeI >= 0) c.getLong(sizeI).coerceAtLeast(0L) else 0L
                    list.add(
                        MediaItem(
                            id = c.getLong(idI),
                            uri = ContentUris.withAppendedId(uri, c.getLong(idI)).toString(),
                            name = name,
                            type = type,
                            duration = if (durI >= 0) c.getLong(durI) else 0L,
                            size = sz,
                            bucket = bucket,
                            mime = if (mimeI >= 0) c.getString(mimeI) ?: "" else "",
                            dateAdded = if (dateI >= 0) c.getLong(dateI) else 0L,
                            width = if (wI >= 0) c.getInt(wI) else 0,
                            height = if (hI >= 0) c.getInt(hI) else 0,
                            path = path,
                            artist = if (artistI >= 0) c.getString(artistI) ?: "" else "",
                            album = if (albumI >= 0) c.getString(albumI) ?: "" else ""
                        )
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("LUMEN_SCAN", "scan failed uri=$uri: ${e.message}")
        }
        return list
    }

    /** Files 表兜底扫描：把已知扩展名但未被系统归类的文件补进媒体库 */
    private fun scanFiles(
        context: Context, subs: HashMap<String, String>, settings: PlayerSettings
    ): List<MediaItem> {
        val list = ArrayList<MediaItem>()
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_ADDED
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            val idI = c.getColumnIndex(MediaStore.Files.FileColumns._ID)
            val nameI = c.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val dataI = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
            val sizeI = c.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
            val mimeI = c.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
            val dateI = c.getColumnIndex(MediaStore.Files.FileColumns.DATE_ADDED)
            while (c.moveToNext()) {
                if (idI < 0 || nameI < 0) continue
                val name = c.getString(nameI) ?: continue
                val path = if (dataI >= 0) c.getString(dataI) ?: "" else ""
                if (!settings.scanHiddenFolders && path.contains("/.")) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (SUB_EXT.contains(ext)) {
                    subs[name.substringBeforeLast('.').lowercase()] = path
                    continue
                }
                val mime = if (mimeI >= 0) c.getString(mimeI) ?: "" else ""
                val type = mediaTypeFor(name, mime) ?: continue
                if (type == MediaType.AUDIO && settings.hideSystemSounds &&
                    isSystemSound(path, path.substringBeforeLast('/').substringAfterLast('/'))) continue
                val sz = if (sizeI >= 0) c.getLong(sizeI).coerceAtLeast(0L) else 0L
                val id = c.getLong(idI)
                // Files 表的 URI 对所有文件都能通过 ContentResolver 打开描述符，
                // 比强行拼 Video/Audio URI 更可靠（系统未归类的容器尤其重要）。
                val contentUri = ContentUris.withAppendedId(uri, id)
                list.add(
                    MediaItem(
                        id = id, uri = contentUri.toString(), name = name, type = type,
                        duration = 0L, size = sz,
                        bucket = path.substringBeforeLast('/').substringAfterLast('/').ifEmpty { I18n.l("其他") },
                        mime = mime,
                        dateAdded = if (dateI >= 0) c.getLong(dateI) else 0L,
                        path = path
                    )
                )
            }
        }
        return list
    }

    /** 文件系统条目的稳定负数 ID，避免与 MediaStore 的正数 ID 冲突。 */
    private fun fullFileItemId(path: String): Long {
        val crc = CRC32()
        crc.update(path.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
        return -(crc.value and 0x7fff_ffffL) - 1L
    }

    private fun collectSubtitles(context: Context, subs: HashMap<String, String>) {
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.DATA
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            val nameI = c.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val dataI = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
            while (c.moveToNext()) {
                val name = if (nameI >= 0) c.getString(nameI) ?: continue else continue
                if (!SUB_EXT.contains(name.substringAfterLast('.', "").lowercase())) continue
                val path = if (dataI >= 0) c.getString(dataI) ?: "" else ""
                if (path.isNotEmpty()) subs[name.substringBeforeLast('.').lowercase()] = path
            }
        }
    }

    /**
     * 视频/音频缩略图内存缓存（v3.4）。
     *
     * 旧实现里首页卡片、播放页封面、通知栏每秒刷新都会各自重新抽帧 —— MKV/AVI/4K 会走
     * MediaMetadataRetriever 解码整帧，是第二大热源。这里统一按条目缓存，
     * 容量 24MB（sizeOf 返回 KB，与 LruCache 的 maxSize 单位一致）。
     * 注意：缓存中的 Bitmap 绝不允许 recycle（会被复用）。
     */
    private val thumbCache = object : android.util.LruCache<String, Bitmap>(24 * 1024) {
        // sizeOf 返回 KB，与 maxSize 单位一致
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    // v3.32：专辑内嵌封面也做小容量缓存（播放页、通知栏、锁屏/重进播放页会各自请求一次）。
    private val artCache = object : android.util.LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private fun thumbKey(item: MediaItem): String = "${item.type}_${item.id}_${item.size}_${item.uri}"

    /** 计算能把 max(w,h) 压到 ≤ maxPx 的最小 2 的幂采样率 */
    private fun sampleSizeFor(w: Int, h: Int, maxPx: Int): Int {
        if (w <= 0 || h <= 0 || maxPx <= 0) return 1
        var s = 1
        while (maxOf(w, h) / (s * 2) >= maxPx) s *= 2
        return s
    }

    /**
     * 视频封面：优先 MediaStore.loadThumbnail（API29+，系统缓存，毫秒级），
     * 失败再用 MediaMetadataRetriever 对文件描述符抽帧（覆盖 MKV/AVI 等系统不建缩略图的格式）。
     * v3.4：命中内存缓存直接返回；retriever 分支优先 getScaledFrameAtTime 直接出 512×288 小图。
     */
    fun getThumbnail(context: Context, item: MediaItem): Bitmap? {
        if (!item.isVideo) return null
        val key = thumbKey(item)
        thumbCache.get(key)?.let { if (!it.isRecycled) return it }
        val result = decodeThumbnail(context, item)
        if (result != null) thumbCache.put(key, result)
        return result
    }

    private fun decodeThumbnail(context: Context, item: MediaItem): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return context.contentResolver.loadThumbnail(
                    android.net.Uri.parse(item.uri), Size(480, 300), CancellationSignal()
                )
            } catch (_: Exception) {}
        }
        try {
            @Suppress("DEPRECATION")
            val legacy = MediaStore.Video.Thumbnails.getThumbnail(
                context.contentResolver, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null
            )
            if (legacy != null) return legacy
        } catch (_: Exception) {}
        // 最后兜底：直接从文件抽帧
        return try {
            val afd = context.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(item.uri), "r")
            val mmr = MediaMetadataRetriever()
            try {
                if (afd != null) {
                    mmr.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                } else {
                    mmr.setDataSource(item.path)
                }
                scaledFrame(mmr)
            } finally {
                // v3.32：setDataSource/解码抛异常时也必须释放；旧实现只在正常路径 release/close，
                // 坏文件/损坏索引反复滚动会累积 native retriever 与文件描述符。
                runCatching { mmr.release() }
                runCatching { afd?.close() }
            }
        } catch (_: Exception) {
            // 再试一次基于 Uri 的解码路径（部分 AVI/MKV 只有这条能取到帧）
            try {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(context, android.net.Uri.parse(item.uri))
                    scaledFrame(mmr)
                } finally {
                    runCatching { mmr.release() }
                }
            } catch (_: Exception) { null }
        }
    }

    /**
     * 取一张「已经缩小」的帧：getScaledFrameAtTime 由 native 直接解码到目标尺寸，
     * 不再把整帧 4K 图（约 33MB）搬进 Java 堆。失败才回退整帧 + 限制最大边 512。
     */
    private fun scaledFrame(mmr: MediaMetadataRetriever): Bitmap? {
        val small = try {
            mmr.getScaledFrameAtTime(
                1_000_000,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_MAX_W,
                THUMB_MAX_H
            )
        } catch (_: Throwable) { null }
        if (small != null) return small
        val full = try {
            mmr.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Throwable) { null } ?: return null
        return limitMaxEdge(full, THUMB_MAX_W)
    }

    /** 把 Bitmap 等比缩到最大边 ≤ maxPx；已经够小则原样返回 */
    private fun limitMaxEdge(src: Bitmap, maxPx: Int): Bitmap {
        val maxEdge = maxOf(src.width, src.height)
        if (maxEdge <= maxPx || maxEdge <= 0) return src
        val scale = maxPx.toFloat() / maxEdge
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = try {
            Bitmap.createScaledBitmap(src, w, h, true)
        } catch (_: Throwable) { src }
        // 整帧是本次临时解码出来的（不在缓存里），缩图成功后立刻回收，避免 4K 帧在 GC 前占 30MB+
        if (scaled !== src) runCatching { src.recycle() }
        return scaled
    }

    /**
     * 通知栏封面：视频用 [getThumbnail]（已按 512 抽帧），音频用 [getAlbumArt]（512 采样解码）。
     */
    fun getNotificationArt(context: Context, item: MediaItem): Bitmap? =
        if (item.isVideo) getThumbnail(context, item) else getAlbumArt(context, item, ART_PX)

    /**
     * 音频封面（专辑内嵌图）。
     *
     * v3.4：先用 inJustDecodeBounds 量出真实尺寸，再按目标 [maxPx] 计算 inSampleSize 解码，
     * 避免整张 4000×4000（约 64MB）的专辑图直接进堆。
     */
    fun getAlbumArt(context: Context, item: MediaItem, maxPx: Int = 720): Bitmap? {
        val key = "art_${item.id}_${item.size}_${item.uri}_$maxPx"
        artCache.get(key)?.let { if (!it.isRecycled) return it }
        val art = try {
            val afd = context.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(item.uri), "r")
            val mmr = MediaMetadataRetriever()
            try {
                if (afd != null) mmr.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                else mmr.setDataSource(item.path)
                var b: Bitmap? = null
                val bytes = mmr.embeddedPicture
                if (bytes != null && bytes.isNotEmpty()) {
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val opts = android.graphics.BitmapFactory.Options().apply {
                        inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxPx)
                    }
                    b = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                }
                b
            } finally {
                runCatching { mmr.release() }
                runCatching { afd?.close() }
            }
        } catch (_: Exception) { null }
        if (art != null) artCache.put(key, art)
        return art
    }

    private const val THUMB_MAX_W = 512
    private const val THUMB_MAX_H = 288
    private const val ART_PX = 512
}
