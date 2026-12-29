package com.remotedesktop.server;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Captures the screen through a MediaProjection input Surface and encodes
 * low-latency H.264 with MediaCodec. SPS/PPS are prepended to every IDR so
 * both linux-viewer and android-viewer can sync in-band.
 */
public class ScreenEncoder {
    public interface FrameCallback {
        void onEncodedFrame(byte[] data, boolean keyframe, int frameId);
    }

    private static final String TAG = "Encoder";
    private static final long REPEAT_FRAME_US = 500_000L;

    private int width;
    private int height;
    private int densityDpi;
    private final int fps;
    private final int bitrate;
    private final FrameCallback callback;

    private final Object codecLock = new Object();
    private MediaCodec codec;
    private Surface surface;
    private Thread drainThread;
    private volatile boolean running = false;
    private volatile boolean keyframeWanted = false;

    private volatile byte[] spsPps;
    private int frameId = 0;
    private long framesEncoded = 0;
    private long keyframesEncoded = 0;
    private long bytesEncoded = 0;

    public ScreenEncoder(int width, int height, int densityDpi, int fps,
                         int bitrateKbps, FrameCallback callback) {
        this.width = makeEven(width);
        this.height = makeEven(height);
        this.densityDpi = densityDpi;
        this.fps = Math.max(5, Math.min(60, fps));
        this.bitrate = Math.max(300, bitrateKbps) * 1000;
        this.callback = callback;
    }

    public synchronized void start() {
        if (running) return;
        createCodecAndThread();
    }

    /** Recreate the codec for a new display orientation/size. */
    public synchronized Surface restart(int newWidth, int newHeight, int newDpi) {
        stopInternal();
        width = makeEven(newWidth);
        height = makeEven(newHeight);
        densityDpi = newDpi;
        createCodecAndThread();
        return surface;
    }

    public synchronized void stop() {
        stopInternal();
    }

    public Surface getInputSurface() {
        return surface;
    }

    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public long getFramesEncoded() { return framesEncoded; }
    public long getKeyframesEncoded() { return keyframesEncoded; }
    public long getBytesEncoded() { return bytesEncoded; }

    public void requestKeyframe() {
        keyframeWanted = true;
        synchronized (codecLock) {
            applyKeyframeRequestLocked();
        }
    }

