package com.musicplayer.usbexclusive.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.UsbDacInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * USB DAC 热插拔、设备匹配与权限授权管理器。
 *
 * 完整兼容 Android 12–14+：
 * - 使用显式 Intent（setPackage）+ FLAG_MUTABLE 创建 USB 权限 PendingIntent，避免 Android 14+ 崩溃。
 * - 使用 RECEIVER_EXPORTED / RECEIVER_NOT_EXPORTED 区分系统广播与应用内权限回调。
 * - 同时监听 UsbManager 热插拔广播与 AudioManager AudioDeviceCallback，并关联两种视角。
 */
class UsbHotplugMonitor(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onDacAttached(dac: UsbDacInfo)
        fun onDacDetached(dac: UsbDacInfo)
        fun onUsbPermissionResult(dac: UsbDacInfo, granted: Boolean)
        /** 系统 USB 音频输出设备列表变化（部分机型插入小尾巴只发 AudioDeviceCallback）。 */
        fun onAudioDevicesChanged(dac: UsbDacInfo?)
        fun onAudioBecomingNoisy()
    }

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val permissionAction = "${appContext.packageName}.ACTION_USB_DAC_PERMISSION"
    private var registered = false

    private val _currentDac = MutableStateFlow<UsbDacInfo?>(null)
    val currentDac: StateFlow<UsbDacInfo?> = _currentDac.asStateFlow()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device = extractUsbDevice(intent) ?: return
                    if (!isUsbAudioDevice(device)) return
                    BitPerfectLogger.i("检测到 USB DAC 插入: ${device.productName} (${formatVidPid(device)})")
                    val info = buildDacInfo(device)
                    _currentDac.value = info
                    listener.onDacAttached(info)
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = extractUsbDevice(intent) ?: return
                    val prev = _currentDac.value
                    if (prev != null && prev.deviceName == device.deviceName) {
                        BitPerfectLogger.w("检测到 USB DAC 拔出: ${prev.productName} (${prev.vidPidHex})")
                        _currentDac.value = null
                        listener.onDacDetached(prev)
                    } else if (isUsbAudioDevice(device)) {
                        val info = buildDacInfo(device)
                        listener.onDacDetached(info)
                    }
                }

                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> {
                    BitPerfectLogger.w("收到 ACTION_AUDIO_BECOMING_NOISY（音频输出即将断开）")
                    listener.onAudioBecomingNoisy()
                }
            }
        }
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != permissionAction) return
            val device = extractUsbDevice(intent) ?: return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            BitPerfectLogger.i("USB 权限授权结果: ${device.productName} (${formatVidPid(device)}) -> granted=$granted")
            val info = buildDacInfo(device)
            _currentDac.value = info
            listener.onUsbPermissionResult(info, granted)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { isUsbOutputAudioDevice(it) }) {
                // 部分机型插入小尾巴只发 AudioDeviceCallback，不发 UsbManager 广播；
                // 这里必须把「系统 USB 输出已就绪」同步给引擎，才能触发热插拔自动恢复。
                val dac = refresh()
                listener.onAudioDevicesChanged(dac)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { isUsbOutputAudioDevice(it) }) {
                val prev = _currentDac.value
                val dac = refresh()
                listener.onAudioDevicesChanged(dac)
                if (dac == null && prev != null) {
                    // 系统侧 USB 输出彻底消失：等价于拔出，立即释放独占避免残留占用
                    listener.onDacDetached(prev)
                }
            }
        }
    }

    fun start() {
        if (registered) return
        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        }
        ContextCompat.registerReceiver(
            appContext,
            usbReceiver,
            usbFilter,
            ContextCompat.RECEIVER_EXPORTED
        )

        val permFilter = IntentFilter(permissionAction)
        ContextCompat.registerReceiver(
            appContext,
            permissionReceiver,
            permFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        registered = true
        refresh()
    }

    fun stop() {
        if (!registered) return
        runCatching { appContext.unregisterReceiver(usbReceiver) }
        runCatching { appContext.unregisterReceiver(permissionReceiver) }
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        registered = false
    }

    /** 主动扫描当前已接入的 USB DAC，并同步 AudioDeviceInfo 属性。 */
    fun refresh(): UsbDacInfo? {
        val usbAudioDevices = usbManager.deviceList.values.filter { isUsbAudioDevice(it) }
        val usbDevice = usbAudioDevices.firstOrNull()
        val info = if (usbDevice != null) {
            buildDacInfo(usbDevice)
        } else {
            // 部分手机在 USB Direct 释放前后可能暂时只暴露 AudioDeviceInfo
            findUsbOutputAudioDeviceInfo()?.let { adi ->
                UsbDacInfo(
                    deviceName = adi.address.ifBlank { "audio_dev_${adi.id}" },
                    vendorId = 0,
                    productId = 0,
                    productName = adi.productName?.toString().orEmpty().ifBlank { "USB Audio Device" },
                    manufacturerName = null,
                    hasUsbPermission = false,
                    audioDeviceId = adi.id,
                    audioDeviceAddress = adi.address,
                    supportedSampleRates = adi.sampleRates.toList(),
                    supportedEncodings = adi.encodings.toList()
                )
            }
        }
        _currentDac.value = info
        return info
    }

    fun findUsbDevice(deviceName: String? = null): UsbDevice? {
        val list = usbManager.deviceList.values
        if (deviceName != null) {
            list.firstOrNull { it.deviceName == deviceName }?.let { return it }
        }
        return list.firstOrNull { isUsbAudioDevice(it) }
    }

    fun findUsbOutputAudioDeviceInfo(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull { isUsbOutputAudioDevice(it) }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /** 弹出系统 USB 权限授权对话框（Android 14+ 安全显式 PendingIntent）。 */
    fun requestPermission(device: UsbDevice) {
        val intent = Intent(permissionAction).apply {
            setPackage(appContext.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(appContext, device.deviceId, intent, flags)
        BitPerfectLogger.i("正在请求 USB DAC 权限弹窗: ${device.productName} (${formatVidPid(device)})")
        usbManager.requestPermission(device, pendingIntent)
    }

    fun openDevice(device: UsbDevice): UsbDeviceConnection? {
        if (!usbManager.hasPermission(device)) {
            BitPerfectLogger.w("无 USB 权限，无法 openDevice: ${device.productName}")
            return null
        }
        return usbManager.openDevice(device)
    }

    fun isUsbAudioDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_AUDIO) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                return true
            }
        }
        return false
    }

    private fun isUsbOutputAudioDevice(info: AudioDeviceInfo): Boolean {
        return info.isSink && (
            info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                info.type == AudioDeviceInfo.TYPE_USB_HEADSET
            )
    }

    private fun buildDacInfo(device: UsbDevice): UsbDacInfo {
        val adi = findUsbOutputAudioDeviceInfo()
        return UsbDacInfo(
            deviceName = device.deviceName,
            vendorId = device.vendorId,
            productId = device.productId,
            productName = device.productName?.takeIf { it.isNotBlank() } ?: "USB DAC (${formatVidPid(device)})",
            manufacturerName = device.manufacturerName,
            hasUsbPermission = usbManager.hasPermission(device),
            audioDeviceId = adi?.id,
            audioDeviceAddress = adi?.address,
            supportedSampleRates = adi?.sampleRates?.toList().orEmpty(),
            supportedEncodings = adi?.encodings?.toList().orEmpty()
        )
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private fun formatVidPid(device: UsbDevice): String =
        String.format("%04X:%04X", device.vendorId, device.productId)
}
