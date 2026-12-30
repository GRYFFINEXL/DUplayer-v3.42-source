package com.duplayer.app.ui.glass

import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.glassDataStore by preferencesDataStore("duplayer_glass")

enum class GlassMode { SYSTEM, LIQUID }

// v3.41 修改：新增 tint（液态玻璃外观，透明 ↔ 着色），intensity 仍归其它三套皮肤使用。
data class GlassConfig(
    val mode: GlassMode = GlassMode.LIQUID,
    val intensity: Float = 0.78f,
    val tint: Float = 0.3f
)

/** GlassMode / 通透度走 DataStore，严禁进 SharedPreferences */
class GlassStore(private val ctx: Context) {
    val config: Flow<GlassConfig> = ctx.glassDataStore.data.map { p ->
        GlassConfig(
            mode = if (p[KEY_MODE] == false) GlassMode.SYSTEM else GlassMode.LIQUID,
            intensity = (p[KEY_INTENSITY] ?: 0.78f).coerceIn(0f, 1f),
            tint = (p[KEY_TINT] ?: 0.3f).coerceIn(0f, 1f)
        )
    }

    suspend fun setMode(mode: GlassMode) {
        ctx.glassDataStore.edit { it[KEY_MODE] = mode == GlassMode.LIQUID }
    }

    suspend fun setIntensity(v: Float) {
        ctx.glassDataStore.edit { it[KEY_INTENSITY] = v.coerceIn(0f, 1f) }
    }

    /** v3.41：只给 iOS 皮肤的「液态玻璃外观」滑杆用，键 glass_tint */
    suspend fun setTint(v: Float) {
        ctx.glassDataStore.edit { it[KEY_TINT] = v.coerceIn(0f, 1f) }
    }

    companion object {
        private val KEY_MODE = booleanPreferencesKey("glass_mode_liquid")
        private val KEY_INTENSITY = floatPreferencesKey("glass_intensity")
        private val KEY_TINT = floatPreferencesKey("glass_tint")
    }
}

/** 能力三档唯一出处：所有 SDK_INT 判断只允许出现在本文件 */
enum class GlassTier { FULL, BLUR, TINT }

object GlassCapabilities {
    @Volatile
    var current: GlassTier = GlassTier.TINT
        private set

    /** 启动时算一次并缓存；低内存 / 省电 / 减弱透明度 → Tint，API33+ → Full，API31~32 → Blur */
    fun compute(ctx: Context): GlassTier {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val lowRam = runCatching {
            (ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
        val reduceTransparency = runCatching {
            android.provider.Settings.Secure.getInt(
                ctx.contentResolver, "accessible_display_daltonizer_enabled", 0
            ) == 1
        }.getOrDefault(false)
        val api = Build.VERSION.SDK_INT
        val tier = when {
            api < 31 || lowRam || powerSave || reduceTransparency || trimmed -> GlassTier.TINT
            api < 33 -> GlassTier.BLUR
            else -> GlassTier.FULL
        }
        current = tier
        return tier
    }

    @Volatile
    var trimmed: Boolean = false

    /** onTrimMemory(TRIM_MEMORY_RUNNING_LOW) → 降档 */
    fun onTrim(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            trimmed = true
            current = GlassTier.TINT
        } else if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            trimmed = true
            current = GlassTier.TINT
        }
    }

    fun resetTrim() { trimmed = false }

    /**
     * GPU 磨砂模糊：唯一允许出现 SDK_INT 能力判断的地方。
     * Full/Blur 档才创建 framework RenderEffect；Tint 档零离屏分配。
     */
    fun blurRenderEffect(radiusPx: Float): androidx.compose.ui.graphics.RenderEffect? {
        if (Build.VERSION.SDK_INT < 31 || current == GlassTier.TINT) return null
        return runCatching { GlassBlurApi31.create(radiusPx) }.getOrNull()
    }

    /** 由 Monitor 在低内存 / 省电时调用，统一降为 Tint 档 */
    fun forceTint() {
        trimmed = true
        current = GlassTier.TINT
    }
}

/** 高光角度：默认冻结中点；仅按下时偏 3~5°，松开 300ms spring(damping=0.85) 回中 */
object GlassHighlight {
    const val REST_ANGLE = 0f
    const val PRESSED_ANGLE = 4f
    const val SPRING_DAMPING = 0.85f
    const val RETURN_DURATION_MS = 300
}
