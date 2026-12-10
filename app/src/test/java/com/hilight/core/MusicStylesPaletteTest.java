package com.hilight.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Random;

import org.junit.Test;

public final class MusicStylesPaletteTest {

    private static final int WHITE = 0xFFFFFFFF;
    private static final String[] ALL_STYLES = {
            MusicStyles.SPECTRUM,
            MusicStyles.PULSE,
            MusicStyles.BURST,
            MusicStyles.CHASE,
            MusicStyles.RIPPLE
    };

    @Test
    public void paletteFramesUseOnlyPaletteColorsAndBlendsWithOpaqueAlpha() {
        // Red + Blue palette -> every palette colour and blend between them must have G == 0
        int[] redBlue = {0xFFFF0000, 0xFF0000FF};
        MusicStyles styles = new MusicStyles();
        styles.setPalette(redBlue);

        double[] full = new double[MusicAnalyzer.BANDS];
        Arrays.fill(full, 1.0);
        MusicAnalyzer.Snapshot init = MusicAnalyzer.Snapshot.of(full, 0L, 0.0, 120.0, false);
        MusicAnalyzer.Snapshot beat = MusicAnalyzer.Snapshot.of(full, 1L, 1.0, 120.0, false);

        for (String style : ALL_STYLES) {
            styles.reset();
            int[] f0 = styles.frame(style, init, 0L, 8, MusicStyles.COLOR_PALETTE, WHITE);
            int[] f1 = styles.frame(style, beat, 50L, 8, MusicStyles.COLOR_PALETTE, WHITE);
            int[] f2 = styles.frame(style, beat, 150L, 8, MusicStyles.COLOR_PALETTE, WHITE);
            for (int[] frame : new int[][]{f0, f1, f2}) {
                assertEquals(8, frame.length);
                for (int c : frame) {
                    assertEquals("alpha must be 0xFF", 0xFF, (c >>> 24) & 0xFF);
                    int g = (c >> 8) & 0xFF;
                    assertEquals("red+blue palette must never produce green channel in " + style, 0, g);
                }
            }
        }
    }

