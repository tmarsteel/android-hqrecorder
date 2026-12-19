package io.github.tmarsteel.hqrecorder.recording

import android.media.AudioFormat
import java.io.IOException

/**
 * An audio device that is in use; audio is being captured until [close] is called.
 */
interface AudioInput : AudioSource, AutoCloseable {
    /** the format in which [read] delivers the audio */
    val format: AudioFormat

    /** the channels of the device that are part of [format] */
    val channelMask: ChannelMask

    /** Must not be called while another thread is calling [read]. */
    override fun close()
}

/** The device can't be used, e.g. because it isn't connected or because it doesn't support the configuration */
class AudioInputException(message: String, cause: Throwable? = null) : IOException(message, cause)
