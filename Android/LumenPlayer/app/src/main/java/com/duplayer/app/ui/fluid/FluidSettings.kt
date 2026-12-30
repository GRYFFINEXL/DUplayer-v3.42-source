package com.duplayer.app.ui.fluid

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.ui.Lang
import com.duplayer.app.data.*
import com.duplayer.app.data.PlayHistory
import com.duplayer.app.ui.HistoryLauncher
import com.duplayer.app.player.VlcEngine
import com.duplayer.app.ui.AboutLauncher
import com.duplayer.app.ui.T
import com.duplayer.app.ui.rememberLoopClock
import com.duplayer.app.ui.str

/**
 * 「虚幻流体」设置页。
 *
 * 结构与 NEO 的规格表不同：这里是**流体卡片堆叠**（圆角玻璃 + 分组编号 + 液态滑杆/开关），
 * 顶部一枚缓慢自转的液面圆盘作为视觉锚点。
 *
 * 切换 App UI 的三选项就在这里（经典 / NEO / 虚幻流体）——三套界面是并列的呈现层，
 * 切换只改 `uiStyle`，不动媒体库、播放状态与任何设置。
 */
@Composable
fun FluidSettingsScreen(
    store: com.duplayer.app.data.SettingsStore,
    engine: VlcEngine,
    libraryCount: Int,
    onBack: () -> Unit,
    onRescan: () -> Unit,
    onValentine: () -> Unit
) {
    val ctx = LocalContext.current
    val s by store.state.collectAsState()
    val clock = rememberLoopClock(fps = 12, label = "fluidset")
    var eqNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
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
    LaunchedEffect(notice) { if (notice != null) { kotlinx.coroutines.delay(2400); notice = null } }

    val version = remember {
        runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "3.21"
        }.getOrDefault("3.21")
    }

    fun edit(block: (PlayerSettings) -> PlayerSettings) {
        store.update(block)
        engine.updateSettings(store.state.value)
    }

    Box(Modifier.fillMaxSize().background(Fluid.Ink)) {
        FluidBackdrop(Modifier.fillMaxSize(), clock = clock, intensity = 0.75f)

        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize().statusBarsPadding()
        ) {
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    FluidIconOrb(Icons.Default.ArrowBack, T.back) { onBack() }
                    Spacer(Modifier.weight(1f))
                    FluidTag("v$version", Fluid.IrisB)
                }
            }

            // ---------- 头部：标题 + 自转液盘 ----------
            item {
                Row(
                    Modifier.fillMaxWidth().height(150.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        FluidLabel(str("设置 · 虚幻流体", "settings · phantom fluid"), Fluid.IrisB)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            T.settings,
                            color = Fluid.Text,
                            fontSize = 38.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = (-1).sp,
                            lineHeight = 40.sp
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            str("$libraryCount 个文件 · 全部本地处理", "$libraryCount files · all local"),
                            color = Fluid.Dim,
                            fontSize = 9.5.sp,
                            fontFamily = Fluid.Mono
                        )
                    }
                    Box(Modifier.size(118.dp), contentAlignment = Alignment.Center) {
                        FluidDial(Modifier.fillMaxSize(), clock = clock, progress = 0.62f, strokeWidth = 2.dp)
                        Icon(Icons.Default.Water, null, tint = Fluid.IrisB, modifier = Modifier.size(24.dp))
                    }
                }
            }

            // ---------- 00 界面 ----------
            item {
                FluidCardGroup {
                    FluidSection("00", str("界面", "Interface"))
                    Text(
                        str("切换 App UI", "Switch App UI"),
                        color = Fluid.Text, fontSize = 13.sp, fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        str("经典界面与 NEO 界面完整保留，随时可切回。",
                            "Classic and NEO UIs are kept intact; switch back anytime."),
                        color = Fluid.Dim, fontSize = 9.5.sp, lineHeight = 14.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    FluidSegments(
                        labels = listOf(
                            str("经典", "Classic"),
                            "NEO",
                            str("虚幻流体", "Fluid"),
                            "iOS UI"
                        ),
                        selected = s.uiStyle.coerceIn(0, 3)
                    ) { idx ->
                        if (idx != s.uiStyle) {
                            store.update { it.copy(uiStyle = idx) }
                            notice = when (idx) {
                                1 -> str("已切换到 NEO 界面", "NEO UI applied")
                                2 -> str("已切换到虚幻流体界面", "Phantom Fluid UI applied")
                                3 -> str("已切换到 iOS UI", "iOS UI applied")
                                else -> str("已切换回经典界面", "Classic UI applied")
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    FluidHair()
                    FluidRow(T.language, str("跟随系统", "Follow system")) {
                        FluidTag(Lang.shortLabel(), Fluid.IrisC)
                    }
                }
            }

            // ---------- 01 解码 ----------
            item {
                FluidCardGroup {
                    FluidSection("01", str("解码", "Decoding"))
                    SettingRow(str("硬件解码", "Hardware decoding"), str("默认走硬件解码，省电且流畅", "Hardware decode by default")) {
                        FluidSwitch(s.hardwareDecode) { v -> edit { it.copy(hardwareDecode = v) } }
                    }
                    FluidHair()
                    SettingRow(
                        str("冷门编码自动软解", "Auto software for rare codecs"),
                        str("VP9 / AV1 / OGG / Opus 等自动切换，无需手动设置",
                            "VP9 / AV1 / OGG / Opus switch automatically")
                    ) {
                        FluidSwitch(s.autoSoftDecode) { v -> edit { it.copy(autoSoftDecode = v) } }
                    }
                    FluidHair()
                    SettingRow(str("强制软件解码", "Force software"), str("全局强制软件解码（最稳，最耗电）", "Force software decode")) {
                        FluidSwitch(s.forceSoftware) { v -> edit { it.copy(forceSoftware = v) } }
                    }
                    FluidHair()
                    FluidChoice(
                        title = str("自定义选择解码", "Custom decoder"),
                        options = listOf(0 to str("硬件解码", "Hardware"), 1 to str("软件解码", "Software"), 2 to str("Turbo 直出", "Turbo direct")),
                        selected = s.decodeMode
                    ) { v -> edit { it.copy(decodeMode = v) } }
                    FluidHair()
                    SettingRow(
                        str("跳过环路滤波", "Skip loop filter"),
                        str("低配机提速，画质略降", "Faster on low-end devices")
                    ) {
                        FluidSwitch(s.skipLoopFilter) { v -> edit { it.copy(skipLoopFilter = v) } }
                    }
                    FluidHair()
                    Column(Modifier.padding(top = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(str("文件缓存", "File cache"), color = Fluid.Text, fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f))
                            FluidTag("${s.cacheMs} ms", Fluid.IrisB)
                        }
                        FluidSlider(
                            value = s.cacheMs.toFloat(),
                            range = 100f..3000f,
                            onChange = { v -> edit { it.copy(cacheMs = v.toInt()) } }
                        )
                    }
                }
            }

            // ---------- 02 播放 ----------
            item {
                FluidCardGroup {
                    FluidSection("02", str("播放", "Playback"))
                    FluidChoice(
                        title = str("默认倍速", "Default speed"),
                        options = listOf(0.5f to "0.5×", 0.75f to "0.75×", 1f to "1.0×",
                            1.25f to "1.25×", 1.5f to "1.5×", 2f to "2.0×"),
                        selected = s.defaultSpeed
                    ) { v -> edit { it.copy(defaultSpeed = v) } }
                    FluidHair()
                    SettingRow(str("自动下一首", "Auto next"), str("播完自动下一个", "Play next automatically")) {
                        FluidSwitch(s.autoNext) { v -> edit { it.copy(autoNext = v) } }
                    }
                    FluidHair()
                    SettingRow(T.playlist + " · " + str("循环", "Repeat"), str("列表循环 / 单曲 / 不循环", "Loop list / one / off")) {
                        FluidTag(
                            listOf(str("列表循环", "List"), str("单曲", "One"), str("不循环", "Off"))
                                .getOrElse(s.repeatMode) { "—" },
                            Fluid.IrisC
                        )
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FluidGhostPill(str("切换循环", "Cycle repeat"), modifier = Modifier.weight(1f)) {
                            edit { it.copy(repeatMode = (it.repeatMode + 1) % 3) }
                        }
                        FluidGhostPill(str("随机", "Shuffle") + (if (s.shuffle) " ✓" else ""), modifier = Modifier.weight(1f)) {
                            edit { it.copy(shuffle = !it.shuffle) }
                        }
                    }
                    FluidHair()
                    SettingRow(str("继续上次进度", "Resume position"), str("重新打开接着播", "Resume on reopen")) {
                        FluidSwitch(s.resumePlayback) { v -> edit { it.copy(resumePlayback = v) } }
                    }
                    FluidHair()
                    SettingRow(str("自动进入小窗", "Auto PiP"), str("按 Home 时自动小窗", "Enter PiP on Home")) {
                        FluidSwitch(s.autoPip) { v -> edit { it.copy(autoPip = v) } }
                    }
                    FluidHair()
                    Column(Modifier.padding(top = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(str("跳过片头", "Skip intro"), color = Fluid.Text, fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f))
                            FluidTag("${s.skipIntroSec} s", Fluid.IrisB)
                        }
                        FluidSlider(
                            value = s.skipIntroSec.toFloat(),
                            range = 0f..120f,
                            onChange = { v -> edit { it.copy(skipIntroSec = v.toInt()) } }
                        )
                    }
                }
            }

            // ---------- 03 字幕 ----------
            item {
                FluidCardGroup {
                    FluidSection("03", T.subtitles)
                    SettingRow(str("自动匹配同名字幕", "Auto-match subtitles"), str("同目录同名 srt/ass", "Same-name srt/ass")) {
                        FluidSwitch(s.subtitleAutoMatch) { v -> edit { it.copy(subtitleAutoMatch = v) } }
                    }
                    FluidHair()
                    SettingRow(str("显示字幕", "Show subtitles")) {
                        FluidSwitch(s.subtitleEnabled) { v ->
                            edit { it.copy(subtitleEnabled = v) }
                            engine.setSubtitleEnabled(v)
                        }
                    }
                    FluidHair()
                    Column(Modifier.padding(top = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(str("字幕字号", "Subtitle size"), color = Fluid.Text, fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f))
                            FluidTag("${s.subtitleSize}", Fluid.IrisB)
                        }
                        FluidSlider(s.subtitleSize.toFloat(), 16f..80f) { v ->
                            edit { it.copy(subtitleSize = v.toInt()) }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(str("背景浓度", "Background"), color = Fluid.Text, fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f))
                            FluidTag("${s.subtitleBg}", Fluid.IrisB)
                        }
                        FluidSlider(s.subtitleBg.toFloat(), 0f..255f) { v ->
                            edit { it.copy(subtitleBg = v.toInt()) }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(str("字幕延迟", "Subtitle delay"), color = Fluid.Text, fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f))
                            FluidTag("${s.subtitleDelayMs} ms", Fluid.IrisC)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FluidGhostPill("-0.5s", modifier = Modifier.weight(1f)) {
                                edit { it.copy(subtitleDelayMs = it.subtitleDelayMs - 500) }
                                engine.setSubtitleDelay(store.state.value.subtitleDelayMs)
                            }
                            FluidGhostPill("+0.5s", modifier = Modifier.weight(1f)) {
                                edit { it.copy(subtitleDelayMs = it.subtitleDelayMs + 500) }
                                engine.setSubtitleDelay(store.state.value.subtitleDelayMs)
                            }
                            FluidGhostPill(str("归零", "Reset"), modifier = Modifier.weight(1f)) {
                                edit { it.copy(subtitleDelayMs = 0L) }
                                engine.setSubtitleDelay(0L)
                            }
                        }
                    }
                }
            }

            // ---------- 04 音频 ----------
            item {
                FluidCardGroup {
                    FluidSection("04", T.audio)
                    SettingRow(str("音量增强", "Volume boost"), str("超过 100% 输出", "Output above 100%")) {
                        FluidSwitch(s.volumeBoost) { v -> edit { it.copy(volumeBoost = v) } }
                    }
                    FluidHair()
                    if (eqNames.isNotEmpty()) {
                        FluidChoice(
                            title = T.eqPresets,
                            options = (listOf(-1 to str("关闭", "Off")) +
                                eqNames.mapIndexed { i, n -> i to n }).take(9),
                            selected = s.eqPreset
                        ) { v ->
                            edit { it.copy(eqPreset = v, eqCustom = false) }
                            engine.applyEqNow()
                        }
                        FluidHair()
                    }
                    Column(Modifier.padding(top = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(str("音频延迟", "Audio delay"), color = Fluid.Text, fontSize = 12.5.sp,
                                modifier = Modifier.weight(1f))
                            FluidTag("${s.audioDelayMs} ms", Fluid.IrisC)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FluidGhostPill("-50ms", modifier = Modifier.weight(1f)) {
                                edit { it.copy(audioDelayMs = it.audioDelayMs - 50) }
                                engine.applyEqNow()
                            }
                            FluidGhostPill("+50ms", modifier = Modifier.weight(1f)) {
                                edit { it.copy(audioDelayMs = it.audioDelayMs + 50) }
                                engine.applyEqNow()
                            }
                            FluidGhostPill(str("归零", "Reset"), modifier = Modifier.weight(1f)) {
                                edit { it.copy(audioDelayMs = 0L) }
                                engine.applyEqNow()
                            }
                        }
                    }
                }
            }

            // ---------- 05 屏幕与省电 ----------
            item {
                FluidCardGroup {
                    FluidSection("05", str("屏幕与省电", "Screen & power"))
                    SettingRow(str("保持屏幕常亮", "Keep screen on")) {
                        FluidSwitch(s.keepScreenOn) { v -> edit { it.copy(keepScreenOn = v) } }
                    }
                    FluidHair()
                    SettingRow(str("省电模式", "Power save"), str("后台停渲染、降低轮询", "Stop rendering in background")) {
                        FluidSwitch(s.powerSave) { v -> edit { it.copy(powerSave = v) } }
                    }
                    FluidHair()
                    SettingRow(T.audioMode, str("视频只出声音，不渲染画面", "Audio only, no video rendering")) {
                        FluidSwitch(s.audioOnlyMode) { v ->
                            edit { it.copy(audioOnlyMode = v) }
                            engine.setBackgroundSuspended(false)
                        }
                    }
                    FluidHair()
                    SettingRow(str("后台自动纯音频", "Background audio-only")) {
                        FluidSwitch(s.backgroundAudioOnly) { v -> edit { it.copy(backgroundAudioOnly = v) } }
                    }
                }
            }

                // v3.38: USB exclusive output (Bit-perfect)
                item {
                    com.duplayer.app.ui.UsbExclusiveSettingsSection(engine)
                }

            // ---------- 06 其他 ----------
            item {
                FluidCardGroup {
                    FluidSection("06", str("其他", "More"))
                    SettingRow(
                        str("可访问部分文件和完整访问权限",
                            "Partial files and full file access"),
                        if (fullFileAccess) {
                            str("已开启完整访问，可扫描共享存储中的全部文件",
                                "Full access on: scan every file in shared storage")
                        } else {
                            str("默认关闭；当前仅访问媒体库部分文件，开启后申请管理全部文件权限",
                                "Off by default; opens Android all-files access settings")
                        }
                    ) {
                        FluidSwitch(fullFileAccess) {
                            val launched = runCatching {
                                fullAccessLauncher.launch(
                                    com.duplayer.app.util.StorageAccess
                                        .allFilesSettingsIntent(ctx)
                                )
                            }.isSuccess
                            if (!launched) {
                                fullFileAccess = com.duplayer.app.util.StorageAccess
                                    .hasAllFilesAccess()
                                notice = str("无法打开系统权限页，请在系统设置中授予所有文件访问权限",
                                    "Open system settings and allow all-files access")
                            }
                        }
                    }
                    FluidHair()
                    FluidRow(
                        str("历史记录", "Playback history"),
                        str("共 ${PlayHistory.count()} 条 · 看完自动留存",
                            "${PlayHistory.count()} items · kept after watching"),
                        onClick = { HistoryLauncher.show() }
                    ) {
                        Icon(Icons.Default.History, null, tint = Fluid.IrisB, modifier = Modifier.size(18.dp))
                    }
                    FluidHair()
                    FluidRow(T.rescan, str("重新扫描手机全部音视频", "Rescan all media"), onClick = onRescan) {
                        Icon(Icons.Default.Refresh, null, tint = Fluid.IrisB, modifier = Modifier.size(18.dp))
                    }
                    FluidHair()
                    FluidRow(T.clearPositions, str("同时清空历史与续播进度", "Clears history and resume points"),
                        onClick = {
                            store.clearAllPositions()
                            PlayHistory.clear()
                            notice = str("历史与播放记录已清空", "History cleared")
                        }) {
                        Icon(Icons.Default.DeleteSweep, null, tint = Fluid.Ember, modifier = Modifier.size(18.dp))
                    }
                    FluidHair()
                    FluidRow(str("收藏彩蛋", "Easter egg"), str("隐藏的节日页面", "Hidden seasonal page"), onClick = onValentine) {
                        Icon(Icons.Default.Favorite, null, tint = Fluid.Ember, modifier = Modifier.size(18.dp))
                    }
                    FluidHair()
                    FluidRow(str("浏览本地相册照片", "Browse local photos"),
                        str("流体画廊 · 需授予照片权限", "Fluid gallery · photo permission"),
                        onClick = { com.duplayer.app.ui.PhotoLauncher.show() }) {
                        FluidTag("PHOTO", Fluid.IrisB, filled = true)
                    }
                    FluidHair()
                    FluidRow(str("解析视频链接", "Resolve video link"),
                        str("信号解码 · 在线观看，不下载", "Signal decoder · streaming only"),
                        onClick = { com.duplayer.app.ui.OnlineLauncher.show() }) {
                        FluidTag("LINK", Fluid.IrisA, filled = true)
                    }
                    FluidHair()
                    FluidRow(
                        str("关于 App", "About"),
                        "DuPlayer v$version · ${str("本机处理，不联网 · 点击查看技术框架", "on-device, offline · tap for stack")}",
                        onClick = { AboutLauncher.show() }
                    ) {
                        FluidTag("FLUID", Fluid.IrisA)
                    }
                }
            }

            item {
                Column(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    FluidDial(Modifier.size(64.dp), clock = clock, progress = 0.2f, spinning = true, strokeWidth = 1.5.dp)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        str("虚幻流体 · PHANTOM FLUID", "PHANTOM FLUID"),
                        color = Fluid.Faint, fontSize = 8.5.sp, fontFamily = Fluid.Mono, letterSpacing = 2.sp
                    )
                }
            }
        }

        if (notice != null) {
            Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp)
                    .clip(RoundedCornerShape(50)).background(Color.Black.copy(0.75f))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Text(notice!!, color = Fluid.Text, fontSize = 10.sp, fontFamily = Fluid.Mono)
            }
        }
    }
}

@Composable
private fun FluidCardGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(26.dp))
            .background(fluidGlass())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        content = content
    )
}

@Composable
private fun SettingRow(
    title: String,
    hint: String? = null,
    trailing: @Composable () -> Unit
) {
    FluidRow(title, hint, trailing = trailing)
}
