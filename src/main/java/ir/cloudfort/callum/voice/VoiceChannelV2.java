package ir.cloudfort.callum.voice;

import org.json.JSONObject;

import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import ir.cloudfort.callum.voice.audio.NoiseGate;
import ir.cloudfort.callum.voice.audio.SpatialField;
import ir.cloudfort.callum.voice.codec.OpusCodec;
import ir.cloudfort.callum.voice.transport.UdpDataChannel;
import ir.cloudfort.callum.voice.wire.CallumPacket;
import ir.cloudfort.callum.voice.wire.CallumProtocol;

/**
 * Protocol v2 data plane: Opus carried over an authenticated UDP channel, with
 * the WebSocket control connection as the fallback path and the same framing on
 * both. One instance is owned by {@link VoiceClient}.
 *
 * <p>Port of Callum.Voice.VoiceChannelV2 (.NET/Unity) and web/callum-v2.js.
 */
final class VoiceChannelV2 {
    /** Writes produced by the channel onto the control connection. */
    interface Control {
        void sendText(String json);

        void sendBinary(byte[] data);
    }

    interface Listener {
        /** Decoded PCM for a peer, ready for the playback engine. */
        void onPcmReady(String peerId, short[] samples);

        /** A remote peer moved in the spatial field. */
        void onPeerPosition(String peerId, float x, float y, float z);

        /** The relay refused the v2 upgrade or the data plane failed. */
        void onDegraded(String reason);

        /** The room's negotiated codec ("opus" or "pcm16") is now pinned. */
        void onCodecConfigured(String roomCodec);

        /**
         * The data plane failed in a mode where it is mandatory
         * ({@link TransportMode#UDP}): the session is not silently degraded, the
         * app is told as an error and the microphone stays quiet.
         */
        void onTransportFailed(String reason);

        /**
         * The relay named the room's current members in its {@code hello_ack} /
         * {@code join_ack}. A peer that has not spoken yet is still in the room, and a
         * client that only lists the streams it can hear reports an empty call.
         */
        void onPeersListed(String[] peerIds);
    }

    /** Minimum spacing between RTT reports sent back on the control channel. */
    private static final long STATS_INTERVAL_NS = 2_000_000_000L;

    private final VoiceConfig config;
    private final Control control;
    private final Listener listener;
    private final NoiseGate gate = new NoiseGate();
    private final SpatialField field = new SpatialField();
    private final Map<String, OpusCodec.Decoder> decoders = new ConcurrentHashMap<>();
    private final Object sendLock = new Object();

    private OpusCodec.Encoder encoder;
    private volatile UdpDataChannel udp;
    /**
     * Counts data-plane attempts. A handshake that finishes after its room was left
     * carries an old number and is closed instead of becoming the current plane.
     */
    private int udpEpoch;
    /** The epoch whose handshake is still running, or 0. */
    private int udpBindingEpoch;
    private final Object udpLock = new Object();
    /**
     * The transport mode this room is running under, snapshotted on join. Changing
     * {@link VoiceConfig#transportMode} mid-room must not yank the plane out from
     * under live audio, so the data plane reads this and the new value takes effect
     * on the next join.
     */
    private volatile TransportMode sessionMode = TransportMode.AUTO;
    /** UDP is mandatory and refused the WebSocket carry: report that once, not per frame. */
    private volatile boolean udpCarryRefusedReported;
    private long sendSeq;
    // Volatile: bindUdp() is reached from the WebSocket receive thread after setRoom()
    // wrote the room on the caller's thread, and a stale empty read skips the plane.
    private volatile String room = "";
    private String roomCodec = CallumProtocol.CODEC_OPUS;
    private boolean roomUsesOpus;
    private volatile String udpToken;
    private String udpHost;
    private int udpPort;
    private long pingSentNs;
    private long lastStatsNs;
    private volatile boolean active;
    private volatile long latencyNanos;
    private boolean receiveUnsupportedReported;
    private boolean transmitUnsupportedReported;
    private long audioFramesReceived;

