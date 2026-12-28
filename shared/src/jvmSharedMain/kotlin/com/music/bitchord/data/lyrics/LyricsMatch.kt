package com.music.bitchord.data.lyrics

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * Shared track-matching and post-parse lyric duration validation used by all
 * name-based lyric providers.
 *
 * A miss here is recoverable (the next source or YouTube Music's own tab gets
 * its turn), while the wrong words scrolling in time with a track — such as
 * solo "Bad Blood (Taylor's Version)" for "Bad Blood (feat. Kendrick Lamar)
 * (Taylor's Version)" — are not. Every identity test is therefore a hard
 * requirement rather than a loose score:
 *
 *  - core titles match exactly (outside brackets, feat clauses, and `" - "` tails);
 *  - meaningful edition/version qualifiers match symmetrically, without
 *    collapsing distinct `(... Version)` labels into a single `"version"` token;
 *  - at least one credited artist is shared;
 *  - explicit featured artists match bidirectionally (solo rejects feat, feat
 *    rejects solo — whether the hit puts the guest in `title` or in `artist`);
 *  - durations agree within the provider's tolerance when both are known.
 */
object LyricsMatch {

    data class Candidate(
        val title: String?,
        val artist: String?,
        val album: String? = null,
        /** Seconds, fractional. */
        val durationSec: Double? = null,
    )

    /**
     * Picks the best matching candidate from [candidates], or null if none pass
     * every requirement. Among passing candidates, ranks by:
     *  1. more matched wanted artists (exact credit beats partial),
     *  2. album equality (when both sides name an album),
     *  3. smaller duration distance (when [durationMs] > 0 and candidate states duration),
     *  4. original order.
     */
    fun <T> pickBest(
        items: List<T>,
        wantedTitle: String,
        wantedArtist: String,
        durationMs: Long,
        album: String? = null,
        durationToleranceSec: Double = 3.0,
        candidateOf: (T) -> Candidate,
    ): T? {
        val wantedCore = coreOf(wantedTitle)
        if (wantedCore.isEmpty()) return null
        val wantedVersions = versionTokensOf(wantedTitle)
        val wantedMainArtists = artistsOf(wantedArtist)
        val wantedAllArtists = allArtistsOf(wantedTitle, wantedArtist)
        val wantedExplicitFeats = explicitFeaturedArtistsOf(wantedTitle, wantedArtist)
        val wantedAlbum = album?.let(::normalized)?.takeIf { it.isNotEmpty() }
        val seconds = durationMs / 1000.0

        return items.asSequence()
            .mapIndexedNotNull { index, item ->
                val cand = candidateOf(item)
                val match = evaluate(
                    cand = cand,
                    wantedCore = wantedCore,
                    wantedVersions = wantedVersions,
                    wantedMainArtists = wantedMainArtists,
                    wantedAllArtists = wantedAllArtists,
                    wantedExplicitFeats = wantedExplicitFeats,
                    wantedAlbum = wantedAlbum,
                    durationMs = durationMs,
                    seconds = seconds,
                    durationToleranceSec = durationToleranceSec,
                ) ?: return@mapIndexedNotNull null
                Scored(item, match.matchedArtists, match.albumMatch, match.distance, index)
            }
            .sortedWith(
                compareByDescending<Scored<T>> { it.matchedArtists }
                    .thenByDescending { it.albumMatch }
                    .thenBy { it.distance }
                    .thenBy { it.index },
            )
            .firstOrNull()
            ?.item
    }

    /** Returns true when [cand] satisfies every identity and duration requirement. */
    fun matches(
        cand: Candidate,
        wantedTitle: String,
        wantedArtist: String,
        durationMs: Long,
        album: String? = null,
        durationToleranceSec: Double = 3.0,
    ): Boolean {
        val wantedCore = coreOf(wantedTitle)
        if (wantedCore.isEmpty()) return false
        return evaluate(
            cand = cand,
            wantedCore = wantedCore,
            wantedVersions = versionTokensOf(wantedTitle),
            wantedMainArtists = artistsOf(wantedArtist),
            wantedAllArtists = allArtistsOf(wantedTitle, wantedArtist),
            wantedExplicitFeats = explicitFeaturedArtistsOf(wantedTitle, wantedArtist),
            wantedAlbum = album?.let(::normalized)?.takeIf { it.isNotEmpty() },
            durationMs = durationMs,
            seconds = durationMs / 1000.0,
            durationToleranceSec = durationToleranceSec,
        ) != null
    }

    /** Convenience overload validating a single candidate against a [LyricsQuery]. */
    fun matches(
        cand: Candidate,
        query: LyricsQuery,
        durationToleranceSec: Double = 3.0,
    ): Boolean = matches(
        cand = cand,
        wantedTitle = query.rawTitle,
        wantedArtist = query.searchArtist,
        durationMs = query.durationMs,
        album = query.album,
        durationToleranceSec = durationToleranceSec,
    )

    /**
     * Checks a TTML `<body dur="...">` value against the playing track's length.
     *
     * Passes when either duration is unknown; rejects mismatches wider than
     * [toleranceMs] (e.g. a 211 s solo cut returned for a 200 s featured cut).
     */
    fun matchesBodyDuration(
        bodyDurationMs: Long?,
        trackDurationMs: Long,
        toleranceMs: Long = 6_000L,
    ): Boolean {
        if (bodyDurationMs == null || bodyDurationMs <= 0L || trackDurationMs <= 0L) return true
        return abs(bodyDurationMs - trackDurationMs) <= toleranceMs
    }

    /**
     * Rejects timed lyrics whose last sung line starts impossibly far past the
     * playing track's duration. Plain (untimed) lyrics always pass.
     */
    fun matchesLyricSpan(
        lines: List<LyricLine>,
        trackDurationMs: Long,
        overflowToleranceMs: Long = 5_000L,
    ): Boolean {
        if (trackDurationMs <= 0L) return true
        if (lines.none { it.timeMs > 0L }) return true
        val lastSung = lines.lastOrNull { !it.isGap } ?: return true
        return lastSung.timeMs <= trackDurationMs + overflowToleranceMs
    }

    private data class EvalResult(
        val matchedArtists: Int,
        val albumMatch: Boolean,
        val distance: Double,
    )

    private data class Scored<T>(
        val item: T,
        val matchedArtists: Int,
        val albumMatch: Boolean,
        val distance: Double,
        val index: Int,
    )

    private fun evaluate(
        cand: Candidate,
        wantedCore: String,
        wantedVersions: Set<String>,
        wantedMainArtists: Set<String>,
        wantedAllArtists: Set<String>,
        wantedExplicitFeats: Set<String>,
        wantedAlbum: String?,
        durationMs: Long,
        seconds: Double,
        durationToleranceSec: Double,
    ): EvalResult? {
        val candTitle = cand.title?.takeIf { it.isNotBlank() } ?: return null
        if (coreOf(candTitle) != wantedCore) return null
        if (versionTokensOf(candTitle) != wantedVersions) return null

        val candMainArtists = artistsOf(cand.artist.orEmpty())
        val candAllArtists = allArtistsOf(candTitle, cand.artist.orEmpty())
        val candExplicitFeats = explicitFeaturedArtistsOf(candTitle, cand.artist.orEmpty())

        // Require at least one shared *credited* (non-guest-only) artist when both
        // sides specify artists, so a cover band sharing only the featured guest
        // (e.g. "Cover Band" covering "Song (feat. Kendrick Lamar)") is rejected.
        if (wantedMainArtists.isNotEmpty() && candMainArtists.isNotEmpty()) {
            val sharesMain = wantedMainArtists.any { wanted -> candMainArtists.any { artistMatches(it, wanted) } }
            if (!sharesMain) return null
        }

        val matchedCount = if (wantedAllArtists.isEmpty()) {
            0
        } else {
            wantedAllArtists.count { wanted -> candAllArtists.any { artistMatches(it, wanted) } }
        }
        if (wantedAllArtists.isNotEmpty() && matchedCount == 0) return null

        // Forward feat check: every explicit feat on the request must appear in the hit (title OR artist).
        if (wantedExplicitFeats.isNotEmpty()) {
            val allPresent = wantedExplicitFeats.all { feat ->
                candAllArtists.any { artistMatches(it, feat) }
            }
            if (!allPresent) return null
        }

        // Reverse feat check: every explicit feat on the hit must appear on the request (title OR artist).
        if (candExplicitFeats.isNotEmpty()) {
            val allAllowed = candExplicitFeats.all { feat ->
                wantedAllArtists.any { artistMatches(it, feat) }
            }
            if (!allAllowed) return null
        }

        val distance = if (durationMs > 0L && cand.durationSec != null && cand.durationSec > 0.0) {
            val d = abs(cand.durationSec - seconds)
            if (d > durationToleranceSec) return null
            d
        } else {
            Double.MAX_VALUE / 2
        }

        val candAlbum = cand.album?.let(::normalized)?.takeIf { it.isNotEmpty() }
        val albumMatch = wantedAlbum != null && candAlbum != null && wantedAlbum == candAlbum

        return EvalResult(
            matchedArtists = matchedCount,
            albumMatch = albumMatch,
            distance = distance,
        )
    }

    /** "Song (feat. X) (Live) - 2011 Remaster" -> "song". */
    fun coreOf(title: String): String {
        val withoutBrackets = title.replace(ANY_BRACKETED, " ")
        val withoutFeats = UNBRACKETED_CREDIT.replace(withoutBrackets, " ")
        val head = withoutFeats
            .substringBefore(" - ")
            .substringBefore(" – ")
            .substringBefore(" — ")
            .substringBefore(" | ")
        return normalized(head).ifEmpty { normalized(title) }
    }

    /**
     * Extracts canonical version/edition tokens from brackets and `" - "` tails.
     *
     * Distinct `(... Version)` qualifiers (e.g. `Taylor's Version`, `Radio Version`,
     * `Japanese Ver.`, `Clean Version`, `10 Minute Version`) produce distinct
     * tokens instead of all collapsing into bare `"version"`.
     */
    fun versionTokensOf(title: String): Set<String> {
        val tokens = mutableSetOf<String>()

        val segments = mutableListOf<String>()
        for (match in ANY_BRACKETED.findAll(title)) {
            segments += match.groupValues[1]
        }
        val dashTail = DASH_TAIL.find(title)?.groupValues?.get(1)
        if (!dashTail.isNullOrBlank()) {
            segments += dashTail
        }

        for (rawSegment in segments) {
            val trimmed = rawSegment.trim()
            if (trimmed.isEmpty()) continue

            // Featuring credits carry artist names, not edition labels — except
            // explicit modifiers like "(feat. More Lana Del Rey)".
            if (IS_FEAT_SEGMENT.containsMatchIn(trimmed)) {
                val creditBody = IS_FEAT_SEGMENT.replace(trimmed, "").trim()
                if (LEADING_MORE.containsMatchIn(creditBody)) {
                    tokens += "more"
                }
                continue
            }

            val norm = normalized(trimmed)
            if (norm.isEmpty()) continue
            if (isNeutralSegment(norm)) continue

            val beforeCount = tokens.size
            val words = norm.split(' ').filter { it.isNotEmpty() }

            // Handle "N minute(s)" (e.g. "10 Minute Version" -> "10min").
            for (m in MINUTE_REGEX.findAll(norm)) {
                tokens += "${m.groupValues[1]}min"
            }

            // Handle "tv size" / "from the vault".
            if (norm.contains("tv size")) tokens += "tv_size"
            if (norm.contains("from the vault")) tokens += "vault"

            // Handle part numbers ("Part 2", "Pt. II") — excludes Portuguese "part. Artist".
            if (!PT_BR_PART_CREDIT.containsMatchIn(trimmed)) {
                for (m in PART_NUM_REGEX.findAll(norm)) {
                    tokens += "part_${m.groupValues[1]}"
                }
            }

            // Map language qualifiers.
            for (w in words) {
                LANGUAGE_MAP[w]?.let { tokens += it }
            }

            // Direct style/edition markers.
            for (w in words) {
                STYLE_TOKEN_MAP[w]?.let { tokens += it }
            }

            // Qualified "... version" / "... ver" phrases:
            // "taylor's version" -> "taylors version" (distinct from "radio version", "single version").
            // Normalize apostrophes inside "Taylor's" -> "taylors".
            val collapsedApostrophe = trimmed.replace("'", "").replace("\u2019", "")
            val normNoApos = normalized(collapsedApostrophe)
            for (m in QUALIFIED_VERSION_REGEX.findAll(normNoApos)) {
                val qualifier = m.groupValues[1]
                if (qualifier in NEUTRAL_VERSION_QUALIFIERS) continue
                if (qualifier in LANGUAGE_MAP || qualifier in STYLE_TOKEN_MAP) {
                    // Already captured as canonical language/style token above,
                    // still keep distinct qualified tag so "radio version" != "radio edit" if needed.
                    val canonical = LANGUAGE_MAP[qualifier] ?: STYLE_TOKEN_MAP[qualifier] ?: qualifier
                    tokens += "${canonical}_ver"
                } else {
                    tokens += "$qualifier version"
                }
            }

            // Bare "version"/"ver" only when nothing more specific matched in this segment.
            if (tokens.size == beforeCount && words.any { it == "version" || it == "ver" }) {
                tokens += "version"
            }
        }

        return tokens
    }

    private fun isNeutralSegment(norm: String): Boolean {
        if (norm in NEUTRAL_SEGMENTS) return true
        if (UPLOAD_SEGMENT_REGEX.matches(norm)) return true
        if (REMASTER_SEGMENT_REGEX.matches(norm)) return true
        // Soundtrack credits like (From "Aashiqui 2") or (From The Motion Picture),
        // while preserving (From The Vault).
        if (norm.startsWith("from ") && !norm.contains("vault")) return true
        return false
    }

    fun artistsOf(artist: String): Set<String> =
        artist.split(ARTIST_SEPARATORS)
            .map(::normalized)
            .filter { it.isNotEmpty() }
            .toSet()

    fun explicitFeaturedArtistsOf(title: String, artist: String): Set<String> {
        val feats = mutableSetOf<String>()
        extractFeaturedArtistsFromTitle(title).forEach { name ->
            normalized(name).takeIf { it.isNotEmpty() }?.let(feats::add)
        }
        extractFeaturedArtistsFromArtist(artist).forEach { name ->
            normalized(name).takeIf { it.isNotEmpty() }?.let(feats::add)
        }
        return feats
    }

    fun allArtistsOf(title: String, artist: String): Set<String> =
        artistsOf(artist) + explicitFeaturedArtistsOf(title, artist)

    /**
     * Exact normalized equality after accent-folding and punctuation stripping,
     * so `"Imazee"` does not match `"Imazee Fan"` and `"Queen"` does not match
     * `"Queensrÿche"`.
     */
    fun artistMatches(a: String, b: String): Boolean {
        val na = normalized(a)
        val nb = normalized(b)
        return na.isNotEmpty() && na == nb
    }

    /** Lower case, accents off ("ROSÉ" -> "rose"), letters and digits only. */
    fun normalized(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS, "")
            .lowercase(Locale.ROOT)
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .replace(WHITESPACE, " ")
            .trim()

    private val ANY_BRACKETED = Regex("""[(\[（【]([^)\]）】]*)[)\]）】]""")
    private val DASH_TAIL = Regex("""\s+[-–—]\s+(.+)$""")
    private val COMBINING_MARKS = Regex("""\p{Mn}+""")
    private val WHITESPACE = Regex("""\s+""")

    private val IS_FEAT_SEGMENT = Regex("""^(?:feat|ft|featuring|with|part)\.?\s+""", RegexOption.IGNORE_CASE)
    private val LEADING_MORE = Regex("""^more\s+""", RegexOption.IGNORE_CASE)
    private val PT_BR_PART_CREDIT = Regex("""^part\.\s+(?!\d|[ivx]+\b)""", RegexOption.IGNORE_CASE)

    private val MINUTE_REGEX = Regex("""\b(\d+)\s*min(?:ute)?s?\b""")
    private val PART_NUM_REGEX = Regex("""\b(?:part|pt)\s+(\d+|[ivx]+)\b""")
    private val QUALIFIED_VERSION_REGEX = Regex("""\b([a-z0-9]+)\s+(?:version|ver)\b""")

    private val ARTIST_SEPARATORS = Regex(
        """\s*(?:,|，|&|＆|;|/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+|\s+featuring\s+|、|・)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val NEUTRAL_SEGMENTS = setOf(
        "album version", "original mix", "original version", "original",
        "deluxe", "deluxe edition", "expanded edition", "bonus track",
        "stereo", "mono", "standard edition", "special edition",
    )
    private val NEUTRAL_VERSION_QUALIFIERS = setOf("album", "original", "standard", "the")

    private val UPLOAD_SEGMENT_REGEX = Regex(
        """^(?:official\s*)?(?:music\s*)?(?:video|audio|visualizer|visualiser|lyric\s*video|lyrics\s*video|lyrics|mv|m\s*v|hd|hq|4k|full\s*song)$""",
    )
    private val REMASTER_SEGMENT_REGEX = Regex(
        """^(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?$""",
    )

    private val STYLE_TOKEN_MAP = mapOf(
        "live" to "live",
        "remix" to "remix",
        "remixed" to "remix",
        "mix" to "mix",
        "mixed" to "mixed",
        "acoustic" to "acoustic",
        "unplugged" to "unplugged",
        "instrumental" to "instrumental",
        "karaoke" to "karaoke",
        "acapella" to "acapella",
        "cappella" to "acapella",
        "demo" to "demo",
        "edit" to "edit",
        "cover" to "cover",
        "sped" to "sped",
        "slowed" to "slowed",
        "reverb" to "reverb",
        "nightcore" to "nightcore",
        "lofi" to "lofi",
        "orchestral" to "orchestral",
        "extended" to "extended",
        "piano" to "piano",
        "guitar" to "guitar",
        "stripped" to "stripped",
        "reprise" to "reprise",
        "dub" to "dub",
        "club" to "club",
        "mashup" to "mashup",
        "medley" to "medley",
        "vip" to "vip",
        "short" to "short",
        "radio" to "radio",
        "single" to "single",
        "clean" to "clean",
        "explicit" to "explicit",
        "censored" to "censored",
        "solo" to "solo",
        "duet" to "duet",
        "chopped" to "chopped",
        "screwed" to "screwed",
        "8d" to "8d",
        "vault" to "vault",
    )

    private val LANGUAGE_MAP = mapOf(
        "japanese" to "lang_ja",
        "jp" to "lang_ja",
        "jpn" to "lang_ja",
        "korean" to "lang_ko",
        "kr" to "lang_ko",
        "kor" to "lang_ko",
        "english" to "lang_en",
        "eng" to "lang_en",
        "spanish" to "lang_es",
        "esp" to "lang_es",
        "chinese" to "lang_zh",
        "mandarin" to "lang_zh",
        "cantonese" to "lang_zh",
        "cn" to "lang_zh",
        "french" to "lang_fr",
        "portuguese" to "lang_pt",
        "hindi" to "lang_hi",
        "tamil" to "lang_ta",
        "telugu" to "lang_te",
    )
}
