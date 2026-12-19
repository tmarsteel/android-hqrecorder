#include "usb_audio_stream.h"

#include <errno.h>
#include <poll.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

/** How long one transfer is. The kernel only hands over transfers as a whole, so this adds to the latency. */
#define TRANSFER_MILLIS 4
/** How much audio the kernel can store until it is read. USB host controllers can't plan ahead a full second. */
#define QUEUE_MILLIS 500
#define N_TRANSFERS (QUEUE_MILLIS / TRANSFER_MILLIS)

struct transfer {
    /** has been returned by the kernel, but not been submitted again */
    bool completed;
    uint8_t *data;
    struct usbdevfs_urb *urb;
};

struct usb_audio_stream {
    struct usb_audio_stream_config config;
    int packets_per_transfer;
    struct transfer transfers[N_TRANSFERS];
    /** number of transfers currently owned by the kernel */
    int n_submitted;
    /** the transfer that has the oldest audio, and the first packet in there that hasn't been read yet */
    int next_transfer;
    int next_packet;
    /** once an error occurred, the stream can't be continued */
    int error;
    struct usb_audio_stream_stats stats;
};

static int submit(struct usb_audio_stream *stream, struct transfer *transfer) {
    struct usbdevfs_urb *urb = transfer->urb;
    const int n_packets = stream->packets_per_transfer;
    memset(urb, 0, sizeof(*urb) + n_packets * sizeof(struct usbdevfs_iso_packet_desc));
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = stream->config.endpoint_address;
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->buffer = transfer->data;
    urb->buffer_length = n_packets * stream->config.max_packet_size;
    urb->number_of_packets = n_packets;
    urb->usercontext = transfer;
    for (int i = 0; i < n_packets; i++) {
        urb->iso_frame_desc[i].length = stream->config.max_packet_size;
    }

    if (ioctl(stream->config.fd, USBDEVFS_SUBMITURB, urb) != 0) {
        return -errno;
    }
    transfer->completed = false;
    stream->n_submitted++;
    return 0;
}

/** @return 0 if a transfer was completed, otherwise a negative errno; -EAGAIN if there currently is none */
static int reap(struct usb_audio_stream *stream, bool wait) {
    struct usbdevfs_urb *urb = NULL;
    int result;
    if (!wait) {
        // some kernels (e.g. of samsung) write a log message each time USBDEVFS_REAPURBNDELAY returns EAGAIN.
        // When the device is disconnected, this returns an event, so the ioctl will return the error.
        struct pollfd poll_fd = { .fd = stream->config.fd, .events = POLLOUT };
        if (poll(&poll_fd, 1, 0) == 0) {
            return -EAGAIN;
        }
    }
    do {
        result = ioctl(stream->config.fd, wait ? USBDEVFS_REAPURB : USBDEVFS_REAPURBNDELAY, &urb);
    } while (result != 0 && errno == EINTR);
    if (result != 0) {
        return -errno;
    }
    // only here the kernel copies the audio, when the transfer is long complete
    ((struct transfer *) urb->usercontext)->completed = true;
    stream->n_submitted--;
    return 0;
}

struct usb_audio_stream *usb_audio_stream_start(const struct usb_audio_stream_config *config, int *error) {
    struct usb_audio_stream *stream = calloc(1, sizeof(*stream));
    if (stream == NULL) {
        *error = ENOMEM;
        return NULL;
    }
    stream->config = *config;
    stream->packets_per_transfer = config->packets_per_second * TRANSFER_MILLIS / 1000;
    if (stream->packets_per_transfer < 1) {
        stream->packets_per_transfer = 1;
    }

    for (int i = 0; i < N_TRANSFERS; i++) {
        struct transfer *transfer = &stream->transfers[i];
        transfer->data = malloc((size_t) stream->packets_per_transfer * config->max_packet_size);
        transfer->urb = malloc(sizeof(*transfer->urb) + stream->packets_per_transfer * sizeof(struct usbdevfs_iso_packet_desc));
        int result = transfer->data == NULL || transfer->urb == NULL ? -ENOMEM : submit(stream, transfer);
        if (result != 0) {
            *error = -result;
            usb_audio_stream_stop(stream);
            return NULL;
        }
    }
    return stream;
}

/** @return how many frames are missing if the packet with the given number, counted among all lost ones, is lost */
static int frames_in_lost_packet(const struct usb_audio_stream *stream, int64_t lost_packet) {
    const int64_t rate = stream->config.sample_rate;
    const int64_t pps = stream->config.packets_per_second;
    return (int) ((lost_packet + 1) * rate / pps - lost_packet * rate / pps);
}

int usb_audio_stream_read(struct usb_audio_stream *stream, uint8_t *dst, int capacity) {
    const struct usb_audio_stream_config *config = &stream->config;
    if (stream->error != 0) {
        return stream->error;
    }

    int result;
    while ((result = reap(stream, false)) == 0) { }
    if (result != -EAGAIN) {
        // what has been received until now can still be read
        stream->error = result;
    } else if (stream->n_submitted == 0) {
        stream->stats.queue_ran_dry++;
    }

    int n_bytes = 0;
    while (stream->transfers[stream->next_transfer].completed) {
        struct transfer *transfer = &stream->transfers[stream->next_transfer];
        for (; stream->next_packet < stream->packets_per_transfer; stream->next_packet++) {
            if (capacity - n_bytes < config->max_packet_size) {
                return n_bytes;
            }

            const struct usbdevfs_iso_packet_desc *packet = &transfer->urb->iso_frame_desc[stream->next_packet];
            if (packet->status == 0) {
                const int size = (int) packet->actual_length / config->frame_size * config->frame_size;
                memcpy(dst + n_bytes, transfer->data + (size_t) stream->next_packet * config->max_packet_size, size);
                n_bytes += size;
            } else if (stream->error == 0) {
                // keeps the length of the recording correct
                const int size = frames_in_lost_packet(stream, stream->stats.packets_lost) * config->frame_size;
                memset(dst + n_bytes, 0, size);
                n_bytes += size;
                stream->stats.packets_lost++;
            }
        }

        stream->next_packet = 0;
        stream->next_transfer = (stream->next_transfer + 1) % N_TRANSFERS;
        transfer->completed = false;
        if (stream->error == 0) {
            result = submit(stream, transfer);
            if (result != 0) {
                stream->error = result;
            }
        }
    }

    return n_bytes == 0 && stream->error != 0 ? stream->error : n_bytes;
}

void usb_audio_stream_get_stats(const struct usb_audio_stream *stream, struct usb_audio_stream_stats *stats) {
    *stats = stream->stats;
}

void usb_audio_stream_stop(struct usb_audio_stream *stream) {
    for (int i = 0; i < N_TRANSFERS; i++) {
        if (stream->transfers[i].urb != NULL) {
            // fails for the transfers that are completed already, which doesn't matter
            ioctl(stream->config.fd, USBDEVFS_DISCARDURB, stream->transfers[i].urb);
        }
    }
    while (stream->n_submitted > 0 && reap(stream, true) == 0) { }
    for (int i = 0; i < N_TRANSFERS; i++) {
        free(stream->transfers[i].urb);
        free(stream->transfers[i].data);
    }
    free(stream);
}
