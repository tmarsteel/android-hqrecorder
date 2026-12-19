package io.github.tmarsteel.hqrecorder.recording.usb

/**
 * The parts of the descriptors of a USB device that are needed to record audio from it. Only supports devices that
 * implement version 2 of the USB audio class; that includes almost all interfaces with many channels or high sampling
 * rates.
 *
 * @param formats the ways in which the device can deliver audio; empty if the device cannot record or isn't supported
 */
class UsbAudioDescriptors private constructor(
    val formats: List<InputFormat>,
    private val clocks: Map<Int, Clock>,
) {
    data class InputFormat(
        /** of the interface that delivers the audio */
        val interfaceId: Int,
        val alternateSetting: Int,
        val endpointAddress: Int,
        /** in bytes */
        val maxPacketSize: Int,
        /** see `bInterval` in the USB specification */
        val interval: Int,
        val channelCount: Int,
        val sampleSizeInBytes: Int,
        /** of the interface through which the device is controlled */
        val controlInterfaceId: Int,
        val clockId: Int,
    ) {
        val frameSizeInBytes: Int get() = channelCount * sampleSizeInBytes

        fun packetsPerSecond(isFullSpeed: Boolean): Int {
            return (if (isFullSpeed) 1000 else 8000) shr (interval - 1)
        }
    }

    sealed interface Clock {
        data class Source(val id: Int, val isRateAdjustable: Boolean) : Clock

        /** Chooses one of multiple other clocks */
        data class Selector(val id: Int, val inputs: List<Int>) : Clock
    }

    /**
     * @param getSelectedInput returns which input of the clock selector with the given ID is selected, starting at 1
     * @return the clock that determines the sampling rate of [format]; null if it can't be determined
     */
    fun resolveClock(format: InputFormat, getSelectedInput: (Int) -> Int?): Clock.Source? {
        var id = format.clockId
        // a device with a loop in its clocks is broken, but must not freeze the app
        repeat(clocks.size) {
            when (val clock = clocks[id]) {
                is Clock.Source -> return clock
                is Clock.Selector -> id = getSelectedInput(clock.id)?.let { clock.inputs.getOrNull(it - 1) } ?: return null
                null -> return null
            }
        }
        return null
    }

    companion object {
        private const val TYPE_INTERFACE = 0x04
        private const val TYPE_ENDPOINT = 0x05
        private const val TYPE_CLASS_SPECIFIC_INTERFACE = 0x24

        private const val CLASS_AUDIO = 1
        private const val SUBCLASS_AUDIO_CONTROL = 1
        private const val SUBCLASS_AUDIO_STREAMING = 2
        private const val PROTOCOL_AUDIO_VERSION_2 = 0x20

        private const val CONTROL_INPUT_TERMINAL = 0x02
        private const val CONTROL_OUTPUT_TERMINAL = 0x03
        private const val CONTROL_CLOCK_SOURCE = 0x0A
        private const val CONTROL_CLOCK_SELECTOR = 0x0B
        private const val STREAMING_GENERAL = 0x01
        private const val STREAMING_FORMAT_TYPE = 0x02
        private const val FORMAT_TYPE_I = 1

        /** @param raw see [android.hardware.usb.UsbDeviceConnection.getRawDescriptors] */
        fun parse(raw: ByteArray): UsbAudioDescriptors {
            val clocks = HashMap<Int, Clock>()
            val clockIdByTerminal = HashMap<Int, Int>()
            var controlInterfaceId: Int? = null
            var currentInterface: Descriptor? = null
            var general: Descriptor? = null
            var formatType: Descriptor? = null
            val unresolvedFormats = ArrayList<Pair<Int, InputFormat>>()

            for (descriptor in split(raw)) {
                val isAudio = currentInterface != null && currentInterface.u8(5) == CLASS_AUDIO && currentInterface.u8(7) == PROTOCOL_AUDIO_VERSION_2
                val isControl = isAudio && currentInterface.u8(6) == SUBCLASS_AUDIO_CONTROL
                val isStreaming = isAudio && currentInterface.u8(6) == SUBCLASS_AUDIO_STREAMING
                when (descriptor.type) {
                    TYPE_INTERFACE -> {
                        currentInterface = descriptor.takeIf { it.size >= 9 }
                        general = null
                        formatType = null
                    }
                    TYPE_CLASS_SPECIFIC_INTERFACE if isControl -> {
                        controlInterfaceId = currentInterface.u8(2)
                        when (descriptor.u8(2)) {
                            CONTROL_INPUT_TERMINAL -> clockIdByTerminal[descriptor.u8(3)] = descriptor.u8(7)
                            CONTROL_OUTPUT_TERMINAL -> clockIdByTerminal[descriptor.u8(3)] = descriptor.u8(8)
                            CONTROL_CLOCK_SOURCE -> {
                                val id = descriptor.u8(3)
                                // the lowest two bits: 1 = readable, 3 = also writable
                                clocks[id] = Clock.Source(id, descriptor.u8(5) and 3 == 3)
                            }
                            CONTROL_CLOCK_SELECTOR -> {
                                val id = descriptor.u8(3)
                                clocks[id] = Clock.Selector(id, List(descriptor.u8(4)) { descriptor.u8(5 + it) })
                            }
                        }
                    }
                    TYPE_CLASS_SPECIFIC_INTERFACE if isStreaming -> when (descriptor.u8(2)) {
                        STREAMING_GENERAL -> general = descriptor
                        STREAMING_FORMAT_TYPE -> formatType = descriptor
                    }
                    TYPE_ENDPOINT if isStreaming && general != null && formatType != null -> {
                        val address = descriptor.u8(2)
                        val attributes = descriptor.u8(3)
                        val isInput = address and 0x80 != 0
                        val isIsochronous = attributes and 0b11 == 1
                        val isFeedback = (attributes shr 4) and 0b11 == 1
                        val isPcm = general.u8(5) == FORMAT_TYPE_I && general.u8(6) and 1 != 0
                        val sampleSizeInBytes = formatType.u8(4)
                        if (isInput && isIsochronous && !isFeedback && isPcm && sampleSizeInBytes in 2..4 && general.u8(10) in 1..32 && descriptor.u8(6) in 1..4) {
                            val packetSize = descriptor.u8(4) or (descriptor.u8(5) shl 8)
                            unresolvedFormats += general.u8(3) to InputFormat(
                                interfaceId = currentInterface.u8(2),
                                alternateSetting = currentInterface.u8(3),
                                endpointAddress = address,
                                // bits 11 and 12: additional transactions, each with the same size
                                maxPacketSize = (packetSize and 0x7FF) * (1 + (packetSize shr 11 and 0b11)),
                                interval = descriptor.u8(6),
                                channelCount = general.u8(10),
                                sampleSizeInBytes = sampleSizeInBytes,
                                controlInterfaceId = -1,
                                clockId = -1,
                            )
                        }
                    }
                }
            }

            val formats = unresolvedFormats.mapNotNull { (terminalId, format) ->
                format.copy(
                    controlInterfaceId = controlInterfaceId ?: return@mapNotNull null,
                    clockId = clockIdByTerminal[terminalId] ?: return@mapNotNull null,
                )
            }
            return UsbAudioDescriptors(formats, clocks)
        }

        private fun split(raw: ByteArray): Sequence<Descriptor> = sequence {
            var offset = 0
            while (offset + 2 <= raw.size) {
                val size = raw[offset].toInt() and 0xFF
                if (size < 2 || offset + size > raw.size) {
                    return@sequence
                }
                yield(Descriptor(raw, offset, size))
                offset += size
            }
        }

        private class Descriptor(private val raw: ByteArray, private val offset: Int, val size: Int) {
            val type: Int get() = u8(1)

            /** @return 0 if the descriptor is too short */
            fun u8(index: Int): Int = if (index < size) raw[offset + index].toInt() and 0xFF else 0
        }
    }
}
