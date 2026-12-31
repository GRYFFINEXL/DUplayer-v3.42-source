@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)
package com.duplayer.app.ui.ios

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.ui.str
// v3.41：真液态玻璃组件（只在本文件使用新 liquidglass 包的 liquidGlass，不与 ui.glass.liquidGlass 混用）
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import com.duplayer.app.ui.glass.GlassCapabilities
import com.duplayer.app.ui.glass.GlassTier
import com.duplayer.app.ui.liquidglass.LocalLiquidGlassEnabled
import com.duplayer.app.ui.liquidglass.liquidGlass
import com.kyant.backdrop.catalog.components.LiquidBottomTab
import com.kyant.backdrop.catalog.components.LiquidBottomTabs
import com.kyant.backdrop.catalog.components.LiquidButton
import com.kyant.backdrop.catalog.components.LiquidSlider
import com.kyant.backdrop.catalog.components.LiquidToggle

/**
 * iOS 27 · Liquid Glass 视觉层（v3.21 全面整改）。
 *
 * - 全局深色光晕底 + secondarySystemGroupedBackground 语义的玻璃分组卡片；
 * - Large Title 导航栏、22~28dp 连续圆角、0.5px 分隔线、chevron 辅助指示；
 * - 系统蓝 / 绿 / 橙 / 红语义色，SF 风格字体层级；
 * - 分段控件、胶囊 chip、按钮、sheet 全部走 [IosGlassBox] / [Modifier.iosGlass]，
 *   与「iOS 27 液态玻璃」开关、通透度滑杆实时联动，全界面同一份材质状态。
 *
 * 只是呈现层：不复制任何播放逻辑，全部复用 PlayerViewModel / SettingsStore /
 * VlcEngine / MediaRepository，四套界面能力始终一致。
 */
val IosSystemBackground = Color(0xFF05070E)
val IosGroupedBackground = Color(0xFF121526)
val IosSecondaryGroupedBackground = Color(0xFF1B1F31)
val IosTertiaryFill = Color(0xFF2A2F43)
val IosSeparator = Color(0xFF6B7391)
val IosLabel = Color(0xFFF7F9FF)
val IosSecondaryLabel = Color(0xFF9AA3C0)
val IosBlue = Color(0xFF4DA3FF)
val IosGreen = Color(0xFF32D974)
val IosIndigo = Color(0xFF7B7CFF)
val IosOrange = Color(0xFFFFAF45)
val IosRed = Color(0xFFFF6B6B)
val IosTeal = Color(0xFF6FE3FF)
val IosPink = Color(0xFFFF6FA5)

@Composable
fun IosBackground(content: @Composable () -> Unit) {
    // v3.41：由 ProvideIosLiquidGlass 统一广播开关/主题/tint/两个 backdrop，
    // IosGlassRoot 把「背景层 / 内容层 / 玻璃浮层」拆成兄弟节点，避免渲染递归。
    ProvideIosLiquidGlass {
        IosGlassRoot { content() }
    }
}

@Composable
fun IosSeparatorLine() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp)
            .height(0.5.dp)
            .background(Color.White.copy(alpha = 0.14f))
    )
}

/** SwiftUI NavigationStack large title：玻璃导航条悬浮在光晕底上 */
@Composable
fun IosNavBar(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    IosGlassBox(
        role = IosGlassRole.Bar,
        shape = RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp),
        modifier = Modifier.fillMaxWidth().statusBarsPadding(),
        alphaScale = 0.85f
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().height(46.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, str("返回", "Back"), tint = IosBlue)
                    }
                } else Spacer(Modifier.width(10.dp))
                Spacer(Modifier.weight(1f))
                actions()
            }
            Column(Modifier.padding(horizontal = 20.dp)) {
                Text(
                    title,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosLabel,
                    letterSpacing = (-0.6).sp
                )
                if (subtitle != null) {
                    Spacer(Modifier.height(3.dp))
                    Text(subtitle, fontSize = 12.sp, color = IosSecondaryLabel)
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

/** insetGrouped 玻璃分组卡片：标题大写、连续圆角容器、底部说明 */
@Composable
fun IosGroup(
    header: String? = null,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        if (header != null) {
            Text(
                header.uppercase(),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = IosSecondaryLabel,
                letterSpacing = 0.9.sp,
                modifier = Modifier.padding(start = 6.dp, bottom = 8.dp)
            )
        }
        IosGlassBox(role = IosGlassRole.Card, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) { content() }
        }
        if (footer != null) {
            Text(
                footer,
                fontSize = 10.sp,
                color = IosSecondaryLabel,
                lineHeight = 15.sp,
                modifier = Modifier.padding(start = 6.dp, top = 8.dp, end = 6.dp)
            )
        }
    }
}

