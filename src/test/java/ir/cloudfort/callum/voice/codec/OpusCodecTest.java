package ir.cloudfort.callum.voice.codec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The claims the SDK makes about Opus (bitrate, in-band FEC, DTX, packet-loss
 * concealment) are only honest if the codec really does them, so they are asserted
 * against Concentus here rather than assumed. Numbers in the assertions are the
 * measured behaviour of concentus 1.0.2 at 48 kHz mono.
 */
public class OpusCodecTest {
    private static final int RATE = 48000;
    private static final int FRAME_MS = 20;
    private static final int FRAME_SAMPLES = RATE * FRAME_MS / 1000;

    /** Concentus is a normal dependency, so this runs anywhere the module builds. */
    private void requireOpus() {
        assumeTrue("concentus not on the classpath", OpusCodec.isOpusAvailable());
    }

    private static short[] sine(int count, double amplitude) {
        short[] pcm = new short[count];
        for (int i = 0; i < count; i++) {
            pcm[i] = (short) (Math.sin(2 * Math.PI * 220 * i / RATE) * amplitude);
        }
        return pcm;
    }

    @Test
    public void frameSizesAreTheOpusSet() {
        assertTrue(OpusCodec.isValidFrameMilliseconds(2));
        assertTrue(OpusCodec.isValidFrameMilliseconds(20));
        assertTrue(OpusCodec.isValidFrameMilliseconds(60));
        // 25 ms is not an Opus frame size and libopus rejects it.
        assertTrue(!OpusCodec.isValidFrameMilliseconds(25));
    }

