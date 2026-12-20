/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbManager;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;

import org.openrtx.android.kv4p.FirmwareFlasher;
import org.openrtx.android.kv4p.Kv4pProtocol;
import org.openrtx.android.kv4p.Kv4pRadio;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * Hosts the OpenRTX core for the lifetime of the process and connects it to
 * the kv4p HT and to the phone audio. The core cannot be restarted inside a
 * process, so powering it off ends the process.
 */
public final class OpenRtxService extends Service
    implements NativeBridge.Listener, Kv4pRadio.Listener {
    private static final String TAG = "OpenRtxService";
    private static final String CHANNEL_ID = "radio";
    private static final int NOTIFICATION_ID = 1;
    private static final int POLL_INTERVAL_MS = 2000;
    private static final int HELLO_TIMEOUT_MS = 3000;
    // Lets the radio play out its transmit buffer before PTT is released.
    private static final int BASEBAND_TX_TAIL_MS = 100;

    /** Receives display and status updates, on arbitrary threads. */
    public interface UiListener {
        void onFrame();

        void onLeds(int mask);

        void onBacklight(int level);

        void onStatus(String status, boolean firmwareUpdateNeeded);

        void onShutdown();
    }

    public final class LocalBinder extends Binder {
        public OpenRtxService getService() {
            return OpenRtxService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Kv4pRadio radio = new Kv4pRadio(this);
    private final AudioEngine audio = new AudioEngine(radio);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable releasePtt = () -> radio.setPtt(false);
    private final Runnable helloTimeout = this::onHelloTimeout;
    private HandlerThread controlThread;
    private Handler control;

    private volatile UiListener uiListener;
    private volatile int leds;
    private volatile int backlight = 100;
    private volatile String status;
    private volatile boolean firmwareUpdateNeeded;
    private volatile boolean baseband;
    private UsbSerialDriver driver;
    private static boolean coreStarted;
    private volatile boolean shutdownRequested;

    @Override
    public void onCreate() {
        super.onCreate();
        status = getString(R.string.status_disconnected);
        controlThread = new HandlerThread("radio-control");
        controlThread.start();
        control = new Handler(controlThread.getLooper());

        startInForeground();
        installVoicePrompts();

        NativeBridge.setListener(this);
        if (!coreStarted) {
            int ret = NativeBridge.nativeStart(getFilesDir().getAbsolutePath());
            if (ret != 0) {
                Log.e(TAG, "OpenRTX start failed: " + ret);
            }
            coreStarted = true;
        }
        mainHandler.post(this::pollPhoneState);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        boolean coreExited = shutdownRequested;
        mainHandler.removeCallbacksAndMessages(null);
        audio.stopAll();
        radio.close();
        controlThread.quitSafely();
        super.onDestroy();
        if (coreExited) {
            killProcess();
        }
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
            CHANNEL_ID, getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.presence_audio_online)
            .setOngoing(true)
            .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    // The core reads voiceprompts.vpc from its working folder.
    private void installVoicePrompts() {
        File dst = new File(getFilesDir(), "voiceprompts.vpc");
        try (InputStream in = getAssets().open("voiceprompts.vpc");
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            Log.w(TAG, "No voice prompts bundled", e);
        }
    }

    private void pollPhoneState() {
        Intent battery = registerReceiver(
            null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            int mv = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            if (mv > 0) {
                NativeBridge.nativeSetBattery(mv);
            }
        }
        AudioManager am = getSystemService(AudioManager.class);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int vol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        NativeBridge.nativeSetVolume(max > 0 ? (vol * 255) / max : 0);
        mainHandler.postDelayed(this::pollPhoneState, POLL_INTERVAL_MS);
    }

    public void setUiListener(UiListener l) {
        uiListener = l;
        if (l != null) {
            l.onLeds(leds);
            l.onBacklight(backlight);
            l.onStatus(status, firmwareUpdateNeeded);
            l.onFrame();
        }
    }

    public boolean getFrame(ByteBuffer frame) {
        return NativeBridge.nativeGetFrame(frame);
    }

    public void setKeys(int keys) {
        NativeBridge.nativeSetKeys(keys);
    }

    public void setPtt(boolean pressed) {
        NativeBridge.nativeSetPtt(pressed);
    }

    public void powerOff() {
        NativeBridge.nativePowerOff();
    }

    public void connect(UsbSerialDriver d) {
        control.post(() -> {
            radio.close();
            driver = d;
            setStatus(getString(R.string.status_connecting,
                                d.getDevice().getProductName()), false);
            try {
                radio.open(getSystemService(UsbManager.class), d);
                control.postDelayed(helloTimeout, HELLO_TIMEOUT_MS);
            } catch (IOException e) {
                Log.e(TAG, "Cannot open radio", e);
                setStatus(getString(R.string.status_disconnected), false);
            }
        });
    }

    private void onHelloTimeout() {
        // Stock firmware is understood and reported with its version; only
        // older OpenRTX firmware, which started at another speed, is silent.
        setStatus(getString(R.string.status_needs_firmware, "0"), true);
    }

    public static final int FLASH_STARTED = 0;
    public static final int FLASH_NO_DEVICE = 1;
    public static final int FLASH_NO_PERMISSION = 2;

    /** The radio to flash: the connected one, else the first one on USB. */
    public UsbSerialDriver findRadio() {
        UsbSerialDriver d = driver;
        return (d != null) ? d
                           : Kv4pRadio.findDriver(getSystemService(UsbManager.class));
    }

    /** Flash the bundled firmware, then reconnect. */
    public int flashFirmware(FirmwareFlasher.Callback callback) {
        UsbSerialDriver d = findRadio();
        if (d == null) {
            return FLASH_NO_DEVICE;
        }
        if (!getSystemService(UsbManager.class).hasPermission(d.getDevice())) {
            return FLASH_NO_PERMISSION;
        }
        control.post(() -> {
            control.removeCallbacks(helloTimeout);
            UsbSerialPort port = radio.detachPort();
            try {
                if (port == null) {
                    port = d.getPorts().get(0);
                    port.open(getSystemService(UsbManager.class)
                                  .openDevice(d.getDevice()));
                }
                FirmwareFlasher.flash(getAssets(), port, callback);
            } catch (IOException e) {
                Log.e(TAG, "Cannot open radio for flashing", e);
                callback.onDone(false);
            } finally {
                closeQuietly(port);
            }
            connect(d);
        });
        return FLASH_STARTED;
    }

    private static void closeQuietly(UsbSerialPort port) {
        if (port == null) {
            return;
        }
        try {
            port.close();
        } catch (IOException e) {
            Log.w(TAG, "Closing port", e);
        }
    }

    private void setStatus(String s, boolean needsFirmware) {
        status = s;
        firmwareUpdateNeeded = needsFirmware;
        UiListener l = uiListener;
        if (l != null) {
            l.onStatus(s, needsFirmware);
        }
    }

    // NativeBridge.Listener, called from the OpenRTX threads.

    @Override
    public void onHostEvent(int event, int arg) {
        UiListener l = uiListener;
        switch (event) {
            case NativeBridge.EVENT_SHUTDOWN:
                onCoreShutdown();
                break;
            case NativeBridge.EVENT_FRAME:
                if (l != null) {
                    l.onFrame();
                }
                break;
            case NativeBridge.EVENT_BACKLIGHT:
                backlight = arg;
                if (l != null) {
                    l.onBacklight(arg);
                }
                break;
            case NativeBridge.EVENT_LED_ON:
            case NativeBridge.EVENT_LED_OFF:
                updateLed(event == NativeBridge.EVENT_LED_ON, arg);
                break;
            case NativeBridge.EVENT_BEEP_START:
                audio.beepStart(arg);
                break;
            case NativeBridge.EVENT_BEEP_STOP:
                audio.beepStop();
                break;
            case NativeBridge.EVENT_RADIO_MODE:
                baseband = (arg == NativeBridge.OPMODE_M17);
                control.post(() -> radio.setBaseband(baseband));
                break;
            case NativeBridge.EVENT_RADIO_RX:
            case NativeBridge.EVENT_RADIO_OFF:
                releasePtt();
                break;
            case NativeBridge.EVENT_RADIO_TX:
                // Queued right away, so it reaches the radio before the
                // baseband the modulator starts producing next.
                control.removeCallbacks(releasePtt);
                radio.setPtt(true);
                break;
            case NativeBridge.EVENT_FM_RX_AUDIO:
                audio.setFmRxAudio(arg != 0);
                break;
            case NativeBridge.EVENT_FM_TX_AUDIO:
                audio.setFmTxAudio(arg != 0);
                break;
            case NativeBridge.EVENT_STREAM_START:
                audio.startStream(arg >>> 24, arg & 0xFFFFFF);
                break;
            case NativeBridge.EVENT_STREAM_STOP:
                audio.stopStream(arg);
                break;
            default:
                break;
        }
    }

    private void releasePtt() {
        // The stream stop comes first, so the pump is ending with the last frames.
        audio.awaitBasebandTx();
        control.post(() -> {
            control.removeCallbacks(releasePtt);
            control.postDelayed(releasePtt, baseband ? BASEBAND_TX_TAIL_MS : 0);
        });
    }

    private void updateLed(boolean on, int led) {
        int mask = on ? (leds | (1 << led)) : (leds & ~(1 << led));
        leds = mask;
        UiListener l = uiListener;
        if (l != null) {
            l.onLeds(mask);
        }
    }

    @Override
    public void onRadioConfig(int rxFrequency, int txFrequency, int bandwidth,
                              int rxTone, int txTone, int txPowerMw,
                              boolean txDisable) {
        control.post(() -> radio.setConfig(rxFrequency, txFrequency, bandwidth,
                                           rxTone, txTone, txPowerMw,
                                           txDisable));
    }

    private void onCoreShutdown() {
        shutdownRequested = true;
        mainHandler.post(() -> {
            UiListener l = uiListener;
            if (l != null) {
                l.onShutdown();
            }
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            // The service stays alive while the activity is bound.
            mainHandler.postDelayed(this::killProcess, 500);
        });
    }

    // The core has exited and cannot run again in this process.
    private void killProcess() {
        Process.killProcess(Process.myPid());
    }

    // Kv4pRadio.Listener, called from the USB threads.

    @Override
    public void onConnected(Kv4pProtocol.Hello hello) {
        control.removeCallbacks(helloTimeout);
        String band = (hello.rfModuleType == 1) ? "UHF" : "VHF";
        int revision = radio.getOpenRtxRevision();
        if (radio.isReady()) {
            setStatus(getString(R.string.status_connected, hello.version,
                                revision, band),
                      false);
        } else {
            String firmware = (revision < 0)
                                  ? Integer.toString(hello.version)
                                  : hello.version + " r" + revision;
            setStatus(getString(R.string.status_needs_firmware, firmware),
                      true);
        }
    }

    @Override
    public void onDisconnected() {
        audio.setFmRxAudio(false);
        setStatus(getString(R.string.status_disconnected), false);
    }

    @Override
    public void onRssi(int dbm) {
        NativeBridge.nativeSetRssi(dbm);
    }

    @Override
    public void onToneSquelch(boolean open) {
        NativeBridge.nativeSetToneSquelch(open);
    }

    @Override
    public void onRxAudio(byte[] adpcm, int length) {
        audio.onFmRxAudio(adpcm, length);
    }

    @Override
    public void onRxBaseband(short[] samples, int count) {
        NativeBridge.nativeAudioWrite(NativeBridge.AUDIO_RTX_IN, samples,
                                      count);
    }
}
