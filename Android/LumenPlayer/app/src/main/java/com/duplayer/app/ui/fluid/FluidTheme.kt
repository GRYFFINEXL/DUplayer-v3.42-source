package com.duplayer.app.ui.fluid

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.ui.rememberLoopClock
import kotlin.math.cos
import kotlin.math.sin

/**
 * 「虚幻流体」设计系统（v3.7 第三套界面）。
 *
 * 与经典 / NEO 的关系：**并列的呈现层**，共用同一个 [com.duplayer.app.player.VlcEngine]、
 * [com.duplayer.app.data.SettingsStore] 与 PlayerViewModel，不改任何播放逻辑。
 *
 * 视觉三个支点（对应需求）：
 * 1. **流体光效**：底色是缓慢游走的虹彩光团（Canvas 里 3 个径向渐变，单个时钟驱动），
 *    点按/拖动时沿手指方向扫过一道高光（specular sweep）；
 * 2. **立体反馈**：所有可点元素按下时绕 X/Y 轴倾斜 + 轻微收缩 + 高光偏移，
 *    松手用 spring 回弹，形成"按下去"的物理感；
 * 3. **动态转动**：环形刻度盘、胶囊轨道、音频舞台的虹彩光环持续自转（同一份时钟，无额外开销）。
 *
 * 性能红线（与 AGENTS.md §10.2 一致）：只有 `rememberLoopClock` 一份时钟，
 * 动画值只在 draw lambda / graphicsLayer lambda 里读，不新建依赖、不做全屏模糊。
 */
object Fluid {
    val Ink = Color(0xFF07070A)
    val Deep = Color(0xFF0B0C12)
    val GlassTop = Color(0xFF191A24)
    val GlassBottom = Color(0xFF0A0B10)
    val Text = Color(0xFFF3F4F7)
    val Dim = Color(0xFF8B90A0)
    val Faint = Color(0xFF4A4E5C)
    val IrisA = Color(0xFF8B6BFF)   // 紫
    val IrisB = Color(0xFF3EE8DC)   // 青
    val IrisC = Color(0xFFD8FF63)   // 柠檬
    val Ember = Color(0xFFFF7A45)   // 热橙（进度 / 强调）
    val Mono = FontFamily.Monospace
    val Display = FontFamily.SansSerif
}

/** 虹彩扫掠渐变（环形）。 */
fun fluidIrisSweep(): Brush = Brush.sweepGradient(
    0f to Fluid.IrisA, 0.34f to Fluid.IrisB, 0.68f to Fluid.IrisC, 1f to Fluid.IrisA
)

/** 虹彩线性渐变（用于进度条 / 强调线）。 */
fun fluidIrisLine(): Brush = Brush.linearGradient(
    listOf(Fluid.IrisA, Fluid.IrisB, Fluid.IrisC)
)

/** 玻璃面板底色：上亮下暗，模拟一层液膜。 */
fun fluidGlass(alpha: Float = 1f): Brush = Brush.verticalGradient(
    listOf(
        Fluid.GlassTop.copy(alpha = 0.96f * alpha),
        Fluid.GlassBottom.copy(alpha = 0.98f * alpha)
    )
)

// ---------------- 底部流体背景 ----------------

/**
 * 全屏流体背景：3 个缓慢游走的虹彩光团 + 竖向暗角 + 极细横向纹理。
 * 只在 Canvas 内读时钟，绘制成本是固定的几次渐变填充。
 */
@Composable
fun FluidBackdrop(
    modifier: Modifier = Modifier,
    clock: State<Long> = rememberLoopClock(fps = 12, label = "fluidbg"),
    intensity: Float = 1f
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val t = clock.value / 1000f
        // 底色
        drawRect(
            Brush.verticalGradient(
                listOf(Color(0xFF0A0A10), Fluid.Ink, Color(0xFF05050A)),
                startY = 0f, endY = h
            )
        )
        // 三个光团（Lissajous 缓慢移动，周期 20~30s，观感是"液体在呼吸"）
        blob(
            center = Offset(
                w * (0.24f + 0.10f * sin(t * 0.21f)),
                h * (0.20f + 0.06f * cos(t * 0.17f))
            ),
            radius = w * 0.85f,
            color = Fluid.IrisA,
            alpha = 0.22f * intensity
        )
        blob(
            center = Offset(
                w * (0.80f + 0.08f * cos(t * 0.15f)),
                h * (0.42f + 0.07f * sin(t * 0.19f))
            ),
            radius = w * 0.75f,
            color = Fluid.IrisB,
            alpha = 0.15f * intensity
        )
        blob(
            center = Offset(
                w * (0.40f + 0.14f * sin(t * 0.12f + 1.6f)),
                h * (0.86f + 0.05f * cos(t * 0.23f))
            ),
            radius = w * 0.70f,
            color = Fluid.Ember,
            alpha = 0.10f * intensity
        )
        // 极细横向纹理（32dp 一条，透明度极低，只是为了让大片黑不死板）
        val step = 26.dp.toPx()
        var y = 0f
        while (y < h) {
            drawLine(Color.White.copy(0.018f), Offset(0f, y), Offset(w, y), 1f)
            y += step
        }
        // 上下暗角
        drawRect(
            Brush.verticalGradient(
                listOf(Color.Black.copy(0.55f), Color.Transparent, Color.Transparent, Color.Black.copy(0.6f)),
                startY = 0f, endY = h
            )
        )
    }
}

