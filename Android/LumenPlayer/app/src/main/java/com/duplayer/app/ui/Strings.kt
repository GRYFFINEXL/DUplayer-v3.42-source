package com.duplayer.app.ui

import android.content.res.Resources
import java.util.Locale

/**
 * 应用内语言（v3.23：中文 / English / Español / 日本語 / 한국어 / Tiếng Việt + 跟随系统）。
 * 由设置页持久化语言序号，在 DuPlayerTheme 中同步到 [code]。
 */
object Lang {
    /** 语言设置值：0 中文 1 English 2 Español 3 日本語 4 한국어 5 Tiếng Việt 6 跟随系统 */
    var setting: Int = 0

    /** 当前实际生效的语言码：zh / en / es / ja / ko / vi */
    var code: String = "zh"
        private set

    /** 兼容旧调用点（LibraryLayout.label 等） */
    val english: Boolean get() = code == "en"

    private val CODES = arrayOf("zh", "en", "es", "ja", "ko", "vi")

    fun apply(language: Int) {
        setting = language
        code = if (language == I18n.FOLLOW_SYSTEM) resolveSystem()
        else CODES.getOrElse(language) { "zh" }
    }

    /**
     * 读取系统语言（不是应用内语言），按语言标签映射到已支持的语言。
     * 用 Resources.getSystem() 的 configuration：它是系统级配置，
     * 不会被 AppCompatDelegate 的应用内语言覆盖，跟随系统才准确。
     * 未支持的语言（如法语/德语）统一回退英文，界面不会出现中英混杂。
     */
    fun resolveSystem(): String {
        val locales = runCatching { Resources.getSystem().configuration.locales }
            .getOrNull()
        val tag = if (locales != null && !locales.isEmpty)
            locales[0].language.lowercase(Locale.ROOT)
        else Locale.getDefault().language.lowercase(Locale.ROOT)
        return when (tag) {
            "zh" -> "zh"
            "es" -> "es"
            "ja" -> "ja"
            "ko" -> "ko"
            "vi" -> "vi"
            else -> "en"
        }
    }

    /** 设置页「界面语言」选项：语言名保持母语写法，「跟随系统」按当前语言本地化 */
    fun options(): List<Pair<Int, String>> = listOf(
        0 to "简体中文",
        1 to "English",
        2 to "Español",
        3 to "日本語",
        4 to "한국어",
        5 to "Tiếng Việt",
        I18n.FOLLOW_SYSTEM to I18n.t("跟随系统", "Follow system", code).let {
            if (setting == I18n.FOLLOW_SYSTEM) "$it · ${shortLabel()}" else it
        }
    )

    /** 状态栏/标签上的短语言标识 */
    fun shortLabel(): String = when (code) {
        "zh" -> "中文"; "es" -> "ES"; "ja" -> "日本語"; "ko" -> "한국어"
        "vi" -> "VI"; else -> "EN"
    }
}

/** 多语文案：按 [Lang.code] 查 [I18n] 词典，未收录回退英文 */
fun str(zh: String, en: String): String = I18n.t(zh, en, Lang.code)

object T {
    val appName get() = "DuPlayer"
    val subtitle get() = str("全格式光影播放器", "Universal Light Player")
    val home get() = str("媒体库", "Library")
    val settings get() = str("设置", "Settings")
    val all get() = str("全部", "All")
    val video get() = str("视频", "Video")
    val audio get() = str("音频", "Audio")
    val search get() = str("搜索视频、音频或文件夹…", "Search videos, audio or folders…")
    val rescan get() = str("重新扫描", "Rescan")
    val scanning get() = str("正在扫描手机全部音视频…", "Scanning all media…")
    val notFound get() = str("未找到媒体文件", "No media found")
    val needPerm get() = str("需要存储权限", "Storage permission required")
    val grantPermission get() = str("授予权限", "Grant permission")
    val scanIntro get() = str("DuPlayer 会扫描手机内全部视频与音频文件，支持 MKV / AVI / MOV / VP9 等格式",
        "DuPlayer scans all video & audio files, including MKV / AVI / MOV / VP9")
    val allFolders get() = str("全部目录", "All folders")
    val back get() = str("返回", "Back")
    val close get() = str("关闭", "Close")
    val cancel get() = str("取消", "Cancel")
    val confirm get() = str("确定", "OK")
    val play get() = str("播放", "Play")
    val pause get() = str("暂停", "Pause")
    val prev get() = str("上一个", "Previous")
    val next get() = str("下一个", "Next")
    val speed get() = str("倍速", "Speed")
    val volume get() = str("音量", "Volume")
    val brightness get() = str("亮度", "Brightness")
    val subtitles get() = str("字幕", "Subtitles")
    val aspect get() = str("比例", "Aspect")
    val audioTrack get() = str("音轨", "Audio")
    val playlist get() = str("列表", "Playlist")
    val fullscreen get() = str("全屏", "Fullscreen")
    val pip get() = str("小窗", "PiP")
    val lock get() = str("锁定", "Lock")
    val unlock get() = str("解锁", "Unlock")
    val more get() = str("更多", "More")
    val info get() = str("文件信息", "File info")
    val decoding get() = str("正在解码…", "Decoding…")
    val cannotPlay get() = str("无法播放此文件", "Cannot play this file")
    val softRetry get() = str("改用软解重试", "Retry (software)")

