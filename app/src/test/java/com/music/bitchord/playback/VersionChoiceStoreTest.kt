package com.music.bitchord.playback

import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.MusicVideoType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.playback.smart.VersionAudioAligner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(UnstableApi::class)
class VersionChoiceStoreTest {

    private lateinit var prefs: FakeSharedPreferences

    private val video = Song(
        videoId = "video1",
        title = "Song (Official Music Video)",
        artist = "Artist",
        thumbnailUrl = "art-video",
        durationText = "3:45",
        isVideo = true,
        musicVideoType = MusicVideoType.OMV,
    )
    private val audio = Song(
        videoId = "audio1",
        title = "Song",
        artist = "Artist",
        thumbnailUrl = "art-audio",
        durationText = "3:40",
        musicVideoType = MusicVideoType.ATV,
        isVideoOrigin = true,
    )

    @Before
    fun setUp() {
        YtMusicRepository.clearVersionCachesForTesting()
        VersionAudioAligner.clearOffsetCacheForTesting()
        prefs = FakeSharedPreferences()
        VersionChoiceStore.initForTesting(prefs)
    }

    @Test
    fun `recorded pair resolves the counterpart from either side`() {
        VersionChoiceStore.record(audio, video)

        assertEquals("video1", VersionChoiceStore.counterpartOf("audio1")?.videoId)
        assertEquals(true, VersionChoiceStore.counterpartOf("audio1")?.isVideo)
        assertEquals(MusicVideoType.OMV, VersionChoiceStore.counterpartOf("audio1")?.musicVideoType)
        assertEquals("audio1", VersionChoiceStore.counterpartOf("video1")?.videoId)
        assertEquals(MusicVideoType.ATV, VersionChoiceStore.counterpartOf("video1")?.musicVideoType)
        assertEquals("Song", VersionChoiceStore.counterpartOf("video1")?.title)
    }

    @Test
    fun `chosenFor follows the latest toggle direction`() {
        VersionChoiceStore.record(video, audio)
        assertEquals("audio1", VersionChoiceStore.chosenFor("video1")?.videoId)

        VersionChoiceStore.record(audio, video)
        assertEquals("video1", VersionChoiceStore.chosenFor("audio1")?.videoId)
        // The pair is one entry, not two: toggling back does not duplicate it.
        assertEquals("audio1", VersionChoiceStore.counterpartOf("video1")?.videoId)
    }

    @Test
    fun `choice survives a restart against the same prefs`() {
        VersionChoiceStore.record(video, audio)

        VersionChoiceStore.initForTesting(prefs)

        assertEquals("audio1", VersionChoiceStore.chosenFor("video1")?.videoId)
        assertEquals(true, VersionChoiceStore.chosenFor("video1")?.isVideoOrigin)
        assertEquals("video1", VersionChoiceStore.counterpartOf("audio1")?.videoId)
    }

    @Test
    fun `unknown and degenerate pairs resolve to nothing`() {
        VersionChoiceStore.record(video, video)
        VersionChoiceStore.record(video, video.copy(videoId = ""))
        VersionChoiceStore.record(audio, audio.copy(videoId = "audio2"))
        VersionChoiceStore.record(video, video.copy(videoId = "video2"))

        assertNull(VersionChoiceStore.counterpartOf("video1"))
        assertNull(VersionChoiceStore.chosenFor("nope"))
        assertTrue(prefs.getString("entries", null) == null)
    }

    @Test
    fun `schema v1 entries are cleared once on migration to v3`() {
        val legacyPrefs = FakeSharedPreferences()
        legacyPrefs.edit()
            .putString(
                "entries",
                """[{"first":{"videoId":"a1","video":false},"second":{"videoId":"v_old","video":true},"currentId":"v_old"}]""",
            )
            .apply()

        VersionChoiceStore.initForTesting(legacyPrefs)

        assertNull(VersionChoiceStore.counterpartOf("a1"))
        assertNull(legacyPrefs.getString("entries", null))
        assertEquals(3, legacyPrefs.getInt("schema_version", 0))
    }

