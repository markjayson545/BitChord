package com.music.bitchord.ui.tv.player

import com.music.bitchord.data.lyrics.BetterLyrics
import com.music.bitchord.data.lyrics.BiniLyrics
import com.music.bitchord.data.lyrics.LrcRed
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricSyllable
import com.music.bitchord.data.lyrics.LyricWord
import com.music.bitchord.data.lyrics.LyricsPlus
import com.music.bitchord.data.lyrics.LyricsQuery
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.lyrics.hasWordSyncedLyrics
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.LyricsLookupOutcome
import com.music.bitchord.ui.LyricsResultCache
import com.music.bitchord.ui.isEmbeddedLyricsSufficient
import com.music.bitchord.ui.resolveLyricsLookupOutcome
import com.music.bitchord.ui.shouldUseCachedLyricsFastPath
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end tests for the TV module's "Prefer Word-Synced" pipeline:
 *
 *   TV settings state -> [tvLyricsLoadKey] -> [LyricsResultCache] / embedded check
 *   -> [LyricsRepository.pick] -> provider-internal fallbacks
 *      ([BiniLyrics], [LrcRed], [LyricsPlus], [BetterLyrics])
 *   -> published [LyricsLookupOutcome]
 *
 * Exercises every acceptance criterion deterministically on the JVM without
 * needing to reinstall or verify on an Android TV device.
 */
class TvWordSyncedLyricsTest {

    private val track = Song(
        videoId = "fHI8X4OXluQ",
        title = "Blinding Lights",
        artist = "The Weeknd",
        thumbnailUrl = null,
        durationText = "3:20",
        albumName = "After Hours",
    )

    private val localTrack = track.copy(
        localUri = "file:///storage/usb/music/blinding_lights.flac",
    )

    private val wordLines = listOf(
        LyricLine(
            timeMs = 1_000L,
            text = "Hello world",
            words = listOf(
                LyricWord(1_000L, 1_400L, "Hello"),
                LyricWord(1_400L, 2_000L, "world"),
            ),
        ),
    )

    private val syllableLines = listOf(
        LyricLine(
            timeMs = 1_000L,
            text = "enough",
            words = listOf(
                LyricWord(
                    startMs = 1_000L,
                    endMs = 1_800L,
                    text = "enough",
                    syllables = listOf(
                        LyricSyllable(1_000L, 1_200L, 0, 1),
                        LyricSyllable(1_200L, 1_800L, 1, 6),
                    ),
                ),
            ),
        ),
    )

    private val lineLines = listOf(LyricLine(timeMs = 1_000L, text = "Hello world"))
    private val plainLines = listOf(LyricLine(timeMs = 0L, text = "Hello world"))

    private val degenerateSingleSpanLine = listOf(
        LyricLine(
            timeMs = 1_000L,
            text = "Hello world today",
            words = listOf(LyricWord(1_000L, 3_000L, "Hello world today")),
        ),
    )

    private val lineSyncedTtml = """
        <tt xmlns="http://www.w3.org/ns/ttml" lrc:timing="Line">
          <body dur="3:20.000">
            <div><p begin="00:01.00" end="00:03.00">Hello world</p></div>
          </body>
        </tt>
    """.trimIndent()

    private val wordSyncedTtml = """
        <tt xmlns="http://www.w3.org/ns/ttml" lrc:timing="Word">
          <body dur="3:20.000">
            <div>
              <p begin="00:01.00" end="00:03.00">
                <span begin="00:01.00" end="00:01.80">Hello</span>
                <span begin="00:01.80" end="00:03.00">world</span>
              </p>
            </div>
          </body>
        </tt>
    """.trimIndent()

