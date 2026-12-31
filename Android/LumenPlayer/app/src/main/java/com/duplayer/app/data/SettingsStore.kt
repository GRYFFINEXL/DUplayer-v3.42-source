package com.duplayer.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** 封面解码目标最大边（px）：卡片/唱片最大显示约 254dp，720px 足够 3x 屏且内存友好 */
private const val COVER_PX = 720

/** 全局播放器设置 —— SharedPreferences 持久化 + 响应式状态 */
data class PlayerSettings(
    // 解码
    val hardwareDecode: Boolean = true,
    val forceSoftware: Boolean = false,
    // v3.6：冷门编码（VP9/VP8/AV1/VC-1、OGG/Vorbis/Opus/WMA/APE/DTS…）自动切软解，默认开
    val autoSoftDecode: Boolean = true,
    val skipLoopFilter: Boolean = false,
    val cacheMs: Int = 300,
    val decoderThreads: Int = 0,
    // 播放
    val defaultSpeed: Float = 1f,
    val autoNext: Boolean = true,
    val repeatMode: Int = 0,          // 0 列表循环 1 单曲循环 2 不循环
    val shuffle: Boolean = false,
    val resumePlayback: Boolean = true,
    val autoPip: Boolean = true,
    val aspect: String = AspectMode.BEST_FIT.name,
    val zoom: Float = 1f,
    val skipIntroSec: Int = 0,
    // 字幕
    val subtitleAutoMatch: Boolean = true,
    val subtitleEnabled: Boolean = true,
    val subtitleSize: Int = 36,
    val subtitleColor: Int = 0xFFFFFF,
    val subtitleBg: Int = 110,
    val subtitleMargin: Int = 12,
    val subtitleDelayMs: Long = 0,
    // 音频
    val volumeBoost: Boolean = false,
    val eqPreset: Int = -1,
    val audioDelayMs: Long = 0,
    // 界面
    val glowIntensity: Float = 1f,
    val gridColumns: Int = 0,
    val defaultTab: Int = 0,
    val showFileSize: Boolean = true,
    val keepScreenOn: Boolean = true,
    val sleepTimerMin: Int = 0,
    val sortMode: Int = 0,
    // 扫描
    val includeZeroDuration: Boolean = true,
    val scanHiddenFolders: Boolean = false,
    val scanExtraFormats: Boolean = true,
    val hideSystemSounds: Boolean = true,
    // ==== v3.17 新增：libVLC 硬件加速档位 ====
    /** 0 自动 / 1 禁用 / 2 解码加速 / 3 完全加速（仅作用于 libVLC 内核；Turbo 恒为直出硬解） */
    val hwAccelLevel: Int = 0,
    // ==== v3.0 新增 ====
    val skinId: Int = 0,                    // 0..9 十套科技感皮肤
    val customSkinPath: String = "",       // 自定义图片皮肤（私有目录）
    val language: Int = 0,                 // 0 中文 1 English 2 Español 3 日本語 4 한국어 5 Tiếng Việt 6 跟随系统
    val layoutMode: Int = 0,               // LibraryLayout 序号
    val audioOnlyMode: Boolean = false,    // 视频纯音频模式
    val mirrorFlip: Boolean = false,       // 水平镜像
    val eqCustom: Boolean = false,         // 使用自定义频段
    val eqBands: String = "",              // 逗号分隔 dB，空=全 0
    val eqPreamp: Float = 0f,
    val powerSave: Boolean = true,         // 省电：后台停渲染 / 降低轮询
    val backgroundAudioOnly: Boolean = true, // 后台自动纯音频
    // ==== v3.6 新增 ====
    val uiStyle: Int = 0,                  // 0 经典 1 NEO 2 虚幻流体 3 iOS UI（v3.20）
    // ==== v3.13 新增 ====
    /**
     * 解码内核：0 = 硬件解码（libVLC + MediaCodec）
     *          1 = 软件解码（libVLC + ffmpeg）
     *          2 = Turbo 直出内核（自建 MediaExtractor + MediaCodec + Surface，绕开 libVLC）
     * 旧的 hardwareDecode / forceSoftware 字段保留不动，仅在内核为 0/1 时继续生效。
     */
    val decodeMode: Int = 2
)

class SettingsStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("duplayer_settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<PlayerSettings> = _state

    private fun load() = PlayerSettings(
        hardwareDecode = prefs.getBoolean("hardwareDecode", true),
        forceSoftware = prefs.getBoolean("forceSoftware", false),
        autoSoftDecode = prefs.getBoolean("autoSoftDecode", true),
        skipLoopFilter = prefs.getBoolean("skipLoopFilter", false),
        cacheMs = prefs.getInt("cacheMs", 300),
        decoderThreads = prefs.getInt("decoderThreads", 0),
        defaultSpeed = prefs.getFloat("defaultSpeed", 1f),
        autoNext = prefs.getBoolean("autoNext", true),
        repeatMode = prefs.getInt("repeatMode", 0),
        shuffle = prefs.getBoolean("shuffle", false),
        resumePlayback = prefs.getBoolean("resumePlayback", true),
        autoPip = prefs.getBoolean("autoPip", true),
        aspect = prefs.getString("aspect", AspectMode.BEST_FIT.name) ?: AspectMode.BEST_FIT.name,
        zoom = prefs.getFloat("zoom", 1f),
        skipIntroSec = prefs.getInt("skipIntroSec", 0),
        subtitleAutoMatch = prefs.getBoolean("subtitleAutoMatch", true),
        subtitleEnabled = prefs.getBoolean("subtitleEnabled", true),
        subtitleSize = prefs.getInt("subtitleSize", 36),
        subtitleColor = prefs.getInt("subtitleColor", 0xFFFFFF),
        subtitleBg = prefs.getInt("subtitleBg", 110),
        subtitleMargin = prefs.getInt("subtitleMargin", 12),
        subtitleDelayMs = prefs.getLong("subtitleDelayMs", 0),
        volumeBoost = prefs.getBoolean("volumeBoost", false),
        eqPreset = prefs.getInt("eqPreset", -1),
        audioDelayMs = prefs.getLong("audioDelayMs", 0),
        glowIntensity = prefs.getFloat("glowIntensity", 1f),
        gridColumns = prefs.getInt("gridColumns", 0),
        defaultTab = prefs.getInt("defaultTab", 0),
        showFileSize = prefs.getBoolean("showFileSize", true),
        keepScreenOn = prefs.getBoolean("keepScreenOn", true),
        sleepTimerMin = prefs.getInt("sleepTimerMin", 0),
        sortMode = prefs.getInt("sortMode", 0),
        includeZeroDuration = prefs.getBoolean("includeZeroDuration", true),
        scanHiddenFolders = prefs.getBoolean("scanHiddenFolders", false),
        scanExtraFormats = prefs.getBoolean("scanExtraFormats", true),
        hideSystemSounds = prefs.getBoolean("hideSystemSounds", true),
        hwAccelLevel = prefs.getInt("hwAccelLevel", 0),
        skinId = prefs.getInt("skinId", 0),
        customSkinPath = prefs.getString("customSkinPath", "") ?: "",
        language = prefs.getInt("language", 0),
        layoutMode = prefs.getInt("layoutMode", 0),
        audioOnlyMode = prefs.getBoolean("audioOnlyMode", false),
        mirrorFlip = prefs.getBoolean("mirrorFlip", false),
        eqCustom = prefs.getBoolean("eqCustom", false),
        eqBands = prefs.getString("eqBands", "") ?: "",
        eqPreamp = prefs.getFloat("eqPreamp", 0f),
        powerSave = prefs.getBoolean("powerSave", true),
        backgroundAudioOnly = prefs.getBoolean("backgroundAudioOnly", true),
        uiStyle = prefs.getInt("uiStyle", 0),
        decodeMode = prefs.getInt("decodeMode", 2)
    )

    fun update(block: (PlayerSettings) -> PlayerSettings) {
        val next = block(_state.value)
        _state.value = next
        prefs.edit().apply {
            putBoolean("hardwareDecode", next.hardwareDecode)
            putBoolean("forceSoftware", next.forceSoftware)
            putBoolean("autoSoftDecode", next.autoSoftDecode)
            putBoolean("skipLoopFilter", next.skipLoopFilter)
            putInt("cacheMs", next.cacheMs)
            putInt("decoderThreads", next.decoderThreads)
            putFloat("defaultSpeed", next.defaultSpeed)
            putBoolean("autoNext", next.autoNext)
            putInt("repeatMode", next.repeatMode)
            putBoolean("shuffle", next.shuffle)
            putBoolean("resumePlayback", next.resumePlayback)
            putBoolean("autoPip", next.autoPip)
            putString("aspect", next.aspect)
            putFloat("zoom", next.zoom)
            putInt("skipIntroSec", next.skipIntroSec)
            putBoolean("subtitleAutoMatch", next.subtitleAutoMatch)
            putBoolean("subtitleEnabled", next.subtitleEnabled)
            putInt("subtitleSize", next.subtitleSize)
            putInt("subtitleColor", next.subtitleColor)
            putInt("subtitleBg", next.subtitleBg)
            putInt("subtitleMargin", next.subtitleMargin)
            putLong("subtitleDelayMs", next.subtitleDelayMs)
            putBoolean("volumeBoost", next.volumeBoost)
            putInt("eqPreset", next.eqPreset)
            putLong("audioDelayMs", next.audioDelayMs)
            putFloat("glowIntensity", next.glowIntensity)
            putInt("gridColumns", next.gridColumns)
            putInt("defaultTab", next.defaultTab)
            putBoolean("showFileSize", next.showFileSize)
            putBoolean("keepScreenOn", next.keepScreenOn)
            putInt("sleepTimerMin", next.sleepTimerMin)
            putInt("sortMode", next.sortMode)
            putBoolean("includeZeroDuration", next.includeZeroDuration)
            putBoolean("scanHiddenFolders", next.scanHiddenFolders)
            putBoolean("scanExtraFormats", next.scanExtraFormats)
            putBoolean("hideSystemSounds", next.hideSystemSounds)
            putInt("hwAccelLevel", next.hwAccelLevel)
            putInt("skinId", next.skinId)
            putString("customSkinPath", next.customSkinPath)
            putInt("language", next.language)
            putInt("layoutMode", next.layoutMode)
            putBoolean("audioOnlyMode", next.audioOnlyMode)
            putBoolean("mirrorFlip", next.mirrorFlip)
            putBoolean("eqCustom", next.eqCustom)
            putString("eqBands", next.eqBands)
            putFloat("eqPreamp", next.eqPreamp)
            putBoolean("powerSave", next.powerSave)
            putBoolean("backgroundAudioOnly", next.backgroundAudioOnly)
            putInt("uiStyle", next.uiStyle)
            putInt("decodeMode", next.decodeMode)
        }.apply()
    }

    /** 一键还原外观（皮肤/语言/布局/自定义图/镜像），不动解码与播放设置 */
    fun restoreAppearance() = update {
        it.copy(skinId = 0, customSkinPath = "", language = 0, layoutMode = 0,
            glowIntensity = 1f, mirrorFlip = false)
    }

    // ---- 首次启动免责声明（只弹一次） ----
    fun isDisclaimerAccepted(): Boolean = prefs.getBoolean("disclaimer_accepted", false)
    fun acceptDisclaimer() = prefs.edit().putBoolean("disclaimer_accepted", true).apply()

    // ---- 播放进度记忆（保留 pos_$id 兼容旧版，同时按媒体类型隔离避免音视频 ID 碰撞） ----
    fun getPosition(id: Long): Long = prefs.getLong("pos_$id", 0L)
    fun setPosition(id: Long, pos: Long) = prefs.edit().putLong("pos_$id", pos).apply()
    fun clearPosition(id: Long) = prefs.edit().remove("pos_$id").apply()

    fun getPosition(item: MediaItem): Long {
        val typedKey = "pos_${item.type.name}_${item.id}"
        if (prefs.contains(typedKey)) return prefs.getLong(typedKey, 0L)
        return prefs.getLong("pos_${item.id}", 0L)
    }

    fun setPosition(item: MediaItem, pos: Long) {
        if (item.id < 0L) return // 临时外部 intent ID 不落盘，避免孤儿键堆积
        prefs.edit()
            .putLong("pos_${item.type.name}_${item.id}", pos)
            .putLong("pos_${item.id}", pos)
            .apply()
    }

    fun clearPosition(item: MediaItem) {
        prefs.edit()
            .remove("pos_${item.type.name}_${item.id}")
            .remove("pos_${item.id}")
            .apply()
    }

    fun clearAllPositions() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("pos_") }.forEach { e.remove(it) }
        e.apply()
    }

    // ---- 首页浏览位置持久化（索引 + 像素偏移 + 分类/目录/排版/媒体标识） ----
    data class SavedHomePosition(
        val layoutOrdinal: Int = 0,
        val index: Int = 0,
        val offset: Int = 0,
        val tab: Int = 0,
        val folder: String? = null,
        val mediaKey: String = ""
    )

    fun saveHomePosition(pos: SavedHomePosition) {
        prefs.edit()
            .putInt("home_pos_layout", pos.layoutOrdinal)
            .putInt("home_pos_index_${pos.layoutOrdinal}", pos.index.coerceAtLeast(0))
            .putInt("home_pos_offset_${pos.layoutOrdinal}", pos.offset.coerceAtLeast(0))
            .putInt("home_pos_tab", pos.tab.coerceIn(0, 2))
            .putString("home_pos_folder", pos.folder ?: "")
            .putString("home_pos_media_${pos.layoutOrdinal}", pos.mediaKey)
            .apply()
    }

    fun loadHomePosition(layoutOrdinal: Int = prefs.getInt("home_pos_layout", 0)): SavedHomePosition {
        val folder = prefs.getString("home_pos_folder", "")?.ifBlank { null }
        return SavedHomePosition(
            layoutOrdinal = layoutOrdinal,
            index = prefs.getInt("home_pos_index_$layoutOrdinal", 0).coerceAtLeast(0),
            offset = prefs.getInt("home_pos_offset_$layoutOrdinal", 0).coerceAtLeast(0),
            tab = prefs.getInt("home_pos_tab", _state.value.defaultTab).coerceIn(0, 2),
            folder = folder,
            mediaKey = prefs.getString("home_pos_media_$layoutOrdinal", "") ?: ""
        )
    }

    // ---- 音频自定义封面 ----
    val coverDir: File get() = File(context.filesDir, "covers").apply { mkdirs() }

    /**
     * 封面路径内存缓存（v3.4）：首页每个网格/列表卡片都会调 [getCoverPath]，
     * 旧实现每次都走一次 SharedPreferences + File.exists()（磁盘 stat），
     * 几百个条目滚动时是明显的主线程/IO 抖动。缓存同时也记录「无封面」的空串，
     * 避免重复穿透。importCover / clearCover 同步维护该缓存。
     */
    private val coverPathCache = HashMap<Long, String>()

    fun getCoverPath(id: Long): String {
        coverPathCache[id]?.let { return it }
        val p = prefs.getString("cover_$id", "") ?: ""
        val valid = if (p.isNotEmpty() && File(p).exists()) p else ""
        coverPathCache[id] = valid
        return valid
    }

    /**
     * 读封面位图。
     * v3.4：不再固定 inSampleSize = 2（4000px 图仍有 2000px、约 16MB 进堆），
     * 改为先只读边界算出能把最大边压到 ≤720px 的最小 2 的幂采样率。
     */
    fun getCover(id: Long): Bitmap? {
        val p = getCoverPath(id)
        if (p.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(p, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            var sample = 1
            if (w > 0 && h > 0) {
                while (maxOf(w, h) / (sample * 2) >= COVER_PX) sample *= 2
            }
            val o = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(p, o)
        } catch (_: Throwable) { null }
    }

    /** 把 SAF 图片压缩后存入私有目录，避免 URI 权限重启后失效 */
    fun importCover(id: Long, uri: Uri): String? {
      return try {
        val bmp = context.contentResolver.openInputStream(uri)?.use { input ->
            val o = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeStream(input, null, o)
        } ?: return null
        val scale = maxOf(bmp.width, bmp.height) / 1400f
        val out = if (scale > 1f) Bitmap.createScaledBitmap(
            bmp, (bmp.width / scale).toInt(), (bmp.height / scale).toInt(), true
        ) else bmp
        val f = File(coverDir, "cover_$id.jpg")
        f.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 86, it) }
        if (out !== bmp) out.recycle()
        bmp.recycle()
        prefs.edit().putString("cover_$id", f.absolutePath).apply()
        coverPathCache[id] = f.absolutePath
        f.absolutePath
      } catch (_: Throwable) { null }
    }

    fun clearCover(id: Long) {
        runCatching { File(getCoverPath(id)).delete() }
        prefs.edit().remove("cover_$id").apply()
        coverPathCache[id] = ""
    }

    // ---- 自定义皮肤图片 ----
    val skinDir: File get() = File(context.filesDir, "skins").apply { mkdirs() }

    fun importSkinImage(uri: Uri): String? {
      return try {
        val bmp = context.contentResolver.openInputStream(uri)?.use { input ->
            val o = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeStream(input, null, o)
        } ?: return null
        val scale = maxOf(bmp.width, bmp.height) / 1600f
        val out = if (scale > 1f) Bitmap.createScaledBitmap(
            bmp, (bmp.width / scale).toInt(), (bmp.height / scale).toInt(), true
        ) else bmp
        val f = File(skinDir, "skin_bg.jpg")
        f.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        if (out !== bmp) out.recycle()
        bmp.recycle()
        f.absolutePath
      } catch (_: Throwable) { null }
    }

    // ---- 外挂字幕：转码为 UTF-8 并复制进私有目录 ----
    val subtitleDir: File get() = File(context.filesDir, "subtitles").apply { mkdirs() }

    fun importSubtitle(uri: Uri): String? {
      return try {
        val name = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        } ?: "subtitle_${System.currentTimeMillis()}.srt"

        val ext = name.substringAfterLast('.', "srt").lowercase()
        if (ext !in setOf("srt", "ass", "ssa", "vtt", "sub", "sbv", "txt")) return null

        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return null
        if (bytes.isEmpty() || bytes.size > 8 * 1024 * 1024) return null

        val text = decodeSubtitle(bytes)
        if (!looksLikeSubtitle(text, ext)) return null

        val safe = (name.substringBeforeLast('.') + "." + ext)
            .replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
        val out = File(subtitleDir, "${System.currentTimeMillis()}_$safe")
        out.writeText(text, Charsets.UTF_8)
        if (out.exists() && out.length() > 0) out.absolutePath else null
      } catch (_: Throwable) { null }
    }

    /** 处理 UTF-8 BOM / UTF-16 / GBK 中文字幕，统一 UTF-8 + LF，避免 VLC 解析崩溃 */
    private fun decodeSubtitle(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE)
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                    .replace("\r\n", "\n").replace('\r', '\n')
            if (b0 == 0xFE && b1 == 0xFF)
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                    .replace("\r\n", "\n").replace('\r', '\n')
        }
        val raw = if (bytes.size >= 3 && (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB && (bytes[2].toInt() and 0xFF) == 0xBF)
            String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        else String(bytes, Charsets.UTF_8)
        if (raw.count { it == '\uFFFD' } < 3) return raw.replace("\r\n", "\n").replace('\r', '\n')
        return try {
            String(bytes, java.nio.charset.Charset.forName("GB18030"))
                .replace("\r\n", "\n").replace('\r', '\n')
        } catch (_: Throwable) { raw.replace("\r\n", "\n") }
    }

    /** 只接受真正含时间轴的字幕，防止把任意文本塞给 VLC 造成黑屏/闪退 */
    private fun looksLikeSubtitle(text: String, ext: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (ext == "ass" || ext == "ssa") return t.contains("[Script Info]", true) ||
            t.contains("Dialogue:", true)
        return Regex("""\d{1,3}:\d{2}:\d{2}[,.]\d{1,3}\s*-->\s*\d{1,3}:\d{2}:\d{2}[,.]\d{1,3}""")
            .containsMatchIn(t) || t.contains("WEBVTT", true) ||
            Regex("""\{\d+\}\{\d+\}""").containsMatchIn(t)
    }

    fun importedSubtitles(): List<Pair<String, String>> =
        subtitleDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            ?.map { it.name to it.absolutePath } ?: emptyList()

    fun deleteSubtitle(path: String) { runCatching { File(path).delete() } }
}
