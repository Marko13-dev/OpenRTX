/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include <errno.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "core/dsp.h"
#include "audio_host.h"

// About 340 ms at 48 kHz, the highest rate a stream runs at.
#define RING_SIZE 16384

// Output streams block once this many half buffers are queued for the host.
#define OUTPUT_SLACK 2

// Extra wait on top of one buffer period before giving up on the host. Input
// gaps are filled with silence, so this must exceed the USB delivery jitter.
#define HOST_TIMEOUT_MARGIN_MS 300

#define DRAIN_TIMEOUT_MS 500

struct hostRing {
    pthread_mutex_t mutex;
    pthread_cond_t cond;
    size_t head;
    size_t count;
    size_t debt; ///< Samples already replaced by silence, dropped on arrival.
    bool running;
    int16_t data[RING_SIZE];
};

struct hostStream {
    struct hostRing *ring;
    struct decimatorState decimator;
    uint16_t ratio;
    uint8_t device;
    uint8_t idleHalf;
};

#define RING_INIT                           \
    {                                       \
        .mutex = PTHREAD_MUTEX_INITIALIZER, \
        .cond = PTHREAD_COND_INITIALIZER,   \
    }

static struct hostRing rings[HOST_AUDIO_NUM] = {
    RING_INIT,
    RING_INIT,
    RING_INIT,
    RING_INIT,
};

static void deadlineAfter(struct timespec *ts, uint32_t ms)
{
    clock_gettime(CLOCK_REALTIME, ts);
    ts->tv_sec += ms / 1000;
    ts->tv_nsec += (long)(ms % 1000) * 1000000L;
    if (ts->tv_nsec >= 1000000000L) {
        ts->tv_sec += 1;
        ts->tv_nsec -= 1000000000L;
    }
}

static size_t halfSize(const struct streamCtx *ctx)
{
    if (ctx->bufMode == BUF_CIRC_DOUBLE)
        return ctx->bufSize / 2;

    return ctx->bufSize;
}

static uint32_t periodMs(const struct streamCtx *ctx)
{
    return (uint32_t)((halfSize(ctx) * 1000) / ctx->sampleRate)
         + HOST_TIMEOUT_MARGIN_MS;
}

// Must be called with the ring mutex held.
static void ringPush(struct hostRing *ring, int16_t sample)
{
    if (ring->count == RING_SIZE) {
        ring->head = (ring->head + 1) % RING_SIZE;
        ring->count -= 1;
    }

    ring->data[(ring->head + ring->count) % RING_SIZE] = sample;
    ring->count += 1;
}

// Must be called with the ring mutex held.
static size_t ringPop(struct hostRing *ring, int16_t *dst, size_t count)
{
    size_t n = (count < ring->count) ? count : ring->count;

    for (size_t i = 0; i < n; i++) {
        dst[i] = ring->data[ring->head];
        ring->head = (ring->head + 1) % RING_SIZE;
    }

    ring->count -= n;
    return n;
}

static int host_start(const uint8_t instance, const void *config,
                      struct streamCtx *ctx)
{
    uint32_t hostRate = (uint32_t)(uintptr_t)config;
    struct hostStream *s;

    if (ctx->running != 0)
        return -EBUSY;

    s = malloc(sizeof(struct hostStream));
    if (s == NULL)
        return -ENOMEM;

    memset(s, 0, sizeof(struct hostStream));
    s->ring = &rings[instance];
    s->device = instance;
    s->ratio = 1;
    if ((hostRate != 0) && (ctx->sampleRate > hostRate))
        s->ratio = ctx->sampleRate / hostRate;

    pthread_mutex_lock(&s->ring->mutex);
    s->ring->head = 0;
    s->ring->count = 0;
    s->ring->debt = 0;
    s->ring->running = true;
    pthread_mutex_unlock(&s->ring->mutex);

    ctx->priv = s;
    ctx->running = 1;

    host_notify(HOST_EVENT_STREAM_START,
                (int32_t)(((uint32_t)instance << 24)
                          | (ctx->sampleRate / s->ratio)));

    return 0;
}

static int host_data(struct streamCtx *ctx, stream_sample_t **buf)
{
    struct hostStream *s = ctx->priv;
    size_t size = halfSize(ctx);

    if (ctx->running == 0)
        return -1;

    *buf = ctx->buffer + (s->idleHalf * size);
    return (int)size;
}

static int host_syncInput(struct streamCtx *ctx, struct hostStream *s)
{
    struct hostRing *ring = s->ring;
    size_t size = halfSize(ctx);
    stream_sample_t *dst;
    struct timespec deadline;
    size_t got;
    int ret = 0;

    // Fill the half not handed out by data(), then hand it out.
    if (ctx->bufMode == BUF_CIRC_DOUBLE)
        s->idleHalf ^= 1;

    dst = ctx->buffer + (s->idleHalf * size);
    deadlineAfter(&deadline, periodMs(ctx));

    pthread_mutex_lock(&ring->mutex);
    while ((ring->count < size) && ring->running && (ret == 0))
        ret = pthread_cond_timedwait(&ring->cond, &ring->mutex, &deadline);

    got = ringPop(ring, dst, size);
    if (ring->debt < RING_SIZE)
        ring->debt += size - got;
    pthread_mutex_unlock(&ring->mutex);

    // A silent host still yields a full block, keeping the consumer running.
    memset(dst + got, 0, (size - got) * sizeof(stream_sample_t));

    return 0;
}

