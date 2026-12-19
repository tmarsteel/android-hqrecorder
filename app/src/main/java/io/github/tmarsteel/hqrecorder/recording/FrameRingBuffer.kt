package io.github.tmarsteel.hqrecorder.recording

import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Hands over audio from one thread to another without either of them ever having to wait for the other.
 *
 * Only one thread may call [write], and only one thread may call [read].
 */
class FrameRingBuffer(
    private val capacityInFrames: Int,
    private val frameSizeInBytes: Int,
) {
    private val data = ByteArray(Math.multiplyExact(capacityInFrames, frameSizeInBytes))

    /** the total number of frames ever written */
    @Volatile
    var framesWritten = 0L
        private set

    /** the total number of frames ever read */
    @Volatile
    var framesRead = 0L
        private set

    val framesAvailable: Int get() = (framesWritten - framesRead).toInt()

    /**
     * Appends the remaining frames in [src].
     * @return the number of frames written; less than there are in [src] if the buffer is full
     */
    fun write(src: ByteBuffer): Int {
        val nFrames = min(src.remaining() / frameSizeInBytes, capacityInFrames - framesAvailable)
        val position = framesWritten
        forEachContiguousRange(position, nFrames) { offset, length, _ ->
            src.get(data, offset, length)
        }
        // only now makes the data visible to the reading thread
        framesWritten = position + nFrames
        return nFrames
    }

    /**
     * Moves up to [maxFrames] frames to the start of [dst].
     * @return the number of frames read, 0 if there are none
     */
    fun read(dst: ByteArray, maxFrames: Int): Int {
        val nFrames = min(maxFrames, framesAvailable)
        val position = framesRead
        forEachContiguousRange(position, nFrames) { offset, length, nBytesDone ->
            System.arraycopy(data, offset, dst, nBytesDone, length)
        }
        // only now allows the writing thread to overwrite the data
        framesRead = position + nFrames
        return nFrames
    }

    private inline fun forEachContiguousRange(position: Long, nFrames: Int, action: (offset: Int, length: Int, nBytesDone: Int) -> Unit) {
        val startFrame = (position % capacityInFrames).toInt()
        val nFramesUntilEnd = min(nFrames, capacityInFrames - startFrame)
        action(startFrame * frameSizeInBytes, nFramesUntilEnd * frameSizeInBytes, 0)
        if (nFramesUntilEnd < nFrames) {
            action(0, (nFrames - nFramesUntilEnd) * frameSizeInBytes, nFramesUntilEnd * frameSizeInBytes)
        }
    }
}
