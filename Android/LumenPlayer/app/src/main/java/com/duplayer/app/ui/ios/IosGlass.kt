@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)
package com.duplayer.app.ui.ios

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.os.Build
import androidx.compose.ui.graphics.rememberGraphicsLayer
import com.duplayer.app.ui.glass.GlassBackdrop
import com.duplayer.app.ui.glass.LocalGlassBackdrop
import com.duplayer.app.ui.glass.glassSource
import com.duplayer.app.ui.glass.glassContentSource
import com.duplayer.app.ui.glass.liquidLens
import com.duplayer.app.ui.glass.liquidTouch
import com.duplayer.app.ui.glass.rememberGlassTouch
import com.duplayer.app.ui.glass.GlassCapabilities
import com.duplayer.app.ui.glass.GlassConfig
import com.duplayer.app.ui.glass.GlassMode
import com.duplayer.app.ui.glass.GlassStore
import com.duplayer.app.ui.liquidglass.liquidSurface

/**
 * iOS 27 · SwiftUI Liquid Glass 材质层（v3.33 极致通透升级）。
 *
 * 复刻原生 iOS SwiftUI `.glassEffect()` 物理光学特征：
 *  1. 深邃且富有层次的极光环境光底（[iosGlassBackdrop]），让超通透玻璃拥有真实色彩折射媒介；
 *  2. 极低内芯白雾（反相关 tint 低至 0.01~0.04），最大化背景通透度，彻底消除「灰白塑料膜」观感；
 *  3. 定向镜面高光描边（左上强反射 → 中部隐匿 → 右下二次焦散反光），勾勒出水晶边缘厚度；
 *  4. 仅限外缘环带的光学折射与微量棱镜色散，中央内容区保持晶莹通透、文字零模糊。
 */
data class IosGlassState(
    val config: GlassConfig = GlassConfig(),
    val tier: com.duplayer.app.ui.glass.GlassTier = com.duplayer.app.ui.glass.GlassTier.TINT
) {
    /** 开关打开后材质通透与镜面折射全面增强，且受用户通透度滑杆实时控制 */
    val boost: Float get() = if (config.mode == GlassMode.LIQUID) 1f else 0.48f
    val strength: Float get() = (config.intensity * boost).coerceIn(0f, 1f)
    val liquid: Boolean get() = config.mode == GlassMode.LIQUID
}

val LocalIosGlass = compositionLocalOf { IosGlassState() }

/** 在 iOS 界面根节点调用一次，把 DataStore 的开关/通透度广播给整棵子树。 */
@Composable
fun ProvideIosGlass(content: @Composable () -> Unit) {
    val cfg = com.duplayer.app.ui.glass.LocalGlassConfig.current
    val tier = com.duplayer.app.ui.glass.LocalGlassTier.current
    val layer = rememberGraphicsLayer()
    val backdrop = remember(layer) { GlassBackdrop(layer) }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalGlassBackdrop provides backdrop,
        LocalIosGlass provides IosGlassState(cfg, tier),
        content = content
    )
}

/** 玻璃角色：连续圆角 / 折射环带宽度 / 胶囊形态。 */
enum class IosGlassRole(val corner: Dp, val band: Dp) {
    Card(22.dp, 11.dp),
    Bar(20.dp, 11.dp),
    Sheet(28.dp, 13.dp),
    Capsule(999.dp, 9.dp),
    Chip(999.dp, 7.dp),
    Control(18.dp, 9.dp),
    Disc(999.dp, 10.dp)
}

fun IosGlassRole.shape(): Shape = if (corner.value >= 999f)
    RoundedCornerShape(percent = 50) else RoundedCornerShape(corner)

/**
 * 深邃液态极光底色：四处柔和彩色光晕形成原生 iOS 暗色空间层次，
 * 让高通透液态玻璃在每个位置都能折射出细腻的宝石光感。
 */
@Composable
fun Modifier.iosGlassBackdrop(): Modifier {
    // v3.41 修改：真背景采样由 ui/liquidglass 的 layerBackdrop 负责，
    // 这里只画静态极光底，不再接旧的定时位图截屏链路。
    return drawBehind { drawAurora() }
}

