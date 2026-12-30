package com.duplayer.app.ui.neo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.repeatOnLifecycle
import com.duplayer.app.ui.rememberLoopClock
import com.duplayer.app.ui.str

/**
 * NEO —— DuPlayer v3.6 的第二套界面语言（可在设置里随时切回经典）。
 *
 * 设计立场（刻意避开「AI 模板紫蓝渐变 + 大圆角磨砂卡片」那一套）：
 * - 底色是近黑油墨，靠**发丝线 + 网格 + 十字刻度**建立工业秩序感；
 * - 只有一支高饱和酸性柠檬绿做信号色，橙色仅用于「录制 / 警示」场景，绝不做彩虹渐变；
 * - 所有标题用超大号等宽数字与全大写标签，信息排布按「仪表读数」的密度来组织；
 * - 动效全部落在绘制阶段（Canvas / graphicsLayer），单一低频时钟，不产生重组与掉帧。
 */
val NeoInk = Color(0xFF06070A)
val NeoInk2 = Color(0xFF0A0C11)
val NeoPanel = Color(0xFF0E1116)
val NeoLine = Color(0xFF20252C)
val NeoText = Color(0xFFECEEF0)
val NeoDim = Color(0xFF78818B)
val NeoAcid = Color(0xFFCBFF3C)
val NeoSignal = Color(0xFFFF4B2B)

val NeoMono = FontFamily.Monospace

/** 全大写等宽标签：整个界面的「技术标注」层 */
@Composable
fun NeoLabel(
    text: String,
    color: Color = NeoDim,
    size: TextUnit = 9.sp,
    weight: FontWeight = FontWeight.Normal,
    modifier: Modifier = Modifier
) {
    Text(
        text = text.uppercase(),
        color = color,
        fontSize = size,
        fontFamily = NeoMono,
        fontWeight = weight,
        letterSpacing = 1.2.sp,
        maxLines = 1,
        modifier = modifier
    )
}

/** 1px 发丝线 */
@Composable
fun NeoHair(color: Color = NeoLine, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(color))
}

/** 方括号标签：[ 128 TRACKS ] */
@Composable
fun NeoTag(
    text: String,
    color: Color = NeoAcid,
    filled: Boolean = false,
    modifier: Modifier = Modifier
) {
    Box(
        modifier
            .background(if (filled) color else Color.Transparent)
            .border(1.dp, if (filled) color else color.copy(0.55f))
            .padding(horizontal = 7.dp, vertical = 3.dp)
    ) {
        Text(
            text.uppercase(), color = if (filled) NeoInk else color,
            fontSize = 9.sp, fontFamily = NeoMono, letterSpacing = 0.8.sp, maxLines = 1
        )
    }
}

/**
 * 主背景：网格 + 缓慢漂移 + 扫描带 + 四角十字刻度。
 * 只在绘制阶段读时钟，整屏每 tick 只重绘一次。
 */
@Composable
fun NeoBackground(
    modifier: Modifier = Modifier,
    clock: State<Long>? = null,
    accent: Color = NeoAcid,
    showGrid: Boolean = true
) {
    val c = clock ?: rememberLoopClock(fps = 10, label = "neobg")
    Canvas(modifier.fillMaxSize()) {
        val e = c.value
        drawRect(Brush.verticalGradient(listOf(NeoInk, NeoInk2, NeoInk)))
        if (showGrid) {
            val step = 46.dp.toPx()
            val drift = (e / 120f) % step
            val lineColor = Color.White.copy(0.028f)
            var x = -step + drift
            while (x < size.width + step) {
                drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), 1f)
                x += step
            }
            var y = -step + drift * 0.6f
            while (y < size.height + step) {
                drawLine(lineColor, Offset(0f, y), Offset(size.width, y), 1f)
                y += step
            }
            // 十字刻度：只画在网格交点里少数几个，制造「测量仪器」感
            val cx = step * 3 + drift
            val cy = step * 5
            drawLine(accent.copy(0.20f), Offset(cx - 5.dp.toPx(), cy), Offset(cx + 5.dp.toPx(), cy), 1f)
            drawLine(accent.copy(0.20f), Offset(cx, cy - 5.dp.toPx()), Offset(cx, cy + 5.dp.toPx()), 1f)
        }
        // 扫描带：9s 一轮，极低透明度，避免抢内容
        val period = 9000f
        val sy = ((e % period.toLong()) / period) * (size.height + 260f) - 130f
        drawRect(
            Brush.verticalGradient(
                listOf(Color.Transparent, accent.copy(0.045f), Color.Transparent),
                startY = sy - 110f, endY = sy + 110f
            ),
            topLeft = Offset(0f, sy - 110f),
            size = Size(size.width, 220f)
        )
    }
}

