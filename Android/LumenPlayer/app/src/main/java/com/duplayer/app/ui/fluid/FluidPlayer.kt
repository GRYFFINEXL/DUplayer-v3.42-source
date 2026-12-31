package com.duplayer.app.ui.fluid

import com.duplayer.app.ui.DuVideoSurface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.duplayer.app.data.*
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.T
import com.duplayer.app.ui.rememberLoopClock
import com.duplayer.app.ui.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 「虚幻流体」播放页。
 *
 * 与经典 / NEO 播放页共用同一个 [VlcEngine] 与同一套播放时序（续播、轮询、手势、
 * 睡眠定时、导出、字幕导入），只重做视觉层：
 * - 视频层仍是独立的 [VLCVideoLayout]（PiP / 镜像 / 硬解全部沿用引擎实现）；
 * - 控制层是一块**悬浮流体甲板**：圆角玻璃 + 液态进度条 + 会自转的播放环；
 * - 音频页是一枚旋转的虹彩光环 + 液面波纹，封面跟着节拍缓慢浮动。
 */
@Composable
fun FluidPlayerScreen(
    item: MediaItem,
    engine: VlcEngine,
    store: SettingsStore,
    queue: List<MediaItem>,
    playOptions: PlayOptions = PlayOptions(),
    playToken: Int = 0,
    hasNext: Boolean,
    hasPrev: Boolean,
    pipMode: Boolean,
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
    var exporting by remember { mutableStateOf(false) }

    val audioOnly = s.audioOnlyMode && item.isVideo
    val showVideoStage = item.isVideo && !audioOnly
    val clock = rememberLoopClock(fps = 20, label = "fluidplayer")

    val subPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {}
            val path = store.importSubtitle(uri)
            if (path != null) {
                val ok = engine.addSubtitle(path)
                toast = if (ok) T.subLoaded else T.subFailed
                if (ok) onSubtitleImported(path)
            } else toast = T.subFailed + " (SRT/ASS/VTT)"
        }
    }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {}
            val p = store.importCover(item.id, uri)
            if (p != null) { coverVersion++; toast = T.coverSaved } else toast = T.exportFail
        }
    }

    // 进度轮询：与经典 / NEO 页完全一致的分级频率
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
            delay(7000)
            showControls = false
        }
    }

    LaunchedEffect(s.sleepTimerMin, item.id) {
        sleepLeft = s.sleepTimerMin * 60
        while (sleepLeft > 0) {
            delay(1000)
            sleepLeft--
            if (sleepLeft == 0) { engine.pause(); toast = T.sleepEnd }
        }
    }

    LaunchedEffect(toast) { if (toast != null) { delay(2400); toast = null } }

    DisposableEffect(item.id, item.type) {
        onDispose {
            if (s.resumePlayback) {
                val t = runCatching { engine.getTime() }.getOrDefault(0L)
                val realLen = runCatching { engine.getLength() }.getOrDefault(0L)
                if (t > 3000L && (realLen <= 0L || t < realLen - 3000L)) store.setPosition(item, t)
            }
        }
    }

    LaunchedEffect(exporting) {
        if (!exporting) return@LaunchedEffect
        val r = MediaExporter.export(ctx, item)
        exporting = false
        toast = if (r.ok) "${T.exportDone}: ${r.fileName}" else "${T.exportFail}: ${r.detail}"
    }

    fun togglePlay() { engine.togglePlay(); showControls = true }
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
    }

    val progressFrac = if (seeking) dragValue
                        else if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (item.isVideo) DuVideoSurface(engine, mirror = s.mirrorFlip && !audioOnly, gen = es.kernelGen)
        if (!showVideoStage) {
            FluidAudioStage(item, albumArt, es.playing, clock, audioOnly)
        }

        if (!pipMode) {
            // ---- 手势层 ----
            if (!locked) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { showControls = !showControls },
                                onDoubleTap = { togglePlay() }
                            )
                        }
                        .pointerInput(Unit) {
                            var accX = 0f; var accY = 0f; var mode = 0; var startX = 0f
                            detectDragGestures(
                                onDragStart = { o -> accX = 0f; accY = 0f; mode = 0; startX = o.x },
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
                                            val delta = (drag.x / size.width) * duration * 1.6f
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
                                            brightness = (brightness - drag.y / size.height * 1.4f)
                                                .coerceIn(0.02f, 1f)
                                            onBrightness(brightness)
                                            gestureHint = "${T.brightness} ${(brightness * 100).toInt()}%"
                                        }
                                    }
                                },
                                onDragEnd = {
                                    if (mode == 1 && seeking) {
                                        val target = (dragValue * duration).toLong()
                                        engine.seek(target); position = target
                                    }
                                    seeking = false; mode = 0; gestureHint = null
                                    showControls = true
                                }
                            )
                        }
                )
            }

            // ---- 顶部 ----
            AnimatedVisibility(
                visible = showControls && !locked,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()
            ) {
                FluidTopBar(
                    title = item.name.substringBeforeLast('.'),
                    meta = "${es.decodeMode} · ${item.ext} · ${item.sizeText}",
                    onMetaClick = { decoderPicker = true },
                    audioOnly = audioOnly,
                    showAudioToggle = item.isVideo,
                    onBack = onBack,
                    onAudioOnly = { toggleAudioOnly() },
                    onLock = { locked = true; showControls = false },
                    onSettings = onSettings
                )
            }
            if (!showControls && !locked) {
                Box(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 12.dp, top = 10.dp)) {
                    FluidIconOrb(Icons.Default.ArrowBack, T.back, size = 36.dp) { onBack() }
                }
            }

            // ---- 暂停时中央播放环 ----
            if (!locked && !es.playing && panel == null && es.error == null) {
                Box(Modifier.align(Alignment.Center).size(150.dp), contentAlignment = Alignment.Center) {
                    FluidDial(
                        Modifier.fillMaxSize(),
                        clock = clock,
                        progress = progressFrac,
                        spinning = es.buffering,
                        strokeWidth = 2.5.dp
                    )
                    FluidPlayOrb(
                        playing = false,
                        size = 84.dp,
                        onClick = { togglePlay() }
                    )
                }
            }

            // ---- 底部甲板 ----
            AnimatedVisibility(
                visible = showControls && !locked,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut()
            ) {
                FluidControlDeck(
                    item = item,
                    es = es,
                    progress = progressFrac,
                    position = position,
                    duration = duration,
                    speed = speed,
                    volume = volume,
                    clock = clock,
                    sleepLeft = sleepLeft,
                    onSeekStart = { seeking = true },
                    onSeek = { f -> dragValue = f; seeking = true },
                    onSeekEnd = { f ->
                        val target = (f.coerceIn(0f, 1f) * duration).toLong()
                        engine.seek(target); position = target; seeking = false
                    },
                    onToggle = { togglePlay() },
                    onPrev = onPrev,
                    onNext = onNext,
                    hasPrev = hasPrev,
                    hasNext = hasNext,
                    onSpeed = { speed = it; engine.setSpeed(it); showControls = true },
                    onVolume = { volume = it; engine.setVolume(it) },
                    onPanel = { panel = it },
                    onMirror = { toggleMirror() },
                    onPip = onPip,
                    onFullscreen = onToggleFullscreen,
                    onBack = onBack
                )
            }

            // ---- 手势提示 ----
            if (gestureHint != null) {
                Box(
                    Modifier.align(Alignment.Center).clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(0.62f))
                        .padding(horizontal = 18.dp, vertical = 11.dp)
                ) {
                    Text(gestureHint!!, color = Fluid.Text, fontSize = 12.sp, fontFamily = Fluid.Mono)
                }
            }

            // ---- 错误态 ----
            if (es.error != null) {
                Box(Modifier.align(Alignment.Center).padding(28.dp)) {
                    Column(
                        Modifier
                            .clip(RoundedCornerShape(28.dp))
                            .background(fluidGlass())
                            .padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(es.error!!, color = Fluid.Text, fontSize = 12.sp,
                            lineHeight = 18.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        Spacer(Modifier.height(6.dp))
                        Text("$duration", color = Color.Transparent, fontSize = 1.sp)
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FluidGhostPill(T.softRetry) { engine.retrySoftware() }
                            FluidPrimaryPill(T.back) { onBack() }
                        }
                    }
                }
            }

            if (decoderPicker) {
                com.duplayer.app.ui.DecoderPickerDialog(
                    selected = s.decodeMode,
                    onPick = { v ->
                        store.update { it.copy(decodeMode = v) }
                        engine.updateSettings(store.state.value)
                        decoderPicker = false
                        toast = str("已切换解码内核", "Decoder switched")
                    },
                    onDismiss = { decoderPicker = false }
                )
            }

            if (toast != null) {
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 190.dp)
                        .clip(RoundedCornerShape(50)).background(Color.Black.copy(0.7f))
                        .padding(horizontal = 16.dp, vertical = 9.dp)
                ) {
                    Text(toast!!, color = Fluid.Text, fontSize = 10.sp, fontFamily = Fluid.Mono)
                }
            }

            // ---- 解锁按钮 ----
            if (locked) {
                Box(
                    Modifier.align(Alignment.CenterEnd).padding(end = 14.dp)
                        .clip(RoundedCornerShape(50)).background(Color.Black.copy(0.45f))
                        .clickable { locked = false; showControls = true }
                        .padding(14.dp)
                ) {
                    Icon(Icons.Default.LockOpen, T.unlock, tint = Fluid.Text, modifier = Modifier.size(20.dp))
                }
            }
        }

        // ---- 面板 ----
        FluidPanels(
            panel = panel,
            item = item,
            engine = engine,
            store = store,
            settings = s,
            queue = queue,
            speed = speed,
            exporting = exporting,
            sleepLeft = sleepLeft,
            onDismiss = { panel = null },
            onSpeed = { speed = it; engine.setSpeed(it) },
            onSelect = { picked -> panel = null; onSelectItem(picked) },
            onImportSub = { subPicker.launch(arrayOf("application/x-subrip", "text/*", "*/*")) },
            onExport = { exporting = true },
            onAudioOnly = { toggleAudioOnly() },
            onCover = { coverPicker.launch(arrayOf("image/*")) },
            onClearCover = { store.clearCover(item.id); coverVersion++; toast = T.coverCleared },
            onSeekTo = { ms -> engine.seek(ms); position = ms },
            onToast = { toast = it },
            onSleep = { min ->
                store.update { it.copy(sleepTimerMin = min) }
                sleepLeft = min * 60
            }
        )
    }
}