private fun DrawScope.drawAurora() {
    drawRect(Color(0xFF04060D))
    val w = size.width; val h = size.height
    drawRect(
        Brush.radialGradient(
            listOf(Color(0xFF2B6CFF).copy(alpha = 0.25f), Color.Transparent),
            center = Offset(w * 0.16f, h * 0.09f), radius = w * 0.96f
        )
    )
    drawRect(
        Brush.radialGradient(
            listOf(Color(0xFF7B4DFF).copy(alpha = 0.19f), Color.Transparent),
            center = Offset(w * 0.88f, h * 0.36f), radius = w * 0.84f
        )
    )
    drawRect(
        Brush.radialGradient(
            listOf(Color(0xFF1CC8F2).copy(alpha = 0.13f), Color.Transparent),
            center = Offset(w * 0.20f, h * 0.72f), radius = w * 0.78f
        )
    )
    drawRect(
        Brush.radialGradient(
            listOf(Color(0xFFFF5A92).copy(alpha = 0.12f), Color.Transparent),
            center = Offset(w * 0.68f, h * 0.98f), radius = w * 0.86f
        )
    )
}

/** 只有能做折射时才让内容从玻璃下方经过；否则保持原布局，避免文字透叠。 */
@Composable
fun iosUnderlap(): Boolean {
    val st = LocalIosGlass.current
    return st.liquid && st.tier == com.duplayer.app.ui.glass.GlassTier.FULL &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
}

@Composable
fun rememberContentBackdrop(): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdrop(layer, blur = true) }
}

/**
 * v3.41 修改：内容层已由 [IosGlassRoot] 统一挂 layerBackdrop，
 * 这两个旧辅助函数保留签名以兼容残留调用，但不再做任何位图采样。
 */
@Composable
fun Modifier.iosContentSource(backdrop: GlassBackdrop): Modifier = this

@Composable
fun OverContent(backdrop: GlassBackdrop, content: @Composable () -> Unit) {
    content()
}

/** SwiftUI Liquid Glass 定向镜面光边：左上角最亮，对角线自然衰减并在右下角形成二次折射反光 */
private fun iosSpecularRim(s: Float, alphaScale: Float, tint: Color): Brush {
    val a = alphaScale.coerceIn(0.4f, 1.4f)
    val tinted = tint != Color.White
    val hi = if (tinted) Color.White.copy(alpha = ((0.44f + 0.30f * s) * a).coerceIn(0.18f, 0.88f))
    else Color.White.copy(alpha = ((0.38f + 0.34f * s) * a).coerceIn(0.16f, 0.86f))
    val mid = if (tinted) tint.copy(alpha = ((0.22f + 0.16f * s) * a).coerceIn(0.08f, 0.50f))
    else Color(0xFFCDE8FF).copy(alpha = ((0.14f + 0.12f * s) * a).coerceIn(0.06f, 0.34f))
    val low = Color.White.copy(alpha = ((0.05f + 0.05f * s) * a).coerceIn(0.03f, 0.16f))
    val bounce = if (tinted) tint.copy(alpha = ((0.24f + 0.20f * s) * a).coerceIn(0.10f, 0.55f))
    else Color.White.copy(alpha = ((0.22f + 0.22f * s) * a).coerceIn(0.10f, 0.56f))
    return Brush.linearGradient(
        colorStops = arrayOf(
            0.00f to hi,
            0.26f to mid,
            0.54f to low,
            0.80f to mid.copy(alpha = mid.alpha * 0.85f),
            1.00f to bounce
        )
    )
}

/**
 * 一行式液态玻璃材质：极度通透内芯 + 定向镜面光边 + 边缘折射环带；
 * 只 drawBehind，不新增布局节点、不糊文字内容。
 */
@Composable
fun Modifier.iosGlass(
    role: IosGlassRole = IosGlassRole.Card,
    shape: Shape = role.shape(),
    tint: Color = Color.White,
    alphaScale: Float = 1f
): Modifier {
    val st = LocalIosGlass.current
    val s = (st.strength * alphaScale).coerceIn(0f, 1.25f)
    val bandPx = with(LocalDensity.current) { role.band.toPx() }
    val small = role == IosGlassRole.Disc || role == IosGlassRole.Chip || role == IosGlassRole.Control
    val touch = rememberGlassTouch()
    return this
        .liquidTouch(touch, enabled = st.liquid && small, squash = true)
        .clip(shape)
        .drawBehind {
            drawIosGlass(size.width, size.height, st, s, bandPx, tint)
        }
        .border(1.dp, iosSpecularRim(s.coerceIn(0f, 1f), alphaScale, tint), shape)
}

