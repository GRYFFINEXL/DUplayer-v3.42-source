@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)
package com.duplayer.app.ui.ios

import com.duplayer.app.ui.I18n
import com.duplayer.app.data.localizedLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.R
import com.duplayer.app.data.*
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.*
import com.duplayer.app.util.StorageAccess
// v3.41：设置页液态玻璃外观滑杆与 48dp 玻璃返回按钮
import com.duplayer.app.ui.glass.GlassTier
import com.duplayer.app.ui.liquidglass.LiquidGlassIconButton
import com.duplayer.app.ui.liquidglass.LiquidGlassLookSlider
import com.duplayer.app.ui.liquidglass.LocalLiquidGlassEnabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * iOS UI · 设置页（v3.22 全新「玻璃控制台」排版）。
 * 不再是经典页那种一路到底的 insetGrouped 分组长列表：
 * 两列玻璃 tile 网格作为控制台首页，点任一 tile 才浮出该域的半屏玻璃详情面板。
 * 每一个开关 / 选项 / 入口与取值都原样保留，写入的仍是同一份 PlayerSettings，
 * 调用的仍是同一个 VlcEngine.updateSettings()。
 */
@Composable
fun IosSettingsScreen(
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
        if (notice != null) { delay(2200); notice = null }
    }

    val storageContext = LocalContext.current
    var fullFileAccess by remember { mutableStateOf(StorageAccess.hasAllFilesAccess()) }
    val fullAccessLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        fullFileAccess = StorageAccess.hasAllFilesAccess()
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

    val gcfg = com.duplayer.app.ui.glass.LocalGlassConfig.current
    val gtier = com.duplayer.app.ui.glass.LocalGlassTier.current

    fun edit(block: (PlayerSettings) -> PlayerSettings) {
        store.update(block)
        engine.updateSettings(store.state.value)
    }
    fun editRebuild(block: (PlayerSettings) -> PlayerSettings) {
        store.update(block)
        rebuildHint = true
    }


    IosBackground {
        var domain by remember { mutableStateOf<Int?>(null) }
        val domains = listOf(
            ConsoleDomain(str("界面", "Interface"), str("皮肤 · 液态玻璃", "Skin · Liquid Glass"),
                Icons.Default.Palette, IosBlue),
            ConsoleDomain(T.power, str("硬件加速 · 省电", "Acceleration · Power"),
                Icons.Default.Speed, IosGreen),
            ConsoleDomain(T.decPerf, str("解码内核 · 缓存", "Kernel · Cache"),
                Icons.Default.Tune, IosIndigo),
            ConsoleDomain(T.playback, str("循环 · 速度 · 手势", "Loop · Speed · Gestures"),
                Icons.Default.PlayArrow, IosOrange),
            ConsoleDomain(T.subGroup, str("外挂字幕 · 样式", "Subtitles · Style"),
                Icons.Default.ClosedCaption, IosTeal),
            ConsoleDomain(T.audioGroup, str("EQ · 音量 · 音轨", "EQ · Volume · Tracks"),
                Icons.Default.Audiotrack, IosPink),
            ConsoleDomain(T.picture, str("比例 · 缩放 · 镜像", "Aspect · Zoom · Mirror"),
                Icons.Default.AspectRatio, IosBlue),
            ConsoleDomain(T.library, str("扫描 · 排序 · 过滤", "Scan · Sort · Filter"),
                Icons.Default.Folder, IosGreen),
            ConsoleDomain(str("系统权限", "System permissions"), str("存储访问", "Storage access"),
                Icons.Default.Lock, IosOrange),
            ConsoleDomain(T.about, "v3.33 · LibVLC 3.6",
                Icons.Default.Info, IosIndigo),
            ConsoleDomain(str("浏览本地相册照片", "Local photos"),
                str("专属相册 · 玻璃舞台", "Glass gallery"),
                Icons.Default.PhotoLibrary, IosPink),
            ConsoleDomain(str("解析视频链接", "Resolve link"),
                str("在线观看 · 不下载", "Streaming only"),
                Icons.Default.Link, IosTeal)
        )

        // v3.41：内容层采样由 IosGlassRoot 统一负责，这里只保留原「顶栏浮于内容」的排版语义
        val underlap = LocalLiquidGlassEnabled.current
        var headerPx by remember { mutableStateOf(0) }
        val headerDp = with(androidx.compose.ui.platform.LocalDensity.current) { headerPx.toDp() }
        val domainTitle: @Composable () -> Unit = {
                Row(Modifier.fillMaxWidth().padding(horizontal = if (underlap) 4.dp else 22.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(str("设置域", "Domains"), fontSize = 15.sp,
                        fontWeight = FontWeight.Bold, color = IosLabel)
                    Spacer(Modifier.weight(1f))
                    Text("${domains.size}", fontSize = 10.sp, color = IosBlue)
                }
        }

        Box(Modifier.fillMaxSize()) {
            // ② 两列玻璃 tile 网格；可折射时从顶栏下方滚过
            Column(
                Modifier.fillMaxSize().navigationBarsPadding()
                    .padding(top = if (underlap) 0.dp else headerDp)
                    .verticalScroll(rememberScrollState())
                    .padding(top = if (underlap) headerDp else 0.dp)
                    .padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (underlap) domainTitle()
                for (row in 0 until (domains.size + 1) / 2) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val a = row * 2
                        Box(Modifier.weight(1f)) {
                            ConsoleTile(domains[a], a) { domain = a }
                        }
                        if (a + 1 < domains.size) {
                            Box(Modifier.weight(1f)) {
                                ConsoleTile(domains[a + 1], a + 1) { domain = a + 1 }
                            }
                        } else Spacer(Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

        }

        // 顶栏与详情面板画在内容层之外：内容从玻璃下方流过，且不会递归采样自己
        IosGlassOverlay("settings") {
            Column(Modifier.fillMaxWidth().onSizeChanged { headerPx = it.height }.statusBarsPadding()) {
                    // ① 浮动玻璃控制台头，替代 large-title 导航栏
                    IosGlassBox(
                        role = IosGlassRole.Capsule,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp)
                            .height(56.dp),
                        alphaScale = 0.95f
                    ) {
                        Row(Modifier.fillMaxSize().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            val bd = LocalIosOverlayBackdrop.current ?: iosControlBackdrop()
                            if (bd != null) {
                                LiquidGlassIconButton(
                                    backdrop = bd,
                                    imageVector = Icons.Default.ArrowBack,
                                    tint = IosBlue,
                                    modifier = Modifier.size(44.dp),
                                    onClick = onBack
                                )
                            } else {
                                Box(Modifier.size(38.dp).iosGlass(IosGlassRole.Disc, alphaScale = 0.9f)
                                    .clickable { onBack() }, contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.ArrowBack, str("返回", "Back"), tint = IosBlue,
                                        modifier = Modifier.size(18.dp))
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(str("控制台", "Console"), fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold, color = IosLabel)
                                Text(T.personalize, fontSize = 9.sp, color = IosSecondaryLabel)
                            }
                            if (rebuildHint) {
                                Box(Modifier.iosGlass(IosGlassRole.Chip, tint = IosOrange,
                                    alphaScale = 1.2f).clickable {
                                    engine.rebuild(store.state.value)
                                    rebuildHint = false
                                }.padding(horizontal = 12.dp, vertical = 7.dp)) {
                                    Text(T.applyRebuild, color = IosOrange, fontSize = 10.sp)
                                }
                            }
                        }
                    }

                if (rebuildHint) IosNotice(T.rebuildHint, IosOrange)
                if (notice != null) IosNotice(notice ?: "", IosBlue)
                if (!underlap) domainTitle()
            }

            if (domain != null) androidx.activity.compose.BackHandler { domain = null }

            // ③ 半屏玻璃详情面板：点 tile 才浮出，域内容仍是原来那批控件
            AnimatedVisibility(
                visible = domain != null,
                enter = fadeIn() + slideInVertically { it / 3 },
                exit = fadeOut() + slideOutVertically { it / 3 },
                modifier = Modifier.fillMaxSize()
            ) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(0.36f))
                        .clickable { domain = null })
                    Box(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .fillMaxHeight(0.88f)
                            .pointerInput(Unit) { detectTapGestures { } }
                    ) {
                        // v3.41：弹出面板统一走 GlassSheetSurface（采样「背景+内容」+ 遮罩）
                        com.duplayer.app.ui.liquidglass.GlassSheetSurface(
                            modifier = Modifier.fillMaxSize()
                        ) {
                            androidx.compose.runtime.CompositionLocalProvider(LocalIosSurfaceBackdrop provides null) {
                            Column(Modifier.fillMaxSize()) {
                                Box(Modifier.align(Alignment.CenterHorizontally)
                                    .padding(top = 10.dp, bottom = 4.dp)
                                    .size(width = 40.dp, height = 4.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(IosSeparator.copy(0.7f)))
                                val idx = domain ?: 0
                                val meta = domains.getOrElse(idx) { domains[0] }
                                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(34.dp)
                                        .iosGlass(IosGlassRole.Disc, tint = meta.color,
                                            alphaScale = 1.2f),
                                        contentAlignment = Alignment.Center) {
                                        Icon(meta.icon, null, tint = meta.color,
                                            modifier = Modifier.size(17.dp))
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Text(meta.name, fontSize = 17.sp,
                                        fontWeight = FontWeight.Bold, color = IosLabel,
                                        modifier = Modifier.weight(1f))
                                    Box(Modifier.size(32.dp)
                                        .iosGlass(IosGlassRole.Disc, alphaScale = 0.9f)
                                        .clickable { domain = null },
                                        contentAlignment = Alignment.Center) {
                                        Icon(Icons.Default.Close, str("关闭", "Close"),
                                            tint = IosSecondaryLabel,
                                            modifier = Modifier.size(16.dp))
                                    }
                                }
                                Column(
                                    Modifier.fillMaxSize()
                                        .verticalScroll(rememberScrollState())
                                        .padding(bottom = 28.dp)
                                ) {
                // ===== 00 界面 =====
                if (domain == 0) {
                    IosGroup(header = str("界面", "Interface")) {
                        IosChoice(
                            title = str("切换 App UI", "Switch App UI"),
                            subtitle = str("四套界面共用同一播放引擎与媒体库", "Four designs share one engine and library"),
                            options = listOf(
                                0 to str("经典 · 原版界面", "Classic · original"),
                                1 to str("NEO · 未来感界面", "NEO · futuristic"),
                                2 to str("虚幻流体 · 光效界面", "Phantom Fluid · liquid light"),
                                3 to str("iOS UI · SwiftUI 风格", "iOS UI · SwiftUI style")
                            ),
                            selected = s.uiStyle.coerceIn(0, 3),
                            onSelect = { v ->
                                store.update { it.copy(uiStyle = v) }
                                notice = when (v) {
                                    1 -> str("已切换到 NEO 界面", "NEO UI applied")
                                    2 -> str("已切换到虚幻流体界面", "Phantom Fluid UI applied")
                                    3 -> str("已切换到 iOS UI", "iOS UI applied")
                                    else -> str("已切换回经典界面", "Classic UI applied")
                                }
                            }
                        )
                        Text("${T.skin} (${SKINS.size})", fontSize = 11.sp, color = IosBlue,
                            modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 8.dp))
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            SKINS.forEach { k ->
                                val selected = s.skinId == k.id && s.customSkinPath.isEmpty()
                                Column(horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.width(62.dp).clickable {
                                        store.update { it.copy(skinId = k.id, customSkinPath = "") }
                                    }) {
                                    Box(
                                        Modifier.size(52.dp).clip(RoundedCornerShape(14.dp))
                                            .background(Brush.linearGradient(listOf(k.secondary, k.primary, k.accent)))
                                            .background(if (selected) Color.White.copy(0.08f) else Color.Transparent),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (selected) Icon(Icons.Default.Check, null,
                                            tint = Color.White, modifier = Modifier.size(22.dp))
                                    }
                                    Spacer(Modifier.height(5.dp))
                                    Text(str(k.zh, k.en).split(" · ").first(), fontSize = 9.sp,
                                        color = if (selected) IosBlue else IosSecondaryLabel,
                                        maxLines = 1)
                                }
                            }
                        }
                        IosRow(
                            title = T.customSkin,
                            value = if (s.customSkinPath.isEmpty()) "" else str("已设置", "Set"),
                            onClick = { skinPicker.launch(arrayOf("image/*")) }
                        )
                        IosRow(
                            title = T.restoreDefault,
                            onClick = {
                                val p = s.customSkinPath
                                if (p.isNotEmpty()) runCatching { File(p).delete() }
                                store.restoreAppearance()
                                notice = T.restored
                            }
                        )
                        val glassHint = if (gtier == GlassTier.TINT)
                            str("当前设备处于省电或低内存模式，已自动降级为半透明材质", "Power-save or low-memory active; degraded safely until restored")
                        else str("开启后全界面玻璃材质增强：磨砂折射、边缘色散与高光", "Enhance glass across every screen: refraction, dispersion and highlights")
                        IosToggle(
                            title = str("启用液态玻璃", "Enable Liquid Glass"),
                            subtitle = glassHint,
                            checked = gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID,
                            onChange = { v ->
                                com.duplayer.app.ui.glass.GlassStateHolder.setMode(
                                    if (v) com.duplayer.app.ui.glass.GlassMode.LIQUID
                                    else com.duplayer.app.ui.glass.GlassMode.SYSTEM
                                )
                                notice = str("材质切换已生效", "Material applied")
                            }
                        )
                        if (gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID) {
                            // v3.41：液态玻璃外观（清澈端少模糊薄遮罩，着色端多模糊厚遮罩，中间默认）
                            Text(str("液态玻璃外观", "Liquid Glass Appearance"),
                                fontSize = 13.sp, color = IosLabel,
                                modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 2.dp))
                            LiquidGlassLookSlider(
                                stored = gcfg.tint,
                                onCommit = { v -> com.duplayer.app.ui.glass.GlassStateHolder.setTint(v) }
                            )
                            IosSliderRow(
                                title = str("高光与通透度", "Highlight & translucency"),
                                valueText = "${(gcfg.intensity * 100).toInt()}%",
                                value = gcfg.intensity,
                                range = 0f..1f,
                                onChange = { v -> com.duplayer.app.ui.glass.GlassStateHolder.setIntensity(v) }
                            )
                        }
                        IosRow(
                            title = str("情人节皮肤 · 玫瑰信", "Valentine skin · Rose letter"),
                            subtitle = str("一键切换并打开表白信，返回即回播放器", "Switch skin and open the letter"),
                            onClick = {
                                store.update { it.copy(skinId = 10, customSkinPath = "") }
                                onValentine()
                            }
                        )
                        IosChoice(T.languageName, Lang.options(),
                            s.language) { v -> store.update { it.copy(language = v) } }
                        IosChoice(T.layout, LibraryLayout.entries.map { it.ordinal to it.label },
                            s.layoutMode) { v -> store.update { it.copy(layoutMode = v) } }
                        IosSliderRow(T.glow, "${(s.glowIntensity * 100).toInt()}%",
                            s.glowIntensity, 0f..1.5f) { v -> edit { it.copy(glowIntensity = v) } }
                        IosChoice(T.grid, listOf(0 to str("自动", "Auto"), 2 to "2", 3 to "3",
                            4 to "4", 5 to "5"), s.gridColumns) { v -> edit { it.copy(gridColumns = v) } }
                        IosChoice(T.defaultTab, listOf(0 to T.all, 1 to T.video, 2 to T.audio),
                            s.defaultTab) { v -> edit { it.copy(defaultTab = v) } }
                        IosToggle(T.showSize, null, s.showFileSize,
                            onChange = { v -> edit { it.copy(showFileSize = v) } }, divider = false)
                    }
                }

                // ===== 01 性能与省电 =====
                if (domain == 1) {
                    IosGroup(header = T.power,
                        footer = str("后台自动停止画面解码、降低解码线程与进度轮询频率，减少内存占用与发热。",
                            "Stops video decoding in background and lowers polling to reduce heat.")) {
                        IosToggle(T.powerSave, T.powerSaveDesc, s.powerSave) { v ->
                            editRebuild { it.copy(powerSave = v) }
                        }
                        IosToggle(T.backgroundAudio, T.backgroundAudioDesc,
                            s.backgroundAudioOnly) { v -> edit { it.copy(backgroundAudioOnly = v) } }
                        IosToggle(T.audioMode,
                            str("所有视频默认只听音频，可在播放页随时切回", "Play all videos audio-only by default"),
                            s.audioOnlyMode,
                            onChange = { v -> edit { it.copy(audioOnlyMode = v) } }, divider = false)
                    }
                }

                // ===== 02 解码与性能 =====
                if (domain == 2) {
                    IosGroup(header = T.decPerf, footer = T.engineLine) {
                        IosToggle(str("硬件解码优先", "Hardware decoding first"),
                            str("本片固定走 MediaCodec，播放中不再换解码方式", "Fixed to MediaCodec for this session"),
                            s.hardwareDecode) { v -> editRebuild { it.copy(hardwareDecode = v) } }
                        IosToggle(str("强制软件解码", "Force software decoding"),
                            str("兼容最好、耗电更高，适合冷门编码", "Best compatibility, higher power usage"),
                            s.forceSoftware) { v -> editRebuild { it.copy(forceSoftware = v) } }
                        IosChoice(str("自定义选择解码", "Custom decoder"),
                            listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"),
                                2 to str("Turbo 直出", "Turbo direct")),
                            s.decodeMode) { v -> edit { it.copy(decodeMode = v) } }
                        IosChoice(str("硬件加速", "Hardware acceleration"),
                            listOf(0 to str("自动", "Auto"), 1 to str("禁用", "Off"),
                                2 to str("解码加速", "Decode"), 3 to str("完全加速", "Full")),
                            s.hwAccelLevel) { v -> editRebuild { it.copy(hwAccelLevel = v) } }
                        IosToggle(str("跳过环路滤波", "Skip loop filter"),
                            str("低配设备可提升高码率流畅度", "Improve high-bitrate playback"),
                            s.skipLoopFilter) { v -> editRebuild { it.copy(skipLoopFilter = v) } }
                        IosChoice(str("解码线程", "Decoder threads"),
                            listOf(0 to str("自动", "Auto"), 2 to "2", 4 to "4", 8 to "8"),
                            s.decoderThreads) { v -> editRebuild { it.copy(decoderThreads = v) } }
                        IosChoice(str("缓冲时长", "Buffer"),
                            listOf(100 to "100 ms", 300 to "300 ms", 800 to "800 ms", 1500 to "1500 ms"),
                            s.cacheMs) { v -> editRebuild { it.copy(cacheMs = v) } }
                        IosRow(title = str("解码说明", "Decoder note"),
                            subtitle = str("Turbo 直出绕开 libVLC；MOV / QuickTime 自动走兼容链路。",
                                "Turbo bypasses libVLC; MOV / QuickTime uses the compatibility path."),
                            divider = false)
                    }
                }

                // ===== 03 播放行为 =====
                if (domain == 3) {
                    IosGroup(header = T.playback) {
                        IosChoice(str("默认倍速", "Default speed"),
                            listOf(0.5f to "0.5×", 0.75f to "0.75×", 1f to "1.0×",
                                1.25f to "1.25×", 1.5f to "1.5×", 2f to "2.0×"),
                            s.defaultSpeed) { v -> edit { it.copy(defaultSpeed = v) } }
                        IosToggle(str("自动连播", "Auto play next"),
                            str("播完自动播放下一个", "Play next when finished"), s.autoNext) { v ->
                            edit { it.copy(autoNext = v) }
                        }
                        IosChoice(str("循环模式", "Repeat mode"),
                            listOf(0 to str("列表循环", "Loop all"), 1 to str("单文件循环", "Repeat one"),
                                2 to str("不循环", "No repeat")), s.repeatMode) { v ->
                            edit { it.copy(repeatMode = v) }
                        }
                        IosToggle(str("记忆播放位置", "Resume playback"),
                            str("下次打开从上次位置继续", "Continue from last position"),
                            s.resumePlayback) { v -> edit { it.copy(resumePlayback = v) } }
                        IosToggle(str("返回桌面自动小窗", "Auto PiP on Home"),
                            str("按 Home 键进入画中画继续播放", "Enter PiP when pressing Home"),
                            s.autoPip) { v -> edit { it.copy(autoPip = v) } }
                        IosToggle(str("播放时保持屏幕常亮", "Keep screen on"), null,
                            s.keepScreenOn) { v -> edit { it.copy(keepScreenOn = v) } }
                        IosChoice(str("跳过片头", "Skip intro"),
                            listOf(0 to str("不跳过", "Off"), 5 to "5 s", 10 to "10 s",
                                30 to "30 s", 60 to "60 s", 90 to "90 s"), s.skipIntroSec) { v ->
                            edit { it.copy(skipIntroSec = v) }
                        }
                        IosChoice(T.sleepTimer,
                            listOf(0 to str("关闭", "Off"), 15 to "15 min", 30 to "30 min",
                                45 to "45 min", 60 to "60 min", 90 to "90 min"), s.sleepTimerMin) { v ->
                            edit { it.copy(sleepTimerMin = v) }
                        }
                        IosRow(str("历史记录", "Playback history"),
                            value = "${PlayHistory.count()} ${T.itemsUnit}",
                            onClick = { HistoryLauncher.show() })
                        IosRow(T.clearPositions, str("含历史记录", "incl. history"),
                            onClick = {
                                store.clearAllPositions()
                                PlayHistory.clear()
                                notice = str("已清空", "Cleared")
                            }, divider = false)
                    }
                }

                // ===== 04 字幕 =====
                if (domain == 4) {
                    IosGroup(header = T.subGroup, footer = T.subTip) {
                        IosToggle(T.enableSub, null, s.subtitleEnabled) { v ->
                            edit { it.copy(subtitleEnabled = v) }
                        }
                        IosToggle(str("自动匹配同名字幕", "Auto-match subtitles"),
                            str("扫描 SRT / ASS / SSA / VTT 并按文件名匹配", "Match subtitles by filename"),
                            s.subtitleAutoMatch) { v -> edit { it.copy(subtitleAutoMatch = v) } }
                        IosSliderRow(str("字幕字号", "Subtitle size"), "${s.subtitleSize} px",
                            s.subtitleSize.toFloat(), 18f..64f) { v ->
                            editRebuild { it.copy(subtitleSize = v.toInt()) }
                        }
                        IosSliderRow(str("背景浓度", "Background opacity"),
                            "${(s.subtitleBg / 255f * 100).toInt()}%", s.subtitleBg.toFloat(),
                            0f..255f) { v -> editRebuild { it.copy(subtitleBg = v.toInt()) } }
                        IosSliderRow(str("底部边距", "Bottom margin"), "${s.subtitleMargin} px",
                            s.subtitleMargin.toFloat(), 0f..160f) { v ->
                            editRebuild { it.copy(subtitleMargin = v.toInt()) }
                        }
                        IosChoice(str("文字颜色", "Text color"), listOf(
                            0xFFFFFF to str("纯白", "White"), 0xFFE066 to str("暖黄", "Warm yellow"),
                            0x7EF7FF to str("青蓝", "Cyan"), 0xFF9EC4 to str("樱粉", "Pink"),
                            0xBDA6FF to str("淡紫", "Lavender"), 0x8AFFC1 to str("薄荷", "Mint")
                        ), s.subtitleColor) { v -> editRebuild { it.copy(subtitleColor = v) } }
                        IosSliderRow(T.subDelay, "${s.subtitleDelayMs} ms",
                            s.subtitleDelayMs.toFloat(), -5000f..5000f) { v ->
                            edit { it.copy(subtitleDelayMs = v.toLong()) }
                        }
                        IosRow(title = str("字幕提示", "Hint"), subtitle = T.subTip, divider = false)
                    }
                }

                // ===== 05 音频 =====
                if (domain == 5) {
                    com.duplayer.app.ui.UsbExclusiveSettingsSection(engine)
                    Spacer(Modifier.height(10.dp))
                    IosGroup(header = T.audioGroup) {
                        IosToggle(str("音量增强", "Volume boost"),
                            str("允许音量提升到 200%", "Allow up to 200%"), s.volumeBoost) { v ->
                            edit { it.copy(volumeBoost = v) }
                        }
                        IosChoice(T.eqPresets,
                            listOf(-1 to str("关闭", "Off")) + eqNames.mapIndexed { i, n -> i to n },
                            s.eqPreset) { v -> edit { it.copy(eqPreset = v, eqCustom = false) } }
                        IosToggle(str("自定义 EQ", "Custom EQ"),
                            str("10 段频段 + 前置放大", "10 bands + preamp"), s.eqCustom) { v ->
                            edit { it.copy(eqCustom = v) }
                        }
                        if (s.eqCustom) {
                            val parts = s.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                            IosSliderRow(T.eqPreamp, "%.1f dB".format(s.eqPreamp),
                                s.eqPreamp, -20f..20f) { v -> edit { it.copy(eqPreamp = v) } }
                            repeat(bandCount) { i ->
                                val cur = parts.getOrElse(i) { 0f }
                                val f = engine.eqBandFreq(i)
                                val label = if (f >= 1000) "%.1f kHz".format(f / 1000f)
                                else "${f.toInt()} Hz"
                                IosSliderRow(label, "%.1f dB".format(cur), cur, -20f..20f) { v ->
                                    val next = MutableList(bandCount) { j -> parts.getOrElse(j) { 0f } }
                                    next[i] = v
                                    edit { it.copy(eqBands = next.joinToString(",")) }
                                }
                            }
                        }
                        IosSliderRow(T.audioSync, "${s.audioDelayMs} ms",
                            s.audioDelayMs.toFloat(), -1000f..1000f) { v ->
                            edit { it.copy(audioDelayMs = v.toLong()) }
                        }
                        IosRow(title = str("音频说明", "Audio note"),
                            subtitle = str("播放页可切换音轨、EQ 预设并微调音画同步。",
                                "Switch audio tracks, EQ presets and sync in the player."),
                            divider = false)
                    }
                }

                // ===== 06 画面 =====
                if (domain == 6) {
                    IosGroup(header = T.picture, footer = T.aspectTip) {
                        IosChoice(str("默认画面比例", "Default aspect"),
                            AspectMode.entries.map { it.name to it.localizedLabel }, s.aspect) { v ->
                            edit { it.copy(aspect = v) }
                        }
                        IosSliderRow(T.zoom, "%.2f".format(s.zoom) + "×",
                            s.zoom, 0.5f..2f) { v -> edit { it.copy(zoom = v) } }
                        IosToggle(T.mirrorFlip,
                            str("水平翻转画面，可在播放页快捷切换", "Flip horizontally; toggle in player"),
                            s.mirrorFlip,
                            onChange = { v -> edit { it.copy(mirrorFlip = v) } }, divider = false)
                    }
                }

                // ===== 07 媒体库 =====
                if (domain == 7) {
                    IosGroup(header = T.library) {
                        IosToggle(
                            title = str("可访问部分文件和完整访问权限", "Partial files and full file access"),
                            subtitle = if (fullFileAccess)
                                str("已开启完整访问，可扫描共享存储中的全部文件", "Full access on")
                            else str("默认关闭；开启后申请管理全部文件权限", "Opens all-files access settings"),
                            checked = fullFileAccess,
                            onChange = {
                                val launched = runCatching {
                                    fullAccessLauncher.launch(
                                        StorageAccess.allFilesSettingsIntent(storageContext)
                                    )
                                }.isSuccess
                                if (!launched) {
                                    fullFileAccess = StorageAccess.hasAllFilesAccess()
                                    notice = str("请在系统设置中授予所有文件访问权限",
                                        "Open system settings and allow all-files access")
                                }
                            }
                        )
                        IosToggle(str("包含 0 时长文件", "Include 0-duration files"),
                            str("修复 MKV / AVI / TS 扫不出来的问题", "Fix MKV / AVI / TS missing"),
                            s.includeZeroDuration) { v ->
                            edit { it.copy(includeZeroDuration = v) }; onRescan()
                        }
                        IosToggle(str("扫描补充格式", "Scan extra formats"),
                            str("MediaStore 兜底扫描，补齐系统未识别容器", "Fallback scan for containers"),
                            s.scanExtraFormats) { v ->
                            edit { it.copy(scanExtraFormats = v) }; onRescan()
                        }
                        IosToggle(str("包含隐藏目录", "Include hidden folders"), null,
                            s.scanHiddenFolders) { v ->
                            edit { it.copy(scanHiddenFolders = v) }; onRescan()
                        }
                        IosToggle(str("隐藏系统内置提示音", "Hide system sounds"),
                            str("过滤铃声/通知音，媒体库更清爽", "Filter ringtones & notifications"),
                            s.hideSystemSounds) { v ->
                            edit { it.copy(hideSystemSounds = v) }; onRescan()
                        }
                        IosChoice(str("排序方式", "Sort by"),
                            SortMode.entries.mapIndexed { i, m -> i to m.localizedLabel }, s.sortMode) { v ->
                            edit { it.copy(sortMode = v) }
                        }
                        IosRow(T.scanNow, "$libraryCount ${T.fileUnit}",
                            onClick = onRescan, divider = false)
                    }
                }

                // ===== 08 权限 =====
                if (domain == 8) {
                    IosGroup(header = str("系统权限", "System permissions")) {
                        PermissionCard()
                    }
                }

                // ===== 09 关于 =====
                if (domain == 9) {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 22.dp)
                            .clickable { AboutLauncher.show() },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        IosGlassBox(
                            role = IosGlassRole.Disc,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.size(60.dp),
                            alphaScale = 1.1f
                        ) {
                            Image(
                                painter = androidx.compose.ui.res.painterResource(R.drawable.ic_brand),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(18.dp))
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(T.about, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = IosLabel)
                        Text("v3.21 · LibVLC 3.6 + Turbo · iOS UI · Android 12+",
                            fontSize = 10.sp, color = IosSecondaryLabel)
                        Spacer(Modifier.height(10.dp))
                        Text(I18n.l("本软件由杜奥奇制作编写，仅供于测试学习日常个人使用请勿商用"),
                            fontSize = 10.sp, color = IosSecondaryLabel,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 24.dp))
                        Spacer(Modifier.height(6.dp))
                        Text(str("点击查看完整说明 · 技术框架 · 开源许可", "Tap for full notes and licenses"),
                            fontSize = 9.sp, color = IosBlue)
                        Spacer(Modifier.height(8.dp))
                        Text(I18n.l("媒体元数据由 MediaInfo 解析 · BSD-2-Clause\nCopyright (c) MediaArea.net SARL"),
                            fontSize = 9.sp, color = IosSecondaryLabel.copy(0.85f),
                            lineHeight = 13.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 24.dp))
                    }
                }

                // ===== 10 / 11 扩展功能：相册浏览 与 视频链接解析 =====
                if (domain == 10 || domain == 11) {
                    IosGroup(header = str("扩展功能", "Extras")) {
                        IosRow(
                            title = str("浏览本地相册照片", "Browse local photos"),
                            subtitle = str("授予照片权限后可浏览本机全部照片，四套界面观感各异",
                                "Grant photo permission to browse all local photos"),
                            onClick = {
                                domain = null
                                com.duplayer.app.ui.PhotoLauncher.show()
                            }
                        )
                        IosRow(
                            title = str("解析视频链接", "Resolve video link"),
                            subtitle = str("解析网页视频直链，仅在线观看，不支持下载",
                                "Resolve web video links, streaming only"),
                            onClick = {
                                domain = null
                                com.duplayer.app.ui.OnlineLauncher.show()
                            },
                            divider = false
                        )
                    }
                }
                                }
                            }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class ConsoleDomain(
    val name: String,
    val summary: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val color: Color
)

