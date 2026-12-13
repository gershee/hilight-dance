package com.hilight.core;

import java.util.Arrays;

/**
 * Pure-Java music analyser turning PCM audio or Android Visualizer FFT frames into 8
 * log-spaced band levels in [0, 1], onset (beat) events, and a tempo (BPM) estimate.
 *
 * <p>Thread-safe: all public instance methods are {@code synchronized} so an audio capture
 * thread can push samples while the LED render loop reads {@link #snapshot()}.
 *
 * <p>Deterministic: time advances solely from the analysis step size rather than the wall clock.
 */
public final class MusicAnalyzer {

    /** Number of log-spaced frequency bands. */
    public static final int BANDS = 8;

    /** PCM analysis window size in mono samples (power of two). */
    public static final int FFT_SIZE = 1024;

    /** PCM hop size in mono samples between consecutive analysis frames. */
    public static final int HOP = 512;

    /** Lower edge of band 0 and the onset low-frequency range, in Hz. */
    public static final double MIN_HZ = 40.0;

    /** Upper edge of the highest frequency band, in Hz. */
    public static final double MAX_HZ = 12000.0;

    /** Time-domain RMS threshold below which PCM frames are treated as silence. */
    public static final double SILENCE_RMS = 0.004;

    private static final double VISUALIZER_SILENCE_RMS = 0.0006;
    private static final double MIN_PEAK = 0.08;
    private static final double MIN_FLUX = 0.05;
    private static final double ONSET_MAX_HZ = 180.0;
    private static final double PEAK_HOLD_MS = 800.0;
    private static final double PEAK_DECAY_MS = 2200.0;
    private static final double FLOOR_FALL_MS = 300.0;
    private static final double FLOOR_RISE_MS = 2500.0;
    private static final double REFRACTORY_MS = 250.0;
    private static final double MIN_IOI_MS = 250.0;
    private static final double MAX_IOI_MS = 1500.0;
    private static final double DEFAULT_BPM = 120.0;
    private static final long DEFAULT_VISUALIZER_STEP_MS = 20L;
    private static final long SILENCE_STEP_CHUNK_MS = DEFAULT_VISUALIZER_STEP_MS;
    private static final long MAX_SILENCE_STEP_MS = 60_000L;
    private static final double[] ZERO_MAGS = new double[FFT_SIZE / 2 + 1];
    private static final int MAX_IOI_HISTORY = 8;

    /**
     * Immutable snapshot of the latest analysis state.
     */
    public static final class Snapshot {

        /** Per-band normalised levels in [0, 1], length {@link #BANDS}. */
        public final double[] levels;

        /** Monotonic count of detected onsets since construction or {@link #reset()}. */
        public final long beatCount;

        /** Strength of the most recent onset in [0, 1]. */
        public final double beatStrength;

        /** Analysis clock timestamp (ms) of the latest onset, or -1 if none yet. */
        public final long lastBeatMs;

        /** Estimated tempo in beats per minute (defaults to 120). */
        public final double bpm;

        /** Raw frame RMS loudness before auto-gain. */
        public final double loudness;

        /** True when the input is currently gated as silence. */
        public final boolean silent;

        /** Accumulated duration (ms) spent in silence. */
        public final long silentForMs;

        /** Analysis clock timestamp in milliseconds. */
        public final long timeMs;

        Snapshot(
                double[] levels,
                long beatCount,
                double beatStrength,
                long lastBeatMs,
                double bpm,
                double loudness,
                boolean silent,
                long silentForMs,
                long timeMs) {
            this.levels = new double[BANDS];
            if (levels != null) {
                int copyLen = Math.min(levels.length, BANDS);
                System.arraycopy(levels, 0, this.levels, 0, copyLen);
            }
            this.beatCount = beatCount;
            this.beatStrength = beatStrength;
            this.lastBeatMs = lastBeatMs;
            this.bpm = bpm;
            this.loudness = loudness;
            this.silent = silent;
            this.silentForMs = silentForMs;
            this.timeMs = timeMs;
        }

