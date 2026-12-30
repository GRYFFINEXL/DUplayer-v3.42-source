package com.musicplayer.usbexclusive.backend

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.DsdMode
import com.musicplayer.usbexclusive.model.ExclusiveAudioException
import com.musicplayer.usbexclusive.model.ExclusiveErrorCode
import com.musicplayer.usbexclusive.model.HardwareVolumeInfo
import com.musicplayer.usbexclusive.model.OutputSessionReport
import com.musicplayer.usbexclusive.model.RouteTier
import com.musicplayer.usbexclusive.model.VolumeMode
import com.musicplayer.usbexclusive.usb.UsbHotplugMonitor

/**
 * Tier 1：真·全局硬件独占后端（对标海贝音乐 / UAPP）。
 *
 * 原理：
 * 1. 通过 UsbManager 打开已授权 USB DAC，拿到 fileDescriptor 与 rawDescriptors。
 * 2. 在 C++ 层通过 Linux usbdevfs (`USBDEVFS_DISCONNECT_CLAIM`) 从内核 snd-usb-audio 手里夺取 AudioStreaming 接口。
 * 3. 解析 UAC1 / UAC2 描述符，直接对 Clock Source (UAC2) 或 Endpoint (UAC1) 下发 SET_CUR 设定原生采样率，
 *    再 GET_CUR 读回校验（probe-request-verify）。
 * 4. 以异步/自适应等时传输 (isochronous URB pool) 直接发送原始 PCM / Native DSD / DoP 数据，完全绕过 AudioFlinger。
 * 5. 默认通过 UAC Feature Unit 控制 DAC 硬件音量；无硬件音量时如实标注回退软件音量（非完全位完美）。
 * 6. 退出/关闭/拔出时丢弃 URB、altsetting 归 0、释放接口并 `USBDEVFS_CONNECT` 归还给内核音频驱动。
 */
