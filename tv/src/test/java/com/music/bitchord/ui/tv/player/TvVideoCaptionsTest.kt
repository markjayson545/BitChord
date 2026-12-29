package com.music.bitchord.ui.tv.player

import com.music.bitchord.data.lyrics.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvVideoCaptionsTest {

    @Test
    fun activeVideoCaptionAtRespectsIntroSilenceAndOverlappingCues() {
        val cues = listOf(
            LyricLine(timeMs = 10_000L, text = "First line", sungUntilMs = 14_000L),
            LyricLine(timeMs = 20_000L, text = "Second line", sungUntilMs = 25_000L),
            LyricLine(timeMs = 23_000L, text = "Overlapping next line", sungUntilMs = 28_000L),
        )

        // Before first caption (video intro scene)
        assertNull(activeVideoCaptionAt(emptyList(), 5_000L))
        assertNull(activeVideoCaptionAt(cues, 9_999L))

        // Inside first caption
        assertEquals("First line", activeVideoCaptionAt(cues, 10_000L))
        assertEquals("First line", activeVideoCaptionAt(cues, 14_000L))

        // Silent scene / dialogue break after cue end time
        assertNull(activeVideoCaptionAt(cues, 14_001L))
        assertNull(activeVideoCaptionAt(cues, 19_999L))

        // Advances cleanly even when next ASR cue starts before previous end time
        assertEquals("Second line", activeVideoCaptionAt(cues, 22_000L))
        assertEquals("Overlapping next line", activeVideoCaptionAt(cues, 23_000L))
        assertNull(activeVideoCaptionAt(cues, 28_001L))
    }

    @Test
    fun resolvedCaptionPositionMsClampsCarriedDeltaTo1500Ms() {
        val sampledAt = 10_000_000_000L
        // 5 seconds elapsed without a fresh poll (e.g. buffering stall) must clamp at +1,500ms.
        val clamped = resolvedCaptionPositionMs(
            positionMs = 20_000L,
            sampledAtNanos = sampledAt,
            nowNanos = sampledAt + 5_000_000_000L,
            durationMs = 180_000L,
            isPlaying = true,
            advancing = true,
            seeks = 3,
            sampledSeeks = 3,
        )
        assertEquals(21_500L, clamped)

        // Normal 400ms elapsed carries forward accurately.
        val normal = resolvedCaptionPositionMs(
            positionMs = 20_000L,
            sampledAtNanos = sampledAt,
            nowNanos = sampledAt + 400_000_000L,
            durationMs = 180_000L,
            isPlaying = true,
            advancing = true,
            seeks = 3,
            sampledSeeks = 3,
        )
        assertEquals(20_400L, normal)
    }

    @Test
    fun resolvedCaptionPositionMsSuppressesPreSwapTimestampsUntilSeekSampleArrives() {
        val sampledAt = 10_000_000_000L
        // Immediately after trackKey swap/seek, seeks incremented ahead of sampledSeeks:
        // must return null so stale pre-swap position never flashes the wrong caption cue.
        val pending = resolvedCaptionPositionMs(
            positionMs = 95_000L,
            sampledAtNanos = sampledAt,
            nowNanos = sampledAt + 100_000_000L,
            durationMs = 180_000L,
            isPlaying = true,
            advancing = true,
            seeks = 4,
            sampledSeeks = 3,
        )
        assertNull(pending)

        // Once PlaybackPosition.report() publishes the post-swap sample, captions resume cleanly.
        val settled = resolvedCaptionPositionMs(
            positionMs = 12_000L,
            sampledAtNanos = sampledAt + 200_000_000L,
            nowNanos = sampledAt + 300_000_000L,
            durationMs = 180_000L,
            isPlaying = true,
            advancing = true,
            seeks = 4,
            sampledSeeks = 4,
        )
        assertEquals(12_100L, settled)
    }
}
