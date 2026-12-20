/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include "interfaces/display.h"
#include "host.h"

#ifndef CONFIG_PIX_FMT_RGB565
#error The Android display driver supports only the RGB565 pixel format
#endif

#define FRAME_BYTES (CONFIG_SCREEN_WIDTH * CONFIG_SCREEN_HEIGHT * 2)

void display_init()
{
}

void display_terminate()
{
}

void display_renderRows(uint8_t startRow, uint8_t endRow, void *fb)
{
    // The host always redraws the whole frame.
    (void)startRow;
    (void)endRow;

    host_postFrame(fb, FRAME_BYTES);
    host_notify(HOST_EVENT_FRAME, 0);
}

void display_render(void *fb)
{
    display_renderRows(0, CONFIG_SCREEN_HEIGHT, fb);
}

void display_setContrast(uint8_t contrast)
{
    (void)contrast;
}

void display_setBacklightLevel(uint8_t level)
{
    if (level > 100)
        level = 100;

    host_notify(HOST_EVENT_BACKLIGHT, level);
}