/** 玻璃控制台 tile：大图标 + 序号 + 名称 + 当前域摘要 */
@Composable
private fun ConsoleTile(meta: ConsoleDomain, index: Int, onClick: () -> Unit) {
    IosGlassBox(
        role = IosGlassRole.Card,
        shape = RoundedCornerShape(26.dp),
        modifier = Modifier.fillMaxWidth().height(122.dp).clickable { onClick() },
        alphaScale = 0.98f
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(38.dp)
                    .iosGlass(IosGlassRole.Disc, tint = meta.color, alphaScale = 1.15f),
                    contentAlignment = Alignment.Center) {
                    Icon(meta.icon, null, tint = meta.color, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.weight(1f))
                Text("%02d".format(index), fontSize = 11.sp,
                    fontWeight = FontWeight.Bold, color = meta.color.copy(0.8f))
            }
            Spacer(Modifier.height(12.dp))
            Text(meta.name, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                color = IosLabel, maxLines = 1)
            Spacer(Modifier.height(3.dp))
            Text(meta.summary, fontSize = 9.sp, color = IosSecondaryLabel,
                maxLines = 1)
        }
    }
}

@Composable
private fun IosNotice(text: String, color: Color) {
    IosGlassBox(
        role = IosGlassRole.Card,
        tint = color,
        alphaScale = 1.15f,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Text(text, Modifier.padding(14.dp), fontSize = 11.sp, color = color, lineHeight = 15.sp)
    }
}
