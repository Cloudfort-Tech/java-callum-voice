package ir.cloudfort.callum.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Android audio engine using AudioRecord (capture) and AudioTrack (playback).
 * Handles microphone input, speaker output, and multi-peer audio mixing.
 */
public class AudioEngine {
    private static final String TAG = "AudioEngine";
    private static final int PEER_RING_CAPACITY = 96000; // ~2s at 48 kHz
    private static final int FRAME_SAMPLES = 960;        // 20ms at 48 kHz
    private static final int JITTER_FRAMES = 4;          // 80ms jitter buffer
    private static final int MIX_SAMPLES = FRAME_SAMPLES * JITTER_FRAMES; // 3840
    /** Fraction of the remaining gain error closed per mixer callback. */
    private static final float GAIN_SLEW = 0.25f;

    /**
     * Ring buffer for peer audio data.
     */
    private static class PeerRing {
        private final short[] buffer = new short[PEER_RING_CAPACITY];
        private int writePos = 0;
        private int length = 0;
        private final Object lock = new Object();
        private float leftGain = 1f;
        private float rightGain = 1f;
        private float targetLeft = 1f;
        private float targetRight = 1f;

        public void enqueue(short[] samples) {
            synchronized (lock) {
                if (length + samples.length > PEER_RING_CAPACITY) {
                    int drop = length + samples.length - PEER_RING_CAPACITY;
                    length -= drop;
                }
                for (int i = 0; i < samples.length; i++) {
                    buffer[(writePos + i) % PEER_RING_CAPACITY] = samples[i];
                }
                writePos = (writePos + samples.length) % PEER_RING_CAPACITY;
                length += samples.length;
            }
        }

        /**
         * Add this peer's queued audio into a stereo interleaved mix buffer with
         * its spatial gains. Accumulating rather than replacing is what lets more
         * than one peer be heard at a time.
         *
         * @param interleaved L,R,L,R… destination
         * @param maxFrames   frames (not samples) to consume
         * @return frames mixed
         */
        public int mixIntoStereo(short[] interleaved, int maxFrames) {
            synchronized (lock) {
                int frames = Math.min(length, maxFrames);
                if (frames == 0) return 0;

                // Slew toward the target so a peer crossing the field does not
                // step-click. One step per call, which is one mixer callback.
                leftGain += (targetLeft - leftGain) * GAIN_SLEW;
                rightGain += (targetRight - rightGain) * GAIN_SLEW;

                int start = (writePos - length + PEER_RING_CAPACITY) % PEER_RING_CAPACITY;
                int capacity = interleaved.length / 2;
                for (int i = 0; i < frames; i++) {
                    short sample = buffer[(start + i) % PEER_RING_CAPACITY];
                    int frame = i;
                    if (frame >= capacity) break;
                    interleaved[frame * 2] = addClamped(interleaved[frame * 2], sample * leftGain);
                    interleaved[frame * 2 + 1] = addClamped(interleaved[frame * 2 + 1], sample * rightGain);
                }
                length -= frames;
                return frames;
            }
        }

        static short addClamped(short current, double addition) {
            double sum = current + addition;
            if (sum > Short.MAX_VALUE) return Short.MAX_VALUE;
            if (sum < Short.MIN_VALUE) return Short.MIN_VALUE;
            return (short) sum;
        }

        /** Spatial placement for this peer; the mixer slews toward it. */
        public void setGains(float left, float right) {
            synchronized (lock) {
                targetLeft = left;
                targetRight = right;
            }
        }

        public int available() {
            synchronized (lock) {
                return length;
            }
        }

        public void clear() {
            synchronized (lock) {
                writePos = 0;
                length = 0;
            }
        }
    }

    private final int sampleRate;
    private final ConcurrentHashMap<String, PeerRing> peerQueues = new ConcurrentHashMap<>();

    private AudioRecord recorder;
    private AudioTrack player;
    private Thread captureThread;
    private Thread playbackThread;
    private volatile boolean captureRunning;
    private volatile boolean playbackRunning;

    private PowerManager.WakeLock wakeLock;
    private float volume = 1.0f;

    /**
     * Loudspeaker preference, applied as soon as the AudioTrack exists. Null means the host
     * has not chosen: MODE_IN_COMMUNICATION routes to the earpiece unless the app says
     * otherwise, which reads as "nothing comes back" on a phone nobody holds to its ear, so
     * the loudspeaker is the default and the host can still ask for the earpiece.
     */
    private Boolean speakerPreferred;

