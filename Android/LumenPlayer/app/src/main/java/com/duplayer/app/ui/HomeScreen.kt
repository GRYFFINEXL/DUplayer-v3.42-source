package com.duplayer.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import com.duplayer.app.ui.glass.LocalClassicBackdrop
import com.duplayer.app.ui.glass.classicGlass
import com.duplayer.app.ui.liquidglass.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.duplayer.app.data.localizedLabel
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.*
import com.duplayer.app.ui.glass.GlassCapabilities
import com.duplayer.app.ui.glass.GlassMode
import com.duplayer.app.ui.glass.GlassRole
import com.duplayer.app.ui.glass.LocalGlassConfig
import com.duplayer.app.ui.glass.LocalGlassTier
import com.duplayer.app.ui.glass.liquidGlass
import com.duplayer.app.viewmodel.PlayerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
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
    val filteredEmpty by vm.isFilteredEmpty.collectAsState()
    val glassCfg = LocalGlassConfig.current
    val glassTier = LocalGlassTier.current
    val glassActive = glassCfg.mode == GlassMode.LIQUID && GlassCapabilities.canRefract(glassTier)
    val layout = LibraryLayout.from(settings.layoutMode)

    var actionItem by remember { mutableStateOf<MediaItem?>(null) }
    var exportItem by remember { mutableStateOf<MediaItem?>(null) }
    var exportResult by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var layoutMenu by remember { mutableStateOf(false) }

    val requestPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.refreshPermission() }

    val perms = remember {
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    val askPermission = { requestPerm.launch(perms) }

    // v3.43：不再每次返回首页强制覆盖用户所选分类，保留当前分类/目录/滚动位置
    LaunchedEffect(Unit) { vm.ensureMedia() }
    // 首启被通知权限弹窗顶掉后，回到前台会自动补一次请求；不再需要重启 App。
    MediaPermissionEffect(granted = granted, request = askPermission)

    // 滚动方向驱动顶栏自动收起与恢复（向下滑动收起搜索框与目录条，向上滑动立即展开）
    val headerCollapsedState = rememberScrollCollapsed(
        indexProvider = {
            when (layout) {
                LibraryLayout.GRID -> vm.scrollStates.grid.firstVisibleItemIndex
                LibraryLayout.LARGE -> vm.scrollStates.large.firstVisibleItemIndex
                LibraryLayout.LIST -> vm.scrollStates.list.firstVisibleItemIndex
                LibraryLayout.SHELF -> vm.scrollStates.shelf.firstVisibleItemIndex
            }
        },
        offsetProvider = {
            when (layout) {
                LibraryLayout.GRID -> vm.scrollStates.grid.firstVisibleItemScrollOffset
                LibraryLayout.LARGE -> vm.scrollStates.large.firstVisibleItemScrollOffset
                LibraryLayout.LIST -> vm.scrollStates.list.firstVisibleItemScrollOffset
                LibraryLayout.SHELF -> vm.scrollStates.shelf.firstVisibleItemScrollOffset
            }
        },
        resetKey = Triple(layout, tab, folder)
    )
    var headerCollapsed by headerCollapsedState
    val compactHeader = headerCollapsed && query.isBlank()

    fun captureHomeAnchor() {
        val (idx, off) = when (layout) {
            LibraryLayout.GRID -> vm.scrollStates.grid.firstVisibleItemIndex to vm.scrollStates.grid.firstVisibleItemScrollOffset
            LibraryLayout.LARGE -> vm.scrollStates.large.firstVisibleItemIndex to vm.scrollStates.large.firstVisibleItemScrollOffset
            LibraryLayout.LIST -> vm.scrollStates.list.firstVisibleItemIndex to vm.scrollStates.list.firstVisibleItemScrollOffset
            LibraryLayout.SHELF -> vm.scrollStates.shelf.firstVisibleItemIndex to vm.scrollStates.shelf.firstVisibleItemScrollOffset
        }
        val firstKey = if (layout == LibraryLayout.SHELF) "" else items.getOrNull(idx)?.let(::mediaStableKey).orEmpty()
        vm.saveScrollSnapshot(layout.ordinal, idx, off, firstKey)
    }

    // 每次滚动停止时自动记录精确位置（index + offset + mediaKey），避免进程回收或切页后丢失
    LaunchedEffect(layout, tab, folder, settings.sortMode, query) {
        snapshotFlow {
            when (layout) {
                LibraryLayout.GRID -> vm.scrollStates.grid.isScrollInProgress
                LibraryLayout.LARGE -> vm.scrollStates.large.isScrollInProgress
                LibraryLayout.LIST -> vm.scrollStates.list.isScrollInProgress
                LibraryLayout.SHELF -> vm.scrollStates.shelf.isScrollInProgress
            }
        }.distinctUntilChanged().filter { !it }.collect {
            captureHomeAnchor()
        }
    }

    LaunchedEffect(exportItem) {
        val target = exportItem ?: return@LaunchedEffect
        exporting = true
        exportResult = null
        val r = MediaExporter.export(ctx, target)
        exporting = false
        exportResult = if (r.ok)
            "${T.exportDone}: ${r.fileName} (${r.detail})"
        else "${T.exportFail}: ${r.detail}"
        exportItem = null
    }

    Box(Modifier.fillMaxSize()) {
        val wallpaper = rememberLayerBackdrop()
        val body = rememberLayerBackdrop()
        Box(
            Modifier.matchParentSize().then(
                if (glassActive) Modifier.layerBackdrop(wallpaper) else Modifier
            )
        ) {
            AuroraBackground(intensity = settings.glowIntensity)
            CustomSkinBackdrop(LocalSkinImage.current)
        }

        CompositionLocalProvider(LocalClassicBackdrop provides wallpaper.takeIf { glassActive }) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                val behind = rememberCombinedBackdrop(wallpaper, body)
                val bar = classicGlass(
                    RoundedCornerShape(bottomStart = 26.dp, bottomEnd = 26.dp),
                    behind.takeIf { glassActive }
                )
                Column(
                    (bar ?: Modifier.background(Color.Black.copy(0.76f)))
                        .statusBarsPadding()
                        .padding(
                            horizontal = 16.dp,
                            vertical = if (compactHeader) 8.dp else 12.dp
                        )
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // v3.10：左上角换成正式 LOGO（保持 40dp 原比例，不放大）
                        androidx.compose.foundation.Image(
                            painter = androidx.compose.ui.res.painterResource(
                                com.duplayer.app.R.drawable.ic_brand),
                            contentDescription = null,
                            modifier = Modifier.size(if (compactHeader) 34.dp else 40.dp)
                                .clip(RoundedCornerShape(if (compactHeader) 11.dp else 13.dp))
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("DuPlayer", fontSize = if (compactHeader) 17.sp else 19.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 2.sp, color = Color.White)
                            AnimatedVisibility(visible = !compactHeader) {
                                Text(T.subtitle, fontSize = 10.sp, color = Muted, letterSpacing = 1.sp)
                            }
                        }
                        if (compactHeader) {
                            IconButton(
                                onClick = { headerCollapsed = false },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(Icons.Default.Search, T.search, tint = Cyan, modifier = Modifier.size(20.dp))
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(20.dp), color = Color.White.copy(0.06f),
                            border = BorderStroke(1.dp, Color.White.copy(0.1f)),
                            modifier = Modifier.liquidGlass(
                                GlassRole.Capsule, RoundedCornerShape(20.dp))
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(Green))
                                Spacer(Modifier.width(6.dp))
                                Text("${all.size} ${T.itemsUnit}", fontSize = 10.sp, color = Muted)
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                        IconButton(onClick = { captureHomeAnchor(); onSettings() }) {
                            Icon(Icons.Default.Settings, T.settings, tint = Color.White)
                        }
                    }

                    AnimatedVisibility(
                        visible = !compactHeader,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Column {
                            Spacer(Modifier.height(12.dp))
                            val searchGlass = classicGlass(
                                RoundedCornerShape(14.dp),
                                behind.takeIf { glassActive }
                            )
                            OutlinedTextField(
                                value = query, onValueChange = vm::setQuery,
                                placeholder = { Text(T.search, fontSize = 13.sp, color = Muted) },
                                leadingIcon = { Icon(Icons.Default.Search, null, tint = Muted) },
                                trailingIcon = {
                                    if (query.isNotEmpty()) IconButton(onClick = { vm.setQuery("") }) {
                                        Icon(Icons.Default.Close, null, tint = Muted, modifier = Modifier.size(18.dp))
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().then(searchGlass ?: Modifier),
                                shape = RoundedCornerShape(14.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = Cyan,
                                    unfocusedBorderColor = Color.White.copy(if (searchGlass != null) 0.16f else 0.1f),
                                    focusedContainerColor = if (searchGlass != null) Color.Transparent else Color.Black.copy(0.28f),
                                    unfocusedContainerColor = if (searchGlass != null) Color.Transparent else Color.Black.copy(0.28f),
                                    focusedTextColor = Color.White, unfocusedTextColor = Color.White
                                )
                            )
                        }
                    }

                    Spacer(Modifier.height(if (compactHeader) 7.dp else 10.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        listOf("${T.all} ${all.size}", "${T.video} ${all.count { it.isVideo }}",
                            "${T.audio} ${all.count { !it.isVideo }}").forEachIndexed { index, label ->
                            val selected = tab == index
                            Surface(
                                shape = RoundedCornerShape(11.dp),
                                color = if (selected) Cyan.copy(0.18f) else Color.White.copy(0.05f),
                                border = BorderStroke(1.dp,
                                    if (selected) Cyan.copy(0.6f) else Color.White.copy(0.08f)),
                                modifier = Modifier.liquidGlass(
                                    GlassRole.Capsule, RoundedCornerShape(11.dp)),
                                onClick = { captureHomeAnchor(); vm.setTab(index) }
                            ) {
                                Text(label, Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                                    color = if (selected) Color.White else Muted)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Box {
                            IconButton(onClick = { layoutMenu = true }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Default.ViewQuilt, T.layout, tint = Cyan,
                                    modifier = Modifier.size(19.dp))
                            }
                            DropdownMenu(
                                expanded = layoutMenu,
                                onDismissRequest = { layoutMenu = false },
                                containerColor = if (glassActive) Color(0xCC141824) else Color(0xFF171722),
                                border = BorderStroke(1.dp, Color.White.copy(if (glassActive) 0.16f else 0.08f))
                            ) {
                                LibraryLayout.entries.forEach { m ->
                                    DropdownMenuItem(
                                        text = { Text(m.label, color = if (settings.layoutMode == m.ordinal) Cyan else Color.White) },
                                        leadingIcon = { Icon(Icons.Default.Dashboard, null, tint = Muted) },
                                        onClick = {
                                            captureHomeAnchor()
                                            vm.store.update { it.copy(layoutMode = m.ordinal) }
                                            layoutMenu = false
                                        }
                                    )
                                }
                            }
                        }
                        IconButton(onClick = { vm.scan() }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.Refresh, T.rescan, tint = Cyan,
                                modifier = Modifier.size(19.dp))
                        }
                    }

                    val buckets = remember(all) { vm.buckets() }
                    AnimatedVisibility(
                        visible = !compactHeader && buckets.isNotEmpty(),
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Column {
                            Spacer(Modifier.height(8.dp))
                            LazyRow(
                                state = vm.scrollStates.folderRow,
                                horizontalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                items(listOf(null to T.allFolders) +
                                    buckets.map { it.first to "${it.first} · ${it.second}" }) { (f, label) ->
                                    Surface(
                                        shape = RoundedCornerShape(20.dp),
                                        color = if (folder == f) Violet.copy(0.24f) else Color.White.copy(0.045f),
                                        border = BorderStroke(1.dp,
                                            if (folder == f) Violet.copy(0.55f) else Color.White.copy(0.07f)),
                                        modifier = Modifier.liquidGlass(
                                            GlassRole.Capsule, RoundedCornerShape(20.dp)),
                                        onClick = { captureHomeAnchor(); vm.setFolder(f) }
                                    ) {
                                        Text(label, Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                            fontSize = 10.sp, color = if (folder == f) Color.White else Muted)
                                    }
                                }
                            }
                        }
                    }

                    // 已有内容时的后台扫描：不遮挡列表，只在顶部给一条细进度
                    if (!loading && scanPhase != 0) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            LinearProgressIndicator(
                                progress = { scanProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.weight(1f).height(2.dp)
                                    .clip(RoundedCornerShape(1.dp)),
                                color = Cyan,
                                trackColor = Color.White.copy(0.08f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (scanPhase == 2) I18n.l("扫描中 ${(scanProgress * 100).toInt()}%")
                                else I18n.l("读取媒体库…"),
                                fontSize = 9.sp, color = Muted
                            )
                        }
                    }
                }
            }
        ) { pad ->
            val topPad = pad.calculateTopPadding()
            Box(
                Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())
                    .then(if (glassActive) Modifier.layerBackdrop(body) else Modifier)
            ) {
                when {
                    loading -> Box(Modifier.fillMaxSize().padding(top = topPad), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(horizontal = 48.dp)) {
                            CircularProgressIndicator(color = Cyan, strokeWidth = 3.dp,
                                modifier = Modifier.size(46.dp))
                            Spacer(Modifier.height(16.dp))
                            Text(
                                if (scanPhase == 2) I18n.l("正在扫描全部文件…") else T.scanning,
                                color = Muted, fontSize = 13.sp
                            )
                            Spacer(Modifier.height(14.dp))
                            LinearProgressIndicator(
                                progress = { scanProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(4.dp)
                                    .clip(RoundedCornerShape(2.dp)),
                                color = Cyan,
                                trackColor = Color.White.copy(0.12f)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "${(scanProgress.coerceIn(0f, 1f) * 100).toInt()}%",
                                color = Muted, fontSize = 11.sp
                            )
                        }
                    }
                    filteredEmpty -> Box(Modifier.fillMaxSize().padding(top = topPad), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(32.dp)) {
                            Icon(Icons.Default.FilterListOff, null, tint = Cyan.copy(0.75f),
                                modifier = Modifier.size(56.dp))
                            Spacer(Modifier.height(14.dp))
                            Text(str("当前筛选下没有匹配文件", "No matches for current filters"),
                                fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            Spacer(Modifier.height(8.dp))
                            Text(str("媒体库共有 ${all.size} 个文件，可一键清除搜索/分类/目录条件。",
                                "Your library has ${all.size} files. Clear filters to view all."),
                                fontSize = 12.sp, color = Muted)
                            Spacer(Modifier.height(18.dp))
                            Button(onClick = { vm.clearFilters(); headerCollapsed = false },
                                colors = ButtonDefaults.buttonColors(containerColor = Cyan)) {
                                Text(str("清除筛选", "Clear filters"), color = Color.Black)
                            }
                        }
                    }
                    items.isEmpty() -> Box(Modifier.fillMaxSize().padding(top = topPad), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(32.dp)) {
                            Icon(Icons.Default.Movie, null, tint = Violet.copy(0.6f),
                                modifier = Modifier.size(64.dp))
                            Spacer(Modifier.height(16.dp))
                            Text(if (granted) T.notFound else T.needPerm,
                                fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            Spacer(Modifier.height(8.dp))
                            Text(T.scanIntro, fontSize = 12.sp, color = Muted)
                            Spacer(Modifier.height(20.dp))
                            Button(onClick = { if (!granted) askPermission() else vm.scan() },
                                colors = ButtonDefaults.buttonColors(containerColor = Violet)) {
                                Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(8.dp))
                                Text(if (granted) T.rescan else T.grantPermission)
                            }
                            if (msg.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                Text(msg, fontSize = 10.sp, color = Muted)
                            }
                        }
                    }
                    else -> LibraryContent(
                        items = items,
                        layout = layout,
                        settings = settings,
                        store = vm.store,
                        scrollStates = vm.scrollStates,
                        onOpen = { m -> captureHomeAnchor(); onPlay(m, items, PlayOptions()) },
                        onLongPress = { m -> actionItem = m },
                        topPad = topPad
                    )
                }
            }
        }
        }

        // 导出提示
        if (exporting || exportResult != null) {
            val exportShape = RoundedCornerShape(14.dp)
            val exportGlass = classicGlass(exportShape)
            Box(Modifier.fillMaxSize().navigationBarsPadding().padding(24.dp), contentAlignment = Alignment.BottomCenter) {
                Box(
                    exportGlass ?: Modifier.clip(exportShape)
                        .background(Color(0xFF171722).copy(0.94f))
                        .border(1.dp, Cyan.copy(0.4f), exportShape)
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (exporting) CircularProgressIndicator(color = Cyan, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(exportResult ?: T.exporting, color = Color.White, fontSize = 12.sp,
                            modifier = Modifier.weight(1f))
                        if (!exporting) IconButton(onClick = { exportResult = null }) {
                            Icon(Icons.Default.Close, null, tint = Muted)
                        }
                    }
                }
            }
        }

        // 长按操作面板
        actionItem?.let { m ->
            MediaActionDialog(
                item = m,
                store = vm.store,
                onDismiss = { actionItem = null },
                onPlay = { opt -> captureHomeAnchor(); onPlay(m, items, opt); actionItem = null },
                onExport = { exportItem = m; actionItem = null }
            )
        }
    }
}

