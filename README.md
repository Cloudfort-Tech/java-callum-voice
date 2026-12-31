# Callum.Voice Android SDK — Real-Time Voice Chat Library

A **Java library** for Android real-time voice communication over a Go server (`phonil-opus`).  
All **microphone capture**, **audio playback**, **Opus encoding with in-band FEC**, **UDP data plane**, **WebSocket control channel**, **multi-peer spatial mixing**, **noise gating**, **latency measurement**, and **room management** logic is implemented in this library.

The SDK speaks **protocol v2** (Opus or PCM inside a common framing, carried over authenticated UDP or over the WebSocket) and falls back to the legacy v1 PCM protocol only when the server does not answer the v2 handshake. See [Communication Protocol](#communication-protocol).

---

## Table of Contents

- [Architecture](#architecture)
- [File Structure](#file-structure)
- [Communication Protocol](#communication-protocol)
- [Installation](#installation)
- [Quick Start](#quick-start)
- [Complete Example](#complete-example)
- [API Reference](#api-reference)
- [VoiceConfig](#voiceconfig)
- [VoiceEventListener](#voiceeventlistener)
- [AudioEngine](#audioengine)
- [Permissions](#permissions)
- [Foreground Service](#foreground-service)
- [Important Notes](#important-notes)

---

## Architecture

```
┌──────────────────────────────────────────────────────────┐
│              Callum.Voice Android SDK                    │
│                                                          │
│  ┌─────────────┐     ┌──────────────┐     ┌──────────┐   │
│  │ VoiceClient │───▶│ AudioEngine  │────▶│ Android  │   │
│  │             │◀───│              │◀────│  Audio   │   │
│  │ • WebSocket │     │ • Capture    │     │  APIs    │   │
│  │ • Room Mgmt │     │ • Playback   │     │          │   │
│  │ • Peer Track│     │ • Volume     │     │ • AudioR.│   │
│  │ • Speaking  │     │ • Mixing     │     │ • AudioT.│   │
│  │ • Reconnect │     │ • Power Mgmt │     │          │   │
│  └─────────────┘     └──────────────┘     └──────────┘   │
│         │                                      ▲         │
│         │ WebSocket (PCM 16-bit mono)          │         │
│         ▼                                      │         │
│  ┌─────────────┐                               │         │
│  │  Go Server   │────── PCM Audio ─────────────┘         │
│  │ (phonil-opus)│                                        │
│  └─────────────┘                                         │
└──────────────────────────────────────────────────────────┘
```

### Layers

| Layer | Responsibility |
|-------|---------------|
| **VoiceClient** | Room management, peer tracking, speaking detection, auto-reconnect, v2 negotiation with v1 fallback |
| **VoiceChannelV2** | The v2 session: handshake/ack, authenticated UDP data plane, Opus encode, per-peer decode, loss and concealment counters, RTT ping/pong, spatial exchange |
| **wire/CallumProtocol** | The byte layout shared byte-for-byte with the Go relay, web, .NET, Unity and the other native SDKs |
| **codec/OpusCodec** | Concentus encoder with in-band FEC, DTX and loss-percentage; per-peer decoder with FEC-first gap filling |
| **audio/NoiseGate** | Adaptive noise floor + hangover gate on the microphone path |
| **audio/SpatialField** | Per-peer distance attenuation and stereo gains |
| **AudioEngine** | Android capture (AudioRecord) and playback (AudioTrack), stereo mixing, ring buffers, `audiofx` platform effects |
| **VoiceForegroundService** | Android foreground service to keep voice call alive in background |

The diagram above shows the v1 control path; when v2 comes up, audio and spatial traffic
leaves through `VoiceChannelV2` instead: an authenticated UDP datagram socket carries the
framed packets, and the WebSocket stays open as the control channel and as a byte-identical
fallback carrier for the same framing.

---

## File Structure

```
callum-voice/
├── build.gradle                          # Android library build config (Concentus + OkHttp)
├── src/main/
│   ├── AndroidManifest.xml               # Permissions and service declaration
│   └── java/ir/cloudfort/callum/voice/
│       ├── VoiceClient.java              # Room, peers, speaking detection, v2 negotiation, v1 fallback
│       ├── VoiceChannelV2.java           # Protocol v2 session: UDP data plane, codec, spatial, RTT
│       ├── VoiceConfig.java              # Connection, codec, gate and spatial settings
│       ├── VoiceClientState.java         # Connection states (DISCONNECTED → CONNECTED → IN_ROOM)
│       ├── VoiceEventListener.java       # Event callback interface
│       ├── VoiceStats.java               # Transport, codec, latency, loss and bitrate snapshot
│       ├── AudioEngine.java              # AudioRecord/AudioTrack, stereo mixing, audiofx effects
│       ├── VoiceForegroundService.java   # Android foreground service for background calls
│       ├── audio/NoiseGate.java          # Adaptive floor + hangover gate on the microphone
│       ├── audio/SpatialField.java       # Per-peer distance attenuation and stereo gains
│       ├── codec/OpusCodec.java          # Concentus Opus encoder/decoder with in-band FEC
│       ├── transport/UdpDataChannel.java # Authenticated UDP datagram socket for v2
│       ├── wire/CallumProtocol.java      # v2 framing shared with every other SDK
│       └── wire/CallumPacket.java        # Parsed v2 packet
└── src/test/java/ir/cloudfort/callum/voice/
    ├── wire/CallumProtocolTest.java      # Byte vectors shared with the Go relay and web SDK
    └── codec/OpusCodecTest.java          # Frame sizes, FEC cost, DTX, loss concealment
```

---

## Communication Protocol

### Protocol v2 (default)

The SDK connects the same WebSocket control channel as v1, then opens an
**authenticated UDP data plane** and switches both transports to the v2 framing.

```text
[1B magic=0xCF][1B version=0x02][1B type][1B roomLen][room][1B peerLen][peer][payload]

audio payload: [4B big-endian sequence][Opus packet | int16 little-endian mono PCM]

types: 01 handshake  02 audio  03 spatial  04 ping   05 pong   06 bye   07 ack   08 error
```

- **Room and peer ids are UTF-8** (the Go relay encodes the raw bytes), clamped to the
  one-byte length header on a code-point boundary. Persian room ids work and match every
  other SDK byte-for-byte.
- The framing is identical on UDP datagrams and inside WebSocket binary frames, which is
  what lets a UDP peer and a browser peer exchange audio without a transcoding hop.
- **Handshake** (first UDP packet, JSON payload):
  `{"token","room","peer","proto":2,"codec","frame_ms","spatial","bitrate_bps","client_ts_ns"}`
- **Handshake ack** (JSON payload) returns the authoritative room settings:
  `{"proto","codec","frame_ms","spatial","peers":[...],"server_ts_ns","token_expires_at"}`.
  The SDK transmits whatever the room pins; if it cannot, it raises `onTransportDegraded`
  instead of sending audio peers cannot decode.
- **Audio** carries a 32-bit big-endian sequence so receivers see gaps and run concealment.
- **Spatial** is JSON `{"x","y","z","gain"}`, relayed to the room.
- **Ping/pong** carries 16 bytes big-endian (`client_ts_ns`, `server_ts_ns`), so
  `getLatencyMicros()` is a measured round trip, not an estimate.

`CallumProtocolTest` asserts the exact bytes against the vectors the Go test suite and the
web SDK assert, so the five implementations cannot silently drift apart.

### Transport selection (UDP / WebSocket)

One switch decides what carries audio: `TransportMode`, spelled identically in every Callum
SDK (Unreal `ECallumTransportMode`, .NET/Unity, Swift/Flutter/web). Pick it at construction,
through the config, or at runtime — all three end up in the same place.

```java
// 1. different object construction — the docs one-liner plus the mode
VoiceClient udpOnly = new VoiceClient("vc_live_YOUR_API_KEY", TransportMode.UDP);

// 2. configuration object
VoiceConfig config = VoiceClient.defaultConfig("vc_live_YOUR_API_KEY");
config.transportMode = TransportMode.WEBSOCKET;

// 3. runtime accessor (applies on the next joinRoom, never tears down a live session)
client.setTransportMode(TransportMode.AUTO);
client.setUdpEndpointOverride("194.62.43.188", 1111);
```

| Mode | UDP socket | Audio on the WebSocket | UDP failure |
|------|-----------|------------------------|-------------|
| `AUTO` (default) | opened when the relay issues a `udp_token` | only while UDP is down (today's behaviour) | silent, reported as `onTransportDegraded` |
| `WEBSOCKET` | **never** opened, even on a token | always, byte-identical v2 frames | not applicable |
| `UDP` | required | **never** — frames are dropped, not carried | raised as `onError`, the room is not quietly downgraded |

`enableUdp = false` still means what it always meant: no UDP under any mode
(`VoiceConfig.effectiveMode` folds every mode down to `WEBSOCKET`), so the two switches can
never contradict each other.

**Why the endpoint overrides exist (measured 2026-12-04).** The control plane is served
behind the proxied domain, and the domain does not point at the machine that answers UDP:
`callem.cloudfort.ir` resolves to `185.143.234.64` and `185.143.233.64`, and a v2 handshake
datagram to either on port 1111 got **no answer within 3000 ms**. The same handshake to
`194.62.43.188:1111` answered in **35 ms** with a v2 frame
(`type=0x08`, `{"error":"handshake requires proto=2, token, room and peer"}` — a reverse
proxy carries no UDP). A client that trusts the advertised name alone therefore never
reaches the data plane, so `udpHostOverride` / `udpPortOverride` let it pin the endpoint
independently of the relay advertisement; the override wins in both directions.

`VoiceTransportModeTest` asserts all four behaviours against an in-process fake relay
(13 cases): WebSocket mode sends zero datagrams, UDP mode emits zero control-plane audio
frames and reports the refusal, AUTO still binds on a token and still falls back audibly,
and an override beats the advertisement both ways.

### Codec

`useOpus` (default on) transmits **Opus** with in-band forward error correction, DTX and a
declared expected packet loss; the room's ack decides. Measured on 2026-12-04 with
Concentus 1.0.2 at 48 kHz mono, 20 ms frames, 24 kbps target and FEC on: **85 bytes per
speech frame (~34 kbps)**, and DTX collapses silence to a 1-byte frame — against **768 kbps**
for the same audio as PCM.

### Legacy v1 (fallback)

When the server does not answer the v2 handshake the SDK keeps the v1 path:

```text
ws(s)://{server}/ws?room=__lobby__&peer={peerId}&api_key={apiKey}
[1B RoomLen][RoomID][1B PeerLen][PeerID][PCM Audio Data]
```

- **PCM Format**: 16-bit signed integer, mono, 48 kHz
- Join is a JSON text message: `{"type":"join","room":"room-id","peer":"user-123","sampleRate":48000}`

---

## Installation

### Option A: Maven Central (Recommended)

Add the dependency in your app's `build.gradle`:

```gradle
// app/build.gradle
dependencies {
    implementation 'ir.cloudfort:callum-voice:0.1.1'
}
```

Available on [Maven Central](https://central.sonatype.com/artifact/ir.cloudfort/callum-voice/overview).
Concentus (the pure-Java Opus codec) and OkHttp come in as transitive dependencies; nothing
has to be added by hand.

If the codec is stripped from the classpath (`OpusCodec.isOpusAvailable()` returns false), the
SDK still runs v2 with PCM framing and reports the downgrade through `onTransportDegraded`.

#### The documented quickstart

The snippet on cloudfort.ir/docs/java compiles as written:

```java
import ir.cloudfort.callum.voice.VoiceClient;

VoiceClient client = new VoiceClient("your-api-key");
client.joinRoom("game-lobby");
```

The one-argument constructor defaults to the hosted relay (`callem.cloudfort.ir`),
`AudioEngine` (AudioRecord/AudioTrack), protocol v2 with Opus + UDP, and a generated
peer id. `client.getLatencyMicros()` and `client.getAudioCodec()` are the measured and
negotiated values behind the "Latency | Codec" line — no constant is reported.

Pass an explicit `VoiceConfig` (constructor below) whenever the peer id must survive
reconnects or a room owns identity, because the generated id changes per process.

### Option B: Local Module

Copy the `callum-voice` folder to your Android project root, then add it to your `settings.gradle`:

```gradle
// settings.gradle
include ':app', ':callum-voice'
```

Then in your app's `build.gradle`:

```gradle
// app/build.gradle
dependencies {
    implementation project(':callum-voice')
}
```

### Step 3: Request Permissions

In your Activity or Fragment, request the `RECORD_AUDIO` permission at runtime:

```java
if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
        != PackageManager.PERMISSION_GRANTED) {
    ActivityCompat.requestPermissions(this,
        new String[]{Manifest.permission.RECORD_AUDIO}, 1001);
}
```

---

## Quick Start

```java
import ir.cloudfort.callum.voice.*;

public class VoiceActivity extends AppCompatActivity {
    private VoiceClient client;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_voice);

        // 1. Create audio engine
        AudioEngine audio = new AudioEngine(48000);

        // 2. Create config
        VoiceConfig config = new VoiceConfig();
        config.server = "callem.cloudfort.ir";
        config.apiKey = "vc_live_YOUR_API_KEY";
        config.peerId = "user-" + UUID.randomUUID().toString();
        config.autoReconnect = true;

        // 3. Create client
        client = new VoiceClient(config, audio);

        // 4. Register event listener
        client.addListener(new VoiceEventListener() {
            @Override
            public void onConnected() {
                Log.d("Voice", "Connected to server");
                client.joinRoom("general");
            }

            @Override
            public void onRoomJoined(String roomId) {
                Log.d("Voice", "Joined room: " + roomId);
                client.enableMic();
            }

            @Override
            public void onPeerJoined(String peerId) {
                Log.d("Voice", "Peer joined: " + peerId);
            }

            @Override
            public void onPeerSpeaking(String peerId) {
                Log.d("Voice", "Peer speaking: " + peerId);
            }

            @Override
            public void onError(Exception error) {
                Log.e("Voice", "Error: " + error.getMessage());
            }
        });

        // 5. Connect
        client.connect();
    }

    @Override
    protected void onDestroy() {
        client.dispose();
        super.onDestroy();
    }
}
```

---

## Complete Example

A full-featured voice chat Activity with mic toggle, speaker toggle, and peer list:

```java
package com.example.voicechat;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.UUID;

import ir.cloudfort.callum.voice.*;

public class VoiceActivity extends AppCompatActivity {
    private static final String TAG = "VoiceActivity";
    private static final int PERMISSION_REQUEST_CODE = 1001;

    private VoiceClient client;
    private TextView txtStatus;
    private TextView txtPeers;
    private TextView txtSpeaking;
    private Button btnMic;
    private Button btnSpeaker;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_voice);

        txtStatus = findViewById(R.id.txtStatus);
        txtPeers = findViewById(R.id.txtPeers);
        txtSpeaking = findViewById(R.id.txtSpeaking);
        btnMic = findViewById(R.id.btnMic);
        btnSpeaker = findViewById(R.id.btnSpeaker);

        btnMic.setOnClickListener(v -> toggleMic());
        btnSpeaker.setOnClickListener(v -> toggleSpeaker());

        // Request microphone permission
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSION_REQUEST_CODE);
        } else {
            initVoiceClient();
        }
    }

    private void initVoiceClient() {
        // Create audio engine
        AudioEngine audio = new AudioEngine(48000);

        // Create config
        VoiceConfig config = new VoiceConfig();
        config.server = "callem.cloudfort.ir";
        config.apiKey = "vc_live_YOUR_API_KEY"; // Replace with your API key
        config.peerId = "android-user-" + UUID.randomUUID().toString();
        config.autoReconnect = true;
        config.maxReconnectAttempts = 5;
        config.reconnectDelayMs = 2000;

        // Create client
        client = new VoiceClient(config, audio);

        // Register event listener
        client.addListener(new VoiceEventListener() {
            @Override
            public void onConnected() {
                runOnUiThread(() -> {
                    txtStatus.setText("Connected");
                    client.joinRoom("general");
                });
            }

            @Override
            public void onDisconnected() {
                runOnUiThread(() -> txtStatus.setText("Disconnected"));
            }

            @Override
            public void onReconnecting(int attempt) {
                runOnUiThread(() -> txtStatus.setText("Reconnecting... attempt " + attempt));
            }

            @Override
            public void onAuthFailed(String reason) {
                runOnUiThread(() -> txtStatus.setText("Auth failed: " + reason));
            }

            @Override
            public void onRoomJoined(String roomId) {
                runOnUiThread(() -> {
                    txtStatus.setText("In room: " + roomId);
                    client.enableMic();
                });
            }

            @Override
            public void onRoomLeft(String roomId) {
                runOnUiThread(() -> txtStatus.setText("Left room: " + roomId));
            }

            @Override
            public void onPeerJoined(String peerId) {
                runOnUiThread(() -> {
                    String peers = String.join(", ", client.getPeers());
                    txtPeers.setText("Peers: " + peers);
                });
            }

            @Override
            public void onPeerLeft(String peerId) {
                runOnUiThread(() -> {
                    String peers = String.join(", ", client.getPeers());
                    txtPeers.setText("Peers: " + (peers.isEmpty() ? "None" : peers));
                });
            }

            @Override
            public void onPeerSpeaking(String peerId) {
                runOnUiThread(() -> txtSpeaking.setText(peerId + " is speaking..."));
            }

            @Override
            public void onPeerStopped(String peerId) {
                runOnUiThread(() -> txtSpeaking.setText(""));
            }

            @Override
            public void onMicEnabled() {
                runOnUiThread(() -> btnMic.setText("🎤 Mute"));
            }

            @Override
            public void onMicDisabled() {
                runOnUiThread(() -> btnMic.setText("🎤 Unmute"));
            }

            @Override
            public void onSpeakerEnabled() {
                runOnUiThread(() -> btnSpeaker.setText("🔊 Speaker ON"));
            }

            @Override
            public void onSpeakerDisabled() {
                runOnUiThread(() -> btnSpeaker.setText("🔊 Speaker OFF"));
            }

            @Override
            public void onError(Exception error) {
                runOnUiThread(() -> Log.e(TAG, "Error: " + error.getMessage()));
            }

            @Override
            public void onStateChanged(VoiceClientState newState) {
                Log.d(TAG, "State changed: " + newState);
            }
        });

        // Connect to server
        client.connect();
    }

    private void toggleMic() {
        if (client != null) {
            client.toggleMic();
        }
    }

    private void toggleSpeaker() {
        if (client != null) {
            client.toggleSpeaker();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                initVoiceClient();
            } else {
                txtStatus.setText("Microphone permission denied");
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (client != null) {
            client.dispose();
        }
        super.onDestroy();
    }
}
```

### Layout XML (activity_voice.xml)

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:padding="16dp">

    <TextView
        android:id="@+id/txtStatus"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:text="Disconnected"
        android:textSize="18sp"
        android:textStyle="bold" />

    <TextView
        android:id="@+id/txtPeers"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:text="Peers: None"
        android:layout_marginTop="8dp" />

    <TextView
        android:id="@+id/txtSpeaking"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:layout_marginTop="8dp" />

    <Button
        android:id="@+id/btnMic"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:text="🎤 Unmute"
        android:layout_marginTop="16dp" />

    <Button
        android:id="@+id/btnSpeaker"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:text="🔊 Speaker OFF" />

</LinearLayout>
```

---

## API Reference

### VoiceClient

| Method | Return Type | Description |
|--------|-------------|-------------|
| `connect()` | `void` | Connect to server |
| `disconnect()` | `void` | Disconnect from server |
| `joinRoom(roomId)` | `void` | Join a room |
| `leaveRoom()` | `void` | Leave current room |
| `enableMic()` | `void` | Enable microphone |
| `disableMic()` | `void` | Disable microphone |
| `toggleMic()` | `boolean` | Toggle microphone state, returns new state |
| `enableSpeaker()` | `void` | Enable speaker (Android) |
| `disableSpeaker()` | `void` | Disable speaker |
| `toggleSpeaker()` | `boolean` | Toggle speaker state, returns new state |
| `isPeerSpeaking(peerId)` | `boolean` | Check if peer is speaking |
| `getPeers()` | `Collection<String>` | Get list of peers in room |
| `addListener(listener)` | `void` | Register event listener |
| `removeListener(listener)` | `void` | Remove event listener |
| `setPosition(x, y, z)` | `boolean` | Publish this peer's position to the room (v2 spatial) |
| `setPosition(x, y, z, gain)` | `boolean` | Position plus source gain |
| `setListenerYaw(radians)` | `void` | Rotate the listener so peer pans follow the camera |
| `gainsFor(x, y, z, sourceGain)` | `SpatialField.SpatialGains` | Left/right gains the field computes for a position |
| `setNoiseGateEnabled(enabled)` | `void` | Bypass or restore the microphone gate at runtime |
| `measureLatency()` | `void` | Send a v2 ping now; the answer arrives as `onLatencyMeasured` |
| `VoiceClient(apiKey, mode)` | constructor | The one-liner plus the transport mode — no config object needed |
| `setTransportMode(mode)` | `void` | UDP / WebSocket / AUTO for the audio plane; applies on the next join |
| `getTransportMode()` | `TransportMode` | The mode the next join will use |
| `setUdpEndpointOverride(host, port)` | `void` | Pin the UDP endpoint instead of trusting the relay advertisement |
| `clearUdpEndpointOverride()` | `void` | Go back to the advertised host and port |
| `isUdpRequired()` | `boolean` | Whether audio is forbidden from the WebSocket plane |
| `getStats()` | `VoiceStats` | Transport, codec, latency, loss, bitrate and effect snapshot |
| `dispose()` | `void` | Release resources |

### Properties

| Property | Type | Description |
|----------|------|-------------|
| `getState()` | `VoiceClientState` | Current connection state |
| `isConnected()` | `boolean` | Whether connected to server |
| `isInRoom()` | `boolean` | Whether in a room |
| `isMicEnabled()` | `boolean` | Whether microphone is enabled |
| `isSpeakerEnabled()` | `boolean` | Whether speaker is enabled |
| `getCurrentRoom()` | `String` | Current room ID |
| `getPeers()` | `Collection<String>` | List of peers in room |
| `getTransport()` | `String` | `"udp"` or `"websocket"` for audio traffic |
| `isUsingUdp()` | `boolean` | Whether the authenticated UDP data plane is live |
| `getAudioCodec()` | `String` | `"opus"` or `"pcm16"` as the room pinned it |
| `getLatencyMicros()` | `long` | Measured round-trip time in microseconds (0 until sampled) |
| `getLatencyMs()` | `double` | Same measurement in milliseconds |
| `getMicrophoneLevel()` | `double` | Mic RMS (0–1) as the noise gate sees it |
| `getDegradedReason()` | `String` | Why v2 did not come up, or `null` |

---

## VoiceConfig

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `server` | `String` | — | Server address (e.g., `callem.cloudfort.ir`) |
| `apiKey` | `String` | — | API key (`vc_live_...`) |
| `peerId` | `String` | — | Unique peer identifier |
| `useTls` | `Boolean` | `null` | `null` = WSS, except for `localhost`, `*.local` and bare IP addresses; set `false` for a plain relay behind a domain name |
| `sampleRate` | `int` | `48000` | Audio sample rate (Hz) |
| `autoReconnect` | `boolean` | `true` | Auto reconnect on disconnect |
| `maxReconnectAttempts` | `int` | `5` | Maximum reconnect attempts |
| `reconnectDelayMs` | `long` | `2000` | Delay between attempts (ms) |
| `echoCancellation` | `boolean` | `true` | Request the platform AEC (attached only if the device exposes it) |
| `noiseSuppression` | `boolean` | `true` | Request the platform noise suppressor |
| `autoGainControl` | `boolean` | `true` | Request the platform AGC |
| `useProtocolV2` | `boolean` | `true` | Speak protocol v2 (falls back to v1 when the server refuses) |
| `transportMode` | `TransportMode` | `AUTO` | Which transport carries audio: `AUTO`, `WEBSOCKET`, `UDP` (see [Transport selection](#transport-selection-udp--websocket)) |
| `udpHostOverride` | `String` | `""` | Pin the UDP data-plane host; empty = the host the relay advertises |
| `udpPortOverride` | `int` | `0` | Pin the UDP data-plane port; 0 = the advertised port |
| `enableUdp` | `boolean` | `true` | Legacy kill switch: `false` forces `WEBSOCKET` whatever `transportMode` says |
| `udpHandshakeTimeoutSeconds` | `int` | `5` | How long to wait for the UDP ack before using the WebSocket carrier |
| `useOpus` | `boolean` | `true` | Transmit Opus when the room pins it; `false` keeps PCM inside v2 framing |
| `opusFrameMilliseconds` | `int` | `20` | Frame size — one of 2.5/5/10/20/40/60 ms |
| `opusBitrate` | `int` | `24000` | Opus target bitrate (bits/s) |
| `opusComplexity` | `int` | `10` | Encoder complexity 0–10 (`-1` keeps the codec default) |
| `enableOpusFec` | `boolean` | `true` | Ask for in-band forward error correction in every packet |
| `expectedPacketLossPercent` | `int` | `10` | Loss the encoder sizes FEC for (libopus takes 0–100) |
| `enableOpusDtx` | `boolean` | `false` | Discontinuous transmission: skip silence instead of encoding it |
| `enableNoiseGate` | `boolean` | `true` | Gate the microphone before the encoder |
| `noiseGateThreshold` | `double` | `0.012` | RMS (0–1) at which the gate opens; `0` keeps the adaptive floor |
| `noiseGateHangoverMs` | `long` | `220` | How long the gate stays open after speech stops |
| `enableSpatialAudio` | `boolean` | `true` | Exchange positions and pan remote peers |
| `spatialMinDistance` | `float` | `1` | Full level within this distance |
| `spatialMaxDistance` | `float` | `60` | Fully attenuated beyond this distance |

---

## VoiceEventListener

All methods have default empty implementations, so you only override what you need:

| Method | Description |
|--------|-------------|
| `onConnected()` | Connection established |
| `onDisconnected()` | Connection lost |
| `onReconnecting(int attempt)` | Reconnection attempt (with attempt number) |
| `onAuthFailed(String reason)` | Authentication failed |
| `onRoomJoined(String roomId)` | Joined a room |
| `onRoomLeft(String roomId)` | Left a room |
| `onPeerJoined(String peerId)` | New peer joined |
| `onPeerLeft(String peerId)` | Peer left |
| `onPeerSpeaking(String peerId)` | Peer started speaking |
| `onPeerStopped(String peerId)` | Peer stopped speaking |
| `onMicEnabled()` | Microphone enabled |
| `onMicDisabled()` | Microphone disabled |
| `onSpeakerEnabled()` | Speaker enabled |
| `onSpeakerDisabled()` | Speaker disabled |
| `onError(Exception error)` | Error occurred |
| `onStateChanged(VoiceClientState newState)` | Connection state changed |
| `onTransportDegraded(String reason)` | v2 could not fully come up (UDP refused, Opus unavailable) |
| `onCodecChanged(String codec)` | The room pinned `"opus"` or `"pcm16"` |
| `onLatencyMeasured(long latencyMicros)` | A v2 ping/pong round trip completed |
| `onPeerMoved(String peerId, float x, float y, float z)` | A peer published a new position |

---

## AudioEngine

The `AudioEngine` class handles all audio capture and playback on Android:

### Constructor

```java
AudioEngine audio = new AudioEngine(48000); // 48 kHz sample rate
```

### Key Features

- **AudioRecord** for microphone capture (VOICE_COMMUNICATION source)
- **AudioTrack** for speaker playback (VOICE_COMMUNICATION usage)
- **Ring buffers** for jitter absorption (~2s per peer)
- **Multi-peer mixing** with automatic volume scaling
- **Stereo mix with per-peer gains** — spatial placement, slew-limited so gains cannot click
- **Platform effects** — `NoiseSuppressor`, `AcousticEchoCanceler`, `AutomaticGainControl`
  attached when the device exposes them, and only then reported as applied
- **Speaker routing** (earpiece vs loudspeaker)
- **Wake lock** to keep CPU alive during calls

### Methods

| Method | Description |
|--------|-------------|
| `startCapture()` | Start microphone capture |
| `stopCapture()` | Stop microphone capture |
| `startPlayback()` | Start playback engine |
| `stopPlayback()` | Stop playback engine |
| `enqueuePeerAudio(peerId, samples)` | Enqueue decoded audio from a remote peer |
| `setPeerGains(peerId, left, right)` | Pan a peer in the stereo field (from `SpatialField`) |
| `removePeer(peerId)` | Remove peer's audio buffers |
| `clearPeers()` | Clear all peer buffers |
| `setPlaybackVolume(volume)` | Set playback volume (0.0 to 2.0) |
| `setSpeakerphoneOn(on)` | Route audio to speaker or earpiece |
| `setPlatformEffects(aec, ns, agc)` | Request the device effects; check what attached below |
| `isEchoCancellationApplied()` / `isNoiseSuppressionApplied()` / `isAutoGainControlApplied()` | Whether the effect really got attached on this device |
| `missingPlatformEffects()` | Which requested effects the device does not expose |
| `keepScreenAwake(context)` | Acquire wake lock |
| `releaseScreenAwake()` | Release wake lock |
| `dispose()` | Release all resources |

---

## Permissions

### Required Permissions

The SDK automatically declares these permissions in `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
```

### Runtime Permission Request

You **must** request `RECORD_AUDIO` permission at runtime before calling `enableMic()`:

```java
if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
        != PackageManager.PERMISSION_GRANTED) {
    ActivityCompat.requestPermissions(this,
        new String[]{Manifest.permission.RECORD_AUDIO}, 1001);
}
```

---

## Foreground Service

The SDK includes `VoiceForegroundService` to keep the voice call alive when the app is in the background.

### How It Works

- Automatically started when you call `audio.keepScreenAwake(context)`
- Shows a persistent notification: "Voice Call - Connected to voice chat"
- Keeps the CPU awake with a partial wake lock
- Declared in `AndroidManifest.xml` with `foregroundServiceType="microphone"`

### Customizing the Notification

To customize the notification, edit `VoiceForegroundService.java`:

```java
private Notification buildNotification() {
    return new NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Your App Name")
        .setContentText("In voice call")
        .setSmallIcon(R.drawable.your_icon) // Use your app icon
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOngoing(true)
        .setShowWhen(false)
        .build();
}
```

---

## Important Notes

### Audio Format

**v2 with Opus (default when the room pins it):**
- **Opus**, 48 kHz mono, 20 ms frames, 24 kbps target, in-band FEC + DTX available
- Measured on 2026-12-04 against Concentus 1.0.2: **~34 kbps of speech** (85 bytes per
  20 ms frame with FEC) and 1-byte frames on silence once DTX settles

**v2 with PCM, and the v1 fallback:**
- **PCM 16-bit signed integer**, little-endian, mono, 48,000 Hz
- **Bitrate**: 768 kbps (48000 × 16 × 1)

### Latency

`getLatencyMicros()` is a **measured** v2 ping/pong round trip, not a constant. What the SDK
guarantees is the transport shape: UDP with no retransmission queue ahead of audio, 20 ms
frames, and a jitter buffer sized by the ring buffers. Any end-to-end figure depends on the
device, the capture path and the network, so the SDK reports the measurement it took rather
than asserting a number.

### Minimum Android Version

- **minSdk 23** (Android 6.0 Marshmallow)
- The pure-Java packages (`wire`, `codec`, `audio`, `transport`) are executed on a plain JVM in
  the unit tests; the Android-specific paths require a device and are not covered by those tests

### Dependencies

- **OkHttp 4.12.0** — WebSocket control channel and v1 audio fallback
- **Concentus 1.0.2** (`io.github.jaredmdobson:concentus`) — pure-Java libopus port, no native
  library, so the codec behaves identically on every device. Android's own `MediaCodec`
  `audio/opus` was ruled out: AOSP's encoder hard-codes `OPUS_SET_DTX(0)` and never sets
  in-band FEC, so the FEC and DTX settings could not reach the encoder at all, and the encoder
  is only documented from Android 10 while this SDK supports API 23
- **AndroidX Annotation** — Nullability annotations
- **JUnit 4.13.2** (test only) — wire vectors and codec behaviour

### Thread Safety

- All event callbacks are dispatched on the **main (UI) thread**
- You can safely update UI directly in event handlers
- Audio capture and playback run on background threads

### Lifecycle Management

- Call `client.dispose()` in `onDestroy()` to release all resources
- The SDK automatically stops mic, playback, and WebSocket on disconnect
- Foreground service is stopped automatically when you call `audio.releaseScreenAwake()`

### Server

The Go server (`phonil-opus`) is available at `callem.cloudfort.ir`.  
For self-hosting, refer to the server's repository.

### API Key Security

- **Never** expose your API key in public repositories
- Use environment variables or secure storage in production
- If compromised, regenerate the key from the admin dashboard

---

## Comparison with C# SDK

This Java SDK and the C# `Callum.Voice` library implement the same protocol v2, so a Java peer
and a C#/MAUI/Unity peer interoperate byte-for-byte:

| Feature | C# SDK | Java SDK |
|---------|--------|----------|
| VoiceClient | ✅ | ✅ |
| VoiceConfig | ✅ | ✅ |
| VoiceClientState | ✅ | ✅ |
| IAudioEngine interface | ✅ | ❌ (AudioEngine is concrete) |
| AudioEngine (platform audio) | ✅ | ✅ |
| WebSocket | ClientWebSocket | OkHttp |
| Events | C# events | VoiceEventListener interface |
| Foreground Service | ✅ | ✅ |
| Speaking Detection | ✅ | ✅ |
| Auto-Reconnect | ✅ | ✅ |
| Multi-Peer Mixing | ✅ | ✅ |
| Jitter Buffer | ✅ | ✅ |
| Protocol v2 framing | ✅ | ✅ |
| Authenticated UDP data plane | ✅ (`UdpClient`) | ✅ (`DatagramSocket`) |
| Opus + in-band FEC + DTX | ✅ (Concentus) | ✅ (Concentus) |
| FEC-first gap concealment | ✅ | ✅ |
| Noise gate | ✅ | ✅ |
| Platform AEC/NS/AGC reporting | n/a | ✅ |
| Spatial field + stereo mix | ✅ | ✅ |
| Measured RTT | ✅ | ✅ |
| Wire vectors under test | ✅ | ✅ |

### Key Differences

1. **No IAudioEngine interface** — Java SDK uses concrete `AudioEngine` class (Android-only)
2. **OkHttp instead of ClientWebSocket** — More reliable on Android
3. **VoiceEventListener interface** — Instead of C#-style events
4. **Handler-based threading** — All callbacks on main thread via `Handler(Looper.getMainLooper())`

---

## License

MIT

---

## Support

For issues, questions, or contributions, please contact the Cloudfort team.
