package com.music.bitchord.playback.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Zero-FFT, zero-allocation 4-channel dual-stem mixdown AudioProcessor.
 *
 * Expects interleaved 4-channel PCM frames:
 *   - Ch 0, Ch 1: Instrumental (L, R)
 *   - Ch 2, Ch 3: Vocals (L, R)
 *
 * Outputs interleaved 2-channel stereo frames:
 *   outL = instL + vocL * appliedGain
 *   outR = instR + vocR * appliedGain
 *
 * Bypassed completely ([AudioProcessor.AudioFormat.NOT_SET]) whenever [active] is false
 * or input is not 4-channel audio, leaving ordinary stereo playback untouched.
 *
 * Per-sample gain smoothing eliminates zipper noise/clicks when stepping vocals with a TV remote.
 */
@UnstableApi
class DualStemMixProcessor : BaseAudioProcessor() {

    @Volatile var active: Boolean = false

    @Volatile var vocalGain: Float = DEFAULT_VOCAL_GAIN

    @Volatile var isMixing: Boolean = false
        private set

    private var appliedGain: Float = DEFAULT_VOCAL_GAIN

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!active || inputAudioFormat.channelCount != INPUT_CHANNELS) {
            isMixing = false
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_FLOAT && encoding != C.ENCODING_PCM_16BIT) {
            isMixing = false
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        isMixing = true
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, OUTPUT_CHANNELS, encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val pos = inputBuffer.position()
        val limit = inputBuffer.limit()
        val remaining = limit - pos
        if (remaining <= 0) return

        val encoding = inputAudioFormat.encoding
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val bytesPerInputFrame = INPUT_CHANNELS * bytesPerSample
        val frameCount = remaining / bytesPerInputFrame
        if (frameCount <= 0) {
            inputBuffer.position(limit)
            return
        }

        val outBytes = frameCount * OUTPUT_CHANNELS * bytesPerSample
        val outputBuffer = replaceOutputBuffer(outBytes)
        val target = vocalGain.coerceIn(0f, 1f)
        var g = appliedGain

        if (encoding == C.ENCODING_PCM_FLOAT) {
            var readOffset = pos
            for (i in 0 until frameCount) {
                g += (target - g) * SMOOTH_ALPHA
                val instL = inputBuffer.getFloat(readOffset)
                val instR = inputBuffer.getFloat(readOffset + 4)
                val vocL = inputBuffer.getFloat(readOffset + 8)
                val vocR = inputBuffer.getFloat(readOffset + 12)
                readOffset += bytesPerInputFrame

                val outL = (instL + vocL * g).coerceIn(-1f, 1f)
                val outR = (instR + vocR * g).coerceIn(-1f, 1f)
                outputBuffer.putFloat(outL)
                outputBuffer.putFloat(outR)
            }
        } else {
            var readOffset = pos
            for (i in 0 until frameCount) {
                g += (target - g) * SMOOTH_ALPHA
                val instL = inputBuffer.getShort(readOffset).toFloat()
                val instR = inputBuffer.getShort(readOffset + 2).toFloat()
                val vocL = inputBuffer.getShort(readOffset + 4).toFloat()
                val vocR = inputBuffer.getShort(readOffset + 6).toFloat()
                readOffset += bytesPerInputFrame

                val outL = (instL + vocL * g).coerceIn(PCM16_MIN, PCM16_MAX).toInt().toShort()
                val outR = (instR + vocR * g).coerceIn(PCM16_MIN, PCM16_MAX).toInt().toShort()
                outputBuffer.putShort(outL)
                outputBuffer.putShort(outR)
            }
        }

        appliedGain = g
        inputBuffer.position(pos + frameCount * bytesPerInputFrame)
        outputBuffer.flip()
    }

    override fun onFlush() {
        appliedGain = vocalGain.coerceIn(0f, 1f)
    }

    override fun onReset() {
        isMixing = false
        appliedGain = vocalGain.coerceIn(0f, 1f)
    }

    companion object {
        const val INPUT_CHANNELS: Int = 4
        const val OUTPUT_CHANNELS: Int = 2
        const val DEFAULT_VOCAL_GAIN: Float = 0.2f
        const val SMOOTH_ALPHA: Float = 0.002f
        private const val PCM16_MIN = -32768f
        private const val PCM16_MAX = 32767f
    }
}
