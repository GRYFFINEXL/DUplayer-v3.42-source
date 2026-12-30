package com.duplayer.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale

/**
 * 全局调色板：可变顶层变量 + DuPlayerTheme 组合时同步 applySkin()，
 * 让所有既有界面（含 Canvas 里直接引用的颜色）即时跟随皮肤，
 * 无需改动已验证的业务代码。
 */
var Bg: Color = Color(0xFF07070C)
    private set
var Surface: Color = Color(0xFF12121C)
    private set
var Violet: Color = Color(0xFF8B6CFF)
    private set
var Cyan: Color = Color(0xFF45E0FF)
    private set
var Pink: Color = Color(0xFFFF6FA5)
    private set
var Green: Color = Color(0xFF5CE6A8)
    private set
var Amber: Color = Color(0xFFFFC46B)
    private set
var Muted: Color = Color(0xFF8B8B9E)
    private set
var Bg2: Color = Color(0xFF0B0A14)
    private set
val Glass = Color(0x14FFFFFF)

val LocalSkinImage = compositionLocalOf { "" }

data class Skin(
    val id: Int,
    val zh: String,
    val en: String,
    val bg: Color,
    val bg2: Color,
    val surface: Color,
    val primary: Color,
    val secondary: Color,
    val accent: Color,
    val success: Color,
    val warn: Color,
    val muted: Color
)

/** 10 套科技感皮肤，id 0 为默认 */
val SKINS = listOf(
    Skin(0, "极光紫 · 默认", "Aurora · Default",
        Color(0xFF07070C), Color(0xFF0B0A14), Color(0xFF12121C),
        Color(0xFF45E0FF), Color(0xFF8B6CFF), Color(0xFFFF6FA5),
        Color(0xFF5CE6A8), Color(0xFFFFC46B), Color(0xFF8B8B9E)),
    Skin(1, "赛博青", "Cyber Cyan",
        Color(0xFF03131A), Color(0xFF06222E), Color(0xFF0A2631),
        Color(0xFF22F5E0), Color(0xFF0FA8C8), Color(0xFF7DF9FF),
        Color(0xFF3BE8B0), Color(0xFFFFD166), Color(0xFF7FA6B2)),
    Skin(2, "霓虹粉", "Neon Magenta",
        Color(0xFF14040F), Color(0xFF2A0A20), Color(0xFF260C1E),
        Color(0xFFFF5FB8), Color(0xFFB14BFF), Color(0xFFFF9E7A),
        Color(0xFF6BE7C0), Color(0xFFFFC46B), Color(0xFFB58AA8)),
    Skin(3, "深海蓝", "Deep Ocean",
        Color(0xFF030B1C), Color(0xFF071A33), Color(0xFF0A1C36),
        Color(0xFF4C9BFF), Color(0xFF6C6BFF), Color(0xFF52E0FF),
        Color(0xFF48D6A8), Color(0xFFFFCC7A), Color(0xFF7E93B5)),
    Skin(4, "熔岩橙", "Lava Amber",
        Color(0xFF150A05), Color(0xFF2A1408), Color(0xFF24120A),
        Color(0xFFFF9A3C), Color(0xFFFF5A36), Color(0xFFFFD36E),
        Color(0xFF9FE06B), Color(0xFFFFE08A), Color(0xFFB99A7E)),
    Skin(5, "翡翠绿", "Emerald",
        Color(0xFF04140E), Color(0xFF08271C), Color(0xFF0A211A),
        Color(0xFF3BE8A0), Color(0xFF12B886), Color(0xFF9BF6C4),
        Color(0xFF7BE86B), Color(0xFFFFD98A), Color(0xFF7FAE9A)),
    Skin(6, "星夜银", "Midnight Silver",
        Color(0xFF08090D), Color(0xFF141720), Color(0xFF151922),
        Color(0xFFB9C9E8), Color(0xFF7E8FB8), Color(0xFFE2E8F5),
        Color(0xFF8FD8BE), Color(0xFFE8C98F), Color(0xFF858CA0)),
    Skin(7, "量子红", "Quantum Red",
        Color(0xFF120508), Color(0xFF2A0810), Color(0xFF230A11),
        Color(0xFFFF4D6D), Color(0xFFC62368), Color(0xFFFF8FA3),
        Color(0xFF66D9A6), Color(0xFFFFC46B), Color(0xFFB08590)),
    Skin(8, "全息幻彩", "Holographic",
        Color(0xFF0A0714), Color(0xFF170E2B), Color(0xFF150F26),
        Color(0xFF9D7BFF), Color(0xFF4BE0FF), Color(0xFFFF77D4),
        Color(0xFF66E7C4), Color(0xFFFFD07A), Color(0xFF9A8DB8)),
    Skin(9, "暗金黑曜", "Obsidian Gold",
        Color(0xFF0A0906), Color(0xFF1A160C), Color(0xFF181409),
        Color(0xFFE8C15A), Color(0xFFA8842C), Color(0xFFFFDE96),
        Color(0xFF9CD07B), Color(0xFFFFE6A8), Color(0xFF9E967F)),
    Skin(10, "情人节 · 玫瑰信", "Valentine · Rose",
        Color(0xFF160610), Color(0xFF2A0A1C), Color(0xFF2E0E20),
        Color(0xFFFF8FB8), Color(0xFFE0578E), Color(0xFFFFC2D6),
        Color(0xFFFF9EA8), Color(0xFFFFD166), Color(0xFFC99AAC)),
    // v3.21：第四套 UI「iOS UI」的液态玻璃色板，让复用的历史 / 关于 / 属性 /
    // 权限 / 解码选择器浮层与 iOS 27 主界面保持同一套语义色。
    Skin(11, "iOS UI · 液态玻璃", "iOS UI · Liquid Glass",
        Color(0xFF05070E), Color(0xFF121526), Color(0xFF1B1F31),
        Color(0xFF4DA3FF), Color(0xFF7B7CFF), Color(0xFFFF6FA5),
        Color(0xFF32D974), Color(0xFFFFAF45), Color(0xFF9AA3C0))
)

