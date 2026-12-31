@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)
package com.duplayer.app.ui.ios

import com.duplayer.app.ui.DuVideoSurface
import com.duplayer.app.data.localizedLabel
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.duplayer.app.data.*
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.*
// v3.41：视频用不采样半透明样式，纯音频界面才启用真玻璃（不改 SurfaceView）
import com.duplayer.app.ui.liquidglass.LocalAppBackdrop
import com.duplayer.app.ui.liquidglass.LocalLiquidGlassEnabled
import com.duplayer.app.ui.liquidglass.layerBackdrop
import org.videolan.libvlc.util.VLCVideoLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * iOS UI · 播放页（v3.20 / v3.43 全屏横屏交互全面重构）。
 *
 * 视觉按 SwiftUI 规则：黑色影院舞台、毛玻璃感导航栏、底部 toolbar、从底部升起的 sheet、
 * 系统蓝色强调、SF 风格层级。功能与经典播放页逐项对齐，渲染层仍用同一套
 * VLCVideoLayout + key(mirror, gen)，所有播放行为只经 VlcEngine。
 */
@Composable
fun IosPlayerScreen(
    item: MediaItem,
    engine: VlcEngine,
    store: SettingsStore,
    queue: List<MediaItem>,
    playOptions: PlayOptions = PlayOptions(),
    playToken: Int = 0,
    hasNext: Boolean,
    hasPrev: Boolean,
    pipMode: Boolean,
    isFullscreen: Boolean = false,
    onNext: () -> Unit,
    onPrev: () -> Unit,
    onBack: () -> Unit,
    onSelectItem: (MediaItem) -> Unit,
    onPip: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onBrightness: (Float) -> Unit,
    onSettings: () -> Unit,
    onSubtitleImported: (String) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp || config.screenHeightDp < 500
    val es by engine.state.collectAsState()
    val s by store.state.collectAsState()

    var showControls by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(s.defaultSpeed) }
    var volume by rememberSaveable { mutableIntStateOf(100) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(item.duration) }
    var seeking by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var panel by remember { mutableStateOf<String?>(null) }
    var decoderPicker by remember { mutableStateOf(false) }
    var gestureHint by remember { mutableStateOf<String?>(null) }
    var brightness by remember { mutableFloatStateOf(0.7f) }
    var toast by remember { mutableStateOf<String?>(null) }
    var sleepLeft by remember { mutableIntStateOf(0) }
    var albumArt by remember(item.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var coverVersion by remember { mutableIntStateOf(0) }
    var subRefresh by remember { mutableIntStateOf(0) }
    var exporting by remember { mutableStateOf(false) }
    var exportMsg by remember { mutableStateOf<String?>(null) }

    val audioOnly = s.audioOnlyMode && item.isVideo
    val showVideoStage = item.isVideo && !audioOnly

    // 面板或解码选择器打开时按系统返回键优先关闭浮层，绝不误退出播放页
    BackHandler(enabled = panel != null || decoderPicker) {
        if (decoderPicker) decoderPicker = false else panel = null
    }

    val subPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val path = withContext(Dispatchers.IO) {
                    try {
                        ctx.contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Throwable) {}
                    store.importSubtitle(uri)
                }
                if (path != null) {
                    val ok = engine.addSubtitle(path)
                    if (ok) {
                        subRefresh++
                        onSubtitleImported(path)
                    }
                    toast = if (ok) T.subLoaded else T.subFailed
                } else toast = T.subFailed + " (SRT/ASS/VTT)"
            }
        }
    }

    val coverPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val p = withContext(Dispatchers.IO) {
                    try {
                        ctx.contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Throwable) {}
                    store.importCover(item.id, uri)
                }
                if (p != null) { coverVersion++; toast = T.coverSaved } else toast = T.exportFail
            }
        }
    }

    val controlsNow by rememberUpdatedState(showControls)
    val seekingNow by rememberUpdatedState(seeking)
    LaunchedEffect(Unit) {
        while (true) {
            val interval = when {
                seekingNow -> 250L
                !controlsNow -> 1200L
                store.state.value.powerSave -> 500L
                else -> 250L
            }
            delay(interval)
            if (!seekingNow) {
                position = engine.getTime()
                val l = engine.getLength()
                if (l > 0) duration = l
            }
        }
    }

    LaunchedEffect(item.id, playToken) {
        showControls = true
        panel = null
        gestureHint = null
        if (engine.isSessionActive(item, playToken)) {
            position = engine.getTime()
            val l = engine.getLength()
            if (l > 0) duration = l
            return@LaunchedEffect
        }
        position = 0L
        duration = item.duration
        speed = playOptions.speed ?: s.defaultSpeed
        val resume = if (s.resumePlayback) store.getPosition(item) else 0L
        val start = playOptions.startMs ?: if (resume > 3000) resume else s.skipIntroSec * 1000L
        if (!item.isVideo) engine.detach()
        delay(100)
        engine.markSessionToken(playToken)
        engine.play(item, start)
        engine.setSpeed(speed)
        if (volume <= 0) volume = 100
        if (!engine.isUsbActive()) engine.setVolume(volume)
        engine.applyAspect(
            playOptions.aspect?.let { AspectMode.from(it) } ?: AspectMode.from(s.aspect)
        )
        if (playOptions.forceSoft) {
            delay(300)
            engine.retrySoftware()
            toast = str("已强制软解播放", "Software decoding")
        }
        if (start > 0 && (resume > 0 || (playOptions.startMs ?: 0L) > 0L)) {
            toast = "${T.resumeToast} ${formatDuration(start)} ${T.continuePlay}"
        }
    }

    LaunchedEffect(es.playing, item.id, playToken) {
        if (es.playing) { delay(180); engine.onPlayingReady() }
    }

    LaunchedEffect(item.id, coverVersion, audioOnly) {
        albumArt = withContext(Dispatchers.IO) {
            store.getCover(item.id)
                ?: if (item.isVideo) MediaRepository.getThumbnail(ctx, item)
                else MediaRepository.getAlbumArt(ctx, item)
        }
    }

    LaunchedEffect(showControls, es.playing, locked, panel) {
        if (showControls && es.playing && !locked && panel == null) {
            delay(4000)
            showControls = false
        }
    }

    LaunchedEffect(s.sleepTimerMin, item.id) {
        sleepLeft = s.sleepTimerMin * 60
        if (sleepLeft > 0) {
            while (sleepLeft > 0) { delay(1000); sleepLeft-- }
            engine.pause(); toast = T.sleepEnd
        }
    }

    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }
    LaunchedEffect(exportMsg) { if (exportMsg != null) { delay(4000); exportMsg = null } }

    DisposableEffect(item.id, item.type) {
        onDispose {
            if (s.resumePlayback) {
                val t = runCatching { engine.getTime() }.getOrDefault(0L)
                val realLen = runCatching { engine.getLength() }.getOrDefault(0L)
                if (t > 3000L && (realLen <= 0L || t < realLen - 3000L)) {
                    store.setPosition(item, t)
                }
            }
        }
    }

    fun togglePlay() { engine.togglePlay(); showControls = true }
    fun showPanel(name: String) { panel = if (panel == name) null else name; showControls = true }

    fun toggleAudioOnly() {
        store.update { it.copy(audioOnlyMode = !it.audioOnlyMode) }
        engine.updateSettings(store.state.value)
        engine.setBackgroundSuspended(false)
        toast = if (!s.audioOnlyMode) T.audioModeOn else T.audioModeOff
        showControls = true
    }

    fun toggleMirror() {
        store.update { it.copy(mirrorFlip = !it.mirrorFlip) }
        engine.updateSettings(store.state.value)
        toast = if (!s.mirrorFlip) str("镜像已开启", "Mirror on") else str("镜像已关闭", "Mirror off")
        showControls = true
    }

    fun exportMp3() {
        if (exporting) return
        exporting = true
        exportMsg = T.exporting
    }
    LaunchedEffect(exporting) {
        if (!exporting) return@LaunchedEffect
        val r = MediaExporter.export(ctx, item)
        exporting = false
        exportMsg = if (r.ok) "${T.exportDone}: ${r.fileName} (${r.detail})"
        else "${T.exportFail}: ${r.detail}"
    }

    ProvideIosLiquidGlass {
    val bd = LocalIosGlassBackdrops.current
    // 视频是 SurfaceView，玻璃采不到视频帧：控件一律不采样的半透明样式；
    // 纯音频界面才挂 layerBackdrop，用「只录背景」的 backdrop 做真玻璃。
    val audioGlass = !showVideoStage && bd != null && LocalLiquidGlassEnabled.current
    androidx.compose.runtime.CompositionLocalProvider(
        LocalLiquidGlassEnabled provides audioGlass,
        LocalIosControlBackdrop provides if (audioGlass) bd?.background else null,
        LocalIosOverlayBackdrop provides null,
        LocalIosSurfaceBackdrop provides if (audioGlass) bd?.background else null,
        LocalAppBackdrop provides if (audioGlass) bd?.background else null
    ) {
    Box(
        Modifier.fillMaxSize()
            .background(if (showVideoStage) Color.Black else Color.Transparent)
    ) {
        if (item.isVideo) {
            DuVideoSurface(engine, mirror = s.mirrorFlip && !audioOnly, gen = es.kernelGen)
        }
        // 舞台层（极光 + 唱片）是控件与面板的兄弟节点，玻璃采样它：内容真实流过玻璃且不递归
        androidx.compose.runtime.CompositionLocalProvider(
            LocalIosControlBackdrop provides null,
            LocalIosSurfaceBackdrop provides null,
            LocalAppBackdrop provides null
        ) {
            Box(Modifier.matchParentSize()
                .then(if (audioGlass && bd != null) Modifier.layerBackdrop(bd.background) else Modifier)) {
                if (audioGlass) Box(Modifier.matchParentSize().iosGlassBackdrop())
                if (!showVideoStage) {
                    IosAudioStage(
                        item = item, albumArt = albumArt, playing = es.playing,
                        audioOnly = audioOnly
                    )
                }
            }
        }

        if (!pipMode) {
            if (!locked) {
                Box(
                    Modifier.fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { showControls = !showControls },
                                onDoubleTap = { togglePlay() }
                            )
                        }
                        .pointerInput(Unit) {
                            var accX = 0f; var accY = 0f; var mode = 0; var startX = 0f
                            detectDragGestures(
                                onDragStart = { o ->
                                    accX = 0f; accY = 0f; mode = 0; startX = o.x
                                    dragValue = if (duration > 0L) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
                                },
                                onDrag = { change, drag ->
                                    change.consume(); accX += drag.x; accY += drag.y
                                    if (mode == 0 && (abs(accX) > 14f || abs(accY) > 14f)) {
                                        mode = when {
                                            abs(accX) > abs(accY) * 1.3f -> 1
                                            startX < size.width / 2f -> 2
                                            else -> 3
                                        }
                                    }
                                    when (mode) {
                                        1 -> if (duration > 0L && size.width > 0) {
                                            val delta = (drag.x / size.width) * duration * 1.4f
                                            dragValue = ((dragValue * duration + delta) / duration)
                                                .coerceIn(0f, 1f)
                                            seeking = true
                                            gestureHint = "${T.seekTo} ${formatDuration((dragValue * duration).toLong())}"
                                        }
                                        2 -> {
                                            val maxV = if (s.volumeBoost) 200 else 100
                                            volume = (volume - drag.y * 0.35f).toInt().coerceIn(0, maxV)
                                            engine.setVolume(volume)
                                            gestureHint = "${T.volume} $volume%"
                                        }
                                        3 -> {
                                            brightness = (brightness - drag.y / size.height.coerceAtLeast(1) * 1.4f)
                                                .coerceIn(0.02f, 1f)
                                            onBrightness(brightness)
                                            gestureHint = "${T.brightness} ${(brightness * 100).toInt()}%"
                                        }
                                    }
                                },
                                onDragEnd = {
                                    if (mode == 1 && seeking && duration > 0L) {
                                        val target = (dragValue * duration).toLong()
                                        engine.seek(target); position = target
                                    }
                                    seeking = false; mode = 0; gestureHint = null
                                    showControls = true
                                },
                                onDragCancel = {
                                    seeking = false; mode = 0; gestureHint = null
                                }
                            )
                        }
                )
            }

            // 顶栏：面板打开时自动隐藏避免与关闭按钮冲突；横屏/全屏尊重安全区与挖孔
            AnimatedVisibility(
                visible = showControls && !locked && panel == null,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .displayCutoutPadding()
                        .then(if (isFullscreen) Modifier else Modifier.statusBarsPadding())
                        .padding(horizontal = 14.dp, vertical = if (isLandscape) 6.dp else 8.dp)
                ) {
                    IosPlayerTopBar(
                        item = item, decodeMode = es.decodeMode, audioOnly = audioOnly,
                        compact = isLandscape,
                        onDecodeClick = { decoderPicker = true },
                        onBack = onBack, onSettings = onSettings,
                        onLock = { locked = true; showControls = false },
                        onPanel = ::showPanel, onAudioOnly = ::toggleAudioOnly
                    )
                }
            }

            if (!showControls && !locked && panel == null) {
                Box(
                    Modifier.align(Alignment.TopStart)
                        .displayCutoutPadding()
                        .then(if (isFullscreen) Modifier else Modifier.statusBarsPadding())
                        .padding(start = 10.dp, top = 8.dp)
                ) {
                    Surface(
                        shape = CircleShape, color = Color.Black.copy(0.55f),
                        border = BorderStroke(1.dp, Color.White.copy(0.28f)),
                        modifier = Modifier.size(34.dp).clickable { onBack() }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.ArrowBack, T.back, tint = Color.White,
                                modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }

            if (!locked && panel == null) {
                IosCenterOverlay(
                    playing = es.playing,
                    buffering = (es.buffering || es.opening) && !es.playing,
                    error = es.error, showControls = showControls,
                    onToggle = ::togglePlay,
                    onRetry = { engine.retrySoftware() },
                    onBack = onBack
                )
            }

            if (locked) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(56.dp)
                            .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.2f)
                            .clickable { locked = false; showControls = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.LockOpen, T.unlock, tint = Color.White)
                    }
                }
            }

            gestureHint?.let {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    IosGlassBox(role = IosGlassRole.Control, tint = IosBlue, alphaScale = 1.2f) {
                        Text(it, Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                            color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (decoderPicker) {
                DecoderPickerDialog(
                    modifier = if (audioGlass) Modifier.iosGlass(IosGlassRole.Sheet)
                    else Modifier.clip(RoundedCornerShape(24.dp))
                        .border(1.dp, Color.White.copy(0.18f), RoundedCornerShape(24.dp)),
                    containerColor = if (audioGlass) Color.Transparent else Color(0xF0141A2A),
                    selected = s.decodeMode,
                    onPick = { v ->
                        store.update { it.copy(decodeMode = v) }
                        engine.updateSettings(store.state.value)
                        decoderPicker = false
                        toast = str("已切换解码内核", "Decoder switched")
                        showControls = true
                    },
                    onDismiss = { decoderPicker = false }
                )
            }

            AnimatedVisibility(
                visible = toast != null || exportMsg != null || exporting,
                modifier = Modifier.align(Alignment.TopCenter)
                    .padding(top = if (isLandscape) 64.dp else 94.dp),
                enter = fadeIn(), exit = fadeOut()
            ) {
                IosGlassBox(role = IosGlassRole.Control, tint = IosBlue, alphaScale = 1.15f) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (exporting) {
                            CircularProgressIndicator(color = IosBlue,
                                modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(toast ?: exportMsg ?: "", fontSize = 11.sp, color = IosLabel)
                    }
                }
            }

            // 底部控制 Deck（先画底部，竖屏右侧轨画在其上方且严格错开，横屏/全屏把功能按钮全部融合进紧凑底栏零遮挡）
            AnimatedVisibility(
                visible = showControls && !locked && panel == null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it }
            ) {
                IosBottomControls(
                    item = item, position = position, duration = duration,
                    playing = es.playing, speed = speed, volume = volume,
                    volumeMax = if (s.volumeBoost) 200 else 100,
                    hasNext = hasNext, hasPrev = hasPrev,
                    seeking = seeking, dragValue = dragValue,
                    sleepLeft = sleepLeft, showVideoActions = showVideoStage,
                    isLandscape = isLandscape,
                    isFullscreen = isFullscreen,
                    mirrorActive = s.mirrorFlip,
                    onSeekChange = { seeking = true; dragValue = it },
                    onSeekCommit = {
                        if (duration > 0L) {
                            val target = (dragValue * duration).toLong()
                            engine.seek(target); position = target
                        }
                        seeking = false
                    },
                    onToggle = ::togglePlay, onPrev = onPrev, onNext = onNext,
                    onSpeed = { v -> speed = v; engine.setSpeed(v); showControls = true },
                    onVolume = { v -> volume = v; engine.setVolume(v) },
                    onPanel = ::showPanel,
                    onPip = onPip, onFullscreen = onToggleFullscreen,
                    onToggleMirror = ::toggleMirror
                )
            }

            // 竖屏模式保留 iOS 经典右侧玻璃轨（放在底部 Deck 之后绘制 + 上下安全留白 + 支持滚动，绝不被底栏或顶栏遮挡）
            if (!isLandscape) {
                AnimatedVisibility(
                    visible = showControls && !locked && panel == null,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(top = 68.dp, bottom = 214.dp),
                    enter = fadeIn(), exit = fadeOut()
                ) {
                    IosSideRail(
                        showVideoActions = showVideoStage,
                        isFullscreen = isFullscreen,
                        mirrorActive = s.mirrorFlip,
                        speed = speed,
                        onSpeed = { v -> speed = v; engine.setSpeed(v); showControls = true },
                        onPanel = ::showPanel,
                        onPip = onPip,
                        onFullscreen = onToggleFullscreen,
                        onToggleMirror = ::toggleMirror
                    )
                }
            }

            // 面板：自带半透明点击退出遮罩 + 内部点击吞噬，横竖屏均完整可滚动
            AnimatedVisibility(
                visible = panel != null,
                modifier = Modifier.fillMaxSize(),
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut()
            ) {
                val panelSink = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(0.46f))
                        .clickable(interactionSource = panelSink, indication = null) { panel = null },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .displayCutoutPadding()
                            .padding(horizontal = 12.dp, vertical = 12.dp)
                            .clickable(interactionSource = panelSink, indication = null) {}
                    ) {
                        IosPlayerPanel(
                            panel = panel ?: "", item = item, queue = queue, engine = engine,
                            settings = s, store = store,
                            currentSpeed = speed,
                            subRefresh = subRefresh,
                            onSubDeleted = { subRefresh++ },
                            onClose = { panel = null },
                            onImportSub = { subPicker.launch(arrayOf("*/*")) },
                            onSelectItem = { onSelectItem(it); panel = null },
                            onAspect = { mode ->
                                store.update { it.copy(aspect = mode.name) }
                                engine.updateSettings(store.state.value)
                                engine.applyAspect(mode); panel = null
                            },
                            onZoom = { z ->
                                store.update { it.copy(zoom = z) }
                                engine.updateSettings(store.state.value)
                                engine.applyAspect(zoom = z)
                            },
                            onSpeedGlobal = { v -> store.update { it.copy(defaultSpeed = v) } },
                            onToast = { toast = it },
                            onExportMp3 = ::exportMp3,
                            onChangeCover = { coverPicker.launch(arrayOf("image/*")) },
                            onClearCover = { store.clearCover(item.id); coverVersion++; toast = T.coverCleared },
                            onToggleAudioOnly = ::toggleAudioOnly,
                            onToggleMirror = ::toggleMirror
                        )
                    }
                }
            }
        }
    }
    }
    }
}

