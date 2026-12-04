package ir.cloudfort.callum.voice.wire;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Protocol v2 framing must be byte-identical across the Go relay, the web SDK and
 * this SDK: a room mixes peers from all of them, so a single differing header byte
 * splits the stream. The vectors below were captured from {@code web/callum-v2.js}
 * and are asserted the same way in {@code protocol_web_test.go} on the server.
 */
public class CallumProtocolTest {
    /** seq 305419896 followed by int16-LE 1000,2000,…,8000. */
    private static final String AUDIO_HEX =
        "cf020207726f6f6d2d343206706565722d4112345678e803d007b80ba00f88137017581b401f";

    private static final String SPATIAL_HEX =
        "cf020307726f6f6d2d343206706565722d417b2278223a312e352c2279223a302c227a223a2d322e32352c226761696e223a317d";

    private static final String PING_HEX = "cf02040172017017979cfe362a000017979cfe362be240";

    @Test
    public void audioFrameMatchesServerAndWebSdk() {
        byte[] pcm = new byte[16];
        int[] samples = {1000, 2000, 3000, 4000, 5000, 6000, 7000, 8000};
        for (int i = 0; i < samples.length; i++) {
            pcm[i * 2] = (byte) (samples[i] & 0xFF);
            pcm[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xFF);
        }

        byte[] wire = CallumProtocol.encodeAudio("room-42", "peer-A", 305419896L, pcm, 0, pcm.length);
        assertEquals(AUDIO_HEX, hex(wire));
    }

    @Test
    public void spatialFrameMatchesServerAndWebSdk() {
        byte[] wire = CallumProtocol.encodeSpatial("room-42", "peer-A",
            "{\"x\":1.5,\"y\":0,\"z\":-2.25,\"gain\":1}");
        assertEquals(SPATIAL_HEX, hex(wire));
    }

    @Test
    public void pingFrameMatchesServerAndWebSdk() {
        byte[] wire = CallumProtocol.encodePing("r", "p", 0x17979cfe362a0000L, 0x17979cfe362be240L);
        assertEquals(PING_HEX, hex(wire));
    }

    @Test
    public void decodesTheSharedVectors() {
        byte[] wire = unhex(AUDIO_HEX);
        CallumPacket pkt = CallumProtocol.tryDecode(wire, 0, wire.length);
        assertNotNull(pkt);
        assertEquals("room-42", pkt.getRoomId());
        assertEquals("peer-A", pkt.getPeerId());
        assertEquals(CallumProtocol.TYPE_AUDIO, pkt.getType());
        assertEquals(305419896L, CallumProtocol.readAudioSeq(pkt.getPayload()));

        byte[] frame = CallumProtocol.audioFrame(pkt.getPayload());
        assertEquals(16, frame.length);
        assertEquals(1000, (frame[0] & 0xFF) | (frame[1] << 8));
        assertEquals(8000, (frame[14] & 0xFF) | (frame[15] << 8));
    }

    /**
     * Room and peer lengths travel in one byte, so an over-long id has to be
     * truncated rather than cast down. The relay clamps the same way; if the two
     * disagreed, the frame would be split at the wrong offset.
     */
    @Test
    public void truncatesOverLongIdsLikeTheServer() {
        char[] chars = new char[300];
        Arrays.fill(chars, 'x');
        String longId = new String(chars);

        byte[] wire = CallumProtocol.encode(CallumProtocol.TYPE_AUDIO, longId, longId, new byte[4]);
        assertEquals(5 + 255 + 255 + 4, wire.length);

        CallumPacket pkt = CallumProtocol.tryDecode(wire, 0, wire.length);
        assertNotNull(pkt);
        assertEquals(255, pkt.getRoomId().length());
        assertEquals(255, pkt.getPeerId().length());
    }

    /** A v1 relay sends headerless PCM; it must fall through to the legacy path. */
    @Test
    public void rejectsNonV2Payloads() {
        byte[] legacy = new byte[64];
        for (int i = 0; i < legacy.length; i++) legacy[i] = (byte) i;
        assertNull(CallumProtocol.tryDecode(legacy, 0, legacy.length));
        assertTrue(!CallumProtocol.isV2(legacy, 0, legacy.length));
    }

    @Test
    public void seqHeaderIsFourBytesBigEndian() {
        byte[] wire = CallumProtocol.encode(CallumProtocol.TYPE_AUDIO, "r", "p",
            new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        CallumPacket pkt = CallumProtocol.tryDecode(wire, 0, wire.length);
        assertNotNull(pkt);
        assertEquals(0xFFFFFFFFL, CallumProtocol.readAudioSeq(pkt.getPayload()));

        // A short payload has no usable sequence number.
        assertEquals(-1L, CallumProtocol.readAudioSeq(new byte[]{1, 2, 3}));
        assertNull(CallumProtocol.tryDecode(new byte[4], 0, 2));
    }

    @Test
    public void utf8IdsSurviveRoundTrip() {
        byte[] wire = CallumProtocol.encode(CallumProtocol.TYPE_BYE, "سالن", "peer-1", new byte[0]);
        CallumPacket pkt = CallumProtocol.tryDecode(wire, 0, wire.length);
        assertNotNull(pkt);
        assertArrayEquals("سالن".getBytes(StandardCharsets.UTF_8),
            pkt.getRoomId().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The frame cap has to follow the codec a room falls back to, not the one it
     * prefers. A 60 ms PCM frame is far larger than an Opus packet, and a client
     * that refuses or truncates it is a room with no audio: half a PCM frame plays
     * as noise. The receive buffers of every transport are sized from this number.
     */
    @Test
    public void pcmFramesSurviveTheFrameCap() {
        String longRoom = repeat('a', 255);
        String longPeer = repeat('b', 255);

        for (int frameMs : new int[]{20, 40, 60}) {
            byte[] frame = new byte[48 * frameMs * 2]; // 48 kHz Int16 mono
            for (int i = 0; i < frame.length; i++) frame[i] = (byte) (i * 7);
            byte[] wire = CallumProtocol.encodeAudio(longRoom, longPeer, 1L, frame, 0, frame.length);

            assertTrue(frameMs + " ms pcm with maximum ids must fit the declared frame size",
                wire.length <= CallumProtocol.MAX_PACKET_BYTES);

            CallumPacket pkt = CallumProtocol.tryDecode(wire, 0, wire.length);
            assertNotNull(frameMs + " ms pcm frame must decode", pkt);
            assertArrayEquals(frame, CallumProtocol.audioFrame(pkt.getPayload()));
        }

        byte[] oversized = CallumProtocol.encode(CallumProtocol.TYPE_AUDIO, "room-42", "peer-A",
            new byte[CallumProtocol.MAX_PACKET_BYTES + 1]);
        assertNull("an over-cap payload is refused whole, never relayed truncated",
            CallumProtocol.tryDecode(oversized, 0, oversized.length));
    }

    private static String repeat(char c, int n) {
        char[] out = new char[n];
        Arrays.fill(out, c);
        return new String(out);
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