@Composable
fun IosRow(
    title: String,
    subtitle: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    divider: Boolean = true,
    accessory: @Composable (() -> Unit)? = null
) {
    Column {
        val click = if (onClick != null) Modifier.clickable { onClick() } else Modifier
        Row(
            Modifier
                .fillMaxWidth()
                .then(click)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 14.sp, color = IosLabel)
                if (subtitle != null) {
                    Spacer(Modifier.height(3.dp))
                    Text(subtitle, fontSize = 10.5.sp, color = IosSecondaryLabel, lineHeight = 14.sp)
                }
            }
            if (value != null) {
                Spacer(Modifier.width(8.dp))
                Text(value, fontSize = 13.sp, color = IosSecondaryLabel, maxLines = 1)
            }
            if (accessory != null) {
                Spacer(Modifier.width(8.dp))
                accessory()
            } else if (onClick != null) {
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Default.ChevronRight, null, tint = IosSecondaryLabel.copy(0.7f),
                    modifier = Modifier.size(17.dp))
            }
        }
        if (divider) IosSeparatorLine()
    }
}

@Composable
fun IosToggle(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    divider: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    val bd = iosControlBackdrop()
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .clickable { onChange(!checked) }
            ) {
                Text(title, fontSize = 14.sp, color = IosLabel)
                if (subtitle != null) {
                    Spacer(Modifier.height(3.dp))
                    Text(subtitle, fontSize = 10.5.sp, color = IosSecondaryLabel, lineHeight = 14.sp)
                }
            }
            Spacer(Modifier.width(8.dp))
            if (bd != null) {
                LiquidToggle(
                    selected = { checked },
                    onSelect = onChange,
                    backdrop = bd,
                    modifier = Modifier.size(66.dp, 32.dp)
                )
            } else {
                Switch(
                    checked = checked,
                    onCheckedChange = onChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = IosGreen,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color.White.copy(alpha = 0.16f)
                    )
                )
            }
        }
        if (divider) IosSeparatorLine()
    }
}

/**
 * v3.41：页面内控件统一取「只录背景」的 backdrop。
 * 开关关闭 / 低内存 / 省电 / Android 12 模糊档时返回 null，走不采样的降级样式。
 */
@Composable
fun iosControlBackdrop(): com.duplayer.app.ui.liquidglass.PlatformBackdrop? =
    if (LocalLiquidGlassEnabled.current && GlassCapabilities.canRefract(LocalIosGlass.current.tier))
        LocalIosControlBackdrop.current else null

/** 不采样的降级样式：Android 12 只有模糊，其余为纯色半透明，文字对比度不变。 */
@Composable
private fun Modifier.iosFallbackGlass(shape: Shape): Modifier = this
    .clip(shape)
    .background(IosSecondaryGroupedBackground.copy(alpha = 0.66f))
    .border(iosGlassStroke(0.8f), shape)

@Composable
fun IosSliderRow(
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    divider: Boolean = true,
    onChange: (Float) -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 9.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, fontSize = 13.sp, color = IosLabel)
            Text(valueText, fontSize = 12.sp, color = IosBlue, fontWeight = FontWeight.SemiBold)
        }
        IosGlassSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            activeColor = IosBlue,
            inactiveColor = IosTertiaryFill
        )
    }
    if (divider) IosSeparatorLine()
}

