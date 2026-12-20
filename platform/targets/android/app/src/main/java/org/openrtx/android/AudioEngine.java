/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

import org.openrtx.android.kv4p.ImaAdpcm;
import org.openrtx.android.kv4p.Kv4pProtocol;
import org.openrtx.android.kv4p.Kv4pRadio;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Phone audio for the OpenRTX core: speaker and microphone streams of the
 * core, analog FM audio exchanged with the kv4p HT as ADPCM, the baseband
 * transmit pump and beeps.
 */
final class AudioEngine {
    private static final String TAG = "AudioEngine";
    private static final int READ_TIMEOUT_MS = 50;
    // Baseband held back before the first frame is sent: the backlog that
    // covers stalls once the radio streams, such as the microphone starting.
    // It delays the end of a transmission as much. Measured on air with the
    // kv4p firmware's sa8x8 profile, the carrier is settled 0.15 s after
    // key-up, and M17 decoded every frame with a 0.2 s lead.
    private static final int TX_LEAD_MS = 250;
    // Silence queued after the last frame: the radio still holds that much.
    private static final int TX_TAIL_FRAMES = 20;
    // Duration of one baseband frame on the wire.
    private static final int FRAME_MS = 1000 * Kv4pProtocol.BASEBAND_FRAME_SAMPLES
                                        / Kv4pProtocol.BASEBAND_SAMPLE_RATE;
    // Longer than the transmit lead, which a short transmission waits out.
    private static final int TX_FLUSH_TIMEOUT_MS = 2500;
    // Per mille of the modulator output sent to the radio. Measured on air:
    // about +-2.4 kHz peak deviation, the M17 outer symbols.
    private static final int TX_LEVEL_PERMILLE = 40;
    private static final int BEEP_RATE = 16000;
    private static final short BEEP_AMPLITUDE = 6000;

    private final Kv4pRadio radio;

    private Pump micPump;
    private Pump spkPump;
    private Pump rtxOutPump;
    private volatile Pump lastRtxOutPump;
    private Pump fmTxPump;
    private AudioTrack fmRxTrack;
    private AudioTrack beepTrack;
    private final short[] fmRxPcm = new short[Kv4pProtocol.ADPCM_FRAME_SAMPLES];

    AudioEngine(Kv4pRadio radio) {
        this.radio = radio;
    }

    private void sendBaseband(short[] frame, int count) {
        for (int i = 0; i < count; i++) {
            frame[i] = (short) ((frame[i] * TX_LEVEL_PERMILLE) / 1000);
        }
        radio.sendTxBaseband(frame, count);
    }

    /** A worker thread that runs until stopped. */
    private abstract static class Pump extends Thread {
        volatile boolean running = true;

        Pump(String name) {
            super(name);
            setPriority(Thread.MAX_PRIORITY);
        }

        void halt() {
            running = false;
        }
    }

    synchronized void startStream(int device, int sampleRate) {
        switch (device) {
            case NativeBridge.AUDIO_MIC:
                micPump = restart(micPump, new MicPump(sampleRate));
                break;
            case NativeBridge.AUDIO_SPK:
                spkPump = restart(spkPump, new SpeakerPump(sampleRate));
                break;
            case NativeBridge.AUDIO_RTX_OUT:
                rtxOutPump = restart(rtxOutPump, new BasebandTxPump());
                lastRtxOutPump = rtxOutPump;
                break;
            default:
                // RTX_IN is fed by the radio link as frames arrive.
                break;
        }
    }

    synchronized void stopStream(int device) {
        switch (device) {
            case NativeBridge.AUDIO_MIC:
                micPump = restart(micPump, null);
                break;
            case NativeBridge.AUDIO_SPK:
                spkPump = restart(spkPump, null);
                break;
            case NativeBridge.AUDIO_RTX_OUT:
                rtxOutPump = restart(rtxOutPump, null);
                break;
            default:
                break;
        }
    }

    private static Pump restart(Pump old, Pump next) {
        if (old != null) {
            old.halt();
        }
        if (next != null) {
            next.start();
        }
        return next;
    }

