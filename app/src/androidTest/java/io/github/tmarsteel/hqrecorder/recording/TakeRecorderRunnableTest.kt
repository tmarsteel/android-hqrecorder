package io.github.tmarsteel.hqrecorder.recording

import android.content.Context
import android.media.AudioFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.tmarsteel.hqrecorder.library.RecordingStorage
import io.github.tmarsteel.hqrecorder.library.RecordingTarget
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Records a generated signal in which every sample is different, so that any lost, repeated or misplaced audio is noticed.
 * Doesn't touch any existing recordings.
 */
@RunWith(AndroidJUnit4::class)
class TakeRecorderRunnableTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val storage = RecordingStorage.get(context)

    private val nChannels = 10
    private val sampleRate = 96000
    private val format = AudioFormat.Builder()
        .setSampleRate(sampleRate)
        .setEncoding(AudioFormat.ENCODING_PCM_32BIT)
        .setChannelIndexMask((1 shl nChannels) - 1)
        .build()

    /** channels, starting at 0 */
    private val tracks = listOf(listOf(0), listOf(8, 3), listOf(9))

    private val source = CountingSource()
    private val recorder = TakeRecorderRunnable.setUpNewThread(
        tracks.mapIndexed { index, channels ->
            RecordingConfig.InputTrackConfig(index.toLong(), "Track $index", Channel(channels[0] + 1), channels.getOrNull(1)?.let { Channel(it + 1) })
        },
        ChannelMask((1 shl nChannels) - 1),
        format,
        source,
        emptySet(),
    )
    private val thread = recorder.first
    private val runnable = recorder.second

    @Test
    fun splitsTakesExactlyWhereTheCommandWasGivenEvenWhenBehind() {
        thread.start()

        // audio from before the take must not be part of it
        source.supply(3 * sampleRate)
        source.awaitDrained()
        assertEquals(null, switchTake(next = true))
        var expectedFirstFrame = 3 * sampleRate

        val takes = List(6) { index ->
            // all at once, so that there is a lot left to process when the next command is given
            source.supply(sampleRate * (1 + index % 4))
            if (index % 2 == 0) {
                source.awaitDrained()
            } else {
                source.awaitPartlyCaptured()
            }
            switchTake(next = index < 5)!!
        }
        source.awaitDrained()
        runnable.executeCommandSync(TakeRecorderRunnable.Command.StopListening())
        val nReadsWhenStopped = source.nReads.get()
        thread.join()
        assertEquals("the source isn't used after stopping", nReadsWhenStopped, source.nReads.get())

        for (take in takes) {
            val nFrames = assertContinuous(take, expectedFirstFrame)
            assertTrue("$nFrames frames", nFrames > 0)
            expectedFirstFrame += nFrames
            take.discard()
        }
        storage.emptyTrash()
    }

    @Test
    fun keepsAudioUntilAnErrorOccurs() {
        thread.start()
        switchTake(next = true)
        val take = currentTake!!
        source.supply(2 * sampleRate)
        source.failAfterSupplied = true
        thread.join()
        assertEquals(TakeRecorderRunnable.Result.ERROR, runnable.result)

        // is not closed properly, just like after a crash
        take.trackFiles.forEach { assertTrue(repairWavFile(it)) }
        assertEquals(2 * sampleRate, assertContinuous(take, 0))
        take.discard()
        storage.emptyTrash()
    }

    private var currentTake: RecordingStorage.PendingTake? = null

    private fun switchTake(next: Boolean): RecordingStorage.PendingTake? {
        currentTake = if (next) storage.createPendingTake(RecordingTarget("Recorder Test", "Session"), tracks.indices.map { "Track $it" }) else null
        return runnable.executeCommandSync(TakeRecorderRunnable.Command.FinishTake(currentTake?.let(runnable::prepareTake))).finishedTake
    }

    /**
     * @return the number of frames in the take
     */
    private fun assertContinuous(take: RecordingStorage.PendingTake, firstFrame: Int): Int {
        val nFramesPerTrack = take.trackFiles.zip(tracks).map { (file, channels) ->
            val audio = readAudio(file)
            val nFrames = audio.size / channels.size
            val expected = IntArray(audio.size) { sample(firstFrame + it / channels.size, channels[it % channels.size]) }
            assertArrayEquals(file.name, expected, audio)
            nFrames
        }
        return nFramesPerTrack.distinct().single()
    }

    private fun readAudio(file: File): IntArray {
        val content = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        content.position(44)
        return IntArray(content.remaining() / 4).also { content.asIntBuffer().get(it) }
    }

    private fun sample(frame: Int, channel: Int): Int = frame * nChannels + channel

    private inner class CountingSource : AudioSource {
        private val framesAvailable = AtomicInteger()
        private var nextFrame = 0
        val nReads = AtomicLong()
        @Volatile
        var failAfterSupplied = false

        fun supply(nFrames: Int) {
            framesAvailable.addAndGet(nFrames)
        }

        /** waits until some of the audio supplied last has been captured, so the next command is given in the middle of it */
        fun awaitPartlyCaptured() {
            val nFramesBefore = framesAvailable.get()
            while (framesAvailable.get() > nFramesBefore - sampleRate / 2) {
                Thread.sleep(1)
            }
        }

        /** waits until everything supplied so far has been captured, but not necessarily processed */
        fun awaitDrained() {
            while (framesAvailable.get() > 0) {
                Thread.sleep(1)
            }
            // the audio has been captured for sure when the next read starts
            val nReadsBefore = nReads.get()
            while (nReads.get() == nReadsBefore) {
                Thread.sleep(1)
            }
        }

        override fun read(dst: ByteBuffer): Int {
            nReads.incrementAndGet()
            val nFrames = framesAvailable.get().coerceAtMost(dst.capacity() / format.frameSizeInBytes)
            if (nFrames == 0 && failAfterSupplied) {
                return -6
            }
            val samples = dst.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            samples.put(IntArray(nFrames * nChannels) { sample(nextFrame + it / nChannels, it % nChannels) })
            nextFrame += nFrames
            framesAvailable.addAndGet(-nFrames)
            return nFrames * format.frameSizeInBytes
        }
    }
}
