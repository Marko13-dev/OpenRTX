/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android.kv4p;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

public class Kv4pProtocolTest {
    private static final class Captured {
        final int command;
        final byte[] payload;

        Captured(int command, byte[] payload) {
            this.command = command;
            this.payload = payload;
        }
    }

    private static List<Captured> decode(byte[]... chunks) {
        List<Captured> out = new ArrayList<>();
        Kv4pProtocol.Decoder decoder = new Kv4pProtocol.Decoder(
            (command, payload, length) -> out.add(new Captured(command, payload)));
        for (byte[] c : chunks) {
            decoder.feed(c, c.length);
        }
        return out;
    }

    @Test
    public void roundTripEscapesFrameDelimiters() {
        byte[] payload = {0x01, (byte) 0xC0, (byte) 0xDB, 0x7F};
        byte[] frame = Kv4pProtocol.encodeVendorFrame(0x21, payload, 0,
                                                      payload.length);

        // Only the first and last bytes may be frame delimiters.
        for (int i = 1; i < frame.length - 1; i++) {
            assertFalse((frame[i] & 0xFF) == Kv4pProtocol.FEND);
        }

        List<Captured> got = decode(frame);
        assertEquals(1, got.size());
        assertEquals(0x21, got.get(0).command);
        assertArrayEquals(payload, got.get(0).payload);
    }

    @Test
    public void decoderSkipsNoiseAndSplitReads() {
        byte[] payload = {1, 2, 3};
        byte[] frame = Kv4pProtocol.encodeVendorFrame(0x0C, payload, 0, 3);
        byte[] noise = "boot log\r\n".getBytes();
        byte[] a = new byte[5];
        byte[] b = new byte[frame.length - 5];
        System.arraycopy(frame, 0, a, 0, 5);
        System.arraycopy(frame, 5, b, 0, b.length);

        List<Captured> got = decode(noise, a, b);
        assertEquals(1, got.size());
        assertArrayEquals(payload, got.get(0).payload);
    }

    @Test
    public void parsesHello() {
        // kv4p v19 appends a length-prefixed device name to the fixed fields.
        byte[] name = "kv4p-uhf-20B481".getBytes();
        ByteBuffer b = ByteBuffer.allocate(Kv4pProtocol.HELLO_SIZE + 1
                                           + name.length)
                           .order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 19);
        b.put((byte) 'f');
        b.putInt(2048);
        b.put((byte) 1);
        b.putFloat(400.0f);
        b.putFloat(480.0f);
        b.put((byte) Kv4pProtocol.FEATURE_HAS_BASEBAND);
        b.putInt(7);
        b.position(17 + 25);
        b.put((byte) 100);
        b.put((byte) name.length);
        b.put(name);

        Kv4pProtocol.Hello h = Kv4pProtocol.parseHello(b.array(),
                                                       b.capacity());
        assertNotNull(h);
        assertEquals(19, h.version);
        assertEquals(2048, h.windowSize);
        assertEquals(1, h.rfModuleType);
        assertTrue(h.hasBaseband());
        assertEquals(7, h.state.appliedSequence);
        assertEquals(100, h.state.rssi);
    }

    @Test
    public void parsesOpenRtxRevision() {
        byte[] p = {0x02, 0x01};
        assertEquals(0x0102, Kv4pProtocol.parseOpenRtxRevision(p, 2));
        assertEquals(-1, Kv4pProtocol.parseOpenRtxRevision(p, 1));
    }

    @Test
    public void desiredStateIsPacked() {
        byte[] s = Kv4pProtocol.encodeDesiredState(3, 0x1234, 1, 145.5f,
                                                   145.5f, 12, 0, 0);
        assertEquals(22, s.length);
        ByteBuffer b = ByteBuffer.wrap(s).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(3, b.getInt(0));
        assertEquals(0x1234, b.getShort(8));
        assertEquals(145.5f, b.getFloat(11), 0.0f);
        assertEquals(12, s[19]);
    }

    @Test
    public void mapsCtcssTones() {
        assertEquals(0, Kv4pProtocol.ctcssCode(0));
        assertEquals(1, Kv4pProtocol.ctcssCode(670));
        assertEquals(12, Kv4pProtocol.ctcssCode(1000));
        assertEquals(38, Kv4pProtocol.ctcssCode(2503));
        assertEquals(0, Kv4pProtocol.ctcssCode(1598));
    }

    @Test
    public void rssiShiftDependsOnModuleFirmware() {
        assertEquals(-120, Kv4pProtocol.rssiToDbm(17, false));
        assertEquals(-140, Kv4pProtocol.rssiToDbm(17, true));
    }

    @Test
    public void baudAckTellsTheModuleFirmware() {
        assertFalse(Kv4pProtocol.isSa8x8Module(new byte[] {0, 0, 0, 0}, 4));
        assertFalse(Kv4pProtocol.isSa8x8Module(new byte[] {0, 0, 0, 0, 0}, 5));
        assertTrue(Kv4pProtocol.isSa8x8Module(new byte[] {0, 0, 0, 0, 1}, 5));
    }
}