@Composable
private fun IosAudioStage(
    item: MediaItem,
    albumArt: android.graphics.Bitmap?,
    playing: Boolean,
    audioOnly: Boolean
) {
    Box(
        Modifier.fillMaxSize().iosGlassBackdrop()
            .background(Brush.radialGradient(listOf(IosSecondaryGroupedBackground.copy(0.55f), Color.Transparent)))
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 70.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (audioOnly) {
                Surface(shape = RoundedCornerShape(16.dp), color = IosBlue.copy(0.2f),
                    border = BorderStroke(1.dp, IosBlue.copy(0.55f))) {
                    Text(T.audioMode, Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        fontSize = 10.sp, color = IosLabel, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(14.dp))
            }
            Box(
                Modifier.size(230.dp).clip(CircleShape)
                    .background(Brush.sweepGradient(listOf(IosIndigo, IosBlue, IosTeal, IosIndigo)))
                    .padding(6.dp),
                contentAlignment = Alignment.Center
            ) {
                if (albumArt != null) {
                    Image(bitmap = albumArt!!.asImageBitmap(), null,
                        Modifier.fillMaxSize().clip(CircleShape), contentScale = ContentScale.Crop)
                } else {
                    Box(Modifier.fillMaxSize().clip(CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.MusicNote, null, tint = IosBlue.copy(0.8f),
                            modifier = Modifier.size(64.dp))
                    }
                }
                Box(Modifier.size(34.dp).clip(CircleShape).background(Color.Black.copy(0.9f)),
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(IosBlue))
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(item.name.substringBeforeLast('.'), fontSize = 19.sp,
                fontWeight = FontWeight.Bold, color = IosLabel, maxLines = 2,
                textAlign = TextAlign.Center)
            Spacer(Modifier.height(7.dp))
            Text(
                listOfNotNull(
                    item.artist.takeIf { it.isNotBlank() && it != "<unknown>" },
                    item.album.takeIf { it.isNotBlank() }, item.bucket
                ).joinToString(" · "),
                fontSize = 12.sp, color = IosSecondaryLabel, textAlign = TextAlign.Center,
                maxLines = 1
            )
            if (!playing) {
                Spacer(Modifier.height(16.dp))
                Text(str("已暂停", "Paused"), fontSize = 11.sp, color = IosSecondaryLabel)
            }
        }
    }
}

@Composable
private fun IosPlayerTopBar(
    item: MediaItem, decodeMode: String, audioOnly: Boolean,
    compact: Boolean = false,
    onDecodeClick: () -> Unit, onBack: () -> Unit, onSettings: () -> Unit,
    onLock: () -> Unit, onPanel: (String) -> Unit, onAudioOnly: () -> Unit
) {
    val sink = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    IosGlassBox(
        role = IosGlassRole.Bar,
        shape = RoundedCornerShape(if (compact) 22.dp else 28.dp),
        modifier = Modifier.fillMaxWidth().height(if (compact) 50.dp else 58.dp),
        alphaScale = 1.05f
    ) {
        Row(
            Modifier.fillMaxSize()
                .clickable(interactionSource = sink, indication = null) {}
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(if (compact) 38.dp else 44.dp)) {
                Icon(Icons.Default.ArrowBack, T.back, tint = IosBlue)
            }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(item.name, fontSize = if (compact) 12.sp else 13.sp, fontWeight = FontWeight.SemiBold,
                    color = IosLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(5.dp), color = IosBlue.copy(0.18f),
                        modifier = Modifier.widthIn(max = 132.dp).clickable { onDecodeClick() }) {
                        Text(decodeMode, Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            fontSize = 8.sp, color = IosBlue, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("${item.ext} · ${item.sizeText}", fontSize = 9.sp,
                        color = IosSecondaryLabel, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false))
                    if (item.subtitle.isNotEmpty() || audioOnly) {
                        Spacer(Modifier.width(6.dp))
                        Text(if (audioOnly) T.audioMode else "CC", fontSize = 9.sp,
                            color = IosOrange, fontWeight = FontWeight.Bold)
                    }
                }
            }
            if (item.isVideo) {
                IconButton(onClick = onAudioOnly, modifier = Modifier.size(if (compact) 38.dp else 44.dp)) {
                    Icon(Icons.Default.Headphones, T.audioMode,
                        tint = if (audioOnly) IosBlue else IosLabel)
                }
            }
            IconButton(onClick = onSettings, modifier = Modifier.size(if (compact) 38.dp else 44.dp)) {
                Icon(Icons.Default.Settings, T.settings, tint = IosLabel)
            }
            IconButton(onClick = { onPanel("more") }, modifier = Modifier.size(if (compact) 38.dp else 44.dp)) {
                Icon(Icons.Default.MoreVert, T.more, tint = IosLabel)
            }
            IconButton(onClick = onLock, modifier = Modifier.size(if (compact) 38.dp else 44.dp)) {
                Icon(Icons.Default.Lock, T.lock, tint = IosLabel)
            }
        }
    }
}