// ---------------- 四种排版 ----------------
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryContent(
    items: List<MediaItem>,
    layout: LibraryLayout,
    settings: PlayerSettings,
    store: SettingsStore,
    scrollStates: LibraryScrollStates,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit,
    topPad: androidx.compose.ui.unit.Dp = 0.dp
) {
    when (layout) {
        LibraryLayout.GRID -> {
            val columns = if (settings.gridColumns > 0)
                GridCells.Fixed(settings.gridColumns) else GridCells.Adaptive(140.dp)
            LazyVerticalGrid(
                state = scrollStates.grid,
                columns = columns,
                modifier = Modifier.navigationBarsPadding(),
                contentPadding = PaddingValues(16.dp, 8.dp + topPad, 16.dp, 96.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(items, key = { mediaStableKey(it) }) { item ->
                    MediaCard(item, settings.showFileSize, store, onOpen, onLongPress)
                }
            }
        }
        LibraryLayout.LARGE -> {
            LazyVerticalGrid(
                state = scrollStates.large,
                columns = GridCells.Fixed(2),
                modifier = Modifier.navigationBarsPadding(),
                contentPadding = PaddingValues(14.dp, 8.dp + topPad, 14.dp, 96.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(items, key = { mediaStableKey(it) }) { item ->
                    MediaCard(item, settings.showFileSize, store, onOpen, onLongPress,
                        big = true)
                }
            }
        }
        LibraryLayout.LIST -> {
            LazyColumn(
                state = scrollStates.list,
                modifier = Modifier.navigationBarsPadding(),
                contentPadding = PaddingValues(14.dp, 8.dp + topPad, 14.dp, 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(items, key = { mediaStableKey(it) }) { item ->
                    MediaListRow(item, settings.showFileSize, store, onOpen, onLongPress)
                }
            }
        }
        LibraryLayout.SHELF -> {
            val groups = remember(items) { items.groupBy { it.bucket }.toList() }
            LazyColumn(
                state = scrollStates.shelf,
                modifier = Modifier.navigationBarsPadding(),
                contentPadding = PaddingValues(0.dp, 8.dp + topPad, 0.dp, 96.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(groups, key = { it.first }) { (bucket, list) ->
                    Column {
                        Text("$bucket  ·  ${list.size}", fontSize = 13.sp,
                            fontWeight = FontWeight.Bold, color = Cyan,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                        LazyRow(
                            state = scrollStates.shelfRowFor(bucket),
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(list, key = { mediaStableKey(it) }) { item ->
                                Box(Modifier.width(190.dp)) {
                                    MediaCard(item, settings.showFileSize, store, onOpen, onLongPress)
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
fun MediaThumbnail(
    item: MediaItem,
    store: SettingsStore? = null,
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    var bmp by remember(item.id, store?.getCoverPath(item.id)) {
        mutableStateOf<android.graphics.Bitmap?>(null)
    }
    LaunchedEffect(item.id, store?.getCoverPath(item.id)) {
        bmp = withContext(Dispatchers.IO) {
            // 自定义封面优先
            store?.getCover(item.id) ?: if (item.isVideo)
                MediaRepository.getThumbnail(ctx, item)
            else MediaRepository.getAlbumArt(ctx, item)
        }
    }
    if (bmp != null) {
        Image(bitmap = bmp!!.asImageBitmap(), contentDescription = null,
            contentScale = ContentScale.Crop, modifier = modifier)
    } else {
        Box(modifier.background(Brush.linearGradient(listOf(Violet.copy(0.32f), Bg2))),
            contentAlignment = Alignment.Center) {
            Icon(if (item.isVideo) Icons.Default.Movie else Icons.Default.MusicNote,
                null, tint = Color.White.copy(0.45f), modifier = Modifier.size(32.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaCard(
    item: MediaItem,
    showSize: Boolean,
    store: SettingsStore,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit,
    big: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(0.04f),
        border = BorderStroke(1.dp, Color.White.copy(0.08f)),
        modifier = Modifier.fillMaxWidth().combinedClickable(
            onClick = { onOpen(item) },
            onLongClick = { onLongPress(item) }
        )
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(if (big) 4f / 3f else 16f / 10f)) {
                MediaThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(0.78f)))
                ))
                Surface(shape = RoundedCornerShape(6.dp), color = Color.Black.copy(0.62f),
                    modifier = Modifier.padding(8.dp).align(Alignment.TopStart)) {
                    Text(item.ext.take(6), Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
                if (item.subtitle.isNotEmpty()) {
                    Surface(shape = RoundedCornerShape(6.dp), color = Violet.copy(0.85f),
                        modifier = Modifier.padding(8.dp).align(Alignment.TopEnd)) {
                        Text("CC", Modifier.padding(horizontal = 5.dp, vertical = 3.dp),
                            fontSize = 8.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
                if (item.quality.isNotEmpty()) {
                    Surface(shape = RoundedCornerShape(5.dp), color = Cyan.copy(0.85f),
                        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)) {
                        Text(item.quality, Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                            fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                    }
                }
                Text(item.durationText, Modifier.align(Alignment.BottomEnd).padding(8.dp),
                    fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Medium)
            }
            Column(Modifier.padding(10.dp)) {
                Text(item.name, fontSize = if (big) 13.sp else 12.sp,
                    fontWeight = FontWeight.SemiBold, color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(if (showSize) "${item.bucket} · ${item.sizeText}" else item.bucket,
                    fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaListRow(
    item: MediaItem, showSize: Boolean, store: SettingsStore,
    onOpen: (MediaItem) -> Unit, onLongPress: (MediaItem) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp), color = Color.White.copy(0.04f),
        border = BorderStroke(1.dp, Color.White.copy(0.07f)),
        modifier = Modifier.fillMaxWidth().combinedClickable(
            onClick = { onOpen(item) }, onLongClick = { onLongPress(item) })
    ) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(64.dp, 46.dp).clip(RoundedCornerShape(8.dp))) {
                MediaThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(3.dp))
                Text(listOfNotNull(item.ext, item.durationText,
                    if (showSize) item.sizeText else null, item.bucket).joinToString(" · "),
                    fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Default.MoreVert, null, tint = Muted)
        }
    }
}

// ---------------- 长按菜单 ----------------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MediaActionDialog(
    item: MediaItem,
    store: SettingsStore,
    onDismiss: () -> Unit,
    onPlay: (PlayOptions) -> Unit,
    onExport: () -> Unit
) {
    val ctx = LocalContext.current
    var details by remember { mutableStateOf<MediaDetails?>(null) }
    var page by remember { mutableIntStateOf(0) }  // 0 播放设置 1 完整属性
    var speed by remember { mutableFloatStateOf(1f) }
    var aspect by remember { mutableStateOf(AspectMode.BEST_FIT) }
    var soft by remember { mutableStateOf(false) }

    LaunchedEffect(item.id) { details = MediaInfo.read(ctx, item) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF14141F),
        modifier = Modifier.fillMaxWidth(),
        title = {
            Column {
                Text(item.name, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = page == 0, onClick = { page = 0 },
                        label = { Text(T.playSettings, fontSize = 11.sp) })
                    FilterChip(selected = page == 1, onClick = { page = 1 },
                        label = { Text(T.properties, fontSize = 11.sp) })
                }
            }
        },
        text = {
            Box(Modifier.heightIn(min = 180.dp, max = 420.dp)) {
                if (page == 0) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()) {
                            Button(onClick = {
                                onPlay(PlayOptions(forceSoft = soft, speed = speed, aspect = aspect.name))
                            }, modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Cyan)) {
                                Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(T.play, fontSize = 11.sp, color = Color.Black)
                            }
                            OutlinedButton(onClick = {
                                onPlay(PlayOptions(startMs = 0L, forceSoft = soft,
                                    speed = speed, aspect = aspect.name))
                            }, modifier = Modifier.weight(1f)) {
                                Text(T.playFromStart, fontSize = 11.sp, color = Color.White)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(onClick = {
                                onPlay(PlayOptions(startMs = store.getPosition(item),
                                    forceSoft = soft, speed = speed, aspect = aspect.name))
                            }, modifier = Modifier.weight(1f)) {
                                Text(T.resumePlay, fontSize = 11.sp, color = Color.White)
                            }
                            OutlinedButton(onClick = onExport, modifier = Modifier.weight(1f)) {
                                Text(T.exportMp3, fontSize = 11.sp, color = Cyan)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(T.playSettings, fontSize = 11.sp, color = Cyan,
                            fontWeight = FontWeight.Bold)
                        ChoiceRow(T.speed,
                            listOf(0.5f to "0.5×", 0.75f to "0.75×", 1f to "1.0×",
                                1.25f to "1.25×", 1.5f to "1.5×", 2f to "2.0×"),
                            speed) { speed = it }
                        ChoiceRow(T.aspect,
                            AspectMode.entries.map { it.name to it.localizedLabel }, aspect.name) {
                            aspect = AspectMode.from(it)
                        }
                        SwitchRow(T.playSoft, null, soft) { soft = it }
                    }
                } else {
                    val d = details
                    if (d == null) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = Cyan, modifier = Modifier.size(26.dp))
                                Spacer(Modifier.height(8.dp))
                                Text(T.loadingMeta, fontSize = 11.sp, color = Muted)
                            }
                        }
                    } else {
                        Column {
                            Button(
                                onClick = {
                                    onDismiss()
                                    com.duplayer.app.ui.MediaInfoLauncher.show(item)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Cyan)
                            ) {
                                Icon(Icons.Default.Info, null, tint = Color.Black,
                                    modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(str("查看完整属性", "Full metadata"), fontSize = 12.sp, color = Color.Black)
                            }
                            Spacer(Modifier.height(6.dp))
                        LazyColumn(Modifier.height(340.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            item { DetailLine(T.fileName, item.name) }
                            item { DetailLine(T.format, "${d.format} (${d.container})") }
                            item { DetailLine(str("MIME / 编码", "MIME / Codec"), d.mime) }
                            item { DetailLine(T.resolution, d.resolution) }
                            item { DetailLine(T.codec, "${T.video} ${d.videoCodec} / ${T.audio} ${d.audioCodec}") }
                            item { DetailLine(T.bitrate, d.bitrate) }
                            item { DetailLine(T.frameRate, d.frameRate) }
                            item { DetailLine(T.duration, d.duration) }
                            item { DetailLine(T.size, d.size) }
                            item { DetailLine(T.sampleRate, d.audioSampleRate) }
                            item { DetailLine(T.channels, d.audioChannels) }
                            item { DetailLine(str("轨道数", "Tracks"), d.trackCount.toString()) }
                            item { DetailLine(str("旋转", "Rotation"), d.rotation) }
                            item { DetailLine(T.folder, d.folder) }
                            item { DetailLine(T.path, d.path) }
                            item { DetailLine(T.subtitles, d.subtitle) }
                        }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(T.close, color = Cyan) }
        }
    )
}

@Composable
private fun DetailLine(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(k, fontSize = 11.sp, color = Muted, modifier = Modifier.width(74.dp))
        Text(v, fontSize = 11.sp, color = Color.White, modifier = Modifier.weight(1f))
    }
}
