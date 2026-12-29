package com.remotedesktop.client;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;

import java.util.ArrayDeque;

/**
 * Plays the server's raw PCM stream (48 kHz stereo, 16-bit, 5 ms frames)
 * straight through an AudioTrack.
 *
 * The server used to send Opus, but this device's out-of-process Codec2 Opus
 * decoder hangs inside the media.codec service (MediaCodec.native_setup never
 * returns), which freezes every later codec allocation - including video - and
 * triggers an ANR. Audio now bypasses MediaCodec entirely and is handled on its
 * own thread so it can never block the UI or the UDP receiver.
 *
 * Packets arrive from the UDP receiver thread and are queued; a playback thread
 * primes a small jitter buffer, then writes each frame with a blocking write so
 * AudioTrack paces playback. Hardware underruns are reported by
 * AudioTrack.getUnderrunCount() and trigger a short re-prime rather than a
 * count of merely-empty queue polls.
 */
public final class AudioPlayer {
    private static final String TAG = "AudioPlayer";

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int FRAME_SAMPLES = 240;   // 5 ms per channel
    public static final int FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2;
    private static final int FRAME_US = 5000;       // 5 ms PCM frame
    private static final int PRIME_FRAMES = 8;      // ~40 ms of jitter buffer
    // High/low water marks for the player queue. A 24-frame (120 ms) backlog
    // is trimmed in one step to 8 frames (40 ms): AudioTrack startup latency
    // or a scheduling stall must not permanently add hundreds of ms of
    // latency. The gap left by the skipped chunks is faded like any loss.
    private static final int QUEUE_HIGH_WATER = 24;
    private static final int QUEUE_LOW_WATER = 8;
    // Raised-cosine fade applied after a gap/underrun or large boundary jump
    // (0.67 ms at 48 kHz). Short enough to be inaudible, long enough to kill
    // the click from an abrupt waveform splice.
    private static final int FADE_SAMPLES = 32;
    // Conceal up to this many consecutive missing frames with a short
    // fade-out frame before fading the next real frame back in.
    private static final int CONCEAL_GAP_MAX = 3;
    // Adaptive clock matching: if the capture side only delivers ~186-200
    // frames/s instead of the nominal 200, playing at a fixed 48 kHz either
    // drains the buffer (periodic underruns) or builds a backlog. Match the
    // measured arrival rate and steer the buffered data (AudioTrack plus the
    // small player queue) to TARGET_BUFFER_FRAMES (120 ms) by nudging the
    // playback rate; it returns to 48 kHz when input recovers.
    private static final int MIN_PLAYBACK_RATE = 40000;
    // Start at nominal rate; the first control update (after 500 ms) matches
    // the measured arrival rate exactly instead of slowly slewing from a
    // guessed compromise rate (which built a large queue on fast sources).
    private static final int INITIAL_PLAYBACK_RATE = SAMPLE_RATE;
    // A little headroom above 48 kHz lets the controller follow a capture
    // clock that runs slightly faster than nominal without building latency.
    private static final int MAX_PLAYBACK_RATE = SAMPLE_RATE + 480;
    private static final long FIRST_CONTROL_MS = 1000;
    private static final long CONTROL_INTERVAL_MS = 1000;
    // 120 ms sits comfortably inside the device's ~210 ms hardware buffer
    // and leaves enough cushion against network/UI scheduling jitter to
    // avoid periodic underruns without adding much latency.
    private static final int TARGET_BUFFER_FRAMES = 5760;   // 120 ms at 48 kHz

    private static final class Chunk {
        final byte[] pcm;
        int gapBefore;
        Chunk(byte[] pcm, int gapBefore) {
            this.pcm = pcm;
            this.gapBefore = gapBefore;
        }
    }

    private final ArrayDeque<Chunk> queue = new ArrayDeque<>();
    private long lastAudioId = -1;
    private long lastSeq = -1;
    private boolean primed = false;

    private volatile long rxFrames = 0;
    // Raw audio frames accepted from the network (before FEC/ARQ holdback),
    // used for the input-rate estimate so gap waits do not skew it.
    private volatile long arrivedFrames = 0;
    private long playedFrames = 0;
    private long underruns = 0;
    private long droppedFrames = 0;
    private long filteredFrames = 0;
    private long gapEvents = 0;
    private long concealedFrames = 0;
    private long lastStatsMs = 0;
    private int lastHwUnderruns = 0;

