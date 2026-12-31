@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)
package com.duplayer.app.ui.ios

import com.duplayer.app.data.localizedLabel
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.*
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.R
import com.duplayer.app.data.*
import com.duplayer.app.ui.*
import com.duplayer.app.viewmodel.PlayerViewModel
// v3.41：真液态玻璃（新 liquidglass 包；不与 ui.glass.liquidGlass 混用）
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import com.kyant.backdrop.catalog.components.LiquidBottomTab
import com.duplayer.app.ui.liquidglass.GlassTab
import com.duplayer.app.ui.liquidglass.LiquidGlassIconButton
import com.duplayer.app.ui.liquidglass.LiquidGlassTabBar
import com.duplayer.app.ui.liquidglass.rememberGlassLuminance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * iOS UI · 首页（v3.22 全新「玻璃舞台」信息架构）。
 * 与经典 / NEO / 虚幻流体共用 PlayerViewModel，能力 1:1 对齐：
 * 权限、扫描进度、搜索、三种分类、目录筛选、四种排版、长按播放设置 / 完整属性 /
 * 导出 MP3、设置入口、重新扫描、导出提示。
 */
/**
 * v3.23：iOS 首页的界面状态放在组合之外的进程级持有者里。
 *
 * 首页在 when(screen) 分支里会被整体 dispose（去播放页 / 设置页 / 各种浮层），
 * Composable 内的 remember 状态随之销毁，回来时 LazyRow 从 index 0 重画 ——
 * 这就是「滑到底看了个视频再返回，又从第一个视频开始」的直接原因。
 * 这里每种排版各持一份滚动状态，互不干扰，切换排版再切回也能落在原位置。
 */
object IosHomeUiState {
    /** 横向货架（SHELF）的滚动位置 */
    val rowState = LazyListState()
    /** 目录玻璃卷轴的滚动位置 */
    val folderRowState = LazyListState()
    /** 紧凑列表（LIST）的滚动位置 */
    val listState = LazyListState()
    /** 网格 / 大卡（GRID / LARGE）的滚动位置 */
    val gridState = LazyGridState()
    /** Hero 轮播当前页 */
    var heroPage: Int = 0
    /** 默认分类只在本次进程首次进入首页时应用一次，不覆盖用户手动选的分类 */
    var tabInitialized: Boolean = false
    /** v3.24 沉浸式：收起 Hero / 目录卷轴，让媒体画廊占满整屏（默认开启） */
    var immersive: Boolean = true
}

