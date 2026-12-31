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

    /** Use WSS (TLS) instead of WS. When null: WSS, except for localhost, *.local and bare IPv4/IPv6 addresses. */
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

    /**
     * Which transport carries audio frames. {@link TransportMode#AUTO} (default)
     * keeps the historic behaviour: bind UDP when the relay issues a token,
     * otherwise stay on the WebSocket.
     *
     * <p>This is the one switch the SDKs were asked for. {@link #enableUdp} stays
     * meaningful on top of it: {@code enableUdp == false} forces WEBSOCKET
     * behaviour whatever the mode says (see {@link #effectiveMode}).
     */
    public TransportMode transportMode = TransportMode.AUTO;

    /**
     * Pin the UDP data-plane host, ignoring what the relay advertises. Empty (the
     * default) uses the advertised host.
     *
     * <p>Why this has to exist independently of the token: measured 2026-12-04,
     * the control plane is served through a domain and a reverse proxy
     * ({@code callem.cloudfort.ir}), while UDP only answers on the raw public IP
     * ({@code 194.62.43.188:1111}) — a reverse proxy cannot carry UDP. A client
     * on such a deployment must be able to name the UDP endpoint itself.
     */
    public String udpHostOverride = "";

    /** Port pin for the UDP data plane. 0 (the default) uses the advertised port. */
    public int udpPortOverride = 0;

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

    // ── transport policy ─────────────────────────────────────────────
    //
    // The four predicates below are the whole switch: VoiceChannelV2 and
    // UdpDataChannel ask them instead of re-deriving the rules, so the mode cannot
    // be honoured on one path and forgotten on another. They are static and free
    // of Android types on purpose — the unit tests drive them directly.

    /**
     * Resolve a raw mode against the legacy {@code enableUdp} kill switch. A false
     * {@code enableUdp} means "no UDP socket under any circumstances", so it folds
     * every mode down to {@link TransportMode#WEBSOCKET} rather than contradicting
     * it. A null mode is {@link TransportMode#AUTO}.
     */
    public static TransportMode effectiveMode(TransportMode mode, boolean enableUdp) {
        TransportMode requested = mode == null ? TransportMode.AUTO : mode;
        return enableUdp ? requested : TransportMode.WEBSOCKET;
    }

    /** Whether a UDP socket may be opened at all (AUTO or UDP). */
    public static boolean allowsUdp(TransportMode mode, boolean enableUdp) {
        return effectiveMode(mode, enableUdp) != TransportMode.WEBSOCKET;
    }

    /** Whether UDP is mandatory, i.e. audio must not fall back to the WebSocket. */
    public static boolean requiresUdp(TransportMode mode, boolean enableUdp) {
        return effectiveMode(mode, enableUdp) == TransportMode.UDP;
    }

    /** Whether an audio frame may be handed to the WebSocket data path. */
    public static boolean carriesAudioOverWebSocket(TransportMode mode, boolean enableUdp) {
        return effectiveMode(mode, enableUdp) != TransportMode.UDP;
    }

    /** The UDP host to bind: an override always beats what the relay advertises. */
    public static String resolveUdpHost(String advertisedHost, String hostOverride) {
        if (hostOverride != null && !hostOverride.trim().isEmpty()) return hostOverride.trim();
        return advertisedHost == null ? "" : advertisedHost;
    }

    /** The UDP port to bind: a non-zero override beats what the relay advertises. */
    public static int resolveUdpPort(int advertisedPort, int portOverride) {
        return portOverride > 0 ? portOverride : advertisedPort;
    }

    /** {@link #effectiveMode} for this configuration. */
    public TransportMode effectiveMode() {
        return effectiveMode(transportMode, enableUdp);
    }

    /** {@link #allowsUdp} for this configuration. */
    public boolean allowsUdp() {
        return allowsUdp(transportMode, enableUdp);
    }

    /** {@link #requiresUdp} for this configuration. */
    public boolean requiresUdp() {
        return requiresUdp(transportMode, enableUdp);
    }

    /** {@link #carriesAudioOverWebSocket} for this configuration. */
    public boolean carriesAudioOverWebSocket() {
        return carriesAudioOverWebSocket(transportMode, enableUdp);
    }

    /** {@link #resolveUdpHost} for this configuration. */
    public String resolveUdpHost(String advertisedHost) {
        return resolveUdpHost(advertisedHost, udpHostOverride);
    }

    /** {@link #resolveUdpPort} for this configuration. */
    public int resolveUdpPort(int advertisedPort) {
        return resolveUdpPort(advertisedPort, udpPortOverride);
    }
}
