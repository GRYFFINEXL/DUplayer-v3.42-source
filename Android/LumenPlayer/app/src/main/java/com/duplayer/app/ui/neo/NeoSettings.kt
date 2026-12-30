package com.duplayer.app.ui.neo

import com.duplayer.app.ui.I18n
import com.duplayer.app.data.localizedLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.ui.Lang
import com.duplayer.app.data.AspectMode
import com.duplayer.app.data.PlayerSettings
import com.duplayer.app.data.SettingsStore
import com.duplayer.app.data.SortMode
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.LibraryLayout
import com.duplayer.app.ui.T
import com.duplayer.app.ui.rememberLoopClock
import com.duplayer.app.ui.str
import kotlinx.coroutines.launch
import java.io.File

/**
 * NEO 设置：硬件规格表式排版。
 *
 * 内容与经典设置页一一对应（一项都不少），只是把「卡片 + 圆角」换成了
 * 「编号分组 + 发丝线 + 等宽读数」。新增的「切换 App UI」放在第一组最上方。
 */
@Composable
fun NeoSettingsScreen(
    store: SettingsStore,
    engine: VlcEngine,
    libraryCount: Int,
    onBack: () -> Unit,
    onRescan: () -> Unit,
    onValentine: () -> Unit
) {
    val s by store.state.collectAsState()
    var rebuildHint by remember { mutableStateOf(false) }
    var eqNames by remember { mutableStateOf(listOf<String>()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var uiPicker by remember { mutableStateOf(false) }
    val bandCount = remember { engine.eqBandCount().coerceAtMost(10) }
    val clock = rememberLoopClock(fps = 8, label = "neosettings")
    val storageContext = LocalContext.current
    var fullFileAccess by remember {
        mutableStateOf(com.duplayer.app.util.StorageAccess.hasAllFilesAccess())
    }
    val fullAccessLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        fullFileAccess = com.duplayer.app.util.StorageAccess.hasAllFilesAccess()
        onRescan()
    }

    LaunchedEffect(Unit) { eqNames = engine.eqPresets() }
    LaunchedEffect(notice) { if (notice != null) { kotlinx.coroutines.delay(2200); notice = null } }

    val skinPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val p = store.importSkinImage(uri)
            if (p != null) {
                store.update { it.copy(customSkinPath = p) }
                notice = str("自定义皮肤已应用", "Custom skin applied")
            } else notice = str("图片读取失败", "Failed to read image")
        }
    }

    fun edit(block: (PlayerSettings) -> PlayerSettings) {
        store.update(block)
        engine.updateSettings(store.state.value)
    }
    fun editRebuild(block: (PlayerSettings) -> PlayerSettings) {
        store.update(block)
        rebuildHint = true
    }

    Box(Modifier.fillMaxSize()) {
        NeoBackground(clock = clock)

        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            // 顶栏
            Row(
                Modifier.fillMaxWidth().padding(start = 6.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(38.dp)) {
                    Icon(Icons.Default.ArrowBack, T.back, tint = NeoText,
                        modifier = Modifier.size(19.dp))
                }
                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                    Text("SETTINGS", color = NeoText, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold, letterSpacing = 4.sp)
                    NeoLabel(T.personalize, color = NeoAcid, size = 8.sp)
                }
                if (rebuildHint) {
                    Box(
                        Modifier.height(28.dp).background(NeoAcid)
                            .clickable {
                                engine.rebuild(store.state.value); rebuildHint = false
                            }.padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(T.applyRebuild, color = NeoInk, fontSize = 9.sp,
                            fontFamily = NeoMono, fontWeight = FontWeight.Bold)
                    }
                }
            }
            NeoHair(NeoAcid.copy(0.35f))

            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 40.dp)
            ) {
                item {
                    if (notice != null) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 8.dp)
                                .border(1.dp, NeoAcid.copy(0.5f))
                                .padding(10.dp)
                        ) {
                            Text(notice ?: "", color = NeoAcid, fontSize = 10.sp,
                                fontFamily = NeoMono)
                        }
                    }
                    if (rebuildHint) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 8.dp)
                                .border(1.dp, NeoSignal.copy(0.55f))
                                .padding(10.dp)
                        ) {
                            Text(T.rebuildHint, color = NeoSignal, fontSize = 10.sp,
                                lineHeight = 15.sp)
                        }
                    }
                }

                // ===== 00 界面 =====
                item {
                    NeoGroup("00", str("界面", "Interface")) {
                        // —— 切换 App UI（本版新增）——
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp)
                                .border(1.dp, NeoAcid.copy(0.55f))
                                .clickable { uiPicker = true }
                                .padding(12.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(str("切换 App UI", "Switch App UI"),
                                    color = NeoText, fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold)
                                Text(
                                    str("经典界面完整保留，随时可切回。",
                                        "Classic UI is kept intact. Switch back anytime."),
                                    color = NeoDim, fontSize = 9.sp,
                                    lineHeight = 14.sp, modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            NeoTag(when (s.uiStyle) {
                                0 -> "CLASSIC"; 1 -> "NEO"; 2 -> "FLUID"; else -> "iOS UI"
                            },
                                NeoAcid, filled = true,
                                modifier = Modifier.align(Alignment.CenterVertically))
                        }
                        if (uiPicker) {
                            androidx.compose.material3.AlertDialog(
                                onDismissRequest = { uiPicker = false },
                                containerColor = NeoPanel,
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(2.dp),
                                title = {
                                    Column {
                                        NeoLabel("app ui")
                                        Spacer(Modifier.height(4.dp))
                                        Text(str("切换 App UI", "Switch App UI"),
                                            color = NeoText, fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold)
                                    }
                                },
                                text = {
                                    Column(Modifier.fillMaxWidth()) {
                                        listOf(
                                            0 to str("经典 · 原版界面", "Classic · original"),
                                            1 to str("NEO · 未来感界面", "NEO · futuristic"),
                                            2 to str("虚幻流体 · 光效界面", "Phantom Fluid · liquid light"),
                                            3 to str("iOS UI · Apple 风格", "iOS UI · Apple style")
                                        ).forEach { (v, name) ->
                                            Row(
                                                Modifier.fillMaxWidth()
                                                    .clickable {
                                                        store.update { it.copy(uiStyle = v) }
                                                        notice = when (v) {
                                                            1 -> str("已切换到 NEO 界面", "NEO UI applied")
                                                            2 -> str("已切换到虚幻流体界面", "Phantom Fluid UI applied")
                                                            3 -> str("已切换到 iOS UI", "iOS UI applied")
                                                            else -> str("已切换回经典界面", "Classic UI applied")
                                                        }
                                                        uiPicker = false
                                                    }
                                                    .padding(vertical = 13.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text("%02d".format(v + 1), color = NeoDim,
                                                    fontSize = 9.sp, fontFamily = NeoMono,
                                                    modifier = Modifier.width(26.dp))
                                                Text(name, color = if (s.uiStyle == v) NeoAcid else NeoText,
                                                    fontSize = 13.sp, modifier = Modifier.weight(1f))
                                                if (s.uiStyle == v) Icon(Icons.Default.Check, null,
                                                    tint = NeoAcid, modifier = Modifier.size(16.dp))
                                            }
                                            NeoHair(NeoLine.copy(0.5f))
                                        }
                                        Spacer(Modifier.height(8.dp))
                                        Text(str("NEO 为独立设计的第二套界面，不改动任何播放设置与媒体库数据。",
                                                "NEO is a separate design layer; playback settings and library data are untouched."),
                                            color = NeoDim, fontSize = 9.sp, lineHeight = 14.sp)
                                    }
                                },
                                confirmButton = {
                                    androidx.compose.material3.TextButton(onClick = { uiPicker = false }) {
                                        Text(str("关闭", "Close"), color = NeoAcid,
                                            fontSize = 11.sp, fontFamily = NeoMono)
                                    }
                                }
                            )
                        }
                        NeoChoice(T.languageName,
                            Lang.options(), s.language) { v ->
                            store.update { it.copy(language = v) }
                        }
                        NeoChoice(T.layout,
                            LibraryLayout.entries.map { it.ordinal to it.label }, s.layoutMode) { v ->
                            store.update { it.copy(layoutMode = v) }
                        }
                        NeoChoice(T.grid, listOf(0 to str("自动", "Auto"), 2 to "2", 3 to "3",
                            4 to "4", 5 to "5"), s.gridColumns) { v ->
                            edit { it.copy(gridColumns = v) }
                        }
                        NeoChoice(T.defaultTab, listOf(0 to T.all, 1 to T.video, 2 to T.audio),
                            s.defaultTab) { v -> edit { it.copy(defaultTab = v) } }
                        NeoToggle(T.showSize, null, s.showFileSize) { v ->
                            edit { it.copy(showFileSize = v) }
                        }

                        // 控件材质（液态玻璃，仅经典界面使用）
                        val gctx = LocalContext.current
                        val gstore = remember(gctx) { com.duplayer.app.ui.glass.GlassStore(gctx) }
                        val gscope = rememberCoroutineScope()
                        val gcfg by gstore.config.collectAsState(
                            initial = com.duplayer.app.ui.glass.GlassConfig())
                        NeoToggle(str("iOS 27 液态玻璃", "iOS 27 Liquid Glass"),
                            str("经典界面的浮层控件材质", "Overlay material of classic UI"),
                            gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID) { v ->
                            gscope.launch {
                                gstore.setMode(if (v) com.duplayer.app.ui.glass.GlassMode.LIQUID
                                               else com.duplayer.app.ui.glass.GlassMode.SYSTEM)
                            }
                        }
                        if (gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID) {
                            NeoSlider(str("通透度", "Translucency"),
                                "${(gcfg.intensity * 100).toInt()}%", gcfg.intensity, 0f..1f) { v ->
                                gscope.launch { gstore.setIntensity(v) }
                            }
                        }
                        // 经典皮肤（切回经典界面时生效）
                        Text(str("经典界面皮肤", "Classic UI skin"), color = NeoDim,
                            fontSize = 9.sp, fontFamily = NeoMono,
                            modifier = Modifier.padding(top = 14.dp, bottom = 8.dp))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            com.duplayer.app.ui.SKINS.forEach { k ->
                                val on = s.skinId == k.id && s.customSkinPath.isEmpty()
                                Box(
                                    Modifier.size(30.dp)
                                        .background(k.primary)
                                        .border(if (on) 2.dp else 1.dp,
                                            if (on) NeoAcid else NeoLine)
                                        .clickable {
                                            store.update { it.copy(skinId = k.id, customSkinPath = "") }
                                        }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NeoGhostButton(T.pickImage, Modifier.weight(1f)) {
                                skinPicker.launch(arrayOf("image/*"))
                            }
                            NeoGhostButton(T.restoreDefault, Modifier.weight(1f)) {
                                val p = s.customSkinPath
                                if (p.isNotEmpty()) runCatching { File(p).delete() }
                                store.restoreAppearance()
                                notice = T.restored
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        NeoGhostButton(str("情人节皮肤 · 玫瑰信", "Valentine · Rose letter")) {
                            store.update { it.copy(skinId = 10, customSkinPath = "") }
                            onValentine()
                        }
                    }
                }

                // ===== 01 播放 =====
                item {
                    NeoGroup("01", T.playback) {
                        NeoChoice(str("默认倍速", "Default speed"),
                            listOf(0.5f to "0.5×", 0.75f to "0.75×", 1f to "1.0×",
                                1.25f to "1.25×", 1.5f to "1.5×", 2f to "2.0×"),
                            s.defaultSpeed) { v -> edit { it.copy(defaultSpeed = v) } }
                        NeoToggle(str("自动连播", "Auto play next"),
                            str("播完自动播放下一个", "Play next when finished"), s.autoNext) { v ->
                            edit { it.copy(autoNext = v) }
                        }
                        NeoChoice(str("循环模式", "Repeat mode"),
                            listOf(0 to str("列表循环", "Loop all"),
                                1 to str("单文件循环", "Repeat one"),
                                2 to str("不循环", "No repeat")), s.repeatMode) { v ->
                            edit { it.copy(repeatMode = v) }
                        }
                        NeoToggle(str("记忆播放位置", "Resume playback"),
                            str("下次打开从上次位置继续", "Continue from last position"),
                            s.resumePlayback) { v -> edit { it.copy(resumePlayback = v) } }
                        NeoToggle(str("返回桌面自动小窗", "Auto PiP on Home"),
                            str("按 Home 键进入画中画继续播放", "Enter PiP when pressing Home"),
                            s.autoPip) { v -> edit { it.copy(autoPip = v) } }
                        NeoToggle(str("播放时保持屏幕常亮", "Keep screen on"), null,
                            s.keepScreenOn) { v -> edit { it.copy(keepScreenOn = v) } }
                        NeoChoice(str("跳过片头", "Skip intro"),
                            listOf(0 to str("不跳过", "Off"), 5 to "5 s", 10 to "10 s",
                                30 to "30 s", 60 to "60 s", 90 to "90 s"), s.skipIntroSec) { v ->
                            edit { it.copy(skipIntroSec = v) }
                        }
                        NeoChoice(T.sleepTimer,
                            listOf(0 to str("关闭", "Off"), 15 to "15 min", 30 to "30 min",
                                45 to "45 min", 60 to "60 min", 90 to "90 min"), s.sleepTimerMin) { v ->
                            edit { it.copy(sleepTimerMin = v) }
                        }
                        NeoRow(str("历史记录 · ${com.duplayer.app.data.PlayHistory.count()} 条",
                                "Playback history · ${com.duplayer.app.data.PlayHistory.count()}"),
                            onClick = { com.duplayer.app.ui.HistoryLauncher.show() })
                        NeoRow(T.clearPositions, onClick = {
                            store.clearAllPositions()
                            com.duplayer.app.data.PlayHistory.clear()
                        })
                        NeoRow(str("关于 App · 版本与技术框架", "About · version & stack"),
                            onClick = { com.duplayer.app.ui.AboutLauncher.show() })
                    }
                }

                // ===== 02 解码 =====
                item {
                    NeoGroup("02", T.decPerf) {
                        NeoToggle(str("硬件解码优先", "Hardware decoding first"),
                            str("本片固定走 MediaCodec，播放中不再换解码方式",
                                "Fixed to MediaCodec for this session, no mid-playback switch"),
                            s.hardwareDecode) { v -> editRebuild({ st -> st.copy(hardwareDecode = v) }) }
                        NeoToggle(str("强制软件解码", "Force software decoding"),
                            str("兼容最好、耗电更高，适合冷门编码",
                                "Best compatibility, higher power usage"),
                            s.forceSoftware) { v -> editRebuild({ it.copy(forceSoftware = v) }) }
                        NeoChoice(str("自定义选择解码", "Custom decoder"),
                            listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"), 2 to str("Turbo 直出", "Turbo direct")),
                            s.decodeMode) { v -> edit { it.copy(decodeMode = v) } }
                        NeoChoice(str("硬件加速", "Hardware acceleration"),
                            listOf(
                                0 to str("自动", "Auto"),
                                1 to str("禁用", "Off"),
                                2 to str("解码加速", "Decode"),
                                3 to str("完全加速", "Full")
                            ),
                            s.hwAccelLevel) { v -> editRebuild({ it.copy(hwAccelLevel = v) }) }
                        NeoLabel(
                            str("四档作用于硬件/软件解码；Turbo 固定直出",
                                "Levels apply to libVLC kernels; Turbo is always direct"),
                            color = NeoDim, size = 8.sp
                        )
                        NeoToggle(str("跳过环路滤波", "Skip loop filter"),
                            str("低配设备可提升高码率流畅度", "Improve high-bitrate playback"),
                            s.skipLoopFilter) { v -> editRebuild({ it.copy(skipLoopFilter = v) }) }
                        NeoChoice(str("解码线程", "Decoder threads"),
                            listOf(0 to str("自动", "Auto"), 2 to "2", 4 to "4", 8 to "8"),
                            s.decoderThreads) { v -> editRebuild({ it.copy(decoderThreads = v) }) }
                        NeoChoice(str("缓冲时长", "Buffer"),
                            listOf(100 to "100 ms", 300 to "300 ms", 800 to "800 ms", 1500 to "1500 ms"),
                            s.cacheMs) { v -> editRebuild({ it.copy(cacheMs = v) }) }
                        Text(T.engineLine, color = NeoDim, fontSize = 9.sp,
                            fontFamily = NeoMono, modifier = Modifier.padding(top = 10.dp))
                    }
                }

                // ===== 03 字幕 =====
                item {
                    NeoGroup("03", T.subGroup) {
                        NeoToggle(T.enableSub, null, s.subtitleEnabled) { v ->
                            edit { it.copy(subtitleEnabled = v) }
                        }
                        NeoToggle(str("自动匹配同名字幕", "Auto-match subtitles"),
                            str("扫描 SRT / ASS / SSA / VTT 并按文件名匹配",
                                "Match SRT / ASS / SSA / VTT by filename"),
                            s.subtitleAutoMatch) { v -> edit { it.copy(subtitleAutoMatch = v) } }
                        NeoSlider(str("字幕字号", "Subtitle size"), "${s.subtitleSize} px",
                            s.subtitleSize.toFloat(), 18f..64f) { v ->
                            editRebuild({ it.copy(subtitleSize = v.toInt()) })
                        }
                        NeoSlider(str("背景浓度", "Background opacity"),
                            "${(s.subtitleBg / 255f * 100).toInt()}%", s.subtitleBg.toFloat(),
                            0f..255f) { v -> editRebuild({ it.copy(subtitleBg = v.toInt()) }) }
                        NeoSlider(str("底部边距", "Bottom margin"), "${s.subtitleMargin} px",
                            s.subtitleMargin.toFloat(), 0f..160f) { v ->
                            editRebuild({ it.copy(subtitleMargin = v.toInt()) })
                        }
                        NeoChoice(str("文字颜色", "Text color"), listOf(
                            0xFFFFFF to str("纯白", "White"), 0xFFE066 to str("暖黄", "Warm yellow"),
                            0x7EF7FF to str("青蓝", "Cyan"), 0xFF9EC4 to str("樱粉", "Pink"),
                            0xBDA6FF to str("淡紫", "Lavender"), 0x8AFFC1 to str("薄荷", "Mint")
                        ), s.subtitleColor) { v -> editRebuild({ it.copy(subtitleColor = v) }) }
                        NeoSlider(T.subDelay, "${s.subtitleDelayMs} ms",
                            s.subtitleDelayMs.toFloat(), -5000f..5000f) { v ->
                            edit { it.copy(subtitleDelayMs = v.toLong()) }
                        }
                        Text(T.subTip, color = NeoDim, fontSize = 9.sp,
                            lineHeight = 14.sp, modifier = Modifier.padding(top = 10.dp))
                    }
                }

                // ===== 04 音频 =====
                item {
                    NeoGroup("04", T.audioGroup) {
                        NeoToggle(str("音量增强", "Volume boost"),
                            str("允许音量提升到 200%", "Allow up to 200%"), s.volumeBoost) { v ->
                            edit { it.copy(volumeBoost = v) }
                        }
                        NeoChoice(T.eqPresets,
                            listOf(-1 to str("关闭", "Off")) + eqNames.mapIndexed { i, n -> i to n },
                            s.eqPreset) { v -> edit { it.copy(eqPreset = v, eqCustom = false) } }
                        NeoToggle(str("自定义 EQ", "Custom EQ"),
                            str("10 段频段 + 前置放大", "10 bands + preamp"), s.eqCustom) { v ->
                            edit { it.copy(eqCustom = v) }
                        }
                        if (s.eqCustom) {
                            val parts = s.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                            NeoSlider(T.eqPreamp, "%.1f dB".format(s.eqPreamp),
                                s.eqPreamp, -20f..20f) { v -> edit { it.copy(eqPreamp = v) } }
                            repeat(bandCount) { i ->
                                val cur = parts.getOrElse(i) { 0f }
                                val f = engine.eqBandFreq(i)
                                val label = if (f >= 1000) "%.1f kHz".format(f / 1000f)
                                            else "${f.toInt()} Hz"
                                NeoSlider(label, "%.1f dB".format(cur), cur, -20f..20f) { v ->
                                    val next = MutableList(bandCount) { j -> parts.getOrElse(j) { 0f } }
                                    next[i] = v
                                    edit { it.copy(eqBands = next.joinToString(",")) }
                                }
                            }
                        }
                        NeoSlider(T.audioSync, "${s.audioDelayMs} ms",
                            s.audioDelayMs.toFloat(), -1000f..1000f) { v ->
                            edit { it.copy(audioDelayMs = v.toLong()) }
                        }
                    }
                }

                // ===== 05 画面 =====
                item {
                    NeoGroup("05", T.picture) {
                        NeoChoice(str("默认画面比例", "Default aspect"),
                            AspectMode.entries.map { it.name to it.localizedLabel }, s.aspect) { v ->
                            edit { it.copy(aspect = v) }
                        }
                        NeoSlider(T.zoom, "${"%.2f".format(s.zoom)}×", s.zoom, 0.5f..2f) { v ->
                            edit { it.copy(zoom = v) }
                        }
                        NeoToggle(T.mirrorFlip,
                            str("水平翻转画面，可在播放页快捷切换",
                                "Flip horizontally; toggle in player"), s.mirrorFlip) { v ->
                            edit { it.copy(mirrorFlip = v) }
                        }
                        Text(T.aspectTip, color = NeoDim, fontSize = 9.sp,
                            lineHeight = 14.sp, modifier = Modifier.padding(top = 10.dp))
                    }
                }

                // ===== 06 性能 =====
                item {
                    NeoGroup("06", T.power) {
                        NeoToggle(T.powerSave, T.powerSaveDesc, s.powerSave) { v ->
                            editRebuild({ st -> st.copy(powerSave = v) })
                        }
                        NeoToggle(T.backgroundAudio, T.backgroundAudioDesc,
                            s.backgroundAudioOnly) { v ->
                            edit { it.copy(backgroundAudioOnly = v) }
                        }
                        NeoToggle(T.audioMode,
                            str("所有视频默认只听音频，可在播放页随时切回",
                                "Play all videos audio-only by default"),
                            s.audioOnlyMode) { v -> edit { it.copy(audioOnlyMode = v) } }
                    }
                }

                // v3.38: USB exclusive output (Bit-perfect)
                item {
                    com.duplayer.app.ui.UsbExclusiveSettingsSection(engine)
                }

                // ===== 07 媒体库 =====
                item {
                    NeoGroup("07", T.library) {
                        NeoToggle(
                            str("可访问部分文件和完整访问权限",
                                "Partial files and full file access"),
                            if (fullFileAccess) {
                                str("已开启完整访问，可扫描共享存储中的全部文件",
                                    "Full access on: scan every file in shared storage")
                            } else {
                                str("默认关闭；当前仅访问媒体库部分文件，开启后申请管理全部文件权限",
                                    "Off by default; opens Android all-files access settings")
                            },
                            fullFileAccess
                        ) {
                            val launched = runCatching {
                                fullAccessLauncher.launch(
                                    com.duplayer.app.util.StorageAccess
                                        .allFilesSettingsIntent(storageContext)
                                )
                            }.isSuccess
                            if (!launched) {
                                fullFileAccess = com.duplayer.app.util.StorageAccess
                                    .hasAllFilesAccess()
                                notice = str("无法打开系统权限页，请在系统设置中授予所有文件访问权限",
                                    "Open system settings and allow all-files access")
                            }
                        }
                        NeoHair(NeoLine)
                        NeoToggle(str("包含 0 时长文件", "Include 0-duration files"),
                            str("修复 MKV / AVI / TS 扫不出来的问题",
                                "Fix MKV / AVI / TS missing from library"),
                            s.includeZeroDuration) { v ->
                            edit { it.copy(includeZeroDuration = v) }; onRescan()
                        }
                        NeoToggle(str("扫描补充格式", "Scan extra formats"),
                            str("MediaStore 兜底扫描，补齐系统未识别容器",
                                "Fallback scan for unrecognized containers"),
                            s.scanExtraFormats) { v ->
                            edit { it.copy(scanExtraFormats = v) }; onRescan()
                        }
                        NeoToggle(str("包含隐藏目录", "Include hidden folders"), null,
                            s.scanHiddenFolders) { v ->
                            edit { it.copy(scanHiddenFolders = v) }; onRescan()
                        }
                        NeoToggle(str("隐藏系统内置提示音", "Hide system sounds"),
                            str("过滤铃声/通知音，媒体库更清爽",
                                "Filter ringtones & notifications"),
                            s.hideSystemSounds) { v ->
                            edit { it.copy(hideSystemSounds = v) }; onRescan()
                        }
                        NeoChoice(str("排序方式", "Sort by"),
                            SortMode.entries.mapIndexed { i, m -> i to m.localizedLabel }, s.sortMode) { v ->
                            edit { it.copy(sortMode = v) }; onRescan()
                        }
                        NeoRow(T.scanNow, "$libraryCount ${T.fileUnit}",
                            onClick = { onRescan() })
                    }
                }

                // v3.21：相册浏览 / 在线解析，设置页专属入口
                item {
                    NeoGroup("08", str("扩展功能", "Extras")) {
                        NeoRow(str("浏览本地相册照片", "Browse local photos"),
                            hint = str("四套界面观感各不相同 · 需授予照片权限",
                                "Four distinct designs · needs photo permission"),
                            onClick = { com.duplayer.app.ui.PhotoLauncher.show() })
                        NeoRow(str("解析视频链接", "Resolve video link"),
                            hint = str("在线观看网页视频 · 不支持下载",
                                "Online streaming only · no download"),
                            onClick = { com.duplayer.app.ui.OnlineLauncher.show() })
                    }
                }

                item {
                    Column(Modifier.fillMaxWidth().padding(top = 26.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        NeoHair(NeoLine)
                        Spacer(Modifier.height(18.dp))
                        Text("DU PLAYER", color = NeoText, fontSize = 12.sp,
                            fontWeight = FontWeight.Bold, letterSpacing = 5.sp)
                        Spacer(Modifier.height(6.dp))
                        NeoLabel("v3.21 · libvlc 3.6 · ios ui · android 12+", color = NeoAcid, size = 8.sp)
                        Spacer(Modifier.height(10.dp))
                        Text(I18n.l("本软件由杜奥奇制作编写，仅供于测试学习日常个人使用请勿商用"),
                            fontSize = 9.sp, color = NeoDim, textAlign = TextAlign.Center,
                            lineHeight = 14.sp,
                            modifier = Modifier.padding(horizontal = 20.dp))
                        Spacer(Modifier.height(20.dp))
                    }
                }
            }
        }
    }
}
