package io.github.tmarsteel.hqrecorder.recording.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbAudioDescriptorsTest {
    @Test
    fun readsTheInputOfTheUmc1820() {
        val descriptors = UsbAudioDescriptors.parse(UMC1820)

        val format = descriptors.formats.single()
        assertEquals(
            UsbAudioDescriptors.InputFormat(
                interfaceId = 2,
                alternateSetting = 1,
                endpointAddress = 0x82,
                maxPacketSize = 520,
                interval = 1,
                channelCount = 10,
                sampleSizeInBytes = 4,
                controlInterfaceId = 0,
                clockId = 0x28,
            ),
            format,
        )
        assertEquals(40, format.frameSizeInBytes)
        assertEquals(8000, format.packetsPerSecond(isFullSpeed = false))
    }

    @Test
    fun resolvesTheSelectedClock() {
        val descriptors = UsbAudioDescriptors.parse(UMC1820)
        val format = descriptors.formats.single()

        assertEquals(UsbAudioDescriptors.Clock.Source(0x29, isRateAdjustable = true), descriptors.resolveClock(format) { if (it == 0x28) 1 else null })
        assertEquals(0x2A, descriptors.resolveClock(format) { 2 }?.id)
        assertNull(descriptors.resolveClock(format) { 3 })
        assertNull(descriptors.resolveClock(format) { null })
    }

    @Test
    fun toleratesIncompleteDescriptors() {
        for (size in UMC1820.indices) {
            UsbAudioDescriptors.parse(UMC1820.copyOf(size))
        }
        assertEquals(0, UsbAudioDescriptors.parse(ByteArray(64)).formats.size)
    }

    companion object {
        /** as reported by the device */
        private val UMC1820 = """
            12 01 01 02 EF 02 01 40 97 13 14 05 00 01 01 03 02 01 09 02 CC 01 06 01 00 C0 00 08 0B 00 03 01
            00 20 00 09 04 00 00 01 01 01 20 03 09 24 01 00 02 08 C8 00 00 08 24 0A 29 03 07 00 09 08 24 0A
            2A 00 07 00 0A 09 24 0B 28 02 29 2A 03 08 11 24 02 02 01 01 00 28 0C 00 00 00 00 0F 00 00 06 3A
            24 06 0A 02 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00
            0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 00 0C 24 03 14 01 03 00
            0A 28 00 00 00 11 24 02 01 01 02 00 28 0A 00 00 00 00 23 00 00 00 32 24 06 0B 01 0F 00 00 00 0F
            00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F 00 00 00 0F
            00 00 00 0F 00 00 00 00 0C 24 03 16 01 01 00 0B 28 00 00 07 07 05 83 03 06 00 08 09 04 01 00 00
            01 02 20 04 09 04 01 01 02 01 02 20 04 10 24 01 02 00 01 01 00 00 00 0C 00 00 00 00 0F 06 24 02
            01 03 18 07 05 01 05 D4 01 01 08 25 01 00 00 02 08 00 07 05 81 11 04 00 04 09 04 02 00 00 01 02
            20 05 09 04 02 01 01 01 02 20 05 10 24 01 16 00 01 01 00 00 00 0A 00 00 00 00 23 06 24 02 01 04
            18 07 05 82 05 08 02 01 08 25 01 00 00 02 08 00 09 04 03 00 00 01 01 00 00 09 24 01 00 01 09 00
            01 04 09 04 04 00 02 01 03 00 00 07 24 01 00 01 41 00 06 24 02 01 01 00 06 24 02 02 02 0E 09 24
            03 01 03 01 02 01 00 09 24 03 02 04 01 01 01 0D 09 05 02 02 00 02 00 00 00 05 25 01 01 01 09 05
            84 02 00 02 00 00 00 05 25 01 01 03 09 04 05 00 00 FE 01 01 0C 09 21 0F FA 00 40 00 10 01
        """.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
    }
}
