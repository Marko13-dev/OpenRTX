/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include "interfaces/radio.h"
#include "host.h"

/*
 * The RF stage is a kv4p HT connected to the phone over USB. This driver only
 * forwards the radio state to the host application, which owns the serial
 * link and translates it into kv4p protocol commands.
 */

static const rtxStatus_t *config;
static enum opstatus radioStatus;

void radio_init(const rtxStatus_t *rtxState)
{
    config = rtxState;
    radioStatus = OFF;
}

void radio_terminate()
{
    radio_disableRtx();
}

void radio_setOpmode(const enum opmode mode)
{
    host_notify(HOST_EVENT_RADIO_MODE, mode);
}

bool radio_checkRxDigitalSquelch()
{
    struct hostInputs in;

    if (config->rxToneEn == 0)
        return false;

    host_getInputs(&in);
    return in.toneSquelch;
}

void radio_enableRx()
{
    radioStatus = RX;
    host_notify(HOST_EVENT_RADIO_RX, 0);
}

void radio_enableTx()
{
    if (config->txDisable == 1)
        return;

    radioStatus = TX;
    host_notify(HOST_EVENT_RADIO_TX, 0);
}

void radio_disableRtx()
{
    radioStatus = OFF;
    host_notify(HOST_EVENT_RADIO_OFF, 0);
}

void radio_updateConfiguration()
{
    rtxStatus_t cfg = *config;

    // As on the other targets, M17 needs the 25 kHz setting for its deviation.
    if (cfg.opMode == OPMODE_M17)
        cfg.bandwidth = BW_25;

    host_radioConfig(&cfg);
}

rssi_t radio_getRssi()
{
    struct hostInputs in;

    host_getInputs(&in);
    return in.rssi;
}

enum opstatus radio_getStatus()
{
    return radioStatus;
}
