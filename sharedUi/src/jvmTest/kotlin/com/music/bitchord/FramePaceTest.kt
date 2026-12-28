package com.music.bitchord

import com.music.bitchord.ui.player.FramePaceAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FramePaceTest {
    private val period30Fps = 1_000_000_000L / 30L // 33.333 ms
    private val vsync60Hz = 16_666_666L
    private val vsync50Hz = 20_000_000L

    @Before
    fun reset() {
        FramePaceAnchor.resetForTest()
    }

    @Test
    fun staggeredCallersShareSameEvenVsyncBucketsAt60Hz() {
        val t0 = 10_000_000_000L
        var aLastNanos = t0
        var aLastBucket = FramePaceAnchor.bucket(t0, period30Fps)
        var aAligned = false
        var bLastNanos = t0 + vsync60Hz
        var bLastBucket = FramePaceAnchor.bucket(t0 + vsync60Hz, period30Fps)
        var bAligned = false

        val aTicks = mutableListOf<Int>()
        val bTicks = mutableListOf<Int>()

        for (frame in 1..12) {
            val now = t0 + frame * vsync60Hz
            val nextA = FramePaceAnchor.shouldAdvance(now, aLastNanos, aLastBucket, period30Fps, aAligned)
            if (nextA >= 0L) {
                aLastNanos = now
                aLastBucket = nextA
                aAligned = true
                aTicks.add(frame)
            }
            if (frame >= 2) {
                val nextB = FramePaceAnchor.shouldAdvance(now, bLastNanos, bLastBucket, period30Fps, bAligned)
                if (nextB >= 0L) {
                    bLastNanos = now
                    bLastBucket = nextB
                    bAligned = true
                    bTicks.add(frame)
                }
            }
        }

        // Caller B starts on odd frame 1, so its first advance aligns onto even frame 2 with A.
        assertEquals(listOf(2, 4, 6, 8, 10, 12), aTicks)
        assertEquals(listOf(2, 4, 6, 8, 10, 12), bTicks)
    }

    @Test
    fun throttlesGracefullyAt50Hz() {
        val t0 = 5_000_000_000L
        var lastNanos = t0
        var lastBucket = FramePaceAnchor.bucket(t0, period30Fps)
        val ticks = mutableListOf<Int>()

        for (frame in 1..10) {
            val now = t0 + frame * vsync50Hz
            val next = FramePaceAnchor.shouldAdvance(now, lastNanos, lastBucket, period30Fps)
            if (next >= 0L) {
                lastNanos = now
                lastBucket = next
                ticks.add(frame)
            }
        }

        // At 50 Hz (20ms vsyncs) with 33ms period, advancing every 2nd frame (~40ms) keeps cadence steady.
        assertEquals(listOf(2, 4, 6, 8, 10), ticks)
        assertTrue(ticks.all { it % 2 == 0 })
    }
}