@Composable
fun <T> IosChoice(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    subtitle: String? = null,
    divider: Boolean = true,
    onSelect: (T) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.first == selected }?.second ?: "—"
    IosRow(title, subtitle, value = current, onClick = { open = true }, divider = divider)
    if (open) {
        IosSheetDialog(onDismiss = { open = false }, title = title) {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                options.forEach { (v, name) ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { onSelect(v); open = false }
                            .padding(vertical = 12.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(name, fontSize = 14.sp,
                            color = if (v == selected) IosBlue else IosLabel,
                            modifier = Modifier.weight(1f))
                        if (v == selected) {
                            Icon(Icons.Default.Check, null, tint = IosBlue,
                                modifier = Modifier.size(18.dp))
                        }
                    }
                    IosSeparatorLine()
                }
            }
        }
    }
}

/** UISegmentedControl：玻璃轨道 + 玻璃选中胶囊 */
@Composable
fun IosSegmented(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    // v3.41：LiquidBottomTabs 样式的滑动分段控件，选中块可拖动
    val bd = iosControlBackdrop()
    if (bd != null) {
        LiquidBottomTabs(
            selectedTabIndex = { selected },
            onTabSelected = onSelect,
            backdrop = bd,
            tabsCount = labels.size,
            modifier = modifier.fillMaxWidth().height(44.dp)
        ) {
            labels.forEachIndexed { i, label ->
                LiquidBottomTab(onClick = { onSelect(i) }) {
                    Text(
                        label,
                        fontSize = 11.sp,
                        fontWeight = if (i == selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (i == selected) Color.White else IosSecondaryLabel,
                        maxLines = 1,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
        return
    }
    IosGlassBox(
        role = IosGlassRole.Capsule,
        modifier = modifier.fillMaxWidth().height(38.dp),
        alphaScale = 0.78f
    ) {
        Row(Modifier.fillMaxSize().padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { i, label ->
                val on = i == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .then(if (on) Modifier.iosGlass(
                            IosGlassRole.Capsule, tint = IosBlue, alphaScale = 1.15f
                        ) else Modifier)
                        .clickable { onSelect(i) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        fontSize = 11.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) Color.White else IosSecondaryLabel,
                        maxLines = 1,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
fun IosChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // v3.41：参考 ChipGroup.kt —— 未选中用 Modifier.liquidGlass，选中保留纯色块
    val bd = iosControlBackdrop()
    val glass = when {
        bd != null && !selected -> Modifier.liquidGlass(
            bd, shape = CircleShape,
            highlight = com.kyant.backdrop.highlight.Highlight(width = 1.dp)
        )
        selected -> Modifier.clip(CircleShape).background(IosBlue.copy(alpha = 0.85f))
        else -> Modifier.iosFallbackGlass(CircleShape)
    }
    Box(
        modifier = modifier
            .then(glass)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = 11.sp,
            color = if (selected) Color.White else IosLabel,
            maxLines = 1
        )
    }
}

@Composable
fun IosPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = IosBlue
) {
    // v3.41：真玻璃胶囊按钮，tint 沿用原 color 语义；降级为半透明纯色
    val bd = iosControlBackdrop()
    if (bd != null) {
        LiquidButton(
            onClick = onClick,
            backdrop = bd,
            modifier = modifier,
            tint = color
        ) {
            Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                color = Color.White, textAlign = TextAlign.Center)
        }
        return
    }
    Box(
        modifier = modifier
            .iosFallbackGlass(RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            color = Color.White, textAlign = TextAlign.Center)
    }
}

@Composable
fun IosInfoLine(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(k, fontSize = 11.sp, color = IosSecondaryLabel, modifier = Modifier.width(78.dp))
        Text(v, fontSize = 11.sp, color = IosLabel, modifier = Modifier.weight(1f))
    }
}
