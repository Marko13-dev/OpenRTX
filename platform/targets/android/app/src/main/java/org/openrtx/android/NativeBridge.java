/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import java.nio.ByteBuffer;

/**
 * JNI interface to the OpenRTX core. The constants mirror enum hostEvent and
 * enum hostAudioDevice in platform/targets/android/host.h.
 */
public final class NativeBridge {
    public static final int EVENT_SHUTDOWN = 0;
    public static final int EVENT_FRAME = 1;
    public static final int EVENT_BACKLIGHT = 2;
    public static final int EVENT_LED_ON = 3;
    public static final int EVENT_LED_OFF = 4;
    public static final int EVENT_BEEP_START = 5;
    public static final int EVENT_BEEP_STOP = 6;
    public static final int EVENT_RADIO_MODE = 7;
    public static final int EVENT_RADIO_RX = 8;
    public static final int EVENT_RADIO_TX = 9;
    public static final int EVENT_RADIO_OFF = 10;
    public static final int EVENT_FM_RX_AUDIO = 11;
    public static final int EVENT_FM_TX_AUDIO = 12;
    public static final int EVENT_STREAM_START = 13;
    public static final int EVENT_STREAM_STOP = 14;

    public static final int AUDIO_MIC = 0;
    public static final int AUDIO_RTX_IN = 1;
    public static final int AUDIO_SPK = 2;
    public static final int AUDIO_RTX_OUT = 3;

    /** Values of enum opmode in rtx.h. */
    public static final int OPMODE_NONE = 0;
    public static final int OPMODE_FM = 1;
    public static final int OPMODE_M17 = 3;

    /** Key bits from enum key in interfaces/keyboard.h. */
    public static final int KEY_0 = 1;
    public static final int KEY_STAR = 1 << 10;
    public static final int KEY_HASH = 1 << 11;
    public static final int KEY_ENTER = 1 << 12;
    public static final int KEY_ESC = 1 << 13;
    public static final int KEY_UP = 1 << 14;
    public static final int KEY_DOWN = 1 << 15;
    public static final int KEY_LEFT = 1 << 16;
    public static final int KEY_RIGHT = 1 << 17;
    public static final int KEY_MONI = 1 << 18;
    public static final int KEY_F1 = 1 << 19;

    /** Receives events raised by the OpenRTX threads. */
    public interface Listener {
        void onHostEvent(int event, int arg);

        void onRadioConfig(int rxFrequency, int txFrequency, int bandwidth,
                           int rxTone, int txTone, int txPowerMw,
                           boolean txDisable);
    }

    private static volatile Listener listener;

    static {
        System.loadLibrary("openrtx");
    }

    private NativeBridge() {}

    public static void setListener(Listener l) {
        listener = l;
    }

    // Called from native threads.
    @SuppressWarnings("unused")
    private static void onHostEvent(int event, int arg) {
        Listener l = listener;
        if (l != null) {
            l.onHostEvent(event, arg);
        }
    }

    // Called from native threads.
    @SuppressWarnings("unused")
    private static void onRadioConfig(int rxFrequency, int txFrequency,
                                      int bandwidth, int rxTone, int txTone,
                                      int txPowerMw, boolean txDisable) {
        Listener l = listener;
        if (l != null) {
            l.onRadioConfig(rxFrequency, txFrequency, bandwidth, rxTone,
                            txTone, txPowerMw, txDisable);
        }
    }

    /** Start the core once per process; returns 0 or a negative errno. */
    public static native int nativeStart(String filesDir);

    public static native void nativeSetKeys(int keys);

    public static native void nativeSetPtt(boolean pressed);

    public static native void nativeSetBattery(int millivolt);

    public static native void nativeSetVolume(int level);

    public static native void nativeSetRssi(int dbm);

    public static native void nativeSetToneSquelch(boolean open);

    public static native void nativePowerOff();

    public static native int nativeScreenWidth();

    public static native int nativeScreenHeight();

    /** Copy the last RGB565 frame into a direct buffer. */
    public static native boolean nativeGetFrame(ByteBuffer frame);

    public static native void nativeAudioWrite(int device, short[] samples,
                                               int count);

    /** Read into samples from offset to the end; returns the count read. */
    public static native int nativeAudioRead(int device, short[] samples,
                                             int offset, int timeoutMs);
}
