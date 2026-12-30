package com.musicplayer.usbexclusive.engine

/**
 * USB 独占输出路线决策（按 USBDAC 的 OutputSelector / OutputPolicy 模型移植，纯 Kotlin、无 Android 依赖）。
 *
 * 与 USBDAC 一致的核心规则：
 * - `allowDirectUsb = true` 时 DIRECT_USB 是第一候选：由 App 自己驱动 DAC，Android 混音器/重采样/音量完全出链路；
 * - 每条被跳过的路线都带 [RouteRejection] 原因，绝不静默降级、绝不把「仍在 AudioFlinger 链路内」说成全局独占；
 * - 权限缺失时给出 [OutputRouteDecision.needsUsbPermission]，授权后可立即重新选择；
 * - 其余候选按 USBDAC 的 OutputKind 顺序：官方 BIT_PERFECT → AAUDIO_EXCLUSIVE → ANDROID_STANDARD。
 *
 * 本类刻意不 import android.*，以便用纯 JVM 单元测试验证决策（见 app/src/test 下的集成回归测试）。
 */
enum class DirectOutputKind {
    DIRECT_USB,
    ANDROID_BIT_PERFECT,
    AAUDIO_EXCLUSIVE,
    ANDROID_STANDARD
}

enum class RouteRejectionReason {
    POLICY,
    NOT_AVAILABLE,
    PERMISSION_MISSING,
    PLATFORM_TOO_OLD,
    NO_USB_AUDIO_ROUTE,
    NO_HARDWARE_VOLUME,
    FAILED
}

data class RouteRejection(
    val kind: DirectOutputKind,
    val reason: RouteRejectionReason,
    val why: String
)

/** 与 USBDAC Guarantee 对齐：说明「谁为位完美背书」，不是实时判决。 */
enum class RouteGuarantee {
    VERIFIED_BY_LIBRARY,
    REQUESTED_FROM_PLATFORM,
    EXCLUSIVE_GRANTED_UNVERIFIABLE,
    NONE
}

data class SelectorInput(
    val exclusiveEnabled: Boolean = true,
    /** AUTO / USB_DIRECT / OFFICIAL_BIT_PERFECT / AAUDIO_EXCLUSIVE */
    val preference: String = "AUTO",
    val sdkInt: Int = 34,
    val hasUsbDac: Boolean = false,
    val usbDeviceResolvable: Boolean = hasUsbDac,
    val hasUsbPermission: Boolean = false,
    val hasUsbAudioDeviceInfo: Boolean = false,
    val hasHardwareVolume: Boolean? = null,
    val requireHardwareVolume: Boolean = true,
    val isDsd: Boolean = false,
    /** AUTO / NATIVE / DOP */
    val dsdModePreference: String = "AUTO",
    val allowDirectUsb: Boolean = true
)

data class OutputRouteDecision(
    val ordered: List<DirectOutputKind>,
    val rejections: List<RouteRejection>,
    val needsUsbPermission: Boolean,
    val guarantee: RouteGuarantee,
    val reason: String
) {
    /** 真·全局硬件独占是否排在首位（UI/日志据此显示「已接管 DAC」）。 */
    val directUsbFirst: Boolean get() = ordered.firstOrNull() == DirectOutputKind.DIRECT_USB
}

object OutputRouteSelector {

    const val ANDROID_14_SDK = 34

