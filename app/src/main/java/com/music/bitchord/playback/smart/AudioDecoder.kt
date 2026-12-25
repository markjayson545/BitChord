/*
 * Modeled on Orchard's own AudioDecoder (https://github.com/SFG5453/Orchard),
 * scoped down to the platform MediaCodec path — Orchard prefers a native
 * libopus decode with the platform decoder as its documented fallback; this
 * only needs the fallback, since BitChord has no reason to carry a second
 * Opus decoder purely for background analysis.
 *
 * Copyright (C) 2026 Kushagra Singh
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.smart

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.music.bitchord.BuildConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Decodes a region of a cached track to mono float PCM, for [TrackAnalyzer].
 *
 * Only a region: a transition only ever reads the tail of the outgoing track
 * and the head of the incoming one, not either track in full, and decoding a
 * whole album's worth of audio to analyse thirty seconds of it would cost
 * battery for nothing.
 *
 * Everything here is best-effort. A codec that will not configure, a
 * container Android cannot parse, a region past the end — all return null,
 * and the caller falls back to no analysis, which the transition policy
 * already handles as its bottom rung.
 */
object AudioDecoder {

    private const val TAG = "BitChordAudioDecoder"
    private const val TIMEOUT_US = 10_000L
    private const val PRE_ROLL_US = 150_000L
    internal const val PCM_ENCODING_24BIT_PACKED = 21
    internal const val PCM_ENCODING_32BIT = 22

    /** Decoded mono PCM at the container's own sample rate; the caller resamples. */
    data class Pcm(val samples: FloatArray, val sampleRate: Double)

    /**
     * Decoded planar stereo PCM at the container's own sample rate.
     *
     * Planar rather than interleaved because the only consumer is the vocal
     * front end, which wants one array per channel; a mono source is widened
     * by sharing the same samples on both sides, which is what the model was
     * trained to see for centre-panned material anyway.
     */
    data class StereoPcm(val left: FloatArray, val right: FloatArray, val sampleRate: Double)

