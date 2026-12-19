package io.github.tmarsteel.hqrecorder.util

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import io.github.tmarsteel.hqrecorder.recording.TakeRecorderRunnable
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.text.DecimalFormat
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiConsumer
import java.util.function.BinaryOperator
import java.util.function.Function
import java.util.function.Supplier
import java.util.stream.Collector
import java.util.stream.Stream
import java.util.stream.StreamSupport
import kotlin.math.absoluteValue
import kotlin.math.log10

/**
 * [AudioRecord.getMinBufferSize] only accepts positional channel masks, so this computes it for mono
 * and scales it to the channel count. This also works for formats using a channel index mask.
 */
val AudioFormat.minBufferSizeInBytes: Int get() {
    val monoMinBufferSize = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, encoding)
    check(monoMinBufferSize > 0) { "AudioRecord.getMinBufferSize failed with $monoMinBufferSize for $this" }
    return monoMinBufferSize * channelCount
}
val AudioFormat.bytesPerSecond: Int get() = frameSizeInBytes * sampleRate

fun <R> FloatBuffer.fold(initial: R, accumulate: (R, Float) -> R): R {
    var result = initial
    while (hasRemaining()) {
        result = accumulate(result, get())
    }

    return result
}

fun FloatBuffer.stream(): Stream<Float> {
    return StreamSupport.stream(FloatBufferSpliterator(this, position(), limit()), false)
}

fun accumulatingFloat(combiner: (Float, Float) -> Float): Collector<Float, *, Float> = object : Collector<Float, AtomicReference<Float?>, Float> {
    override fun accumulator(): BiConsumer<AtomicReference<Float?>, Float> = BiConsumer { acc, v ->
        val accV = acc.getPlain()
        if (accV == null) {
            acc.setPlain(v)
        } else {
            acc.setPlain(combiner(accV, v))
        }
    }

    override fun characteristics(): Set<Collector.Characteristics> =setOf(Collector.Characteristics.CONCURRENT, Collector.Characteristics.UNORDERED)

    override fun combiner(): BinaryOperator<AtomicReference<Float?>> = BinaryOperator { a, b ->
        val aV = a.getPlain()
        val bV = a.getPlain()
        if (aV == null || bV == null) b else {
            AtomicReference(combiner(aV, bV))
        }
    }

    override fun finisher(): Function<AtomicReference<Float?>, Float> = Function { acc -> acc.getPlain() ?: 0.0f }
    override fun supplier(): Supplier<AtomicReference<Float?>> = Supplier { AtomicReference<Float?>(null) }
}

data object FloatCollectors {
    val AVERAGING = accumulatingFloat { a, b -> a / 2.0f + b / 2.0f }
    val MAXING = accumulatingFloat { a, b -> a.coerceAtLeast(b) }
}

val AudioDeviceInfo.humanLabel: String get() {
    val typeStr = when (type) {
        AudioDeviceInfo.TYPE_FM_TUNER -> "FM radio receiver"
        AudioDeviceInfo.TYPE_IP,
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "networked"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Microphone"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line-In (analog)"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line-In (digital)"
        AudioDeviceInfo.TYPE_AUX_LINE -> "Aux-In"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth"
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC, -> "HDMI"
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        AudioDeviceInfo.TYPE_DOCK -> "Dock (digital)"
        AudioDeviceInfo.TYPE_DOCK_ANALOG -> "Dock (digital)"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin microphone"
        AudioDeviceInfo.TYPE_TV_TUNER -> "TV signal"
        AudioDeviceInfo.TYPE_TELEPHONY -> "call audio"
        AudioDeviceInfo.TYPE_BUS -> "other external"
        else -> null
    }
    val typeAndOrAddressStr = when {
        typeStr == null && address.isEmpty() -> ""
        typeStr == null -> " ($address)"
        address.isEmpty() -> " ($typeStr)"
        else -> " ($typeStr $address)"
    }
    return "$productName${typeAndOrAddressStr}"
}