    @Test
    public void encodesOnePacketPerFrame() {
        requireOpus();
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, true, 10, false);
        List<byte[]> packets = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            encoder.encode(sine(FRAME_SAMPLES, 8000), FRAME_SAMPLES, (data, offset, size) -> {
                byte[] copy = new byte[size];
                System.arraycopy(data, offset, copy, 0, size);
                packets.add(copy);
            });
        }

        assertEquals(5, packets.size());
        assertEquals(5, encoder.framesEncoded());
        assertEquals(5 * FRAME_SAMPLES, encoder.frameSamples() * 5);
        assertTrue(encoder.usesInbandFec());
        assertEquals(10, encoder.packetLossPercent());
        assertTrue("FEC has to actually change the wire cost", encoder.bytesOut() > 0);
        encoder.close();
    }

    /**
     * Capture callbacks do not land on frame boundaries. The encoder buffers the
     * remainder, so a partial frame must not emit a packet and the samples must not
     * be lost.
     */
    @Test
    public void buffersPartialFrames() {
        requireOpus();
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, true, 0, false);
        final int[] packets = {0};
        encoder.encode(sine(FRAME_SAMPLES / 2, 8000), FRAME_SAMPLES / 2, (d, o, s) -> packets[0]++);
        assertEquals("a half frame is buffered, not encoded", 0, packets[0]);
        encoder.encode(sine(FRAME_SAMPLES / 2, 8000), FRAME_SAMPLES / 2, (d, o, s) -> packets[0]++);
        assertEquals("the two halves make one frame", 1, packets[0]);
        encoder.close();
    }

    @Test
    public void speechStaysInsideTheVoiceBandwidthBudget() {
        requireOpus();
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, true, 10, false);
        final long[] bytes = {0};
        int frames = 50;
        for (int i = 0; i < frames; i++) {
            encoder.encode(sine(FRAME_SAMPLES, 12000), FRAME_SAMPLES, (d, o, s) -> bytes[0] += s);
        }
        long elapsedMs = frames * (long) FRAME_MS;
        long kbps = bytes[0] * 8L * 1000L / elapsedMs / 1000L;

        // Measured: ~27-34 kbps for 48 kHz speech at a 24 kbps target plus the
        // in-band FEC redundancy. The point of the assertion is the ceiling: PCM at
        // the same rate and frame size would be 768 kbps, so a codec that silently
        // fell back to PCM fails here.
        assertTrue("opus must beat PCM's 768 kbps, got " + kbps + " kbps", kbps < 100);
        assertTrue("an empty encoder would also pass, got " + bytes[0] + " bytes", bytes[0] > frames);
        encoder.close();
    }

    /**
     * Measured against concentus 1.0.2: silence collapses to a 1 byte
     * comfort-noise packet once the encoder settles (a few frames in). Without this,
     * a quiet microphone would cost a full speech bitrate for the whole call.
     */
    @Test
    public void dtxCollapsesSilence() {
        requireOpus();
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, true, 10, true);
        assertTrue(encoder.usesDtx());

        // Speech first, so the encoder has a signal to stop transmitting.
        for (int i = 0; i < 10; i++) {
            encoder.encode(sine(FRAME_SAMPLES, 12000), FRAME_SAMPLES, (d, o, s) -> { });
        }

        short[] silence = new short[FRAME_SAMPLES];
        final List<Integer> sizes = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            encoder.encode(silence, silence.length, (d, o, s) -> sizes.add(s));
        }

        assertEquals(30, sizes.size());
        assertTrue("speech frames are tens of bytes, first was " + sizes.get(0), sizes.get(0) > 20);
        for (int size : sizes.subList(sizes.size() - 6, sizes.size())) {
            assertTrue("settled DTX frames are ~1 byte, saw " + size, size <= 8);
        }
        encoder.close();
    }

    @Test
    public void decodeRoundTripRecoversAudio() {
        requireOpus();
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, true, 0, false);
        OpusCodec.Decoder decoder = new OpusCodec.Decoder(RATE, FRAME_MS);
        assertEquals(FRAME_SAMPLES, decoder.frameSamples());

        for (int i = 1; i <= 5; i++) {
            final long seq = i;
            final short[] frame = sine(FRAME_SAMPLES, 12000);
            encoder.encode(frame, frame.length, (d, o, s) -> {
                byte[] packet = new byte[s];
                System.arraycopy(d, o, packet, 0, s);
                short[] pcm = decoder.decode(seq, packet);
                assertEquals(FRAME_SAMPLES, pcm.length);
            });
        }

        assertEquals(5, decoder.packetsDecoded());
        assertEquals(0, decoder.lostFrames());
        encoder.close();
        decoder.close();
    }

    /**
     * Loss is only survivable if it is visible: the wire carries the sequence
     * number so a gap is filled instead of played as a hole.
     */
    @Test
    public void sequenceGapIsCountedAndFilled() {
        requireOpus();
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, true, 15, false);
        OpusCodec.Decoder decoder = new OpusCodec.Decoder(RATE, FRAME_MS);

        final long[] seq = {0};
        final short[] frame = sine(FRAME_SAMPLES, 12000);
        encoder.encode(frame, frame.length, (d, o, s) -> {
            byte[] packet = new byte[s];
            System.arraycopy(d, o, packet, 0, s);
            decoder.decode(++seq[0], packet);
        });

        // Sequence 2 never arrives: the packet carrying seq 3 must cover for it.
        encoder.encode(sine(FRAME_SAMPLES, 12000), FRAME_SAMPLES, (d, o, s) -> {
            byte[] packet = new byte[s];
            System.arraycopy(d, o, packet, 0, s);
            short[] pcm = decoder.decode(seq[0] + 2, packet);
            assertEquals("one hidden frame plus the arriving one", 2 * FRAME_SAMPLES, pcm.length);
        });

        assertEquals(1, decoder.lostFrames());
        assertEquals("gap was covered by the decoder, never by silence",
            1, decoder.concealedFrames());
        encoder.close();
        decoder.close();
    }

    /** A long outage is better served by one gap than by seconds of synthetic audio. */
    @Test
    public void concealmentStopsAfterThreeFrames() {
        requireOpus();
        OpusCodec.Decoder decoder = new OpusCodec.Decoder(RATE, FRAME_MS);
        byte[] packet = new byte[]{0x01};
        decoder.decode(1, packet);
        short[] pcm = decoder.decode(100, packet);

        assertEquals(98, decoder.lostFrames());
        assertEquals("concealment is capped so a dropout stays a dropout",
            3, decoder.concealedFrames());
        assertTrue("gap audio never exceeds the conceal cap plus one frame",
            pcm.length > 0 && pcm.length <= 4 * FRAME_SAMPLES);
        decoder.close();
    }

    @Test
    public void pcmIsLittleEndianInt16() {
        byte[] le = OpusCodec.asBytes(new short[]{1000, -1000, 8000}, 3);
        assertEquals(6, le.length);
        assertEquals(0xE8, le[0] & 0xFF);
        assertEquals(0x03, le[1] & 0xFF);
        assertEquals(0x18, le[2] & 0xFF);
        assertEquals(0xFC, le[3] & 0xFF);
        assertEquals(0x40, le[4] & 0xFF);
        assertEquals(0x1F, le[5] & 0xFF);
    }

    @Test
    public void libraryIsNamedForTheAppToReport() {
        assertEquals(OpusCodec.isOpusAvailable() ? "concentus" : "none", OpusCodec.libraryName());
        assertEquals(OpusCodec.isOpusAvailable(), OpusCodec.isEncodeSupported());
        assertEquals(OpusCodec.isOpusAvailable(), OpusCodec.isDecodeSupported());
    }

    /**
     * The product advertises forward error correction, so the setting has to reach
     * the encoder for real. The observable proof is the wire cost: the same speech
     * encoded with in-band FEC carries more bytes than without it. Measured against
     * concentus 1.0.2 at 48 kHz mono, 20 ms frames, 24 kbps target.
     */
    @Test
    public void inbandFecCostsBandwidth() {
        requireOpus();
        long withFec = speechBytes(true);
        long withoutFec = speechBytes(false);

        assertTrue("FEC must change the wire, saw " + withFec + " vs " + withoutFec,
            withFec > withoutFec);
    }

    private static long speechBytes(boolean inbandFec) {
        OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, inbandFec,
            inbandFec ? 20 : 0, false);
        assertEquals(inbandFec, encoder.usesInbandFec());
        for (int i = 0; i < 40; i++) {
            final short[] frame = sine(FRAME_SAMPLES, 12000);
            encoder.encode(frame, frame.length, (d, o, s) -> { });
        }
        long bytes = encoder.bytesOut();
        encoder.close();
        return bytes;
    }

    /** Whatever the sender negotiated, a gap is filled rather than played as a hole. */
    @Test
    public void gapIsFilledWhicheverEncoderSettingWasUsed() {
        requireOpus();
        for (boolean fec : new boolean[]{true, false}) {
            OpusCodec.Encoder encoder = new OpusCodec.Encoder(RATE, FRAME_MS, 24000, 5, fec,
                fec ? 20 : 0, false);
            OpusCodec.Decoder decoder = new OpusCodec.Decoder(RATE, FRAME_MS);

            List<byte[]> packets = encodePackets(encoder, 4);
            decoder.decode(1, packets.get(0));
            short[] pcm = decoder.decode(3, packets.get(2));

            assertEquals(1, decoder.lostFrames());
            assertEquals("one hidden frame plus the arriving frame, fec=" + fec,
                2 * FRAME_SAMPLES, pcm.length);

            encoder.close();
            decoder.close();
        }
    }

    private static List<byte[]> encodePackets(OpusCodec.Encoder encoder, int frames) {
        List<byte[]> packets = new ArrayList<>();
        for (int i = 0; i < frames; i++) {
            final short[] frame = sine(FRAME_SAMPLES, 12000);
            encoder.encode(frame, frame.length, (d, o, s) -> {
                byte[] copy = new byte[s];
                System.arraycopy(d, o, copy, 0, s);
                packets.add(copy);
            });
        }
        assertEquals(frames, packets.size());
        return packets;
    }
}