class UsbDirectBackend(
    private val usbMonitor: UsbHotplugMonitor,
    private val targetDevice: UsbDevice,
    private val preferNativeDsd: Boolean = true,
    private val allowSoftwareVolumeFallback: Boolean = true
) : ExclusiveAudioBackend {

    override val tier: RouteTier = RouteTier.USB_DIRECT

    override var currentReport: OutputSessionReport? = null
        private set

    override var onDisconnected: ((reason: String) -> Unit)? = null

    private var nativeHandle: Long = 0L
    private var connection: UsbDeviceConnection? = null
    private var hwVolInfo: HardwareVolumeInfo = HardwareVolumeInfo(supported = false)

    override fun open(spec: AudioSpec): OutputSessionReport {
        close()

        if (!NativeBridges.isAvailable()) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.NATIVE_LIB_UNAVAILABLE,
                "native 库不可用，无法启动 USB Direct 真独占：${NativeBridges.getLoadError()}"
            )
        }

        if (!usbMonitor.hasPermission(targetDevice)) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.USB_PERMISSION_DENIED,
                "尚未获得 USB DAC 授权，请先点击“请求 USB 权限”并在系统弹窗中允许访问 ${targetDevice.productName}"
            )
        }

        val conn = usbMonitor.openDevice(targetDevice)
            ?: throw ExclusiveAudioException(
                ExclusiveErrorCode.USB_CLAIM_FAILED,
                "UsbManager.openDevice() 返回 null：${targetDevice.productName}"
            )

        val fd = conn.fileDescriptor
        val rawDesc = conn.rawDescriptors
        if (fd < 0 || rawDesc == null || rawDesc.isEmpty()) {
            conn.close()
            throw ExclusiveAudioException(
                ExclusiveErrorCode.USB_CLAIM_FAILED,
                "无法获取 USB 文件描述符或原始描述符 (fd=$fd)"
            )
        }

        val handle = NativeBridges.nativeUsbDirectCreate()
        if (handle == 0L) {
            conn.close()
            throw ExclusiveAudioException(
                ExclusiveErrorCode.STREAM_OPEN_FAILED,
                "nativeUsbDirectCreate 失败"
            )
        }

        NativeBridges.nativeUsbDirectSetCallback(handle, object : UsbDirectNativeCallback {
            override fun onDisconnected(reasonCode: Int) {
                BitPerfectLogger.w("USB Direct 异步断开通知: reasonCode=$reasonCode")
                onDisconnected?.invoke("USB Direct 设备断开或等时传输中断 (code=$reasonCode)")
            }
        })

        val result = NativeBridges.nativeUsbDirectOpen(
            handle = handle,
            usbFd = fd,
            rawDescriptors = rawDesc,
            sampleRate = if (spec.isDsd) spec.dsdBitRate else spec.sampleRate,
            bitDepth = spec.bitDepth,
            channelCount = spec.channelCount,
            isDsd = spec.isDsd,
            preferNativeDsd = preferNativeDsd && spec.preferredDsdMode == DsdMode.NATIVE_DSD,
            dsdLsbFirst = spec.dsdLsbFirst
        )

        // [status, actualRate, actualBitDepth, actualDsdMode, hasHwVol, hasHwMute, minDbX256, maxDbX256, resDbX256, curDbX256, altSetting, epOut, epFeedback, uacVersion]
        val status = result.getOrElse(0) { -1 }
        if (status != 0) {
            val errMsg = NativeBridges.nativeUsbDirectGetLastError(handle)
            NativeBridges.nativeUsbDirectSetCallback(handle, null)
            NativeBridges.nativeUsbDirectClose(handle)
            NativeBridges.nativeUsbDirectDestroy(handle)
            conn.close()
            val errCode = when (status) {
                -2 -> ExclusiveErrorCode.UNSUPPORTED_SAMPLE_RATE
                -3 -> ExclusiveErrorCode.UNSUPPORTED_DSD_MODE
                else -> ExclusiveErrorCode.USB_CLAIM_FAILED
            }
            throw ExclusiveAudioException(errCode, "USB Direct 打开失败 (code=$status)：$errMsg")
        }

        val actualRate = result[1]
        val actualBitDepth = result[2]
        val actualDsdMode = when (result[3]) {
            1 -> DsdMode.NATIVE_DSD
            2 -> DsdMode.DOP
            else -> DsdMode.NONE
        }
        val hasHwVol = result[4] != 0
        val hasHwMute = result[5] != 0
        val minDb = result[6] / 256.0f
        val maxDb = result[7] / 256.0f
        val resDb = (result[8] / 256.0f).takeIf { it > 0f } ?: 0.5f
        val curDb = result[9] / 256.0f
        val altSetting = result[10]
        val epOut = result[11]
        val epFb = result[12]
        val uacVersion = result[13]

        hwVolInfo = HardwareVolumeInfo(
            supported = hasHwVol,
            muteSupported = hasHwMute,
            minDb = minDb,
            maxDb = maxDb,
            stepDb = resDb,
            currentDb = curDb
        )

        val warnings = mutableListOf<String>()
        val volumeMode = when {
            hasHwVol -> VolumeMode.DAC_HARDWARE
            allowSoftwareVolumeFallback -> {
                warnings += "该 DAC 未暴露 UAC Feature Unit 硬件音量，已回退软件音量（当前非完全位完美）"
                VolumeMode.SOFTWARE_FALLBACK
            }
            else -> {
                warnings += "该 DAC 无硬件音量，已锁定 0dB 满幅数字输出（请用外接耳放旋钮调音）"
                VolumeMode.DAC_HARDWARE
            }
        }

        val expectedRate = when (actualDsdMode) {
            DsdMode.NATIVE_DSD -> spec.nativeDsdFrameRate()
            DsdMode.DOP -> spec.dopCarrierSampleRate()
            DsdMode.NONE -> spec.sampleRate
        }
        val rateMatched = (actualRate == expectedRate)
        if (!rateMatched) {
            warnings += "请求速率 ${expectedRate}Hz，DAC 读回校验为 ${actualRate}Hz"
        }
        if (spec.isDsd && actualDsdMode == DsdMode.DOP && preferNativeDsd) {
            warnings += "DAC 未开放兼容的 Native DSD altsetting，已自动无损切换为 DoP v1.1"
        }

        val vidPid = String.format("%04X:%04X", targetDevice.vendorId, targetDevice.productId)
        val deviceName = "${targetDevice.productName ?: "USB DAC"} [$vidPid | UAC$uacVersion alt=$altSetting ep=0x${epOut.toString(16)}" +
            (if (epFb != 0) " fb=0x${epFb.toString(16)}" else "") + "]"

        val report = OutputSessionReport(
            routeTier = RouteTier.USB_DIRECT,
            requestedSpec = spec,
            actualSampleRate = actualRate,
            actualBitDepth = actualBitDepth,
            actualEncodingName = when (actualDsdMode) {
                DsdMode.NATIVE_DSD -> "NATIVE_DSD_${actualBitDepth}BIT"
                DsdMode.DOP -> "DOP_V1_1_IN_${actualBitDepth}BIT"
                DsdMode.NONE -> "RAW_USB_PCM_${actualBitDepth}BIT"
            },
            dsdMode = actualDsdMode,
            isSampleRateMatched = rateMatched,
            isBitDepthMatched = spec.isDsd || actualBitDepth == spec.bitDepth,
            // USBDAC 红线：不预先自称 Verified，由 native 总线审计 + 引擎实时判决后刷新
            isBitPerfect = false,
            bitPerfectDetail = "等待 USB 总线载荷审计（USBDAC 风格 Verified 判决）",
            bypassedMixer = true,
            isExclusiveHardwareClaim = true,
            volumeMode = volumeMode,
            hardwareVolumeInfo = hwVolInfo,
            deviceName = deviceName,
            warnings = warnings
        )

        nativeHandle = handle
        connection = conn
        currentReport = report
        BitPerfectLogger.logSessionReport(report, "USB_DIRECT_OPEN")
        return report
    }

    override fun start() {
        val h = nativeHandle
        if (h == 0L) return
        val rc = NativeBridges.nativeUsbDirectStart(h)
        if (rc != 0) {
            val err = NativeBridges.nativeUsbDirectGetLastError(h)
            throw ExclusiveAudioException(
                ExclusiveErrorCode.STREAM_OPEN_FAILED,
                "USB Direct 等时传输启动失败 (rc=$rc)：$err"
            )
        }
    }

    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        val h = nativeHandle
        if (h == 0L) return -1
        return NativeBridges.nativeUsbDirectWrite(h, data, offset, length)
    }

    override fun pause() {
        val h = nativeHandle
        if (h != 0L) {
            NativeBridges.nativeUsbDirectPause(h)
        }
    }

    override fun flush() {
        val h = nativeHandle
        if (h != 0L) {
            NativeBridges.nativeUsbDirectFlush(h)
        }
    }

    override fun setHardwareVolumeDb(db: Float): Boolean {
        val h = nativeHandle
        if (h == 0L || !hwVolInfo.supported) return false
        val clamped = db.coerceIn(hwVolInfo.minDb, hwVolInfo.maxDb)
        val dbX256 = (clamped * 256.0f).toInt()
        val ok = NativeBridges.nativeUsbDirectSetHardwareVolume(h, dbX256) == 0
        if (ok) {
            hwVolInfo = hwVolInfo.copy(currentDb = clamped)
        }
        return ok
    }

    override fun setHardwareMute(muted: Boolean): Boolean {
        val h = nativeHandle
        if (h == 0L || !hwVolInfo.muteSupported) return false
        val ok = NativeBridges.nativeUsbDirectSetHardwareMute(h, muted) == 0
        if (ok) {
            hwVolInfo = hwVolInfo.copy(muted = muted)
        }
        return ok
    }

    /** USBDAC 风格：把 native 等时传输/反馈/载荷审计计数交给引擎做最终判决。 */
    override fun verdictAudit(): IntArray? {
        val h = nativeHandle
        if (h == 0L || !NativeBridges.isAvailable()) return null
        return runCatching { NativeBridges.nativeUsbDirectGetVerdict(h) }.getOrNull()
    }

    override fun applyVerdict(verified: Boolean, blocker: String?, detail: String?, counters: String?) {
        val r = currentReport ?: return
        currentReport = r.copy(
            isBitPerfect = verified,
            bitPerfectBlocker = blocker,
            bitPerfectDetail = detail,
            verdictCounters = counters
        )
    }

    override fun close() {
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) {
            runCatching {
                NativeBridges.nativeUsbDirectSetCallback(h, null)
                NativeBridges.nativeUsbDirectClose(h)
                NativeBridges.nativeUsbDirectDestroy(h)
            }
        }
        val conn = connection
        connection = null
        if (conn != null) {
            runCatching { conn.close() }
        }
        currentReport = null
        hwVolInfo = HardwareVolumeInfo(supported = false)
        BitPerfectLogger.i("USB Direct 后端已完全释放，设备已归还系统内核 snd-usb-audio")
    }
}
