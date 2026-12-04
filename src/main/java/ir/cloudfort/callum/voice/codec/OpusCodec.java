package ir.cloudfort.callum.voice.codec;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusEncoder;
import io.github.jaredmdobson.concentus.OpusSignal;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Opus through Concentus, the pure Java libopus port (the same upstream project
 * the .NET and Unity SDKs encode with).
 *
 * <p>Android's own {@code MediaCodec} does expose {@code audio/opus}, but it is
 * the wrong tool for this: AOSP's encoder hard-codes {@code OPUS_SET_DTX(0)} and
 * never calls {@code OPUS_SET_INBAND_FEC}, so in-band forward error correction
 * and discontinuous transmission cannot be requested through it at all, and the
 * encoder is only documented as available from Android 10 while this SDK supports
 * API 23. Concentus has no native library, so the codec behaves identically on
 * every device and every frame size, and the FEC/DTX/loss settings in
 * {@link ir.cloudfort.callum.voice.VoiceConfig} reach the encoder for real.
 *
 * <p>Measured on 2026-12-04 against concentus 1.0.2, 48 kHz mono, 20 ms frames,
 * 24 kbps target with in-band FEC: 85 bytes per speech frame (~34 kbps),
 * FULLBAND decode, 1-byte frames once DTX settles on silence.
 */
public final class OpusCodec {
    /** An Opus packet never exceeds this on the wire. */
    public static final int MAX_PACKET_BYTES = 1275;

    /** libopus convention: a decode call may return up to 120 ms of audio. */
    static final int MAX_FRAME_SAMPLES = 5760;

    /** Concealing many lost frames in a row sounds worse than one gap. */
    static final int MAX_CONCEAL_FRAMES = 3;

    private static final int[] VALID_FRAME_MS = {2, 3, 5, 10, 20, 40, 60};

    private static volatile Boolean libraryPresent;

    private OpusCodec() {
    }

    /**
     * Whether the codec is on the classpath. An app that strips the dependency
     * gets PCM inside v2 framing plus a degraded event, not a crash.
     */
    public static boolean isOpusAvailable() {
        Boolean present = libraryPresent;
        if (present != null) return present;

        try {
            Class.forName("io.github.jaredmdobson.concentus.OpusEncoder");
            libraryPresent = true;
        } catch (Throwable t) {
            libraryPresent = false;
        }
        return libraryPresent;
    }

    public static boolean isEncodeSupported() {
        return isOpusAvailable();
    }

    public static boolean isDecodeSupported() {
        return isOpusAvailable();
    }

    /** What the negotiated codec will actually be, for stats and for the app. */
    public static String libraryName() {
        return isOpusAvailable() ? "concentus" : "none";
    }

    /** Opus frame sizes the codec accepts, in milliseconds. */
    public static boolean isValidFrameMilliseconds(int frameMs) {
        for (int candidate : VALID_FRAME_MS) {
            if (candidate == frameMs) return true;
        }
        return false;
    }

    /** @param size bytes of the encoded packet */
    public interface PacketSink {
        void onPacket(byte[] data, int offset, int size);
    }

    /**
     * Turns microphone PCM into Opus packets with in-band FEC. Capture callbacks
     * are not guaranteed to land on a frame boundary, so PCM is accumulated and
     * emitted in exact frame-sized slices.
     */
    public static final class Encoder implements AutoCloseable {
        private final OpusEncoder encoder;
        private final int frameSamples;
        private final short[] pending;
        private final byte[] packet = new byte[MAX_PACKET_BYTES];
        private int pendingCount;
        private long framesEncoded;
        private long bytesOut;
        private long failures;

        public Encoder(int sampleRate, int frameMilliseconds, int bitrateBitsPerSecond, int complexity,
                       boolean inbandFec, int expectedPacketLossPercent, boolean dtx) {
            if (!isOpusAvailable()) throw new IllegalStateException("concentus is not on the classpath");
            if (!isValidFrameMilliseconds(frameMilliseconds)) {
                throw new IllegalArgumentException("opus frame size must be one of 2/3/5/10/20/40/60 ms");
            }

            try {
                // VOIP application plus the voice signal type is what enables the
                // speech-optimised mode and makes in-band FEC meaningful.
                encoder = new OpusEncoder(sampleRate, 1, OpusApplication.OPUS_APPLICATION_VOIP);
            } catch (Exception e) {
                throw new IllegalStateException("opus encoder unavailable: " + e.getMessage(), e);
            }

            encoder.setBitrate(Math.max(6000, bitrateBitsPerSecond));
            encoder.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE);
            if (complexity >= 0) encoder.setComplexity(Math.min(10, complexity));
            encoder.setUseInbandFEC(inbandFec);
            // The loss figure sizes how much redundancy FEC carries. libopus takes
            // a percentage (0-100), so the value is clamped to that range rather
            // than passed through unchecked.
            encoder.setPacketLossPercent(Math.max(0, Math.min(100, expectedPacketLossPercent)));
            // DTX only takes effect while the bitrate is allowed to vary.
            encoder.setUseVBR(true);
            encoder.setUseDTX(dtx);

            frameSamples = sampleRate * frameMilliseconds / 1000;
            pending = new short[frameSamples];
        }

        public int frameSamples() {
            return frameSamples;
        }

        public void encode(short[] pcm, int samples, PacketSink sink) {
            int offset = 0;
            while (offset < samples) {
                int take = Math.min(frameSamples - pendingCount, samples - offset);
                System.arraycopy(pcm, offset, pending, pendingCount, take);
                pendingCount += take;
                offset += take;

                if (pendingCount < frameSamples) return;
                pendingCount = 0;
                encodeFrame(sink);
            }
        }

