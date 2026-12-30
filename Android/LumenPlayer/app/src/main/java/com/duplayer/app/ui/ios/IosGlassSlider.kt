package com.duplayer.app.ui.ios

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.catalog.components.LiquidSlider

/**
 * v3.33：原生 SwiftUI Liquid Glass 风格滑杆（增强水晶透镜通透感）。
 *
 *  - 静止：晶莹白玻璃胶囊滑块，带轻薄镜面边缘；
 *  - 按下：欠阻尼弹簧把滑块吹大成一块高通透液态水晶透镜，
 *    下方轨道在透镜内放大并清晰穿透，边缘呈现定向高光与色散反光；
 *  - 松手：滑块弹回原尺寸，此时才触发 [onValueChangeFinished]。
 */
@Composable
fun IosGlassSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = IosBlue,
    inactiveColor: Color = IosTertiaryFill
) {
    // v3.41：iOS 皮肤 FULL 档改用真玻璃 LiquidSlider（回调与取值范围不变）。
    // 经典播放页也调用本函数，但那里没有 iOS backdrop，会继续走下面的原实现。
    val bd = iosControlBackdrop()
    if (bd != null) {
        // LiquidSlider 没有 finished 回调，用 observe-only 手势保留原松手语义（不消费事件）
        val finishedNow by rememberUpdatedState(onValueChangeFinished)
        val gestureModifier = if (onValueChangeFinished != null) Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do { val event = awaitPointerEvent() } while (event.changes.any { it.pressed })
                finishedNow?.invoke()
            }
        } else Modifier
        LiquidSlider(
            value = { value },
            onValueChange = onValueChange,
            valueRange = valueRange,
            visibilityThreshold = ((valueRange.endInclusive - valueRange.start) / 100f)
                .coerceAtLeast(0.0001f),
            backdrop = bd,
            modifier = modifier.then(gestureModifier)
        )
        return
    }
    val glass = LocalIosGlass.current
    val strength = glass.strength.coerceIn(0f, 1f)

    val rangeNow by rememberUpdatedState(valueRange)
    val onChangeNow by rememberUpdatedState(onValueChange)
    val onFinishedNow by rememberUpdatedState(onValueChangeFinished)

    val start = valueRange.start
    val span = (valueRange.endInclusive - valueRange.start).let { if (it > 0f) it else 1f }
    val externalFrac = ((value - start) / span).coerceIn(0f, 1f)

    var pressed by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableFloatStateOf(0f) }
    val press by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.56f, stiffness = Spring.StiffnessMedium),
        label = "iosGlassSliderPress"
    )

    Box(
        modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 34.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(start + externalFrac * span, valueRange)
                setProgress { target ->
                    val r = rangeNow
                    onChangeNow(target.coerceIn(r.start, r.endInclusive))
                    onFinishedNow?.invoke()
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val half = REST_W.toPx() / 2f
                    fun fracAt(x: Float): Float {
                        val travel = (size.width - 2f * half).coerceAtLeast(1f)
                        return ((x - half) / travel).coerceIn(0f, 1f)
                    }
                    fun emit(f: Float) {
                        val r = rangeNow
                        onChangeNow(r.start + f * (r.endInclusive - r.start))
                    }
                    pressed = true
                    dragFrac = fracAt(down.position.x)
                    emit(dragFrac)
                    drag(down.id) { change ->
                        change.consume()
                        val f = fracAt(change.position.x)
                        if (f != dragFrac) {
                            dragFrac = f
                            emit(f)
                        }
                    }
                    pressed = false
                    onFinishedNow?.invoke()
                }
            }
            .drawBehind {
                val frac = if (pressed) dragFrac else externalFrac
                drawGlassSlider(frac, press, activeColor, inactiveColor, strength)
            }
    )
}

private val REST_W = 28.dp
private val REST_H = 18.dp
private val PRESS_W = 48.dp
private val PRESS_H = 31.dp

