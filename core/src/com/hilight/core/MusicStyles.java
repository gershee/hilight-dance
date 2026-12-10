package com.hilight.core;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Iterator;

/**
 * Stateful, deterministic LED frame generator driven by {@link MusicAnalyzer.Snapshot} frames.
 *
 * <p>Supports three colour sources: per-style rainbow hues ({@link #COLOR_RAINBOW}), a single
 * fixed tint ({@link #COLOR_SINGLE}), or a rotating circular gradient sampled from an album
 * artwork palette ({@link #COLOR_PALETTE}, falling back to a drifting rainbow when no palette is
 * set, with a 1200 ms cross-fade on palette changes).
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

    /** Per-style rainbow hue colour source. */
    public static final int COLOR_RAINBOW = 0;

    /** Single fixed colour tint source. */
    public static final int COLOR_SINGLE = 1;

    /** Album artwork palette gradient source (falls back to rainbow when unset). */
    public static final int COLOR_PALETTE = 2;

    private static final int BLACK = 0xFF000000;
    private static final long MAX_DT_MS = 500L;
    private static final double PULSE_DECAY_MS = 180.0;
    private static final double ENV_FLOOR = 1e-4;
    private static final long BURST_EXPIRE_MS = 1200L;
    private static final long RIPPLE_EXPIRE_MS = 1400L;
    private static final int MAX_WAVES = 6;
    private static final double DEFAULT_BPM = 120.0;
    private static final int MAX_PALETTE_COLORS = 5;
    private static final long PALETTE_FADE_MS = 1200L;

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

    // Palette state (preserved across reset())
    private boolean hasRenderedFrame;
    private int[] currentPalette;
    private int[] prevPalette;
    private boolean paletteFading;
    private boolean paletteFadePending;
    private long paletteFadeElapsedMs;
    private double palettePhase;

    // Per-frame rendering colour context
    private int frameColorMode = COLOR_RAINBOW;
    private int frameBaseColor = BLACK;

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
     * Sets the active album palette used in {@link #COLOR_PALETTE} mode.
     *
     * <p>A {@code null} or empty array clears the palette (falling back to rainbow). At most 5
     * colours are copied and forced opaque. When the palette changes after at least one frame has
     * been rendered, the next frame starts a 1200 ms cross-fade from the previous colour source.
     * Palette state is preserved across {@link #reset()}.
     */
    public void setPalette(int[] palette) {
        int[] normalized = null;
        if (palette != null && palette.length > 0) {
            int len = Math.min(MAX_PALETTE_COLORS, palette.length);
            normalized = new int[len];
            for (int i = 0; i < len; i++) {
                normalized[i] = palette[i] | BLACK;
            }
        }
        if (Arrays.equals(normalized, currentPalette)) {
            return;
        }
        if (hasRenderedFrame) {
            if (!paletteFadePending) {
                prevPalette = currentPalette;
            }
            currentPalette = normalized;
            if (Arrays.equals(prevPalette, currentPalette)) {
                prevPalette = null;
                paletteFading = false;
                paletteFadePending = false;
                paletteFadeElapsedMs = 0L;
            } else {
                paletteFading = true;
                paletteFadePending = true;
                paletteFadeElapsedMs = 0L;
            }
        } else {
            currentPalette = normalized;
            prevPalette = null;
            paletteFading = false;
            paletteFadePending = false;
            paletteFadeElapsedMs = 0L;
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
        return frame(style, s, tMs, n, rainbow ? COLOR_RAINBOW : COLOR_SINGLE, color);
    }

    /**
     * Renders one frame of {@code n} full-scale ARGB LED colours using the selected colour mode.
     *
     * @param style     style name ({@link #SPECTRUM}, {@link #PULSE}, {@link #BURST},
     *                  {@link #CHASE}, {@link #RIPPLE}); unknown or {@code null} falls back to
     *                  {@link #SPECTRUM}
     * @param s         latest analyser snapshot ({@code null} treated as silence)
     * @param tMs       caller-supplied monotonic frame timestamp in milliseconds
     * @param n         number of LEDs ({@code <= 0} returns an empty array)
     * @param colorMode {@link #COLOR_RAINBOW}, {@link #COLOR_SINGLE}, or {@link #COLOR_PALETTE}
     *                  (unknown values fall back to {@link #COLOR_RAINBOW})
     * @param color     single-colour ARGB tint used in {@link #COLOR_SINGLE} mode (alpha forced to
     *                  {@code 0xFF})
     * @return array of length {@code Math.max(0, n)} with alpha {@code 0xFF} on every entry
     */
    public int[] frame(
            String style,
            MusicAnalyzer.Snapshot s,
            long tMs,
            int n,
            int colorMode,
            int color) {
        if (n <= 0) {
            return new int[0];
        }
        hasRenderedFrame = true;
        MusicAnalyzer.Snapshot snap = (s != null) ? s : MusicAnalyzer.Snapshot.silence();
        frameColorMode = (colorMode == COLOR_SINGLE || colorMode == COLOR_PALETTE)
                ? colorMode
                : COLOR_RAINBOW;
        frameBaseColor = color | BLACK;

        // Track elapsed frame time and detect at most one new beat event per frame
        long rawDt;
        long dt;
        boolean beat = false;
        if (!initialized) {
            initialized = true;
            lastFrameT = tMs;
            lastBeatCount = snap.beatCount;
            rawDt = 0L;
            dt = 0L;
        } else {
            long diff = tMs - lastFrameT;
            rawDt = diff < 0L ? 0L : diff;
            dt = Math.min(MAX_DT_MS, rawDt);
            lastFrameT = tMs;
            if (snap.beatCount > lastBeatCount) {
                beat = true;
                beatIndex++;
            }
            lastBeatCount = snap.beatCount;
        }

        // Advance palette cross-fade timer
        if (paletteFadePending) {
            paletteFadePending = false;
            paletteFadeElapsedMs = 0L;
        } else if (paletteFading) {
            paletteFadeElapsedMs += rawDt;
            if (paletteFadeElapsedMs >= PALETTE_FADE_MS) {
                paletteFading = false;
                prevPalette = null;
                paletteFadeElapsedMs = 0L;
            }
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

        // Advance palette phase only in COLOR_PALETTE mode
        if (frameColorMode == COLOR_PALETTE && dt > 0L) {
            double energy = Math.max(pulseEnv, snap.silent ? 0.0 : clamp01Safe(snap.average()));
            palettePhase += (dt / 1000.0) * (0.02 + 0.45 * energy);
            palettePhase -= Math.floor(palettePhase);
            if (palettePhase < 0.0 || palettePhase >= 1.0) {
                palettePhase = 0.0;
            }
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
                renderPulse(out, snap);
                break;
            case BURST:
                renderBurst(out, tMs, n);
                break;
            case CHASE:
                renderChase(out, snap, n);
                break;
            case RIPPLE:
                renderRipple(out, snap, tMs, n);
                break;
            case SPECTRUM:
            default:
                renderSpectrum(out, snap, n);
                break;
        }
        return out;
    }

    /**
     * Clears all envelopes, active waves, chase position, and beat tracking memory.
     * Palette state (current, previous, fade progress, and phase) is kept intact.
     */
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

    private void renderSpectrum(int[] out, MusicAnalyzer.Snapshot snap, int n) {
        for (int i = 0; i < n; i++) {
            int b = (i * MusicAnalyzer.BANDS) / n;
            int c = colorFor((i * 360.0) / n);
            double brightness = snap.silent ? 0.0 : clamp01Safe(snap.level(b));
            out[i] = Renderer.scale(c, brightness);
        }
    }

    private void renderPulse(int[] out, MusicAnalyzer.Snapshot snap) {
        double bassGlow = snap.silent ? 0.0 : 0.25 * clamp01Safe(snap.level(0));
        double brightness = Math.max(pulseEnv, bassGlow);
        int c = colorFor((beatIndex * 47L) % 360L);
        int pixel = Renderer.scale(c, brightness);
        Arrays.fill(out, pixel);
    }

    private void renderBurst(int[] out, long tMs, int n) {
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
            int c = colorFor((burstBeatIndex * 67L + d * 25L) % 360L);
            out[i] = Renderer.scale(c, brightness);
        }
    }

    private void renderChase(int[] out, MusicAnalyzer.Snapshot snap, int n) {
        double energy = Math.max(pulseEnv, snap.silent ? 0.0 : clamp01Safe(snap.average()));
        double energyScale = 0.35 * activeEnv + 0.65 * energy;
        for (int i = 0; i < n; i++) {
            double distBehind = ((chasePos - i) % n + n) % n;
            if (distBehind >= n) {
                distBehind = 0.0;
            }
            double brightness = Math.exp(-distBehind * 0.9) * energyScale;
            int c = colorFor((i * 360.0) / n + chasePos * 20.0);
            out[i] = Renderer.scale(c, brightness);
        }
    }

    private void renderRipple(int[] out, MusicAnalyzer.Snapshot snap, long tMs, int n) {
        for (int i = 0; i < n; i++) {
            int b = (i * MusicAnalyzer.BANDS) / n;
            int specColor = colorFor((i * 360.0) / n);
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
                int waveColor = colorFor((w.beatIndex * 53L) % 360L);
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

    private int colorFor(double hueDeg) {
        if (frameColorMode == COLOR_SINGLE) {
            return frameBaseColor;
        }
        if (frameColorMode == COLOR_PALETTE) {
            double pos = hueDeg / 360.0 + palettePhase;
            int cur = AlbumPalette.sample(currentPalette, pos);
            if (paletteFading) {
                int prev = AlbumPalette.sample(prevPalette, pos);
                double fadeT = Math.min(1.0, paletteFadeElapsedMs / (double) PALETTE_FADE_MS);
                return AlbumPalette.blend(prev, cur, fadeT);
            }
            return cur;
        }
        return hueColor(hueDeg);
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
