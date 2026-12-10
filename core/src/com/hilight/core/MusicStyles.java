package com.hilight.core;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Iterator;

/**
 * Stateful, deterministic LED frame generator driven by {@link MusicAnalyzer.Snapshot} frames.
 *
 * <p>All returned colours are full-brightness ARGB ints with alpha {@code 0xFF}
 * ({@code 0xFF000000} = black); the caller applies any global brightness cap.
 * Time advances exclusively from the caller-supplied {@code tMs} argument.
 */
public final class MusicStyles {

    /** Per-LED frequency band meter. */
    public static final String SPECTRUM = "spectrum";

    /** Whole-ring beat pulse with subtle bass floor. */
    public static final String PULSE = "pulse";

    /** Outward-expanding burst originating from a rotating LED on each beat. */
    public static final String BURST = "burst";

    /** Tempo-synced comet chasing around the ring and jumping on beats. */
    public static final String CHASE = "chase";

    /** Additive overlapping circular waves spawned by consecutive beats. */
    public static final String RIPPLE = "ripple";

    private static final int BLACK = 0xFF000000;
    private static final long MAX_DT_MS = 500L;
    private static final double PULSE_DECAY_MS = 180.0;
    private static final double ENV_FLOOR = 1e-4;
    private static final long BURST_EXPIRE_MS = 1200L;
    private static final long RIPPLE_EXPIRE_MS = 1400L;
    private static final int MAX_WAVES = 6;
    private static final double DEFAULT_BPM = 120.0;

    private static final class Wave {
        final long startT;
        final long beatIndex;
        final double strength;

        Wave(long startT, long beatIndex, double strength) {
            this.startT = startT;
            this.beatIndex = beatIndex;
            this.strength = strength;
        }
    }

    private boolean initialized;
    private long lastFrameT;
    private long lastBeatCount;
    private long beatIndex;

    // Shared pulse envelope and silence fade envelope
    private double pulseEnv;
    private double activeEnv;

    // Burst state
    private boolean burstActive;
    private long burstStartT;
    private long burstBeatIndex;
    private double burstStrength;

    // Chase head position in LED units (kept continuous so rainbow hue never jumps)
    private double chasePos;

    // Active ripple waves (oldest at head, capped at MAX_WAVES)
    private final ArrayDeque<Wave> waves = new ArrayDeque<>(MAX_WAVES);

    /** Returns {@code true} if {@code style} matches one of the built-in style names. */
    public static boolean isKnown(String style) {
        if (style == null) {
            return false;
        }
        switch (style) {
            case SPECTRUM:
            case PULSE:
            case BURST:
            case CHASE:
            case RIPPLE:
                return true;
            default:
                return false;
        }
    }