/**
 * v3.33 轻量水晶玻璃材质（供媒体网格/列表几十张卡片高速滚动使用）：
 * 仅 2 次 drawRect + 1 条定向镜面描边，滚动帧率满帧的同时保持原生 SwiftUI 级晶莹通透感。
 */
@Composable
fun Modifier.iosGlassLite(
    role: IosGlassRole = IosGlassRole.Card,
    shape: Shape = role.shape()
): Modifier {
    val st = LocalIosGlass.current
    val s = st.strength
    val clear = if (st.liquid) 1f else 0.6f
    return this
        .clip(shape)
        .drawBehind {
            drawRect(
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = (0.068f - 0.022f * s) * clear),
                        Color(0xFFA6D8FF).copy(alpha = (0.022f - 0.008f * s) * clear),
                        Color.White.copy(alpha = 0.014f)
                    ), startY = 0f, endY = size.height
                )
            )
            // 顶部极细镜面反光线
            val sw = 0.8.dp.toPx()
            drawLine(
                Color.White.copy(alpha = 0.24f + 0.22f * s),
                Offset(0f, sw), Offset(size.width, sw), sw
            )
        }
        .border(1.dp, iosSpecularRim(s, 0.88f, Color.White), shape)
}

/**
 * 带独立 GPU 磨砂层的液态玻璃容器。LIQUID 且设备支持时，模糊只作用于材质底本身，
 * 降低不透明度让背景色彩与画面柔和穿透，内容（文字 / 缩略图 / 视频帧）始终锐利。
 */
@Composable
fun IosGlassBox(
    role: IosGlassRole = IosGlassRole.Card,
    modifier: Modifier = Modifier,
    shape: Shape = role.shape(),
    tint: Color = Color.White,
    alphaScale: Float = 1f,
    content: @Composable BoxScope.() -> Unit
) {
    // v3.41 修改：iOS 皮肤改用 ui/liquidglass 的真 backdrop 采样；
    // 分组 / 卡片 / 列表行一律半透明纯色，滚动内容里不逐项做背景采样（也不再依赖定时位图截屏）。
    val st = LocalIosGlass.current
    val s = (st.strength * alphaScale).coerceIn(0f, 1.25f)
    val touch = rememberGlassTouch()
    val backdrop = LocalIosSurfaceBackdrop.current
    val rounded = shape as? androidx.compose.foundation.shape.CornerBasedShape
    val glass = com.duplayer.app.ui.liquidglass.LocalLiquidGlassEnabled.current
    val surface = if (glass && backdrop != null && rounded != null && GlassCapabilities.canRefract(st.tier)) {
        Modifier.liquidSurface(backdrop, rounded, tint = tint, tintAlpha = 0.05f * s,
            veil = if (role == IosGlassRole.Capsule) 0.16f else 0.06f).clip(shape)
    } else if (st.liquid && st.tier == com.duplayer.app.ui.glass.GlassTier.BLUR) {
        // Android 12 (API 31-32) 安全降级：半透明材质底 + 镜面描边，不触发 AGSL lens
        Modifier.clip(shape).background(
            IosSecondaryGroupedBackground.copy(alpha = 0.64f)
        )
    } else {
        // 无采样源（视频上方、面板内部、玻璃关闭）：恢复原生不透明/深色半透明底，保证文字可读
        Modifier.clip(shape).background(
            IosSecondaryGroupedBackground.copy(alpha = if (st.liquid) 0.60f else 0.88f)
        )
    }
    Box(
        modifier
            .then(surface)
            .border(
                1.dp,
                if (st.liquid) iosSpecularRim(s.coerceIn(0f, 1f), alphaScale, tint)
                else Brush.linearGradient(listOf(IosSeparator.copy(0.28f), IosSeparator.copy(0.18f))),
                shape
            )
            .liquidTouch(touch, enabled = st.liquid)
    ) {
        content()
    }
}

/** 玻璃按钮/胶囊的描边便捷值 */
@Composable
fun iosGlassStroke(alphaScale: Float = 1f): BorderStroke {
    val s = LocalIosGlass.current.strength * alphaScale
    return BorderStroke(1.dp, iosSpecularRim(s.coerceIn(0f, 1f), alphaScale, Color.White))
}

