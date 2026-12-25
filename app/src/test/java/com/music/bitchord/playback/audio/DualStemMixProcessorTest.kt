package com.music.bitchord.playback.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DualStemMixProcessorTest {

    @Test
    fun `2-channel stereo is bypassed even when active`() {
        val proc = DualStemMixProcessor().apply { active = true }
        val out = proc.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, out)
        assertFalse(proc.isActive)
        assertFalse(proc.isMixing)
    }

    @Test
    fun `4-channel input is bypassed when inactive`() {
        val proc = DualStemMixProcessor().apply { active = false }
        val out = proc.configure(AudioProcessor.AudioFormat(48_000, 4, C.ENCODING_PCM_FLOAT))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, out)
        assertFalse(proc.isActive)
        assertFalse(proc.isMixing)
    }

    @Test
    fun `4-channel float mixdown at vocalGain 0 outputs instrumental only`() {
        val proc = DualStemMixProcessor().apply {
            active = true
            vocalGain = 0f
        }
        val outFmt = proc.configure(AudioProcessor.AudioFormat(48_000, 4, C.ENCODING_PCM_FLOAT))
        proc.flush()
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_FLOAT, outFmt.encoding)
        assertTrue(proc.isMixing)

        val frames = 4
        val input = ByteBuffer.allocateDirect(frames * 4 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            input.putFloat(0.25f) // instL
            input.putFloat(-0.5f) // instR
            input.putFloat(0.6f)  // vocL
            input.putFloat(-0.3f) // vocR
        }
        input.flip()

        proc.queueInput(input)
        val out = proc.output
        assertEquals(frames * 2 * 4, out.remaining())
        for (i in 0 until frames) {
            assertEquals(0.25f, out.getFloat(), 1e-5f)
            assertEquals(-0.5f, out.getFloat(), 1e-5f)
        }
    }

    @Test
    fun `4-channel float mixdown at vocalGain 1 sums and clamps`() {
        val proc = DualStemMixProcessor().apply {
            active = true
            vocalGain = 1f
        }
        proc.configure(AudioProcessor.AudioFormat(48_000, 4, C.ENCODING_PCM_FLOAT))
        proc.flush()

        val input = ByteBuffer.allocateDirect(2 * 4 * 4).order(ByteOrder.nativeOrder()).apply {
            // Frame 0: normal sum
            putFloat(0.3f); putFloat(-0.2f); putFloat(0.4f); putFloat(0.5f)
            // Frame 1: exceeds [-1, 1] -> clamped
            putFloat(0.8f); putFloat(-0.8f); putFloat(0.6f); putFloat(-0.6f)
            flip()
        }

        proc.queueInput(input)
        val out = proc.output
        assertEquals(0.7f, out.getFloat(), 1e-5f)
        assertEquals(0.3f, out.getFloat(), 1e-5f)
        assertEquals(1.0f, out.getFloat(), 1e-5f)
        assertEquals(-1.0f, out.getFloat(), 1e-5f)
    }

    @Test
    fun `4-channel pcm16 mixdown mixes and clamps correctly`() {
        val proc = DualStemMixProcessor().apply {
            active = true
            vocalGain = 0.5f
        }
        val outFmt = proc.configure(AudioProcessor.AudioFormat(48_000, 4, C.ENCODING_PCM_16BIT))
        proc.flush()
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)

        val input = ByteBuffer.allocateDirect(2 * 4 * 2).order(ByteOrder.nativeOrder()).apply {
            // Frame 0: inst=(1000, -1000), voc=(2000, 4000) -> (2000, 1000)
            putShort(1000); putShort(-1000); putShort(2000); putShort(4000)
            // Frame 1: overflow clamp
            putShort(30000); putShort(-30000); putShort(20000); putShort(-20000)
            flip()
        }

        proc.queueInput(input)
        val out = proc.output
        assertEquals(2000.toShort(), out.getShort())
        assertEquals(1000.toShort(), out.getShort())
        assertEquals(32767.toShort(), out.getShort())
        assertEquals((-32768).toShort(), out.getShort())
    }

    @Test
    fun `vocalGain change ramps smoothly per sample without instant jump`() {
        val proc = DualStemMixProcessor().apply {
            active = true
            vocalGain = 1.0f
        }
        proc.configure(AudioProcessor.AudioFormat(48_000, 4, C.ENCODING_PCM_FLOAT))
        proc.flush()

        // Step down to silence without flushing.
        proc.vocalGain = 0.0f
        val frames = 500
        val input = ByteBuffer.allocateDirect(frames * 4 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            input.putFloat(0f)   // instL
            input.putFloat(0f)   // instR
            input.putFloat(1f)   // vocL
            input.putFloat(1f)   // vocR
        }
        input.flip()

        proc.queueInput(input)
        val out = proc.output
        val firstL = out.getFloat(0)
        val midL = out.getFloat(250 * 8)
        val lastL = out.getFloat((frames - 1) * 8)

        assertTrue("Expected smooth start near 1.0, got $firstL", firstL in 0.99f..1.0f)
        assertTrue("Expected monotonic decrease, got first=$firstL mid=$midL last=$lastL", firstL > midL && midL > lastL)
        assertTrue("Expected gain still decaying after 500 samples, got $lastL", lastL > 0.1f)
    }
}
