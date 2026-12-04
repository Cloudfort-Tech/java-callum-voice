package ir.cloudfort.callum.voice;

/**
 * Point-in-time measurements for the running session.
 *
 * <p>Every field here is counted by this client: latency is a measured round
 * trip, the frame and byte counters come from the codec and data plane, and the
 * audio-effect flags report what the device actually attached. A zero means
 * nothing has been measured yet, not that the feature is assumed to work.
 */
public class VoiceStats {
    /** Current connection state. */
    public VoiceClientState state;

    /** Room id, or null while in the lobby. */
    public String room;

    /** Peers this client has heard audio from. */
    public int peers;

    public boolean micEnabled;
    public boolean speakerEnabled;

    /** {@code "udp"} or {@code "websocket"}. */
    public String transport = "websocket";

    /** {@code "opus"} or {@code "pcm16"} as negotiated for the room. */
    public String codec = "pcm16";

    /** Measured round-trip time in microseconds; 0 until the first sample. */
    public long latencyMicros;

    /** Microphone RMS level (0-1) from the noise gate. */
    public double microphoneLevel;

    /** Why v2 did not come up, or null. */
    public String degradedReason;

    /** Whether protocol v2 framing carries this session. */
    public boolean protocolV2;

    /** Audio frames decoded or played this session. */
    public long audioFramesReceived;

    /** Frames missing from peer sequence numbers. */
    public long packetsLost;

    /** Frames reconstructed by Opus packet-loss concealment. */
    public long framesConcealed;

    /** Opus frames encoded from the microphone. */
    public long framesEncoded;

    /** Payload bytes written by the encoder. */
    public long bytesTransmitted;

    /** True when the encoder really carries in-band FEC redundancy. */
    public boolean inbandFec;

    /** True only when the device exposed the processor and it was attached. */
    public boolean echoCancellationApplied;
    public boolean noiseSuppressionApplied;
    public boolean autoGainControlApplied;

    /** Approximate bitrate the encoder is producing, in bits per second. */
    public long measuredBitrateBps(long elapsedMillis) {
        if (elapsedMillis <= 0 || framesEncoded == 0) return 0;
        return bytesTransmitted * 8L * 1000L / elapsedMillis;
    }

    /** Fraction of peer frames lost, once anything has arrived. */
    public double lossRate() {
        long total = audioFramesReceived + packetsLost;
        return total == 0 ? 0 : (double) packetsLost / total;
    }

    @Override
    public String toString() {
        return "VoiceStats{" + transport + "/" + codec
            + ", rttUs=" + latencyMicros
            + ", peers=" + peers
            + ", lost=" + packetsLost
            + ", concealed=" + framesConcealed
            + (degradedReason == null ? "" : ", degraded=" + degradedReason)
            + "}";
    }
}
