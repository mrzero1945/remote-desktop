package com.remotedesktop.client;

import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Audio playout buffer with FEC and ARQ recovery.
 *
 * The server assigns each 5 ms PCM frame a monotonically increasing id and
 * groups four frames (20 ms) into one Reed-Solomon block with one parity
 * frame. Frames are normally delivered to {@link AudioPlayer} as soon as they
 * are contiguous, so the happy path adds no latency. When a frame is missing,
 * later frames are held briefly while:
 *   1. the block's parity frame is allowed to arrive and recover it, and
 *   2. if needed, an AUDIO_RETRANSMIT_REQ asks the server for it.
 * If neither succeeds within {@link #GAP_WAIT_MS}, the missing id is skipped
 * and AudioPlayer conceals/fades the gap.
 *
 * Servers without audio ids (legacy) send frame_id 0; those frames bypass
 * this buffer and go straight to AudioPlayer.
 */
public final class AudioReceiver {
    private static final String TAG = "AudioRecovery";

    public interface ArqSender {
        void sendAudioRetransmitRequest(long[] ids);
    }

    private static final int K = Proto.AUDIO_FEC_BLOCK_DATA;
    private static final int FRAME_BYTES = AudioPlayer.FRAME_BYTES;
    private static final long GAP_WAIT_MS = 70;
    private static final long ARQ_DELAY_MS = 20;
    private static final long ARQ_RETRY_MS = 40;
    private static final int ARQ_MAX_ROUNDS = 3;
    private static final int ARQ_BATCH = 8;
    private static final int MAX_GROUPS = 32;
    private static final long GROUP_KEEP_MS = 3000;

    private static final class Group {
        final long base;
        final int k;
        final int p;
        final byte[][] parity;
        final long createdMs;
        boolean recovered;

        Group(long base, int k, int p, long createdMs) {
            this.base = base;
            this.k = k;
            this.p = p;
            this.parity = new byte[p][];
            this.createdMs = createdMs;
        }
    }

    private final AudioPlayer player;
    private final ArqSender arqSender;
    private final boolean fecEnabled;
    private final boolean arqEnabled;

    // Every recently received data frame, kept for parity reconstruction even
    // after it was handed to the player.
    private final TreeMap<Long, byte[]> recent = new TreeMap<>();
    // Received but not yet delivered frames (out-of-order / waiting for FEC).
    private final TreeMap<Long, byte[]> pending = new TreeMap<>();
    private final Map<Long, Group> groups = new LinkedHashMap<>();
    private final Map<Long, Long> arqLastMs = new LinkedHashMap<>();
    private final Map<Long, Integer> arqRounds = new LinkedHashMap<>();

    private long nextId = -1;
    private long gapSinceMs = 0;
    private long lastArqMs = 0;
    private long lastStatsMs = 0;
    private long fecRecoveredFrames = 0;
    private long arqRequests = 0;
    private long skippedFrames = 0;
    private long lateFrames = 0;
    private long loggedFec = -1;
    private long loggedArq = -1;
    private long loggedSkipped = -1;
    private long loggedLate = -1;

    public AudioReceiver(AudioPlayer player, ArqSender arqSender,
                         boolean fecEnabled, boolean arqEnabled) {
        this.player = player;
        this.arqSender = arqSender;
        this.fecEnabled = fecEnabled;
        this.arqEnabled = arqEnabled;
        lastStatsMs = SystemClock.elapsedRealtime();
    }

    /** One AUDIO_FRAME payload (already checksum/GCM validated by UdpClient). */
    public void onFrame(int frameId, int sequence, byte[] data,
                        int offset, int length) {
        if (length != FRAME_BYTES || offset < 0 || offset + length > data.length) {
            return;
        }
        if (frameId == 0) {
            // Legacy server: no per-audio ids and no FEC/ARQ metadata.
            player.noteArrival();
            player.feed(0, sequence, data, offset, length);
            return;
        }
        long id = frameId & 0xFFFFFFFFL;
        long now = SystemClock.elapsedRealtime();
        if (nextId >= 0 && id < nextId) {
            lateFrames++;
            return;
        }
        if (recent.containsKey(id)) return;

        player.noteArrival();
        byte[] pcm = Arrays.copyOfRange(data, offset, offset + length);
        recent.put(id, pcm);
        pending.put(id, pcm);
        if (nextId < 0) nextId = id;

        // A late data frame may complete a block whose parity already arrived.
        if (fecEnabled) {
            for (Group g : groups.values()) {
                if (id >= g.base && id < g.base + g.k) tryRecover(g, now);
            }
        }
        pump(now);
        trim(now);
    }

    /** One AUDIO_FEC_PARITY payload: parity[j] for the group starting at
     *  base, covering K consecutive 5 ms frames. */
    public void onParity(int baseId, int k, int p, int parityIndex,
                         byte[] data, int offset, int length) {
        if (!fecEnabled || length != FRAME_BYTES) return;
        if (k <= 0 || k > Proto.FEC_BLOCK_DATA || p <= 0
                || p > Proto.FEC_MAX_PARITY) return;
        if (parityIndex < 0 || parityIndex >= p) return;

        long base = baseId & 0xFFFFFFFFL;
        long now = SystemClock.elapsedRealtime();
        Group g = groups.get(base);
        if (g == null) {
            g = new Group(base, k, p, now);
            groups.put(base, g);
            while (groups.size() > MAX_GROUPS) {
                Iterator<Long> it = groups.keySet().iterator();
                it.next();
                it.remove();
            }
        } else if (g.k != k || g.p != p) {
            return;
        }
        if (g.parity[parityIndex] != null) return;
        g.parity[parityIndex] = Arrays.copyOfRange(data, offset,
                offset + length);
        tryRecover(g, now);
        pump(now);
        trim(now);
    }

    /** Timer tick from the UDP receiver loop (about every 20 ms). */
    public void maintenance() {
        long now = SystemClock.elapsedRealtime();
        pump(now);
        trim(now);
        if (now - lastStatsMs >= 5000) {
            lastStatsMs = now;
            boolean changed = fecRecoveredFrames != loggedFec
                    || arqRequests != loggedArq
                    || skippedFrames != loggedSkipped
                    || lateFrames != loggedLate;
            boolean any = fecRecoveredFrames > 0 || arqRequests > 0
                    || skippedFrames > 0 || lateFrames > 0;
            if (changed && any) {
                loggedFec = fecRecoveredFrames;
                loggedArq = arqRequests;
                loggedSkipped = skippedFrames;
                loggedLate = lateFrames;
                UiLog.i(TAG, "audio recovery fecFrames=" + fecRecoveredFrames
                        + " arqReqs=" + arqRequests + " skipped=" + skippedFrames
                        + " late=" + lateFrames + " pending=" + pending.size());
            }
        }
    }

    private void tryRecover(Group g, long now) {
        if (g.recovered) return;
        List<Integer> rows = new ArrayList<>();
        List<byte[]> recv = new ArrayList<>();
        int present = 0;
        for (int c = 0; c < g.k; c++) {
            byte[] d = recent.get(g.base + c);
            if (d != null) {
                rows.add(c);
                recv.add(d);
                present++;
            }
        }
        int parityCount = 0;
        for (int j = 0; j < g.p; j++) {
            if (g.parity[j] != null) {
                rows.add(g.k + j);
                recv.add(g.parity[j]);
                parityCount++;
            }
        }
        if (present == g.k) {
            g.recovered = true;
            return;
        }
        if (present + parityCount < g.k) return;

        int[] rowArray = new int[rows.size()];
        for (int i = 0; i < rows.size(); i++) rowArray[i] = rows.get(i);
        List<byte[]> recovered = Fec.recoverBlock(g.k, g.p, rowArray, recv,
                FRAME_BYTES);
        if (recovered == null) return;

        for (int c = 0; c < g.k; c++) {
            long id = g.base + c;
            if (recent.containsKey(id)) continue;
            byte[] pcm = recovered.get(c);
            if (pcm == null) continue;
            recent.put(id, pcm);
            if (nextId < 0 || id >= nextId) {
                pending.put(id, pcm);
                fecRecoveredFrames++;
            }
        }
        g.recovered = true;
        pump(now);
    }

    private void pump(long now) {
        if (nextId < 0 || !player.isRunning()) return;
        while (true) {
            while (pending.containsKey(nextId)) {
                byte[] pcm = pending.remove(nextId);
                player.feed((int) nextId, 0, pcm, 0, pcm.length);
                nextId++;
                gapSinceMs = 0;
            }
            if (pending.isEmpty()) {
                gapSinceMs = 0;
                return;
            }
            Long first = pending.firstKey();
            if (first <= nextId) continue; // defensive; should not happen
            if (gapSinceMs == 0) gapSinceMs = now;

            if (arqEnabled && now - gapSinceMs >= ARQ_DELAY_MS) {
                requestArq(now, first);
            }
            if (now - gapSinceMs < GAP_WAIT_MS) return;

            // FEC and ARQ both failed (or are disabled): skip to the first
            // buffered frame. AudioPlayer sees the id jump and conceals it.
            nextId = first;
            gapSinceMs = 0;
            skippedFrames++;
        }
    }

    private void requestArq(long now, long firstPending) {
        if (now - lastArqMs < ARQ_RETRY_MS) return;
        long end = Math.min(firstPending, nextId + ARQ_BATCH);
        List<Long> ids = new ArrayList<>();
        for (long id = nextId; id < end; id++) {
            Integer rounds = arqRounds.get(id);
            if (rounds != null && rounds >= ARQ_MAX_ROUNDS) continue;
            Long last = arqLastMs.get(id);
            if (last != null && now - last < ARQ_RETRY_MS) continue;
            ids.add(id);
            arqLastMs.put(id, now);
            arqRounds.put(id, rounds == null ? 1 : rounds + 1);
        }
        if (ids.isEmpty()) return;
        long[] out = new long[ids.size()];
        for (int i = 0; i < out.length; i++) out[i] = ids.get(i);
        lastArqMs = now;
        arqRequests++;
        arqSender.sendAudioRetransmitRequest(out);
    }

    private void trim(long now) {
        if (nextId >= 0) {
            while (!recent.isEmpty() && recent.firstKey() < nextId - 300) {
                recent.pollFirstEntry();
            }
            Iterator<Map.Entry<Long, Long>> ai = arqLastMs.entrySet().iterator();
            while (ai.hasNext()) {
                if (ai.next().getKey() < nextId) ai.remove();
            }
            Iterator<Map.Entry<Long, Integer>> ri =
                    arqRounds.entrySet().iterator();
            while (ri.hasNext()) {
                if (ri.next().getKey() < nextId) ri.remove();
            }
        }
        Iterator<Map.Entry<Long, Group>> gi = groups.entrySet().iterator();
        while (gi.hasNext()) {
            Group g = gi.next().getValue();
            if (now - g.createdMs > GROUP_KEEP_MS
                    || (nextId >= 0 && g.base + g.k < nextId - 50)) {
                gi.remove();
            }
        }
    }
}
