package io.github.tmarsteel.hqrecorder.recording

import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Messenger
import android.util.Log
import io.github.tmarsteel.hqrecorder.library.RecordingStorage
import io.github.tmarsteel.hqrecorder.util.convertSampleToFloat32
import io.github.tmarsteel.hqrecorder.util.extractSampleBytes
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.measureTime

class TakeRecorderRunnable private constructor(
    val tracks: List<RecordingConfig.InputTrackConfig>,
    val channelMask: ChannelMask,
    val audioRecord: AudioRecord,
    val subscribers: Set<Messenger>,
    val buffer: ByteBuffer,
) : Runnable {
    @Volatile
    private lateinit var rcChannel: NonBlockingThreadRemoteControl

    private var stopped = false

    @Volatile
    var isRecording = false
        private set

    private fun initializeTrackListeningStates(): List<TrackInListening> {
        val sourceFormat = audioRecord.format
        return tracks.map { track ->
            TrackInListening(
                track,
                sourceFormat,
                channelMask.channels.indexOf(track.leftOrMonoDeviceChannel),
                track.rightDeviceChannel?.let(channelMask.channels::indexOf),
            )
        }
    }

    override fun run() {
        val sampleSizeInBytes = SAMPLE_SIZE_IN_BYTES_BY_ENCODING[audioRecord.format.encoding]
            ?: throw RuntimeException("Unsupported recording ${audioRecord.format.encoding}, shouldn't have been queued.")
        val trackStates = initializeTrackListeningStates()

        Log.i(javaClass.name, "Starting to listen")
        try {
            var currentTakeStartedAtNanos: Long = 0
            var currentTake: RecordingStorage.PendingTake? = null
            listenLoop@while (true) {
                buffer.clear()
                val readResult = audioRecord.read(buffer, buffer.capacity(), AudioRecord.READ_NON_BLOCKING)
                if (readResult < 0) {
                    Log.e(javaClass.name, "Failed to read from ${AudioRecord::class.simpleName}: $readResult")
                    result = Result.ERROR
                    return
                }
                buffer.limit(readResult)
                val frameSizeInBytes = audioRecord.format.frameSizeInBytes
                val framesInBuffer = buffer.remaining() / frameSizeInBytes
                val timeInBuffer = (framesInBuffer * 1000 / audioRecord.format.sampleRate).milliseconds
                trackStates.forEach { it.resetStatusAccumulator() }
                val timeSpentWriting = measureTime {
                    bufferProcessingLoop@while (buffer.remaining() > 0) {
                        check(buffer.remaining() % frameSizeInBytes == 0)
                        for (trackState in trackStates) {
                            trackState.useDataFromFrame(buffer, sampleSizeInBytes)
                        }
                        if (buffer.position() + frameSizeInBytes < buffer.limit()) {
                            buffer.position(buffer.position() + frameSizeInBytes)
                        } else {
                            break@bufferProcessingLoop
                        }
                    }
                }
                val loadPercentage = if (timeInBuffer.isPositive()) {
                    ((timeSpentWriting / timeInBuffer) * 100.0).toUInt()
                } else 0u
                Log.d(javaClass.name, "Processing $timeInBuffer of audio in $timeSpentWriting (ioLoad = $loadPercentage)")

                var commandNeedsListeningToStop = false
                rcChannel.processNextCommand { nextCommand ->
                    val finishedTake = currentTake
                    if (finishedTake != null) {
                        trackStates.forEach { it.finishTake() }
                        currentTake = null
                        isRecording = false
                    }

                    when (nextCommand) {
                        is Command.FinishTake -> {
                            if (nextCommand.nextTake != null) {
                                trackStates.zip(nextCommand.nextTake.writers).forEach { (trackState, writer) ->
                                    trackState.startNewTake(writer)
                                }
                                currentTake = nextCommand.nextTake.take
                                currentTakeStartedAtNanos = System.nanoTime()
                                isRecording = true
                            }
                        }
                        Command.StopListening -> {
                            if (!isRecording) {
                                commandNeedsListeningToStop = true
                            }
                        }
                    }

                    return@processNextCommand Command.Response(finishedTake)
                }

                if (commandNeedsListeningToStop) {
                    break@listenLoop
                }

                val statusMessage = RecordingStatusServiceMessage(
                    true,
                    isRecording,
                    loadPercentage,
                    trackStates.associate { trackState ->
                        trackState.track.id to Pair(
                            trackState.leftStatusSample,
                            trackState.rightStatusSample.takeIf { trackState.track.rightDeviceChannel != null }
                        )
                    },
                    if (isRecording) {
                        (System.nanoTime() - currentTakeStartedAtNanos).nanoseconds
                    } else {
                        0.milliseconds
                    }
                )
                subscribers.forEach {
                    it.send(RecordingStatusServiceMessage.buildMessage(statusMessage))
                }

                Thread.sleep(AUDIO_POLL_DELAY.inWholeMilliseconds)
            }
        }
        catch (e: Throwable) {
            result = Result.ERROR
            throw e
        }
        finally {
            for (trackState in trackStates) {
                try {
                    trackState.flushDataToDisk()
                }
                catch (suppressed: Throwable) {}
            }

            stopped = true
        }
        result = Result.SUCCESS
    }

    fun <R> executeCommandSync(command: NonBlockingThreadRemoteControl.RcCommand<R>): R {
        check(command is Command)
        return rcChannel.executeCommand(command, AUDIO_POLL_DELAY * 1.1)
    }

    /**
     * Opens the files for [take], so that the recording thread doesn't have to spend time on that.
     */
    fun prepareTake(take: RecordingStorage.PendingTake): PreparedTake {
        val writers = ArrayList<WavFileWriter>(tracks.size)
        try {
            tracks.zip(take.trackFiles).forEach { (track, file) ->
                writers.add(WavFileWriter(file, track.rightDeviceChannel != null, audioRecord.format))
            }
        }
        catch (e: Throwable) {
            writers.forEach { it.raf.close() }
            throw e
        }
        return PreparedTake(take, writers)
    }

    class PreparedTake(
        val take: RecordingStorage.PendingTake,
        /** one for each of [tracks] */
        val writers: List<WavFileWriter>,
    )

    @Volatile
    var result: Result? = null
        private set

    enum class Result {
        SUCCESS,
        ERROR,
        ;
    }

    sealed class Command {
        /**
         * Finishes the current take, if there is one.
         * @param nextTake if given, starts right where the current take ends, without losing any audio;
         * see [prepareTake]
         */
        class FinishTake(val nextTake: PreparedTake?) : Command(), NonBlockingThreadRemoteControl.RcCommand<Response>
        object StopListening : Command(), NonBlockingThreadRemoteControl.RcCommand<Response>

        /**
         * @param finishedTake the take that was being recorded when the command was received; its files are closed
         */
        class Response(val finishedTake: RecordingStorage.PendingTake?)
    }

    private data class TrackInListening(
        val track: RecordingConfig.InputTrackConfig,
        val sourceFormat: AudioFormat,
        val leftOrMonoChannelSampleIndexInFrame: Int,
        val rightChannelSampleIndexInFrame: Int?,
    ) {
        private var currentWriter: WavFileWriter? = null

        var leftStatusSample: Float = 0.0f
            private set
        var rightStatusSample: Float = 0.0f
            private set

        /**
         * see [leftStatusSample] and [rightStatusSample]
         */
        fun resetStatusAccumulator() {
            leftStatusSample = 0.0f
            rightStatusSample = 0.0f
        }

        private val copyBuffer = ByteArray(if (rightChannelSampleIndexInFrame != null) 8 else 4)

        /**
         * Extracts the samples relevant for this track from [compoundFrame]. Accumulates the samples into the internal
         * status accumulator. If currently recording, also writes the samples to the current file.
         */
        fun useDataFromFrame(compoundFrame: ByteBuffer, sampleSizeInBytes: Int) {
            extractSampleBytes(compoundFrame, sampleSizeInBytes, leftOrMonoChannelSampleIndexInFrame, copyBuffer, 0)
            val leftSample = convertSampleToFloat32(copyBuffer, 0, sampleSizeInBytes, sourceFormat.encoding)
            leftStatusSample = accumulateSampleForStatus(leftStatusSample, leftSample)
            var allSamplesSizeInBytes = sampleSizeInBytes

            if (rightChannelSampleIndexInFrame != null) {
                extractSampleBytes(compoundFrame, sampleSizeInBytes, rightChannelSampleIndexInFrame, copyBuffer, sampleSizeInBytes)
                val rightSample = convertSampleToFloat32(copyBuffer, sampleSizeInBytes, sampleSizeInBytes, sourceFormat.encoding)
                rightStatusSample = accumulateSampleForStatus(rightStatusSample, rightSample)
                allSamplesSizeInBytes += sampleSizeInBytes
            }

            currentWriter?.writeSampleData(copyBuffer, 0, allSamplesSizeInBytes)
        }

        private fun accumulateSampleForStatus(accumulator: Float, nextSample: Float): Float {
            return max(accumulator, nextSample)
        }

        fun flushDataToDisk() {
            currentWriter?.flush()
        }

        fun finishTake() {
            currentWriter!!.close()
            currentWriter = null
        }

        fun startNewTake(writer: WavFileWriter) {
            check(currentWriter == null)
            currentWriter = writer
        }
    }

    companion object {
        val SAMPLE_SIZE_IN_BYTES_BY_ENCODING = mapOf(
            AudioFormat.ENCODING_PCM_8BIT to 1,
            AudioFormat.ENCODING_PCM_16BIT to 2,
            AudioFormat.ENCODING_PCM_24BIT_PACKED to 3,
            AudioFormat.ENCODING_PCM_32BIT to 4,
            AudioFormat.ENCODING_PCM_FLOAT to 4,
        )

        const val MAX_SAMPLE_24BIT_INT = 0x00FFFFFF.toFloat()
        const val MAX_SAMPLE_32BIT_INT = 0xFFFFFFFF.toDouble()

        /**
         * Delay between two polls to [AudioRecord.read]
         */
        val AUDIO_POLL_DELAY = 40.milliseconds

        fun setUpNewThread(
            tracks: List<RecordingConfig.InputTrackConfig>,
            channelMask: ChannelMask,
            audioRecord: AudioRecord,
            subscribers: Set<Messenger>,
            buffer: ByteBuffer = ByteBuffer.allocateDirect(audioRecord.format.frameSizeInBytes * audioRecord.format.sampleRate),
            threadName: String = "TakeRecorder"
        ): Pair<Thread, TakeRecorderRunnable> {
            val runnable = TakeRecorderRunnable(
                tracks,
                channelMask,
                audioRecord,
                subscribers,
                buffer,
            )
            val thread = Thread(runnable, threadName)
            runnable.rcChannel = NonBlockingThreadRemoteControl(thread)
            return Pair(thread, runnable)
        }
    }
}