package com.duplayer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.MediaItem
import com.duplayer.app.util.mediainfo.MediaInfoHelper
import com.duplayer.app.util.mediainfo.MediaMeta

/**
 * 「完整属性」页（v3.8 新增）。
 *
 * 数据源是 MediaInfo（BSD-2-Clause，`io.github.marlboro-advance:mediainfo-android`），
 * 读取在 IO 线程；读不到就显示「无法读取」，不影响播放。
 *
 * 视觉刻意做成中性的近黑 + 细线分组：三套界面（经典 / NEO / 虚幻流体）下都不会显得突兀。
 */
@Composable
fun MediaInfoScreen(item: MediaItem, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var loading by remember(item.id) { mutableStateOf(true) }
    var meta by remember(item.id) { mutableStateOf<MediaMeta?>(null) }
    var err by remember(item.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(item.id, item.uri) {
        loading = true
        err = null
        meta = try {
            MediaInfoHelper.read(ctx, item)
        } catch (t: Throwable) {
            err = t.message
            null
        }
        if (meta == null && err == null) err = I18n.l("无法读取媒体信息")
        loading = false
    }

    val glassOn = com.duplayer.app.ui.glass.LocalGlassConfig.current.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID
    val ink = Color(0xFF07080B)
    val panel = if (glassOn) Color(0xFF141B2D).copy(alpha = 0.72f) else Color(0xFF111318)
    val line = if (glassOn) Color.White.copy(alpha = 0.14f) else Color(0xFF23262D)
    val text = Color(0xFFF2F4F7)
    val dim = Color(0xFF8A8F9A)
    val accent = Color(0xFF5AE6FF)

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
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ArrowBack, "back", tint = text, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        I18n.l("完整属性"),
                        color = text, fontSize = 16.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        "MediaInfo · ${meta?.libraryVersion ?: "…"}",
                        color = dim, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace
                    )
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(accent.copy(0.12f))
                        .border(1.dp, accent.copy(0.35f), RoundedCornerShape(50))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text("META", color = accent, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace)
                }
            }

            // 文件名
            Column(Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) {
                Text(
                    item.name,
                    color = text, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "${item.ext} · ${item.sizeText}",
                    color = dim, fontSize = 9.sp, fontFamily = FontFamily.Monospace
                )
            }
            Spacer(Modifier.height(10.dp))

            if (loading) {
                Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = accent, strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                        Spacer(Modifier.height(12.dp))
                        Text(I18n.l("正在解析…"), color = dim, fontSize = 10.sp)
                    }
                }
            } else if (meta == null) {
                Box(Modifier.fillMaxWidth().padding(28.dp)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(panel)
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(Icons.Default.Info, null, tint = dim, modifier = Modifier.size(24.dp))
                        Spacer(Modifier.height(10.dp))
                        Text(
                            err ?: I18n.l("无法读取媒体信息"),
                            color = text, fontSize = 12.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            I18n.l("文件可能已损坏或不是标准媒体容器，播放功能不受影响。"),
                            color = dim, fontSize = 9.5.sp, lineHeight = 15.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            } else {
                val m = meta!!
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        InfoGroup(I18n.l("概览"), listOf(
                            I18n.l("容器格式") to ((m.container ?: "—") +
                                (m.containerProfile?.let { " · $it" } ?: "")),
                            I18n.l("时长") to m.durationText,
                            I18n.l("总码率") to m.overallBitRateText,
                            I18n.l("文件大小") to m.fileSizeText,
                            I18n.l("轨道数") to if (m.trackCount > 0) "${m.trackCount}" else "—"
                        ), panel, line, text, dim, accent)
                    }
                    if (m.hasVideo) {
                        item {
                            InfoGroup(I18n.l("视频"), listOf(
                                I18n.l("分辨率") to m.resolutionText,
                                I18n.l("帧率") to m.frameRateText,
                                I18n.l("视频编码") to ((m.videoCodec ?: "—") +
                                    (m.videoProfile?.let { " · $it" } ?: "")),
                                I18n.l("视频码率") to m.videoBitRateText
                            ), panel, line, text, dim, accent)
                        }
                    }
                    if (m.hasAudio) {
                        item {
                            InfoGroup(I18n.l("音频"), listOf(
                                I18n.l("音频编码") to ((m.audioCodec ?: "—") +
                                    (m.audioProfile?.let { " · $it" } ?: "")),
                                I18n.l("声道数") to m.channelsText,
                                I18n.l("采样率") to m.sampleRateText,
                                I18n.l("音频码率") to m.audioBitRateText
                            ), panel, line, text, dim, accent)
                        }
                    }
                    item {
                        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Text(
                                I18n.l("元数据由 MediaInfo 解析 · BSD-2-Clause License"),
                                color = dim.copy(0.8f), fontSize = 8.5.sp, fontFamily = FontFamily.Monospace
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                I18n.l("Copyright (c) MediaArea.net SARL. 完整许可文本见设置 → 关于。"),
                                color = dim.copy(0.6f), fontSize = 8.sp, lineHeight = 12.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoGroup(
    title: String,
    rows: List<Pair<String, String>>,
    panel: Color,
    line: Color,
    text: Color,
    dim: Color,
    accent: Color
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(panel)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = text, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier.weight(1f).height(1.dp).background(
                    Brush.horizontalGradient(listOf(accent.copy(0.4f), Color.Transparent))
                )
            )
        }
        rows.forEachIndexed { idx, (k, v) ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(k, color = dim, fontSize = 10.5.sp, modifier = Modifier.width(74.dp))
                Text(
                    v, color = text, fontSize = 11.5.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            if (idx != rows.lastIndex) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(line))
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
