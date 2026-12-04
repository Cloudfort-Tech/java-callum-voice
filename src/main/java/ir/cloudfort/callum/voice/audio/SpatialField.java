package ir.cloudfort.callum.voice.audio;

/**
 * Turns a 3D position into per-peer playback gains, which is how spatial audio
 * is rendered without forcing every platform engine to own a 3D mixer: the SDK
 * computes distance attenuation and azimuth panning, the app applies them
 * (Unity does it with a real 3D AudioSource instead).
 *
 * Mirrors Callum.Voice.Audio.SpatialField and web/callum-v2.js SpatialField.
 */
public final class SpatialField {
    private float minDistance = 1f;
    private float maxDistance = 60f;

    private float x;
    private float y;
    private float z;

    /** Listener heading in radians; 0 looks down +Z. */
    private float yawRadians;

    public float getMinDistance() {
        return minDistance;
    }

    public void setMinDistance(float minDistance) {
        this.minDistance = minDistance;
    }

    public float getMaxDistance() {
        return maxDistance;
    }

    public void setMaxDistance(float maxDistance) {
        this.maxDistance = maxDistance;
    }

    public float getX() {
        return x;
    }

    public float getY() {
        return y;
    }

    public float getZ() {
        return z;
    }

    public void setPosition(float x, float y, float z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public float getYawRadians() {
        return yawRadians;
    }

    public void setYawRadians(float yawRadians) {
        this.yawRadians = yawRadians;
    }

    public SpatialGains gainsFor(float px, float py, float pz) {
        return gainsFor(px, py, pz, 1f);
    }

    public SpatialGains gainsFor(float px, float py, float pz, float sourceGain) {
        float dx = px - x;
        float dy = py - y;
        float dz = pz - z;
        float dist = Math.max(minDistance, (float) Math.sqrt(dx * dx + dy * dy + dz * dz));

        float span = Math.max(0.001f, maxDistance - minDistance);
        float falloff = clamp(1f - (dist - minDistance) / span, 0f, 1f);

        // Equal-power pan from the azimuth relative to where the listener looks.
        float forward = dx * (float) Math.sin(yawRadians) + dz * (float) Math.cos(yawRadians);
        float right = dx * (float) Math.cos(yawRadians) - dz * (float) Math.sin(yawRadians);
        float azimuth = (float) Math.atan2(right, Math.abs(forward) < 1e-4f ? 1e-4f : forward);
        float t = clamp(0.5f + azimuth / (float) Math.PI * 0.5f, 0f, 1f);

        float master = falloff * clamp(sourceGain, 0f, 2f);
        return new SpatialGains(
            master * (float) Math.cos(t * Math.PI * 0.5),
            master * (float) Math.sin(t * Math.PI * 0.5),
            dist);
    }

    static float clamp(float value, float lo, float hi) {
        return value < lo ? lo : (value > hi ? hi : value);
    }

    /** Stereo gains plus the distance they were computed from. */
    public static final class SpatialGains {
        private final float left;
        private final float right;
        private final float distance;

        public SpatialGains(float left, float right, float distance) {
            this.left = left;
            this.right = right;
            this.distance = distance;
        }

        public float getLeft() {
            return left;
        }

        public float getRight() {
            return right;
        }

        public float getDistance() {
            return distance;
        }
    }
}
