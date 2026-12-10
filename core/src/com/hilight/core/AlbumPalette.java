package com.hilight.core;

/**
 * Pure-Java palette extractor and circular gradient sampler for downscaled album artwork.
 *
 * <p>All returned colours are opaque ARGB ints with alpha {@code 0xFF}. Deterministic for any
 * given input array.
 */
public final class AlbumPalette {

    private static final int ALPHA_MASK = 0xFF000000;
    private static final int MIN_ALPHA = 128;
    private static final double MIN_SATURATION = 0.25;
    private static final double MIN_VALUE = 0.2;
    private static final double LED_MIN_SATURATION = 0.75;
    private static final int HUE_BINS = 12;
    private static final double BIN_WIDTH_DEG = 360.0 / HUE_BINS;
    private static final int MIN_BIN_SEPARATION = 2;
    private static final double MIN_WEIGHT_RATIO = 0.08;
    private static final int MIN_COLORS = 1;
    private static final int MAX_COLORS = 5;
    private static final int MIN_PALETTE_FOR_MOTION = 3;
    private static final double ANALOGOUS_DEG = 28.0;

    private AlbumPalette() {
    }

    /**
     * Extracts up to {@code maxColors} (clamped to 1..5) dominant, well-separated, LED-boosted
     * colours from downscaled ARGB artwork pixels.
     *
     * @param argbPixels downscaled artwork pixels in ARGB format
     * @param maxColors  maximum number of palette colours to return (clamped to {@code [1, 5]})
     * @return extracted opaque ARGB colours in descending weight order, or {@code null} if
     *         {@code argbPixels} is {@code null}/empty or contains no usable coloured pixels
     */
    public static int[] extract(int[] argbPixels, int maxColors) {
        if (argbPixels == null || argbPixels.length == 0) {
            return null;
        }
        int limit = Math.max(MIN_COLORS, Math.min(MAX_COLORS, maxColors));

        double[] binWeight = new double[HUE_BINS];
        double[] binCos = new double[HUE_BINS];
        double[] binSin = new double[HUE_BINS];
        double[] binSat = new double[HUE_BINS];

        for (int argb : argbPixels) {
            int alpha = (argb >>> 24) & 0xFF;
            if (alpha < MIN_ALPHA) {
                continue;
            }
            double r = ((argb >> 16) & 0xFF) / 255.0;
            double g = ((argb >> 8) & 0xFF) / 255.0;
            double b = (argb & 0xFF) / 255.0;

            double max = Math.max(r, Math.max(g, b));
            if (max < MIN_VALUE) {
                continue;
            }
            double min = Math.min(r, Math.min(g, b));
            double delta = max - min;
            double sat = delta / max;
            if (sat < MIN_SATURATION) {
                continue;
            }

            double hueDeg;
            if (max == r) {
                hueDeg = 60.0 * ((g - b) / delta);
            } else if (max == g) {
                hueDeg = 60.0 * ((b - r) / delta + 2.0);
            } else {
                hueDeg = 60.0 * ((r - g) / delta + 4.0);
            }
            hueDeg = normalizeHue(hueDeg);

            // Centre the 12 bins on 0, 30, 60, ..., 330 deg so primary red at 0/360 stays in bin 0
            int bin = ((int) Math.floor((hueDeg + BIN_WIDTH_DEG * 0.5) / BIN_WIDTH_DEG)) % HUE_BINS;
            if (bin < 0) {
                bin += HUE_BINS;
            }

            double weight = sat * max;
            double rad = Math.toRadians(hueDeg);
            binWeight[bin] += weight;
            binCos[bin] += weight * Math.cos(rad);
            binSin[bin] += weight * Math.sin(rad);
            binSat[bin] += weight * sat;
        }

        // Order bins by descending weight (lower bin index breaks ties deterministically)
        int[] order = new int[HUE_BINS];
        for (int i = 0; i < HUE_BINS; i++) {
            order[i] = i;
        }
        for (int i = 1; i < HUE_BINS; i++) {
            int key = order[i];
            double keyWeight = binWeight[key];
            int j = i - 1;
            while (j >= 0 && binWeight[order[j]] < keyWeight) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        double topWeight = binWeight[order[0]];
        if (topWeight <= 0.0) {
            return null;
        }
        double minWeight = topWeight * MIN_WEIGHT_RATIO;

        int[] pickedBins = new int[limit];
        int pickedCount = 0;

        for (int i = 0; i < HUE_BINS && pickedCount < limit; i++) {
            int candidate = order[i];
            if (binWeight[candidate] <= 0.0 || binWeight[candidate] < minWeight) {
                break;
            }
            boolean farEnough = true;
            for (int p = 0; p < pickedCount; p++) {
                int diff = Math.abs(candidate - pickedBins[p]);
                int circDist = Math.min(diff, HUE_BINS - diff);
                if (circDist < MIN_BIN_SEPARATION) {
                    farEnough = false;
                    break;
                }
            }
            if (farEnough) {
                pickedBins[pickedCount++] = candidate;
            }
        }

        int[] result = new int[pickedCount];
        for (int i = 0; i < pickedCount; i++) {
            int bin = pickedBins[i];
            double meanHue = normalizeHue(Math.toDegrees(Math.atan2(binSin[bin], binCos[bin])));
            double meanSat = binSat[bin] / binWeight[bin];
            float ledSat = (float) Math.min(1.0, Math.max(meanSat, LED_MIN_SATURATION));
            result[i] = Renderer.hsv(meanHue, ledSat, 1.0f);
        }
        if (limit >= MIN_PALETTE_FOR_MOTION && pickedCount > 0 && pickedCount < MIN_PALETTE_FOR_MOTION) {
            result = padAnalogous(result, binHues(pickedBins, pickedCount, binSin, binCos));
        }
        return result;
    }

    private static double[] binHues(int[] bins, int count, double[] sin, double[] cos) {
        double[] hues = new double[count];
        for (int i = 0; i < count; i++) {
            hues[i] = normalizeHue(Math.toDegrees(Math.atan2(sin[bins[i]], cos[bins[i]])));
        }
        return hues;
    }

    /**
     * Covers dominated by one or two hues would barely move around the ring, so top the palette up
     * to three colours with analogous neighbours (+/- 28 deg) of the strongest hue, picking the
     * side that is further from any hue already present.
     */
    private static int[] padAnalogous(int[] colors, double[] hues) {
        int[] out = java.util.Arrays.copyOf(colors, MIN_PALETTE_FOR_MOTION);
        double[] outHues = java.util.Arrays.copyOf(hues, MIN_PALETTE_FOR_MOTION);
        int n = colors.length;
        while (n < MIN_PALETTE_FOR_MOTION) {
            double up = normalizeHue(hues[0] + ANALOGOUS_DEG);
            double down = normalizeHue(hues[0] - ANALOGOUS_DEG);
            double upGap = Double.MAX_VALUE;
            double downGap = Double.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                upGap = Math.min(upGap, hueGap(up, outHues[i]));
                downGap = Math.min(downGap, hueGap(down, outHues[i]));
            }
            double h = upGap >= downGap ? up : down;
            outHues[n] = h;
            out[n] = Renderer.hsv(h, 1.0f, 1.0f);
            n++;
        }
        return out;
    }

