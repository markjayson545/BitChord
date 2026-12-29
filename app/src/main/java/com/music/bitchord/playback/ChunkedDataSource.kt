package com.music.bitchord.playback

import android.net.Uri
import android.util.Log
import com.music.bitchord.data.TrackLog
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.music.bitchord.data.innertube.PlayerClient
import com.music.bitchord.data.innertube.StreamResolver
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fetches a stream as a run of bounded ranges instead of one open-ended read.
 *
 * googlevideo paces a continuous response down to roughly playback speed:
 * ask for a whole track in one request and it arrives at about 15kB/s, barely
 * ahead of the rate it is being consumed at. Ask for the same bytes as bounded
 * ranges and each one is served at line rate — measured on the same track,
 * over the same connection, seconds apart:
 *
 * ```
 *   GET (unbounded)               15.5 kB/s
 *   Range: bytes=0-2097151         5.7 MB/s
 * ```
 *
 * That is the difference between a player that can build a buffer and one that
 * can only just keep up, and it is why a stall never recovers into a cushion:
 * there is no spare bandwidth to catch up with.
 *
 * [AudioCache] already fetches this way — it is why read-ahead can put a whole
 * track on disk in the time between songs. This puts the player's own reads on
 * the same footing, which matters for the track being listened to right now:
 * read-ahead deliberately never touches it (Media3 locks a cache entry to one
 * writer), so without this it is the one track that always streams throttled.
 *
 * Transparent to everything above it. [CacheDataSource][androidx.media3.datasource.cache.CacheDataSource]
 * sees one continuous stream of the length it asked for. Bounded requests are
 * split too, so no caller can exceed [PlayerClient.rangeBytesFor].
 */
