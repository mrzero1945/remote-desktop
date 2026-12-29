package com.remotedesktop.server;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Wire protocol shared with linux-server, android-viewer and linux-viewer.
 * Keep every constant/layout in sync with linux-server/src/protocol.h.
 */
public final class Proto {
    public static final int MAGIC = 0x5244; // "RD"
    public static final int MAGIC_ENCRYPTED = 0x5245; // "RE"
    public static final int NONCE_SIZE = 12;
    public static final int TAG_SIZE = 16;
    public static final int HEADER_SIZE = 21;
    public static final int FEC_HEADER_SIZE = 29;
    public static final int MAX_PAYLOAD_SIZE = 1400;
    public static final int MAX_PACKET_SIZE = MAX_PAYLOAD_SIZE + FEC_HEADER_SIZE
            + NONCE_SIZE + TAG_SIZE;
    public static final int MAX_TOTAL_FRAGMENTS = 1024;
    public static final int DEFAULT_PORT = 9876;

    public static final int FEC_BLOCK_DATA = 16;
    public static final int FEC_MAX_PARITY = 4;
    public static final int FEC_DEFAULT_LEVEL = 2;
    public static final int KEYFRAME_INTERVAL = 600;

    // Audio relay: 48 kHz stereo S16LE, 5 ms (240 samples/channel) per frame.
    // Four frames form one FEC block with one parity frame; losses beyond FEC
    // fall back to AUDIO_RETRANSMIT_REQ.
    public static final int AUDIO_FEC_BLOCK_DATA = 4;
    public static final int AUDIO_FEC_PARITY = 1;
    public static final int AUDIO_FRAME_BYTES = 960;

    public static final byte TYPE_HANDSHAKE = 0x01;
    public static final byte TYPE_HANDSHAKE_ACK = 0x02;
    public static final byte TYPE_VIDEO_FRAME = 0x10;
    public static final byte TYPE_KEYFRAME_REQ = 0x11;
    public static final byte TYPE_FRAGMENT_RETRANSMIT_REQ = 0x12;
    public static final byte TYPE_VIDEO_FEC_PARITY = 0x13;
    public static final byte TYPE_MOUSE_MOVE = 0x21;
    public static final byte TYPE_MOUSE_BUTTON = 0x22;
    public static final byte TYPE_MOUSE_SCROLL = 0x23;
    public static final byte TYPE_KEYBOARD_EVENT = 0x24;
    public static final byte TYPE_AUDIO_FRAME = 0x31;
    public static final byte TYPE_AUDIO_FEC_PARITY = 0x32;
    public static final byte TYPE_AUDIO_RETRANSMIT_REQ = 0x33;
    public static final byte TYPE_HEARTBEAT = 0x40;
    public static final byte TYPE_HEARTBEAT_PING = 0x41;
    public static final byte TYPE_HEARTBEAT_PONG = 0x42;
    public static final byte TYPE_DISCONNECT = (byte) 0xFF;

    public static final int HANDSHAKE_PAYLOAD_SIZE = 51;
    public static final int HANDSHAKE_MIN_LEGACY_SIZE = 49;

    public static final byte BTN_LEFT = 0;
    public static final byte BTN_MIDDLE = 1;
    public static final byte BTN_RIGHT = 2;

    private Proto() {}

    public static long computeChecksum(byte[] data, int offset, int length) {
        long sum = 0x12345678L;
        int i = 0;
        int words = length & ~3;
        for (; i < words; i += 4) {
            long w = (data[offset + i] & 0xFFL)
                    | ((data[offset + i + 1] & 0xFFL) << 8)
                    | ((data[offset + i + 2] & 0xFFL) << 16)
                    | ((data[offset + i + 3] & 0xFFL) << 24);
            sum ^= w;
            sum = ((sum << 1) | (sum >>> 31)) & 0xFFFFFFFFL;
        }
        for (; i < length; i++) {
            sum ^= (long) (data[offset + i] & 0xFF) << ((i & 3) * 8);
            if ((i & 3) == 3) {
                sum = ((sum << 1) | (sum >>> 31)) & 0xFFFFFFFFL;
            }
        }
        return sum & 0xFFFFFFFFL;
    }

