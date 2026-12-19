package io.github.tmarsteel.hqrecorder.recording

import android.Manifest
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import androidx.annotation.RequiresPermission
import io.github.tmarsteel.hqrecorder.util.bytesPerSecond
import io.github.tmarsteel.hqrecorder.util.minBufferSizeInBytes
import java.nio.ByteBuffer

/**
 * Gets the audio from the audio system of android.
 */
class AndroidAudioInput private constructor(
    private val audioRecord: AudioRecord,
    override val channelMask: ChannelMask,
) : AudioInput {
    override val format: AudioFormat = audioRecord.format

    override fun read(dst: ByteBuffer): Int = audioRecord.read(dst, dst.capacity(), AudioRecord.READ_NON_BLOCKING)

    override fun close() {
        if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            audioRecord.stop()
        }
        audioRecord.release()
    }

    companion object {
        /** @throws AudioInputException */
        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        fun open(device: AudioDeviceInfo, config: RecordingConfig, channelMask: ChannelMask): AndroidAudioInput {
            val format = AudioFormat.Builder()
                .setSampleRate(config.samplingRate)
                .setEncoding(config.encoding)
                .setChannelIndexMask(channelMask.mask)
                .build()
            val audioRecord = try {
                AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes((format.minBufferSizeInBytes * 2).coerceAtLeast(format.bytesPerSecond))
                    .build()
            }
            catch (e: UnsupportedOperationException) {
                // also thrown if the device supports the format, but currently can't be opened
                throw AudioInputException("android can't open the device", e)
            }
            audioRecord.preferredDevice = device
            audioRecord.startRecording()

            val input = AndroidAudioInput(audioRecord, channelMask)
            if (audioRecord.routedDevice?.id != device.id) {
                input.close()
                throw AudioInputException("android uses a different device than the selected one")
            }
            return input
        }
    }
}
