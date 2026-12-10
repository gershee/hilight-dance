package com.hilight.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Random;

import org.junit.Test;

public final class MusicStylesTest {

    private static final int BLACK = 0xFF000000;
    private static final int WHITE = 0xFFFFFFFF;
    private static final String[] ALL_STYLES = {
            MusicStyles.SPECTRUM,
            MusicStyles.PULSE,
            MusicStyles.BURST,
            MusicStyles.CHASE,
            MusicStyles.RIPPLE
    };

    @Test
    public void everyStyleReturnsEightOpaqueColorsForRandomSnapshots() {
        assertTrue(MusicStyles.isKnown(MusicStyles.SPECTRUM));
        assertTrue(MusicStyles.isKnown(MusicStyles.PULSE));
        assertTrue(MusicStyles.isKnown(MusicStyles.BURST));
        assertTrue(MusicStyles.isKnown(MusicStyles.CHASE));
        assertTrue(MusicStyles.isKnown(MusicStyles.RIPPLE));
        assertFalse(MusicStyles.isKnown("unknown"));
        assertFalse(MusicStyles.isKnown(null));

        Random rnd = new Random(12345L);
        for (String style : ALL_STYLES) {
            MusicStyles styles = new MusicStyles();
            long beatCount = 0L;
            long t = 0L;
            for (int step = 0; step < 40; step++) {
                double[] levels = new double[MusicAnalyzer.BANDS];
                for (int b = 0; b < levels.length; b++) {
                    levels[b] = rnd.nextDouble();
                }
                if (rnd.nextDouble() < 0.25) {
                    beatCount++;
                }
                boolean silent = rnd.nextDouble() < 0.1;
                MusicAnalyzer.Snapshot snap = MusicAnalyzer.Snapshot.of(
                        levels, beatCount, rnd.nextDouble(), 80.0 + rnd.nextDouble() * 80.0, silent);
                boolean rainbow = (step % 2 == 0);
                // Pass a colour without alpha to verify alpha 0xFF is forced
                int[] frame = styles.frame(style, snap, t, 8, rainbow, 0x0044AAFF);
                assertEquals(8, frame.length);
                for (int c : frame) {
                    assertEquals("alpha must be 0xFF for " + style, 0xFF, (c >>> 24) & 0xFF);
                }
                t += 33L;
            }
        }

        // Edge cases: n <= 0 returns empty array; unknown style and null snapshot do not crash
        MusicStyles edge = new MusicStyles();
        assertEquals(0, edge.frame(MusicStyles.SPECTRUM, null, 0L, 0, true, WHITE).length);
        assertEquals(0, edge.frame(MusicStyles.PULSE, null, 0L, -3, false, WHITE).length);
        int[] fallback = edge.frame("nonexistent", null, 33L, 8, false, WHITE);
        assertEquals(8, fallback.length);
        for (int c : fallback) {
            assertEquals(BLACK, c);
        }
    }

    @Test
    public void spectrumLightsOnlyMatchingBandInSingleColorMode() {
        MusicStyles styles = new MusicStyles();
        double[] levels = new double[MusicAnalyzer.BANDS];
        levels[3] = 1.0;
        MusicAnalyzer.Snapshot snap = MusicAnalyzer.Snapshot.of(levels, 0L, 0.0, 120.0, false);

        int tint = 0xFF33AA55;
        int[] frame = styles.frame(MusicStyles.SPECTRUM, snap, 0L, 8, false, tint);

        assertEquals(8, frame.length);
        assertEquals(tint, frame[3]);
        for (int i = 0; i < 8; i++) {
            if (i != 3) {
                assertEquals("LED " + i + " should be dark", BLACK, frame[i]);
            }
        }
    }

    @Test
    public void allStylesDecayToBlackAfterTwoSecondsOfSilence() {
        double[] loud = new double[MusicAnalyzer.BANDS];
        Arrays.fill(loud, 1.0);
        MusicAnalyzer.Snapshot init = MusicAnalyzer.Snapshot.of(loud, 0L, 0.0, 120.0, false);
        MusicAnalyzer.Snapshot beat = MusicAnalyzer.Snapshot.of(loud, 1L, 1.0, 120.0, false);
        MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();

        for (String style : ALL_STYLES) {
            MusicStyles styles = new MusicStyles();
            styles.frame(style, init, 0L, 8, true, WHITE);
            styles.frame(style, beat, 33L, 8, true, WHITE);

            int[] frame = null;
            long t = 66L;
            // 61 steps * 33 ms = 2013 ms of silence
            for (int k = 0; k < 61; k++) {
                frame = styles.frame(style, silence, t, 8, true, WHITE);
                t += 33L;
            }

            assertEquals(8, frame.length);
            for (int i = 0; i < 8; i++) {
                assertEquals("style " + style + " LED " + i + " should be black after 2 s silence",
                        BLACK, frame[i]);
            }
        }
    }

    @Test
    public void pulseSpikesOnBeatAndDecaysWithinOneSecond() {
        MusicStyles styles = new MusicStyles();
        double[] zeroLevels = new double[MusicAnalyzer.BANDS];
        MusicAnalyzer.Snapshot before = MusicAnalyzer.Snapshot.of(zeroLevels, 0L, 0.0, 120.0, false);
        MusicAnalyzer.Snapshot onBeat = MusicAnalyzer.Snapshot.of(zeroLevels, 1L, 1.0, 120.0, false);
        MusicAnalyzer.Snapshot after = MusicAnalyzer.Snapshot.of(zeroLevels, 1L, 0.0, 120.0, false);

        styles.frame(MusicStyles.PULSE, before, 0L, 8, false, WHITE);
        int[] peak = styles.frame(MusicStyles.PULSE, onBeat, 33L, 8, false, WHITE);
        assertTrue("beat frame max channel should be >= 200, got " + maxChannel(peak),
                maxChannel(peak) >= 200);

        int[] decayed = null;
        for (long t = 66L; t <= 1033L; t += 33L) {
            decayed = styles.frame(MusicStyles.PULSE, after, t, 8, false, WHITE);
        }
        assertTrue("1 s later max channel should be < 30, got " + maxChannel(decayed),
                maxChannel(decayed) < 30);
    }