private fun DrawScope.drawGlassSlider(
    frac: Float,
    press: Float,
    active: Color,
    inactive: Color,
    strength: Float
) {
    val w = size.width
    val h = size.height
    val cy = h / 2f
    val p = press.coerceIn(0f, 1.25f)
    val pc = press.coerceIn(0f, 1f)

    val restW = REST_W.toPx()
    val thumbW = restW + (PRESS_W.toPx() - restW) * p
    val thumbH = REST_H.toPx() + (PRESS_H.toPx() - REST_H.toPx()) * p
    val half = restW / 2f
    val cx = half + frac * (w - 2f * half)

    // ① 轨道：更细腻的半透明槽 + 发光激活轨
    val trackH = 4.dp.toPx() + 2.2.dp.toPx() * pc
    val trackTop = cy - trackH / 2f
    val trackR = CornerRadius(trackH / 2f, trackH / 2f)
    drawRoundRect(inactive.copy(alpha = 0.58f), Offset(0f, trackTop), Size(w, trackH), trackR)
    drawRoundRect(active, Offset(0f, trackTop), Size(cx.coerceAtLeast(trackH), trackH), trackR)

    val left = cx - thumbW / 2f
    val top = cy - thumbH / 2f
    val corner = CornerRadius(thumbH / 2f, thumbH / 2f)

    // ② 柔和阴影
    val d = 1.dp.toPx()
    for (i in 1..3) {
        drawRoundRect(
            Color.Black.copy(alpha = 0.05f * (1f - 0.45f * pc)),
            Offset(left - i * 0.5f * d, top + i * 1.2f * d),
            Size(thumbW + i * d, thumbH + i * d),
            CornerRadius((thumbH + i * d) / 2f, (thumbH + i * d) / 2f)
        )
    }

    // ③ 水晶凸透镜：按下时清晰放大下方轨道
    if (pc > 0.02f) {
        val thumbPath = Path().apply {
            addRoundRect(RoundRect(left, top, left + thumbW, top + thumbH, corner))
        }
        clipPath(thumbPath) {
            val mh = trackH * (1f + 1.05f * pc)
            val mt = cy - mh / 2f
            val mr = CornerRadius(mh / 2f, mh / 2f)
            drawRoundRect(inactive.copy(alpha = 0.65f), Offset(0f, mt), Size(w, mh), mr)
            drawRoundRect(active, Offset(0f, mt), Size(cx.coerceAtLeast(mh), mh), mr)
        }
    }

    // ④ 高通透玻璃本体：按下后变得极度晶莹清澈（低至 0.13）
    val bodyA = (0.94f - (0.72f + 0.10f * strength) * pc).coerceIn(0.12f, 1f)
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = bodyA),
                Color(0xFFEAF6FF).copy(alpha = bodyA * 0.70f)
            ),
            startY = top,
            endY = top + thumbH
        ),
        topLeft = Offset(left, top),
        size = Size(thumbW, thumbH),
        cornerRadius = corner
    )

    // ⑤ 顶部镜面弯月高光 + 底部光学色散焦散
    val hiH = thumbH * 0.15f
    drawRoundRect(
        Color.White.copy(alpha = 0.65f * (0.35f + 0.65f * pc)),
        Offset(left + thumbW * 0.14f, top + thumbH * 0.09f),
        Size(thumbW * 0.72f, hiH),
        CornerRadius(hiH / 2f, hiH / 2f)
    )
    if (pc > 0.02f) {
        val loH = thumbH * 0.12f
        drawRoundRect(
            active.copy(alpha = 0.34f * pc),
            Offset(left + thumbW * 0.12f, top + thumbH * 0.77f),
            Size(thumbW * 0.76f, loH),
            CornerRadius(loH / 2f, loH / 2f)
        )
    }

    // ⑥ 定向镜面玻璃描边
    drawRoundRect(
        brush = Brush.linearGradient(
            listOf(
                Color.White.copy(alpha = 0.45f + 0.48f * pc),
                Color(0xFFC2E4FF).copy(alpha = 0.18f + 0.25f * pc),
                Color.White.copy(alpha = 0.32f + 0.36f * pc)
            ),
            start = Offset(left, top),
            end = Offset(left + thumbW, top + thumbH)
        ),
        topLeft = Offset(left, top),
        size = Size(thumbW, thumbH),
        cornerRadius = corner,
        style = Stroke(width = (1.dp + 0.3.dp * pc).toPx())
    )
}