    private void applyKeyframeRequestLocked() {
        MediaCodec c = codec;
        if (c == null || !running || !keyframeWanted) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(params);
            keyframeWanted = false;
        } catch (Exception e) {
            // Retry from the drain loop; codec may still be starting up.
        }
    }

    private void createCodecAndThread() {
        MediaCodec c = null;
        Surface s = null;
        try {
            c = MediaCodec.createEncoderByType("video/avc");
            MediaFormat format = buildFormat(true);
            try {
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception first) {
                ServerState.log(TAG, "full format failed (" + first.getMessage()
                        + "), retrying minimal");
                try { c.release(); } catch (Exception ignored) {}
                c = MediaCodec.createEncoderByType("video/avc");
                c.configure(buildFormat(false), null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            s = c.createInputSurface();
            c.start();
            synchronized (codecLock) {
                codec = c;
                surface = s;
            }
            spsPps = null;
            keyframeWanted = true;
            running = true;
            final MediaCodec drainCodec = c;
            drainThread = new Thread(() -> drainLoop(drainCodec),
                    "ScreenEncoderDrain");
            drainThread.start();
            ServerState.log(TAG, "H.264 encoder " + width + "x" + height
                    + " @" + fps + "fps " + (bitrate / 1000) + "kbps");
        } catch (Exception e) {
            ServerState.log(TAG, "encoder init failed: " + e);
            if (s != null) try { s.release(); } catch (Exception ignored) {}
            if (c != null) try { c.release(); } catch (Exception ignored) {}
            running = false;
            codec = null;
            surface = null;
            throw new RuntimeException("MediaCodec encoder init failed", e);
        }
    }

    private MediaFormat buildFormat(boolean full) {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
        if (full) {
            try { format.setInteger(MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline); } catch (Exception ignored) {}
            try { format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR); } catch (Exception ignored) {}
            try { format.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
            try { format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                    REPEAT_FRAME_US); } catch (Exception ignored) {}
        }
        return format;
    }

    private void drainLoop(MediaCodec c) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            if (keyframeWanted) {
                synchronized (codecLock) {
                    applyKeyframeRequestLocked();
                }
            }
            int index;
            try {
                index = c.dequeueOutputBuffer(info, 10_000);
            } catch (IllegalStateException e) {
                break;
            } catch (Exception e) {
                if (running) ServerState.log(TAG, "dequeue error: " + e);
                break;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readOutputFormat(c);
                continue;
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER || index < 0) continue;

            try {
                if (info.size > 0) {
                    ByteBuffer buf = c.getOutputBuffer(index);
                    if (buf != null) {
                        ByteBuffer dup = buf.duplicate();
                        dup.position(info.offset);
                        dup.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        dup.get(data);
                        boolean config =
                                (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (config) {
                            if (spsPps == null && data.length > 0) {
                                spsPps = data;
                            }
                        } else {
                            handleAccessUnit(c, data, info.flags);
                        }
                    }
                }
            } catch (Exception e) {
                if (running) ServerState.log(TAG, "output error: " + e);
            } finally {
                try { c.releaseOutputBuffer(index, false); } catch (Exception ignored) {}
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
    }

    private void handleAccessUnit(MediaCodec c, byte[] data, int flags) {
        boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                || containsNalType(data, 5);
        byte[] out = data;
        byte[] csd = spsPps;
        if (key && csd != null && csd.length > 0 && !containsNalType(data, 7)) {
            out = new byte[csd.length + data.length];
            System.arraycopy(csd, 0, out, 0, csd.length);
            System.arraycopy(data, 0, out, csd.length, data.length);
        }
        int id = ++frameId;
        framesEncoded++;
        if (key) keyframesEncoded++;
        bytesEncoded += out.length;
        try {
            callback.onEncodedFrame(out, key, id);
        } catch (Exception e) {
            ServerState.log(TAG, "frame callback error: " + e);
        }
    }

    private void readOutputFormat(MediaCodec c) {
        try {
            MediaFormat format = c.getOutputFormat();
            ByteArrayOutputStream combined = new ByteArrayOutputStream();
            appendCsd(combined, format.getByteBuffer("csd-0"));
            appendCsd(combined, format.getByteBuffer("csd-1"));
            if (combined.size() > 0) {
                spsPps = combined.toByteArray();
                ServerState.log(TAG, "output format " + format.getString(MediaFormat.KEY_MIME)
                        + " " + format.getInteger(MediaFormat.KEY_WIDTH) + "x"
                        + format.getInteger(MediaFormat.KEY_HEIGHT)
                        + " csd=" + spsPps.length + "B");
            }
        } catch (Exception e) {
            ServerState.log(TAG, "read output format failed: " + e);
        }
    }

    private static void appendCsd(ByteArrayOutputStream out, ByteBuffer buf) {
        if (buf == null) return;
        ByteBuffer d = buf.duplicate();
        byte[] arr = new byte[d.remaining()];
        d.get(arr);
        if (arr.length == 0) return;
        boolean hasStart = (arr.length >= 4 && arr[0] == 0 && arr[1] == 0
                && arr[2] == 0 && arr[3] == 1)
                || (arr.length >= 3 && arr[0] == 0 && arr[1] == 0 && arr[2] == 1);
        if (!hasStart) {
            out.write(0); out.write(0); out.write(0); out.write(1);
        }
        out.write(arr, 0, arr.length);
    }

    private static boolean containsNalType(byte[] data, int wantedType) {
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                int nal = data[i + 3] & 0x1F;
                if (nal == wantedType) return true;
                i += 2;
            }
        }
        return false;
    }

    private synchronized void stopInternal() {
        running = false;
        Thread t = drainThread;
        drainThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1000); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        MediaCodec c;
        Surface s;
        synchronized (codecLock) {
            c = codec;
            s = surface;
            codec = null;
            surface = null;
        }
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) {}
            try { c.release(); } catch (Exception ignored) {}
        }
        if (s != null) {
            try { s.release(); } catch (Exception ignored) {}
        }
    }

    private static int makeEven(int v) {
        return (v & ~1) > 0 ? (v & ~1) : 2;
    }
}