    @Test
    fun `schema v2 entries are preserved in-place on migration to v3`() {
        val v2Prefs = FakeSharedPreferences()
        v2Prefs.edit()
            .putInt("schema_version", 2)
            .putString(
                "entries",
                """[{"first":{"videoId":"a2","video":false,"title":"Song"},"second":{"videoId":"v2","video":true,"title":"Song MV"},"currentId":"v2"}]""",
            )
            .apply()

        VersionChoiceStore.initForTesting(v2Prefs)

        assertEquals("v2", VersionChoiceStore.counterpartOf("a2")?.videoId)
        assertEquals("a2", VersionChoiceStore.counterpartOf("v2")?.videoId)
        assertEquals("v2", VersionChoiceStore.chosenFor("a2")?.videoId)
        assertEquals(3, v2Prefs.getInt("schema_version", 0))
    }

    @Test
    fun `official timeMap segments persist across restart and rehydrate both directions`() {
        val map = VersionTimeMap(
            listOf(
                VersionTimeMap.Segment(fromStartMs = 0L, toStartMs = 15_000L, durationMs = 180_000L),
            ),
        )
        YtMusicRepository.rememberVersionTimeMap("audio1", "video1", map)
        VersionChoiceStore.record(audio, video)

        // Simulate cold process restart by clearing in-memory caches.
        YtMusicRepository.clearVersionCachesForTesting()
        VersionAudioAligner.clearOffsetCacheForTesting()
        assertNull(YtMusicRepository.versionTimeMap("audio1", "video1"))

        VersionChoiceStore.initForTesting(prefs)

        assertEquals(45_000L, VersionChoiceStore.resolveAlignedPositionMs("audio1", "video1", 30_000L))
        assertEquals(30_000L, VersionChoiceStore.resolveAlignedPositionMs("video1", "audio1", 45_000L))
    }

    @Test
    fun `measured alignment offset persists across restart and survives toggle back`() {
        VersionChoiceStore.record(audio, video)
        VersionChoiceStore.recordAlignment(fromId = "video1", toId = "audio1", measuredOffsetMs = -12_500L)

        // Toggle back without losing alignment, then simulate cold restart.
        VersionChoiceStore.record(video, audio)
        YtMusicRepository.clearVersionCachesForTesting()
        VersionAudioAligner.clearOffsetCacheForTesting()
        assertNull(VersionAudioAligner.getCachedOffsetMs("audio1", "video1"))

        VersionChoiceStore.initForTesting(prefs)

        assertEquals(12_500L, VersionAudioAligner.getCachedOffsetMs("audio1", "video1"))
        assertEquals(-12_500L, VersionAudioAligner.getCachedOffsetMs("video1", "audio1"))
        assertEquals(42_500L, VersionChoiceStore.resolveAlignedPositionMs("audio1", "video1", 30_000L))
        assertEquals(17_500L, VersionChoiceStore.resolveAlignedPositionMs("video1", "audio1", 30_000L))
    }

    @Test
    fun `resolveAlignedPositionMs prefers official map over offset and clamps inside duration`() {
        VersionAudioAligner.rememberOffsetMs("audio1", "video1", 10_000L)
        assertEquals(40_000L, VersionChoiceStore.resolveAlignedPositionMs("audio1", "video1", 30_000L))

        val map = VersionTimeMap(
            listOf(VersionTimeMap.Segment(fromStartMs = 0L, toStartMs = 20_000L, durationMs = 200_000L)),
        )
        YtMusicRepository.rememberVersionTimeMap("audio1", "video1", map)
        assertEquals(50_000L, VersionChoiceStore.resolveAlignedPositionMs("audio1", "video1", 30_000L))

        // Clamped 500ms before target EOF when target cut is shorter.
        assertEquals(199_500L, VersionChoiceStore.resolveAlignedPositionMs("audio1", "video1", 190_000L, targetDurationMs = 200_000L))
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): Map<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = data[key] as? Set<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Number)?.toInt() ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Number)?.toLong() ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Number)?.toFloat() ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(this)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private class Editor(private val prefs: FakeSharedPreferences) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }
            override fun putStringSet(key: String?, values: Set<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values
                return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { if (key != null) pending[key] = value; return this }
            override fun remove(key: String?): SharedPreferences.Editor { if (key != null) removed += key; return this }
            override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) prefs.data.clear()
                removed.forEach(prefs.data::remove)
                pending.forEach { (key, value) ->
                    if (value == null) prefs.data.remove(key) else prefs.data[key] = value
                }
            }
        }
    }
}
