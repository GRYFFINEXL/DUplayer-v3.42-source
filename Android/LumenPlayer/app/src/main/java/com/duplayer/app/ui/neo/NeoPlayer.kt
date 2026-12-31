package com.duplayer.app.ui.neo

import com.duplayer.app.ui.DuVideoSurface
import com.duplayer.app.data.localizedLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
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
 * NEO 播放页。
 *
 * 与经典播放页**共用同一个 VlcEngine 与同一份播放逻辑**（轮询、续播、睡眠定时、
 * 手势、面板、导出），只重做视觉层：所有控件是方框 + 发丝线 + 等宽读数，
 * 视频层依旧是那个独立的 VLCVideoLayout（PiP / 镜像 / 呼吸灯全部沿用引擎实现）。
 */
@Composable
fun NeoPlayerScreen(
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
    var exportMsg by remember { mutableStateOf<String?>(null) }

    val audioOnly = s.audioOnlyMode && item.isVideo
    val showVideoStage = item.isVideo && !audioOnly
    val clock = rememberLoopClock(fps = 20, label = "neoplayer")

    val subPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try { ctx.contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            val path = store.importSubtitle(uri)
            if (path != null) {
                val ok = engine.addSubtitle(path)
                toast = if (ok) T.subLoaded else T.subFailed
            } else toast = T.subFailed + " (SRT/ASS/VTT)"
        }
    }
    val coverPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try { ctx.contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
            val p = store.importCover(item.id, uri)
            if (p != null) { coverVersion++; toast = T.coverSaved } else toast = T.exportFail
        }
    }

    // 进度轮询：与经典页完全一致的分级频率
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
            delay(4200)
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
    LaunchedEffect(exporting) {
        if (!exporting) return@LaunchedEffect
        val r = MediaExporter.export(ctx, item)
        exporting = false
        exportMsg = if (r.ok) "${T.exportDone}: ${r.fileName}" else "${T.exportFail}: ${r.detail}"
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (item.isVideo) DuVideoSurface(engine, mirror = s.mirrorFlip && !audioOnly, gen = es.kernelGen)
        if (!showVideoStage) {
            NeoAudioStage(item = item, albumArt = albumArt, playing = es.playing,
                clock = clock, audioOnly = audioOnly)
        }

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

            // ---- 顶部 HUD ----
            AnimatedVisibility(
                visible = showControls && !locked,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()
            ) {
                Column(Modifier.fillMaxWidth().statusBarsPadding()
                    .background(Color.Black.copy(0.55f))) {
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 6.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(34.dp).clickable { onBack() },
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.ArrowBack, T.back, tint = NeoText,
                                modifier = Modifier.size(18.dp))
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                            Text(item.name.substringBeforeLast('.'), color = NeoText,
                                fontSize = 12.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.clickable { decoderPicker = true }) {
                                    NeoLabel("${es.decodeMode} / ${item.ext} / ${item.sizeText}",
                                        color = NeoAcid, size = 8.sp)
                                }
                                if (audioOnly || item.subtitle.isNotEmpty()) {
                                    Spacer(Modifier.width(6.dp))
                                    NeoLabel(if (audioOnly) "audio" else "cc",
                                        color = NeoSignal, size = 8.sp)
                                }
                            }
                        }
                        if (item.isVideo) {
                            NeoSquareIcon(Icons.Default.Headphones, audioOnly) { toggleAudioOnly() }
                        }
                        NeoSquareIcon(Icons.Default.Settings, false) { onSettings() }
                        NeoSquareIcon(Icons.Default.Lock, false) {
                            locked = true; showControls = false
                        }
                    }
                    NeoHair(NeoAcid.copy(0.3f))
                }
            }

            // 控件隐藏时保留一个极小的返回按钮
            if (!showControls && !locked) {
                Box(Modifier.align(Alignment.TopStart).statusBarsPadding()
                    .padding(start = 10.dp, top = 8.dp)) {
                    Box(Modifier.size(30.dp).background(Color.Black.copy(0.5f))
                        .border(1.dp, NeoLine).clickable { onBack() },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.ArrowBack, T.back, tint = NeoText.copy(0.9f),
                            modifier = Modifier.size(15.dp))
                    }
                }
            }

            // ---- 中央状态 ----
            if (!locked) {
                NeoCenter(
                    playing = es.playing,
                    buffering = (es.buffering || es.opening) && !es.playing,
                    error = es.error,
                    onToggle = { togglePlay() },
                    onRetry = { engine.retrySoftware() },
                    onBack = onBack
                )
            }

            if (locked) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(52.dp).background(Color.Black.copy(0.55f))
                        .border(1.dp, NeoAcid.copy(0.5f))
                        .clickable { locked = false; showControls = true },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.LockOpen, T.unlock, tint = NeoText,
                            modifier = Modifier.size(20.dp))
                    }
                }
            }

            gestureHint?.let {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(Modifier.background(Color.Black.copy(0.82f))
                        .border(1.dp, NeoAcid.copy(0.5f))
                        .padding(horizontal = 16.dp, vertical = 9.dp)) {
                        Text(it, color = NeoText, fontSize = 11.sp, fontFamily = NeoMono)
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

            AnimatedVisibility(toast != null || exportMsg != null || exporting,
                modifier = Modifier.align(Alignment.Center).offset(y = (-140).dp),
                enter = fadeIn(), exit = fadeOut()) {
                Row(Modifier.background(NeoPanel.copy(0.96f))
                    .border(1.dp, NeoAcid.copy(0.55f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (exporting) CircularProgressIndicator(color = NeoAcid,
                        strokeWidth = 1.5.dp, modifier = Modifier.size(12.dp))
                    else Box(Modifier.size(5.dp).background(NeoAcid))
                    Spacer(Modifier.width(8.dp))
                    Text(toast ?: exportMsg ?: "", color = NeoText, fontSize = 10.sp,
                        fontFamily = NeoMono)
                }
            }

            // ---- 底部 HUD ----
            AnimatedVisibility(
                visible = showControls && !locked && panel == null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 }
            ) {
                NeoHud(
                    position = position, duration = duration, playing = es.playing,
                    seeking = seeking, dragValue = dragValue,
                    volume = volume, volumeMax = if (s.volumeBoost) 200 else 100,
                    speed = speed, hasNext = hasNext, hasPrev = hasPrev,
                    sleepLeft = sleepLeft, showVideoActions = showVideoStage,
                    onSeekChange = { seeking = true; dragValue = it },
                    onSeekCommit = { f ->
                        val target = (f.coerceIn(0f, 1f) * duration).toLong()
                        dragValue = f.coerceIn(0f, 1f)
                        engine.seek(target); position = target; seeking = false
                    },
                    onToggle = { togglePlay() }, onPrev = onPrev, onNext = onNext,
                    onVolume = { volume = it; engine.setVolume(it) },
                    onSpeed = { speed = it; engine.setSpeed(it); showControls = true },
                    onPanel = { panel = it; showControls = true },
                    onPip = onPip, onFullscreen = onToggleFullscreen,
                    onMirror = { toggleMirror() },
                    onMore = { panel = if (panel == "info") null else "info" }
                )
            }

            // ---- 面板（底部抽屉）----
            AnimatedVisibility(
                visible = panel != null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut()
            ) {
                NeoPanel(
                    panel = panel ?: "", item = item, queue = queue, engine = engine,
                    settings = s, store = store,
                    onClose = { panel = null },
                    onOpenPanel = { panel = it },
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
                    onToast = { toast = it },
                    onExportMp3 = { if (!exporting) { exporting = true; exportMsg = T.exporting } },
                    onChangeCover = { coverPicker.launch(arrayOf("image/*")) },
                    onClearCover = { store.clearCover(item.id); coverVersion++; toast = T.coverCleared },
                    onToggleAudioOnly = { toggleAudioOnly() },
                    onToggleMirror = { toggleMirror() }
                )
            }
        }
    }
}

