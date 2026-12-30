package com.duplayer.app.ui.glass

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.staticCompositionLocalOf
import com.kyant.backdrop.Backdrop
import com.duplayer.app.ui.liquidglass.liquidSurface
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class GlassRole(val corner: Dp, val edgeBand: Dp) {
    Bar(16.dp, 10.dp),
    Capsule(999.dp, 8.dp),
    Nav(0.dp, 10.dp),
    Sheet(20.dp, 12.dp)
}

/**
 * v3.33 极致通透反相关 tint：intensity 越高，白雾越接近 0，让背景内容与色彩自然穿透，
 * 杜绝厚重灰白雾感，同时依靠高光边缘与折射环带维持清晰边界。
 */
private fun tintAlpha(intensity: Float): Float =
    0.095f + (0.015f - 0.095f) * intensity.coerceIn(0f, 1f)

internal fun shapeOf(role: GlassRole): Shape = when (role) {
    GlassRole.Capsule -> RoundedCornerShape(percent = 50)
    else -> RoundedCornerShape(role.corner)
}

/** SwiftUI Liquid Glass 标志性的定向高光描边（左上镜面亮边 → 中部通透 → 右下二次反光） */
private fun specularBorderBrush(intensity: Float): Brush {
    val t = intensity.coerceIn(0f, 1f)
    return Brush.linearGradient(
        colorStops = arrayOf(
            0.00f to Color.White.copy(alpha = 0.42f + 0.30f * t),
            0.28f to Color(0xFFD6ECFF).copy(alpha = 0.16f + 0.12f * t),
            0.55f to Color.White.copy(alpha = 0.06f + 0.05f * t),
            0.82f to Color(0xFFB5D8FF).copy(alpha = 0.14f + 0.10f * t),
            1.00f to Color.White.copy(alpha = 0.28f + 0.20f * t)
        )
    )
}

/**
 * iOS 27 液态玻璃浮层（外层包裹，内容在独立 Box）。
 * - SYSTEM：只把 content 放进 Box，零绘制、零 modifier，像素级零漂移。
 * - LIQUID：超通透 GPU 磨砂底（独立层，不糊文字）+ 锐利折射环带 + 镜面定向描边 + 冻结高光。
 */
@Composable
fun GlassSurface(
    role: GlassRole,
    modifier: Modifier = Modifier,
    /** 仅 SYSTEM 分支应用的原始 Modifier，保证 OFF 时像素级还原 */
    systemModifier: Modifier = Modifier,
    shape: Shape = shapeOf(role),
    content: @Composable BoxScope.() -> Unit
) {
    val classic = classicGlass(shape)
    if (classic != null) {
        Box(modifier.then(classic), content = content)
        return
    }
    val ctx = LocalContext.current
    val store = remember(ctx) { GlassStore(ctx) }
    val cfg by store.config.collectAsState(initial = GlassConfig())

    if (cfg.mode == GlassMode.SYSTEM) {
        Box(modifier.then(systemModifier), content = content)
        return
    }

    val tier = GlassCapabilities.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val highlightAngle by animateFloatAsState(
        targetValue = if (pressed) GlassHighlight.PRESSED_ANGLE else GlassHighlight.REST_ANGLE,
        animationSpec = spring(
            dampingRatio = GlassHighlight.SPRING_DAMPING,
            stiffness = Spring.StiffnessMedium
        ), label = "glassHighlight"
    )
    val intensity = cfg.intensity
    val bandPx = with(LocalDensity.current) { role.edgeBand.toPx() }
    val radiusPx = with(LocalDensity.current) { role.corner.toPx() }
    val blurPx = with(LocalDensity.current) {
        (if (tier == GlassTier.FULL) 22.dp else 16.dp).toPx()
    }
    // v3.34：真实背景采样 + AGSL 边缘折射；不可用时自动回落到原来的 GPU 磨砂
    val sampler = LocalBackdropSampler.current
    val lensOn = sampler != null && tier == GlassTier.FULL &&
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
    var lensEffect by remember(sampler) { mutableStateOf<RenderEffect?>(null) }
    var lensKey by remember(sampler) { mutableStateOf("") }
    val layoutDir = LocalLayoutDirection.current
    val lensModifier = if (lensOn && sampler != null) Modifier.onGloballyPositioned { c ->
        val o = c.positionInRoot()
        val key = "${c.size.width}x${c.size.height}@${o.x.toInt()},${o.y.toInt()}"
        if (key != lensKey) {
            lensKey = key
            lensEffect = runCatching {
                EdgeLensShader.createLens(sampler, c.size.width.toFloat(), c.size.height.toFloat(),
                    radiusPx, bandPx, intensity, o.x, o.y)?.asComposeRenderEffect()
            }.getOrNull()
        }
    } else Modifier

    Box(modifier.then(lensModifier)) {
        // ① 超轻磨砂基底：独立的 GPU 模糊层，降低不透明度让背景更通透，绝不糊内容/文字/视频帧
        if (tier != GlassTier.TINT) {
            val capturing = sampler?.capturing == true
            Box(
                Modifier.matchParentSize()
                    .clip(shape)
                    .graphicsLayer {
                        // 采样期间玻璃层不画自己，避免抓屏自反馈
                        renderEffect = if (capturing) null
                            else if (lensEffect != null && sampler?.isAvailable() == true) lensEffect
                            else GlassCapabilities.blurRenderEffect(blurPx)
                        alpha = if (lensEffect != null && !capturing) 0.92f
                            else (0.62f - 0.18f * intensity).coerceIn(0.38f, 0.65f)
                    }
                    .drawBehind {
                        if (!capturing) drawFrosted(this, size.width, size.height, intensity)
                    }
            )
        }
        // ② 锐利层：水晶通透内芯 + 边缘折射环带 + 定向镜面描边 + 上下缘冻结高光
        Box(
            Modifier.matchParentSize()
                .clip(shape)
                .drawBehind {
                    if (sampler?.capturing != true) {
                        drawGlassLayers(this, size.width, size.height,
                            tier, intensity, highlightAngle, bandPx, shape, layoutDir)
                    }
                }
        )
        content()
    }
}

