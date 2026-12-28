package com.music.bitchord.data.lyrics

/**
 * Structured representation of a track query for lyrics lookup.
 *
 * Every source but [SimpMusicLyrics], [YouTubeVideoCaptions], and
 * [YouTubeMusicLyrics] is asked for a name, and YouTube's title is not the
 * name anyone catalogued:
 *
 *  - Upload packaging (`(Official Video)`, `[Lyrics]`, `(4K)`) is never part
 *    of a recording's name anywhere and is always removed.
 *  - Featuring credits (`(feat. Kendrick Lamar)`, `feat. Kendrick Lamar`,
 *    `(with JENNIE)`) are **not** upload noise — they identify a *different*
 *    recording from the solo cut. Apple Music keeps them in the title
 *    ([uploadCleanedTitle] + [searchArtist]); Spotify, LRCLIB and others move
 *    them to the artist credit ([strippedTitle] + [fullArtist]).
 *  - Edition / version markers (`(Taylor's Version)`, `(Remix)`, `(Acoustic)`,
 *    `(Live)`, `(Remastered 2011)`, `(Sped Up)`) stay in both variants.
 */
data class LyricsQuery(
    val rawTitle: String,
    val rawArtist: String,
    /** Title with upload packaging stripped, keeping feat credits and edition tags. */
    val uploadCleanedTitle: String,
    /** [uploadCleanedTitle] with feat credits removed (edition tags preserved). */
    val strippedTitle: String,
    /** Artist with YouTube's `" - Topic"` channel suffix removed. */
    val searchArtist: String,
    /** Featured artists extracted from title/artist credits (e.g. `["Kendrick Lamar"]`). */
    val featuredArtists: List<String>,
    /** [searchArtist] combined with any [featuredArtists] not already listed in it. */
    val fullArtist: String,
    val album: String? = null,
    val durationMs: Long = 0L,
) {
    /**
     * Ordered `(title, artist)` pairs to try against name-based providers.
     *
     * When [featuredArtists] is non-empty, Variant A keeps the feat credit in
     * the title (Apple Music convention) and Variant B moves it to the artist
     * field (Spotify / LRCLIB convention). The solo form
     * `(strippedTitle, searchArtist)` is deliberately **never** emitted when a
     * featured artist is present.
     */
    fun queryVariants(): List<Pair<String, String>> {
        val raw = if (featuredArtists.isEmpty()) {
            listOf(uploadCleanedTitle to searchArtist)
        } else {
            listOf(
                uploadCleanedTitle to searchArtist,
                strippedTitle to fullArtist,
            )
        }
        val seen = HashSet<Pair<String, String>>()
        return raw.filter { (t, a) ->
            t.isNotBlank() && seen.add(t.lowercase() to a.lowercase())
        }
    }

    companion object {
        fun from(
            rawTitle: String,
            rawArtist: String,
            album: String? = null,
            durationMs: Long = 0L,
        ): LyricsQuery {
            val uploadCleanedTitle = rawTitle.stripUploadNoise()
            val searchArtist = rawArtist.artistForLyricsSearch()
            val titleFeats = extractFeaturedArtistsFromTitle(uploadCleanedTitle)
            val artistFeats = extractFeaturedArtistsFromArtist(searchArtist)
            val featuredArtists = (titleFeats + artistFeats)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { LyricsMatch.normalized(it) }
            val strippedTitle = uploadCleanedTitle.stripFeaturingCredits()
                .ifBlank { uploadCleanedTitle }
            val fullArtist = buildFullArtist(searchArtist, featuredArtists)
            return LyricsQuery(
                rawTitle = rawTitle,
                rawArtist = rawArtist,
                uploadCleanedTitle = uploadCleanedTitle,
                strippedTitle = strippedTitle,
                searchArtist = searchArtist,
                featuredArtists = featuredArtists,
                fullArtist = fullArtist,
                album = album?.takeIf { it.isNotBlank() },
                durationMs = durationMs,
            )
        }
    }
}

/**
 * A YouTube title, as a lyrics database would have indexed it (credits and
 * upload packaging removed, recording/edition qualifiers preserved).
 *
 * Kept for backwards compatibility and callers that want only the stripped
 * title; prefer [LyricsQuery.from] for provider lookups so featured artists
 * are never lost.
 */
fun String.forLyricsSearch(): String =
    stripUploadNoise().stripFeaturingCredits().ifBlank { trim() }

/**
 * Trims " - Topic" off an auto-generated channel name.
 *
 * YouTube's own artist channels for licensed music are named this way, and it
 * reaches the player as the artist on anything played from one.
 */
fun String.artistForLyricsSearch(): String =
    removeSuffix(" - Topic").trim().ifBlank { trim() }

private fun String.stripUploadNoise(): String {
    var name = this
    // Drop trailing pipe upload labels ("Song | Official Video").
    val pipeIdx = name.indexOf(" | ")
    if (pipeIdx > 0) {
        val tail = name.substring(pipeIdx + 3).trim()
        if (UPLOAD_TAIL.containsMatchIn(tail)) {
            name = name.substring(0, pipeIdx)
        }
    }
    UPLOAD_NOISE.forEach { pattern -> name = pattern.replace(name, " ") }
    return name.cleanSpacing().ifBlank { trim() }
}

