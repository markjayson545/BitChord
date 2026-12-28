package com.music.bitchord.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class TvVideoProfileTest {

    @Test
    fun `low ram is always the lowest tier`() {
        assertEquals(TvVideoTier.LOW, TvVideoProfile.tierFor(isLowRam = true, can720 = true, can1080 = true))
    }

    @Test
    fun `no 720p hardware decode is the lowest tier`() {
        assertEquals(TvVideoTier.LOW, TvVideoProfile.tierFor(isLowRam = false, can720 = false, can1080 = false))
    }

    @Test
    fun `720p without 1080p decode is medium`() {
        assertEquals(TvVideoTier.MEDIUM, TvVideoProfile.tierFor(isLowRam = false, can720 = true, can1080 = false))
        assertEquals(720, TvVideoProfile.forTier(TvVideoTier.MEDIUM).autoHeightCap)
    }

    @Test
    fun `full hardware decode is high`() {
        assertEquals(TvVideoTier.HIGH, TvVideoProfile.tierFor(isLowRam = false, can720 = true, can1080 = true))
        assertEquals(1080, TvVideoProfile.forTier(TvVideoTier.HIGH).autoHeightCap)
    }

    @Test
    fun `low tier caps stay within low hardware reach`() {
        val low = TvVideoProfile.forTier(TvVideoTier.LOW)
        assertEquals(480, low.autoHeightCap)
        assertEquals(480, low.maxHeight)
        assertEquals(30, low.maxFrameRate)
    }
}
