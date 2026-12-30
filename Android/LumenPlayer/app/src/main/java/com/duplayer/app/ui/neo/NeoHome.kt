package com.duplayer.app.ui.neo

import com.duplayer.app.ui.I18n
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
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
import com.duplayer.app.ui.LibraryLayout
import com.duplayer.app.ui.MediaPermissionEffect
import com.duplayer.app.ui.T
import com.duplayer.app.ui.rememberLoopClock
import com.duplayer.app.ui.str
import com.duplayer.app.viewmodel.PlayerViewModel

/**
 * NEO 首页：仪表盘式媒体库。
 *
 * 与经典首页共用同一套 ViewModel / 扫描 / 权限 / 缩略图缓存，只是换了视觉与信息层级；
 * 功能不减少：搜索、全部/视频/音频、目录筛选、四种排版、长按菜单、导出 MP3。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NeoHomeScreen(
    vm: PlayerViewModel,
    listState: androidx.compose.foundation.lazy.LazyListState,
    gridState: LazyGridState,
    onPlay: (MediaItem, List<MediaItem>, PlayOptions) -> Unit,
    onSettings: () -> Unit
) {
    val ctx = LocalContext.current
    val items by vm.visible.collectAsState()
    val all by vm.all.collectAsState()
    val loading by vm.loading.collectAsState()
    val tab by vm.tab.collectAsState()
    val query by vm.query.collectAsState()
    val granted by vm.permissionGranted.collectAsState()
    val folder by vm.folder.collectAsState()
    val msg by vm.scanMessage.collectAsState()
    val scanProgress by vm.scanProgress.collectAsState()
    val scanPhase by vm.scanPhase.collectAsState()
    val settings by vm.store.state.collectAsState()

    var actionItem by remember { mutableStateOf<MediaItem?>(null) }
    var exportItem by remember { mutableStateOf<MediaItem?>(null) }
    var exportMsg by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }

    val requestPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.refreshPermission() }

    LaunchedEffect(Unit) { vm.setTab(settings.defaultTab) }
    val perms = remember {
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    val askPermission = { requestPerm.launch(perms) }
    MediaPermissionEffect(granted = granted, request = askPermission)
    LaunchedEffect(exportItem) {
        val target = exportItem ?: return@LaunchedEffect
        exporting = true; exportMsg = null
        val r = MediaExporter.export(ctx, target)
        exporting = false
        exportMsg = if (r.ok) "${T.exportDone}: ${r.fileName}" else "${T.exportFail}: ${r.detail}"
        exportItem = null
    }
    LaunchedEffect(exportMsg) { if (exportMsg != null) { kotlinx.coroutines.delay(3200); exportMsg = null } }

    val clock = rememberLoopClock(fps = 10, label = "neohome")

    Box(Modifier.fillMaxSize()) {
        NeoBackground(clock = clock)

        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            // ---------- 抬头 ----------
            Column(Modifier.padding(start = 16.dp, end = 10.dp, top = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(26.dp).background(NeoAcid),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("D", color = NeoInk, fontSize = 16.sp,
                            fontWeight = FontWeight.Black, fontFamily = NeoMono)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "DU PLAYER", color = NeoText, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold, letterSpacing = 4.sp
                        )
                        NeoLabel("pulse / signal · v3.21", color = NeoAcid, size = 8.sp)
                    }
                    // 活体状态灯：1.2s 呼吸，只在绘制阶段读时钟
                    Box(
                        Modifier.size(60.dp, 26.dp).border(1.dp, NeoLine)
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.foundation.Canvas(Modifier.size(5.dp)) {
                                val p = (clock.value % 1200L) / 1200f
                                val a = if (p < 0.5f) 1f - p * 2f else (p - 0.5f) * 2f
                                drawCircle(NeoAcid.copy(0.35f + 0.65f * a), radius = size.minDimension / 2f)
                            }
                            Spacer(Modifier.width(5.dp))
                            NeoLabel(if (loading) "scan" else "ready", color = NeoDim, size = 8.sp)
                        }
                    }
                    IconButton(onClick = onSettings, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Settings, T.settings, tint = NeoText,
                            modifier = Modifier.size(19.dp))
                    }
                }

                Spacer(Modifier.height(10.dp))
                NeoHair(NeoAcid.copy(0.35f))
                Spacer(Modifier.height(5.dp))
                NeoMarquee(
                    "${all.size} ITEMS · ${all.count { it.isVideo }} VIDEO · " +
                        "${all.count { !it.isVideo }} AUDIO · LIBVLC 3.6 · LOCAL ONLY",
                    color = NeoDim
                )
                Spacer(Modifier.height(5.dp))
                NeoHair()

                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NeoTag("${all.size} items", NeoAcid, filled = true)
                    NeoTag("${all.count { it.isVideo }} video", NeoDim)
                    NeoTag("${all.count { !it.isVideo }} audio", NeoDim)
                }

                Spacer(Modifier.height(14.dp))
                // 搜索：方框 + 等宽占位
                Row(
                    Modifier.fillMaxWidth().height(38.dp)
                        .border(1.dp, if (query.isEmpty()) NeoLine else NeoAcid.copy(0.6f))
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Search, null, tint = NeoDim,
                        modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f)) {
                        if (query.isEmpty()) {
                            Text(str("搜索媒体 / 文件夹", "search media / folder"),
                                color = NeoDim, fontSize = 12.sp, fontFamily = NeoMono)
                        }
                        BasicTextField(
                            value = query, onValueChange = vm::setQuery, singleLine = true,
                            textStyle = TextStyle(color = NeoText, fontSize = 12.sp, fontFamily = NeoMono),
                            cursorBrush = SolidColor(NeoAcid),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (query.isNotEmpty()) {
                        Icon(Icons.Default.Close, null, tint = NeoDim,
                            modifier = Modifier.size(15.dp).combinedClickable(onClick = { vm.setQuery("") }))
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    listOf("${T.all} ${all.size}", "${T.video} ${all.count { it.isVideo }}",
                        "${T.audio} ${all.count { !it.isVideo }}").forEachIndexed { i, label ->
                        val on = tab == i
                        Box(
                            Modifier.padding(end = 6.dp).height(26.dp)
                                .background(if (on) NeoAcid else Color.Transparent)
                                .border(1.dp, if (on) NeoAcid else NeoLine)
                                .combinedClickable(onClick = { vm.setTab(i) })
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, color = if (on) NeoInk else NeoDim,
                                fontSize = 10.sp, fontFamily = NeoMono, maxLines = 1)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    // 排版切换：直接循环，少一层弹窗
                    Box(
                        Modifier.size(26.dp).border(1.dp, NeoLine)
                            .combinedClickable(onClick = {
                                val next = (settings.layoutMode + 1) % LibraryLayout.entries.size
                                vm.store.update { it.copy(layoutMode = next) }
                            }),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.ViewQuilt, T.layout, tint = NeoText,
                            modifier = Modifier.size(14.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier.size(26.dp).border(1.dp, NeoLine)
                            .combinedClickable(onClick = { vm.scan() }),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Refresh, T.rescan, tint = NeoAcid,
                            modifier = Modifier.size(14.dp))
                    }
                }

                val buckets = remember(all) { vm.buckets() }
                if (buckets.isNotEmpty()) {
                    Spacer(Modifier.height(9.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(listOf(null to T.allFolders) +
                            buckets.map { it.first to "${it.first} · ${it.second}" }) { (f, label) ->
                            val on = folder == f
                            Box(
                                Modifier.height(24.dp)
                                    .background(if (on) NeoText.copy(0.06f) else Color.Transparent)
                                    .border(1.dp, if (on) NeoAcid.copy(0.6f) else NeoLine)
                                    .combinedClickable(onClick = { vm.setFolder(f) })
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(label, color = if (on) NeoAcid else NeoDim,
                                    fontSize = 9.sp, fontFamily = NeoMono, maxLines = 1)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                NeoHair()
            }

            // ---------- 内容 ----------
            Box(Modifier.fillMaxSize()) {
                when {
                    loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(horizontal = 40.dp)) {
                            CircularProgressIndicator(color = NeoAcid, strokeWidth = 2.dp,
                                modifier = Modifier.size(26.dp))
                            Spacer(Modifier.height(12.dp))
                            NeoLabel(
                                if (scanPhase == 2) "SCANNING ALL FILES" else T.scanning,
                                color = NeoDim
                            )
                            Spacer(Modifier.height(12.dp))
                            LinearProgressIndicator(
                                progress = { scanProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(2.dp),
                                color = NeoAcid,
                                trackColor = NeoLine
                            )
                            Spacer(Modifier.height(6.dp))
                            NeoLabel("${(scanProgress.coerceIn(0f, 1f) * 100).toInt()}%",
                                color = NeoDim, size = 8.sp)
                        }
                    }
                    items.isEmpty() -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(30.dp)) {
                            Box(Modifier.size(64.dp).border(1.dp, NeoLine), Alignment.Center) {
                                Icon(Icons.Default.Movie, null, tint = NeoDim.copy(0.7f),
                                    modifier = Modifier.size(26.dp))
                            }
                            Spacer(Modifier.height(16.dp))
                            Text(if (granted) T.notFound else T.needPerm, color = NeoText,
                                fontSize = 15.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                            Spacer(Modifier.height(8.dp))
                            Text(T.scanIntro, color = NeoDim, fontSize = 11.sp,
                                lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 8.dp))
                            Spacer(Modifier.height(18.dp))
                            NeoPrimaryButton(
                                if (granted) T.rescan else T.grantPermission,
                                Icons.Default.Refresh,
                                Modifier.width(180.dp)
                            ) { if (!granted) askPermission() else vm.scan() }
                            if (msg.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                NeoLabel(msg, color = NeoDim, size = 8.sp)
                            }
                        }
                    }
                    else -> NeoLibrary(
                        items = items,
                        layout = LibraryLayout.from(settings.layoutMode),
                        settings = settings,
                        store = vm.store,
                        listState = listState, gridState = gridState,
                        onOpen = { m -> onPlay(m, items, PlayOptions()) },
                        onLongPress = { m -> actionItem = m }
                    )
                }

                if (exporting || exportMsg != null) {
                    Row(
                        Modifier.align(Alignment.BottomCenter).padding(20.dp)
                            .background(NeoPanel).border(1.dp, NeoAcid.copy(0.5f))
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (exporting) CircularProgressIndicator(
                            color = NeoAcid, strokeWidth = 1.5.dp,
                            modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(exportMsg ?: T.exporting, color = NeoText, fontSize = 11.sp)
                    }
                }
            }
        }

        actionItem?.let { m ->
            NeoActionSheet(
                item = m,
                onDismiss = { actionItem = null },
                onPlay = { opt -> onPlay(m, items, opt); actionItem = null },
                onExport = { exportItem = m; actionItem = null }
            )
        }
    }
}

/**
 * NEO 专用缩略图：无封面时用斜线填充 + 单色图标，而不是经典皮肤的紫蓝渐变，
 * 避免切换界面后卡片颜色与整体色调打架。
 */
