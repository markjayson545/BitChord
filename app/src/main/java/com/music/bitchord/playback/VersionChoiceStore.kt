package com.music.bitchord.playback

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Durable record of manual music-video <-> audio toggles, by track pair.
 *
 * A switch used to live only in the UI's remembered counterpart (lost when the
 * player screen left composition) and in process-lifetime caches, so closing
 * Now Playing, revisiting the track, or the OS killing the process (routine on
 * TVs) threw the choice away and the next toggle paid a fresh network resolve
 * — or failed outright. The service records every committed manual swap here;
 * the UI reads the counterpart back for an instant switch-back, and bounded
 * queue materialization reads the last chosen version instead of resurrecting
 * the canonical original on repeat cycles.
 *
 * Bounded to the most recent [MAX_ENTRIES] pairs.
 */
object VersionChoiceStore {

    private const val PREFS_NAME = "bitchord_version_choices"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 100

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }

    /** Access-ordered by insertion refresh: eldest pair first. */
    private val entries = LinkedHashMap<String, Entry>()

    @Serializable
    private data class Entry(
        val first: StoredSong,
        val second: StoredSong,
        val currentId: String,
    )

    @Serializable
    private data class StoredSong(
        val videoId: String,
        val title: String = "",
        val artist: String = "",
        val artwork: String? = null,
        val artistId: String? = null,
        val artists: List<StoredArtist> = emptyList(),
        val albumId: String? = null,
        val albumName: String? = null,
        val duration: String? = null,
        val explicit: Boolean? = null,
        val video: Boolean = false,
        val origin: Boolean = false,
        val setId: String? = null,
        val tier: String? = null,
        val entryId: String? = null,
        val radio: String? = null,
        val local: String? = null,
        val path: String? = null,
        val source: String? = null,
        val sourceType: String? = null,
        val sourceId: String? = null,
    ) {
        fun toSong(): Song = Song(
            videoId = videoId,
            title = title,
            artist = artist,
            thumbnailUrl = artwork,
            durationText = duration,
            artistId = artistId,
            artists = artists.map { ArtistRef(it.name, it.id) },
            albumId = albumId,
            albumName = albumName,
            isExplicit = explicit,
            isVideo = video,
            isVideoOrigin = origin,
            setVideoId = setId,
            queueTier = tier?.let { runCatching { QueueTier.valueOf(it) }.getOrNull() }
                ?: QueueTier.CONTEXT,
            queueEntryId = entryId,
            radioName = radio,
            localUri = local,
            localPath = path,
            playbackSource = source,
            playbackSourceType = sourceType?.let {
                runCatching { PlaybackSourceType.valueOf(it) }.getOrNull()
            },
            playbackSourceId = sourceId,
        )

        companion object {
            fun from(song: Song) = StoredSong(
                videoId = song.videoId,
                title = song.title,
                artist = song.artist,
                artwork = song.thumbnailUrl,
                artistId = song.artistId,
                artists = song.artists.map { StoredArtist(it.name, it.browseId) },
                albumId = song.albumId,
                albumName = song.albumName,
                duration = song.durationText,
                explicit = song.isExplicit,
                video = song.isVideo,
                origin = song.isVideoOrigin,
                setId = song.setVideoId,
                tier = song.queueTier.name,
                entryId = song.queueEntryId,
                radio = song.radioName,
                local = song.localUri,
                path = song.localPath,
                source = song.playbackSource,
                sourceType = song.playbackSourceType?.name,
                sourceId = song.playbackSourceId,
            )
        }
    }

    @Serializable
    private data class StoredArtist(val name: String, val id: String? = null)

    @Synchronized
    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadLocked()
    }

    /** Test-only dependency injection; production uses [init]. */
    @Synchronized
    internal fun initForTesting(testPrefs: SharedPreferences) {
        prefs = testPrefs
        entries.clear()
        loadLocked()
    }

    private fun loadLocked() {
        entries.clear()
        val raw = runCatching { prefs.getString(KEY_ENTRIES, null) }.getOrNull() ?: return
        val stored = runCatching {
            json.decodeFromString<List<Entry>>(raw)
        }.getOrNull() ?: return
        for (entry in stored) {
            val key = pairKey(entry.first.videoId, entry.second.videoId) ?: continue
            entries[key] = entry
        }
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    private fun pairKey(a: String, b: String): String? {
        if (a.isBlank() || b.isBlank() || a == b) return null
        return if (a < b) "$a|$b" else "$b|$a"
    }

    /** Records [to] as the chosen version of the pair [from] <-> [to]. */
    @Synchronized
    fun record(from: Song, to: Song) {
        val key = pairKey(from.videoId, to.videoId) ?: return
        if (!::prefs.isInitialized) return
        entries.remove(key)
        entries[key] = Entry(StoredSong.from(from), StoredSong.from(to), to.videoId)
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        persistLocked()
    }

    /**
     * The last chosen version of the pair containing [videoId], when one was
     * recorded. May be [videoId]'s own song (the listener toggled back).
     */
    @Synchronized
    fun chosenFor(videoId: String): Song? {
        if (!::prefs.isInitialized) return null
        val entry = entries.values.lastOrNull {
            it.first.videoId == videoId || it.second.videoId == videoId
        } ?: return null
        val chosen = if (entry.currentId == entry.first.videoId) entry.first else entry.second
        return chosen.toSong()
    }

    /** The other side of [videoId]'s recorded pair — the instant switch-back target. */
    @Synchronized
    fun counterpartOf(videoId: String): Song? {
        if (!::prefs.isInitialized) return null
        val entry = entries.values.lastOrNull {
            it.first.videoId == videoId || it.second.videoId == videoId
        } ?: return null
        val other = if (videoId == entry.first.videoId) entry.second else entry.first
        return other.toSong()
    }

    private fun persistLocked() {
        val encoded = runCatching {
            json.encodeToString(entries.values.toList())
        }.getOrNull() ?: return
        prefs.edit().putString(KEY_ENTRIES, encoded).apply()
    }
}
