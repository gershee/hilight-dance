package com.hilight.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

public final class AlbumPaletteTest {

    @Test
    public void solidColorArtIsPaddedToThreeAnalogousColors() {
        int[] pixels = new int[48 * 48];
        // Muted green at 120 deg (S=0.5, V=0.6) -> should be boosted to S>=0.75, V=1.0
        int mutedGreen = Renderer.hsv(120.0, 0.5f, 0.6f);
        Arrays.fill(pixels, mutedGreen);

        int[] palette = AlbumPalette.extract(pixels, 4);
        assertNotNull(palette);
        assertEquals(3, palette.length);
        for (int c : palette) {
            assertOpaque(c);
        }

        double[] hsv = rgbToHsv(palette[0]);
        assertTrue("hue should be near 120 deg, got " + hsv[0], hueDiff(hsv[0], 120.0) < 3.0);
        assertTrue("saturation should be boosted >= 0.75, got " + hsv[1], hsv[1] >= 0.74);
        assertTrue("value should be 1.0, got " + hsv[2], hsv[2] >= 0.99);
        // The padding colours sit either side of the dominant hue, so they differ from it.
        assertTrue(hueDiff(rgbToHsv(palette[1])[0], 120.0) > 20.0);
        assertTrue(hueDiff(rgbToHsv(palette[1])[0], 120.0) < 40.0);
        assertTrue(hueDiff(rgbToHsv(palette[2])[0], 120.0) > 20.0);
        assertTrue(hueDiff(rgbToHsv(palette[1])[0], rgbToHsv(palette[2])[0]) > 40.0);

        // Asking for fewer than three colours is respected: no padding.
        assertEquals(1, AlbumPalette.extract(pixels, 1).length);
        assertEquals(1, AlbumPalette.extract(pixels, 2).length);
    }

    @Test
    public void twoColorArtKeepsBothColorsOrderedByWeightAndAddsOneNeighbour() {
        int total = 48 * 48;
        int[] pixels = new int[total];
        int blue = Renderer.hsv(240.0, 0.9f, 0.9f);
        int yellow = Renderer.hsv(60.0, 0.9f, 0.9f);
        // 75% blue, 25% yellow -> blue must come first
        int split = (total * 3) / 4;
        Arrays.fill(pixels, 0, split, blue);
        Arrays.fill(pixels, split, total, yellow);

        int[] palette = AlbumPalette.extract(pixels, 5);
        assertNotNull(palette);
        assertEquals(3, palette.length);
        assertOpaque(palette[0]);
        assertOpaque(palette[1]);
        assertOpaque(palette[2]);

        assertTrue("first colour should be near blue (240), got " + rgbToHsv(palette[0])[0],
                hueDiff(rgbToHsv(palette[0])[0], 240.0) < 3.0);
        assertTrue("second colour should be near yellow (60), got " + rgbToHsv(palette[1])[0],
                hueDiff(rgbToHsv(palette[1])[0], 60.0) < 3.0);
        assertTrue("third colour is a neighbour of blue, got " + rgbToHsv(palette[2])[0],
                hueDiff(rgbToHsv(palette[2])[0], 240.0) > 20.0
                        && hueDiff(rgbToHsv(palette[2])[0], 240.0) < 40.0);
    }

    @Test
    public void unusableArtworkReturnsNull() {
        assertNull(AlbumPalette.extract(null, 3));
        assertNull(AlbumPalette.extract(new int[0], 3));

        int[] gray = new int[100];
        Arrays.fill(gray, 0xFF808080);
        assertNull("grayscale should return null", AlbumPalette.extract(gray, 3));

        int[] white = new int[100];
        Arrays.fill(white, 0xFFFFFFFF);
        assertNull("white should return null", AlbumPalette.extract(white, 3));

        int[] nearBlack = new int[100];
        Arrays.fill(nearBlack, Renderer.hsv(200.0, 1.0f, 0.15f));
        assertNull("near-black should return null", AlbumPalette.extract(nearBlack, 3));

        int[] transparent = new int[100];
        Arrays.fill(transparent, 0x7FFF0000); // alpha = 127 < 128
        assertNull("transparent pixels should return null", AlbumPalette.extract(transparent, 3));
    }

    @Test
    public void maxColorsRespectedAndClamped() {
        // 6 well-separated hues (0, 60, 120, 180, 240, 300) with descending pixel counts
        int[] hues = {0, 60, 120, 180, 240, 300};
        int[] counts = {100, 90, 80, 70, 60, 50};
        int sum = 0;
        for (int c : counts) {
            sum += c;
        }
        int[] pixels = new int[sum];
        int idx = 0;
        for (int i = 0; i < hues.length; i++) {
            int col = Renderer.hsv(hues[i], 1.0f, 1.0f);
            for (int k = 0; k < counts[i]; k++) {
                pixels[idx++] = col;
            }
        }

        assertEquals(1, AlbumPalette.extract(pixels, 0).length);  // clamped to 1
        assertEquals(1, AlbumPalette.extract(pixels, 1).length);
        assertEquals(3, AlbumPalette.extract(pixels, 3).length);
        assertEquals(5, AlbumPalette.extract(pixels, 5).length);
        assertEquals(5, AlbumPalette.extract(pixels, 10).length); // clamped to 5

        // Determinism check
        assertArrayEquals(AlbumPalette.extract(pixels, 4), AlbumPalette.extract(pixels, 4));
    }

