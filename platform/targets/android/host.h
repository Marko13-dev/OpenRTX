/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#ifndef HOST_H
#define HOST_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "rtx/rtx.h"

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Glue between the OpenRTX core and the Android application hosting it. The
 * functions below are implemented by the JNI bridge; the numeric values of
 * the enums are shared with org.openrtx.android.NativeBridge and must not
 * change.
 */

enum hostEvent {
    HOST_EVENT_SHUTDOWN = 0,      ///< Core terminated, arg unused.
    HOST_EVENT_FRAME = 1,         ///< New frame ready, arg unused.
    HOST_EVENT_BACKLIGHT = 2,     ///< Backlight level, arg 0 - 100.
    HOST_EVENT_LED_ON = 3,        ///< LED on, arg is a led_t.
    HOST_EVENT_LED_OFF = 4,       ///< LED off, arg is a led_t.
    HOST_EVENT_BEEP_START = 5,    ///< Start a beep, arg is the frequency in Hz.
    HOST_EVENT_BEEP_STOP = 6,     ///< Stop the beep, arg unused.
    HOST_EVENT_RADIO_MODE = 7,    ///< Operating mode, arg is an enum opmode.
    HOST_EVENT_RADIO_RX = 8,      ///< Enable the RX stage, arg unused.
    HOST_EVENT_RADIO_TX = 9,      ///< Enable the TX stage, arg unused.
    HOST_EVENT_RADIO_OFF = 10,    ///< Disable RX and TX stages, arg unused.
    HOST_EVENT_FM_RX_AUDIO = 11,  ///< FM RX audio to speaker, arg 1 on, 0 off.
    HOST_EVENT_FM_TX_AUDIO = 12,  ///< FM mic audio to TX, arg 1 on, 0 off.
    HOST_EVENT_STREAM_START = 13, ///< Audio stream start, arg (dev << 24) | Hz.
    HOST_EVENT_STREAM_STOP = 14,  ///< Audio stream stop, arg is the device.
};

enum hostAudioDevice {
    HOST_AUDIO_MIC = 0,     ///< Phone microphone, written by the host.
    HOST_AUDIO_RTX_IN = 1,  ///< Received baseband, written by the host.
    HOST_AUDIO_SPK = 2,     ///< Phone speaker, read by the host.
    HOST_AUDIO_RTX_OUT = 3, ///< Baseband to transmit, read by the host.
    HOST_AUDIO_NUM,
};

/**
 * Values the host updates asynchronously, read by the platform drivers.
 */
struct hostInputs {
    uint32_t keys;    ///< Bitmask of pressed keys, see keyboard.h.
    int32_t rssi;     ///< Last RSSI reported by the radio, in dBm.
    uint16_t vbat;    ///< Battery voltage, in mV.
    uint8_t volume;   ///< Volume level, 0 - 255.
    bool ptt;         ///< On-screen or hardware PTT pressed.
    bool toneSquelch; ///< Radio reports the configured CTCSS tone.
    bool powerOff;    ///< Host requested shutdown.
};

/**
 * Get a snapshot of the values set by the host.
 *
 * @param inputs: pointer to the structure to be filled.
 */
void host_getInputs(struct hostInputs *inputs);

/**
 * Notify the host of an event.
 *
 * @param event: event identifier.
 * @param arg: event argument, see enum hostEvent.
 */
void host_notify(enum hostEvent event, int32_t arg);

/**
 * Publish a new frame to the host, copying it into the host frame buffer.
 *
 * @param fb: pointer to the framebuffer.
 * @param size: size of the framebuffer, in bytes.
 */
void host_postFrame(const void *fb, size_t size);

/**
 * Send the current radio configuration to the host.
 *
 * @param cfg: pointer to the RTX configuration.
 */
void host_radioConfig(const rtxStatus_t *cfg);

#ifdef __cplusplus
}
#endif

#endif /* HOST_H */