private fun DrawScope.blob(center: Offset, radius: Float, color: Color, alpha: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(color.copy(alpha), color.copy(alpha * 0.35f), Color.Transparent),
            center = center,
            radius = radius
        ),
        radius = radius,
        center = center
    )
}

// ---------------- 立体反馈 ----------------

/**
 * 按下时的立体反馈：绕 Y 轴微转 + 轻微收缩。
 * 只在 pressed 变化时跑一次 spring，不占常驻时钟。
 */
@Composable
fun Modifier.fluidTilt(
    pressed: Boolean,
    maxDeg: Float = 6f,
    targetScale: Float = 0.972f
): Modifier {
    val deg by animateFloatAsState(
        if (pressed) maxDeg else 0f,
        spring(dampingRatio = 0.42f, stiffness = Spring.StiffnessMediumLow),
        label = "fluidTiltDeg"
    )
    val sc by animateFloatAsState(
        if (pressed) targetScale else 1f,
        spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium),
        label = "fluidTiltScale"
    )
    val density = androidx.compose.ui.platform.LocalDensity.current
    return this.graphicsLayer {
        rotationY = deg
        rotationX = -deg * 0.55f
        scaleX = sc
        scaleY = sc
        cameraDistance = 14f * density.density
    }
}

/** 手指位置无关的扫光：按下时一道高光从左扫到右（pressProgress 0→1）。 */
@Composable
fun fluidSweepOverlay(pressed: Boolean, radius: Dp = 24.dp, strength: Float = 0.16f): Modifier {
    val p by animateFloatAsState(
        if (pressed) 1f else 0f,
        spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessLow),
        label = "fluidSweep"
    )
    return Modifier.graphicsLayer { alpha = p }.clip(RoundedCornerShape(radius)).background(
        Brush.linearGradient(
            colors = listOf(
                Color.Transparent,
                Fluid.IrisB.copy(strength),
                Color.White.copy(strength * 0.7f),
                Color.Transparent
            ),
            start = Offset(0f, 0f),
            end = Offset(900f, 220f)
        )
    )
}

/**
 * 可点玻璃卡片：立体按下 + 扫光 + 玻璃底。
 */
