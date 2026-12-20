/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include "interfaces/keyboard.h"
#include "host.h"

void kbd_init()
{
}

keyboard_t kbd_getKeys()
{
    struct hostInputs in;

    host_getInputs(&in);
    return in.keys;
}