    /** Build a regular packet (21-byte header + payload) with checksum. */
    public static byte[] buildPacket(byte type, int sequence, byte[] payload,
                                     int offset, int length) {
        byte[] out = new byte[HEADER_SIZE + length];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) MAGIC);
        buf.put(type);
        buf.putInt(sequence);
        buf.putInt(0);
        buf.putShort((short) 0);
        buf.putShort((short) 1);
        buf.putShort((short) length);
        buf.putInt((int) computeChecksum(payload, offset, length));
        if (length > 0) System.arraycopy(payload, offset, out, HEADER_SIZE, length);
        return out;
    }

    public static byte[] buildEmptyPacket(byte type, int sequence) {
        byte[] out = new byte[HEADER_SIZE];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) MAGIC);
        buf.put(type);
        buf.putInt(sequence);
        buf.putInt(0);
        buf.putShort((short) 0);
        buf.putShort((short) 1);
        buf.putShort((short) 0);
        buf.putInt(0);
        return out;
    }

    /** Build a 21-byte video fragment header. */
    public static byte[] buildVideoFragment(int sequence, int frameId,
                                            int fragmentIndex, int totalFragments,
                                            byte[] payload, int offset, int length) {
        byte[] out = new byte[HEADER_SIZE + length];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) MAGIC);
        buf.put(TYPE_VIDEO_FRAME);
        buf.putInt(sequence);
        buf.putInt(frameId);
        buf.putShort((short) fragmentIndex);
        buf.putShort((short) totalFragments);
        buf.putShort((short) length);
        buf.putInt((int) computeChecksum(payload, offset, length));
        System.arraycopy(payload, offset, out, HEADER_SIZE, length);
        return out;
    }

    /** Build a 21-byte audio frame packet with a per-audio-frame id. */
    public static byte[] buildAudioFramePacket(int sequence, int audioId,
                                               byte[] pcm, int offset, int length) {
        byte[] out = new byte[HEADER_SIZE + length];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) MAGIC);
        buf.put(TYPE_AUDIO_FRAME);
        buf.putInt(sequence);
        buf.putInt(audioId);
        buf.putShort((short) 0);
        buf.putShort((short) 1);
        buf.putShort((short) length);
        buf.putInt((int) computeChecksum(pcm, offset, length));
        System.arraycopy(pcm, offset, out, HEADER_SIZE, length);
        return out;
    }

    /** Build a 29-byte audio FEC parity packet (base id + K + parity). */
    public static byte[] buildAudioFecPacket(int sequence, int baseAudioId,
                                             int blockData, int parityIndex,
                                             int parityCount, byte[] parity,
                                             int length) {
        return buildFecPacket(TYPE_AUDIO_FEC_PARITY, sequence, baseAudioId,
                0, blockData, parityIndex, parityCount, 0, parity, length);
    }

    /** Build a 29-byte video FEC parity packet header + parity payload. */
    public static byte[] buildFecPacket(int sequence, int frameId, int blockIndex,
                                        int blockData, int parityIndex,
                                        int parityCount, int frameDataLength,
                                        byte[] parity, int length) {
        return buildFecPacket(TYPE_VIDEO_FEC_PARITY, sequence, frameId,
                blockIndex, blockData, parityIndex, parityCount,
                frameDataLength, parity, length);
    }

    private static byte[] buildFecPacket(byte type, int sequence, int frameId,
                                         int blockIndex, int blockData,
                                         int parityIndex, int parityCount,
                                         int frameDataLength, byte[] parity,
                                         int length) {
        byte[] out = new byte[FEC_HEADER_SIZE + length];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) MAGIC);
        buf.put(type);
        buf.putInt(sequence);
        buf.putInt(frameId);
        buf.putShort((short) blockIndex);
        buf.putShort((short) blockData);
        buf.putShort((short) parityIndex);
        buf.putShort((short) parityCount);
        buf.putShort((short) length);
        buf.putInt((int) computeChecksum(parity, 0, length));
        buf.putInt(frameDataLength);
        System.arraycopy(parity, 0, out, FEC_HEADER_SIZE, length);
        return out;
    }

    /** Build a sealed (AES-GCM) packet from a clear packet. */
    public static byte[] sealPacket(byte[] clearPacket, int headerSize,
                                    ServerCrypto crypto) {
        if (headerSize != HEADER_SIZE && headerSize != FEC_HEADER_SIZE) {
            throw new IllegalArgumentException("bad header size");
        }
        int plainLen = clearPacket.length - headerSize;
        byte[] sealed = crypto.seal(clearPacket, headerSize, plainLen);
        if (sealed == null) return null;
        byte[] out = new byte[headerSize + sealed.length];
        System.arraycopy(clearPacket, 0, out, 0, headerSize);
        // magic = MAGIC_ENCRYPTED
        out[0] = (byte) (MAGIC_ENCRYPTED & 0xFF);
        out[1] = (byte) ((MAGIC_ENCRYPTED >> 8) & 0xFF);
        // payload_length field: offset 15 for PacketHeader, offset 19 for FecPacketHeader
        int plenOffset = (headerSize == FEC_HEADER_SIZE) ? 19 : 15;
        out[plenOffset] = (byte) (sealed.length & 0xFF);
        out[plenOffset + 1] = (byte) ((sealed.length >> 8) & 0xFF);
        System.arraycopy(sealed, 0, out, headerSize, sealed.length);
        return out;
    }
}