@Composable
fun FluidPressCard(
    modifier: Modifier = Modifier,
    radius: Dp = 24.dp,
    glow: Color? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Box(
        modifier
            .fluidTilt(pressed)
            .clip(RoundedCornerShape(radius))
            .background(fluidGlass())
            .border(
                1.dp,
                Brush.verticalGradient(
                    listOf(Color.White.copy(0.16f), Color.White.copy(0.03f))
                ),
                RoundedCornerShape(radius)
            )
            .then(if (glow != null) Modifier.fluidGlowRing(glow, radius) else Modifier)
            .combinedClickableCompat(enabled, src, onClick, onLongClick)
    ) {
        Column(Modifier.fillMaxWidth(), content = content)
        // 顶部高光：像液体表面的一层反射
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .padding(horizontal = radius)
                .background(
                    Brush.horizontalGradient(
                        listOf(Color.Transparent, Color.White.copy(0.35f), Color.Transparent)
                    )
                )
        )
        if (pressed) Box(Modifier.matchParentSize().then(fluidSweepOverlay(true, radius)))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.combinedClickableCompat(
    enabled: Boolean,
    source: MutableInteractionSource,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?
): Modifier {
    if (onLongClick == null) {
        return this.clickable(
            interactionSource = source,
            indication = null,
            enabled = enabled,
            onClick = onClick
        )
    }
    return this.combinedClickable(
        enabled = enabled,
        onLongClick = onLongClick,
        onClick = onClick
    )
}

/** 外圈光晕：用两层描边模拟，不产生模糊图层开销。 */
fun Modifier.fluidGlowRing(color: Color, radius: Dp): Modifier = this
    .border(1.dp, color.copy(0.42f), RoundedCornerShape(radius))
    .padding(1.dp)
    .border(1.dp, color.copy(0.14f), RoundedCornerShape(radius))

// ---------------- 转动元素 ----------------

/**
 * 虹彩刻度盘：外圈扫掠弧自转 + 12 根刻度 + 轨道点。
 * [progress] 用来画"已播/未播"两段弧（传 0..1）。
 */
@Composable
fun FluidDial(
    modifier: Modifier = Modifier,
    clock: State<Long> = rememberLoopClock(fps = 15, label = "fluiddial"),
    progress: Float = 0f,
    spinning: Boolean = true,
    strokeWidth: Dp = 3.dp
) {
    Canvas(modifier) {
        val r = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        val sw = strokeWidth.toPx()
        // 轨道
        drawCircle(Color.White.copy(0.07f), radius = r - sw, center = center, style = Stroke(sw))
        // 已播放段
        if (progress > 0f) {
            drawArc(
                brush = fluidIrisLine(),
                startAngle = -90f,
                sweepAngle = 360f * progress.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(center.x - r + sw, center.y - r + sw),
                size = Size((r - sw) * 2, (r - sw) * 2),
                style = Stroke(sw, cap = StrokeCap.Round)
            )
        }
        // 自转扫掠弧
        val phase = if (spinning) (clock.value % 9000L) / 9000f else 0f
        rotate(degrees = phase * 360f, pivot = center) {
            drawArc(
                brush = fluidIrisSweep(),
                startAngle = 0f,
                sweepAngle = 88f,
                useCenter = false,
                topLeft = Offset(center.x - r + sw, center.y - r + sw),
                size = Size((r - sw) * 2, (r - sw) * 2),
                style = Stroke(sw * 1.35f, cap = StrokeCap.Round)
            )
            // 弧头亮点
            val a = Math.toRadians(88.0).toFloat()
            val head = Offset(
                center.x + (r - sw) * cos(a),
                center.y + (r - sw) * sin(a)
            )
            drawCircle(Color.White.copy(0.85f), radius = sw * 1.1f, center = head)
        }
        // 刻度
        for (i in 0 until 24) {
            val ang = Math.toRadians((i * 15).toDouble()).toFloat()
            val inner = r - sw * 4.2f
            val outer = r - sw * 2.6f
            val c = if (i % 6 == 0) Color.White.copy(0.22f) else Color.White.copy(0.08f)
            drawLine(
                c,
                Offset(center.x + inner * cos(ang), center.y + inner * sin(ang)),
                Offset(center.x + outer * cos(ang), center.y + outer * sin(ang)),
                strokeWidth = if (i % 6 == 0) 2f else 1f
            )
        }
    }
}

/** 自转的液面波纹（音频舞台底部）：三层正弦波，同色不同相位。 */
@Composable
fun FluidWaves(
    modifier: Modifier = Modifier,
    clock: State<Long> = rememberLoopClock(fps = 15, label = "fluidwave"),
    amplitude: Float = 1f
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val t = clock.value / 1000f
        val layers = listOf(
            Triple(Fluid.IrisB.copy(0.30f), 1.00f, 0.0f),
            Triple(Fluid.IrisA.copy(0.24f), 0.72f, 1.4f),
            Triple(Fluid.Ember.copy(0.16f), 0.52f, 2.7f)
        )
        layers.forEachIndexed { idx, (color, k, phase) ->
            val path = Path()
            val baseY = h * (0.52f + idx * 0.06f)
            val amp = h * 0.10f * k * amplitude
            val freq = 1.6f + idx * 0.5f
            path.moveTo(0f, baseY)
            var x = 0f
            while (x <= w) {
                val y = baseY + sin((x / w) * Math.PI.toFloat() * freq + t * (1.1f + idx * 0.25f) + phase) * amp
                path.lineTo(x, y)
                x += 6f
            }
            path.lineTo(w, h)
            path.lineTo(0f, h)
            path.close()
            drawPath(path, Brush.verticalGradient(listOf(color, Color.Transparent), startY = baseY - amp, endY = h))
        }
    }
}

// ---------------- 基础控件 ----------------

@Composable
fun FluidLabel(text: String, color: Color = Fluid.Dim, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        color = color,
        fontSize = 9.sp,
        fontFamily = Fluid.Mono,
        letterSpacing = 1.6.sp,
        maxLines = 1,
        modifier = modifier
    )
}