    @Test
    public void burstAndRippleExpandOutwardFromOrigin() {
        assertOutwardExpansion(MusicStyles.BURST, 3);
        assertOutwardExpansion(MusicStyles.RIPPLE, 5);
    }

    @Test
    public void chaseHeadAdvancesOverTimeAt120Bpm() {
        MusicStyles styles = new MusicStyles();
        double[] mid = new double[MusicAnalyzer.BANDS];
        Arrays.fill(mid, 0.5);
        MusicAnalyzer.Snapshot snap = MusicAnalyzer.Snapshot.of(mid, 0L, 0.0, 120.0, false);

        // At 120 BPM with n=8, chase advances at (120/60) * (8/2) = 8 LEDs/s = 1 LED per 125 ms
        int head0 = brightestLed(styles.frame(MusicStyles.CHASE, snap, 0L, 8, false, WHITE));
        int head1 = brightestLed(styles.frame(MusicStyles.CHASE, snap, 125L, 8, false, WHITE));
        int head2 = brightestLed(styles.frame(MusicStyles.CHASE, snap, 250L, 8, false, WHITE));
        int head4 = brightestLed(styles.frame(MusicStyles.CHASE, snap, 500L, 8, false, WHITE));

        assertEquals(0, head0);
        assertEquals(1, head1);
        assertEquals(2, head2);
        assertEquals(4, head4);
    }

    @Test
    public void resetPreventsSpuriousBeatOnFirstFrame() {
        MusicStyles styles = new MusicStyles();
        double[] zeroLevels = new double[MusicAnalyzer.BANDS];
        MusicAnalyzer.Snapshot init = MusicAnalyzer.Snapshot.of(zeroLevels, 0L, 0.0, 120.0, false);
        MusicAnalyzer.Snapshot beat1 = MusicAnalyzer.Snapshot.of(zeroLevels, 1L, 1.0, 120.0, false);

        // Prime state with a beat, then reset
        styles.frame(MusicStyles.PULSE, init, 0L, 8, false, WHITE);
        styles.frame(MusicStyles.PULSE, beat1, 33L, 8, false, WHITE);
        styles.reset();

        // First frame after reset has a high beatCount but must only record it, not fire a beat
        MusicAnalyzer.Snapshot alreadyHigh =
                MusicAnalyzer.Snapshot.of(zeroLevels, 5L, 1.0, 120.0, false);
        int[] firstAfterReset = styles.frame(MusicStyles.PULSE, alreadyHigh, 100L, 8, false, WHITE);
        assertEquals("no spurious beat expected on first frame after reset",
                0, maxChannel(firstAfterReset));

        // Subsequent increment must fire normally
        MusicAnalyzer.Snapshot nextBeat =
                MusicAnalyzer.Snapshot.of(zeroLevels, 6L, 1.0, 120.0, false);
        int[] afterNextBeat = styles.frame(MusicStyles.PULSE, nextBeat, 133L, 8, false, WHITE);
        assertTrue("subsequent beat should spike pulse, got " + maxChannel(afterNextBeat),
                maxChannel(afterNextBeat) >= 200);
    }

    private static void assertOutwardExpansion(String style, int expectedOrigin) {
        MusicStyles styles = new MusicStyles();
        double[] zeroLevels = new double[MusicAnalyzer.BANDS];
        MusicAnalyzer.Snapshot before = MusicAnalyzer.Snapshot.of(zeroLevels, 0L, 0.0, 120.0, false);
        MusicAnalyzer.Snapshot onBeat = MusicAnalyzer.Snapshot.of(zeroLevels, 1L, 1.0, 120.0, false);
        MusicAnalyzer.Snapshot sustain = MusicAnalyzer.Snapshot.of(zeroLevels, 1L, 0.0, 120.0, false);

        styles.frame(style, before, 0L, 8, false, WHITE);
        int[] atBeat = styles.frame(style, onBeat, 100L, 8, false, WHITE);
        assertEquals(style + " origin should be brightest at beat start",
                expectedOrigin, brightestLed(atBeat));
        assertTrue(style + " origin should be visibly lit",
                channelBrightness(atBeat[expectedOrigin]) >= 200);

        int[] plus100 = styles.frame(style, sustain, 200L, 8, false, WHITE);
        int[] plus300 = styles.frame(style, sustain, 400L, 8, false, WHITE);
        assertFalse(style + " frames at +100 ms and +300 ms should differ",
                Arrays.equals(plus100, plus300));

        // LED at circular distance 3 from origin should brighten as the wavefront moves outward
        int outerLed = (expectedOrigin + 3) % 8;
        assertTrue(style + " outer LED should brighten from +100 ms to +300 ms",
                channelBrightness(plus300[outerLed]) > channelBrightness(plus100[outerLed]));
    }

    private static int brightestLed(int[] frame) {
        int best = 0;
        int bestVal = channelBrightness(frame[0]);
        for (int i = 1; i < frame.length; i++) {
            int val = channelBrightness(frame[i]);
            if (val > bestVal) {
                bestVal = val;
                best = i;
            }
        }
        return best;
    }

    private static int maxChannel(int[] frame) {
        int max = 0;
        for (int c : frame) {
            max = Math.max(max, channelBrightness(c));
        }
        return max;
    }

    private static int channelBrightness(int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        return Math.max(r, Math.max(g, b));
    }
}
