package com.duplayer.app.ui

import com.duplayer.app.ui.liquidglass.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.duplayer.app.data.localizedLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.duplayer.app.data.*
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.glass.GlassRole
import com.duplayer.app.ui.glass.GlassSurface
import com.duplayer.app.ui.glass.liquidGlass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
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
    // v3.14：顶栏点解码标签 → 自定义选择当前视频的解码内核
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

    androidx.activity.compose.BackHandler(enabled = panel != null || decoderPicker) {
        if (decoderPicker) decoderPicker = false else panel = null
    }

    val subPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val path = withContext(Dispatchers.IO) {
                    try { ctx.contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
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
                    try { ctx.contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
                    store.importCover(item.id, uri)
                }
                if (p != null) { coverVersion++; toast = T.coverSaved } else toast = T.exportFail
            }
        }
    }

    // ---- 进度轮询：分级频率（v3.4）----
    // 拖动中 250ms（跟手）/ 控件隐藏 1200ms（画面优先，肉眼看不出）/ 省电 500ms / 默认 250ms。
    // powerSave 必须每次现读 store.state.value，不能用闭包捕获的 s，否则永远读到启动时的值。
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

    // ---- 播放新条目 / 应用长按菜单的播放设置（同会话返回不重播） ----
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
        // 音频修复：MediaStore 对 MP3 / VBR / 拼接文件常把 duration 误报成几秒甚至 0，
        // 旧条件 resume < item.duration - 3000 会把合法的续播位置误判为「已播到片尾」而丢弃，
        // 表现为只有音频返回后从头播、视频正常。
        // 保存端已用 VLC 的实际长度判定并清除接近片尾的位置，这里直接信任已存值即可。
        val start = playOptions.startMs ?: if (resume > 3000) resume else s.skipIntroSec * 1000L
        if (!item.isVideo) engine.detach()
        delay(100)
        engine.markSessionToken(playToken)
        engine.play(item, start)
        engine.setSpeed(speed)
        if (volume <= 0) volume = 100
        if (!engine.isUsbActive()) engine.setVolume(volume)
        engine.applyAspect(playOptions.aspect?.let { AspectMode.from(it) }
            ?: AspectMode.from(s.aspect))
        if (playOptions.forceSoft) {
            delay(300)
            engine.retrySoftware()
            toast = str("已强制软解播放", "Software decoding")
        }
        if (start > 0 && (resume > 0 || (playOptions.startMs ?: 0L) > 0L)) {
            toast = "${T.resumeToast} ${formatDuration(start)} ${T.continuePlay}"
        }
    }

    // ---- Playing 后于主线程统一下发所有 native 参数（避免 VLC 回调线程死锁） ----
    LaunchedEffect(es.playing, item.id, playToken) {
        if (es.playing) { delay(180); engine.onPlayingReady() }
    }

    // ---- 封面（自定义封面优先；纯音频模式用视频抽帧） ----
    LaunchedEffect(item.id, coverVersion, audioOnly) {
        albumArt = withContext(Dispatchers.IO) {
            store.getCover(item.id)
                ?: if (item.isVideo) MediaRepository.getThumbnail(ctx, item)
                else MediaRepository.getAlbumArt(ctx, item)
        }
    }

    // ---- 控件自动隐藏 ----
    LaunchedEffect(showControls, es.playing, locked, panel) {
        if (showControls && es.playing && !locked && panel == null) {
            delay(4000)
            showControls = false
        }
    }

    // ---- 睡眠定时 ----
    LaunchedEffect(s.sleepTimerMin, item.id) {
        sleepLeft = s.sleepTimerMin * 60
        if (sleepLeft > 0) {
            while (sleepLeft > 0) { delay(1000); sleepLeft-- }
            engine.pause(); toast = T.sleepEnd
        }
    }

    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }
    LaunchedEffect(exportMsg) { if (exportMsg != null) { delay(4000); exportMsg = null } }

    // ---- 仅做补充保存，绝不清除进度；时长仅信引擎真实长度而非 MediaStore 估算值 ----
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
        // 同步下发到引擎：由引擎翻转真正的视频 SurfaceView（不是 Compose 图层）
        engine.updateSettings(store.state.value)
        toast = if (!s.mirrorFlip) str("镜像已开启", "Mirror on") else str("镜像已关闭", "Mirror off")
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

    // ============ 主界面 ============
    // 关键：视频 Surface 始终存在且是第一个子节点；PiP 进出、纯音频模式切换
    // 都不销毁/重建 SurfaceView → 杜绝黑屏、卡死与渲染线程 ANR。
    val gcfg = com.duplayer.app.ui.glass.LocalGlassConfig.current
    val gtier = com.duplayer.app.ui.glass.LocalGlassTier.current
    val audioStageGlass = !showVideoStage &&
        gcfg.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID &&
        com.duplayer.app.ui.glass.GlassCapabilities.canRefract(gtier)
    val stage = rememberLayerBackdrop()
    ClassicStageBox(if (audioStageGlass) stage else null) {
        if (item.isVideo) DuVideoSurface(engine, mirror = s.mirrorFlip && !audioOnly, gen = es.kernelGen)
        if (!showVideoStage) {
            // 舞台是控件的兄弟节点，控件玻璃采样它是安全的
            Box(Modifier.fillMaxSize().then(if (audioStageGlass) Modifier.layerBackdrop(stage) else Modifier)) {
            AudioStage(
                item = item, albumArt = albumArt, playing = es.playing,
                intensity = s.glowIntensity, audioOnly = audioOnly
            )
            }
        }

        // PiP 小窗只保留画面，不叠加任何控件
        if (!pipMode) {
            // 手势层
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
                                    dragValue = if (duration > 0L) {
                                        (position.toFloat() / duration).coerceIn(0f, 1f)
                                    } else 0f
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
                                        1 -> {
                                            if (duration > 0L && size.width > 0) {
                                                val delta = (drag.x / size.width) * duration * 1.6f
                                                dragValue = ((dragValue * duration + delta) / duration)
                                                    .coerceIn(0f, 1f)
                                                seeking = true
                                                gestureHint = "${T.seekTo} ${formatDuration((dragValue * duration).toLong())}"
                                            }
                                        }
                                        2 -> {
                                            val maxV = if (s.volumeBoost) 200 else 100
                                            volume = (volume - drag.y * 0.35f).toInt().coerceIn(0, maxV)
                                            engine.setVolume(volume)
                                            gestureHint = "${T.volume} $volume%"
                                        }
                                        3 -> {
                                            brightness = (brightness - drag.y / size.height * 1.4f)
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

            // 顶部控件：跟随 showControls 淡入淡出，不再永久钉在屏幕最上方
            AnimatedVisibility(
                visible = showControls && !locked,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()
            ) {
                GlassSurface(role = GlassRole.Nav) {
                TopBar(
                    item = item, decodeMode = es.decodeMode,
                    onDecodeClick = { decoderPicker = true },
                    audioOnly = audioOnly,
                    glassActive = audioStageGlass,
                    onBack = onBack,
                    onSettings = onSettings,
                    onLock = { locked = true; showControls = false },
                    onPanel = ::showPanel,
                    onAudioOnly = ::toggleAudioOnly
                )
                }
            }

            // 控件隐藏时保留一个极小的圆形返回按钮（随时可退出，不遮挡画面）
            if (!showControls && !locked) {
                Box(Modifier.align(Alignment.TopStart).statusBarsPadding().displayCutoutPadding()
                    .padding(start = 10.dp, top = 8.dp)) {
                    Surface(
                        shape = CircleShape, color = Color.Black.copy(if (audioStageGlass) 0.24f else 0.38f),
                        border = BorderStroke(1.dp, Color.White.copy(0.22f)),
                        modifier = Modifier.size(34.dp).clickable { onBack() }
                            .liquidGlass(GlassRole.Capsule)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.ArrowBack, T.back, tint = Color.White.copy(0.9f),
                                modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }

            // 中央状态：未播放时播放按钮常显，不再随控件隐藏
            if (!locked) {
                CenterOverlay(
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
                    Surface(shape = CircleShape, color = Color.Black.copy(if (audioStageGlass) 0.30f else 0.55f),
                        border = BorderStroke(1.dp, Cyan.copy(0.5f)),
                        modifier = Modifier.size(56.dp)
                            .clickable { locked = false; showControls = true }
                            .liquidGlass(GlassRole.Capsule)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.LockOpen, T.unlock, tint = Color.White)
                        }
                    }
                }
            }

            gestureHint?.let {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface(shape = RoundedCornerShape(12.dp),
                        color = Color.Black.copy(if (audioStageGlass) 0.36f else 0.75f),
                        border = BorderStroke(1.dp, Cyan.copy(0.35f)),
                        modifier = Modifier.liquidGlass(GlassRole.Capsule, RoundedCornerShape(12.dp))) {
                        Text(it, Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                            color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // 提示条：居中偏上，避开视频画面顶部的文字重影
            // v3.14：顶栏点解码标签 → 三种内核任选（切换保进度重开）
            if (decoderPicker) {
                com.duplayer.app.ui.DecoderPickerDialog(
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

            AnimatedVisibility(toast != null || exportMsg != null || exporting,
                modifier = Modifier.align(Alignment.Center).offset(y = (-150).dp),
                enter = fadeIn(), exit = fadeOut()) {
                Surface(shape = RoundedCornerShape(20.dp),
                    color = Color(0xFF171722).copy(if (audioStageGlass) 0.40f else 0.94f),
                    border = BorderStroke(1.dp, Violet.copy(0.5f)),
                    modifier = Modifier.liquidGlass(GlassRole.Capsule, RoundedCornerShape(20.dp))) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (exporting) CircularProgressIndicator(color = Cyan,
                            modifier = Modifier.size(14.dp))
                        Text(toast ?: exportMsg ?: "", fontSize = 11.sp, color = Color.White)
                    }
                }
            }

            // 底部控制
            AnimatedVisibility(
                visible = showControls && !locked && panel == null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it }
            ) {
                GlassSurface(role = GlassRole.Bar) {
                BottomControls(
                    item = item, position = position, duration = duration,
                    playing = es.playing, speed = speed, volume = volume,
                    volumeMax = if (s.volumeBoost) 200 else 100,
                    hasNext = hasNext, hasPrev = hasPrev,
                    seeking = seeking, dragValue = dragValue,
                    sleepLeft = sleepLeft, showVideoActions = showVideoStage,
                    isFullscreen = isFullscreen,
                    glassActive = audioStageGlass,
                    onSeekChange = { seeking = true; dragValue = it },
                    onSeekCommit = {
                        val target = (dragValue * duration).toLong()
                        engine.seek(target); position = target; seeking = false
                    },
                    onToggle = ::togglePlay, onPrev = onPrev, onNext = onNext,
                    onSpeed = { v -> speed = v; engine.setSpeed(v); showControls = true },
                    onVolume = { v -> volume = v; engine.setVolume(v) },
                    onPanel = ::showPanel,
                    onPip = onPip, onFullscreen = onToggleFullscreen,
                    onToggleMirror = ::toggleMirror
                )
                }
            }

            // 侧滑功能面板背板：点击外部关闭面板，阻止点击穿透到手势层
            if (panel != null) {
                val scrimSink = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                Box(
                    Modifier.fillMaxSize()
                        .background(Color.Black.copy(0.28f))
                        .clickable(interactionSource = scrimSink, indication = null) { panel = null }
                )
            }

            // 侧滑功能面板
            AnimatedVisibility(
                visible = panel != null,
                modifier = Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally { it } + fadeIn(),
                exit = slideOutHorizontally { it } + fadeOut()
            ) {
                GlassSurface(role = GlassRole.Sheet) {
                PlayerPanel(
                    panel = panel ?: "", item = item, queue = queue, engine = engine,
                    settings = s, store = store,
                    currentSpeed = speed,
                    subRefresh = subRefresh,
                    glassActive = audioStageGlass,
                    onClose = { panel = null },
                    onImportSub = { subPicker.launch(arrayOf("*/*")) },
                    onSubDeleted = { subRefresh++ },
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

/** 音频专属舞台：流光背景 + 旋转唱片 + 频谱（视频纯音频模式复用） */
@Composable
private fun AudioStage(
    item: MediaItem,
    albumArt: android.graphics.Bitmap?,
    playing: Boolean,
    intensity: Float,
    audioOnly: Boolean = false
) {
    // v3.4：整个音频舞台共用一份 20fps 时钟（脉冲/唱片/频谱同源）→ 每 tick 只重绘一次。
    // 所有读取都在 Canvas / graphicsLayer 的绘制阶段完成，绝不在这里读成 Float（否则整段重组）。
    val stageClock = rememberLoopClock(fps = 20, label = "audostage")
    // v3.10：横屏（高度 < 460dp）时按可用高度缩放唱片，否则固定 254dp 会被裁成一条缝
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black)
    ) {
        val compact = maxHeight < 460.dp
        val topPad = if (compact) 54.dp else 76.dp
        val bottomPad = if (compact) 150.dp else 216.dp
        val boxSize = if (compact) {
            (maxHeight - topPad - bottomPad - 56.dp).coerceIn(88.dp, 178.dp)
        } else 254.dp
        val discSize = boxSize * 0.787f
        AuroraBackground(intensity = intensity * 1.35f, clock = stageClock)
        CustomSkinBackdrop(LocalSkinImage.current, dim = 0.72f)
        Box(Modifier.fillMaxSize().background(Color.Black.copy(0.28f)))
        Column(
            Modifier.fillMaxSize().padding(top = topPad, bottom = bottomPad),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (audioOnly) {
                Surface(shape = RoundedCornerShape(20.dp), color = Violet.copy(0.2f),
                    border = BorderStroke(1.dp, Violet.copy(0.5f))) {
                    Text(T.audioMode, Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(if (compact) 6.dp else 14.dp))
            }
            Box(Modifier.size(boxSize), contentAlignment = Alignment.Center) {
                PulseRings(Modifier.size(boxSize), Cyan, playing, clock = stageClock)
                Box(
                    Modifier.size(discSize).clip(CircleShape)
                        .graphicsLayer {
                            rotationZ = if (playing) {
                                (stageClock.value % 16000L).toFloat() / 16000f * 360f
                            } else 0f
                        }
                        .background(Brush.sweepGradient(listOf(Violet, Cyan, Pink, Violet)))
                        .padding(if (compact) 4.dp else 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (albumArt != null) {
                        Image(albumArt!!.asImageBitmap(), null,
                            Modifier.fillMaxSize().clip(CircleShape), contentScale = ContentScale.Crop)
                    } else {
                        Box(Modifier.fillMaxSize().clip(CircleShape)
                            .background(Brush.radialGradient(listOf(Surface, Bg))),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.MusicNote, null, tint = Cyan.copy(0.7f),
                                modifier = Modifier.size(if (compact) 34.dp else 64.dp))
                        }
                    }
                    Box(Modifier.size(if (compact) 22.dp else 34.dp).clip(CircleShape)
                        .background(Bg.copy(0.9f)), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(if (compact) 6.dp else 9.dp).clip(CircleShape).background(Cyan))
                    }
                }
            }
            Spacer(Modifier.height(if (compact) 10.dp else 24.dp))
            Text(item.name.substringBeforeLast('.'),
                fontSize = if (compact) 14.sp else 19.sp,
                fontWeight = FontWeight.Bold, color = Color.White,
                maxLines = if (compact) 1 else 2, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp))
            Spacer(Modifier.height(if (compact) 3.dp else 7.dp))
            Text(
                listOfNotNull(item.artist.takeIf { it.isNotBlank() && it != "<unknown>" },
                    item.album.takeIf { it.isNotBlank() }, item.bucket).joinToString(" · "),
                fontSize = if (compact) 10.sp else 12.sp, color = Muted, textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
            // 横屏不再塞频谱：高度不够，塞进去只会把封面挤没
            if (!compact) {
                Spacer(Modifier.height(18.dp))
                AudioSpectrum(Modifier.fillMaxWidth().height(92.dp).padding(horizontal = 28.dp),
                    playing = playing, intensity = intensity, clock = stageClock)
            }
        }
    }
}

/** 顶部栏：深色不透明玻璃，随控件显隐；无视频时隐藏视频专属按钮 */
@Composable
private fun TopBar(
    item: MediaItem, decodeMode: String,
    audioOnly: Boolean,
    glassActive: Boolean = false,
    onDecodeClick: () -> Unit,
    onBack: () -> Unit, onSettings: () -> Unit,
    onLock: () -> Unit, onPanel: (String) -> Unit,
    onAudioOnly: () -> Unit
) {
    Surface(
        color = Color(0xFF0B0B12).copy(if (glassActive) 0.28f else 0.92f),
        border = BorderStroke(1.dp, Color.White.copy(if (glassActive) 0.18f else 0.08f)),
        shape = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().displayCutoutPadding()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, T.back, tint = Color.White)
            }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(item.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 软解标签会很长（"软解·自动 45Mbps 高码率"），必须限宽 + 省略，
                    // 否则会把右边三个图标挤出屏幕（v3.8 的顶栏错位就是这么来的）
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Cyan.copy(0.18f),
                        modifier = Modifier.widthIn(max = 132.dp)
                            .clickable { onDecodeClick() }
                    ) {
                        Text(
                            decodeMode,
                            Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            fontSize = 8.sp, color = Cyan, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "${item.ext} · ${item.sizeText}",
                        fontSize = 9.sp, color = Muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (item.subtitle.isNotEmpty() || audioOnly) {
                        Spacer(Modifier.width(6.dp))
                        Text(if (audioOnly) T.audioMode else "CC", fontSize = 9.sp,
                            color = Violet, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
            if (item.isVideo) {
                IconButton(onClick = onAudioOnly) {
                    Icon(Icons.Default.Headphones, T.audioMode,
                        tint = if (audioOnly) Cyan else Color.White)
                }
            }
            IconButton(onClick = onSettings) {
                Icon(Icons.Default.Settings, T.settings, tint = Color.White)
            }
            IconButton(onClick = { onPanel("more") }) {
                Icon(Icons.Default.MoreVert, T.more, tint = Color.White)
            }
            IconButton(onClick = onLock) {
                Icon(Icons.Default.Lock, T.lock, tint = Color.White)
            }
        }
    }
}

@Composable
private fun CenterOverlay(
    playing: Boolean, buffering: Boolean, error: String?, showControls: Boolean,
    onToggle: () -> Unit, onRetry: () -> Unit, onBack: () -> Unit
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            error != null -> {
                Surface(shape = RoundedCornerShape(18.dp), color = Color(0xFF171722).copy(0.96f),
                    border = BorderStroke(1.dp, Pink.copy(0.4f)),
                    modifier = Modifier.padding(32.dp)) {
                    Column(Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.ErrorOutline, null, tint = Pink,
                            modifier = Modifier.size(38.dp))
                        Spacer(Modifier.height(12.dp))
                        Text(T.cannotPlay, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                            color = Color.White)
                        Spacer(Modifier.height(8.dp))
                        Text(error, fontSize = 12.sp, color = Muted, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(18.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onRetry,
                                colors = ButtonDefaults.buttonColors(containerColor = Violet)) {
                                Text(T.softRetry)
                            }
                            OutlinedButton(onClick = onBack) { Text(T.back, color = Color.White) }
                        }
                    }
                }
            }
            buffering -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Cyan)
                    Spacer(Modifier.height(10.dp))
                    Text(T.decoding, fontSize = 11.sp, color = Color.White.copy(0.75f))
                }
            }
            // 未播放时播放按钮常驻，不受控件显隐影响
            !playing -> {
                Surface(shape = CircleShape, color = Color.Black.copy(0.46f),
                    border = BorderStroke(1.5.dp, Cyan.copy(0.65f)),
                    modifier = Modifier.size(76.dp).clickable { onToggle() }) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.PlayArrow, T.play, tint = Color.White,
                            modifier = Modifier.size(40.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomControls(
    item: MediaItem, position: Long, duration: Long, playing: Boolean,
    speed: Float, volume: Int, volumeMax: Int,
    hasNext: Boolean, hasPrev: Boolean,
    seeking: Boolean, dragValue: Float, sleepLeft: Int,
    showVideoActions: Boolean,
    isFullscreen: Boolean = false,
    glassActive: Boolean = false,
    onSeekChange: (Float) -> Unit, onSeekCommit: () -> Unit,
    onToggle: () -> Unit, onPrev: () -> Unit, onNext: () -> Unit,
    onSpeed: (Float) -> Unit, onVolume: (Int) -> Unit,
    onPanel: (String) -> Unit, onPip: () -> Unit, onFullscreen: () -> Unit,
    onToggleMirror: () -> Unit
) {
    // 吸收底部控件区域的点击，避免事件穿透到全屏手势层把 showControls 翻转掉，
    // 导致「字幕 / 音轨 / 比例 / 列表」等 onPanel 按钮点了没反应。
    val sink = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Column(
        Modifier.fillMaxWidth()
            .clickable(interactionSource = sink, indication = null) { }
            .background(Brush.verticalGradient(listOf(
                Color.Transparent,
                Color.Black.copy(if (glassActive) 0.24f else 0.80f),
                Color.Black.copy(if (glassActive) 0.42f else 0.94f)
            )))
            .navigationBarsPadding().displayCutoutPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        if (sleepLeft > 0) {
            Text("${T.sleepTimer} ${sleepLeft / 60}:${"%02d".format(sleepLeft % 60)}",
                fontSize = 9.sp, color = Amber)
        }
        // v3.31：Liquid Glass 滑杆（与 iOS 界面同一套手感）
        com.duplayer.app.ui.ios.IosGlassSlider(
            value = if (seeking) dragValue
                    else if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = onSeekChange, onValueChangeFinished = onSeekCommit,
            activeColor = Cyan, inactiveColor = Color.White.copy(0.22f)
        )
        Row(Modifier.fillMaxWidth()) {
            Text(formatDuration(position), fontSize = 11.sp, color = Color.White)
            Spacer(Modifier.weight(1f))
            Text(formatDuration(duration), fontSize = 11.sp, color = Muted)
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly) {
            IconButton(onClick = onPrev, enabled = hasPrev) {
                Icon(Icons.Default.SkipPrevious, T.prev,
                    tint = if (hasPrev) Color.White else Color.Gray, modifier = Modifier.size(28.dp))
            }
            Surface(shape = CircleShape, color = Cyan.copy(0.16f),
                border = BorderStroke(1.dp, Cyan.copy(0.55f)),
                modifier = Modifier.size(52.dp).clickable { onToggle() }) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        T.play, tint = Color.White, modifier = Modifier.size(28.dp))
                }
            }
            IconButton(onClick = onNext, enabled = hasNext) {
                Icon(Icons.Default.SkipNext, T.next,
                    tint = if (hasNext) Color.White else Color.Gray, modifier = Modifier.size(28.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            var speedOpen by remember { mutableStateOf(false) }
            Box {
                GlassSurface(role = GlassRole.Capsule, shape = RoundedCornerShape(8.dp),
                    systemModifier = Modifier.background(Cyan.copy(0.14f), RoundedCornerShape(8.dp))) {
                Text("${"%.2g".format(speed.toDouble())}×",
                    Modifier.clickable { speedOpen = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    fontSize = 11.sp, color = Cyan, fontWeight = FontWeight.Bold)
                }
                DropdownMenu(expanded = speedOpen, onDismissRequest = { speedOpen = false },
                    modifier = Modifier.background(Color(0xFF171722))) {
                    listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
                        .forEach { v ->
                            DropdownMenuItem(text = { Text("${v}×", color = Color.White) },
                                onClick = { onSpeed(v); speedOpen = false })
                        }
                }
            }
            if (showVideoActions) MiniAction(Icons.Default.AspectRatio, T.aspect) { onPanel("aspect") }
            MiniAction(Icons.Default.Subtitles, T.subtitles) { onPanel("subs") }
            MiniAction(Icons.Default.GraphicEq, T.audioTrack) { onPanel("audio") }
            MiniAction(Icons.Default.QueueMusic, T.playlist) { onPanel("playlist") }
            if (showVideoActions) MiniAction(Icons.Default.Flip, T.mirror) { onToggleMirror() }
            else MiniAction(Icons.Default.Info, T.more) { onPanel("more") }
            if (showVideoActions) {
                MiniAction(
                    if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                    T.fullscreen
                ) { onFullscreen() }
                MiniAction(Icons.Default.PictureInPictureAlt, T.pip) { onPip() }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.VolumeUp, null, tint = Muted, modifier = Modifier.size(15.dp))
            com.duplayer.app.ui.ios.IosGlassSlider(
                value = volume.toFloat(), onValueChange = { onVolume(it.toInt()) },
                valueRange = 0f..volumeMax.toFloat(), modifier = Modifier.weight(1f),
                activeColor = Violet, inactiveColor = Color.White.copy(0.15f))
            Text("$volume%", fontSize = 10.sp, color = Muted)
        }
    }
}

@Composable
private fun MiniAction(icon: androidx.compose.ui.graphics.vector.ImageVector,
                       label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onClick() }.padding(horizontal = 3.dp)) {
        Icon(icon, label, tint = Color.White.copy(0.86f), modifier = Modifier.size(19.dp))
        Text(label, fontSize = 8.sp, color = Muted)
    }
}

/** 右侧功能面板：字幕 / 比例 / 音轨EQ / 播放列表 / 更多 */
@Composable
private fun PlayerPanel(
    panel: String, item: MediaItem, queue: List<MediaItem>,
    engine: VlcEngine, settings: PlayerSettings, store: SettingsStore,
    currentSpeed: Float = settings.defaultSpeed,
    subRefresh: Int = 0,
    glassActive: Boolean = false,
    onClose: () -> Unit, onImportSub: () -> Unit,
    onSubDeleted: () -> Unit = {},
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
    LaunchedEffect(panel, subRefresh) {
        delay(400); spu = engine.spuTracks(); aud = engine.audioTracks()
        delay(700); spu = engine.spuTracks()   // 外挂字幕挂载后再刷一次
    }
    Surface(
        color = Color(0xFF0E0E18).copy(if (glassActive) 0.36f else 0.95f),
        border = BorderStroke(1.dp, Color.White.copy(if (glassActive) 0.20f else 0.10f)),
        shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
        modifier = Modifier.fillMaxHeight().width(312.dp)
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when (panel) {
                    "subs" -> T.subtitles; "aspect" -> str("画面比例", "Aspect ratio")
                    "audio" -> str("音轨与音效", "Audio & EQ")
                    "playlist" -> T.playlist; "more" -> T.more
                    else -> ""
                }, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, T.close, tint = Color.White)
                }
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (panel) {
                    "subs" -> {
                        item {
                            Button(onClick = onImportSub, modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Violet)) {
                                Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(8.dp))
                                Text(T.importSub, fontSize = 12.sp)
                            }
                        }
                        item {
                            SwitchRow(T.enableSub, null, settings.subtitleEnabled) { v ->
                                store.update { it.copy(subtitleEnabled = v) }
                                engine.setSubtitleEnabled(v)
                                onToast(if (v) T.subOn else T.subOff)
                            }
                        }
                        item { Text("${T.subTracks} (${spu.size})", fontSize = 11.sp, color = Cyan) }
                        if (spu.isEmpty()) item {
                            Text(T.noSubTrack, fontSize = 11.sp, color = Muted)
                        }
                        items(spu) { t ->
                            Surface(shape = RoundedCornerShape(10.dp), color = Color.White.copy(0.05f),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    engine.setSpuTrack(t.id); onToast("${t.name}")
                                }) {
                                Text(t.name, Modifier.padding(12.dp), fontSize = 12.sp,
                                    color = Color.White)
                            }
                        }
                        item {
                            Surface(shape = RoundedCornerShape(10.dp), color = Color.White.copy(0.05f),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    engine.setSpuTrack(-1); onToast(T.subOff)
                                }) {
                                Text(T.closeSub, Modifier.padding(12.dp), fontSize = 12.sp, color = Pink)
                            }
                        }
                        // 已导入的字幕文件（可切换 / 删除）
                        if (subFiles.isNotEmpty()) item {
                            Text(str("已导入字幕", "Imported subtitles"), fontSize = 11.sp,
                                color = Cyan, modifier = Modifier.padding(top = 8.dp))
                        }
                        items(subFiles) { (name, path) ->
                            Row(Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(name, Modifier.weight(1f).clickable {
                                    engine.addSubtitle(path); onToast(T.subLoaded)
                                }, fontSize = 10.sp, color = Color.White,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(onClick = {
                                    store.deleteSubtitle(path)
                                    if (engine.currentSubtitle() == path) engine.clearSubtitle()
                                    onSubDeleted()
                                }) { Icon(Icons.Default.Delete, null, tint = Muted,
                                    modifier = Modifier.size(16.dp)) }
                            }
                        }
                        item {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    val d = settings.subtitleDelayMs - 250
                                    store.update { it.copy(subtitleDelayMs = d) }
                                    engine.setSubtitleDelay(d)
                                }, modifier = Modifier.weight(1f)) { Text(str("提前 250ms", "-250ms"), fontSize = 11.sp) }
                                Button(onClick = {
                                    val d = settings.subtitleDelayMs + 250
                                    store.update { it.copy(subtitleDelayMs = d) }
                                    engine.setSubtitleDelay(d)
                                }, modifier = Modifier.weight(1f)) { Text(str("延后 250ms", "+250ms"), fontSize = 11.sp) }
                            }
                            Text("${T.subDelay}: ${settings.subtitleDelayMs} ms",
                                fontSize = 10.sp, color = Muted, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                    "aspect" -> {
                        items(AspectMode.entries) { m ->
                            val selected = settings.aspect == m.name
                            Surface(shape = RoundedCornerShape(10.dp),
                                color = if (selected) Cyan.copy(0.18f) else Color.White.copy(0.05f),
                                border = BorderStroke(1.dp,
                                    if (selected) Cyan.copy(0.6f) else Color.Transparent),
                                modifier = Modifier.fillMaxWidth().clickable { onAspect(m) }) {
                                Text(m.localizedLabel, Modifier.padding(12.dp), fontSize = 13.sp,
                                    color = if (selected) Cyan else Color.White)
                            }
                        }
                        item {
                            Text("${T.zoom} ${"%.2f".format(settings.zoom)}×",
                                fontSize = 11.sp, color = Cyan, modifier = Modifier.padding(top = 8.dp))
                            Slider(value = settings.zoom, onValueChange = onZoom, valueRange = 0.5f..2f,
                                colors = SliderDefaults.colors(thumbColor = Cyan, activeTrackColor = Cyan))
                        }
                    }
                    "audio" -> {
                        item { Text("${T.audioTracks} (${aud.size})", fontSize = 11.sp, color = Cyan) }
                        if (aud.isEmpty()) item { Text(T.noAudioTrack, fontSize = 11.sp, color = Muted) }
                        items(aud) { t ->
                            Surface(shape = RoundedCornerShape(10.dp), color = Color.White.copy(0.05f),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    engine.setAudioTrack(t.id); onToast(T.trackSwitched)
                                }) {
                                Text(t.name, Modifier.padding(12.dp), fontSize = 12.sp, color = Color.White)
                            }
                        }
                        item {
                            Text(T.eqPresets, fontSize = 11.sp, color = Cyan,
                                modifier = Modifier.padding(top = 10.dp))
                            val presets = remember { engine.eqPresets() }
                            ChoiceRow(T.eq,
                                listOf(-1 to str("关闭", "Off")) + presets.mapIndexed { i, n -> i to n },
                                settings.eqPreset) { v ->
                                store.update { it.copy(eqPreset = v, eqCustom = false) }
                                engine.updateSettings(store.state.value)
                            }
                        }
                        item {
                            SwitchRow(str("自定义 EQ", "Custom EQ"),
                                str("10 段频段 + 前置放大", "10 bands + preamp"),
                                settings.eqCustom) { v ->
                                store.update { it.copy(eqCustom = v) }
                                engine.updateSettings(store.state.value)
                            }
                        }
                        if (settings.eqCustom) {
                            item {
                                val parts = settings.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                                SliderRow(T.eqPreamp, "%.1f dB".format(settings.eqPreamp),
                                    settings.eqPreamp, -20f..20f) { v ->
                                    store.update { it.copy(eqPreamp = v) }
                                    engine.updateSettings(store.state.value)
                                }
                            }
                            items(List(bandCount) { it }) { i ->
                                val parts = settings.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                                val cur = parts.getOrElse(i) { 0f }
                                val freq = engine.eqBandFreq(i)
                                val label = if (freq >= 1000) "%.1f kHz".format(freq / 1000f)
                                            else "${freq.toInt()} Hz"
                                SliderRow(label, "%.1f dB".format(cur), cur, -20f..20f) { v ->
                                    val next = MutableList(bandCount) { j -> parts.getOrElse(j) { 0f } }
                                    next[i] = v
                                    store.update { it.copy(eqBands = next.joinToString(",")) }
                                    engine.updateSettings(store.state.value)
                                }
                            }
                        }
                        item {
                            SliderRow(T.audioSync, "${settings.audioDelayMs} ms",
                                settings.audioDelayMs.toFloat(), -1000f..1000f) { v ->
                                store.update { it.copy(audioDelayMs = v.toLong()) }
                                engine.updateSettings(store.state.value)
                            }
                        }
                    }
                    "playlist" -> {
                        items(queue) { m ->
                            val current = m.id == item.id
                            Surface(shape = RoundedCornerShape(10.dp),
                                color = if (current) Violet.copy(0.22f) else Color.White.copy(0.045f),
                                border = BorderStroke(1.dp,
                                    if (current) Violet.copy(0.55f) else Color.Transparent),
                                modifier = Modifier.fillMaxWidth().clickable { onSelectItem(m) }) {
                                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (m.isVideo) Icons.Default.Movie else Icons.Default.MusicNote,
                                        null, tint = if (current) Cyan else Muted,
                                        modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(m.name, fontSize = 11.sp, color = Color.White,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${m.durationText} · ${m.sizeText}",
                                            fontSize = 9.sp, color = Muted)
                                    }
                                }
                            }
                        }
                    }
                    "more" -> {
                        item {
                            ChoiceRow(str("解码内核", "Decoder kernel"),
                                listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"), 2 to str("Turbo 直出", "Turbo")),
                                settings.decodeMode) { v ->
                                store.update { it.copy(decodeMode = v) }
                                engine.updateSettings(store.state.value)
                                onClose()
                            }
                        }
                        item {
                            if (item.isVideo) {
                                SwitchRow(T.audioMode,
                                    str("只听音频，后台不渲染画面", "Audio only, no video rendering"),
                                    settings.audioOnlyMode) { onToggleAudioOnly() }
                                SwitchRow(T.mirrorFlip,
                                    str("水平翻转画面", "Flip horizontally"),
                                    settings.mirrorFlip) { onToggleMirror() }
                            }
                            if (!item.isVideo || settings.audioOnlyMode) {
                                ClickRow(T.changeCover, "") { onChangeCover() }
                                ClickRow(str("恢复默认封面", "Reset cover"), "") { onClearCover() }
                            }
                            ClickRow(T.exportMp3, str("保存到音乐 / DuPlayer", "Save to Music/DuPlayer")) {
                                onExportMp3()
                            }
                            // 字幕导入的可靠入口：顶栏「更多」面板里直接调起系统文件选择器
                            ClickRow(str("导入外挂字幕", "Import subtitle"),
                                "SRT / ASS / SSA / VTT") { onImportSub() }
                        }
                        item {
                            Button(
                                onClick = { com.duplayer.app.ui.MediaInfoLauncher.show(item) },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Cyan)
                            ) {
                                Icon(Icons.Default.Info, null, tint = Color.Black,
                                    modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(str("查看完整属性", "Full metadata"), fontSize = 12.sp, color = Color.Black)
                            }
                        }
                        item {
                            InfoLine(T.fileName, item.name)
                            InfoLine(T.format, item.ext)
                            InfoLine(T.resolution, "${item.width} × ${item.height}")
                            InfoLine(T.duration, item.durationText)
                            InfoLine(T.size, item.sizeText)
                            InfoLine(T.folder, item.bucket)
                            InfoLine(T.path, item.path.ifEmpty { item.uri })
                            InfoLine(T.subtitles, item.subtitle.ifEmpty { T.unknown })
                            InfoLine(T.decodeEngine, "LibVLC 3.6")
                        }
                        item {
                            Spacer(Modifier.height(8.dp))
                            Text(T.gestures, fontSize = 11.sp, color = Cyan)
                            Text(T.gestureText, fontSize = 11.sp, color = Muted, lineHeight = 18.sp,
                                modifier = Modifier.padding(top = 6.dp))
                        }
                        item {
                            Button(onClick = {
                                onSpeedGlobal(currentSpeed); onToast(T.saved)
                            }, modifier = Modifier.fillMaxWidth()) { Text(T.saveSpeed) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoLine(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(k, fontSize = 11.sp, color = Muted, modifier = Modifier.width(72.dp))
        Text(v, fontSize = 11.sp, color = Color.White, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ClassicStageBox(
    source: com.kyant.backdrop.Backdrop?,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit
) {
    androidx.compose.runtime.CompositionLocalProvider(
        com.duplayer.app.ui.glass.LocalClassicBackdrop provides source
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black), content = content)
    }
}
