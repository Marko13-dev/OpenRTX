/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android.kv4p;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * kv4p HT USB protocol: KISS frames carrying kv4p vendor commands, as defined
 * in kv4p_firmware/kv4p_ht_esp32_wroom_32/protocol.h.
 */
public final class Kv4pProtocol {
    /**
     * kv4p protocol version of the bundled firmware, FIRMWARE_VER in the .ino.
     * The kv4p app accepts only this exact number, so it follows kv4p.
     */
    public static final int KV4P_FIRMWARE_VERSION = 19;
    /** Revision of the OpenRTX additions, OPENRTX_REVISION in the .ino. */
    public static final int OPENRTX_REVISION = 1;
    /** Speed of the stock firmware, which every radio starts at. */
    public static final int SERIAL_BAUD = 115200;
    /** Speed for the baseband stream, entered when the host asks. */
    public static final int BASEBAND_SERIAL_BAUD = 921600;

    public static final int FEND = 0xC0;
    public static final int FESC = 0xDB;
    public static final int TFEND = 0xDC;
    public static final int TFESC = 0xDD;
    public static final int KISS_CMD_SETHARDWARE = 0x06;
    private static final byte[] VENDOR_PREFIX = {'K', 'V', '4', 'P'};
    private static final int VENDOR_VERSION = 0x01;
    private static final int VENDOR_HEADER_LEN = 6;

    public static final int HOST_TX_AUDIO = 0x0C;
    public static final int HOST_DESIRED_STATE = 0x0D;
    public static final int HOST_BASEBAND_MODE = 0x20;
    public static final int HOST_TX_BASEBAND = 0x21;
    public static final int HOST_SET_BAUD = 0x22;

    public static final int DEV_HELLO = 0x06;
    public static final int DEV_WINDOW_UPDATE = 0x09;
    public static final int DEV_DEVICE_STATE = 0x0B;
    public static final int DEV_RX_AUDIO = 0x0C;
    public static final int DEV_RX_BASEBAND = 0x20;
    public static final int DEV_BAUD_ACK = 0x22;
    public static final int DEV_OPENRTX_VERSION = 0x25;

    /** Set by OpenRTX firmware, which follows the hello with its revision. */
    public static final int FEATURE_HAS_BASEBAND = 1 << 7;

    public static final int FLAG_RADIO_CONFIG_VALID = 1;
    public static final int FLAG_PTT_REQUESTED = 1 << 1;
    public static final int FLAG_RX_AUDIO_OPEN = 1 << 2;
    public static final int FLAG_HIGH_POWER = 1 << 3;
    public static final int FLAG_RSSI_ENABLED = 1 << 4;
    public static final int FLAG_FILTER_PRE = 1 << 5;
    public static final int FLAG_FILTER_HIGH = 1 << 6;
    public static final int FLAG_FILTER_LOW = 1 << 7;
    public static final int FLAG_TX_ACTIVE = 1 << 9;
    public static final int FLAG_SQUELCHED = 1 << 10;
    public static final int FLAG_TX_ALLOWED = 1 << 11;
    public static final int FLAG_ENABLE_STATUS_REPORTS = 1 << 12;

    public static final int BASEBAND_SAMPLE_RATE = 24000;
    public static final int BASEBAND_FRAME_SAMPLES = 240;
    public static final int ADPCM_SAMPLE_RATE = 16000;
    public static final int ADPCM_FRAME_SAMPLES = 249;
    public static final int ADPCM_FRAME_BYTES = 128;

    // SA818 conversion of the kv4p app (Protocol.calculateSMeterValue), raised
    // by 20 dB: kv4p puts S9 at -93 dBm, OpenRTX at -73 dBm.
    private static final float DBM_PER_RSSI = 1.2f;
    private static final float RSSI_DBM_OFFSET = -140.8f;
    // sa8x8-fw reports the real dBm of the AT1846S in the same wire format.
    private static final float RSSI_DBM_OFFSET_SA8X8 = -160.8f;

    // SA818 CTCSS codes 1 - 38, in 0.1 Hz units as in OpenRTX ctcss_tone[].
    private static final int[] CTCSS_TONES = {
        670, 719, 744, 770, 797, 825, 854, 885, 915, 948, 974, 1000, 1035,
        1072, 1109, 1148, 1188, 1230, 1273, 1318, 1365, 1413, 1462, 1514,
        1567, 1622, 1679, 1738, 1799, 1862, 1928, 2035, 2107, 2181, 2257,
        2336, 2418, 2503,
    };

    private Kv4pProtocol() {}

    /** Encode a kv4p vendor command as a complete KISS frame. */
    public static byte[] encodeVendorFrame(int command, byte[] payload,
                                           int offset, int length) {
        ByteArrayOutputStream out =
            new ByteArrayOutputStream(length + VENDOR_HEADER_LEN + 8);
        out.write(FEND);
        out.write(KISS_CMD_SETHARDWARE);
        for (byte b : VENDOR_PREFIX) {
            writeEscaped(out, b);
        }
        writeEscaped(out, VENDOR_VERSION);
        writeEscaped(out, command);
        for (int i = 0; i < length; i++) {
            writeEscaped(out, payload[offset + i]);
        }
        out.write(FEND);
        return out.toByteArray();
    }

    private static void writeEscaped(ByteArrayOutputStream out, int b) {
        b &= 0xFF;
        if (b == FEND) {
            out.write(FESC);
            out.write(TFEND);
        } else if (b == FESC) {
            out.write(FESC);
            out.write(TFESC);
        } else {
            out.write(b);
        }
    }

    /** Receives decoded vendor commands. */
    public interface FrameListener {
        void onCommand(int command, byte[] payload, int length);
    }

