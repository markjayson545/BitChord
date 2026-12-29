package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Apple Music TTML again, from a third host — and the only one here that will
 * answer to a recording rather than to a name.
 *
 * The catalogue is the same one [BetterLyrics] serves; on a track both have,
 * the documents come back byte for byte identical. What it adds is a different
 * matcher over that catalogue, which is not nothing — it finds tracks
 * [BetterLyrics] misses, particularly outside the English-language releases —
 * and, more importantly, an index by ISRC.
 *
 * ### Why the ISRC matters
 *
 * Every other source here is asked for a title, an artist and a length, and
 * hopes. "Dracula" by Tame Impala exists as a single at 205 seconds and an
 * album cut at 206, with different words in places, and nothing in a fuzzy
 * match reliably tells those apart. An ISRC names one recording and only that
 * recording, so a lookup that has one cannot come back with the wrong edit.
 *
 * A search here also *reports* the ISRC of whatever it matched, which is where
 * [LyricsRepository] gets one to hand to the sources that can use it. That is
 * the whole arrangement: this asks by name once, and everything afterwards can
 * ask by recording.
 *
 * Two requests either way — the search returns a URL rather than the document,
 * so the TTML itself is a second fetch from the storage host.
 */
object BiniLyrics {

    private const val BASE = "https://lyrics-api.binimum.org/"

    /** Lyrics, and the ISRC of the recording they were matched to. */
    data class Match(val isrc: String?, val lines: List<LyricLine>)

    /**
     * Picks the best hit from an ISRC lookup, preferring a `"word"`-timed
     * entry with a [Hit.lyricsUrl] over a `"line"`-timed one.
     */
    fun pickIsrcHit(results: List<Hit>): Hit? {
        val withUrl = results.filter { !it.lyricsUrl.isNullOrBlank() }
        return withUrl.firstOrNull { it.timingType.equals("word", ignoreCase = true) }
            ?: withUrl.firstOrNull()
            ?: results.firstOrNull()
    }

    /**
     * Which recording this is, without fetching its words.
     *
     * The search is small — a couple of hundred bytes — and it is the only
     * request any source here makes whose answer is useful to the *other*
     * sources. [LyricsRepository] runs it on its own, before it asks anybody
     * for lyrics, so that everything downstream can name the recording rather
     * than describe it.
     */
    internal suspend fun identify(
        query: LyricsQuery,
        isrc: String? = null,
        prioritizeSyllableSync: Boolean = false,
        get: suspend (String) -> String? = { lyricsGet(it) },
    ): Hit? = withContext(Dispatchers.IO) {
        var fallbackHit: Hit? = null
        if (!isrc.isNullOrBlank()) {
            val url = BASE.toHttpUrl().newBuilder()
                .addQueryParameter("isrc", isrc)
                .build()
            val body = get(url.toString())
            val response = body?.let { runCatching { lyricsJson.decodeFromString<Response>(it) }.getOrNull() }
            val isrcHit = response?.results?.let(::pickIsrcHit)
            if (isrcHit != null) {
                if (!prioritizeSyllableSync || isrcHit.timingType.equals("word", ignoreCase = true)) {
                    return@withContext isrcHit
                }
                fallbackHit = isrcHit
            } else if (!prioritizeSyllableSync) {
                return@withContext null
            }
        }

        for ((variantTitle, variantArtist) in query.queryVariants()) {
            val url = BASE.toHttpUrl().newBuilder()
                .addQueryParameter("track", variantTitle)
                .addQueryParameter("artist", variantArtist)
                .apply {
                    if (!query.album.isNullOrBlank()) addQueryParameter("album", query.album)
                    val seconds = query.durationMs / 1000
                    if (seconds > 0) addQueryParameter("duration", seconds.toString())
                }
                .build()

            // A miss is a 404 here rather than an empty result set, which
            // [lyricsGet] already turns into a null.
            val body = get(url.toString()) ?: continue
            val response = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()
                ?: continue
            val results = response.results.orEmpty()
            val matched = best(
                results,
                query.rawTitle,
                query.searchArtist,
                query.durationMs,
                query.album,
                prioritizeSyllableSync = prioritizeSyllableSync,
            ) ?: continue
            if (!prioritizeSyllableSync || matched.timingType.equals("word", ignoreCase = true)) {
                return@withContext matched
            }
            if (fallbackHit == null) fallbackHit = matched
        }
        fallbackHit
    }