    private static double hueGap(double a, double b) {
        double d = Math.abs(a - b) % 360.0;
        return Math.min(d, 360.0 - d);
    }

    /**
     * Samples a circular gradient built from {@code palette} at cycle position {@code pos}.
     *
     * <p>When {@code palette} is {@code null} or empty, falls back to a full-saturation rainbow.
     *
     * @param palette palette colours in cycle order (may be {@code null} or empty)
     * @param pos     position in cycles (any finite real, including negative values)
     * @return opaque ARGB colour with alpha {@code 0xFF}
     */
    public static int sample(int[] palette, double pos) {
        double frac = wrapUnit(pos);
        if (palette == null || palette.length == 0) {
            return Renderer.hsv(frac * 360.0, 1.0f, 1.0f);
        }
        if (palette.length == 1) {
            return palette[0] | ALPHA_MASK;
        }
        int len = palette.length;
        double scaled = frac * len;
        int idx0 = (int) Math.floor(scaled);
        if (idx0 >= len) {
            idx0 = len - 1;
        }
        int idx1 = (idx0 + 1) % len;
        double localT = scaled - idx0;
        return blend(palette[idx0], palette[idx1], localT);
    }

    /**
     * Linearly interpolates RGB channels between {@code a} and {@code b}.
     *
     * @param a start ARGB colour
     * @param b end ARGB colour
     * @param t blend factor clamped to {@code [0, 1]} ({@code NaN} treated as {@code 0})
     * @return opaque ARGB colour with alpha {@code 0xFF}
     */
    public static int blend(int a, int b, double t) {
        double k = Double.isNaN(t) ? 0.0 : Renderer.clamp01(t);
        int ar = (a >> 16) & 0xFF;
        int ag = (a >> 8) & 0xFF;
        int ab = a & 0xFF;
        int br = (b >> 16) & 0xFF;
        int bg = (b >> 8) & 0xFF;
        int bb = b & 0xFF;

        int r = clampByte(Math.round(ar + (br - ar) * k));
        int g = clampByte(Math.round(ag + (bg - ag) * k));
        int bl = clampByte(Math.round(ab + (bb - ab) * k));
        return ALPHA_MASK | (r << 16) | (g << 8) | bl;
    }

    private static double normalizeHue(double hueDeg) {
        if (!Double.isFinite(hueDeg)) {
            return 0.0;
        }
        double h = hueDeg % 360.0;
        if (h < 0.0) {
            h += 360.0;
        }
        if (h >= 360.0) {
            h = 0.0;
        }
        return h;
    }

    private static double wrapUnit(double pos) {
        if (!Double.isFinite(pos)) {
            return 0.0;
        }
        double frac = pos - Math.floor(pos);
        if (frac < 0.0 || frac >= 1.0) {
            return 0.0;
        }
        return frac;
    }

    private static int clampByte(long v) {
        if (v <= 0L) {
            return 0;
        }
        if (v >= 255L) {
            return 255;
        }
        return (int) v;
    }
}