@Composable
private fun NeoSquareIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    onClick: () -> Unit
) {
    Box(Modifier.size(34.dp).clickable { onClick() }, contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(26.dp)
                .background(if (active) NeoAcid else Color.Transparent)
                .border(1.dp, if (active) NeoAcid else Color.White.copy(0.25f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = if (active) NeoInk else NeoText,
                modifier = Modifier.size(13.dp))
        }
    }
}

/** 音频 / 纯音频舞台：雷达环 + 刻度盘 + 频谱 */
@Composable
private fun NeoAudioStage(
    item: MediaItem,
    albumArt: android.graphics.Bitmap?,
    playing: Boolean,
    clock: State<Long>,
    audioOnly: Boolean
) {
    Box(Modifier.fillMaxSize().background(NeoInk)) {
        // 背景网格
        Canvas(Modifier.fillMaxSize()) {
            val step = 46.dp.toPx()
            var x = 0f
            while (x < size.width) {
                drawLine(Color.White.copy(0.022f), Offset(x, 0f), Offset(x, size.height), 1f)
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(Color.White.copy(0.022f), Offset(0f, y), Offset(size.width, y), 1f)
                y += step
            }
        }

        Column(
            Modifier.fillMaxSize().padding(top = 72.dp, bottom = 214.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NeoTag(if (audioOnly) "audio only" else "audio", NeoAcid, filled = audioOnly)
                Spacer(Modifier.width(8.dp))
                NeoLabel(if (playing) "streaming" else "standby",
                    color = if (playing) NeoAcid else NeoDim, size = 8.sp)
            }
            Spacer(Modifier.height(22.dp))

            Box(Modifier.size(244.dp), contentAlignment = Alignment.Center) {
                // 雷达环 + 旋转刻度
                Canvas(Modifier.fillMaxSize()) {
                    val e = clock.value
                    val r = size.minDimension / 2f
                    // 同心环
                    for (i in 1..3) {
                        drawCircle(NeoAcid.copy(0.10f + 0.04f * (3 - i)),
                            radius = r * (0.55f + i * 0.15f),
                            style = Stroke(width = 1f))
                    }
                    // 刻度
                    val rot = if (playing) (e % 24000L) / 24000f * 360f else 0f
                    for (i in 0 until 60) {
                        val a = Math.toRadians((i * 6f + rot).toDouble())
                        val long = i % 5 == 0
                        val r1 = r * 0.93f
                        val r2 = r * (if (long) 0.86f else 0.90f)
                        drawLine(
                            if (long) NeoAcid.copy(0.55f) else Color.White.copy(0.14f),
                            Offset((r + r1 * cos(a)).toFloat(), (r + r1 * sin(a)).toFloat()),
                            Offset((r + r2 * cos(a)).toFloat(), (r + r2 * sin(a)).toFloat()),
                            1f
                        )
                    }
                    // 扫描扇区
                    if (playing) {
                        val sweep = (e % 3200L) / 3200f * 360f
                        val a0 = Math.toRadians(sweep.toDouble())
                        drawLine(NeoAcid.copy(0.5f),
                            Offset(r, r),
                            Offset((r + r * 0.9f * cos(a0)).toFloat(),
                                (r + r * 0.9f * sin(a0)).toFloat()), 1.5f)
                    }
                }
                // 封面（方形 + 细边）
                Box(
                    Modifier.size(170.dp).border(1.dp, NeoLine).padding(6.dp)
                        .border(1.dp, Color.White.copy(0.06f))
                ) {
                    if (albumArt != null) {
                        androidx.compose.foundation.Image(
                            albumArt!!.asImageBitmap(), null,
                            Modifier.fillMaxSize(), contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(Modifier.fillMaxSize().background(Color.White.copy(0.03f)),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.GraphicEq, null, tint = NeoAcid.copy(0.5f),
                                modifier = Modifier.size(44.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Text(item.name.substringBeforeLast('.'), color = NeoText, fontSize = 18.sp,
                fontWeight = FontWeight.Bold, maxLines = 2, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 28.dp))
            Spacer(Modifier.height(6.dp))
            NeoLabel(
                listOfNotNull(item.artist.takeIf { it.isNotBlank() && it != "<unknown>" },
                    item.album.takeIf { it.isNotBlank() }, item.bucket).joinToString(" / "),
                color = NeoDim, size = 8.sp
            )
            Spacer(Modifier.height(16.dp))
            // 频谱
            Canvas(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 26.dp)) {
                val e = clock.value
                val bars = 44
                val gap = size.width / bars
                val bw = gap * 0.5f
                for (i in 0 until bars) {
                    val t = i.toFloat() / bars
                    val phase = e / 320f
                    val wave = (sin(phase * 1.9f + t * 8.2f) * 0.5f + 0.5f) *
                        (sin(phase * 0.7f + t * 3.4f) * 0.5f + 0.5f)
                    val env = sin(t * Math.PI.toFloat())
                    val amp = if (playing) (0.16f + wave * 0.84f) * env else 0.05f * env
                    val h = (size.height * amp).coerceAtLeast(1.5f)
                    drawRect(
                        NeoAcid.copy(if (t < 0.5f) 0.85f else 0.45f),
                        topLeft = Offset(i * gap + gap * 0.25f, size.height - h),
                        size = androidx.compose.ui.geometry.Size(bw, h)
                    )
                }
                drawLine(NeoLine, Offset(0f, size.height), Offset(size.width, size.height), 1f)
            }
        }
    }
}

@Composable
private fun NeoCenter(
    playing: Boolean, buffering: Boolean, error: String?,
    onToggle: () -> Unit, onRetry: () -> Unit, onBack: () -> Unit
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            error != null -> Column(
                Modifier.background(NeoPanel.copy(0.97f)).border(1.dp, NeoSignal.copy(0.6f))
                    .padding(20.dp).padding(horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                NeoLabel("decode error", color = NeoSignal, size = 9.sp)
                Spacer(Modifier.height(8.dp))
                Text(T.cannotPlay, color = NeoText, fontSize = 15.sp,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(error, color = NeoDim, fontSize = 11.sp, textAlign = TextAlign.Center,
                    lineHeight = 16.sp)
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NeoPrimaryButton(T.softRetry, modifier = Modifier.width(120.dp)) { onRetry() }
                    NeoGhostButton(T.back, Modifier.width(90.dp)) { onBack() }
                }
            }
            buffering -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = NeoAcid, strokeWidth = 2.dp,
                    modifier = Modifier.size(30.dp))
                Spacer(Modifier.height(10.dp))
                NeoLabel(T.decoding, color = NeoDim, size = 8.sp)
            }
            !playing -> Box(
                Modifier.size(64.dp).background(Color.Black.copy(0.4f))
                    .border(1.5.dp, NeoAcid.copy(0.8f)).clickable { onToggle() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.PlayArrow, T.play, tint = NeoAcid,
                    modifier = Modifier.size(34.dp))
            }
        }
    }
}

/** 播放页底部 HUD：读数 / 进度轨 / 传输键 / 工具排 */
@Composable
private fun NeoHud(
    position: Long, duration: Long, playing: Boolean,
    seeking: Boolean, dragValue: Float,
    volume: Int, volumeMax: Int, speed: Float,
    hasNext: Boolean, hasPrev: Boolean, sleepLeft: Int,
    showVideoActions: Boolean,
    onSeekChange: (Float) -> Unit, onSeekCommit: (Float) -> Unit,
    onToggle: () -> Unit, onPrev: () -> Unit, onNext: () -> Unit,
    onVolume: (Int) -> Unit, onSpeed: (Float) -> Unit,
    onPanel: (String) -> Unit, onPip: () -> Unit, onFullscreen: () -> Unit,
    onMirror: () -> Unit, onMore: () -> Unit
) {
    val sink = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val fraction = if (seeking) dragValue
                   else if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    var lastF by remember { mutableFloatStateOf(fraction) }

    Column(
        Modifier.fillMaxWidth()
            .clickable(interactionSource = sink, indication = null) { }
            .background(Color.Black.copy(0.72f))
            .navigationBarsPadding()
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatDuration(position), color = NeoText, fontSize = 17.sp,
                fontFamily = NeoMono, fontWeight = FontWeight.Bold)
            Text(" / ", color = NeoDim, fontSize = 11.sp, fontFamily = NeoMono)
            Text(formatDuration(duration), color = NeoDim, fontSize = 11.sp, fontFamily = NeoMono)
            Spacer(Modifier.weight(1f))
            if (sleepLeft > 0) {
                NeoLabel("sleep ${sleepLeft / 60}:${"%02d".format(sleepLeft % 60)}",
                    color = NeoSignal, size = 8.sp)
                Spacer(Modifier.width(10.dp))
            }
            NeoTag("${(fraction * 100).toInt()}%", NeoAcid)
        }
        Spacer(Modifier.height(6.dp))
        // 进度轨
        Canvas(
            Modifier.fillMaxWidth().height(20.dp)
                .pointerInput(duration) {
                    detectTapGestures { o ->
                        if (duration > 0) {
                            val f = (o.x / size.width).coerceIn(0f, 1f)
                            lastF = f
                            onSeekChange(f)
                            onSeekCommit(f)
                        }
                    }
                }
                .pointerInput(duration) {
                    detectHorizontalDragGestures(
                        onDragStart = { o ->
                            if (duration > 0) {
                                val f = (o.x / size.width).coerceIn(0f, 1f)
                                lastF = f
                                onSeekChange(f)
                            }
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            if (duration > 0) {
                                val f = (change.position.x / size.width).coerceIn(0f, 1f)
                                lastF = f
                                onSeekChange(f)
                            }
                        },
                        onDragEnd = { onSeekCommit(lastF) },
                        onDragCancel = { onSeekCommit(lastF) }
                    )
                }
        ) {
            neoRail(fraction, NeoAcid, Color.White.copy(0.18f))
        }
        Spacer(Modifier.height(6.dp))

        // 第一排：传输键 + 倍速 + 全屏 / 小窗（每排最多 6 个，任何屏幕都不会溢出）
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(38.dp).border(1.dp, NeoLine)
                    .clickable { onPrev() }
                    .alpha(if (hasPrev) 1f else 0.3f),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Default.SkipPrevious, T.prev, tint = NeoText, modifier = Modifier.size(16.dp)) }

            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.size(50.dp).background(NeoAcid).clickable { onToggle() },
                contentAlignment = Alignment.Center
            ) {
                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    T.play, tint = NeoInk, modifier = Modifier.size(27.dp))
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.size(38.dp).border(1.dp, NeoLine)
                    .clickable { onNext() }
                    .alpha(if (hasNext) 1f else 0.3f),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Default.SkipNext, T.next, tint = NeoText, modifier = Modifier.size(16.dp)) }

            Spacer(Modifier.weight(1f))

            // 倍速：点一下按 0.5→0.75→1.0→1.25→1.5→2.0→3.0→4.0 循环
            Box(
                Modifier.height(36.dp).border(1.dp, NeoLine).clickable {
                    val list = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)
                    val i = list.indexOfFirst { it >= speed }
                    onSpeed(list[(i + 1).mod(list.size)])
                }.padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) { Text("${"%.2g".format(speed.toDouble())}×", color = NeoAcid,
                fontSize = 11.sp, fontFamily = NeoMono) }

            Spacer(Modifier.width(4.dp))
            if (showVideoActions) {
                NeoHudIcon(Icons.Default.Fullscreen, T.fullscreen) { onFullscreen() }
                NeoHudIcon(Icons.Default.PictureInPictureAlt, T.pip) { onPip() }
            } else {
                NeoHudIcon(Icons.Default.Info, T.more) { onMore() }
            }
        }

        Spacer(Modifier.height(6.dp))
        // 第二排：字幕 / 比例 / 音轨 / 列表 / 镜像，均分排布
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            NeoHudChip(Icons.Default.Subtitles, T.subtitles) { onPanel("subs") }
            if (showVideoActions) NeoHudChip(Icons.Default.AspectRatio, T.aspect) { onPanel("ratio") }
            NeoHudChip(Icons.Default.GraphicEq, T.audioTrack) { onPanel("audio") }
            NeoHudChip(Icons.Default.QueueMusic, T.playlist) { onPanel("list") }
            if (showVideoActions) NeoHudChip(Icons.Default.Flip, T.mirror) { onMirror() }
            else NeoHudChip(Icons.Default.LibraryMusic, T.more) { onMore() }
        }

        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            NeoLabel("vol", color = NeoDim, size = 8.sp)
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f).height(16.dp).pointerInput(volumeMax) {
                detectTapGestures { o ->
                    onVolume((o.x / size.width * volumeMax).toInt().coerceIn(0, volumeMax))
                }
            }) {
                Canvas(Modifier.fillMaxSize()) {
                    val y = size.height / 2f
                    drawLine(Color.White.copy(0.14f), Offset(0f, y), Offset(size.width, y), 2f)
                    val x = size.width * (volume.toFloat() / volumeMax).coerceIn(0f, 1f)
                    drawLine(NeoAcid.copy(0.8f), Offset(0f, y), Offset(x, y), 2f)
                    drawRect(NeoAcid, topLeft = Offset(x - 2f, 2f),
                        size = androidx.compose.ui.geometry.Size(4f, size.height - 4f))
                }
            }
            Spacer(Modifier.width(8.dp))
            Text("$volume", color = NeoDim, fontSize = 9.sp, fontFamily = NeoMono,
                modifier = Modifier.width(28.dp), textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun NeoHudChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Column(
        Modifier.width(56.dp).clickable { onClick() }.padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.size(30.dp).border(1.dp, Color.White.copy(0.16f)),
            contentAlignment = Alignment.Center
        ) { Icon(icon, label, tint = NeoText.copy(0.85f), modifier = Modifier.size(15.dp)) }
        Spacer(Modifier.height(3.dp))
        Text(label.uppercase(), color = NeoDim, fontSize = 7.sp, fontFamily = NeoMono,
            maxLines = 1, letterSpacing = 0.4.sp)
    }
}

