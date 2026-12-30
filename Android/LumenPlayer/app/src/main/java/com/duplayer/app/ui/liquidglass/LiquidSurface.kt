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
        blur(blurRadius.toPx() * LiquidGlassLook.blurFactor)
        val h = minOf(lensHeight.toPx(), size.minDimension / 2f)
        lens(h, h * 1.8f, depthEffect = true, chromaticAberration = true)
    },
    onDrawSurface = {
        drawRect(Color.Black.copy(alpha = veil))
        drawRect(tint.copy(alpha = tintAlpha))
    }
)