        /** Factory for synthetic snapshots: unit tests, the in-app demo preview, and source mixing. */
        public static Snapshot of(
                double[] levels,
                long beatCount,
                double beatStrength,
                double bpm,
                boolean silent) {
            return new Snapshot(
                    levels,
                    beatCount,
                    clamp01Safe(beatStrength),
                    beatCount > 0 ? 0L : -1L,
                    bpm > 0.0 ? bpm : DEFAULT_BPM,
                    silent ? 0.0 : 0.1,
                    silent,
                    silent ? 1000L : 0L,
                    0L);
        }

        /** Returns an all-zero silent snapshot. */
        public static Snapshot silence() {
            return new Snapshot(
                    new double[BANDS],
                    0L,
                    0.0,
                    -1L,
                    DEFAULT_BPM,
                    0.0,
                    true,
                    0L,
                    0L);
        }

        /** Returns the level for {@code band}, or 0 if out of range. */
        public double level(int band) {
            if (band < 0 || band >= levels.length) {
                return 0.0;
            }
            return levels[band];
        }

        /** Returns the arithmetic mean of all band levels. */
        public double average() {
            double sum = 0.0;
            for (int i = 0; i < levels.length; i++) {
                sum += levels[i];
            }
            return levels.length == 0 ? 0.0 : sum / levels.length;
        }
    }

    private final int sampleRate;
    private final double[] edges;
    private final double[] hann;

    // PCM mono ring buffer and reusable FFT work arrays
    private final double[] ring = new double[FFT_SIZE];
    private int ringPos;
    private int totalSamples;
    private int sinceLastHop;
    private final double[] fftRe = new double[FFT_SIZE];
    private final double[] fftIm = new double[FFT_SIZE];
    private final double[] pcmMags = new double[FFT_SIZE / 2 + 1];
    private double[] visualizerMags;

    // User-configurable parameters
    private double sensitivity = 0.5;
    private double smoothing = 0.5;

    // Band AGC and smoothed output state
    private final double[] peaks = new double[BANDS];
    private final double[] peakHoldMs = new double[BANDS];
    private final double[] floors = new double[BANDS];
    private final double[] levels = new double[BANDS];

    // Onset detection and tempo tracking state
    private double[] prevCompressedMags;
    private double[] fluxHistory;
    private int fluxHistPos;
    private int fluxHistCount;
    private long beatCount;
    private double beatStrength;
    private double lastBeatMs = -1.0;
    private final double[] ioiRing = new double[MAX_IOI_HISTORY];
    private int ioiPos;
    private int ioiCount;
    private double bpm = DEFAULT_BPM;

    // Analysis clock and loudness state (kept in double to avoid sub-ms PCM hop drift)
    private double loudness;
    private double clockMs;
    private double silentForMs;
    private boolean hasFrame;

