package com.hilight.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Stateful, deterministic auto-DJ style selector driven by a shuffle bag, track changes, and
 * sustained musical energy phrase boundaries (surges and drops).
 *
 * <p>Time advances exclusively from the caller-supplied monotonic {@code tMs} timestamp. Given a
 * seeded {@link Random}, every draw sequence is completely deterministic.
 */
public final class MusicShuffle {

    private static final long MIN_DWELL_FLOOR_MS = 2000L;
    private static final long MIN_DWELL_CEIL_MS = 60000L;
    private static final long MAX_DT_MS = 500L;
    private static final double FAST_TAU_MS = 1500.0;
    private static final double SLOW_TAU_MS = 12000.0;
    private static final double SURGE_MULT = 1.35;
    private static final double SURGE_OFFSET = 0.04;
    private static final double DROP_MULT = 0.65;
    private static final double DROP_OFFSET = 0.04;
    private static final double DROP_MIN_SLOW = 0.1;
    private static final long SUSTAIN_REQUIRED_MS = 1500L;
    private static final long REARM_LOCKOUT_MS = 4000L;
    private static final long WARMUP_NON_SILENT_MS = 6000L;
    private static final long SILENT_RESET_GAP_MS = 3000L;

    private static final int SUSTAIN_NONE = 0;
    private static final int SUSTAIN_SURGE = 1;
    private static final int SUSTAIN_DROP = 2;

    private final Random rnd;

    // Configuration (preserved across reset())
    private final List<String> bag = new ArrayList<>();
    private long minDwellMs = MIN_DWELL_FLOOR_MS;

    // Draw pile & active style state
    private final List<String> drawPile = new ArrayList<>();
    private boolean started;
    private String current;
    private long lastFrameT;
    private long lastSwitchT;
    private int lastTrackSerial;
    private int switches;
    private String lastReason;
    private String pendingReason;

    // Energy phrase boundary detector state
    private boolean emaInitialized;
    private double fastEma;
    private double slowEma;
    private long nonSilentMs;
    private long silentGapMs;
    private int sustainKind;
    private long sustainMs;
    private long lockoutUntilT = Long.MIN_VALUE;

    /** Creates a shuffle selector using the supplied random source. */
    public MusicShuffle(Random rnd) {
        this.rnd = (rnd != null) ? rnd : new Random();
    }

    /**
     * Configures the eligible style bag and minimum dwell duration.
     *
     * <p>Unknown style names are filtered via {@link MusicStyles#isKnown(String)} and duplicates
     * are removed while preserving order. {@code minDwellMs} is clamped to {@code [2000, 60000]}.
     * Calling this method with an unchanged bag and clamped dwell does not reset any state; if the
     * bag changes, the pending draw pile is discarded.
     */
    public void configure(List<String> bag, long minDwellMs) {
        List<String> filtered = new ArrayList<>();
        if (bag != null) {
            for (String style : bag) {
                if (MusicStyles.isKnown(style) && !filtered.contains(style)) {
                    filtered.add(style);
                }
            }
        }
        long clampedDwell = Math.max(MIN_DWELL_FLOOR_MS, Math.min(MIN_DWELL_CEIL_MS, minDwellMs));
        boolean bagUnchanged = filtered.equals(this.bag);
        if (bagUnchanged && clampedDwell == this.minDwellMs) {
            return;
        }
        this.minDwellMs = clampedDwell;
        if (!bagUnchanged) {
            this.bag.clear();
            this.bag.addAll(filtered);
            this.drawPile.clear();
        }
    }

    /**
     * Advances the selector by one frame and returns the style that should be displayed now.
     *
     * @param tMs         caller-supplied monotonic frame timestamp in milliseconds
     * @param s           latest analyser snapshot ({@code null} treated as silence)
     * @param trackSerial caller-supplied track identifier; changes trigger a style switch
     * @return the active known style name
     */
    public String update(long tMs, MusicAnalyzer.Snapshot s, int trackSerial) {
        MusicAnalyzer.Snapshot snap = (s != null) ? s : MusicAnalyzer.Snapshot.silence();

        if (!started) {
            started = true;
            lastFrameT = tMs;
            lastSwitchT = tMs;
            lastTrackSerial = trackSerial;
            lastReason = "start";
            current = pickInitialStyle();
            if (!snap.silent) {
                double energy = clamp01Safe(snap.average());
                fastEma = energy;
                slowEma = energy;
                emaInitialized = true;
            }
            return current;
        }

        long rawDt = Math.max(0L, tMs - lastFrameT);
        long dt = Math.min(MAX_DT_MS, rawDt);
        lastFrameT = tMs;

        // Enforce single-style / empty-bag invariants if configuration changed mid-session
        if (bag.isEmpty()) {
            current = MusicStyles.SPECTRUM;
        } else if (bag.size() == 1) {
            current = bag.get(0);
        } else if (current == null || !bag.contains(current)) {
            current = drawNext();
        }

        // 1. Track change trigger
        if (trackSerial != lastTrackSerial) {
            lastTrackSerial = trackSerial;
            pendingReason = "track";
        }

        // 2. Energy phrase boundary trigger
        String energyEvent = updateEnergy(tMs, rawDt, dt, snap);
        if (energyEvent != null && pendingReason == null) {
            pendingReason = energyEvent;
        }

        // Execute pending switch once dwell has elapsed (only when at least 2 styles exist)
        if (pendingReason != null) {
            if (bag.size() < 2) {
                pendingReason = null;
            } else if (tMs - lastSwitchT >= minDwellMs) {
                current = drawNext();
                lastSwitchT = tMs;
                switches++;
                lastReason = pendingReason;
                pendingReason = null;
            }
        }

        return current;
    }