@Composable
private fun NeoThumbnail(item: MediaItem, store: SettingsStore, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val coverPath = store.getCoverPath(item.id)
    var bmp by remember(item.id, coverPath) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(item.id, coverPath) {
        bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.getCover(item.id) ?: if (item.isVideo)
                MediaRepository.getThumbnail(ctx, item) else MediaRepository.getAlbumArt(ctx, item)
        }
    }
    Box(modifier.background(NeoInk2)) {
        val b = bmp
        if (b != null) {
            androidx.compose.foundation.Image(
                b.asImageBitmap(), null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                neoHatch(NeoAcid.copy(0.055f), 11f)
            }
            Box(
                Modifier.align(Alignment.Center).size(34.dp)
                    .border(1.dp, NeoAcid.copy(0.22f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(if (item.isVideo) Icons.Default.Movie else Icons.Default.MusicNote,
                    null, tint = NeoAcid.copy(0.45f), modifier = Modifier.size(16.dp))
            }
        }
    }
}

// ---------------- 排版 ----------------
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NeoLibrary(
    items: List<MediaItem>,
    layout: LibraryLayout,
    settings: PlayerSettings,
    store: SettingsStore,
    listState: androidx.compose.foundation.lazy.LazyListState,
    gridState: LazyGridState,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit
) {
    when (layout) {
        LibraryLayout.GRID, LibraryLayout.LARGE -> {
            val cols = when {
                layout == LibraryLayout.LARGE -> GridCells.Fixed(2)
                settings.gridColumns > 0 -> GridCells.Fixed(settings.gridColumns)
                else -> GridCells.Adaptive(148.dp)
            }
            LazyVerticalGrid(
                state = gridState, columns = cols,
                contentPadding = PaddingValues(12.dp, 12.dp, 12.dp, 28.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(items.size, key = { "${items[it].id}_${items[it].type}" }) { i ->
                    NeoCard(items[i], i, settings.showFileSize, store, onOpen, onLongPress,
                        tall = layout == LibraryLayout.LARGE)
                }
            }
        }
        LibraryLayout.LIST -> LazyColumn(
            state = listState,
            contentPadding = PaddingValues(12.dp, 10.dp, 12.dp, 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(items.size, key = { "${items[it].id}_${items[it].type}" }) { i ->
                NeoRowCard(items[i], i, settings.showFileSize, store, onOpen, onLongPress)
            }
        }
        LibraryLayout.SHELF -> {
            val groups = remember(items) { items.groupBy { it.bucket }.toList() }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(0.dp, 10.dp, 0.dp, 28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(groups, key = { it.first }) { (bucket, list) ->
                    Column {
                        Row(Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(bucket.uppercase(), color = NeoAcid, fontSize = 10.sp,
                                fontFamily = NeoMono, letterSpacing = 1.4.sp)
                            Spacer(Modifier.width(8.dp))
                            Box(Modifier.weight(1f).height(1.dp).background(NeoLine))
                            Spacer(Modifier.width(8.dp))
                            Text("%02d".format(list.size), color = NeoDim, fontSize = 9.sp,
                                fontFamily = NeoMono)
                        }
                        Spacer(Modifier.height(8.dp))
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(list.size, key = { "${list[it].id}_${list[it].type}" }) { i ->
                                Box(Modifier.width(186.dp)) {
                                    NeoCard(list[i], i, settings.showFileSize, store,
                                        onOpen, onLongPress)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NeoCard(
    item: MediaItem,
    index: Int,
    showSize: Boolean,
    store: SettingsStore,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit,
    tall: Boolean = false
) {
    Column(
        Modifier.fillMaxWidth().background(NeoInk2)
            .border(1.dp, NeoLine)
            .combinedClickable(onClick = { onOpen(item) }, onLongClick = { onLongPress(item) })
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (tall) 4f / 3f else 16f / 10f)) {
            NeoThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
            // 暗角，保证角标可读
            Box(Modifier.fillMaxSize().background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    listOf(Color.Black.copy(0.45f), Color.Transparent, Color.Black.copy(0.55f))
                )
            ))
            Text(
                "%03d".format(index + 1),
                color = NeoAcid, fontSize = 9.sp, fontFamily = NeoMono,
                modifier = Modifier.align(Alignment.TopStart).padding(7.dp)
            )
            Text(
                item.ext.take(5), color = NeoText, fontSize = 8.sp, fontFamily = NeoMono,
                letterSpacing = 1.sp,
                modifier = Modifier.align(Alignment.TopEnd).padding(7.dp)
            )
            if (item.subtitle.isNotEmpty()) {
                Text("CC", color = NeoInk, fontSize = 8.sp, fontFamily = NeoMono,
                    modifier = Modifier.align(Alignment.BottomStart).padding(7.dp)
                        .background(NeoAcid).padding(horizontal = 4.dp, vertical = 1.dp))
            }
            Text(
                item.durationText, color = NeoText, fontSize = 9.sp, fontFamily = NeoMono,
                modifier = Modifier.align(Alignment.BottomEnd).padding(7.dp)
                    .background(Color.Black.copy(0.55f))
                    .padding(horizontal = 5.dp, vertical = 2.dp)
            )
        }
        Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Text(
                item.name.substringBeforeLast('.'), color = NeoText, fontSize = 11.sp,
                fontWeight = FontWeight.Medium, maxLines = 2, lineHeight = 15.sp,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            NeoLabel(
                if (showSize) "${item.bucket} · ${item.sizeText}" else item.bucket,
                color = NeoDim, size = 8.sp
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NeoRowCard(
    item: MediaItem,
    index: Int,
    showSize: Boolean,
    store: SettingsStore,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().background(NeoInk2)
            .border(1.dp, NeoLine)
            .combinedClickable(onClick = { onOpen(item) }, onLongClick = { onLongPress(item) })
            .padding(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(64.dp, 44.dp).clip(RoundedCornerShape(1.dp))) {
            NeoThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(item.name, color = NeoText, fontSize = 11.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            NeoLabel(
                listOfNotNull(item.ext, item.durationText,
                    if (showSize) item.sizeText else null, item.bucket).joinToString(" / "),
                color = NeoDim, size = 8.sp
            )
        }
        Text("%02d".format(index + 1), color = NeoLine, fontSize = 11.sp, fontFamily = NeoMono)
    }
}

// ---------------- 长按菜单 ----------------
@Composable
private fun NeoActionSheet(
    item: MediaItem,
    onDismiss: () -> Unit,
    onPlay: (PlayOptions) -> Unit,
    onExport: () -> Unit
) {
    var info by remember { mutableStateOf(false) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = NeoPanel,
        shape = RoundedCornerShape(2.dp),
        title = {
            Column {
                NeoLabel("${item.ext} · ${item.durationText} · ${item.sizeText}")
                Spacer(Modifier.height(5.dp))
                Text(item.name, color = NeoText, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                if (info) {
                    NeoInfo(I18n.l("格式"), item.ext)
                    NeoInfo(I18n.l("分辨率"), "${item.width} × ${item.height}")
                    NeoInfo(I18n.l("时长"), item.durationText)
                    NeoInfo(I18n.l("大小"), item.sizeText)
                    NeoRow(str("查看完整属性 · MediaInfo", "Full metadata · MediaInfo"),
                        onClick = {
                            onDismiss()
                            com.duplayer.app.ui.MediaInfoLauncher.show(item)
                        })
                    NeoInfo(I18n.l("目录"), item.bucket)
                    NeoInfo(I18n.l("路径"), item.path.ifEmpty { item.uri })
                    NeoInfo(I18n.l("字幕"), item.subtitle.ifEmpty { "—" })
                } else {
                    NeoRow(str("立即播放", "Play"), onClick = { onPlay(PlayOptions()); onDismiss() })
                    NeoRow(str("从头播放", "Play from start"), onClick = {
                        onPlay(PlayOptions(startMs = 0L)); onDismiss()
                    })
                    NeoRow(T.exportMp3, onClick = { onExport(); onDismiss() })
                    NeoRow(str("详细属性", "Properties"), onClick = { info = true })
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                if (info) info = false else onDismiss()
            }) {
                Text(if (info) str("返回", "Back") else T.close, color = NeoAcid,
                    fontSize = 11.sp, fontFamily = NeoMono)
            }
        }
    )
}

@Composable
private fun NeoInfo(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(k, color = NeoDim, fontSize = 10.sp, modifier = Modifier.width(62.dp))
        Text(v, color = NeoText, fontSize = 10.sp, fontFamily = NeoMono,
            modifier = Modifier.weight(1f))
    }
}
