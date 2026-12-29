package com.music.bitchord.playback

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.MusicVideoType
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.playback.smart.VersionAudioAligner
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
    private const val KEY_SCHEMA_VERSION = "schema_version"
    private const val CURRENT_SCHEMA_VERSION = 3
    private const val MAX_ENTRIES = 100

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }

    /** Access-ordered by insertion refresh: eldest pair first. */
    private val entries = LinkedHashMap<String, Entry>()

    @Serializable
    private data class StoredSegment(
        val fromStartMs: Long,
        val toStartMs: Long,
        val durationMs: Long,
    )

    @Serializable
    private data class Entry(
        val first: StoredSong,
        val second: StoredSong,
        val currentId: String,
        /** Shared-stretch alignment segments oriented `first -> second`. */
        val segments: List<StoredSegment>? = null,
        /** Measured waveform offset (ms) oriented `first -> second` (`target = source + offset`). */
        val measuredOffsetMs: Long? = null,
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
        val videoType: String? = null,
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
            musicVideoType = videoType?.let {
                runCatching { MusicVideoType.valueOf(it) }.getOrNull()
            },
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
                videoType = song.musicVideoType?.name,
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

    @OptIn(UnstableApi::class)
    private fun loadLocked() {
        entries.clear()
        val storedVersion = runCatching { prefs.getInt(KEY_SCHEMA_VERSION, 1) }.getOrDefault(1)
        if (storedVersion < 2) {
            // Reset pre-v2 legacy pairs once so old 3rd-party videos don't
            // override the official-first resolver. Valid v2 entries are
            // preserved in-place when upgrading to v3.
            prefs.edit()
                .remove(KEY_ENTRIES)
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
                .apply()
            return
        }
        val raw = runCatching { prefs.getString(KEY_ENTRIES, null) }.getOrNull()
        if (raw == null) {
            if (storedVersion < CURRENT_SCHEMA_VERSION) {
                prefs.edit().putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).apply()
            }
            return
        }
        val stored = runCatching {
            json.decodeFromString<List<Entry>>(raw)
        }.getOrNull() ?: return
        for (entry in stored) {
            val key = pairKey(entry.first.videoId, entry.second.videoId) ?: continue
            entries[key] = entry
            rehydrateAlignment(entry)
        }
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        if (storedVersion < CURRENT_SCHEMA_VERSION) {
            prefs.edit().putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).apply()
        }
    }

    @OptIn(UnstableApi::class)
    private fun rehydrateAlignment(entry: Entry) {
        val fromId = entry.first.videoId
        val toId = entry.second.videoId
        val segs = entry.segments
            ?.filter { it.durationMs > 0L }
            ?.map { VersionTimeMap.Segment(it.fromStartMs, it.toStartMs, it.durationMs) }
            ?.takeIf { it.isNotEmpty() }
        if (segs != null) {
            YtMusicRepository.rememberVersionTimeMap(fromId, toId, VersionTimeMap(segs))
        }
        entry.measuredOffsetMs?.let { offset ->
            VersionAudioAligner.rememberOffsetMs(fromId, toId, offset)
        }
    }

    private fun orientedSegments(entry: Entry, fromId: String, toId: String): List<StoredSegment>? {
        val segs = entry.segments?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            entry.first.videoId == fromId && entry.second.videoId == toId -> segs
            entry.first.videoId == toId && entry.second.videoId == fromId ->
                segs.map { StoredSegment(fromStartMs = it.toStartMs, toStartMs = it.fromStartMs, durationMs = it.durationMs) }
            else -> null
        }
    }

    private fun orientedOffset(entry: Entry, fromId: String, toId: String): Long? {
        val offset = entry.measuredOffsetMs ?: return null
        return when {
            entry.first.videoId == fromId && entry.second.videoId == toId -> offset
            entry.first.videoId == toId && entry.second.videoId == fromId -> -offset
            else -> null
        }
    }

    private fun pairKey(a: String, b: String): String? {
        if (a.isBlank() || b.isBlank() || a == b) return null
        return if (a < b) "$a|$b" else "$b|$a"
    }

    /** Records [to] as the chosen version of the pair [from] <-> [to], persisting any known alignment. */
    @OptIn(UnstableApi::class)
    @Synchronized
    fun record(from: Song, to: Song) {
        if (from.isVideo == to.isVideo) return
        val key = pairKey(from.videoId, to.videoId) ?: return
        if (!::prefs.isInitialized) return
        val previous = entries.remove(key)
        val liveMap = YtMusicRepository.versionTimeMap(from.videoId, to.videoId)
        val segments = liveMap?.segments?.map {
            StoredSegment(it.fromStartMs, it.toStartMs, it.durationMs)
        } ?: previous?.let { orientedSegments(it, from.videoId, to.videoId) }
        val measuredOffset = VersionAudioAligner.getCachedOffsetMs(from.videoId, to.videoId)
            ?: previous?.let { orientedOffset(it, from.videoId, to.videoId) }
        val entry = Entry(
            first = StoredSong.from(from),
            second = StoredSong.from(to),
            currentId = to.videoId,
            segments = segments,
            measuredOffsetMs = measuredOffset,
        )
        entries[key] = entry
        rehydrateAlignment(entry)
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        persistLocked()
    }

    /**
     * Persists a newly discovered [timeMap] or [measuredOffsetMs] for [fromId] -> [toId]
     * into memory caches and, when the pair is already recorded, into disk storage.
     */
    @OptIn(UnstableApi::class)
    @Synchronized
    fun recordAlignment(
        fromId: String,
        toId: String,
        timeMap: VersionTimeMap? = null,
        measuredOffsetMs: Long? = null,
    ) {
        val key = pairKey(fromId, toId) ?: return
        if (timeMap != null) {
            YtMusicRepository.rememberVersionTimeMap(fromId, toId, timeMap)
        }
        if (measuredOffsetMs != null) {
            VersionAudioAligner.rememberOffsetMs(fromId, toId, measuredOffsetMs)
        }
        if (!::prefs.isInitialized) return
        val existing = entries[key] ?: return
        val orientedNewSegments = timeMap?.let { map ->
            val oriented = if (existing.first.videoId == fromId) map else map.inverted()
            oriented.segments.map { StoredSegment(it.fromStartMs, it.toStartMs, it.durationMs) }
        }
        val orientedNewOffset = measuredOffsetMs?.let { offset ->
            if (existing.first.videoId == fromId) offset else -offset
        }
        val updated = existing.copy(
            segments = orientedNewSegments ?: existing.segments,
            measuredOffsetMs = orientedNewOffset ?: existing.measuredOffsetMs,
        )
        if (updated != existing) {
            entries[key] = updated
            persistLocked()
        }
    }

    /**
     * Maps [sourcePosMs] in [sourceId] to the corresponding musical position in
     * [targetId], preferring YouTube's official [VersionTimeMap], then a cached
     * or persisted [VersionAudioAligner] offset, and finally 1:1. Clamped safely
     * inside [targetDurationMs] when known.
     */
    @OptIn(UnstableApi::class)
    fun resolveAlignedPositionMs(
        sourceId: String,
        targetId: String,
        sourcePosMs: Long,
        targetDurationMs: Long = 0L,
    ): Long {
        val safeSource = sourcePosMs.coerceAtLeast(0L)
        val mapped = if (sourceId.isBlank() || targetId.isBlank() || sourceId == targetId) {
            safeSource
        } else {
            YtMusicRepository.versionTimeMap(sourceId, targetId)?.map(safeSource)
                ?: VersionAudioAligner.getCachedOffsetMs(sourceId, targetId)?.let { safeSource + it }
                ?: safeSource
        }
        val nonNegative = mapped.coerceAtLeast(0L)
        if (targetDurationMs <= 0L) return nonNegative
        val ceiling = (targetDurationMs - 500L).coerceAtLeast(0L)
        return nonNegative.coerceAtMost(ceiling)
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
        prefs.edit()
            .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            .putString(KEY_ENTRIES, encoded)
            .apply()
    }
}
