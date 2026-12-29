package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricWord
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.lyrics.hasWordSyncedLyrics
import com.music.bitchord.ui.LyricsResultCache
import com.music.bitchord.ui.isEmbeddedLyricsSufficient
import com.music.bitchord.ui.lyricsLookupKey
import com.music.bitchord.ui.resolveLyricsLookupOutcome
import com.music.bitchord.ui.shouldUseCachedLyricsFastPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies lyrics lookup keys, replay LRU caching (non-downgrade & background
 * upgrade), and embedded tag upgrade rules used by `MainViewModel.loadLyrics`.
 */
class LyricsLookupKeyTest {
    private val sources = setOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS, LyricsSource.GENIUS)
    private val order = listOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS, LyricsSource.GENIUS)

    private fun key(
        videoId: String = "abcdefghijk",
        sources: Set<LyricsSource> = this.sources,
        order: List<LyricsSource> = this.order,
        prioritize: Boolean = false,
    ) = lyricsLookupKey(videoId, sources, order, prioritize)

    private val wordSyncedLines = listOf(
        LyricLine(
            timeMs = 1_000L,
            text = "Hello world",
            words = listOf(
                LyricWord(1_000L, 1_500L, "Hello"),
                LyricWord(1_500L, 2_000L, "world"),
            ),
        ),
    )
    private val lineSyncedLines = listOf(LyricLine(timeMs = 1_000L, text = "Hello world"))
    private val plainLines = listOf(LyricLine(timeMs = 0L, text = "Hello world"))

    private val wordResult = LyricsRepository.Result(LyricsSource.BETTER_LYRICS, wordSyncedLines)
    private val lineResult = LyricsRepository.Result(LyricsSource.LRCLIB, lineSyncedLines)
    private val plainResult = LyricsRepository.Result(LyricsSource.GENIUS, plainLines)

    @Test
    fun `the same track under the same settings is not looked up twice`() {
        assertEquals(key(), key())
    }

    @Test
    fun `reordering sources, changing sources, or switching syllable sync is a new lookup`() {
        assertNotEquals(key(), key(order = order.reversed()))
        assertNotEquals(key(), key(sources = setOf(LyricsSource.LRCLIB)))
        assertNotEquals(key(), key(prioritize = true))
    }

    @Test
    fun `replaying a track reuses a cached word-synced result without downgrading`() {
        val cache = LyricsResultCache(maxEntries = 50)
        val lookupKey = key(prioritize = true)

        assertTrue(cache.putIfAllowed(lookupKey, wordResult, durationMs = 200_000L, isVideo = false, manualPick = false))
        val cached = cache[lookupKey]!!
        assertTrue(shouldUseCachedLyricsFastPath(cached, prioritizeWordSync = true))
        assertEquals(LyricsSource.BETTER_LYRICS, cached.source)

        // A later non-word-synced response must NEVER overwrite a cached word-synced entry.
        assertFalse(cache.putIfAllowed(lookupKey, lineResult, durationMs = 200_000L, isVideo = false, manualPick = false))
        assertFalse(cache.putIfAllowed(lookupKey, plainResult, durationMs = 200_000L, isVideo = false, manualPick = false))
        assertEquals(LyricsSource.BETTER_LYRICS, cache[lookupKey]?.source)
        assertTrue(cache[lookupKey]!!.lines.hasWordSyncedLyrics())
    }

    @Test
    fun `cached line-synced fallback attempts background upgrade when Prefer Word-Synced is on without clearing on timeout`() {
        val cache = LyricsResultCache(maxEntries = 50)
        val lookupKey = key(prioritize = true)
        assertTrue(cache.putIfAllowed(lookupKey, lineResult, durationMs = 200_000L, isVideo = false, manualPick = false))

        val cached = cache[lookupKey]!!
        // Fast path is used when Prefer Word-Synced is OFF, but NOT when it is ON.
        assertTrue(shouldUseCachedLyricsFastPath(cached, prioritizeWordSync = false))
        assertFalse(shouldUseCachedLyricsFastPath(cached, prioritizeWordSync = true))

        // Timeout (found == null) keeps cached line-synced fallback intact.
        val afterTimeout = resolveLyricsLookupOutcome(
            picked = null,
            found = null,
            cachedFallback = cached,
            embeddedFallback = null,
        )
        assertEquals(lineSyncedLines, afterTimeout.lines)
        assertEquals(LyricsSource.LRCLIB, afterTimeout.source)

        // Another line-synced result does not replace the cached fallback.
        val otherLine = LyricsRepository.Result(LyricsSource.KUGOU, lineSyncedLines)
        val afterLine = resolveLyricsLookupOutcome(
            picked = null,
            found = otherLine,
            cachedFallback = cached,
            embeddedFallback = null,
        )
        assertEquals(LyricsSource.LRCLIB, afterLine.source)

        // A word-synced hit upgrades both the displayed outcome and the cache.
        val afterUpgrade = resolveLyricsLookupOutcome(
            picked = null,
            found = wordResult,
            cachedFallback = cached,
            embeddedFallback = null,
        )
        assertEquals(wordSyncedLines, afterUpgrade.lines)
        assertEquals(LyricsSource.BETTER_LYRICS, afterUpgrade.source)
        assertTrue(cache.putIfAllowed(lookupKey, wordResult, durationMs = 200_000L, isVideo = false, manualPick = false))
        assertEquals(LyricsSource.BETTER_LYRICS, cache[lookupKey]?.source)
    }

    @Test
    fun `manual drawer picks and zero-duration non-video lookups are not cached`() {
        val cache = LyricsResultCache(maxEntries = 50)
        val lookupKey = key(prioritize = true)

        assertFalse(cache.putIfAllowed(lookupKey, wordResult, durationMs = 200_000L, isVideo = false, manualPick = true))
        assertFalse(cache.putIfAllowed(lookupKey, wordResult, durationMs = 0L, isVideo = false, manualPick = false))
        assertNull(cache[lookupKey])
    }

    @Test
    fun `line-synced embedded tags do not short-circuit online lookup when Prefer Word-Synced is on`() {
        assertTrue(isEmbeddedLyricsSufficient(wordSyncedLines, prioritizeWordSync = true))
        assertTrue(isEmbeddedLyricsSufficient(lineSyncedLines, prioritizeWordSync = false))
        assertFalse(isEmbeddedLyricsSufficient(lineSyncedLines, prioritizeWordSync = true))
        assertFalse(isEmbeddedLyricsSufficient(plainLines, prioritizeWordSync = false))

        // Online word-synced hit upgrades embedded line-synced fallback.
        val upgraded = resolveLyricsLookupOutcome(
            picked = null,
            found = wordResult,
            cachedFallback = null,
            embeddedFallback = lineSyncedLines,
        )
        assertEquals(wordSyncedLines, upgraded.lines)
        assertEquals(LyricsSource.BETTER_LYRICS, upgraded.source)

        // Online timeout or line-only reply keeps embedded line-synced fallback.
        val keptOnTimeout = resolveLyricsLookupOutcome(
            picked = null,
            found = null,
            cachedFallback = null,
            embeddedFallback = lineSyncedLines,
        )
        assertEquals(lineSyncedLines, keptOnTimeout.lines)
        assertNull(keptOnTimeout.source)

        val keptOnLineOnly = resolveLyricsLookupOutcome(
            picked = null,
            found = lineResult,
            cachedFallback = null,
            embeddedFallback = lineSyncedLines,
        )
        assertEquals(lineSyncedLines, keptOnLineOnly.lines)
        assertNull(keptOnLineOnly.source)
    }

    @Test
    fun `cache respects bounded LRU capacity`() {
        val cache = LyricsResultCache(maxEntries = 3)
        val k1 = key(videoId = "id1")
        val k2 = key(videoId = "id2")
        val k3 = key(videoId = "id3")
        val k4 = key(videoId = "id4")

        cache.putIfAllowed(k1, wordResult, durationMs = 180_000L, isVideo = false, manualPick = false)
        cache.putIfAllowed(k2, wordResult, durationMs = 180_000L, isVideo = false, manualPick = false)
        cache.putIfAllowed(k3, wordResult, durationMs = 180_000L, isVideo = false, manualPick = false)
        // Access k1 so k2 becomes least recently used.
        assertEquals(wordResult, cache[k1])
        cache.putIfAllowed(k4, wordResult, durationMs = 180_000L, isVideo = false, manualPick = false)

        assertEquals(3, cache.size())
        assertNull(cache[k2])
        assertEquals(wordResult, cache[k1])
        assertEquals(wordResult, cache[k3])
        assertEquals(wordResult, cache[k4])
    }
}
