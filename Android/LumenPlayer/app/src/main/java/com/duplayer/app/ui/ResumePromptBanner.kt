package com.duplayer.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.duplayer.app.data.SettingsStore
import com.duplayer.app.data.formatDuration
import com.duplayer.app.ui.glass.classicGlass
import com.duplayer.app.ui.ios.IosBlue
import com.duplayer.app.ui.ios.IosLabel
import com.duplayer.app.ui.ios.IosSecondaryLabel

/**
 * 离开视频/暂停音频播放页后的紧凑续播提示状态（Task 3B）。
 *
 * 关闭提示仅隐藏本卡片，绝不清除 [SettingsStore] 续播进度或 [com.duplayer.app.data.PlayHistory]。
 */
data class ResumePromptState(
    val item: MediaItem,
    val positionMs: Long,
    val durationMs: Long,
    val queue: List<MediaItem>
) {
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    companion object {
        const val MIN_RESUME_MS = 3_000L
        const val END_MARGIN_MS = 3_000L

        /**
         * 判断是否应显示续播提示（基于真实播放引擎位置与时长，绝不依赖不可靠的 MediaStore duration）。
         */
        fun createIfEligible(
            item: MediaItem,
            positionMs: Long,
            engineDurationMs: Long,
            queue: List<MediaItem>,
            resumeEnabled: Boolean
        ): ResumePromptState? {
            if (!resumeEnabled) return null
            if (positionMs < MIN_RESUME_MS) return null
            if (engineDurationMs > 0L && positionMs >= engineDurationMs - END_MARGIN_MS) return null
            return ResumePromptState(
                item = item,
                positionMs = positionMs,
                durationMs = engineDurationMs.coerceAtLeast(0L),
                queue = if (queue.isNotEmpty()) queue else listOf(item)
            )
        }
    }
}

/**
 * 紧凑、不遮挡主列表的悬浮续播提示条。
 * 支持经典 UI 与 iOS UI（以及 NEO / 虚幻流体），开启液态玻璃时自动接入实时玻璃材质。
 */
@Composable
fun ResumePromptBanner(
    prompt: ResumePromptState?,
    uiStyle: Int,
    store: SettingsStore,
    onContinue: (ResumePromptState) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = prompt != null,
        modifier = modifier,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 }
    ) {
        val p = prompt ?: return@AnimatedVisibility
        val isIos = uiStyle == 3
        val accent = when (uiStyle) {
            1 -> Color(0xFFC6FF3D)
            2 -> Color(0xFF20D6C7)
            3 -> IosBlue
            else -> Cyan
        }
        val shape = RoundedCornerShape(if (isIos) 24.dp else 18.dp)
        val glass = classicGlass(shape)
        val titleColor = if (isIos) IosLabel else Color.White
        val subColor = if (isIos) IosSecondaryLabel else Muted
        val headerText = if (p.item.isVideo) {
            str("继续观看？", "Continue watching?")
        } else {
            str("继续收听？", "Continue listening?")
        }
        val timeText = buildString {
            append(str("从 ${formatDuration(p.positionMs)} 继续", "Resume from ${formatDuration(p.positionMs)}"))
            if (p.durationMs > 0L) {
                append(" / ")
                append(formatDuration(p.durationMs))
            }
        }

        // iOS 首页底部有悬浮 Dock，抬高 76dp 避免遮挡 Dock
        val extraBottom = if (isIos) 78.dp else 10.dp

        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, bottom = extraBottom)
                .then(
                    glass ?: Modifier
                        .clip(shape)
                        .background(
                            Brush.horizontalGradient(
                                if (isIos) listOf(Color(0xEB151D36), Color(0xEB10172B))
                                else listOf(Color(0xF0121828), Color(0xF00B101C))
                            )
                        )
                        .border(1.dp, accent.copy(alpha = 0.42f), shape)
                )
                .clickable { onContinue(p) }
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(width = 56.dp, height = 40.dp)
                        .clip(RoundedCornerShape(10.dp))
                ) {
                    MediaThumbnail(item = p.item, store = store, modifier = Modifier.fillMaxSize())
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        headerText,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = accent,
                        maxLines = 1
                    )
                    Text(
                        p.item.name,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        timeText,
                        fontSize = 10.sp,
                        color = subColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accent.copy(alpha = 0.22f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                    onClick = { onContinue(p) }
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = str("继续播放", "Continue Playback"),
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            str("继续", "Resume"),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = str("关闭提示", "Dismiss"),
                        tint = subColor,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            if (p.durationMs > 0L) {
                LinearProgressIndicator(
                    progress = { p.progress },
                    modifier = Modifier.fillMaxWidth().height(2.5.dp),
                    color = accent,
                    trackColor = Color.White.copy(alpha = 0.12f)
                )
            }
        }
    }
}
