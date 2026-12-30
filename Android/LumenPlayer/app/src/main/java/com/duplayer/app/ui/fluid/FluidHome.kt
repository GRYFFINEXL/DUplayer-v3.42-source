package com.duplayer.app.ui.fluid

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.*
import com.duplayer.app.ui.T
import com.duplayer.app.ui.MediaPermissionEffect
import com.duplayer.app.ui.rememberLoopClock
import com.duplayer.app.ui.str
import com.duplayer.app.viewmodel.PlayerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「虚幻流体」首页。
 *
 * 结构（与经典 / NEO 都不同）：一张横贯的流体 Hero（标题 + 统计 + 自转刻度盘）、
 * 一枚会发光的搜索胶囊、液体分段控制、目录胶囊流，最后是圆角玻璃卡片网格。
 * 卡片/胶囊按下时会绕轴倾斜并扫过一道虹彩高光（[fluidTilt] / [fluidSweepOverlay]）。
 *
 * 数据与行为完全复用 [PlayerViewModel]：搜索、分类、目录过滤、扫描、长按菜单、导出 MP3 均与
 * 经典 / NEO 一致，只是换了呈现。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FluidHomeScreen(
    vm: PlayerViewModel,
    listState: androidx.compose.foundation.lazy.LazyListState,
    gridState: LazyGridState,
    onPlay: (MediaItem, List<MediaItem>, PlayOptions) -> Unit,
    onSettings: () -> Unit
) {
    val ctx = LocalContext.current
    val all by vm.all.collectAsState()
    val visible by vm.visible.collectAsState()
    val query by vm.query.collectAsState()
    val tab by vm.tab.collectAsState()
    val folder by vm.folder.collectAsState()
    val loading by vm.loading.collectAsState()
    val perm by vm.permissionGranted.collectAsState()
    val clock = rememberLoopClock(fps = 12, label = "fluidhome")

    // 首启/回到前台时补齐媒体权限（否则只会停在“需要权限”的空态）
    val requestPerm = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.refreshPermission() }
    val perms = remember {
        if (android.os.Build.VERSION.SDK_INT >= 33)
            arrayOf(android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    MediaPermissionEffect(granted = perm) { requestPerm.launch(perms) }

    var sheet by remember { mutableStateOf<MediaItem?>(null) }
    var info by remember { mutableStateOf<MediaItem?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(toast) { if (toast != null) { kotlinx.coroutines.delay(2600); toast = null } }
    LaunchedEffect(exporting) {
        val target = info ?: return@LaunchedEffect
        if (!exporting) return@LaunchedEffect
        val r = withContext(Dispatchers.IO) { MediaExporter.export(ctx, target) }
        exporting = false
        toast = if (r.ok) "${T.exportDone}: ${r.fileName}" else "${T.exportFail}: ${r.detail}"
    }

    val buckets = remember(all) {
        all.map { it.bucket }.filter { it.isNotBlank() }.distinct().take(14)
    }
    val videoCount = remember(all) { all.count { it.isVideo } }
    val audioCount = all.size - videoCount

    Box(Modifier.fillMaxSize().background(Fluid.Ink)) {
        FluidBackdrop(Modifier.fillMaxSize(), clock = clock, intensity = 0.9f)

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = gridState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize().statusBarsPadding()
        ) {
            // ---------- 顶部品牌行 ----------
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        FluidLabel(str("虚幻流体 · 界面 03", "phantom fluid · ui 03"), Fluid.IrisB)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            str("PHANTOM FLUID", "PHANTOM FLUID"),
                            color = Fluid.Text.copy(0.92f),
                            fontSize = 11.sp,
                            fontFamily = Fluid.Mono,
                            letterSpacing = 3.sp
                        )
                    }
                    FluidIconOrb(Icons.Default.Bolt, str("省电", "Power"), active = false) { vm.scan() }
                    Spacer(Modifier.width(8.dp))
                    FluidIconOrb(Icons.Default.Tune, T.settings) { onSettings() }
                }
            }

            // ---------- Hero ----------
            item(span = { GridItemSpan(maxLineSpan) }) {
                FluidHero(
                    clock = clock,
                    total = all.size,
                    videos = videoCount,
                    audios = audioCount,
                    scanning = loading
                )
            }

            // ---------- 搜索胶囊 ----------
            item(span = { GridItemSpan(maxLineSpan) }) {
                FluidSearchPill(
                    value = query,
                    placeholder = T.search,
                    onValueChange = { vm.setQuery(it) }
                )
            }

            // ---------- 分段 + 目录 ----------
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    FluidSegments(
                        labels = listOf(T.all, T.video, T.audio),
                        selected = tab,
                        modifier = Modifier.padding(top = 2.dp)
                    ) { vm.setTab(it) }
                    Spacer(Modifier.height(10.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FluidFolderChip(
                                text = T.allFolders,
                                active = folder == null
                            ) { vm.setFolder(null) }
                        }
                        items(buckets) { b ->
                            FluidFolderChip(text = b, active = folder == b) { vm.setFolder(b) }
                        }
                    }
                }
            }

            // ---------- 空状态 / 权限 ----------
            if (!perm || visible.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    FluidEmptyState(
                        permission = !perm,
                        loading = loading,
                        scanningText = T.scanning,
                        emptyText = T.notFound,
                        needPerm = T.needPerm,
                        intro = T.scanIntro,
                        onScan = {
                            vm.refreshPermission()
                            vm.scan()
                        }
                    )
                }
            }

            // ---------- 卡片 ----------
            items(visible, key = { "${it.id}_${it.type}" }) { item ->
                FluidMediaCard(
                    item = item,
                    store = vm.store,
                    onOpen = {
                        onPlay(
                            item,
                            visible,
                            PlayOptions(startMs = null)
                        )
                    },
                    onLongPress = { sheet = item }
                )
            }
        }

        // 底部提示条
        if (toast != null) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(0.72f))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Text(toast!!, color = Fluid.Text, fontSize = 10.sp, fontFamily = Fluid.Mono)
            }
        }

        sheet?.let { target ->
            FluidActionSheet(
                item = target,
                onDismiss = { sheet = null },
                onPlayNow = {
                    onPlay(target, visible, PlayOptions())
                    sheet = null
                },
                onPlayFromStart = {
                    onPlay(target, visible, PlayOptions(startMs = 0L))
                    sheet = null
                },
                onExport = {
                    sheet = null
                    info = target
                    exporting = true
                },
                onInfo = {
                    sheet = null
                    info = target
                }
            )
        }

        info?.let { target ->
            FluidInfoSheet(item = target, exporting = exporting, onDismiss = { if (!exporting) info = null })
        }
    }
}