@Composable
private fun IosCenterOverlay(
    playing: Boolean, buffering: Boolean, error: String?, showControls: Boolean,
    onToggle: () -> Unit, onRetry: () -> Unit, onBack: () -> Unit
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            error != null -> {
                IosGlassBox(role = IosGlassRole.Card, tint = IosRed, alphaScale = 1.1f) {
                    Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.ErrorOutline, null, tint = IosRed,
                            modifier = Modifier.size(34.dp))
                        Spacer(Modifier.height(10.dp))
                        Text(error, fontSize = 12.sp, color = IosLabel,
                            textAlign = TextAlign.Center)
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            IosPrimaryButton(T.softRetry, onRetry, color = IosOrange)
                            OutlinedButton(onClick = onBack,
                                shape = RoundedCornerShape(11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = IosBlue)) {
                                Text(T.back, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            buffering -> CircularProgressIndicator(color = IosBlue, strokeWidth = 3.dp,
                modifier = Modifier.size(46.dp))
            !playing || showControls -> {
                Box(
                    Modifier.size(60.dp)
                        .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.5f)
                        .clickable { onToggle() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        T.play, tint = Color.White, modifier = Modifier.size(28.dp))
                }
            }
        }
    }
}

@Composable
private fun IosBottomControls(
    item: MediaItem, position: Long, duration: Long, playing: Boolean,
    speed: Float, volume: Int, volumeMax: Int,
    hasNext: Boolean, hasPrev: Boolean,
    seeking: Boolean, dragValue: Float, sleepLeft: Int,
    showVideoActions: Boolean,
    isLandscape: Boolean,
    isFullscreen: Boolean,
    mirrorActive: Boolean,
    onSeekChange: (Float) -> Unit, onSeekCommit: () -> Unit,
    onToggle: () -> Unit, onPrev: () -> Unit, onNext: () -> Unit,
    onSpeed: (Float) -> Unit, onVolume: (Int) -> Unit,
    onPanel: (String) -> Unit, onPip: () -> Unit, onFullscreen: () -> Unit,
    onToggleMirror: () -> Unit
) {
    val sink = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val shownPos = if (seeking && duration > 0L) (dragValue * duration).toLong() else position
    Box(
        Modifier.fillMaxWidth()
            .displayCutoutPadding()
            .then(if (isFullscreen) Modifier else Modifier.navigationBarsPadding())
            .padding(horizontal = 14.dp, vertical = if (isLandscape) 8.dp else 12.dp)
    ) {
    IosGlassBox(
        role = IosGlassRole.Sheet,
        shape = RoundedCornerShape(if (isLandscape) 24.dp else 30.dp),
        modifier = Modifier.fillMaxWidth(),
        alphaScale = 1.05f
    ) {
    Column(
        Modifier.fillMaxWidth()
            .clickable(interactionSource = sink, indication = null) { }
            .padding(
                horizontal = if (isLandscape) 14.dp else 16.dp,
                vertical = if (isLandscape) 8.dp else 12.dp
            )
    ) {
        if (sleepLeft > 0) {
            Text("${T.sleepTimer} ${sleepLeft / 60}:${"%02d".format(sleepLeft % 60)}",
                fontSize = 9.sp, color = IosOrange)
        }
        IosGlassSlider(
            value = if (seeking) dragValue
            else if (duration > 0L) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = onSeekChange,
            onValueChangeFinished = onSeekCommit,
            activeColor = IosBlue,
            inactiveColor = IosTertiaryFill
        )
        Row(Modifier.fillMaxWidth()) {
            Text(formatDuration(shownPos), fontSize = 11.sp, color = IosLabel)
            Spacer(Modifier.weight(1f))
            Text(formatDuration(duration), fontSize = 11.sp, color = IosSecondaryLabel)
        }

        if (isLandscape) {
            // 横屏/全屏紧凑单行布局：播放控制 + 所有功能操作全部直达，零重叠零遮挡
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(onClick = onPrev, enabled = hasPrev, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.SkipPrevious, T.prev,
                        tint = if (hasPrev) IosLabel else IosSecondaryLabel,
                        modifier = Modifier.size(24.dp))
                }
                Box(
                    Modifier.size(42.dp)
                        .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.5f)
                        .clickable { onToggle() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        T.play, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                IconButton(onClick = onNext, enabled = hasNext, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.SkipNext, T.next,
                        tint = if (hasNext) IosLabel else IosSecondaryLabel,
                        modifier = Modifier.size(24.dp))
                }

                // 横向可滚动功能按钮组，确保所有全屏按键在任意纵横比/分辨率下都可点击
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    var speedOpen by remember { mutableStateOf(false) }
                    Box {
                        IosLandscapePill(
                            icon = Icons.Default.Speed,
                            label = "${"%.2g".format(speed.toDouble())}×",
                            active = speed != 1f
                        ) { speedOpen = true }
                        DropdownMenu(expanded = speedOpen, onDismissRequest = { speedOpen = false },
                            modifier = Modifier.iosGlass(IosGlassRole.Card)) {
                            listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
                                .forEach { v ->
                                    DropdownMenuItem(text = { Text("${v}×", color = IosLabel) },
                                        onClick = { onSpeed(v); speedOpen = false })
                                }
                        }
                    }
                    if (showVideoActions) {
                        IosLandscapePill(Icons.Default.AspectRatio, T.aspect) { onPanel("aspect") }
                    }
                    IosLandscapePill(Icons.Default.Subtitles, T.subtitles) { onPanel("subs") }
                    IosLandscapePill(Icons.Default.GraphicEq, T.audioTrack) { onPanel("audio") }
                    IosLandscapePill(Icons.Default.QueueMusic, T.playlist) { onPanel("playlist") }
                    if (showVideoActions) {
                        IosLandscapePill(Icons.Default.Flip, T.mirror, active = mirrorActive) { onToggleMirror() }
                        IosLandscapePill(Icons.Default.PictureInPictureAlt, T.pip) { onPip() }
                    } else {
                        IosLandscapePill(Icons.Default.Info, T.more) { onPanel("more") }
                    }
                }

                if (showVideoActions) {
                    Box(
                        Modifier.size(40.dp)
                            .iosGlass(
                                IosGlassRole.Disc,
                                tint = if (isFullscreen) IosOrange else IosBlue,
                                alphaScale = 1.2f
                            )
                            .clickable { onFullscreen() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            T.fullscreen,
                            tint = Color.White,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }
            }
        } else {
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly) {
                IconButton(onClick = onPrev, enabled = hasPrev) {
                    Icon(Icons.Default.SkipPrevious, T.prev,
                        tint = if (hasPrev) IosLabel else IosSecondaryLabel,
                        modifier = Modifier.size(28.dp))
                }
                Box(Modifier.size(54.dp)
                    .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.5f)
                    .clickable { onToggle() }, contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        T.play, tint = Color.White, modifier = Modifier.size(28.dp))
                }
                IconButton(onClick = onNext, enabled = hasNext) {
                    Icon(Icons.Default.SkipNext, T.next,
                        tint = if (hasNext) IosLabel else IosSecondaryLabel,
                        modifier = Modifier.size(28.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.VolumeUp, null, tint = IosSecondaryLabel,
                    modifier = Modifier.size(15.dp))
                IosGlassSlider(value = volume.toFloat(), onValueChange = { onVolume(it.toInt()) },
                    valueRange = 0f..volumeMax.toFloat(),
                    modifier = Modifier.weight(1f),
                    activeColor = IosTeal, inactiveColor = IosTertiaryFill)
                Text("$volume%", fontSize = 10.sp, color = IosSecondaryLabel)
            }
        }
    }
    }
    }
}