private fun String.stripFeaturingCredits(): String {
    var name = this
    BRACKETED_CREDITS.forEach { pattern -> name = pattern.replace(name, " ") }
    name = UNBRACKETED_CREDIT.replace(name, " ")
    return name.cleanSpacing()
}

private fun String.cleanSpacing(): String =
    replace(WHITESPACE, " ").trim().trimEnd(',', '-', '–', '—').trim()

internal fun extractFeaturedArtistsFromTitle(title: String): List<String> {
    val found = mutableListOf<String>()
    for (pattern in BRACKETED_CREDITS) {
        for (match in pattern.findAll(title)) {
            val body = match.groupValues.getOrNull(2).orEmpty()
            found += splitCreditArtists(body)
        }
    }
    for (match in UNBRACKETED_CREDIT.findAll(title)) {
        val body = match.groupValues.getOrNull(2).orEmpty()
        found += splitCreditArtists(body)
    }
    return found
}

internal fun extractFeaturedArtistsFromArtist(artist: String): List<String> {
    val found = mutableListOf<String>()
    for (match in ARTIST_FEAT_CLAUSE.findAll(artist)) {
        found += splitCreditArtists(match.groupValues[1])
    }
    return found
}

internal fun splitCreditArtists(raw: String): List<String> =
    raw.split(CREDIT_ARTIST_SEPARATORS)
        .map { part ->
            part.trim()
                .trimEnd('.', ',', ';', '-', '–', '—')
                .replace(LEADING_MORE_QUALIFIER, "")
                .trim()
        }
        .filter { it.isNotEmpty() && !CREDIT_JUNK.matches(it) }

private fun buildFullArtist(searchArtist: String, featuredArtists: List<String>): String {
    if (featuredArtists.isEmpty()) return searchArtist
    val existing = LyricsMatch.artistsOf(searchArtist)
    val missing = featuredArtists.filter { feat ->
        val norm = LyricsMatch.normalized(feat)
        norm.isNotEmpty() && existing.none { LyricsMatch.artistMatches(it, norm) }
    }
    if (missing.isEmpty()) return searchArtist
    return if (searchArtist.isBlank()) {
        missing.joinToString(", ")
    } else {
        "$searchArtist, ${missing.joinToString(", ")}"
    }
}

private val WHITESPACE = Regex("""\s+""")

private val UPLOAD_TAIL = Regex(
    """^(?:official\s*)?(?:music\s*)?(?:video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m/?v|hd|hq|4k|full\s*song)\b""",
    RegexOption.IGNORE_CASE,
)

private val UPLOAD_NOISE = listOf(
    // How the upload was labelled, not what was recorded.
    Regex(
        """\s*[(\[【（]\s*(?:official\s*)?(?:music\s*)?""" +
            """(?:video|audio|visuali[sz]er|lyrics?\s*video|lyrics?|m/?v|hd|hq|4k|full\s*song)""" +
            """\s*[)\]】）]""",
        RegexOption.IGNORE_CASE,
    ),
    Regex("""\s*[(\[【（]\s*official\s*[)\]】）]""", RegexOption.IGNORE_CASE),
    // Trailing unbracketed upload labels.
    Regex(
        """\s+\b(?:official\s+(?:music\s+)?(?:video|audio)|lyrical\s+video|4k\s+video|hd\s+video)\s*$""",
        RegexOption.IGNORE_CASE,
    ),
)

internal val BRACKETED_CREDITS = listOf(
    // Standard bracketed credits: (feat. X), [ft. X], (featuring X), (with X), full-width （feat. X）.
    Regex("""\s*[(\[（]\s*(feat|ft|featuring|with)\.?\s+([^)\]）]+)[)\]）]""", RegexOption.IGNORE_CASE),
    // Portuguese featuring credit: (part. Clara Lima) — requires a dot and excludes numerals like (Part. 2).
    Regex("""\s*[(\[（]\s*(part)\.\s+(?!\d|[ivx]+\b)([^)\]）]+)[)\]）]""", RegexOption.IGNORE_CASE),
)

// Unbracketed featuring credits: stop before the next bracket or separator so
// "Bad Blood feat. Kendrick Lamar (Taylor's Version)" keeps "(Taylor's Version)".
internal val UNBRACKETED_CREDIT = Regex(
    """\s+(feat|ft|featuring)\.?\s+([^(\[（【|\-–—]+?)(?=\s*(?:[(\[（【|]|\s+[-–—]\s+|$))""",
    RegexOption.IGNORE_CASE,
)

private val ARTIST_FEAT_CLAUSE = Regex(
    """\s+(?:feat|ft|featuring)\.?\s+(.+)$""",
    RegexOption.IGNORE_CASE,
)

private val CREDIT_ARTIST_SEPARATORS = Regex(
    """\s*(?:,|&|;|/|\s+and\s+|\s+x\s+|\s+with\s+)\s*""",
    RegexOption.IGNORE_CASE,
)

private val LEADING_MORE_QUALIFIER = Regex("""^more\s+""", RegexOption.IGNORE_CASE)

// Ignore single-number leftovers that are not artist names (e.g. "Part. 2").
private val CREDIT_JUNK = Regex("""^(?:\d+|[ivx]+)$""", RegexOption.IGNORE_CASE)