// ---------------- Hero ----------------

@Composable
private fun FluidHero(
    clock: State<Long>,
    total: Int,
    videos: Int,
    audios: Int,
    scanning: Boolean
) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .height(178.dp)
            .clip(RoundedCornerShape(30.dp))
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF191A26), Color(0xFF0C0D14), Color(0xFF0A0B10))
                )
            )
    ) {
        // 内部流体光斑（局部，不影响全局背景）
        Canvas(Modifier.fillMaxSize()) {
            val t = clock.value / 1000f
            val c1 = Offset(size.width * (0.72f + 0.05f * kotlin.math.sin(t * 0.5f)), size.height * 0.35f)
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(Fluid.IrisA.copy(0.55f), Fluid.IrisB.copy(0.18f), Color.Transparent),
                    center = c1, radius = size.width * 0.55f
                ),
                radius = size.width * 0.55f, center = c1
            )
            val c2 = Offset(size.width * 0.2f, size.height * 0.95f)
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(Fluid.Ember.copy(0.30f), Color.Transparent),
                    center = c2, radius = size.width * 0.5f
                ),
                radius = size.width * 0.5f, center = c2
            )
            // 斜向高光条
            drawLine(
                Color.White.copy(0.06f),
                Offset(size.width * 0.08f, size.height * 0.92f),
                Offset(size.width * 0.55f, 0f),
                strokeWidth = 1.2f
            )
        }

        Column(Modifier.fillMaxSize().padding(start = 20.dp, top = 18.dp, bottom = 18.dp, end = 18.dp)) {
            FluidLabel(if (scanning) T.scanning else str("本地媒体库", "local library"))
            Spacer(Modifier.height(10.dp))
            Text(
                T.home,
                color = Fluid.Text,
                fontSize = 40.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = (-1.2).sp,
                lineHeight = 42.sp
            )
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.Bottom) {
                StatBlock("$total", str("条目", "items"))
                Spacer(Modifier.width(22.dp))
                StatBlock("$videos", T.video)
                Spacer(Modifier.width(22.dp))
                StatBlock("$audios", T.audio)
            }
        }

        // 右侧刻度盘
        FluidDial(
            modifier = Modifier.align(Alignment.TopEnd).padding(14.dp).size(104.dp),
            clock = clock,
            progress = if (total == 0) 0f else (videos.toFloat() / total).coerceIn(0.05f, 0.95f),
            spinning = true,
            strokeWidth = 2.dp
        )
    }
}

