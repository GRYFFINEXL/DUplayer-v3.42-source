package com.duplayer.app.ui.photo

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.PhotoItem
import com.duplayer.app.data.PhotoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v3.25：本地相册 —— 重做为一个连续的「影像档案」界面。
 *
 * 不再是四套 UI 各拼一套模板，而是一条统一的视觉语言：细网格底、冷光边缘、
 * 按时间落帧的墙、沉浸查看器。查看器支持双指缩放 / 双击放大 / 拖动 /
 * 左右翻页，并能用系统分享把原图按真实 MIME 发给其它 App。
 *
 * 照片始终只读：不复制、不落盘、不上传。
 */
private val Ink = Color(0xFF05080E)
private val Surface = Color(0xFF0C1220)
private val Line = Color(0xFF1B2A3E)
private val Signal = Color(0xFF66E8FF)
private val SignalDim = Color(0xFF2F7C93)
private val Warm = Color(0xFFFFCFA8)

/** 缩略图内存缓存：滚动时不再反复解码同一张。 */
private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
}

/**
 * v3.26：查看器专用缓存（大图按屏幕尺寸下采样后约 6–20MB/张，只留最近 3 张）。
 * 与网格缩略图缓存分开，避免一张大图把整个缩略图缓存清空导致影像墙滑动掉帧。
 */
private val viewerCache = object : LruCache<String, Bitmap>(96 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    // 不调用 Bitmap.recycle()：Compose 的 Image 可能仍持有刚被淘汰的位图，
    // 回收后重组绘制会抛 "Cannot draw a recycled bitmap" 导致整页崩溃/黑屏。
    // 交给 LruCache 淘汰引用 + GC 回收，内存上限由 96MB 约束。
}

@Composable
fun PhotoBrowserScreen(uiStyle: Int, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val granted = remember(tick) {
        runCatching { PhotoRepository.hasPermission(ctx) }.getOrDefault(false)
    }
    val partial = remember(tick) {
        runCatching { PhotoRepository.hasPartialPermission(ctx) }.getOrDefault(false)
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { tick++ }
    var photos by remember { mutableStateOf<List<PhotoItem>>(emptyList()) }
    var viewer by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(granted, partial, tick) {
        photos = if (granted || partial) runCatching { PhotoRepository.load(ctx) }
            .getOrDefault(emptyList()) else emptyList()
    }
    DisposableEffect(Unit) { onDispose { thumbCache.evictAll(); viewerCache.evictAll() } }

    Box(
        Modifier.fillMaxSize().background(Ink)
    ) {
        // 静态冷光底：一次绘制，不产生常驻动画重绘
        Canvas(Modifier.fillMaxSize()) {
            val g = Brush.radialGradient(
                listOf(Color(0x142E6C8A), Color.Transparent),
                center = Offset(size.width * 0.82f, size.height * 0.08f),
                radius = size.width * 1.1f
            )
            drawRect(g)
            val step = 56.dp.toPx()
            val path = PathEffect.dashPathEffect(floatArrayOf(2f, 10f), 0f)
            var x = 0f
            while (x < size.width) {
                drawLine(Line.copy(0.32f), Offset(x, 0f), Offset(x, size.height),
                    strokeWidth = 1f, pathEffect = path)
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(Line.copy(0.22f), Offset(0f, y), Offset(size.width, y),
                    strokeWidth = 1f, pathEffect = path)
                y += step
            }
        }

        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            ArchiveHeader(count = photos.size, onBack = onBack)
            when {
                !granted && !partial -> PermissionGate {
                    permLauncher.launch(PhotoRepository.permission())
                }
                photos.isEmpty() -> EmptyState()
                else -> PhotoWall(photos) { viewer = it }
            }
        }

        val index = viewer
        if (index != null && photos.isNotEmpty()) {
            PhotoViewer(photos, index.coerceIn(0, photos.lastIndex)) { viewer = null }
        }
    }
}

