package io.github.tmarsteel.hqrecorder.recording.usb

import android.hardware.usb.UsbDevice
import android.media.AudioFormat
import android.util.Log
import io.github.tmarsteel.hqrecorder.recording.AudioInput
import io.github.tmarsteel.hqrecorder.recording.AudioInputException
import io.github.tmarsteel.hqrecorder.recording.ChannelMask
import io.github.tmarsteel.hqrecorder.recording.RecordingConfig
import java.nio.ByteBuffer

/**
 * Gets the audio directly from a USB device. In contrast to the audio system of android, this
 * - isn't affected by the driver in the linux kernel (`sound/usb/pcm.c`): that one announces new audio before it has
 *   copied it, so sometimes a few samples are replaced by those from one buffer length earlier, which is audible as clicks.
 * - doesn't depend on whether the manufacturer of the phone supports devices with many channels.
 */
class UsbAudioInput private constructor(
    private val connection: UsbAudioConnection,
    private val stream: Long,
    override val format: AudioFormat,
    override val channelMask: ChannelMask,
) : AudioInput {
    private var nPacketsLost = 0L
    private var nQueueRanDry = 0L

    override fun read(dst: ByteBuffer): Int {
        val result = UsbAudioNative.read(stream, dst)
        logLosses()
        return result
    }

    private fun logLosses() {
        val nPacketsLostNow = UsbAudioNative.getPacketsLost(stream)
        if (nPacketsLostNow != nPacketsLost) {
            Log.e(javaClass.name, "${nPacketsLostNow - nPacketsLost} USB packets were lost, replaced with silence")
            nPacketsLost = nPacketsLostNow
        }
        val nQueueRanDryNow = UsbAudioNative.getQueueRanDry(stream)
        if (nQueueRanDryNow != nQueueRanDry) {
            Log.e(javaClass.name, "Audio wasn't read in time, some is lost")
            nQueueRanDry = nQueueRanDryNow
        }
    }

    override fun close() {
        UsbAudioNative.stop(stream)
        connection.close()
    }

    companion object {
        /** @throws AudioInputException */
        fun open(devices: UsbAudioDevices, device: UsbDevice, config: RecordingConfig, channels: ChannelMask): UsbAudioInput {
            val connection = devices.open(device)
            try {
                val usbFormat = connection.startStreaming(config.samplingRate, config.encoding, channels)
                val channelMask = ChannelMask(((1L shl usbFormat.channelCount) - 1).toInt())
                val format = AudioFormat.Builder()
                    .setSampleRate(config.samplingRate)
                    .setEncoding(config.encoding)
                    .setChannelIndexMask(channelMask.mask)
                    .build()
                return UsbAudioInput(connection, connection.startTransfers(usbFormat, config.samplingRate), format, channelMask)
            }
            catch (e: Throwable) {
                connection.close()
                throw e
            }
        }
    }
}
