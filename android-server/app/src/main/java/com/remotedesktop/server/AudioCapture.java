package com.remotedesktop.server;

import android.annotation.TargetApi;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Build;

/**
 * Captures the phone's internal media audio through AudioPlaybackCapture and
 * emits raw 48 kHz stereo S16LE frames (960 bytes = 5 ms) to the UDP server.
 * Mirrors the PCM stream format produced by linux-server/src/audio_capture.cpp.
 */
public final class AudioCapture {
    private static final String TAG = "Audio";
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int FRAME_BYTES = Proto.AUDIO_FRAME_BYTES; // 960
    private static final int MONO_FRAME_BYTES = FRAME_BYTES / 2;   // 480

    public interface Sink {
        void onPcmFrame(byte[] pcm, int length);
    }

    private final MediaProjection projection;
    private final Sink sink;
    private final Object lock = new Object();
    private AudioRecord record;
    private Thread thread;
    private volatile boolean running = false;
    private volatile boolean mono = false;

    public AudioCapture(MediaProjection projection, Sink sink) {
        this.projection = projection;
        this.sink = sink;
    }

    public boolean isActive() {
        return running;
    }

    /** Opens the AudioRecord and starts the capture thread. */
    public boolean start() {
        if (Build.VERSION.SDK_INT < 29) {
            ServerState.log(TAG, "audio relay requires Android 10+ (API 29)");
            return false;
        }
        synchronized (lock) {
            if (running) return true;
            try {
                if (!openRecord()) return false;
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    ServerState.log(TAG, "AudioRecord failed to start recording");
                    closeRecordLocked();
                    return false;
                }
            } catch (SecurityException e) {
                ServerState.log(TAG, "audio capture permission denied: " + e.getMessage());
                closeRecordLocked();
                return false;
            } catch (Exception e) {
                ServerState.log(TAG, "audio capture init failed: " + e);
                closeRecordLocked();
                return false;
            }
            running = true;
            thread = new Thread(this::captureLoop, "AudioCapture");
            thread.setDaemon(true);
            thread.start();
            ServerState.log(TAG, "capture started (48kHz stereo S16LE, "
                    + (mono ? "mono->stereo" : "stereo") + ", playback capture)");
            return true;
        }
    }

    @TargetApi(29)
    private boolean openRecord() {
        AudioPlaybackCaptureConfiguration config =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();

        // Prefer stereo; some devices only expose a mono playback-capture
        // input, in which case we duplicate the samples to stereo below.
        if (buildRecord(config, AudioFormat.CHANNEL_IN_STEREO)) {
            mono = false;
            return true;
        }
        if (buildRecord(config, AudioFormat.CHANNEL_IN_MONO)) {
            mono = true;
            return true;
        }
        ServerState.log(TAG, "could not create AudioRecord (stereo or mono)");
        return false;
    }

    @TargetApi(29)
    private boolean buildRecord(AudioPlaybackCaptureConfiguration config,
                                int channelMask) {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = FRAME_BYTES * 16;
        int bufferBytes = Math.max(minBuf, FRAME_BYTES * 10); // ~50 ms
        try {
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(channelMask)
                    .build();
            AudioRecord r = new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setAudioPlaybackCaptureConfig(config)
                    .build();
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                ServerState.log(TAG, "AudioRecord not initialized for "
                        + (channelMask == AudioFormat.CHANNEL_IN_MONO ? "mono" : "stereo"));
                r.release();
                return false;
            }
            record = r;
            return true;
        } catch (Exception e) {
            ServerState.log(TAG, "AudioRecord build failed: " + e);
            return false;
        }
    }

    private void captureLoop() {
        AudioRecord r;
        synchronized (lock) { r = record; }
        if (r == null) return;

        final int rawFrameBytes = mono ? MONO_FRAME_BYTES : FRAME_BYTES;
        byte[] readBuf = new byte[rawFrameBytes];
        byte[] rawFrame = new byte[rawFrameBytes];
        byte[] stereoFrame = mono ? new byte[FRAME_BYTES] : rawFrame;
        int filled = 0;
        long frames = 0;

        while (running) {
            int read;
            try {
                read = r.read(readBuf, 0, rawFrameBytes, AudioRecord.READ_BLOCKING);
            } catch (Exception e) {
                if (running) ServerState.log(TAG, "read error: " + e);
                break;
            }
            if (read < 0) {
                if (running) ServerState.log(TAG, "AudioRecord read failed: " + read);
                break;
            }
            if (read == 0) continue;

            int off = 0;
            while (off < read && running) {
                int copy = Math.min(rawFrameBytes - filled, read - off);
                System.arraycopy(readBuf, off, rawFrame, filled, copy);
                filled += copy;
                off += copy;
                if (filled < rawFrameBytes) continue;
                filled = 0;

                byte[] out = rawFrame;
                if (mono) {
                    // Duplicate each S16LE mono sample into left and right.
                    for (int i = 0, o = 0; i < MONO_FRAME_BYTES; i += 2, o += 4) {
                        byte lo = rawFrame[i];
                        byte hi = rawFrame[i + 1];
                        stereoFrame[o] = lo;
                        stereoFrame[o + 1] = hi;
                        stereoFrame[o + 2] = lo;
                        stereoFrame[o + 3] = hi;
                    }
                    out = stereoFrame;
                }
                sink.onPcmFrame(out, FRAME_BYTES);
                frames++;
            }
        }
        running = false;
        try { r.stop(); } catch (Exception ignored) {}
        ServerState.log(TAG, "capture stopped (" + frames + " frames)");
    }

    public void stop() {
        Thread t;
        synchronized (lock) {
            if (!running && record == null) return;
            running = false;
            if (record != null) {
                try { record.stop(); } catch (Exception ignored) {}
            }
            t = thread;
            thread = null;
        }
        if (t != null) {
            try { t.join(1500); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            closeRecordLocked();
        }
    }

    private void closeRecordLocked() {
        if (record != null) {
            try { record.release(); } catch (Exception ignored) {}
            record = null;
        }
    }
}
