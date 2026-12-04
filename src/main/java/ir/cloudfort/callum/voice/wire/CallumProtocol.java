package ir.cloudfort.callum.voice.wire;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Callum wire protocol v2 — the byte layout the Go relay speaks.
 *
 * <pre>
 * [1B magic=0xCF][1B version=2][1B type][1B roomLen][room][1B peerLen][peer][payload]
 * </pre>
 *
 * The same framing is used on the UDP data plane and, once negotiated, as the
 * payload of WebSocket binary frames, so a UDP peer and a WebSocket peer
 * exchange byte-identical audio. Identical to Callum.Voice.Wire.CallumProtocol
 * (.NET/Unity) and web/callum-v2.js.
 */
public final class CallumProtocol {
    public static final byte MAGIC = (byte) 0xCF;
    public static final byte VERSION = 0x02;

    public static final byte TYPE_HANDSHAKE = 0x01;
    public static final byte TYPE_AUDIO = 0x02;
    public static final byte TYPE_SPATIAL = 0x03;
    public static final byte TYPE_PING = 0x04;
    public static final byte TYPE_PONG = 0x05;
    public static final byte TYPE_BYE = 0x06;
    public static final byte TYPE_ACK = 0x07;
    public static final byte TYPE_ERROR = 0x08;

    public static final String CODEC_OPUS = "opus";
    public static final String CODEC_PCM16 = "pcm16";

    /** Audio payloads carry a sequence number so receivers can detect loss and run PLC. */
    public static final int SEQ_HEADER_BYTES = 4;

    static final int MAX_ID_BYTES = 255;
    /** 2 framing + 1 type + (1 + 255) room + (1 + 255) peer. */
    static final int MAX_HEADER_BYTES = 2 + 1 + 1 + MAX_ID_BYTES + 1 + MAX_ID_BYTES;

    /**
     * Largest payload a v2 frame may carry. Sized for the codec a room falls back
     * to, not the preferred one: a 60 ms frame at 48 kHz PCM is 5760 bytes plus the
     * 4-byte sequence header, where an Opus packet never exceeds 1275. A cap sized
     * for Opus alone silently drops every frame of a room that pinned PCM.
     */
    static final int MAX_PAYLOAD_BYTES = 8192;

    /** The whole frame, which is also the buffer a UDP reader must be able to hold. */
    public static final int MAX_PACKET_BYTES = MAX_HEADER_BYTES + MAX_PAYLOAD_BYTES;

    private CallumProtocol() {
    }

    /**
     * Serialise a packet. Room and peer ids are UTF-8, clamped to the one byte
     * length header, so an over-long identifier never fragments a datagram.
     */
    public static byte[] encode(byte type, String roomId, String peerId, byte[] payload) {
        return encode(type, roomId, peerId, payload, 0, payload == null ? 0 : payload.length);
    }

    public static byte[] encode(byte type, String roomId, String peerId, byte[] payload, int offset, int length) {
        byte[] room = clampId(roomId);
        byte[] peer = clampId(peerId);
        int payloadLen = Math.max(0, length);
        byte[] buf = new byte[3 + 1 + room.length + 1 + peer.length + payloadLen];

        buf[0] = MAGIC;
        buf[1] = VERSION;
        buf[2] = type;
        buf[3] = (byte) room.length;
        System.arraycopy(room, 0, buf, 4, room.length);

        int at = 4 + room.length;
        buf[at] = (byte) peer.length;
        System.arraycopy(peer, 0, buf, at + 1, peer.length);

        if (payloadLen > 0) {
            System.arraycopy(payload, offset, buf, at + 1 + peer.length, payloadLen);
        }
        return buf;
    }

    /** Audio frame: big-endian sequence number plus the Opus (or PCM) payload. */
    public static byte[] encodeAudio(String roomId, String peerId, long seq, byte[] frame, int offset, int length) {
        byte[] payload = new byte[SEQ_HEADER_BYTES + length];
        ByteBuffer.wrap(payload).putInt((int) (seq & 0xFFFFFFFFL));
        System.arraycopy(frame, offset, payload, SEQ_HEADER_BYTES, length);
        return encode(TYPE_AUDIO, roomId, peerId, payload);
    }

