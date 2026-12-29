package com.music.bitchord.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionSwapGuardTest {

    @Test
    fun `local playback may swap a version`() {
        assertFalse(shouldDeferVersionSwap(remoteSpeakerActive = false))
    }

    @Test
    fun `a Cast or watch speaker keeps its current cut`() {
        assertTrue(shouldDeferVersionSwap(remoteSpeakerActive = true))
    }

    @Test
    fun `in-flight swap guard rejects a newly clicked song at the same queue index`() {
        assertTrue(
            isVersionSwapStillValid(
                playerMatches = true,
                currentIndex = 0,
                expectedIndex = 0,
                currentMediaId = "songA",
                expectedMediaId = "songA",
            ),
        )
        // New queue replaced index 0 with songB while songA was mid-swap.
        assertFalse(
            isVersionSwapStillValid(
                playerMatches = true,
                currentIndex = 0,
                expectedIndex = 0,
                currentMediaId = "songB",
                expectedMediaId = "songA",
            ),
        )
        assertFalse(
            isVersionSwapStillValid(
                playerMatches = true,
                currentIndex = 1,
                expectedIndex = 0,
                currentMediaId = "songA",
                expectedMediaId = "songA",
            ),
        )
        assertFalse(
            isVersionSwapStillValid(
                playerMatches = false,
                currentIndex = 0,
                expectedIndex = 0,
                currentMediaId = "songA",
                expectedMediaId = "songA",
            ),
        )
    }
}
