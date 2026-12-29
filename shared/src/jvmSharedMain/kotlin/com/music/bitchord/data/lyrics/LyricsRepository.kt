package com.music.bitchord.data.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the player gets its lyrics.
 *
 * Sources tried in [order] — the user's own priority list in Settings,
 * defaulting to [LyricsSource.offered]; a [hidden][LyricsSource.hidden] one is
 * never asked, whatever the saved settings say:
 *
 *  - [LrcRed] — Apple Music TTML filed by ISRC, and the catalogue
 *    [BiniLyrics] itself answers from.
 *  - [BetterLyrics] and [BiniLyrics] — Apple Music TTML,
 *    per-syllable, from independent hosts so one having a bad day
 *    doesn't cost the timing.
 *  - [LyricsPlus] — the YouLy+ backend; finest timing of the lot, flakiest hosting.
 *  - [SimpMusicLyrics] — keyed on the video id, so it can't fetch the wrong edit.
 *  - [Unison] — contributed rather than licensed; thin, and occasionally the
 *    only place a track exists.
 *  - [LrcLib], [KuGou] — line-synced only, but between them
 *    almost always up, and [KuGou] carries a lot that the others don't.
 *
 * Every enabled source is asked *at the same time*, but their answers are
 * taken in [order]: the loop awaits them one at a time in that sequence, so a
 * lower-priority source finishing first never preempts one still pending
 * ahead of it. Asked one after another instead, a miss on each source would
 * cost its own round trip before the next was even tried, and a track with no
 * lyrics anywhere would spend the best part of a minute finding that out with
 * eight of them. Run together, a miss costs whatever the slowest one needed
 * to still be waited on took.
 *
 * A word-timed answer wins outright. Failing that, a line-timed one is taken
 * from the highest-priority source that had it — better a whole line lighting
 * up in sync than the right animation on lyrics that don't exist.
 *
 * ### Matching on the recording
 *
 * Everything above matches a *name*, and a name is ambiguous in a way that
 * matters: a single and its album cut share a title, an artist and very nearly
 * a length, and routinely differ in the words. An ISRC names one recording and
 * settles it. Two sources accept one — [BiniLyrics] and [LyricsPlus] — and
 * [BiniLyrics] is also the one that hands them out, reporting the ISRC of
 * whatever its own search matched.
 *
 * So the recording is settled *before* anybody is asked for words: one small
 * search against [BiniLyrics], whose answer is a name every other source can
 * use. It costs a round trip at the head of the lookup, which is why it is
 * capped at [IDENTIFY_TIMEOUT_MS] and why its result is kept against the video
 * id — a track asked about twice pays for this once. A downloaded or local file
 * can skip it entirely: its own tags name the recording, which is what the
 * [isrc] parameter is for.
 *
 * Only run when the user has [LyricsSource.BINI_LYRICS] enabled. It is a
 * request to a third party like any other, and a source somebody has turned off
 * is a source this app does not contact — not even for something it would only
 * use to help the sources they left on.
 */
object LyricsRepository {

    /** Lyrics, and which source they turned out to come from. */
    data class Result(val source: LyricsSource, val lines: List<LyricLine>)

