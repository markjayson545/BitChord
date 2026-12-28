package com.music.bitchord.data.lyrics

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Deterministic accuracy benchmark covering diverse music tracks and music videos.
 * Measures per-category accuracy, Audio vs. Video accuracy, overall accuracy, and
 * wrong-lyrics false-positive rate across our matching, duration, and routing pipeline.
 */
class LyricsAccuracyBenchmarkTest {

    private data class CaseResult(
        val category: String,
        val isVideo: Boolean,
        val isNegative: Boolean,
        val name: String,
        val passed: Boolean,
        val detail: String = "",
    )

    private fun checkMatch(
        category: String,
        name: String,
        wantedTitle: String,
        wantedArtist: String,
        durationMs: Long,
        candTitle: String,
        candArtist: String,
        candDurationSec: Double?,
        expectMatch: Boolean,
        album: String? = null,
        candAlbum: String? = null,
        toleranceSec: Double = 3.0,
    ): CaseResult {
        val actual = LyricsMatch.matches(
            cand = LyricsMatch.Candidate(candTitle, candArtist, candAlbum, candDurationSec),
            wantedTitle = wantedTitle,
            wantedArtist = wantedArtist,
            durationMs = durationMs,
            album = album,
            durationToleranceSec = toleranceSec,
        )
        return CaseResult(
            category = category,
            isVideo = false,
            isNegative = !expectMatch,
            name = name,
            passed = actual == expectMatch,
            detail = "expected=$expectMatch actual=$actual",
        )
    }

