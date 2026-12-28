package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LyricsMatchTest {

    @Test
    fun `bad blood feat kendrick rejects solo cut and accepts apple or spotify filing`() {
        val solo = LyricsMatch.Candidate(
            title = "Bad Blood (Taylor's Version)",
            artist = "Taylor Swift",
            durationSec = 211.0,
        )
        val appleFeat = LyricsMatch.Candidate(
            title = "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)",
            artist = "Taylor Swift",
            durationSec = 200.0,
        )
        val spotifyFeat = LyricsMatch.Candidate(
            title = "Bad Blood (Taylor's Version)",
            artist = "Taylor Swift, Kendrick Lamar",
            durationSec = 200.0,
        )

        val wantedTitle = "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)"
        assertFalse(LyricsMatch.matches(solo, wantedTitle, "Taylor Swift", 200_000L))
        assertTrue(LyricsMatch.matches(appleFeat, wantedTitle, "Taylor Swift", 200_000L))
        assertTrue(LyricsMatch.matches(spotifyFeat, wantedTitle, "Taylor Swift", 200_000L))

        // Even with duration unknown (0L), solo MUST be rejected.
        assertFalse(LyricsMatch.matches(solo, wantedTitle, "Taylor Swift", 0L))

        val picked = LyricsMatch.pickBest(listOf(solo, spotifyFeat), wantedTitle, "Taylor Swift", 200_000L) { it }
        assertEquals(spotifyFeat, picked)
    }

    @Test
    fun `solo bad blood rejects featured cut symmetrically`() {
        val feat = LyricsMatch.Candidate(
            title = "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)",
            artist = "Taylor Swift",
            durationSec = 200.0,
        )
        val solo = LyricsMatch.Candidate(
            title = "Bad Blood (Taylor's Version)",
            artist = "Taylor Swift",
            durationSec = 211.0,
        )
        assertFalse(LyricsMatch.matches(feat, "Bad Blood (Taylor's Version)", "Taylor Swift", 211_000L))
        assertTrue(LyricsMatch.matches(solo, "Bad Blood (Taylor's Version)", "Taylor Swift", 211_000L))
    }

    @Test
    fun `same duration solo vs feat does not collide`() {
        val solo = LyricsMatch.Candidate("Levitating", "Dua Lipa", durationSec = 203.0)
        assertFalse(LyricsMatch.matches(solo, "Levitating (feat. DaBaby)", "Dua Lipa", 203_000L))
        assertFalse(
            LyricsMatch.matches(
                LyricsMatch.Candidate("Levitating (feat. DaBaby)", "Dua Lipa", durationSec = 203.0),
                "Levitating",
                "Dua Lipa",
                203_000L,
            ),
        )
    }

    @Test
    fun `cross filing dracula feat jennie matches artist credit`() {
        val hit = LyricsMatch.Candidate("Dracula", "Tame Impala, JENNIE", durationSec = 205.0)
        assertTrue(LyricsMatch.matches(hit, "Dracula (feat. JENNIE)", "Tame Impala", 205_000L))
    }

    @Test
    fun `distinct edition versions do not cross match`() {
        val baseArtist = "Taylor Swift"
        val taylors = LyricsMatch.Candidate("Bad Blood (Taylor's Version)", baseArtist, durationSec = 211.0)
        assertFalse(LyricsMatch.matches(taylors, "Bad Blood (Radio Version)", baseArtist, 211_000L))
        assertFalse(LyricsMatch.matches(taylors, "Bad Blood (Japanese Ver.)", baseArtist, 211_000L))
        assertFalse(LyricsMatch.matches(taylors, "Bad Blood (Clean Version)", baseArtist, 211_000L))
        assertFalse(LyricsMatch.matches(taylors, "Bad Blood (10 Minute Version)", baseArtist, 211_000L))
        assertFalse(LyricsMatch.matches(taylors, "Bad Blood (Mixed)", baseArtist, 211_000L))
        assertFalse(
            LyricsMatch.matches(
                LyricsMatch.Candidate("Snow On The Beach (feat. Lana Del Rey)", baseArtist, durationSec = 256.0),
                "Snow On The Beach (feat. More Lana Del Rey)",
                baseArtist,
                256_000L,
            ),
        )
    }

    @Test
    fun `multi composer track still matches singer only hit`() {
        val hit = LyricsMatch.Candidate(
            title = "Tum Hi Ho (From \"Aashiqui 2\")",
            artist = "Arijit Singh",
            durationSec = 261.974,
        )
        assertTrue(LyricsMatch.matches(hit, "Tum Hi Ho", "Mithoon, Arijit Singh", 262_000L))
    }

    @Test
    fun `queen does not match queensryche`() {
        assertFalse(LyricsMatch.artistMatches("Queensrÿche", "Queen"))
    }

    @Test
    fun `ttml body dur mismatch and lyric span overflow are rejected`() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"><body dur="3:31.000">
            <div><p begin="0:01.000" end="0:03.000">Line one</p></div>
            </body></tt>
        """.trimIndent()
        val parsed = TtmlLyrics.parseDocument(ttml)
        assertEquals(211_000L, parsed.bodyDurationMs)
        assertFalse(LyricsMatch.matchesBodyDuration(parsed.bodyDurationMs, 200_000L))
        assertTrue(LyricsMatch.matchesBodyDuration(parsed.bodyDurationMs, 211_000L))

        val overflowLines = listOf(
            LyricLine(10_000L, "Early"),
            LyricLine(210_000L, "Too late"),
        )
        assertFalse(LyricsMatch.matchesLyricSpan(overflowLines, 200_000L))
        assertTrue(LyricsMatch.matchesLyricSpan(overflowLines, 210_000L))
        assertTrue(LyricsMatch.matchesLyricSpan(listOf(LyricLine(0L, "Plain line")), 10_000L))
        assertNull(
            LyricsMatch.pickBest(
                listOf(LyricsMatch.Candidate("Song", "Artist", durationSec = 220.0)),
                "Song",
                "Artist",
                200_000L,
                durationToleranceSec = 4.0,
            ) { it },
        )
    }
}
