package com.duplayer.app.ui.fluid

import com.duplayer.app.data.localizedLabel
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.*
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.T
import com.duplayer.app.ui.str

/**
 * 播放页的抽屉面板（流体版）：统一一张玻璃卡从底部升起，内容按 panel 名切换。
 *
 * 覆盖与经典 / NEO 一致的能力：倍速、音量、字幕轨与延迟、字幕导入、音轨、均衡器、
 * 比例与缩放、镜像、播放列表、睡眠定时、导出 MP3、封面管理、纯音频模式。
 */
@Composable
fun FluidPanels(
    panel: String?,
    item: MediaItem,
    engine: VlcEngine,
    store: SettingsStore,
    settings: PlayerSettings,
    queue: List<MediaItem>,
    speed: Float,
    exporting: Boolean,
    sleepLeft: Int,
    onDismiss: () -> Unit,
    onSpeed: (Float) -> Unit,
    onSelect: (MediaItem) -> Unit,
    onImportSub: () -> Unit,
    onExport: () -> Unit,
    onAudioOnly: () -> Unit,
    onCover: () -> Unit,
    onClearCover: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToast: (String) -> Unit,
    onSleep: (Int) -> Unit
) {
    val visible = panel != null
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(0.55f)).clickable { onDismiss() })
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut()
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
                    .background(fluidGlass())
                    .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 18.dp)
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).width(44.dp).height(4.dp)
                        .clip(RoundedCornerShape(50)).background(Color.White.copy(0.22f))
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        FluidLabel(str("面板", "panel"), Fluid.IrisB)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            when (panel) {
                                "speed" -> T.speed
                                "volume" -> T.volume
                                "subs" -> T.subtitles
                                "audio" -> T.audioTrack
                                "aspect" -> T.aspect
                                "list" -> T.playlist
                                else -> T.more
                            },
                            color = Fluid.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold
                        )
                    }
                    FluidIconOrb(Icons.Default.Close, T.close, size = 34.dp) { onDismiss() }
                }
                Spacer(Modifier.height(10.dp))
                FluidHair()
                Spacer(Modifier.height(8.dp))

                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    when (panel) {
                        "speed" -> SpeedPanel(speed, onSpeed)
                        "volume" -> VolumePanel(settings, engine, onToast)
                        "subs" -> SubsPanel(item, engine, store, onImportSub, onToast)
                        "audio" -> AudioPanel(engine, store, settings, onToast)
                        "aspect" -> AspectPanel(engine, store, settings)
                        "list" -> QueuePanel(queue, item, onSelect)
                        else -> MorePanel(
                            item = item,
                            settings = settings,
                            store = store,
                            engine = engine,
                            speed = speed,
                            exporting = exporting,
                            sleepLeft = sleepLeft,
                            onSpeed = onSpeed,
                            onExport = onExport,
                            onAudioOnly = onAudioOnly,
                            onCover = onCover,
                            onClearCover = onClearCover,
                            onToast = onToast,
                            onSleep = onSleep
                        )
                    }
                }
            }
        }
    }
}

// ---------------- 倍速 ----------------

@Composable
private fun SpeedPanel(speed: Float, onSpeed: (Float) -> Unit) {
    val list = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
    Column {
        FluidChoice(
            title = T.speed,
            options = list.map { it to "${"%.2g".format(it.toDouble())}×" },
            selected = list.firstOrNull { kotlin.math.abs(it - speed) < 0.01f } ?: speed
        ) { v -> onSpeed(v) }
        Spacer(Modifier.height(6.dp))
        FluidLabel(str("当前：${"%.2g".format(speed.toDouble())}×", "current: ${"%.2g".format(speed.toDouble())}×"),
            Fluid.IrisC)
    }
}

// ---------------- 音量 ----------------

