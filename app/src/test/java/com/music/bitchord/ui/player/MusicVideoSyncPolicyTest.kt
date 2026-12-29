package com.music.bitchord.ui.player

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MusicVideoSyncPolicyTest {

    @Test
    fun `lead gate never releases while buffering even past deadline`() {
        assertEquals(
            TvVideoSyncPolicy.LeadGateAction.HOLD,
            TvVideoSyncPolicy.evaluateLeadGate(
                playbackState = Player.STATE_BUFFERING,
                leadRemainingMs = -1_200L,
                nowMs = 10_000L,
                awaitingUntilMs = 5_000L,
                leadCorrectionDone = false,
            ),
        )
    }

    @Test
    fun `lead gate performs one-shot seek when STATE_READY arrives behind audio`() {
        assertEquals(
            TvVideoSyncPolicy.LeadGateAction.ONE_SHOT_SEEK,
            TvVideoSyncPolicy.evaluateLeadGate(
                playbackState = Player.STATE_READY,
                leadRemainingMs = -600L,
                nowMs = 2_000L,
                awaitingUntilMs = 5_000L,
                leadCorrectionDone = false,
            ),
        )
        // Once the single correction has been used, release instead of looping forever.
        assertEquals(
            TvVideoSyncPolicy.LeadGateAction.RELEASE,
            TvVideoSyncPolicy.evaluateLeadGate(
                playbackState = Player.STATE_READY,
                leadRemainingMs = -600L,
                nowMs = 2_000L,
                awaitingUntilMs = 5_000L,
                leadCorrectionDone = true,
            ),
        )
    }

    @Test
    fun `lead gate holds until audio catches up within 50ms then releases`() {
        assertEquals(
            TvVideoSyncPolicy.LeadGateAction.HOLD,
            TvVideoSyncPolicy.evaluateLeadGate(
                playbackState = Player.STATE_READY,
                leadRemainingMs = 200L,
                nowMs = 1_000L,
                awaitingUntilMs = 5_000L,
                leadCorrectionDone = false,
            ),
        )
        assertEquals(
            TvVideoSyncPolicy.LeadGateAction.RELEASE,
            TvVideoSyncPolicy.evaluateLeadGate(
                playbackState = Player.STATE_READY,
                leadRemainingMs = 45L,
                nowMs = 1_200L,
                awaitingUntilMs = 5_000L,
                leadCorrectionDone = false,
            ),
        )
    }

    @Test
    fun `preload seeks when videoId matches loadedId offscreen and position differs`() {
        assertTrue(
            TvVideoSyncPolicy.shouldPreloadSeek(
                loadedId = "vid1",
                requestedId = "vid1",
                surfacesEmpty = true,
                startPositionMs = 45_000L,
                currentExoPosMs = 0L,
            ),
        )
        // Already close -> no redundant seek.
        assertFalse(
            TvVideoSyncPolicy.shouldPreloadSeek(
                loadedId = "vid1",
                requestedId = "vid1",
                surfacesEmpty = true,
                startPositionMs = 45_100L,
                currentExoPosMs = 45_000L,
            ),
        )
        // Surface currently showing -> never disturb active playback.
        assertFalse(
            TvVideoSyncPolicy.shouldPreloadSeek(
                loadedId = "vid1",
                requestedId = "vid1",
                surfacesEmpty = false,
                startPositionMs = 45_000L,
                currentExoPosMs = 0L,
            ),
        )
    }

    @Test
    fun `claim resyncs only when playing and out of sync over 150ms`() {
        assertTrue(TvVideoSyncPolicy.shouldClaimResync(audioPlaying = true, exoPosMs = 0L, audioPosMs = 45_000L))
        assertFalse(TvVideoSyncPolicy.shouldClaimResync(audioPlaying = true, exoPosMs = 44_900L, audioPosMs = 45_000L))
        // Paused surface re-attach keeps repaint() so screen never goes black.
        assertFalse(TvVideoSyncPolicy.shouldClaimResync(audioPlaying = false, exoPosMs = 0L, audioPosMs = 45_000L))
    }

    @Test
    fun `tv sync hard-seeks over 700ms and respects cooldown and rebuffer guard`() {
        val seek = TvVideoSyncPolicy.evaluateTvSync(
            driftMs = -900L,
            audioPosMs = 30_000L,
            baseSpeed = 1f,
            currentSpeed = 1f,
            seekLeadMs = 500L,
            bufferedAheadMs = 1_500L,
            nowMs = 10_000L,
            lastSeekAtMs = 5_000L,
            lastRebufferEndedAtMs = 5_000L,
            lastSpeedChangeAtMs = 5_000L,
            wasNudging = false,
        )
        assertEquals(TvVideoSyncPolicy.SyncDecision.HardSeek(30_500L), seek)

        // Blocked within 2.5s cooldown -> falls back to proportional rate nudge.
        val cooldown = TvVideoSyncPolicy.evaluateTvSync(
            driftMs = -900L,
            audioPosMs = 30_000L,
            baseSpeed = 1f,
            currentSpeed = 1f,
            seekLeadMs = 500L,
            bufferedAheadMs = 1_500L,
            nowMs = 7_000L,
            lastSeekAtMs = 5_000L,
            lastRebufferEndedAtMs = 5_000L,
            lastSpeedChangeAtMs = 5_000L,
            wasNudging = false,
        )
        assertTrue(cooldown is TvVideoSyncPolicy.SyncDecision.AdjustSpeed)
        assertEquals(1.08f, (cooldown as TvVideoSyncPolicy.SyncDecision.AdjustSpeed).targetSpeed, 0.001f)

        // Extreme drift >2000ms still hard-seeks even with low buffer.
        val forced = TvVideoSyncPolicy.evaluateTvSync(
            driftMs = -2_500L,
            audioPosMs = 30_000L,
            baseSpeed = 1f,
            currentSpeed = 1f,
            seekLeadMs = 600L,
            bufferedAheadMs = 200L,
            nowMs = 10_000L,
            lastSeekAtMs = 5_000L,
            lastRebufferEndedAtMs = 5_000L,
            lastSpeedChangeAtMs = 5_000L,
            wasNudging = false,
        )
        assertEquals(TvVideoSyncPolicy.SyncDecision.HardSeek(30_600L), forced)
    }

    @Test
    fun `tv proportional nudge converges 500ms lag smoothly within 8 seconds`() {
        var drift = -500.0
        var currentSpeed = 1.0f
        var nudging = false
        var lastSpeedChange = 0L
        var now = 10_000L
        val stepMs = 100L

        repeat(80) {
            val decision = TvVideoSyncPolicy.evaluateTvSync(
                driftMs = drift.toLong(),
                audioPosMs = 30_000L + (now - 10_000L),
                baseSpeed = 1.0f,
                currentSpeed = currentSpeed,
                seekLeadMs = 400L,
                bufferedAheadMs = 5_000L,
                nowMs = now,
                lastSeekAtMs = 0L,
                lastRebufferEndedAtMs = 0L,
                lastSpeedChangeAtMs = lastSpeedChange,
                wasNudging = nudging,
            )
            when (decision) {
                is TvVideoSyncPolicy.SyncDecision.AdjustSpeed -> {
                    currentSpeed = decision.targetSpeed
                    nudging = decision.nudging
                    lastSpeedChange = now
                }
                is TvVideoSyncPolicy.SyncDecision.KeepState -> {
                    nudging = decision.nudging
                }
                is TvVideoSyncPolicy.SyncDecision.HardSeek -> {
                    throw AssertionError("500ms drift should converge smoothly without hard-seek")
                }
            }
            drift += (currentSpeed - 1.0) * stepMs
            now += stepMs
        }

        assertTrue("Expected |drift| <= 35ms after 8s, got $drift", abs(drift) <= 35.0)
        assertFalse(nudging)
    }

    @Test
    fun `sync tick interval accelerates while converging and relaxes when locked`() {
        assertEquals(100L, TvVideoSyncPolicy.syncTickIntervalMs(awaitingLeadSync = true, nudgingSync = false, inSyncStreak = 0))
        assertEquals(100L, TvVideoSyncPolicy.syncTickIntervalMs(awaitingLeadSync = false, nudgingSync = true, inSyncStreak = 0))
        assertEquals(250L, TvVideoSyncPolicy.syncTickIntervalMs(awaitingLeadSync = false, nudgingSync = false, inSyncStreak = 2))
        assertEquals(500L, TvVideoSyncPolicy.syncTickIntervalMs(awaitingLeadSync = false, nudgingSync = false, inSyncStreak = 4))
    }
}