@Composable
fun FluidTitle(text: String, size: Int = 24, modifier: Modifier = Modifier, color: Color = Fluid.Text) {
    Text(
        text,
        color = color,
        fontSize = size.sp,
        fontFamily = Fluid.Display,
        fontWeight = FontWeight.Black,
        letterSpacing = (-0.4).sp,
        lineHeight = (size * 1.06f).sp,
        modifier = modifier
    )
}

@Composable
fun FluidHair(color: Color = Color.White.copy(0.08f), modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(color))
}

@Composable
fun FluidTag(text: String, tint: Color = Fluid.IrisB, filled: Boolean = false, modifier: Modifier = Modifier) {
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(if (filled) tint.copy(0.16f) else Color.White.copy(0.04f))
            .border(1.dp, tint.copy(if (filled) 0.42f else 0.18f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text, color = if (filled) tint else Fluid.Dim, fontSize = 9.sp,
            fontFamily = Fluid.Mono, letterSpacing = 0.8.sp, maxLines = 1)
    }
}

/** 胶囊按钮（主要动作）：虹彩底 + 立体按下。 */
@Composable
fun FluidPrimaryPill(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    onClick: () -> Unit
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Row(
        modifier
            .fluidTilt(pressed, maxDeg = 5f)
            .clip(RoundedCornerShape(50))
            .background(fluidIrisLine())
            .clickable(interactionSource = src, indication = null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(icon, null, tint = Fluid.Ink, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
        }
        Text(text, color = Fluid.Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            fontFamily = Fluid.Display, maxLines = 1)
    }
}

/** 幽灵胶囊（次要动作）：玻璃底 + 描边。 */
@Composable
fun FluidGhostPill(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    onClick: () -> Unit
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Row(
        modifier
            .fluidTilt(pressed, maxDeg = 5f)
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(0.05f))
            .border(1.dp, Color.White.copy(0.14f), RoundedCornerShape(50))
            .clickable(interactionSource = src, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(icon, null, tint = Fluid.Text.copy(0.9f), modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, color = Fluid.Text.copy(0.9f), fontSize = 11.sp, maxLines = 1)
    }
}

/** 圆形图标键（玻璃 + 立体按下）。 */
@Composable
fun FluidIconOrb(
    icon: ImageVector,
    contentDescription: String?,
    size: Dp = 40.dp,
    tint: Color = Fluid.Text,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Box(
        Modifier
            .size(size)
            .fluidTilt(pressed, maxDeg = 8f, targetScale = 0.9f)
            .clip(RoundedCornerShape(50))
            .background(if (active) fluidIrisLine() else fluidGlass())
            .border(1.dp, Color.White.copy(if (active) 0.5f else 0.12f), RoundedCornerShape(50))
            .clickable(interactionSource = src, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription, tint = if (active) Fluid.Ink else tint,
            modifier = Modifier.size(size * 0.42f))
    }
}

/** 液态开关：胶囊轨道 + 发光滑块。 */
@Composable
fun FluidSwitch(
    checked: Boolean,
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit
) {
    val t by animateFloatAsState(
        if (checked) 1f else 0f,
        spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow),
        label = "fluidSwitch"
    )
    Box(
        modifier
            .width(52.dp)
            .height(30.dp)
            .clip(RoundedCornerShape(50))
            .background(
                if (checked) fluidIrisLine()
                else Brush.horizontalGradient(listOf(Color.White.copy(0.10f), Color.White.copy(0.06f)))
            )
            .border(1.dp, Color.White.copy(0.12f), RoundedCornerShape(50))
            .clickable { onChange(!checked) }
            .padding(3.dp)
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .aspectRatio(1f)
                .graphicsLayer { translationX = t * (52.dp.toPx() - 30.dp.toPx()) }
                .clip(RoundedCornerShape(50))
                .background(if (checked) Fluid.Ink else Color(0xFF3A3D4A))
        )
    }
}