    /**
     * Reads the audio duration a fully-cached container advertises, without
     * decoding it. Queue metadata isn't always trustworthy, so this is the
     * fallback [TrackAnalyzer] reaches for when a track's own duration is
     * missing or non-finite.
     */
    fun containerDurationSeconds(source: MediaDataSource): Double? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(source)
            (0 until extractor.trackCount)
                .mapNotNull { index ->
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: return@mapNotNull null
                    if (!mime.startsWith("audio/") || !format.containsKey(MediaFormat.KEY_DURATION)) {
                        return@mapNotNull null
                    }
                    format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }?.div(1_000_000.0)
                }
                .maxOrNull()
                ?.takeIf { it.isFinite() && it > 0 }
        } catch (error: Exception) {
            Log.w(TAG, "Could not read duration from cached media", error)
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Decodes [startSeconds] to [endSeconds] of [source], downmixed to mono at
     * the container's native rate.
     *
     * The extractor seeks to the closest sync sample at or before the
     * requested start, so a little more audio than asked for may come back at
     * the front; the caller is given the real start via the returned offset
     * so frame indices still map to true track times.
     *
     * [abort] is polled once per pass of the decode loop; answering true
     * abandons the decode as if it had failed. A whole-track decode is the
     * longest single thing analysis does, and it holds tens of megabytes of
     * PCM while it runs, so the caller that no longer wants the answer wants
     * it stopped rather than merely ignored.
     */
    fun decodeRegion(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
    ): Pair<Pcm, Double>? {
        val chunks = ArrayList<FloatArray>()
        val decoded = decodeRaw(source, startSeconds, endSeconds, abort) { buffer, info, channels, _, pcmEncoding, skipFrames ->
            val chunk = decodeMonoSamples(buffer, info.offset, info.size, channels, pcmEncoding, skipFrames)
            if (chunk.isNotEmpty()) chunks += chunk
        } ?: return null
        return Pcm(flatten(chunks), decoded.first) to decoded.second
    }

    /**
     * As [decodeRegion], but keeping the two channels apart.
     *
     * Only the vocal front end needs this: open-unmix was trained on stereo,
     * and handing it a duplicated mono mix throws away the very stereo
     * information it uses to tell a centred vocal from the instruments
     * around it.
     */
    fun decodeRegionStereo(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
    ): Pair<StereoPcm, Double>? {
        val left = ArrayList<FloatArray>()
        val right = ArrayList<FloatArray>()
        val decoded = decodeRaw(source, startSeconds, endSeconds, abort) { buffer, info, channels, _, pcmEncoding, skipFrames ->
            val (l, r) = decodeStereoSamples(buffer, info.offset, info.size, channels, pcmEncoding, skipFrames)
            if (l.isNotEmpty()) {
                left += l
                right += r
            }
        } ?: return null
        return StereoPcm(flatten(left), flatten(right), decoded.first) to decoded.second
    }

    /**
     * As [decodeRegion], but handing each decoded mono chunk to [onChunk] instead
     * of keeping it, so a caller that only reduces the audio never holds the
     * region. Returns the output rate paired with the region's real start.
     */
    fun streamRegion(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
        onChunk: (samples: FloatArray, atSeconds: Double, sampleRate: Int) -> Unit,
    ): Pair<Double, Double>? =
        decodeRaw(source, startSeconds, endSeconds, abort) { buffer, info, channels, rate, pcmEncoding, skipFrames ->
            val chunk = decodeMonoSamples(buffer, info.offset, info.size, channels, pcmEncoding, skipFrames)
            if (chunk.isNotEmpty()) {
                val offsetUs = if (skipFrames > 0 && rate > 0) skipFrames * 1_000_000L / rate else 0L
                onChunk(chunk, (info.presentationTimeUs + offsetUs) / 1_000_000.0, rate)
            }
        }

    /**
     * Reusable sequential stereo decoder session. Avoids re-opening [MediaExtractor]
     * and [MediaCodec] and re-seeking from the start of a stream for every consecutive
     * Karaoke window.
     */
    class StereoSession private constructor(
        private val source: MediaDataSource,
        private val extractor: MediaExtractor,
        private val codec: MediaCodec,
        initialRate: Int,
        initialChannels: Int,
        initialPcmEncoding: Int,
    ) : java.io.Closeable {
        var sampleRate: Int = initialRate
            private set
        var channels: Int = initialChannels
            private set
        var pcmEncoding: Int = initialPcmEncoding
            private set
        var hitEof: Boolean = false
            private set

        private val bufferInfo = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false
        private var closed = false
        private var hasEmittedAny = false

        fun readUntil(
            startSeconds: Double,
            endSeconds: Double,
            abort: () -> Boolean = { false },
        ): Pair<StereoPcm, Double>? {
            if (closed || outputDone || endSeconds <= startSeconds) return null
            val startUs = (startSeconds * 1_000_000).toLong()
            val endUs = (endSeconds * 1_000_000).toLong()
            val left = ArrayList<FloatArray>()
            val right = ArrayList<FloatArray>()
            var actualStartSeconds = -1.0
            var sawFirstKept = false

            try {
                while (!outputDone) {
                    if (abort()) return null
                    var progressed = false
                    while (!inputDone) {
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleTimeUs in 0..Long.MAX_VALUE && sampleTimeUs > endUs + PRE_ROLL_US) {
                            break
                        }
                        val inputIndex = codec.dequeueInputBuffer(0L)
                        if (inputIndex < 0) break
                        val inputBuffer = codec.getInputBuffer(inputIndex) ?: break
                        progressed = true
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                            extractor.advance()
                        }
                    }

                    var timeout = if (progressed) 0L else TIMEOUT_US
                    var reachedEnd = false
                    while (!outputDone) {
                        val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeout)
                        if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        timeout = 0L
                        when (outputIndex) {
                            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val newFormat = codec.outputFormat
                                sampleRate = newFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: sampleRate
                                channels = newFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: channels
                                pcmEncoding = newFormat.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: pcmEncoding
                            }
                            MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                            else -> if (outputIndex >= 0) {
                                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                    outputDone = true
                                    hitEof = true
                                }
                                if (bufferInfo.size > 0) {
                                    val skipFrames = if (!sawFirstKept && !hasEmittedAny && bufferInfo.presentationTimeUs < startUs) {
                                        val safeCh = max(1, channels)
                                        val bpp = bytesPerSample(pcmEncoding)
                                        val totalFrames = bufferInfo.size / (safeCh * bpp)
                                        val toSkip = if (sampleRate > 0) {
                                            (((startUs - bufferInfo.presentationTimeUs) * sampleRate) / 1_000_000L).toInt()
                                        } else {
                                            0
                                        }
                                        if (toSkip >= totalFrames) {
                                            codec.releaseOutputBuffer(outputIndex, false)
                                            continue
                                        }
                                        toSkip.coerceAtLeast(0)
                                    } else {
                                        0
                                    }
                                    codec.getOutputBuffer(outputIndex)?.let { output ->
                                        val (l, r) = decodeStereoSamples(
                                            buffer = output,
                                            offset = bufferInfo.offset,
                                            size = bufferInfo.size,
                                            channels = channels,
                                            pcmEncoding = pcmEncoding,
                                            skipFrames = skipFrames,
                                        )
                                        if (l.isNotEmpty()) {
                                            if (!sawFirstKept) {
                                                val offsetSec = if (sampleRate > 0) skipFrames.toDouble() / sampleRate else 0.0
                                                actualStartSeconds = bufferInfo.presentationTimeUs / 1_000_000.0 + offsetSec
                                                sawFirstKept = true
                                                hasEmittedAny = true
                                            }
                                            left += l
                                            right += r
                                        }
                                    }
                                    val frameEndUs = if (sampleRate > 0) {
                                        val safeCh = max(1, channels)
                                        val framesInBuf = bufferInfo.size / (safeCh * bytesPerSample(pcmEncoding))
                                        bufferInfo.presentationTimeUs + (framesInBuf * 1_000_000L) / sampleRate
                                    } else {
                                        bufferInfo.presentationTimeUs
                                    }
                                    if (frameEndUs >= endUs) {
                                        reachedEnd = true
                                    }
                                }
                                codec.releaseOutputBuffer(outputIndex, false)
                                if (reachedEnd) break
                            }
                        }
                    }
                    if (reachedEnd) break
                }

                if (!sawFirstKept || sampleRate <= 0 || left.isEmpty()) return null
                return StereoPcm(flatten(left), flatten(right), sampleRate.toDouble()) to actualStartSeconds
            } catch (error: Exception) {
                Log.w(TAG, "StereoSession readUntil failed", error)
                hitEof = true
                return null
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
            runCatching { source.close() }
        }

        companion object {
            fun open(source: MediaDataSource, startSeconds: Double): StereoSession? {
                val extractor = MediaExtractor()
                var codec: MediaCodec? = null
                return try {
                    val t0 = System.currentTimeMillis()
                    extractor.setDataSource(source)
                    val tSetDs = System.currentTimeMillis()
                    val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                        extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: return null.also {
                        runCatching { extractor.release() }
                        runCatching { source.close() }
                    }
                    extractor.selectTrack(trackIndex)
                    val format = extractor.getTrackFormat(trackIndex)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: return null.also {
                        runCatching { extractor.release() }
                        runCatching { source.close() }
                    }
                    val startUs = (startSeconds * 1_000_000).toLong().coerceAtLeast(0L)
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val tSeek = System.currentTimeMillis()
                    val afterSeekUs = extractor.sampleTime
                    skipPreRollPackets(extractor, startUs)
                    val tSkip = System.currentTimeMillis()
                    val afterSkipUs = extractor.sampleTime

                    codec = runCatching { MediaCodec.createDecoderByType(mime) }
                        .onFailure { Log.w(TAG, "No decoder for $mime", it) }
                        .getOrNull() ?: return null.also {
                            runCatching { extractor.release() }
                            runCatching { source.close() }
                        }
                    codec.configure(format, null, null, 0)
                    codec.start()
                    if (BuildConfig.DEBUG) {
                        Log.d(
                            TAG,
                            "StereoSession.open mime=$mime start=${"%.2f".format(startSeconds)}s " +
                                "setDs=${tSetDs - t0}ms seek=${tSeek - tSetDs}ms(at=${afterSeekUs / 1000}ms) " +
                                "skip=${tSkip - tSeek}ms(at=${afterSkipUs / 1000}ms) " +
                                "codec=${System.currentTimeMillis() - tSkip}ms",
                        )
                    }

                    StereoSession(
                        source = source,
                        extractor = extractor,
                        codec = codec,
                        initialRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 0,
                        initialChannels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1,
                        initialPcmEncoding = format.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT,
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "StereoSession open failed", error)
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    runCatching { extractor.release() }
                    runCatching { source.close() }
                    null
                }
            }
        }
    }

    /** Concatenates the decoded chunks into one contiguous buffer. */
    private fun flatten(chunks: List<FloatArray>): FloatArray {
        val samples = FloatArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(samples, offset)
            offset += chunk.size
        }
        return samples
    }

    /**
     * Runs the decode loop, handing each output buffer to [onBuffer], and
     * returns the output sample rate paired with the region's real start.
     *
     * Shared by the mono and stereo entry points so there is one dequeue loop
     * to get right rather than two that can drift apart; all that differs
     * between them is how a buffer is reduced, which is what [onBuffer] owns.
     */
    private fun skipPreRollPackets(extractor: MediaExtractor, startUs: Long) {
        if (startUs <= PRE_ROLL_US) return
        val preRollTargetUs = (startUs - PRE_ROLL_US).coerceAtLeast(0L)
        while (true) {
            val sampleTimeUs = extractor.sampleTime
            if (sampleTimeUs < 0 || sampleTimeUs >= preRollTargetUs) break
            if (!extractor.advance()) break
        }
    }

    private fun decodeRaw(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean,
        onBuffer: (ByteBuffer, MediaCodec.BufferInfo, Int, Int, Int, Int) -> Unit,
    ): Pair<Double, Double>? {
        if (endSeconds <= startSeconds) return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null

            val startUs = (startSeconds * 1_000_000).toLong().coerceAtLeast(0L)
            val endUs = (endSeconds * 1_000_000).toLong()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            skipPreRollPackets(extractor, startUs)

            codec = runCatching { MediaCodec.createDecoderByType(mime) }
                .onFailure { Log.w(TAG, "No decoder for $mime", it) }
                .getOrNull() ?: return null
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var outputChannels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1
            var outputRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 0
            var outputPcmEncoding = format.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT
            var actualStartSeconds = -1.0
            var sawFirstSample = false
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (abort()) return null
                var progressed = false
                while (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(0L)
                    if (inputIndex < 0) break
                    val inputBuffer = codec.getInputBuffer(inputIndex) ?: break
                    progressed = true
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleSize < 0 || (sampleTimeUs in 0..Long.MAX_VALUE && sampleTimeUs > endUs)) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                        extractor.advance()
                    }
                }

                var timeout = if (progressed) 0L else TIMEOUT_US
                while (!outputDone) {
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeout)
                    if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    timeout = 0L
                    when (outputIndex) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = codec.outputFormat
                            outputRate = newFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: outputRate
                            outputChannels = newFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: outputChannels
                            outputPcmEncoding = newFormat.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: outputPcmEncoding
                        }
                        MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                        else -> if (outputIndex >= 0) {
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                            if (bufferInfo.size > 0) {
                                val skipFrames = if (!sawFirstSample && bufferInfo.presentationTimeUs < startUs) {
                                    val safeCh = max(1, outputChannels)
                                    val bpp = bytesPerSample(outputPcmEncoding)
                                    val totalFrames = bufferInfo.size / (safeCh * bpp)
                                    val toSkip = if (outputRate > 0) {
                                        (((startUs - bufferInfo.presentationTimeUs) * outputRate) / 1_000_000L).toInt()
                                    } else {
                                        0
                                    }
                                    if (toSkip >= totalFrames) {
                                        codec.releaseOutputBuffer(outputIndex, false)
                                        continue
                                    }
                                    toSkip.coerceAtLeast(0)
                                } else {
                                    0
                                }
                                if (!sawFirstSample) {
                                    val offsetSec = if (outputRate > 0) skipFrames.toDouble() / outputRate else 0.0
                                    actualStartSeconds = bufferInfo.presentationTimeUs / 1_000_000.0 + offsetSec
                                    sawFirstSample = true
                                }
                                codec.getOutputBuffer(outputIndex)?.let { output ->
                                    onBuffer(output, bufferInfo, outputChannels, outputRate, outputPcmEncoding, skipFrames)
                                }
                                if (bufferInfo.presentationTimeUs > endUs) outputDone = true
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            if (!sawFirstSample || outputRate <= 0) return null
            return outputRate.toDouble() to actualStartSeconds
        } catch (error: Exception) {
            Log.w(TAG, "Region decode failed", error)
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    internal fun bytesPerSample(pcmEncoding: Int): Int = when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_FLOAT, PCM_ENCODING_32BIT -> 4
        PCM_ENCODING_24BIT_PACKED -> 3
        else -> 2
    }

    private fun readSample(buffer: ByteBuffer, byteIndex: Int, pcmEncoding: Int): Float = when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> buffer.getFloat(byteIndex).coerceIn(-1f, 1f)
        PCM_ENCODING_32BIT -> buffer.getInt(byteIndex) / 2147483648f
        PCM_ENCODING_24BIT_PACKED -> {
            val b0 = buffer.get(byteIndex).toInt() and 0xFF
            val b1 = buffer.get(byteIndex + 1).toInt() and 0xFF
            val b2 = buffer.get(byteIndex + 2).toInt() // sign-extended
            ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
        }
        else -> buffer.getShort(byteIndex) / 32768f
    }

    internal fun decodeMonoSamples(
        buffer: ByteBuffer,
        offset: Int,
        size: Int,
        channels: Int,
        pcmEncoding: Int,
        skipFrames: Int = 0,
    ): FloatArray {
        val safeChannels = max(1, channels)
        val bpp = bytesPerSample(pcmEncoding)
        val bytesPerFrame = safeChannels * bpp
        val totalFrames = size / bytesPerFrame
        val keptFrames = (totalFrames - skipFrames).coerceAtLeast(0)
        if (keptFrames == 0) return FloatArray(0)
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val mono = FloatArray(keptFrames)
        var base = offset + skipFrames * bytesPerFrame
        for (i in 0 until keptFrames) {
            var sum = 0f
            for (ch in 0 until safeChannels) {
                sum += readSample(dup, base + ch * bpp, pcmEncoding)
            }
            mono[i] = sum / safeChannels
            base += bytesPerFrame
        }
        return mono
    }

    internal fun decodeStereoSamples(
        buffer: ByteBuffer,
        offset: Int,
        size: Int,
        channels: Int,
        pcmEncoding: Int,
        skipFrames: Int = 0,
    ): Pair<FloatArray, FloatArray> {
        val safeChannels = max(1, channels)
        val bpp = bytesPerSample(pcmEncoding)
        val bytesPerFrame = safeChannels * bpp
        val totalFrames = size / bytesPerFrame
        val keptFrames = (totalFrames - skipFrames).coerceAtLeast(0)
        if (keptFrames == 0) return FloatArray(0) to FloatArray(0)
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val left = FloatArray(keptFrames)
        val right = FloatArray(keptFrames)
        var base = offset + skipFrames * bytesPerFrame
        for (i in 0 until keptFrames) {
            val l = readSample(dup, base, pcmEncoding)
            left[i] = l
            right[i] = if (safeChannels > 1) readSample(dup, base + bpp, pcmEncoding) else l
            base += bytesPerFrame
        }
        return left to right
    }

    private fun MediaFormat.intOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null
}