@Composable
private fun ArchiveHeader(count: Int, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape)
                .background(Signal.copy(0.10f))
                .border(1.dp, Signal.copy(0.30f), CircleShape)
                .clickable { onBack() },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.ArrowBack, "返回", tint = Signal, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("影像档案", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                if (count > 0) "$count 帧 · 按时间倒序 · 仅本机读取"
                else "本机照片 · 只读浏览",
                color = Signal.copy(0.75f), fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Box(
            Modifier.clip(RoundedCornerShape(8.dp))
                .background(Surface.copy(0.8f))
                .border(1.dp, Line, RoundedCornerShape(8.dp))
                .padding(horizontal = 9.dp, vertical = 5.dp)
        ) {
            Text("LOCAL", color = SignalDim, fontSize = 9.sp, fontFamily = FontFamily.Monospace,
                letterSpacing = 1.sp)
        }
    }
}

@Composable
private fun PermissionGate(onGrant: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 34.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier.size(76.dp).clip(CircleShape)
                .background(Brush.radialGradient(listOf(Signal.copy(0.20f), Color.Transparent)))
                .border(1.dp, Signal.copy(0.32f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text("◈", color = Signal, fontSize = 30.sp)
        }
        Spacer(Modifier.height(22.dp))
        Text("打开本机照片", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        Text("与设置里「系统权限 → 照片」是同一项授权。开启后即可在这里浏览、缩放和分享照片。",
            color = Color.White.copy(0.58f), fontSize = 12.sp,
            textAlign = TextAlign.Center, lineHeight = 19.sp)
        Spacer(Modifier.height(26.dp))
        Box(
            Modifier.clip(RoundedCornerShape(14.dp))
                .background(Signal.copy(0.16f))
                .border(1.dp, Signal.copy(0.55f), RoundedCornerShape(14.dp))
                .clickable(onClick = onGrant)
                .padding(horizontal = 34.dp, vertical = 12.dp)
        ) {
            Text("授予照片权限", color = Signal, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(14.dp))
        Text("不会上传、复制或改动原始文件", color = Color.White.copy(0.34f), fontSize = 10.sp)
    }
}

@Composable
private fun EmptyState() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("这台设备上还没有可读取的照片", color = Signal.copy(0.7f), fontSize = 13.sp)
    }
}

/** 影像墙：首帧跨整行做「当日封面」，其余按 3 列错落排布。 */
@Composable
private fun PhotoWall(photos: List<PhotoItem>, onOpen: (Int) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        item(span = { GridItemSpan(3) }) {
            val first = photos[0]
            Box(
                Modifier.fillMaxWidth().aspectRatio(1.75f)
                    .clip(RoundedCornerShape(16.dp))
                    .border(1.dp, Signal.copy(0.28f), RoundedCornerShape(16.dp))
                    .clickable { onOpen(0) }
            ) {
                PhotoThumb(first.uri, Modifier.fillMaxSize(), 1280, crop = true)
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC05080E)))
                    )
                )
                Column(Modifier.align(Alignment.BottomStart).padding(14.dp)) {
                    Text(dateLabel(first.dateAdded), color = Signal, fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(first.name, color = Color.White, fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Text("最近的一帧 · 轻点查看", color = Color.White.copy(0.6f), fontSize = 10.sp)
                }
                FrameCorners(Modifier.matchParentSize())
            }
        }
        item(span = { GridItemSpan(3) }) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("全部影像", color = Color.White.copy(0.82f), fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f).height(1.dp).background(Line))
                Spacer(Modifier.width(10.dp))
                Text("%04d".format(photos.size), color = SignalDim, fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace)
            }
        }
        items(photos.size) { i ->
            val p = photos[i]
            Box(
                Modifier.aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Surface)
                    .border(1.dp, if (i % 7 == 0) Signal.copy(0.35f) else Line,
                        RoundedCornerShape(10.dp))
                    .clickable { onOpen(i) }
            ) {
                PhotoThumb(p.uri, Modifier.fillMaxSize(), 420, crop = true)
                Text(
                    "%03d".format(i + 1),
                    color = Color.White.copy(0.75f), fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                        .background(Color(0x6605080E), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        }
        item(span = { GridItemSpan(3) }) {
            Text(
                "双指缩放 · 双击放大 · 左右翻页 · 可分享原图",
                color = Color.White.copy(0.35f), fontSize = 10.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp)
            )
        }
    }
}