/** 液态滑杆：粗轨道 + 虹彩已选段 + 发光圆钮。 */
@Composable
fun FluidSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    height: Dp = 34.dp,
    onChange: (Float) -> Unit
) {
    val span = (range.endInclusive - range.start).coerceAtLeast(0.0001f)
    val frac = ((value - range.start) / span).coerceIn(0f, 1f)
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .pointerInput(range) {
                detectTapGestures { o ->
                    onChange(range.start + span * (o.x / size.width).coerceIn(0f, 1f))
                }
            }
            .pointerInput(range) {
                detectHorizontalDragGestures(
                    onDragStart = { o ->
                        onChange(range.start + span * (o.x / size.width).coerceIn(0f, 1f))
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        onChange(range.start + span * (change.position.x / size.width).coerceIn(0f, 1f))
                    }
                )
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val trackH = 6.dp.toPx()
            drawRoundRect(
                Color.White.copy(0.10f),
                topLeft = Offset(0f, cy - trackH / 2),
                size = Size(size.width, trackH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(trackH / 2)
            )
            drawRoundRect(
                brush = fluidIrisLine(),
                topLeft = Offset(0f, cy - trackH / 2),
                size = Size(size.width * frac, trackH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(trackH / 2)
            )
            val cx = size.width * frac
            drawCircle(Color.White.copy(0.18f), radius = 12.dp.toPx(), center = Offset(cx, cy))
            drawCircle(Color.White, radius = 8.dp.toPx(), center = Offset(cx, cy))
            drawCircle(Fluid.IrisB.copy(0.55f), radius = 3.2f.dp.toPx(), center = Offset(cx, cy))
        }
    }
}

/** 分段控制（胶囊内滑动指示器）。 */
@Composable
fun FluidSegments(
    labels: List<String>,
    selected: Int,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit
) {
    val t by animateFloatAsState(selected.toFloat(), spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow), label = "fluidSeg")
    Box(
        modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(0.045f))
            .border(1.dp, Color.White.copy(0.09f), RoundedCornerShape(50))
            .padding(4.dp)
    ) {
        Canvas(Modifier.fillMaxSize()) {
            if (labels.isEmpty()) return@Canvas
            val segW = size.width / labels.size
            val x = segW * t
            drawRoundRect(
                brush = fluidIrisLine(),
                topLeft = Offset(x, 0f),
                size = Size(segW, size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
            )
        }
        Row(Modifier.fillMaxSize()) {
            labels.forEachIndexed { i, label ->
                Box(
                    Modifier.weight(1f).fillMaxHeight().clickable { onSelect(i) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        color = if (i == selected) Fluid.Ink else Fluid.Dim,
                        fontSize = 11.sp,
                        fontFamily = Fluid.Mono,
                        fontWeight = if (i == selected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** 设置分组标题：编号 + 标题 + 一条渐变细线。 */
@Composable
fun FluidSection(index: String, title: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 22.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(index, color = Fluid.IrisB, fontSize = 9.sp, fontFamily = Fluid.Mono, letterSpacing = 1.2.sp)
        Spacer(Modifier.width(10.dp))
        Text(title, color = Fluid.Text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f).height(1.dp).background(
            Brush.horizontalGradient(listOf(Fluid.IrisB.copy(0.35f), Color.Transparent))
        ))
        if (trailing != null) { Spacer(Modifier.width(8.dp)); trailing() }
    }
}

/** 设置行：标题 + 说明 + 右侧插槽。 */
@Composable
fun FluidRow(
    title: String,
    hint: String? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit
) {
    Row(
        modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Fluid.Text, fontSize = 12.5.sp)
            if (hint != null) {
                Text(hint, color = Fluid.Dim, fontSize = 9.5.sp, lineHeight = 14.sp,
                    modifier = Modifier.padding(top = 3.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

/** 单选胶囊组（用于比例 / 倍速这类短选项）。 */
@Composable
fun <T> FluidChoice(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    modifier: Modifier = Modifier,
    onSelect: (T) -> Unit
) {
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        FluidLabel(title)
        Spacer(Modifier.height(8.dp))
        FlowRowCompat(options, selected) { onSelect(it) }
    }
}

@Composable
private fun <T> RowScope.fluidChoiceItem(v: T, label: String, active: Boolean, onSelect: (T) -> Unit) {
    Box(
        Modifier
            .weight(1f)
            .clip(RoundedCornerShape(50))
            .then(
                if (active) Modifier.background(fluidIrisLine())
                else Modifier.background(Color.White.copy(0.05f))
            )
            .border(1.dp, Color.White.copy(if (active) 0.4f else 0.1f), RoundedCornerShape(50))
            .clickable { onSelect(v) }
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (active) Fluid.Ink else Fluid.Text.copy(0.85f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun <T> FlowRowCompat(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    Column {
        val perRow = 3
        options.chunked(perRow).forEach { chunk ->
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                chunk.forEach { (v, label) ->
                    fluidChoiceItem(v, label, v == selected, onSelect)
                }
                // 补位，保证每行等分
                repeat(perRow - chunk.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
