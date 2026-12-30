package com.duplayer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 解码内核选择器（v3.14）。
 *
 * 三种内核：
 * - 0 硬件解码：libVLC → MediaCodec（原逻辑，未改）
 * - 1 软件解码：libVLC → ffmpeg（原逻辑，未改）
 * - 2 Turbo 直出：自建 MediaExtractor + MediaCodec → Surface 零拷贝（大码率/高帧率专用）
 *
 * 播放页顶栏点一下就能换，设置里也能换，值统一存 PlayerSettings.decodeMode。
 */
@Composable
fun DecoderPickerDialog(
    selected: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = Color(0xFF14141C)
) {
    val items = listOf(
        Triple(0, str("硬件解码", "Hardware"), str("调用设备 MediaCodec，最省电", "Device MediaCodec, lowest power")),
        Triple(1, str("软件解码", "Software"), str("ffmpeg 全核软解，兼容性最好", "ffmpeg software, best compatibility")),
        Triple(2, str("Turbo 直出", "Turbo direct"), str("绕开 libVLC，零拷贝直出，专治 4K/8K 高码率高帧率", "Bypass libVLC, zero-copy, for 4K/8K high bitrate"))
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        containerColor = containerColor,
        title = { Text(str("自定义选择解码", "Choose decoder"), fontSize = 15.sp, color = Color.White) },
        text = {
            Column {
                items.forEach { (value, name, desc) ->
                    val active = value == selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .background(
                                if (active) Color(0xFF3EE8DC).copy(alpha = 0.14f)
                                else Color.White.copy(alpha = 0.04f),
                                RoundedCornerShape(10.dp)
                            )
                            .border(
                                1.dp,
                                if (active) Color(0xFF3EE8DC).copy(alpha = 0.55f) else Color.Transparent,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable { onPick(value) }
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            Text(
                                name,
                                fontSize = 13.sp,
                                color = if (active) Color(0xFF3EE8DC) else Color.White,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(desc, fontSize = 9.sp, color = Color.White.copy(alpha = 0.55f))
                        }
                        if (active) {
                            Icon(
                                Icons.Default.Check, null,
                                tint = Color(0xFF3EE8DC),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    str("切换后按当前进度重新起播，不影响播放记录",
                        "Switching restarts playback at the current position"),
                    fontSize = 9.sp, color = Color.White.copy(alpha = 0.4f)
                )
            }
        },
        confirmButton = {
            Row(
                Modifier.clickable { onDismiss() }.padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(str("关闭", "Close"), fontSize = 13.sp, color = Color(0xFF3EE8DC))
            }
        }
    )
    Spacer(Modifier.width(0.dp))
}