/** 四角刻度框（配合发丝线用，代替圆角卡片） */
fun DrawScope.neoCornerTicks(color: Color, arm: Float = 8f, stroke: Float = 1.2f) {
    val w = size.width
    val h = size.height
    listOf(
        Offset(0f, 0f) to Offset(1f, 1f),
        Offset(w, 0f) to Offset(-1f, 1f),
        Offset(0f, h) to Offset(1f, -1f),
        Offset(w, h) to Offset(-1f, -1f)
    ).forEach { (p, d) ->
        drawLine(color, p, Offset(p.x + d.x * arm, p.y), stroke)
        drawLine(color, p, Offset(p.x, p.y + d.y * arm), stroke)
    }
}

/**
 * 跑马灯：整屏唯一会「滚动」的文字带，用原生 canvas 直接绘制，
 * 不产生任何重组（只在绘制阶段读时钟）。
 */
@Composable
fun NeoMarquee(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = NeoDim,
    speedDpPerSec: Float = 34f
) {
    val density = LocalDensity.current
    val textPx = with(density) { 9.sp.toPx() }
    val speed = with(density) { speedDpPerSec.dp.toPx() }
    val paint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            letterSpacing = 0.12f
        }
    }
    // v3.9：原来用 12fps 时钟推进 offset（一秒只挪 12 步）→ 肉眼一卡一卡。
    // 改为帧驱动：偏移量只在 Canvas 绘制阶段读取，不进重组，跟着屏幕刷新率满帧滚动。
    val frameNs = remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                androidx.compose.runtime.withFrameNanos { frameNs.longValue = it }
            }
        }
    }
    Canvas(modifier.fillMaxWidth().height(14.dp)) {
        paint.textSize = textPx
        paint.color = color.argb8888()
        val unit = "$text   ·   "
        val unitW = paint.measureText(unit)
        if (unitW <= 0f) return@Canvas
        var block = ""
        while (paint.measureText(block) < size.width + unitW) block += unit
        val elapsedSec = frameNs.longValue / 1_000_000_000f
        val offset = -((elapsedSec * speed) % unitW)
        var x = offset
        while (x < size.width) {
            drawContext.canvas.nativeCanvas.drawText(block, x, size.height - 2f, paint)
            x += paint.measureText(block)
        }
    }
}

private fun Color.argb8888(): Int = android.graphics.Color.argb(
    (alpha * 255).toInt(), (red * 255).toInt(), (green * 255).toInt(), (blue * 255).toInt()
)

/** 区块标题：01 — MEDIA INDEX */
@Composable
fun NeoSection(index: String, title: String, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.Bottom) {
        Text(index, color = NeoAcid, fontSize = 26.sp, fontFamily = NeoMono,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 10.dp))
        Column(Modifier.weight(1f)) {
            Text(title.uppercase(), color = NeoText, fontSize = 13.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 2.2.sp)
        }
        trailing?.invoke()
    }
    Spacer(Modifier.height(6.dp))
    NeoHair()
}

/** 设置分组：靠编号 + 发丝线分隔，不用卡片 */
@Composable
fun NeoGroup(index: String, title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 22.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(index, color = NeoAcid.copy(0.85f), fontSize = 11.sp, fontFamily = NeoMono)
            Spacer(Modifier.width(8.dp))
            Text(title.uppercase(), color = NeoText, fontSize = 11.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f).height(1.dp).background(NeoLine))
        }
        Spacer(Modifier.height(4.dp))
        content()
    }
}

/** 规格表行：左键名（等宽大写）+ 右值，点按触发 */
@Composable
fun NeoRow(
    label: String,
    value: String? = null,
    hint: String? = null,
    accent: Color = NeoText,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 11.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, color = accent, fontSize = 13.sp)
                if (hint != null) Text(
                    hint, color = NeoDim, fontSize = 10.sp,
                    modifier = Modifier.padding(top = 3.dp), lineHeight = 14.sp
                )
            }
            if (value != null) Text(
                value, color = NeoAcid, fontSize = 11.sp, fontFamily = NeoMono
            )
            if (trailing != null) {
                Spacer(Modifier.width(10.dp))
                trailing()
            } else if (onClick != null) {
                Spacer(Modifier.width(10.dp))
                Box(Modifier.size(6.dp).background(NeoAcid.copy(0.7f)))
            }
        }
        if (content != null) content()
        Spacer(Modifier.height(1.dp))
    }
    NeoHair(NeoLine.copy(0.55f))
}

/** 开关：方形滑块 + 硬边轨道，不用 Material 圆角开关 */
@Composable
fun NeoToggle(label: String, hint: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    NeoRow(label = label, hint = hint, onClick = { onChange(!checked) }, trailing = {
        Row(
            Modifier
                .width(42.dp).height(22.dp)
                .background(if (checked) NeoAcid.copy(0.14f) else Color.Transparent)
                .border(1.dp, if (checked) NeoAcid else NeoLine)
        ) {
            Box(Modifier.fillMaxWidth()) {
                Box(
                    Modifier
                        .align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                        .width(18.dp).fillMaxHeight()
                        .background(if (checked) NeoAcid else NeoDim.copy(0.55f))
                )
            }
        }
    })
}

