package ir.cloudfort.callum.voice.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;

import ir.cloudfort.callum.voice.wire.CallumPacket;
import ir.cloudfort.callum.voice.wire.CallumProtocol;

public class UdpDataChannelTest {
    @Test
    public void aLostHandshakeIsSentAgain() throws Exception {
        try (DatagramSocket relay = new DatagramSocket(0); UdpDataChannel channel = new UdpDataChannel()) {
            relay.setSoTimeout(5000);
            Thread server = new Thread(() -> {
                try {
                    DatagramPacket in = new DatagramPacket(new byte[2048], 2048);
                    relay.receive(in); // the first one is "lost"
                    in.setLength(2048);
                    relay.receive(in);
                    CallumPacket hs = CallumProtocol.tryDecode(in.getData(), 0, in.getLength());
                    assertEquals(CallumProtocol.TYPE_HANDSHAKE, hs.getType());
                    byte[] ack = CallumProtocol.encode(CallumProtocol.TYPE_ACK, "game", "me",
                        "{\"proto\":2,\"codec\":\"opus\"}".getBytes(StandardCharsets.UTF_8));
                    relay.send(new DatagramPacket(ack, ack.length, in.getSocketAddress()));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            server.start();
            assertTrue(channel.bind("127.0.0.1", relay.getLocalPort(), "t", "game", "me", "opus", 20, false, 4000));
            assertTrue(channel.isBound());
            server.join();
        }
    }
}
