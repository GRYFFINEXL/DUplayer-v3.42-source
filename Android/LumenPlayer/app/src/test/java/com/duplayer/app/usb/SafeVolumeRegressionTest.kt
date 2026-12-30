package com.duplayer.app.usb

import com.musicplayer.usbexclusive.config.SafeVolumePolicy
import com.musicplayer.usbexclusive.engine.DirectOutputKind
import com.musicplayer.usbexclusive.engine.OutputRouteSelector
import com.musicplayer.usbexclusive.engine.RouteGuarantee
import com.musicplayer.usbexclusive.engine.RouteRejectionReason
import com.musicplayer.usbexclusive.engine.SelectorInput
import com.musicplayer.usbexclusive.model.RoutePreference
import com.musicplayer.usbexclusive.model.UsbExclusiveUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本轮「耳机无声 / 音量自动冲到最大」修复的纯 JVM 回归测试。 */
class SafeVolumeRegressionTest {

    @Test
    fun defaultVolumeIsSafeThresholdNotFullScale() {
        assertTrue(SafeVolumePolicy.DEFAULT_FRACTION < 0.5f)
        assertTrue(SafeVolumePolicy.STARTUP_FRACTION < SafeVolumePolicy.DEFAULT_FRACTION)
        assertTrue(SafeVolumePolicy.AUTO_TARGET_CAP_FRACTION < 1.0f)
        // 默认 UI 状态与偏好都不得是 1.0（满幅）
        assertEquals(SafeVolumePolicy.DEFAULT_FRACTION, UsbExclusiveUiState().softwareVolumeGain, 0.0001f)
        assertEquals(RoutePreference.AUTO_STABLE, UsbExclusiveUiState().routePreference)
    }

    @Test
    fun autoTargetIsAlwaysCapped() {
        assertEquals(0.25f, SafeVolumePolicy.autoTargetFraction(0.25f), 0.0001f)
        assertEquals(0.60f, SafeVolumePolicy.autoTargetFraction(1.0f), 0.0001f)
        assertEquals(0.60f, SafeVolumePolicy.autoTargetFraction(0.95f), 0.0001f)
        assertEquals(0.08f, SafeVolumePolicy.autoTargetFraction(0.01f), 0.0001f)
    }

    @Test
    fun rampIsSlowMonotonicAndNeverJumpsToTarget() {
        val target = SafeVolumePolicy.autoTargetFraction(1.0f)
        assertEquals(SafeVolumePolicy.STARTUP_FRACTION, SafeVolumePolicy.rampFraction(0L, target), 0.0001f)
        var last = SafeVolumePolicy.STARTUP_FRACTION
        for (ms in 100L..2500L step 100L) {
            val f = SafeVolumePolicy.rampFraction(ms, target)
            assertTrue(f >= last)
            assertTrue(f <= target + 0.0001f)
            last = f
        }
        assertEquals(target, SafeVolumePolicy.rampFraction(2500L, target), 0.0001f)
        assertEquals(target, SafeVolumePolicy.rampFraction(99999L, target), 0.0001f)
        assertEquals(1.0f, SafeVolumePolicy.rampProgress(SafeVolumePolicy.RAMP_DURATION_MS), 0.0001f)
    }

    @Test
    fun hardwareDbMappingNeverExceedsSafeCeiling() {
        val min = -60f
        val max = 0f
        assertTrue(SafeVolumePolicy.dbForFraction(0f, min, max) >= SafeVolumePolicy.FLOOR_DB - 0.001f)
        assertEquals(SafeVolumePolicy.CEILING_DB, SafeVolumePolicy.dbForFraction(1f, min, max), 0.0001f)
        assertTrue(SafeVolumePolicy.dbForFraction(0.25f, min, max) < -20f)
        // DAC 衰减范围不足时受 DAC 自身范围钳制，不会越界
        assertEquals(-10f, SafeVolumePolicy.dbForFraction(1f, -10f, -5f), 0.0001f)
    }

    @Test
    fun softwareGainUsesPerceptualCurve() {
        assertTrue(SafeVolumePolicy.gainForFraction(0.08f) < 0.05f)
        assertTrue(SafeVolumePolicy.gainForFraction(0.25f) < 0.25f)
        assertEquals(1.0f, SafeVolumePolicy.gainForFraction(1.0f), 0.0001f)
    }

    @Test
    fun silentDirectTriggersFallbackButHealthyAudioDoesNot() {
        val p = SafeVolumePolicy
        assertFalse(p.shouldFallbackFromSilentDirect(100L, true, 0L, 0L))
        assertTrue(p.shouldFallbackFromSilentDirect(2000L, true, 0L, 0L))
        assertTrue(p.shouldFallbackFromSilentDirect(100L, true, 0L, 1L))
        assertTrue(p.shouldFallbackFromSilentDirect(100L, false, 0L, 0L))
        assertFalse(p.shouldFallbackFromSilentDirect(9999L, true, 4096L, 0L))
        assertFalse(p.shouldFallbackFromSilentDirect(9999L, true, 4096L, 5L))
    }

    @Test
    fun stablePreferenceNeverClaimsUsbInterface() {
        val d = OutputRouteSelector.select(
            SelectorInput(
                preference = "AUTO_STABLE",
                hasUsbDac = true,
                usbDeviceResolvable = true,
                hasUsbPermission = true,
                hasUsbAudioDeviceInfo = true
            )
        )
        assertFalse(d.directUsbFirst)
        assertFalse(d.ordered.contains(DirectOutputKind.DIRECT_USB))
        assertEquals(DirectOutputKind.ANDROID_BIT_PERFECT, d.ordered.first())
        assertEquals(RouteGuarantee.REQUESTED_FROM_PLATFORM, d.guarantee)
        assertTrue(d.rejections.any {
            it.kind == DirectOutputKind.DIRECT_USB && it.reason == RouteRejectionReason.POLICY
        })
        assertFalse(d.needsUsbPermission)
    }

    @Test
    fun stablePreferenceWorksOnOldAndroidWithoutUsbAudioInfo() {
        val d = OutputRouteSelector.select(
            SelectorInput(preference = "AUTO_STABLE", sdkInt = 33, hasUsbDac = true,
                usbDeviceResolvable = true, hasUsbPermission = true, hasUsbAudioDeviceInfo = false)
        )
        assertFalse(d.directUsbFirst)
        assertFalse(d.ordered.contains(DirectOutputKind.DIRECT_USB))
        assertTrue(d.ordered.isEmpty())
    }

    @Test
    fun handBackCapIsWellBelowFullScale() {
        assertTrue(SafeVolumePolicy.HAND_BACK_CAP_DB < -12f)
        assertTrue(SafeVolumePolicy.CEILING_DB <= -12f)
    }
}
