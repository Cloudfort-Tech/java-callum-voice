package ir.cloudfort.callum.voice;

/**
 * Event listener interface for VoiceClient events.
 * Implement this interface to receive voice chat events.
 */
public interface VoiceEventListener {
    /** Connection established. */
    default void onConnected() {}

    /** Connection lost. */
    default void onDisconnected() {}

    /** Reconnection attempt in progress. */
    default void onReconnecting(int attempt) {}

    /** Authentication failed (invalid API key or suspended account). */
    default void onAuthFailed(String reason) {}

    /** Joined a room. */
    default void onRoomJoined(String roomId) {}

    /** Left a room. */
    default void onRoomLeft(String roomId) {}

    /** New peer joined the room. */
    default void onPeerJoined(String peerId) {}

    /** Peer left the room. */
    default void onPeerLeft(String peerId) {}

    /** Peer started speaking. */
    default void onPeerSpeaking(String peerId) {}

    /** Peer stopped speaking. */
    default void onPeerStopped(String peerId) {}

    /** Microphone enabled. */
    default void onMicEnabled() {}

    /** Microphone disabled. */
    default void onMicDisabled() {}

    /** Speaker enabled (Android). */
    default void onSpeakerEnabled() {}

    /** Speaker disabled (Android). */
    default void onSpeakerDisabled() {}

    /** Error occurred. */
    default void onError(Exception error) {}

    /** Connection state changed. */
    default void onStateChanged(VoiceClientState newState) {}

    /**
     * The v2 upgrade or the UDP data plane did not come up; audio keeps flowing
     * over the WebSocket control channel in the same framing.
     */
    default void onTransportDegraded(String reason) {}

    /** The room's negotiated codec changed ("opus" or "pcm16"). */
    default void onCodecChanged(String codec) {}

    /** A fresh round-trip measurement, in microseconds. */
    default void onLatencyMeasured(long latencyMicros) {}

    /** A remote peer reported a new position in the spatial field. */
    default void onPeerMoved(String peerId, float x, float y, float z) {}
}
