package ir.cloudfort.callum.voice;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import ir.cloudfort.callum.voice.audio.SpatialField;

/**
 * Cross-platform voice-chat client.
 * Connects to the Go voice service over WebSocket, captures microphone audio
 * via AudioEngine, and plays back remote peer audio.
 */
public class VoiceClient {
    /** Relay host the docs advertise. */
    public static final String DEFAULT_SERVER = "callem.cloudfort.ir";

    private static final int SPEAKING_THRESHOLD_CHECK_MS = 80;
    private static final double SPEAKING_RMS_THRESHOLD = 0.012;
    private static final int PEER_RING_CAPACITY = 96000; // ~2s at 48 kHz
    private static final long PING_INTERVAL_MS = 20_000;
    private static final long LATENCY_PROBE_FIRST_MS = 1500;
    private static final long LATENCY_PROBE_INTERVAL_MS = 5000;

    private final VoiceConfig config;
    private final AudioEngine audio;
    private final List<VoiceEventListener> listeners = new CopyOnWriteArrayList<>();
    private final CallbackThread mainHandler;

    /** Where listeners are called and reconnects are timed: the main looper in an app. */
    interface CallbackThread {
        void post(Runnable task);

        void postDelayed(Runnable task, long delayMs);

        void removeCallbacks(Runnable task);
    }

    private static final class MainThread implements CallbackThread {
        private final Handler handler = new Handler(Looper.getMainLooper());

        @Override
        public void post(Runnable task) {
            handler.post(task);
        }

        @Override
        public void postDelayed(Runnable task, long delayMs) {
            handler.postDelayed(task, delayMs);
        }

        @Override
        public void removeCallbacks(Runnable task) {
            handler.removeCallbacks(task);
        }
    }

    private final Runnable reconnectTask = this::openSocket;

    /**
     * Counts connections. A callback carrying an older number belongs to a socket
     * that was already given up on and must not touch the current one.
     */
    private volatile int connectionId;
    /** False once the app disconnected or the relay refused the key: do not retry. */
    private volatile boolean mayReconnect;

    private OkHttpClient httpClient;
    private volatile WebSocket webSocket;
    private volatile VoiceClientState state = VoiceClientState.DISCONNECTED;
    private volatile String currentRoom;
    private volatile boolean micEnabled;
    // The Android engine routes a fresh AudioTrack to the loudspeaker unless the host asks for
    // the earpiece, so the client starts in that state: a false default made isSpeakerEnabled()
    // report the earpiece while audio was actually coming out of the speaker, and the first
    // toggleSpeaker() tap changed nothing the user could hear.
    private boolean speakerEnabled = true;
    private int reconnectAttempts;
    private String prevRoom;
    private boolean prevMicEnabled;

    private final ConcurrentHashMap<String, PeerState> peers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, float[]> peerPositions = new ConcurrentHashMap<>();
    private Timer speakingTimer;
    private Timer latencyTimer;
    private VoiceChannelV2 channel;
    private volatile String degradedReason;
    private volatile String lastCodec;
    private volatile long lastLatencyMicros;

    /**
     * The documented one-argument form:
     *
     * <pre>{@code
     * VoiceClient client = new VoiceClient("vc_live_YOUR_API_KEY");
     * client.joinRoom("game-lobby");
     * }</pre>
     *
     * Defaults to the hosted relay, the Android {@link AudioEngine}, a generated
     * peer id and protocol v2. Pass a {@link VoiceConfig} instead when the peer
     * id must be stable across reconnects, because the generated one is not.
     */
    public VoiceClient(@NonNull String apiKey) {
        this(defaultConfig(apiKey), new AudioEngine());
    }

    /**
     * The documented one-argument form plus the transport switch, for apps that
     * asked for "a different object construction" instead of hunting a setter:
     *
     * <pre>{@code
     * // TCP/WebSocket data plane only, never a UDP socket
     * VoiceClient client = new VoiceClient("vc_live_YOUR_API_KEY", TransportMode.WEBSOCKET);
     *
     * // UDP required: no WebSocket audio carry, failure is an error
     * VoiceClient strict = new VoiceClient("vc_live_YOUR_API_KEY", TransportMode.UDP);
     * }</pre>
     *
     * Everything else is the default config (hosted relay, v2, generated peer id).
     * See {@link #setTransportMode} for when the choice takes effect.
     */
    public VoiceClient(@NonNull String apiKey, @NonNull TransportMode mode) {
        this(defaultConfig(apiKey, mode), new AudioEngine());
    }