    // 播放器新增
    val audioMode get() = str("音频模式", "Audio mode")
    val audioModeOn get() = str("已切换为纯音频模式（后台不渲染画面）", "Audio-only mode (no video in background)")
    val audioModeOff get() = str("已恢复视频画面", "Video restored")
    val mirror get() = str("镜像", "Mirror")
    val mirrorFlip get() = str("镜像翻转", "Mirror flip")
    val eq get() = str("均衡器", "Equalizer")
    val changeCover get() = str("更换封面", "Change cover")
    val coverSaved get() = str("封面已更新", "Cover updated")
    val coverCleared get() = str("已恢复默认封面", "Cover reset")
    val exportMp3 get() = str("提取音频为 MP3", "Export audio to MP3")
    val exporting get() = str("正在提取音频…", "Exporting audio…")
    val exportDone get() = str("已保存到音乐目录", "Saved to Music")
    val exportFail get() = str("提取失败", "Export failed")
    val importSub get() = str("导入 SRT / ASS / VTT 字幕", "Import SRT / ASS / VTT subtitle")
    val subLoaded get() = str("字幕已加载", "Subtitle loaded")
    val subFailed get() = str("字幕导入失败", "Subtitle import failed")
    val enableSub get() = str("启用字幕", "Enable subtitles")
    val subDelay get() = str("字幕延迟", "Subtitle delay")

    // 长按菜单 / 属性
    val properties get() = str("完整属性", "Properties")
    val playSettings get() = str("播放设置", "Playback options")
    val playFromStart get() = str("从头播放", "Play from start")
    val resumePlay get() = str("从上次位置继续", "Resume playback")
    val playSoft get() = str("以软解播放", "Play with software decoding")
    val format get() = str("格式", "Format")
    val resolution get() = str("分辨率", "Resolution")
    val bitrate get() = str("码率", "Bitrate")
    val frameRate get() = str("帧率", "Frame rate")
    val duration get() = str("时长", "Duration")
    val size get() = str("大小", "Size")
    val path get() = str("路径", "Path")
    val folder get() = str("目录", "Folder")
    val codec get() = str("编码", "Codec")
    val sampleRate get() = str("采样率", "Sample rate")
    val channels get() = str("声道", "Channels")
    val unknown get() = str("未知", "Unknown")
    val loadingMeta get() = str("读取中…", "Loading…")