@Composable
private fun VolumePanel(settings: PlayerSettings, engine: VlcEngine, onToast: (String) -> Unit) {
    var v by remember { mutableFloatStateOf(engine.getVolume().toFloat()) }
    val max = if (settings.volumeBoost) 200f else 100f
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.VolumeDown, null, tint = Fluid.Dim, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            FluidSlider(
                value = v.coerceIn(0f, max),
                range = 0f..max,
                modifier = Modifier.weight(1f)
            ) { nv ->
                v = nv
                engine.setVolume(nv.toInt().coerceIn(0, if (settings.volumeBoost) 200 else 100))
            }
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Default.VolumeUp, null, tint = Fluid.IrisB, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FluidGhostPill(str("静音", "Mute"), modifier = Modifier.weight(1f)) {
                v = 0f; engine.setVolume(0); onToast(str("已静音", "Muted"))
            }
            FluidGhostPill("50%", modifier = Modifier.weight(1f)) {
                v = max / 2f; engine.setVolume((max / 2f).toInt())
            }
            FluidGhostPill("100%", modifier = Modifier.weight(1f)) {
                v = 100f; engine.setVolume(100)
            }
        }
    }
}

// ---------------- 字幕 ----------------

@Composable
private fun SubsPanel(
    item: MediaItem,
    engine: VlcEngine,
    store: SettingsStore,
    onImport: () -> Unit,
    onToast: (String) -> Unit
) {
    val settings by store.state.collectAsState()
    var spu by remember { mutableStateOf(engine.spuTracks()) }
    var imported by remember { mutableStateOf(store.importedSubtitles()) }
    LaunchedEffect(settings.subtitleEnabled) {
        kotlinx.coroutines.delay(300)
        spu = engine.spuTracks()
    }
    Column {
        FluidRow(str("显示字幕", "Show subtitles")) {
            FluidSwitch(settings.subtitleEnabled) { v ->
                store.update { it.copy(subtitleEnabled = v) }
                engine.setSubtitleEnabled(v)
            }
        }
        FluidHair()
        Spacer(Modifier.height(6.dp))
        FluidLabel(str("内置字幕轨", "embedded tracks"))
        Spacer(Modifier.height(6.dp))
        if (spu.isEmpty()) {
            Text(T.noSubTrack, color = Fluid.Dim, fontSize = 10.sp, modifier = Modifier.padding(vertical = 8.dp))
        } else {
            TrackRow(T.subOff, engine.currentSubtitle() == null) {
                engine.setSpuTrack(-1); onToast(T.subOff)
            }
            spu.forEach { t ->
                TrackRow(t.name, false) { engine.setSpuTrack(t.id); onToast(t.name) }
            }
        }
        Spacer(Modifier.height(10.dp))
        FluidHair()
        Spacer(Modifier.height(10.dp))
        FluidLabel(str("外挂字幕", "external files"))
        Spacer(Modifier.height(8.dp))
        FluidGhostPill(T.importSub, modifier = Modifier.fillMaxWidth(), icon = Icons.Default.FileOpen) { onImport() }
        Spacer(Modifier.height(8.dp))
        if (imported.isEmpty()) {
            Text(str("还没有导入字幕", "No imported subtitles"), color = Fluid.Dim, fontSize = 10.sp)
        } else {
            imported.forEach { (name, path) ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        engine.addSubtitle(path); onToast(T.subLoaded)
                    }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Subtitles, null, tint = Fluid.IrisB, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(name, color = Fluid.Text, fontSize = 11.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (engine.currentSubtitle() == path) FluidTag("ON", Fluid.IrisC, filled = true)
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        Icons.Default.DeleteOutline, T.cancel, tint = Fluid.Faint,
                        modifier = Modifier.size(17.dp).clickable {
                            store.deleteSubtitle(path)
                            imported = store.importedSubtitles()
                        }
                    )
                }
            }
        }
        if (item.subtitle.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                str("已自动匹配同名字幕", "Matched same-name subtitle"),
                color = Fluid.Dim, fontSize = 9.sp, fontFamily = Fluid.Mono
            )
        }
    }
}

// ---------------- 音轨 / 均衡器 ----------------

