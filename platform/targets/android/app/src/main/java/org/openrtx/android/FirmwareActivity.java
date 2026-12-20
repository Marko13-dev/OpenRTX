/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.IBinder;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import org.openrtx.android.kv4p.FirmwareFlasher;
import org.openrtx.android.kv4p.Kv4pProtocol;

/** Flashes the bundled OpenRTX kv4p HT firmware onto the connected radio. */
public final class FirmwareActivity extends AppCompatActivity
    implements FirmwareFlasher.Callback {
    private OpenRtxService service;
    private Button flashButton;
    private ProgressBar progress;
    private TextView status;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((OpenRtxService.LocalBinder) binder).getService();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    private final BroadcastReceiver usbPermissionReceiver =
        new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (UsbAccess.purposeOf(intent) != UsbAccess.PURPOSE_FLASH) {
                    return;
                }
                if (UsbAccess.isGranted(intent)) {
                    startFlashing();
                } else {
                    status.setText(R.string.usb_permission_denied);
                }
            }
        };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_firmware);
        flashButton = findViewById(R.id.firmware_flash);
        progress = findViewById(R.id.firmware_progress);
        status = findViewById(R.id.firmware_status);
        TextView info = findViewById(R.id.firmware_info);

        boolean bundled = FirmwareFlasher.isBundled(getAssets());
        if (bundled) {
            info.setText(getString(R.string.firmware_bundled,
                                   Kv4pProtocol.KV4P_FIRMWARE_VERSION,
                                   Kv4pProtocol.OPENRTX_REVISION));
        } else {
            info.setText(R.string.firmware_missing);
        }
        flashButton.setEnabled(bundled);
        flashButton.setOnClickListener(v -> startFlashing());

        bindService(new Intent(this, OpenRtxService.class), connection, 0);
        ContextCompat.registerReceiver(this, usbPermissionReceiver,
                                       new IntentFilter(UsbAccess.ACTION_PERMISSION),
                                       ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(usbPermissionReceiver);
        unbindService(connection);
        super.onDestroy();
    }

    private void startFlashing() {
        if (service == null) {
            return;
        }
        UsbManager manager = getSystemService(UsbManager.class);
        switch (service.flashFirmware(this)) {
            case OpenRtxService.FLASH_NO_DEVICE:
                Toast.makeText(this, getString(R.string.no_radio_found_devices,
                                               UsbAccess.describeDevices(manager)),
                               Toast.LENGTH_LONG).show();
                return;
            case OpenRtxService.FLASH_NO_PERMISSION:
                // Flashing restarts from the permission broadcast.
                UsbAccess.requestPermission(this, service.findRadio().getDevice(),
                                            UsbAccess.PURPOSE_FLASH);
                return;
            default:
                break;
        }
        flashButton.setEnabled(false);
        progress.setProgress(0);
        status.setText(R.string.firmware_connecting);
    }

    // FirmwareFlasher.Callback, called from the flashing thread.

    @Override
    public void onBootloader() {
        runOnUiThread(() -> status.setText(getString(R.string.firmware_progress, 0)));
    }

    @Override
    public void onProgress(int percent) {
        runOnUiThread(() -> {
            progress.setProgress(percent);
            status.setText(getString(R.string.firmware_progress, percent));
        });
    }

    @Override
    public void onDone(boolean success) {
        runOnUiThread(() -> {
            status.setText(success ? R.string.firmware_done
                                   : R.string.firmware_failed);
            flashButton.setEnabled(true);
        });
    }
}
