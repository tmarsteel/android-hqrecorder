package io.github.tmarsteel.hqrecorder.ui.settings

import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.AudioDeviceInfo
import io.github.tmarsteel.hqrecorder.R
import io.github.tmarsteel.hqrecorder.recording.ChannelMask
import io.github.tmarsteel.hqrecorder.recording.RecordingConfig
import io.github.tmarsteel.hqrecorder.recording.usb.UsbAudioCapabilities
import io.github.tmarsteel.hqrecorder.recording.usb.UsbDeviceId
import io.github.tmarsteel.hqrecorder.util.humanLabel

/**
 * One of the choices for the device to record from
 */
sealed interface InputOption : Comparable<InputOption> {
    /** unique among all options */
    val id: Long

    /** null if not known (yet) */
    val capabilities: UsbAudioCapabilities?
    fun getLabel(context: Context): String
    fun isSelectedIn(config: RecordingConfig): Boolean

    /**
     * A combination of an [AudioDeviceInfo] together with one of its valid channel index masks (see [ChannelMask.getUniqueMasksFor])
     */
    data class Android(val device: AudioDeviceInfo, val channelMask: ChannelMask) : InputOption {
        override val id = (device.id.toLong() shl 32) or (channelMask.mask.toLong() and 0xFFFFFFFFL)
        override val capabilities get() = UsbAudioCapabilities(channelMask, device.sampleRates.toList().sorted(), device.encodings.toList())

        override fun getLabel(context: Context) = "${device.humanLabel} $channelMask"

        override fun isSelectedIn(config: RecordingConfig): Boolean {
            return config.usbDevice == null && device.id == config.deviceId && device.address == config.deviceAddress
        }
    }

    /**
     * A USB device that is used without the audio system of android
     */
    class Usb(val device: UsbDevice) : InputOption {
        /** negative, so that it can't collide with [Android] */
        override val id = -1L - device.deviceId

        /** can only be determined with permission of the user */
        override var capabilities: UsbAudioCapabilities? = null

        override fun getLabel(context: Context): String {
            return context.getString(R.string.settings_audio_device_usb_direct, device.productName ?: device.deviceName)
        }

        override fun isSelectedIn(config: RecordingConfig) = config.usbDevice == UsbDeviceId(device)
    }

    override fun compareTo(other: InputOption): Int = ORDER.compare(this, other)

    companion object {
        private val ORDER = compareBy<InputOption>(
            { it is Usb },
            { (it as? Android)?.device?.id ?: 0 },
            { (it as? Android)?.channelMask?.channels?.minOrNull()?.number ?: 0 },
            { (it as? Usb)?.device?.deviceName ?: "" },
        )
    }
}
