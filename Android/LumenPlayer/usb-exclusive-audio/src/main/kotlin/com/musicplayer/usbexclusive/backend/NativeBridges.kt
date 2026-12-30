package com.musicplayer.usbexclusive.backend

import com.musicplayer.usbexclusive.logging.BitPerfectLogger

/**
 * Kotlin ⇄ C++ NDK 桥接声明。
 * 对应 C++ 文件：src/main/cpp/jni_bridge.cpp
 */
object NativeBridges {
    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadError: String? = null

    init {
        try {
            System.loadLibrary("usb_exclusive_audio")
            loaded = true
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t::class.java.simpleName
            BitPerfectLogger.e("未能加载 native 库 libusb_exclusive_audio.so：$loadError", t)
        }
    }

    fun isAvailable(): Boolean = loaded
    fun getLoadError(): String? = loadError

    // ==================== AAudio Exclusive Engine ====================
    external fun nativeAAudioCreate(): Long
    external fun nativeAAudioDestroy(handle: Long)
    external fun nativeAAudioOpen(
        handle: Long,
        deviceId: Int,
        sampleRate: Int,
        channelCount: Int,
        formatCode: Int, // 1=I16, 2=I24_PACKED, 3=I32, 4=FLOAT
        requireExclusive: Boolean
    ): IntArray // [status, actualRate, actualCh, actualFmt, actualSharingMode, actualPerfMode, actualDeviceId, burstFrames, bufferCap]
    external fun nativeAAudioStart(handle: Long): Int
    external fun nativeAAudioPause(handle: Long): Int
    external fun nativeAAudioFlush(handle: Long): Int
    external fun nativeAAudioClose(handle: Long)
    external fun nativeAAudioWrite(handle: Long, data: ByteArray, offset: Int, length: Int): Int
    external fun nativeAAudioIsDisconnected(handle: Long): Boolean
    external fun nativeAAudioSetCallback(handle: Long, callback: AAudioNativeCallback?)

    // ==================== USB Direct (usbdevfs) Engine ====================
    external fun nativeUsbDirectCreate(): Long
    external fun nativeUsbDirectDestroy(handle: Long)
    external fun nativeUsbDirectProbe(
        handle: Long,
        rawDescriptors: ByteArray
    ): IntArray // [status, uacVersion, numAltSettings, clockSourceId, featureUnitId, hasHwVolume, hasHwMute, minDbX256, maxDbX256, resDbX256]
    external fun nativeUsbDirectOpen(
        handle: Long,
        usbFd: Int,
        rawDescriptors: ByteArray,
        sampleRate: Int,
        bitDepth: Int,
        channelCount: Int,
        isDsd: Boolean,
        preferNativeDsd: Boolean,
        dsdLsbFirst: Boolean
    ): IntArray // [status, actualRate, actualBitDepth, actualDsdMode(0=none,1=native,2=dop), hasHwVol, hasHwMute, minDbX256, maxDbX256, resDbX256, curDbX256, altSetting, epOut, epFeedback, uacVersion]
    external fun nativeUsbDirectStart(handle: Long): Int
    external fun nativeUsbDirectPause(handle: Long): Int
    external fun nativeUsbDirectFlush(handle: Long): Int
    external fun nativeUsbDirectClose(handle: Long)
    external fun nativeUsbDirectWrite(handle: Long, data: ByteArray, offset: Int, length: Int): Int
    external fun nativeUsbDirectSetHardwareVolume(handle: Long, dbX256: Int): Int
    external fun nativeUsbDirectSetHardwareMute(handle: Long, muted: Boolean): Int
    /** USBDAC 风格实时位完美审计（14 项，布局同 BitPerfectVerdict.fromNative）。 */
    external fun nativeUsbDirectGetVerdict(handle: Long): IntArray
    external fun nativeUsbDirectGetLastError(handle: Long): String
    external fun nativeUsbDirectIsDisconnected(handle: Long): Boolean
    external fun nativeUsbDirectSetCallback(handle: Long, callback: UsbDirectNativeCallback?)

    // ==================== Bit-exact DSD Packer Helpers ====================
    external fun nativePackDoP32(
        src: ByteArray,
        srcOff: Int,
        srcBytes: Int,
        channels: Int,
        lsbFirst: Boolean,
        markerToggleState: Int, // 0 or 1
        dst: ByteArray,
        dstOff: Int
    ): IntArray // [bytesWritten, nextMarkerToggleState]
}

interface AAudioNativeCallback {
    fun onDisconnected(errorCode: Int)
}

interface UsbDirectNativeCallback {
    fun onDisconnected(reasonCode: Int)
}
