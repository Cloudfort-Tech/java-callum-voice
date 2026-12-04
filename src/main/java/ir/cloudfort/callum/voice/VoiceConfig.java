package ir.cloudfort.callum.voice;

/**
 * Configuration for connecting to the voice chat service.
 */
public class VoiceConfig {
    /** Server address (e.g. "callem.cloudfort.ir"). Do NOT include scheme or port. */
    public String server = "";

    /** API key obtained from account registration (vc_live_...). */
    public String apiKey = "";

    /** Unique identifier for this peer / user. */
    public String peerId = "";

    /** Use WSS (TLS) instead of WS. Auto-detected when null. */
    public Boolean useTls = null;

    /** Audio sample rate in Hz (default 48000). */
    public int sampleRate = 48000;

    /** Automatically reconnect on unexpected disconnect (default true). */
    public boolean autoReconnect = true;

    /** Maximum reconnection attempts before giving up (default 5). */
    public int maxReconnectAttempts = 5;

    /** Delay between reconnection attempts in milliseconds (default 2000). */
    public long reconnectDelayMs = 2000;

    /** Enable platform echo cancellation (default true). */
    public boolean echoCancellation = true;

    /** Enable platform noise suppression (default true). */
    public boolean noiseSuppression = true;

    /** Enable platform automatic gain control (default true). */
    public boolean autoGainControl = true;

    /** Speak protocol v2 (Opus, spatial, UDP data plane). Default true. */
    public boolean useProtocolV2 = true;

    /** Prefer the authenticated UDP data plane over the control socket (default true). */
    public boolean enableUdp = true;

    /** Transmit Opus when the room pins it; false keeps PCM inside v2 framing. */
    public boolean useOpus = true;

    /** Encoder frame size in ms — 2.5/5/10/20/40/60 (default 20). */
    public int opusFrameMilliseconds = 20;

    /** Opus target bitrate in bits/s (default 24000). */
    public int opusBitrate = 24000;

    /** Encoder complexity 0-10, -1 leaves the platform default (default 10). */
    public int opusComplexity = 10;

    /** Ask for in-band FEC in every Opus packet (default true). */
    public boolean enableOpusFec = true;

    /** Expected packet loss percent, 0-100 (the libopus range), sizing how much redundancy FEC carries. */
    public int expectedPacketLossPercent = 10;

    /** Discontinuous transmission: skip silence instead of encoding it (default false). */
    public boolean enableOpusDtx = false;

    /** How long to wait for the UDP handshake before falling back to the control socket. */
    public int udpHandshakeTimeoutSeconds = 5;

    /** Gate the microphone before the encoder (default true). */
    public boolean enableNoiseGate = true;

    /** RMS (0-1) at which the gate opens; 0 keeps the adaptive noise floor (default 0.012). */
    public double noiseGateThreshold = 0.012;

    /** How long the gate stays open after speech stops, in ms (default 220). */
    public long noiseGateHangoverMs = 220;

    /** Exchange positions and pan remote peers (default true). */
    public boolean enableSpatialAudio = true;

    /** Full level within this distance (default 1). */
    public float spatialMinDistance = 1f;

    /** Fully attenuated beyond this distance (default 60). */
    public float spatialMaxDistance = 60f;
}
