package com.duplayer.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/**
 * 全局唯一的低帧率动效时钟：返回「已运行毫秒数」的 [State]。
 *
 * 设计铁律（v3.4）：
 * 1) **只有一个 State**。一个屏幕上的所有动画共用同一份时钟，每 tick 只写一次状态，
 *    Canvas 每 tick 只重绘一次（不再是一个动画一个 State、各自触发一次全屏重绘）。
 * 2) **只允许在绘制阶段读 `clock.value`**（`Canvas { }` / `graphicsLayer { }` 的 lambda 内）。
 *    在那里读状态只会让「绘制/图层」失效，绝不触发组合阶段的重组；
 *    一旦在 composable 体内读成 Float，读操作就落到组合阶段，会把整个 composable 重组。
 * 3) 退到后台（非 RESUMED）自动停摆，回前台继续，杜绝后台空转耗电。
 *
 * @param fps 每秒推进的次数，内部限制在 6..30。
 * @param label 记忆键，同一屏内多处使用必须给不同 label。
 */
@Composable
internal fun rememberLoopClock(fps: Int = 20, label: String = ""): State<Long> {
    val st = remember(label) { mutableLongStateOf(0L) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(label, fps, owner) {
        val step = (1000 / fps.coerceIn(6, 30)).toLong()
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(step)
                st.longValue += step
            }
        }
    }
    return st
}

/** 线性相位 0..1（等价 `tween(periodMs, LinearEasing)` 不重复模式） */
private fun linearPhase(elapsedMs: Long, periodMs: Int): Float {
    val period = periodMs.toLong().coerceAtLeast(1L)
    return (elapsedMs % period).toFloat() / period.toFloat()
}

/** 三角波相位 0→1→0（等价 `RepeatMode.Reverse`） */
private fun triPhase(elapsedMs: Long, periodMs: Int): Float {
    val p = linearPhase(elapsedMs, periodMs)
    return if (p <= 0.5f) p * 2f else (1f - p) * 2f
}

/**
 * 流光背景 —— 三个缓慢漂移的渐变光球，强度可调。
 *
 * @param clock 可由同屏父级注入共享时钟（如播放页音频舞台，与频谱/唱片同源）。
 *              不传则自建 12fps 时钟：三球共用这一份时钟，每 tick 只重绘一次。
 */
@Composable
fun AuroraBackground(
    modifier: Modifier = Modifier,
    intensity: Float = 1f,
    clock: State<Long>? = null
) {
    val c = clock ?: rememberLoopClock(fps = 12, label = "aurora")

    Canvas(modifier.fillMaxSize()) {
        val e = c.value              // 绘制阶段读取：只失效绘制，不触发重组
        val a1 = triPhase(e, 22000)
        val a2 = triPhase(e, 28000)
        val a3 = triPhase(e, 19000)
        val w = size.width
        val h = size.height
        val k = intensity.coerceIn(0f, 1.5f)
        drawRect(brush = Brush.linearGradient(listOf(Bg, Bg2)))

        fun orb(cx: Float, cy: Float, r: Float, color: Color, alpha: Float) {
            val center = Offset(cx, cy)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color.copy(alpha = (alpha * k).coerceIn(0f, 1f)), Color.Transparent),
                    center = center, radius = r
                ),
                radius = r, center = center
            )
        }
        orb(w * (0.15f + 0.12f * a1), h * (0.05f + 0.1f * a1), w * 0.75f, Violet, 0.24f)
        orb(w * (0.95f - 0.18f * a2), h * (0.1f + 0.18f * a2), w * 0.62f, Cyan, 0.16f)
        orb(w * (0.55f - 0.15f * a3), h * (0.95f - 0.2f * a3), w * 0.58f, Pink, 0.13f)
    }
}

/**
 * 音频专属：流光频谱柱（随播放节奏起伏的视觉化动效）。
 *
 * @param clock 可由同屏的父级（如播放页 AudioStage）注入一份共享时钟；
 *              不传则自建 20fps 时钟。共享时整屏每 tick 只重绘一次。
 */
@Composable
fun AudioSpectrum(
    modifier: Modifier = Modifier,
    playing: Boolean,
    bars: Int = 48,
    intensity: Float = 1f,
    clock: State<Long>? = null
) {
    val c = clock ?: rememberLoopClock(fps = 20, label = "spectrum")
    Canvas(modifier) {
        val e = c.value              // 绘制阶段读取
        val period = if (playing) 2600 else 9000
        val phase = linearPhase(e, period) * (2f * PI).toFloat()
        // 呼吸：0.35..1 的三角波（原 FastOutSlowIn 缓动在 20fps 下视觉等价）
        val breathe = 0.35f + 0.65f * triPhase(e, 1800)
        val w = size.width
        val h = size.height
        val gap = w / bars
        val bw = gap * 0.56f
        for (i in 0 until bars) {
            val t = i.toFloat() / bars
            val wave = (sin(phase * 1.7f + t * 9.4f) * 0.5f + 0.5f) *
                (sin(phase * 0.63f + t * 4.1f) * 0.5f + 0.5f)
            val envelope = sin(t * PI.toFloat())
            val amp = if (playing) (0.18f + wave * 0.82f) * envelope * breathe
                      else 0.06f * envelope
            val bh = (h * amp * intensity).coerceAtLeast(2f)
            val x = i * gap + gap * 0.22f
            val color = when {
                t < 0.33f -> Violet
                t < 0.66f -> Cyan
                else -> Pink
            }
            drawRoundRect(
                brush = Brush.verticalGradient(
                    listOf(color.copy(0.25f), color.copy(0.95f)),
                    startY = h - bh, endY = h
                ),
                topLeft = Offset(x, h - bh),
                size = androidx.compose.ui.geometry.Size(bw, bh),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(bw / 2, bw / 2)
            )
        }
    }
}

/**
 * 呼吸光环（唱片/播放按钮周围）。
 *
 * @param clock 同 [AudioSpectrum]，可由父级注入共享时钟。
 */
@Composable
fun PulseRings(
    modifier: Modifier = Modifier,
    color: Color = Cyan,
    playing: Boolean = true,
    clock: State<Long>? = null
) {
    val c = clock ?: rememberLoopClock(fps = 20, label = "pulse")
    Canvas(modifier) {
        val t = linearPhase(c.value, 2600)   // 绘制阶段读取
        val r = size.minDimension / 2f
        for (i in 0..2) {
            val p = ((t + i / 3f) % 1f)
            if (!playing && p > 0.2f) continue
            drawCircle(
                color = color.copy(alpha = (1f - p) * 0.18f),
                radius = r * (0.72f + p * 0.38f),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f)
            )
        }
    }
}
