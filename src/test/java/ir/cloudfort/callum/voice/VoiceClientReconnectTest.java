package ir.cloudfort.callum.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

/** Runs the real client against a local WebSocket relay that drops and refuses it. */
public class VoiceClientReconnectTest {
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final List<WebSocket> sockets = new CopyOnWriteArrayList<>();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService callbacks = Executors.newSingleThreadScheduledExecutor();
    private MockWebServer relay;
    private VoiceClient client;
    private VoiceConfig config;

    private static final class SilentAudio extends AudioEngine {
        @Override
        public void startCapture() { }

        @Override
        public void stopCapture() { }

        @Override
        public void startPlayback() { }

        @Override
        public void stopPlayback() { }
    }

    private MockResponse accept() {
        return new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                sockets.add(ws);
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                received.add(text);
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, null);
            }
        });
    }

    @Before
    public void setUp() throws Exception {
        relay = new MockWebServer();
        relay.start();
        config = VoiceClient.defaultConfig("test-key", TransportMode.WEBSOCKET);
        config.server = "127.0.0.1:" + relay.getPort();
        config.reconnectDelayMs = 20;
        config.maxReconnectAttempts = 3;
        client = new VoiceClient(config, new SilentAudio(), new VoiceClient.CallbackThread() {
            private volatile Runnable cancelled;

            @Override
            public void post(Runnable task) {
                callbacks.execute(task);
            }

            @Override
            public void postDelayed(Runnable task, long delayMs) {
                cancelled = null;
                callbacks.schedule(() -> {
                    if (cancelled != task) task.run();
                }, delayMs, TimeUnit.MILLISECONDS);
            }

            @Override
            public void removeCallbacks(Runnable task) {
                cancelled = task;
            }
        });
        client.addListener(new VoiceEventListener() {
            @Override
            public void onReconnecting(int attempt) {
                events.add("reconnecting " + attempt);
            }

            @Override
            public void onAuthFailed(String reason) {
                events.add("auth");
            }

            @Override
            public void onError(Exception error) {
                events.add("error " + error.getMessage());
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        client.dispose();
        relay.shutdown();
        callbacks.shutdownNow();
    }

    private static void await(String what, BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue("timed out waiting for " + what, System.nanoTime() < end);
            Thread.sleep(5);
        }
    }

    private void drop() {
        sockets.get(0).close(1001, "restarting");
    }

    private long count(String part) {
        return received.stream().filter(m -> m.contains(part)).count();
    }

    private void joinGame() throws Exception {
        relay.enqueue(accept());
        client.connect();
        await("connect", client::isConnected);
        client.joinRoom("game");
        client.enableMic();
        await("join", () -> count("\"join\"") == 1);
    }

    @Test
    public void failedAttemptsAreRetriedAndTheRoomIsRemembered() throws Exception {
        joinGame();
        relay.enqueue(new MockResponse().setResponseCode(503));
        relay.enqueue(new MockResponse().setResponseCode(503));
        relay.enqueue(accept());
        drop();

        await("rejoin", () -> count("\"join\"") == 2);
        await("mic", client::isMicEnabled);
        assertEquals("game", client.getCurrentRoom());
        assertTrue(client.isInRoom());
        await("three attempts", () -> events.contains("reconnecting 3"));
    }

    @Test
    public void itGivesUpAfterTheConfiguredAttempts() throws Exception {
        joinGame();
        for (int i = 0; i < 4; i++) relay.enqueue(new MockResponse().setResponseCode(503));
        drop();
        await("giving up", () -> client.getState() == VoiceClientState.DISCONNECTED && relay.getRequestCount() == 4);
        Thread.sleep(100);
        assertEquals("first connection plus three retries", 4, relay.getRequestCount());
    }

    @Test
    public void disconnectCancelsAPendingReconnectAndConnectStillWorksLater() throws Exception {
        config.reconnectDelayMs = 100;
        joinGame();
        drop();
        await("reconnecting", () -> client.getState() == VoiceClientState.RECONNECTING);
        client.disconnect();
        Thread.sleep(200);
        assertEquals(1, relay.getRequestCount());
        assertEquals(VoiceClientState.DISCONNECTED, client.getState());
        assertTrue("disconnect must not switch the setting off", config.autoReconnect);

        relay.enqueue(accept());
        client.connect();
        await("connect again", client::isConnected);
        assertFalse("an explicit disconnect forgets the room", client.isInRoom());
    }

    @Test
    public void aRefusedKeyIsNotRetried() throws Exception {
        joinGame();
        relay.enqueue(new MockResponse().setResponseCode(401));
        drop();
        await("auth failure", () -> events.contains("auth"));
        Thread.sleep(100);
        assertEquals(2, relay.getRequestCount());
        assertEquals(VoiceClientState.DISCONNECTED, client.getState());
    }

    @Test
    public void leavingTellsTheRelayButSwitchingRoomsOnlyJoins() throws Exception {
        joinGame();
        client.joinRoom("other");
        await("switch", () -> count("\"join\"") == 2);
        assertEquals(0, count("\"leave\""));
        client.leaveRoom();
        await("leave", () -> count("\"leave\"") == 1);
    }

    @Test
    public void aRefusedJoinIsUndoneAndReported() throws Exception {
        joinGame();
        sockets.get(0).send("{\"type\":\"error\",\"request\":\"join\",\"room\":\"game\",\"error\":\"room full\"}");
        await("error", () -> events.stream().anyMatch(e -> e.contains("room full")));
        assertFalse(client.isInRoom());
        assertTrue(client.isConnected());
    }

    @Test
    public void namedHostsDefaultToTls() {
        assertTrue(VoiceClient.defaultsToTls("callem.cloudfort.ir"));
        assertTrue(VoiceClient.defaultsToTls("relay.example.com:8443"));
        assertFalse(VoiceClient.defaultsToTls("localhost:1111"));
        assertFalse(VoiceClient.defaultsToTls("10.0.2.2:1111"));
        assertFalse(VoiceClient.defaultsToTls("[::1]:1111"));
    }
}
