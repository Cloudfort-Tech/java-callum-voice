package ir.cloudfort.callum.voice.transport;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import ir.cloudfort.callum.voice.TransportMode;
import ir.cloudfort.callum.voice.VoiceConfig;
import ir.cloudfort.callum.voice.wire.CallumPacket;
import ir.cloudfort.callum.voice.wire.CallumProtocol;

/**
 * The UDP data plane. A short-lived token issued on the WebSocket control
 * channel authenticates these datagrams, so voice travels without WebSocket
 * framing or TCP head-of-line blocking while still being billed and gated by
 * the account's plan. Mirrors Callum.Voice.Transport.UdpDataChannel.
 *
 * <p>Sessions reach this class through {@link #openIfAllowed}, which is the
 * transport-mode gate: in {@link TransportMode#WEBSOCKET} no datagram socket is
 * allocated at all, token or no token.
 */
public final class UdpDataChannel implements AutoCloseable {
    /**
     * One datagram is a whole v2 frame. Sized from the protocol, not from an Opus
     * packet: a receive buffer smaller than the frame silently drops the tail, and
     * the tail of a PCM frame is the audio.
     */
    static final int MAX_DATAGRAM_BYTES = CallumProtocol.MAX_PACKET_BYTES;
    static final long KEEPALIVE_INTERVAL_MS = 10_000;
    /** The handshake is a single datagram, so it is repeated until it is answered. */
    static final long HANDSHAKE_RESEND_MS = 700;
    /** Every ping is answered; this long without any datagram means the path is gone. */
    static final long SILENCE_LIMIT_MS = 25_000;

    public interface Listener {
        /** Audio payload for a peer, sequence header already removed. */
        void onAudio(String peerId, long seq, byte[] frame);

        /** Raw spatial JSON for a peer. */
        void onSpatial(String peerId, String json);

        /** Round trip measured on the data plane, in nanoseconds. */
        void onRoundTrip(long nanos);

        /** Handshake accepted: the room codec plus everyone already in it. */
        void onAcknowledged(String codec, List<String> peers);

        /** The server refused the token or the socket died. */
        void onFailed(String reason);
    }

    private final DatagramSocket socket;
    private final byte[] receiveBuf = new byte[MAX_DATAGRAM_BYTES];
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean failed = new AtomicBoolean(false);
    private final CountDownLatch handshakeLatch = new CountDownLatch(1);

    private volatile boolean bound;
    private volatile long rttNanos;
    private volatile boolean acknowledged;
    private volatile long lastReceivedNs;

    private Listener listener;
    private InetAddress host;
    private int port;
    private String token = "";
    private String room = "";
    private String peer = "";
    private Thread receiveThread;
    private Thread keepaliveThread;

    public UdpDataChannel() throws java.net.SocketException {
        socket = new DatagramSocket();
        socket.setReceiveBufferSize(256 * 1024);
    }

    /**
     * The mode gate at the socket boundary: a UDP socket is simply never created
     * when the transport mode forbids it, so "WebSocket only" cannot be defeated by
     * a relay that keeps issuing tokens. Returns null when the plane is not allowed
     * (and therefore allocated nothing); throws only when the OS refused a socket
     * that was allowed.
     *
     * @param mode      the session's transport mode
     * @param enableUdp the legacy kill switch; false forces {@link TransportMode#WEBSOCKET}
     */
    public static UdpDataChannel openIfAllowed(TransportMode mode, boolean enableUdp)
        throws java.net.SocketException {
        if (!VoiceConfig.allowsUdp(mode, enableUdp)) return null;
        return new UdpDataChannel();
    }

