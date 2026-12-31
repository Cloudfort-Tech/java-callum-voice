package ir.cloudfort.callum.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

import ir.cloudfort.callum.voice.transport.UdpDataChannel;
import ir.cloudfort.callum.voice.wire.CallumPacket;
import ir.cloudfort.callum.voice.wire.CallumProtocol;

/**
 * The UDP-vs-WebSocket switch, asserted as behaviour and not as field names.
 *
 * <p>Covers the four things the owner asked the mode to guarantee: WebSocket mode
 * never puts a single datagram on the wire, UDP mode refuses to carry audio over
 * the TCP/WebSocket plane, AUTO still binds when a token arrives, and an endpoint
 * override beats whatever the relay advertises. The socket cases run against an
 * in-process fake relay (a bound {@link DatagramSocket} that answers the v2
 * handshake with an ACK), so nothing here depends on the hosted relay being
 * reachable — and no case is skipped: every assertion is a real assert.
 */
public class VoiceTransportModeTest {

    private final List<AutoCloseable> cleanup = new ArrayList<>();

    @After
    public void tearDown() {
        for (AutoCloseable closeable : cleanup) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
        cleanup.clear();
    }

    // ── fake relay ───────────────────────────────────────────────────

    /**
     * Answers the v2 UDP handshake with an ACK and counts what it receives, which is
     * how "never binds" is proven: a mode that forbids UDP must leave this counter at
     * zero, not merely leave {@code hasUdp()} false.
     */
    private static final class FakeRelay implements AutoCloseable {
        final DatagramSocket socket;
        final AtomicInteger datagrams = new AtomicInteger();
        final AtomicInteger handshakeCount = new AtomicInteger();
        final AtomicInteger audioCount = new AtomicInteger();
        volatile String lastError = "";