    internal suspend fun identify(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        isrc: String? = null,
        prioritizeSyllableSync: Boolean = false,
    ): Hit? = identify(LyricsQuery.from(title, artist, album, durationMs), isrc, prioritizeSyllableSync)

    /**
     * The search by name can put a different recording first. So a hit is taken only if it
     * passes [LyricsMatch.pickBest], preferring entries that actually carry a [Hit.lyricsUrl]
     * (and `"word"` timing when [prioritizeSyllableSync] is enabled).
     */
    fun best(
        results: List<Hit>,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        prioritizeSyllableSync: Boolean = false,
    ): Hit? {
        fun pick(pool: List<Hit>): Hit? = LyricsMatch.pickBest(
            items = pool,
            wantedTitle = title,
            wantedArtist = artist,
            durationMs = durationMs,
            album = album,
            durationToleranceSec = 3.0,
        ) { hit ->
            LyricsMatch.Candidate(
                title = hit.trackName,
                artist = hit.artistName,
                album = hit.albumName,
                durationSec = hit.duration?.toDouble(),
            )
        }

        val withUrl = results.filter { !it.lyricsUrl.isNullOrBlank() }
        if (prioritizeSyllableSync) {
            val wordWithUrl = withUrl.filter { it.timingType.equals("word", ignoreCase = true) }
            if (wordWithUrl.isNotEmpty()) {
                pick(wordWithUrl)?.let { return it }
            }
        }
        return pick(withUrl.ifEmpty { results })
    }

    /**
     * The document a search already found, fetched and parsed. These are
     * [LrcRed]'s own files now, so [LyricsRepository] passes a [get] that
     * shares the one download between the two.
     */
    suspend fun lyricsFor(
        hit: Hit,
        durationMs: Long = 0L,
        get: suspend (String) -> String? = { lyricsGet(it) },
    ): Match? = withContext(Dispatchers.IO) {
        val document = hit.lyricsUrl?.takeIf { it.isNotBlank() } ?: return@withContext null
        val ttml = get(document) ?: return@withContext null
        val parsed = TtmlLyrics.parseDocument(ttml)
        if (parsed.lines.isEmpty()) return@withContext null
        if (!LyricsMatch.matchesBodyDuration(parsed.bodyDurationMs, durationMs)) return@withContext null
        Match(hit.isrc?.takeIf { it.isNotBlank() }, parsed.lines)
    }

    suspend fun lyrics(
        query: LyricsQuery,
        isrc: String? = null,
        get: suspend (String) -> String? = { lyricsGet(it) },
        prioritizeSyllableSync: Boolean = false,
    ): Match? = identify(query, isrc, prioritizeSyllableSync)?.let { hit ->
        val matchedViaIsrc = !isrc.isNullOrBlank() && hit.isrc.equals(isrc, ignoreCase = true)
        lyricsFor(hit, if (matchedViaIsrc) 0L else query.durationMs, get)
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        isrc: String? = null,
        get: suspend (String) -> String? = { lyricsGet(it) },
        prioritizeSyllableSync: Boolean = false,
    ): Match? = lyrics(LyricsQuery.from(title, artist, album, durationMs), isrc, get, prioritizeSyllableSync)

    @Serializable
    data class Response(
        val total: Int? = null,
        /** How it matched — `HIT-EXACT` and friends. Logged, not acted on. */
        val source: String? = null,
        val results: List<Hit>? = null,
    )

    @Serializable
    data class Hit(
        @SerialName("track_name") val trackName: String? = null,
        @SerialName("artist_name") val artistName: String? = null,
        @SerialName("album_name") val albumName: String? = null,
        val duration: Int? = null,
        val isrc: String? = null,
        /** `word` or `line`; the document itself is the authority. */
        @SerialName("timing_type") val timingType: String? = null,
        val lyricsUrl: String? = null,
    )
}