@Suppress("UNUSED_PARAMETER")
@Composable
fun IosHomeScreen(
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
    val searchOpen by vm.searchOpen.collectAsState()
    val layout = LibraryLayout.from(settings.layoutMode)
    var immersive by remember { mutableStateOf(IosHomeUiState.immersive) }
    LaunchedEffect(immersive) { IosHomeUiState.immersive = immersive }

    var actionItem by remember { mutableStateOf<MediaItem?>(null) }
    var exportItem by remember { mutableStateOf<MediaItem?>(null) }
    var exportResult by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var layoutMenu by remember { mutableStateOf(false) }

    // v3.43：基于实际滚动方向的平滑收起/展开（向下收起、向上任意位置立刻恢复；不再硬编码 index == 0）
    val collapsedState = rememberScrollCollapsed(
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
    var navCollapsed by collapsedState
    val dockExpanded = !navCollapsed || searchOpen
    val topCapsuleCompact = navCollapsed && !searchOpen && query.isBlank()

    fun captureHomeAnchor() {
        val (idx, off) = when (layout) {
            LibraryLayout.GRID -> vm.scrollStates.grid.firstVisibleItemIndex to vm.scrollStates.grid.firstVisibleItemScrollOffset
            LibraryLayout.LARGE -> vm.scrollStates.large.firstVisibleItemIndex to vm.scrollStates.large.firstVisibleItemScrollOffset
            LibraryLayout.LIST -> vm.scrollStates.list.firstVisibleItemIndex to vm.scrollStates.list.firstVisibleItemScrollOffset
            LibraryLayout.SHELF -> vm.scrollStates.shelf.firstVisibleItemIndex to vm.scrollStates.shelf.firstVisibleItemScrollOffset
        }
        val firstKey = items.getOrNull(idx)?.let(::mediaStableKey).orEmpty()
        vm.saveScrollSnapshot(layout.ordinal, idx, off, firstKey)
    }

    LaunchedEffect(layout, tab, folder, settings.sortMode, query) {
        snapshotFlow {
            when (layout) {
                LibraryLayout.GRID -> vm.scrollStates.grid.isScrollInProgress
                LibraryLayout.LARGE -> vm.scrollStates.large.isScrollInProgress
                LibraryLayout.LIST -> vm.scrollStates.list.isScrollInProgress
                LibraryLayout.SHELF -> vm.scrollStates.shelf.isScrollInProgress
            }
        }.collect { scrolling ->
            if (!scrolling) captureHomeAnchor()
        }
    }

    val requestPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.refreshPermission(); vm.ensureMedia() }
    val perms = remember {
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    val askPermission = { requestPerm.launch(perms) }

    // v3.43：分类/目录已由 PlayerViewModel 从持久化快照恢复，往返其它页面不再覆盖用户选择
    LaunchedEffect(Unit) {
        IosHomeUiState.tabInitialized = true
        vm.ensureMedia()
    }
    LaunchedEffect(tab, folder, query, granted) { vm.ensureMedia() }
    MediaPermissionEffect(granted = granted, request = askPermission)

    LaunchedEffect(exportItem) {
        val target = exportItem ?: return@LaunchedEffect
        exporting = true
        exportResult = null
        val r = MediaExporter.export(ctx, target)
        exporting = false
        exportResult = if (r.ok) "${T.exportDone}: ${r.fileName} (${r.detail})"
        else "${T.exportFail}: ${r.detail}"
        exportItem = null
    }

    val hero = remember(items) { items.take(6) }
    // Hero 页签跨页面保留：返回首页不会跳回第一张
    val pagerState = rememberPagerState(
        initialPage = IosHomeUiState.heroPage.coerceIn(0, (hero.size - 1).coerceAtLeast(0))
    ) { hero.size.coerceAtLeast(1) }
    LaunchedEffect(pagerState.currentPage) { IosHomeUiState.heroPage = pagerState.currentPage }

    val topOverlayPadding by animateDpAsState(
        targetValue = when {
            searchOpen -> 132.dp
            topCapsuleCompact -> 62.dp
            else -> 76.dp
        },
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
        label = "iosTopInset"
    )

    IosBackground {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                // 为浮动顶栏预留基础空间；开启玻璃且沉浸浏览时内容可平滑滑过顶栏下方形成真实折射
                Spacer(Modifier.height(topOverlayPadding))

                if (!loading && scanPhase != 0) {
                    LinearProgressIndicator(
                        progress = { scanProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 4.dp)
                            .height(2.dp).clip(RoundedCornerShape(2.dp)),
                        color = IosBlue, trackColor = IosTertiaryFill
                    )
                }

                when {
                    loading || (all.isEmpty() && scanPhase != 0) -> Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = IosBlue, strokeWidth = 3.dp,
                                modifier = Modifier.size(40.dp))
                            Spacer(Modifier.height(14.dp))
                            Text(if (scanPhase == 2) str("正在扫描全部文件…", "Scanning all files…") else T.scanning,
                                color = IosSecondaryLabel, fontSize = 12.sp)
                            Spacer(Modifier.height(10.dp))
                            Text("${(scanProgress.coerceIn(0f, 1f) * 100).toInt()}%",
                                color = IosBlue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    filteredEmpty || (items.isEmpty() && all.isNotEmpty()) -> Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(32.dp)) {
                            Box(Modifier.size(76.dp).iosGlass(IosGlassRole.Disc, tint = IosBlue,
                                alphaScale = 1.2f), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.FilterListOff, null, tint = IosBlue.copy(0.9f),
                                    modifier = Modifier.size(34.dp))
                            }
                            Spacer(Modifier.height(18.dp))
                            Text(str("当前筛选下没有匹配文件", "No matches for current filters"),
                                fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = IosLabel,
                                textAlign = TextAlign.Center)
                            Spacer(Modifier.height(8.dp))
                            Text(str("媒体库共有文件，可一键清除分类 / 目录 / 搜索条件。",
                                "Your library has files. Clear category, folder and search filters."),
                                fontSize = 11.sp, color = IosSecondaryLabel,
                                textAlign = TextAlign.Center, lineHeight = 17.sp)
                            Spacer(Modifier.height(18.dp))
                            IosPrimaryButton(
                                text = str("清除筛选，显示全部", "Clear filters"),
                                onClick = { vm.clearFilters(); navCollapsed = false }
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(str("或点胶囊上的重新扫描", "or tap Rescan above"),
                                fontSize = 10.sp, color = IosSecondaryLabel)
                        }
                    }
                    items.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(32.dp)) {
                            Box(Modifier.size(76.dp).iosGlass(IosGlassRole.Disc, tint = IosBlue,
                                alphaScale = 1.2f), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Movie, null, tint = IosBlue.copy(0.9f),
                                    modifier = Modifier.size(34.dp))
                            }
                            Spacer(Modifier.height(18.dp))
                            Text(if (granted) T.notFound else T.needPerm, fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold, color = IosLabel)
                            Spacer(Modifier.height(8.dp))
                            Text(T.scanIntro, fontSize = 11.sp, color = IosSecondaryLabel,
                                textAlign = TextAlign.Center, lineHeight = 17.sp)
                            Spacer(Modifier.height(18.dp))
                            IosPrimaryButton(
                                text = if (granted) T.rescan else T.grantPermission,
                                onClick = { if (!granted) askPermission() else vm.ensureMedia() }
                            )
                            if (msg.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                Text(msg, fontSize = 10.sp, color = IosSecondaryLabel)
                            }
                        }
                    }
                    else -> {
                        AnimatedVisibility(
                            visible = !immersive,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            Column {
                                HorizontalPager(
                                    state = pagerState,
                                    modifier = Modifier.fillMaxWidth().height(206.dp),
                                    contentPadding = PaddingValues(horizontal = 22.dp),
                                    pageSpacing = 12.dp
                                ) { page ->
                                    val m = hero.getOrNull(page)
                                    if (m != null) StageHeroCard(
                                        item = m, store = vm.store,
                                        modifier = Modifier.fillMaxSize(),
                                        onOpen = { captureHomeAnchor(); onPlay(m, items, PlayOptions()) },
                                        onLongPress = { actionItem = m }
                                    )
                                }

                                if (hero.isNotEmpty()) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = 10.dp),
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        repeat(hero.size.coerceAtMost(6)) { i ->
                                            Box(Modifier.size(5.dp).padding(horizontal = 1.dp)
                                                .clip(RoundedCornerShape(50))
                                                .background(if (pagerState.currentPage == i) IosBlue
                                                else IosSeparator.copy(0.5f)))
                                        }
                                    }
                                }
                            }
                        }

                        // ⑤ 分类岛：向下滚动时可随顶栏平滑收起，向上滚动立即展开
                        AnimatedVisibility(
                            visible = !topCapsuleCompact || !immersive,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            if (immersive) {
                                StageCompactTabs(tab, all) { captureHomeAnchor(); vm.setTab(it) }
                            } else {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    StageRing(
                                        icon = Icons.Default.AutoAwesome,
                                        label = T.all,
                                        count = all.size,
                                        selected = tab == 0,
                                        color = IosBlue,
                                        onClick = { captureHomeAnchor(); vm.setTab(0) },
                                        modifier = Modifier.weight(1f)
                                    )
                                    StageRing(
                                        icon = Icons.Default.Videocam,
                                        label = T.video,
                                        count = all.count { it.isVideo },
                                        selected = tab == 1,
                                        color = IosIndigo,
                                        onClick = { captureHomeAnchor(); vm.setTab(1) },
                                        modifier = Modifier.weight(1f)
                                    )
                                    StageRing(
                                        icon = Icons.Default.Audiotrack,
                                        label = T.audio,
                                        count = all.count { !it.isVideo },
                                        selected = tab == 2,
                                        color = IosPink,
                                        onClick = { captureHomeAnchor(); vm.setTab(2) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }

                        // ⑥ 目录玻璃卷轴（沉浸时收起）
                        AnimatedVisibility(
                            visible = !immersive,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            val buckets = remember(all) { vm.buckets() }
                            if (buckets.isNotEmpty()) {
                                LazyRow(
                                    state = vm.scrollStates.folderRow,
                                    contentPadding = PaddingValues(horizontal = 18.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(listOf(null to T.allFolders) +
                                        buckets.map { it.first to "${it.first} · ${it.second}" }) { (f, label) ->
                                        IosChip(label = label, selected = folder == f,
                                            onClick = { captureHomeAnchor(); vm.setFolder(f) })
                                    }
                                }
                            }
                        }

                        // ⑦ 画廊标题（沉浸时极简，收起时隐藏让内容占满）
                        AnimatedVisibility(
                            visible = !topCapsuleCompact,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(
                                    start = 22.dp, end = 22.dp,
                                    top = if (immersive) 4.dp else 12.dp, bottom = 6.dp
                                ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(str("精选画廊", "Gallery"), fontSize = if (immersive) 13.sp else 15.sp,
                                    fontWeight = FontWeight.Bold, color = IosLabel)
                                Spacer(Modifier.width(8.dp))
                                Text("${items.size}", fontSize = 10.sp, color = IosBlue)
                                Spacer(Modifier.weight(1f))
                                Text(layout.label,
                                    fontSize = 9.sp, color = IosSecondaryLabel)
                            }
                        }
                        IosMediaGallery(
                            items = items,
                            layout = layout,
                            settings = settings,
                            store = vm.store,
                            scrollStates = vm.scrollStates,
                            modifier = Modifier.weight(1f),
                            onOpen = { m -> captureHomeAnchor(); onPlay(m, items, PlayOptions()) },
                            onLongPress = { m -> actionItem = m }
                        )
                    }
                }
            }

            // ① 浮动玻璃顶栏迁移到 IosGlassOverlay 兄弟层：真正采样并折射下方滚动的媒体内容
            IosGlassOverlay("home-top") {
                val overlayBd = LocalIosOverlayBackdrop.current
                val capsuleHeight by animateDpAsState(
                    targetValue = if (topCapsuleCompact) 48.dp else 56.dp,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                    label = "iosTopCapsuleH"
                )
                val capsuleVPad by animateDpAsState(
                    targetValue = if (topCapsuleCompact) 6.dp else 10.dp,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = 420f),
                    label = "iosTopCapsulePad"
                )
                Column(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .statusBarsPadding()
                ) {
                    IosGlassBox(
                        role = IosGlassRole.Capsule,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = capsuleVPad)
                            .height(capsuleHeight),
                        alphaScale = 0.95f
                    ) {
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                Modifier.size(if (topCapsuleCompact) 32.dp else 38.dp)
                                    .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.2f)
                                    .clickable { navCollapsed = false },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.PlayArrow, null, tint = Color.White,
                                    modifier = Modifier.size(if (topCapsuleCompact) 17.dp else 20.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(str("影廊", "Atrium"), fontSize = if (topCapsuleCompact) 13.sp else 14.sp,
                                    fontWeight = FontWeight.Bold, color = IosLabel,
                                    letterSpacing = 0.4.sp, maxLines = 1)
                                if (!topCapsuleCompact) {
                                    Text("${all.size} ${T.itemsUnit}", fontSize = 9.sp,
                                        color = IosSecondaryLabel, maxLines = 1)
                                }
                            }
                            StageRoundButton(Icons.Default.Search, T.search, overlayBd) {
                                vm.setSearchOpen(!searchOpen)
                                if (!searchOpen) navCollapsed = false
                            }
                            StageRoundButton(
                                if (immersive) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                str("沉浸浏览", "Immersive"),
                                overlayBd
                            ) { immersive = !immersive }
                            Box {
                                StageRoundButton(Icons.Default.ViewQuilt, T.layout, overlayBd) { layoutMenu = true }
                                DropdownMenu(
                                    expanded = layoutMenu,
                                    onDismissRequest = { layoutMenu = false },
                                    modifier = Modifier.iosGlass(IosGlassRole.Card)
                                ) {
                                    LibraryLayout.entries.forEach { m ->
                                        DropdownMenuItem(
                                            text = { Text(m.label, color = if (settings.layoutMode == m.ordinal) IosBlue else IosLabel) },
                                            onClick = {
                                                captureHomeAnchor()
                                                vm.store.update { it.copy(layoutMode = m.ordinal) }
                                                layoutMenu = false
                                            }
                                        )
                                    }
                                }
                            }
                            StageRoundButton(Icons.Default.Refresh, T.rescan, overlayBd) { vm.scan() }
                            StageRoundButton(Icons.Default.Settings, T.settings, overlayBd) {
                                captureHomeAnchor()
                                onSettings()
                            }
                        }
                    }

                    // ② 展开式搜索玻璃条（也在浮层中，打开时折射下方列表）
                    AnimatedVisibility(
                        visible = searchOpen,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        IosGlassBox(
                            role = IosGlassRole.Control,
                            shape = RoundedCornerShape(20.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp)
                                .height(50.dp),
                            alphaScale = 0.95f
                        ) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = vm::setQuery,
                                placeholder = { Text(T.search, fontSize = 12.sp, color = IosSecondaryLabel) },
                                leadingIcon = { Icon(Icons.Default.Search, null, tint = IosBlue, modifier = Modifier.size(17.dp)) },
                                trailingIcon = {
                                    if (query.isNotEmpty()) IconButton(onClick = { vm.setQuery("") }) {
                                        Icon(Icons.Default.Close, null, tint = IosSecondaryLabel, modifier = Modifier.size(16.dp))
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(20.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = Color.Transparent,
                                    unfocusedBorderColor = Color.Transparent,
                                    focusedContainerColor = Color.Transparent,
                                    unfocusedContainerColor = Color.Transparent,
                                    focusedTextColor = IosLabel,
                                    unfocusedTextColor = IosLabel
                                ),
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }

            // ⑦ 悬浮玻璃 Dock：LiquidGlassTabBar（全部/视频/音频/目录）+ 右侧独立圆形设置按钮
            //    玻璃浮层注册到内容层之外的兄弟节点，采样「背景+内容」backdrop，绝不递归。
            IosGlassOverlay("home-dock") {
                val overlayBd = LocalIosOverlayBackdrop.current
                val layer = rememberGraphicsLayer()
                val luminance = rememberGlassLuminance(layer)
                val screenWidth = LocalConfiguration.current.screenWidthDp.dp
                val expandedWidth = (screenWidth - 96.dp).coerceAtLeast(210.dp)
                val barWidth by animateDpAsState(
                    targetValue = if (dockExpanded) expandedWidth else 56.dp,
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 380f),
                    label = "iosDockFold"
                )
                val selectedIdx = when {
                    folder != null -> 3
                    else -> tab.coerceIn(0, 2)
                }
                val tabs = remember(settings.language) {
                    listOf(
                        GlassTab(T.all) { Icon(Icons.Default.AutoAwesome, null, tint = IosLabel, modifier = Modifier.size(20.dp)) },
                        GlassTab(T.video) { Icon(Icons.Default.Videocam, null, tint = IosLabel, modifier = Modifier.size(20.dp)) },
                        GlassTab(T.audio) { Icon(Icons.Default.Audiotrack, null, tint = IosLabel, modifier = Modifier.size(20.dp)) },
                        GlassTab(str("目录", "Folders")) { Icon(Icons.Default.Folder, null, tint = IosLabel, modifier = Modifier.size(20.dp)) }
                    )
                }
                val activeCollapsedIcon = when (selectedIdx) {
                    1 -> Icons.Default.Videocam
                    2 -> Icons.Default.Audiotrack
                    3 -> Icons.Default.Folder
                    else -> Icons.Default.AutoAwesome
                }
                Row(
                    Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                        .padding(bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (overlayBd != null) {
                        LiquidGlassTabBar(
                            tabs = tabs,
                            selectedTab = selectedIdx,
                            backdrop = overlayBd,
                            layer = layer,
                            luminance = luminance,
                            availableWidth = expandedWidth,
                            displayWidth = barWidth,
                            onTabSelected = { i ->
                                captureHomeAnchor()
                                navCollapsed = false
                                when (i) {
                                    0, 1, 2 -> { vm.setTab(i); vm.setFolder(null) }
                                    3 -> vm.setFolder(if (folder == null) vm.buckets().firstOrNull()?.first else null)
                                }
                            },
                            collapsedContent = {
                                Box(
                                    Modifier.fillMaxSize().clickable { navCollapsed = false },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(activeCollapsedIcon, str("展开导航栏", "Expand navigation"),
                                        tint = IosLabel, modifier = Modifier.size(20.dp))
                                }
                            }
                        )
                    } else {
                        // 降级：同样支持滚动自动收起成紧凑圆形按钮，点击即展开
                        if (dockExpanded) {
                            IosGlassBox(
                                role = IosGlassRole.Capsule,
                                modifier = Modifier.height(62.dp).padding(horizontal = 14.dp),
                                alphaScale = 1.05f
                            ) {
                                Row(
                                    Modifier.fillMaxHeight().padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    StageDockItem(Icons.Default.AutoAwesome, T.all, tab == 0 && folder == null, IosBlue) {
                                        captureHomeAnchor(); vm.setTab(0); vm.setFolder(null)
                                    }
                                    StageDockItem(Icons.Default.Videocam, T.video, tab == 1 && folder == null, IosIndigo) {
                                        captureHomeAnchor(); vm.setTab(1); vm.setFolder(null)
                                    }
                                    StageDockItem(Icons.Default.Audiotrack, T.audio, tab == 2 && folder == null, IosPink) {
                                        captureHomeAnchor(); vm.setTab(2); vm.setFolder(null)
                                    }
                                    StageDockItem(Icons.Default.Folder, str("目录", "Folders"), folder != null, IosTeal) {
                                        captureHomeAnchor()
                                        vm.setFolder(if (folder == null) vm.buckets().firstOrNull()?.first else null)
                                    }
                                }
                            }
                        } else {
                            Box(
                                Modifier
                                    .size(56.dp)
                                    .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.2f)
                                    .clickable { navCollapsed = false },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(activeCollapsedIcon, str("展开导航栏", "Expand navigation"),
                                    tint = IosLabel, modifier = Modifier.size(22.dp))
                            }
                        }
                    }
                    // 「设置」右侧独立圆形玻璃按钮
                    val bd = overlayBd ?: iosControlBackdrop()
                    if (bd != null) {
                        LiquidGlassIconButton(
                            backdrop = bd,
                            imageVector = Icons.Default.Settings,
                            tint = IosOrange,
                            onClick = { captureHomeAnchor(); onSettings() }
                        )
                    } else {
                        StageRoundButton(Icons.Default.Settings, T.settings) {
                            captureHomeAnchor(); onSettings()
                        }
                    }
                }
            }
        }

        if (exporting || exportResult != null) {
            Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = 74.dp, start = 20.dp, end = 20.dp),
                contentAlignment = Alignment.TopCenter) {
                IosGlassBox(role = IosGlassRole.Card, tint = IosBlue, alphaScale = 1.1f) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (exporting) CircularProgressIndicator(color = IosBlue,
                            modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(exportResult ?: T.exporting, color = IosLabel, fontSize = 12.sp,
                            modifier = Modifier.weight(1f))
                        if (!exporting) IconButton(onClick = { exportResult = null }) {
                            Icon(Icons.Default.Close, null, tint = IosSecondaryLabel)
                        }
                    }
                }
            }
        }

        actionItem?.let { m ->
            IosMediaActionSheet(
                item = m,
                store = vm.store,
                onDismiss = { actionItem = null },
                onPlay = { opt -> captureHomeAnchor(); onPlay(m, items, opt); actionItem = null },
                onExport = { exportItem = m; actionItem = null }
            )
        }
    }
}

