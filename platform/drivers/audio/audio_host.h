/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#ifndef AUDIO_HOST_H
#define AUDIO_HOST_H

#include "interfaces/audio.h"
#include "host.h"

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Audio driver exchanging samples with the host application through a FIFO
 * per device. The instance number selects the enum hostAudioDevice; for
 * output devices the configuration, cast from an integer, is the sample rate
 * the host consumes, and the driver decimates the stream down to it.
 */
extern const struct audioDriver host_audio_driver;

/**
 * Push samples produced by the host into an input device. Samples are
 * dropped if no stream is running; if the FIFO is full the oldest samples are
 * discarded.
 *
 * @param dev: input device.
 * @param samples: pointer to the samples.
 * @param count: number of samples.
 */
void hostAudio_write(enum hostAudioDevice dev, const int16_t *samples,
                     size_t count);

/**
 * Pull samples from an output device, waiting for at most the given time if
 * none are available.
 *
 * @param dev: output device.
 * @param samples: destination buffer.
 * @param count: maximum number of samples to read.
 * @param timeoutMs: maximum wait time, in milliseconds.
 * @return number of samples read.
 */
size_t hostAudio_read(enum hostAudioDevice dev, int16_t *samples, size_t count,
                      uint32_t timeoutMs);

#ifdef __cplusplus
}
#endif

#endif /* AUDIO_HOST_H */
