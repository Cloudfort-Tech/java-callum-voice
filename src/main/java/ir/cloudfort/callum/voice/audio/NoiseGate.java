package ir.cloudfort.callum.voice.audio;

/**
 * Microphone-side noise gate with an adaptive noise-floor estimate.
 * Silence is dropped before it reaches the network, which is also what makes
 * Opus DTX cheap: the peer's decoder conceals the gap instead of receiving it.
 * Mirrors Callum.Voice.Audio.NoiseGate and web/callum-v2.js NoiseGate.
 */
public final class NoiseGate {
    /** RMS (0..1) a frame must exceed to be transmitted. */
    private double threshold = 0.012;

    /** Keep transmitting this long after the last loud frame so word ends are not clipped. */
    private long hangoverMs = 220;

    /** Frames below the floor are scaled down instead of hard-muted (0 = mute). */
    private double attenuation = 0.0;

    private boolean enabled = true;

    private double noiseFloor;
    private long openUntilMs;

    /** Measured level of the last frame, useful for a transmit indicator. */
    private double lastLevel;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public double getThreshold() {
        return threshold;
    }

    public void setThreshold(double threshold) {
        this.threshold = threshold;
    }

    public long getHangoverMs() {
        return hangoverMs;
    }

    public void setHangoverMs(long hangoverMs) {
        this.hangoverMs = Math.max(0, hangoverMs);
    }

    public double getAttenuation() {
        return attenuation;
    }

    public void setAttenuation(double attenuation) {
        this.attenuation = attenuation;
    }

    public double getLastLevel() {
        return lastLevel;
    }

    public double getNoiseFloor() {
        return noiseFloor;
    }

    /**
     * Decide whether a capture buffer should be sent. The noise floor tracks
     * quiet frames quickly and loud frames slowly, so a room that becomes
     * noisy does not open the gate by itself.
     */
    public boolean shouldTransmit(short[] samples, int count) {
        double rms = rms(samples, count);
        lastLevel = rms;
        if (!enabled) return true;

        double gate = Math.max(threshold, noiseFloor * 2.0);
        long now = System.currentTimeMillis();

        if (rms >= gate) {
            openUntilMs = now + hangoverMs;
            return true;
        }

        if (now < openUntilMs) return true;

        // Learn the room's floor only while closed, otherwise speech would
        // raise the threshold and cut off the speaker.
        noiseFloor = noiseFloor == 0 ? rms * 0.5 : noiseFloor * 0.98 + rms * 0.02;
        return false;
    }

    /** Soft-attenuate a frame that passes the gate (used when a mute would be audible). */
    public void applyAttenuation(short[] samples, int count) {
        if (attenuation <= 0 || attenuation >= 1) return;
        float gain = (float) attenuation;
        for (int i = 0; i < count; i++) samples[i] = (short) (samples[i] * gain);
    }

    public static double rms(short[] samples, int count) {
        if (samples == null || count == 0) return 0;
        double sum = 0;
        int n = Math.min(count, samples.length);
        for (int i = 0; i < n; i++) {
            double s = samples[i] / 32768.0;
            sum += s * s;
        }
        return n == 0 ? 0 : Math.sqrt(sum / n);
    }
}