    /**
     * End-to-end simulator mirroring `TvLyricsLoaderEffect` + `MainViewModel.loadLyrics`
     * so tests verify key invalidation, replay cache fast-path, background upgrade,
     * embedded fallback, and provider selection as one cohesive pipeline.
     */
    private class TvLyricsPipelineHarness(
        private val embeddedProvider: (String) -> List<LyricLine>? = { null },
    ) {
        val cache = LyricsResultCache(maxEntries = 50)
        private var lastAppliedKey: TvLyricsLoadKey? = null
        private var lyricsFor: List<Any>? = null

        var published: LyricsLookupOutcome = LyricsLookupOutcome(null, null)
            private set
        var networkLookups: Int = 0
            private set

        suspend fun onTvState(
            song: Song,
            durationMs: Long,
            showVideo: Boolean,
            syncedLyrics: Boolean,
            lyricsSources: Set<LyricsSource>,
            lyricsSourceOrder: List<LyricsSource>,
            prioritizeSyllableSync: Boolean,
            fetchFromRepository: suspend (
                order: List<LyricsSource>,
                sources: Set<LyricsSource>,
                prioritizeWordSync: Boolean,
            ) -> LyricsRepository.Result?,
        ) {
            val tvKey = tvLyricsLoadKey(
                song = song,
                durationMs = durationMs,
                showVideo = showVideo,
                syncedLyrics = syncedLyrics,
                lyricsSources = lyricsSources,
                lyricsSourceOrder = lyricsSourceOrder,
                prioritizeSyllableSync = prioritizeSyllableSync,
            )
            // Mirrors Compose LaunchedEffect(tvKey): only fires when key changes.
            if (tvKey == lastAppliedKey) return
            lastAppliedKey = tvKey
            if (tvKey.showVideo) return

            val lookupKey = tvKey.lookupKey
            if (lyricsFor == lookupKey) return
            if (song.localUri == null && !song.isVideo && tvKey.durationMs <= 0L) return
            lyricsFor = lookupKey

            val activeSources = if (syncedLyrics) lyricsSources else emptySet()
            if (activeSources.isEmpty()) {
                published = LyricsLookupOutcome(null, null)
                return
            }

            val cached = cache[lookupKey]
            if (cached != null && shouldUseCachedLyricsFastPath(cached, prioritizeSyllableSync)) {
                published = LyricsLookupOutcome(cached.lines, cached.source)
                return
            }

            if (cached != null) {
                published = LyricsLookupOutcome(cached.lines, cached.source)
            } else {
                published = LyricsLookupOutcome(null, null)
            }

            var embeddedFallback: List<LyricLine>? = null
            if (song.localUri != null && cached == null) {
                embeddedProvider(song.localUri!!)?.let { embedded ->
                    published = LyricsLookupOutcome(embedded, null)
                    if (isEmbeddedLyricsSufficient(embedded, prioritizeSyllableSync)) return
                    embeddedFallback = embedded
                }
            }

            networkLookups++
            val found = fetchFromRepository(lyricsSourceOrder, activeSources, prioritizeSyllableSync)
            val outcome = resolveLyricsLookupOutcome(
                picked = null,
                found = found,
                cachedFallback = cached,
                embeddedFallback = embeddedFallback,
            )
            cache.putIfAllowed(
                key = lookupKey,
                result = found,
                durationMs = tvKey.durationMs,
                isVideo = song.isVideo,
                manualPick = false,
            )
            published = outcome
        }

        /** Simulates navigating to another track and returning so `lyricsFor` moves off the track. */
        fun switchAwayToAnotherTrack() {
            lastAppliedKey = null
            lyricsFor = listOf("otherTrackId")
        }
    }

    // ---- End-to-End TV Flow Tests -------------------------------------------

    @Test
    fun `end to end toggling Prefer Word-Synced in TV reloads current song and upgrades to word-by-word`() = runBlocking {
        val harness = TvLyricsPipelineHarness()
        val sources = setOf(LyricsSource.LRCLIB, LyricsSource.LRC_RED, LyricsSource.LYRICS_PLUS)
        val order = listOf(LyricsSource.LRCLIB, LyricsSource.LRC_RED, LyricsSource.LYRICS_PLUS)

        val repo: suspend (List<LyricsSource>, Set<LyricsSource>, Boolean) -> LyricsRepository.Result? = { ord, srcs, prio ->
            val racing = ord.filter { it in srcs }.map { source ->
                source to suspend {
                    when (source) {
                        LyricsSource.LRCLIB -> LyricsRepository.Result(source, lineLines)
                        LyricsSource.LRC_RED -> LyricsRepository.Result(source, lineLines)
                        LyricsSource.LYRICS_PLUS -> LyricsRepository.Result(source, wordLines)
                        else -> null
                    }
                }
            }
            LyricsRepository.pick(racing, prio)
        }

        // 1. Initially Prefer Word-Synced is OFF -> top-priority LRCLIB line-synced wins.
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = false, repo)
        assertEquals(LyricsSource.LRCLIB, harness.published.source)
        assertFalse(harness.published.lines!!.hasWordSyncedLyrics())
        assertEquals(1, harness.networkLookups)