    /**
     * Platform pre-processing on the capture path. Whether each effect exists at
     * all is a device property, so the applied state is readable rather than
     * assumed: VOICE_COMMUNICATION asks for the call profile, and android.media
     * .audiofx attaches the individual processors when the device offers them.
     */
    private android.media.audiofx.AcousticEchoCanceler echoCanceler;
    private android.media.audiofx.NoiseSuppressor noiseSuppressor;
    private android.media.audiofx.AutomaticGainControl gainControl;
    private boolean echoCancellationRequested = true;
    private boolean noiseSuppressionRequested = true;
    private boolean autoGainControlRequested = true;

    private AudioCapturedListener audioCapturedListener;
    private ErrorListener errorListener;

    /** Request the platform processors before startCapture(); all default to on. */
    public void setPlatformEffects(boolean echoCancellation, boolean noiseSuppression, boolean autoGainControl) {
        echoCancellationRequested = echoCancellation;
        noiseSuppressionRequested = noiseSuppression;
        autoGainControlRequested = autoGainControl;
    }

    /** True only when the device exposes an echo canceler and it was attached. */
    public boolean isEchoCancellationApplied() {
        return echoCanceler != null && echoCanceler.getEnabled();
    }

    public boolean isNoiseSuppressionApplied() {
        return noiseSuppressor != null && noiseSuppressor.getEnabled();
    }

    public boolean isAutoGainControlApplied() {
        return gainControl != null && gainControl.getEnabled();
    }

    /** A requested effect the hardware does not provide, e.g. "noiseSuppression". */
    public List<String> missingPlatformEffects() {
        List<String> missing = new ArrayList<>();
        if (echoCancellationRequested && !isEchoCancellationApplied()) missing.add("echoCancellation");
        if (noiseSuppressionRequested && !isNoiseSuppressionApplied()) missing.add("noiseSuppression");
        if (autoGainControlRequested && !isAutoGainControlApplied()) missing.add("autoGainControl");
        return missing;
    }

    private void attachPlatformEffects(int sessionId) {
        try {
            if (echoCancellationRequested
                && android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                echoCanceler = android.media.audiofx.AcousticEchoCanceler.create(sessionId);
                if (echoCanceler != null) echoCanceler.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "AcousticEchoCanceler unavailable: " + e.getMessage());
        }
        try {
            if (noiseSuppressionRequested
                && android.media.audiofx.NoiseSuppressor.isAvailable()) {
                noiseSuppressor = android.media.audiofx.NoiseSuppressor.create(sessionId);
                if (noiseSuppressor != null) noiseSuppressor.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "NoiseSuppressor unavailable: " + e.getMessage());
        }
        try {
            if (autoGainControlRequested
                && android.media.audiofx.AutomaticGainControl.isAvailable()) {
                gainControl = android.media.audiofx.AutomaticGainControl.create(sessionId);
                if (gainControl != null) gainControl.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "AutomaticGainControl unavailable: " + e.getMessage());
        }
    }

    private void releasePlatformEffects() {
        if (echoCanceler != null) {
            echoCanceler.release();
            echoCanceler = null;
        }
        if (noiseSuppressor != null) {
            noiseSuppressor.release();
            noiseSuppressor = null;
        }
        if (gainControl != null) {
            gainControl.release();
            gainControl = null;
        }
    }

    public interface AudioCapturedListener {
        void onAudioCaptured(short[] samples);
    }

    public interface ErrorListener {
        void onError(String message);
    }

    public AudioEngine(int sampleRate) {
        this.sampleRate = sampleRate;
    }

