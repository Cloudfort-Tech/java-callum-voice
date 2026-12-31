package ir.cloudfort.callum.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * The Android docs advertise {@code new VoiceClient("your-api-key")} followed by
 * {@code joinRoom("game-lobby")}. These assertions keep the defaults behind that
 * one-argument form honest: the hosted relay, v2 on, and a peer id inside the
 * 255-byte wire limit.
 */
public class VoiceClientDefaultsTest {

    @Test
    public void oneArgumentFormPointsAtTheDocumentedRelay() {
        VoiceConfig config = VoiceClient.defaultConfig("vc_live_test_key");
        assertEquals("callem.cloudfort.ir", config.server);
        assertEquals("vc_live_test_key", config.apiKey);
        assertTrue("peer id must be generated", config.peerId != null && !config.peerId.isEmpty());
        assertTrue("the docs promise protocol v2", config.useProtocolV2);
        assertTrue("the docs promise UDP", config.enableUdp);
        assertTrue("the docs promise Opus", config.useOpus);
    }

    @Test
    public void generatedPeerIdFitsTheWireLimit() {
        VoiceConfig config = VoiceClient.defaultConfig(" vc_live_padded ");
        assertTrue("wire limit is 255 bytes", config.peerId.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 255);
        assertEquals("vc_live_padded", config.apiKey);
    }

    @Test
    public void missingApiKeyFailsInsteadOfConnectingAnonymously() {
        try {
            VoiceClient.defaultConfig(null);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // documented behaviour
        }
        try {
            VoiceClient.defaultConfig("   ");
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // documented behaviour
        }
    }

    /**
     * A mobile call that is inaudible reads as "no audio comes back", and on Android the usual
     * cause is the route: {@code MODE_IN_COMMUNICATION} sends playback to the earpiece unless
     * the app asks for the loudspeaker. The engine therefore defaults to the speaker, and the
     * choice has to survive being made <em>before</em> an AudioTrack exists — earlier it was
     * dropped on the floor, because routing needed a live track and nothing re-applied it when
     * one was finally built. {@code VoiceClient} itself cannot be constructed on a plain JVM (a
     * main-thread {@code Handler}), so this asserts the route the client inherits, on the engine.
     */
    @Test
    public void loudspeakerIsTheDefaultAndTheChoiceIsRememberedBeforeATrackExists() {
        AudioEngine engine = new AudioEngine();
        assertTrue("mobile playback defaults to the loudspeaker", engine.preferSpeaker());

        engine.setSpeakerphoneOn(false);
        assertFalse("an earpiece request made with no track built is stored, not lost",
            engine.preferSpeaker());

        engine.setSpeakerphoneOn(true);
        assertTrue("the host can go back to the speaker", engine.preferSpeaker());
    }
}
