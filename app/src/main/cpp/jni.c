#include <errno.h>
#include <jni.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

#include "usb_audio_stream.h"

// see UsbAudioNative.kt

#define NATIVE(type, name) JNIEXPORT type JNICALL Java_io_github_tmarsteel_hqrecorder_recording_usb_UsbAudioNative_##name

NATIVE(jint, getSpeed)(JNIEnv *env, jobject thiz, jint fd) {
    (void) env, (void) thiz;
    const int speed = ioctl(fd, USBDEVFS_GET_SPEED);
    return speed < 0 ? -errno : speed;
}

NATIVE(jint, detachKernelDriver)(JNIEnv *env, jobject thiz, jint fd, jint interface_id) {
    (void) env, (void) thiz;
    struct usbdevfs_ioctl command = {.ifno = interface_id, .ioctl_code = USBDEVFS_DISCONNECT, .data = NULL};
    return ioctl(fd, USBDEVFS_IOCTL, &command) < 0 ? -errno : 0;
}

NATIVE(jint, attachKernelDriver)(JNIEnv *env, jobject thiz, jint fd, jint interface_id) {
    (void) env, (void) thiz;
    struct usbdevfs_ioctl command = {.ifno = interface_id, .ioctl_code = USBDEVFS_CONNECT, .data = NULL};
    return ioctl(fd, USBDEVFS_IOCTL, &command) < 0 ? -errno : 0;
}

NATIVE(jlong, start)(JNIEnv *env, jobject thiz, jint fd, jint endpoint_address, jint max_packet_size, jint packets_per_second, jint frame_size, jint sample_rate) {
    (void) env, (void) thiz;
    const struct usb_audio_stream_config config = {
        .fd = fd,
        .endpoint_address = (uint8_t) endpoint_address,
        .max_packet_size = max_packet_size,
        .packets_per_second = packets_per_second,
        .frame_size = frame_size,
        .sample_rate = sample_rate,
    };
    int error = 0;
    struct usb_audio_stream *stream = usb_audio_stream_start(&config, &error);
    // the highest byte of an address can be in use for a tag, so addresses can appear to be negative; but never this close to 0
    return stream == NULL ? -error : (jlong) (intptr_t) stream;
}

NATIVE(jint, read)(JNIEnv *env, jobject thiz, jlong stream, jobject dst) {
    (void) thiz;
    uint8_t *address = (*env)->GetDirectBufferAddress(env, dst);
    if (address == NULL) {
        return -EINVAL;
    }
    return usb_audio_stream_read((struct usb_audio_stream *) (intptr_t) stream, address, (int) (*env)->GetDirectBufferCapacity(env, dst));
}

NATIVE(jlong, getPacketsLost)(JNIEnv *env, jobject thiz, jlong stream) {
    (void) env, (void) thiz;
    struct usb_audio_stream_stats stats;
    usb_audio_stream_get_stats((const struct usb_audio_stream *) (intptr_t) stream, &stats);
    return stats.packets_lost;
}

NATIVE(jlong, getQueueRanDry)(JNIEnv *env, jobject thiz, jlong stream) {
    (void) env, (void) thiz;
    struct usb_audio_stream_stats stats;
    usb_audio_stream_get_stats((const struct usb_audio_stream *) (intptr_t) stream, &stats);
    return stats.queue_ran_dry;
}

NATIVE(void, stop)(JNIEnv *env, jobject thiz, jlong stream) {
    (void) env, (void) thiz;
    usb_audio_stream_stop((struct usb_audio_stream *) (intptr_t) stream);
}
