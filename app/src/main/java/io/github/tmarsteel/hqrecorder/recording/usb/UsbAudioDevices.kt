package io.github.tmarsteel.hqrecorder.recording.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Parcelable
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.tmarsteel.hqrecorder.recording.AudioInputException
import io.github.tmarsteel.hqrecorder.recording.ChannelMask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Identifies a USB device, also after it has been reconnected.
 */
@Parcelize
data class UsbDeviceId(val vendorId: Int, val productId: Int) : Parcelable {
    constructor(device: UsbDevice) : this(device.vendorId, device.productId)
}

/**
 * What a device supports. Not every combination is necessarily possible.
 */
data class UsbAudioCapabilities(
    val channelMask: ChannelMask,
    val sampleRates: List<Int>,
    /** see [android.media.AudioFormat.getEncoding] */
    val encodings: List<Int>,
)

/**
 * The USB devices from which this app can record by itself, i.e. without the audio system of android.
 */
class UsbAudioDevices(private val context: Context) {
    // is null if the device can't act as a USB host
    private val usbManager: UsbManager? = context.getSystemService(UsbManager::class.java)

    fun list(): List<UsbDevice> = usbManager?.deviceList?.values.orEmpty()
        .filter(::canPossiblyRecord)
        .sortedBy { it.deviceName }

    fun find(id: UsbDeviceId): UsbDevice? = list().find { UsbDeviceId(it) == id }

    fun hasPermission(device: UsbDevice): Boolean = usbManager!!.hasPermission(device)

    /**
     * Asks the user for access to the device, if necessary. The permission lasts until the device is disconnected.
     */
    suspend fun requestPermission(device: UsbDevice): Boolean {
        if (hasPermission(device)) {
            return true
        }

        return suspendCancellableCoroutine { continuation ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    // isn't active if it was cancelled, then the receiver is unregistered already
                    if (continuation.isActive) {
                        context.unregisterReceiver(this)
                        continuation.resume(hasPermission(device))
                    }
                }
            }
            val appContext = context.applicationContext
            ContextCompat.registerReceiver(appContext, receiver, IntentFilter(ACTION_PERMISSION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
            continuation.invokeOnCancellation { appContext.unregisterReceiver(receiver) }
            usbManager!!.requestPermission(device, PendingIntent.getBroadcast(
                appContext,
                0,
                Intent(ACTION_PERMISSION_RESULT).setPackage(appContext.packageName),
                // the system adds the result to the intent
                PendingIntent.FLAG_MUTABLE,
            ))
        }
    }

    /**
     * Must only be called with [hasPermission]. Other apps can't use the device for a short moment.
     * @return null if recording from the device isn't possible
     */
    suspend fun getCapabilities(device: UsbDevice): UsbAudioCapabilities? {
        // has to be in there if the device is currently being used for recording
        capabilitiesByDeviceName[device.deviceName]?.let { return it }

        return withContext(Dispatchers.IO) {
            try {
                open(device).use { it.capabilities }
            }
            catch (e: AudioInputException) {
                Log.e(this@UsbAudioDevices.javaClass.name, "Failed to get the capabilities of ${device.productName}", e)
                null
            }
        }
    }

    /** @throws AudioInputException */
    fun open(device: UsbDevice): UsbAudioConnection {
        val connection = UsbAudioConnection.open(usbManager!!, device)
        capabilitiesByDeviceName[device.deviceName] = connection.capabilities
        return connection
    }

    companion object {
        private const val ACTION_PERMISSION_RESULT = "io.github.tmarsteel.hqrecorder.USB_PERMISSION_RESULT"

        /** a device gets a new name every time it is connected */
        private val capabilitiesByDeviceName = ConcurrentHashMap<String, UsbAudioCapabilities>()

        private const val SUBCLASS_AUDIO_STREAMING = 2
        private const val PROTOCOL_AUDIO_VERSION_2 = 0x20

        /** Without permission, only a part of the descriptors is available */
        private fun canPossiblyRecord(device: UsbDevice): Boolean {
            return (0 until device.interfaceCount).map(device::getInterface).any { usbInterface ->
                usbInterface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    usbInterface.interfaceSubclass == SUBCLASS_AUDIO_STREAMING &&
                    usbInterface.interfaceProtocol == PROTOCOL_AUDIO_VERSION_2 &&
                    (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint).any {
                        // the endpoint with the feedback for audio output must not be mistaken for an input
                        it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_ISOC && (it.attributes shr 4) and 0b11 != 1
                    }
            }
        }
    }
}
