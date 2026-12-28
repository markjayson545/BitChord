package com.music.bitchord.ui.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TvVersionSwitcherTest {

    @Test
    fun `tvVideoQualityLabel maps standard TV resolutions`() {
        assertEquals("8K", tvVideoQualityLabel(4320))
        assertEquals("4K", tvVideoQualityLabel(2160))
        assertEquals("2K", tvVideoQualityLabel(1440))
        assertEquals("FullHD", tvVideoQualityLabel(1080))
        assertEquals("HD", tvVideoQualityLabel(720))
        assertEquals("480p", tvVideoQualityLabel(480))
    }

    @Test
    fun `onTrackChanged keeps initial state clean when not switching`() {
        val switcher = TvVersionSwitcher()
        assertFalse(switcher.isSwitching)
        assertFalse(switcher.switchingToVideo)
        switcher.onTrackChanged("abc123")
        assertFalse(switcher.isSwitching)
        assertFalse(switcher.switchingToVideo)
    }
}