@Composable
private fun NeoHudIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Box(Modifier.size(34.dp).clickable { onClick() }, contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = NeoText.copy(0.85f), modifier = Modifier.size(16.dp))
    }
}

/** 底部抽屉面板：SUB / RATIO / AUDIO / LIST / INFO */
@Composable
private fun NeoPanel(
    panel: String, item: MediaItem, queue: List<MediaItem>,
    engine: VlcEngine, settings: PlayerSettings, store: SettingsStore,
    onClose: () -> Unit, onOpenPanel: (String) -> Unit, onImportSub: () -> Unit,
    onSelectItem: (MediaItem) -> Unit,
    onAspect: (AspectMode) -> Unit, onZoom: (Float) -> Unit,
    onToast: (String) -> Unit, onExportMp3: () -> Unit,
    onChangeCover: () -> Unit, onClearCover: () -> Unit,
    onToggleAudioOnly: () -> Unit, onToggleMirror: () -> Unit
) {
    var spu by remember(panel) { mutableStateOf(engine.spuTracks()) }
    var aud by remember(panel) { mutableStateOf(engine.audioTracks()) }
    val bandCount = remember { engine.eqBandCount().coerceAtMost(10) }
    val subFiles = remember(panel) { store.importedSubtitles() }
    LaunchedEffect(panel) {
        delay(400); spu = engine.spuTracks(); aud = engine.audioTracks()
        delay(700); spu = engine.spuTracks()
    }

    Column(
        Modifier.fillMaxWidth().heightIn(max = 470.dp)
            .background(NeoPanel.copy(0.98f))
            .border(1.dp, NeoLine)
    ) {
        // 标签排
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            listOf("subs" to "SUB", "ratio" to "RATIO", "audio" to "AUDIO",
                "list" to "LIST", "info" to "INFO").forEach { (k, label) ->
                val on = panel == k
                Box(
                    Modifier.padding(end = 6.dp).height(24.dp)
                        .background(if (on) NeoAcid else Color.Transparent)
                        .border(1.dp, if (on) NeoAcid else NeoLine)
                        .clickable { onOpenPanel(k) }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(label, color = if (on) NeoInk else NeoDim, fontSize = 8.sp,
                        fontFamily = NeoMono, letterSpacing = 1.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            Icon(Icons.Default.Close, T.close, tint = NeoDim,
                modifier = Modifier.size(16.dp).clickable { onClose() })
        }
        NeoHair(NeoAcid.copy(0.3f))

        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            when (panel) {
                "subs" -> {
                    item {
                        NeoRow(str("导入外挂字幕", "Import subtitle"), "SRT/ASS/VTT",
                            onClick = { onImportSub() })
                    }
                    item {
                        NeoToggle(T.enableSub, null, settings.subtitleEnabled) { v ->
                            store.update { it.copy(subtitleEnabled = v) }
                            engine.setSubtitleEnabled(v)
                            onToast(if (v) T.subOn else T.subOff)
                        }
                    }
                    item {
                        Text("${T.subTracks} (${spu.size})", color = NeoAcid, fontSize = 9.sp,
                            fontFamily = NeoMono, modifier = Modifier.padding(top = 10.dp))
                    }
                    if (spu.isEmpty()) item {
                        Text(T.noSubTrack, color = NeoDim, fontSize = 10.sp,
                            modifier = Modifier.padding(vertical = 8.dp))
                    }
                    items(spu) { t ->
                        NeoRow(t.name, "track ${t.id}".uppercase(), onClick = {
                            engine.setSpuTrack(t.id); onToast(t.name)
                        })
                    }
                    item {
                        NeoRow(T.closeSub, onClick = {
                            engine.setSpuTrack(-1); onToast(T.subOff)
                        })
                    }
                    if (subFiles.isNotEmpty()) item {
                        Text(str("已导入字幕", "Imported"), color = NeoAcid, fontSize = 9.sp,
                            fontFamily = NeoMono, modifier = Modifier.padding(top = 10.dp))
                    }
                    items(subFiles) { (name, path) ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(name, color = NeoText, fontSize = 10.sp,
                                modifier = Modifier.weight(1f).clickable {
                                    engine.addSubtitle(path); onToast(T.subLoaded)
                                }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Default.Delete, null, tint = NeoDim,
                                modifier = Modifier.size(15.dp).clickable {
                                    store.deleteSubtitle(path)
                                    if (engine.currentSubtitle() == path) engine.clearSubtitle()
                                })
                        }
                        NeoHair(NeoLine.copy(0.5f))
                    }
                    item {
                        Row(Modifier.fillMaxWidth().padding(top = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NeoGhostButton("-250 ms", Modifier.weight(1f)) {
                                val d = settings.subtitleDelayMs - 250
                                store.update { it.copy(subtitleDelayMs = d) }
                                engine.setSubtitleDelay(d)
                            }
                            NeoGhostButton("+250 ms", Modifier.weight(1f)) {
                                val d = settings.subtitleDelayMs + 250
                                store.update { it.copy(subtitleDelayMs = d) }
                                engine.setSubtitleDelay(d)
                            }
                        }
                        Text("${T.subDelay}: ${settings.subtitleDelayMs} ms", color = NeoDim,
                            fontSize = 9.sp, fontFamily = NeoMono,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }
                "ratio" -> {
                    items(AspectMode.entries) { m ->
                        val on = settings.aspect == m.name
                        NeoRow(m.localizedLabel, if (on) "active" else null, accent = if (on) NeoAcid else NeoText,
                            onClick = { onAspect(m) })
                    }
                    item {
                        NeoSlider(T.zoom, "${"%.2f".format(settings.zoom)}×",
                            settings.zoom, 0.5f..2f) { onZoom(it) }
                    }
                }
                "audio" -> {
                    item {
                        Text("${T.audioTracks} (${aud.size})", color = NeoAcid, fontSize = 9.sp,
                            fontFamily = NeoMono, modifier = Modifier.padding(vertical = 8.dp))
                    }
                    if (aud.isEmpty()) item {
                        Text(T.noAudioTrack, color = NeoDim, fontSize = 10.sp,
                            modifier = Modifier.padding(vertical = 6.dp))
                    }
                    items(aud) { t ->
                        NeoRow(t.name, onClick = {
                            engine.setAudioTrack(t.id); onToast(T.trackSwitched)
                        })
                    }
                    item {
                        Text(T.eqPresets, color = NeoAcid, fontSize = 9.sp,
                            fontFamily = MonoLabel, modifier = Modifier.padding(top = 10.dp))
                    }
                    item {
                        val presets = remember { engine.eqPresets() }
                        NeoChoice(T.eq, listOf(-1 to str("关闭", "Off")) +
                            presets.mapIndexed { i, n -> i to n }, settings.eqPreset) { v ->
                            store.update { it.copy(eqPreset = v, eqCustom = false) }
                            engine.updateSettings(store.state.value)
                        }
                    }
                    item {
                        NeoToggle(str("自定义 EQ", "Custom EQ"),
                            str("10 段频段 + 前置放大", "10 bands + preamp"),
                            settings.eqCustom) { v ->
                            store.update { it.copy(eqCustom = v) }
                            engine.updateSettings(store.state.value)
                        }
                    }
                    if (settings.eqCustom) {
                        item {
                            NeoSlider(T.eqPreamp, "%.1f dB".format(settings.eqPreamp),
                                settings.eqPreamp, -20f..20f) { v ->
                                store.update { it.copy(eqPreamp = v) }
                                engine.updateSettings(store.state.value)
                            }
                        }
                        items(List(bandCount) { it }) { i ->
                            val parts = settings.eqBands.split(",").mapNotNull { it.toFloatOrNull() }
                            val cur = parts.getOrElse(i) { 0f }
                            val f = engine.eqBandFreq(i)
                            val label = if (f >= 1000) "%.1f kHz".format(f / 1000f)
                                        else "${f.toInt()} Hz"
                            NeoSlider(label, "%.1f dB".format(cur), cur, -20f..20f) { v ->
                                val next = MutableList(bandCount) { j -> parts.getOrElse(j) { 0f } }
                                next[i] = v
                                store.update { it.copy(eqBands = next.joinToString(",")) }
                                engine.updateSettings(store.state.value)
                            }
                        }
                    }
                    item {
                        NeoSlider(T.audioSync, "${settings.audioDelayMs} ms",
                            settings.audioDelayMs.toFloat(), -1000f..1000f) { v ->
                            store.update { it.copy(audioDelayMs = v.toLong()) }
                            engine.updateSettings(store.state.value)
                        }
                    }
                }
                "list" -> {
                    items(queue) { m ->
                        val on = m.id == item.id
                        NeoRow(m.name, "${m.durationText} / ${m.sizeText}",
                            accent = if (on) NeoAcid else NeoText,
                            onClick = { onSelectItem(m) })
                    }
                }
                else -> {
                    item {
                        if (item.isVideo) {
                            NeoToggle(T.audioMode,
                                str("只听音频，后台不渲染画面", "Audio only, no video"),
                                settings.audioOnlyMode) { onToggleAudioOnly() }
                            NeoToggle(T.mirrorFlip, str("水平翻转画面", "Flip horizontally"),
                                settings.mirrorFlip) { onToggleMirror() }
                        }
                        if (!item.isVideo || settings.audioOnlyMode) {
                            NeoRow(T.changeCover, onClick = { onChangeCover() })
                            NeoRow(str("恢复默认封面", "Reset cover"),
                                onClick = { onClearCover() })
                        }
                        NeoRow(str("查看完整属性 · MediaInfo", "Full metadata · MediaInfo"),
                            onClick = { com.duplayer.app.ui.MediaInfoLauncher.show(item) })
                        NeoChoice(str("解码内核", "Decoder kernel"),
                            listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"), 2 to str("Turbo 直出", "Turbo")),
                            settings.decodeMode) { v ->
                            store.update { it.copy(decodeMode = v) }
                            engine.updateSettings(store.state.value)
                            onClose()
                        }
                        NeoRow(T.exportMp3, str("保存到音乐", "Save to Music"),
                            onClick = { onExportMp3() })
                        NeoRow(str("导入外挂字幕", "Import subtitle"), "SRT/ASS/VTT",
                            onClick = { onImportSub() })
                    }
                    item { Spacer(Modifier.height(6.dp)) }
                    item {
                        NeoSpec(T.fileName, item.name)
                        NeoSpec(T.format, item.ext)
                        NeoSpec(T.resolution, "${item.width} × ${item.height}")
                        NeoSpec(T.duration, item.durationText)
                        NeoSpec(T.size, item.sizeText)
                        NeoSpec(T.folder, item.bucket)
                        NeoSpec(T.path, item.path.ifEmpty { item.uri })
                        NeoSpec(T.subtitles, item.subtitle.ifEmpty { T.unknown })
                        NeoSpec(T.decodeEngine, "LibVLC 3.6")
                    }
                    item {
                        Spacer(Modifier.height(10.dp))
                        Text(T.gestures, color = NeoAcid, fontSize = 9.sp, fontFamily = NeoMono)
                        Text(T.gestureText, color = NeoDim, fontSize = 10.sp,
                            lineHeight = 15.sp, modifier = Modifier.padding(top = 6.dp))
                        Spacer(Modifier.height(14.dp))
                    }
                }
            }
        }
    }
}

private val MonoLabel = androidx.compose.ui.text.font.FontFamily.Monospace

@Composable
private fun NeoSpec(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(k, color = NeoDim, fontSize = 9.sp, fontFamily = MonoLabel,
            modifier = Modifier.width(70.dp))
        Text(v, color = NeoText, fontSize = 9.sp, fontFamily = MonoLabel,
            modifier = Modifier.weight(1f), maxLines = 2)
    }
}