/** 选项：点开全屏弹层，等宽列表 */
@Composable
fun <T> NeoChoice(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    NeoRow(
        label = label,
        value = options.firstOrNull { it.first == selected }?.second ?: "—",
        onClick = { open = true }
    )
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = NeoPanel,
            shape = RoundedCornerShape(2.dp),
            title = {
                Column {
                    NeoLabel(label)
                    Spacer(Modifier.height(4.dp))
                    Text(label, color = NeoText, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    androidx.compose.foundation.lazy.LazyColumn {
                        items(options.size) { i ->
                            val (v, name) = options[i]
                            Row(
                                Modifier.fillMaxWidth().clickable { onSelect(v); open = false }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "%02d".format(i + 1), color = NeoDim,
                                    fontSize = 9.sp, fontFamily = NeoMono,
                                    modifier = Modifier.width(26.dp)
                                )
                                Text(
                                    name, color = if (v == selected) NeoAcid else NeoText,
                                    fontSize = 13.sp, modifier = Modifier.weight(1f)
                                )
                                if (v == selected) androidx.compose.material3.Icon(
                                    Icons.Default.Check, null, tint = NeoAcid,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            NeoHair(NeoLine.copy(0.5f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) {
                    Text(str("关闭", "Close"), color = NeoAcid, fontFamily = NeoMono, fontSize = 11.sp)
                }
            }
        )
    }
}

/** 滑杆：细轨 + 方形滑块 */
@Composable
fun NeoSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = NeoText, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = NeoAcid, fontSize = 11.sp, fontFamily = NeoMono)
        }
        Slider(
            value = value, onValueChange = onChange, valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = NeoAcid, activeTrackColor = NeoAcid,
                inactiveTrackColor = Color.White.copy(0.14f)
            ),
            modifier = Modifier.height(26.dp)
        )
        NeoHair(NeoLine.copy(0.5f))
    }
}

/** 方框图标按钮 */
@Composable
fun NeoIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String? = null,
    active: Boolean = false,
    size: Int = 38,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onClick() }) {
        Box(
            Modifier.size(size.dp)
                .background(if (active) NeoAcid else Color.Transparent)
                .border(1.dp, if (active) NeoAcid else Color.White.copy(0.22f)),
            contentAlignment = Alignment.Center
        ) {
            androidx.compose.material3.Icon(
                icon, label,
                tint = if (active) NeoInk else NeoText,
                modifier = Modifier.size((size * 0.5f).dp)
            )
        }
        if (label != null) {
            Spacer(Modifier.height(3.dp))
            Text(label.uppercase(), color = NeoDim, fontSize = 7.sp,
                fontFamily = NeoMono, letterSpacing = 0.6.sp, maxLines = 1)
        }
    }
}

/** 主按钮：酸绿色实心，直角 */
@Composable
fun NeoPrimaryButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
                     modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.fillMaxWidth().height(44.dp).background(NeoAcid).clickable { onClick() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            androidx.compose.material3.Icon(icon, null, tint = NeoInk,
                modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text.uppercase(), color = NeoInk, fontSize = 11.sp,
            fontWeight = FontWeight.Bold, fontFamily = NeoMono, letterSpacing = 1.4.sp)
    }
}

/** 幽灵按钮：仅描边 */
@Composable
fun NeoGhostButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(38.dp)
            .border(1.dp, Color.White.copy(0.22f))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(text.uppercase(), color = NeoText, fontSize = 10.sp,
            fontFamily = NeoMono, letterSpacing = 1.2.sp)
    }
}

/** 细进度轨：可拖动，方形手柄（播放页专用） */
fun DrawScope.neoRail(fraction: Float, color: Color, trackColor: Color) {
    val y = size.height / 2f
    drawLine(trackColor, Offset(0f, y), Offset(size.width, y), 2f)
    val x = (size.width * fraction.coerceIn(0f, 1f))
    drawLine(color, Offset(0f, y), Offset(x, y), 2f)
    drawRect(color, topLeft = Offset(x - 3f, 0f), size = Size(6f, size.height))
}

/** 背景小装饰：斜线组（用于空状态 / 封面缺失） */
fun DrawScope.neoHatch(color: Color, gap: Float = 10f) {
    var x = -size.height
    while (x < size.width) {
        drawLine(color, Offset(x, size.height), Offset(x + size.height, 0f), 1f)
        x += gap
    }
}

/** 极简折线图式的装饰线（首页头部读数区） */
fun DrawScope.neoSignalTrace(values: List<Float>, color: Color, stroke: Float = 1.2f) {
    if (values.size < 2) return
    val path = Path()
    val stepX = size.width / (values.size - 1)
    values.forEachIndexed { i, v ->
        val x = stepX * i
        val y = size.height * (1f - v.coerceIn(0f, 1f))
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, color, style = Stroke(width = stroke))
}
