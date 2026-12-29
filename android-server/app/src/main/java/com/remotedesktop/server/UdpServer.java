package com.remotedesktop.server;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * UDP server speaking the same protocol as linux-server: HANDSHAKE/ACK,
 * fragmented H.264 VIDEO_FRAME + VIDEO_FEC_PARITY, ARQ retransmit history,
 * heartbeats, and PC->phone mouse/keyboard input events.
 */
public class UdpServer {
    private static final String TAG = "UDP";
    private static final long CLIENT_TIMEOUT_US = 8_000_000L;
    private static final long HISTORY_WINDOW_US = 6_000_000L;
    private static final int HISTORY_CAP = 4000;
    private static final long AUDIO_HISTORY_WINDOW_US = 6_000_000L;
    private static final int AUDIO_HISTORY_CAP = 400; // ~2 s at 200 frames/s

    public interface KeyframeRequester {
        void requestKeyframe();
    }

    public interface InputSink {
        void onMouseMove(int x, int y);
        void onMouseButton(int x, int y, int button, boolean pressed);
        void onMouseScroll(int x, int y, int deltaX, int deltaY);
        void onKeyboard(int keysym, boolean pressed);
    }

    private static final class Client {
        final InetAddress address;
        final int port;
        final String key;
        volatile int fecLevel;
        volatile boolean audioEnabled;
        volatile boolean encryptionEnabled;
        volatile long lastSeenUs;
        volatile long lastAudioArqUs;

        Client(InetAddress address, int port, String key) {
            this.address = address;
            this.port = port;
            this.key = key;
        }
    }

    private static final class HistoryPacket {
        final int frameId;
        final int fragmentIndex;
        final byte[] packet;
        final long tsUs;

        HistoryPacket(int frameId, int fragmentIndex, byte[] packet, long tsUs) {
            this.frameId = frameId;
            this.fragmentIndex = fragmentIndex;
            this.packet = packet;
            this.tsUs = tsUs;
        }
    }

    private final int port;
    private DatagramSocket socket;
    private Thread receiveThread;
    private volatile boolean running = false;
    private static final class AudioHistoryPacket {
        final int id;
        final byte[] data;
        final long tsUs;

        AudioHistoryPacket(int id, byte[] data, long tsUs) {
            this.id = id;
            this.data = data;
            this.tsUs = tsUs;
        }
    }

    private static final class AudioGroupFrame {
        final int id;
        final byte[] data;

        AudioGroupFrame(int id, byte[] data) {
            this.id = id;
            this.data = data;
        }
    }

    private final Object sendLock = new Object();
    private final Object historyLock = new Object();
    private final Object audioLock = new Object();
    private final ArrayDeque<HistoryPacket> history = new ArrayDeque<>();
    private final ArrayDeque<AudioHistoryPacket> audioHistory = new ArrayDeque<>();
    private final ArrayList<AudioGroupFrame> audioGroup = new ArrayList<>();
    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger(0);
    private final AtomicInteger audioSequence = new AtomicInteger(0);
    private final AtomicLong fragmentsSent = new AtomicLong(0);
    private final AtomicLong audioFramesSent = new AtomicLong(0);
    private final AtomicLong bytesSent = new AtomicLong(0);
    private final AtomicLong packetsSent = new AtomicLong(0);
    private final ServerCrypto crypto = new ServerCrypto();

    private volatile KeyframeRequester keyframeRequester;
    private volatile InputSink inputSink;
    private long lastKeyframeReqUs = 0;
    private long lastRetransmitUs = 0;
    private long lastRetransmitLogUs = 0;
    private long lastAudioRetransmitLogUs = 0;
    private long lastSendErrorLogUs = 0;

    public UdpServer(int port) {
        this.port = port;
    }

    public void setKeyframeRequester(KeyframeRequester r) {
        keyframeRequester = r;
    }

    public void setInputSink(InputSink s) {
        inputSink = s;
    }

    public int getPort() { return port; }
    public int getClientCount() { return clients.size(); }
    public long getFragmentsSent() { return fragmentsSent.get(); }
    public long getAudioFramesSent() { return audioFramesSent.get(); }
    public long getBytesSent() { return bytesSent.get(); }
    public long getPacketsSent() { return packetsSent.get(); }