@Composable
private fun IosLandscapePill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .height(34.dp)
            .iosGlass(
                IosGlassRole.Chip,
                tint = if (active) IosTeal else IosBlue,
                alphaScale = if (active) 1.25f else 0.78f
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(icon, label, tint = if (active) IosTeal else IosLabel, modifier = Modifier.size(16.dp))
        Text(label, fontSize = 10.sp, color = if (active) IosTeal else IosLabel,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
    }
}

/** v3.22 / v3.43：竖屏右侧竖向玻璃轨道，可滚动且严格避开顶栏和底栏，杜绝遮挡 */
@Composable
private fun IosSideRail(
    showVideoActions: Boolean,
    isFullscreen: Boolean,
    mirrorActive: Boolean,
    speed: Float,
    onSpeed: (Float) -> Unit,
    onPanel: (String) -> Unit,
    onPip: () -> Unit,
    onFullscreen: () -> Unit,
    onToggleMirror: () -> Unit
) {
    IosGlassBox(
        role = IosGlassRole.Bar,
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier.padding(end = 12.dp).width(52.dp),
        alphaScale = 1.1f
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            var speedOpen by remember { mutableStateOf(false) }
            Box {
                IosRailButton(Icons.Default.Speed, T.speed, active = speed != 1f) { speedOpen = true }
                DropdownMenu(expanded = speedOpen, onDismissRequest = { speedOpen = false },
                    modifier = Modifier.iosGlass(IosGlassRole.Card)) {
                    listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
                        .forEach { v ->
                            DropdownMenuItem(text = { Text("${v}×", color = IosLabel) },
                                onClick = { onSpeed(v); speedOpen = false })
                        }
                }
            }
            if (showVideoActions) IosRailButton(Icons.Default.AspectRatio, T.aspect) { onPanel("aspect") }
            IosRailButton(Icons.Default.Subtitles, T.subtitles) { onPanel("subs") }
            IosRailButton(Icons.Default.GraphicEq, T.audioTrack) { onPanel("audio") }
            IosRailButton(Icons.Default.QueueMusic, T.playlist) { onPanel("playlist") }
            if (showVideoActions) IosRailButton(Icons.Default.Flip, T.mirror, active = mirrorActive) { onToggleMirror() }
            else IosRailButton(Icons.Default.Info, T.more) { onPanel("more") }
            if (showVideoActions) {
                IosRailButton(
                    if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                    T.fullscreen,
                    active = isFullscreen
                ) { onFullscreen() }
                IosRailButton(Icons.Default.PictureInPictureAlt, T.pip) { onPip() }
            }
        }
    }
}