// ---------------- 视频层 ----------------

// ---------------- 顶部 ----------------

@Composable
private fun FluidTopBar(
    title: String,
    meta: String,
    onMetaClick: () -> Unit,
    audioOnly: Boolean,
    showAudioToggle: Boolean,
    onBack: () -> Unit,
    onAudioOnly: () -> Unit,
    onLock: () -> Unit,
    onSettings: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(50))
                .background(Color.Black.copy(0.45f))
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FluidIconOrb(Icons.Default.ArrowBack, T.back, size = 36.dp) { onBack() }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f).padding(horizontal = 2.dp)) {
                Text(
                    title, color = Fluid.Text, fontSize = 12.5.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(meta, color = Fluid.IrisB, fontSize = 8.sp, fontFamily = Fluid.Mono,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { onMetaClick() })
                    if (audioOnly) {
                        Spacer(Modifier.width(6.dp))
                        FluidTag(str("纯音频", "audio"), Fluid.Ember, filled = true)
                    }
                }
            }
            if (showAudioToggle) {
                FluidIconOrb(Icons.Default.Headphones, T.audioMode, size = 36.dp, active = audioOnly) { onAudioOnly() }
            }
            Spacer(Modifier.width(6.dp))
            FluidIconOrb(Icons.Default.Settings, T.settings, size = 36.dp) { onSettings() }
            Spacer(Modifier.width(6.dp))
            FluidIconOrb(Icons.Default.Lock, T.lock, size = 36.dp) { onLock() }
        }
    }
}

