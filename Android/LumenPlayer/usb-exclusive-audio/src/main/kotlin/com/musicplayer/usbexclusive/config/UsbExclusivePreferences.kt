package com.musicplayer.usbexclusive.config

import android.content.Context
import com.musicplayer.usbexclusive.model.RoutePreference

/** DSD 传输模式偏好（对标海贝音乐：可手动选择 Native / DoP）。 */
enum class DsdModePreference(val displayName: String) {
    AUTO("自动（Native 优先，不支持时降级 DoP）"),
    NATIVE("Native DSD（原生 DSD，需 DAC 支持）"),
    DOP("DoP v1.1（DSD over PCM）")
}

/**
 * USB 独占输出设置持久化（默认关闭，严格满足需求）。
 * 如宿主机已使用 DataStore，可直接实现相同的读写接口替换。
 */
class UsbExclusivePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** “USB 独占输出（Bit-perfect）”开关，默认 false（关闭）。 */
    var isExclusiveEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /**
     * 路线偏好，默认稳定优先（不夺取 USB 接口）。
     * 真·全局独占一旦夺取接口而等时传输不成功，耳机会直接无声；默认必须保证出声，
     * 想体验全局硬件独占的用户再手动切到 AUTO / USB_DIRECT，并有出声看守自动降级兜底。
     */
    var routePreference: RoutePreference
        get() {
            val raw = prefs.getString(KEY_ROUTE_PREF, RoutePreference.AUTO_STABLE.name)
            return RoutePreference.entries.firstOrNull { it.name == raw } ?: RoutePreference.AUTO_STABLE
        }
        set(value) = prefs.edit().putString(KEY_ROUTE_PREF, value.name).apply()

    /** 当 DAC 无硬件音量时是否允许回退软件音量（默认允许并在 UI 明示“非完全位完美”）。 */
    var allowSoftwareVolumeFallback: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_SW_VOL, true)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_SW_VOL, value).apply()

    /** 仅在支持且已授权 USB Direct 时启用 Native DSD（否则自动降级 DoP）。 */
    var preferNativeDsd: Boolean
        get() = prefs.getBoolean(KEY_PREFER_NATIVE_DSD, true)
        set(value) = prefs.edit().putBoolean(KEY_PREFER_NATIVE_DSD, value).apply()

    /** DSD 传输模式偏好（AUTO / NATIVE / DOP），默认 AUTO。 */
    var dsdModePreference: DsdModePreference
        get() {
            val raw = prefs.getString(KEY_DSD_MODE, DsdModePreference.AUTO.name)
            return DsdModePreference.entries.firstOrNull { it.name == raw } ?: DsdModePreference.AUTO
        }
        set(value) = prefs.edit().putString(KEY_DSD_MODE, value.name).apply()

    /** 输出采样率 override（0 = 跟随文件原生采样率，位完美）。非 0 时为兼容模式（重采样，非位完美）。 */
    var sampleRateOverride: Int
        get() {
            val raw = prefs.getInt(KEY_SAMPLE_RATE_OVERRIDE, 0)
            return if (raw == 0 || raw in SUPPORTED_SAMPLE_RATES) raw else 0
        }
        set(value) = prefs.edit().putInt(
            KEY_SAMPLE_RATE_OVERRIDE,
            if (value == 0 || value in SUPPORTED_SAMPLE_RATES) value else 0
        ).apply()

    /**
     * 用户音量（0..1），跨切歌 / 重启持久化，避免每首歌重置音量。
     * 默认落在安全阈值而非 1.0（满幅）：开启独占时绝不能把耳机音量自动推到最大。
     */
    var userVolumeFraction: Float
        get() = prefs.getFloat(KEY_USER_VOLUME, SafeVolumePolicy.DEFAULT_FRACTION)
        set(value) = prefs.edit().putFloat(KEY_USER_VOLUME, value.coerceIn(0f, 1f)).apply()

    /** 退出/拔出时是否记住上次 DAC 硬件音量（dB）。 */
    fun saveDacVolumeDb(vidPid: String, db: Float) {
        prefs.edit().putFloat("$KEY_DAC_VOL_PREFIX$vidPid", db).apply()
    }

    fun getDacVolumeDb(vidPid: String, defaultDb: Float): Float {
        return prefs.getFloat("$KEY_DAC_VOL_PREFIX$vidPid", defaultDb)
    }

    companion object {
        private const val PREFS_NAME = "usb_exclusive_audio_prefs"
        private const val KEY_ENABLED = "usb_exclusive_enabled"
        private const val KEY_ROUTE_PREF = "usb_exclusive_route_pref"
        private const val KEY_ALLOW_SW_VOL = "usb_exclusive_allow_sw_vol"
        private const val KEY_PREFER_NATIVE_DSD = "usb_exclusive_prefer_native_dsd"
        private const val KEY_DSD_MODE = "usb_exclusive_dsd_mode"
        private const val KEY_SAMPLE_RATE_OVERRIDE = "usb_exclusive_sample_rate_override"
        private const val KEY_USER_VOLUME = "usb_exclusive_user_volume"
        private const val KEY_DAC_VOL_PREFIX = "dac_vol_db_"

        /** 设置页与引擎共用的合法输出采样率（0 = 跟随文件）。 */
        val SUPPORTED_SAMPLE_RATES: List<Int> = listOf(
            44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000
        )
    }
}
