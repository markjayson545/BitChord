package com.music.bitchord.data.sources

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.MusicVideoType
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VersionMatcherTest {

    @BeforeTest
    fun resetCaches() {
        YtMusicRepository.clearVersionCachesForTesting()
    }

    private fun song(
        id: String,
        title: String,
        artist: String,
        duration: String = "3:30",
        artistId: String? = null,
        albumName: String? = null,
        isVideo: Boolean = false,
        type: MusicVideoType? = null,
        artists: List<ArtistRef> = emptyList(),
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        artistId = artistId,
        artists = artists,
        albumName = albumName,
        isVideo = isVideo,
        musicVideoType = type,
    )

    @Test
    fun tier1OfficialMvWithLongIntroBeatsThirdPartyExactDurationLyricVideo() {
        val audio = song(
            id = "atv1",
            title = "Blinding Lights",
            artist = "The Weeknd",
            duration = "3:20",
            artistId = "UC_weeknd",
            type = MusicVideoType.ATV,
        )
        val thirdPartyExact = song(
            id = "ugc_7clouds",
            title = "The Weeknd - Blinding Lights (Lyrics)",
            artist = "7clouds",
            duration = "3:20",
            isVideo = true,
            type = MusicVideoType.UGC,
        )
        val officialMv = song(
            id = "omv_weeknd",
            title = "Blinding Lights (Official Video)",
            artist = "The Weeknd",
            duration = "5:50", // +150s cinematic intro/outro
            artistId = "UC_weeknd",
            isVideo = true,
            type = MusicVideoType.OMV,
        )

        val match = TrackMatcher.bestVideoForAudio(
            listOf(thirdPartyExact, officialMv),
            TrackMatcher.targetOf(audio),
        )
        assertNotNull(match)
        assertEquals("omv_weeknd", match.song.videoId)
        assertEquals(TrackMatcher.VideoMatchTier.OFFICIAL_MUSIC_VIDEO, match.tier)
        assertTrue(match.isOfficialArtist)
    }

    @Test
    fun tier2OfficialLyricVideoBeatsThirdPartyLyricAndFanMvWhenNoOfficialMv() {
        val audio = song(
            id = "atv2",
            title = "Starlight",
            artist = "Nova",
            duration = "3:00",
            artistId = "UC_nova",
            type = MusicVideoType.ATV,
        )
        val thirdPartyLyric = song(
            id = "ugc_syrebral",
            title = "Nova - Starlight (Lyrics)",
            artist = "SyrebralVibes",
            duration = "3:00",
            isVideo = true,
            type = MusicVideoType.UGC,
        )
        val fanMv = song(
            id = "ugc_fan",
            title = "Nova - Starlight (Music Video)",
            artist = "Nova Fan Club",
            duration = "3:02",
            isVideo = true,
            type = MusicVideoType.UGC,
        )
        val officialLyric = song(
            id = "lyric_nova",
            title = "Starlight (Official Lyric Video)",
            artist = "Nova",
            duration = "3:01",
            artistId = "UC_nova",
            isVideo = true,
            type = MusicVideoType.UGC,
        )

        val match = TrackMatcher.bestVideoForAudio(
            listOf(thirdPartyLyric, fanMv, officialLyric),
            TrackMatcher.targetOf(audio),
        )
        assertNotNull(match)
        assertEquals("lyric_nova", match.song.videoId)
        assertEquals(TrackMatcher.VideoMatchTier.OFFICIAL_LYRIC_VIDEO, match.tier)
    }

    @Test
    fun tier3BestMatchedThirdPartyVideoSelectedWhileFilteringJunkAndWrongArtist() {
        val audio = song(
            id = "atv3",
            title = "Midnight",
            artist = "Aria",
            duration = "3:10",
            artistId = "UC_aria",
            type = MusicVideoType.ATV,
        )
        val junkCandidates = listOf(
            song("j1", "Aria - Midnight Reaction", "ReactorGuy", "3:12", isVideo = true, type = MusicVideoType.UGC),
            song("j2", "Aria - Midnight (Teaser)", "Aria", "0:40", artistId = "UC_aria", isVideo = true, type = MusicVideoType.OMV),
            song("j3", "Aria - Midnight (Dance Practice)", "Aria", "3:10", artistId = "UC_aria", isVideo = true, type = MusicVideoType.UGC),
            song("j4", "Aria - Midnight Guitar Tutorial", "GuitarPro", "3:10", isVideo = true, type = MusicVideoType.UGC),
            song("j5", "Aria - Midnight AMV", "AnimeEdits", "3:10", isVideo = true, type = MusicVideoType.UGC),
            song("j6", "Aria - Midnight (1 Hour Loop)", "LoopChannel", "1:00:00", isVideo = true, type = MusicVideoType.UGC),
            song("j7", "Midnight (Lyrics)", "CompletelyDifferentArtist", "3:10", isVideo = true, type = MusicVideoType.UGC),
            song("j8", "Midnight (Official Audio)", "Aria", "3:10", artistId = "UC_aria", isVideo = true, type = MusicVideoType.UGC),
            song("j9", "Aria - Midnight (Remix) (Lyrics)", "7clouds", "3:10", isVideo = true, type = MusicVideoType.UGC),
        )
        val matchedThirdParty = song(
            id = "ugc_good",
            title = "Aria - Midnight (Lyrics)",
            artist = "7clouds",
            duration = "3:10",
            isVideo = true,
            type = MusicVideoType.UGC,
        )

        assertNull(TrackMatcher.bestVideoForAudio(junkCandidates, TrackMatcher.targetOf(audio)))

        val match = TrackMatcher.bestVideoForAudio(
            junkCandidates + matchedThirdParty,
            TrackMatcher.targetOf(audio),
        )
        assertNotNull(match)
        assertEquals("ugc_good", match.song.videoId)
        assertEquals(TrackMatcher.VideoMatchTier.BEST_MATCHED_VIDEO, match.tier)
        assertFalse(match.isOfficialArtist)
    }

    @Test
    fun btsArtistIsNotRejectedByBehindTheScenesFilter() {
        val audio = song(
            id = "atv_bts",
            title = "Dynamite",
            artist = "BTS",
            duration = "3:19",
            artistId = "UC_bts",
            type = MusicVideoType.ATV,
        )
        val mv = song(
            id = "omv_bts",
            title = "BTS 'Dynamite' Official MV",
            artist = "BTS",
            duration = "3:44",
            artistId = "UC_bts",
            isVideo = true,
            type = MusicVideoType.OMV,
        )
        val target = TrackMatcher.targetOf(audio)
        assertFalse(TrackMatcher.isJunkVideo(mv, target))
        val match = TrackMatcher.bestVideoForAudio(listOf(mv), target)
        assertNotNull(match)
        assertEquals(TrackMatcher.VideoMatchTier.OFFICIAL_MUSIC_VIDEO, match.tier)
    }

    @Test
    fun bestOfficialAudioForVideo_prefersAtvAndRejectsUnofficialOrBlankArtist() {
        val target = TrackMatcher.Target(
            title = "Ocean Eyes",
            artist = "Billie Eilish",
            durationSec = 200,
            isVideo = true,
            artistId = "UC_billie",
        )
        val karaoke = song("k1", "Ocean Eyes", "Billie Eilish", "3:20", albumName = "Karaoke Tribute Hits", type = MusicVideoType.ATV)
        val blankArtist = song("b1", "Ocean Eyes", "", "3:20", type = MusicVideoType.ATV)
        val omv = song("o1", "Ocean Eyes", "Billie Eilish", "3:20", artistId = "UC_billie", type = MusicVideoType.OMV)
        val ugc = song("u1", "Ocean Eyes", "Billie Eilish", "3:20", artistId = "UC_billie", type = MusicVideoType.UGC)
        val officialAtv = song("a1", "Ocean Eyes", "Billie Eilish", "3:20", artistId = "UC_billie", albumName = "dont smile at me", type = MusicVideoType.ATV)

        assertNull(TrackMatcher.bestOfficialAudioForVideo(listOf(karaoke, blankArtist, omv, ugc), target))
        assertEquals(
            "a1",
            TrackMatcher.bestOfficialAudioForVideo(listOf(karaoke, blankArtist, omv, ugc, officialAtv), target)?.videoId,
        )
    }

    @Test
    fun extractVideoArtistTitleFallback_handlesThirdPartyDashTitle() {
        val ugc = song(
            id = "ugc_7c",
            title = "Bruno Mars - Just The Way You Are (Lyrics)",
            artist = "7clouds",
            duration = "3:40",
            isVideo = true,
            type = MusicVideoType.UGC,
        )
        val fallback = TrackMatcher.extractVideoArtistTitleFallback(ugc)
        assertNotNull(fallback)
        assertEquals("bruno mars", fallback.artist)
        assertEquals("just the way you are", fallback.title)
        assertEquals(220, fallback.durationSec)
    }

    @Test
    fun resolveVideoWith_handlesNotFoundWithoutNpeAndDoesNotCacheSearchFailure() = runBlocking {
        val audio = song(
            id = "atv_miss",
            title = "Obscure Track",
            artist = "Indie Artist",
            duration = "3:00",
            artistId = "UC_indie",
            type = MusicVideoType.ATV,
        )
        // Transient failure must NOT mark missing.
        val failResult = YtMusicRepository.resolveVideoWith(
            song = audio,
            officialLookup = { null },
            searchVideos = { Result.failure(RuntimeException("offline")) },
        )
        assertNull(failResult)
        assertFalse(YtMusicRepository.isVideoVersionMissing("atv_miss"))

        // Confirmed empty search MUST cache NotFound without throwing NPE.
        val emptyResult = YtMusicRepository.resolveVideoWith(
            song = audio,
            officialLookup = { null },
            searchVideos = { Result.success(emptyList()) },
        )
        assertNull(emptyResult)
        assertTrue(YtMusicRepository.isVideoVersionMissing("atv_miss"))
    }

    @Test
    fun resolveVideoWith_shortCircuitsOnStage1Tier1AndFallsBackToStage2ForTier2() = runBlocking {
        val audio = song(
            id = "atv_s1",
            title = "Electric",
            artist = "Volt",
            duration = "3:00",
            artistId = "UC_volt",
            type = MusicVideoType.ATV,
        )
        val mv = song(
            id = "omv_s1",
            title = "Electric (Official Music Video)",
            artist = "Volt",
            duration = "3:30",
            artistId = "UC_volt",
            isVideo = true,
            type = MusicVideoType.OMV,
        )
        var calls = 0
        val stage1Hit = YtMusicRepository.resolveVideoWith(
            song = audio,
            officialLookup = { null },
            searchVideos = {
                calls++
                Result.success(listOf(mv))
            },
        )
        assertEquals("omv_s1", stage1Hit?.videoId)
        assertEquals(1, calls)

        // Stage 2 fallback when Stage 1 has no Tier 1 match.
        val audio2 = audio.copy(videoId = "atv_s2")
        val lyric = song(
            id = "lyric_s2",
            title = "Electric (Official Lyric Video)",
            artist = "Volt",
            duration = "3:01",
            artistId = "UC_volt",
            isVideo = true,
            type = MusicVideoType.UGC,
        )
        val stage2Queries = mutableListOf<String>()
        val stage2Hit = YtMusicRepository.resolveVideoWith(
            song = audio2,
            officialLookup = { null },
            searchVideos = { q ->
                stage2Queries += q
                if (q.contains("lyric")) Result.success(listOf(lyric)) else Result.success(emptyList())
            },
        )
        assertEquals("lyric_s2", stage2Hit?.videoId)
        assertTrue(stage2Queries.size >= 2)
    }

    @Test
    fun rememberVideoVersion_ignoresUgcAndCachesOmv() {
        val ugc = song("ugc_x", "Song (Lyrics)", "7clouds", isVideo = true, type = MusicVideoType.UGC)
        val omv = song("omv_x", "Song (Official Video)", "Artist", isVideo = true, type = MusicVideoType.OMV)

        YtMusicRepository.rememberVideoVersion("atv_x", ugc)
        assertNull(YtMusicRepository.cachedVideoVersion("atv_x"))

        YtMusicRepository.rememberVideoVersion("atv_x", omv)
        assertEquals("omv_x", YtMusicRepository.cachedVideoVersion("atv_x")?.videoId)
    }
}
