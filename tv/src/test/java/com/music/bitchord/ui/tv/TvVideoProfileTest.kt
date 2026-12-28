package com.music.bitchord.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TvVideoProfileTest {

    @Test
    fun `severe low ram without 1080p decode is the lowest tier`() {
        assertEquals(TvVideoTier.LOW, TvVideoProfile.tierFor(isActivityLowRam = true, can720 = true, can1080 = false))
    }

    @Test
    fun `no 720p hardware decode is the lowest tier`() {
        assertEquals(TvVideoTier.LOW, TvVideoProfile.tierFor(isActivityLowRam = false, can720 = false, can1080 = false))
    }

    @Test
    fun `720p without 1080p decode is medium`() {
        assertEquals(TvVideoTier.MEDIUM, TvVideoProfile.tierFor(isActivityLowRam = false, can720 = true, can1080 = false))
        assertEquals(720, TvVideoProfile.forTier(TvVideoTier.MEDIUM).autoHeightCap)
    }

    @Test
    fun `1080p hardware decode without 4k is high`() {
        assertEquals(TvVideoTier.HIGH, TvVideoProfile.tierFor(isActivityLowRam = false, can720 = true, can1080 = true, can2160 = false))
        val high = TvVideoProfile.forTier(TvVideoTier.HIGH)
        assertEquals(1080, high.autoHeightCap)
        assertEquals(15_000_000, high.maxBitrate)
    }

    @Test
    fun `4k hardware decode selects UHD_4K even on 1_75-3GB non-Go TVs`() {
        assertEquals(TvVideoTier.UHD_4K, TvVideoProfile.tierFor(isActivityLowRam = false, can720 = true, can1080 = true, can2160 = true))
        val uhd = TvVideoProfile.forTier(TvVideoTier.UHD_4K)
        assertEquals(2160, uhd.autoHeightCap)
        assertEquals(4096, uhd.maxWidth)
        assertEquals(2160, uhd.maxHeight)
        assertNull(uhd.maxBitrate)
        assertEquals(60, uhd.maxFrameRate)
    }

    @Test
    fun `low tier caps stay within low hardware reach`() {
        val low = TvVideoProfile.forTier(TvVideoTier.LOW)
        assertEquals(480, low.autoHeightCap)
        assertEquals(480, low.maxHeight)
        assertEquals(30, low.maxFrameRate)
    }
}