/**
 * 顶部玻璃胶囊里的圆形按钮：在顶栏浮层中优先采样外层 overlay backdrop，
 * 普通页面内则采样仅录极光底的 control backdrop，避免递归采样。
 */
@Composable
private fun StageRoundButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    backdrop: com.duplayer.app.ui.liquidglass.PlatformBackdrop? = iosControlBackdrop(),
    onClick: () -> Unit
) {
    if (backdrop != null) {
        LiquidGlassIconButton(
            backdrop = backdrop,
            imageVector = icon,
            tint = IosBlue,
            modifier = Modifier.size(40.dp),
            onClick = onClick
        )
    } else {
        Box(
            Modifier.size(36.dp)
                .iosGlass(IosGlassRole.Disc, alphaScale = 0.85f)
                .clickable { onClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, desc, tint = IosBlue, modifier = Modifier.size(18.dp))
        }
    }
}

/** Hero 舞台卡：玻璃包裹的大幅封面 + 下沉渐变信息层 + 玻璃播放圆钮 */
@Composable
private fun StageHeroCard(
    item: MediaItem,
    store: SettingsStore,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
    onLongPress: () -> Unit
) {
    IosGlassBox(
        role = IosGlassRole.Sheet,
        shape = RoundedCornerShape(30.dp),
        modifier = modifier.combinedClickable(onClick = onOpen, onLongClick = onLongPress),
        alphaScale = 0.7f
    ) {
        MediaThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(
                Color.Transparent, Color(0xFF05070E).copy(0.25f), Color(0xFF05070E).copy(0.88f))
            )
        ))
        Row(
            Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(item.name, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(5.dp))
                Text(listOfNotNull(item.ext.uppercase(), item.durationText,
                    item.quality.takeIf { it.isNotEmpty() }, item.bucket).joinToString("  ·  "),
                    fontSize = 10.sp, color = Color.White.copy(0.78f), maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            Box(Modifier.size(48.dp)
                .iosGlass(IosGlassRole.Disc, tint = IosBlue, alphaScale = 1.5f)
                .clickable { onOpen() }, contentAlignment = Alignment.Center) {
                Icon(Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(26.dp))
            }
        }
        Surface(shape = RoundedCornerShape(8.dp), color = Color.Black.copy(0.55f),
            modifier = Modifier.padding(14.dp).align(Alignment.TopStart)) {
            Text(str("正在呈现", "FEATURED"), Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                fontSize = 8.sp, fontWeight = FontWeight.Bold, color = IosTeal,
                letterSpacing = 1.sp)
        }
    }
}