    /** Returns the currently active style, or {@code null} before the first {@link #update}. */
    public String current() {
        return current;
    }

    /** Clears all runtime state including the draw pile, active style, counters, and trackers. */
    public void reset() {
        drawPile.clear();
        started = false;
        current = null;
        lastFrameT = 0L;
        lastSwitchT = 0L;
        lastTrackSerial = 0;
        switches = 0;
        lastReason = null;
        pendingReason = null;

        emaInitialized = false;
        fastEma = 0.0;
        slowEma = 0.0;
        nonSilentMs = 0L;
        silentGapMs = 0L;
        sustainKind = SUSTAIN_NONE;
        sustainMs = 0L;
        lockoutUntilT = Long.MIN_VALUE;
    }

    /** Returns the number of style switches performed since construction or {@link #reset()}. */
    public int switches() {
        return switches;
    }

    /**
     * Returns the reason for the most recent selection ({@code "start"}, {@code "track"},
     * {@code "surge"}, or {@code "drop"}), or {@code null} before the first {@link #update}.
     */
    public String lastReason() {
        return lastReason;
    }

    private String updateEnergy(long tMs, long rawDt, long dt, MusicAnalyzer.Snapshot snap) {
        if (snap.silent) {
            silentGapMs += rawDt;
            if (silentGapMs >= SILENT_RESET_GAP_MS) {
                emaInitialized = false;
                sustainKind = SUSTAIN_NONE;
                sustainMs = 0L;
            }
            return null;
        }

        silentGapMs = 0L;
        double energy = clamp01Safe(snap.average());
        if (!emaInitialized) {
            fastEma = energy;
            slowEma = energy;
            emaInitialized = true;
            sustainKind = SUSTAIN_NONE;
            sustainMs = 0L;
            return null;
        }

        if (dt > 0L) {
            nonSilentMs += dt;
            double fastAlpha = 1.0 - Math.exp(-dt / FAST_TAU_MS);
            double slowAlpha = 1.0 - Math.exp(-dt / SLOW_TAU_MS);
            fastEma += (energy - fastEma) * fastAlpha;
            slowEma += (energy - slowEma) * slowAlpha;
        }

        if (nonSilentMs < WARMUP_NON_SILENT_MS || tMs < lockoutUntilT) {
            sustainKind = SUSTAIN_NONE;
            sustainMs = 0L;
            return null;
        }

        int kind = SUSTAIN_NONE;
        if (fastEma > slowEma * SURGE_MULT + SURGE_OFFSET) {
            kind = SUSTAIN_SURGE;
        } else if (slowEma > DROP_MIN_SLOW && fastEma < slowEma * DROP_MULT - DROP_OFFSET) {
            kind = SUSTAIN_DROP;
        }

        if (kind == SUSTAIN_NONE) {
            sustainKind = SUSTAIN_NONE;
            sustainMs = 0L;
            return null;
        }

        if (kind == sustainKind) {
            sustainMs += dt;
        } else {
            sustainKind = kind;
            sustainMs = 0L;
        }

        if (sustainMs >= SUSTAIN_REQUIRED_MS) {
            String reason = (sustainKind == SUSTAIN_SURGE) ? "surge" : "drop";
            slowEma = fastEma;
            lockoutUntilT = tMs + REARM_LOCKOUT_MS;
            sustainKind = SUSTAIN_NONE;
            sustainMs = 0L;
            return reason;
        }

        return null;
    }

    private String pickInitialStyle() {
        if (bag.isEmpty()) {
            return MusicStyles.SPECTRUM;
        }
        if (bag.size() == 1) {
            return bag.get(0);
        }
        return drawNext();
    }

    private String drawNext() {
        if (drawPile.isEmpty()) {
            drawPile.addAll(bag);
            Collections.shuffle(drawPile, rnd);
            if (current != null && drawPile.size() >= 2 && drawPile.get(0).equals(current)) {
                int swapIdx = 1 + rnd.nextInt(drawPile.size() - 1);
                String tmp = drawPile.get(0);
                drawPile.set(0, drawPile.get(swapIdx));
                drawPile.set(swapIdx, tmp);
            }
        }
        return drawPile.remove(0);
    }

    private static double clamp01Safe(double v) {
        if (Double.isNaN(v)) {
            return 0.0;
        }
        return Renderer.clamp01(v);
    }
}
