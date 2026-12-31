package com.duplayer.app.ui.liquidglass

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy

/**
 * 通透流动型液态玻璃面：小模糊 + 强边缘折射 + 色散 + 极薄遮罩。
 * 铁律：[backdrop] 录制的节点树里绝不能包含本节点，否则渲染递归崩溃。
 */
fun Modifier.liquidSurface(
    backdrop: Backdrop,
    shape: CornerBasedShape,
    tint: Color = Color.White,
    tintAlpha: Float = 0.04f,
    veil: Float = 0.08f,
    blurRadius: Dp = 3.dp,
    lensHeight: Dp = 20.dp,
): Modifier = drawBackdrop(
    backdrop = backdrop,
    shape = { shape },
    effects = {
        vibrancy()
        val r = (blurRadius.toPx() * LiquidGlassLook.blurFactor).coerceAtLeast(0.5f)
        blur(r)
        val minDim = size.minDimension
        if (minDim > 4f) {
            val h = minOf(lensHeight.toPx(), minDim / 2.2f)
            if (h > 1f) {
                lens(h, (h * 1.8f).coerceAtMost(minDim), depthEffect = true, chromaticAberration = true)
            }
        }
    },
    onDrawSurface = {
        val clear = veil * (1f - 0.65f * LiquidGlassLook.clearing)
        val frost = LiquidGlassLook.frosting
        drawRect(Color.Black.copy(alpha = (clear * (1f - 0.45f * frost)).coerceIn(0.02f, 0.45f)))
        if (frost > 0f) {
            drawRect(Color(0xFF666666).copy(alpha = 0.22f * frost))
        }
        drawRect(tint.copy(alpha = tintAlpha))
    }
)