// ---------------- 播放环 ----------------

@Composable
private fun FluidPlayOrb(playing: Boolean, size: Dp, onClick: () -> Unit) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val sc by animateFloatAsState(if (pressed) 0.9f else 1f, label = "orbScale")
    Box(
        Modifier
            .size(size)
            .graphicsLayer { scaleX = sc; scaleY = sc }
            .clip(RoundedCornerShape(50))
            .background(fluidIrisLine())
            .clickable(interactionSource = src, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
            T.play, tint = Fluid.Ink, modifier = Modifier.size(size * 0.42f)
        )
    }
}

// ---------------- 音频舞台 ----------------

@Composable
private fun FluidAudioStage(
    item: MediaItem,
    albumArt: android.graphics.Bitmap?,
    playing: Boolean,
    clock: State<Long>,
    audioOnly: Boolean
) {
    Box(Modifier.fillMaxSize()) {
        FluidBackdrop(Modifier.fillMaxSize(), clock = clock, intensity = 1.15f)
        // 底部液面
        FluidWaves(
            Modifier.fillMaxWidth().height(300.dp).align(Alignment.BottomCenter)
                .padding(bottom = 40.dp),
            clock = clock,
            amplitude = if (playing) 1f else 0.35f
        )

        Column(
            Modifier.fillMaxSize().padding(top = 96.dp, bottom = 176.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(Modifier.size(272.dp), contentAlignment = Alignment.Center) {
                FluidDial(Modifier.fillMaxSize(), clock = clock, progress = 0.42f, spinning = playing, strokeWidth = 1.5.dp)
                // 轨道上的小光点
                Canvas(Modifier.fillMaxSize()) {
                    val t = clock.value / 1000f
                    for (i in 0 until 3) {
                        val a = t * (0.5f + i * 0.22f) + i * 2.1f
                        val r = size.minDimension / 2f - 10f
                        drawCircle(
                            Fluid.IrisC.copy(0.75f - i * 0.2f),
                            radius = 3.5f - i,
                            center = Offset(
                                size.width / 2f + r * cos(a),
                                size.height / 2f + r * sin(a)
                            )
                        )
                    }
                }
                // 封面
                Box(
                    Modifier
                        .size(216.dp)
                        .clip(RoundedCornerShape(28.dp))
                        .background(fluidGlass()), contentAlignment = Alignment.Center
                ) {
                    val b = albumArt
                    if (b != null) {
                        androidx.compose.foundation.Image(
                            b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop
                        )
                        Box(
                            Modifier.matchParentSize().background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(0.25f))
                                )
                            )
                        )
                    } else {
                        Icon(Icons.Default.GraphicEq, null, tint = Fluid.Text.copy(0.55f),
                            modifier = Modifier.size(56.dp))
                    }
                    if (audioOnly) {
                        FluidTag(
                            str("纯音频", "AUDIO ONLY"), Fluid.Ember, filled = true,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(
                item.name.substringBeforeLast('.'),
                color = Fluid.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 36.dp)
            )
            Spacer(Modifier.height(6.dp))
            Text(
                (if (item.artist.isBlank() || item.artist == "<unknown>") str("未知艺术家", "Unknown artist") else item.artist)
                    + " · " + item.ext,
                color = Fluid.Dim, fontSize = 9.5.sp, fontFamily = Fluid.Mono,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

// ---------------- 底部甲板 ----------------

@Composable
private fun FluidControlDeck(
    item: MediaItem,
    es: VlcEngine.State,
    progress: Float,
    position: Long,
    duration: Long,
    speed: Float,
    volume: Int,
    clock: State<Long>,
    sleepLeft: Int,
    onSeekStart: () -> Unit,
    onSeek: (Float) -> Unit,
    onSeekEnd: (Float) -> Unit,
    onToggle: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    hasPrev: Boolean,
    hasNext: Boolean,
    onSpeed: (Float) -> Unit,
    onVolume: (Int) -> Unit,
    onPanel: (String) -> Unit,
    onMirror: () -> Unit,
    onPip: () -> Unit,
    onFullscreen: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(30.dp))
            .background(Color.Black.copy(0.55f))
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        // 进度
        FluidSeek(
            progress = progress,
            onStart = onSeekStart,
            onSeek = onSeek,
            onEnd = onSeekEnd
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatDuration(position), color = Fluid.Text, fontSize = 9.5.sp, fontFamily = Fluid.Mono)
            Spacer(Modifier.weight(1f))
            if (sleepLeft > 0) {
                Text(
                    "⏻ ${formatDuration(sleepLeft * 1000L)}",
                    color = Fluid.Ember, fontSize = 9.5.sp, fontFamily = Fluid.Mono
                )
                Spacer(Modifier.width(10.dp))
            }
            Text(formatDuration(if (duration > 0) duration else item.duration),
                color = Fluid.Dim, fontSize = 9.5.sp, fontFamily = Fluid.Mono)
        }

        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FluidIconOrb(
                Icons.Default.SkipPrevious, T.prev, size = 40.dp,
                tint = if (hasPrev) Fluid.Text else Fluid.Faint
            ) { if (hasPrev) onPrev() }
            Spacer(Modifier.width(10.dp))
            Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                FluidDial(Modifier.fillMaxSize(), clock = clock, progress = progress,
                    spinning = es.buffering, strokeWidth = 2.dp)
                FluidPlayOrb(playing = es.playing, size = 46.dp) { onToggle() }
            }
            Spacer(Modifier.width(10.dp))
            FluidIconOrb(
                Icons.Default.SkipNext, T.next, size = 40.dp,
                tint = if (hasNext) Fluid.Text else Fluid.Faint
            ) { if (hasNext) onNext() }
            Spacer(Modifier.weight(1f))
            // 倍速
            DeckChip(
                icon = Icons.Default.Speed,
                label = "${"%.2g".format(speed.toDouble())}×",
                active = speed != 1f
            ) { onPanel("speed") }
            Spacer(Modifier.width(8.dp))
            // 音量（点开面板）
            DeckChip(Icons.Default.VolumeUp, "$volume%") { onPanel("volume") }
        }

        Spacer(Modifier.height(10.dp))
        // 两排均分，任何屏幕宽度都不会把「小窗 / 全屏 / 更多」挤出屏幕
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DeckChip2(Icons.Default.Subtitles, T.subtitles, Modifier.weight(1f)) { onPanel("subs") }
            if (item.isVideo) {
                DeckChip2(Icons.Default.AspectRatio, T.aspect, Modifier.weight(1f)) { onPanel("aspect") }
            }
            DeckChip2(Icons.Default.GraphicEq, T.audioTrack, Modifier.weight(1f)) { onPanel("audio") }
            DeckChip2(Icons.Default.QueueMusic, T.playlist, Modifier.weight(1f)) { onPanel("list") }
            if (!item.isVideo) {
                DeckChip2(Icons.Default.Tune, T.more, Modifier.weight(1f)) { onPanel("more") }
            }
        }
        if (item.isVideo) {
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DeckChip2(Icons.Default.Flip, T.mirror, Modifier.weight(1f)) { onMirror() }
                DeckChip2(Icons.Default.PictureInPictureAlt, T.pip, Modifier.weight(1f)) { onPip() }
                DeckChip2(Icons.Default.Fullscreen, T.fullscreen, Modifier.weight(1f)) { onFullscreen() }
                DeckChip2(Icons.Default.Tune, T.more, Modifier.weight(1f)) { onPanel("more") }
            }
        }
    }
}

