package io.github.tmarsteel.hqrecorder.recording

import android.media.AudioDeviceInfo
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * A channel index mask (see [android.media.AudioFormat.Builder.setChannelIndexMask]): bit `n - 1` selects
 * [Channel] `n` of the device. In the frames delivered by [android.media.AudioRecord], the selected channels
 * appear in ascending order.
 */
@Parcelize
@JvmInline
value class ChannelMask(val mask: Int) : Parcelable, Comparable<ChannelMask> {
    fun isSubsetOf(other: ChannelMask): Boolean = (other.mask and this.mask) == this.mask
    operator fun contains(channel: Channel): Boolean = (mask and channel.maskForChannel) == channel.maskForChannel
    operator fun contains(otherMask: ChannelMask): Boolean = (mask and otherMask.mask) == otherMask.mask

    val channels: Sequence<Channel> get()= Channel.all.filter { it in this }
    val count: Int get()= mask.countOneBits()

    operator fun plus(channel: Channel): ChannelMask = ChannelMask(
        mask or channel.maskForChannel
    )

    override fun toString(): String {
        val hwChannels = channels.toList().sorted()
        val isContiguous = hwChannels.isNotEmpty() && hwChannels.last().number - hwChannels.first().number + 1 == hwChannels.size
        return when {
            hwChannels.size == 1 -> "hardware channel ${hwChannels.single()}"
            hwChannels.size == 2 -> "hardware channels ${hwChannels[0]} + ${hwChannels[1]}"
            isContiguous -> "hardware channels ${hwChannels.first()}-${hwChannels.last()}"
            else -> "hardware channels ${hwChannels.joinToString(separator = ", ")}"
        }
    }

    override fun compareTo(other: ChannelMask): Int {
        return this.count.compareTo(other.count)
    }

    companion object {
        /**
         * The maximum number of channels [android.media.AudioFormat.Builder.setChannelIndexMask] accepts
         * (`AudioSystem.FCC_24`, a hidden API).
         */
        const val MAX_CHANNEL_COUNT = 24

        /**
         * All channel index masks that can be used to record from [audioDevice].
         *
         * Multichannel devices (e.g. USB audio interfaces) report their full channel count only through
         * [AudioDeviceInfo.getChannelIndexMasks]; [AudioDeviceInfo.getChannelMasks] contains positional masks,
         * which for inputs go no further than stereo. Devices that report only positional masks or channel counts
         * are covered by deriving the equivalent index masks from those.
         */
        fun getSupportedMasksFor(audioDevice: AudioDeviceInfo): Set<ChannelMask> {
            val channelCounts = audioDevice.channelIndexMasks.map(Int::countOneBits) +
                audioDevice.channelCounts.toList() +
                audioDevice.channelMasks.map(Int::countOneBits)

            return channelCounts
                .map { it.coerceAtMost(MAX_CHANNEL_COUNT) }
                .filter { it > 0 }
                .map(::firstNChannels)
                .toSet()
        }

        /**
         * @return [getSupportedMasksFor], but omitting those that are strict subsets of another mask already in the list
         */
        fun getUniqueMasksFor(audioDevice: AudioDeviceInfo): Set<ChannelMask> {
            val masks = mutableSetOf<ChannelMask>()
            for (objMask in getSupportedMasksFor(audioDevice).sortedByDescending { it.count }) {
                if (masks.none { objMask != it && objMask.isSubsetOf(it) }) {
                    masks.add(objMask)
                }
            }

            return masks
        }

        private fun firstNChannels(n: Int): ChannelMask = ChannelMask((1 shl n) - 1)

        fun forChannels(channels: Iterable<Channel>): ChannelMask {
            var mask = EMPTY
            for (channel in channels) {
                mask += channel
            }

            return mask
        }

        val EMPTY = ChannelMask(0)
    }
}