    // Playback-thread state for click-free transitions.
    private byte[] lastPcm = null;
    private double lastRms = 0;
    private boolean fadeNextIn = false;

    private long writtenFrames = 0;
    private long headBase = 0;
    private long lastHeadRaw = 0;
    private long lastControlMs = 0;
    private final long[] rateHistMs = new long[4];
    private final long[] rateHistRx = new long[4];
    private int rateHistIdx = 0;
    private int rateHistCount = 0;
    private double smoothedFps = 0;
    private long lastRateApplyMs = 0;
    private int playbackRate = INITIAL_PLAYBACK_RATE;

    private volatile AudioTrack track;
    private Thread thread;
    private volatile boolean running = false;

    public boolean isRunning() {
        return running;
    }

    /** Called by AudioReceiver for each newly received audio frame. */
    public void noteArrival() {
        arrivedFrames++;
    }

    public synchronized void start() {
        if (running) return;
        try {
            UiLog.i(TAG, "start: getMinBufferSize");
            int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, FRAME_BYTES * PRIME_FRAMES);
            UiLog.i(TAG, "start: build AudioTrack");
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            t.setPlaybackRate(INITIAL_PLAYBACK_RATE);
            playbackRate = t.getPlaybackRate();
            if (playbackRate <= 0) playbackRate = INITIAL_PLAYBACK_RATE;
            UiLog.i(TAG, "start: track.play");
            t.play();
            track = t;
            lastHwUnderruns = t.getUnderrunCount();
            UiLog.i(TAG, "start: track playing rate=" + playbackRate
                    + " minBuf=" + minBuf);

            synchronized (queue) {
                queue.clear();
            }
            lastAudioId = -1;
            lastSeq = -1;
            primed = false;
            writtenFrames = 0;
            headBase = 0;
            lastHeadRaw = 0;
            lastControlMs = 0;
            rateHistIdx = 0;
            rateHistCount = 0;
            smoothedFps = 0;
            arrivedFrames = 0;
            lastRateApplyMs = 0;
            lastStatsMs = 0;
            filteredFrames = 0;
            gapEvents = 0;
            concealedFrames = 0;
            lastPcm = null;
            lastRms = 0;
            fadeNextIn = false;
            running = true;
            thread = new Thread(this::loop, "Audio-Playback");
            thread.setDaemon(true);
            thread.start();
            UiLog.i(TAG, "audio started (pcm " + SAMPLE_RATE + "Hz x" + CHANNELS
                    + ", buf=" + bufBytes + "B)");
        } catch (Exception e) {
            UiLog.e(TAG, "audio start failed", e);
            releaseTrack();
        }
    }

    /** Called from the UDP receiver thread; validates, filters and queues a
     *  PCM frame. Transport corruption is already rejected by the packet
     *  checksum / AES-GCM tag in UdpClient; here we also enforce the fixed
     *  frame size, reject obvious garbage PCM and detect sequence gaps using
     *  the server's per-audio frame id (frameId, falling back to seq for old
     *  servers that leave frame_id at 0). */
    public void feed(int frameId, int seq, byte[] data, int offset, int length) {
        if (!running) return;
        if (length != FRAME_BYTES || offset < 0 || offset + length > data.length) {
            filteredFrames++;
            return;
        }
        if (isCorruptPcm(data, offset)) {
            filteredFrames++;
            return;
        }

        int gap = 0;
        if (frameId != 0) {
            long id = frameId & 0xFFFFFFFFL;
            if (lastAudioId >= 0) {
                long diff = id - lastAudioId;
                if (diff <= 0) {
                    // Duplicate or late/reordered frame; the missing slot was
                    // already concealed when the newer frame arrived.
                    droppedFrames++;
                    return;
                }
                if (diff > 1) {
                    gap = (int) Math.min(diff - 1, 1000);
                    gapEvents++;
                }
            }
            lastAudioId = id;
        } else {
            // Legacy server: shared packet sequence, gaps are not
            // identifiable, but stale/out-of-order duplicates are dropped.
            if (lastSeq != -1 && seq <= lastSeq) {
                droppedFrames++;
                return;
            }
            lastSeq = seq;
        }

        byte[] pkt = new byte[length];
        System.arraycopy(data, offset, pkt, 0, length);
        synchronized (queue) {
            int lostAtHead = 0;
            if (queue.size() >= QUEUE_HIGH_WATER) {
                while (queue.size() > QUEUE_LOW_WATER) {
                    Chunk dropped = queue.pollFirst();
                    if (dropped == null) break;
                    droppedFrames++;
                    lostAtHead += 1 + Math.max(0, dropped.gapBefore);
                }
            }
            Chunk head = queue.peekFirst();
            if (head != null && lostAtHead > 0) {
                head.gapBefore += lostAtHead;
                lostAtHead = 0;
            }
            queue.addLast(new Chunk(pkt, gap + lostAtHead));
            queue.notifyAll();
        }
        rxFrames++;
        if (rxFrames == 1) {
            UiLog.i(TAG, "feed: first audio frame id=" + frameId
                    + " seq=" + seq + " len=" + length);
        }
    }

    /** Cheap sanity filter for PCM frames. Rejects a stuck full-scale wall,
     *  a constant non-zero DC frame and broadband random-byte noise (high
     *  RMS + ~50% zero crossings on both channels), so corrupted audio is
     *  never written to AudioTrack as a harsh burst of static. Real music
     *  stays far below these simultaneous thresholds. */
    private static boolean isCorruptPcm(byte[] d, int off) {
        int n = FRAME_SAMPLES;
        long sumSqL = 0, sumSqR = 0;
        int zcL = 0, zcR = 0;
        int prevL = 0, prevR = 0;
        int minL = 32767, maxL = -32768, minR = 32767, maxR = -32768;
        int railL = 0, railR = 0;
        for (int i = 0; i < n; i++) {
            int p = off + i * 4;
            int l = (short) ((d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8));
            int r = (short) ((d[p + 2] & 0xFF) | ((d[p + 3] & 0xFF) << 8));
            if (i > 0) {
                if ((l >= 0) != (prevL >= 0)) zcL++;
                if ((r >= 0) != (prevR >= 0)) zcR++;
            }
            prevL = l;
            prevR = r;
            sumSqL += (long) l * l;
            sumSqR += (long) r * r;
            if (l < minL) minL = l;
            if (l > maxL) maxL = l;
            if (r < minR) minR = r;
            if (r > maxR) maxR = r;
            if (l >= 32760 || l <= -32760) railL++;
            if (r >= 32760 || r <= -32760) railR++;
        }
        if (railL > n * 9 / 10 && railR > n * 9 / 10) return true;
        if (maxL - minL <= 1 && maxR - minR <= 1
                && Math.max(Math.abs(minL), Math.abs(maxL)) > 256
                && Math.max(Math.abs(minR), Math.abs(maxR)) > 256) {
            return true;
        }
        double rmsL = Math.sqrt(sumSqL / (double) n);
        double rmsR = Math.sqrt(sumSqR / (double) n);
        double zcrL = zcL / (double) (n - 1);
        double zcrR = zcR / (double) (n - 1);
        return rmsL > 11000.0 && rmsR > 11000.0
                && zcrL > 0.42 && zcrR > 0.42;
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        synchronized (queue) {
            queue.notifyAll();
        }
        if (thread != null) {
            try {
                thread.join(500);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
        releaseTrack();
        UiLog.i(TAG, "audio stopped");
    }

    private void loop() {
        while (running) {
            Chunk chunk;
            AudioTrack t = track;
            if (t == null) break;
            synchronized (queue) {
                if (!primed) {
                    // (Re)prime a small jitter cushion before writing again.
                    while (running && queue.size() < PRIME_FRAMES) {
                        try {
                            queue.wait(20);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (!running) break;
                    primed = true;
                    // Don't count the silence while we were intentionally
                    // prebuffering as a new hardware underrun.
                    lastHwUnderruns = t.getUnderrunCount();
                }
                // AudioTrack already buffers ~200 ms itself: an empty frame
                // queue does not mean the speaker is starving. Wait for the
                // next packet instead of declaring an underrun and pausing
                // playback for a full re-prime.
                while (running && queue.isEmpty()) {
                    try {
                        queue.wait(10);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!running) break;
                chunk = queue.pollFirst();
            }

            try {
                if (chunk.gapBefore > 0) {
                    // A short drop-out: synthesize one decaying frame starting
                    // from the previous frame's last sample, then fade the next
                    // real frame in. Longer gaps are skipped (inserting seconds
                    // of silence would desync live audio) but still fade in.
                    if (chunk.gapBefore <= CONCEAL_GAP_MAX && lastPcm != null) {
                        byte[] conceal = buildConcealment(lastPcm);
                        t.write(conceal, 0, conceal.length,
                                AudioTrack.WRITE_BLOCKING);
                        writtenFrames += FRAME_SAMPLES;
                        concealedFrames++;
                    }
                    fadeNextIn = true;
                }
                byte[] pkt = chunk.pcm;
                double pktRms = frameRms(pkt);
                if (lastPcm == null || fadeNextIn
                        || boundaryJump(pkt, lastPcm, lastRms)) {
                    fadeIn(pkt);
                }
                fadeNextIn = false;
                t.write(pkt, 0, pkt.length, AudioTrack.WRITE_BLOCKING);
                writtenFrames += pkt.length / (CHANNELS * 2);
                playedFrames++;
                lastPcm = pkt;
                lastRms = pktRms;
                int uc = t.getUnderrunCount();
                if (uc > lastHwUnderruns) {
                    underruns += (uc - lastHwUnderruns);
                    lastHwUnderruns = uc;
                    fadeNextIn = true;
                    // Keep writing as packets arrive; the buffer controller
                    // rebuilds the cushion instead of pausing for a re-prime.
                }
            } catch (IllegalStateException e) {
                UiLog.e(TAG, "AudioTrack write failed", e);
                break;
            }

            long now = SystemClock.elapsedRealtime();
            updatePlaybackControl(t, now);
            if (lastStatsMs == 0) lastStatsMs = now;
            if (now - lastStatsMs >= 2000) {
                lastStatsMs = now;
                int qsize;
                synchronized (queue) {
                    qsize = queue.size();
                }
                long buffered = currentBufferedFrames(t);
                UiLog.i(TAG, "audio stats rx=" + rxFrames + " played=" + playedFrames
                        + " underruns=" + underruns + " dropped=" + droppedFrames
                        + " filtered=" + filteredFrames + " gaps=" + gapEvents
                        + " concealed=" + concealedFrames
                        + " queue=" + qsize + " bufMs="
                        + (playbackRate > 0 ? buffered * 1000 / playbackRate : 0)
                        + " rate=" + playbackRate);
            }
        }
    }

    /** Fade the first FADE_SAMPLES stereo frames from 0 to 1 with a raised
     *  cosine ramp, modifying pcm in place. */
    private static void fadeIn(byte[] pcm) {
        for (int i = 0; i < FADE_SAMPLES && i < FRAME_SAMPLES; i++) {
            double gain = 0.5 - 0.5 * Math.cos(Math.PI * i / FADE_SAMPLES);
            int p = i * 4;
            scaleSample(pcm, p, gain);
            scaleSample(pcm, p + 2, gain);
        }
    }

    private static void scaleSample(byte[] pcm, int p, double gain) {
        int v = (short) ((pcm[p] & 0xFF) | ((pcm[p + 1] & 0xFF) << 8));
        int scaled = (int) Math.round(v * gain);
        if (scaled > 32767) scaled = 32767;
        if (scaled < -32768) scaled = -32768;
        pcm[p] = (byte) scaled;
        pcm[p + 1] = (byte) (scaled >> 8);
    }

    /** Build one 5 ms frame that starts at the previous frame's final sample
     *  and decays to silence over ~1 ms, avoiding a click when a packet is
     *  missing. */
    private static byte[] buildConcealment(byte[] prev) {
        byte[] out = new byte[FRAME_BYTES];
        int p = FRAME_BYTES - 4;
        int l = (short) ((prev[p] & 0xFF) | ((prev[p + 1] & 0xFF) << 8));
        int r = (short) ((prev[p + 2] & 0xFF) | ((prev[p + 3] & 0xFF) << 8));
        int decay = 48; // 1 ms at 48 kHz
        for (int i = 0; i < decay && i < FRAME_SAMPLES; i++) {
            double gain = 0.5 + 0.5 * Math.cos(Math.PI * i / decay);
            int q = i * 4;
            int sl = (int) Math.round(l * gain);
            int sr = (int) Math.round(r * gain);
            out[q] = (byte) sl;
            out[q + 1] = (byte) (sl >> 8);
            out[q + 2] = (byte) sr;
            out[q + 3] = (byte) (sr >> 8);
        }
        return out;
    }

    private static double frameRms(byte[] pcm) {
        long sum = 0;
        int count = pcm.length / 2;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8));
            sum += (long) v * v;
        }
        return Math.sqrt(sum / (double) count);
    }

    /** True when the first samples of cur jump far from the linear
     *  continuation of prev relative to prev's signal level. */
    private static boolean boundaryJump(byte[] cur, byte[] prev, double prevRms) {
        int lastL = (short) ((prev[FRAME_BYTES - 4] & 0xFF)
                | ((prev[FRAME_BYTES - 3] & 0xFF) << 8));
        int lastR = (short) ((prev[FRAME_BYTES - 2] & 0xFF)
                | ((prev[FRAME_BYTES - 1] & 0xFF) << 8));
        int prevL = (short) ((prev[FRAME_BYTES - 8] & 0xFF)
                | ((prev[FRAME_BYTES - 7] & 0xFF) << 8));
        int prevR = (short) ((prev[FRAME_BYTES - 6] & 0xFF)
                | ((prev[FRAME_BYTES - 5] & 0xFF) << 8));
        int curL = (short) ((cur[0] & 0xFF) | ((cur[1] & 0xFF) << 8));
        int curR = (short) ((cur[2] & 0xFF) | ((cur[3] & 0xFF) << 8));
        int predL = 2 * lastL - prevL;
        int predR = 2 * lastR - prevR;
        if (predL > 32767) predL = 32767;
        if (predL < -32768) predL = -32768;
        if (predR > 32767) predR = 32767;
        if (predR < -32768) predR = -32768;
        int err = Math.max(Math.abs(curL - predL), Math.abs(curR - predR));
        int threshold = (int) Math.max(6000.0,
                Math.min(32768.0, prevRms * 4.0));
        return err > threshold;
    }

    /** Frames written minus frames rendered by AudioTrack; this is the live
     *  hardware buffer occupancy (0 when starved). */
    private long currentBufferedFrames(AudioTrack t) {
        long raw = ((long) t.getPlaybackHeadPosition()) & 0xFFFFFFFFL;
        if (raw < lastHeadRaw && lastHeadRaw - raw > 0x80000000L) {
            headBase += 0x100000000L; // 32-bit wrap after ~24 h
        }
        lastHeadRaw = raw;
        long buffered = writtenFrames - (headBase + raw);
        return Math.max(0, buffered);
    }

    /** Feed-forward input-rate estimate plus buffer-occupancy feedback,
     *  applied to AudioTrack's playback clock at most once per second. */
    private void updatePlaybackControl(AudioTrack t, long nowMs) {
        if (lastControlMs == 0) {
            // Seed the measurement window so the first update (after
            // FIRST_CONTROL_MS) already spans a real arrival interval.
            rateHistMs[0] = nowMs;
            rateHistRx[0] = arrivedFrames;
            rateHistIdx = 1;
            rateHistCount = 1;
            lastControlMs = nowMs;
            return;
        }
        long interval = lastRateApplyMs == 0 ? FIRST_CONTROL_MS
                : CONTROL_INTERVAL_MS;
        if (nowMs - lastControlMs < interval) return;

        long rx = arrivedFrames;
        rateHistMs[rateHistIdx] = nowMs;
        rateHistRx[rateHistIdx] = rx;
        rateHistIdx = (rateHistIdx + 1) % rateHistMs.length;
        if (rateHistCount < rateHistMs.length) rateHistCount++;
        lastControlMs = nowMs;

        boolean valid = false;
        if (rateHistCount >= 2) {
            // Use at most the newest ~2 s for the arrival-rate measurement:
            // long enough to keep quantisation noise small, short enough to
            // follow real capture-clock drift before the buffer drains.
            int newest = (rateHistIdx - 1 + rateHistMs.length)
                    % rateHistMs.length;
            int back = Math.min(2, rateHistCount - 1);
            int src = (newest - back + rateHistMs.length) % rateHistMs.length;
            long dt = nowMs - rateHistMs[src];
            long df = rx - rateHistRx[src];
            if (dt >= 300 && df > 0) {
                double fps = df * 1000.0 / dt;
                if (fps >= 120 && fps <= 230) {
                    smoothedFps = smoothedFps == 0
                            ? fps : smoothedFps * 0.5 + fps * 0.5;
                    valid = true;
                } else if (fps < 60) {
                    smoothedFps = 0; // paused / idle: re-seed
                    rateHistMs[0] = nowMs;
                    rateHistRx[0] = rx;
                    rateHistIdx = 1;
                    rateHistCount = 1;
                }
            }
        }
        if (!valid || smoothedFps == 0) return;

        int qframes;
        synchronized (queue) {
            qframes = queue.size();
        }
        long buffered = currentBufferedFrames(t);
        // Queue frames are audio already received but not yet in AudioTrack;
        // count them so a backlog raises the clock instead of silently adding
        // hundreds of ms of latency.
        long totalBuffered = buffered + (long) qframes * FRAME_SAMPLES;
        // Gentle proportional gain: the rate is updated only once per
        // second, so an aggressive gain overshoots and makes the buffer
        // oscillate around the target (which showed up as periodic
        // underruns). Allow the fast slew path below to catch real dips.
        double adj = (totalBuffered - TARGET_BUFFER_FRAMES) * 0.15;
        if (adj > 480) adj = 480;
        if (adj < -480) adj = -480;
        int target = (int) Math.round(smoothedFps * FRAME_SAMPLES + adj);
        if (target > MAX_PLAYBACK_RATE) target = MAX_PLAYBACK_RATE;
        if (target < MIN_PLAYBACK_RATE) target = MIN_PLAYBACK_RATE;

        // Slew-limit rate changes to avoid audible pitch wobble from noisy
        // arrival measurements. Lowering the rate when the buffer is below
        // target is protective and is allowed to move faster; raising it is
        // capped at 150 Hz/s so a noisy arrival estimate cannot empty the
        // buffer. Near an underrun (below target - 20 ms) both directions
        // may move faster to follow a real capture-clock change.
        int upLimit = buffered < TARGET_BUFFER_FRAMES - 960 ? 400 : 150;
        int downLimit = totalBuffered < TARGET_BUFFER_FRAMES ? 400 : 150;
        int delta = target - playbackRate;
        if (delta > upLimit) delta = upLimit;
        if (delta < -downLimit) delta = -downLimit;
        if (delta != 0 && Math.abs(delta) < 24) {
            delta = delta > 0 ? 24 : -24;
        }
        int next = playbackRate + delta;
        if (next > MAX_PLAYBACK_RATE) next = MAX_PLAYBACK_RATE;
        if (next < MIN_PLAYBACK_RATE) next = MIN_PLAYBACK_RATE;

        if (delta != 0 && next != playbackRate
                && nowMs - lastRateApplyMs >= 450) {
            try {
                t.setPlaybackRate(next);
                int actual = t.getPlaybackRate();
                if (actual <= 0) actual = next;
                if (Math.abs(actual - playbackRate) >= 64) {
                    UiLog.i(TAG, "clock match: input="
                            + String.format("%.1f", smoothedFps)
                            + " fps buf=" + Math.round(totalBuffered * 1000.0
                                    / Math.max(1, playbackRate)) + "ms"
                            + " q=" + qframes
                            + " -> rate " + next + " Hz (actual " + actual + ")");
                }
                playbackRate = actual;
                lastRateApplyMs = nowMs;
            } catch (Exception e) {
                UiLog.e(TAG, "setPlaybackRate(" + next + ") failed", e);
            }
        }
    }

    private void releaseTrack() {
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.pause();
                t.flush();
                t.stop();
            } catch (IllegalStateException ignored) {
            }
            t.release();
        }
        synchronized (queue) {
            queue.clear();
        }
    }
}