@Composable
private fun DeckChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Row(
        Modifier
            .fluidTilt(pressed, maxDeg = 7f, targetScale = 0.92f)
            .clip(RoundedCornerShape(50))
            .then(
                if (active) Modifier.background(fluidIrisLine())
                else Modifier.background(Color.White.copy(0.07f))
            )
            .clickable(interactionSource = src, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, label, tint = if (active) Fluid.Ink else Fluid.Text.copy(0.85f),
            modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            color = if (active) Fluid.Ink else Fluid.Text.copy(0.85f),
            fontSize = 9.5.sp, fontFamily = Fluid.Mono, maxLines = 1
        )
    }
}

/** 均分宽度的甲板芯片（RowScope 里用 weight）。 */
@Composable
private fun RowScope.DeckChip2(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Row(
        modifier
            .fluidTilt(pressed, maxDeg = 7f, targetScale = 0.92f)
            .clip(RoundedCornerShape(50))
            .then(
                if (active) Modifier.background(fluidIrisLine())
                else Modifier.background(Color.White.copy(0.07f))
            )
            .clickable(interactionSource = src, indication = null, onClick = onClick)
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(icon, label, tint = if (active) Fluid.Ink else Fluid.Text.copy(0.85f),
            modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            color = if (active) Fluid.Ink else Fluid.Text.copy(0.85f),
            fontSize = 9.sp, fontFamily = Fluid.Mono, maxLines = 1
        )
    }
}

