package com.music.bitchord.data.lyrics

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LyricsPickTest {

    private fun result(source: LyricsSource, timeMs: Long) =
        LyricsRepository.Result(source, listOf(LyricLine(timeMs = timeMs, text = "line")))

    private fun lineSyncedLines(text: String = "first second") =
        listOf(LyricLine(timeMs = 1_000L, text = text))

    private fun wordSyncedLines() = listOf(
        LyricLine(
            timeMs = 1_000L,
            text = "first second",
            words = listOf(
                LyricWord(1_000L, 1_400L, "first"),
                LyricWord(1_400L, 2_000L, "second"),
            ),
        ),
    )

    private fun wordSynced(source: LyricsSource) = LyricsRepository.Result(source, wordSyncedLines())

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

    // ---- LyricsRepository.pick ----------------------------------------------

    @Test
    fun `plain lyrics found first do not shadow line-synced ones when syllable sync is preferred`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.YOUTUBE_MUSIC to suspend { result(LyricsSource.YOUTUBE_MUSIC, 0L) },
                LyricsSource.LRCLIB to suspend { result(LyricsSource.LRCLIB, 1_000L) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.LRCLIB, picked?.source)
    }

    @Test
    fun `plain lyrics are still the answer when nothing is timed`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(LyricsSource.YOUTUBE_MUSIC to suspend { result(LyricsSource.YOUTUBE_MUSIC, 0L) }),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.YOUTUBE_MUSIC, picked?.source)
    }

    @Test
    fun `word-by-word lyrics always beat line-synced lyrics when syllable sync is preferred`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.LRCLIB to suspend { result(LyricsSource.LRCLIB, 1_000L) },
                LyricsSource.LRC_RED to suspend { result(LyricsSource.LRC_RED, 1_000L) },
                LyricsSource.LYRICS_PLUS to suspend { wordSynced(LyricsSource.LYRICS_PLUS) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.LYRICS_PLUS, picked?.source)
    }

    @Test
    fun `higher-priority line-synced wins when syllable sync preference is off`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.LRCLIB to suspend { result(LyricsSource.LRCLIB, 1_000L) },
                LyricsSource.LYRICS_PLUS to suspend { wordSynced(LyricsSource.LYRICS_PLUS) },
            ),
            prioritizeSyllableSync = false,
        )

        assertEquals(LyricsSource.LRCLIB, picked?.source)
    }

    @Test
    fun `falls back to highest-priority line-synced when all sources miss word-synced`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.LRCLIB to suspend { result(LyricsSource.LRCLIB, 1_000L) },
                LyricsSource.LRC_RED to suspend { result(LyricsSource.LRC_RED, 1_000L) },
                LyricsSource.BETTER_LYRICS to suspend { null },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.LRCLIB, picked?.source)
    }

    @Test
    fun `single-span multi-word line does not mask a true word-synced source`() = runBlocking {
        val fakeWord = LyricsRepository.Result(
            LyricsSource.LRC_RED,
            listOf(
                LyricLine(
                    timeMs = 1_000L,
                    text = "whole line in one span",
                    words = listOf(LyricWord(1_000L, 3_000L, "whole line in one span")),
                ),
            ),
        )
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.LRC_RED to suspend { fakeWord },
                LyricsSource.BETTER_LYRICS to suspend { wordSynced(LyricsSource.BETTER_LYRICS) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.BETTER_LYRICS, picked?.source)
    }

    // ---- BiniLyrics ---------------------------------------------------------

    @Test
    fun `BiniLyrics pickIsrcHit prefers word timing with lyricsUrl over earlier line timing`() {
        val lineHit = BiniLyrics.Hit(
            isrc = "USUG11904201",
            timingType = "line",
            lyricsUrl = "https://lrc.red/s/USUG11904201.ttml",
        )
        val wordNoUrl = BiniLyrics.Hit(
            isrc = "USUG11904202",
            timingType = "word",
            lyricsUrl = null,
        )
        val wordWithUrl = BiniLyrics.Hit(
            isrc = "USUG11904206",
            timingType = "word",
            lyricsUrl = "https://lrc.red/s/USUG11904206.ttml",
        )

        assertEquals(wordWithUrl, BiniLyrics.pickIsrcHit(listOf(lineHit, wordNoUrl, wordWithUrl)))
        assertEquals(lineHit, BiniLyrics.pickIsrcHit(listOf(lineHit, wordNoUrl)))
    }

    @Test
    fun `BiniLyrics best prioritizes word hit when syllable sync is preferred and falls back to line`() {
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
        val wrongWordHit = wordHit.copy(
            trackName = "Different Song",
            isrc = "USUG11909999",
        )

        assertEquals(
            "USUG11904206",
            BiniLyrics.best(listOf(lineHit, wordHit), "Blinding Lights", "The Weeknd", 200_000L, prioritizeSyllableSync = true)?.isrc,
        )
        assertEquals(
            "USUG11904201",
            BiniLyrics.best(listOf(lineHit, wrongWordHit), "Blinding Lights", "The Weeknd", 200_000L, prioritizeSyllableSync = true)?.isrc,
        )
        assertEquals(
            "USUG11904201",
            BiniLyrics.best(listOf(lineHit, wordHit), "Blinding Lights", "The Weeknd", 200_000L, prioritizeSyllableSync = false)?.isrc,
        )
    }

    @Test
    fun `BiniLyrics identify continues to name variants when ISRC returns only line timing and syllable sync is on`() = runBlocking {
        val query = LyricsQuery.from("Blinding Lights", "The Weeknd", durationMs = 200_000L)
        val lineIsrcResponse = """
            {"total":1,"results":[{"track_name":"Blinding Lights","artist_name":"The Weeknd",
            "duration":200,"isrc":"USUG11904201","timing_type":"line",
            "lyricsUrl":"https://lrc.red/s/USUG11904201.ttml"}]}
        """.trimIndent()
        val wordVariantResponse = """
            {"total":1,"results":[{"track_name":"Blinding Lights","artist_name":"The Weeknd",
            "duration":200,"isrc":"USUG11904206","timing_type":"word",
            "lyricsUrl":"https://lrc.red/s/USUG11904206.ttml"}]}
        """.trimIndent()

        var variantQueried = false
        val fakeGet: suspend (String) -> String? = { url ->
            if ("isrc=" in url) {
                lineIsrcResponse
            } else {
                variantQueried = true
                wordVariantResponse
            }
        }

        val upgraded = BiniLyrics.identify(query, isrc = "USUG11904201", prioritizeSyllableSync = true, get = fakeGet)
        assertTrue(variantQueried)
        assertEquals("USUG11904206", upgraded?.isrc)

        variantQueried = false
        val shortCircuited = BiniLyrics.identify(query, isrc = "USUG11904201", prioritizeSyllableSync = false, get = fakeGet)
        assertFalse(variantQueried)
        assertEquals("USUG11904201", shortCircuited?.isrc)
    }

    // ---- LrcRed -------------------------------------------------------------

    @Test
    fun `LrcRed searches for a word-synced sibling when ISRC TTML is line-synced and syllable sync is on`() = runBlocking {
        val query = LyricsQuery.from("Blinding Lights", "The Weeknd", durationMs = 200_000L)
        val searchJson = """
            {"hits":[{"isrc":"USUG11904206","title":"Blinding Lights","artist":"The Weeknd","duration":200.0}]}
        """.trimIndent()
        val docs = mapOf(
            "https://lrc.red/s/USUG11904201.ttml" to lineSyncedTtml,
            "https://lrc.red/s/USUG11904206.ttml" to wordSyncedTtml,
        )

        var searchCalled = false
        val wordResult = LrcRed.lyrics(
            query = query,
            isrc = "USUG11904201",
            get = { url -> docs[url] },
            prioritizeSyllableSync = true,
            searchGet = {
                searchCalled = true
                searchJson
            },
        )
        assertTrue(searchCalled)
        assertNotNull(wordResult)
        assertTrue(wordResult.hasWordSyncedLyrics())

        // Falls back to ISRC line-synced TTML when search yields no word-synced sibling.
        val fallbackResult = LrcRed.lyrics(
            query = query,
            isrc = "USUG11904201",
            get = { url -> docs[url] },
            prioritizeSyllableSync = true,
            searchGet = { """{"hits":[]}""" },
        )
        assertNotNull(fallbackResult)
        assertFalse(fallbackResult.hasWordSyncedLyrics())
        assertEquals("Hello world", fallbackResult.first { !it.isGap }.text)

        // With preference OFF, returns ISRC line-synced immediately without searching.
        searchCalled = false
        val offResult = LrcRed.lyrics(
            query = query,
            isrc = "USUG11904201",
            get = { url -> docs[url] },
            prioritizeSyllableSync = false,
            searchGet = {
                searchCalled = true
                searchJson
            },
        )
        assertFalse(searchCalled)
        assertNotNull(offResult)
        assertFalse(offResult.hasWordSyncedLyrics())
    }

    // ---- LyricsPlus ---------------------------------------------------------

    @Test
    fun `LyricsPlus mirror race prefers slower word-synced mirror when syllable sync is on`() = runBlocking {
        val hosts = listOf("https://fast-line.example", "https://slow-word.example")

        val preferred = LyricsPlus.raceMirrorCalls(hosts, prioritizeSyllableSync = true) { host ->
            if (host == hosts[0]) {
                lineSyncedLines()
            } else {
                delay(40L)
                wordSyncedLines()
            }
        }
        assertEquals(hosts[1], preferred?.first)
        assertTrue(preferred!!.second.hasWordSyncedLyrics())

        // Falls back to line-synced mirror when no mirror returns word-synced lyrics.
        val fallback = LyricsPlus.raceMirrorCalls(hosts, prioritizeSyllableSync = true) { host ->
            if (host == hosts[0]) lineSyncedLines() else null
        }
        assertEquals(hosts[0], fallback?.first)
        assertFalse(fallback!!.second.hasWordSyncedLyrics())

        // Returns faster line-synced mirror immediately when preference is off.
        val fastLine = LyricsPlus.raceMirrorCalls(hosts, prioritizeSyllableSync = false) { host ->
            if (host == hosts[0]) {
                lineSyncedLines()
            } else {
                delay(200L)
                wordSyncedLines()
            }
        }
        assertEquals(hosts[0], fastLine?.first)
        assertFalse(fastLine!!.second.hasWordSyncedLyrics())
    }

    @Test
    fun `LyricsPlus retries name variants without ISRC when ISRC pass returns only line-synced`() = runBlocking {
        val query = LyricsQuery.from("Bad Blood (feat. Kendrick Lamar)", "Taylor Swift", durationMs = 200_000L)
        val seenIsrcs = mutableListOf<String?>()
        val lines = LyricsPlus.lyricsWith(
            query = query,
            isrc = "USUG12306001",
            prioritizeSyllableSync = true,
        ) { _, _, reqIsrc ->
            seenIsrcs += reqIsrc
            if (reqIsrc != null) lineSyncedLines() else wordSyncedLines()
        }

        assertEquals(listOf("USUG12306001", null), seenIsrcs)
        assertNotNull(lines)
        assertTrue(lines.hasWordSyncedLyrics())
    }

    // ---- BetterLyrics -------------------------------------------------------

    @Test
    fun `BetterLyrics tries remaining query variants when earlier variant is only line-synced`() = runBlocking {
        val query = LyricsQuery.from("Bad Blood (feat. Kendrick Lamar)", "Taylor Swift", durationMs = 200_000L)
        assertEquals(2, query.queryVariants().size)

        var calls = 0
        val upgraded = BetterLyrics.fetchVariantsWith(query, prioritizeSyllableSync = true) { _, artist ->
            calls++
            if ("Kendrick" in artist) wordSyncedLines() else lineSyncedLines()
        }
        assertEquals(2, calls)
        assertNotNull(upgraded)
        assertTrue(upgraded.hasWordSyncedLyrics())

        // Falls back to first variant's line-synced lyrics if second variant misses.
        val fallback = BetterLyrics.fetchVariantsWith(query, prioritizeSyllableSync = true) { _, artist ->
            if ("Kendrick" in artist) null else lineSyncedLines()
        }
        assertNotNull(fallback)
        assertFalse(fallback.hasWordSyncedLyrics())

        // Short-circuits on first variant when preference is off.
        calls = 0
        val shortCircuit = BetterLyrics.fetchVariantsWith(query, prioritizeSyllableSync = false) { _, artist ->
            calls++
            if ("Kendrick" in artist) wordSyncedLines() else lineSyncedLines()
        }
        assertEquals(1, calls)
        assertNotNull(shortCircuit)
        assertFalse(shortCircuit.hasWordSyncedLyrics())
    }
}
