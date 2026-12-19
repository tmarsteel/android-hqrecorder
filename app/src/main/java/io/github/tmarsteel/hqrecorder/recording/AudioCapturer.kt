package io.github.tmarsteel.hqrecorder.recording

import android.media.AudioFormat
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import kotlin.time.Duration.Companion.milliseconds

/**
 * Where the audio comes from, usually [android.media.AudioRecord]
 */
fun interface AudioSource {
    /**
     * Writes the audio that is currently available to the start of [dst], a direct buffer, without waiting for more.
     * @return the number of bytes, which is a multiple of the frame size; or a negative error code
     */
    fun read(dst: ByteBuffer): Int
}

/**
 * Does nothing but moving audio from [source] to [buffer], in a separate thread with high priority. The system only
 * buffers little audio, how much depends on the number of channels; with this, [BUFFER_SECONDS] can be bridged when
 * processing the audio falls behind, e.g. because the storage is slow.
 */
class AudioCapturer(
    private val source: AudioSource,
    private val format: AudioFormat,
) {
    val buffer = FrameRingBuffer(format.sampleRate * BUFFER_SECONDS, format.frameSizeInBytes)

    /** the error code of [AudioSource.read] if that failed; no more audio will be captured then */
    @Volatile
    var error: Int? = null
        private set

    @Volatile
    private var stopRequested = false
    private val thread = Thread(this::run, "AudioCapturer")

    fun start() = thread.start()

    /**
     * When this returns, the source is not used anymore.
     */
    fun stop() {
        stopRequested = true
        thread.join()
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val chunk = ByteBuffer.allocateDirect(format.sampleRate / CHUNKS_PER_SECOND * format.frameSizeInBytes)
        var nFramesLost = 0L
        while (!stopRequested) {
            chunk.clear()
            val nBytesRead = source.read(chunk)
            if (nBytesRead < 0) {
                error = nBytesRead
                return
            }

            chunk.limit(nBytesRead)
            val nFramesLostNow = nBytesRead / format.frameSizeInBytes - buffer.write(chunk)
            if (nFramesLostNow > 0) {
                if (nFramesLost == 0L) {
                    Log.e(javaClass.name, "Processing is more than ${BUFFER_SECONDS}s behind, losing audio")
                }
                nFramesLost += nFramesLostNow
            } else if (nFramesLost > 0 && nBytesRead > 0) {
                Log.e(javaClass.name, "Lost $nFramesLost frames of audio")
                nFramesLost = 0
            }

            if (nBytesRead < chunk.capacity()) {
                Thread.sleep(POLL_DELAY.inWholeMilliseconds)
            }
        }
    }

    companion object {
        const val BUFFER_SECONDS = 5
        private const val CHUNKS_PER_SECOND = 4
        private val POLL_DELAY = 10.milliseconds
    }
}