fun skinOf(id: Int): Skin = SKINS.getOrElse(id) { SKINS[0] }

fun applySkin(id: Int) {
    val k = skinOf(id)
    Bg = k.bg; Bg2 = k.bg2; Surface = k.surface
    Cyan = k.primary; Violet = k.secondary; Pink = k.accent
    Green = k.success; Amber = k.warn; Muted = k.muted
}

private fun colors() = darkColorScheme(
    primary = Cyan,
    secondary = Violet,
    tertiary = Pink,
    background = Bg,
    surface = Surface,
    onPrimary = Color.Black,
    onSecondary = Color.White,
    onBackground = Color(0xFFF4F4F9),
    onSurface = Color(0xFFF4F4F9),
    onSurfaceVariant = Muted
)

/** 同步应用皮肤/语言（不能用 LaunchedEffect，否则会晚一帧） */
@Composable
fun DuPlayerTheme(
    skinId: Int = 0,
    language: Int = 0,
    customSkinPath: String = "",
    content: @Composable () -> Unit
) {
    remember(skinId) { applySkin(skinId); true }
    remember(language) { Lang.apply(language); true }
    CompositionLocalProvider(LocalSkinImage provides customSkinPath) {
        MaterialTheme(colorScheme = colors(), content = content)
    }
}

@Composable
fun LumenTheme(content: @Composable () -> Unit) = DuPlayerTheme(content = content)

/** 自定义图片皮肤层：IO 线程解码，避免大图阻塞主线程渲染；铺满 + 暗色蒙层 */
@Composable
fun CustomSkinBackdrop(path: String, dim: Float = 0.58f) {
    var bmp by remember(path) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(path) {
        bmp = if (path.isEmpty()) null
        else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
            } catch (_: Throwable) { null }
        }
    }
    val img = bmp
    if (img != null) {
        Box(Modifier.fillMaxSize()) {
            Image(bitmap = img, contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                Color.Black.copy(dim * 0.72f), Color.Black.copy(dim), Color.Black.copy(dim * 0.94f)
            ))))
        }
    }
}