/**
 * 直接挂在既有组件 Modifier 链上的一行式玻璃扩展（用于把材质扩展到
 * 设置页 / 首页 / 播放器内部）。SYSTEM 时返回 **同一个 Modifier 对象**，
 * 不新增任何节点或绘制，OFF 像素零漂移；ON 时只用 drawBehind，不糊文字。
 */
@Composable
fun Modifier.liquidGlass(role: GlassRole, shape: Shape = shapeOf(role)): Modifier {
    val classic = classicGlass(shape)
    if (classic != null) return this.then(classic)
    val ctx = LocalContext.current
    val store = remember(ctx) { GlassStore(ctx) }
    val cfg by store.config.collectAsState(initial = GlassConfig())
    val intensity = cfg.intensity
    val tier = GlassCapabilities.current
    val bandPx = with(LocalDensity.current) { role.edgeBand.toPx() }
    val sampler = LocalBackdropSampler.current
    val layoutDir = LocalLayoutDirection.current
    return if (cfg.mode == GlassMode.SYSTEM) this
    else this
        .clip(shape)
        .drawBehind {
            // 采样真实背景时玻璃层不画自己，避免抓屏自反馈
            if (sampler?.capturing != true) {
                drawGlassLayers(this, size.width, size.height,
                    tier, intensity, GlassHighlight.REST_ANGLE, bandPx, shape, layoutDir)
            }
        }
}

/** v3.33 水晶通透多层材质：超薄渐变底 + 反相关 tint + 微妙光学色度 + 边缘折射环带 + 冻结高光 */
private fun drawGlassLayers(
    d: DrawScope, w: Float, h: Float, tier: GlassTier,
    intensity: Float, angle: Float, bandPx: Float, shape: Shape,
    layoutDirection: androidx.compose.ui.unit.LayoutDirection
) {
    with(d) {
        val clear = intensity.coerceIn(0f, 1f)
        // ① 超轻环境光穿透梯度（高通透时中心几乎完全透明）
        drawRect(
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.095f - 0.035f * clear),
                    Color(0xFFA8DCFF).copy(alpha = 0.035f * (1f - 0.65f * clear)),
                    Color.White.copy(alpha = 0.015f)
                ), startY = 0f, endY = h
            )
        )
        // ② 反相关极薄白雾，保证清晰通透
        drawRect(Color.White.copy(alpha = tintAlpha(clear)))
        // ③ 微妙光学折射色度层（仅极低透明度，避免浑浊）
        if (tier != GlassTier.TINT) {
            drawRect(
                Color(0xFFD6EEFF).copy(alpha = 0.022f + 0.018f * clear)
            )
        }
        // ④ 边缘折射环带 + 微量棱镜色散
        drawEdgeBand(w, h, bandPx, clear, tier == GlassTier.FULL)
        // ⑤ 定向镜面描边（并入本层，采样期间随玻璃一起跳过，避免自反馈）
        drawOutline(
            shape.createOutline(size, layoutDirection, this),
            brush = specularBorderBrush(clear),
            style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx())
        )
        // ⑥ 上下缘镜面高光带
        drawEdgeHighlights(
            w, h, 1.dp.toPx(),
            Color.White.copy(alpha = 0.58f + 0.24f * clear),
            Color.White.copy(alpha = 0.14f + 0.10f * clear),
            angle, grain = tier == GlassTier.FULL
        )
    }
}