/** 四角准星：只在 Hero 与查看器上出现，克制的光学仪器质感。 */
@Composable
private fun FrameCorners(modifier: Modifier) {
    Canvas(modifier) {
        val s = 18.dp.toPx(); val w = 1.5f
        val c = Signal.copy(0.75f)
        drawLine(c, Offset(0f, s), Offset(0f, 0f), w); drawLine(c, Offset(0f, 0f), Offset(s, 0f), w)
        drawLine(c, Offset(size.width - s, 0f), Offset(size.width, 0f), w)
        drawLine(c, Offset(size.width, 0f), Offset(size.width, s), w)
        drawLine(c, Offset(0f, size.height - s), Offset(0f, size.height), w)
        drawLine(c, Offset(0f, size.height), Offset(s, size.height), w)
        drawLine(c, Offset(size.width - s, size.height), Offset(size.width, size.height), w)
        drawLine(c, Offset(size.width, size.height), Offset(size.width, size.height - s), w)
    }
}

/** 沉浸查看器：缩放 / 平移 / 翻页 / 分享 / 元信息。 */
@Composable
private fun PhotoViewer(photos: List<PhotoItem>, index: Int, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val state = rememberPagerState(initialPage = index) { photos.size }
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var showInfo by remember { mutableStateOf(false) }
    val animatedScale by animateFloatAsState(scale, tween(180), label = "photoZoom")

    // 翻页后重置变换，避免上一张的缩放带进下一张
    LaunchedEffect(state.currentPage) {
        scale = 1f; offsetX = 0f; offsetY = 0f
    }

    // 数据在查看器打开期间变化时不做整体 return（Composable 提前返回会让整块内容空白），
    // 用安全兜底保证顶栏与关闭按钮始终可用。
    val p = photos.getOrNull(state.currentPage) ?: photos.firstOrNull() ?: return
    Box(
        Modifier.fillMaxSize().background(Color(0xFF000000))
            .statusBarsPadding().navigationBarsPadding()
    ) {
        HorizontalPager(
            state = state,
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled = animatedScale <= 1.01f
        ) { page ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                // v3.26：查看器按屏幕尺寸解码 + fillMaxSize + ContentScale.Fit，
                // 打开即「适应屏幕的正常大小」，不再是一张需要手动放大的小缩略图。
                PhotoThumb(
                    photos[page].uri,
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            scaleX = animatedScale; scaleY = animatedScale
                            translationX = offsetX; translationY = offsetY
                        }
                        .pointerInput(Unit) {
                            // v3.26b：只在「双指」或「已放大」时接管手势；
                            // 单指且未放大时完全不消费，事件交给 HorizontalPager 翻页。
                            zoomPanGesture(enlarged = { scale > 1.01f }) { pan, zoom ->
                                val next = (scale * zoom).coerceIn(1f, 6f)
                                scale = next
                                if (next > 1f) {
                                    offsetX += pan.x
                                    offsetY += pan.y
                                    val max = 900f * (next - 1f) + 200f
                                    offsetX = offsetX.coerceIn(-max, max)
                                    offsetY = offsetY.coerceIn(-max, max)
                                } else { offsetX = 0f; offsetY = 0f }
                            }
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = {
                                if (scale > 1.01f) { scale = 1f; offsetX = 0f; offsetY = 0f }
                                else scale = 2.6f
                            })
                        },
                    1920
                )
            }
        }

        // 顶部：序号 / 关闭 / 缩放复位
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(Color.White.copy(0.10f))
                    .clickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Close, "关闭", tint = Color.White, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(p.name, color = Color.White, fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text("${state.currentPage + 1} / ${photos.size}  ·  ${dateLabel(p.dateAdded)}",
                    color = Signal.copy(0.85f), fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace)
            }
            if (animatedScale > 1.01f) {
                Box(
                    Modifier.size(36.dp).clip(CircleShape).background(Signal.copy(0.16f))
                        .clickable { scale = 1f; offsetX = 0f; offsetY = 0f },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ZoomOutMap, "复位", tint = Signal,
                        modifier = Modifier.size(17.dp))
                }
                Spacer(Modifier.width(8.dp))
            }
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(Color.White.copy(0.10f))
                    .clickable { showInfo = !showInfo },
                contentAlignment = Alignment.Center
            ) {
                Text(if (showInfo) "收" else "详", color = Color.White, fontSize = 11.sp)
            }
            Spacer(Modifier.width(8.dp))
            Text("%.1f×".format(animatedScale), color = Color.White.copy(0.55f),
                fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }

        // 底部：元信息 + 分享
        if (showInfo) {
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xE00A1220))
                    .border(1.dp, Line, RoundedCornerShape(18.dp))
                    .padding(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        MetaLine("尺寸", if (p.width > 0) "${p.width} × ${p.height}" else "—")
                        MetaLine("格式", formatLabel(p.mime, p.name))
                        MetaLine("大小", sizeLabel(p.size))
                        MetaLine("相册", p.bucket)
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(
                        Modifier.size(46.dp).clip(CircleShape)
                            .background(Signal.copy(0.14f))
                            .border(1.dp, Signal.copy(0.5f), CircleShape)
                            .clickable { sharePhoto(ctx, p) },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.IosShare, "分享照片", tint = Signal,
                            modifier = Modifier.size(21.dp))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
                Spacer(Modifier.height(8.dp))
                Text("分享会调用系统分享面板，按原图格式发送；本页不复制或导出文件。",
                    color = Color.White.copy(0.42f), fontSize = 10.sp, lineHeight = 15.sp)
            }
        }
        FrameCorners(Modifier.matchParentSize().padding(6.dp))
    }
}

