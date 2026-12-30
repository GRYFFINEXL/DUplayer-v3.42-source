package com.duplayer.app.ui.glass

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 玻璃背后的内容源。用 RenderNode 显示列表（GraphicsLayer）而不是位图截图：
 * 与当前帧同步、没有软件重绘。只能录制玻璃「下面」的内容，不能包含玻璃自身。
 */
class GlassBackdrop(val layer: GraphicsLayer, val blur: Boolean = false) {
    var origin by mutableStateOf(Offset.Zero)
    var ready by mutableStateOf(false)
}

val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

/** 把 [paint] 画进背景层并上屏；节点的子内容照常绘制在其上。 */
fun Modifier.glassSource(backdrop: GlassBackdrop, paint: DrawScope.() -> Unit): Modifier = this
    .onGloballyPositioned { backdrop.origin = it.positionInRoot(); backdrop.ready = true }
    .drawWithContent {
        backdrop.layer.record { paint() }
        drawLayer(backdrop.layer)
        drawContent()
    }

/** 把背景 [paint] 与本节点的子内容一起录进背景层，供悬浮在其上的玻璃折射。玻璃不能放在本节点内部。 */
fun Modifier.glassContentSource(backdrop: GlassBackdrop, paint: DrawScope.() -> Unit): Modifier = this
    .onGloballyPositioned { backdrop.origin = it.positionInRoot(); backdrop.ready = true }
    .drawWithContent {
        backdrop.layer.record {
            paint()
            this@drawWithContent.drawContent()
        }
        drawLayer(backdrop.layer)
    }

private const val LENS_AGSL = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float bend;
uniform float2 light;

half4 main(float2 p) {
    float2 h = size * 0.5;
    float2 q = abs(p - h) - (h - float2(radius));
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
    float2 n = (q.x > 0.0 && q.y > 0.0) ? normalize(q)
        : (q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
    n *= sign(p - h);
    float t = clamp(1.0 + d / band, 0.0, 1.0);
    half4 c = content.eval(p - n * (t * t * bend));
    float2 l = normalize(light - h + float2(0.001));
    float rim = smoothstep(-band * 0.3, 0.0, d);
    float facing = dot(n, l);
    float spec = rim * (pow(max(facing, 0.0), 3.0) * 0.45 + pow(max(-facing, 0.0), 3.0) * 0.18);
    return half4(min(c.rgb + half3(spec), half3(1.0)), c.a);
}
"""

/** 手指位置与按压量。 */
class GlassTouch {
    var position by mutableStateOf(Offset.Unspecified)
    val press = Animatable(0f)
}

@Composable
fun rememberGlassTouch(): GlassTouch = remember { GlassTouch() }

/**
 * 只旁观指针事件（Initial 阶段、不消费），不影响原有点击和滚动。
 * [squash] 仅给按钮类小控件开启。
 */
@Composable
fun Modifier.liquidTouch(touch: GlassTouch, enabled: Boolean, squash: Boolean = false): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val scaled = if (squash) graphicsLayer {
        val s = 1f - 0.045f * touch.press.value
        scaleX = s
        scaleY = s
    } else this
    return scaled
        .pointerInput(touch) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touch.position = down.position
                scope.launch { touch.press.animateTo(1f, spring(stiffness = Spring.StiffnessMedium)) }
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pointer = event.changes.firstOrNull { it.pressed }
                    if (pointer != null) touch.position = pointer.position
                } while (pointer != null)
                scope.launch {
                    touch.press.animateTo(0f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow))
                }
            }
        }
        .drawWithContent {
            drawContent()
            val p = touch.position
            val amount = touch.press.value.coerceIn(0f, 1f)
            if (amount > 0.01f && p != Offset.Unspecified) {
                drawRect(
                    Brush.radialGradient(
                        listOf(Color.White.copy(alpha = 0.16f * amount), Color.Transparent),
                        center = p, radius = maxOf(size.minDimension * 1.1f, 1f)
                    )
                )
            }
        }
}

/** 折射背景层（API 33+）。放在玻璃控件内部最底层，前景文字不受影响。 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
fun Modifier.liquidLens(
    backdrop: GlassBackdrop, touch: GlassTouch,
    cornerPx: Float, bandPx: Float, strength: Float
): Modifier {
    val layer = rememberGraphicsLayer()
    val shader = remember { runCatching { RuntimeShader(LENS_AGSL) }.getOrNull() } ?: return this
    var origin by remember { mutableStateOf(Offset.Zero) }
    return this
        .onGloballyPositioned { origin = it.positionInRoot() }
        .drawWithContent {
            if (backdrop.ready && size.minDimension >= 1f) {
                val half = size.minDimension / 2f
                val band = bandPx.coerceAtMost(half)
                // 静止时光源在左上方；按压时移向手指
                val rest = Offset(size.width * 0.15f, -size.height)
                val p = touch.position
                val light = if (p == Offset.Unspecified) rest
                    else rest + (p - rest) * touch.press.value.coerceIn(0f, 1f)
                shader.setFloatUniform("size", size.width, size.height)
                shader.setFloatUniform("radius", cornerPx.coerceAtMost(half))
                shader.setFloatUniform("band", band)
                shader.setFloatUniform("bend", band * strength.coerceIn(0f, 1f))
                shader.setFloatUniform("light", light.x, light.y)
                // RenderEffect 创建时固化 uniform，因此每次绘制都重新创建
                val lens = RenderEffect.createRuntimeShaderEffect(shader, "content")
                // 背后是文字/缩略图时先做高斯模糊，保证前景可读
                val effect = if (!backdrop.blur) lens else RenderEffect.createChainEffect(
                    lens, RenderEffect.createBlurEffect(6.dp.toPx(), 6.dp.toPx(), Shader.TileMode.CLAMP)
                )
                layer.renderEffect = effect.asComposeRenderEffect()
                val shift = backdrop.origin - origin
                layer.record { translate(shift.x, shift.y) { drawLayer(backdrop.layer) } }
                drawLayer(layer)
                if (backdrop.blur) drawRect(Color(0x4D04060D))
            }
            drawContent()
        }
}
