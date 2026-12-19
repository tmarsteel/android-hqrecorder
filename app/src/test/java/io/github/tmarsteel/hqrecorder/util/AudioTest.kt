package io.github.tmarsteel.hqrecorder.util

import android.media.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTest {
    @Test
    fun levelIsRelativeToFullScale() {
        assertLevel(0.0, AudioFormat.ENCODING_PCM_8BIT, 0x80)
        assertLevel(-6.0, AudioFormat.ENCODING_PCM_8BIT, 0x80 + 0x40)
        assertLevel(-6.0, AudioFormat.ENCODING_PCM_8BIT, 0x80 - 0x40)

        assertLevel(-6.02, AudioFormat.ENCODING_PCM_16BIT, 0x00, 0x40)
        assertLevel(-6.02, AudioFormat.ENCODING_PCM_16BIT, 0x00, 0xC0)

        assertLevel(-6.02, AudioFormat.ENCODING_PCM_24BIT_PACKED, 0x00, 0x00, 0x40)
        assertLevel(-6.02, AudioFormat.ENCODING_PCM_24BIT_PACKED, 0x00, 0x00, 0xC0)
        // -1: the quietest negative sample, not a loud one
        assertLevel(-138.47, AudioFormat.ENCODING_PCM_24BIT_PACKED, 0xFF, 0xFF, 0xFF)

        assertLevel(-6.02, AudioFormat.ENCODING_PCM_32BIT, 0x00, 0x00, 0x00, 0x40)
        assertLevel(-6.02, AudioFormat.ENCODING_PCM_32BIT, 0x00, 0x00, 0x00, 0xC0)

        assertLevel(-6.02, AudioFormat.ENCODING_PCM_FLOAT, *bytesOf(0.5f))
        assertLevel(-6.02, AudioFormat.ENCODING_PCM_FLOAT, *bytesOf(-0.5f))
    }

    @Test
    fun clippedSamplesHaveExactlyTheMaximumLevel() {
        val clippedSamples = listOf(
            AudioFormat.ENCODING_PCM_8BIT to intArrayOf(0xFF),
            AudioFormat.ENCODING_PCM_8BIT to intArrayOf(0x00),
            AudioFormat.ENCODING_PCM_16BIT to intArrayOf(0xFF, 0x7F),
            AudioFormat.ENCODING_PCM_16BIT to intArrayOf(0x00, 0x80),
            AudioFormat.ENCODING_PCM_24BIT_PACKED to intArrayOf(0xFF, 0xFF, 0x7F),
            AudioFormat.ENCODING_PCM_24BIT_PACKED to intArrayOf(0x00, 0x00, 0x80),
            AudioFormat.ENCODING_PCM_32BIT to intArrayOf(0xFF, 0xFF, 0xFF, 0x7F),
            AudioFormat.ENCODING_PCM_32BIT to intArrayOf(0x00, 0x00, 0x00, 0x80),
            // the maximum of a 24 bit converter whose samples are transferred as 32 bit
            AudioFormat.ENCODING_PCM_32BIT to intArrayOf(0x00, 0xFF, 0xFF, 0x7F),
            AudioFormat.ENCODING_PCM_FLOAT to bytesOf(1.0f),
            AudioFormat.ENCODING_PCM_FLOAT to bytesOf(-1.5f),
        )
        for ((encoding, sample) in clippedSamples) {
            assertEquals("encoding $encoding, ${sample.toList()}", Float.MAX_VALUE, level(encoding, sample), 0.0f)
        }
    }

    private fun assertLevel(expectedDecibels: Double, encoding: Int, vararg sample: Int) {
        val level = level(encoding, sample)
        if (expectedDecibels == 0.0) {
            assertEquals("silence", 0.0f, level, 0.0f)
            return
        }
        assertEquals("encoding $encoding, ${sample.toList()}", expectedDecibels, level.getRelationToInDecibels(Float.MAX_VALUE).toDouble(), 0.1)
    }

    private fun level(encoding: Int, sample: IntArray): Float {
        return convertSampleToFloat32(ByteArray(sample.size) { sample[it].toByte() }, 0, sample.size, encoding)
    }

    private fun bytesOf(sample: Float): IntArray = IntArray(4) { (sample.toRawBits() shr (it * 8)) and 0xFF }
}
