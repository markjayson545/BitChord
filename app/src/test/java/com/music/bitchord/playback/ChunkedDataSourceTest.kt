package com.music.bitchord.playback

import android.net.TestUri
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ChunkedDataSourceTest {

    private class FakeRangeDataSource(
        private val payload: ByteArray,
        private val openedRanges: CopyOnWriteArrayList<LongRange> = CopyOnWriteArrayList(),
        private val failOpen: Boolean = false,
        private val delayMsPerRead: Long = 0L,
    ) : DataSource {
        private var pos = 0
        private var remaining = 0
        private var currentUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            if (failOpen) throw IOException("simulated prefetch error")
            val start = dataSpec.position.toInt()
            val len = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                payload.size - start
            } else {
                minOf(dataSpec.length.toInt(), payload.size - start)
            }
            openedRanges += start.toLong() until (start + len).toLong()
            pos = start
            remaining = len.coerceAtLeast(0)
            currentUri = dataSpec.uri
            return remaining.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            if (delayMsPerRead > 0L) Thread.sleep(delayMsPerRead)
            val count = minOf(length, remaining)
            System.arraycopy(payload, pos, buffer, offset, count)
            pos += count
            remaining -= count
            return count
        }

        override fun getUri(): Uri? = currentUri

        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

        override fun close() {
            remaining = 0
        }
    }

    private fun readAll(ds: DataSource, stepSize: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(stepSize)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun sequentialMultiChunkReadWithPrefetchMatchesPayloadAndPipelinesChunks() {
        val payload = ByteArray(1024 * 10) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val syncOpens = CopyOnWriteArrayList<LongRange>()
        val prefetchOpens = CopyOnWriteArrayList<LongRange>()
        val prefetchFactoryCalls = AtomicInteger(0)

        val ds = ChunkedDataSource(
            upstream = FakeRangeDataSource(payload, syncOpens),
            chunkBytes = 2048L,
            initialChunkBytes = 1024L,
            prefetchUpstreamFactory = DataSource.Factory {
                prefetchFactoryCalls.incrementAndGet()
                FakeRangeDataSource(payload, prefetchOpens)
            },
        )
        val uri = TestUri("https://example.test/videoplayback?clen=${payload.size}")
        val opened = ds.open(DataSpec(uri))
        assertEquals(payload.size.toLong(), opened)

        val actual = readAll(ds, stepSize = 333)
        ds.close()

        assertArrayEquals(payload, actual)
        // Chunk 0 (0..1024) opened synchronously; subsequent chunks served from prefetch.
        assertEquals(1, syncOpens.size)
        assertEquals(0L until 1024L, syncOpens.first())
        assertTrue("Expected prefetched chunks across boundaries, got $prefetchOpens", prefetchOpens.size >= 4)
        assertEquals(prefetchOpens.size, prefetchFactoryCalls.get())
    }

    @Test
    fun closeAndReopenAtSeekOffsetCancelsStalePrefetchAndReturnsExactSlice() {
        val payload = ByteArray(16 * 1024) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val syncOpens = CopyOnWriteArrayList<LongRange>()
        val prefetchOpens = CopyOnWriteArrayList<LongRange>()

        val ds = ChunkedDataSource(
            upstream = FakeRangeDataSource(payload, syncOpens),
            chunkBytes = 2048L,
            initialChunkBytes = 1024L,
            prefetchUpstreamFactory = DataSource.Factory {
                FakeRangeDataSource(payload, prefetchOpens, delayMsPerRead = 25L)
            },
        )
        val uri = TestUri("https://example.test/videoplayback?clen=${payload.size}")

        ds.open(DataSpec(uri))
        val firstBuf = ByteArray(512)
        val firstRead = ds.read(firstBuf, 0, firstBuf.size)
        assertEquals(512, firstRead)
        assertArrayEquals(payload.copyOfRange(0, 512), firstBuf)

        // Close cancels stale prefetch for chunk starting at 1024, then seek to 9000.
        ds.close()
        val seekPos = 9000L
        val seekLen = 5000L
        ds.open(DataSpec.Builder().setUri(uri).setPosition(seekPos).setLength(seekLen).build())
        val actual = readAll(ds, stepSize = 700)
        ds.close()

        assertArrayEquals(payload.copyOfRange(seekPos.toInt(), (seekPos + seekLen).toInt()), actual)
    }

    @Test
    fun prefetchErrorFallsBackCleanlyToSynchronousOpen() {
        val payload = ByteArray(6 * 1024) { i -> ((i * 13 + 5) and 0xFF).toByte() }
        val syncOpens = CopyOnWriteArrayList<LongRange>()

        val ds = ChunkedDataSource(
            upstream = FakeRangeDataSource(payload, syncOpens),
            chunkBytes = 2048L,
            initialChunkBytes = 2048L,
            prefetchUpstreamFactory = DataSource.Factory {
                FakeRangeDataSource(payload, failOpen = true)
            },
        )
        val uri = TestUri("https://example.test/videoplayback?clen=${payload.size}")
        ds.open(DataSpec(uri))
        val actual = readAll(ds, stepSize = 500)
        ds.close()

        assertArrayEquals(payload, actual)
        assertEquals(3, syncOpens.size)
    }

    @Test
    fun twoPrefetchSlotsOpenConcurrentlyWhileChunkZeroIsStillOpen() {
        val payload = ByteArray(10 * 1024) { i -> ((i * 29 + 11) and 0xFF).toByte() }
        val syncOpens = CopyOnWriteArrayList<LongRange>()
        val prefetchOpens = CopyOnWriteArrayList<LongRange>()
        val twoStarted = CountDownLatch(2)
        val releasePrefetch = CountDownLatch(1)

        val ds = ChunkedDataSource(
            upstream = FakeRangeDataSource(payload, syncOpens),
            chunkBytes = 2048L,
            initialChunkBytes = 2048L,
            prefetchUpstreamFactory = DataSource.Factory {
                object : DataSource {
                    private val delegate = FakeRangeDataSource(payload, prefetchOpens)
                    override fun addTransferListener(transferListener: TransferListener) = Unit
                    override fun open(dataSpec: DataSpec): Long {
                        val len = delegate.open(dataSpec)
                        twoStarted.countDown()
                        return len
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        releasePrefetch.await(2, TimeUnit.SECONDS)
                        return delegate.read(buffer, offset, length)
                    }
                    override fun getUri(): Uri? = delegate.uri
                    override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
                    override fun close() = delegate.close()
                }
            },
        )
        val uri = TestUri("https://example.test/videoplayback?clen=${payload.size}")
        ds.open(DataSpec(uri))
        // Before reading past chunk 0, both chunk 1 (2048..4096) and chunk 2 (4096..6144) should be opened.
        assertTrue("Expected 2 concurrent prefetch slots, got $prefetchOpens", twoStarted.await(2, TimeUnit.SECONDS))
        assertTrue(prefetchOpens.contains(2048L until 4096L))
        assertTrue(prefetchOpens.contains(4096L until 6144L))

        releasePrefetch.countDown()
        val actual = readAll(ds, stepSize = 512)
        ds.close()
        assertArrayEquals(payload, actual)
        assertEquals(1, syncOpens.size)
    }
}
