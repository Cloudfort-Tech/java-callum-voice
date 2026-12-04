package ir.cloudfort.callum.voice;

/**
 * Which transport carries the audio data plane. One switch, three settings,
 * identical in every Callum SDK (Unreal {@code ECallumTransportMode}, .NET/Unity,
 * Swift/Flutter/web) so a value chosen on one platform means the same on another.
 *
 * <p>The control plane (WebSocket) always runs: authentication, room joins,
 * spatial bookkeeping and the {@code udp_token} handshake all travel over it.
 * This mode only decides what happens to <em>audio frames</em> once the relay
 * hands out a UDP token.
 *
 * @see VoiceConfig#transportMode
 */
public enum TransportMode {
    /**
     * Default, and today's behaviour: bind the UDP data plane when the relay
     * issues a token, and if the UDP handshake never completes keep the audio on
     * the WebSocket with the exact same v2 framing. A session therefore degrades
     * silently instead of going dead — the price of which is reported through
     * {@code onTransportDegraded} and {@link VoiceClient#getTransport()}.
     */
    AUTO,

    /**
     * Never open a UDP socket, even when the relay issues a token. The v2 frames
     * put on the WebSocket are byte-identical to the ones AUTO falls back to, so
     * a WebSocket-only peer interoperates with UDP peers in the same room. Use
     * this to A/B the data plane or to work around a network that drops UDP.
     */
    WEBSOCKET,

    /**
     * The UDP plane is required: audio frames are never carried over the
     * WebSocket, and a failure to establish UDP is reported as an error instead
     * of being silently degraded. The microphone stays quiet rather than
     * trickling audio through TCP head-of-line blocking.
     */
    UDP
}