    public AudioEngine() {
        this(48000);
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public void setAudioCapturedListener(AudioCapturedListener listener) {
        this.audioCapturedListener = listener;
    }

    public void setErrorListener(ErrorListener listener) {
        this.errorListener = listener;
    }

    /**
     * Start capturing audio from the microphone.
     */
    public void startCapture() {
        if (captureRunning) return;

        int minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuf <= 0) minBuf = 4096;

        recorder = new AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        );

        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            if (errorListener != null) {
                errorListener.onError("AudioRecord failed to initialize");
            }
            return;
        }

        recorder.startRecording();
        attachPlatformEffects(recorder.getAudioSessionId());
        captureRunning = true;

        captureThread = new Thread(this::captureLoop, "AudioRecord-Capture");
        captureThread.setDaemon(true);
        captureThread.start();
    }

    private void captureLoop() {
        short[] buffer = new short[960]; // 20ms at 48 kHz
        try {
            while (captureRunning) {
                int read = recorder.read(buffer, 0, buffer.length);
                if (read > 0) {
                    short[] samples = new short[read];
                    System.arraycopy(buffer, 0, samples, 0, read);
                    if (audioCapturedListener != null) {
                        audioCapturedListener.onAudioCaptured(samples);
                    }
                } else if (read < 0) {
                    if (errorListener != null) {
                        errorListener.onError("AudioRecord read error: " + read);
                    }
                    Thread.sleep(10);
                }
            }
        } catch (Exception e) {
            if (captureRunning && errorListener != null) {
                errorListener.onError("Capture error: " + e.getMessage());
            }
        }
    }

    /**
     * Stop capturing audio from the microphone.
     */
    public void stopCapture() {
        captureRunning = false;
        releasePlatformEffects();
        if (captureThread != null) {
            try {
                captureThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            captureThread = null;
        }

        if (recorder != null) {
            try {
                recorder.stop();
            } catch (Exception e) {
                // Ignore
            }
            recorder.release();
            recorder = null;
        }
    }

    /**
     * Start playback engine (mixer ready to accept peer audio).
     */
    public void startPlayback() {
        if (playbackRunning) return;

        int minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            android.media.AudioFormat.CHANNEL_OUT_STEREO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuf <= 0) minBuf = 4096;

        // Buffer sizes are in bytes: two channels x two bytes per frame.
        int trackBuf = Math.max(minBuf * 8, MIX_SAMPLES * 2 * 2);

        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();

        AudioFormat fmt = new AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build();

        player = new AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(trackBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();

        if (player.getState() != AudioTrack.STATE_INITIALIZED) {
            if (errorListener != null) {
                errorListener.onError("AudioTrack failed to initialize");
            }
            return;
        }

        player.play();
        playbackRunning = true;
        player.setVolume(1.0f);

        try {
            Context ctx = VoiceForegroundService.getAppContext();
            if (ctx != null) {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL);
                    int target = (int) (max * 0.8f);
                    if (target > 0) {
                        am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0);
                    }
                    // The output device is chosen on the track itself, so it only works once
                    // the track exists: a setSpeakerphoneOn() issued before the room was joined
                    // used to be dropped, and MODE_IN_COMMUNICATION then keeps the earpiece.
                    applyOutputRouting(am);
                }
            }
        } catch (Exception e) {
            // Ignore
        }

        playbackThread = new Thread(this::playbackLoop, "AudioTrack-Playback");
        playbackThread.setDaemon(true);
        playbackThread.start();
    }

    private void playbackLoop() {
        // Stereo interleaved: two shorts per frame, which is what carries a
        // peer's left/right spatial gains to the ear that should hear them.
        short[] mixBuffer = new short[MIX_SAMPLES * 2];
        // Jitter pre-buffer, in samples: PeerRing.available() counts mono samples, so the
        // threshold this replaces was written in frames and opened on 16 samples (0.33 ms)
        // instead of 80 ms of audio — no jitter cover at all.
        int warmupSamples = FRAME_SAMPLES * JITTER_FRAMES;

        try {
            while (playbackRunning) {
                java.util.Arrays.fill(mixBuffer, (short) 0);
                boolean hasData = false;

                if (warmupSamples > 0) {
                    int totalAvailable = 0;
                    for (PeerRing ring : peerQueues.values()) {
                        totalAvailable += ring.available();
                    }
                    if (totalAvailable < warmupSamples) {
                        player.write(mixBuffer, 0, mixBuffer.length);
                        Thread.sleep(10);
                        continue;
                    }
                    warmupSamples = 0;
                }

                for (PeerRing ring : peerQueues.values()) {
                    if (ring.mixIntoStereo(mixBuffer, MIX_SAMPLES) > 0) hasData = true;
                }

                player.write(mixBuffer, 0, mixBuffer.length);

                if (!hasData) {
                    Thread.sleep(10);
                }
            }
        } catch (Exception e) {
            if (playbackRunning && errorListener != null) {
                errorListener.onError("Playback error: " + e.getMessage());
            }
        }
    }

    /**
     * Stop playback engine.
     */
    public void stopPlayback() {
        playbackRunning = false;
        if (playbackThread != null) {
            try {
                playbackThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            playbackThread = null;
        }

        if (player != null) {
            try {
                player.stop();
            } catch (Exception e) {
                // Ignore
            }
            try {
                player.flush();
            } catch (Exception e) {
                // Ignore
            }
            player.release();
            player = null;
        }
    }

    /**
     * Enqueue PCM 16-bit mono samples from a remote peer for playback.
     */
    public void enqueuePeerAudio(String peerId, short[] samples) {
        PeerRing ring = peerQueues.get(peerId);
        if (ring == null) {
            ring = new PeerRing();
            peerQueues.put(peerId, ring);
        }
        ring.enqueue(samples);
    }

    /**
     * Place a peer in the stereo field. Gains are linear per ear and the mixer
     * slews toward them, so a call here does not click.
     */
    public void setPeerGains(String peerId, float left, float right) {
        peerQueues.computeIfAbsent(peerId, k -> new PeerRing()).setGains(left, right);
    }

    /**
     * Remove a peer's buffers.
     */
    public void removePeer(String peerId) {
        PeerRing ring = peerQueues.remove(peerId);
        if (ring != null) {
            ring.clear();
        }
    }

    /**
     * Clear all peer buffers without stopping playback.
     */
    public void clearPeers() {
        for (PeerRing ring : peerQueues.values()) {
            ring.clear();
        }
        peerQueues.clear();
    }

    /**
     * Set the playback volume (0.0 to 2.0).
     */
    public void setPlaybackVolume(float volume) {
        this.volume = Math.max(0f, Math.min(2f, volume));
        if (player != null) {
            player.setVolume(this.volume);
        }
    }

    /**
     * Switch audio output between earpiece and loudspeaker.
     */
    public void setSpeakerphoneOn(boolean on) {
        // Remembered even before a track exists: startPlayback applies the stored choice, so
        // a route picked while connecting is not silently dropped.
        speakerPreferred = on;
        try {
            Context ctx = VoiceForegroundService.getAppContext();
            if (ctx == null) return;

            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;

            am.setMode(AudioManager.MODE_IN_COMMUNICATION);

            applyOutputRouting(am);

            Log.d(TAG, "Speakerphone " + (on ? "ON (loudspeaker)" : "OFF (earpiece)"));
        } catch (Exception e) {
            if (errorListener != null) {
                errorListener.onError("SetSpeakerphone failed: " + e.getMessage());
            }
        }
    }

    /**
     * Which route {@link #startPlayback()} aims a new AudioTrack at: the loudspeaker until the
     * host asks for the earpiece. Queryable without a track, because a host that picks a route
     * while connecting has to be able to see the choice it made.
     */
    public boolean preferSpeaker() {
        return speakerPreferred == null || speakerPreferred;
    }

    /**
     * Aim the live AudioTrack at the loudspeaker or the earpiece. MODE_IN_COMMUNICATION routes
     * to the earpiece unless the app says otherwise, which is why a call sounds dead on a phone
     * lying on a table; the loudspeaker is therefore the default and the host can override it.
     */
    private void applyOutputRouting(AudioManager am) {
        boolean speaker = preferSpeaker();

        // setPreferredDevice only exists from API 23 and only on a built track. The Java
        // AudioManager.setSpeakerphoneOn() is deliberately not used: it recreates the
        // AudioTrack, which drops this preference and the buffered audio with it.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || player == null) return;

        android.media.AudioDeviceInfo targetDevice = null;
        for (android.media.AudioDeviceInfo dev : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (speaker && dev.getType() == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                targetDevice = dev;
                break;
            }
            if (!speaker && dev.getType() == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                targetDevice = dev;
                break;
            }
        }

        if (targetDevice != null) {
            boolean ok = player.setPreferredDevice(targetDevice);
            Log.d(TAG, "setPreferredDevice type=" + targetDevice.getType() + " result=" + ok);
        } else {
            Log.d(TAG, "No output device found for speaker=" + speaker);
        }
    }

    /**
     * Prevent the screen from turning off and keep the CPU running.
     */
    public void keepScreenAwake(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Callum:Voice");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception e) {
            if (errorListener != null) {
                errorListener.onError("KeepScreenAwake failed: " + e.getMessage());
            }
        }
    }

    /**
     * Release the screen-awake / wake-lock.
     */
    public void releaseScreenAwake() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            wakeLock = null;
        } catch (Exception e) {
            // Ignore
        }
    }

    /**
     * Release all resources.
     */
    public void dispose() {
        stopCapture();
        stopPlayback();
        releaseScreenAwake();
        clearPeers();

        try {
            Context ctx = VoiceForegroundService.getAppContext();
            if (ctx != null) {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    am.setMode(AudioManager.MODE_NORMAL);
                }
            }
        } catch (Exception e) {
            // Ignore
        }
    }
}