    public static byte[] encodeSpatial(String roomId, String peerId, String json) {
        return encode(TYPE_SPATIAL, roomId, peerId, json.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] encodeHandshake(String roomId, String peerId, String json) {
        return encode(TYPE_HANDSHAKE, roomId, peerId, json.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] encodePing(String roomId, String peerId, long clientTsNs, long serverTsNs) {
        byte[] payload = new byte[16];
        ByteBuffer.wrap(payload).putLong(clientTsNs).putLong(serverTsNs);
        return encode(TYPE_PING, roomId, peerId, payload);
    }

    public static byte[] encodeBye(String roomId, String peerId) {
        return encode(TYPE_BYE, roomId, peerId, null);
    }

    public static boolean isV2(byte[] data, int offset, int length) {
        return data != null && length >= 2
            && data[offset] == MAGIC && data[offset + 1] == VERSION;
    }

    /**
     * Parse a v2 packet. Returns null when the buffer is not a well-formed v2
     * frame, which is how legacy v1 audio stays readable on the same socket.
     */
    public static CallumPacket tryDecode(byte[] data, int offset, int length) {
        if (!isV2(data, offset, length) || length < 5) return null;

        byte type = data[offset + 2];
        int roomLen = data[offset + 3] & 0xFF;
        if (length < 5 + roomLen) return null;

        int peerLenAt = offset + 4 + roomLen;
        int peerLen = data[peerLenAt] & 0xFF;
        int peerStart = peerLenAt + 1;
        if (length < 4 + roomLen + 1 + peerLen) return null;

        int payloadStart = peerStart + peerLen;
        int payloadLen = offset + length - payloadStart;
        if (payloadLen > MAX_PAYLOAD_BYTES) return null;

        byte[] payload = new byte[payloadLen];
        System.arraycopy(data, payloadStart, payload, 0, payloadLen);

        return new CallumPacket(type,
            decodeId(data, offset + 4, roomLen),
            decodeId(data, peerStart, peerLen),
            payload);
    }

    /** Reads the sequence header out of an audio payload; null when too short. */
    public static long readAudioSeq(byte[] payload) {
        if (payload == null || payload.length < SEQ_HEADER_BYTES) return -1;
        return ByteBuffer.wrap(payload, 0, SEQ_HEADER_BYTES).getInt() & 0xFFFFFFFFL;
    }

    public static byte[] audioFrame(byte[] payload) {
        if (payload == null || payload.length <= SEQ_HEADER_BYTES) return new byte[0];
        byte[] frame = new byte[payload.length - SEQ_HEADER_BYTES];
        System.arraycopy(payload, SEQ_HEADER_BYTES, frame, 0, frame.length);
        return frame;
    }

    /** Big-endian nanosecond stamp from a ping/pong payload, or 0 when absent. */
    public static long readTsNs(byte[] payload, int index) {
        if (payload == null || payload.length < (index + 1) * 8) return 0;
        return ByteBuffer.wrap(payload, index * 8, 8).getLong();
    }

    static String decodeId(byte[] data, int offset, int length) {
        return new String(data, offset, length, StandardCharsets.UTF_8);
    }

    /**
     * Ids travel as UTF-8 bytes, the way the Go relay encodes them, so a room
     * named in any script matches between clients. The length header is one byte,
     * so an over-long id is clamped to 255 bytes on a code-point boundary rather
     * than cast down (a 300 byte id announced as 44 would split the frame) or cut
     * mid-character.
     */
    static byte[] clampId(String value) {
        if (value == null || value.isEmpty()) return new byte[0];
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= MAX_ID_BYTES) return bytes;

        int end = MAX_ID_BYTES;
        // A continuation byte here means the clamp landed inside a multi-byte
        // character; drop back to the start of that character.
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) end--;
        byte[] trimmed = new byte[end];
        System.arraycopy(bytes, 0, trimmed, 0, end);
        return trimmed;
    }
}