    /** Wait until the last baseband transmission is queued to the radio. */
    void awaitBasebandTx() {
        Pump p = lastRtxOutPump;
        if ((p == null) || p.running) {
            return;
        }
        try {
            p.join(TX_FLUSH_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    synchronized void setFmRxAudio(boolean on) {
        if (on && (fmRxTrack == null)) {
            fmRxTrack = newTrack(Kv4pProtocol.ADPCM_SAMPLE_RATE);
            fmRxTrack.play();
        } else if (!on && (fmRxTrack != null)) {
            fmRxTrack.pause();
            fmRxTrack.flush();
            fmRxTrack.release();
            fmRxTrack = null;
        }
    }

    /** Called from the USB read thread for each received ADPCM block. */
    void onFmRxAudio(byte[] adpcm, int length) {
        int n = ImaAdpcm.decodeBlock(adpcm, 0, length, fmRxPcm, 0,
                                     fmRxPcm.length);
        synchronized (this) {
            if (fmRxTrack != null) {
                fmRxTrack.write(fmRxPcm, 0, n, AudioTrack.WRITE_NON_BLOCKING);
            }
        }
    }

    synchronized void setFmTxAudio(boolean on) {
        fmTxPump = restart(fmTxPump, on ? new FmTxPump() : null);
    }

    synchronized void beepStart(int frequency) {
        beepStop();
        int period = Math.max(1, Math.round((float) BEEP_RATE / frequency));
        // Loop over a whole number of periods, about 50 ms long.
        int samples = period * Math.max(1, (BEEP_RATE / 20) / period);
        short[] tone = new short[samples];
        for (int i = 0; i < samples; i++) {
            tone[i] = (short) (BEEP_AMPLITUDE
                               * Math.sin(2.0 * Math.PI * i / period));
        }
        beepTrack = new AudioTrack.Builder()
            .setAudioAttributes(attributes())
            .setAudioFormat(format(BEEP_RATE, AudioFormat.CHANNEL_OUT_MONO))
            .setBufferSizeInBytes(samples * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build();
        beepTrack.write(tone, 0, samples);
        beepTrack.setLoopPoints(0, samples, -1);
        beepTrack.play();
    }

    synchronized void beepStop() {
        if (beepTrack != null) {
            beepTrack.stop();
            beepTrack.release();
            beepTrack = null;
        }
    }

    synchronized void stopAll() {
        micPump = restart(micPump, null);
        spkPump = restart(spkPump, null);
        rtxOutPump = restart(rtxOutPump, null);
        fmTxPump = restart(fmTxPump, null);
        setFmRxAudio(false);
        beepStop();
    }

    private static AudioAttributes attributes() {
        return new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();
    }

    private static AudioFormat format(int rate, int channel) {
        return new AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(channel)
            .build();
    }

    private static AudioTrack newTrack(int rate) {
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                                              AudioFormat.ENCODING_PCM_16BIT);
        return new AudioTrack.Builder()
            .setAudioAttributes(attributes())
            .setAudioFormat(format(rate, AudioFormat.CHANNEL_OUT_MONO))
            .setBufferSizeInBytes(Math.max(min, rate / 5 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
    }

    // RECORD_AUDIO is granted before the service starts.
    @SuppressLint("MissingPermission")
    private static AudioRecord newRecord(int rate) {
        int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                                               AudioFormat.ENCODING_PCM_16BIT);
        return new AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format(rate, AudioFormat.CHANNEL_IN_MONO))
            .setBufferSizeInBytes(Math.max(min, rate / 5 * 2))
            .build();
    }

    /** Phone microphone into the core, for M17 voice. */
    private static final class MicPump extends Pump {
        private final int rate;

        MicPump(int rate) {
            super("mic");
            this.rate = rate;
        }

        @Override
        public void run() {
            AudioRecord record = newRecord(rate);
            short[] buf = new short[rate / 50];
            try {
                record.startRecording();
                while (running) {
                    int n = record.read(buf, 0, buf.length);
                    if (n > 0) {
                        NativeBridge.nativeAudioWrite(NativeBridge.AUDIO_MIC,
                                                      buf, n);
                    }
                }
            } catch (IllegalStateException e) {
                Log.e(TAG, "Microphone unavailable", e);
            } finally {
                record.release();
            }
        }
    }

    /** Core audio to the phone speaker: M17 voice, voice prompts. */
    private static final class SpeakerPump extends Pump {
        private final int rate;

        SpeakerPump(int rate) {
            super("speaker");
            this.rate = rate;
        }

        @Override
        public void run() {
            AudioTrack track = newTrack(rate);
            short[] buf = new short[rate / 50];
            track.play();
            while (running) {
                int n = NativeBridge.nativeAudioRead(NativeBridge.AUDIO_SPK,
                                                     buf, 0, READ_TIMEOUT_MS);
                if (n > 0) {
                    track.write(buf, 0, n);
                }
            }
            track.stop();
            track.release();
        }
    }

    /** M17 baseband from the modulator to the radio, in wire-sized frames. */
    private final class BasebandTxPump extends Pump {
        private final ArrayDeque<short[]> pending = new ArrayDeque<>();
        private boolean streaming;

        BasebandTxPump() {
            super("baseband-tx");
        }

        @Override
        public void run() {
            short[] frame = new short[Kv4pProtocol.BASEBAND_FRAME_SAMPLES];
            short[] preamble = null;
            long startMs = SystemClock.elapsedRealtime();
            long nextPreambleMs = 0;
            int fill = 0;
            // A transmission that ends within the lead, such as an SMS, still
            // waits it out: the radio drops the start of what it is sent.
            while (running || !streaming) {
                if (running) {
                    int n = NativeBridge.nativeAudioRead(
                        NativeBridge.AUDIO_RTX_OUT, frame, fill,
                        streaming ? READ_TIMEOUT_MS : FRAME_MS);
                    fill += n;
                    if (fill == frame.length) {
                        pending.add(frame);
                        frame = new short[Kv4pProtocol.BASEBAND_FRAME_SAMPLES];
                        fill = 0;
                    }
                } else {
                    SystemClock.sleep(FRAME_MS);
                }
                // The radio cannot pause: once it starts, the backlog must
                // cover stalls such as the microphone starting up.
                if (SystemClock.elapsedRealtime() - startMs >= TX_LEAD_MS) {
                    streaming = true;
                }
                if (streaming) {
                    flush();
                    continue;
                }
                // Meanwhile repeat the start of the M17 preamble, a 2400 Hz
                // tone whose period divides the frame; it also keeps the
                // radio's transmit watchdog fed.
                if ((preamble == null) && !pending.isEmpty()) {
                    preamble = pending.peek();
                    nextPreambleMs = SystemClock.elapsedRealtime();
                }
                while ((preamble != null)
                       && (SystemClock.elapsedRealtime() >= nextPreambleMs)) {
                    sendBaseband(preamble.clone(), preamble.length);
                    nextPreambleMs += FRAME_MS;
                }
            }
            if (fill > 0) {
                pending.add(Arrays.copyOf(frame, fill));
            }
            flush();
            for (int i = 0; i < TX_TAIL_FRAMES; i++) {
                short[] silence = new short[Kv4pProtocol.BASEBAND_FRAME_SAMPLES];
                sendBaseband(silence, silence.length);
            }
        }

        private void flush() {
            short[] f;
            while ((f = pending.poll()) != null) {
                sendBaseband(f, f.length);
            }
        }
    }

    /** Phone microphone to the radio as ADPCM, for analog FM. */
    private final class FmTxPump extends Pump {
        FmTxPump() {
            super("fm-tx");
        }

        @Override
        public void run() {
            AudioRecord record = newRecord(Kv4pProtocol.ADPCM_SAMPLE_RATE);
            ImaAdpcm.Encoder encoder = new ImaAdpcm.Encoder();
            short[] pcm = new short[Kv4pProtocol.ADPCM_FRAME_SAMPLES];
            byte[] adpcm = new byte[Kv4pProtocol.ADPCM_FRAME_BYTES];
            try {
                record.startRecording();
                while (running) {
                    int got = 0;
                    while (running && (got < pcm.length)) {
                        int n = record.read(pcm, got, pcm.length - got);
                        if (n <= 0) {
                            break;
                        }
                        got += n;
                    }
                    if (got == pcm.length) {
                        int len = encoder.encodeBlock(pcm, 0, got, adpcm, 0);
                        radio.sendTxAudio(adpcm, len);
                    }
                }
            } catch (IllegalStateException e) {
                Log.e(TAG, "Microphone unavailable", e);
            } finally {
                record.release();
            }
        }
    }
}
