package io.github.tmarsteel.hqrecorder.util

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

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

    @Test
    fun copyChannelDoesTheSameAsHandlingEachSampleIndividually() {
        val sampleSizes = mapOf(
            AudioFormat.ENCODING_PCM_8BIT to 1,
            AudioFormat.ENCODING_PCM_16BIT to 2,
            AudioFormat.ENCODING_PCM_24BIT_PACKED to 3,
            AudioFormat.ENCODING_PCM_32BIT to 4,
            AudioFormat.ENCODING_PCM_FLOAT to 4,
        )
        val nSourceChannels = 5
        val nFrames = 1000
        val random = Random(42)
        for ((encoding, sampleSize) in sampleSizes) {
            // quiet samples, too, so that the maximum isn't always full scale
            for (amplitude in listOf(1.2f, 0.3f, 0.001f)) {
                val sourceFrameSize = nSourceChannels * sampleSize
                val source = ByteArray(nFrames * sourceFrameSize)
                for (i in 0 until nFrames * nSourceChannels) {
                    val value = (random.nextFloat() * 2 - 1) * amplitude
                    val raw = when (encoding) {
                        AudioFormat.ENCODING_PCM_FLOAT -> value.toRawBits()
                        AudioFormat.ENCODING_PCM_8BIT -> 0x80 + (value.coerceIn(-1f, 1f) * 0x7F).toInt()
                        else -> (value.coerceIn(-1f, 1f).toDouble() * Int.MAX_VALUE).toInt() shr (32 - sampleSize * 8)
                    }
                    for (byteIndex in 0 until sampleSize) {
                        source[i * sampleSize + byteIndex] = (raw shr (byteIndex * 8)).toByte()
                    }
                }

                // a stereo track made from channels 4 and 2
                val actual = ByteArray(nFrames * 2 * sampleSize)
                val expected = ByteArray(actual.size)
                for ((trackIndex, sourceIndex) in listOf(0 to 3, 1 to 1)) {
                    val actualLevel = copyChannel(
                        source, sourceIndex * sampleSize, sourceFrameSize,
                        actual, trackIndex * sampleSize, 2 * sampleSize,
                        nFrames, encoding,
                    )

                    val frames = ByteBuffer.wrap(source)
                    var expectedLevel = 0.0f
                    for (frame in 0 until nFrames) {
                        val targetOffset = (frame * 2 + trackIndex) * sampleSize
                        frames.position(frame * sourceFrameSize)
                        extractSampleBytes(frames, sampleSize, sourceIndex, expected, targetOffset)
                        expectedLevel = maxOf(expectedLevel, convertSampleToFloat32(expected, targetOffset, sampleSize, encoding))
                    }
                    assertEquals("level, encoding $encoding, amplitude $amplitude", expectedLevel, actualLevel, 0.0f)
                }
                assertArrayEquals("encoding $encoding, amplitude $amplitude", expected, actual)
            }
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