/** v3.24：沉浸式下的紧凑分类分段行（42dp），保证「全部 / 视频 / 音频」始终一按即达 */
@Composable
private fun StageCompactTabs(
    tab: Int,
    all: List<MediaItem>,
    onTab: (Int) -> Unit
) {
    val labels = listOf(
        "${T.all}  ${all.size}",
        "${T.video}  ${all.count { it.isVideo }}",
        "${T.audio}  ${all.count { !it.isVideo }}"
    )
    // v3.41：LiquidBottomTabs 样式的滑动分段控件；降级时保留原轻量玻璃轨道
    val bd = iosControlBackdrop()
    if (bd != null) {
        com.kyant.backdrop.catalog.components.LiquidBottomTabs(
            selectedTabIndex = { tab.coerceIn(0, 2) },
            onTabSelected = onTab,
            backdrop = bd,
            tabsCount = 3,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)
                .height(44.dp)
        ) {
            labels.forEachIndexed { i, label ->
                LiquidBottomTab(onClick = { onTab(i) }) {
                    Text(label, fontSize = 11.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (tab == i) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (tab == i) IosBlue else IosSecondaryLabel)
                }
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)
            .height(42.dp)
            .iosGlassLite(IosGlassRole.Control, RoundedCornerShape(21.dp)),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        labels.forEachIndexed { t, label ->
            Box(
                Modifier.weight(1f).fillMaxHeight().padding(3.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (tab == t) IosBlue.copy(0.24f) else Color.Transparent)
                    .clickable { onTab(t) },
                contentAlignment = Alignment.Center
            ) {
                Text(label, fontSize = 11.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = if (tab == t) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (tab == t) IosBlue else IosSecondaryLabel)
            }
        }
    }
}

