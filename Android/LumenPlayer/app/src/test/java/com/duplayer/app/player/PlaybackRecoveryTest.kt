package com.duplayer.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryTest {

    // ---------- PiPStateMachine ----------

    @Test
    fun pipFlow_normalToActiveToExit() {
        val m = PiPStateMachine()
        val session = m.newPlaybackSession()
        assertEquals(PlaybackPhase.NORMAL_PLAYBACK, m.currentPhase())

        val enterGuard = m.onEnterPipRequested(session)
        assertNotNull(enterGuard)
        assertEquals(PlaybackPhase.ENTERING_PIP, m.currentPhase())
        assertTrue(m.isInPipFlow())

        assertTrue(m.onPipEntered())
        assertEquals(PlaybackPhase.PIP_ACTIVE, m.currentPhase())
        assertTrue(m.isPipWindowVisible())

        val exitGuard = m.onPipExiting()
        assertNotNull(exitGuard)
        assertEquals(PlaybackPhase.EXITING_PIP, m.currentPhase())
        assertFalse(m.isPipWindowVisible())

        assertTrue(m.onPipExitSettled(session))
        assertEquals(PlaybackPhase.NORMAL_PLAYBACK, m.currentPhase())
        assertFalse(m.isInPipFlow())
    }

    @Test
    fun autoPipFromNormal_allowed() {
        val m = PiPStateMachine()
        m.newPlaybackSession()
        // Android 12+ 系统自动进入 PiP：没有经过 onEnterPipRequested
        assertTrue(m.onPipEntered())
        assertEquals(PlaybackPhase.PIP_ACTIVE, m.currentPhase())
    }

    @Test
    fun recoverySuccess_returnsToPipIfWindowVisible() {
        val m = PiPStateMachine()
        val s = m.newPlaybackSession()
        assertNotNull(m.onEnterPipRequested(s))
        assertTrue(m.onPipEntered())
        assertTrue(m.onRestoringSurface(s))
        assertTrue(m.onRecoveringVideo(s))
        assertTrue(m.onRecoverySucceeded(s))
        assertEquals(PlaybackPhase.PIP_ACTIVE, m.currentPhase())
    }

    @Test
    fun recoverySuccess_returnsToNormalAfterPipExit() {
        val m = PiPStateMachine()
        val s = m.newPlaybackSession()
        assertNotNull(m.onEnterPipRequested(s))
        assertTrue(m.onPipEntered())
        assertNotNull(m.onPipExiting())
        assertTrue(m.onRestoringSurface(s))
        assertTrue(m.onRecoveringVideo(s))
        assertTrue(m.onRecoverySucceeded(s))
        assertEquals(PlaybackPhase.NORMAL_PLAYBACK, m.currentPhase())
    }

    @Test
    fun staleGuard_rejectedOnSessionChange() {
        val m = PiPStateMachine()
        m.newPlaybackSession()
        val g = m.captureGuard()
        m.newPlaybackSession()
        assertFalse(m.isGuardCurrent(g))
    }

    @Test
    fun staleGuard_rejectedOnSurfaceGenerationChange() {
        val m = PiPStateMachine()
        m.newPlaybackSession()
        val g = m.captureGuard()
        assertTrue(m.onSurfaceChanged(7L))
        assertFalse(m.isGuardCurrent(g))
        assertFalse(m.onSurfaceChanged(7L)) // 同一代次不重复接受
        assertFalse(m.onSurfaceChanged(3L)) // 旧代次拒绝
    }

    @Test
    fun staleGuard_rejectedAfterUserOperation() {
        val m = PiPStateMachine()
        m.newPlaybackSession()
        val g = m.captureGuard()
        m.nextTaskToken()
        assertFalse(m.isGuardCurrent(g))
    }

    @Test
    fun enterPipRejectedWhenAlreadyInPip() {
        val m = PiPStateMachine()
        m.newPlaybackSession()
        assertNotNull(m.onEnterPipRequested())
        // ENTERING_PIP 时重复点击不能再次进入
        assertNull(m.onEnterPipRequested())
        assertTrue(m.onPipEntered())
        assertNull(m.onEnterPipRequested())
    }

    @Test
    fun resetToNormalAfterCancel() {
        val m = PiPStateMachine()
        m.newPlaybackSession()
        assertNotNull(m.onEnterPipRequested())
        m.resetToNormal()
        assertEquals(PlaybackPhase.NORMAL_PLAYBACK, m.currentPhase())
        // 回滚后可以重新请求
        assertNotNull(m.onEnterPipRequested())
    }

    // ---------- BlackScreenDetector ----------

    private fun sample(
        playing: Boolean = true,
        buffering: Boolean = false,
        ended: Boolean = false,
        positionMs: Long = 0L,
        decoded: Long = 0L,
        rendered: Long = 0L,
        surfaceValid: Boolean = true,
        gen: Long = 1L,
        healthy: Boolean = true,
        codecError: Boolean = false,
        dropped: Int = 0,
        nowMs: Long = 0L
    ) = DetectionSample(
        playing, buffering, ended, positionMs, decoded, rendered,
        surfaceValid, gen, healthy, codecError, dropped, true, nowMs
    )

    @Test
    fun detector_firstSampleIsBaseline() {
        val d = BlackScreenDetector()
        assertEquals(BlackScreenCause.NONE, d.onSample(sample(positionMs = 100, decoded = 10, rendered = 10)))
    }

    @Test
    fun detector_pausedIsNotBlackScreen() {
        val d = BlackScreenDetector()
        d.onSample(sample(positionMs = 100, decoded = 10, rendered = 10))
        assertEquals(BlackScreenCause.USER_PAUSED,
            d.onSample(sample(playing = false, positionMs = 100, decoded = 10, rendered = 10)))
        assertEquals(0, d.currentStallCount())
    }

    @Test
    fun detector_endedIsNotBlackScreen() {
        val d = BlackScreenDetector()
        d.onSample(sample(positionMs = 100, decoded = 10, rendered = 10))
        assertEquals(BlackScreenCause.ENDED,
            d.onSample(sample(ended = true, positionMs = 100, decoded = 10, rendered = 10)))
    }

    @Test
    fun detector_bufferingIsNotBlackScreen() {
        val d = BlackScreenDetector()
        d.onSample(sample(decoded = 10, rendered = 10))
        for (i in 1..5) {
            assertEquals(BlackScreenCause.BUFFERING,
                d.onSample(sample(buffering = true, decoded = 10, rendered = 10, nowMs = i * 2000L)))
        }
        assertEquals(0, d.currentStallCount())
    }

    @Test
    fun detector_surfaceInvalidIsNotDecoderStall() {
        val d = BlackScreenDetector()
        d.onSample(sample(decoded = 10, rendered = 10))
        for (i in 1..3) {
            assertEquals(BlackScreenCause.SURFACE_INVALID,
                d.onSample(sample(surfaceValid = false, decoded = 10, rendered = 10)))
        }
        assertEquals(0, d.currentStallCount())
    }

    @Test
    fun detector_outputLost_whenDecodedAdvancesButRenderedStalls() {
        val d = BlackScreenDetector(renderStallLimit = 2)
        d.onSample(sample(decoded = 100, rendered = 100, positionMs = 1000))
        assertEquals(BlackScreenCause.NONE,
            d.onSample(sample(decoded = 130, rendered = 100, positionMs = 2000)))
        assertEquals(BlackScreenCause.OUTPUT_LOST,
            d.onSample(sample(decoded = 160, rendered = 100, positionMs = 3000)))
    }

    @Test
    fun detector_decoderStall_whenFramesAndClockStop() {
        val d = BlackScreenDetector(stallLimit = 2)
        d.onSample(sample(decoded = 100, rendered = 100, positionMs = 1000))
        assertEquals(BlackScreenCause.NONE,
            d.onSample(sample(decoded = 100, rendered = 100, positionMs = 1000)))
        assertEquals(BlackScreenCause.DECODER_STALL,
            d.onSample(sample(decoded = 100, rendered = 100, positionMs = 1000)))
    }

    @Test
    fun detector_audioClockAdvancesButVideoDecoderStalls_isDecoderStall() {
        val d = BlackScreenDetector(stallLimit = 2)
        d.onSample(sample(decoded = 100, rendered = 100, positionMs = 1000))
        assertEquals(BlackScreenCause.NONE,
            d.onSample(sample(decoded = 100, rendered = 100, positionMs = 2000)))
        assertEquals(BlackScreenCause.DECODER_STALL,
            d.onSample(sample(decoded = 100, rendered = 100, positionMs = 3000)))
    }

    @Test
    fun detector_normalPlaybackHasNoCause() {
        val d = BlackScreenDetector()
        d.onSample(sample(decoded = 100, rendered = 100, positionMs = 1000))
        for (i in 1..10) {
            assertEquals(BlackScreenCause.NONE,
                d.onSample(sample(decoded = 100 + i * 10L, rendered = 100 + i * 10L,
                    positionMs = 1000 + i * 1000L, nowMs = i * 2000L)))
        }
    }

    @Test
    fun detector_surfaceGenerationChange_resetsBaselineNotBlackScreen() {
        val d = BlackScreenDetector()
        d.onSample(sample(decoded = 100, rendered = 100, gen = 1))
        assertEquals(BlackScreenCause.NONE,
            d.onSample(sample(decoded = 100, rendered = 100, gen = 2)))
        // 新 Surface 第一轮只是基线，不会被当成解码卡死
        assertEquals(0, d.currentStallCount())
        assertEquals(BlackScreenCause.NONE,
            d.onSample(sample(decoded = 120, rendered = 120, gen = 2)))
    }

    @Test
    fun detector_codecError_immediateStall() {
        val d = BlackScreenDetector()
        d.onSample(sample(decoded = 100, rendered = 100))
        assertEquals(BlackScreenCause.DECODER_STALL,
            d.onSample(sample(decoded = 100, rendered = 100, codecError = true)))
    }

    @Test
    fun detector_consecutiveDroppedFrames_outputLost() {
        val d = BlackScreenDetector(renderStallLimit = 2)
        d.onSample(sample(decoded = 100, rendered = 100, dropped = 0))
        assertEquals(BlackScreenCause.OUTPUT_LOST,
            d.onSample(sample(decoded = 140, rendered = 100, dropped = 20)))
    }

    // ---------- RecoveryPolicy ----------

    @Test
    fun policy_cooldownLimitsFrequency() {
        val p = RecoveryPolicy(cooldownMs = 700, maxAttemptsPerLevel = 3,
            windowMs = 60_000, maxTotalAttemptsInWindow = 15)
        val d1 = p.nextDecision(1000, "stall")
        assertTrue(d1 is RecoveryDecision.Attempt)
        assertEquals(RecoveryLevel.REBIND_SURFACE, (d1 as RecoveryDecision.Attempt).level)
        p.onAttempt(RecoveryLevel.REBIND_SURFACE, 1000)

        val d2 = p.nextDecision(1200, "stall")
        assertTrue(d2 is RecoveryDecision.Wait)
        assertTrue((d2 as RecoveryDecision.Wait).retryAfterMs > 0)

        val d3 = p.nextDecision(1800, "stall")
        assertTrue(d3 is RecoveryDecision.Attempt)
        assertEquals(RecoveryLevel.REBIND_SURFACE, (d3 as RecoveryDecision.Attempt).level)
        assertEquals(2, (d3 as RecoveryDecision.Attempt).attemptInLevel)
    }

    @Test
    fun policy_escalatesThroughAllFiveLevels() {
        val p = RecoveryPolicy(cooldownMs = 0, maxAttemptsPerLevel = 1,
            windowMs = 60_000, maxTotalAttemptsInWindow = 15)
        val seen = mutableListOf<RecoveryLevel>()
        var now = 0L
        repeat(5) {
            val d = p.nextDecision(now, "stall")
            assertTrue(d is RecoveryDecision.Attempt)
            val lvl = (d as RecoveryDecision.Attempt).level
            seen += lvl
            p.onAttempt(lvl, now)
            now += 1000
        }
        assertEquals(listOf(
            RecoveryLevel.REBIND_SURFACE,
            RecoveryLevel.REBIND_OUTPUT,
            RecoveryLevel.REBUILD_DECODER,
            RecoveryLevel.REBUILD_PLAYER_OUTPUT,
            RecoveryLevel.FALLBACK_LIBVLC
        ), seen)
    }

    @Test
    fun policy_exhaustedSignalsExplicitError_notSilentPermanentWait() {
        val p = RecoveryPolicy(cooldownMs = 0, maxAttemptsPerLevel = 2,
            windowMs = 60_000, maxTotalAttemptsInWindow = 4)
        var now = 0L
        repeat(4) {
            val d = p.nextDecision(now, "stall")
            assertTrue(d is RecoveryDecision.Attempt)
            p.onAttempt((d as RecoveryDecision.Attempt).level, now)
            now += 1000
        }
        val exhausted = p.nextDecision(now, "stall")
        assertTrue(exhausted is RecoveryDecision.Exhausted)
    }

    @Test
    fun policy_userRetryAllowsRecoveryAgainAfterExhaustion() {
        val p = RecoveryPolicy(cooldownMs = 0, maxAttemptsPerLevel = 1,
            windowMs = 60_000, maxTotalAttemptsInWindow = 2)
        var now = 0L
        repeat(2) {
            val d = p.nextDecision(now, "stall")
            p.onAttempt((d as RecoveryDecision.Attempt).level, now)
            now += 1000
        }
        assertTrue(p.nextDecision(now, "stall") is RecoveryDecision.Exhausted)
        p.onUserRetry()
        val again = p.nextDecision(now + 1000, "stall")
        assertTrue(again is RecoveryDecision.Attempt)
        assertEquals(RecoveryLevel.REBIND_SURFACE, (again as RecoveryDecision.Attempt).level)
    }

    @Test
    fun policy_healthyResetsBudget() {
        val p = RecoveryPolicy(cooldownMs = 0, maxAttemptsPerLevel = 2,
            windowMs = 60_000, maxTotalAttemptsInWindow = 15)
        p.onAttempt(RecoveryLevel.REBIND_SURFACE, 0)
        p.onAttempt(RecoveryLevel.REBIND_SURFACE, 100)
        p.onHealthy()
        val d = p.nextDecision(200, "stall")
        assertTrue(d is RecoveryDecision.Attempt)
        assertEquals(RecoveryLevel.REBIND_SURFACE, (d as RecoveryDecision.Attempt).level)
        assertEquals(1, (d as RecoveryDecision.Attempt).attemptInLevel)
    }

    @Test
    fun policy_attemptFailedEscalatesAfterLevelBudget() {
        val p = RecoveryPolicy(cooldownMs = 0, maxAttemptsPerLevel = 1,
            windowMs = 60_000, maxTotalAttemptsInWindow = 15)
        val d1 = p.nextDecision(0, "stall") as RecoveryDecision.Attempt
        p.onAttempt(d1.level, 0)
        p.onAttemptFailed(d1.level, 100)
        assertEquals(RecoveryLevel.REBIND_OUTPUT, p.currentLevel())
        val d2 = p.nextDecision(200, "stall") as RecoveryDecision.Attempt
        assertEquals(RecoveryLevel.REBIND_OUTPUT, d2.level)
    }

    @Test
    fun policy_windowExpiryAllowsFreshAttempts() {
        val p = RecoveryPolicy(cooldownMs = 0, maxAttemptsPerLevel = 1,
            windowMs = 10_000, maxTotalAttemptsInWindow = 15)
        p.onAttempt(RecoveryLevel.REBIND_SURFACE, 0)
        val d = p.nextDecision(11_000, "stall")
        assertTrue(d is RecoveryDecision.Attempt)
        assertEquals(RecoveryLevel.REBIND_SURFACE, (d as RecoveryDecision.Attempt).level)
    }
}