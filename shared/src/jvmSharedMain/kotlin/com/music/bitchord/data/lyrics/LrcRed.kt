package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.Locale

/**
 * lrc.red — Apple Music TTML, per-syllable, filed by ISRC.
 *
 * Every document lives at `https://lrc.red/s/{ISRC}.ttml`, so a track whose
 * recording is already known costs one request and cannot come back as the
 * wrong edit. That is the usual case: [BiniLyrics] answers its searches out
 * of this same catalogue — its `lyricsUrl` points here — and
 * [LyricsRepository] hands the ISRC it finds to every source that can use one.
 *
 * Without one, lrc.red's own search (`/search.json?q=`) is asked with the
 * title and artist, and the hits are matched here rather than trusted in
 * order: the search is a free-text one and ranks "Bohemian Rhapsody
 * (Operatic Section / 2011 A Cappella Mix)" above the song itself. See [best].
 *
 * Line-synced entries are TTML too (`lrc:timing="Line"`), which [TtmlLyrics]
 * already reads, so one parser covers both. The document's own
 * `<audio lyricOffset>` is ignored, as it is for every Apple TTML here — the
 * stamps are written against the release audio, which is what is playing.
 */
object LrcRed {

    private const val BASE = "https://lrc.red/"

    /**
     * How far a hit's length may be from the playing track's. YouTube reports
     * whole seconds, and lrc.red lists the 2011 remaster of "Bohemian Rhapsody"
     * at 356.5 s against 352.0 s for the live cut — close enough that the
     * version words in [best] have to do most of the work, not this.
     */
    private const val DURATION_TOLERANCE_SECONDS = 3.0

    /** `CC-XXX-YY-NNNNN` without the dashes — and nothing else goes into a path. */
    private val ISRC = Regex("""[A-Z]{2}[A-Z0-9]{3}\d{7}""")

    fun documentUrl(isrc: String): String? =
        isrc.trim().uppercase(Locale.ROOT).takeIf { ISRC.matches(it) }?.let { "${BASE}s/$it.ttml" }

    /**
     * [get] is how the document is fetched; [LyricsRepository] passes one that
     * shares the download with [BiniLyrics], which wants the very same file.
     *
     * When [prioritizeSyllableSync] is on and `/s/{ISRC}.ttml` only carries
     * line-synced timing, it is held as a fallback while [search] checks
     * whether a sibling release carries word-by-word timing.
     */
    suspend fun lyrics(
        query: LyricsQuery,
        isrc: String? = null,
        get: suspend (String) -> String? = { lyricsGet(it) },
        prioritizeSyllableSync: Boolean = false,
        searchGet: suspend (String) -> String? = { lyricsGet(it) },
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        var fallback: List<LyricLine>? = null
        val known = isrc?.let(::documentUrl)
        if (known != null) {
            document(known, durationMs = 0L, get)?.let { lines ->
                if (!prioritizeSyllableSync || lines.hasWordSyncedLyrics()) {
                    return@withContext lines
                }
                fallback = lines
            }
        }

        // A known recording lrc.red doesn't have (or only has line-synced when
        // word sync is preferred) still gets a search: the same song is often
        // catalogued under a sibling release's code.
        val hit = search(query, searchGet) ?: return@withContext fallback
        val found = hit.isrc?.let(::documentUrl)?.takeIf { it != known } ?: return@withContext fallback
        val searched = document(found, durationMs = query.durationMs, get)
        when {
            searched == null -> fallback
            !prioritizeSyllableSync || searched.hasWordSyncedLyrics() -> searched
            else -> fallback ?: searched
        }
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        isrc: String? = null,
        get: suspend (String) -> String? = { lyricsGet(it) },
        prioritizeSyllableSync: Boolean = false,
    ): List<LyricLine>? = lyrics(
        LyricsQuery.from(title, artist, durationMs = durationMs),
        isrc,
        get,
        prioritizeSyllableSync,
    )

    private suspend fun document(
        url: String,
        durationMs: Long,
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        val ttml = get(url) ?: return null
        val parsed = TtmlLyrics.parseDocument(ttml)
        if (parsed.lines.isEmpty()) return null
        if (!LyricsMatch.matchesBodyDuration(parsed.bodyDurationMs, durationMs)) return null
        return parsed.lines
    }

    private suspend fun search(
        query: LyricsQuery,
        get: suspend (String) -> String?,
    ): Hit? {
        val queries = buildList {
            add("${query.strippedTitle} ${query.fullArtist}".trim())
            if (query.uploadCleanedTitle != query.strippedTitle) {
                add("${query.uploadCleanedTitle} ${query.searchArtist}".trim())
            }
        }.filter { it.isNotBlank() }.distinct()

        for (q in queries) {
            val url = "${BASE}search.json".toHttpUrl().newBuilder()
                .addQueryParameter("q", q)
                .build()
            val body = get(url.toString()) ?: continue
            val hits = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()?.hits
                ?: continue
            best(hits, query.rawTitle, query.searchArtist, query.durationMs, query.album)?.let { return it }
        }
        return null
    }

    /**
     * The hit that is this recording, or null if none of them is sure to be.
     *
     * Delegates to [LyricsMatch.pickBest] so title core, distinct edition
     * qualifiers, bidirectional featured artists, and duration tolerance are
     * enforced consistently across every provider.
     */
    fun best(
        hits: List<Hit>,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): Hit? = LyricsMatch.pickBest(
        items = hits.filter { it.isrc?.let(::documentUrl) != null },
        wantedTitle = title,
        wantedArtist = artist,
        durationMs = durationMs,
        album = album,
        durationToleranceSec = DURATION_TOLERANCE_SECONDS,
    ) { hit ->
        LyricsMatch.Candidate(
            title = hit.title,
            artist = hit.artist,
            album = hit.album,
            durationSec = hit.duration,
        )
    }

    @Serializable
    data class Response(
        val hits: List<Hit>? = null,
        /** Paging cursor. The first page is all a match is looked for in. */
        val next: String? = null,
    )

    @Serializable
    data class Hit(
        val isrc: String? = null,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val year: Int? = null,
        /** Seconds, fractional. */
        val duration: Double? = null,
    )
}
