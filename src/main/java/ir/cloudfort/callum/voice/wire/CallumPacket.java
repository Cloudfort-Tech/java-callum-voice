package ir.cloudfort.callum.voice.wire;

/**
 * A decoded protocol v2 packet. The payload is copied out of the receive buffer
 * so callers may keep it; ids are ASCII because the wire format carries them as
 * single-byte-length ASCII runs.
 */
public final class CallumPacket {
    private final byte type;
    private final String roomId;
    private final String peerId;
    private final byte[] payload;

    public CallumPacket(byte type, String roomId, String peerId, byte[] payload) {
        this.type = type;
        this.roomId = roomId;
        this.peerId = peerId;
        this.payload = payload;
    }

    public byte getType() {
        return type;
    }

    public String getRoomId() {
        return roomId;
    }

    public String getPeerId() {
        return peerId;
    }

    public byte[] getPayload() {
        return payload;
    }
}
