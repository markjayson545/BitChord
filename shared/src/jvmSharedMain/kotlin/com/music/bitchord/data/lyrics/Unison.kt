package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * A community-submitted lyrics database, and the only source here whose
 * contents are contributed rather than licensed.
 *
 * That is its whole character. Every other source is a window onto somebody's
 * catalogue — Apple's, Musixmatch's, KuGou's — and carries whatever that
 * catalogue has. This one carries what people have uploaded, which means it
 * occasionally has a track none of the others do, and means its coverage is
 * thin and uneven everywhere else. It sits low in the default order for
 * exactly that reason.
 *
 * Each entry is voted on, and the response says so: a `score`, a `voteCount`
 * and a `confidence`. None of it is acted on here. A fresh submission is
 * `confidence: "low"` with no votes at all, so refusing those would refuse
 * nearly the whole database, and the alternative to a lightly-voted entry is
 * usually no lyrics rather than better ones.
 *
 * Three shapes come back, and it says which: Apple-style TTML, ordinary
 * line-stamped LRC, or plain text with no timing at all.
 */
object Unison {

    private const val BASE = "https://unison.boidu.dev/lyrics"

    suspend fun lyrics(
        query: LyricsQuery,
        videoId: String = "",
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        for ((variantTitle, variantArtist) in query.queryVariants()) {
            val url = BASE.toHttpUrl().newBuilder()
                .addQueryParameter("song", variantTitle)
                .addQueryParameter("artist", variantArtist)
                .apply {
                    if (!query.album.isNullOrBlank()) addQueryParameter("album", query.album)
                    val seconds = query.durationMs / 1000
                    if (seconds > 0) addQueryParameter("duration", seconds.toString())
                }
                .build()

            val body = lyricsGet(url.toString()) ?: continue
            val response = runCatching { lyricsJson.decodeFromString<Response>(body) }.getOrNull()
                ?: continue
            if (response.success != true) continue
            val entry = response.data ?: continue
            if (!matchesEntry(entry, query, videoId)) continue
            val parsed = parsedOf(entry) ?: continue
            if (!LyricsMatch.matchesBodyDuration(parsed.bodyDurationMs, query.durationMs)) continue
            if (!LyricsMatch.matchesLyricSpan(parsed.lines, query.durationMs)) continue
            return@withContext parsed.lines
        }
        null
    }

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = lyrics(LyricsQuery.from(title, artist, album, durationMs))

    internal fun matchesEntry(entry: Entry, query: LyricsQuery, videoId: String = ""): Boolean {
        if (videoId.isNotBlank() && entry.videoId == videoId) return true
        val song = entry.song?.takeIf { it.isNotBlank() } ?: return false
        return LyricsMatch.matches(
            cand = LyricsMatch.Candidate(
                title = song,
                artist = entry.artist,
                album = entry.album,
            ),
            query = query,
            durationToleranceSec = 6.0,
        )
    }

    /** The three shapes, told apart by what the entry says it is. */
    fun linesOf(data: Entry): List<LyricLine>? = parsedOf(data)?.lines

    private fun parsedOf(data: Entry): TtmlLyrics.Parsed? {
        val text = data.lyrics?.takeIf { it.isNotBlank() } ?: return null
        val parsed = when {
            data.format.equals(TTML, ignoreCase = true) -> TtmlLyrics.parseDocument(text)
            data.syncType.equals(PLAIN, ignoreCase = true) -> TtmlLyrics.Parsed(plain(text), null)
            // Word stamps first: the format field says only "lrc", and an
            // enhanced file is still one. [EnhancedLrc] comes back empty when
            // there are no word stamps in it, which is the signal to fall
            // through rather than a failure.
            else -> TtmlLyrics.Parsed(
                EnhancedLrc.parse(text).takeIf { it.isNotEmpty() } ?: LrcLib.parseLrc(text),
                null,
            )
        }
        return parsed.takeIf { it.lines.isNotEmpty() }
    }

    /**
     * Lyrics with no timing: one line each, all stamped zero, which is how
     * every unsynced source here states the same thing — the panel reads it as
     * words to be scrolled by hand rather than followed.
     */
    private fun plain(text: String): List<LyricLine> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { LyricLine(timeMs = 0, text = it) }
        .toList()

    private const val TTML = "ttml"
    private const val PLAIN = "plain"

    @Serializable
    data class Response(
        val success: Boolean? = null,
        val data: Entry? = null,
    )

    @Serializable
    data class Entry(
        val videoId: String? = null,
        val song: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val lyrics: String? = null,
        /** `ttml` or `lrc`. */
        val format: String? = null,
        /** `wordsync`, `linesync` or `plain`. */
        val syncType: String? = null,
        val confidence: String? = null,
        val voteCount: Int? = null,
    )
}
