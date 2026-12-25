package com.music.bitchord.playback.smart

import android.media.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioDecoderPcmTest {

    @Test
    fun `decodes 16-bit stereo PCM and slices leading skipFrames`() {
        val buf = ByteBuffer.allocate(4 * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        // frame 0..3: (L, R)
        buf.putShort(16384); buf.putShort(-16384)
        buf.putShort(8192); buf.putShort(-8192)
        buf.putShort(32767); buf.putShort(-32768)
        buf.putShort(0); buf.putShort(16384)

        val (left, right) = AudioDecoder.decodeStereoSamples(
            buffer = buf,
            offset = 0,
            size = buf.capacity(),
            channels = 2,
            pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
            skipFrames = 2,
        )
        assertEquals(2, left.size)
        assertEquals(2, right.size)
        assertEquals(32767f / 32768f, left[0], 1e-5f)
        assertEquals(-1f, right[0], 1e-5f)
        assertEquals(0f, left[1], 1e-5f)
        assertEquals(0.5f, right[1], 1e-5f)
    }

    @Test
    fun `decodes float32 stereo PCM and widens mono to both channels`() {
        val buf = ByteBuffer.allocate(2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putFloat(0.25f)
        buf.putFloat(-1.5f) // clamped to -1f

        val (left, right) = AudioDecoder.decodeStereoSamples(
            buffer = buf,
            offset = 0,
            size = buf.capacity(),
            channels = 1,
            pcmEncoding = AudioFormat.ENCODING_PCM_FLOAT,
        )
        assertEquals(2, left.size)
        assertEquals(0.25f, left[0], 1e-6f)
        assertEquals(0.25f, right[0], 1e-6f)
        assertEquals(-1f, left[1], 1e-6f)
        assertEquals(-1f, right[1], 1e-6f)
    }

    @Test
    fun `decodes 24-bit packed stereo PCM with sign extension`() {
        val buf = ByteBuffer.allocate(2 * 3).order(ByteOrder.LITTLE_ENDIAN)
        // +0x400000 = +0.5
        buf.put(0x00.toByte()); buf.put(0x00.toByte()); buf.put(0x40.toByte())
        // -0x400000 = 0xC00000 = -0.5
        buf.put(0x00.toByte()); buf.put(0x00.toByte()); buf.put(0xC0.toByte())

        val (left, right) = AudioDecoder.decodeStereoSamples(
            buffer = buf,
            offset = 0,
            size = buf.capacity(),
            channels = 2,
            pcmEncoding = AudioDecoder.PCM_ENCODING_24BIT_PACKED,
        )
        assertEquals(1, left.size)
        assertEquals(0.5f, left[0], 1e-5f)
        assertEquals(-0.5f, right[0], 1e-5f)
    }

    @Test
    fun `decodes 32-bit integer stereo PCM`() {
        val buf = ByteBuffer.allocate(2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x40000000) // +0.5
        buf.putInt(-0x40000000) // -0.5

        val (left, right) = AudioDecoder.decodeStereoSamples(
            buffer = buf,
            offset = 0,
            size = buf.capacity(),
            channels = 2,
            pcmEncoding = AudioDecoder.PCM_ENCODING_32BIT,
        )
        assertEquals(1, left.size)
        assertEquals(0.5f, left[0], 1e-6f)
        assertEquals(-0.5f, right[0], 1e-6f)
    }
}
