package com.hilight.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class MusicAnalyzerTest {

    private static final int SAMPLE_RATE = 44100;
    private static final int CHUNK_SIZE = 512;

    @Test
    public void bandEdgesAreLogSpacedAndStrictlyIncreasing() {
        double[] edges = MusicAnalyzer.bandEdges(
                MusicAnalyzer.BANDS, MusicAnalyzer.MIN_HZ, MusicAnalyzer.MAX_HZ);

        assertEquals(MusicAnalyzer.BANDS + 1, edges.length);
        assertEquals(40.0, edges[0], 1e-9);
        assertEquals(12000.0, edges[MusicAnalyzer.BANDS], 1e-9);

        double expectedRatio = Math.pow(12000.0 / 40.0, 1.0 / MusicAnalyzer.BANDS);
        for (int i = 1; i < edges.length; i++) {
            assertTrue("edges must strictly increase at " + i, edges[i] > edges[i - 1]);
            double ratio = edges[i] / edges[i - 1];
            assertEquals("log-spaced ratio at " + i, expectedRatio, ratio, 1e-6);
        }
    }

    @Test
    public void pureSinesActivateExpectedBands() {
        assertSineActivatesBand(60.0, 0);
        assertSineActivatesBand(1000.0, bandContaining(1000.0));
        assertSineActivatesBand(5000.0, bandContaining(5000.0));
    }

    @Test
    public void silenceAfterToneDecaysLevelsAndTriggersSilenceGate() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(analyzer, sinePcm(1000.0, 0.5, 1.0));
        assertFalse(analyzer.snapshot().silent);

        short[] zeros = new short[SAMPLE_RATE];
        pushInChunks(analyzer, zeros);

        MusicAnalyzer.Snapshot snap = analyzer.snapshot();
        assertTrue("expected silent=true after 1 s of zeros", snap.silent);
        assertTrue("expected silentForMs > 500, got " + snap.silentForMs, snap.silentForMs > 500L);
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            assertTrue("band " + b + " should decay below 0.05, got " + snap.level(b),
                    snap.level(b) < 0.05);
        }
    }

    @Test
    public void autoGainLiftsQuietToneAndRecoversAfterLoudTone() {
        int band1k = bandContaining(1000.0);

        // Quiet tone alone for 6 s -> AGC lifts it above 0.5
        MusicAnalyzer quietAnalyzer = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(quietAnalyzer, sinePcm(1000.0, 0.05, 6.0));
        double quietLevel = quietAnalyzer.snapshot().level(band1k);
        assertTrue("expected AGC to lift quiet tone > 0.5, got " + quietLevel, quietLevel > 0.5);

        // Loud tone (2 s) followed by quiet tone (6 s) -> recovers within 6 s
        MusicAnalyzer transitionAnalyzer = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(transitionAnalyzer, sinePcm(1000.0, 0.8, 2.0));
        pushInChunks(transitionAnalyzer, sinePcm(1000.0, 0.05, 6.0));
        double recoveredLevel = transitionAnalyzer.snapshot().level(band1k);
        assertTrue("expected AGC recovery > 0.5 within 6 s, got " + recoveredLevel,
                recoveredLevel > 0.5);
    }

    @Test
    public void kickTrackDetectsBeatsAndEstimatesTempo() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        int totalSamples = SAMPLE_RATE * 8;
        short[] pcm = new short[totalSamples];
        for (int i = 0; i < totalSamples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double tInBeat = t % 0.5;
            double kick = 0.8 * Math.exp(-tInBeat / 0.060) * Math.sin(2.0 * Math.PI * 60.0 * t);
            double hum = 0.02 * Math.sin(2.0 * Math.PI * 3000.0 * t);
            pcm[i] = toPcm16(kick + hum);
        }

        pushInChunks(analyzer, pcm);
        MusicAnalyzer.Snapshot snap = analyzer.snapshot();

        assertTrue("expected beatCount in 14..17, got " + snap.beatCount,
                snap.beatCount >= 14L && snap.beatCount <= 17L);
        assertTrue("expected bpm in 110..130, got " + snap.bpm,
                snap.bpm >= 110.0 && snap.bpm <= 130.0);
        assertTrue("expected lastBeatMs >= 0", snap.lastBeatMs >= 0L);
        assertTrue("expected positive beatStrength", snap.beatStrength > 0.0);
    }

    @Test
    public void steadySineProducesAtMostOneInitialOnset() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(analyzer, sinePcm(60.0, 0.5, 4.0));

        MusicAnalyzer.Snapshot snap = analyzer.snapshot();
        assertTrue("expected steady 60 Hz sine beatCount <= 1, got " + snap.beatCount,
                snap.beatCount <= 1L);
    }

    @Test
    public void visualizerFftPathActivatesMatchingBand() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        int n = 1024;
        int samplingRateMilliHz = 44_100_000;
        double binHz = (samplingRateMilliHz / 1000.0) / n;
        int bin1k = (int) Math.round(1000.0 / binHz);

        byte[] fft = new byte[n];
        fft[2 * bin1k] = 100;
        fft[2 * bin1k + 1] = 0;

        for (int i = 0; i < 30; i++) {
            analyzer.pushVisualizerFft(fft, samplingRateMilliHz);
        }

        MusicAnalyzer.Snapshot snap = analyzer.snapshot();
        int expectedBand = bandContaining(1000.0);
        assertFalse(snap.silent);
        assertEquals(expectedBand, argMax(snap));
        assertTrue("expected 1 kHz band > 0.5, got " + snap.level(expectedBand),
                snap.level(expectedBand) > 0.5);
        assertEquals(600L, snap.timeMs);
    }

    @Test
    public void broadbandLoudCompressedVisualizerFftShowsDynamicRangeAndDetectsBeats() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        int n = 1024;
        int half = n >> 1;
        int samplingRateMilliHz = 44_100_000;
        double binHz = (samplingRateMilliHz / 1000.0) / n;

        double[] minLevel = new double[MusicAnalyzer.BANDS];
        double[] maxLevel = new double[MusicAnalyzer.BANDS];
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            minLevel[b] = 1.0;
            maxLevel[b] = 0.0;
        }

        byte[] fft = new byte[n];
        for (int frame = 0; frame < 250; frame++) {
            int tMs = frame * 20;
            double kickEnv = Math.exp(-(tMs % 500) / 75.0);
            double midEnv = Math.exp(-((tMs + 250) % 500) / 90.0);
            double hiEnv = Math.exp(-((tMs + 125) % 500) / 80.0);

            fft[0] = (byte) 72;
            fft[1] = (byte) 72;
            for (int k = 1; k < half; k++) {
                double freq = k * binHz;
                double base = 0.55 + 0.08 * ((k % 5) / 4.0);
                double amp;
                if (freq <= 340.0) {
                    amp = base + 0.30 * kickEnv;
                } else if (freq <= 2886.0) {
                    amp = base + 0.27 * midEnv;
                } else {
                    amp = base + 0.27 * hiEnv;
                }
                int mag = Math.min(127, (int) Math.round(amp * 128.0));
                fft[2 * k] = (byte) mag;
                fft[2 * k + 1] = 0;
            }

            analyzer.pushVisualizerFft(fft, samplingRateMilliHz, 20L);
            if (frame >= 50) { // ignore initial 1 s warmup
                MusicAnalyzer.Snapshot s = analyzer.snapshot();
                for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
                    double lv = s.level(b);
                    if (lv < minLevel[b]) {
                        minLevel[b] = lv;
                    }
                    if (lv > maxLevel[b]) {
                        maxLevel[b] = lv;
                    }
                }
            }
        }

        MusicAnalyzer.Snapshot snap = analyzer.snapshot();
        assertFalse("loud broadband visualizer input should not be silent", snap.silent);
        assertTrue("expected beatCount >= 4, got " + snap.beatCount, snap.beatCount >= 4L);
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            double range = maxLevel[b] - minLevel[b];
            assertTrue("expected band " + b + " dynamic range >= 0.30 (min="
                    + minLevel[b] + ", max=" + maxLevel[b] + ")", range >= 0.30);
        }
    }

    @Test
    public void quietVisualizerSignalRegistersNonSilentAndLiftsViaAgc() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        int n = 1024;
        int half = n >> 1;
        int samplingRateMilliHz = 44_100_000;
        double binHz = (samplingRateMilliHz / 1000.0) / n;

        byte[] fft = new byte[n];
        for (int k = 1; k < half; k++) {
            double freq = k * binHz;
            if (freq >= MusicAnalyzer.MIN_HZ && freq < MusicAnalyzer.MAX_HZ) {
                fft[2 * k] = (byte) (3 + (k % 8)); // 3..10 out of 128
                fft[2 * k + 1] = 0;
            }
        }

        for (int frame = 0; frame < 150; frame++) {
            analyzer.pushVisualizerFft(fft, samplingRateMilliHz, 20L);
        }

        MusicAnalyzer.Snapshot snap = analyzer.snapshot();
        assertFalse("quiet visualizer signal should not be gated as silent", snap.silent);
        double maxBand = 0.0;
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            if (snap.level(b) > maxBand) {
                maxBand = snap.level(b);
            }
        }
        assertTrue("expected AGC to lift quiet visualizer signal > 0.5, got " + maxBand,
                maxBand > 0.5);
    }

    @Test
    public void dcOnlyVisualizerFftIsGatedAsSilence() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        int n = 1024;
        int samplingRateMilliHz = 44_100_000;
        byte[] fft = new byte[n];
        // DC and Nyquist bins only (indices 0 and 1); all audio bins k = 1..half-1 are zero.
        fft[0] = (byte) 64;
        fft[1] = (byte) 64;

        for (int frame = 0; frame < 30; frame++) {
            analyzer.pushVisualizerFft(fft, samplingRateMilliHz, 20L);
        }

        MusicAnalyzer.Snapshot snap = analyzer.snapshot();
        assertTrue("DC-only Visualizer FFT must be gated as silence", snap.silent);
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            assertEquals("band " + b + " should be 0.0 on DC-only FFT", 0.0, snap.level(b), 1e-6);
        }
    }

    @Test
    public void pushSilenceDecaysFrozenSnapshotToSilenceWhenCallbacksStop() {
        // 1) PCM capture whose read loop stopped mid-song: incremental pushSilence(33) decays to silence.
        MusicAnalyzer pcm = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(pcm, sinePcm(1000.0, 0.5, 1.0));
        assertFalse(pcm.snapshot().silent);

        for (int i = 0; i < 46; i++) { // 46 * 33 ms = 1518 ms
            pcm.pushSilence(33L);
        }
        MusicAnalyzer.Snapshot pcmAfter = pcm.snapshot();
        assertTrue("PCM analyzer should be silent after pushSilence", pcmAfter.silent);
        assertTrue("expected silentForMs >= 1500, got " + pcmAfter.silentForMs,
                pcmAfter.silentForMs >= 1500L);
        assertEquals(0.0, pcmAfter.loudness, 1e-9);
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            assertTrue("band " + b + " should decay below 0.01, got " + pcmAfter.level(b),
                    pcmAfter.level(b) < 0.01);
        }

        // 2) Visualizer capture whose callbacks stopped: single pushSilence(1500) also decays cleanly.
        MusicAnalyzer vis = new MusicAnalyzer(SAMPLE_RATE);
        int n = 1024;
        byte[] fft = new byte[n];
        for (int k = 1; k < (n >> 1); k++) {
            fft[2 * k] = 40;
        }
        for (int i = 0; i < 20; i++) {
            vis.pushVisualizerFft(fft, 44_100_000, 20L);
        }
        assertFalse(vis.snapshot().silent);

        vis.pushSilence(1500L);
        MusicAnalyzer.Snapshot visAfter = vis.snapshot();
        assertTrue("Visualizer analyzer should be silent after pushSilence", visAfter.silent);
        assertEquals(0.0, visAfter.loudness, 1e-9);
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            assertTrue("vis band " + b + " should decay below 0.01, got " + visAfter.level(b),
                    visAfter.level(b) < 0.01);
        }
    }

    @Test
    public void higherSensitivityNeverProducesLowerLevel() {
        short[] tone = sinePcm(1000.0, 0.4, 2.0);
        int band1k = bandContaining(1000.0);

        MusicAnalyzer low = new MusicAnalyzer(SAMPLE_RATE);
        low.setSensitivity(0.0);
        pushInChunks(low, tone);

        MusicAnalyzer mid = new MusicAnalyzer(SAMPLE_RATE);
        mid.setSensitivity(0.5);
        pushInChunks(mid, tone);

        MusicAnalyzer high = new MusicAnalyzer(SAMPLE_RATE);
        high.setSensitivity(1.0);
        pushInChunks(high, tone);

        double lvLow = low.snapshot().level(band1k);
        double lvMid = mid.snapshot().level(band1k);
        double lvHigh = high.snapshot().level(band1k);

        assertTrue("expected mid >= low (" + lvMid + " vs " + lvLow + ")", lvMid >= lvLow);
        assertTrue("expected high >= mid (" + lvHigh + " vs " + lvMid + ")", lvHigh >= lvMid);
        assertTrue("expected high > low (" + lvHigh + " vs " + lvLow + ")", lvHigh > lvLow);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveSampleRate() {
        new MusicAnalyzer(0);
    }

    @Test
    public void resetClearsAnalysisState() {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(analyzer, sinePcm(1000.0, 0.5, 1.0));
        assertFalse(analyzer.snapshot().silent);

        analyzer.reset();
        MusicAnalyzer.Snapshot after = analyzer.snapshot();
        assertTrue(after.silent);
        assertEquals(0L, after.beatCount);
        assertEquals(-1L, after.lastBeatMs);
        assertEquals(0L, after.timeMs);
        assertEquals(120.0, after.bpm, 1e-9);
        assertEquals(0.0, after.average(), 1e-9);
    }

    private static void assertSineActivatesBand(double freqHz, int expectedBand) {
        MusicAnalyzer analyzer = new MusicAnalyzer(SAMPLE_RATE);
        pushInChunks(analyzer, sinePcm(freqHz, 0.5, 2.0));
        MusicAnalyzer.Snapshot snap = analyzer.snapshot();

        assertFalse("tone at " + freqHz + " Hz should not be silent", snap.silent);
        assertEquals("max band for " + freqHz + " Hz", expectedBand, argMax(snap));
        assertTrue("expected level > 0.5 at " + freqHz + " Hz, got " + snap.level(expectedBand),
                snap.level(expectedBand) > 0.5);
    }

    private static int bandContaining(double freqHz) {
        double[] edges = MusicAnalyzer.bandEdges(
                MusicAnalyzer.BANDS, MusicAnalyzer.MIN_HZ, MusicAnalyzer.MAX_HZ);
        for (int b = 0; b < MusicAnalyzer.BANDS; b++) {
            if (freqHz >= edges[b] && freqHz < edges[b + 1]) {
                return b;
            }
        }
        throw new AssertionError("Frequency outside band range: " + freqHz);
    }

    private static int argMax(MusicAnalyzer.Snapshot snap) {
        int best = 0;
        for (int b = 1; b < MusicAnalyzer.BANDS; b++) {
            if (snap.level(b) > snap.level(best)) {
                best = b;
            }
        }
        return best;
    }

    private static short[] sinePcm(double freqHz, double amplitude, double seconds) {
        int count = (int) Math.round(SAMPLE_RATE * seconds);
        short[] pcm = new short[count];
        double step = 2.0 * Math.PI * freqHz / SAMPLE_RATE;
        for (int i = 0; i < count; i++) {
            pcm[i] = toPcm16(amplitude * Math.sin(step * i));
        }
        return pcm;
    }

    private static short toPcm16(double sample) {
        double clamped = Math.max(-1.0, Math.min(1.0, sample));
        return (short) Math.round(clamped * 32767.0);
    }

    private static void pushInChunks(MusicAnalyzer analyzer, short[] pcm) {
        for (int off = 0; off < pcm.length; off += CHUNK_SIZE) {
            int len = Math.min(CHUNK_SIZE, pcm.length - off);
            analyzer.pushPcm16(pcm, off, len, 1);
        }
    }
}