/** 悬浮圆形分类岛：中心数字 + 环形玻璃 + 下方小标签 */
@Composable
private fun StageRing(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    count: Int,
    selected: Boolean,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(if (selected) 62.dp else 56.dp)
                .iosGlass(IosGlassRole.Disc, tint = color,
                    alphaScale = if (selected) 1.45f else 0.85f)
                .clickable { onClick() },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(icon, null, tint = if (selected) Color.White else color,
                    modifier = Modifier.size(16.dp))
                Spacer(Modifier.height(2.dp))
                Text("$count", fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    color = if (selected) Color.White else IosLabel)
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(label, fontSize = 10.sp,
            color = if (selected) color else IosSecondaryLabel,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** 悬浮 Dock 的单个圆形项 */
@Composable
private fun StageDockItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    color: Color,
    onClick: () -> Unit
) {
    Box(
        Modifier.size(46.dp)
            .then(if (active) Modifier.iosGlass(IosGlassRole.Disc, tint = color, alphaScale = 1.4f)
            else Modifier)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, label, tint = if (active) Color.White else color.copy(0.82f),
            modifier = Modifier.size(21.dp))
    }
}

/**
 * v3.43：iOS 首页四种排版统一绑定 [PlayerViewModel.scrollStates]，与经典首页共享跨页/跨进程恢复能力。
 */