@Composable
private fun IosRailButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    Box(Modifier.size(40.dp)
        .iosGlass(
            IosGlassRole.Disc,
            tint = if (active) IosTeal else Color.White,
            alphaScale = if (active) 1.25f else 0.8f
        )
        .clickable { onClick() }, contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = if (active) IosTeal else IosBlue, modifier = Modifier.size(19.dp))
    }
}

@Composable
private fun IosMiniAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String, onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onClick() }.padding(horizontal = 3.dp)) {
        Icon(icon, label, tint = IosLabel.copy(0.9f), modifier = Modifier.size(19.dp))
        Text(label, fontSize = 8.sp, color = IosSecondaryLabel)
    }
}

/** SwiftUI sheet 风格的功能面板：字幕 / 比例 / 音轨EQ / 播放列表 / 更多 */
@Composable
private fun IosPlayerPanel(
    panel: String, item: MediaItem, queue: List<MediaItem>,
    engine: VlcEngine, settings: PlayerSettings, store: SettingsStore,
    currentSpeed: Float,
    subRefresh: Int,
    onSubDeleted: () -> Unit,
    onClose: () -> Unit, onImportSub: () -> Unit,
    onSelectItem: (MediaItem) -> Unit,
    onAspect: (AspectMode) -> Unit, onZoom: (Float) -> Unit,
    onSpeedGlobal: (Float) -> Unit, onToast: (String) -> Unit,
    onExportMp3: () -> Unit, onChangeCover: () -> Unit, onClearCover: () -> Unit,
    onToggleAudioOnly: () -> Unit, onToggleMirror: () -> Unit
) {
    var spu by remember(panel, subRefresh) { mutableStateOf(engine.spuTracks()) }
    var aud by remember(panel) { mutableStateOf(engine.audioTracks()) }
    val bandCount = remember { engine.eqBandCount().coerceAtMost(10) }
    val subFiles = remember(panel, subRefresh) { store.importedSubtitles() }
    val presets = remember { engine.eqPresets() }
    LaunchedEffect(panel, subRefresh) {
        delay(400); spu = engine.spuTracks(); aud = engine.audioTracks()
        delay(700); spu = engine.spuTracks()
    }

    // v3.41：播放器面板统一走 GlassSheetSurface；视频界面 backdrop 为 null，
    // 自动降级为不采样的半透明容器（SurfaceView 画面不可采样）
    com.duplayer.app.ui.liquidglass.GlassSheetSurface(
        modifier = Modifier.fillMaxWidth(0.92f).heightIn(max = 560.dp)
    ) {
        Column(Modifier.fillMaxWidth()) {
            // iOS 27 sheet 顶部指示条
            Box(
                Modifier.align(Alignment.CenterHorizontally)
                    .padding(top = 8.dp, bottom = 2.dp)
                    .size(width = 38.dp, height = 4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(IosSeparator.copy(alpha = 0.65f))
            )
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(when (panel) {
                    "subs" -> T.subtitles; "aspect" -> str("画面比例", "Aspect ratio")
                    "audio" -> str("音轨与音效", "Audio & EQ")
                    "playlist" -> T.playlist; "more" -> T.more
                    else -> ""
                }, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = IosLabel,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, T.close, tint = IosBlue)
                }
            }
            IosSeparatorLine()
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                when (panel) {
                    "subs" -> {
                        IosPrimaryButton(T.importSub, onImportSub, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(10.dp))
                        IosToggle(T.enableSub, null, settings.subtitleEnabled) { v ->
                            store.update { it.copy(subtitleEnabled = v) }
                            engine.setSubtitleEnabled(v)
                            onToast(if (v) T.subOn else T.subOff)
                        }
                        Text("${T.subTracks} (${spu.size})", fontSize = 11.sp,
                            color = IosBlue, modifier = Modifier.padding(vertical = 8.dp))
                        if (spu.isEmpty()) Text(T.noSubTrack, fontSize = 11.sp, color = IosSecondaryLabel)
                        spu.forEach { t ->
                            IosRow(t.name, onClick = { engine.setSpuTrack(t.id); onToast(t.name) })
                        }
                        IosRow(T.closeSub, onClick = { engine.setSpuTrack(-1); onToast(T.subOff) })
                        if (subFiles.isNotEmpty()) {
                            Text(str("已导入字幕", "Imported subtitles"), fontSize = 11.sp,
                                color = IosBlue, modifier = Modifier.padding(top = 10.dp))
                        }
                        subFiles.forEach { (name, path) ->
                            IosRow(
                                title = name,
                                onClick = { engine.addSubtitle(path); onToast(T.subLoaded) },
                                accessory = {
                                    IconButton(onClick = {
                                        store.deleteSubtitle(path)
                                        if (engine.currentSubtitle() == path) engine.clearSubtitle()
                                        onSubDeleted()
                                    }) {
                                        Icon(Icons.Default.Delete, null, tint = IosRed,
                                            modifier = Modifier.size(17.dp))
                                    }
                                }
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val d = settings.subtitleDelayMs - 250
                                    store.update { it.copy(subtitleDelayMs = d) }
                                    engine.setSubtitleDelay(d)
                                }, modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = IosBlue)
                            ) { Text(str("提前 250ms", "-250ms"), fontSize = 11.sp) }
                            OutlinedButton(
                                onClick = {
                                    val d = settings.subtitleDelayMs + 250
                                    store.update { it.copy(subtitleDelayMs = d) }
                                    engine.setSubtitleDelay(d)
                                }, modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = IosBlue)
                            ) { Text(str("延后 250ms", "+250ms"), fontSize = 11.sp) }
                        }
                        Text("${T.subDelay}: ${settings.subtitleDelayMs} ms",
                            fontSize = 10.sp, color = IosSecondaryLabel,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                    "aspect" -> {
                        AspectMode.entries.forEach { m ->
                            val selected = settings.aspect == m.name
                            IosRow(m.localizedLabel, value = if (selected) "✓" else null,
                                onClick = { onAspect(m) })
                        }
                        IosSliderRow(T.zoom, "%.2f".format(settings.zoom) + "×",
                            settings.zoom, 0.5f..2f, onChange = onZoom, divider = false)
                    }
                    "audio" -> {
                        Text("${T.audioTracks} (${aud.size})", fontSize = 11.sp, color = IosBlue)
                        if (aud.isEmpty()) Text(T.noAudioTrack, fontSize = 11.sp, color = IosSecondaryLabel)
                        aud.forEach { t ->
                            IosRow(t.name, onClick = { engine.setAudioTrack(t.id); onToast(T.trackSwitched) })
                        }
                        IosChoice(T.eqPresets,
                            listOf(-1 to str("关闭", "Off")) + presets.mapIndexed { i, n -> i to n },
                            settings.eqPreset) { v ->
                            store.update { it.copy(eqPreset = v, eqCustom = false) }
                            engine.updateSettings(store.state.value)
                        }
                        IosToggle(str("自定义 EQ", "Custom EQ"),
                            str("10 段频段 + 前置放大", "10 bands + preamp"),
                            settings.eqCustom) { v ->
                            store.update { it.copy(eqCustom = v) }
                            engine.updateSettings(store.state.value)
                        }
                        if (settings.eqCustom) {
                            val parts = settings.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                            IosSliderRow(T.eqPreamp, "%.1f dB".format(settings.eqPreamp),
                                settings.eqPreamp, -20f..20f) { v ->
                                store.update { it.copy(eqPreamp = v) }
                                engine.updateSettings(store.state.value)
                            }
                            repeat(bandCount) { i ->
                                val cur = parts.getOrElse(i) { 0f }
                                val freq = engine.eqBandFreq(i)
                                val label = if (freq >= 1000) "%.1f kHz".format(freq / 1000f)
                                else "${freq.toInt()} Hz"
                                IosSliderRow(label, "%.1f dB".format(cur), cur, -20f..20f) { v ->
                                    val next = MutableList(bandCount) { j -> parts.getOrElse(j) { 0f } }
                                    next[i] = v
                                    store.update { it.copy(eqBands = next.joinToString(",")) }
                                    engine.updateSettings(store.state.value)
                                }
                            }
                        }
                        IosSliderRow(T.audioSync, "${settings.audioDelayMs} ms",
                            settings.audioDelayMs.toFloat(), -1000f..1000f) { v ->
                            store.update { it.copy(audioDelayMs = v.toLong()) }
                            engine.updateSettings(store.state.value)
                        }
                    }
                    "playlist" -> {
                        queue.forEach { m ->
                            val current = m.id == item.id
                            IosRow(
                                title = m.name,
                                subtitle = "${m.durationText} · ${m.sizeText}",
                                value = if (current) str("播放中", "Playing") else null,
                                onClick = { onSelectItem(m) }
                            )
                        }
                    }
                    "more" -> {
                        IosChoice(str("解码内核", "Decoder kernel"),
                            listOf(0 to str("硬件解码", "Hardware"),
                                1 to str("软件解码", "Software"),
                                2 to str("Turbo 直出", "Turbo")),
                            settings.decodeMode) { v ->
                            store.update { it.copy(decodeMode = v) }
                            engine.updateSettings(store.state.value)
                            onClose()
                        }
                        if (item.isVideo) {
                            IosToggle(T.audioMode,
                                str("只听音频，后台不渲染画面", "Audio only, no video rendering"),
                                settings.audioOnlyMode) { onToggleAudioOnly() }
                            IosToggle(T.mirrorFlip,
                                str("水平翻转画面", "Flip horizontally"),
                                settings.mirrorFlip) { onToggleMirror() }
                        }
                        if (!item.isVideo || settings.audioOnlyMode) {
                            IosRow(T.changeCover, onClick = onChangeCover)
                            IosRow(str("恢复默认封面", "Reset cover"), onClick = onClearCover)
                        }
                        IosRow(T.exportMp3,
                            str("保存到音乐 / DuPlayer", "Save to Music/DuPlayer"),
                            onClick = onExportMp3)
                        IosRow(str("导入外挂字幕", "Import subtitle"),
                            "SRT / ASS / SSA / VTT", onClick = onImportSub)
                        Spacer(Modifier.height(10.dp))
                        IosPrimaryButton(
                            str("查看完整属性", "Full metadata"),
                            { MediaInfoLauncher.show(item) }, Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(12.dp))
                        IosInfoLine(T.fileName, item.name)
                        IosInfoLine(T.format, item.ext)
                        IosInfoLine(T.resolution, "${item.width} × ${item.height}")
                        IosInfoLine(T.duration, item.durationText)
                        IosInfoLine(T.size, item.sizeText)
                        IosInfoLine(T.folder, item.bucket)
                        IosInfoLine(T.path, item.path.ifEmpty { item.uri })
                        IosInfoLine(T.subtitles, item.subtitle.ifEmpty { T.unknown })
                        IosInfoLine(T.decodeEngine, "LibVLC 3.6 + Turbo")
                        Spacer(Modifier.height(12.dp))
                        Text(T.gestures, fontSize = 11.sp, color = IosBlue)
                        Text(T.gestureText, fontSize = 11.sp, color = IosSecondaryLabel,
                            lineHeight = 17.sp, modifier = Modifier.padding(top = 6.dp))
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = { onSpeedGlobal(currentSpeed); onToast(T.saved) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(11.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = IosBlue)
                        ) { Text("${T.saveSpeed} (${"%.2g".format(currentSpeed.toDouble())}×)", fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}
