/*
 * v3.41 新增（2026-12-28）：iOS 皮肤的液态玻璃接线层。
 * 依赖 io.github.kyant0:backdrop（Apache-2.0）与
 * com.duplayer.app.ui.liquidglass（基于 SimpMusic，GPL-3.0 附加条款，见 文档/licenses）。
 *
 * 修改说明：本文件只做「配置 → CompositionLocal → 两个 backdrop」的接线，
 * 不复制任何播放/业务逻辑，也不改另外三套皮肤。
 */
package com.duplayer.app.ui.ios

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.duplayer.app.ui.glass.GlassCapabilities
import com.duplayer.app.ui.glass.GlassConfig
import com.duplayer.app.ui.glass.GlassMode
import com.duplayer.app.ui.glass.GlassStore
import com.duplayer.app.ui.glass.GlassTier
import com.duplayer.app.ui.liquidglass.LiquidGlassLook
import com.duplayer.app.ui.liquidglass.LocalAppBackdrop
import com.duplayer.app.ui.liquidglass.LocalIsDarkTheme
import com.duplayer.app.ui.liquidglass.LocalLiquidGlassEnabled
import com.duplayer.app.ui.liquidglass.PlatformBackdrop
import com.duplayer.app.ui.liquidglass.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

/**
 * 两块 backdrop（铁律）：
 * - [background] 只录背景层（极光底），给页面内的开关 / 滑杆 / 按钮 / chip 用；
 * - [content] 挂在「内容层」节点上，录背景 + 内容，给底部栏 / 顶部按钮 / 弹出面板用。
 *
 * 采样 [content] 的玻璃必须是内容层的**兄弟节点**且画在它上面（[IosGlassOverlay]），
 * 绝不能放在内容层内部，否则会渲染递归崩溃。
 */
data class IosGlassBackdrops(
    val background: PlatformBackdrop,
    val content: PlatformBackdrop,
)

val LocalIosGlassBackdrops = staticCompositionLocalOf<IosGlassBackdrops?> { null }

/** 页面内控件专用：只录背景，永远不会采到控件自己。 */
val LocalIosControlBackdrop = staticCompositionLocalOf<PlatformBackdrop?> { null }

/** 浮层专用：背景 + 内容，只能在内容层的兄弟节点上使用。 */
val LocalIosOverlayBackdrop = staticCompositionLocalOf<PlatformBackdrop?> { null }

/**
 * iOS 皮肤唯一根节点：把现有 GlassMode.LIQUID 开关、深色主题、外观 tint 与两个 backdrop
 * 一次性广播给整棵子树。其它三套皮肤不经过这里。
 */
@Composable
fun ProvideIosLiquidGlass(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val store = remember(ctx) { GlassStore(ctx) }
    val cfg by store.config.collectAsState(initial = GlassConfig())
    val tier = GlassCapabilities.current
    // 开关关闭 / 低内存 / 省电 / 减弱透明度 → 关闭真玻璃，走纯色半透明降级
    val enabled = cfg.mode == GlassMode.LIQUID && tier != GlassTier.TINT

    // 外观滑杆：存储值变化时同步给绘制期读取的全局 Look，拖动时由滑杆直接写 live 值
    LaunchedEffect(cfg.tint) { LiquidGlassLook.tint = cfg.tint }

    val background = rememberLayerBackdrop()
    val contentLayer = rememberLayerBackdrop()
    val backdrops = remember(background, contentLayer) {
        IosGlassBackdrops(background, contentLayer)
    }
    CompositionLocalProvider(
        LocalLiquidGlassEnabled provides enabled,
        LocalIsDarkTheme provides true,
        LocalIosGlassBackdrops provides backdrops,
        LocalIosControlBackdrop provides if (enabled) background else null,
        LocalIosGlass provides IosGlassState(cfg, tier),
        content = content,
    )
}

/**
 * iOS 屏幕根布局：内容层与玻璃浮层是兄弟节点。
 * 内容层内部拿不到「背景+内容」backdrop（为 null），所以页面里误放面板只会退化成纯色，不会递归崩溃。
 * 开关玻璃时节点结构不变，页面状态不会丢失。
 */
@Composable
fun IosGlassRoot(content: @Composable () -> Unit) {
    val bd = LocalIosGlassBackdrops.current?.takeIf { LocalLiquidGlassEnabled.current }
    val registry = remember { IosGlassOverlayRegistry() }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(
            LocalIosGlassOverlayRegistry provides registry,
            LocalAppBackdrop provides null,
            LocalIosOverlayBackdrop provides null,
            LocalIosSurfaceBackdrop provides bd?.background,
        ) {
            Box(Modifier.matchParentSize().then(if (bd != null) Modifier.layerBackdrop(bd.content) else Modifier)) {
                // layerBackdrop 必须排在绘制极光之前，否则录到的是空白
                Box(
                    Modifier.matchParentSize()
                        .then(if (bd != null) Modifier.layerBackdrop(bd.background) else Modifier)
                        .iosGlassBackdrop()
                )
                content()
            }
        }
        CompositionLocalProvider(
            LocalIosGlassOverlayRegistry provides registry,
            LocalAppBackdrop provides bd?.content,
            LocalIosOverlayBackdrop provides bd?.content,
            LocalIosSurfaceBackdrop provides bd?.content,
        ) {
            IosOverlayLayers(registry.layers)
        }
    }
}

/** 浮层注册表：底部栏 / 顶栏 / 面板送到内容层之外的兄弟节点，后注册的画在上面。 */
class IosGlassOverlayRegistry {
    var layers by mutableStateOf<Map<String, @Composable BoxScope.() -> Unit>>(emptyMap())
        private set

    fun put(key: String, layer: @Composable BoxScope.() -> Unit) {
        layers = layers + (key to layer)
    }

    fun remove(key: String) {
        layers = layers - key
    }
}

val LocalIosGlassOverlayRegistry = staticCompositionLocalOf<IosGlassOverlayRegistry?> { null }

/** IosGlassBox 之类的卡片表面采样源：页面内 = 背景层，浮层 = 背景+内容，面板内部 = null。 */
val LocalIosSurfaceBackdrop = staticCompositionLocalOf<PlatformBackdrop?> { null }

@Composable
fun BoxScope.IosOverlayLayers(layers: Map<String, @Composable BoxScope.() -> Unit>) {
    layers.forEach { (id, layer) -> key(id) { layer() } }
}

@Composable
fun IosGlassOverlay(key: String, content: @Composable BoxScope.() -> Unit) {
    val registry = LocalIosGlassOverlayRegistry.current ?: return
    val current by rememberUpdatedState(content)
    DisposableEffect(registry, key) {
        registry.put(key) { current() }
        onDispose { registry.remove(key) }
    }
}