@UnstableApi
class ChunkedDataSource(
    private val upstream: DataSource,
    private val chunkBytes: Long,
    private val initialChunkBytes: Long = chunkBytes,
    private val prefetchUpstreamFactory: DataSource.Factory? = null,
) : DataSource {

    private class PrefetchedChunk(
        val startPosition: Long,
        val data: ByteArray,
        val length: Int,
        val error: Exception?,
    )

    private class PendingPrefetch(
        val startPosition: Long,
        val length: Long,
        val future: Future<PrefetchedChunk>,
    )

    private var baseSpec: DataSpec? = null
    private var position = 0L
    private var bytesRemaining = 0L
    private var chunkRemaining = 0L
    private var chunkOpen = false
    private var rangeBytes = chunkBytes
    private var isFirstChunk = true
    private var openEndPosition = 0L

    private var prefetchedBuffer: ByteArray? = null
    private var prefetchedOffset = 0
    private var prefetchedLength = 0
    private val pendingPrefetches = ArrayDeque<PendingPrefetch>()
    private var nextPrefetchPosition = -1L
    private var prefetchCancelled = AtomicBoolean(false)

    /** Set when the request can't be improved on, and is simply forwarded. */
    private var passthrough = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    /**
     * The total size has to be known up front, or there is no way to say where
     * the last range ends. Every progressive googlevideo URL carries it as
     * `clen`, which costs nothing to read; anything else is forwarded as-is.
     */
    override fun open(dataSpec: DataSpec): Long {
        cancelPrefetch()
        prefetchCancelled = AtomicBoolean(false)
        baseSpec = dataSpec
        position = dataSpec.position

        val total = dataSpec.uri.getQueryParameter("clen")?.toLongOrNull()
        if (total == null) {
            passthrough = true
            chunkOpen = true
            // Reported, not just thrown. Nothing but googlevideo carries `clen`,
            // so every module stream comes through this branch — and this was
            // the one open in the app whose refusal was neither logged nor
            // handed anywhere. A dead Tidal URL surfaced as a bare
            // ExoPlaybackException with not one line naming the server that
            // produced it or the status it produced.
            try {
                return upstream.open(dataSpec)
            } catch (e: Exception) {
                if (e !is InterruptedIOException) {
                    // `host` is null exactly when the URL was too broken to
                    // parse, which is the case most in need of naming — so fall
                    // back to the string itself rather than logging "null".
                    val who = dataSpec.uri.host ?: dataSpec.uri.toString().take(120)
                    TrackLog.w(TAG, "$who refused the stream: ${e.message}")
                    report(dataSpec, e)
                }
                throw e
            }
        }

        passthrough = false
        isFirstChunk = true
        val end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            total
        } else {
            minOf(total, position + dataSpec.length)
        }
        openEndPosition = end
        bytesRemaining = (end - position).coerceAtLeast(0L)
        rangeBytes = minOf(chunkBytes, PlayerClient.rangeBytesFor(dataSpec.uri.toString()))
        if (bytesRemaining > 0) openChunk()
        return bytesRemaining
    }

    private fun openChunk() {
        val targetChunk = if (isFirstChunk && position == 0L) initialChunkBytes else rangeBytes
        isFirstChunk = false
        val length = minOf(targetChunk, bytesRemaining)
        val spec = requireNotNull(baseSpec).buildUpon()
            .setPosition(position)
            .setLength(length)
            .build()
        try {
            upstream.open(spec)
        } catch (e: Exception) {
            // Which client minted the URL is the first thing worth knowing when
            // a range is refused, and it isn't recoverable from anywhere else by
            // the time this surfaces as a playback error. A cancelled read-ahead
            // arrives here too and means nothing — see [AudioCache.prefetchQueue].
            if (e !is InterruptedIOException) {
                TrackLog.w(
                    TAG,
                    "range $position-${position + length - 1} refused for " +
                        "${spec.uri.getQueryParameter("c")}: ${e.message}",
                )
                // This is the only place a refusal of the *real* fetch is seen.
                // Left here it is just a failed track; handed back, it is the
                // one piece of evidence that retiring the client rests on.
                report(spec, e)
            }
            throw e
        }
        chunkRemaining = length
        chunkOpen = true
        val afterChunk = position + length
        if (nextPrefetchPosition < afterChunk) {
            nextPrefetchPosition = afterChunk
        }
        fillPrefetchQueue()
    }

    private fun fillPrefetchQueue() {
        val factory = prefetchUpstreamFactory ?: return
        val specTemplate = baseSpec ?: return
        while (pendingPrefetches.size < PREFETCH_SLOTS && nextPrefetchPosition in 0L until openEndPosition) {
            val nextLen = minOf(rangeBytes, openEndPosition - nextPrefetchPosition)
            if (nextLen <= 0L || nextLen > MAX_PREFETCH_BYTES) break
            val queuedBytes = pendingPrefetches.sumOf { it.length }
            if (pendingPrefetches.isNotEmpty() && queuedBytes + nextLen > MAX_TOTAL_PREFETCH_BYTES) break
            val cancelToken = prefetchCancelled
            val startPos = nextPrefetchPosition
            val spec = specTemplate.buildUpon()
                .setPosition(startPos)
                .setLength(nextLen)
                .build()
            val future = chunkPrefetchExecutor.submit<PrefetchedChunk> {
                if (cancelToken.get() || Thread.currentThread().isInterrupted) {
                    return@submit PrefetchedChunk(startPos, EMPTY_BYTES, 0, InterruptedIOException("cancelled"))
                }
                var ds: DataSource? = null
                try {
                    ds = factory.createDataSource()
                    ds.open(spec)
                    val buf = ByteArray(nextLen.toInt())
                    var filled = 0
                    while (filled < buf.size) {
                        if (cancelToken.get() || Thread.currentThread().isInterrupted) {
                            return@submit PrefetchedChunk(startPos, EMPTY_BYTES, 0, InterruptedIOException("cancelled"))
                        }
                        val n = ds.read(buf, filled, buf.size - filled)
                        if (n == C.RESULT_END_OF_INPUT) break
                        if (n > 0) filled += n
                    }
                    PrefetchedChunk(startPos, buf, filled, null)
                } catch (e: Exception) {
                    PrefetchedChunk(startPos, EMPTY_BYTES, 0, e)
                } finally {
                    runCatching { ds?.close() }
                }
            }
            pendingPrefetches.addLast(PendingPrefetch(startPos, nextLen, future))
            nextPrefetchPosition += nextLen
        }
    }

    /**
     * Hands a refusal back to whoever minted the URL that was refused.
     *
     * [StreamResolver] sorts out whether the URL was one of its own — see
     * [StreamResolver.onPlaybackRefused]. Anything that isn't a refusal, or
     * isn't from a client it models, costs nothing here.
     */
    private fun report(spec: DataSpec, e: Exception) {
        if (e is HttpDataSource.InvalidResponseCodeException) {
            StreamResolver.onPlaybackRefused(spec.uri.toString(), e.responseCode)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (passthrough) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        // A range that ends early is re-opened for the part that didn't
        // arrive, which is also how the step to the next range happens. The
        // attempt limit is what stops a server that has decided to send
        // nothing from spinning here forever.
        repeat(MAX_EMPTY_RANGES) {
            val cached = prefetchedBuffer
            if (cached != null && prefetchedOffset < prefetchedLength) {
                return copyFromPrefetched(cached, buffer, offset, length)
            }
            if (chunkRemaining == 0L) {
                closeChunk()
                while (pendingPrefetches.isNotEmpty() && pendingPrefetches.first().startPosition < position) {
                    pendingPrefetches.removeFirst().future.cancel(true)
                }
                val head = pendingPrefetches.firstOrNull()
                if (head != null && head.startPosition == position) {
                    pendingPrefetches.removeFirst()
                    val result = try {
                        head.future.get()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("chunk prefetch interrupted")
                    } catch (_: Exception) {
                        null
                    }
                    if (result != null && result.error == null && result.length > 0) {
                        prefetchedBuffer = result.data
                        prefetchedOffset = 0
                        prefetchedLength = result.length
                        chunkRemaining = result.length.toLong()
                        fillPrefetchQueue()
                        return copyFromPrefetched(result.data, buffer, offset, length)
                    }
                    // On error, clear the queue and fall back to synchronous openChunk()
                    // so HTTP refusal/error reporting behaves identically.
                    cancelPrefetch()
                    prefetchCancelled = AtomicBoolean(false)
                }
                openChunk()
            }
            val read = upstream.read(buffer, offset, minOf(length.toLong(), chunkRemaining).toInt())
            if (read != C.RESULT_END_OF_INPUT) {
                position += read
                chunkRemaining -= read
                bytesRemaining -= read
                return read
            }
            chunkRemaining = 0L
        }
        return C.RESULT_END_OF_INPUT
    }

    private fun copyFromPrefetched(cached: ByteArray, dest: ByteArray, offset: Int, length: Int): Int {
        val toCopy = minOf(
            length,
            prefetchedLength - prefetchedOffset,
            bytesRemaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        System.arraycopy(cached, prefetchedOffset, dest, offset, toCopy)
        prefetchedOffset += toCopy
        position += toCopy
        chunkRemaining -= toCopy
        bytesRemaining -= toCopy
        if (prefetchedOffset >= prefetchedLength) {
            prefetchedBuffer = null
            prefetchedOffset = 0
            prefetchedLength = 0
            chunkRemaining = 0L
        }
        return toCopy
    }

    private fun cancelPrefetch() {
        prefetchCancelled.set(true)
        while (pendingPrefetches.isNotEmpty()) {
            pendingPrefetches.removeFirst().future.cancel(true)
        }
        nextPrefetchPosition = -1L
        prefetchedBuffer = null
        prefetchedOffset = 0
        prefetchedLength = 0
    }

    private fun closeChunk() {
        if (chunkOpen) {
            upstream.close()
            chunkOpen = false
        }
    }

    override fun getUri(): Uri? = upstream.uri ?: baseSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        cancelPrefetch()
        closeChunk()
        baseSpec = null
        bytesRemaining = 0L
        chunkRemaining = 0L
    }

    private companion object {
        const val TAG = "BitChord"

        /** Enough to ride out a truncated range, not enough to hang on a dead one. */
        const val MAX_EMPTY_RANGES = 3

        /** Number of concurrent read-ahead chunks kept in flight. */
        const val PREFETCH_SLOTS = 2

        /** Hard memory cap per prefetched chunk slot (2 MB). */
        const val MAX_PREFETCH_BYTES = 2L * 1024 * 1024

        /** Hard total RAM cap across all queued prefetch slots (2 MB). */
        const val MAX_TOTAL_PREFETCH_BYTES = 2L * 1024 * 1024

        val EMPTY_BYTES = ByteArray(0)
        val prefetchThreadId = AtomicInteger(0)
        val chunkPrefetchExecutor = Executors.newFixedThreadPool(3) { runnable ->
            Thread(runnable, "bitchord-chunk-prefetch-${prefetchThreadId.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    }

    /** Wraps [upstream]'s sources so everything opened through it is ranged. */
    class Factory(
        private val upstream: DataSource.Factory,
        private val chunkBytes: Long,
        private val initialChunkBytes: Long = chunkBytes,
        /**
         * Optional factory creating an independent [DataSource] per prefetched
         * chunk (1-slot read-ahead). Must produce thread-safe separate instances.
         */
        private val prefetchUpstreamFactory: DataSource.Factory? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedDataSource(
                upstream.createDataSource(),
                chunkBytes,
                initialChunkBytes,
                prefetchUpstreamFactory,
            )
    }
}
