package com.duplayer.app.usb

import com.musicplayer.usbexclusive.engine.BitPerfectBlocker
import com.musicplayer.usbexclusive.engine.BitPerfectVerdict
import com.musicplayer.usbexclusive.engine.DirectOutputKind
import com.musicplayer.usbexclusive.engine.OutputRouteSelector
import com.musicplayer.usbexclusive.engine.RouteGuarantee
import com.musicplayer.usbexclusive.engine.RouteRejectionReason
import com.musicplayer.usbexclusive.engine.SelectorInput
import com.musicplayer.usbexclusive.engine.VerdictAudit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本轮「按 USBDAC 实现修复 DuPlayer USB 独占」的纯 JVM 回归测试。
 *
 * 覆盖：OutputSelector 决策顺序 / 权限缺失 / 保证级别 / 拒绝原因，以及
 * BitPerfectState「Verified 或主因」与 JNI 审计数组契约。无需真机与 USB DAC。
 */
class UsbdacIntegrationRegressionTest {

    private fun base() = SelectorInput(
        hasUsbDac = true,
        usbDeviceResolvable = true,
        hasUsbPermission = true,
        hasUsbAudioDeviceInfo = true
    )

    private fun audit(
        running: Boolean = true,
        clock: Boolean = true,
        payload: Boolean = true,
        lost: Boolean = false,
        fbLocked: Boolean = false,
        fbPresent: Boolean = false,
        async: Boolean = false,
        format: Boolean = true,
        gain: Boolean = false
    ) = VerdictAudit(running, clock, payload, lost, fbLocked, fbPresent, async, format, gain)

    @Test
    fun autoRoutePutsDirectUsbFirstWhenGranted() {
        val d = OutputRouteSelector.select(base())
        assertTrue(d.directUsbFirst)
        assertEquals(RouteGuarantee.VERIFIED_BY_LIBRARY, d.guarantee)
        assertEquals(
            listOf(
                DirectOutputKind.DIRECT_USB,
                DirectOutputKind.ANDROID_BIT_PERFECT,
                DirectOutputKind.AAUDIO_EXCLUSIVE,
                DirectOutputKind.ANDROID_STANDARD
            ),
            d.ordered
        )
    }

    @Test
    fun missingPermissionKeepsDirectUsbAsFirstCandidate() {
        val d = OutputRouteSelector.select(base().copy(hasUsbPermission = false))
        assertTrue(d.needsUsbPermission)
        assertTrue(d.directUsbFirst)
        assertTrue(d.rejections.any {
            it.kind == DirectOutputKind.DIRECT_USB && it.reason == RouteRejectionReason.PERMISSION_MISSING
        })
        val forced = OutputRouteSelector.select(base().copy(preference = "USB_DIRECT", hasUsbPermission = false))
        assertTrue(forced.needsUsbPermission && forced.directUsbFirst)
    }

    @Test
    fun explicitPreferencesRespectUsbdacPolicy() {
        val official = OutputRouteSelector.select(base().copy(preference = "OFFICIAL_BIT_PERFECT"))
        assertFalse(official.directUsbFirst)
        assertEquals(DirectOutputKind.ANDROID_BIT_PERFECT, official.ordered.first())
        assertEquals(RouteGuarantee.REQUESTED_FROM_PLATFORM, official.guarantee)
        val aaudio = OutputRouteSelector.select(base().copy(preference = "AAUDIO_EXCLUSIVE"))
        assertEquals(RouteGuarantee.EXCLUSIVE_GRANTED_UNVERIFIABLE, aaudio.guarantee)
        val off = OutputRouteSelector.select(base().copy(allowDirectUsb = false))
        assertTrue(off.rejections.any { it.reason == RouteRejectionReason.POLICY })
    }