    public void start() throws IOException {
        if (running) return;
        socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        try { socket.setReceiveBufferSize(4 * 1024 * 1024); } catch (Exception ignored) {}
        try { socket.setSendBufferSize(4 * 1024 * 1024); } catch (Exception ignored) {}
        try { socket.setTrafficClass(0xB8); } catch (Exception ignored) {}
        socket.bind(new InetSocketAddress(port));
        socket.setSoTimeout(1000);
        running = true;
        receiveThread = new Thread(this::receiveLoop, "UdpServerReceive");
        receiveThread.start();
        ServerState.log(TAG, "listening UDP on port " + port);
    }

    public void stop() {
        if (!running) return;
        running = false;
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) {}
        }
        if (receiveThread != null) {
            try { receiveThread.join(1000); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        socket = null;
        clients.clear();
        synchronized (historyLock) { history.clear(); }
        synchronized (audioLock) {
            audioHistory.clear();
            audioGroup.clear();
        }
        ServerState.log(TAG, "stopped");
    }

    private void receiveLoop() {
        byte[] buf = new byte[Proto.MAX_PACKET_SIZE + 128];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        long lastPrune = nowUs();
        while (running) {
            try {
                pkt.setLength(buf.length);
                socket.receive(pkt);
                handlePacket(pkt.getData(), pkt.getLength(), pkt.getAddress(), pkt.getPort());
            } catch (SocketTimeoutException e) {
                long now = nowUs();
                if (now - lastPrune > 1_000_000L) {
                    lastPrune = now;
                    pruneClients(now);
                }
            } catch (SocketException e) {
                if (running) ServerState.log(TAG, "socket error: " + e.getMessage());
                break;
            } catch (Exception e) {
                if (running) ServerState.log(TAG, "receive error: " + e);
            }
        }
    }

    private void pruneClients(long now) {
        Iterator<Map.Entry<String, Client>> it = clients.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Client> e = it.next();
            if (now - e.getValue().lastSeenUs > CLIENT_TIMEOUT_US) {
                it.remove();
                ServerState.log(TAG, "client timeout: " + e.getValue().address.getHostAddress()
                        + ":" + e.getValue().port);
            }
        }
    }

    private void handlePacket(byte[] data, int len, InetAddress from, int fromPort) {
        if (len < Proto.HEADER_SIZE) return;
        int magic = u16(data, 0);
        if (magic != Proto.MAGIC) return;
        int type = data[2] & 0xFF;
        int payloadLen = len - Proto.HEADER_SIZE;
        long checksum = u32(data, 17);
        if (payloadLen > 0) {
            long actual = Proto.computeChecksum(data, Proto.HEADER_SIZE, payloadLen);
            if (actual != checksum) return;
        }
        int payloadOff = Proto.HEADER_SIZE;
        String key = from.getHostAddress() + ":" + fromPort;
        long now = nowUs();

        switch (type) {
            case Proto.TYPE_HANDSHAKE: {
                if (payloadLen < Proto.HANDSHAKE_MIN_LEGACY_SIZE) {
                    ServerState.log(TAG, "HANDSHAKE too short (" + payloadLen + ")");
                    return;
                }
                int fec = 0;
                boolean audio = false;
                boolean enc = false;
                if (payloadLen >= Proto.HANDSHAKE_PAYLOAD_SIZE) {
                    fec = data[payloadOff + 48] & 0xFF;
                    if (fec > Proto.FEC_MAX_PARITY) fec = Proto.FEC_MAX_PARITY;
                    audio = (data[payloadOff + 49] & 0xFF) != 0;
                    enc = (data[payloadOff + 50] & 0xFF) != 0;
                }
                Client c = clients.get(key);
                if (c == null) {
                    c = new Client(from, fromPort, key);
                    clients.put(key, c);
                    ServerState.log(TAG, "client connected " + key + " (total "
                            + clients.size() + ")");
                } else {
                    ServerState.log(TAG, "client handshake refresh " + key);
                }
                c.fecLevel = fec;
                c.audioEnabled = audio;
                c.encryptionEnabled = enc;
                c.lastSeenUs = now;
                ServerState.log(TAG, "flags fec=" + fec + " audio=" + (audio ? 1 : 0)
                        + " ssl=" + (enc ? 1 : 0));
                byte[] ack = Proto.buildEmptyPacket(Proto.TYPE_HANDSHAKE_ACK, nextSeq());
                sendRaw(ack, from, fromPort);
                if (keyframeRequester != null) keyframeRequester.requestKeyframe();
                break;
            }
            case Proto.TYPE_HEARTBEAT: {
                Client c = clients.get(key);
                if (c != null) c.lastSeenUs = now;
                if (payloadLen >= 8) {
                    byte[] echo = Proto.buildPacket(Proto.TYPE_HEARTBEAT, nextSeq(),
                            data, payloadOff, 8);
                    sendRaw(echo, from, fromPort);
                }
                break;
            }
            case Proto.TYPE_HEARTBEAT_PING: {
                Client c = clients.get(key);
                if (c != null) c.lastSeenUs = now;
                if (payloadLen >= 8) {
                    byte[] pong = Proto.buildPacket(Proto.TYPE_HEARTBEAT_PONG, nextSeq(),
                            data, payloadOff, 8);
                    sendRaw(pong, from, fromPort);
                }
                break;
            }
            case Proto.TYPE_HEARTBEAT_PONG: {
                Client c = clients.get(key);
                if (c != null) c.lastSeenUs = now;
                break;
            }
            case Proto.TYPE_KEYFRAME_REQ: {
                Client c = clients.get(key);
                if (c != null) c.lastSeenUs = now;
                if (now - lastKeyframeReqUs > 150_000L) {
                    lastKeyframeReqUs = now;
                    if (keyframeRequester != null) keyframeRequester.requestKeyframe();
                }
                break;
            }
            case Proto.TYPE_FRAGMENT_RETRANSMIT_REQ: {
                Client c = clients.get(key);
                if (c != null) c.lastSeenUs = now;
                handleRetransmit(data, payloadOff, payloadLen, from, fromPort, c, now);
                break;
            }
            case Proto.TYPE_AUDIO_RETRANSMIT_REQ: {
                Client c = clients.get(key);
                if (c != null) c.lastSeenUs = now;
                handleAudioRetransmit(data, payloadOff, payloadLen, c, now);
                break;
            }
            case Proto.TYPE_DISCONNECT: {
                Client removed = clients.remove(key);
                if (removed != null) {
                    ServerState.log(TAG, "client disconnected " + key
                            + " (total " + clients.size() + ")");
                }
                break;
            }
            case Proto.TYPE_MOUSE_MOVE: {
                Client c = clients.get(key);
                if (c == null) return;
                c.lastSeenUs = now;
                if (payloadLen >= 8 && inputSink != null) {
                    inputSink.onMouseMove(s32(data, payloadOff),
                            s32(data, payloadOff + 4));
                }
                break;
            }
            case Proto.TYPE_MOUSE_BUTTON: {
                Client c = clients.get(key);
                if (c == null) return;
                c.lastSeenUs = now;
                if (payloadLen >= 10 && inputSink != null) {
                    int x = s32(data, payloadOff);
                    int y = s32(data, payloadOff + 4);
                    int button = data[payloadOff + 8] & 0xFF;
                    boolean pressed = (data[payloadOff + 9] & 0xFF) != 0;
                    inputSink.onMouseButton(x, y, button, pressed);
                }
                break;
            }
            case Proto.TYPE_MOUSE_SCROLL: {
                Client c = clients.get(key);
                if (c == null) return;
                c.lastSeenUs = now;
                if (payloadLen >= 16 && inputSink != null) {
                    int x = s32(data, payloadOff);
                    int y = s32(data, payloadOff + 4);
                    int dx = s32(data, payloadOff + 8);
                    int dy = s32(data, payloadOff + 12);
                    inputSink.onMouseScroll(x, y, dx, dy);
                }
                break;
            }
            case Proto.TYPE_KEYBOARD_EVENT: {
                Client c = clients.get(key);
                if (c == null) return;
                c.lastSeenUs = now;
                if (payloadLen >= 9 && inputSink != null) {
                    boolean pressed = (data[payloadOff + 4] & 0xFF) != 0;
                    int keysym = s32(data, payloadOff + 5);
                    inputSink.onKeyboard(keysym, pressed);
                }
                break;
            }
            default:
                break;
        }
    }

    private int nextSeq() {
        return sequence.getAndIncrement();
    }

    private void sendRaw(byte[] data, InetAddress address, int port) {
        if (!running || socket == null) return;
        try {
            DatagramPacket pkt = new DatagramPacket(data, data.length, address, port);
            synchronized (sendLock) {
                socket.send(pkt);
            }
            packetsSent.incrementAndGet();
            bytesSent.addAndGet(data.length);
        } catch (Exception e) {
            long now = nowUs();
            if (now - lastSendErrorLogUs > 1_000_000L) {
                lastSendErrorLogUs = now;
                ServerState.log(TAG, "send error: " + e.getMessage());
            }
        }
    }

    private void sendPacketToClient(Client client, byte[] clearPacket, int headerSize) {
        byte[] packet = clearPacket;
        if (client.encryptionEnabled) {
            packet = Proto.sealPacket(clearPacket, headerSize, crypto);
            if (packet == null) {
                ServerState.log(TAG, "seal failed");
                return;
            }
        }
        sendRaw(packet, client.address, client.port);
    }

    public void broadcastFrame(byte[] data, boolean keyframe, int frameId) {
        if (data == null || data.length == 0 || !running) return;
        if (clients.isEmpty()) return;
        List<Client> targets = new ArrayList<>(clients.values());
        if (targets.isEmpty()) return;
        int total = data.length;
        int totalFrags = (total + Proto.MAX_PAYLOAD_SIZE - 1) / Proto.MAX_PAYLOAD_SIZE;
        if (totalFrags > Proto.MAX_TOTAL_FRAGMENTS) {
            ServerState.log(TAG, "frame " + frameId + " too large: " + total
                    + "B (" + totalFrags + " frags) skipped");
            return;
        }
        long now = nowUs();

        for (int frag = 0; frag < totalFrags; frag++) {
            int offset = frag * Proto.MAX_PAYLOAD_SIZE;
            int chunk = Math.min(Proto.MAX_PAYLOAD_SIZE, total - offset);
            byte[] clear = Proto.buildVideoFragment(nextSeq(), frameId, frag,
                    totalFrags, data, offset, chunk);
            for (Client c : targets) {
                sendPacketToClient(c, clear, Proto.HEADER_SIZE);
            }
            synchronized (historyLock) {
                if (history.size() >= HISTORY_CAP) history.removeFirst();
                history.addLast(new HistoryPacket(frameId, frag, clear, now));
            }
        }
        fragmentsSent.addAndGet((long) totalFrags * targets.size());

        int maxFec = 0;
        for (Client c : targets) maxFec = Math.max(maxFec, c.fecLevel);
        if (maxFec <= 0) return;

        int blocks = (totalFrags + Proto.FEC_BLOCK_DATA - 1) / Proto.FEC_BLOCK_DATA;
        for (int b = 0; b < blocks; b++) {
            int base = b * Proto.FEC_BLOCK_DATA;
            int k = Math.min(Proto.FEC_BLOCK_DATA, totalFrags - base);
            int[] lens = new int[k];
            int paddedLen = 0;
            for (int c = 0; c < k; c++) {
                int off = (base + c) * Proto.MAX_PAYLOAD_SIZE;
                lens[c] = Math.min(Proto.MAX_PAYLOAD_SIZE, total - off);
                if (lens[c] > paddedLen) paddedLen = lens[c];
            }
            if (paddedLen <= 0) continue;
            byte[][] parity = Fec.encodeBlock(k, maxFec, data,
                    base * Proto.MAX_PAYLOAD_SIZE, lens, paddedLen);
            for (int r = 0; r < maxFec; r++) {
                for (Client c : targets) {
                    if (c.fecLevel <= r) continue;
                    int parityCount = Math.min(maxFec, c.fecLevel);
                    byte[] clear = Proto.buildFecPacket(nextSeq(), frameId, b, k,
                            r, parityCount, total, parity[r], parity[r].length);
                    sendPacketToClient(c, clear, Proto.FEC_HEADER_SIZE);
                }
            }
        }
    }

    /**
     * Broadcast one 5 ms PCM frame to every client that negotiated audio.
     * Each frame gets a per-audio-frame id (1-based) for loss detection; four
     * frames are grouped into one Reed-Solomon FEC block when any target
     * requested FEC.
     */
    public void broadcastAudio(byte[] data, int length) {
        if (data == null || length <= 0 || length > Proto.MAX_PAYLOAD_SIZE || !running) {
            return;
        }
        List<Client> targets = new ArrayList<>();
        for (Client c : clients.values()) {
            if (c.audioEnabled) targets.add(c);
        }
        if (targets.isEmpty()) {
            synchronized (audioLock) { audioGroup.clear(); }
            return;
        }

        int audioId = audioSequence.incrementAndGet();
        for (Client c : targets) {
            sendAudioFrame(c, audioId, data, length);
        }
        audioFramesSent.incrementAndGet();

        int maxFec = 0;
        for (Client c : targets) maxFec = Math.max(maxFec, c.fecLevel);

        boolean emitParity = false;
        int baseId = 0;
        int k = 0;
        byte[][] frames = null;
        synchronized (audioLock) {
            if (audioHistory.size() >= AUDIO_HISTORY_CAP) audioHistory.removeFirst();
            audioHistory.addLast(new AudioHistoryPacket(audioId,
                    Arrays.copyOfRange(data, 0, length), nowUs()));
            if (maxFec <= 0 || length != Proto.AUDIO_FRAME_BYTES) {
                audioGroup.clear();
            } else {
                audioGroup.add(new AudioGroupFrame(audioId,
                        Arrays.copyOfRange(data, 0, length)));
                if (audioGroup.size() >= Proto.AUDIO_FEC_BLOCK_DATA) {
                    k = audioGroup.size();
                    frames = new byte[k][];
                    for (int i = 0; i < k; i++) frames[i] = audioGroup.get(i).data;
                    baseId = audioGroup.get(0).id;
                    audioGroup.clear();
                    emitParity = true;
                }
            }
        }
        if (!emitParity) return;

        byte[][] parity = Fec.encodeFrames(k, Proto.AUDIO_FEC_PARITY, frames,
                Proto.AUDIO_FRAME_BYTES);
        for (int r = 0; r < Proto.AUDIO_FEC_PARITY; r++) {
            for (Client c : targets) {
                if (c.fecLevel <= 0) continue;
                byte[] clear = Proto.buildAudioFecPacket(nextSeq(), baseId, k,
                        r, Proto.AUDIO_FEC_PARITY, parity[r], parity[r].length);
                sendPacketToClient(c, clear, Proto.FEC_HEADER_SIZE);
            }
        }
    }

    private void sendAudioFrame(Client client, int audioId, byte[] data, int length) {
        if (length <= 0 || length > Proto.MAX_PAYLOAD_SIZE) return;
        byte[] clear = Proto.buildAudioFramePacket(nextSeq(), audioId, data, 0, length);
        sendPacketToClient(client, clear, Proto.HEADER_SIZE);
    }

    private void handleAudioRetransmit(byte[] data, int payloadOff, int payloadLen,
                                       Client client, long now) {
        if (client == null || !client.audioEnabled) return;
        if (payloadLen == 0 || (payloadLen % 4) != 0) return;
        if (now - client.lastAudioArqUs < 20_000L) return;
        client.lastAudioArqUs = now;
        int n = Math.min(payloadLen / 4, 16);
        int requeued = 0;
        for (int r = 0; r < n; r++) {
            int id = s32(data, payloadOff + r * 4);
            byte[] copy = null;
            synchronized (audioLock) {
                Iterator<AudioHistoryPacket> it = audioHistory.descendingIterator();
                while (it.hasNext()) {
                    AudioHistoryPacket h = it.next();
                    if (h.id == id && now - h.tsUs < AUDIO_HISTORY_WINDOW_US) {
                        copy = h.data;
                        break;
                    }
                }
            }
            if (copy == null) continue;
            sendAudioFrame(client, id, copy, copy.length);
            requeued++;
        }
        if (requeued > 0 && now - lastAudioRetransmitLogUs > 1_000_000L) {
            lastAudioRetransmitLogUs = now;
            ServerState.log(TAG, "retransmitted " + requeued + " audio frames");
        }
    }

    private void handleRetransmit(byte[] data, int payloadOff, int payloadLen,
                                  InetAddress from, int fromPort, Client client,
                                  long now) {
        if (payloadLen == 0 || (payloadLen % 6) != 0) return;
        if (now - lastRetransmitUs < 20_000L) return;
        lastRetransmitUs = now;
        int n = Math.min(payloadLen / 6, 200);
        int requeued = 0;
        boolean enc = client != null && client.encryptionEnabled;
        for (int r = 0; r < n && requeued < 40; r++) {
            int off = payloadOff + r * 6;
            int fid = s32(data, off);
            int fidx = u16(data, off + 4);
            byte[] found = null;
            synchronized (historyLock) {
                Iterator<HistoryPacket> it = history.descendingIterator();
                while (it.hasNext()) {
                    HistoryPacket h = it.next();
                    if (h.frameId == fid && h.fragmentIndex == fidx) {
                        if (now - h.tsUs < HISTORY_WINDOW_US) found = h.packet;
                        break;
                    }
                }
            }
            if (found == null) continue;
            byte[] packet = found;
            if (enc) {
                packet = Proto.sealPacket(found, Proto.HEADER_SIZE, crypto);
                if (packet == null) continue;
            }
            sendRaw(packet, from, fromPort);
            requeued++;
        }
        if (requeued > 0 && now - lastRetransmitLogUs > 1_000_000L) {
            lastRetransmitLogUs = now;
            ServerState.log(TAG, "retransmitted " + requeued + " fragments");
        }
    }

    private static long nowUs() {
        return System.nanoTime() / 1000L;
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int s32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static long u32(byte[] b, int off) {
        return s32(b, off) & 0xFFFFFFFFL;
    }
}
