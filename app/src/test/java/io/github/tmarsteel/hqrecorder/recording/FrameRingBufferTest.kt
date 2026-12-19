package io.github.tmarsteel.hqrecorder.recording

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.random.Random

class FrameRingBufferTest {
    @Test
    fun wrapsAroundAndRejectsWhatDoesNotFit() {
        val buffer = FrameRingBuffer(capacityInFrames = 5, frameSizeInBytes = 4)
        assertEquals(3, buffer.write(frames(0, 3)))
        assertEquals(listOf(0, 1), buffer.read(2))
        assertEquals("only 4 are free", 4, buffer.write(frames(3, 6)))
        assertEquals(0, buffer.write(frames(100, 1)))
        assertEquals(5, buffer.framesAvailable)
        assertEquals(listOf(2, 3, 4, 5, 6), buffer.read(10))
        assertEquals(emptyList<Int>(), buffer.read(10))
        assertEquals(7L, buffer.framesWritten)
        assertEquals(7L, buffer.framesRead)
    }

    @Test
    fun handsOverEverythingInOrderBetweenThreads() {
        val nFrames = 2_000_000
        val buffer = FrameRingBuffer(capacityInFrames = 997, frameSizeInBytes = 4)
        val writer = thread {
            val random = Random(1)
            var next = 0
            while (next < nFrames) {
                val written = buffer.write(frames(next, random.nextInt(1, 400).coerceAtMost(nFrames - next)))
                next += written
                if (written == 0) {
                    Thread.yield()
                }
            }
        }

        val random = Random(2)
        var next = 0
        while (next < nFrames) {
            for (frame in buffer.read(random.nextInt(1, 400))) {
                check(frame == next) { "expected $next, got $frame" }
                next++
            }
        }
        writer.join()
        assertEquals(0, buffer.framesAvailable)
    }

    private fun frames(first: Int, count: Int): ByteBuffer {
        val frames = ByteBuffer.allocateDirect(count * 4)
        repeat(count) { frames.putInt(first + it) }
        frames.flip()
        return frames
    }

    private fun FrameRingBuffer.read(maxFrames: Int): List<Int> {
        val dst = ByteArray(maxFrames * 4)
        val nFrames = read(dst, maxFrames)
        val frames = ByteBuffer.wrap(dst)
        return List(nFrames) { frames.getInt() }
    }
}