    /**
     * Renders one frame of {@code n} full-scale ARGB LED colours for the given style and snapshot.
     *
     * @param style   style name ({@link #SPECTRUM}, {@link #PULSE}, {@link #BURST},
     *                {@link #CHASE}, {@link #RIPPLE}); unknown or {@code null} falls back to
     *                {@link #SPECTRUM}
     * @param s       latest analyser snapshot ({@code null} treated as silence)
     * @param tMs     caller-supplied monotonic frame timestamp in milliseconds
     * @param n       number of LEDs ({@code <= 0} returns an empty array)
     * @param rainbow when {@code true}, derive hues from each style's rainbow rule; otherwise use
     *                {@code color}
     * @param color   single-colour ARGB tint (alpha forced to {@code 0xFF})
     * @return array of length {@code Math.max(0, n)} with alpha {@code 0xFF} on every entry
     */
    public int[] frame(
            String style,
            MusicAnalyzer.Snapshot s,
            long tMs,
            int n,
            boolean rainbow,
            int color) {
        if (n <= 0) {
            return new int[0];
        }
        MusicAnalyzer.Snapshot snap = (s != null) ? s : MusicAnalyzer.Snapshot.silence();
        int baseColor = color | BLACK;

        // Track elapsed frame time and detect at most one new beat event per frame
        long dt;
        boolean beat = false;
        if (!initialized) {
            initialized = true;
            lastFrameT = tMs;
            lastBeatCount = snap.beatCount;
            dt = 0L;
        } else {
            long rawDt = tMs - lastFrameT;
            dt = rawDt < 0L ? 0L : Math.min(MAX_DT_MS, rawDt);
            lastFrameT = tMs;
            if (snap.beatCount > lastBeatCount) {
                beat = true;
                beatIndex++;
            }
            lastBeatCount = snap.beatCount;
        }

        // Update envelopes and stateful animations on every frame for clean style transitions
        double decay = dt > 0L ? Math.exp(-dt / PULSE_DECAY_MS) : 1.0;
        pulseEnv *= decay;
        if (snap.silent) {
            // Smoothly decay the chase idle floor during silence so every style settles to black
            activeEnv *= decay;
            if (activeEnv < ENV_FLOOR) {
                activeEnv = 0.0;
            }
        } else {
            activeEnv = 1.0;
        }

        boolean activeBeat = beat && !snap.silent;
        if (activeBeat) {
            double strength = clamp01Safe(snap.beatStrength);
            pulseEnv = Math.max(pulseEnv, 0.35 + 0.65 * strength);

            burstActive = true;
            burstStartT = tMs;
            burstBeatIndex = beatIndex;
            burstStrength = 0.4 + 0.6 * strength;

            waves.addLast(new Wave(tMs, beatIndex, 0.4 + 0.6 * strength));
            while (waves.size() > MAX_WAVES) {
                waves.removeFirst();
            }
        }
        if (pulseEnv < ENV_FLOOR) {
            pulseEnv = 0.0;
        }

        // Expire old ripple waves
        Iterator<Wave> it = waves.iterator();
        while (it.hasNext()) {
            Wave w = it.next();
            long age = tMs - w.startT;
            if (age < 0L || age >= RIPPLE_EXPIRE_MS) {
                it.remove();
            }
        }

        // Advance chase head position (one lap per two beats, plus +1 LED jump on beats)
        double bpm = snap.bpm > 0.0 && Double.isFinite(snap.bpm) ? snap.bpm : DEFAULT_BPM;
        if (dt > 0L) {
            chasePos += (dt / 1000.0) * (bpm / 60.0) * (n / 2.0);
        }
        if (activeBeat) {
            chasePos += 1.0;
        }

        String resolved = isKnown(style) ? style : SPECTRUM;
        int[] out = new int[n];
        switch (resolved) {
            case PULSE:
                renderPulse(out, snap, rainbow, baseColor);
                break;
            case BURST:
                renderBurst(out, tMs, n, rainbow, baseColor);
                break;
            case CHASE:
                renderChase(out, snap, n, rainbow, baseColor);
                break;
            case RIPPLE:
                renderRipple(out, snap, tMs, n, rainbow, baseColor);
                break;
            case SPECTRUM:
            default:
                renderSpectrum(out, snap, n, rainbow, baseColor);
                break;
        }
        return out;
    }

    /** Clears all envelopes, active waves, chase position, and beat tracking memory. */
    public void reset() {
        initialized = false;
        lastFrameT = 0L;
        lastBeatCount = 0L;
        beatIndex = 0L;
        pulseEnv = 0.0;
        activeEnv = 0.0;
        burstActive = false;
        burstStartT = 0L;
        burstBeatIndex = 0L;
        burstStrength = 0.0;
        chasePos = 0.0;
        waves.clear();
    }

    private void renderSpectrum(
            int[] out,
            MusicAnalyzer.Snapshot snap,
            int n,
            boolean rainbow,
            int baseColor) {
        for (int i = 0; i < n; i++) {
            int b = (i * MusicAnalyzer.BANDS) / n;
            int c = rainbow ? hueColor((i * 360.0) / n) : baseColor;
            double brightness = snap.silent ? 0.0 : clamp01Safe(snap.level(b));
            out[i] = Renderer.scale(c, brightness);
        }
    }

    private void renderPulse(
            int[] out,
            MusicAnalyzer.Snapshot snap,
            boolean rainbow,
            int baseColor) {
        double bassGlow = snap.silent ? 0.0 : 0.25 * clamp01Safe(snap.level(0));
        double brightness = Math.max(pulseEnv, bassGlow);
        int c = rainbow ? hueColor((beatIndex * 47L) % 360L) : baseColor;
        int pixel = Renderer.scale(c, brightness);
        Arrays.fill(out, pixel);
    }