    // 设置分组
    val appearance get() = str("外观与皮肤", "Appearance & Skin")
    val language get() = str("语言 / Language", "Language / 语言")
    val languageName get() = str("界面语言", "App language")
    val skin get() = str("科技感皮肤", "Tech skin")
    val customSkin get() = str("自定义图片皮肤", "Custom image skin")
    val pickImage get() = str("从相册选择图片", "Pick image from gallery")
    val restoreDefault get() = str("一键还原默认", "Restore defaults")
    val restored get() = str("已恢复默认皮肤", "Default skin restored")
    val layout get() = str("媒体库排版", "Library layout")
    val decPerf get() = str("解码与性能", "Decoding & Performance")
    val playback get() = str("播放行为", "Playback")
    val subGroup get() = str("字幕", "Subtitles")
    val audioGroup get() = str("音频", "Audio")
    val picture get() = str("画面", "Picture")
    val library get() = str("媒体库", "Library")
    val power get() = str("性能与省电", "Performance & Battery")
    val glow get() = str("流光特效强度", "Glow intensity")
    val grid get() = str("封面网格", "Grid columns")
    val defaultTab get() = str("默认分类", "Default tab")
    val showSize get() = str("显示文件大小", "Show file size")
    val eqBands get() = str("自定义频段", "Custom EQ bands")
    val eqPreamp get() = str("前置放大", "Preamp")
    val powerSave get() = str("省电模式", "Power saving")
    val powerSaveDesc get() = str("后台停止画面渲染、降低解码线程与轮询频率，减少发热耗电",
        "Stop video rendering in background, lower decoder threads & polling")
    val backgroundAudio get() = str("后台纯音频播放", "Background audio-only")
    val backgroundAudioDesc get() = str("切到后台时自动关闭画面渲染，仅保留声音",
        "Automatically disable video rendering when in background")
    val applyRebuild get() = str("应用并重启引擎", "Apply & restart")
    val rebuildHint get() = str("部分解码与字幕样式选项需要重启引擎才能完全生效，点击右上角「应用并重启引擎」。",
        "Some options require restarting the engine. Tap 'Apply & restart' above.")
    val about get() = str("DuPlayer · 全格式光影播放器", "DuPlayer · Universal Light Player")
    val personalize get() = str("个性化你的 DuPlayer 播放器", "Personalize your DuPlayer")
    val gestures get() = str("快捷键 / 手势", "Gestures")
    val gestureText get() = str("单击：显示/隐藏控件 · 双击：播放/暂停\n横向拖动：快进快退 · 左侧上下：音量 · 右侧上下：亮度\n顶部箭头：返回媒体库 · 锁形图标：锁定触控",
        "Tap: show/hide controls · Double tap: play/pause\nHorizontal drag: seek · Left vertical: volume · Right vertical: brightness\nTop arrow: back · Lock icon: lock touch")
    val saveSpeed get() = str("保存当前倍速为默认", "Save speed as default")
    val noSubTrack get() = str("当前没有字幕轨道，可点上方按钮导入", "No subtitle track yet. Import one above.")
    val closeSub get() = str("关闭字幕", "Disable subtitles")
    val subTracks get() = str("字幕轨道", "Subtitle tracks")
    val noAudioTrack get() = str("当前媒体没有可切换的音轨", "No switchable audio track")
    val audioTracks get() = str("音轨", "Audio tracks")
    val eqPresets get() = str("音效预设", "EQ preset")
    val audioSync get() = str("音频同步", "Audio sync")
    val zoom get() = str("画面缩放", "Zoom")
    val clearPositions get() = str("清除全部播放记录", "Clear all playback history")
    val scanNow get() = str("立即重新扫描", "Rescan now")
    val engineLine get() = str("引擎：LibVLC 3.6 · H.264 / HEVC / VP9 / AV1 / MOV / MKV / AVI / FLV / TS / WebM",
        "Engine: LibVLC 3.6 · H.264 / HEVC / VP9 / AV1 / MOV / MKV / AVI / FLV / TS / WebM")
    val subTip get() = str("播放页可临时导入外挂字幕、切换字幕轨道并微调延迟。",
        "Import external subtitles, switch tracks and adjust delay in the player.")
    val aspectTip get() = str("播放页可随时切换：适应 / 填充 / 铺满 / 16:9 / 4:3 / 16:10 / 2.35:1 / 2.21:1 / 原始",
        "Switch aspect ratio any time in the player.")
    val fileName get() = str("文件名", "File name")
    val decodeEngine get() = str("解码引擎", "Decode engine")
    val sleepTimer get() = str("睡眠定时", "Sleep timer")
    val sleepEnd get() = str("睡眠定时结束，已暂停", "Sleep timer ended, paused")
    val resumeToast get() = str("已从", "Resumed from")
    val continuePlay get() = str("继续播放", "continued")
    val seekTo get() = str("定位到", "Seek to")
    val itemsUnit get() = str("项", "items")
    val fileUnit get() = str("个文件", "files")
    val saved get() = str("设置已保存", "Settings saved")
    val subOn get() = str("字幕已开启", "Subtitles on")
    val subOff get() = str("字幕已关闭", "Subtitles off")
    val trackSwitched get() = str("已切换音轨", "Audio track switched")
}

/** 布局模式 */
enum class LibraryLayout(val zh: String, val en: String) {
    GRID("封面网格", "Grid"),
    LIST("紧凑列表", "Compact list"),
    LARGE("大卡海报", "Large posters"),
    SHELF("横向货架", "Shelves");
    val label: String get() = str(zh, en)
    companion object { fun from(i: Int) = entries.getOrElse(i) { GRID } }
}
