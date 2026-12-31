package com.duplayer.app.ui.glass

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    val config: Flow<GlassConfig> = ctx.glassDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p ->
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

/**
 * v3.43：液态玻璃唯一权威状态源（进程级单例，持久化仍走 duplayer_glass DataStore）。
 *
 * 解决旧版多处各自 new GlassStore + collectAsState(initial = GlassConfig()) 导致的：
 *  1. 切页/切皮肤首帧闪烁与状态不同步；
 *  2. 快速连点开关的协程竞态与回弹；
 *  3. 经典皮肤与 iOS 皮肤 tint/mode 状态撕裂。
 */
object GlassStateHolder {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var pendingWrites = 0

    private val _config = MutableStateFlow(GlassConfig())
    val config: StateFlow<GlassConfig> = _config.asStateFlow()

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            val store = GlassStore(app)
            scope.launch {
                store.config.collect { persisted ->
                    // 仅在没有未落盘的本地乐观写入时接受 DataStore 回放，避免快速连点被旧值覆盖
                    writeMutex.withLock {
                        if (pendingWrites == 0) {
                            _config.value = persisted
                        }
                    }
                }
            }
        }
    }

    fun setMode(mode: GlassMode) {
        val next = _config.value.copy(mode = mode)
        _config.value = next
        persistLatest()
    }

    fun setIntensity(v: Float) {
        val clamped = v.coerceIn(0f, 1f)
        val next = _config.value.copy(intensity = clamped)
        _config.value = next
        persistLatest()
    }

    fun setTint(v: Float) {
        val clamped = v.coerceIn(0f, 1f)
        val next = _config.value.copy(tint = clamped)
        _config.value = next
        persistLatest()
    }

    private fun persistLatest() {
        val ctx = appCtx ?: return
        synchronized(this) { pendingWrites++ }
        scope.launch {
            writeMutex.withLock {
                try {
                    val snapshot = _config.value
                    ctx.glassDataStore.edit { p ->
                        p[booleanPreferencesKey("glass_mode_liquid")] = snapshot.mode == GlassMode.LIQUID
                        p[floatPreferencesKey("glass_intensity")] = snapshot.intensity
                        p[floatPreferencesKey("glass_tint")] = snapshot.tint
                    }
                } catch (_: Throwable) {
                } finally {
                    synchronized(this@GlassStateHolder) {
                        pendingWrites = (pendingWrites - 1).coerceAtLeast(0)
                    }
                }
            }
        }
    }
}

/** 能力三档唯一出处：所有 SDK_INT 判断只允许出现在本文件 */
enum class GlassTier { FULL, BLUR, TINT }

/** 供所有 UI 皮肤共享的响应式液态玻璃配置与能力档位 */
val LocalGlassConfig = compositionLocalOf { GlassConfig() }
val LocalGlassTier = compositionLocalOf { GlassCapabilities.current }

/** 纯函数能力判定，便于单测验证所有 API / 省电 / 低内存 / Trim 组合 */
object GlassTierPolicy {
    fun evaluate(
        api: Int,
        lowRam: Boolean,
        powerSave: Boolean,
        trimmed: Boolean
    ): GlassTier = when {
        api < 31 || lowRam || powerSave || trimmed -> GlassTier.TINT
        api < 33 -> GlassTier.BLUR
        else -> GlassTier.FULL
    }

    /**
     * 仅在真正处于危急低内存时触发临时降档。
     * 注意 Android ComponentCallbacks2 常量值：
     *   TRIM_MEMORY_RUNNING_MODERATE = 5
     *   TRIM_MEMORY_RUNNING_LOW      = 10
     *   TRIM_MEMORY_RUNNING_CRITICAL = 15
     *   TRIM_MEMORY_UI_HIDDEN        = 20  (退后台/锁屏必发，绝不是低内存！)
     *   TRIM_MEMORY_BACKGROUND       = 40
     *   TRIM_MEMORY_MODERATE         = 60
     *   TRIM_MEMORY_COMPLETE         = 80
     * 旧代码 `level >= TRIM_MEMORY_RUNNING_LOW` 会把每次退后台(20)都判成低内存并永久锁死在 TINT。
     */
    fun shouldDegradeOnTrim(level: Int): Boolean =
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE

    fun canRefract(tier: GlassTier, api: Int = Build.VERSION.SDK_INT): Boolean =
        tier == GlassTier.FULL && api >= 33

    fun canBlur(tier: GlassTier, api: Int = Build.VERSION.SDK_INT): Boolean =
        tier != GlassTier.TINT && api >= 31
}

object GlassCapabilities {
    private val _tier = MutableStateFlow(GlassTier.TINT)
    val tierFlow: StateFlow<GlassTier> = _tier.asStateFlow()

    /** Compose 快照状态：任何降档/恢复立即驱动界面重组，不再滞后到下次切页 */
    var currentState by mutableStateOf(GlassTier.TINT)
        private set

    @Volatile
    var current: GlassTier = GlassTier.TINT
        private set

    private fun updateTier(tier: GlassTier) {
        current = tier
        currentState = tier
        _tier.value = tier
    }

    /** 启动/回前台/省电切换时重算能力档位 */
    fun compute(ctx: Context): GlassTier {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val lowRam = runCatching {
            (ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager)?.isLowRamDevice == true
        }.getOrDefault(false)
        val tier = GlassTierPolicy.evaluate(
            api = Build.VERSION.SDK_INT,
            lowRam = lowRam,
            powerSave = powerSave,
            trimmed = trimmed
        )
        updateTier(tier)
        return tier
    }

    /** 回前台时如果系统内存已恢复正常，清除一次性 trim 标志并重算档位 */
    fun onForegroundResume(ctx: Context): GlassTier {
        if (trimmed) {
            val stillLow = runCatching {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val mi = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(mi)
                mi.lowMemory
            }.getOrDefault(false)
            if (!stillLow) trimmed = false
        }
        return compute(ctx)
    }

    @Volatile
    var trimmed: Boolean = false

    fun onTrim(level: Int) {
        if (GlassTierPolicy.shouldDegradeOnTrim(level)) {
            trimmed = true
            updateTier(GlassTier.TINT)
        }
    }

    fun resetTrim() { trimmed = false }

    fun canRefract(tier: GlassTier = current): Boolean =
        GlassTierPolicy.canRefract(tier, Build.VERSION.SDK_INT)

    fun canBlur(tier: GlassTier = current): Boolean =
        GlassTierPolicy.canBlur(tier, Build.VERSION.SDK_INT)

    /**
     * GPU 磨砂模糊：唯一允许出现 SDK_INT 能力判断的地方。
     * Full/Blur 档才创建 framework RenderEffect；Tint 档零离屏分配。
     */
    fun blurRenderEffect(radiusPx: Float): androidx.compose.ui.graphics.RenderEffect? {
        if (!canBlur(current)) return null
        return runCatching { GlassBlurApi31.create(radiusPx) }.getOrNull()
    }

    /** 由 Monitor 在危急低内存时调用，统一降为 Tint 档 */
    fun forceTint() {
        trimmed = true
        updateTier(GlassTier.TINT)
    }
}

/** 便捷读取当前有效液态玻璃配置（自动初始化进程单例） */
@Composable
fun rememberGlassConfig(): GlassConfig = LocalGlassConfig.current

/** 高光角度：默认冻结中点；仅按下时偏 3~5°，松开 300ms spring(damping=0.85) 回中 */
object GlassHighlight {
    const val REST_ANGLE = 0f
    const val PRESSED_ANGLE = 4f
    const val SPRING_DAMPING = 0.85f
    const val RETURN_DURATION_MS = 300
}

