package io.github.tmarsteel.hqrecorder.recording

import android.media.AudioFormat
import android.os.Messenger
import android.util.Log
import io.github.tmarsteel.hqrecorder.library.RecordingStorage
import io.github.tmarsteel.hqrecorder.util.copyChannel
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.measureTime

class TakeRecorderRunnable private constructor(
    val tracks: List<RecordingConfig.InputTrackConfig>,
    val channelMask: ChannelMask,
    private val sourceFormat: AudioFormat,
    source: AudioSource,
    val subscribers: Set<Messenger>,
) : Runnable {
    private val capturer = AudioCapturer(source, sourceFormat)

    @Volatile
    private lateinit var rcChannel: NonBlockingThreadRemoteControl

    private var stopped = false

    @Volatile
    var isRecording = false
        private set

    private fun initializeTrackListeningStates(sampleSizeInBytes: Int): List<TrackInListening> {
        return tracks.map { track ->
            TrackInListening(
                track,
                sourceFormat,
                sampleSizeInBytes,
                channelMask.channels.indexOf(track.leftOrMonoDeviceChannel),
                track.rightDeviceChannel?.let(channelMask.channels::indexOf),
            )
        }
    }

    override fun run() {
        val sampleSizeInBytes = SAMPLE_SIZE_IN_BYTES_BY_ENCODING[sourceFormat.encoding]
            ?: throw RuntimeException("Unsupported recording ${sourceFormat.encoding}, shouldn't have been queued.")
        val trackStates = initializeTrackListeningStates(sampleSizeInBytes)
        val captured = capturer.buffer
        val maxFramesPerBlock = sourceFormat.sampleRate / BLOCKS_PER_SECOND
        val block = ByteArray(maxFramesPerBlock * sourceFormat.frameSizeInBytes)

        Log.i(javaClass.name, "Starting to listen")
        capturer.start()
        try {
            var currentTakeStartedAtFrame: Long = 0
            var currentTake: RecordingStorage.PendingTake? = null
            var lastStatusUpdateAtNanos = System.nanoTime()
            listenLoop@while (true) {
                // when behind, the command has to wait until all audio from before it was given has been processed
                val pendingCommand = rcChannel.peekNextCommand() as Command?
                val framesUntilCommand = pendingCommand?.let { it.givenAtFrame - captured.framesRead } ?: Long.MAX_VALUE
                val captureError = capturer.error
                // can be negative if audio was processed while the command was being given
                val framesInBlock = captured.read(block, framesUntilCommand.coerceIn(0, maxFramesPerBlock.toLong()).toInt())
                if (framesInBlock == 0 && captureError != null && pendingCommand == null) {
                    Log.e(javaClass.name, "Failed to read from the audio source: $captureError")
                    result = Result.ERROR
                    return
                }
                val timeInBuffer = (framesInBlock * 1000 / sourceFormat.sampleRate).milliseconds
                val timeSpentWriting = measureTime {
                    for (trackState in trackStates) {
                        trackState.processBlock(block, framesInBlock)
                    }
                }
                val loadPercentage = if (timeInBuffer.isPositive()) {
                    ((timeSpentWriting / timeInBuffer) * 100.0).toUInt()
                } else 0u
                Log.d(javaClass.name, "Processing $timeInBuffer of audio in $timeSpentWriting (ioLoad = $loadPercentage), ${captured.framesAvailable} frames behind")

                var commandNeedsListeningToStop = false
                if (pendingCommand != null && captured.framesRead >= pendingCommand.givenAtFrame) rcChannel.processNextCommand { nextCommand ->
                    Log.i(javaClass.name, "Processing ${nextCommand.javaClass.simpleName} at frame ${captured.framesRead}")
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
                                currentTakeStartedAtFrame = captured.framesRead
                                isRecording = true
                            }
                        }
                        is Command.StopListening -> {
                            // the source may be released as soon as the command is completed
                            capturer.stop()
                            commandNeedsListeningToStop = true
                        }
                    }

                    return@processNextCommand Command.Response(finishedTake)
                }

                if (commandNeedsListeningToStop) {
                    break@listenLoop
                }

                val now = System.nanoTime()
                if ((now - lastStatusUpdateAtNanos).nanoseconds >= AUDIO_POLL_DELAY) {
                    lastStatusUpdateAtNanos = now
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
                            ((captured.framesRead - currentTakeStartedAtFrame) * 1000 / sourceFormat.sampleRate).milliseconds
                        } else {
                            0.milliseconds
                        }
                    )
                    trackStates.forEach { it.resetStatusAccumulator() }
                    subscribers.forEach {
                        it.send(RecordingStatusServiceMessage.buildMessage(statusMessage))
                    }
                }

                val isBehind = captured.framesAvailable >= maxFramesPerBlock
                if (!isBehind && rcChannel.peekNextCommand() == null) {
                    Thread.sleep(AUDIO_POLL_DELAY.inWholeMilliseconds)
                }
            }
        }
        catch (e: Throwable) {
            result = Result.ERROR
            throw e
        }
        finally {
            capturer.stop()
            stopped = true
        }
        result = Result.SUCCESS
    }

    fun <R> executeCommandSync(command: NonBlockingThreadRemoteControl.RcCommand<R>): R {
        check(command is Command)
        command.givenAtFrame = capturer.buffer.framesWritten
        return rcChannel.executeCommand(command, AUDIO_POLL_DELAY * 1.1)
    }

    /**
     * Opens the files for [take], so that the recording thread doesn't have to spend time on that.
     */
    fun prepareTake(take: RecordingStorage.PendingTake): PreparedTake {
        val writers = ArrayList<WavFileWriter>(tracks.size)
        try {
            tracks.zip(take.trackFiles).forEach { (track, file) ->
                writers.add(WavFileWriter(file, track.rightDeviceChannel != null, sourceFormat))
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
         * All audio captured before this belongs to the time before the command, regardless of when it is processed.
         * In terms of [FrameRingBuffer.framesWritten].
         */
        internal var givenAtFrame = 0L

        /**
         * Finishes the current take, if there is one.
         * @param nextTake if given, starts right where the current take ends, without losing any audio;
         * see [prepareTake]
         */
        class FinishTake(val nextTake: PreparedTake?) : Command(), NonBlockingThreadRemoteControl.RcCommand<Response>
        class StopListening : Command(), NonBlockingThreadRemoteControl.RcCommand<Response>

        /**
         * @param finishedTake the take that was being recorded when the command was received; its files are closed
         */
        class Response(val finishedTake: RecordingStorage.PendingTake?)
    }

    private data class TrackInListening(
        val track: RecordingConfig.InputTrackConfig,
        val sourceFormat: AudioFormat,
        val sampleSizeInBytes: Int,
        val leftOrMonoChannelSampleIndexInFrame: Int,
        val rightChannelSampleIndexInFrame: Int?,
    ) {
        private var currentWriter: WavFileWriter? = null

        /** the highest level since the last call to [resetStatusAccumulator] */
        var leftStatusSample: Float = 0.0f
            private set
        /** see [leftStatusSample]; always 0 for mono tracks */
        var rightStatusSample: Float = 0.0f
            private set

        fun resetStatusAccumulator() {
            leftStatusSample = 0.0f
            rightStatusSample = 0.0f
        }

        private val frameSizeInBytes = sampleSizeInBytes * (if (rightChannelSampleIndexInFrame != null) 2 else 1)
        private var trackBlock = ByteArray(0)

        /**
         * Extracts the samples relevant for this track from [sourceBlock] and determines the level. If currently
         * recording, also writes the samples to the current file.
         * @param sourceBlock interleaved samples of all channels, in [sourceFormat]
         */
        fun processBlock(sourceBlock: ByteArray, nFrames: Int) {
            val blockSizeInBytes = nFrames * frameSizeInBytes
            if (trackBlock.size < blockSizeInBytes) {
                trackBlock = ByteArray(blockSizeInBytes)
            }

            leftStatusSample = max(leftStatusSample, copyChannelToTrackBlock(sourceBlock, leftOrMonoChannelSampleIndexInFrame, 0, nFrames))
            if (rightChannelSampleIndexInFrame != null) {
                rightStatusSample = max(rightStatusSample, copyChannelToTrackBlock(sourceBlock, rightChannelSampleIndexInFrame, 1, nFrames))
            }

            currentWriter?.writeSampleData(trackBlock, 0, blockSizeInBytes)
        }

        private fun copyChannelToTrackBlock(sourceBlock: ByteArray, sourceIndexInFrame: Int, trackIndexInFrame: Int, nFrames: Int): Float {
            return copyChannel(
                src = sourceBlock,
                srcOff = sourceIndexInFrame * sampleSizeInBytes,
                srcStride = sourceFormat.frameSizeInBytes,
                dst = trackBlock,
                dstOff = trackIndexInFrame * sampleSizeInBytes,
                dstStride = frameSizeInBytes,
                nFrames = nFrames,
                encoding = sourceFormat.encoding,
            )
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

        /**
         * Delay between two polls to [AudioCapturer.buffer]
         */
        val AUDIO_POLL_DELAY = 40.milliseconds

        /**
         * Limits the size of a block when processing has fallen behind
         */
        private const val BLOCKS_PER_SECOND = 10

        fun setUpNewThread(
            tracks: List<RecordingConfig.InputTrackConfig>,
            channelMask: ChannelMask,
            sourceFormat: AudioFormat,
            source: AudioSource,
            subscribers: Set<Messenger>,
            threadName: String = "TakeRecorder"
        ): Pair<Thread, TakeRecorderRunnable> {
            val runnable = TakeRecorderRunnable(
                tracks,
                channelMask,
                sourceFormat,
                source,
                subscribers,
            )
            val thread = Thread(runnable, threadName)
            runnable.rcChannel = NonBlockingThreadRemoteControl(thread)
            return Pair(thread, runnable)
        }
    }
}