    /** Incremental KISS decoder, fed with raw serial bytes. */
    public static final class Decoder {
        private static final int MAX_FRAME = 4096;
        private final byte[] frame = new byte[MAX_FRAME];
        private final FrameListener listener;
        private int length;
        private boolean inFrame;
        private boolean escape;
        private boolean drop;

        public Decoder(FrameListener listener) {
            this.listener = listener;
        }

        public void feed(byte[] data, int count) {
            for (int i = 0; i < count; i++) {
                feedByte(data[i] & 0xFF);
            }
        }

        private void feedByte(int b) {
            if (b == FEND) {
                if (inFrame && !drop && (length > 0)) {
                    dispatch();
                }
                inFrame = true;
                length = 0;
                escape = false;
                drop = false;
                return;
            }
            if (!inFrame || drop) {
                return;
            }
            if (escape) {
                escape = false;
                if (b == TFEND) {
                    append(FEND);
                } else if (b == TFESC) {
                    append(FESC);
                } else {
                    drop = true;
                }
            } else if (b == FESC) {
                escape = true;
            } else {
                append(b);
            }
        }

        private void append(int b) {
            if (length == MAX_FRAME) {
                drop = true;
                return;
            }
            frame[length++] = (byte) b;
        }

        private void dispatch() {
            if ((length < 1 + VENDOR_HEADER_LEN)
                || ((frame[0] & 0x0F) != KISS_CMD_SETHARDWARE)) {
                return;
            }
            for (int i = 0; i < VENDOR_PREFIX.length; i++) {
                if (frame[1 + i] != VENDOR_PREFIX[i]) {
                    return;
                }
            }
            if (frame[5] != VENDOR_VERSION) {
                return;
            }
            int command = frame[6] & 0xFF;
            int payloadLen = length - 1 - VENDOR_HEADER_LEN;
            byte[] payload = new byte[payloadLen];
            System.arraycopy(frame, 1 + VENDOR_HEADER_LEN, payload, 0,
                             payloadLen);
            listener.onCommand(command, payload, payloadLen);
        }
    }

    /** HostDesiredState, packed little-endian. */
    public static byte[] encodeDesiredState(int sequence, int flags, int bw,
                                            float txMhz, float rxMhz,
                                            int ctcssTx, int squelch,
                                            int ctcssRx) {
        ByteBuffer b = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(sequence);
        b.putInt(-1);
        b.putShort((short) flags);
        b.put((byte) bw);
        b.putFloat(txMhz);
        b.putFloat(rxMhz);
        b.put((byte) ctcssTx);
        b.put((byte) squelch);
        b.put((byte) ctcssRx);
        return b.array();
    }

    /** The fields of DeviceState the app uses. */
    public static final class DeviceState {
        public final int appliedSequence;
        public final int flags;
        public final int rssi;

        DeviceState(int appliedSequence, int flags, int rssi) {
            this.appliedSequence = appliedSequence;
            this.flags = flags;
            this.rssi = rssi;
        }
    }

    public static final int DEVICE_STATE_SIZE = 26;

    public static DeviceState parseDeviceState(byte[] p, int offset) {
        ByteBuffer b = ByteBuffer.wrap(p, offset, DEVICE_STATE_SIZE)
                           .order(ByteOrder.LITTLE_ENDIAN);
        int sequence = b.getInt(offset);
        int flags = b.getShort(offset + 8) & 0xFFFF;
        int rssi = p[offset + 25] & 0xFF;
        return new DeviceState(sequence, flags, rssi);
    }

    /** The fields of Hello the app uses. */
    public static final class Hello {
        public final int version;
        public final int windowSize;
        public final int rfModuleType;
        public final int features;
        public final DeviceState state;

        Hello(int version, int windowSize, int rfModuleType, int features,
              DeviceState state) {
            this.version = version;
            this.windowSize = windowSize;
            this.rfModuleType = rfModuleType;
            this.features = features;
            this.state = state;
        }

        public boolean hasBaseband() {
            return (features & FEATURE_HAS_BASEBAND) != 0;
        }
    }

    public static final int HELLO_SIZE = 17 + DEVICE_STATE_SIZE;

    public static Hello parseHello(byte[] p, int length) {
        if (length < HELLO_SIZE) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
        int version = b.getShort(0) & 0xFFFF;
        int windowSize = b.getInt(3);
        int rfModuleType = p[7] & 0xFF;
        int features = p[16] & 0xFF;
        return new Hello(version, windowSize, rfModuleType, features,
                         parseDeviceState(p, 17));
    }

    /** Revision in a DEV_OPENRTX_VERSION payload, -1 when it is too short. */
    public static int parseOpenRtxRevision(byte[] p, int length) {
        if (length < 2) {
            return -1;
        }
        return (p[0] & 0xFF) | ((p[1] & 0xFF) << 8);
    }

    public static int rssiToDbm(int rssi, boolean sa8x8Module) {
        float offset = sa8x8Module ? RSSI_DBM_OFFSET_SA8X8 : RSSI_DBM_OFFSET;
        return Math.round(rssi * DBM_PER_RSSI + offset);
    }

    /**
     * Whether a baud rate acknowledge says the radio module runs sa8x8-fw. The
     * byte after the baud rate is missing on older firmware.
     */
    public static boolean isSa8x8Module(byte[] ack, int length) {
        return (length > 4) && (ack[4] == 1);
    }

    /** SA818 CTCSS code for a tone in 0.1 Hz, 0 when none matches. */
    public static int ctcssCode(int tenthsHz) {
        if (tenthsHz <= 0) {
            return 0;
        }
        for (int i = 0; i < CTCSS_TONES.length; i++) {
            if (Math.abs(CTCSS_TONES[i] - tenthsHz) <= 5) {
                return i + 1;
            }
        }
        return 0;
    }
}