        FakeRelay(boolean acknowledge) throws IOException {
            socket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            socket.setSoTimeout(500);
            Thread loop = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[CallumProtocol.MAX_PACKET_BYTES];
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    while (!socket.isClosed()) {
                        try {
                            socket.receive(packet);
                            datagrams.incrementAndGet();
                            CallumPacket pkt = CallumProtocol.tryDecode(buf, 0, packet.getLength());
                            if (pkt == null) {
                                lastError = "undecodable datagram";
                            } else if (pkt.getType() == CallumProtocol.TYPE_HANDSHAKE && acknowledge) {
                                handshakeCount.incrementAndGet();
                                byte[] ack = CallumProtocol.encode(CallumProtocol.TYPE_ACK, pkt.getRoomId(),
                                    pkt.getPeerId(), "{\"codec\":\"pcm16\"}".getBytes(StandardCharsets.UTF_8));
                                socket.send(new DatagramPacket(ack, ack.length, packet.getSocketAddress()));
                            } else if (pkt.getType() == CallumProtocol.TYPE_AUDIO) {
                                audioCount.incrementAndGet();
                            }
                            packet.setLength(buf.length);
                        } catch (java.net.SocketTimeoutException e) {
                            // poll window: keep listening until close()
                        } catch (Exception e) {
                            if (!socket.isClosed()) lastError = String.valueOf(e);
                        }
                    }
                }
            }, "FakeRelay");
            loop.setDaemon(true);
            loop.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    /** Records what the channel does to the control plane and to the app. */
    private static final class Recorder implements VoiceChannelV2.Control, VoiceChannelV2.Listener {
        final AtomicInteger binaryFrames = new AtomicInteger();
        final List<String> degraded = Collections.synchronizedList(new ArrayList<String>());
        final List<String> failed = Collections.synchronizedList(new ArrayList<String>());
        final List<String> listed = Collections.synchronizedList(new ArrayList<String>());

        @Override
        public void sendText(String json) {
        }

        @Override
        public void sendBinary(byte[] data) {
            binaryFrames.incrementAndGet();
        }

        @Override
        public void onPcmReady(String peerId, short[] samples) {
        }

        @Override
        public void onPeerPosition(String peerId, float x, float y, float z) {
        }

        @Override
        public void onDegraded(String reason) {
            degraded.add(reason);
        }

        @Override
        public void onCodecConfigured(String roomCodec) {
        }

        @Override
        public void onTransportFailed(String reason) {
            failed.add(reason);
        }

        @Override
        public void onPeersListed(String[] peerIds) {
            listed.addAll(Arrays.asList(peerIds));
        }
    }

    private VoiceConfig config(TransportMode mode) {
        VoiceConfig config = VoiceClient.defaultConfig("vc_live_test_key", mode);
        // PCM keeps the assertion about transport, not about Concentus being loaded.
        config.useOpus = false;
        config.enableNoiseGate = false;
        config.enableSpatialAudio = false;
        config.udpHandshakeTimeoutSeconds = 2;
        return config;
    }

    /** A token as the relay would push it after a join. */
    private static String udpToken(String host, int port) {
        return "{\"type\":\"udp_token\",\"token\":\"tok-1\",\"host\":\"" + host
            + "\",\"port\":" + port + ",\"room_codec\":\"pcm16\"}";
    }

    private static short[] loud(int samples) {
        short[] frame = new short[samples];
        for (int i = 0; i < samples; i++) frame[i] = (short) (i % 2 == 0 ? 12000 : -12000);
        return frame;
    }

    private static boolean waitFor(BooleanProbe probe, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (probe.isTrue()) return true;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return probe.isTrue();
    }

    private interface BooleanProbe {
        boolean isTrue();
    }

    /** Waits for the AUTO fallback to be announced, i.e. for the handshake to expire. */
    private static boolean waitForDegraded(final Recorder rec, long timeoutMs) {
        return waitFor(new BooleanProbe() {
            @Override
            public boolean isTrue() {
                return !rec.degraded.isEmpty();
            }
        }, timeoutMs);
    }

    /** Waits for the required-mode refusal to be announced. */
    private static boolean waitForFailed(final Recorder rec, long timeoutMs) {
        return waitFor(new BooleanProbe() {
            @Override
            public boolean isTrue() {
                return !rec.failed.isEmpty();
            }
        }, timeoutMs);
    }

    // ── 1. WebSocket mode never binds ────────────────────────────────

    @Test
    public void webSocketModeNeverBindsEvenWhenATokenIsIssued() throws Exception {
        FakeRelay relay = new FakeRelay(true);
        cleanup.add(relay);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.WEBSOCKET);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");

        assertTrue("the mode must forbid the plane", !channel.isUdpAllowed());
        assertTrue("token handler accepts the advertisement", channel.onControlText(udpToken("127.0.0.1", relay.port())));

        // The handshake timeout is 2 s: span it so a wrongful bind would have landed.
        assertTrue("WebSocket mode must not bind", neverBinds(channel, 2600));
        assertEquals("no datagram may reach the relay in WebSocket mode", 0, relay.datagrams.get());
        assertEquals("no handshake may reach the relay in WebSocket mode", 0, relay.handshakeCount.get());

        // Audio still flows — over the control plane, in the same v2 framing.
        assertTrue("v2 must still carry the room", channel.sendCaptured(loud(960)));
        assertTrue("WebSocket mode keeps the audio on the control plane", rec.binaryFrames.get() > 0);
        assertEquals("websocket", channel.transportName());
        assertTrue(rec.failed.isEmpty());
    }

    /** Waits up to {@code timeoutMs} for the plane to come up. */
    private static boolean bindsWithin(final VoiceChannelV2 channel, long timeoutMs) {
        return waitFor(new BooleanProbe() {
            @Override
            public boolean isTrue() {
                return channel.hasUdp();
            }
        }, timeoutMs);
    }

    /** Spans the whole handshake window proving the plane never came up. */
    private static boolean neverBinds(VoiceChannelV2 channel, long windowMs) {
        long deadline = System.currentTimeMillis() + windowMs;
        while (System.currentTimeMillis() < deadline) {
            if (channel.hasUdp()) return false;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !channel.hasUdp();
            }
        }
        return !channel.hasUdp();
    }

    // ── 2. UDP mode refuses the WebSocket carry ──────────────────────

    /**
     * The relay pushes its UDP token at connect — while the client is still in the room
     * the URL handed it — and only re-pushes it at the token's half-life. A channel that
     * binds on the token alone therefore never reaches the fast plane in the room the
     * caller actually joined, and the session stays on WebSocket forever.
     */
    @Test
    public void tokenIssuedBeforeTheRoomBindsWhenTheRoomIsChosen() throws Exception {
        FakeRelay relay = new FakeRelay(true);
        cleanup.add(relay);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);

        channel.onControlText(udpToken("127.0.0.1", relay.port()));
        assertTrue("no room is chosen yet, so no plane may open", neverBinds(channel, 700));

        channel.setRoom("room-42");
        assertTrue("choosing the room completes the bind the token started",
            bindsWithin(channel, 4000));
        assertEquals("udp", channel.transportName());
        assertTrue("the handshake has to reach the relay", relay.handshakeCount.get() > 0);
        assertTrue(rec.failed.isEmpty());
    }

    /**
     * The room's members arrive in the name, not in the audio: the relay answers
     * {@code hello_ack} / {@code join_ack} with a peer list, and a client that waits for
     * a packet before it lists anyone reports an empty call to a room that is full.
     */
    @Test
    public void ackNamesRoomMembersThatHaveNotSpoken() {
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");

        assertTrue(channel.onControlText("{\"type\":\"hello_ack\",\"codec\":\"pcm16\",\"peers\":[\"web-C\",\""
            + config.peerId + "\"]}"));
        assertEquals("the announced roster is the peer list until audio arrives",
            Collections.singletonList("web-C"), rec.listed);

        // An ack answering a room the client already switched away from must not
        // repopulate the list with that room's strangers.
        channel.setRoom("room-43");
        channel.onControlText("{\"type\":\"join_ack\",\"codec\":\"pcm16\",\"room\":\"room-42\","
            + "\"peers\":[\"stale-D\"]}");
        assertFalse("a stale room's roster is ignored", rec.listed.contains("stale-D"));

        channel.onControlText("{\"type\":\"join_ack\",\"codec\":\"pcm16\",\"room\":\"room-43\","
            + "\"peers\":[\"late-E\"]}");
        assertTrue("the current room's roster is taken", rec.listed.contains("late-E"));
    }

    @Test
    public void udpModeRefusesWebSocketAudioCarryWhenThePlaneIsUp() throws Exception {
        FakeRelay relay = new FakeRelay(true);
        cleanup.add(relay);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.UDP);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");
        channel.onControlText(udpToken("127.0.0.1", relay.port()));

        assertTrue("UDP mode binds like AUTO when the relay answers", bindsWithin(channel, 4000));
        assertTrue(channel.sendCaptured(loud(960)));
        assertTrue("audio must arrive as a datagram", waitForDatagrams(relay));
        assertEquals("UDP mode reached the plane, so the control plane carries no audio",
            0, rec.binaryFrames.get());
        assertTrue("a healthy UDP plane is not an error", rec.failed.isEmpty());
        assertEquals("udp", channel.transportName());
    }

    private static boolean waitForDatagrams(final FakeRelay relay) {
        return waitFor(new BooleanProbe() {
            @Override
            public boolean isTrue() {
                return relay.audioCount.get() > 0;
            }
        }, 3000);
    }

    @Test
    public void udpModeDropsAudioInsteadOfCarryingItOverWebSocket() throws Exception {
        // Nothing listens on this port: the handshake can never complete, which is
        // exactly the case AUTO would silently degrade.
        FakeRelay silent = new FakeRelay(false);
        cleanup.add(silent);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.UDP);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");
        assertTrue(channel.isUdpRequired());
        channel.onControlText(udpToken("127.0.0.1", silent.port()));

        for (int i = 0; i < 5; i++) {
            channel.sendCaptured(loud(960));
        }
        assertEquals("UDP mode must not fall back to the control plane for audio",
            0, rec.binaryFrames.get());
        assertTrue("the refusal has to be reported, not swallowed", waitForFailed(rec, 1500));
        assertTrue(String.valueOf(rec.failed), rec.failed.get(0).contains("udp required"));
        assertFalse("nothing was acknowledged by a relay that never answers",
            silent.handshakeCount.get() > 0);

        // Span the handshake timeout: a late ack must not unlock the WebSocket carry.
        assertTrue(neverBinds(channel, 3000));
        channel.sendCaptured(loud(960));
        assertEquals("still no audio over TCP after the window expired", 0, rec.binaryFrames.get());
    }

    @Test
    public void udpModeReportsALoudlyWhenTheRelayAdvertisesNoUsableEndpoint() throws Exception {
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.UDP);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");

        channel.onControlText("{\"type\":\"udp_token\",\"token\":\"tok-1\",\"host\":\"\","
            + "\"port\":0,\"room_codec\":\"pcm16\"}");

        assertFalse(channel.hasUdp());
        assertEquals("a mandatory plane with no endpoint is an error", 1, rec.failed.size());
        assertTrue(rec.failed.get(0), rec.failed.get(0).contains("no usable endpoint"));
        assertTrue("and it must name the overrides that fix it",
            rec.failed.get(0).contains("udpHostOverride"));
        assertEquals(0, rec.binaryFrames.get());
    }

    // ── 3. AUTO still binds on a token ───────────────────────────────

    @Test
    public void autoModeStillBindsWhenTheRelayIssuesAToken() throws Exception {
        FakeRelay relay = new FakeRelay(true);
        cleanup.add(relay);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");

        assertSame(TransportMode.AUTO, config.transportMode);
        channel.onControlText(udpToken("127.0.0.1", relay.port()));

        assertTrue("AUTO is today's behaviour: bind as soon as a token lands",
            bindsWithin(channel, 4000));
        assertEquals(1, relay.handshakeCount.get());
        channel.sendCaptured(loud(960));
        assertTrue(waitForDatagrams(relay));
        assertEquals("bound plane means no WebSocket audio", 0, rec.binaryFrames.get());
        assertEquals("udp", channel.transportName());
    }

    @Test
    public void autoModeFallsBackQuietlyToTheWebSocketWhenUdpNeverComesUp() throws Exception {
        FakeRelay silent = new FakeRelay(false);
        cleanup.add(silent);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");
        channel.onControlText(udpToken("127.0.0.1", silent.port()));

        assertTrue("the handshake window has to expire before the fallback is meaningful",
            waitForDegraded(rec, 4000));
        assertTrue("and the plane stayed down for the whole window", !channel.hasUdp());
        channel.sendCaptured(loud(960));
        assertTrue("AUTO keeps the room audible over the control plane", rec.binaryFrames.get() > 0);
        assertFalse("and says so", rec.degraded.isEmpty());
        assertTrue("AUTO degrades, it does not fail", rec.failed.isEmpty());
        assertEquals("websocket", channel.transportName());
    }

    // ── 4. Override beats the advertisement ──────────────────────────

    @Test
    public void endpointOverrideBeatsTheAdvertisedHostAndPort() throws Exception {
        FakeRelay relay = new FakeRelay(true);
        cleanup.add(relay);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        // The reverse-proxy case measured on the live deployment: the control plane
        // answers on a proxied domain, UDP only answers on the raw public IP. Here the
        // advertisement is the unreachable pair and the override is the working one, so
        // binding proves the override was the endpoint actually used.
        config.udpHostOverride = "127.0.0.1";
        config.udpPortOverride = relay.port();
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");

        int dead = freeUdpPort();
        channel.onControlText(udpToken("127.0.0.1", dead));

        assertTrue("the override must win over the advertisement", bindsWithin(channel, 4000));
        assertEquals("and it is the overridden port that was dialled",
            1, relay.handshakeCount.get());
    }

    /** A port nothing is listening on: a handshake there can only time out. */
    private static int freeUdpPort() throws IOException {
        DatagramSocket probe = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        try {
            return probe.getLocalPort();
        } finally {
            probe.close();
        }
    }

    @Test
    public void overrideToADeadEndpointIsHonouredAndReported() throws Exception {
        FakeRelay relay = new FakeRelay(true);
        cleanup.add(relay);
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        // The other direction: an override is never quietly dropped in favour of a
        // perfectly good advertisement, otherwise the switch would be a suggestion.
        config.udpPortOverride = freeUdpPort();
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);
        channel.setRoom("room-42");
        channel.onControlText(udpToken("127.0.0.1", relay.port()));

        assertTrue("the working advertisement must not be used instead",
            neverBinds(channel, 3000));
        assertEquals("no datagram may reach the advertised relay", 0, relay.datagrams.get());
        assertTrue("and AUTO reports why the plane is down", waitForDegraded(rec, 4000));
        assertTrue("never as an error in AUTO mode", rec.failed.isEmpty());
    }

    @Test
    public void overridesArePureAndPredictable() {
        assertEquals("194.62.43.188", VoiceConfig.resolveUdpHost("callem.cloudfort.ir", "194.62.43.188"));
        assertEquals("callem.cloudfort.ir", VoiceConfig.resolveUdpHost("callem.cloudfort.ir", ""));
        assertEquals("callem.cloudfort.ir", VoiceConfig.resolveUdpHost("callem.cloudfort.ir", "   "));
        assertEquals("", VoiceConfig.resolveUdpHost(null, null));
        assertEquals(1111, VoiceConfig.resolveUdpPort(1111, 0));
        assertEquals(4300, VoiceConfig.resolveUdpPort(1111, 4300));
        assertEquals(1111, VoiceConfig.resolveUdpPort(1111, -1));
    }

    // ── policy matrix ────────────────────────────────────────────────

    @Test
    public void modeMatrixMatchesTheCanonicalContract() {
        assertEquals(TransportMode.AUTO, VoiceConfig.effectiveMode(null, true));
        assertSame(TransportMode.WEBSOCKET, VoiceConfig.effectiveMode(TransportMode.UDP, false));
        assertSame(TransportMode.UDP, VoiceConfig.effectiveMode(TransportMode.UDP, true));

        for (TransportMode mode : TransportMode.values()) {
            boolean legacyOff = !VoiceConfig.allowsUdp(mode, false);
            assertTrue("enableUdp=false must always mean no UDP socket: " + mode, legacyOff);
            assertFalse("enableUdp=false never makes UDP mandatory: " + mode,
                VoiceConfig.requiresUdp(mode, false));
            assertTrue("enableUdp=false keeps the WebSocket carry: " + mode,
                VoiceConfig.carriesAudioOverWebSocket(mode, false));
        }

        assertTrue(VoiceConfig.allowsUdp(TransportMode.AUTO, true));
        assertTrue(VoiceConfig.carriesAudioOverWebSocket(TransportMode.AUTO, true));
        assertFalse(VoiceConfig.requiresUdp(TransportMode.AUTO, true));

        assertFalse(VoiceConfig.allowsUdp(TransportMode.WEBSOCKET, true));
        assertTrue(VoiceConfig.carriesAudioOverWebSocket(TransportMode.WEBSOCKET, true));

        assertTrue(VoiceConfig.allowsUdp(TransportMode.UDP, true));
        assertTrue(VoiceConfig.requiresUdp(TransportMode.UDP, true));
        assertFalse(VoiceConfig.carriesAudioOverWebSocket(TransportMode.UDP, true));
    }

    @Test
    public void socketIsNeverAllocatedInWebSocketMode() throws Exception {
        assertNull("the gate sits at the socket boundary",
            UdpDataChannel.openIfAllowed(TransportMode.WEBSOCKET, true));
        assertNull(UdpDataChannel.openIfAllowed(TransportMode.AUTO, false));
        assertFalse(UdpDataChannel.isAllowedBy(TransportMode.WEBSOCKET, true));

        UdpDataChannel channel = UdpDataChannel.openIfAllowed(TransportMode.UDP, true);
        assertNotNull(channel);
        cleanup.add(channel);
        assertFalse("an allocated-but-unbound plane reports itself as such", channel.isBound());
    }

    @Test
    public void objectConstructionCarriesTheMode() {
        assertSame(TransportMode.UDP, VoiceClient.defaultConfig("vc_live_k", TransportMode.UDP).transportMode);
        assertSame(TransportMode.WEBSOCKET,
            VoiceClient.defaultConfig("vc_live_k", TransportMode.WEBSOCKET).transportMode);
        assertSame("the one-argument form stays AUTO",
            TransportMode.AUTO, VoiceClient.defaultConfig("vc_live_k").transportMode);
        assertSame("a null mode is AUTO, never a crash",
            TransportMode.AUTO, VoiceClient.defaultConfig("vc_live_k", null).transportMode);
        assertEquals("", VoiceClient.defaultConfig("vc_live_k").udpHostOverride);
        assertEquals(0, VoiceClient.defaultConfig("vc_live_k").udpPortOverride);
        assertTrue(VoiceClient.defaultConfig("vc_live_k").useProtocolV2);
    }

    @Test
    public void sessionModeIsSnapshottedOnJoin() {
        Recorder rec = new Recorder();
        VoiceConfig config = config(TransportMode.AUTO);
        VoiceChannelV2 channel = new VoiceChannelV2(config, rec, rec);

        channel.setRoom("room-a");
        assertSame(TransportMode.AUTO, channel.sessionMode());

        // The app flips the switch mid-room: the live session keeps its plane, the
        // next join picks the new one. That is what "no teardown by itself" means.
        config.transportMode = TransportMode.WEBSOCKET;
        assertSame("a live room keeps the mode it joined with", TransportMode.AUTO, channel.sessionMode());
        channel.setRoom("room-b");
        assertSame(TransportMode.WEBSOCKET, channel.sessionMode());
        assertFalse(channel.isUdpAllowed());
        assertFalse(channel.isUdpRequired());
    }
}
