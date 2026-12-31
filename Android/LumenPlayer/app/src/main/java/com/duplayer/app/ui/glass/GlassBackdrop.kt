@file:Suppress("DEPRECATION")
package com.duplayer.app.ui.glass

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/**
 * v3.34 液态玻璃「真实背景采样」：
 * 把玻璃层之下的实际界面内容以 1/4 分辨率采样到一张位图，作为 AGSL 边缘折射 shader 的
 * uBackdrop 输入；折射/色散/深度全部来自 [EdgeLensShader]，而不是用渐变假装的边缘高光。
 *
 * 采样只在 LIQUID 模式 + FULL 档 + 前台 RESUMED 时以 8fps 运行；采样期间
 * [capturing] 为真，玻璃层自身跳过绘制以避免自反馈。任何失败都会让调用端回落到
 * 原来的磨砂/tint 路径，绝不黑屏或崩溃。
 */
@RequiresApi(33)
class BackdropSampler(private val root: View) {

    companion object {
        /** 采样降采样倍率：够折射用，又几乎不占内存 / 不拖慢绘制。 */
        const val SCALE = 0.25f
        const val CAPTURE_INTERVAL_MS = 125L   // 8fps
    }

    @Volatile
    var capturing: Boolean = false
        private set

    private var bitmap: Bitmap? = null
    private var bitmapShader: BitmapShader? = null
    private var lastW = 0
    private var lastH = 0
    @Volatile private var failed = false
    private val lenses = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<RuntimeShader, Boolean>())
    )

    /** 玻璃控件把自己的 RuntimeShader 注册进来，采到新背景后统一重绑 uBackdrop。 */
    fun register(rt: RuntimeShader) { lenses.add(rt); bitmapShader?.let { rt.setInputBuffer("uBackdrop", it) } }
    fun unregister(rt: RuntimeShader) { lenses.remove(rt) }

    fun isAvailable(): Boolean = !failed && bitmapShader != null

    /** 当前真实背景的 shader；调用方绑定到各自 RuntimeShader 的 uBackdrop。 */
    fun backdropShader(): BitmapShader? = bitmapShader

    /** 降采样倍率，用于把 AGSL 采样坐标从屏幕像素换算到位图像素。 */
    fun scale(): Float = SCALE

    /**
     * 采一帧真实背景。玻璃绘制阶段会检查 [capturing] 并跳过自身，
     * 因此位图里只有「玻璃下面的内容」，没有玻璃自己。
     */
    fun capture(): Boolean {
        if (failed) return false
        val rw = root.width
        val rh = root.height
        if (rw <= 0 || rh <= 0) return false
        return try {
            val bw = (rw * SCALE).toInt().coerceAtLeast(1)
            val bh = (rh * SCALE).toInt().coerceAtLeast(1)
            if (bitmap == null || bw != lastW || bh != lastH) {
                // 不主动调用 bitmap.recycle()：RenderThread / RuntimeShader 可能仍持有上一帧引用，
                // 交由 GC 回收避免 SIGSEGV / "trying to use a recycled bitmap"。
                bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                val sh = BitmapShader(bitmap!!, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                sh.setLocalMatrix(Matrix().apply { setScale(SCALE, SCALE) })
                bitmapShader = sh
                lastW = bw; lastH = bh
            }
            val bmp = bitmap ?: return false
            bmp.eraseColor(android.graphics.Color.TRANSPARENT)
            val canvas = Canvas(bmp)
            canvas.scale(SCALE, SCALE)
            capturing = true
            try { root.draw(canvas) } finally { capturing = false }
            val sh = bitmapShader
            if (sh != null) synchronized(lenses) {
                lenses.forEach { runCatching { it.setInputBuffer("uBackdrop", sh) } }
            }
            // 让玻璃层的 RenderEffect 在新一帧用上刚采到的真实背景
            root.invalidate()
            true
        } catch (t: Throwable) {
            android.util.Log.w("BackdropSampler", "capture failed, degrading safely: ${t.message}")
            failed = true
            false
        }
    }

    fun release() {
        synchronized(lenses) { lenses.clear() }
        bitmapShader = null
        bitmap = null
        lastW = 0; lastH = 0
    }
}

/** 每屏一个采样器；所有玻璃控件共享同一份背景位图，避免重复抓屏。 */
val LocalBackdropSampler = staticCompositionLocalOf<BackdropSampler?> { null }

/** 把采样器装到界面根节点；SYSTEM / 低档设备 / 经典与 iOS 真玻璃皮肤完全不分配位图、不启动定时器。 */
@Composable
fun GlassBackdropHost(active: Boolean = true, content: @Composable () -> Unit) {
    val view = LocalView.current
    val cfg = LocalGlassConfig.current
    val tier = LocalGlassTier.current
    // v3.43：经典与 iOS 皮肤走 Kyant layerBackdrop，播放页含 SurfaceView 绝不抓屏；
    // 仅在 NEO/流体非播放页且 LIQUID + FULL 档时按需启用。
    val enabled = active && cfg.mode == GlassMode.LIQUID && GlassCapabilities.canRefract(tier)
    val sampler = remember(view, enabled) {
        if (enabled) runCatching { BackdropSampler(view) }.getOrNull() else null
    }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(sampler, cfg.mode, owner) {
        val s = sampler ?: return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                s.capture()
                delay(BackdropSampler.CAPTURE_INTERVAL_MS)
            }
        }
    }
    DisposableEffect(sampler) { onDispose { sampler?.release() } }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalBackdropSampler provides sampler,
        content = content
    )
}

/**
 * 由真实背景 + 边缘折射 AGSL 生成 GPU RenderEffect。
 * 每个玻璃控件持有自己的 RuntimeShader（uniform 与自身位置/尺寸绑定），
 * 但共享同一个 [BackdropSampler] 的位图输入。
 */
@RequiresApi(33)
fun EdgeLensShader.createLens(
    sampler: BackdropSampler,
    wPx: Float, hPx: Float, radiusPx: Float, bandPx: Float,
    intensity: Float, offsetX: Float, offsetY: Float
): RenderEffect? {
    val backdrop = sampler.backdropShader() ?: return null
    return runCatching {
        val rt = RuntimeShader(AGSL)
        rt.setInputBuffer("uBackdrop", backdrop)
        sampler.register(rt)
        rt.setFloatUniform("uSize", wPx, hPx)
        rt.setFloatUniform("uOffset", offsetX, offsetY)
        rt.setFloatUniform("uRadius", radiusPx)
        rt.setFloatUniform("uEdgeBand", bandPx)
        rt.setFloatUniform("uRefraction", 10f * wPx / 1000f + 6f)
        rt.setFloatUniform("uDepth", 8f)
        rt.setFloatUniform("uChroma", 0.004f)
        rt.setFloatUniform("uIntensity", intensity.coerceIn(0f, 1f))
        // 先轻微柔化真实背景，再进折射 shader；避免像素级噪点被边缘放大
        val refracted = RenderEffect.createShaderEffect(rt)
        RenderEffect.createBlurEffect(1.2f, 1.2f, refracted, Shader.TileMode.CLAMP)
    }.getOrNull()
}
