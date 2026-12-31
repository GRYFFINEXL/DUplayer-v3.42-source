package com.duplayer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.PlayHistory
import com.duplayer.app.data.formatDuration
import kotlinx.coroutines.delay

/**
 * 播放历史页（v3.8 新增）。
 *
 * 数据来自 [PlayHistory]：进入播放即登记，播放中每 6s 刷新进度，播到片尾标记「已看完」。
 * 设置里的「清除全部播放记录」会同时清掉续播进度与这里的条目。
 *
 * 视觉中性（近黑 + 细线），三套界面下都能用；条目支持点击续播、长按删除单条。
 */
@Composable
fun HistoryScreen(
    store: com.duplayer.app.data.SettingsStore,
    onPlay: (MediaItem) -> Unit,
    onBack: () -> Unit
) {
    var entries by remember { mutableStateOf(PlayHistory.list()) }
    var confirmClear by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        // 每次进入刷新一次，保证刚看完的视频立刻出现
        entries = PlayHistory.list()
    }
    LaunchedEffect(toast) { if (toast != null) { delay(1800); toast = null } }

    val glassOn = com.duplayer.app.ui.glass.LocalGlassConfig.current.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID
    val ink = if (glassOn) Color(0xFF060914) else Color(0xFF07080B)
    val panel = if (glassOn) Color(0xFF141B2D).copy(alpha = 0.72f) else Color(0xFF111318)
    val line = if (glassOn) Color.White.copy(alpha = 0.14f) else Color(0xFF23262D)
    val text = Color(0xFFF2F4F7)
    val dim = Color(0xFF8A8F9A)
    val accent = Color(0xFF5AE6FF)
    val done = Color(0xFF6BE58A)

    Box(
        Modifier.fillMaxSize().background(
            if (glassOn) Brush.verticalGradient(listOf(Color(0xFF070E22), Color(0xFF060812), Color(0xFF0A0D1A)))
            else Brush.verticalGradient(listOf(ink, ink))
        )
    ) {
        Column(Modifier.fillMaxSize()) {
            // 顶栏
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(if (glassOn) Color.White.copy(0.05f) else Color.Transparent)
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(if (glassOn) 0.10f else 0.06f))
                        .then(if (glassOn) Modifier.border(1.dp, Color.White.copy(0.20f), RoundedCornerShape(50)) else Modifier)
                        .clickable { onBack() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ArrowBack, "back", tint = text, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(I18n.l("播放历史"), color = text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        I18n.l("共 ${entries.size} 条 · 看完自动留存"),
                        color = dim, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace
                    )
                }
                if (entries.isNotEmpty()) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFFFF6B5A).copy(0.14f))
                            .border(1.dp, Color(0xFFFF6B5A).copy(0.45f), RoundedCornerShape(50))
                            .clickable { confirmClear = true }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(I18n.l("清空"), color = Color(0xFFFF8A7A), fontSize = 10.sp)
                    }
                }
            }

            if (entries.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.History, null, tint = dim.copy(0.7f), modifier = Modifier.size(40.dp))
                        Spacer(Modifier.height(12.dp))
                        Text(I18n.l("还没有观看记录"), color = text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            I18n.l("播放任意视频或音频后，会在这里留下记录（含进度与是否看完）。"),
                            color = dim, fontSize = 9.5.sp, lineHeight = 15.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxSize().navigationBarsPadding(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(entries.size) { idx ->
                        val e = entries[idx]
                        HistoryRow(
                            entry = e,
                            store = store,
                            panel = panel, line = line, text = text, dim = dim,
                            accent = accent, done = done,
                            onClick = { onPlay(e.toMediaItem()) },
                            onDelete = {
                                PlayHistory.remove(e.key)
                                entries = PlayHistory.list()
                                toast = I18n.l("已删除该条记录")
                            }
                        )
                    }
                }
            }
        }

        if (confirmClear) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(0.6f)).clickable { confirmClear = false },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    Modifier
                        .padding(32.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (glassOn) Color(0xE8161E34) else panel)
                        .border(1.dp, line, RoundedCornerShape(20.dp))
                        .clickable(enabled = false) {}
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(I18n.l("清空全部播放历史？"), color = text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        I18n.l("该操作会同时清除全部续播进度，不可撤销。"),
                        color = dim, fontSize = 9.5.sp, lineHeight = 15.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(Color.White.copy(0.07f))
                                .clickable { confirmClear = false }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(I18n.l("取消"), color = text, fontSize = 11.sp) }
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xFFFF6B5A))
                                .clickable {
                                    PlayHistory.clear()
                                    store.clearAllPositions()
                                    entries = emptyList()
                                    confirmClear = false
                                    toast = I18n.l("历史已清空")
                                }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(I18n.l("清空"), color = Color(0xFF14090A), fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }

        if (toast != null) {
            Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp)
                    .clip(RoundedCornerShape(50)).background(Color.Black.copy(0.78f))
                    .padding(horizontal = 16.dp, vertical = 9.dp)
            ) {
                Text(toast!!, color = text, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun HistoryRow(
    entry: PlayHistory.Entry,
    store: com.duplayer.app.data.SettingsStore,
    panel: Color,
    line: Color,
    text: Color,
    dim: Color,
    accent: Color,
    done: Color,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val isVideo = entry.type == "VIDEO"
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(panel)
            .clickable { onClick() }
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HistoryThumb(entry = entry, store = store, isVideo = isVideo, accent = accent)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    entry.name.substringBeforeLast('.').ifEmpty { entry.name },
                    color = text, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    buildString {
                        append(if (isVideo) I18n.l("视频") else I18n.l("音频"))
                        append(" · ")
                        append(formatDuration(if (entry.duration > 0) entry.duration else entry.position))
                        if (entry.size > 0) { append(" · "); append(com.duplayer.app.data.formatSize(entry.size)) }
                    },
                    color = dim, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    if (entry.completed) I18n.l("已看完") else I18n.l("观看至 ${(entry.progress * 100).toInt()}%"),
                    color = if (entry.completed) done else accent,
                    fontSize = 9.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(2.dp))
                Text(relativeTime(entry.lastPlayed), color = dim, fontSize = 8.sp, fontFamily = FontFamily.Monospace)
            }
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier.size(28.dp).clip(RoundedCornerShape(50))
                    .clickable { onDelete() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Close, I18n.l("删除"), tint = dim.copy(0.7f), modifier = Modifier.size(14.dp))
            }
        }
        Spacer(Modifier.height(9.dp))
        // 进度条
        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(50)).background(line)) {
            Box(
                Modifier
                    .fillMaxWidth(entry.progress.coerceIn(0.02f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (entry.completed) Brush.horizontalGradient(listOf(done, done.copy(0.6f)))
                        else Brush.horizontalGradient(listOf(accent, Color(0xFF8B6BFF)))
                    )
            )
        }
    }
}

