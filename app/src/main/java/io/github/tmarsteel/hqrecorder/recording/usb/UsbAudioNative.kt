package io.github.tmarsteel.hqrecorder.recording.usb

import java.nio.ByteBuffer

/**
 * See `src/main/cpp`. Android's own USB API doesn't support isochronous transfers, which audio devices use.
 * All functions return a negative errno on error.
 */
internal object UsbAudioNative {
    init {
        System.loadLibrary("hqrecorder_usb")
    }

    /** `enum usb_device_speed` in `linux/usb/ch9.h` */
    const val USB_SPEED_FULL = 2

    /** `errno` when the device has been disconnected */
    const val ENODEV = 19

    external fun getSpeed(fd: Int): Int

    /** Makes the kernel stop using the interface; fails if it doesn't */
    external fun detachKernelDriver(fd: Int, interfaceId: Int): Int

    /** Lets the kernel use the interface again, as if the device had just been connected */
    external fun attachKernelDriver(fd: Int, interfaceId: Int): Int

    /** @return a handle for the other functions */
    external fun start(fd: Int, endpointAddress: Int, maxPacketSize: Int, packetsPerSecond: Int, frameSize: Int, sampleRate: Int): Long

    /**
     * @param dst a direct buffer, the audio is written to its start
     * @return the number of bytes
     */
    external fun read(stream: Long, dst: ByteBuffer): Int
    external fun getPacketsLost(stream: Long): Long
    external fun getQueueRanDry(stream: Long): Long
    external fun stop(stream: Long)
}
