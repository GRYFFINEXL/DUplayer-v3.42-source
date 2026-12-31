package com.duplayer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.formatDuration
import com.duplayer.app.player.VlcEngine
import kotlinx.coroutines.delay

private object MB {
    val cyan = Color(0xFF43E0FF)
    val acid = Color(0xFFC6FF3D)
    val iris = Color(0xFF8C7BFF)
    val teal = Color(0xFF20D6C7)
    val iosBlue = Color(0xFF0A84FF)
    val glass = Color(0xFFF2F6FF)
}

private fun miniAccent(style: Int) = when (style) {
    1 -> MB.acid
    2 -> MB.teal
    3 -> MB.iosBlue
    else -> MB.cyan
}

/**
 * v3.21：底部迷你播放进度条。
 *
 * 四套 UI 播放视频 / 音频（含离开播放页后音频继续播放）时，最下角常驻一条
 * 实时进度条；点击整条即可重新打开当前视频或音频的播放页。
 * 由 MainActivity 统一挂在页面之上，四套界面共用同一份引擎状态。
 */
@Composable
fun MiniPlayerBar(
    uiStyle: Int,
    item: MediaItem,
    engine: VlcEngine,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val style = uiStyle.coerceIn(0, 3)
    val ac = miniAccent(style)
    var pos by remember { mutableLongStateOf(0L) }
    var len by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }

    LaunchedEffect(item.id, item.type) {
        while (true) {
            pos = try { engine.getTime() } catch (_: Throwable) { 0L }
            len = try { engine.getLength() } catch (_: Throwable) { 0L }
            playing = try { engine.state.value.playing } catch (_: Throwable) { false }
            delay(500L)
        }
    }

    val shape = RoundedCornerShape(
        when (style) {
            1 -> 4.dp
            2 -> 24.dp
            3 -> 26.dp
            else -> 16.dp
        }
    )
    val fraction = if (len > 0L) (pos.toFloat() / len.toFloat()).coerceIn(0f, 1f) else 0f

    val glass = com.duplayer.app.ui.glass.classicGlass(shape)
    val bottomClearance = if (style == 3) 80.dp else 8.dp
    Column(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                start = if (style == 1) 8.dp else 12.dp,
                end = if (style == 1) 8.dp else 12.dp,
                top = 8.dp,
                bottom = bottomClearance
            )
            .then(glass ?: Modifier.clip(shape).background(
                when (style) {
                    2 -> Brush.horizontalGradient(listOf(Color(0xE01A1740), Color(0xE00B2A38)))
                    3 -> Brush.horizontalGradient(listOf(Color(0xE4162140), Color(0xE4101A30)))
                    else -> Brush.verticalGradient(listOf(Color(0xF0121826), Color(0xF0090D16)))
                }
            ))
            .border(1.dp, ac.copy(if (style == 3) 0.42f else 0.32f), shape)
            .clickable { onClick() }
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(32.dp).clip(if (style == 3) CircleShape else RoundedCornerShape(10.dp))
                    .background(ac.copy(0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (item.isVideo) Icons.Default.Videocam else Icons.Default.Audiotrack,
                    null, tint = ac, modifier = Modifier.size(17.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    item.name, color = if (style == 3) MB.glass else Color.White,
                    fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${formatDuration(pos)} / ${formatDuration(len)}" +
                        if (style == 1) "  ·  NOW PLAYING" else "  ·  点击打开",
                    color = ac.copy(0.8f), fontSize = 9.sp,
                    maxLines = 1
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier.size(30.dp).clip(CircleShape).background(ac.copy(0.18f))
                    .clickable { runCatching { engine.togglePlay() } },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    null, tint = ac, modifier = Modifier.size(16.dp)
                )
            }
        }
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth().height(3.dp),
            color = ac,
            trackColor = Color.White.copy(0.12f)
        )
    }
}
