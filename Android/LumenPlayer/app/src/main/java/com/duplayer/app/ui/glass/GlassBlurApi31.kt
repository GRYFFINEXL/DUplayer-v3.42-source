package com.duplayer.app.ui.glass

import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.asComposeRenderEffect

/**
 * framework RenderEffect 只在 API 31+ 存在。
 * 单独成类，且只在 GlassCapabilities 确认 API>=31 后才会加载，
 * 保证低版本设备不会因类解析触发 NoClassDefFoundError。
 */
@RequiresApi(31)
internal object GlassBlurApi31 {
    fun create(radiusPx: Float) = RenderEffect
        .createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
        .asComposeRenderEffect()
}
