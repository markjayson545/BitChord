package com.music.bitchord.ui.tv.guest

import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.tv.screens.filterTvSearchResults
import com.music.bitchord.ui.tv.screens.toSong
import com.music.bitchord.ui.tv.screens.tvSearchFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvGuestBridgeTest {

    @Test
    fun derivesGuestWebUrlFromKaraokeServerUrl() {
        assertEquals(
            "http://192.168.1.50:8766",
            TvGuestBridge.deriveGuestUrlFromKaraoke("http://192.168.1.50:8765"),
        )
        assertEquals(
            "http://10.0.2.2:8766",
            TvGuestBridge.deriveGuestUrlFromKaraoke("10.0.2.2:8765"),
        )
        assertEquals("", TvGuestBridge.deriveGuestUrlFromKaraoke(""))
    }

    @Test
    fun normalizesAndConvertsToTvWebSocketUrl() {
        assertEquals(
            "ws://192.168.1.25:8766/ws/tv",
            TvGuestBridge.toTvWebSocketUrl("192.168.1.25"),
        )
        assertEquals(
            "wss://karaoke.example.com/ws/tv",
            TvGuestBridge.toTvWebSocketUrl("https://karaoke.example.com/"),
        )
    }

    @Test
    fun parsesOnlyAllowedGuestCommandsAndDropsTransportControls() {
        val addJson = """
            {"type":"queue_add","requestId":"r1","guestName":"Alex","track":{"videoId":"dQw4w9WgXcQ","title":"Song","artist":"Artist"}}
        """.trimIndent()
        val parsedAdd = TvGuestBridge.parseServerMessage(addJson)
        assertTrue(parsedAdd is TvGuestBridge.GuestCommand.QueueAdd)
        parsedAdd as TvGuestBridge.GuestCommand.QueueAdd
        assertEquals("Alex", parsedAdd.guestName)
        assertEquals("dQw4w9WgXcQ", parsedAdd.track.videoId)

        val nextJson = """
            {"type":"queue_next","requestId":"r2","guestName":"Sam","track":{"videoId":"aaaaaaaaaaa","title":"Next","artist":"Band"}}
        """.trimIndent()
        assertTrue(TvGuestBridge.parseServerMessage(nextJson) is TvGuestBridge.GuestCommand.QueueNext)

        for (blocked in listOf("pause", "play", "skip", "seek", "volume", "remove", "clear", "control", "owner_previous", "previous")) {
            assertNull(TvGuestBridge.parseServerMessage("""{"type":"$blocked"}"""))
        }

        assertTrue(
            TvGuestBridge.parseServerMessage("""{"type":"owner_play_pause","requestId":"o1"}""")
                is TvGuestBridge.GuestCommand.OwnerPlayPause,
        )
        assertTrue(
            TvGuestBridge.parseServerMessage("""{"type":"owner_restart","requestId":"o2"}""")
                is TvGuestBridge.GuestCommand.OwnerRestart,
        )
        assertTrue(
            TvGuestBridge.parseServerMessage("""{"type":"owner_skip","requestId":"o3"}""")
                is TvGuestBridge.GuestCommand.OwnerSkip,
        )
        val karaokeToggle = TvGuestBridge.parseServerMessage(
            """{"type":"owner_karaoke_toggle","requestId":"o4","enabled":true}""",
        ) as TvGuestBridge.GuestCommand.OwnerKaraokeToggle
        assertEquals(true, karaokeToggle.enabled)

        val vocalLevel = TvGuestBridge.parseServerMessage(
            """{"type":"owner_vocal_level","requestId":"o5","level":0.4}""",
        ) as TvGuestBridge.GuestCommand.OwnerVocalLevel
        assertEquals(0.4f, vocalLevel.level, 0.001f)

        val removeOwn = TvGuestBridge.parseServerMessage(
            """{"type":"owner_remove_queue","requestId":"o6","videoId":"aaaaaaaaaaa","index":2}""",
        ) as TvGuestBridge.GuestCommand.OwnerRemoveQueue
        assertEquals("aaaaaaaaaaa", removeOwn.videoId)
        assertEquals(2, removeOwn.index)
    }

    @Test
    fun filtersEmulatorAndGenericDeviceNames() {
        assertEquals("Living Room TV", TvGuestBridge.friendlyDeviceName("Living Room TV", "sdk_google_atv64_x86_64"))
        assertEquals("BitChord TV", TvGuestBridge.friendlyDeviceName("Listener", "sdk_google_atv64_x86_64"))
        assertEquals("BitChord TV", TvGuestBridge.friendlyDeviceName("", "generic_x86"))
        assertEquals("Chromecast", TvGuestBridge.friendlyDeviceName("Listener", "Chromecast"))
    }

    @Test
    fun parsesGuestWebHealthPayloadAndRejectsStemServerHealth() {
        val valid = """
            {"status":"ok","tvConnected":true,"deviceName":"BitChord TV","guestCount":2,"lanUrl":"http://192.168.1.10:8766"}
        """.trimIndent()
        val parsed = GuestWebDiscovery.parseHealthJson(
            body = valid,
            baseUrl = "http://192.168.1.10:8766",
            host = "192.168.1.10",
            port = 8766,
            latencyMs = 12L,
            source = "LAN",
        )
        assertEquals("http://192.168.1.10:8766", parsed?.url)
        assertEquals(2, parsed?.guestCount)
        assertEquals(true, parsed?.tvConnected)

        val stemHealth = """{"status":"ok","backend":"scnet_q8","cached_tracks":151}"""
        assertNull(
            GuestWebDiscovery.parseHealthJson(
                body = stemHealth,
                baseUrl = "http://192.168.1.10:8765",
                host = "192.168.1.10",
                port = 8765,
                latencyMs = 10L,
                source = "LAN",
            ),
        )
        assertNull(
            GuestWebDiscovery.parseHealthJson(
                body = """{"status":"error","lanUrl":"http://192.168.1.10:8766"}""",
                baseUrl = "http://192.168.1.10:8766",
                host = "192.168.1.10",
                port = 8766,
                latencyMs = 10L,
                source = "LAN",
            ),
        )
    }

    @Test
    fun resolvesQrUrlPreferringRealLanOverDockerOrLocalhost() {
        assertEquals(
            "http://192.168.1.50:8766",
            TvGuestBridge.resolveQrUrl("http://192.168.1.50:8766", "http://localhost:8766"),
        )
        assertEquals(
            "http://192.168.1.50:8766",
            TvGuestBridge.resolveQrUrl("http://192.168.1.50:8766", "http://172.23.0.2:8766"),
        )
        assertEquals(
            "https://karaoke.home.example",
            TvGuestBridge.resolveQrUrl("http://192.168.1.50:8766", "https://karaoke.home.example"),
        )
        assertEquals(
            "http://192.168.1.50:8766",
            TvGuestBridge.resolveQrUrl("http://10.0.2.2:8766", "http://192.168.1.50:8766"),
        )
    }

    @Test
    fun shelfItemToSongPreservesIsVideoFlag() {
        val videoItem = ShelfItem(
            title = "Official MV",
            subtitle = "Artist",
            thumbnailUrl = "https://example.com/thumb.jpg",
            videoId = "vid12345678",
            browseId = null,
            isVideo = true,
        )
        val audioItem = videoItem.copy(videoId = "aud12345678", isVideo = false)
        assertTrue(videoItem.toSong()!!.isVideo)
        assertFalse(audioItem.toSong()!!.isVideo)
    }

    @Test
    fun tvSearchFiltersAndResultsRespectPreferMusicOnly() {
        assertFalse(tvSearchFilters(preferMusicOnly = true).contains(SearchFilter.VIDEOS))
        assertTrue(tvSearchFilters(preferMusicOnly = false).contains(SearchFilter.VIDEOS))

        val audio = Song(videoId = "aud1", title = "Song", artist = "Artist", thumbnailUrl = null, isVideo = false)
        val video = Song(videoId = "vid1", title = "Video", artist = "Artist", thumbnailUrl = null, isVideo = true)
        val browse = BrowseItem(browseId = "MPRE1", title = "Album", subtitle = "Artist", thumbnailUrl = null, type = BrowseType.ALBUM)
        val raw = listOf(
            SearchResult.TopTrack(video),
            SearchResult.Track(audio),
            SearchResult.Track(video),
            SearchResult.Browse(browse),
        )

        val filtered = filterTvSearchResults(raw, preferMusicOnly = true)
        assertEquals(2, filtered.size)
        assertTrue(filtered.any { it is SearchResult.Track && it.song.videoId == "aud1" })
        assertTrue(filtered.any { it is SearchResult.Browse })

        val unfiltered = filterTvSearchResults(raw, preferMusicOnly = false)
        assertEquals(4, unfiltered.size)
    }
}
