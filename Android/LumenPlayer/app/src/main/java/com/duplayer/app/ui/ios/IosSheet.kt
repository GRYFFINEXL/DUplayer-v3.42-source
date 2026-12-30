package com.duplayer.app.ui.ios

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.ui.liquidglass.GlassSheetSurface
import com.duplayer.app.ui.liquidglass.LocalLiquidGlassEnabled
import com.duplayer.app.ui.str
import java.util.concurrent.atomic.AtomicInteger

private val sheetIds = AtomicInteger()

/**
 * 玻璃底部面板。有浮层注册表时画在内容层之外（同一窗口、真折射）；
 * 否则（播放器、玻璃关闭）退回系统对话框。
 */
@Composable
fun IosSheetDialog(
    onDismiss: () -> Unit,
    title: String,
    body: @Composable () -> Unit
) {
    val dismiss by rememberUpdatedState(onDismiss)
    val heading: @Composable () -> Unit = {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = IosLabel, maxLines = 2)
    }
    val closeButton: @Composable () -> Unit = {
        TextButton(onClick = { dismiss() }) { Text(str("关闭", "Close"), color = IosBlue) }
    }
    if (LocalIosGlassOverlayRegistry.current == null || !LocalLiquidGlassEnabled.current) {
        AlertDialog(
            onDismissRequest = { dismiss() },
            containerColor = IosSecondaryGroupedBackground,
            shape = RoundedCornerShape(26.dp),
            title = heading,
            text = body,
            confirmButton = closeButton
        )
        return
    }
    val id = remember { "sheet-${sheetIds.incrementAndGet()}" }
    IosGlassOverlay(id) {
        BackHandler { dismiss() }
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.3f))
                .pointerInput(Unit) { detectTapGestures { dismiss() } }
        )
        GlassSheetSurface(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                .pointerInput(Unit) { detectTapGestures { } }
        ) {
            CompositionLocalProvider(LocalIosSurfaceBackdrop provides null) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                    heading()
                    Spacer(Modifier.height(10.dp))
                    body()
                    Box(Modifier.align(Alignment.End)) { closeButton() }
                }
            }
        }
    }
}
