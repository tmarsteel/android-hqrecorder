cmake_minimum_required(VERSION 3.22.1)
project(hqrecorder_usb C)

add_library(hqrecorder_usb SHARED usb_audio_stream.c jni.c)
set_target_properties(hqrecorder_usb PROPERTIES C_STANDARD 11)
target_compile_options(hqrecorder_usb PRIVATE -Wall -Wextra -Werror)