    /** Configuration behind the one-argument constructor. */
    public static VoiceConfig defaultConfig(String apiKey) {
        return defaultConfig(apiKey, TransportMode.AUTO);
    }

    /**
     * Defaults with the transport mode pinned. {@link TransportMode#AUTO} (the SDK
     * default) binds UDP when the relay issues a token and silently keeps the
     * WebSocket plane otherwise.
     */
    public static VoiceConfig defaultConfig(String apiKey, TransportMode mode) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new IllegalArgumentException("Callum API key is required (vc_live_...).");
        }
        VoiceConfig config = new VoiceConfig();
        config.server = DEFAULT_SERVER;
        config.apiKey = apiKey.trim();
        config.peerId = "android-" + UUID.randomUUID().toString().replace("-", "");
        config.transportMode = mode == null ? TransportMode.AUTO : mode;
        return config;
    }

    public VoiceClient(@NonNull VoiceConfig config, @NonNull AudioEngine audio) {
        this(config, audio, new MainThread());
    }

    VoiceClient(@NonNull VoiceConfig config, @NonNull AudioEngine audio, @NonNull CallbackThread callbacks) {
        this.mainHandler = callbacks;
        this.config = config;
        this.audio = audio;

        audio.setAudioCapturedListener(this::onAudioCaptured);
        audio.setErrorListener(msg -> raiseError(new Exception(msg)));

        // The site promises echo cancellation, noise suppression and gain control.
        // Those are platform processors on Android, so the config has to actually
        // reach the audio session instead of sitting unread.
        audio.setPlatformEffects(config.echoCancellation, config.noiseSuppression, config.autoGainControl);

        if (config.useProtocolV2) attachChannel();
    }

    /** Create and hook up the v2 data plane (Opus + authenticated UDP + spatial). */
    private void attachChannel() {
        if (channel != null) return;

        VoiceChannelV2 next = new VoiceChannelV2(config, new VoiceChannelV2.Control() {
            @Override
            public void sendText(String json) {
                VoiceClient.this.sendText(json);
            }

            @Override
            public void sendBinary(byte[] data) {
                VoiceClient.this.sendBinary(data);
            }
        }, new VoiceChannelV2.Listener() {
            @Override
            public void onPcmReady(String peerId, short[] samples) {
                handlePeerAudio(peerId, samples);
            }

            @Override
            public void onPeerPosition(String peerId, float x, float y, float z) {
                onPeerPositionChanged(peerId, x, y, z);
            }

            @Override
            public void onDegraded(String reason) {
                notifyTransportDegraded(reason);
            }

            @Override
            public void onCodecConfigured(String codec) {
                reportCodec(codec);
            }

            @Override
            public void onTransportFailed(String reason) {
                // TransportMode.UDP: required plane, so this is an error and not a
                // degradation note. Apps must not have to poll getTransport() to
                // notice that UDP never came up.
                degradedReason = reason;
                raiseError(new Exception(reason));
            }

            @Override
            public void onPeersListed(String[] peerIds) {
                for (String peerId : peerIds) {
                    if (!peers.containsKey(peerId)) {
                        peers.put(peerId, new PeerState(peerId));
                        notifyPeerJoined(peerId);
                    }
                }
            }
        });

        channel = next;
    }

    public void addListener(VoiceEventListener listener) {
        listeners.add(listener);
    }

    public void removeListener(VoiceEventListener listener) {
        listeners.remove(listener);
    }

    public VoiceClientState getState() {
        return state;
    }

    public boolean isConnected() {
        return isLive();
    }

    /** RECONNECTING comes after IN_ROOM in the enum but has no usable connection. */
    private boolean isLive() {
        VoiceClientState now = state;
        return now == VoiceClientState.CONNECTED || now == VoiceClientState.IN_ROOM;
    }

    public boolean isInRoom() {
        return state == VoiceClientState.IN_ROOM;
    }

    public boolean isMicEnabled() {
        return micEnabled;
    }

    public boolean isSpeakerEnabled() {
        return speakerEnabled;
    }

    public String getCurrentRoom() {
        return currentRoom;
    }

    public Collection<String> getPeers() {
        return Collections.unmodifiableCollection(peers.keySet());
    }

    public void connect() {
        if (isLive() || state == VoiceClientState.CONNECTING) return;

        // Called while a reconnect is waiting, this simply runs it now.
        mainHandler.removeCallbacks(reconnectTask);
        if (state != VoiceClientState.RECONNECTING) reconnectAttempts = 0;
        mayReconnect = true;
        openSocket();
    }

    private synchronized void openSocket() {
        if (!mayReconnect || isLive()) return;
        final int id = ++connectionId;

        // A retry stays RECONNECTING until it succeeds or the attempts run out.
        if (state != VoiceClientState.RECONNECTING) setState(VoiceClientState.CONNECTING);

        if (channel == null && config.useProtocolV2) attachChannel();

        String scheme = resolveScheme();
        String encodedPeerId;
        String encodedApiKey;
        try {
            encodedPeerId = java.net.URLEncoder.encode(config.peerId, "UTF-8");
            encodedApiKey = java.net.URLEncoder.encode(config.apiKey, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new RuntimeException(e); // UTF-8 is always supported
        }
        String url = scheme + "://" + config.server + "/ws"
            + "?room=__lobby__"
            + "&peer=" + encodedPeerId
            + "&api_key=" + encodedApiKey
            + (channel != null ? channel.queryParams() : "");

        httpClient = new OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            // Without pings a connection lost to a network change looks open for minutes.
            .pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
            .build();

        Request request = new Request.Builder()
            .url(url)
            .build();

        webSocket = httpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(@NonNull WebSocket ws, @NonNull Response response) {
                if (id != connectionId) {
                    ws.cancel();
                    return;
                }
                // The field is assigned after newWebSocket returns, which can be later than this.
                webSocket = ws;
                setState(VoiceClientState.CONNECTED);
                reconnectAttempts = 0;
                notifyConnected();

                if (prevRoom != null) {
                    String room = prevRoom;
                    boolean restoreMic = prevMicEnabled;
                    prevRoom = null;
                    prevMicEnabled = false;
                    try {
                        joinRoom(room);
                        if (restoreMic) {
                            enableMic();
                        }
                    } catch (Exception e) {
                        raiseError(e);
                    }
                }
            }

            @Override
            public void onMessage(@NonNull WebSocket ws, @NonNull String text) {
                if (id != connectionId) return;
                handleTextMessage(text);
            }

            @Override
            public void onMessage(@NonNull WebSocket ws, @NonNull okio.ByteString bytes) {
                if (id != connectionId) return;
                handleBinaryMessage(bytes.toByteArray());
            }

            @Override
            public void onClosing(@NonNull WebSocket ws, int code, @NonNull String reason) {
                if (id != connectionId) return;
                handleClose(code, reason);
                // OkHttp only reports onClosed once both sides closed, so a close that
                // the relay starts has to be acted on here.
                handleDisconnect(id);
            }

            @Override
            public void onClosed(@NonNull WebSocket ws, int code, @NonNull String reason) {
                handleDisconnect(id);
            }

            @Override
            public void onFailure(@NonNull WebSocket ws, @NonNull Throwable t, Response response) {
                if (id != connectionId) return;
                if (response != null && (response.code() == 401 || response.code() == 403)) {
                    mayReconnect = false;
                    notifyAuthFailed("Authentication failed (HTTP " + response.code() + ")");
                }
                raiseError(new Exception("WebSocket failure: " + t.getMessage()));
                handleDisconnect(id);
            }
        });
    }

    public void disconnect() {
        mayReconnect = false;
        mainHandler.removeCallbacks(reconnectTask);
        prevRoom = null;
        prevMicEnabled = false;
        cleanup();
        setState(VoiceClientState.DISCONNECTED);
        notifyDisconnected();
    }

    public void joinRoom(String roomId) {
        if (!isLive()) {
            throw new IllegalStateException("Not connected");
        }

        if (currentRoom != null) {
            // The join itself moves this peer on the relay, so no separate leave is sent.
            exitRoom(false);
        }

        audio.startPlayback();

        if (channel != null) {
            channel.setRoom(roomId);
            channel.clearPeers();
        }
        peerPositions.clear();

        try {
            JSONObject joinObj = new JSONObject();
            joinObj.put("type", "join");
            joinObj.put("room", roomId);
            joinObj.put("peer", config.peerId);
            joinObj.put("sampleRate", audio.getSampleRate());
            if (channel != null) {
                joinObj.put("proto", 2);
                joinObj.put("codec", config.useOpus ? "opus" : "pcm16");
                joinObj.put("frame_ms", config.opusFrameMilliseconds);
                joinObj.put("spatial", config.enableSpatialAudio);
            }
            sendText(joinObj.toString());
        } catch (Exception e) {
            raiseError(e);
        }

        // Declares v2 intent so the relay pins the room codec and issues a UDP
        // token, even for a server that accepts the join without them.
        if (channel != null) channel.announce();

        currentRoom = roomId;
        setState(VoiceClientState.IN_ROOM);

        speakingTimer = new Timer();
        speakingTimer.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                checkSpeaking();
            }
        }, 0, SPEAKING_THRESHOLD_CHECK_MS);

        // The advertised latency has to come from a measured round trip, so the
        // probe runs on a timer instead of only when an app remembers to ask.
        if (channel != null) {
            latencyTimer = new Timer();
            latencyTimer.scheduleAtFixedRate(new TimerTask() {
                @Override
                public void run() {
                    if (channel == null) return;
                    reportLatency();
                    // A data plane that came up after a failure is no longer degraded.
                    if (channel.hasUdp()) degradedReason = null;
                    channel.measureLatency();
                }
            }, LATENCY_PROBE_FIRST_MS, LATENCY_PROBE_INTERVAL_MS);
        }

        notifyRoomJoined(roomId);
    }

    public void leaveRoom() {
        exitRoom(true);
    }

    private void exitRoom(boolean tellRelay) {
        if (currentRoom == null) return;
        // Otherwise the relay keeps the seat and goes on sending the room's audio.
        if (tellRelay) sendText("{\"type\":\"leave\"}");

        stopMic();
        if (speakingTimer != null) {
            speakingTimer.cancel();
            speakingTimer = null;
        }
        if (latencyTimer != null) {
            latencyTimer.cancel();
            latencyTimer = null;
        }

        String room = currentRoom;

        List<String> peerIdsCopy = new ArrayList<>(peers.keySet());
        peers.clear();
        peerPositions.clear();
        for (String peerId : peerIdsCopy) {
            notifyPeerLeft(peerId);
        }

        if (channel != null) {
            channel.clearPeers();
            channel.deactivate();
            channel.setRoom("");
        }

        audio.clearPeers();
        audio.stopPlayback();

        currentRoom = null;
        setState(VoiceClientState.CONNECTED);
        notifyRoomLeft(room);
    }

    public void enableMic() {
        if (micEnabled) return;
        if (state != VoiceClientState.IN_ROOM) {
            throw new IllegalStateException("Must be in a room to enable mic");
        }

        audio.startCapture();
        micEnabled = true;
        notifyMicEnabled();
    }

    public void disableMic() {
        if (!micEnabled) return;
        audio.stopCapture();
        micEnabled = false;
        notifyMicDisabled();
    }

    public boolean toggleMic() {
        if (micEnabled) {
            disableMic();
            return false;
        } else {
            enableMic();
            return true;
        }
    }

    public void enableSpeaker() {
        if (speakerEnabled) return;
        speakerEnabled = true;
        audio.setSpeakerphoneOn(true);
        notifySpeakerEnabled();
    }

    public void disableSpeaker() {
        if (!speakerEnabled) return;
        speakerEnabled = false;
        audio.setSpeakerphoneOn(false);
        notifySpeakerDisabled();
    }

    public boolean toggleSpeaker() {
        if (speakerEnabled) {
            disableSpeaker();
            return false;
        } else {
            enableSpeaker();
            return true;
        }
    }

    public boolean isPeerSpeaking(String peerId) {
        PeerState peer = peers.get(peerId);
        return peer != null && peer.isSpeaking;
    }

    // ────────────────────────────────────────────────────────────
    // v2 surface: transport, codec, latency, spatial field
    // ────────────────────────────────────────────────────────────

    /** {@code "udp"} when the authenticated data plane is up, otherwise {@code "websocket"}. */
    public String getTransport() {
        return channel == null ? "websocket" : channel.transportName();
    }

    /** True when voice travels over UDP rather than the control connection. */
    public boolean isUsingUdp() {
        return channel != null && channel.hasUdp();
    }

    // ── transport selection ──────────────────────────────────────────
    //
    // One switch for the audio data plane, mirrored by every Callum SDK. These
    // write the config the next join reads; they never touch a live socket, so
    // calling them mid-call cannot drop a frame. Rejoin (or reconnect) to apply.

    /** The configured mode, i.e. what the next join will run under. */
    @NonNull
    public TransportMode getTransportMode() {
        return config.transportMode == null ? TransportMode.AUTO : config.transportMode;
    }

    /**
     * Pick the data-plane transport: {@link TransportMode#AUTO} (default) binds UDP
     * on a token and silently stays on the WebSocket otherwise,
     * {@link TransportMode#WEBSOCKET} never opens a UDP socket,
     * {@link TransportMode#UDP} requires UDP and reports a failure loudly instead
     * of degrading.
     *
     * <p>Applies on the next {@link #joinRoom(String)}; a live session keeps the
     * mode it joined with, so this never tears anything down by itself.
     */
    public void setTransportMode(@NonNull TransportMode mode) {
        if (mode == null) throw new IllegalArgumentException("TransportMode is required (use AUTO for the default).");
        config.transportMode = mode;
    }

    /** The pinned UDP host, or the empty string when the relay advertisement is used. */
    public String getUdpHostOverride() {
        return config.udpHostOverride;
    }

    /** The pinned UDP port, or 0 when the relay advertisement is used. */
    public int getUdpPortOverride() {
        return config.udpPortOverride;
    }

    /**
     * Pin the UDP endpoint independently of what the relay advertises; empty host or
     * a non-positive port leaves that half of the advertisement alone.
     *
     * <p>This exists because the deployment splits in two: measured 2026-12-04, the
     * control plane answers behind {@code callem.cloudfort.ir} (a domain in front of
     * a reverse proxy) while UDP only answers on the raw public IP
     * {@code 194.62.43.188:1111} — a reverse proxy carries no UDP, so a client that
     * trusts the advertised name alone never reaches the data plane.
     *
     * <p>Applies on the next bind, i.e. the next {@link #joinRoom(String)}.
     */
    public void setUdpEndpointOverride(String host, int port) {
        config.udpHostOverride = host == null ? "" : host.trim();
        config.udpPortOverride = port > 0 ? port : 0;
    }

    /** Back to the relay's own advertisement for both host and port. */
    public void clearUdpEndpointOverride() {
        config.udpHostOverride = "";
        config.udpPortOverride = 0;
    }

    /**
     * True when UDP is mandatory for the next join. In that state
     * {@link #getTransport()} can still read {@code "websocket"} — the control plane
     * is always WebSocket — while audio frames are dropped rather than carried.
     */
    public boolean isUdpRequired() {
        return VoiceConfig.requiresUdp(getTransportMode(), config.enableUdp);
    }

    /** {@code "opus"} once the room codec is negotiated, otherwise {@code "pcm16"}. */
    public String getAudioCodec() {
        return channel == null ? "pcm16" : channel.codecName();
    }

    /** Last measured round-trip time in microseconds, or 0 before the first sample. */
    public long getLatencyMicros() {
        return channel == null ? 0 : channel.latencyNanos() / 1000L;
    }

    /** Last measured round-trip time in milliseconds. */
    public double getLatencyMs() {
        return getLatencyMicros() / 1000.0;
    }

    /** Current microphone level (RMS, 0-1) as the noise gate measured it. */
    public double getMicrophoneLevel() {
        return channel == null ? 0 : channel.gate().getLastLevel();
    }

    /** Why v2 did not come up (or dropped), or null while the data plane is healthy. */
    public String getDegradedReason() {
        return degradedReason;
    }

    /** Force the noise gate open or closed at runtime. */
    public void setNoiseGateEnabled(boolean enabled) {
        if (channel != null) channel.gate().setEnabled(enabled);
    }

    /**
     * Publish where the local listener is. Remote peers are panned against this
     * position, which is what turns the room into a spatial field.
     *
     * @return false when protocol v2 is off or the session is not in a room.
     */
    public boolean setPosition(float x, float y, float z) {
        return setPosition(x, y, z, 1f);
    }

    public boolean setPosition(float x, float y, float z, float gain) {
        if (channel == null || !channel.isActive()) return false;
        channel.publishPosition(x, y, z, gain);
        return true;
    }

    /** Which way the listener is facing, in radians, for azimuth-only panning. */
    public void setListenerYaw(float radians) {
        if (channel != null) channel.field().setYawRadians(radians);
    }

    /** Per-peer left/right gains for a source position in the local field. */
    public SpatialField.SpatialGains gainsFor(float x, float y, float z, float sourceGain) {
        return channel == null ? null : channel.gainsFor(x, y, z, sourceGain);
    }

    /** Ask the relay for a fresh round-trip sample; the result arrives on onLatencyMeasured. */
    public void measureLatency() {
        if (channel != null) channel.measureLatency();
    }

    /** Point-in-time counters, all measured by this client rather than estimated. */
    public VoiceStats getStats() {
        VoiceStats stats = new VoiceStats();
        stats.state = state;
        stats.room = currentRoom;
        stats.peers = peers.size();
        stats.micEnabled = micEnabled;
        stats.speakerEnabled = speakerEnabled;
        stats.transport = getTransport();
        stats.codec = getAudioCodec();
        stats.latencyMicros = getLatencyMicros();
        stats.microphoneLevel = getMicrophoneLevel();
        stats.degradedReason = degradedReason;
        stats.protocolV2 = channel != null && channel.isActive();
        if (channel != null) {
            stats.audioFramesReceived = channel.audioFramesReceived();
            stats.packetsLost = channel.packetsLost();
            stats.framesConcealed = channel.concealedFrames();
            stats.framesEncoded = channel.framesEncoded();
            stats.bytesTransmitted = channel.bytesOut();
            stats.inbandFec = channel.usingInbandFec();
        }
        stats.echoCancellationApplied = audio.isEchoCancellationApplied();
        stats.noiseSuppressionApplied = audio.isNoiseSuppressionApplied();
        stats.autoGainControlApplied = audio.isAutoGainControlApplied();
        return stats;
    }

    private void reportCodec(String codec) {
        if (codec == null || codec.equals(lastCodec)) return;
        lastCodec = codec;
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onCodecChanged(codec);
            }
        });
    }

    private void reportLatency() {
        long micros = getLatencyMicros();
        if (micros == 0 || micros == lastLatencyMicros) return;
        lastLatencyMicros = micros;
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onLatencyMeasured(micros);
            }
        });
    }

    private void notifyTransportDegraded(String reason) {
        degradedReason = reason;
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onTransportDegraded(reason);
            }
        });
    }

    private void notifyPeerMoved(String peerId, float x, float y, float z) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onPeerMoved(peerId, x, y, z);
            }
        });
    }

    public void dispose() {
        mayReconnect = false;
        mainHandler.removeCallbacks(reconnectTask);
        cleanup();

        if (channel != null) {
            channel.dispose();
            channel = null;
        }
        audio.setAudioCapturedListener(null);
    }

    /**
     * The relay refused a join (room full, room limit of the plan). The client is
     * already "in" that room locally, so undo it instead of leaving the app in a
     * silent room. Returns false for every other message.
     */
    private boolean handleJoinRefused(String text) {
        if (!text.contains("\"error\"")) return false;
        try {
            JSONObject msg = new JSONObject(text);
            if (!"error".equals(msg.optString("type")) || !"join".equals(msg.optString("request"))) return false;
            String room = msg.optString("room");
            if (room.equals(currentRoom)) {
                // The peer may still hold its previous seat on the relay; give that up too.
                exitRoom(true);
            }
            raiseError(new Exception("Could not join room '" + room + "': " + msg.optString("error", "refused")));
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void handleTextMessage(String text) {
        if (handleJoinRefused(text)) return;

        // The v2 channel owns its own control messages (udp_token, hello_ack,
        // pong, error); anything else is the app's business.
        if (channel != null && channel.onControlText(text)) return;

        // A server that predates v2 reports failures as plain text. Surface the
        // reason instead of dropping the fact that the upgrade never happened.
        try {
            JSONObject msg = new JSONObject(text);
            if ("error".equals(msg.optString("type"))) {
                notifyTransportDegraded(msg.optString("error", "server error"));
            }
        } catch (Exception ignored) {
            // Non-JSON text is nothing this client consumes.
        }
    }

    private void handleBinaryMessage(byte[] data) {
        // v2 frames carry the 0xCF envelope; a v1 relay sends headerless PCM.
        if (channel != null && channel.tryHandleBinary(data)) return;
        if (data.length < 4) return;

        int roomLen = data[0] & 0xFF;
        if (data.length < 2 + roomLen) return;

        int peerLen = data[1 + roomLen] & 0xFF;
        if (data.length < 2 + roomLen + peerLen) return;

        String peerId = new String(data, 2 + roomLen, peerLen, StandardCharsets.UTF_8);
        if (peerId.equals(config.peerId)) return;

        int audioOffset = 2 + roomLen + peerLen;
        int audioLen = data.length - audioOffset;
        if (audioLen == 0) return;

        int sampleCount = audioLen / 2;
        short[] samples = new short[sampleCount];
        ByteBuffer.wrap(data, audioOffset, audioLen).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);

        handlePeerAudio(peerId, samples);
    }

    private void handlePeerAudio(String peerId, short[] samples) {
        if (!peers.containsKey(peerId)) {
            peers.put(peerId, new PeerState(peerId));
            notifyPeerJoined(peerId);
        }

        audio.enqueuePeerAudio(peerId, samples);
        PeerState peer = peers.get(peerId);
        if (peer != null) {
            peer.enqueue(samples);
        }
    }

    private void checkSpeaking() {
        for (Map.Entry<String, PeerState> entry : peers.entrySet()) {
            String peerId = entry.getKey();
            PeerState peer = entry.getValue();

            double rms = peer.computeRms();
            boolean wasSpeaking = peer.isSpeaking;
            boolean isSpeaking = rms > SPEAKING_RMS_THRESHOLD;

            if (isSpeaking != wasSpeaking) {
                peer.isSpeaking = isSpeaking;
                if (isSpeaking) {
                    notifyPeerSpeaking(peerId);
                } else {
                    notifyPeerStopped(peerId);
                }
            }

            peer.rmsLevel = rms;
        }
    }

    private void onAudioCaptured(short[] samples) {
        if (!micEnabled || webSocket == null) return;

        // v2 owns the frame once the channel is live (gate, Opus, UDP), so the
        // legacy PCM write below only runs for a v1 session.
        if (channel != null && channel.sendCaptured(samples)) return;

        byte[] bytes = new byte[samples.length * 2];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples);
        sendBinary(bytes);
    }

    private void sendText(String text) {
        if (webSocket != null) {
            webSocket.send(text);
        }
    }

    private void sendBinary(byte[] data) {
        if (webSocket != null) {
            try {
                webSocket.send(okio.ByteString.of(data));
            } catch (Exception e) {
                raiseError(e);
            }
        }
    }

    private void onPeerPositionChanged(String peerId, float x, float y, float z) {
        peerPositions.put(peerId, new float[]{x, y, z});
        notifyPeerMoved(peerId, x, y, z);

        if (!config.enableSpatialAudio || channel == null) return;

        // The pan is computed here against the local listener position and handed
        // to the mixer, which slews to it: a peer moving behind you changes the
        // stereo image without a step in the audio.
        SpatialField.SpatialGains gains = channel.gainsFor(x, y, z, 1f);
        audio.setPeerGains(peerId, gains.getLeft(), gains.getRight());
    }

    private void handleClose(int code, String description) {
        if (code == 1008 || code == 4001) {
            notifyAuthFailed(description != null ? description : "Authentication failed");
            mayReconnect = false;
        }
    }

    private synchronized void handleDisconnect(int id) {
        if (id != connectionId) return;
        boolean wasLive = isLive();
        boolean wasRetrying = state == VoiceClientState.RECONNECTING;

        // A failed attempt has no room of its own: keep the one to go back to.
        if (currentRoom != null) {
            prevRoom = currentRoom;
            prevMicEnabled = micEnabled;
        }

        cleanup();

        if (wasLive) {
            setState(VoiceClientState.DISCONNECTED);
            notifyDisconnected();
        }

        if ((wasLive || wasRetrying) && mayReconnect && config.autoReconnect && reconnectAttempts < config.maxReconnectAttempts) {
            reconnectAttempts++;
            setState(VoiceClientState.RECONNECTING);
            notifyReconnecting(reconnectAttempts);

            mainHandler.postDelayed(reconnectTask, config.reconnectDelayMs);
            return;
        }

        prevRoom = null;
        prevMicEnabled = false;
        setState(VoiceClientState.DISCONNECTED);
    }

    private void cleanup() {
        connectionId++; // callbacks of the socket being closed no longer count
        stopMic();
        if (speakingTimer != null) {
            speakingTimer.cancel();
            speakingTimer = null;
        }
        if (latencyTimer != null) {
            latencyTimer.cancel();
            latencyTimer = null;
        }

        // The channel survives the disconnect so a reconnect can rejoin, but the
        // data plane and its per-peer decoders belong to the old room.
        if (channel != null) {
            channel.clearPeers();
            channel.deactivate();
            channel.setRoom("");
            channel.forgetToken();
        }
        peerPositions.clear();
        degradedReason = null;

        audio.clearPeers();
        audio.stopPlayback();

        List<String> peerIdsCopy = new ArrayList<>(peers.keySet());
        peers.clear();
        for (String peerId : peerIdsCopy) {
            notifyPeerLeft(peerId);
        }

        if (webSocket != null) {
            try {
                webSocket.close(1000, "bye");
            } catch (Exception e) {
                // Ignore
            }
            webSocket = null;
        }

        if (httpClient != null) {
            httpClient.dispatcher().executorService().shutdown();
            httpClient.connectionPool().evictAll();
            httpClient = null;
        }

        currentRoom = null;
    }

    private void stopMic() {
        if (!micEnabled) return;
        audio.stopCapture();
        micEnabled = false;
    }

    private String resolveScheme() {
        if (config.useTls != null) {
            return config.useTls ? "wss" : "ws";
        }
        return defaultsToTls(config.server) ? "wss" : "ws";
    }

    /**
     * TLS unless the relay is local or a bare IP address, which cannot have a public
     * certificate. The API key travels in the URL, so a named host must not default
     * to plain text.
     */
    static boolean defaultsToTls(String server) {
        String host = server == null ? "" : server.trim().toLowerCase(java.util.Locale.ROOT);
        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        if (host.startsWith("[")) return false; // IPv6 literal
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        return !(host.isEmpty() || host.equals("localhost") || host.endsWith(".local")
            || host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"));
    }

    private void setState(VoiceClientState newState) {
        if (state == newState) return;
        state = newState;
        notifyStateChanged(newState);
    }

    private void raiseError(Exception e) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onError(e);
            }
        });
    }

    private void notifyConnected() {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onConnected();
            }
        });
    }

    private void notifyDisconnected() {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onDisconnected();
            }
        });
    }

    private void notifyReconnecting(int attempt) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onReconnecting(attempt);
            }
        });
    }

    private void notifyAuthFailed(String reason) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onAuthFailed(reason);
            }
        });
    }

    private void notifyRoomJoined(String roomId) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onRoomJoined(roomId);
            }
        });
    }

    private void notifyRoomLeft(String roomId) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onRoomLeft(roomId);
            }
        });
    }

    private void notifyPeerJoined(String peerId) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onPeerJoined(peerId);
            }
        });
    }

    private void notifyPeerLeft(String peerId) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onPeerLeft(peerId);
            }
        });
    }

    private void notifyPeerSpeaking(String peerId) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onPeerSpeaking(peerId);
            }
        });
    }

    private void notifyPeerStopped(String peerId) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onPeerStopped(peerId);
            }
        });
    }

    private void notifyMicEnabled() {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onMicEnabled();
            }
        });
    }

    private void notifyMicDisabled() {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onMicDisabled();
            }
        });
    }

    private void notifySpeakerEnabled() {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onSpeakerEnabled();
            }
        });
    }

    private void notifySpeakerDisabled() {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onSpeakerDisabled();
            }
        });
    }

    private void notifyStateChanged(VoiceClientState newState) {
        mainHandler.post(() -> {
            for (VoiceEventListener listener : listeners) {
                listener.onStateChanged(newState);
            }
        });
    }

    private static class PeerState {
        private final short[] ring = new short[PEER_RING_CAPACITY];
        private int writePos = 0;
        private int length = 0;
        private final Object lock = new Object();

        public String peerId;
        public boolean isSpeaking;
        public double rmsLevel;

        public PeerState(String peerId) {
            this.peerId = peerId;
        }

        public void enqueue(short[] samples) {
            synchronized (lock) {
                if (length + samples.length > PEER_RING_CAPACITY) {
                    int drop = length + samples.length - PEER_RING_CAPACITY;
                    length -= drop;
                }
                for (int i = 0; i < samples.length; i++) {
                    ring[(writePos + i) % PEER_RING_CAPACITY] = samples[i];
                }
                writePos = (writePos + samples.length) % PEER_RING_CAPACITY;
                length += samples.length;
            }
        }

        public double computeRms() {
            synchronized (lock) {
                int count = Math.min(length, 480);
                if (count == 0) return 0;

                double sum = 0;
                int start = (writePos - count + PEER_RING_CAPACITY) % PEER_RING_CAPACITY;
                for (int i = 0; i < count; i++) {
                    double v = ring[(start + i) % PEER_RING_CAPACITY] / 32768.0;
                    sum += v * v;
                }
                return Math.sqrt(sum / count);
            }
        }

        public void clear() {
            synchronized (lock) {
                writePos = 0;
                length = 0;
                isSpeaking = false;
                rmsLevel = 0;
            }
        }
    }
}