    @Test
    fun `music and music video lyrics accuracy benchmark`() = runBlocking {
        val results = mutableListOf<CaseResult>()

        // 1. Featured vs. Solo (different durations)
        val cFeatDiff = "1. Featured vs Solo (diff duration)"
        results += checkMatch(
            cFeatDiff, "Bad Blood (feat. Kendrick Lamar) (TV) rejects solo",
            "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 200_000,
            "Bad Blood (Taylor's Version)", "Taylor Swift", 211.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatDiff, "Bad Blood (feat. Kendrick Lamar) (TV) accepts Apple feat",
            "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 200_000,
            "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 200.0, expectMatch = true,
        )
        results += checkMatch(
            cFeatDiff, "Bad Blood (feat. Kendrick Lamar) (TV) accepts Spotify feat",
            "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 200_000,
            "Bad Blood (Taylor's Version)", "Taylor Swift, Kendrick Lamar", 200.0, expectMatch = true,
        )
        results += checkMatch(
            cFeatDiff, "Solo Bad Blood (TV) rejects Kendrick feat",
            "Bad Blood (Taylor's Version)", "Taylor Swift", 211_000,
            "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 200.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatDiff, "Karma (feat. Ice Spice) rejects solo",
            "Karma (feat. Ice Spice)", "Taylor Swift", 201_000,
            "Karma", "Taylor Swift", 204.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatDiff, "Karma (feat. Ice Spice) accepts artist-field credit",
            "Karma (feat. Ice Spice)", "Taylor Swift", 201_000,
            "Karma", "Taylor Swift, Ice Spice", 201.0, expectMatch = true,
        )
        results += checkMatch(
            cFeatDiff, "Save Your Tears (with Ariana Grande) rejects solo",
            "Save Your Tears (with Ariana Grande)", "The Weeknd", 191_000,
            "Save Your Tears", "The Weeknd", 215.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatDiff, "Save Your Tears (with Ariana Grande) accepts feat",
            "Save Your Tears (with Ariana Grande)", "The Weeknd", 191_000,
            "Save Your Tears (Remix)", "The Weeknd, Ariana Grande", 191.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatDiff, "Save Your Tears (with Ariana Grande) (Remix) accepts feat remix",
            "Save Your Tears (with Ariana Grande) (Remix)", "The Weeknd", 191_000,
            "Save Your Tears (Remix)", "The Weeknd, Ariana Grande", 191.0, expectMatch = true,
        )
        results += checkMatch(
            cFeatDiff, "Die For You (with Ariana Grande) rejects solo",
            "Die For You (with Ariana Grande)", "The Weeknd", 232_000,
            "Die For You", "The Weeknd", 260.0, expectMatch = false,
        )

        // 2. Featured vs. Solo (same / near-identical duration)
        val cFeatSame = "2. Featured vs Solo (same duration)"
        results += checkMatch(
            cFeatSame, "Levitating (feat. DaBaby) rejects solo (203s)",
            "Levitating (feat. DaBaby)", "Dua Lipa", 203_000,
            "Levitating", "Dua Lipa", 203.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatSame, "Levitating solo rejects feat DaBaby (203s)",
            "Levitating", "Dua Lipa", 203_000,
            "Levitating (feat. DaBaby)", "Dua Lipa", 203.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatSame, "Dracula (feat. JENNIE) rejects solo (205s)",
            "Dracula (feat. JENNIE)", "Tame Impala", 205_000,
            "Dracula", "Tame Impala", 205.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatSame, "Say So (feat. Nicki Minaj) rejects solo (237s)",
            "Say So (feat. Nicki Minaj)", "Doja Cat", 237_000,
            "Say So", "Doja Cat", 237.0, expectMatch = false,
        )
        results += checkMatch(
            cFeatSame, "Bad Blood feat (TV) rejects solo even at durationMs=0",
            "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 0,
            "Bad Blood (Taylor's Version)", "Taylor Swift", 211.0, expectMatch = false,
        )

        // 3. Cross-catalogue filing & unbracketed/localized credits
        val cCross = "3. Cross-filing & localized credits"
        results += checkMatch(
            cCross, "Dracula (feat. JENNIE) matches artist-credit hit",
            "Dracula (feat. JENNIE)", "Tame Impala", 205_000,
            "Dracula", "Tame Impala, JENNIE", 205.0, expectMatch = true,
        )
        results += checkMatch(
            cCross, "Unbracketed feat preserves (Taylor's Version)",
            "Bad Blood feat. Kendrick Lamar (Taylor's Version)", "Taylor Swift", 200_000,
            "Bad Blood (Taylor's Version)", "Taylor Swift, Kendrick Lamar", 200.0, expectMatch = true,
        )
        results += checkMatch(
            cCross, "Unbracketed feat rejects plain Bad Blood",
            "Bad Blood feat. Kendrick Lamar (Taylor's Version)", "Taylor Swift", 200_000,
            "Bad Blood", "Taylor Swift, Kendrick Lamar", 200.0, expectMatch = false,
        )
        results += checkMatch(
            cCross, "Portuguese (part. Clara Lima) rejects solo",
            "O Mundo É Mal (part. Clara Lima)", "Djonga", 210_000,
            "O Mundo É Mal", "Djonga", 210.0, expectMatch = false,
        )
        results += checkMatch(
            cCross, "Numeric (Part. 2) is not mistaken for a feat artist",
            "Empire State of Mind (Part. 2)", "Alicia Keys", 216_000,
            "Empire State of Mind (Part 2)", "Alicia Keys", 216.0, expectMatch = true,
        )
        results += checkMatch(
            cCross, "Snow On The Beach (feat. More Lana Del Rey) rejects regular feat",
            "Snow On The Beach (feat. More Lana Del Rey)", "Taylor Swift", 256_000,
            "Snow On The Beach (feat. Lana Del Rey)", "Taylor Swift", 256.0, expectMatch = false,
        )
        results += checkMatch(
            cCross, "Snow On The Beach (feat. More Lana Del Rey) accepts exact",
            "Snow On The Beach (feat. More Lana Del Rey)", "Taylor Swift", 256_000,
            "Snow On The Beach (feat. More Lana Del Rey)", "Taylor Swift", 256.0, expectMatch = true,
        )

        // 4. Edition & version isolation
        val cEdition = "4. Edition & version isolation"
        results += checkMatch(cEdition, "TV != Radio Version", "Bad Blood (Taylor's Version)", "Taylor Swift", 211_000, "Bad Blood (Radio Version)", "Taylor Swift", 211.0, false)
        results += checkMatch(cEdition, "TV != Clean Version", "Bad Blood (Taylor's Version)", "Taylor Swift", 211_000, "Bad Blood (Clean Version)", "Taylor Swift", 211.0, false)
        results += checkMatch(cEdition, "TV != 10 Minute Version", "All Too Well (10 Minute Version)", "Taylor Swift", 613_000, "All Too Well (Taylor's Version)", "Taylor Swift", 613.0, false)
        results += checkMatch(cEdition, "Acoustic != Studio", "Everlong (Acoustic)", "Foo Fighters", 250_000, "Everlong", "Foo Fighters", 250.0, false)
        results += checkMatch(cEdition, "Live != Studio", "Bohemian Rhapsody (Live)", "Queen", 352_000, "Bohemian Rhapsody", "Queen", 352.0, false)
        results += checkMatch(cEdition, "Remix != Studio", "Flowers (Remix)", "Miley Cyrus", 200_000, "Flowers", "Miley Cyrus", 200.0, false)
        results += checkMatch(cEdition, "Sped Up != Studio", "Nights (Sped Up)", "Frank Ocean", 240_000, "Nights", "Frank Ocean", 240.0, false)
        results += checkMatch(cEdition, "Slowed + Reverb != Studio", "After Dark (Slowed + Reverb)", "Mr.Kitty", 300_000, "After Dark", "Mr.Kitty", 300.0, false)
        results += checkMatch(cEdition, "Instrumental != Vocal", "Blinding Lights (Instrumental)", "The Weeknd", 200_000, "Blinding Lights", "The Weeknd", 200.0, false)
        results += checkMatch(cEdition, "Mixed != Studio", "Mockingbird (Mixed)", "Eminem", 251_000, "Mockingbird", "Eminem", 251.0, false)
        results += checkMatch(cEdition, "From The Vault != Studio", "Cruel Summer (From The Vault)", "Taylor Swift", 178_000, "Cruel Summer", "Taylor Swift", 178.0, false)
        results += checkMatch(cEdition, "Explicit != Clean", "WAP (Explicit)", "Cardi B", 187_000, "WAP (Clean)", "Cardi B", 187.0, false)

        // 5. International / multi-script / multi-composer
        val cIntl = "5. International & multi-script"
        results += checkMatch(cIntl, "Japanese Ver != Korean Ver", "Ditto (Japanese Ver.)", "NewJeans", 185_000, "Ditto (Korean Ver.)", "NewJeans", 185.0, false)
        results += checkMatch(cIntl, "Japanese Ver != English Ver", "Ditto (Japanese Ver.)", "NewJeans", 185_000, "Ditto (English Ver.)", "NewJeans", 185.0, false)
        results += checkMatch(cIntl, "CJK title exact match (YOASOBI アイドル)", "アイドル", "YOASOBI", 213_000, "アイドル", "YOASOBI", 213.0, true)
        results += checkMatch(cIntl, "CJK katakana exact match (コイコガレ)", "コイコガレ", "milet, MAN WITH A MISSION", 214_000, "コイコガレ", "milet", 214.0, true)
        results += checkMatch(cIntl, "Accented artist ROSÉ matches ROSE", "APT.", "ROSÉ, Bruno Mars", 170_000, "APT.", "ROSE & Bruno Mars", 170.0, true)
        results += checkMatch(cIntl, "Accented artist Beyoncé matches Beyonce", "Halo", "Beyoncé", 261_000, "Halo", "Beyonce", 261.0, true)
        results += checkMatch(cIntl, "Accented artist GIVĒON matches Giveon", "Heartbreak Anniversary", "GIVĒON", 198_000, "Heartbreak Anniversary", "Giveon", 198.0, true)
        results += checkMatch(cIntl, "Multi-composer Tum Hi Ho matches singer-only", "Tum Hi Ho", "Mithoon, Arijit Singh", 262_000, "Tum Hi Ho (From \"Aashiqui 2\")", "Arijit Singh", 261.974, true)
        results += checkMatch(cIntl, "Artist substring trap Queen != Queensrÿche", "Bohemian Rhapsody", "Queen", 355_000, "Bohemian Rhapsody", "Queensrÿche", 355.0, false)
        results += checkMatch(cIntl, "Artist word trap Imazee != Imazee Fan", "Tum Hi Ho", "Imazee Fan", 163_000, "Tum Hi Ho", "Imazee", 163.0, false)
        results += checkMatch(cIntl, "Cover band sharing only featured guest is rejected", "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift", 200_000, "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Cover Band", 200.0, false)

        // 6. Upload packaging & remaster noise
        val cNoise = "6. Upload noise & remasters"
        val q1 = LyricsQuery.from("Levitating (feat. DaBaby) [Official Music Video]", "Dua Lipa - Topic", durationMs = 203_000)
        results += CaseResult(cNoise, false, false, "Strips Official Music Video, keeps feat", q1.uploadCleanedTitle == "Levitating (feat. DaBaby)" && q1.searchArtist == "Dua Lipa")
        val q2 = LyricsQuery.from("Blinding Lights | Official Video", "The Weeknd - Topic", durationMs = 200_000)
        results += CaseResult(cNoise, false, false, "Strips pipe Official Video", q2.uploadCleanedTitle == "Blinding Lights" && q2.searchArtist == "The Weeknd")
        results += checkMatch(cNoise, "Remastered 2011 matches plain title", "Bohemian Rhapsody", "Queen", 355_000, "Bohemian Rhapsody (Remastered 2011)", "Queen", 356.5, true)
        results += checkMatch(cNoise, "Soundtrack From Aashiqui 2 ignored as packaging", "Tum Hi Ho", "Arijit Singh", 262_000, "Tum Hi Ho (From \"Aashiqui 2\")", "Arijit Singh", 262.0, true)

        // 7. Post-parse duration & TTML body dur verification
        val cDur = "7. TTML body dur & lyric span"
        val soloTtml = TtmlLyrics.parseDocument(
            """<tt xmlns="http://www.w3.org/ns/ttml"><body dur="3:31.000"><div><p begin="0:01.000" end="0:03.000">Solo line</p></div></body></tt>""",
        )
        results += CaseResult(
            cDur, false, true, "Rejects 211s solo TTML for 200s feat",
            !LyricsMatch.matchesBodyDuration(soloTtml.bodyDurationMs, 200_000L),
        )
        results += CaseResult(
            cDur, false, false, "Accepts 211s TTML for 211s solo",
            LyricsMatch.matchesBodyDuration(soloTtml.bodyDurationMs, 211_000L),
        )
        val overflowLrc = listOf(LyricLine(10_000L, "Start"), LyricLine(210_000L, "Past end"))
        results += CaseResult(
            cDur, false, true, "Rejects lyric span past duration + 5s",
            !LyricsMatch.matchesLyricSpan(overflowLrc, 200_000L),
        )
        val okLrc = listOf(LyricLine(10_000L, "Start"), LyricLine(196_000L, "End"))
        results += CaseResult(
            cDur, false, false, "Accepts lyric span inside duration",
            LyricsMatch.matchesLyricSpan(okLrc, 200_000L),
        )

        // 8. Music Videos (subtitles/captions ONLY — never studio lyrics)
        val cVideo = "8. Music Videos (captions only)"
        val mvFixtures = listOf(
            Triple("mv-bad-blood-test", "Bad Blood (feat. Kendrick Lamar) (Taylor's Version)", "Taylor Swift"),
            Triple("mv-november-rain", "November Rain (Official Music Video)", "Guns N' Roses"),
            Triple("mv-thriller-film", "Thriller (Official Video)", "Michael Jackson"),
            Triple("mv-runaway-short", "Runaway (Full-length Film)", "Kanye West"),
        )
        for ((id, mvTitle, mvArtist) in mvFixtures) {
            val started = mutableListOf<LyricsSource>()
            LyricsRepository.lyrics(
                videoId = id,
                title = mvTitle,
                artist = mvArtist,
                durationMs = 260_000L,
                sources = LyricsSource.offered.toSet(),
                order = LyricsSource.offered,
                isVideo = true,
                onSourceStarted = { started += it },
            )
            results += CaseResult(
                cVideo, true, false, "Video '$mvTitle' starts only YOUTUBE_TRANSCRIPT",
                started == listOf(LyricsSource.YOUTUBE_TRANSCRIPT),
                detail = "started=$started",
            )
        }

        // Caption track selection & parsing (manual preferred over ASR, ASR fallback, instrumental filtered)
        val manualAndAsr = listOf(
            CaptionTrack("https://example.com/a?lang=en", "en", isAutoGenerated = true),
            CaptionTrack("https://example.com/m?lang=en", "en", isAutoGenerated = false),
        )
        results += CaseResult(
            cVideo, true, false, "Prefers manual captions over auto-generated ASR",
            selectCaptionTrack(manualAndAsr, "en")?.isAutoGenerated == false,
        )
        val asrOnly = listOf(CaptionTrack("https://example.com/a?lang=en", "en", isAutoGenerated = true))
        results += CaseResult(
            cVideo, true, false, "Falls back to auto-generated ASR when no manual captions",
            selectCaptionTrack(asrOnly, "en")?.isAutoGenerated == true,
        )
        val json3Parsed = parseJson3Captions(
            """{"events":[{"tStartMs":1000,"dDurationMs":2000,"segs":[{"utf8":"♪"}]},{"tStartMs":4500,"dDurationMs":3000,"segs":[{"utf8":"Scene dialogue line"}]}]}""",
        )
        results += CaseResult(
            cVideo, true, false, "JSON3 captions strip music notes and keep dialogue/lyrics",
            json3Parsed?.size == 1 && json3Parsed[0].text == "Scene dialogue line" && json3Parsed[0].timeMs == 4500L,
        )
        val xmlParsed = parseXmlCaptions(
            """<transcript><text start="2.5" dur="1.5">First &amp; second</text><text start="5.0" dur="1.0">♪</text></transcript>""",
        )
        results += CaseResult(
            cVideo, true, false, "XML captions decode entities and drop instrumental mark",
            xmlParsed?.size == 1 && xmlParsed[0].text == "First & second",
        )
        val transcriptJson = Json.parseToJsonElement(
            """{"actions":[{"transcriptCueRenderer":{"startOffsetMs":"7000","durationMs":"2000","cue":{"runs":[{"text":"Transcript cue"}]}}}]}""",
        ).jsonObject
        val trParsed = parseTranscriptCues(transcriptJson)
        results += CaseResult(
            cVideo, true, false, "Transcript cues parse start/end times",
            trParsed?.size == 1 && trParsed[0].timeMs == 7000L && trParsed[0].sungUntilMs == 9000L,
        )

        // Zero-duration non-video lookup must NOT poison LyricsRepository.recent()
        val zeroId = "zero-dur-cache-check"
        LyricsRepository.lyrics(
            videoId = zeroId,
            title = "Bad Blood (Taylor's Version)",
            artist = "Taylor Swift",
            durationMs = 0L,
            sources = setOf(LyricsSource.LRCLIB, LyricsSource.GENIUS),
            order = listOf(LyricsSource.LRCLIB, LyricsSource.GENIUS),
        )
        results += CaseResult(
            cDur, false, true, "Zero-duration lookup is not cached in LyricsRepository.recent()",
            LyricsRepository.recent(zeroId) == null,
        )

        // Print scorecard
        val sb = StringBuilder()
        sb.appendLine("\n=== BitChord Lyrics Accuracy Benchmark (Kotlin :shared) ===")
        results.groupBy { it.category }.toSortedMap().forEach { (cat, list) ->
            val ok = list.count { it.passed }
            val pct = (ok * 100.0) / list.size
            sb.appendLine(String.format(Locale.ROOT, "  %-38s %2d/%2d (%5.1f%%)", cat, ok, list.size, pct))
            list.filterNot { it.passed }.forEach { f ->
                sb.appendLine("    FAIL: ${f.name} [${f.detail}]")
            }
        }
        val audio = results.filterNot { it.isVideo }
        val video = results.filter { it.isVideo }
        val negatives = results.filter { it.isNegative }
        val falsePositives = negatives.count { !it.passed }
        val totalPassed = results.count { it.passed }
        sb.appendLine("-----------------------------------------------------------")
        sb.appendLine(String.format(Locale.ROOT, "  Music (Audio) accuracy: %d/%d (%.1f%%)", audio.count { it.passed }, audio.size, audio.count { it.passed } * 100.0 / audio.size))
        sb.appendLine(String.format(Locale.ROOT, "  Music Video accuracy:   %d/%d (%.1f%%)", video.count { it.passed }, video.size, video.count { it.passed } * 100.0 / video.size))
        sb.appendLine(String.format(Locale.ROOT, "  Overall accuracy:       %d/%d (%.1f%%)", totalPassed, results.size, totalPassed * 100.0 / results.size))
        sb.appendLine(String.format(Locale.ROOT, "  Wrong-lyrics FP rate:   %d/%d (%.1f%%)", falsePositives, negatives.size, falsePositives * 100.0 / negatives.size))
        sb.appendLine("===========================================================")
        println(sb.toString())

        assertEquals(0, falsePositives, "Expected 0 wrong-lyrics false positives\n$sb")
        assertEquals(results.size, totalPassed, "Benchmark had failing cases\n$sb")
    }
}
