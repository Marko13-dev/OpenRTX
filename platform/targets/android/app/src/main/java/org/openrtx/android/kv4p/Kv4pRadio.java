/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android.kv4p;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.util.Log;

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.CommonUsbSerialPort;
import com.hoho.android.usbserial.driver.ProbeTable;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * USB link to a kv4p HT running the OpenRTX firmware. Translates the radio
 * state requested by the OpenRTX core into kv4p desired-state updates and
 * moves FM (ADPCM) and M17 (raw baseband) audio over the serial line.
 */
public final class Kv4pRadio implements SerialInputOutputManager.Listener,
                                        Kv4pProtocol.FrameListener {
    private static final String TAG = "Kv4pRadio";
    private static final int WRITE_TIMEOUT_MS = 500;
    private static final int WINDOW_TIMEOUT_MS = 500;
    private static final int RESET_PULSE_MS = 100;
    private static final int BAUD_RESTORE_SETTLE_MS = 20;
    private static final int READ_BUFFER_SIZE = 4096;
    private static final int WRITE_BATCH_BYTES = 4096;
    // Longer gaps are a new stream rather than lost frames.
    private static final int MAX_CONCEALED_FRAMES = 25;
    // The transmit lead holds about 0.5 s of baseband (50 frames) back by
    // design; more than that means the link is too slow.
    private static final int TX_BACKLOG_WARN_FRAMES = 100;

    /** Receives radio state and audio from the kv4p HT. */
    public interface Listener {
        void onConnected(Kv4pProtocol.Hello hello);

        void onDisconnected();

        void onRssi(int dbm);

        void onToneSquelch(boolean open);

        void onRxAudio(byte[] adpcm, int length);

        void onRxBaseband(short[] samples, int count);
    }

    private final Listener listener;
    private final Kv4pProtocol.Decoder decoder = new Kv4pProtocol.Decoder(this);
    private final LinkedBlockingQueue<byte[]> txQueue = new LinkedBlockingQueue<>();
    private final Object windowLock = new Object();

    private UsbSerialPort port;
    private SerialInputOutputManager ioManager;
    private Thread writer;
    private volatile boolean running;

    private Kv4pProtocol.Hello hello;
    // Revision of the OpenRTX additions, -1 until the radio has sent it.
    private volatile int openRtxRevision = -1;
    // False until the link runs at the baseband speed; nothing but the baud
    // request is sent before that.
    private boolean linkFast;
    // Known from the baud rate acknowledge; sa8x8-fw reports the RSSI calibrated.
    private volatile boolean sa8x8Module;
    private int windowSize;
    private int inFlight;
    private int sequence;

    private int rxFrequency = 145000000;
    private int txFrequency = 145000000;
    private int bandwidth;
    private int rxTone;
    private int txTone;
    private int txPowerMw;
    private boolean txDisable = true;
    private boolean baseband;
    private boolean ptt;
    private volatile int rxSequence = -1;
    private int rxLostFrames;

    public Kv4pRadio(Listener listener) {
        this.listener = listener;
    }

    /** Find the first USB device with a supported serial bridge. */
    public static UsbSerialDriver findDriver(UsbManager manager) {
        List<UsbSerialDriver> drivers = prober().findAllDrivers(manager);
        return drivers.isEmpty() ? null : drivers.get(0);
    }

    public static UsbSerialDriver probe(UsbDevice device) {
        return prober().probeDevice(device);
    }

    private static UsbSerialProber prober() {
        ProbeTable table = UsbSerialProber.getDefaultProbeTable();
        table.addProduct(0x239A, 0x810D, CdcAcmSerialDriver.class);
        // CH9102, a CDC-ACM bridge found on some ESP32 boards.
        table.addProduct(0x1A86, 0x55D4, CdcAcmSerialDriver.class);
        return new UsbSerialProber(table);
    }

    /** Open the port and reset the radio, which then sends its HELLO. */
    public synchronized void open(UsbManager manager, UsbSerialDriver driver)
        throws IOException {
        UsbDeviceConnection connection = manager.openDevice(driver.getDevice());
        if (connection == null) {
            throw new IOException("Cannot open USB device");
        }

        port = driver.getPorts().get(0);
        port.open(connection);
        port.setParameters(Kv4pProtocol.SERIAL_BAUD, 8,
                           UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
        // The default splits writes into separate 64-byte USB transfers.
        if (port instanceof CommonUsbSerialPort) {
            ((CommonUsbSerialPort) port).setWriteBufferSize(WRITE_BATCH_BYTES);
        }

        hello = null;
        openRtxRevision = -1;
        linkFast = false;
        running = true;
        txQueue.clear();
        writer = new Thread(this::writeLoop, "kv4p-writer");
        writer.start();
        ioManager = new SerialInputOutputManager(port, this);
        // The default of one 64-byte packet per read cannot keep up with the
        // baseband stream, and the bridge then overflows.
        ioManager.setReadBufferSize(READ_BUFFER_SIZE);
        ioManager.start();

        resetRadio(port);
    }

    /** Pulse EN through RTS, as esptool's hard reset does. */
    static void resetRadio(UsbSerialPort p) throws IOException {
        p.setDTR(false);
        p.setRTS(true);
        try {
            Thread.sleep(RESET_PULSE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        p.setRTS(false);
    }

    /**
     * Stop using the port for the kv4p protocol and hand it over, still open,
     * to the firmware flasher. The caller closes it.
     */
    public synchronized UsbSerialPort detachPort() {
        UsbSerialPort p = port;
        stopIo();
        port = null;
        return p;
    }

    public synchronized void close() {
        UsbSerialPort p = port;
        if ((p != null) && linkFast) {
            restoreStockBaud(p);
        }
        stopIo();
        port = null;
        if (p != null) {
            try {
                p.close();
            } catch (IOException e) {
                Log.w(TAG, "Closing port", e);
            }
        }
    }

    // Lets the stock kv4p app connect to a radio that is still running.
    private static void restoreStockBaud(UsbSerialPort p) {
        byte[] frame = Kv4pProtocol.encodeVendorFrame(
            Kv4pProtocol.HOST_SET_BAUD, baudPayload(Kv4pProtocol.SERIAL_BAUD),
            0, Integer.BYTES);
        try {
            p.write(frame, WRITE_TIMEOUT_MS);
            // The bridge sends the request on after the write has returned.
            Thread.sleep(BAUD_RESTORE_SETTLE_MS);
        } catch (IOException e) {
            Log.w(TAG, "Cannot restore the serial speed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] baudPayload(int baud) {
        return ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(baud).array();
    }

    private void stopIo() {
        running = false;
        if (ioManager != null) {
            ioManager.stop();
            ioManager = null;
        }
        if (writer != null) {
            writer.interrupt();
            writer = null;
        }
        hello = null;
        linkFast = false;
    }

    public synchronized boolean isReady() {
        return linkFast;
    }

    /** Revision of the OpenRTX firmware additions, -1 when not sent. */
    public int getOpenRtxRevision() {
        return openRtxRevision;
    }

    // The bundled firmware speaks the kv4p protocol version of the kv4p app,
    // so both apps accept it; the OpenRTX additions follow in their own frame.
    // Older OpenRTX firmware reported a version of its own, 1815 or below.
    private static boolean isOpenRtxFirmware(Kv4pProtocol.Hello h) {
        return h.hasBaseband()
               && (h.version == Kv4pProtocol.KV4P_FIRMWARE_VERSION);
    }

    public synchronized void setConfig(int rxFrequency, int txFrequency,
                                       int bandwidth, int rxTone, int txTone,
                                       int txPowerMw, boolean txDisable) {
        this.rxFrequency = rxFrequency;
        this.txFrequency = txFrequency;
        this.bandwidth = bandwidth;
        this.rxTone = rxTone;
        this.txTone = txTone;
        this.txPowerMw = txPowerMw;
        this.txDisable = txDisable;
        sendDesiredState();
    }

    public synchronized void setBaseband(boolean enable) {
        baseband = enable;
        rxSequence = -1;
        if (isReady()) {
            byte[] mode = {(byte) (enable ? 1 : 0)};
            enqueue(Kv4pProtocol.HOST_BASEBAND_MODE, mode, mode.length);
        }
        sendDesiredState();
    }

    public synchronized void setPtt(boolean on) {
        if (ptt == on) {
            return;
        }
        ptt = on;
        sendDesiredState();
    }

    public void sendTxAudio(byte[] adpcm, int length) {
        enqueue(Kv4pProtocol.HOST_TX_AUDIO, adpcm, length);
    }

    public void sendTxBaseband(short[] samples, int count) {
        byte[] raw = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            raw[2 * i] = (byte) samples[i];
            raw[2 * i + 1] = (byte) (samples[i] >> 8);
        }
        enqueue(Kv4pProtocol.HOST_TX_BASEBAND, raw, raw.length);
        int backlog = txQueue.size();
        if (backlog > TX_BACKLOG_WARN_FRAMES) {
            Log.w(TAG, "TX backlog: " + backlog + " frames, the link is too slow");
        }
    }

    private void sendDesiredState() {
        if (!isReady()) {
            return;
        }

        int flags = Kv4pProtocol.FLAG_RADIO_CONFIG_VALID
                  | Kv4pProtocol.FLAG_RX_AUDIO_OPEN
                  | Kv4pProtocol.FLAG_RSSI_ENABLED
                  | Kv4pProtocol.FLAG_ENABLE_STATUS_REPORTS;
        if (!txDisable) {
            flags |= Kv4pProtocol.FLAG_TX_ALLOWED;
        }
        if (txPowerMw >= 1000) {
            flags |= Kv4pProtocol.FLAG_HIGH_POWER;
        }
        // FM voice gets the firmware emphasis and filters; M17 must stay flat.
        if (!baseband) {
            flags |= Kv4pProtocol.FLAG_FILTER_PRE
                   | Kv4pProtocol.FLAG_FILTER_HIGH
                   | Kv4pProtocol.FLAG_FILTER_LOW;
        }
        if (ptt && !txDisable) {
            flags |= Kv4pProtocol.FLAG_PTT_REQUESTED;
        }

        sequence += 1;
        byte[] state = Kv4pProtocol.encodeDesiredState(
            sequence, flags, bandwidth, txFrequency / 1e6f,
            rxFrequency / 1e6f, Kv4pProtocol.ctcssCode(txTone), 0,
            Kv4pProtocol.ctcssCode(rxTone));
        enqueue(Kv4pProtocol.HOST_DESIRED_STATE, state, state.length);
    }

    private void enqueue(int command, byte[] payload, int length) {
        if (running) {
            txQueue.offer(Kv4pProtocol.encodeVendorFrame(command, payload, 0,
                                                         length));
        }
    }

    private void writeLoop() {
        ByteArrayOutputStream batch = new ByteArrayOutputStream(WRITE_BATCH_BYTES);
        byte[] next = null;
        try {
            while (running) {
                byte[] frame = (next != null) ? next : txQueue.take();
                next = null;
                waitWindow(frame.length);
                batch.reset();
                batch.write(frame, 0, frame.length);
                // Each USB transfer costs about a millisecond: send what is
                // queued and fits the window in one.
                while ((batch.size() < WRITE_BATCH_BYTES)
                       && ((next = txQueue.poll()) != null)
                       && tryReserveWindow(next.length)) {
                    batch.write(next, 0, next.length);
                    next = null;
                }
                UsbSerialPort p = port;
                if (p == null) {
                    break;
                }
                p.write(batch.toByteArray(), WRITE_TIMEOUT_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            Log.w(TAG, "Write failed", e);
            onRunError(e);
        }
    }

    // The firmware acknowledges each processed frame with its encoded size.
    private void waitWindow(int length) throws InterruptedException {
        synchronized (windowLock) {
            long deadline = System.nanoTime()
                            + TimeUnit.MILLISECONDS.toNanos(WINDOW_TIMEOUT_MS);
            while ((windowSize > 0) && (inFlight + length > windowSize)) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    Log.w(TAG, "Flow control timeout, resetting window");
                    inFlight = 0;
                    break;
                }
                TimeUnit.NANOSECONDS.timedWait(windowLock, left);
            }
            inFlight += length;
        }
    }

    private boolean tryReserveWindow(int length) {
        synchronized (windowLock) {
            if ((windowSize > 0) && (inFlight + length > windowSize)) {
                return false;
            }
            inFlight += length;
            return true;
        }
    }

    @Override
    public void onNewData(byte[] data) {
        if (running) {
            decoder.feed(data, data.length);
        }
    }

    @Override
    public void onRunError(Exception e) {
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
        }
        Log.w(TAG, "Serial link lost", e);
        // Not from the IO threads themselves: stopping them may wait for them.
        new Thread(() -> {
            close();
            listener.onDisconnected();
        }, "kv4p-close").start();
    }

    @Override
    public void onCommand(int command, byte[] payload, int length) {
        switch (command) {
            case Kv4pProtocol.DEV_HELLO:
                handleHello(payload, length);
                break;
            case Kv4pProtocol.DEV_WINDOW_UPDATE:
                if (length >= 4) {
                    int size = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8)
                               | ((payload[2] & 0xFF) << 16)
                               | ((payload[3] & 0xFF) << 24);
                    synchronized (windowLock) {
                        inFlight = Math.max(0, inFlight - size);
                        windowLock.notifyAll();
                    }
                }
                break;
            case Kv4pProtocol.DEV_DEVICE_STATE:
                if (length >= Kv4pProtocol.DEVICE_STATE_SIZE) {
                    handleDeviceState(
                        Kv4pProtocol.parseDeviceState(payload, 0));
                }
                break;
            case Kv4pProtocol.DEV_RX_AUDIO:
                listener.onRxAudio(payload, length);
                break;
            case Kv4pProtocol.DEV_RX_BASEBAND:
                handleBaseband(payload, length);
                break;
            case Kv4pProtocol.DEV_BAUD_ACK:
                handleBaudAck(payload, length);
                break;
            case Kv4pProtocol.DEV_OPENRTX_VERSION:
                handleOpenRtxVersion(payload, length);
                break;
            default:
                break;
        }
    }

    // Called from the USB read thread only, apart from the reset in setBaseband.
    private void handleBaseband(byte[] payload, int length) {
        if (length < 2) {
            return;
        }
        int seq = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8);
        int count = (length - 2) / 2;
        int lost = (rxSequence < 0) ? 0 : ((seq - rxSequence - 1) & 0xFFFF);
        rxSequence = seq;

        // Silence of the right length keeps the demodulator's symbol timing.
        if ((lost > 0) && (lost <= MAX_CONCEALED_FRAMES)) {
            rxLostFrames += lost;
            Log.w(TAG, "Lost " + lost + " baseband frames, " + rxLostFrames
                       + " in total");
            short[] silence = new short[count];
            for (int i = 0; i < lost; i++) {
                listener.onRxBaseband(silence, count);
            }
        }

        short[] samples = new short[count];
        for (int i = 0; i < count; i++) {
            samples[i] = (short) ((payload[2 + 2 * i] & 0xFF)
                                  | (payload[3 + 2 * i] << 8));
        }
        listener.onRxBaseband(samples, count);
    }

    private void handleHello(byte[] payload, int length) {
        Kv4pProtocol.Hello h = Kv4pProtocol.parseHello(payload, length);
        if (h == null) {
            return;
        }

        synchronized (this) {
            hello = h;
            openRtxRevision = -1;
            linkFast = false;
            sa8x8Module = false;
            sequence = h.state.appliedSequence;
            synchronized (windowLock) {
                windowSize = h.windowSize;
                inFlight = 0;
                windowLock.notifyAll();
            }
        }

        // OpenRTX firmware sends its revision next.
        if (!isOpenRtxFirmware(h)) {
            listener.onConnected(h);
        }
    }

    private void handleOpenRtxVersion(byte[] payload, int length) {
        Kv4pProtocol.Hello h;
        synchronized (this) {
            h = hello;
            if ((h == null) || !isOpenRtxFirmware(h)) {
                return;
            }
            openRtxRevision = Kv4pProtocol.parseOpenRtxRevision(payload,
                                                                length);
        }

        if (openRtxRevision >= Kv4pProtocol.OPENRTX_REVISION) {
            // The radio answers at the old speed, then switches.
            byte[] baud = baudPayload(Kv4pProtocol.BASEBAND_SERIAL_BAUD);
            enqueue(Kv4pProtocol.HOST_SET_BAUD, baud, baud.length);
        } else {
            listener.onConnected(h);
        }
    }

    // Called from the USB read thread, which is the only one using the port
    // for reading, so changing its speed here cannot race a read.
    private void handleBaudAck(byte[] payload, int length) {
        Kv4pProtocol.Hello h;
        synchronized (this) {
            h = hello;
            if ((h == null) || (port == null)) {
                return;
            }
            sa8x8Module = Kv4pProtocol.isSa8x8Module(payload, length);
            try {
                port.setParameters(Kv4pProtocol.BASEBAND_SERIAL_BAUD, 8,
                                   UsbSerialPort.STOPBITS_1,
                                   UsbSerialPort.PARITY_NONE);
            } catch (IOException e) {
                Log.w(TAG, "Cannot change the serial speed", e);
                return;
            }
            linkFast = true;
            setBaseband(baseband);
        }
        listener.onConnected(h);
    }

    private void handleDeviceState(Kv4pProtocol.DeviceState s) {
        synchronized (this) {
            // The firmware bumps the sequence itself, e.g. on a TX timeout.
            if (s.appliedSequence > sequence) {
                sequence = s.appliedSequence;
            }
        }
        if ((s.flags & Kv4pProtocol.FLAG_TX_ACTIVE) == 0) {
            listener.onRssi(Kv4pProtocol.rssiToDbm(s.rssi, sa8x8Module));
        }
        listener.onToneSquelch((s.flags & Kv4pProtocol.FLAG_SQUELCHED) == 0);
    }
}