    fun select(input: SelectorInput): OutputRouteDecision {
        val rejections = mutableListOf<RouteRejection>()
        val ordered = mutableListOf<DirectOutputKind>()
        var needsPermission = false

        fun reject(kind: DirectOutputKind, reason: RouteRejectionReason, why: String) {
            rejections += RouteRejection(kind, reason, why)
        }

        val forcedDirect = input.preference == "USB_DIRECT"
        val autoStable = input.preference == "AUTO_STABLE"
        val autoExclusive = input.preference == "AUTO"
        val auto = autoExclusive || autoStable
        // 稳定优先模式绝不夺取 USB 接口：内核 snd-usb-audio 始终绑定，耳机必定能出声
        val directAllowed = input.allowDirectUsb && (autoExclusive || forcedDirect)

        // ---- 1. DIRECT_USB（USBDAC OutputPolicy.allowDirectUsb 的默认首选）----
        if (!directAllowed) {
            reject(
                DirectOutputKind.DIRECT_USB,
                RouteRejectionReason.POLICY,
                if (autoStable) "稳定优先：不夺取 USB 接口，系统音频驱动持续绑定（避免耳机无声）"
                else "当前路线策略不使用 USB Direct（真·全局硬件独占）"
            )
        } else if (!input.hasUsbDac) {
            reject(DirectOutputKind.DIRECT_USB, RouteRejectionReason.NOT_AVAILABLE, "未检测到外接 USB DAC")
        } else if (!input.usbDeviceResolvable) {
            reject(DirectOutputKind.DIRECT_USB, RouteRejectionReason.NOT_AVAILABLE, "UsbManager 未解析到可打开的 UsbDevice")
        } else {
            // USBDAC: 有权限才真正打开；无权限只记 PERMISSION_MISSING，不静默改走混音链路。
            // 候选里仍保留 DIRECT_USB，授权成功时可立即升级到真独占。
            if (!input.hasUsbPermission) {
                needsPermission = true
                reject(
                    DirectOutputKind.DIRECT_USB,
                    RouteRejectionReason.PERMISSION_MISSING,
                    "尚未授予 USB DAC 权限：请在设置页点击「请求 USB DAC 权限」并在系统弹窗允许"
                )
            }
            if (input.requireHardwareVolume && input.hasHardwareVolume == false) {
                reject(
                    DirectOutputKind.DIRECT_USB,
                    RouteRejectionReason.NO_HARDWARE_VOLUME,
                    "DAC 未提供 UAC Feature Unit 硬件音量，真独占将回退软件音量并如实标注非位完美"
                )
            }
            ordered += DirectOutputKind.DIRECT_USB
        }

        // ---- 2. ANDROID_BIT_PERFECT（Android 14+ 官方 MIXER_BEHAVIOR_BIT_PERFECT）----
        if (input.preference == "OFFICIAL_BIT_PERFECT" || auto || forcedDirect) {
            if (input.sdkInt < ANDROID_14_SDK) {
                reject(
                    DirectOutputKind.ANDROID_BIT_PERFECT,
                    RouteRejectionReason.PLATFORM_TOO_OLD,
                    "系统版本 < Android 14，不支持官方位完美混音属性"
                )
            } else if (!input.hasUsbAudioDeviceInfo) {
                reject(
                    DirectOutputKind.ANDROID_BIT_PERFECT,
                    RouteRejectionReason.NO_USB_AUDIO_ROUTE,
                    "系统未暴露 USB 输出 AudioDeviceInfo，不能把扬声器冒充 USB 位完美通道"
                )
            } else {
                ordered += DirectOutputKind.ANDROID_BIT_PERFECT
            }
        }

        // ---- 3. AAUDIO_EXCLUSIVE ----
        if (input.preference == "AAUDIO_EXCLUSIVE" || auto || forcedDirect || input.preference == "OFFICIAL_BIT_PERFECT") {
            if (!input.hasUsbAudioDeviceInfo) {
                reject(
                    DirectOutputKind.AAUDIO_EXCLUSIVE,
                    RouteRejectionReason.NO_USB_AUDIO_ROUTE,
                    "未找到 USB 输出 AudioDeviceInfo，AAudio 不会落到默认扬声器冒充独占"
                )
            } else {
                ordered += DirectOutputKind.AAUDIO_EXCLUSIVE
            }
        }

        // ---- 4. ANDROID_STANDARD（AudioTrack 原生位深回退）----
        if (input.hasUsbAudioDeviceInfo) {
            ordered += DirectOutputKind.ANDROID_STANDARD
        } else {
            reject(
                DirectOutputKind.ANDROID_STANDARD,
                RouteRejectionReason.NO_USB_AUDIO_ROUTE,
                "无 USB 输出设备 AudioDeviceInfo，AudioTrack 回退禁用（避免输出到手机扬声器）"
            )
        }

        // USBDAC OutputSelector: 只有 Native DSD 且已授权时，direct USB 明确提到最前。
        if (input.isDsd && input.dsdModePreference == "NATIVE" && input.hasUsbDac &&
            input.usbDeviceResolvable && input.hasUsbPermission && directAllowed &&
            ordered.remove(DirectOutputKind.DIRECT_USB)
        ) {
            ordered.add(0, DirectOutputKind.DIRECT_USB)
        }

        val guarantee = when (ordered.firstOrNull()) {
            DirectOutputKind.DIRECT_USB -> RouteGuarantee.VERIFIED_BY_LIBRARY
            DirectOutputKind.ANDROID_BIT_PERFECT -> RouteGuarantee.REQUESTED_FROM_PLATFORM
            DirectOutputKind.AAUDIO_EXCLUSIVE -> RouteGuarantee.EXCLUSIVE_GRANTED_UNVERIFIABLE
            else -> RouteGuarantee.NONE
        }
        val reason = when {
            autoStable -> "稳定优先：不夺取 USB 接口，按官方 BIT_PERFECT → AAudio → AudioTrack 顺序输出，耳机始终可用"
            needsPermission -> "已把真·全局硬件独占列为首选，等待 USB DAC 授权后立即接管"
            ordered.firstOrNull() == DirectOutputKind.DIRECT_USB -> "真·全局硬件独占首选：App 直驱 USB DAC，绕过 Android 混音器/SRC/音量"
            ordered.isEmpty() -> "无可用 USB 独占输出路线"
            else -> "USB Direct 不可用或用户指定其他路线，按 USBDAC 候选顺序安全降级"
        }
        return OutputRouteDecision(
            ordered = ordered,
            rejections = rejections,
            needsUsbPermission = needsPermission,
            guarantee = guarantee,
            reason = reason
        )
    }

    /** 把决策转成日志/UI 可读的「被跳过路线」摘要。 */
    fun formatRejections(decision: OutputRouteDecision): String =
        decision.rejections.joinToString("；") { "${it.kind.name}:${it.reason.name} ${it.why}" }
}