    /**
     * Creates an analyser configured for PCM input at {@code sampleRate} Hz.
     *
     * @param sampleRate PCM sample rate in Hz (must be strictly positive)
     * @throws IllegalArgumentException if {@code sampleRate <= 0}
     */
    public MusicAnalyzer(int sampleRate) {
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be > 0, got " + sampleRate);
        }
        this.sampleRate = sampleRate;
        this.edges = bandEdges(BANDS, MIN_HZ, MAX_HZ);
        this.hann = new double[FFT_SIZE];
        for (int i = 0; i < FFT_SIZE; i++) {
            this.hann[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1)));
        }
        Arrays.fill(this.peaks, MIN_PEAK);
    }

    /**
     * Computes log-spaced frequency band edges.
     *
     * @param bands number of bands (must be {@code > 0})
     * @param minHz lower edge of the first band (must be {@code > 0})
     * @param maxHz upper edge of the last band (must be {@code > minHz})
     * @return strictly increasing array of length {@code bands + 1} with
     *         {@code edges[0] == minHz} and {@code edges[bands] == maxHz}
     * @throws IllegalArgumentException if arguments are non-positive or {@code maxHz <= minHz}
     */
    public static double[] bandEdges(int bands, double minHz, double maxHz) {
        if (bands <= 0 || minHz <= 0.0 || maxHz <= minHz
                || !Double.isFinite(minHz) || !Double.isFinite(maxHz)) {
            throw new IllegalArgumentException(
                    "Invalid band edges: bands=" + bands + " minHz=" + minHz + " maxHz=" + maxHz);
        }
        double[] result = new double[bands + 1];
        double ratio = maxHz / minHz;
        result[0] = minHz;
        for (int i = 1; i < bands; i++) {
            result[i] = minHz * Math.pow(ratio, (double) i / bands);
        }
        result[bands] = maxHz;
        return result;
    }

    /**
     * Sets input sensitivity in [0, 1] (clamped; default 0.5).
     * Maps linearly to gain {@code 0.45 + 1.55 * s}.
     */
    public synchronized void setSensitivity(double s) {
        this.sensitivity = clamp01Safe(s);
    }

    /**
     * Sets temporal smoothing in [0, 1] (clamped; default 0.5).
     * Higher values slow both attack and release.
     */
    public synchronized void setSmoothing(double s) {
        this.smoothing = clamp01Safe(s);
    }

    /**
     * Pushes interleaved signed 16-bit PCM samples.
     * Channels are averaged to mono, normalised to [-1, 1], and analysed every {@link #HOP}
     * samples once at least {@link #FFT_SIZE} samples have been observed.
     *
     * @param pcm      interleaved 16-bit sample array
     * @param offset   start index in {@code pcm}
     * @param length   number of {@code short} elements to read
     * @param channels number of interleaved channels (must be {@code > 0})
     */
    public synchronized void pushPcm16(short[] pcm, int offset, int length, int channels) {
        if (pcm == null || length <= 0 || channels <= 0) {
            return;
        }
        int start = Math.max(0, offset);
        int end = Math.min(pcm.length, start + length);
        int frames = (end - start) / channels;
        if (frames <= 0) {
            return;
        }

        double invScale = 1.0 / (channels * 32768.0);
        double binHz = (double) sampleRate / FFT_SIZE;
        double stepMs = (HOP * 1000.0) / sampleRate;
        int mask = FFT_SIZE - 1;

        for (int f = 0; f < frames; f++) {
            int base = start + f * channels;
            double sum = 0.0;
            for (int c = 0; c < channels; c++) {
                sum += pcm[base + c];
            }
            ring[ringPos] = sum * invScale;
            ringPos = (ringPos + 1) & mask;
            if (totalSamples < FFT_SIZE) {
                totalSamples++;
            }
            sinceLastHop++;

            if (totalSamples >= FFT_SIZE && sinceLastHop >= HOP) {
                sinceLastHop = 0;
                runPcmFrame(binHz, stepMs);
            }
        }
    }

    /**
     * Pushes an Android {@code Visualizer.getFft} byte array using the default 20 ms step.
     *
     * @param fft                 FFT bytes in Android Visualizer packed format
     * @param samplingRateMilliHz capture sampling rate in milliHertz
     */
    public synchronized void pushVisualizerFft(byte[] fft, int samplingRateMilliHz) {
        pushVisualizerFft(fft, samplingRateMilliHz, DEFAULT_VISUALIZER_STEP_MS);
    }

    /**
     * Pushes an Android {@code Visualizer.getFft} byte array with an explicit analysis step.
     *
     * @param fft                 FFT bytes in Android Visualizer packed format
     * @param samplingRateMilliHz capture sampling rate in milliHertz
     * @param stepMs              elapsed analysis time in milliseconds for this callback
     */
    public synchronized void pushVisualizerFft(byte[] fft, int samplingRateMilliHz, long stepMs) {
        if (fft == null || fft.length < 2 || (fft.length & 1) != 0
                || samplingRateMilliHz <= 0 || stepMs <= 0L) {
            return;
        }
        int n = fft.length;
        int half = n >> 1;
        int bins = half + 1;
        if (visualizerMags == null || visualizerMags.length != bins) {
            visualizerMags = new double[bins];
        }

        // Packed Visualizer format: [0]=DC real, [1]=Nyquist real, [2k, 2k+1]=Re/Im(k)
        double scale = 128.0 * 16.0;
        visualizerMags[0] = Math.abs((double) fft[0]) / scale;
        visualizerMags[half] = Math.abs((double) fft[1]) / scale;
        for (int k = 1; k < half; k++) {
            double re = fft[2 * k];
            double im = fft[2 * k + 1];
            visualizerMags[k] = Math.hypot(re, im) / scale;
        }

        // Exclude DC (k=0) and Nyquist (k=half) so an idle-mix DC offset never defeats silence gating.
        double sumSq = 0.0;
        int audioBins = Math.max(0, half - 1);
        for (int k = 1; k < half; k++) {
            double m = visualizerMags[k];
            sumSq += m * m;
        }
        double magRms = audioBins > 0 ? Math.sqrt(sumSq / audioBins) : 0.0;
        double binHz = (samplingRateMilliHz / 1000.0) / n;
        analyze(visualizerMags, binHz, magRms, (double) stepMs, VISUALIZER_SILENCE_RMS);
    }

    /**
     * Advances analysis by {@code stepMs} of zero-energy silence so stale captures decay cleanly
     * instead of holding their last active levels indefinitely when callbacks or PCM reads stop.
     */
    public synchronized void pushSilence(long stepMs) {
        if (stepMs <= 0L || !hasFrame) {
            return;
        }
        long remaining = Math.min(stepMs, MAX_SILENCE_STEP_MS);
        double binHz = (double) sampleRate / FFT_SIZE;
        while (remaining > 0L) {
            long chunk = Math.min(SILENCE_STEP_CHUNK_MS, remaining);
            analyze(ZERO_MAGS, binHz, 0.0, (double) chunk, SILENCE_RMS);
            remaining -= chunk;
        }
    }

    /** Returns an immutable snapshot of the current analysis state. */
    public synchronized Snapshot snapshot() {
        if (!hasFrame) {
            return Snapshot.silence();
        }
        boolean isSilent = silentForMs > 0.0;
        long roundedSilentMs = isSilent ? Math.max(1L, Math.round(silentForMs)) : 0L;
        long roundedLastBeat = lastBeatMs < 0.0 ? -1L : Math.round(lastBeatMs);
        return new Snapshot(
                levels,
                beatCount,
                beatStrength,
                roundedLastBeat,
                bpm,
                loudness,
                isSilent,
                roundedSilentMs,
                Math.round(clockMs));
    }

    /** Clears all buffered audio, band history, onset history, and clock state. */
    public synchronized void reset() {
        Arrays.fill(ring, 0.0);
        ringPos = 0;
        totalSamples = 0;
        sinceLastHop = 0;

        Arrays.fill(peaks, MIN_PEAK);
        Arrays.fill(peakHoldMs, 0.0);
        Arrays.fill(floors, 0.0);
        Arrays.fill(levels, 0.0);

        prevCompressedMags = null;
        if (fluxHistory != null) {
            Arrays.fill(fluxHistory, 0.0);
        }
        fluxHistPos = 0;
        fluxHistCount = 0;

        beatCount = 0L;
        beatStrength = 0.0;
        lastBeatMs = -1.0;
        ioiPos = 0;
        ioiCount = 0;
        bpm = DEFAULT_BPM;

        loudness = 0.0;
        clockMs = 0.0;
        silentForMs = 0.0;
        hasFrame = false;
    }

    private void runPcmFrame(double binHz, double stepMs) {
        int mask = FFT_SIZE - 1;
        double sumSq = 0.0;
        for (int i = 0; i < FFT_SIZE; i++) {
            double sample = ring[(ringPos + i) & mask];
            sumSq += sample * sample;
            fftRe[i] = sample * hann[i];
            fftIm[i] = 0.0;
        }
        double rms = Math.sqrt(sumSq / FFT_SIZE);

        fft(fftRe, fftIm);
        double invN = 1.0 / FFT_SIZE;
        int half = FFT_SIZE >> 1;
        for (int k = 0; k <= half; k++) {
            pcmMags[k] = Math.hypot(fftRe[k], fftIm[k]) * invN;
        }

        analyze(pcmMags, binHz, rms, stepMs, SILENCE_RMS);
    }

    private void analyze(
            double[] mags,
            double binHz,
            double frameLoudness,
            double stepMs,
            double silenceThreshold) {
        hasFrame = true;
        clockMs += stepMs;
        loudness = frameLoudness;

        boolean frameSilent = frameLoudness < silenceThreshold;
        if (frameSilent) {
            silentForMs += stepMs;
        } else {
            silentForMs = 0.0;
        }

        double gain = 0.45 + 1.55 * sensitivity;
        double attack = 1.0 - 0.5 * smoothing;
        double release = 0.6 - 0.54 * smoothing;
        double peakDecay = Math.exp(-stepMs / PEAK_DECAY_MS);
        double floorFall = 1.0 - Math.exp(-stepMs / FLOOR_FALL_MS);
        double floorRise = 1.0 - Math.exp(-stepMs / FLOOR_RISE_MS);
        int binCount = mags.length;

        // Per-band mean magnitude -> log compression -> decaying-peak AGC -> asymmetric smoothing
        for (int b = 0; b < BANDS; b++) {
            double lo = edges[b];
            double hi = edges[b + 1];
            double sum = 0.0;
            int count = 0;
            for (int k = 0; k < binCount; k++) {
                double f = k * binHz;
                if (f >= lo && f < hi) {
                    sum += mags[k];
                    count++;
                }
            }
            double mean;
            if (count > 0) {
                mean = sum / count;
            } else {
                // Fallback when FFT bin spacing is coarser than a low-frequency band
                double geoCenter = Math.sqrt(lo * hi);
                int nearest = (int) Math.round(geoCenter / binHz);
                if (nearest < 0) {
                    nearest = 0;
                } else if (nearest >= binCount) {
                    nearest = binCount - 1;
                }
                mean = mags[nearest];
            }

            double e = compress(mean);
            if (e >= peaks[b]) {
                peaks[b] = Math.max(MIN_PEAK, e);
                peakHoldMs[b] = 0.0;
            } else if (peakHoldMs[b] < PEAK_HOLD_MS) {
                peakHoldMs[b] += stepMs;
            } else {
                peaks[b] = Math.max(MIN_PEAK, peaks[b] * peakDecay);
            }

            if (frameSilent) {
                floors[b] += (0.0 - floors[b]) * floorFall;
            } else if (e < floors[b]) {
                floors[b] += (e - floors[b]) * floorFall;
            } else {
                floors[b] += (e - floors[b]) * floorRise;
            }
            double floorCap = peaks[b] > MIN_PEAK ? 0.80 * peaks[b] : 0.0;
            if (floors[b] > floorCap) {
                floors[b] = floorCap;
            } else if (floors[b] < 0.0) {
                floors[b] = 0.0;
            }

            double target;
            if (frameSilent) {
                target = 0.0;
            } else {
                double contrast = Renderer.clamp01(
                        (e - floors[b]) / Math.max(1e-6, peaks[b] - floors[b]));
                target = Renderer.clamp01(Math.pow(contrast, 1.3) * gain);
            }

            double coeff = target > levels[b] ? attack : release;
            levels[b] += (target - levels[b]) * coeff;
        }

        // Low-range spectral flux onset detection using compressed bin magnitudes
        if (prevCompressedMags == null || prevCompressedMags.length != binCount) {
            prevCompressedMags = new double[binCount];
        }

        double flux = 0.0;
        int lowCount = 0;
        double fallbackFlux = 0.0;
        for (int k = 0; k < binCount; k++) {
            double f = k * binHz;
            double comp = compress(mags[k]);
            double diff = comp - prevCompressedMags[k];
            if (f >= MIN_HZ && f <= ONSET_MAX_HZ) {
                if (diff > 0.0) {
                    flux += diff;
                }
                lowCount++;
            }
            if (k >= 1 && k <= 2 && diff > 0.0) {
                fallbackFlux += diff;
            }
            prevCompressedMags[k] = comp;
        }
        if (lowCount == 0) {
            // Coarse spectrum fallback: half-wave flux over bins 1..2
            flux = fallbackFlux;
        }

        int desiredHistCap = Math.max(8, (int) Math.ceil(1000.0 / Math.max(1.0, stepMs)));
        if (fluxHistory == null || fluxHistory.length != desiredHistCap) {
            fluxHistory = new double[desiredHistCap];
            fluxHistPos = 0;
            fluxHistCount = 0;
        }

        double threshold = computeFluxThreshold();
        boolean refractoryClear = lastBeatMs < 0.0 || (clockMs - lastBeatMs) >= REFRACTORY_MS;
        if (!frameSilent && flux > threshold && flux > MIN_FLUX && refractoryClear) {
            beatCount++;
            beatStrength = Renderer.clamp01((flux - threshold) / (threshold + 1e-9) * 0.5 + 0.5);
            if (lastBeatMs >= 0.0) {
                recordIoi(clockMs - lastBeatMs);
            }
            lastBeatMs = clockMs;
        }

        // Append current flux AFTER thresholding so an onset spike does not raise its own threshold
        fluxHistory[fluxHistPos] = flux;
        fluxHistPos = (fluxHistPos + 1) % fluxHistory.length;
        if (fluxHistCount < fluxHistory.length) {
            fluxHistCount++;
        }
    }

    private double computeFluxThreshold() {
        if (fluxHistCount == 0) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < fluxHistCount; i++) {
            sum += fluxHistory[i];
        }
        double mean = sum / fluxHistCount;
        double var = 0.0;
        for (int i = 0; i < fluxHistCount; i++) {
            double d = fluxHistory[i] - mean;
            var += d * d;
        }
        double stddev = Math.sqrt(var / fluxHistCount);
        return mean + 1.5 * stddev;
    }

    private void recordIoi(double ioiMs) {
        if (ioiMs < MIN_IOI_MS || ioiMs > MAX_IOI_MS) {
            return;
        }
        ioiRing[ioiPos] = ioiMs;
        ioiPos = (ioiPos + 1) % ioiRing.length;
        if (ioiCount < ioiRing.length) {
            ioiCount++;
        }
        if (ioiCount >= 3) {
            double[] sorted = new double[ioiCount];
            System.arraycopy(ioiRing, 0, sorted, 0, ioiCount);
            Arrays.sort(sorted);
            int mid = ioiCount / 2;
            double median = (ioiCount % 2 == 1)
                    ? sorted[mid]
                    : 0.5 * (sorted[mid - 1] + sorted[mid]);
            bpm = 60000.0 / median;
        }
    }

    /** Compresses a linear magnitude into roughly [0, 1+] on a perceptual log scale. */
    private static double compress(double mag) {
        return Math.log10(1.0 + 1000.0 * Math.max(0.0, mag)) / 3.0;
    }

    private static double clamp01Safe(double v) {
        if (Double.isNaN(v)) {
            return 0.0;
        }
        return Renderer.clamp01(v);
    }

    /** In-place iterative radix-2 Cooley-Tukey complex FFT (power-of-two length). */
    private static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double tr = re[i];
                re[i] = re[j];
                re[j] = tr;
                double ti = im[i];
                im[i] = im[j];
                im[j] = ti;
            }
        }

        for (int len = 2; len <= n; len <<= 1) {
            double angle = -2.0 * Math.PI / len;
            double wLenRe = Math.cos(angle);
            double wLenIm = Math.sin(angle);
            int half = len >> 1;
            for (int i = 0; i < n; i += len) {
                double wRe = 1.0;
                double wIm = 0.0;
                for (int k = 0; k < half; k++) {
                    int u = i + k;
                    int v = u + half;
                    double vRe = re[v] * wRe - im[v] * wIm;
                    double vIm = re[v] * wIm + im[v] * wRe;
                    re[v] = re[u] - vRe;
                    im[v] = im[u] - vIm;
                    re[u] += vRe;
                    im[u] += vIm;
                    double nextWRe = wRe * wLenRe - wIm * wLenIm;
                    wIm = wRe * wLenIm + wIm * wLenRe;
                    wRe = nextWRe;
                }
            }
        }
    }
}