        // 2. Listener toggles "Prefer Word-Synced" ON in TvLyricsSourcesDialog -> immediate reload!
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true, repo)
        assertEquals(LyricsSource.LYRICS_PLUS, harness.published.source)
        assertTrue(harness.published.lines!!.hasWordSyncedLyrics())
        assertEquals(2, harness.networkLookups)
    }

    @Test
    fun `end to end replaying a song restores cached word-synced lyrics even when network times out`() = runBlocking {
        val harness = TvLyricsPipelineHarness()
        val sources = setOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS)
        val order = listOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS)

        // Play #1: resolves word-by-word from BetterLyrics.
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { ord, srcs, prio ->
            LyricsRepository.pick(
                ord.filter { it in srcs }.map { source ->
                    source to suspend {
                        when (source) {
                            LyricsSource.LRCLIB -> LyricsRepository.Result(source, lineLines)
                            LyricsSource.BETTER_LYRICS -> LyricsRepository.Result(source, wordLines)
                            else -> null
                        }
                    }
                },
                prio,
            )
        }
        assertEquals(LyricsSource.BETTER_LYRICS, harness.published.source)
        assertTrue(harness.published.lines!!.hasWordSyncedLyrics())
        assertEquals(1, harness.networkLookups)

        // Play another song, then replay the original song while BetterLyrics is timing out / 503.
        harness.switchAwayToAnotherTrack()
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, _ ->
            // Must never be called on replay because cached word-synced hit takes the fast path.
            LyricsRepository.Result(LyricsSource.LRCLIB, lineLines)
        }

        assertEquals(1, harness.networkLookups)
        assertEquals(LyricsSource.BETTER_LYRICS, harness.published.source)
        assertTrue(harness.published.lines!!.hasWordSyncedLyrics())
    }

    @Test
    fun `end to end cached line-synced fallback upgrades on replay when word-synced recovers and survives timeout`() = runBlocking {
        val harness = TvLyricsPipelineHarness()
        val sources = setOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS)
        val order = listOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS)

        // Play #1: word-synced host has transient outage -> falls back to LRCLIB line-synced.
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, prio ->
            LyricsRepository.pick(
                listOf(
                    LyricsSource.LRCLIB to suspend { LyricsRepository.Result(LyricsSource.LRCLIB, lineLines) },
                    LyricsSource.BETTER_LYRICS to suspend { null },
                ),
                prio,
            )
        }
        assertEquals(LyricsSource.LRCLIB, harness.published.source)
        assertEquals(lineLines, harness.published.lines)

        // Replay #2: network completely times out -> keeps cached LRCLIB lines without clearing.
        harness.switchAwayToAnotherTrack()
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, _ ->
            null
        }
        assertEquals(LyricsSource.LRCLIB, harness.published.source)
        assertEquals(lineLines, harness.published.lines)

        // Replay #3: word-synced host recovers -> upgrades to BetterLyrics word-synced & caches it.
        harness.switchAwayToAnotherTrack()
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, prio ->
            LyricsRepository.pick(
                listOf(
                    LyricsSource.LRCLIB to suspend { LyricsRepository.Result(LyricsSource.LRCLIB, lineLines) },
                    LyricsSource.BETTER_LYRICS to suspend { LyricsRepository.Result(LyricsSource.BETTER_LYRICS, wordLines) },
                ),
                prio,
            )
        }
        assertEquals(LyricsSource.BETTER_LYRICS, harness.published.source)
        assertTrue(harness.published.lines!!.hasWordSyncedLyrics())

        // Replay #4: now cached as word-synced -> zero network calls!
        val lookupsBefore = harness.networkLookups
        harness.switchAwayToAnotherTrack()
        harness.onTvState(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, _ ->
            null
        }
        assertEquals(lookupsBefore, harness.networkLookups)
        assertEquals(LyricsSource.BETTER_LYRICS, harness.published.source)
    }

    @Test
    fun `end to end local TV track with line-synced embedded lyrics upgrades online when Prefer Word-Synced is on`() = runBlocking {
        val sources = setOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS)
        val order = listOf(LyricsSource.LRCLIB, LyricsSource.BETTER_LYRICS)

        // Online: upgrades embedded line-synced tag to word-by-word lyrics.
        val onlineHarness = TvLyricsPipelineHarness(embeddedProvider = { lineLines })
        onlineHarness.onTvState(localTrack, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, prio ->
            LyricsRepository.pick(
                listOf(LyricsSource.BETTER_LYRICS to suspend { LyricsRepository.Result(LyricsSource.BETTER_LYRICS, wordLines) }),
                prio,
            )
        }
        assertEquals(1, onlineHarness.networkLookups)
        assertEquals(LyricsSource.BETTER_LYRICS, onlineHarness.published.source)
        assertTrue(onlineHarness.published.lines!!.hasWordSyncedLyrics())

        // Offline: retains embedded line-synced tag cleanly.
        val offlineHarness = TvLyricsPipelineHarness(embeddedProvider = { lineLines })
        offlineHarness.onTvState(localTrack, 200_000L, false, true, sources, order, prioritizeSyllableSync = true) { _, _, _ ->
            null
        }
        assertEquals(1, offlineHarness.networkLookups)
        assertNull(offlineHarness.published.source)
        assertEquals(lineLines, offlineHarness.published.lines)

        // Prefer Word-Synced OFF: embedded line-synced tag short-circuits with zero network calls.
        val offHarness = TvLyricsPipelineHarness(embeddedProvider = { lineLines })
        offHarness.onTvState(localTrack, 200_000L, false, true, sources, order, prioritizeSyllableSync = false) { _, _, _ ->
            LyricsRepository.Result(LyricsSource.BETTER_LYRICS, wordLines)
        }
        assertEquals(0, offHarness.networkLookups)
        assertNull(offHarness.published.source)
        assertEquals(lineLines, offHarness.published.lines)
    }

    @Test
    fun `end to end exhausts provider ISRC fallbacks, mirrors, and variants to guarantee word-by-word lyrics`() = runBlocking {
        val query = LyricsQuery.from("Bad Blood (feat. Kendrick Lamar)", "Taylor Swift", durationMs = 200_000L)
        val lrcDocs = mapOf(
            "https://lrc.red/s/USUG12306001.ttml" to lineSyncedTtml,
            "https://lrc.red/s/USUG12306002.ttml" to wordSyncedTtml,
        )

        // LrcRed upgrades line-synced ISRC to word-synced sibling via search.
        val lrcRedUpgraded = LrcRed.lyrics(
            query = query,
            isrc = "USUG12306001",
            get = { lrcDocs[it] },
            prioritizeSyllableSync = true,
            searchGet = {
                """{"hits":[{"isrc":"USUG12306002","title":"Bad Blood","artist":"Taylor Swift, Kendrick Lamar","duration":200.0}]}"""
            },
        )
        assertTrue(lrcRedUpgraded!!.hasWordSyncedLyrics())

        // LyricsPlus waits past a faster line-synced mirror for a slower word-synced mirror.
        val mirrorPicked = LyricsPlus.raceMirrorCalls(
            hosts = listOf("https://mirror-a.example", "https://mirror-b.example"),
            prioritizeSyllableSync = true,
        ) { host ->
            if (host.contains("mirror-a")) lineLines else {
                delay(30L)
                wordLines
            }
        }
        assertTrue(mirrorPicked!!.second.hasWordSyncedLyrics())

        // BetterLyrics checks remaining query variants when variant 1 is only line-synced.
        val betterUpgraded = BetterLyrics.fetchVariantsWith(query, prioritizeSyllableSync = true) { _, artist ->
            if ("Kendrick" in artist) wordLines else lineLines
        }
        assertTrue(betterUpgraded!!.hasWordSyncedLyrics())

        // BiniLyrics chooses word-synced hit over earlier line-synced hit.
        val lineHit = BiniLyrics.Hit(
            trackName = "Blinding Lights",
            artistName = "The Weeknd",
            duration = 200,
            isrc = "USUG11904201",
            timingType = "line",
            lyricsUrl = "https://lrc.red/s/USUG11904201.ttml",
        )
        val wordHit = lineHit.copy(
            isrc = "USUG11904206",
            timingType = "word",
            lyricsUrl = "https://lrc.red/s/USUG11904206.ttml",
        )
        assertEquals("USUG11904206", BiniLyrics.pickIsrcHit(listOf(lineHit, wordHit))?.isrc)
        assertEquals(
            "USUG11904206",
            BiniLyrics.best(listOf(lineHit, wordHit), "Blinding Lights", "The Weeknd", 200_000L, prioritizeSyllableSync = true)?.isrc,
        )
    }

    // ---- Always Prefer Word-by-Word Selection Tests -------------------------

    @Test
    fun `always prefers word-by-word lyrics over line-synced and plain regardless of source order`() = runBlocking {
        val picked = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.GENIUS to suspend { LyricsRepository.Result(LyricsSource.GENIUS, plainLines) },
                LyricsSource.LRCLIB to suspend { LyricsRepository.Result(LyricsSource.LRCLIB, lineLines) },
                LyricsSource.LRC_RED to suspend { LyricsRepository.Result(LyricsSource.LRC_RED, lineLines) },
                LyricsSource.KUGOU to suspend { LyricsRepository.Result(LyricsSource.KUGOU, lineLines) },
                LyricsSource.LYRICS_PLUS to suspend { LyricsRepository.Result(LyricsSource.LYRICS_PLUS, wordLines) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.LYRICS_PLUS, picked?.source)
        assertTrue(picked!!.lines.hasWordSyncedLyrics())
    }

    @Test
    fun `always prefers real word-by-word lyrics over single-span whole-line payloads`() = runBlocking {
        assertFalse(degenerateSingleSpanLine.hasWordSyncedLyrics())

        val picked = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.LRC_RED to suspend { LyricsRepository.Result(LyricsSource.LRC_RED, degenerateSingleSpanLine) },
                LyricsSource.BETTER_LYRICS to suspend { LyricsRepository.Result(LyricsSource.BETTER_LYRICS, wordLines) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.BETTER_LYRICS, picked?.source)
        assertTrue(picked!!.lines.hasWordSyncedLyrics())
    }

    @Test
    fun `word-by-word lyrics win immediately without awaiting slower line-only sources ordered ahead`() = runBlocking {
        var lineOnlyAwaited = false
        val picked = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.LRCLIB to suspend {
                    lineOnlyAwaited = true
                    LyricsRepository.Result(LyricsSource.LRCLIB, lineLines)
                },
                LyricsSource.KUGOU to suspend {
                    lineOnlyAwaited = true
                    LyricsRepository.Result(LyricsSource.KUGOU, lineLines)
                },
                LyricsSource.BETTER_LYRICS to suspend { LyricsRepository.Result(LyricsSource.BETTER_LYRICS, wordLines) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.BETTER_LYRICS, picked?.source)
        assertFalse(lineOnlyAwaited)
    }

    @Test
    fun `syllable-synced single-word lines are recognized as word-by-word`() = runBlocking {
        val picked = LyricsRepository.pick(
            racing = listOf(
                LyricsSource.LRC_RED to suspend { LyricsRepository.Result(LyricsSource.LRC_RED, lineLines) },
                LyricsSource.BETTER_LYRICS_PORTATO to suspend { LyricsRepository.Result(LyricsSource.BETTER_LYRICS_PORTATO, syllableLines) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.BETTER_LYRICS_PORTATO, picked?.source)
        assertTrue(picked!!.lines.hasWordSyncedLyrics())
    }

    @Test
    fun `tvLyricsLoadKey changes whenever Prefer Word-Synced, order, sources, syncedLyrics, or localUri change`() {
        val sources = setOf(LyricsSource.LRC_RED, LyricsSource.BETTER_LYRICS, LyricsSource.LRCLIB)
        val order = listOf(LyricsSource.LRCLIB, LyricsSource.LRC_RED, LyricsSource.BETTER_LYRICS)

        val base = tvLyricsLoadKey(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = false)
        val wordOn = tvLyricsLoadKey(track, 200_000L, false, true, sources, order, prioritizeSyllableSync = true)
        val reordered = tvLyricsLoadKey(track, 200_000L, false, true, sources, order.reversed(), prioritizeSyllableSync = true)
        val syncedOff = tvLyricsLoadKey(track, 200_000L, false, false, sources, order, prioritizeSyllableSync = true)
        val withLocal = tvLyricsLoadKey(localTrack, 200_000L, false, true, sources, order, prioritizeSyllableSync = true)

        assertNotEquals(base, wordOn)
        assertNotEquals(wordOn, reordered)
        assertNotEquals(wordOn, syncedOff)
        assertNotEquals(wordOn, withLocal)
        assertEquals(localTrack.localUri, withLocal.localUri)
    }
}