private val decibelNumberFormat = (DecimalFormat.getNumberInstance() as DecimalFormat).also {
    it.applyPattern("#.#dB")
}
fun getSampleLevelAsDecibelText(sample: Float): String {
    val decibels = sample.absoluteValue.getRelationToInDecibels(Float.MAX_VALUE).coerceAtMost(0.0f)
    if (decibels == Float.NEGATIVE_INFINITY) {
        return "-inf"
    }
    if (decibels == 0.0f) {
        return "-0.0dB"
    }

    return decibelNumberFormat.format(decibels)
}

fun Float.getRelationToInDecibels(other: Float): Float {
    return (log10(toDouble() / other.toDouble()) * 20.0).toFloat()
}

/**
 * The sample value of [encoding] that is considered full scale, i.e. 0dB.
 */
private fun getFullScaleSample(encoding: Int): Float = when (encoding) {
    AudioFormat.ENCODING_PCM_8BIT -> 0x7F.toFloat()
    AudioFormat.ENCODING_PCM_16BIT -> 0x7FFF.toFloat()
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 0x7FFFFF.toFloat()
    // converters have 24 bits at most, so this is the highest value they deliver
    AudioFormat.ENCODING_PCM_32BIT -> 0x7FFFFF00.toFloat()
    AudioFormat.ENCODING_PCM_FLOAT -> 1.0f
    else -> throw RuntimeException("unsupported format")
}

/**
 * @param sampleValue a sample in the value range of [encoding]
 * @return the level of the sample, where [Float.MAX_VALUE] is full scale (or beyond)
 */
private fun getSampleLevel(sampleValue: Float, encoding: Int): Float {
    return (sampleValue.absoluteValue / getFullScaleSample(encoding)).coerceAtMost(1.0f) * Float.MAX_VALUE
}

/**
 * reads one sample of the size [sampleSizeInBytes] from [src] starting at [off] and determines its level, that is the
 * absolute value where [Float.MAX_VALUE] is full scale.
 * @param encoding see [AudioFormat.getEncoding]
 */
fun convertSampleToFloat32(src: ByteArray, off: Int, sampleSizeInBytes: Int, encoding: Int): Float {
    // the input data is LE. The most significant byte carries the sign, so it must not be masked
    val value = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> {
            assert(sampleSizeInBytes == 1)
            // is unsigned, in contrast to all others
            ((src[off].toInt() and 0xFF) - 0x80).toFloat()
        }
        AudioFormat.ENCODING_PCM_16BIT -> {
            assert(sampleSizeInBytes == 2)
            ((src[off + 1].toInt() shl 8) or (src[off].toInt() and 0xFF)).toFloat()
        }
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            assert(sampleSizeInBytes == 3)
            ((src[off + 2].toInt() shl 16) or ((src[off + 1].toInt() and 0xFF) shl 8) or (src[off].toInt() and 0xFF)).toFloat()
        }
        AudioFormat.ENCODING_PCM_32BIT -> {
            assert(sampleSizeInBytes == 4)
            readIntLE(src, off).toFloat()
        }
        AudioFormat.ENCODING_PCM_FLOAT -> {
            assert(sampleSizeInBytes == 4)
            Float.fromBits(readIntLE(src, off))
        }
        else -> throw RuntimeException("unsupported format")
    }
    return getSampleLevel(value, encoding)
}

private fun readIntLE(src: ByteArray, off: Int): Int {
    return (src[off + 3].toInt() shl 24) or
        ((src[off + 2].toInt() and 0xFF) shl 16) or
        ((src[off + 1].toInt() and 0xFF) shl 8) or
        (src[off].toInt() and 0xFF)
}

/**
 * Given a buffer that points to the start of a frame where a single sample is [sampleSizeInBytes] long,
 * writes the bytes that correspond to the sample with index [sampleIndexInFrame] to [dst], starting at index [dstOff].
 * @param sampleSizeInBytes see [AudioFormat.getEncoding] and [TakeRecorderRunnable.Companion.SAMPLE_SIZE_IN_BYTES_BY_ENCODING]
 * @param dst should be 4 bytes of size to be able to accommodate all encodings
 */
