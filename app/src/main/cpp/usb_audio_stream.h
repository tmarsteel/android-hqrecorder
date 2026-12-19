#ifndef HQRECORDER_USB_AUDIO_STREAM_H
#define HQRECORDER_USB_AUDIO_STREAM_H

#include <stdint.h>

/**
 * Receives audio from an isochronous USB endpoint, directly through usbfs. Neither the USB audio driver of the kernel
 * nor the audio system of android are involved.
 *
 * Not thread safe: all functions must be called by one thread at a time.
 */
struct usb_audio_stream;

struct usb_audio_stream_config {
    /** of the opened device; the interface of the endpoint must be claimed and the alternate setting be selected */
    int fd;
    uint8_t endpoint_address;
    /** the maximum number of bytes in one packet */
    int max_packet_size;
    /** how many packets the device sends per second */
    int packets_per_second;
    int frame_size;
    int sample_rate;
};

struct usb_audio_stream_stats {
    /** number of packets that didn't arrive intact, they are replaced with silence */
    int64_t packets_lost;
    /** how often the kernel had no buffers left to store audio in; an unknown amount of audio is missing there */
    int64_t queue_ran_dry;
};

/**
 * Starts to receive audio.
 * @param error if this returns NULL, is set to the errno
 */
struct usb_audio_stream *usb_audio_stream_start(const struct usb_audio_stream_config *config, int *error);

/**
 * Copies the audio that has arrived since the last call to dst, only entire frames, without waiting for more.
 * The kernel can store QUEUE_MILLIS of audio between two calls.
 * @param capacity size of dst in bytes, must be at least max_packet_size
 * @return the number of bytes; or a negative errno, -ENODEV if the device was disconnected
 */
int usb_audio_stream_read(struct usb_audio_stream *stream, uint8_t *dst, int capacity);

void usb_audio_stream_get_stats(const struct usb_audio_stream *stream, struct usb_audio_stream_stats *stats);

/** Stops receiving audio and frees all resources, except for the file descriptor. */
void usb_audio_stream_stop(struct usb_audio_stream *stream);

#endif