/**
 * v3.26b：缩放/平移检测器。
 * 与 detectTransformGestures 的区别：未放大且只有单指时**完全不消费事件**，
 * 让外层 HorizontalPager 能正常左右翻页；双指或已放大时才消费并计算 zoom/pan。
 */
private suspend fun PointerInputScope.zoomPanGesture(
    enlarged: () -> Boolean,
    onGesture: (pan: Offset, zoom: Float) -> Unit
) {
    fun centroid(pts: List<Offset>): Offset {
        if (pts.isEmpty()) return Offset.Zero
        var x = 0f; var y = 0f
        pts.forEach { x += it.x; y += it.y }
        return Offset(x / pts.size, y / pts.size)
    }
    fun span(pts: List<Offset>): Float =
        if (pts.size >= 2) (pts[0] - pts[1]).getDistance() else 0f

    awaitEachGesture {
        val first = awaitPointerEvent(PointerEventPass.Initial)
        val start = first.changes.filter { it.pressed }
        // 单指且未放大 → 交给 Pager；awaitEachGesture 会等指针抬起但不消费
        if (!enlarged() && start.size < 2) return@awaitEachGesture
        start.forEach { it.consume() }
        var prevC = centroid(start.map { it.position })
        var prevSpan = span(start.map { it.position })
        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = ev.changes.filter { it.pressed }
            if (pressed.isEmpty()) break
            val pts = pressed.map { it.position }
            val c = centroid(pts)
            val s = span(pts)
            val zoom = if (prevSpan > 1f && s > 1f) s / prevSpan else 1f
            onGesture(c - prevC, zoom)
            ev.changes.forEach { if (it.pressed) it.consume() }
            prevC = c; prevSpan = s
        }
    }
}