@Composable
private fun StatBlock(value: String, label: String) {
    Column {
        Text(
            value,
            color = Fluid.Text,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = Fluid.Display,
            lineHeight = 24.sp
        )
        Text(label.uppercase(), color = Fluid.Dim, fontSize = 8.sp, fontFamily = Fluid.Mono, letterSpacing = 1.2.sp)
    }
}

// ---------------- 搜索 ----------------

@Composable
private fun FluidSearchPill(value: String, placeholder: String, onValueChange: (String) -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(0.055f))
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.padding(start = 10.dp).size(34.dp).clip(RoundedCornerShape(50))
                    .background(Fluid.IrisB.copy(0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Search, null, tint = Fluid.IrisB, modifier = Modifier.size(17.dp))
            }
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(placeholder, color = Fluid.Dim, fontSize = 11.5.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = TextStyle(color = Fluid.Text, fontSize = 12.sp),
                    cursorBrush = SolidColor(Fluid.IrisB),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (value.isNotEmpty()) {
                Box(Modifier.padding(end = 8.dp)) {
                    FluidIconOrb(Icons.Default.Close, T.cancel, size = 30.dp) { onValueChange("") }
                }
            }
        }
    }
}

@Composable
private fun FluidFolderChip(text: String, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .then(
                if (active) Modifier.background(fluidIrisLine())
                else Modifier.background(Color.White.copy(0.05f))
            )
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 8.dp)
    ) {
        Text(
            text,
            color = if (active) Fluid.Ink else Fluid.Dim,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
        )
    }
}

