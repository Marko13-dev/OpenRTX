/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android.kv4p;

import static org.dkaukov.esp32.chip.Esp32ChipId.ESP32;

import android.content.res.AssetManager;
import android.util.Log;

import com.hoho.android.usbserial.driver.UsbSerialPort;

import org.dkaukov.esp32.chip.FlashRegion;
import org.dkaukov.esp32.core.EspFlasherApi;
import org.dkaukov.esp32.io.ProgressCallback;
import org.dkaukov.esp32.io.SerialTransport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/**
 * Writes the bundled kv4p HT firmware through the ESP32 ROM bootloader, with
 * the same regions and steps as the kv4p app (FirmwareUtils.java). The NVS
 * partition holding the board configuration is left untouched.
 */
public final class FirmwareFlasher {
    private static final String TAG = "FirmwareFlasher";
    private static final String ASSET_DIR = "firmware/";
    private static final String[] IMAGES = {
        "bootloader.bin", "partitions.bin", "boot_app0.bin", "firmware.bin",
    };
    private static final FlashRegion[] REGIONS = {
        FlashRegion.BOOTLOADER, FlashRegion.PARTITION_TABLE,
        FlashRegion.APP_BOOTLOADER, FlashRegion.APP_0,
    };

    /** Progress of a flashing run, called from the flashing thread. */
    public interface Callback {
        void onBootloader();

        void onProgress(int percent);

        void onDone(boolean success);
    }

    private FirmwareFlasher() {}

    /** True if the APK carries all the firmware images. */
    public static boolean isBundled(AssetManager assets) {
        try {
            String[] files = assets.list("firmware");
            if (files == null) {
                return false;
            }
            int found = 0;
            for (String image : IMAGES) {
                for (String f : files) {
                    if (f.equals(image)) {
                        found++;
                    }
                }
            }
            return found == IMAGES.length;
        } catch (IOException e) {
            return false;
        }
    }

    /** Flash the bundled images. Blocks; run it off the main thread. */
    public static void flash(AssetManager assets, UsbSerialPort port,
                             Callback callback) {
        boolean ok = false;
        try {
            byte[][] images = new byte[IMAGES.length][];
            int total = 0;
            for (int i = 0; i < IMAGES.length; i++) {
                images[i] = readAsset(assets, ASSET_DIR + IMAGES[i]);
                total += images[i].length;
            }

            setBaudRate(port, EspFlasherApi.ESP_ROM_BAUD);
            EspFlasherApi.StartStage start =
                EspFlasherApi.connect(transport(port))
                    .withCallBack(progress(images, total, callback));
            callback.onBootloader();

            EspFlasherApi.StubReadyStage stage =
                start.withBaudRate(EspFlasherApi.ESP_ROM_BAUD_HIGHEST,
                                   b -> setBaudRate(port, b))
                    .chipDetect()
                    .loadStub()
                    .withCompression(false);
            for (int i = 0; i < REGIONS.length - 1; i++) {
                stage = stage.writeFlash(ESP32.getRegion(REGIONS[i]), images[i]);
            }
            int app = REGIONS.length - 1;
            stage.withCompression(true)
                .writeFlash(ESP32.getRegion(REGIONS[app]), images[app])
                .reset();
            ok = true;
        } catch (Exception e) {
            Log.e(TAG, "Flashing failed", e);
        }
        callback.onDone(ok);
    }

    private static void setBaudRate(UsbSerialPort port, int baud) {
        try {
            port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1,
                               UsbSerialPort.PARITY_NONE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static SerialTransport transport(UsbSerialPort port) {
        return new SerialTransport() {
            @Override
            public int read(byte[] buffer, int length) throws IOException {
                return port.read(buffer, length, 100);
            }

            @Override
            public void write(byte[] buffer, int length) throws IOException {
                port.write(buffer, length, 0);
            }

            @Override
            public void setControlLines(boolean dtr, boolean rts)
                throws IOException {
                port.setDTR(dtr);
                port.setRTS(rts);
            }
        };
    }

    private static ProgressCallback progress(byte[][] images, int total,
                                             Callback callback) {
        return new ProgressCallback() {
            private int part;
            private int done;

            @Override
            public void onProgress(float pct) {
                if (part >= images.length) {
                    return;
                }
                float bytes = done + images[part].length * (pct / 100.0f);
                callback.onProgress(Math.round(bytes * 100.0f / total));
            }

            @Override
            public void onInfo(String value) {
                Log.d(TAG, value);
            }

            @Override
            public void onEnd() {
                if (part < images.length) {
                    done += images[part].length;
                }
                part++;
            }
        };
    }

    private static byte[] readAsset(AssetManager assets, String name)
        throws IOException {
        try (InputStream in = assets.open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }
}