@Composable
private fun AudioPanel(
    engine: VlcEngine,
    store: SettingsStore,
    settings: PlayerSettings,
    onToast: (String) -> Unit
) {
    var aud by remember { mutableStateOf(engine.audioTracks()) }
    var eq by remember { mutableStateOf(engine.eqPresets()) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(400)
        aud = engine.audioTracks()
        eq = engine.eqPresets()
    }
    Column {
        FluidLabel(str("音轨", "audio tracks"))
        Spacer(Modifier.height(6.dp))
        if (aud.isEmpty()) {
            Text(T.noAudioTrack, color = Fluid.Dim, fontSize = 10.sp, modifier = Modifier.padding(vertical = 6.dp))
        } else {
            aud.forEach { t ->
                TrackRow(t.name, engine.audioTracks().firstOrNull()?.id == t.id) {
                    engine.setAudioTrack(t.id); onToast(T.trackSwitched)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        FluidHair()
        if (eq.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            FluidChoice(
                title = T.eqPresets,
                options = (listOf(-1 to str("关闭", "Off")) + eq.mapIndexed { i, n -> i to n }).take(9),
                selected = settings.eqPreset
            ) { v ->
                store.update { it.copy(eqPreset = v, eqCustom = false) }
                engine.updateSettings(store.state.value)
                engine.applyEqNow()
                onToast(if (v < 0) str("均衡器已关闭", "EQ off") else eq.getOrElse(v) { "" })
            }
        }
        Spacer(Modifier.height(6.dp))
        FluidLabel(str("音频延迟", "audio delay"), Fluid.IrisC)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FluidGhostPill("-50ms", modifier = Modifier.weight(1f)) {
                store.update { it.copy(audioDelayMs = it.audioDelayMs - 50) }
                engine.updateSettings(store.state.value)
                engine.applyEqNow()
            }
            FluidGhostPill("+50ms", modifier = Modifier.weight(1f)) {
                store.update { it.copy(audioDelayMs = it.audioDelayMs + 50) }
                engine.updateSettings(store.state.value)
                engine.applyEqNow()
            }
            FluidGhostPill(str("归零", "Reset"), modifier = Modifier.weight(1f)) {
                store.update { it.copy(audioDelayMs = 0L) }
                engine.updateSettings(store.state.value)
                engine.applyEqNow()
            }
        }
    }
}

// ---------------- 画面 ----------------

@Composable
private fun AspectPanel(engine: VlcEngine, store: SettingsStore, settings: PlayerSettings) {
    val modes: List<AspectMode> = AspectMode.values().toList()
    Column {
        FluidChoice(
            title = T.aspect,
            options = modes.map { m -> m to m.localizedLabel },
            selected = AspectMode.from(settings.aspect)
        ) { mode ->
            store.update { it.copy(aspect = mode.name) }
            engine.updateSettings(store.state.value)
            engine.applyAspect(mode)
        }
        Spacer(Modifier.height(10.dp))
        FluidHair()
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(str("缩放", "Zoom"), color = Fluid.Text, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
            FluidTag("${"%.2f".format(settings.zoom)}×", Fluid.IrisB)
        }
        FluidSlider(settings.zoom, 0.6f..1.6f) { z ->
            store.update { it.copy(zoom = z) }
            engine.updateSettings(store.state.value)
            engine.applyAspect(zoom = z)
        }
        Spacer(Modifier.height(6.dp))
        FluidRow(T.mirrorFlip) {
            FluidSwitch(settings.mirrorFlip) { v ->
                store.update { it.copy(mirrorFlip = v) }
                engine.updateSettings(store.state.value)
            }
        }
    }
}

// ---------------- 列表 ----------------

@Composable
private fun QueuePanel(queue: List<MediaItem>, current: MediaItem, onSelect: (MediaItem) -> Unit) {
    Column {
        FluidLabel(str("共 ${queue.size} 个", "${queue.size} items"), Fluid.IrisC)
        Spacer(Modifier.height(8.dp))
        queue.forEach { q ->
            val active = q.id == current.id && q.type == current.type
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .then(if (active) Modifier.background(Fluid.IrisA.copy(0.16f)) else Modifier)
                    .clickable { onSelect(q) }
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(5.dp).clip(RoundedCornerShape(50))
                        .background(if (active) Fluid.IrisB else Color.Transparent)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    q.name.substringBeforeLast('.'),
                    color = if (active) Fluid.Text else Fluid.Text.copy(0.78f),
                    fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    formatDuration(q.duration),
                    color = Fluid.Dim, fontSize = 9.sp, fontFamily = Fluid.Mono
                )
            }
        }
    }
}

// ---------------- 更多 ----------------