fun extractSampleBytes(
    compoundFrame: ByteBuffer,
    sampleSizeInBytes: Int,
    sampleIndexInFrame: Int,
    dst: ByteArray,
    dstOff: Int,
) {
    val indexOfFirst = sampleIndexInFrame * sampleSizeInBytes
    val indexOfLast = indexOfFirst + sampleSizeInBytes - 1
    if (compoundFrame.remaining() < indexOfLast) {
        throw BufferUnderflowException()
    }

    for (byteIndex in 0 until sampleSizeInBytes) {
        dst[dstOff + byteIndex] = compoundFrame.get(compoundFrame.position() + indexOfFirst + byteIndex)
    }
}

/**
 * Copies the samples of one channel out of a block of interleaved audio. This has to process hundreds of thousands of
 * samples per second, hence the simple loops: calling e.g. [extractSampleBytes] for every sample is many times slower.
 *
 * @param srcOff index of the first byte of the first sample to copy
 * @param srcStride number of bytes from one sample of the channel to the next in [src], i.e. the frame size
 * @param dstStride like [srcStride], but for [dst]
 * @return the highest level of all the copied samples, see [convertSampleToFloat32]
 */
fun copyChannel(
    src: ByteArray,
    srcOff: Int,
    srcStride: Int,
    dst: ByteArray,
    dstOff: Int,
    dstStride: Int,
    nFrames: Int,
    encoding: Int,
): Float {
    var s = srcOff
    var d = dstOff
    var min = 0
    var max = 0
    when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> repeat(nFrames) {
            val byte0 = src[s]
            dst[d] = byte0
            val value = (byte0.toInt() and 0xFF) - 0x80
            if (value > max) max = value else if (value < min) min = value
            s += srcStride
            d += dstStride
        }
        AudioFormat.ENCODING_PCM_16BIT -> repeat(nFrames) {
            val byte0 = src[s]
            val byte1 = src[s + 1]
            dst[d] = byte0
            dst[d + 1] = byte1
            val value = (byte1.toInt() shl 8) or (byte0.toInt() and 0xFF)
            if (value > max) max = value else if (value < min) min = value
            s += srcStride
            d += dstStride
        }
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> repeat(nFrames) {
            val byte0 = src[s]
            val byte1 = src[s + 1]
            val byte2 = src[s + 2]
            dst[d] = byte0
            dst[d + 1] = byte1
            dst[d + 2] = byte2
            val value = (byte2.toInt() shl 16) or ((byte1.toInt() and 0xFF) shl 8) or (byte0.toInt() and 0xFF)
            if (value > max) max = value else if (value < min) min = value
            s += srcStride
            d += dstStride
        }
        AudioFormat.ENCODING_PCM_32BIT -> repeat(nFrames) {
            val byte0 = src[s]
            val byte1 = src[s + 1]
            val byte2 = src[s + 2]
            val byte3 = src[s + 3]
            dst[d] = byte0
            dst[d + 1] = byte1
            dst[d + 2] = byte2
            dst[d + 3] = byte3
            val value = (byte3.toInt() shl 24) or ((byte2.toInt() and 0xFF) shl 16) or ((byte1.toInt() and 0xFF) shl 8) or (byte0.toInt() and 0xFF)
            if (value > max) max = value else if (value < min) min = value
            s += srcStride
            d += dstStride
        }
        AudioFormat.ENCODING_PCM_FLOAT -> {
            var peak = 0.0f
            repeat(nFrames) {
                val byte0 = src[s]
                val byte1 = src[s + 1]
                val byte2 = src[s + 2]
                val byte3 = src[s + 3]
                dst[d] = byte0
                dst[d + 1] = byte1
                dst[d + 2] = byte2
                dst[d + 3] = byte3
                val bits = (byte3.toInt() shl 24) or ((byte2.toInt() and 0xFF) shl 16) or ((byte1.toInt() and 0xFF) shl 8) or (byte0.toInt() and 0xFF)
                val value = Float.fromBits(bits and Int.MAX_VALUE) // without the sign
                if (value > peak) peak = value
                s += srcStride
                d += dstStride
            }
            return getSampleLevel(peak, encoding)
        }
        else -> throw RuntimeException("unsupported format")
    }
    return maxOf(getSampleLevel(min.toFloat(), encoding), getSampleLevel(max.toFloat(), encoding))
}
