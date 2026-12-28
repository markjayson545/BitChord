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
}
