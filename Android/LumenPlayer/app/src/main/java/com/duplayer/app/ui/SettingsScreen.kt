package com.duplayer.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import com.duplayer.app.ui.glass.LocalClassicBackdrop
import com.duplayer.app.ui.glass.classicGlass
import com.duplayer.app.ui.liquidglass.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.duplayer.app.data.localizedLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.AspectMode
import com.duplayer.app.data.PlayerSettings
import com.duplayer.app.data.SettingsStore
import com.duplayer.app.data.SortMode
import com.duplayer.app.player.VlcEngine
import kotlinx.coroutines.launch
import com.duplayer.app.ui.glass.GlassRole
import com.duplayer.app.ui.glass.liquidGlass
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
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
    val bandCount = remember { engine.eqBandCount().coerceAtMost(10) }

    LaunchedEffect(Unit) { eqNames = engine.eqPresets() }
    LaunchedEffect(notice) {
        if (notice != null) { kotlinx.coroutines.delay(2200); notice = null }
    }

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
        val gcfg = com.duplayer.app.ui.glass.LocalGlassConfig.current
        val gtier = com.duplayer.app.ui.glass.LocalGlassTier.current
        val glassActive = gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID &&
            com.duplayer.app.ui.glass.GlassCapabilities.canRefract(gtier)
        val wallpaper = rememberLayerBackdrop()
        val body = rememberLayerBackdrop()
        Box(Modifier.matchParentSize().then(if (glassActive) Modifier.layerBackdrop(wallpaper) else Modifier)) {
            AuroraBackground(intensity = s.glowIntensity)
            CustomSkinBackdrop(LocalSkinImage.current)
        }
        CompositionLocalProvider(LocalClassicBackdrop provides if (glassActive) wallpaper else null) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                val bar = if (glassActive) classicGlass(
                    RoundedCornerShape(bottomStart = 26.dp, bottomEnd = 26.dp),
                    rememberCombinedBackdrop(wallpaper, body)
                ) else null
                Surface(color = Color.Black.copy(if (bar != null) 0.08f else 0.72f),
                    modifier = bar ?: Modifier) {
                    Row(
                        Modifier.fillMaxWidth().statusBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.Default.ArrowBack, T.back, tint = Color.White)
                        }
                        Spacer(Modifier.width(4.dp))
                        Column(Modifier.weight(1f)) {
                            Text(T.settings, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                                color = Color.White)
                            Text(T.personalize, fontSize = 10.sp, color = Muted)
                        }
                        if (rebuildHint) {
                            Surface(shape = RoundedCornerShape(10.dp), color = Amber.copy(0.18f),
                                border = BorderStroke(1.dp, Amber.copy(0.5f)),
                                onClick = { engine.rebuild(store.state.value); rebuildHint = false }) {
                                Text(T.applyRebuild, Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    fontSize = 11.sp, color = Amber, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        ) { pad ->
            LazyColumn(
                Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())
                    .then(if (glassActive) Modifier.layerBackdrop(body) else Modifier),
                contentPadding = PaddingValues(16.dp, 12.dp + pad.calculateTopPadding(), 16.dp, 40.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (rebuildHint) {
                    item {
                        Surface(shape = RoundedCornerShape(12.dp), color = Amber.copy(0.1f),
                            border = BorderStroke(1.dp, Amber.copy(0.35f)),
                            modifier = Modifier.fillMaxWidth()) {
                            Text(T.rebuildHint, Modifier.padding(12.dp), fontSize = 11.sp, color = Amber)
                        }
                    }
                }
                if (notice != null) {
                    item {
                        Surface(shape = RoundedCornerShape(12.dp), color = Cyan.copy(0.14f),
                            border = BorderStroke(1.dp, Cyan.copy(0.4f)),
                            modifier = Modifier.fillMaxWidth()) {
                            Text(notice ?: "", Modifier.padding(12.dp), fontSize = 11.sp, color = Cyan)
                        }
                    }
                }

                // ===== 外观与皮肤 =====
                item {
                    GlassCard(T.appearance, Icons.Default.Palette) {
                        // ===== v3.6 新增：切换 App UI（经典界面完整保留，只做手动切换）=====
                        Surface(shape = RoundedCornerShape(12.dp), color = Cyan.copy(0.10f),
                            border = BorderStroke(1.dp, Cyan.copy(0.45f)),
                            modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.AutoAwesome, null, tint = Cyan,
                                        modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(I18n.l("切换 App UI"), fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold, color = Color.White,
                                        modifier = Modifier.weight(1f))
                                    Text(when (s.uiStyle) {
                                        0 -> I18n.l("经典"); 1 -> "NEO"; 2 -> I18n.l("虚幻流体"); else -> "iOS UI"
                                    },
                                        fontSize = 11.sp, color = Cyan,
                                        fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.height(5.dp))
                                Text(I18n.l("NEO / 虚幻流体 / iOS UI 为独立设计的界面，经典界面完整保留。"),
                                    fontSize = 10.sp, color = Muted, lineHeight = 14.sp)
                                Spacer(Modifier.height(9.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf(0 to I18n.l("经典"), 1 to "NEO",
                                        2 to I18n.l("虚幻流体"), 3 to "iOS UI").forEach { (v, name) ->
                                        val on = s.uiStyle == v
                                        Surface(shape = RoundedCornerShape(9.dp),
                                            color = if (on) Cyan else Color.White.copy(0.06f),
                                            border = BorderStroke(1.dp,
                                                if (on) Cyan else Color.White.copy(0.14f)),
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                store.update { it.copy(uiStyle = v) }
                                                notice = when (v) {
                                                    1 -> I18n.l("已切换到 NEO 界面")
                                                    2 -> I18n.l("已切换到虚幻流体界面")
                                                    3 -> I18n.l("已切换到 iOS UI")
                                                    else -> I18n.l("已切换回经典界面")
                                                }
                                            }) {
                                            Text(name, Modifier.padding(vertical = 8.dp),
                                                fontSize = 9.5.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                                color = if (on) Color.Black else Color.White,
                                                fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        Text("${T.skin} (${SKINS.size})", fontSize = 11.sp, color = Cyan,
                            modifier = Modifier.padding(bottom = 8.dp))
                        // ===== 控件材质：iOS 27 液态玻璃（统一权威状态源） =====
                        val gcfg = com.duplayer.app.ui.glass.LocalGlassConfig.current
                        val gtier = com.duplayer.app.ui.glass.LocalGlassTier.current
                        Text(str("控件材质", "Control material"), fontSize = 11.sp, color = Cyan,
                            modifier = Modifier.padding(bottom = 6.dp))
                        val glassSub = if (gtier == com.duplayer.app.ui.glass.GlassTier.TINT)
                            str("当前省电或低内存模式已自动降级，恢复后立即生效", "Auto-degraded in power-save/low-memory; restores automatically")
                        else str("开启后为顶栏、导航、卡片与音频舞台启用实时液态玻璃",
                            "Real-time liquid glass on bars, navigation, cards and audio stage")
                        SwitchRow(str("iOS 27 液态玻璃", "iOS 27 Liquid Glass"),
                            glassSub,
                            gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID) { v ->
                            com.duplayer.app.ui.glass.GlassStateHolder.setMode(
                                if (v) com.duplayer.app.ui.glass.GlassMode.LIQUID
                                else com.duplayer.app.ui.glass.GlassMode.SYSTEM
                            )
                            notice = str("材质切换已生效", "Material applied")
                        }
                        if (gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID) {
                            Text(str("液态玻璃外观", "Liquid Glass Appearance"),
                                fontSize = 11.sp, color = Color.White,
                                modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                            com.duplayer.app.ui.liquidglass.LiquidGlassLookSlider(
                                stored = gcfg.tint,
                                onCommit = { v -> com.duplayer.app.ui.glass.GlassStateHolder.setTint(v) }
                            )
                            SliderRow(str("高光与通透度", "Highlight & translucency"),
                                "${(gcfg.intensity * 100).toInt()}%", gcfg.intensity, 0f..1f) { v ->
                                com.duplayer.app.ui.glass.GlassStateHolder.setIntensity(v)
                            }
                            Surface(shape = RoundedCornerShape(12.dp),
                                color = Color.White.copy(0.06f),
                                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Text(str("预览：顶栏 / 分类胶囊 / 迷你播放条 / 音频舞台与面板",
                                    "Preview: top bar / category capsules / mini player / audio stage & sheets"),
                                    Modifier.padding(12.dp), fontSize = 10.sp, color = Muted)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SKINS.forEach { k ->
                                val selected = s.skinId == k.id && s.customSkinPath.isEmpty()
                                Column(horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.width(62.dp).clickable {
                                        store.update { it.copy(skinId = k.id, customSkinPath = "") }
                                    }) {
                                    Box(
                                        Modifier.size(52.dp).clip(RoundedCornerShape(14.dp))
                                            .background(Brush.linearGradient(listOf(k.secondary, k.primary, k.accent)))
                                            .border(if (selected) 2.dp else 1.dp,
                                                if (selected) Color.White else Color.White.copy(0.15f),
                                                RoundedCornerShape(14.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (selected) Icon(Icons.Default.Check, null,
                                            tint = Color.White, modifier = Modifier.size(22.dp))
                                    }
                                    Spacer(Modifier.height(5.dp))
                                    Text(str(k.zh, k.en).split(" · ").first(), fontSize = 9.sp,
                                        color = if (selected) Cyan else Muted,
                                        maxLines = 1)
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(T.customSkin, fontSize = 11.sp, color = Cyan)
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { skinPicker.launch(arrayOf("image/*")) },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Violet)) {
                                Icon(Icons.Default.Image, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(T.pickImage, fontSize = 11.sp)
                            }
                            OutlinedButton(onClick = {
                                val p = s.customSkinPath
                                if (p.isNotEmpty()) runCatching { File(p).delete() }
                                store.restoreAppearance()
                                notice = T.restored
                            }, modifier = Modifier.weight(1f)) {
                                Text(T.restoreDefault, fontSize = 11.sp, color = Color.White)
                            }
                        }
                        if (s.customSkinPath.isNotEmpty()) {
                            Text(str("当前：自定义图片皮肤", "Current: custom image skin"),
                                fontSize = 10.sp, color = Green,
                                modifier = Modifier.padding(top = 6.dp))
                        }
                        Spacer(Modifier.height(8.dp))
                        // 独立菜单按键：一键切换情人节皮肤 + 打开表白信，返回即回正常播放器
                        Surface(shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF6A1B4A).copy(0.55f),
                            border = BorderStroke(1.dp, Pink.copy(0.6f)),
                            modifier = Modifier.fillMaxWidth().clickable {
                                store.update { it.copy(skinId = 10, customSkinPath = "") }
                                onValentine()
                            }) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("♥", fontSize = 20.sp, color = Pink)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(str("情人节皮肤 · 玫瑰信", "Valentine skin · Rose letter"),
                                        fontSize = 13.sp, color = Color.White,
                                        fontWeight = FontWeight.Bold)
                                    Text(str("一键切换并打开表白信，返回即回播放器",
                                        "Switch skin and open the letter"),
                                        fontSize = 10.sp, color = Muted)
                                }
                                Icon(Icons.Default.Favorite, null, tint = Pink)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        ChoiceRow(T.languageName,
                            Lang.options(), s.language) { v ->
                            store.update { it.copy(language = v) }
                        }
                        ChoiceRow(T.layout,
                            LibraryLayout.entries.map { it.ordinal to it.label }, s.layoutMode) { v ->
                            store.update { it.copy(layoutMode = v) }
                        }
                        SliderRow(T.glow, "${(s.glowIntensity * 100).toInt()}%",
                            s.glowIntensity, 0f..1.5f) { v -> edit { it.copy(glowIntensity = v) } }
                        ChoiceRow(T.grid, listOf(0 to str("自动", "Auto"), 2 to "2", 3 to "3",
                            4 to "4", 5 to "5"), s.gridColumns) { v ->
                            edit { it.copy(gridColumns = v) }
                        }
                        ChoiceRow(T.defaultTab, listOf(0 to T.all, 1 to T.video, 2 to T.audio),
                            s.defaultTab) { v -> edit { it.copy(defaultTab = v) } }
                        SwitchRow(T.showSize, null, s.showFileSize) { v ->
                            edit { it.copy(showFileSize = v) }
                        }
                    }
                }

                // ===== 性能与省电 =====
                item {
                    GlassCard(T.power, Icons.Default.Bolt) {
                        SwitchRow(T.powerSave, T.powerSaveDesc, s.powerSave) { v ->
                            editRebuild({ st -> st.copy(powerSave = v) })
                        }
                        SwitchRow(T.backgroundAudio, T.backgroundAudioDesc,
                            s.backgroundAudioOnly) { v ->
                            edit { it.copy(backgroundAudioOnly = v) }
                        }
                        SwitchRow(T.audioMode,
                            str("所有视频默认只听音频，可在播放页随时切回",
                                "Play all videos audio-only by default; switch back in player"),
                            s.audioOnlyMode) { v ->
                            edit { it.copy(audioOnlyMode = v) }
                        }
                        Text(str("后台自动停止画面解码、降低解码线程与进度轮询频率，减少内存占用与发热。",
                                "Stops video decoding in background and lowers decoder threads / polling to reduce memory and heat."),
                            fontSize = 10.sp, color = Muted, modifier = Modifier.padding(top = 6.dp))
                    }
                }

                // v3.38: USB exclusive output (Bit-perfect)
                item {
                    UsbExclusiveSettingsSection(engine)
                }

                item {
                    GlassCard(T.decPerf, Icons.Default.Memory) {
                        SwitchRow(str("硬件解码优先", "Hardware decoding first"),
                            str("本片固定走 MediaCodec，播放中不再换解码方式",
                                "Fixed to MediaCodec for this session, no mid-playback switch"),
                            s.hardwareDecode) { v -> editRebuild({ st -> st.copy(hardwareDecode = v) }) }
                        SwitchRow(str("强制软件解码", "Force software decoding"),
                            str("兼容最好、耗电更高，适合冷门编码",
                                "Best compatibility, higher power usage"),
                            s.forceSoftware) { v -> editRebuild({ it.copy(forceSoftware = v) }) }
                        ChoiceRow(str("自定义选择解码", "Custom decoder"),
                            listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"), 2 to str("Turbo 直出", "Turbo direct")),
                            s.decodeMode) { v -> edit { it.copy(decodeMode = v) } }
                        Text(str("Turbo 直出：绕开 libVLC，用 MediaCodec 零拷贝直出，专治超高码率卡顿",
                                "Turbo: bypass libVLC, MediaCodec direct output for very high bitrate"),
                            fontSize = 9.sp, color = Muted, modifier = Modifier.padding(bottom = 2.dp))
                        Text(str("选哪个就整片用哪个：播放中不会按码率/丢帧自动切换（Turbo 起播不支持时只降级一次）",
                                "The chosen decoder stays for the whole session; no bitrate-driven switching"),
                            fontSize = 9.sp, color = Muted, modifier = Modifier.padding(bottom = 6.dp))
                        // v3.17：硬件加速四档（真正写进 libVLC 的 avcodec-hw / mediacodec-dr）
                        ChoiceRow(str("硬件加速", "Hardware acceleration"),
                            listOf(
                                0 to str("自动", "Auto"),
                                1 to str("禁用", "Off"),
                                2 to str("解码加速", "Decode"),
                                3 to str("完全加速", "Full")
                            ),
                            s.hwAccelLevel) { v ->
                            editRebuild({ it.copy(hwAccelLevel = v) })
                        }
                        Text(
                            when (s.hwAccelLevel) {
                                1 -> str("已强制软件解码（avcodec-hw=none）：兼容性最好，4K 高码率会更吃 CPU。",
                                        "Software decoding forced (avcodec-hw=none): best compatibility, higher CPU.")
                                2 -> str("MediaCodec 解码，关闭 Direct Rendering（mediacodec-dr=0）：兼容性与性能折中。",
                                        "MediaCodec decode with Direct Rendering off (mediacodec-dr=0).")
                                3 -> str("MediaCodec + Direct Rendering：零拷贝直出，最省电、延迟最低。",
                                        "MediaCodec + Direct Rendering: zero-copy output, lowest power and latency.")
                                else -> str("交给 libVLC 按片源自动选择硬解或软解。",
                                        "Let libVLC pick hardware or software per stream.")
                            },
                            fontSize = 9.sp, color = Muted, modifier = Modifier.padding(bottom = 6.dp)
                        )
                        Text(str("以上四档作用于「硬件解码 / 软件解码」内核；Turbo 直出固定使用 MediaCodec→Surface 零拷贝。",
                                "These levels apply to the Hardware/Software kernels; Turbo always uses MediaCodec→Surface."),
                            fontSize = 9.sp, color = Muted, modifier = Modifier.padding(bottom = 6.dp))
                        SwitchRow(str("跳过环路滤波", "Skip loop filter"),
                            str("低配设备可提升高码率流畅度", "Improve high-bitrate playback"),
                            s.skipLoopFilter) { v -> editRebuild({ it.copy(skipLoopFilter = v) }) }
                        ChoiceRow(str("解码线程", "Decoder threads"),
                            listOf(0 to str("自动", "Auto"), 2 to "2", 4 to "4", 8 to "8"),
                            s.decoderThreads) { v -> editRebuild({ it.copy(decoderThreads = v) }) }
                        ChoiceRow(str("缓冲时长", "Buffer"),
                            listOf(100 to "100 ms", 300 to "300 ms", 800 to "800 ms", 1500 to "1500 ms"),
                            s.cacheMs) { v -> editRebuild({ it.copy(cacheMs = v) }) }
                        Text(T.engineLine, fontSize = 10.sp, color = Muted,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }

                item {
                    GlassCard(T.playback, Icons.Default.PlayCircleFilled) {
                        ChoiceRow(str("默认倍速", "Default speed"),
                            listOf(0.5f to "0.5×", 0.75f to "0.75×", 1f to "1.0×",
                                1.25f to "1.25×", 1.5f to "1.5×", 2f to "2.0×"),
                            s.defaultSpeed) { v -> edit { it.copy(defaultSpeed = v) } }
                        SwitchRow(str("自动连播", "Auto play next"),
                            str("播完自动播放下一个", "Play next when finished"), s.autoNext) { v ->
                            edit { it.copy(autoNext = v) }
                        }
                        ChoiceRow(str("循环模式", "Repeat mode"),
                            listOf(0 to str("列表循环", "Loop all"),
                                1 to str("单文件循环", "Repeat one"),
                                2 to str("不循环", "No repeat")), s.repeatMode) { v ->
                            edit { it.copy(repeatMode = v) }
                        }
                        SwitchRow(str("记忆播放位置", "Resume playback"),
                            str("下次打开从上次位置继续", "Continue from last position"),
                            s.resumePlayback) { v -> edit { it.copy(resumePlayback = v) } }
                        SwitchRow(str("返回桌面自动小窗", "Auto PiP on Home"),
                            str("按 Home 键进入画中画继续播放", "Enter PiP when pressing Home"),
                            s.autoPip) { v -> edit { it.copy(autoPip = v) } }
                        SwitchRow(str("播放时保持屏幕常亮", "Keep screen on"), null,
                            s.keepScreenOn) { v -> edit { it.copy(keepScreenOn = v) } }
                        ChoiceRow(str("跳过片头", "Skip intro"),
                            listOf(0 to str("不跳过", "Off"), 5 to "5 s", 10 to "10 s",
                                30 to "30 s", 60 to "60 s", 90 to "90 s"), s.skipIntroSec) { v ->
                            edit { it.copy(skipIntroSec = v) }
                        }
                        ChoiceRow(T.sleepTimer,
                            listOf(0 to str("关闭", "Off"), 15 to "15 min", 30 to "30 min",
                                45 to "45 min", 60 to "60 min", 90 to "90 min"), s.sleepTimerMin) { v ->
                            edit { it.copy(sleepTimerMin = v) }
                        }
                        ClickRow(str("历史记录", "Playback history"),
                            I18n.l("${com.duplayer.app.data.PlayHistory.count()} 条")) {
                            com.duplayer.app.ui.HistoryLauncher.show()
                        }
                        ClickRow(T.clearPositions, str("含历史记录", "incl. history")) {
                            store.clearAllPositions()
                            com.duplayer.app.data.PlayHistory.clear()
                        }
                    }
                }

                item {
                    GlassCard(T.subGroup, Icons.Default.Subtitles) {
                        SwitchRow(T.enableSub, null, s.subtitleEnabled) { v ->
                            edit { it.copy(subtitleEnabled = v) }
                        }
                        SwitchRow(str("自动匹配同名字幕", "Auto-match subtitles"),
                            str("扫描 SRT / ASS / SSA / VTT 并按文件名匹配",
                                "Match SRT / ASS / SSA / VTT by filename"),
                            s.subtitleAutoMatch) { v -> edit { it.copy(subtitleAutoMatch = v) } }
                        SliderRow(str("字幕字号", "Subtitle size"), "${s.subtitleSize} px",
                            s.subtitleSize.toFloat(), 18f..64f) { v ->
                            editRebuild({ it.copy(subtitleSize = v.toInt()) })
                        }
                        SliderRow(str("背景浓度", "Background opacity"),
                            "${(s.subtitleBg / 255f * 100).toInt()}%", s.subtitleBg.toFloat(),
                            0f..255f) { v -> editRebuild({ it.copy(subtitleBg = v.toInt()) }) }
                        SliderRow(str("底部边距", "Bottom margin"), "${s.subtitleMargin} px",
                            s.subtitleMargin.toFloat(), 0f..160f) { v ->
                            editRebuild({ it.copy(subtitleMargin = v.toInt()) })
                        }
                        ChoiceRow(str("文字颜色", "Text color"), listOf(
                            0xFFFFFF to str("纯白", "White"), 0xFFE066 to str("暖黄", "Warm yellow"),
                            0x7EF7FF to str("青蓝", "Cyan"), 0xFF9EC4 to str("樱粉", "Pink"),
                            0xBDA6FF to str("淡紫", "Lavender"), 0x8AFFC1 to str("薄荷", "Mint")
                        ), s.subtitleColor) { v -> editRebuild({ it.copy(subtitleColor = v) }) }
                        SliderRow(T.subDelay, "${s.subtitleDelayMs} ms",
                            s.subtitleDelayMs.toFloat(), -5000f..5000f) { v ->
                            edit { it.copy(subtitleDelayMs = v.toLong()) }
                        }
                        Text(T.subTip, fontSize = 10.sp, color = Muted,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }

                item {
                    GlassCard(T.audioGroup, Icons.Default.GraphicEq) {
                        SwitchRow(str("音量增强", "Volume boost"),
                            str("允许音量提升到 200%", "Allow up to 200%"), s.volumeBoost) { v ->
                            edit { it.copy(volumeBoost = v) }
                        }
                        ChoiceRow(T.eqPresets,
                            listOf(-1 to str("关闭", "Off")) + eqNames.mapIndexed { i, n -> i to n },
                            s.eqPreset) { v -> edit { it.copy(eqPreset = v, eqCustom = false) } }
                        SwitchRow(str("自定义 EQ", "Custom EQ"),
                            str("10 段频段 + 前置放大", "10 bands + preamp"), s.eqCustom) { v ->
                            edit { it.copy(eqCustom = v) }
                        }
                        if (s.eqCustom) {
                            val parts = s.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                            SliderRow(T.eqPreamp, "%.1f dB".format(s.eqPreamp),
                                s.eqPreamp, -20f..20f) { v -> edit { it.copy(eqPreamp = v) } }
                            repeat(bandCount) { i ->
                                val cur = parts.getOrElse(i) { 0f }
                                val f = engine.eqBandFreq(i)
                                val label = if (f >= 1000) "%.1f kHz".format(f / 1000f)
                                            else "${f.toInt()} Hz"
                                SliderRow(label, "%.1f dB".format(cur), cur, -20f..20f) { v ->
                                    val next = MutableList(bandCount) { j -> parts.getOrElse(j) { 0f } }
                                    next[i] = v
                                    edit { it.copy(eqBands = next.joinToString(",")) }
                                }
                            }
                        }
                        SliderRow(T.audioSync, "${s.audioDelayMs} ms",
                            s.audioDelayMs.toFloat(), -1000f..1000f) { v ->
                            edit { it.copy(audioDelayMs = v.toLong()) }
                        }
                    }
                }

                item {
                    GlassCard(T.picture, Icons.Default.AspectRatio) {
                        ChoiceRow(str("默认画面比例", "Default aspect"),
                            AspectMode.entries.map { it.name to it.localizedLabel }, s.aspect) { v ->
                            edit { it.copy(aspect = v) }
                        }
                        SliderRow(T.zoom, "${"%.2f".format(s.zoom)}×", s.zoom, 0.5f..2f) { v ->
                            edit { it.copy(zoom = v) }
                        }
                        SwitchRow(T.mirrorFlip,
                            str("水平翻转画面，可在播放页快捷切换",
                                "Flip horizontally; toggle in player"), s.mirrorFlip) { v ->
                            edit { it.copy(mirrorFlip = v) }
                        }
                        Text(T.aspectTip, fontSize = 10.sp, color = Muted,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }

                item {
                    GlassCard(T.library, Icons.Default.Folder) {
                        SwitchRow(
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
                        Spacer(Modifier.height(4.dp))
                        SwitchRow(str("包含 0 时长文件", "Include 0-duration files"),
                            str("修复 MKV / AVI / TS 扫不出来的问题",
                                "Fix MKV / AVI / TS missing from library"),
                            s.includeZeroDuration) { v -> edit { it.copy(includeZeroDuration = v) }; onRescan() }
                        SwitchRow(str("扫描补充格式", "Scan extra formats"),
                            str("MediaStore 兜底扫描，补齐系统未识别容器",
                                "Fallback scan for unrecognized containers"),
                            s.scanExtraFormats) { v -> edit { it.copy(scanExtraFormats = v) }; onRescan() }
                        SwitchRow(str("包含隐藏目录", "Include hidden folders"), null,
                            s.scanHiddenFolders) { v -> edit { it.copy(scanHiddenFolders = v) }; onRescan() }
                        SwitchRow(str("隐藏系统内置提示音", "Hide system sounds"),
                            str("过滤铃声/通知音，媒体库更清爽", "Filter ringtones & notifications"),
                            s.hideSystemSounds) { v -> edit { it.copy(hideSystemSounds = v) }; onRescan() }
                        ChoiceRow(str("排序方式", "Sort by"),
                            SortMode.entries.mapIndexed { i, m -> i to m.localizedLabel }, s.sortMode) { v ->
                            edit { it.copy(sortMode = v) }
                        }
                        ClickRow(T.scanNow, "$libraryCount ${T.fileUnit}") { onRescan() }
                    }
                }

                // v3.17：照片 / 视频 / 音频 权限可手动开关
                item { PermissionCard() }

                // v3.21：专属功能入口只放在设置里，主 UI 首页不出现
                item {
                    GlassCard(I18n.l("扩展功能"), Icons.Default.AutoAwesome) {
                        ClickRow(I18n.l("浏览本地相册照片"), I18n.l("照片权限"),
                            onClick = { com.duplayer.app.ui.PhotoLauncher.show() })
                        ClickRow(I18n.l("解析视频链接"), I18n.l("仅在线观看"),
                            onClick = { com.duplayer.app.ui.OnlineLauncher.show() })
                    }
                }

                item {
                    Column(Modifier.fillMaxWidth().padding(vertical = 18.dp)
                        .clickable { com.duplayer.app.ui.AboutLauncher.show() },
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        // v3.11：设置页「关于」入口换成 App 应用图标（46dp，与原来的圆标完全同尺寸）
                        androidx.compose.foundation.Image(
                            painter = androidx.compose.ui.res.painterResource(
                                com.duplayer.app.R.drawable.ic_brand),
                            contentDescription = null,
                            modifier = Modifier.size(46.dp)
                                .clip(RoundedCornerShape(14.dp))
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(T.about, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            color = Color.White)
                        Text("v3.21 · LibVLC 3.6 + Turbo · iOS UI · Android 12+", fontSize = 10.sp, color = Muted)
                        Spacer(Modifier.height(10.dp))
                        Text(I18n.l("本软件由杜奥奇制作编写，仅供于测试学习日常个人使用请勿商用"),
                            fontSize = 10.sp, color = Muted,
                            modifier = Modifier.padding(horizontal = 24.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        Spacer(Modifier.height(6.dp))
                        Text(I18n.l("点击查看完整说明 · 技术框架 · 开源许可"), fontSize = 9.sp,
                            color = Cyan.copy(alpha = 0.85f))
                        Spacer(Modifier.height(8.dp))
                        Text(I18n.l("媒体元数据由 MediaInfo 解析 · BSD-2-Clause\nCopyright (c) MediaArea.net SARL"),
                            fontSize = 9.sp, color = Muted.copy(alpha = 0.8f),
                            lineHeight = 13.sp,
                            modifier = Modifier.padding(horizontal = 24.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
        }
        }
    }
}
