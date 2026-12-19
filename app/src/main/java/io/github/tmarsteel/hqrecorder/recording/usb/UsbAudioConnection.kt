package io.github.tmarsteel.hqrecorder.recording.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.media.AudioFormat
import android.os.SystemClock
import android.util.Log
import io.github.tmarsteel.hqrecorder.recording.AudioInputException
import io.github.tmarsteel.hqrecorder.recording.ChannelMask
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Exclusive access to a USB audio device. Until [close] is called, neither android nor other apps can use it for audio.
 */
class UsbAudioConnection private constructor(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
) : AutoCloseable {
    private val audioInterfaces: List<UsbInterface> = (0 until device.interfaceCount)
        .map(device::getInterface)
        .filter { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.alternateSetting == 0 }
    private val descriptors = UsbAudioDescriptors.parse(connection.rawDescriptors ?: ByteArray(0))
    private val isFullSpeed = UsbAudioNative.getSpeed(connection.fileDescriptor) == UsbAudioNative.USB_SPEED_FULL
    private var activeFormat: UsbAudioDescriptors.InputFormat? = null

    lateinit var capabilities: UsbAudioCapabilities
        private set

    private fun initialize() {
        // the driver in the kernel needs all of them to work, so it has to be all or none
        for (audioInterface in audioInterfaces) {
            if (!connection.claimInterface(audioInterface, true)) {
                throw AudioInputException("Can't get access to interface ${audioInterface.id}")
            }
        }

        val sampleRates = descriptors.formats.flatMap(::getSampleRates).distinct().sorted()
        if (sampleRates.isEmpty()) {
            throw AudioInputException("${device.productName} has no supported input")
        }
        capabilities = UsbAudioCapabilities(
            channelMask = channelMaskFor(descriptors.formats.maxOf { it.channelCount }),
            sampleRates = sampleRates,
            encodings = descriptors.formats.map { encodingFor(it) }.distinct(),
        )
    }

    /**
     * Makes the device send audio
     * @param channels have to be available at least
     * @return the format that is now active
     */
    fun startStreaming(sampleRate: Int, encoding: Int, channels: ChannelMask): UsbAudioDescriptors.InputFormat {
        val format = descriptors.formats
            .filter { encodingFor(it) == encoding && channels in channelMaskFor(it.channelCount) && fits(sampleRate, it) }
            .minByOrNull { it.channelCount }
            ?: throw AudioInputException("No format with $sampleRate Hz, encoding $encoding and $channels")

        setSampleRate(format, sampleRate)
        selectAlternateSetting(format.interfaceId, format.alternateSetting)
        activeFormat = format
        return format
    }

    /** @return a stream for use with [UsbAudioNative] */
    fun startTransfers(format: UsbAudioDescriptors.InputFormat, sampleRate: Int): Long {
        val stream = UsbAudioNative.start(
            fd = connection.fileDescriptor,
            endpointAddress = format.endpointAddress,
            maxPacketSize = format.maxPacketSize,
            packetsPerSecond = format.packetsPerSecond(isFullSpeed),
            frameSize = format.frameSizeInBytes,
            sampleRate = sampleRate,
        )
        // memory addresses can be negative, too
        if (stream in -MAX_ERRNO..0) {
            throw AudioInputException("Can't receive audio, error ${-stream}")
        }
        return stream
    }

    private fun selectAlternateSetting(interfaceId: Int, alternateSetting: Int) {
        val usbInterface = (0 until device.interfaceCount)
            .map(device::getInterface)
            .first { it.id == interfaceId && it.alternateSetting == alternateSetting }
        if (!connection.setInterface(usbInterface)) {
            throw AudioInputException("Can't select alternate setting $alternateSetting of interface $interfaceId")
        }
    }

    private fun fits(sampleRate: Int, format: UsbAudioDescriptors.InputFormat): Boolean {
        val packetsPerSecond = format.packetsPerSecond(isFullSpeed)
        val maxFramesPerPacket = (sampleRate + packetsPerSecond - 1) / packetsPerSecond
        return maxFramesPerPacket * format.frameSizeInBytes <= format.maxPacketSize
    }

    private fun resolveClock(format: UsbAudioDescriptors.InputFormat): UsbAudioDescriptors.Clock.Source {
        return descriptors.resolveClock(format) { selectorId ->
            getControl(format, REQUEST_CURRENT, CONTROL_CLOCK_SELECTOR, selectorId, 1)?.get()?.toInt()
        } ?: throw AudioInputException("Can't determine the clock of ${device.productName}")
    }

    private fun getSampleRates(format: UsbAudioDescriptors.InputFormat): List<Int> {
        val clock = resolveClock(format)
        val currentRate = getCurrentSampleRate(format, clock)
        if (!clock.isRateAdjustable) {
            return listOfNotNull(currentRate)
        }

        // minimum, maximum and step width, each with 4 bytes
        val ranges = getControl(format, REQUEST_RANGE, CONTROL_SAMPLE_RATE, clock.id, 2 + 12 * MAX_RANGES)
            ?: return listOfNotNull(currentRate)
        val nRanges = (ranges.getShort().toInt() and 0xFFFF).coerceAtMost(ranges.remaining() / 12)
        val supported = List(nRanges) {
            val min = ranges.getInt()
            val max = ranges.getInt()
            ranges.getInt()
            min..max
        }
        return COMMON_SAMPLE_RATES.filter { rate -> supported.any { rate in it } && fits(rate, format) }
    }

    private fun setSampleRate(format: UsbAudioDescriptors.InputFormat, sampleRate: Int) {
        val clock = resolveClock(format)
        if (clock.isRateAdjustable) {
            val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sampleRate).array()
            connection.controlTransfer(
                REQUEST_TYPE_SET, REQUEST_CURRENT, CONTROL_SAMPLE_RATE shl 8, (clock.id shl 8) or format.controlInterfaceId,
                data, data.size, CONTROL_TIMEOUT_MILLIS,
            )
        }

        // some devices need a moment to switch
        val deadline = SystemClock.elapsedRealtime() + RATE_CHANGE_TIMEOUT_MILLIS
        while (true) {
            val actualRate = getCurrentSampleRate(format, clock)
            if (actualRate == sampleRate) {
                return
            }
            if (SystemClock.elapsedRealtime() > deadline) {
                throw AudioInputException("${device.productName} runs with $actualRate Hz instead of $sampleRate Hz")
            }
            Thread.sleep(20)
        }
    }

    private fun getCurrentSampleRate(format: UsbAudioDescriptors.InputFormat, clock: UsbAudioDescriptors.Clock.Source): Int? {
        return getControl(format, REQUEST_CURRENT, CONTROL_SAMPLE_RATE, clock.id, 4)?.takeIf { it.remaining() == 4 }?.getInt()
    }

    private fun getControl(format: UsbAudioDescriptors.InputFormat, request: Int, control: Int, entityId: Int, maxSize: Int): ByteBuffer? {
        val data = ByteArray(maxSize)
        val size = connection.controlTransfer(
            REQUEST_TYPE_GET, request, control shl 8, (entityId shl 8) or format.controlInterfaceId,
            data, maxSize, CONTROL_TIMEOUT_MILLIS,
        )
        // everything that is requested here has at least that size, other than the position of a clock selector
        if (size < 1 || (size < 2 && maxSize > 1)) {
            return null
        }
        return ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
    }

    override fun close() {
        try {
            activeFormat?.let { selectAlternateSetting(it.interfaceId, 0) }
        }
        catch (_: AudioInputException) {
            // most likely, the device was disconnected
        }
        audioInterfaces.forEach(connection::releaseInterface)
        // Some versions of android give each interface back to the kernel as soon as it's released. The kernel then leaves
        // out those that were still claimed here, or takes the wrong one for the controls. So undo that first.
        audioInterfaces.forEach { UsbAudioNative.detachKernelDriver(connection.fileDescriptor, it.id) }
        // the same order as when the device is connected;
        // fails for the interfaces that the kernel already took care of along with a previous one
        audioInterfaces.forEach { UsbAudioNative.attachKernelDriver(connection.fileDescriptor, it.id) }
        connection.close()
        access.release()
        Log.i(javaClass.name, "Released ${device.productName}")
    }

    companion object {
        /**
         * Taking over an interface also works if this app itself is using it already, that would break the recording.
         */
        private val access = Semaphore(1)
        private const val ACCESS_TIMEOUT_SECONDS = 3L

        private const val REQUEST_TYPE_SET = 0x21
        private const val REQUEST_TYPE_GET = 0xA1
        private const val REQUEST_CURRENT = 1
        private const val REQUEST_RANGE = 2
        private const val CONTROL_SAMPLE_RATE = 1
        private const val CONTROL_CLOCK_SELECTOR = 1
        private const val MAX_RANGES = 32
        private const val CONTROL_TIMEOUT_MILLIS = 500
        private const val RATE_CHANGE_TIMEOUT_MILLIS = 1000
        private const val MAX_ERRNO = 4095L
        private val COMMON_SAMPLE_RATES = listOf(44100, 48000, 88200, 96000, 176400, 192000)

        /** @throws AudioInputException */
        fun open(usbManager: UsbManager, device: UsbDevice): UsbAudioConnection {
            if (!access.tryAcquire(ACCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw AudioInputException("A USB device is in use already")
            }
            val connection = try {
                usbManager.openDevice(device)
            }
            catch (e: SecurityException) {
                access.release()
                throw AudioInputException("No permission to access ${device.productName}", e)
            }
            if (connection == null) {
                access.release()
                throw AudioInputException("Can't open ${device.productName}")
            }

            val audioConnection = UsbAudioConnection(device, connection)
            try {
                audioConnection.initialize()
            }
            catch (e: Throwable) {
                audioConnection.close()
                throw e
            }
            return audioConnection
        }

        private fun channelMaskFor(channelCount: Int) = ChannelMask(((1L shl channelCount) - 1).toInt())

        private fun encodingFor(format: UsbAudioDescriptors.InputFormat): Int = when (format.sampleSizeInBytes) {
            2 -> AudioFormat.ENCODING_PCM_16BIT
            3 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            4 -> AudioFormat.ENCODING_PCM_32BIT
            else -> throw RuntimeException("unsupported sample size, shouldn't have been offered")
        }
    }
}