    @Test
    public void nullPaletteFallsBackToRainbowMatchingRainbowSampleShape() {
        MusicStyles paletteMode = new MusicStyles();
        paletteMode.setPalette(null);
        MusicStyles rainbowMode = new MusicStyles();

        double[] full = new double[MusicAnalyzer.BANDS];
        Arrays.fill(full, 1.0);
        MusicAnalyzer.Snapshot snap = MusicAnalyzer.Snapshot.of(full, 0L, 0.0, 120.0, false);

        // At t = 0 (palettePhase == 0), null-palette COLOR_PALETTE equals COLOR_RAINBOW exactly
        int[] palFrame = paletteMode.frame(
                MusicStyles.SPECTRUM, snap, 0L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        int[] rainFrame = rainbowMode.frame(
                MusicStyles.SPECTRUM, snap, 0L, 8, MusicStyles.COLOR_RAINBOW, WHITE);
        assertArrayEquals(rainFrame, palFrame);

        // Over time with loud audio, fallback rainbow also drifts with palettePhase
        int[] later = paletteMode.frame(
                MusicStyles.SPECTRUM, snap, 500L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        assertFalse("null-palette fallback should advance phase over time",
                Arrays.equals(palFrame, later));
        for (int c : later) {
            assertEquals(0xFF, (c >>> 24) & 0xFF);
        }
    }

    @Test
    public void colorsMoveMuchMoreWithLoudAudioThanSilenceOverTwoSeconds() {
        int[] palette = {0xFFFF0000, 0xFF00FF00, 0xFF0000FF};
        MusicStyles loudStyles = new MusicStyles();
        MusicStyles quietStyles = new MusicStyles();
        loudStyles.setPalette(palette);
        quietStyles.setPalette(palette);

        double[] full = new double[MusicAnalyzer.BANDS];
        Arrays.fill(full, 1.0);
        MusicAnalyzer.Snapshot loud = MusicAnalyzer.Snapshot.of(full, 0L, 0.0, 120.0, false);
        MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();

        // Advance both for 2 seconds in 50 ms steps (40 steps = 2000 ms)
        // Measure cumulative colour movement per frame (and compare palette position at end)
        long t = 0L;
        int[] loudPrev = loudStyles.frame(
                MusicStyles.SPECTRUM, loud, t, 8, MusicStyles.COLOR_PALETTE, WHITE);
        quietStyles.frame(MusicStyles.SPECTRUM, silence, t, 8, MusicStyles.COLOR_PALETTE, WHITE);
        // Probe quietStyles' starting palette colour via a single loud probe frame? Instead, run a
        // parallel quiet baseline starting from t=0:
        long loudCumulativeDiff = 0L;
        for (int i = 1; i <= 40; i++) {
            t += 50L;
            int[] loudCur = loudStyles.frame(
                    MusicStyles.SPECTRUM, loud, t, 8, MusicStyles.COLOR_PALETTE, WHITE);
            loudCumulativeDiff += rgbDistanceSum(loudPrev, loudCur);
            loudPrev = loudCur;

            quietStyles.frame(MusicStyles.SPECTRUM, silence, t, 8, MusicStyles.COLOR_PALETTE, WHITE);
        }

        // Probe quietStyles at t=2000 (dt=0) with full brightness to inspect how far its phase drifted
        MusicStyles refStyles = new MusicStyles();
        refStyles.setPalette(palette);
        int[] startRef = refStyles.frame(
                MusicStyles.SPECTRUM, loud, 0L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        int[] quietAfter2s = quietStyles.frame(
                MusicStyles.SPECTRUM, loud, t, 8, MusicStyles.COLOR_PALETTE, WHITE);
        long quietDrift = rgbDistanceSum(startRef, quietAfter2s);

        // Over 2 s: silence drifts 0.04 cycles (~30-40 RGB delta per LED), loud travels 0.94 cycles
        assertTrue("loud audio should produce large cumulative colour motion, got " + loudCumulativeDiff,
                loudCumulativeDiff > 3000L);
        assertTrue("silence should barely drift over 2 s, got " + quietDrift,
                quietDrift > 0L && quietDrift < 500L);
        assertTrue("loud motion must vastly exceed silence drift",
                loudCumulativeDiff > quietDrift * 8L);
    }

    @Test
    public void crossfadeStartsAtOldAndEndsAtNewAfter1200Ms() {
        int[] palOld = {0xFFFF0000}; // pure red
        int[] palNew = {0xFF0000FF}; // pure blue

        MusicStyles styles = new MusicStyles();
        styles.setPalette(palOld);

        double[] full = new double[MusicAnalyzer.BANDS];
        Arrays.fill(full, 1.0);
        MusicAnalyzer.Snapshot loud = MusicAnalyzer.Snapshot.of(full, 0L, 0.0, 120.0, false);

        // First frame (before any change) must immediately be palOld (no fade on first frame)
        int[] initial = styles.frame(MusicStyles.SPECTRUM, loud, 0L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        for (int c : initial) {
            assertEquals(0xFFFF0000, c);
        }

        // Change palette after first frame -> next frame starts 1200 ms crossfade at t=0
        styles.setPalette(palNew);
        int[] atFadeStart = styles.frame(
                MusicStyles.SPECTRUM, loud, 100L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        for (int c : atFadeStart) {
            assertEquals("crossfade at fade t=0 must equal old palette", 0xFFFF0000, c);
        }

        // Halfway (600 ms later -> t=700 ms): must be ~50/50 blend of red and blue
        int[] atMid = styles.frame(
                MusicStyles.SPECTRUM, loud, 700L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        int expectedMid = AlbumPalette.blend(0xFFFF0000, 0xFF0000FF, 0.5);
        for (int c : atMid) {
            assertEquals("crossfade at 600 ms must be midpoint blend", expectedMid, c);
        }

        // At 1200 ms after fade start (t=1300 ms): must equal new palette
        int[] atEnd = styles.frame(
                MusicStyles.SPECTRUM, loud, 1300L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        for (int c : atEnd) {
            assertEquals("crossfade after 1200 ms must equal new palette", 0xFF0000FF, c);
        }

        // Re-setting the identical palette must NOT trigger a crossfade
        styles.setPalette(new int[]{0xFF0000FF});
        int[] afterSame = styles.frame(
                MusicStyles.SPECTRUM, loud, 1350L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        for (int c : afterSame) {
            assertEquals(0xFF0000FF, c);
        }
    }

    @Test
    public void resetKeepsPaletteIntact() {
        int[] greenOnly = {0xFF00FF00};
        MusicStyles styles = new MusicStyles();
        styles.setPalette(greenOnly);

        double[] full = new double[MusicAnalyzer.BANDS];
        Arrays.fill(full, 1.0);
        MusicAnalyzer.Snapshot loud = MusicAnalyzer.Snapshot.of(full, 1L, 1.0, 120.0, false);

        styles.frame(MusicStyles.SPECTRUM, loud, 0L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        styles.reset();

        int[] afterReset = styles.frame(
                MusicStyles.SPECTRUM, loud, 100L, 8, MusicStyles.COLOR_PALETTE, WHITE);
        for (int c : afterReset) {
            assertEquals("palette must survive reset()", 0xFF00FF00, c);
        }
    }

    @Test
    public void rainbowAndSingleModeMatchLegacyBooleanOverloadByteForByte() {
        Random rnd = new Random(777L);
        for (String style : ALL_STYLES) {
            MusicStyles legacy = new MusicStyles();
            MusicStyles modern = new MusicStyles();
            // Even with a palette configured, RAINBOW and SINGLE must ignore it and match legacy
            modern.setPalette(new int[]{0xFFFF00FF, 0xFF00FFFF});

            long beatCount = 0L;
            long t = 0L;
            for (int step = 0; step < 30; step++) {
                double[] levels = new double[MusicAnalyzer.BANDS];
                for (int b = 0; b < levels.length; b++) {
                    levels[b] = rnd.nextDouble();
                }
                if (rnd.nextDouble() < 0.3) {
                    beatCount++;
                }
                boolean silent = rnd.nextDouble() < 0.1;
                MusicAnalyzer.Snapshot snap = MusicAnalyzer.Snapshot.of(
                        levels, beatCount, rnd.nextDouble(), 90.0 + rnd.nextDouble() * 60.0, silent);
                boolean rainbow = (step % 2 == 0);
                int mode = rainbow ? MusicStyles.COLOR_RAINBOW : MusicStyles.COLOR_SINGLE;
                int tint = 0x00AA5533;

                int[] fLegacy = legacy.frame(style, snap, t, 8, rainbow, tint);
                int[] fModern = modern.frame(style, snap, t, 8, mode, tint);
                assertArrayEquals("mismatch for style=" + style + " step=" + step, fLegacy, fModern);
                for (int c : fModern) {
                    assertEquals(0xFF, (c >>> 24) & 0xFF);
                }
                t += 33L;
            }
        }
    }

    private static long rgbDistanceSum(int[] a, int[] b) {
        long sum = 0L;
        for (int i = 0; i < a.length; i++) {
            sum += Math.abs(((a[i] >> 16) & 0xFF) - ((b[i] >> 16) & 0xFF));
            sum += Math.abs(((a[i] >> 8) & 0xFF) - ((b[i] >> 8) & 0xFF));
            sum += Math.abs((a[i] & 0xFF) - (b[i] & 0xFF));
        }
        return sum;
    }
}