    /** Whether {@code mode} would let this class bind a socket at all. */
    public static boolean isAllowedBy(TransportMode mode, boolean enableUdp) {
        return VoiceConfig.allowsUdp(mode, enableUdp);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isBound() {
        return bound;
    }

    public long getRttNanos() {
        return rttNanos;
    }

    /**
     * Bind, authenticate, and start receiving. Returns false when the server
     * never answers the handshake, which lets the caller keep voice flowing over
     * the control connection in the exact same v2 framing.
     */
    public boolean bind(String hostName, int port, String token, String room, String peerId,
                        String codec, int frameMs, boolean spatial, long timeoutMs) {
        this.port = port;
        this.token = token == null ? "" : token;
        this.room = room == null ? "" : room;
        this.peer = peerId == null ? "" : peerId;

        // An unresolved endpoint is a configuration fault, not something to swallow:
        // the caller set VoiceConfig.udpHostOverride/udpPortOverride (or the relay
        // advertised a token) and must hear that the pair is unusable.
        if (hostName == null || hostName.trim().isEmpty() || port <= 0 || port > 65535) {
            fail("udp endpoint unresolved: host='" + hostName + "' port=" + port
                + " (relay advertisement plus udpHostOverride/udpPortOverride)");
            return false;
        }

        try {
            this.host = resolveIPv4(hostName);
        } catch (Exception e) {
            fail("dns: " + e.getMessage());
            return false;
        }
        if (this.host == null) {
            fail("dns: no A record for " + hostName);
            return false;
        }

        final byte[] handshake;
        running.set(true);
        receiveThread = new Thread(this::receiveLoop, "CallumUdp-Rx");
        receiveThread.setDaemon(true);
        receiveThread.start();

        try {
            JSONObject hs = new JSONObject();
            hs.put("token", token);
            hs.put("room", this.room);
            hs.put("peer", peer);
            hs.put("proto", 2);
            hs.put("codec", codec);
            hs.put("frame_ms", frameMs);
            hs.put("spatial", spatial);
            hs.put("client_ts_ns", System.currentTimeMillis() * 1_000_000L);

            handshake = CallumProtocol.encodeHandshake(this.room, peer, hs.toString());
        } catch (Exception e) {
            fail("udp handshake failed: " + e.getMessage());
            return false;
        }

        try {
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            long leftMs = timeoutMs;
            while (leftMs > 0) {
                send(handshake);
                if (handshakeLatch.await(Math.min(leftMs, HANDSHAKE_RESEND_MS), TimeUnit.MILLISECONDS)) break;
                leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        if (!acknowledged) {
            bound = false;
            if (!failed.get()) fail("udp handshake timed out");
            return false;
        }

        keepaliveThread = new Thread(this::keepaliveLoop, "CallumUdp-Ka");
        keepaliveThread.setDaemon(true);
        keepaliveThread.start();
        return true;
    }

    /** Resolve to an IPv4 target: the relay advertises an A record for its UDP port. */
    static InetAddress resolveIPv4(String hostName) throws java.net.UnknownHostException {
        InetAddress[] all = InetAddress.getAllByName(hostName);
        for (InetAddress address : all) {
            if (address instanceof Inet4Address) return address;
        }
        return all.length > 0 ? all[0] : null;
    }

    private void receiveLoop() {
        DatagramPacket packet = new DatagramPacket(receiveBuf, receiveBuf.length);
        try {
            while (running.get()) {
                socket.receive(packet);
                CallumPacket pkt = CallumProtocol.tryDecode(receiveBuf, 0, packet.getLength());
                packet.setLength(receiveBuf.length);
                lastReceivedNs = System.nanoTime();
                if (pkt != null) handle(pkt);
            }
        } catch (java.io.IOException e) {
            if (running.get()) fail("udp receive failed: " + e.getMessage());
        } catch (Exception e) {
            if (running.get()) fail("udp receive failed: " + e.getMessage());
        }
    }

    private void handle(CallumPacket pkt) {
        switch (pkt.getType()) {
            case CallumProtocol.TYPE_ACK:
                if (handshakeLatch.getCount() > 0) {
                    acknowledged = true;
                    bound = true;
                    String codec = "pcm16";
                    List<String> peers = new ArrayList<>();
                    try {
                        JSONObject ack = new JSONObject(new String(pkt.getPayload(), StandardCharsets.UTF_8));
                        codec = ack.optString("codec", "pcm16");
                        org.json.JSONArray list = ack.optJSONArray("peers");
                        if (list != null) {
                            for (int i = 0; i < list.length(); i++) peers.add(list.optString(i));
                        }
                    } catch (Exception ignored) {
                        // An ack without a readable body still means the plane is up.
                    }
                    if (listener != null) listener.onAcknowledged(codec, peers);
                    handshakeLatch.countDown();
                }
                break;

            case CallumProtocol.TYPE_AUDIO: {
                long seq = CallumProtocol.readAudioSeq(pkt.getPayload());
                if (seq < 0) return;
                if (listener != null) listener.onAudio(pkt.getPeerId(), seq, CallumProtocol.audioFrame(pkt.getPayload()));
                break;
            }

            case CallumProtocol.TYPE_SPATIAL:
                if (listener != null) {
                    listener.onSpatial(pkt.getPeerId(), new String(pkt.getPayload(), StandardCharsets.UTF_8));
                }
                break;

            case CallumProtocol.TYPE_PONG: {
                long clientTs = CallumProtocol.readTsNs(pkt.getPayload(), 0);
                if (clientTs <= 0) return;
                long now = System.currentTimeMillis() * 1_000_000L;
                rttNanos = Math.max(0, now - clientTs);
                if (listener != null) listener.onRoundTrip(rttNanos);
                break;
            }

            case CallumProtocol.TYPE_ERROR:
                String reason = new String(pkt.getPayload(), StandardCharsets.UTF_8);
                fail(reason.isEmpty() ? "server rejected the udp session" : reason);
                handshakeLatch.countDown();
                break;

            default:
                break;
        }
    }

    private void keepaliveLoop() {
        try {
            while (running.get() && bound) {
                TimeUnit.MILLISECONDS.sleep(KEEPALIVE_INTERVAL_MS);
                if (!running.get() || !bound) return;
                if (System.nanoTime() - lastReceivedNs > SILENCE_LIMIT_MS * 1_000_000L) {
                    fail("udp went silent");
                    return;
                }
                sendPing();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Ask the relay to echo our stamp back; the answer updates {@link #getRttNanos()}.
     * Eight bytes, big-endian, exactly what the Go decoder reads.
     */
    public void sendPing() {
        if (!bound) return;
        long ts = System.currentTimeMillis() * 1_000_000L;
        byte[] payload = new byte[8];
        ByteBuffer.wrap(payload).putLong(ts);
        send(CallumProtocol.encode(CallumProtocol.TYPE_PING, room, peer, payload));
    }

    public void sendAudio(long seq, byte[] frame, int offset, int length) {
        if (!bound) return;
        byte[] payload = new byte[CallumProtocol.SEQ_HEADER_BYTES + length];
        ByteBuffer.wrap(payload).putInt((int) (seq & 0xFFFFFFFFL));
        System.arraycopy(frame, offset, payload, CallumProtocol.SEQ_HEADER_BYTES, length);
        send(CallumProtocol.encode(CallumProtocol.TYPE_AUDIO, room, peer, payload));
    }

    public void sendSpatial(float x, float y, float z, float gain) {
        if (!bound) return;
        String json = "{\"x\":" + trim(x, 4) + ",\"y\":" + trim(y, 4) + ",\"z\":" + trim(z, 4)
            + ",\"gain\":" + trim(gain, 3) + "}";
        send(CallumProtocol.encodeSpatial(room, peer, json));
    }

    void send(byte[] datagram) {
        try {
            socket.send(new DatagramPacket(datagram, datagram.length, host, port));
        } catch (Exception e) {
            fail("udp send failed: " + e.getMessage());
        }
    }

    private void fail(String reason) {
        bound = false;
        // One failure is one report: after a send error the receive loop fails as well.
        boolean first = failed.compareAndSet(false, true);
        handshakeLatch.countDown();
        if (first && listener != null) listener.onFailed(reason);
    }

    /**
     * Positions travel as plain JSON numbers; trailing zeros would only waste
     * bytes in a datagram that has to stay under the path MTU.
     */
    public static String trim(float value, int decimals) {
        double scale = Math.pow(10, decimals);
        double rounded = Math.round(value * scale) / scale;
        if (rounded == Math.floor(rounded) && !Double.isInfinite(rounded)) {
            return Long.toString((long) rounded);
        }
        String text = Double.toString(rounded);
        return text.endsWith("0") ? text.replaceAll("0+$", "").replaceAll("\\.$", "") : text;
    }

    @Override
    public void close() {
        if (bound) {
            bound = false;
            try {
                send(CallumProtocol.encodeBye(room, peer));
            } catch (Exception ignored) {
                // best effort
            }
        }
        running.set(false);
        socket.close();
        if (receiveThread != null) receiveThread.interrupt();
        if (keepaliveThread != null) keepaliveThread.interrupt();
    }
}