// ---------------- 卡片 ----------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FluidMediaCard(
    item: MediaItem,
    store: SettingsStore,
    onOpen: () -> Unit,
    onLongPress: () -> Unit
) {
    val ctx = LocalContext.current
    var bmp by remember(item.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(item.id) {
        bmp = withContext(Dispatchers.IO) {
            store.getCover(item.id) ?: if (item.isVideo)
                MediaRepository.getThumbnail(ctx, item) else MediaRepository.getAlbumArt(ctx, item)
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(fluidGlass())
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1.32f)
        ) {
            val b = bmp
            if (b != null) {
                androidx.compose.foundation.Image(
                    b.asImageBitmap(), null, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    alpha = 0.92f
                )
            } else {
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(Brush.linearGradient(listOf(Color(0xFF1A1B25), Color(0xFF0C0D13))))
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(Fluid.IrisA.copy(0.22f), Color.Transparent),
                            center = Offset(size.width * 0.7f, size.height * 0.2f),
                            radius = size.width * 0.8f
                        ),
                        radius = size.width * 0.8f,
                        center = Offset(size.width * 0.7f, size.height * 0.2f)
                    )
                }
            }
            // 底部暗角，保证文字压得住画面
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(0.15f), Color.Black.copy(0.72f))
                    )
                )
            )
            // 类型标记
            FluidTag(
                text = if (item.isVideo) T.video else T.audio,
                tint = if (item.isVideo) Fluid.IrisB else Fluid.IrisC,
                modifier = Modifier.align(Alignment.TopStart).padding(9.dp)
            )
            if (item.duration > 0) {
                Text(
                    formatDuration(item.duration),
                    color = Color.White.copy(0.9f),
                    fontSize = 9.sp,
                    fontFamily = Fluid.Mono,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(9.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(0.45f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
        }
        Column(Modifier.padding(start = 11.dp, end = 11.dp, top = 9.dp, bottom = 12.dp)) {
            Text(
                item.name.substringBeforeLast('.'),
                color = Fluid.Text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(3.dp))
            Text(
                buildString {
                    append(item.ext.ifEmpty { "FILE" })
                    if (item.size > 0) { append(" · "); append(formatSize(item.size)) }
                },
                color = Fluid.Dim,
                fontSize = 8.5.sp,
                fontFamily = Fluid.Mono,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

// ---------------- 空状态 ----------------

@Composable
private fun FluidEmptyState(
    permission: Boolean,
    loading: Boolean,
    scanningText: String,
    emptyText: String,
    needPerm: String,
    intro: String,
    onScan: () -> Unit
) {
    val clock = rememberLoopClock(fps = 12, label = "fluidempty")
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 26.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(fluidGlass())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.size(120.dp), contentAlignment = Alignment.Center) {
            FluidDial(Modifier.fillMaxSize(), clock = clock, progress = 0.35f, spinning = loading)
            Text(
                if (loading) "…" else "0",
                color = Fluid.Text,
                fontSize = 26.sp,
                fontWeight = FontWeight.Black
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            if (permission) emptyText else needPerm,
            color = Fluid.Text,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            if (loading) scanningText else intro,
            color = Fluid.Dim,
            fontSize = 10.sp,
            lineHeight = 16.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        FluidPrimaryPill(if (loading) scanningText else T.rescan, icon = Icons.Default.Refresh) { onScan() }
    }
}

// ---------------- 长按菜单 ----------------

@Composable
private fun FluidActionSheet(
    item: MediaItem,
    onDismiss: () -> Unit,
    onPlayNow: () -> Unit,
    onPlayFromStart: () -> Unit,
    onExport: () -> Unit,
    onInfo: () -> Unit
) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(0.55f)).clickable { onDismiss() }) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
                .background(fluidGlass())
                .clickable(enabled = false) {}
                .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 26.dp)
        ) {
            Box(
                Modifier.align(Alignment.CenterHorizontally).width(44.dp).height(4.dp)
                    .clip(RoundedCornerShape(50)).background(Color.White.copy(0.2f))
            )
            Spacer(Modifier.height(16.dp))
            Text(item.name, color = Fluid.Text, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Text(
                "${item.ext} · ${formatSize(item.size)} · ${formatDuration(item.duration)}",
                color = Fluid.Dim, fontSize = 9.sp, fontFamily = Fluid.Mono
            )
            Spacer(Modifier.height(12.dp))
            FluidHair()
            SheetRow(T.play, Icons.Default.PlayArrow, onPlayNow)
            SheetRow(str("从头播放", "Play from start"), Icons.Default.Replay, onPlayFromStart)
            SheetRow(T.exportMp3, Icons.Default.GraphicEq, onExport)
            SheetRow(T.info, Icons.Default.Info, onInfo)
            SheetRow(str("查看完整属性", "Full metadata"), Icons.Default.Memory) {
                onDismiss()
                com.duplayer.app.ui.MediaInfoLauncher.show(item)
            }
        }
    }
}

@Composable
private fun SheetRow(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = Fluid.IrisB, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, color = Fluid.Text, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Icon(Icons.Default.ChevronRight, null, tint = Fluid.Faint, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun FluidInfoSheet(item: MediaItem, exporting: Boolean, onDismiss: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(0.62f)).clickable { onDismiss() }) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
                .background(fluidGlass())
                .clickable(enabled = false) {}
                .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 26.dp)
        ) {
            Text(T.info, color = Fluid.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            FluidHair()
            InfoRow(str("文件名", "Name"), item.name)
            InfoRow(str("类型", "Type"), if (item.isVideo) T.video else T.audio)
            InfoRow(str("格式", "Format"), item.ext.ifEmpty { "—" })
            InfoRow(str("大小", "Size"), formatSize(item.size))
            InfoRow(str("时长", "Duration"), formatDuration(item.duration))
            InfoRow(str("分辨率", "Resolution"), if (item.width > 0) "${item.width}×${item.height}" else "—")
            InfoRow(str("目录", "Folder"), item.bucket.ifEmpty { "—" })
            if (exporting) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FluidDial(Modifier.size(22.dp), progress = 0.4f, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(T.exporting, color = Fluid.IrisB, fontSize = 10.sp, fontFamily = Fluid.Mono)
                }
            }
            Spacer(Modifier.height(16.dp))
            FluidGhostPill(T.close, modifier = Modifier.fillMaxWidth()) { onDismiss() }
        }
    }
}

@Composable
private fun InfoRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
        Text(k, color = Fluid.Dim, fontSize = 10.sp, modifier = Modifier.width(88.dp))
        Text(v, color = Fluid.Text.copy(0.92f), fontSize = 10.5.sp, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}
