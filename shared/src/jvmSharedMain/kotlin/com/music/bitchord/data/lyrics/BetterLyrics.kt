package com.music.bitchord.data.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Word-timed lyrics from BetterLyrics — the backend behind the YouTube Music
 * browser extension of the same name.
 *
 * One key-less call keyed on title, artist and duration, answering with Apple
 * Music's own TTML. That combination is why it leads the chain: no track-id
 * lookup, no token to scrape, no login, and the timing is per-syllable.
 *
 * Note this is the extension's original host. The project's newer Cloudflare
 * API puts the same endpoint behind a Turnstile challenge, which a native
 * client has no way to answer.
 */
object BetterLyrics {

    private const val BASE = "https://lyrics-api.boidu.dev/getLyrics"
    private const val PORTATO = "https://lyrics-api.boidu.dev/qq/getLyrics"

    suspend fun lyrics(
        query: LyricsQuery,
        prioritizeSyllableSync: Boolean = false,
    ): List<LyricLine>? = fetchVariants(BASE, query, prioritizeSyllableSync)

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        prioritizeSyllableSync: Boolean = false,
    ): List<LyricLine>? = lyrics(LyricsQuery.from(title, artist, album, durationMs), prioritizeSyllableSync)

    /** QQ Music's karaoke timings through BetterLyrics' Portato endpoint. */
    suspend fun portato(
        query: LyricsQuery,
        prioritizeSyllableSync: Boolean = false,
    ): List<LyricLine>? = fetchVariants(PORTATO, query, prioritizeSyllableSync)

    suspend fun portato(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        prioritizeSyllableSync: Boolean = false,
    ): List<LyricLine>? = portato(LyricsQuery.from(title, artist, album, durationMs), prioritizeSyllableSync)

    private suspend fun fetchVariants(
        endpoint: String,
        query: LyricsQuery,
        prioritizeSyllableSync: Boolean,
    ): List<LyricLine>? = fetchVariantsWith(query, prioritizeSyllableSync) { title, artist ->
        fetch(endpoint, title, artist, query.durationMs, query.album)
    }

    suspend fun fetchVariantsWith(
        query: LyricsQuery,
        prioritizeSyllableSync: Boolean,
        fetchVariant: suspend (title: String, artist: String) -> List<LyricLine>?,
    ): List<LyricLine>? {
        var fallback: List<LyricLine>? = null
        for ((variantTitle, variantArtist) in query.queryVariants()) {
            val found = fetchVariant(variantTitle, variantArtist)
            if (found.isNullOrEmpty()) continue
            if (!prioritizeSyllableSync || found.hasWordSyncedLyrics()) return found
            if (fallback == null) fallback = found
        }
        return fallback
    }

    private suspend fun fetch(
        endpoint: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val url = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("s", title)
            .addQueryParameter("a", artist)
            .apply {
                val seconds = durationMs / 1000
                if (seconds > 0) addQueryParameter("d", seconds.toString())
                if (!album.isNullOrBlank()) addQueryParameter("al", album)
            }
            .build()

        val body = lyricsGet(url.toString()) ?: return@withContext null
        val parsed = ProviderLyrics.parseDocument(body) ?: return@withContext null
        if (!LyricsMatch.matchesBodyDuration(parsed.bodyDurationMs, durationMs)) return@withContext null
        if (!LyricsMatch.matchesLyricSpan(parsed.lines, durationMs)) return@withContext null
        parsed.lines
    }
}
