package io.github.tmarsteel.hqrecorder.recording

import android.os.Bundle
import android.os.Message
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * Finishes the current take.
 */
@Parcelize
data class FinishTakeCommand(
    /**
     * Whether to keep the take. If `false`, it will be deleted soon; until then, it can be retained using
     * [RetainTakeCommand] with [TakeResult.retainableTakeId].
     */
    val save: Boolean,
    /**
     * Whether to start the next take right where the current one ends, without losing any audio in between.
     */
    val startNext: Boolean,
) : Parcelable {
    companion object {
        const val WHAT_VALUE = 4

        fun buildMessage(save: Boolean, startNext: Boolean): Message {
            val message = Message.obtain(null, WHAT_VALUE)
            message.data = Bundle()
            message.data.putParcelable(null, FinishTakeCommand(save, startNext))
            return message
        }

        fun fromMessage(message: Message): FinishTakeCommand? {
            if (message.what != WHAT_VALUE) {
                return null
            }
            return message.data.getParcelable(null, FinishTakeCommand::class.java)
        }
    }


    @Parcelize
    data class TakeResult(
        val wasRecording: Boolean,

        /**
         * Whether the take was saved. Can be `false` despite [FinishTakeCommand.save] if there is a problem with the
         * storage. The audio is kept then, and saving it is attempted again later.
         */
        val saved: Boolean,

        /**
         * Use with [RetainTakeCommand]; is not null iff the take was finished with [FinishTakeCommand.save] = `false`.
         */
        val retainableTakeId: Int?,

        /**
         * Can be `false` despite [FinishTakeCommand.startNext] if there is a problem with the storage.
         */
        val nextTakeStarted: Boolean,
    ) : Parcelable

    @Parcelize
    data class Response(
        val result: Result,
        val takeResult: TakeResult
    ) : Parcelable {
        enum class Result {
            TAKE_FINISHED,
            INVALID_STATE,
            ;
        }

        companion object {
            const val WHAT_VALUE = 9

            fun buildMessage(response: Response): Message {
                val message = Message.obtain(null, WHAT_VALUE)
                message.data = Bundle()
                message.data.putParcelable(null, response)
                return message
            }

            fun fromMessage(message: Message): Response {
                require(message.what == WHAT_VALUE) {
                    "Expected what=$WHAT_VALUE, got ${message.what}"
                }

                return message.data.getParcelable(null, Response::class.java)!!
            }

            val INVALID_STATE: Response
                get() = Response(
                    result = FinishTakeCommand.Response.Result.INVALID_STATE,
                    takeResult = FinishTakeCommand.TakeResult(
                        wasRecording = false,
                        saved = false,
                        retainableTakeId = null,
                        nextTakeStarted = false,
                    ),
                )
        }
    }
}