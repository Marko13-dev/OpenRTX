/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#ifndef HWCONFIG_H
#define HWCONFIG_H

/* Screen has adjustable brightness */
//#define CONFIG_SCREEN_BRIGHTNESS

/* Phone battery, single lithium cell */
#define CONFIG_BAT_LIION
#define CONFIG_BAT_NCELLS 1

/* Device supports M17 mode */
#define CONFIG_M17

/* Message inbox and M17 SMS. */
#define CONFIG_MESSAGES
#define CONFIG_M17_SMS

#endif /* HWCONFIG_H */
