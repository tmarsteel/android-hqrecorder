package io.github.tmarsteel.hqrecorder.recording

import android.content.Context
import io.github.tmarsteel.hqrecorder.library.MediaStoreRecordings
import io.github.tmarsteel.hqrecorder.library.RecordingTarget
import java.io.File
import kotlin.time.Duration

/**
 * Is a reference to a completed take (see [TakeRecorderRunnable.Command.FinishTake]) and offers
 * functionality to assure that take is in the devices [android.provider.MediaStore].
 */
class TakeToMediaStoreMover(
    private val context: Context,
    private val takeFiles: List<TakeFile>,
    private val finishedAt: Long,
    /** the session this take belongs to, determined when the take was started */
    private val target: RecordingTarget,
) {
    @Volatile
    private var state = State.MOVABLE

    /** the name of the take once it has been (partially) moved */
    private var takeName: String? = null

    /**
     * @throws TakeDiscardedException
     */
    @Synchronized
    fun assureFilesAreInMediaStore() {
        if (state == State.DISCARDED) {
            throw TakeDiscardedException()
        }

        state = State.MOVED

        val remainingFiles = takeFiles.filter { it.dataFile.exists() /* deleted = already moved */ }
        if (remainingFiles.isEmpty()) {
            return
        }

        takeName = MediaStoreRecordings.storeTake(
            context,
            target,
            takeName,
            remainingFiles.map { it.dataFile to it.trackLabel },
            onTrackStored = File::delete,
        )
    }

    /**
     * @throws TakeMovedException
     */
    @Synchronized
    fun discard() {
        if (state == State.MOVED) {
            throw TakeMovedException()
        }
        state = State.DISCARDED

        takeFiles.forEach { it.dataFile.delete() }
    }

    fun shouldDiscard(lifetime: Duration): Boolean {
        return finishedAt + lifetime.inWholeNanoseconds < System.nanoTime()
    }

    data class TakeFile(
        val dataFile: File,
        /** see [RecordingConfig.InputTrackConfig.label] */
        val trackLabel: String,
    )

    class TakeMovedException : RuntimeException()
    class TakeDiscardedException : RuntimeException()

    private enum class State {
        MOVABLE,
        MOVED,
        DISCARDED,
        ;
    }
}