private fun DrawScope.drawIosGlass(
    w: Float, h: Float, st: IosGlassState, sRaw: Float, bandPx: Float, tint: Color
) {
    val s = sRaw.coerceIn(0f, 1f)
    val isTinted = tint != Color.White
    val liquidFactor = if (st.liquid) 1f else 0.55f

    // ① 极致通透水晶体基底：顶部极轻环境反射 → 中段几乎完全透明 → 底部微弱环境承托
    drawRect(
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = (0.072f - 0.022f * s) * liquidFactor + 0.018f),
                Color(0xFFA8DCFF).copy(alpha = (0.022f * (1f - 0.45f * s)) * liquidFactor),
                Color.White.copy(alpha = 0.010f)
            ), startY = 0f, endY = h
        )
    )

    // ② 反相关 tint：白色几乎完全隐去（低至 0.012），彩色语义 tint（蓝/红/橙）保留清澈琉璃色泽
    val baseTintAlpha = if (isTinted) {
        (0.16f - 0.045f * s).coerceIn(0.08f, 0.20f)
    } else {
        (0.048f - 0.036f * s).coerceIn(0.010f, 0.055f)
    }
    drawRect(tint.copy(alpha = baseTintAlpha))

    // ③ 边缘折射环带：仅沿外缘 7~13dp 形成液态曲面弯折光晕，中央完全晶莹透明
    val band = bandPx.coerceIn(7f, 48f)
    val edgeTop = Color.White.copy(alpha = (0.09f + 0.16f * s) * liquidFactor)
    val edgeSide = Color.White.copy(alpha = (0.065f + 0.12f * s) * liquidFactor)
    val edgeBot = (if (isTinted) tint else Color(0xFFBFE4FF))
        .copy(alpha = (0.06f + 0.11f * s) * liquidFactor)

    drawRect(Brush.verticalGradient(listOf(edgeTop, Color.Transparent), 0f, band), size = Size(w, band))
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, edgeBot), h - band, h),
        topLeft = Offset(0f, h - band), size = Size(w, band))
    drawRect(Brush.horizontalGradient(listOf(edgeSide, Color.Transparent), 0f, band), size = Size(band, h))
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, edgeSide.copy(alpha = edgeSide.alpha * 0.78f)), w - band, w),
        topLeft = Offset(w - band, 0f), size = Size(band, h))

    // ④ 棱镜微色散：LIQUID 开启时在上下边缘呈现原生 SwiftUI 级极细红蓝光谱折射
    if (st.liquid && st.tier != com.duplayer.app.ui.glass.GlassTier.TINT) {
        val ca = (if (st.tier == com.duplayer.app.ui.glass.GlassTier.FULL) 0.032f else 0.018f) * s
        drawRect(Brush.verticalGradient(
            listOf(Color(0xFFFF72A4).copy(alpha = ca), Color.Transparent), 0f, band * 0.45f),
            size = Size(w, band * 0.45f))
        drawRect(Brush.verticalGradient(
            listOf(Color.Transparent, Color(0xFF66C8FF).copy(alpha = ca)), h - band * 0.45f, h),
            topLeft = Offset(0f, h - band * 0.45f), size = Size(w, band * 0.45f))
    }

    // ⑤ 顶部弯月镜面高光线 + 底部柔和焦散反光线
    val sw = 1.dp.toPx()
    drawLine(
        Brush.horizontalGradient(
            listOf(
                Color.White.copy(alpha = 0.22f + 0.18f * s),
                Color.White.copy(alpha = 0.56f + 0.30f * s),
                Color.White.copy(alpha = 0.18f + 0.16f * s)
            ), startX = 0f, endX = w
        ),
        Offset(0f, sw), Offset(w, sw), sw
    )
    drawLine(
        Brush.horizontalGradient(
            listOf(
                Color.White.copy(alpha = 0.05f),
                Color.White.copy(alpha = 0.16f + 0.14f * s),
                Color.White.copy(alpha = 0.08f)
            ), startX = 0f, endX = w
        ),
        Offset(0f, h - sw), Offset(w, h - sw), sw
    )
}

private fun DrawScope.drawIosFrost(w: Float, h: Float, s: Float) {
    val k = 1f - 0.32f * s
    drawRect(
        Brush.linearGradient(
            listOf(
                Color.White.copy(alpha = 0.09f * k),
                Color(0xFF8FD7FF).copy(alpha = 0.075f * k),
                Color(0xFFB79BFF).copy(alpha = 0.06f * k),
                Color.White.copy(alpha = 0.025f * k)
            ), start = Offset(0f, 0f), end = Offset(w, h)
        )
    )
}