/**
 * 历史缩略图（v3.9）：优先用自定义封面，其次视频缩略图 / 音频专辑图，
 * 都拿不到就退回渐变占位。加载在 IO 线程、每行独立 state，不阻塞列表滚动。
 */
@Composable
private fun HistoryThumb(
    entry: PlayHistory.Entry,
    store: com.duplayer.app.data.SettingsStore,
    isVideo: Boolean,
    accent: Color
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var bmp by remember(entry.key) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(entry.key) {
        bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                store.getCover(entry.id) ?: if (isVideo)
                    com.duplayer.app.data.MediaRepository.getThumbnail(ctx, entry.toMediaItem())
                else com.duplayer.app.data.MediaRepository.getAlbumArt(ctx, entry.toMediaItem())
            }.getOrNull()
        }
    }
    Box(
        Modifier.size(46.dp).clip(RoundedCornerShape(12.dp))
            .background(
                Brush.linearGradient(
                    if (isVideo) listOf(Color(0xFF1B3A44), Color(0xFF0F1B22))
                    else listOf(Color(0xFF2A2140), Color(0xFF151122))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        val b = bmp
        if (b != null) {
            androidx.compose.foundation.Image(
                b.asImageBitmap(), null, Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop
            )
        } else {
            Icon(
                if (isVideo) Icons.Default.Movie else Icons.Default.MusicNote,
                null, tint = if (isVideo) accent else Color(0xFFB79BFF),
                modifier = Modifier.size(20.dp)
            )
        }
        // 右下角类型角标，保证缩略图与条目类型始终可辨
        Box(
            Modifier.align(Alignment.BottomEnd).padding(2.dp)
                .size(14.dp).clip(RoundedCornerShape(50))
                .background(Color.Black.copy(0.55f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (isVideo) Icons.Default.PlayArrow else Icons.Default.MusicNote,
                null, tint = Color.White, modifier = Modifier.size(9.dp)
            )
        }
    }
}

private fun relativeTime(ts: Long): String {
    if (ts <= 0) return "—"
    val d = System.currentTimeMillis() - ts
    return when {
        d < 60_000 -> I18n.l("刚刚")
        d < 3_600_000 -> I18n.l("${d / 60_000} 分钟前")
        d < 86_400_000L -> I18n.l("${d / 3_600_000} 小时前")
        d < 7 * 86_400_000L -> I18n.l("${d / 86_400_000L} 天前")
        else -> {
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = ts }
            String.format("%d/%02d/%02d",
                cal.get(java.util.Calendar.YEAR) % 100,
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH))
        }
    }
}