    /**
     * [sources] is the user's pick from Settings; anything not in it is not
     * contacted at all. An empty set means no lyrics, which is the same answer
     * as switching the feature off. [order] is tried first-to-last; a source
     * missing from it (an upgrade that added one after the order was last
     * saved) falls in after everything named, in [LyricsSource]'s own order.
     *
     * [prioritizeSyllableSync] decides what happens once *something* has come
     * back: off, the highest-priority source's own answer is taken as-is,
     * word-synced or not — priority is priority, and second-guessing it with
     * more network calls after it has already answered is not what "first"
     * was supposed to mean. On, a merely line-synced answer is kept only as a
     * fallback, and the search keeps going through the rest of [order] for a
     * word-synced one, taking the top-priority source that has one.
     */
    suspend fun lyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        prioritizeSyllableSync: Boolean = false,
        isrc: String? = null,
        isVideo: Boolean = false,
        /** Called from the provider job itself, including for lazily-started providers. */
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        /**
         * Reports a completed provider attempt. A null result is a genuine miss;
         * a cancelled race loser is deliberately not reported as one.
         */
        onSourceResult: ((LyricsSource, Result?) -> Unit)? = null,
        /** Lets callers turn a cancelled race loser back into "not fetched". */
        onSourceCancelled: ((LyricsSource) -> Unit)? = null,
    ): Result? {
        // A hand-picked provider (one source) is the drawer's business, not
        // an answer another device should be handed for this track. A lookup
        // without a duration is also never shared: without length checks it
        // could answer with the wrong cut and poison other consumers.
        if (sources.size <= 1 || (!isVideo && durationMs <= 0L)) {
            return lookup(
                videoId, title, artist, durationMs, album, sources, order,
                prioritizeSyllableSync, isrc, isVideo, onSourceStarted, onSourceResult, onSourceCancelled,
            )
        }
        val answer = kotlinx.coroutines.CompletableDeferred<Result?>()
        recent[videoId] = answer
        return try {
            lookup(
                videoId, title, artist, durationMs, album, sources, order,
                prioritizeSyllableSync, isrc, isVideo, onSourceStarted, onSourceResult, onSourceCancelled,
            ).also { answer.complete(it) }
        } catch (error: Throwable) {
            // Cancelled or failed: nothing to share, and a waiting device
            // should look elsewhere rather than be told "no lyrics".
            recent.remove(videoId, answer)
            answer.cancel()
            throw error
        }
    }

    /**
     * This track's automatic lookup, finished or still running, if one was
     * made recently: what BitChord Connect hands a paired computer, so the
     * same song is not looked up once per device. Null when nothing was
     * asked; the deferred is cancelled if the lookup it stands for was.
     */
    fun recent(videoId: String): kotlinx.coroutines.Deferred<Result?>? = recent[videoId]

    /** The last [SHARED] automatic lookups, by video id; see [recent]. */
    private const val SHARED = 30
    private val recent: MutableMap<String, kotlinx.coroutines.CompletableDeferred<Result?>> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, kotlinx.coroutines.CompletableDeferred<Result?>>(SHARED, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: Map.Entry<String, kotlinx.coroutines.CompletableDeferred<Result?>>,
                ) = size > SHARED
            },
        )

    private suspend fun lookup(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        isVideo: Boolean,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
    ): Result? = coroutineScope {
        val isManualSingle = sources.size <= 1
        // Music videos have visual intros/outros/scenes that drift against
        // studio-cut lyrics. Automatic lookups use video subtitles ONLY
        // (manual creator captions, falling back to auto-generated captions).
        val sequence = if (isVideo && !isManualSingle) {
            if (LyricsSource.YOUTUBE_TRANSCRIPT in sources && !LyricsSource.YOUTUBE_TRANSCRIPT.hidden) {
                listOf(LyricsSource.YOUTUBE_TRANSCRIPT)
            } else {
                emptyList()
            }
        } else {
            (order + LyricsSource.offered)
                .distinct()
                .filter { it in sources && !it.hidden }
        }
        if (sequence.isEmpty()) return@coroutineScope null

        val query = LyricsQuery.from(title, artist, album, durationMs)

        // Manual single-provider switches bypass the cached ISRC so picking
        // another source performs a fresh match instead of repeating a stale one.
        // Without a known duration, skip identify() so we never poison isrcs[videoId].
        val explicitIsrc = isrc?.takeIf { it.isNotBlank() }
        val known = explicitIsrc ?: if (!isManualSingle && durationMs > 0L) isrcs[videoId] else null
        val hit = if (known == null && !isVideo && durationMs > 0L) {
            identify(videoId, query, sequence, prioritizeSyllableSync)
        } else {
            null
        }
        val recording = known ?: hit?.isrc?.takeIf { it.isNotBlank() }
        val documents = SharedDocuments(this)

        // Genius is a plain text web scraper. To preserve bandwidth and avoid rate-limiting,
        // it starts lazily and is only contacted if all higher-priority synced sources miss.
        val racing: List<Pair<LyricsSource, Deferred<Result?>>> = sequence.map { source ->
            val startMode = if (source == LyricsSource.GENIUS) kotlinx.coroutines.CoroutineStart.LAZY else kotlinx.coroutines.CoroutineStart.DEFAULT
            source to async(Dispatchers.IO, start = startMode) {
                onSourceStarted?.invoke(source)
                try {
                    val found = fetch(
                        source,
                        videoId,
                        query,
                        recording,
                        isVideo,
                        prioritizeSyllableSync,
                        hit,
                        documents::get,
                    )?.let { result(source, it) }
                    onSourceResult?.invoke(source, found)
                    found
                } catch (cancelled: CancellationException) {
                    onSourceCancelled?.invoke(source)
                    throw cancelled
                } catch (_: Exception) {
                    onSourceResult?.invoke(source, null)
                    null
                }
            }
        }

        try {
            pick(racing.map { (source, job) -> source to suspend { job.await() } }, prioritizeSyllableSync)
        } finally {
            // Whoever lost the race is no longer worth waiting on, and
            // coroutineScope will not return while they are still running.
            racing.forEach { it.second.cancel() }
            documents.cancel()
        }
    }

    /**
     * The first genuinely word-synced result in [racing] order; failing that,
     * the first line-synced one; failing that, the first plain one. Without
     * [prioritizeSyllableSync], the first timed result wins outright.
     *
     * When [prioritizeSyllableSync] is on, word-capable sources are awaited
     * first so a slow line-only provider ordered ahead of them never stalls a
     * word-synced hit, while still preserving the caller's original priority
     * order if everything falls back to line-synced or plain lyrics.
     *
     * Plain and line-synced are kept apart: a plain result that happened to
     * arrive first must not shadow a line-synced one further down the order.
     */
    suspend fun pick(
        racing: List<Pair<LyricsSource, suspend () -> Result?>>,
        prioritizeSyllableSync: Boolean,
    ): Result? {
        if (!prioritizeSyllableSync) {
            var plain: Result? = null
            for ((source, await) in racing) {
                if (plain != null && source == LyricsSource.GENIUS) continue
                val found = runCatching { await() }.getOrNull() ?: continue
                if (found.lines.hasWordSyncedLyrics()) return found
                if (found.lines.any { it.timeMs > 0 }) return found
                if (plain == null) plain = found
            }
            return plain
        }

        val indexed = racing.mapIndexed { index, pair -> IndexedValue(index, pair) }
        val (wordCapable, lineOnly) = indexed.partition { it.value.first.wordSynced }

        var lineSyncedIdx = Int.MAX_VALUE
        var lineSynced: Result? = null
        var plainIdx = Int.MAX_VALUE
        var plain: Result? = null

        suspend fun evaluate(entry: IndexedValue<Pair<LyricsSource, suspend () -> Result?>>): Result? {
            val (source, await) = entry.value
            // If we already found a line-synced or better result, skip Genius completely
            if ((lineSynced ?: plain) != null && source == LyricsSource.GENIUS) return null

            val found = runCatching { await() }.getOrNull() ?: return null
            if (found.lines.hasWordSyncedLyrics()) return found
            if (found.lines.any { it.timeMs > 0 }) {
                if (entry.index < lineSyncedIdx) {
                    lineSyncedIdx = entry.index
                    lineSynced = found
                }
            } else if (entry.index < plainIdx) {
                plainIdx = entry.index
                plain = found
            }
            return null
        }

        for (entry in wordCapable) {
            evaluate(entry)?.let { return it }
        }
        for (entry in lineOnly) {
            evaluate(entry)?.let { return it }
        }
        return lineSynced ?: plain
    }

    private suspend fun fetch(
        source: LyricsSource,
        videoId: String,
        query: LyricsQuery,
        isrc: String?,
        isVideo: Boolean,
        prioritizeSyllableSync: Boolean,
        /** What [identify] already found, where it ran; saves a second search. */
        hit: BiniLyrics.Hit?,
        /** Fetches a document once per lookup, however many sources want it. */
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        val found = when (source) {
            LyricsSource.LRC_RED -> LrcRed.lyrics(query, isrc, get, prioritizeSyllableSync)
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(query, prioritizeSyllableSync)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(query, prioritizeSyllableSync)
            LyricsSource.LYRICS_PLUS -> LyricsPlus.lyrics(query, isrc, prioritizeSyllableSync)
            LyricsSource.BINI_LYRICS -> {
                val fromHit = hit?.let { BiniLyrics.lyricsFor(it, query.durationMs, get) }
                val chosen = if (fromHit != null && (!prioritizeSyllableSync || fromHit.lines.hasWordSyncedLyrics())) {
                    fromHit
                } else {
                    val fresh = BiniLyrics.lyrics(query, isrc, get, prioritizeSyllableSync)
                    when {
                        fresh == null -> fromHit
                        !prioritizeSyllableSync || fresh.lines.hasWordSyncedLyrics() -> fresh
                        else -> fromHit ?: fresh
                    }
                }
                chosen?.also { if (query.durationMs > 0L) remember(videoId, it.isrc) }?.lines
            }
            LyricsSource.UNISON -> Unison.lyrics(query, videoId)
            LyricsSource.SIMP_MUSIC -> SimpMusicLyrics.lyrics(videoId, query.durationMs)
            LyricsSource.YOUTUBE_TRANSCRIPT -> YouTubeTranscriptLyrics.lyrics(videoId)
            LyricsSource.YOUTUBE_MUSIC -> YouTubeMusicLyrics.lyrics(videoId)
            LyricsSource.LRCLIB -> LrcLib.lyrics(query)
            LyricsSource.KUGOU -> KuGou.lyrics(query)
            LyricsSource.MEGALOBIZ -> Megalobiz.lyrics(query.uploadCleanedTitle, query.searchArtist)
            LyricsSource.GENIUS -> Genius.lyrics(query)
        }
        // An instrumental's "pure music, please enjoy" is no lyrics, whoever relays it.
        val nonInstrumental = found?.takeUnless(KuGou::isInstrumentalNotice) ?: return null
        if (isVideo || source == LyricsSource.YOUTUBE_TRANSCRIPT || source == LyricsSource.YOUTUBE_MUSIC) {
            return nonInstrumental
        }
        return nonInstrumental.takeIf { LyricsMatch.matchesLyricSpan(it, query.durationMs) }
    }

    /**
     * Whichever source won, its lines get the same last pass: the answering
     * vocal split off the lead so it can be drawn under it. Done here rather
     * than in each parser because most of them write it as a bracket and only
     * [TtmlLyrics] knows it structurally — [withBackgroundVocals] leaves that
     * one's own split alone.
     */
    private fun result(source: LyricsSource, lines: List<LyricLine>) =
        Result(source, lines.withBackgroundVocals())

    /**
     * Longest the lookup will wait to find out which recording this is.
     *
     * Short on purpose. Knowing the recording makes every match better, but not
     * knowing it only puts things back where they were a release ago, and a
     * lyrics panel sitting empty because one host is having a slow morning is a
     * worse failure than a fuzzy match.
     */
    private const val IDENTIFY_TIMEOUT_MS = 2_500L

    /**
     * The one request made before the race: which recording is this?
     *
     * Skipped entirely when the source that answers it is switched off, and
     * given up on rather than waited out — see [IDENTIFY_TIMEOUT_MS]. What it
     * finds is remembered, so a track pays for this once rather than once per
     * lookup, and the hit is handed back so [BiniLyrics] need not search twice.
     */
    private suspend fun identify(
        videoId: String,
        query: LyricsQuery,
        sequence: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ): BiniLyrics.Hit? {
        if (LyricsSource.BINI_LYRICS !in sequence || query.durationMs <= 0L) return null
        val hit = withTimeoutOrNull(IDENTIFY_TIMEOUT_MS) {
            runCatching { BiniLyrics.identify(query, prioritizeSyllableSync = prioritizeSyllableSync) }.getOrNull()
        }
        if (hit == null) return null
        remember(videoId, hit.isrc)
        return hit
    }

    /** How many recordings to keep in hand; see [isrcs]. */
    private const val REMEMBERED = 100

    /**
     * The recording behind a video id, once something has worked it out.
     *
     * Bounded, least-recently-used, and in memory only. This is a shortcut,
     * not a store: losing it costs one fuzzy match, which is what every lookup
     * did before any of this, and keeping it on disk would mean keeping a
     * wrong answer on disk too.
     */
    private val isrcs: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(REMEMBERED, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > REMEMBERED
        },
    )

    private fun remember(videoId: String, isrc: String?) {
        if (isrc.isNullOrBlank() || videoId.isEmpty()) return
        isrcs.put(videoId, isrc)
    }

    /**
     * Documents fetched during one lookup, by URL, so two sources after the
     * same file make one request between them. That is the ordinary case, not
     * an edge: [BiniLyrics]' search answers with an [LrcRed] URL, and [LrcRed],
     * handed the ISRC that search found, asks for exactly that URL too.
     *
     * Each download runs in the lookup's own scope rather than the asking
     * source's, so the source that started it losing the race doesn't take
     * the other one's copy down with it; [cancel] ends whatever is left.
     */
    private class SharedDocuments(private val scope: CoroutineScope) {
        private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

        suspend fun get(url: String): String? =
            inFlight.computeIfAbsent(url) { scope.async(Dispatchers.IO) { lyricsGet(url) } }.await()

        fun cancel() = inFlight.values.forEach { it.cancel() }
    }
}
