package com.music.bitchord.playback

import android.content.SharedPreferences
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VersionChoiceStoreTest {

    private lateinit var prefs: FakeSharedPreferences

    private val video = Song(
        videoId = "video1",
        title = "Song (Official Music Video)",
        artist = "Artist",
        thumbnailUrl = "art-video",
        durationText = "3:45",
        isVideo = true,
    )
    private val audio = Song(
        videoId = "audio1",
        title = "Song",
        artist = "Artist",
        thumbnailUrl = "art-audio",
        durationText = "3:40",
        isVideoOrigin = true,
    )

    @Before
    fun setUp() {
        prefs = FakeSharedPreferences()
        VersionChoiceStore.initForTesting(prefs)
    }

    @Test
    fun `recorded pair resolves the counterpart from either side`() {
        VersionChoiceStore.record(audio, video)

        assertEquals("video1", VersionChoiceStore.counterpartOf("audio1")?.videoId)
        assertEquals(true, VersionChoiceStore.counterpartOf("audio1")?.isVideo)
        assertEquals("audio1", VersionChoiceStore.counterpartOf("video1")?.videoId)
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

        assertNull(VersionChoiceStore.counterpartOf("video1"))
        assertNull(VersionChoiceStore.chosenFor("nope"))
        assertTrue(prefs.getString("entries", null) == null)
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