    VoiceChannelV2(VoiceConfig config, Control control, Listener listener) {
        this.config = config;
        this.control = control;
        this.listener = listener;

        gate.setEnabled(config.enableNoiseGate);
        if (config.noiseGateThreshold > 0) gate.setThreshold(config.noiseGateThreshold);
        gate.setHangoverMs(Math.max(0, config.noiseGateHangoverMs));
        field.setMinDistance(config.spatialMinDistance);
        field.setMaxDistance(config.spatialMaxDistance);
    }

    /** Announces v2 support on the handshake URL. */
    String queryParams() {
        return "&proto=2&codec=" + (config.useOpus ? CallumProtocol.CODEC_OPUS : CallumProtocol.CODEC_PCM16)
            + "&frame_ms=" + config.opusFrameMilliseconds
            + "&spatial=" + (config.enableSpatialAudio ? 1 : 0);
    }

    boolean isActive() {
        return active;
    }

    boolean hasUdp() {
        UdpDataChannel channel = udp;
        return channel != null && channel.isBound();
    }

    String transportName() {
        return hasUdp() ? "udp" : "websocket";
    }

    String codecName() {
        return encoder != null ? CallumProtocol.CODEC_OPUS : CallumProtocol.CODEC_PCM16;
    }

    long latencyNanos() {
        return latencyNanos;
    }

    NoiseGate gate() {
        return gate;
    }

    SpatialField field() {
        return field;
    }

    long audioFramesReceived() {
        return audioFramesReceived;
    }

    /** Frames the sequence numbers say never arrived, summed across peers. */
    long packetsLost() {
        long lost = 0;
        for (OpusCodec.Decoder decoder : decoders.values()) lost += decoder.lostFrames();
        return lost;
    }

    long concealedFrames() {
        long concealed = 0;
        for (OpusCodec.Decoder decoder : decoders.values()) concealed += decoder.concealedFrames();
        return concealed;
    }

    long framesEncoded() {
        OpusCodec.Encoder active = encoder;
        return active == null ? 0 : active.framesEncoded();
    }

    long bytesOut() {
        OpusCodec.Encoder active = encoder;
        return active == null ? 0 : active.bytesOut();
    }

    /** True only when the encoder really carries in-band FEC redundancy. */
    boolean usingInbandFec() {
        OpusCodec.Encoder active = encoder;
        return active != null && active.usesInbandFec();
    }

    void setRoom(String roomId) {
        room = roomId == null ? "" : roomId;
        // Snapshot the switch for this room: a mid-room setTransportMode() applies
        // on the next join instead of dropping audio in a live session.
        sessionMode = config.transportMode;
        udpCarryRefusedReported = false;
        // The room is one of the three things a handshake needs, and it is the only
        // one that arrives after the token, so a bind is retried here.
        bindUdp();
    }

    /** The mode this room is actually running under (see {@link #setRoom}). */
    TransportMode sessionMode() {
        return sessionMode == null ? TransportMode.AUTO : sessionMode;
    }

    /** True when a UDP socket may be opened for this room. */
    boolean isUdpAllowed() {
        return VoiceConfig.allowsUdp(sessionMode(), config.enableUdp);
    }

    /** True when this room refuses to carry audio over the WebSocket. */
    boolean isUdpRequired() {
        return VoiceConfig.requiresUdp(sessionMode(), config.enableUdp);
    }

    /**
     * Pin the negotiated codec. The room's first joiner decides it, so a late
     * joiner has to follow rather than insist: Opus and PCM frames never mix.
     */
    void configureRoom(String codec) {
        roomCodec = codec == null || codec.isEmpty() ? CallumProtocol.CODEC_OPUS : codec;
        // The room decides what arrives; the config only decides what we ask to send.
        roomUsesOpus = CallumProtocol.CODEC_OPUS.equals(roomCodec);

        boolean wantOpus = roomUsesOpus && config.useOpus;
        if (wantOpus && encoder == null && OpusCodec.isEncodeSupported()) {
            try {
                encoder = new OpusCodec.Encoder(config.sampleRate, config.opusFrameMilliseconds,
                    config.opusBitrate, config.opusComplexity, config.enableOpusFec,
                    config.expectedPacketLossPercent, config.enableOpusDtx);
            } catch (Exception e) {
                // Encoding is a codec-availability question, not a session failure:
                // the frame payload becomes PCM inside v2 and the app hears why.
                listener.onDegraded("opus encode unavailable: " + e.getMessage());
            }
        } else if (!wantOpus && encoder != null) {
            encoder.close();
            encoder = null;
            clearPeers();
        }

        // v2 framing carries PCM too, so the channel is live as soon as the
        // relay has answered the handshake with a codec.
        active = true;
        listener.onCodecConfigured(codecName());
    }