@Composable
private fun IosMediaGallery(
    items: List<MediaItem>,
    layout: LibraryLayout,
    settings: PlayerSettings,
    store: SettingsStore,
    scrollStates: LibraryScrollStates,
    modifier: Modifier = Modifier,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit
) {
    val keyOf: (MediaItem) -> String = { mediaStableKey(it) }
    when (layout) {
        LibraryLayout.GRID -> {
            val columns = if (settings.gridColumns > 0) GridCells.Fixed(settings.gridColumns)
            else GridCells.Adaptive(118.dp)
            LazyVerticalGrid(
                state = scrollStates.grid,
                columns = columns,
                modifier = modifier.fillMaxWidth().navigationBarsPadding(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 148.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(items, key = keyOf, contentType = { "stage_poster" }) { item ->
                    StagePosterCard(
                        item = item, showSize = settings.showFileSize, store = store,
                        wide = false,
                        onOpen = onOpen, onLongPress = onLongPress
                    )
                }
            }
        }
        LibraryLayout.LARGE -> {
            LazyVerticalGrid(
                state = scrollStates.large,
                columns = GridCells.Fixed(2),
                modifier = modifier.fillMaxWidth().navigationBarsPadding(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 148.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(items, key = keyOf, contentType = { "stage_poster" }) { item ->
                    StagePosterCard(
                        item = item, showSize = settings.showFileSize, store = store,
                        wide = true,
                        onOpen = onOpen, onLongPress = onLongPress
                    )
                }
            }
        }
        LibraryLayout.LIST -> {
            LazyColumn(
                state = scrollStates.list,
                modifier = modifier.fillMaxWidth().navigationBarsPadding(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 148.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                items(items, key = keyOf, contentType = { "stage_row" }) { item ->
                    StageListRow(
                        item = item, showSize = settings.showFileSize, store = store,
                        onOpen = onOpen, onLongPress = onLongPress
                    )
                }
            }
        }
        LibraryLayout.SHELF -> {
            LazyRow(
                state = scrollStates.shelf,
                modifier = modifier.fillMaxWidth().navigationBarsPadding(),
                contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 148.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                items(items, key = keyOf, contentType = { "stage_shelf" }) { item ->
                    Box(Modifier.width(166.dp)) {
                        StagePosterCard(
                            item = item, showSize = settings.showFileSize, store = store,
                            onOpen = onOpen, onLongPress = onLongPress
                        )
                    }
                }
            }
        }
    }
}

/** 竖版海报卡（GRID / LARGE / SHELF 共用），轻量玻璃材质保证滚动丝滑 */
@Composable
private fun StagePosterCard(
    item: MediaItem,
    showSize: Boolean,
    store: SettingsStore,
    wide: Boolean = false,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit
) {
    Box(
        Modifier.fillMaxWidth()
            .iosGlassLite(IosGlassRole.Card, RoundedCornerShape(22.dp))
            .combinedClickable(onClick = { onOpen(item) }, onLongClick = { onLongPress(item) })
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 10f else 4f / 5f)) {
                MediaThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color(0xFF05070E).copy(0.78f)))
                ))
                Surface(shape = RoundedCornerShape(7.dp), color = Color.Black.copy(0.55f),
                    modifier = Modifier.padding(9.dp).align(Alignment.TopStart)) {
                    Text(item.ext.take(5).uppercase(),
                        Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        fontSize = 8.sp, fontWeight = FontWeight.Bold, color = IosTeal)
                }
                Text(item.durationText, Modifier.align(Alignment.BottomEnd).padding(9.dp),
                    fontSize = 9.sp, color = Color.White, fontWeight = FontWeight.Medium)
                if (item.quality.isNotEmpty()) {
                    Surface(shape = RoundedCornerShape(6.dp), color = IosBlue.copy(0.88f),
                        modifier = Modifier.align(Alignment.BottomStart).padding(9.dp)) {
                        Text(item.quality, Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                            fontSize = 8.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
            }
            Column(Modifier.padding(11.dp)) {
                Text(item.name, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
                    color = IosLabel, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    lineHeight = 15.sp)
                Spacer(Modifier.height(4.dp))
                Text(if (showSize) "${item.bucket} · ${item.sizeText}" else item.bucket,
                    fontSize = 9.sp, color = IosSecondaryLabel, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** 紧凑纵列表行（LIST 排版），单屏可见条目最多 */
@Composable
private fun StageListRow(
    item: MediaItem,
    showSize: Boolean,
    store: SettingsStore,
    onOpen: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit
) {
    Box(
        Modifier.fillMaxWidth()
            .iosGlassLite(IosGlassRole.Control, RoundedCornerShape(18.dp))
            .combinedClickable(onClick = { onOpen(item) }, onLongClick = { onLongPress(item) })
    ) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(66.dp, 48.dp).clip(RoundedCornerShape(12.dp))) {
                MediaThumbnail(item = item, store = store, modifier = Modifier.fillMaxSize())
            }
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(item.name, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                    color = IosLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(listOfNotNull(item.ext, item.durationText,
                    if (showSize) item.sizeText else null, item.bucket).joinToString(" · "),
                    fontSize = 9.5.sp, color = IosSecondaryLabel, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Default.ChevronRight, null, tint = IosSecondaryLabel,
                modifier = Modifier.size(17.dp))
        }
    }
}


/** 玻璃 action sheet：播放设置 + 完整属性 + 导出 MP3 + 跳转完整属性页（功能不变） */
@Composable
private fun IosMediaActionSheet(
    item: MediaItem,
    store: SettingsStore,
    onDismiss: () -> Unit,
    onPlay: (PlayOptions) -> Unit,
    onExport: () -> Unit
) {
    val ctx = LocalContext.current
    var details by remember { mutableStateOf<MediaDetails?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var speed by remember { mutableFloatStateOf(1f) }
    var aspect by remember { mutableStateOf(AspectMode.BEST_FIT) }
    var soft by remember { mutableStateOf(false) }

    LaunchedEffect(item.id) { details = MediaInfo.read(ctx, item) }

    IosSheetDialog(onDismiss = onDismiss, title = item.name) {
        Column {
                IosSegmented(
                    labels = listOf(T.playSettings, T.properties),
                    selected = page,
                    onSelect = { page = it }
                )
            Spacer(Modifier.height(10.dp))
            Box(Modifier.heightIn(min = 180.dp, max = 420.dp)) {
                if (page == 0) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IosPrimaryButton(
                                text = T.play,
                                onClick = { onPlay(PlayOptions(forceSoft = soft, speed = speed,
                                    aspect = aspect.name)) },
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = { onPlay(PlayOptions(startMs = 0L, forceSoft = soft,
                                    speed = speed, aspect = aspect.name)) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = IosBlue)
                            ) { Text(T.playFromStart, fontSize = 12.sp) }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onPlay(PlayOptions(startMs = store.getPosition(item),
                                    forceSoft = soft, speed = speed, aspect = aspect.name)) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = IosBlue)
                            ) { Text(T.resumePlay, fontSize = 12.sp) }
                            OutlinedButton(onClick = onExport, modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = IosOrange)
                            ) { Text(T.exportMp3, fontSize = 12.sp) }
                        }
                        Spacer(Modifier.height(14.dp))
                        Text(T.playSettings, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                            color = IosSecondaryLabel)
                        Spacer(Modifier.height(6.dp))
                        IosChoice(T.speed,
                            listOf(0.5f to "0.5×", 0.75f to "0.75×", 1f to "1.0×",
                                1.25f to "1.25×", 1.5f to "1.5×", 2f to "2.0×"),
                            speed, onSelect = { speed = it })
                        IosChoice(T.aspect,
                            AspectMode.entries.map { it.name to it.localizedLabel }, aspect.name) {
                            aspect = AspectMode.from(it)
                        }
                        IosToggle(T.playSoft, null, soft, onChange = { soft = it }, divider = false)
                    }
                } else {
                    val d = details
                    if (d == null) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = IosBlue, modifier = Modifier.size(26.dp))
                                Spacer(Modifier.height(8.dp))
                                Text(T.loadingMeta, fontSize = 11.sp, color = IosSecondaryLabel)
                            }
                        }
                    } else {
                        Column {
                            IosPrimaryButton(
                                text = str("查看完整属性", "Full metadata"),
                                onClick = { onDismiss(); MediaInfoLauncher.show(item) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(8.dp))
                            LazyColumn(Modifier.height(320.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                item { IosInfoLine(T.fileName, item.name) }
                                item { IosInfoLine(T.format, "${d.format} (${d.container})") }
                                item { IosInfoLine(str("MIME / 编码", "MIME / Codec"), d.mime) }
                                item { IosInfoLine(T.resolution, d.resolution) }
                                item { IosInfoLine(T.codec, "${T.video} ${d.videoCodec} / ${T.audio} ${d.audioCodec}") }
                                item { IosInfoLine(T.bitrate, d.bitrate) }
                                item { IosInfoLine(T.frameRate, d.frameRate) }
                                item { IosInfoLine(T.duration, d.duration) }
                                item { IosInfoLine(T.size, d.size) }
                                item { IosInfoLine(T.sampleRate, d.audioSampleRate) }
                                item { IosInfoLine(T.channels, d.audioChannels) }
                                item { IosInfoLine(str("轨道数", "Tracks"), d.trackCount.toString()) }
                                item { IosInfoLine(str("旋转", "Rotation"), d.rotation) }
                                item { IosInfoLine(T.folder, d.folder) }
                                item { IosInfoLine(T.path, d.path) }
                                item { IosInfoLine(T.subtitles, d.subtitle) }
                            }
                        }
                    }
                }
            }
        }
    }
}