        private void encodeFrame(PacketSink sink) {
            try {
                int size = encoder.encode(pending, 0, frameSamples, packet, 0, packet.length);
                if (size > 0) {
                    framesEncoded++;
                    bytesOut += size;
                    sink.onPacket(packet, 0, size);
                }
            } catch (Exception e) {
                // A frame that will not encode is dropped, not fatal: the peer
                // hears one concealed gap instead of losing the session.
                failures++;
            }
        }

        public long framesEncoded() {
            return framesEncoded;
        }

        public long bytesOut() {
            return bytesOut;
        }

        public long failures() {
            return failures;
        }

        /** In-band FEC bytes ride along with every packet, so the wire cost is real. */
        public boolean usesInbandFec() {
            return encoder.getUseInbandFEC();
        }

        public int packetLossPercent() {
            return encoder.getPacketLossPercent();
        }

        public boolean usesDtx() {
            return encoder.getUseDTX();
        }

        @Override
        public void close() {
            encoder.resetState();
        }
    }

    /**
     * Turns Opus packets back into PCM. Packets arrive with the wire sequence
     * number, so a gap is visible: the missing frames are concealed from the
     * FEC redundancy the encoder carried, instead of played as a hole.
     */
    public static final class Decoder implements AutoCloseable {
        private final OpusDecoder decoder;
        private final int frameSamples;
        private final short[] out = new short[MAX_FRAME_SAMPLES];
        private final short[] concealBuf;
        private long lastSeq = -1;
        private long packetsDecoded;
        private long lostFrames;
        private long concealedFrames;
        private long failures;

        public Decoder(int sampleRate, int frameMilliseconds) {
            if (!isOpusAvailable()) throw new IllegalStateException("concentus is not on the classpath");

            try {
                decoder = new OpusDecoder(sampleRate, 1);
            } catch (Exception e) {
                throw new IllegalStateException("opus decoder unavailable: " + e.getMessage(), e);
            }
            frameSamples = sampleRate * frameMilliseconds / 1000;
            concealBuf = new short[frameSamples];
        }

        /** @return decoded PCM, one frame per packet plus any concealed frames. */
        public short[] decode(long seq, byte[] packet) {
            java.util.List<short[]> pieces = new java.util.ArrayList<>(3);

            if (lastSeq >= 0 && seq > lastSeq + 1) {
                long lost = seq - lastSeq - 1;
                lostFrames += lost;
                long gap = Math.min(lost, MAX_CONCEAL_FRAMES);
                for (long i = 0; i < gap; i++) {
                    // libopus pattern: decoding the packet that just arrived with the
                    // FEC flag set rebuilds the frame before it from the redundancy the
                    // encoder carried, which is real audio rather than a synthesised
                    // bridge. Only the first lost frame can be recovered this way; the
                    // rest are concealed.
                    short[] recovered = i == 0 ? decodeFec(packet) : new short[0];
                    pieces.add(recovered.length > 0 ? recovered : conceal());
                }
            }
            lastSeq = seq;

            try {
                int count = decoder.decode(packet, 0, packet.length, out, 0, out.length, false);
                if (count > 0) {
                    packetsDecoded++;
                    pieces.add(copy(out, count));
                }
            } catch (Exception e) {
                failures++;
            }

            return flatten(pieces);
        }

        /** Ask the arriving packet for the previous frame's in-band FEC redundancy. */
        private short[] decodeFec(byte[] packet) {
            try {
                int count = decoder.decode(packet, 0, packet.length, out, 0, frameSamples, true);
                if (count > 0) {
                    concealedFrames++;
                    return copy(out, count);
                }
            } catch (Exception e) {
                // The packet carried no usable redundancy: the caller conceals
                // instead. Not a decoder failure.
            }
            return new short[0];
        }

        private short[] conceal() {
            try {
                // Measured against concentus 1.0.2: with no packet the decoder
                // returns exactly as many samples as this argument asks for, so it
                // has to be one frame. Passing the output capacity instead (5760)
                // injects 120 ms of synthetic audio for every lost 20 ms frame.
                int count = decoder.decode(null, 0, 0, concealBuf, 0, frameSamples, true);
                if (count > 0) {
                    concealedFrames++;
                    return copy(concealBuf, count);
                }
            } catch (Exception e) {
                failures++;
            }
            return new short[0];
        }

        static short[] copy(short[] source, int count) {
            short[] piece = new short[count];
            System.arraycopy(source, 0, piece, 0, count);
            return piece;
        }

        static short[] flatten(java.util.List<short[]> pieces) {
            if (pieces.isEmpty()) return new short[0];
            if (pieces.size() == 1) return pieces.get(0);

            int total = 0;
            for (short[] piece : pieces) total += piece.length;
            short[] merged = new short[total];
            int at = 0;
            for (short[] piece : pieces) {
                System.arraycopy(piece, 0, merged, at, piece.length);
                at += piece.length;
            }
            return merged;
        }

        public long lostFrames() {
            return lostFrames;
        }

        /**
         * Frames generated for packets that never arrived. The first frame of a gap
         * is taken from the arriving packet through the decoder's FEC path, the rest
         * by plain concealment; the codec does not report which, so the two are
         * counted together rather than claimed separately.
         */
        public long concealedFrames() {
            return concealedFrames;
        }

        public long packetsDecoded() {
            return packetsDecoded;
        }

        public long failures() {
            return failures;
        }

        public int frameSamples() {
            return frameSamples;
        }

        @Override
        public void close() {
            decoder.resetState();
        }
    }

    public static byte[] asBytes(short[] samples, int count) {
        byte[] out = new byte[count * 2];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples, 0, count);
        return out;
    }
}