    // ── Control channel ─────────────────────────────────────────────

    boolean onControlText(String json) {
        try {
            JSONObject msg = new JSONObject(json);
            String type = msg.optString("type");

            if ("udp_token".equals(type)) {
                udpToken = msg.optString("token");
                udpHost = msg.optString("host");
                udpPort = msg.optInt("port");
                configureRoom(msg.optString("room_codec", roomCodec));
                bindUdp();
                return true;
            }

            if ("hello_ack".equals(type) || "join_ack".equals(type)) {
                if (msg.has("codec")) configureRoom(msg.optString("codec"));
                // The relay lists the members of the room it answered for. join_ack echoes
                // that room; an ack for a room this client already left must not repopulate
                // the list with its strangers.
                String announced = msg.optString("room", "");
                if (!room.isEmpty() && (announced.isEmpty() || announced.equals(room))) {
                    org.json.JSONArray listed = msg.optJSONArray("peers");
                    if (listed != null && listed.length() > 0) {
                        String[] ids = new String[listed.length()];
                        int kept = 0;
                        for (int i = 0; i < listed.length(); i++) {
                            String id = listed.optString(i, "");
                            if (id.isEmpty() || id.equals(config.peerId)) continue;
                            ids[kept++] = id;
                        }
                        if (kept > 0) listener.onPeersListed(java.util.Arrays.copyOf(ids, kept));
                    }
                }
                // The token arrives at connect, before a room is chosen, and the relay only
                // re-pushes it at its half-life. Binding on the token alone therefore never
                // reaches UDP in the room the client actually joined.
                bindUdp();
                return true;
            }

            if ("pong".equals(type)) {
                if (pingSentNs != 0) {
                    latencyNanos = Math.max(0, System.nanoTime() - pingSentNs);
                    pingSentNs = 0;
                    reportLatency();
                }
                return true;
            }

            if ("error".equals(type)) {
                listener.onDegraded(msg.optString("error", "server rejected v2"));
                return true;
            }
        } catch (Exception ignored) {
            // Not a control message this channel understands.
        }
        return false;
    }

    /**
     * The relay cannot see a round trip it did not serve: a pong only tells the
     * client how long its own packet took. The measured number is therefore sent
     * back on the control channel, where the live dashboard shows it as this
     * peer's RTT. Throttled because latency probes run on a timer.
     */
    private void reportLatency() {
        long micros = latencyNanos / 1000L;
        if (micros <= 0) return;

        long now = System.nanoTime();
        if (lastStatsNs != 0 && now - lastStatsNs < STATS_INTERVAL_NS) return;
        lastStatsNs = now;
        control.sendText("{\"type\":\"stats\",\"rtt_us\":" + micros + "}");
    }

    /** Declares v2 intent so the relay pins the room codec and issues a UDP token. */
    void announce() {
        JSONObject hello = new JSONObject();
        try {
            hello.put("type", "hello");
            hello.put("proto", 2);
            hello.put("codec", codecName());
            hello.put("frame_ms", config.opusFrameMilliseconds);
            hello.put("spatial", config.enableSpatialAudio);
            hello.put("bitrate_bps", config.opusBitrate);
            hello.put("client_ts_ns", System.currentTimeMillis() * 1_000_000L);
        } catch (Exception ignored) {
            // JSONObject cannot fail on these value types.
        }
        control.sendText(hello.toString());
        // The token usually arrives while the client is still in the lobby, so the
        // join is what brings the data plane up. The relay waits for the join.
        bindUdp();
    }