@Composable
private fun MorePanel(
    item: MediaItem,
    settings: PlayerSettings,
    store: SettingsStore,
    engine: VlcEngine,
    speed: Float,
    exporting: Boolean,
    sleepLeft: Int,
    onSpeed: (Float) -> Unit,
    onExport: () -> Unit,
    onAudioOnly: () -> Unit,
    onCover: () -> Unit,
    onClearCover: () -> Unit,
    onToast: (String) -> Unit,
    onSleep: (Int) -> Unit
) {
    Column {
        FluidChoice(
            title = str("解码内核", "Decoder kernel"),
            options = listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"), 2 to str("Turbo 直出", "Turbo")),
            selected = settings.decodeMode
        ) { v ->
            store.update { it.copy(decodeMode = v) }
            engine.updateSettings(store.state.value)
            onToast(str("已切换解码内核", "Decoder kernel switched"))
        }
        Spacer(Modifier.height(10.dp))
        FluidHair()
        Spacer(Modifier.height(10.dp))
        FluidLabel(T.speed)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0.5f, 1f, 1.5f, 2f).forEach { sp ->
                val active = kotlin.math.abs(speed - sp) < 0.01f
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .then(if (active) Modifier.background(fluidIrisLine()) else Modifier.background(Color.White.copy(0.05f)))
                        .clickable { onSpeed(sp) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "${"%.2g".format(sp.toDouble())}×",
                        color = if (active) Fluid.Ink else Fluid.Text,
                        fontSize = 11.sp, fontFamily = Fluid.Mono
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        FluidHair()
        Spacer(Modifier.height(6.dp))
        FluidLabel(T.sleepTimer + if (sleepLeft > 0) " · ${formatDuration(sleepLeft * 1000L)}" else "")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0, 15, 30, 60).forEach { min ->
                val active = settings.sleepTimerMin == min
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .then(if (active) Modifier.background(fluidIrisLine()) else Modifier.background(Color.White.copy(0.05f)))
                        .clickable {
                            onSleep(min)
                            onToast(if (min == 0) str("已关闭定时", "Timer off") else "${min}min")
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (min == 0) str("关", "Off") else "${min}m",
                        color = if (active) Fluid.Ink else Fluid.Text, fontSize = 11.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        FluidHair()
        FluidRow(T.audioMode) {
            FluidSwitch(settings.audioOnlyMode) { onAudioOnly() }
        }
        FluidHair()
        FluidRow(str("查看完整属性", "Full metadata"),
            str("MediaInfo 解析全部轨道参数", "All tracks via MediaInfo"),
            onClick = { com.duplayer.app.ui.MediaInfoLauncher.show(item) }) {
            Icon(Icons.Default.Memory, null, tint = Fluid.IrisB, modifier = Modifier.size(18.dp))
        }
        FluidHair()
        if (item.isVideo) {
            FluidRow(T.exportMp3, if (exporting) T.exporting else null, onClick = { if (!exporting) onExport() }) {
                Icon(
                    Icons.Default.GraphicEq, null,
                    tint = if (exporting) Fluid.Dim else Fluid.IrisB,
                    modifier = Modifier.size(18.dp)
                )
            }
            FluidHair()
        }
        FluidRow(T.changeCover, onClick = onCover) {
            Icon(Icons.Default.Image, null, tint = Fluid.IrisB, modifier = Modifier.size(18.dp))
        }
        FluidHair()
        FluidRow(str("恢复默认封面", "Reset cover"), onClick = onClearCover) {
            Icon(Icons.Default.Restore, null, tint = Fluid.Faint, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "${T.decodeEngine}: ${engine.decodeLabel()}",
            color = Fluid.Dim, fontSize = 9.sp, fontFamily = Fluid.Mono,
            modifier = Modifier.padding(vertical = 6.dp)
        )
    }
}

// ---------------- 小部件 ----------------

@Composable
private fun TrackRow(name: String, active: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .then(if (active) Modifier.background(Fluid.IrisA.copy(0.14f)) else Modifier)
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            name, color = if (active) Fluid.Text else Fluid.Text.copy(0.8f),
            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (active) FluidTag("ON", Fluid.IrisC, filled = true)
    }
}