    @Test
    public void hueWrapNearRedAveragesCircularlyAtZeroDegrees() {
        int[] pixels = new int[200];
        int redMinus = Renderer.hsv(355.0, 1.0f, 1.0f);
        int redPlus = Renderer.hsv(5.0, 1.0f, 1.0f);
        Arrays.fill(pixels, 0, 100, redMinus);
        Arrays.fill(pixels, 100, 200, redPlus);

        int[] palette = AlbumPalette.extract(pixels, 3);
        assertNotNull(palette);
        assertEquals(3, palette.length);
        assertOpaque(palette[0]);

        double meanHue = rgbToHsv(palette[0])[0];
        assertTrue("circular mean of 355 and 5 deg must be near 0 deg, got " + meanHue,
                hueDiff(meanHue, 0.0) < 3.0);
    }

    @Test
    public void sampleWrapsCircularlyAndHandlesFallbacks() {
        // Null/empty falls back to rainbow
        assertEquals(Renderer.hsv(0.0, 1.0f, 1.0f), AlbumPalette.sample(null, 0.0));
        assertEquals(Renderer.hsv(180.0, 1.0f, 1.0f), AlbumPalette.sample(new int[0], 0.5));
        assertEquals(Renderer.hsv(270.0, 1.0f, 1.0f), AlbumPalette.sample(null, -0.25));

        // Length 1 always returns that colour with alpha 0xFF
        int[] single = {0x00123456};
        assertEquals(0xFF123456, AlbumPalette.sample(single, 0.0));
        assertEquals(0xFF123456, AlbumPalette.sample(single, 0.73));
        assertEquals(0xFF123456, AlbumPalette.sample(single, -3.4));

        // Multi-colour circular gradient endpoints & wrap
        int red = 0xFFFF0000;
        int green = 0xFF00FF00;
        int blue = 0xFF0000FF;
        int[] pal = {red, green, blue};

        assertEquals(red, AlbumPalette.sample(pal, 0.0));
        assertEquals(red, AlbumPalette.sample(pal, 1.0));
        assertEquals(red, AlbumPalette.sample(pal, -2.0));
        assertEquals(green, AlbumPalette.sample(pal, 1.0 / 3.0));
        assertEquals(blue, AlbumPalette.sample(pal, 2.0 / 3.0));

        // Halfway between last (blue) and first (red) at pos = 5/6 and -1/6
        int expectedWrapMid = AlbumPalette.blend(blue, red, 0.5);
        assertEquals(expectedWrapMid, AlbumPalette.sample(pal, 5.0 / 6.0));
        assertEquals(expectedWrapMid, AlbumPalette.sample(pal, -1.0 / 6.0));
    }

    @Test
    public void blendInterpolatesAndClampsRgbChannels() {
        int a = 0x00102030;
        int b = 0x00B0C0D0;

        assertEquals(0xFF102030, AlbumPalette.blend(a, b, 0.0));
        assertEquals(0xFF102030, AlbumPalette.blend(a, b, -0.5));
        assertEquals(0xFFB0C0D0, AlbumPalette.blend(a, b, 1.0));
        assertEquals(0xFFB0C0D0, AlbumPalette.blend(a, b, 2.5));
        assertEquals(0xFF607080, AlbumPalette.blend(a, b, 0.5));
    }

    private static void assertOpaque(int argb) {
        assertEquals(0xFF, (argb >>> 24) & 0xFF);
    }

    private static double[] rgbToHsv(int argb) {
        double r = ((argb >> 16) & 0xFF) / 255.0;
        double g = ((argb >> 8) & 0xFF) / 255.0;
        double b = (argb & 0xFF) / 255.0;
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        double delta = max - min;
        double h = 0.0;
        if (delta > 0.0) {
            if (max == r) {
                h = 60.0 * ((g - b) / delta);
            } else if (max == g) {
                h = 60.0 * ((b - r) / delta + 2.0);
            } else {
                h = 60.0 * ((r - g) / delta + 4.0);
            }
            if (h < 0.0) {
                h += 360.0;
            }
        }
        double s = max == 0.0 ? 0.0 : delta / max;
        return new double[]{h, s, max};
    }

    private static double hueDiff(double a, double b) {
        double d = Math.abs(a - b) % 360.0;
        return Math.min(d, 360.0 - d);
    }
}