    private void renderBurst(int[] out, long tMs, int n, boolean rainbow, int baseColor) {
        if (!burstActive) {
            Arrays.fill(out, BLACK);
            return;
        }
        long age = tMs - burstStartT;
        if (age < 0L || age >= BURST_EXPIRE_MS) {
            burstActive = false;
            Arrays.fill(out, BLACK);
            return;
        }

        int origin = (int) ((burstBeatIndex * 3L) % n);
        double radius = (age / 220.0) * (n / 2.0);
        double timeFade = Math.exp(-age / 320.0) * burstStrength;
        for (int i = 0; i < n; i++) {
            int diff = Math.abs(i - origin);
            int d = Math.min(diff, n - diff);
            double shape = (d <= radius) ? 1.0 : Math.exp(-(d - radius) * 2.0);
            double brightness = shape * timeFade;
            int c = rainbow ? hueColor((burstBeatIndex * 67L + d * 25L) % 360L) : baseColor;
            out[i] = Renderer.scale(c, brightness);
        }
    }

    private void renderChase(
            int[] out,
            MusicAnalyzer.Snapshot snap,
            int n,
            boolean rainbow,
            int baseColor) {
        double energy = Math.max(pulseEnv, snap.silent ? 0.0 : clamp01Safe(snap.average()));
        double energyScale = 0.35 * activeEnv + 0.65 * energy;
        for (int i = 0; i < n; i++) {
            double distBehind = ((chasePos - i) % n + n) % n;
            if (distBehind >= n) {
                distBehind = 0.0;
            }
            double brightness = Math.exp(-distBehind * 0.9) * energyScale;
            int c = rainbow ? hueColor((i * 360.0) / n + chasePos * 20.0) : baseColor;
            out[i] = Renderer.scale(c, brightness);
        }
    }

    private void renderRipple(
            int[] out,
            MusicAnalyzer.Snapshot snap,
            long tMs,
            int n,
            boolean rainbow,
            int baseColor) {
        for (int i = 0; i < n; i++) {
            int b = (i * MusicAnalyzer.BANDS) / n;
            int specColor = rainbow ? hueColor((i * 360.0) / n) : baseColor;
            double baseBright = snap.silent ? 0.0 : 0.12 * clamp01Safe(snap.level(b));

            double rSum = ((specColor >> 16) & 0xFF) * baseBright;
            double gSum = ((specColor >> 8) & 0xFF) * baseBright;
            double bSum = (specColor & 0xFF) * baseBright;

            for (Wave w : waves) {
                long age = tMs - w.startT;
                if (age < 0L || age >= RIPPLE_EXPIRE_MS) {
                    continue;
                }
                int origin = (int) ((w.beatIndex * 5L) % n);
                int diff = Math.abs(i - origin);
                int d = Math.min(diff, n - diff);
                double radius = (age / 450.0) * (n / 2.0);
                double delta = d - radius;
                double contrib = w.strength
                        * Math.exp(-(delta * delta) / 0.6)
                        * Math.exp(-age / 700.0);
                int waveColor = rainbow ? hueColor((w.beatIndex * 53L) % 360L) : baseColor;
                rSum += ((waveColor >> 16) & 0xFF) * contrib;
                gSum += ((waveColor >> 8) & 0xFF) * contrib;
                bSum += (waveColor & 0xFF) * contrib;
            }

            int rr = clampByte(rSum);
            int gg = clampByte(gSum);
            int bb = clampByte(bSum);
            out[i] = BLACK | (rr << 16) | (gg << 8) | bb;
        }
    }

    /** Normalises hue into [0, 360) before calling {@link Renderer#hsv}. */
    private static int hueColor(double hueDeg) {
        double h = hueDeg % 360.0;
        if (h < 0.0) {
            h += 360.0;
        }
        return Renderer.hsv(h, 1f, 1f);
    }

    private static double clamp01Safe(double v) {
        if (Double.isNaN(v)) {
            return 0.0;
        }
        return Renderer.clamp01(v);
    }

    private static int clampByte(double v) {
        if (v <= 0.0 || Double.isNaN(v)) {
            return 0;
        }
        if (v >= 255.0) {
            return 255;
        }
        return (int) v;
    }
}
