package com.musicplayer.usbexclusive.logging

import android.util.Log
import com.musicplayer.usbexclusive.model.OutputSessionReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 统一诊断日志器。
 * 关键路径全部使用 TAG = "UsbExclusiveAudio"，便于使用 `adb logcat -s UsbExclusiveAudio` 实测验收。
 */
object BitPerfectLogger {
    const val TAG = "UsbExclusiveAudio"
    private const val MAX_HISTORY = 200

    private val history = ConcurrentLinkedDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun i(message: String) {
        Log.i(TAG, message)
        record("I", message)
    }

    fun w(message: String) {
        Log.w(TAG, message)
        record("W", message)
    }

    fun e(message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(TAG, message, throwable)
        } else {
            Log.e(TAG, message)
        }
        record("E", if (throwable != null) "$message | ${throwable.message}" else message)
    }

    /**
     * 每次打开流 / 切歌 / 自动降级后强制打印结构化核验快照。
     */
    fun logSessionReport(report: OutputSessionReport, event: String = "SESSION_OPEN") {
        val sb = StringBuilder()
        sb.append("[$event] ")
        sb.append("路线=").append(report.routeTier.name)
        sb.append(" (").append(report.routeTier.displayName).append(")")
        sb.append(" | 请求=").append(report.requestedSpec.label())
        sb.append(" | 实际输出=").append(report.actualSampleRate).append("Hz/").append(report.actualBitDepth).append("bit")
        sb.append(" (").append(report.actualEncodingName).append(")")
        sb.append(" | DSD模式=").append(report.dsdMode.name)
        sb.append(" | 是否BIT_PERFECT=").append(report.isStrictlyBitPerfect)
        sb.append(" | 是否绕过混音器=").append(report.bypassedMixer)
        sb.append(" | 采样率匹配=").append(report.isSampleRateMatched)
        sb.append(" | 音量策略=").append(report.volumeMode.name)
        sb.append(" | 输出设备=").append(report.deviceName)
        if (!report.downgradeReason.isNullOrBlank()) {
            sb.append(" | 降级原因=").append(report.downgradeReason)
        }
        if (report.warnings.isNotEmpty()) {
            sb.append(" | 提示=").append(report.warnings.joinToString("; "))
        }
        val line = sb.toString()
        if (report.isStrictlyBitPerfect) {
            i(line)
        } else {
            w(line)
        }
    }

    fun getRecentLogs(): List<String> = history.toList()

    fun clear() = history.clear()

    private fun record(level: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        history.addLast("$ts [$level] $message")
        while (history.size > MAX_HISTORY) {
            history.pollFirst()
        }
    }
}