/** GPU 模糊前的轻薄磨砂色晕：降低不透明度以保留背景通透感 */
private fun drawFrosted(d: DrawScope, w: Float, h: Float, intensity: Float) {
    with(d) {
        val k = 1f - 0.35f * intensity.coerceIn(0f, 1f)
        drawRect(
            Brush.linearGradient(
                listOf(
                    Color.White.copy(alpha = 0.11f * k),
                    Color(0xFF8FD7FF).copy(alpha = 0.09f * k),
                    Color(0xFFB79BFF).copy(alpha = 0.07f * k),
                    Color.White.copy(alpha = 0.03f * k)
                ), start = Offset(0f, 0f), end = Offset(w, h)
            )
        )
        drawGrain(w, h, 0.010f)
    }
}

/** 边缘折射环带：只在 8~12dp 环带内弯折，中间区域完全通透；棱镜色散仅出现在细边缘内 */
private fun DrawScope.drawEdgeBand(
    w: Float, h: Float, bandPx: Float, intensity: Float, chromaOn: Boolean
) {
    val band = bandPx.coerceIn(8f, 44f)
    val edge = Color.White.copy(alpha = 0.11f + 0.16f * intensity)
    drawRect(Brush.verticalGradient(listOf(edge, Color.Transparent), 0f, band),
        size = Size(w, band))
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, edge.copy(alpha = edge.alpha * 0.72f)), h - band, h),
        topLeft = Offset(0f, h - band), size = Size(w, band))
    drawRect(Brush.horizontalGradient(listOf(edge.copy(alpha = edge.alpha * 0.85f), Color.Transparent), 0f, band),
        size = Size(band, h))
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, edge.copy(alpha = edge.alpha * 0.65f)), w - band, w),
        topLeft = Offset(w - band, 0f), size = Size(band, h))
    if (chromaOn) {
        // 棱镜色散：极细的暖粉/冰蓝边缘折射光晕
        val ca = 0.028f * intensity
        drawRect(Brush.verticalGradient(
            listOf(Color(0xFFFF7AA8).copy(alpha = ca), Color.Transparent), 0f, band * 0.45f),
            size = Size(w, band * 0.45f))
        drawRect(Brush.verticalGradient(
            listOf(Color.Transparent, Color(0xFF6EC6FF).copy(alpha = ca)), h - band * 0.45f, h),
            topLeft = Offset(0f, h - band * 0.45f), size = Size(w, band * 0.45f))
    }
}

/** 上下缘两条收敛高光带，垂直光角、角度冻结中点；按下仅偏 3~5° */
private fun DrawScope.drawEdgeHighlights(
    w: Float, h: Float, sw: Float,
    top: Color, bottom: Color, angle: Float, grain: Boolean
) {
    val tilt = (angle / 90f) * sw * 2f
    drawLine(top, Offset(0f, sw), Offset(w, sw + tilt), sw)
    drawLine(bottom, Offset(0f, h - sw), Offset(w, h - sw - tilt), sw)
    if (grain) drawGrain(w, h, 0.010f)
}

/**
 * 噪点笔刷：一次性生成 64×64 的确定性噪点位图并做 REPEAT 平铺。
 */
private val grainBrush: ShaderBrush by lazy {
    val n = 64
    val px = IntArray(n * n) { i ->
        val v = ((i * 13 + (i / n) * 7) and 15)
        android.graphics.Color.argb((6 + v).coerceAtMost(20), 255, 255, 255)
    }
    val bmp = android.graphics.Bitmap.createBitmap(
        px, n, n, android.graphics.Bitmap.Config.ARGB_8888
    )
    ShaderBrush(
        android.graphics.BitmapShader(
            bmp,
            android.graphics.Shader.TileMode.REPEAT,
            android.graphics.Shader.TileMode.REPEAT
        )
    )
}

/** 1% 细腻噪点：防 8bit 渐变 banding；确定性伪随机，静默态零重绘 */
private fun DrawScope.drawGrain(w: Float, h: Float, base: Float) {
    drawRect(
        brush = grainBrush,
        topLeft = Offset(0f, 0f),
        size = Size(w, h),
        alpha = (base * 4f).coerceIn(0f, 1f)
    )
}

/** 经典皮肤的采样源（绝不包含玻璃自身的那一层）；null = 沿用旧绘制。 */
val LocalClassicBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/** 开关打开、设备支持且当前屏幕提供了采样源时返回真玻璃 Modifier。 */
@Composable
fun classicGlass(shape: Shape, source: Backdrop? = LocalClassicBackdrop.current): Modifier? {
    val backdrop = source ?: return null
    val rounded = shape as? CornerBasedShape ?: return null
    val ctx = LocalContext.current
    val store = remember(ctx) { GlassStore(ctx) }
    val cfg by store.config.collectAsState(initial = GlassConfig())
    if (cfg.mode == GlassMode.SYSTEM || GlassCapabilities.current == GlassTier.TINT) return null
    return Modifier.liquidSurface(backdrop, rounded).clip(rounded)
}