    @Test
    fun rejectionsAreHonestAndNeverFallBackToSpeaker() {
        val old = OutputRouteSelector.select(base().copy(sdkInt = 33))
        assertTrue(old.rejections.any {
            it.kind == DirectOutputKind.ANDROID_BIT_PERFECT && it.reason == RouteRejectionReason.PLATFORM_TOO_OLD
        })
        val noAudioInfo = OutputRouteSelector.select(base().copy(hasUsbAudioDeviceInfo = false))
        assertEquals(listOf(DirectOutputKind.DIRECT_USB), noAudioInfo.ordered)
        assertEquals(3, noAudioInfo.rejections.count { it.reason == RouteRejectionReason.NO_USB_AUDIO_ROUTE })
        val noDac = OutputRouteSelector.select(base().copy(hasUsbDac = false, usbDeviceResolvable = false))
        assertTrue(noDac.rejections.any { it.reason == RouteRejectionReason.NOT_AVAILABLE })
    }

    @Test
    fun nativeDsdPreferencePromotesDirectUsb() {
        val d = OutputRouteSelector.select(base().copy(isDsd = true, dsdModePreference = "NATIVE"))
        assertTrue(d.directUsbFirst)
    }

    @Test
    fun bitPerfectVerdictIsVerifiedOrGivesMainBlocker() {
        assertTrue(BitPerfectVerdict.resolve(audit()).verified)
        assertEquals(
            BitPerfectBlocker.LOST_FRAMES,
            BitPerfectVerdict.resolve(audit(lost = true, clock = false, payload = false)).blocker
        )
        assertEquals(BitPerfectBlocker.NO_STREAM,
            BitPerfectVerdict.resolve(audit(running = false, lost = true)).blocker)
        assertEquals(BitPerfectBlocker.FORMAT_CHANGED,
            BitPerfectVerdict.resolve(audit(format = false)).blocker)
        assertEquals(BitPerfectBlocker.CLOCK_UNVERIFIED,
            BitPerfectVerdict.resolve(audit(clock = false)).blocker)
        assertEquals(BitPerfectBlocker.SOFTWARE_GAIN,
            BitPerfectVerdict.resolve(audit(gain = true)).blocker)
        assertEquals(BitPerfectBlocker.UNSYNCHRONIZED_ASYNC,
            BitPerfectVerdict.resolve(audit(async = true, fbPresent = false)).blocker)
        assertEquals(BitPerfectBlocker.FEEDBACK_UNLOCKED,
            BitPerfectVerdict.resolve(audit(fbPresent = true, fbLocked = false)).blocker)
        assertEquals(BitPerfectBlocker.PAYLOAD_UNVERIFIED,
            BitPerfectVerdict.resolve(audit(payload = false)).blocker)
        assertTrue(BitPerfectVerdict.resolve(audit(fbPresent = true, fbLocked = true)).verified)
        assertEquals(BitPerfectBlocker.FEEDBACK_UNLOCKED,
            BitPerfectBlocker.fromWireName("feedback_unlocked"))
        assertEquals(BitPerfectBlocker.UNKNOWN, BitPerfectBlocker.fromWireName("nonexistent"))
    }

    @Test
    fun jniVerdictArrayContractMatchesNative() {
        // 与 jni_bridge.cpp nativeUsbDirectGetVerdict 的 14 项布局一致
        val raw = intArrayOf(1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 4096, 1, -20 * 256, -40 * 256)
        assertEquals(14, raw.size)
        val v = BitPerfectVerdict.fromNative(raw, formatMatched = true, softwareGainApplied = false)
        assertTrue(v.verified)
        assertTrue(v.audit.startupVolumeApplied)
        assertEquals((-20 * 256), v.audit.originalVolumeDbX256)
        assertEquals((-40 * 256), v.audit.currentVolumeDbX256)
        assertEquals(4096L, v.audit.payloadBytes)
        val lost = BitPerfectVerdict.fromNative(
            raw.copyOf().also { it[3] = 1; it[7] = 3; it[8] = 2 }, true, false
        )
        assertEquals(BitPerfectBlocker.LOST_FRAMES, lost.blocker)
        assertEquals(3L, lost.audit.lostFrameCount)
        assertEquals(2L, lost.audit.underrunCount)
    }
}