    private void bindUdp() {
        if (!config.useProtocolV2) return;
        // Mode gate, first pass: WEBSOCKET never reaches the socket constructor.
        if (!isUdpAllowed()) return;
        if (udpToken == null || udpToken.isEmpty()) return;
        if (config.peerId == null || config.peerId.isEmpty()) return;

        // The endpoint is the override when one is set, otherwise what the relay
        // advertised. Measured 2026-12-04: the control plane answers behind
        // callem.cloudfort.ir (reverse proxy) while UDP only answers on the raw
        // public IP 194.62.43.188:1111, so the advertised pair is not always the
        // reachable one and a client must be able to pin it.
        final String targetHost = config.resolveUdpHost(udpHost);
        final int targetPort = config.resolveUdpPort(udpPort);
        if (targetHost.isEmpty() || targetPort <= 0) {
            if (isUdpRequired()) {
                listener.onTransportFailed("udp required but the relay issued no usable endpoint"
                    + " (host='" + targetHost + "' port=" + targetPort
                    + "); set VoiceConfig.udpHostOverride/udpPortOverride");
            }
            return;
        }
        if (room.isEmpty()) return;

        // A renewed token (the relay pushes one before the old one expires) only has to be
        // stored: tearing down a socket that already authenticated would drop audio for a
        // round-trip that is already live, and a second bind while one is in flight would
        // race the first.
        final int epoch;
        synchronized (udpLock) {
            if (hasUdp() || udpBindingEpoch == udpEpoch && udpEpoch != 0) return;
            closeUdp(); // a plane that failed earlier in this room
            epoch = udpEpoch;
            udpBindingEpoch = epoch;
        }
        final String targetRoom = room;
        final String targetToken = udpToken;

        final UdpDataChannel channel;
        try {
            channel = UdpDataChannel.openIfAllowed(sessionMode(), config.enableUdp);
        } catch (SocketException e) {
            if (isUdpRequired()) {
                listener.onTransportFailed("udp required but no socket could be created: " + e.getMessage());
            } else {
                listener.onDegraded("udp socket unavailable: " + e.getMessage());
            }
            endBinding(epoch);
            return;
        }
        if (channel == null) {
            // The mode forbids a UDP socket: nothing was bound, nothing is retried.
            endBinding(epoch);
            return;
        }

        channel.setListener(new UdpDataChannel.Listener() {
            @Override
            public void onAudio(String peerId, long seq, byte[] frame) {
                handleAudioPayload(peerId, seq, frame);
            }

            @Override
            public void onSpatial(String peerId, String json) {
                handleSpatialJson(peerId, json);
            }

            @Override
            public void onRoundTrip(long nanos) {
                latencyNanos = nanos;
                reportLatency();
            }

            @Override
            public void onAcknowledged(String codec, List<String> peers) {
                configureRoom(codec);
            }

            @Override
            public void onFailed(String reason) {
                boolean wasCarrying;
                synchronized (udpLock) {
                    if (epoch != udpEpoch) return; // that room was left already
                    wasCarrying = udp == channel;
                    if (wasCarrying) udp = null;
                }
                if (wasCarrying) {
                    // Close off the receive thread this may be running on, then ask for one
                    // fresh attempt. If that fails too, the next renewed token tries again.
                    channel.close();
                    control.sendText("{\"type\":\"udp_token_refresh\"}");
                }
                // AUTO degrades to the WebSocket and says so; UDP is mandatory, so
                // the same failure is raised as an error instead of a quiet fallback.
                if (isUdpRequired()) {
                    listener.onTransportFailed("udp required and unavailable: " + reason
                        + " (audio is not carried over the WebSocket in TransportMode.UDP)");
                } else {
                    listener.onDegraded("udp: " + reason);
                }
            }
        });

        Thread binder = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean ok = channel.bind(targetHost, targetPort, targetToken, targetRoom, config.peerId,
                        codecName(), config.opusFrameMilliseconds, config.enableSpatialAudio,
                        Math.max(1, config.udpHandshakeTimeoutSeconds) * 1000L);
                    boolean current;
                    synchronized (udpLock) {
                        current = ok && epoch == udpEpoch && channel.isBound();
                        if (current) udp = channel;
                    }
                    if (!current) channel.close();
                } finally {
                    endBinding(epoch);
                }
            }
        }, "CallumUdp-Bind");
        binder.setDaemon(true);
        binder.start();
    }

    private void endBinding(int epoch) {
        synchronized (udpLock) {
            if (udpBindingEpoch == epoch) udpBindingEpoch = 0;
        }
    }

    /** The token belongs to one connection; the next one brings its own. */
    void forgetToken() {
        udpToken = null;
    }

    // ── Binary frames ───────────────────────────────────────────────

    /**
     * Consume a binary frame. Returns false for legacy v1 payloads so the client
     * can still talk to a server that predates protocol v2.
     */
    boolean tryHandleBinary(byte[] data) {
        CallumPacket pkt = CallumProtocol.tryDecode(data, 0, data == null ? 0 : data.length);
        if (pkt == null) return false;
        if (pkt.getPeerId().equals(config.peerId)) return true;

        if (pkt.getType() == CallumProtocol.TYPE_AUDIO) {
            long seq = CallumProtocol.readAudioSeq(pkt.getPayload());
            if (seq < 0) return true;
            handleAudioPayload(pkt.getPeerId(), seq, CallumProtocol.audioFrame(pkt.getPayload()));
            return true;
        }

        if (pkt.getType() == CallumProtocol.TYPE_SPATIAL) {
            handleSpatialJson(pkt.getPeerId(), new String(pkt.getPayload(), StandardCharsets.UTF_8));
            return true;
        }

        if (pkt.getType() == CallumProtocol.TYPE_ACK) {
            configureRoom(jsonField(new String(pkt.getPayload(), StandardCharsets.UTF_8), "codec", roomCodec));
            return true;
        }

        if (pkt.getType() == CallumProtocol.TYPE_ERROR) {
            listener.onDegraded(new String(pkt.getPayload(), StandardCharsets.UTF_8));
            return true;
        }

        return true;
    }

    private static String jsonField(String json, String key, String fallback) {
        try {
            return new JSONObject(json).optString(key, fallback);
        } catch (Exception e) {
            return fallback;
        }
    }

    private void handleAudioPayload(String peerId, long seq, byte[] frame) {
        if (frame.length == 0) return;
        audioFramesReceived++;

        if (!roomUsesOpus) {
            listener.onPcmReady(peerId, pcmFromLe16(frame));
            return;
        }

        if (!OpusCodec.isDecodeSupported()) {
            // A room pinned to a codec this build cannot decode: the payload is
            // dropped and the app is told once, rather than playing noise.
            if (!receiveUnsupportedReported) {
                receiveUnsupportedReported = true;
                listener.onDegraded("opus codec not on the classpath; cannot decode this room");
            }
            return;
        }

        OpusCodec.Decoder decoder = decoders.get(peerId);
        if (decoder == null) {
            decoder = new OpusCodec.Decoder(config.sampleRate, config.opusFrameMilliseconds);
            decoders.put(peerId, decoder);
        }
        short[] pcm = decoder.decode(seq, frame);
        if (pcm.length > 0) listener.onPcmReady(peerId, pcm);
    }

    static short[] pcmFromLe16(byte[] frame) {
        short[] pcm = new short[frame.length / 2];
        java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer().get(pcm);
        return pcm;
    }

    private void handleSpatialJson(String peerId, String json) {
        if (json == null || json.isEmpty() || json.length() > 4096) return;
        try {
            JSONObject pos = new JSONObject(json);
            listener.onPeerPosition(peerId,
                (float) pos.optDouble("x"), (float) pos.optDouble("y"), (float) pos.optDouble("z"));
        } catch (Exception ignored) {
            // A malformed position is dropped rather than breaking playback.
        }
    }

    // ── Sending ─────────────────────────────────────────────────────

    /**
     * Send captured microphone audio. Returns false when v2 is not carrying this
     * session, which tells {@link VoiceClient} to fall back to legacy PCM.
     */
    boolean sendCaptured(short[] samples) {
        if (!active) return false;
        if (samples.length == 0) return true;

        // The gate runs before the encoder so silence costs no bandwidth and
        // the receiver keeps its comfort-noise / DTX state.
        if (gate.isEnabled() && !gate.shouldTransmit(samples, samples.length)) return true;

        synchronized (sendLock) {
            if (encoder == null) {
                if (roomUsesOpus) {
                    // The room speaks Opus and this build cannot encode it.
                    // Sending PCM into it would corrupt every peer's stream, so the
                    // microphone stays quiet and the app is told once why.
                    if (!transmitUnsupportedReported) {
                        transmitUnsupportedReported = true;
                        listener.onDegraded("opus codec not on the classpath; microphone not transmitted");
                    }
                    return true;
                }
                byte[] bytes = OpusCodec.asBytes(samples, samples.length);
                emit(bytes, 0, bytes.length);
                return true;
            }

            List<byte[]> frames = new ArrayList<>(2);
            encoder.encode(samples, samples.length, (data, offset, size) -> {
                byte[] copy = new byte[size];
                System.arraycopy(data, offset, copy, 0, size);
                frames.add(copy);
            });
            for (byte[] frame : frames) emit(frame, 0, frame.length);
        }
        return true;
    }

    private void emit(byte[] frame, int offset, int count) {
        long seq = ++sendSeq;
        UdpDataChannel channel = udp;
        if (channel != null && channel.isBound()) {
            channel.sendAudio(seq, frame, offset, count);
            return;
        }

        // TransportMode.UDP means the data plane is required: an unbound plane is an
        // outage, not a licence to push audio through TCP. Report once per room.
        if (!VoiceConfig.carriesAudioOverWebSocket(sessionMode(), config.enableUdp)) {
            if (!udpCarryRefusedReported) {
                udpCarryRefusedReported = true;
                listener.onTransportFailed("udp required but not bound: microphone frames are dropped"
                    + " instead of being carried over the WebSocket");
            }
            return;
        }

        byte[] payload = new byte[CallumProtocol.SEQ_HEADER_BYTES + count];
        java.nio.ByteBuffer.wrap(payload).putInt((int) (seq & 0xFFFFFFFFL));
        System.arraycopy(frame, offset, payload, CallumProtocol.SEQ_HEADER_BYTES, count);
        control.sendBinary(CallumProtocol.encode(CallumProtocol.TYPE_AUDIO, room, config.peerId, payload));
    }

    /**
     * Publish where the local listener is. Remote peers mix against this
     * position, which is what turns the room into a spatial field.
     */
    void publishPosition(float x, float y, float z, float gain) {
        field.setPosition(x, y, z);
        if (!config.enableSpatialAudio || !active) return;

        UdpDataChannel channel = udp;
        if (channel != null && channel.isBound()) {
            channel.sendSpatial(x, y, z, gain);
            return;
        }

        String json = "{\"x\":" + UdpDataChannel.trim(x, 4) + ",\"y\":" + UdpDataChannel.trim(y, 4)
            + ",\"z\":" + UdpDataChannel.trim(z, 4) + ",\"gain\":" + UdpDataChannel.trim(gain, 3) + "}";
        control.sendBinary(CallumProtocol.encodeSpatial(room, config.peerId, json));
    }

    void measureLatency() {
        UdpDataChannel channel = udp;
        if (channel != null && channel.isBound()) {
            channel.sendPing();
            latencyNanos = channel.getRttNanos();
            return;
        }
        pingSentNs = System.nanoTime();
        control.sendText("{\"type\":\"ping\",\"ts_ns\":" + (System.currentTimeMillis() * 1_000_000L) + "}");
    }

    /** Per-peer gains for a source position, used to place a stream in the field. */
    SpatialField.SpatialGains gainsFor(float x, float y, float z, float sourceGain) {
        return field.gainsFor(x, y, z, sourceGain);
    }

    void forgetPeer(String peerId) {
        OpusCodec.Decoder decoder = decoders.remove(peerId);
        if (decoder != null) decoder.close();
    }

    void clearPeers() {
        for (OpusCodec.Decoder decoder : decoders.values()) decoder.close();
        decoders.clear();
    }

    /** Leaving a room stops the data plane; the channel is reusable on join. */
    void deactivate() {
        closeUdp();
        active = false;
    }

    private void closeUdp() {
        UdpDataChannel existing;
        synchronized (udpLock) {
            udpEpoch++;
            existing = udp;
            udp = null;
        }
        if (existing != null) existing.close();
    }

    void dispose() {
        closeUdp();
        if (encoder != null) {
            encoder.close();
            encoder = null;
        }
        clearPeers();
        active = false;
    }
}