/** 液态进度条：点击跳转 + 拖动预览 + 松手提交。 */
@Composable
private fun FluidSeek(
    progress: Float,
    onStart: () -> Unit,
    onSeek: (Float) -> Unit,
    onEnd: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var local by remember { mutableFloatStateOf(progress) }
    var dragging by remember { mutableStateOf(false) }
    val shown = if (dragging) local else progress
    Box(
        modifier
            .fillMaxWidth()
            .height(30.dp)
            .pointerInput(Unit) {
                detectTapGestures { o ->
                    val f = (o.x / size.width).coerceIn(0f, 1f)
                    local = f; onSeek(f); onEnd(f)
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { o ->
                        dragging = true; onStart()
                        val f = (o.x / size.width).coerceIn(0f, 1f)
                        local = f; onSeek(f)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val f = (change.position.x / size.width).coerceIn(0f, 1f)
                        local = f; onSeek(f)
                    },
                    onDragEnd = { dragging = false; onEnd(local) },
                    onDragCancel = { dragging = false; onEnd(local) }
                )
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val h = 7.dp.toPx()
            drawRoundRect(
                Color.White.copy(0.14f),
                topLeft = Offset(0f, cy - h / 2),
                size = Size(size.width, h),
                cornerRadius = CornerRadius(h / 2)
            )
            drawRoundRect(
                brush = fluidIrisLine(),
                topLeft = Offset(0f, cy - h / 2),
                size = Size(size.width * shown, h),
                cornerRadius = CornerRadius(h / 2)
            )
            val cx = size.width * shown
            drawCircle(Fluid.IrisB.copy(0.35f), radius = 11.dp.toPx(), center = Offset(cx, cy))
            drawCircle(Color.White, radius = 7.dp.toPx(), center = Offset(cx, cy))
        }
    }
}