@Composable
private fun MetaLine(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(k, color = Color.White.copy(0.42f), fontSize = 10.sp, modifier = Modifier.width(38.dp))
        Text(v, color = Color.White.copy(0.88f), fontSize = 10.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

/** 系统分享：用真实 MIME + FLAG_GRANT_READ_URI_PERMISSION，微信/QQ/系统相册都能正确识别格式。 */
private fun sharePhoto(ctx: Context, p: PhotoItem) {
    runCatching {
        val uri = Uri.parse(p.uri)
        val fromStore = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
        val mime = when {
            !p.mime.isNullOrBlank() && p.mime.startsWith("image/") -> p.mime.substringBefore(';')
            !fromStore.isNullOrBlank() && fromStore.startsWith("image/") -> fromStore.substringBefore(';')
            else -> mimeFromName(p.name)
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newUri(ctx.contentResolver, "photo", uri)
        }
        val chooser = Intent.createChooser(send, "分享照片").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(chooser)
    }
}

private fun mimeFromName(name: String): String = when (
    name.substringAfterLast('.', "").lowercase(Locale.ROOT)
) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "heic", "heif" -> "image/heic"
    "bmp" -> "image/bmp"
    "avif" -> "image/avif"
    else -> "image/*"
}

private fun formatLabel(mime: String, name: String): String {
    if (mime.isNotBlank()) return mime.substringAfter("image/").uppercase(Locale.ROOT)
    return name.substringAfterLast('.', "IMG").uppercase(Locale.ROOT)
}

private fun sizeLabel(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024f)
    else -> "%.1f MB".format(bytes / 1024f / 1024f)
}

private fun dateLabel(sec: Long): String = runCatching {
    SimpleDateFormat("yyyy.MM.dd", Locale.getDefault()).format(Date(sec * 1000))
}.getOrDefault("")

@Composable
private fun PhotoThumb(uri: String, modifier: Modifier, target: Int = 420, crop: Boolean = false) {
    val ctx = LocalContext.current
    var bmp by remember(uri, target) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(uri, target) {
        bmp = withContext(Dispatchers.IO) { decode(ctx, uri, target) }
    }
    val b = bmp
    if (b != null && !b.isRecycled) {
        Image(
            bitmap = b.asImageBitmap(), contentDescription = null,
            // 网格铺满方块；查看器保持完整比例、按屏幕适应显示
            contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
            modifier = modifier
        )
    } else {
        Box(modifier.background(Surface), contentAlignment = Alignment.Center) {
            if (target >= 1000) Text("正在解码照片…", color = Signal.copy(0.6f), fontSize = 11.sp)
        }
    }
}

private fun decode(ctx: Context, uri: String, target: Int): Bitmap? {
    val key = "${uri}_$target"
    val cache = if (target >= 1000) viewerCache else thumbCache
    cache.get(key)?.let { return if (it.isRecycled) null else it }
    val bmp = runCatching {
        val u = Uri.parse(uri)
        // v3.26：直接对原图做「保持比例」的下采样解码。
        // ContentResolver.loadThumbnail 只给系统生成的小缩略图（常见 512px 级别），
        // 查看器用它就会显示成很小一张、必须手动放大；ImageDecoder.setTargetSize
        // 会由解码器直接下采样，内存可控且分辨率跟得上屏幕。
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, u)) { d, info, _ ->
            val w = info.size.width
            val h = info.size.height
            if (w > 0 && h > 0) {
                val scale = maxOf(w, h).toFloat() / target.toFloat()
                if (scale > 1f) {
                    d.setTargetSize(
                        (w / scale).toInt().coerceAtLeast(1),
                        (h / scale).toInt().coerceAtLeast(1)
                    )
                }
            }
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull() ?: runCatching {
        // 极少数厂商 ROM 的 ImageDecoder 对 HEIC/AVIF 失败时回退系统缩略图
        ctx.contentResolver.loadThumbnail(Uri.parse(uri), android.util.Size(target, target), null)
    }.getOrNull()
    if (bmp != null) cache.put(key, bmp)
    return bmp
}