static int host_syncOutput(struct streamCtx *ctx, struct hostStream *s,
                           uint8_t dirty)
{
    struct hostRing *ring = s->ring;
    size_t size = halfSize(ctx);
    size_t hostSize = size / s->ratio;
    struct timespec deadline;
    int ret = 0;

    deadlineAfter(&deadline, periodMs(ctx));
    pthread_mutex_lock(&ring->mutex);

    if (dirty != 0) {
        const stream_sample_t *src = ctx->buffer + (s->idleHalf * size);

        for (size_t i = 0; i < size; i++) {
            int16_t sample = src[i];

            if ((s->ratio == 1)
                || dsp_decimator(&s->decimator, &sample, s->ratio))
                ringPush(ring, sample);
        }

        pthread_cond_broadcast(&ring->cond);

        if (ctx->bufMode == BUF_CIRC_DOUBLE)
            s->idleHalf ^= 1;
    }

    // Pace the producer to the host, as a DMA syncpoint would.
    while ((ring->count > (OUTPUT_SLACK * hostSize)) && ring->running
           && (ret == 0))
        ret = pthread_cond_timedwait(&ring->cond, &ring->mutex, &deadline);

    pthread_mutex_unlock(&ring->mutex);

    return 0;
}

static int host_sync(struct streamCtx *ctx, uint8_t dirty)
{
    struct hostStream *s = ctx->priv;

    if (ctx->running == 0)
        return -1;

    if (s->device == HOST_AUDIO_MIC || s->device == HOST_AUDIO_RTX_IN)
        return host_syncInput(ctx, s);

    return host_syncOutput(ctx, s, dirty);
}

static void host_halt(struct streamCtx *ctx)
{
    struct hostStream *s = ctx->priv;
    struct hostRing *ring = s->ring;

    pthread_mutex_lock(&ring->mutex);
    ring->running = false;
    ring->count = 0;
    ring->debt = 0;
    pthread_cond_broadcast(&ring->cond);
    pthread_mutex_unlock(&ring->mutex);

    host_notify(HOST_EVENT_STREAM_STOP, s->device);

    free(s);
    ctx->priv = NULL;
    ctx->running = 0;
}

static void host_stop(struct streamCtx *ctx)
{
    struct hostStream *s = ctx->priv;
    struct hostRing *ring;
    struct timespec deadline;
    int ret = 0;

    if (ctx->running == 0)
        return;

    // Let the host play out what is already queued.
    ring = s->ring;
    deadlineAfter(&deadline, DRAIN_TIMEOUT_MS);
    pthread_mutex_lock(&ring->mutex);
    while ((s->device == HOST_AUDIO_SPK || s->device == HOST_AUDIO_RTX_OUT)
           && (ring->count > 0) && (ret == 0))
        ret = pthread_cond_timedwait(&ring->cond, &ring->mutex, &deadline);
    pthread_mutex_unlock(&ring->mutex);

    host_halt(ctx);
}

static void host_terminate(struct streamCtx *ctx)
{
    if (ctx->running == 0)
        return;

    host_halt(ctx);
}

void hostAudio_write(enum hostAudioDevice dev, const int16_t *samples,
                     size_t count)
{
    struct hostRing *ring = &rings[dev];

    pthread_mutex_lock(&ring->mutex);
    if (ring->running) {
        // Late samples whose time slot went out as silence would shift the
        // stream, e.g. the M17 symbol timing, by the length of the gap.
        while ((count > 0) && (ring->debt > 0)) {
            samples++;
            count--;
            ring->debt--;
        }

        for (size_t i = 0; i < count; i++)
            ringPush(ring, samples[i]);

        pthread_cond_broadcast(&ring->cond);
    }
    pthread_mutex_unlock(&ring->mutex);
}

size_t hostAudio_read(enum hostAudioDevice dev, int16_t *samples, size_t count,
                      uint32_t timeoutMs)
{
    struct hostRing *ring = &rings[dev];
    struct timespec deadline;
    size_t n;
    int ret = 0;

    deadlineAfter(&deadline, timeoutMs);

    pthread_mutex_lock(&ring->mutex);
    while ((ring->count == 0) && (ret == 0))
        ret = pthread_cond_timedwait(&ring->cond, &ring->mutex, &deadline);

    n = ringPop(ring, samples, count);
    if (n > 0)
        pthread_cond_broadcast(&ring->cond);
    pthread_mutex_unlock(&ring->mutex);

    return n;
}

const struct audioDriver host_audio_driver = {
    .start = host_start,
    .data = host_data,
    .sync = host_sync,
    .stop = host_stop,
    .terminate = host_terminate,
};
