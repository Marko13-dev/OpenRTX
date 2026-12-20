/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include "interfaces/platform.h"
#include "interfaces/nvmem.h"
#include "host.h"
#include <time.h>

// The FM OpMode sets the LEDs on every update; forward only the changes.
static uint8_t ledState;

static const hwInfo_t hwInfo = {
    .name = "kv4p HT",
    .hw_version = 1,
    .vhf_band = 1,
    .uhf_band = 1,
    .uhf_maxFreq = 480,
    .uhf_minFreq = 400,
    .vhf_maxFreq = 174,
    .vhf_minFreq = 134,
};

void platform_init()
{
    nvm_init();
}

void platform_terminate()
{
    host_notify(HOST_EVENT_SHUTDOWN, 0);
}

uint16_t platform_getVbat()
{
    struct hostInputs in;

    host_getInputs(&in);
    return in.vbat;
}

uint8_t platform_getMicLevel()
{
    return 0;
}

uint8_t platform_getVolumeLevel()
{
    struct hostInputs in;

    host_getInputs(&in);
    return in.volume;
}

int8_t platform_getChSelector()
{
    return 0;
}

bool platform_getPttStatus()
{
    struct hostInputs in;

    host_getInputs(&in);
    return in.ptt;
}

bool platform_pwrButtonStatus()
{
    struct hostInputs in;

    host_getInputs(&in);
    return !in.powerOff;
}

void platform_ledOn(led_t led)
{
    if ((ledState & (1 << led)) != 0)
        return;

    ledState |= (1 << led);
    host_notify(HOST_EVENT_LED_ON, led);
}

void platform_ledOff(led_t led)
{
    if ((ledState & (1 << led)) == 0)
        return;

    ledState &= ~(1 << led);
    host_notify(HOST_EVENT_LED_OFF, led);
}

void platform_beepStart(uint16_t freq)
{
    host_notify(HOST_EVENT_BEEP_START, freq);
}

void platform_beepStop()
{
    host_notify(HOST_EVENT_BEEP_STOP, 0);
}

datetime_t platform_getCurrentTime()
{
    datetime_t t;
    struct tm tm;
    time_t now = time(NULL);

    // The UI sets a time zone only with a GPS, so report the phone's local time.
    localtime_r(&now, &tm);

    t.hour = tm.tm_hour;
    t.minute = tm.tm_min;
    t.second = tm.tm_sec;
    t.day = tm.tm_wday;
    t.date = tm.tm_mday;
    t.month = tm.tm_mon + 1;
    t.year = (tm.tm_year + 1900) % 100;

    return t;
}

void platform_setTime(datetime_t t)
{
    // The phone clock is the time source and is not set from the radio UI.
    (void)t;
}

const hwInfo_t *platform_getHwInfo()
{
    return &hwInfo;
}
