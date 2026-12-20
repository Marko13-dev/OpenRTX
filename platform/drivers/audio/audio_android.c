/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include "interfaces/audio.h"
#include "audio_host.h"
#include "host.h"

// The kv4p HT baseband runs at 24 kHz on the wire in both directions.
#define RTX_WIRE_SAMPLE_RATE 24000

static const uint8_t pathCompatibilityMatrix[9][9] = {
    // MIC-SPK MIC-RTX MIC-MCU RTX-SPK RTX-RTX RTX-MCU MCU-SPK MCU-RTX MCU-MCU
    { 0, 0, 0, 1, 0, 1, 1, 0, 1 }, // MIC-RTX
    { 0, 0, 0, 0, 1, 1, 0, 1, 1 }, // MIC-SPK
    { 0, 0, 0, 1, 1, 0, 1, 1, 0 }, // MIC-MCU
    { 0, 1, 1, 0, 0, 0, 0, 1, 1 }, // RTX-SPK
    { 1, 0, 1, 0, 0, 0, 1, 0, 1 }, // RTX-RTX
    { 1, 1, 0, 0, 0, 0, 1, 1, 0 }, // RTX-MCU
    { 0, 1, 1, 0, 1, 1, 0, 0, 0 }, // MCU-SPK
    { 1, 0, 1, 1, 0, 1, 0, 0, 0 }, // MCU-RTX
    { 1, 1, 0, 1, 1, 0, 0, 0, 0 }, // MCU-MCU
};

const struct audioDevice outputDevices[] = {
    { NULL, 0, 0, SINK_MCU },
    { &host_audio_driver, (const void *)RTX_WIRE_SAMPLE_RATE,
      HOST_AUDIO_RTX_OUT, SINK_RTX },
    { &host_audio_driver, NULL, HOST_AUDIO_SPK, SINK_SPK },
};

const struct audioDevice inputDevices[] = {
    { NULL, 0, 0, SOURCE_MCU },
    { &host_audio_driver, NULL, HOST_AUDIO_RTX_IN, SOURCE_RTX },
    { &host_audio_driver, NULL, HOST_AUDIO_MIC, SOURCE_MIC },
};

void audio_init()
{
}

void audio_terminate()
{
}

/*
 * Analog FM audio never reaches the core: the host decodes it from the kv4p
 * HT and plays it, or encodes the microphone for it, while these paths are
 * open. This mirrors radios whose baseband chip routes FM audio in hardware.
 */
static void routeFmAudio(const enum AudioSource source,
                         const enum AudioSink sink, const int32_t on)
{
    if ((source == SOURCE_RTX) && (sink == SINK_SPK))
        host_notify(HOST_EVENT_FM_RX_AUDIO, on);

    if ((source == SOURCE_MIC) && (sink == SINK_RTX))
        host_notify(HOST_EVENT_FM_TX_AUDIO, on);
}

void audio_connect(const enum AudioSource source, const enum AudioSink sink)
{
    routeFmAudio(source, sink, 1);
}

void audio_disconnect(const enum AudioSource source, const enum AudioSink sink)
{
    routeFmAudio(source, sink, 0);
}

bool audio_checkPathCompatibility(const enum AudioSource p1Source,
                                  const enum AudioSink p1Sink,
                                  const enum AudioSource p2Source,
                                  const enum AudioSink p2Sink)
{
    uint8_t p1Index = (p1Source * 3) + p1Sink;
    uint8_t p2Index = (p2Source * 3) + p2Sink;

    return pathCompatibilityMatrix[p1Index][p2Index] == 1;
}
