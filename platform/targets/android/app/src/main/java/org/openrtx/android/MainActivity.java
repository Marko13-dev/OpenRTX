/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.hoho.android.usbserial.driver.UsbSerialDriver;

import org.openrtx.android.kv4p.Kv4pRadio;

import java.util.ArrayList;
import java.util.List;

/** Radio front panel: screen, keypad and PTT. */
public final class MainActivity extends AppCompatActivity
    implements OpenRtxService.UiListener {
    private static final int REQUEST_PERMISSIONS = 1;

    // Label and key bit for each keypad button, row by row.
    private static final String[][] LABELS = {
        {"Menu", "▲", "ESC"},
        {"MONI", "▼", "F1"},
        {"1", "2", "3"},
        {"4", "5", "6"},
        {"7", "8", "9"},
        {"*", "0", "#"},
    };
    // Letters printed under each label, same layout as LABELS.
    private static final String[][] LETTERS = {
        {"", "", ""},
        {"", "", ""},
        {".,? ", "ABC ", "DEF "},
        {"GHI ", "JKL ", "MNO "},
        {"PQRS", "TUV ", "WXYZ"},
        {"    ", " __ ", "    "},
    };
    private static final int KEY_COLOR = Color.rgb(0x33, 0x33, 0x33);
    private static final int KEY_PRESSED_COLOR = Color.rgb(0x55, 0x55, 0x55);
    private static final float KEY_CORNER_RADIUS_DP = 8;
    // Default button text is 14sp; the letters scale relative to this size.
    private static final float KEY_TEXT_SIZE_SP = 18;
    private static final float LETTERS_SIZE = 0.6f;
    private static final int LETTERS_COLOR = Color.rgb(0x44, 0x99, 0xff);

    private static final int[][] KEYS = {
        {NativeBridge.KEY_ENTER, NativeBridge.KEY_UP, NativeBridge.KEY_ESC},
        {NativeBridge.KEY_MONI, NativeBridge.KEY_DOWN, NativeBridge.KEY_F1},
        {NativeBridge.KEY_0 << 1, NativeBridge.KEY_0 << 2,
         NativeBridge.KEY_0 << 3},
        {NativeBridge.KEY_0 << 4, NativeBridge.KEY_0 << 5,
         NativeBridge.KEY_0 << 6},
        {NativeBridge.KEY_0 << 7, NativeBridge.KEY_0 << 8,
         NativeBridge.KEY_0 << 9},
        {NativeBridge.KEY_STAR, NativeBridge.KEY_0, NativeBridge.KEY_HASH},
    };

    private ScreenView screen;
    private TextView statusView;
    private View ledView;
    private OpenRtxService service;
    private boolean serviceBound;
    private int keys;
    private boolean framePending;
    private UsbDevice pendingDevice;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((OpenRtxService.LocalBinder) binder).getService();
            service.setUiListener(MainActivity.this);
            if (pendingDevice != null) {
                connectDevice(pendingDevice);
                pendingDevice = null;
            }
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
                if (UsbAccess.purposeOf(intent) != UsbAccess.PURPOSE_CONNECT) {
                    return;
                }
                UsbDevice device = intent.getParcelableExtra(
                    UsbManager.EXTRA_DEVICE);
                if (UsbAccess.isGranted(intent) && (device != null)) {
                    connectDevice(device);
                } else {
                    Toast.makeText(MainActivity.this,
                                   R.string.usb_permission_denied,
                                   Toast.LENGTH_SHORT).show();
                }
            }
        };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        screen = findViewById(R.id.screen);
        statusView = findViewById(R.id.status);
        ledView = findViewById(R.id.led);
        buildKeypad(findViewById(R.id.keypad));
        setupPtt(findViewById(R.id.ptt));

        ContextCompat.registerReceiver(this, usbPermissionReceiver,
                                       new IntentFilter(UsbAccess.ACTION_PERMISSION),
                                       ContextCompat.RECEIVER_NOT_EXPORTED);
        handleUsbIntent(getIntent());
        requestPermissionsAndStart();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleUsbIntent(intent);
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(usbPermissionReceiver);
        if (service != null) {
            service.setUiListener(null);
        }
        if (serviceBound) {
            unbindService(connection);
        }
        super.onDestroy();
    }

    private void requestPermissionsAndStart() {
        List<String> missing = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            && (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (missing.isEmpty()) {
            startRadioService();
        } else {
            requestPermissions(missing.toArray(new String[0]),
                               REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) {
            startRadioService();
        } else {
            statusView.setText(R.string.mic_permission_needed);
        }
    }

    private void startRadioService() {
        if (serviceBound) {
            return;
        }
        Intent intent = new Intent(this, OpenRtxService.class);
        ContextCompat.startForegroundService(this, intent);
        serviceBound = bindService(intent, connection, BIND_AUTO_CREATE);
    }

    private void buildKeypad(LinearLayout keypad) {
        for (int row = 0; row < LABELS.length; row++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            keypad.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
            for (int col = 0; col < LABELS[row].length; col++) {
                Button b = new Button(this);
                b.setText(keyLabel(LABELS[row][col], LETTERS[row][col]));
                b.setTextColor(Color.WHITE);
                b.setTextSize(KEY_TEXT_SIZE_SP);
                b.setBackground(keyBackground());
                b.setPadding(0, 0, 0, 0);
                b.setMinWidth(0);
                b.setMinHeight(0);
                bindKey(b, KEYS[row][col]);
                line.addView(b, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
            }
        }
    }

    // Plain background: the default button drawable has built-in insets.
    private Drawable keyBackground() {
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[] {android.R.attr.state_pressed},
                            keyShape(KEY_PRESSED_COLOR));
        background.addState(new int[] {}, keyShape(KEY_COLOR));
        return background;
    }

    private GradientDrawable keyShape(int color) {
        float density = getResources().getDisplayMetrics().density;
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(KEY_CORNER_RADIUS_DP * density);
        shape.setColor(color);
        shape.setStroke(Math.round(density), Color.BLACK);
        return shape;
    }

    private static CharSequence keyLabel(String main, String letters) {
        if (letters.isEmpty()) {
            return main;
        }
        SpannableString label = new SpannableString(main + "  " + letters);
        int start = main.length() + 1;
        label.setSpan(new RelativeSizeSpan(LETTERS_SIZE), start, label.length(),
                      Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new ForegroundColorSpan(LETTERS_COLOR), start,
                      label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return label;
    }

    // Keys are held while touched, so the core sees long presses too.
    @SuppressLint("ClickableViewAccessibility")
    private void bindKey(View v, int key) {
        v.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    keys |= key;
                    view.setPressed(true);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    keys &= ~key;
                    view.setPressed(false);
                    break;
                default:
                    return true;
            }
            if (service != null) {
                service.setKeys(keys);
            }
            return true;
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupPtt(View ptt) {
        ptt.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if ((action == MotionEvent.ACTION_DOWN)
                || (action == MotionEvent.ACTION_UP)
                || (action == MotionEvent.ACTION_CANCEL)) {
                boolean down = (action == MotionEvent.ACTION_DOWN);
                view.setPressed(down);
                if (service != null) {
                    service.setPtt(down);
                }
            }
            return true;
        });
    }

    private void handleUsbIntent(Intent intent) {
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (service != null) {
                connectDevice(device);
            } else {
                pendingDevice = device;
            }
        }
    }

    private void connectRadio() {
        UsbManager manager = getSystemService(UsbManager.class);
        UsbSerialDriver driver = Kv4pRadio.findDriver(manager);
        if (driver == null) {
            Toast.makeText(this, getString(R.string.no_radio_found_devices,
                                           UsbAccess.describeDevices(manager)),
                           Toast.LENGTH_LONG).show();
            return;
        }
        UsbDevice device = driver.getDevice();
        if (manager.hasPermission(device)) {
            connectDevice(device);
            return;
        }
        UsbAccess.requestPermission(this, device, UsbAccess.PURPOSE_CONNECT);
    }

    private void connectDevice(UsbDevice device) {
        UsbSerialDriver driver = (device != null) ? Kv4pRadio.probe(device) : null;
        if ((driver == null) || (service == null)) {
            return;
        }
        service.connect(driver);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.menu_connect) {
            connectRadio();
        } else if (id == R.id.menu_firmware) {
            startActivity(new Intent(this, FirmwareActivity.class));
        } else if ((id == R.id.menu_power_off) && (service != null)) {
            service.powerOff();
        } else {
            return super.onOptionsItemSelected(item);
        }
        return true;
    }

    // OpenRtxService.UiListener, called from any thread.

    @Override
    public void onFrame() {
        synchronized (this) {
            if (framePending) {
                return;
            }
            framePending = true;
        }
        runOnUiThread(() -> {
            synchronized (this) {
                framePending = false;
            }
            if (service != null) {
                screen.update(service);
            }
        });
    }

    @Override
    public void onLeds(int mask) {
        // Bit 0 is the green LED and bit 1 the red one, as in led_t.
        boolean green = (mask & 1) != 0;
        boolean red = (mask & 2) != 0;
        int color = Color.rgb(red ? 230 : 40, green ? (red ? 140 : 200) : 40, 40);
        runOnUiThread(() -> ledView.setBackgroundColor(color));
    }

    @Override
    public void onBacklight(int level) {
        runOnUiThread(() -> screen.setBacklight(level));
    }

    @Override
    public void onStatus(String status, boolean firmwareUpdateNeeded) {
        runOnUiThread(() -> statusView.setText(status));
    }

    @Override
    public void onShutdown() {
        runOnUiThread(this::finishAndRemoveTask);
    }
}
