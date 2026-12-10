package com.hilight.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.Test;

public final class MusicShuffleTest {

    private static final List<String> ALL_FIVE = Arrays.asList(
            MusicStyles.SPECTRUM,
            MusicStyles.PULSE,
            MusicStyles.BURST,
            MusicStyles.CHASE,
            MusicStyles.RIPPLE
    );

    @Test
    public void noImmediateRepeatsAndCompleteCyclesOver500Switches() {
        int[] bagSizes = {2, 3, 5};
        for (int size : bagSizes) {
            List<String> bag = ALL_FIVE.subList(0, size);
            MusicShuffle shuffle = new MusicShuffle(new Random(42L + size));
            shuffle.configure(bag, 2000L);

            assertNull(shuffle.current());
            assertNull(shuffle.lastReason());
            assertEquals(0, shuffle.switches());

            MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();
            long t = 0L;
            int serial = 1;
            List<String> history = new ArrayList<>();

            String first = shuffle.update(t, silence, serial);
            assertTrue("initial style must be from bag", bag.contains(first));
            assertEquals("start", shuffle.lastReason());
            assertEquals(0, shuffle.switches());
            history.add(first);

            String prev = first;
            for (int k = 1; k <= 500; k++) {
                t += 2000L;
                serial++;
                String next = shuffle.update(t, silence, serial);
                assertNotEquals("immediate repeat on switch " + k + " (size " + size + ")", prev, next);
                assertEquals(k, shuffle.switches());
                assertEquals("track", shuffle.lastReason());
                history.add(next);
                prev = next;
            }

            // Every contiguous pile cycle of length `size` contains every bag style exactly once
            int fullCycles = history.size() / size;
            for (int c = 0; c < fullCycles; c++) {
                Set<String> seen = new HashSet<>();
                for (int j = 0; j < size; j++) {
                    String s = history.get(c * size + j);
                    assertTrue("duplicate style in cycle " + c + " for size " + size, seen.add(s));
                }
                assertEquals(new HashSet<>(bag), seen);
            }
        }
    }

    @Test
    public void minDwellHonouredAndPendingTrackChangeFiresAtExactDwellBoundary() {
        MusicShuffle shuffle = new MusicShuffle(new Random(7L));
        shuffle.configure(ALL_FIVE.subList(0, 3), 5000L);
        MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();

        String initial = shuffle.update(1000L, silence, 1);
        assertEquals("start", shuffle.lastReason());
        assertEquals(0, shuffle.switches());

        // Track changes inside dwell -> must stay on initial style
        assertEquals(initial, shuffle.update(2500L, silence, 2));
        assertEquals(0, shuffle.switches());
        assertEquals("start", shuffle.lastReason());

        // 1 ms before dwell expires -> still initial
        assertEquals(initial, shuffle.update(5999L, silence, 2));
        assertEquals(0, shuffle.switches());

        // Exact dwell boundary (1000 + 5000 = 6000) -> pending track switch fires immediately
        String after = shuffle.update(6000L, silence, 2);
        assertNotEquals(initial, after);
        assertEquals(1, shuffle.switches());
        assertEquals("track", shuffle.lastReason());

        // Pending event was cleared, so next frame does not switch again
        assertEquals(after, shuffle.update(12000L, silence, 2));
        assertEquals(1, shuffle.switches());
    }

    @Test
    public void sustainedSurgeFiresWhileBriefSpikeDoesNot() {
        MusicShuffle shuffle = new MusicShuffle(new Random(99L));
        shuffle.configure(ALL_FIVE, 2000L);

        MusicAnalyzer.Snapshot low = levelSnap(0.2);
        MusicAnalyzer.Snapshot high = levelSnap(0.9);

        long t = 0L;
        shuffle.update(t, low, 1);
        // 6000 ms warmup at low energy
        for (int i = 0; i < 120; i++) {
            t += 50L;
            shuffle.update(t, low, 1);
        }
        assertEquals(0, shuffle.switches());

        // Brief spike for 700 ms (well below 1500 ms sustain) then back to low
        for (int i = 0; i < 14; i++) {
            t += 50L;
            shuffle.update(t, high, 1);
        }
        for (int i = 0; i < 40; i++) {
            t += 50L;
            shuffle.update(t, low, 1);
        }
        assertEquals("brief spike must not trigger switch", 0, shuffle.switches());

        // Sustained surge: hold high energy for 3000 ms -> must fire with reason "surge"
        String before = shuffle.current();
        for (int i = 0; i < 60; i++) {
            t += 50L;
            shuffle.update(t, high, 1);
        }
        assertEquals(1, shuffle.switches());
        assertEquals("surge", shuffle.lastReason());
        assertNotEquals(before, shuffle.current());
    }

    @Test
    public void dropFiresAndRespectsRearmLockout() {
        MusicShuffle shuffle = new MusicShuffle(new Random(101L));
        shuffle.configure(ALL_FIVE, 2000L);

        MusicAnalyzer.Snapshot high = levelSnap(0.85);
        MusicAnalyzer.Snapshot low = levelSnap(0.05);

        long t = 0L;
        shuffle.update(t, high, 1);
        // 6000 ms warmup at high energy
        for (int i = 0; i < 120; i++) {
            t += 50L;
            shuffle.update(t, high, 1);
        }
        assertEquals(0, shuffle.switches());

        // Drop to low energy until drop fires
        long dropFireT = -1L;
        for (int i = 0; i < 100; i++) {
            t += 50L;
            shuffle.update(t, low, 1);
            if (shuffle.switches() == 1 && dropFireT < 0L) {
                dropFireT = t;
                break;
            }
        }
        assertTrue("drop should have fired", dropFireT > 0L);
        assertEquals("drop", shuffle.lastReason());

        // Immediately jump back to high energy during the 4000 ms lockout (even though dwell=2000 ms)
        while (t < dropFireT + 3950L) {
            t += 50L;
            shuffle.update(t, high, 1);
            assertEquals("no energy switch allowed during 4000 ms lockout", 1, shuffle.switches());
        }

        // After lockout passes, continuing high energy eventually fires a surge
        for (int i = 0; i < 80; i++) {
            t += 50L;
            shuffle.update(t, high, 1);
        }
        assertEquals(2, shuffle.switches());
        assertEquals("surge", shuffle.lastReason());
    }

    @Test
    public void silenceIsIgnoredAndLongSilentGapReinitializesTrackers() {
        MusicShuffle shuffle = new MusicShuffle(new Random(202L));
        shuffle.configure(ALL_FIVE, 2000L);

        MusicAnalyzer.Snapshot low = levelSnap(0.2);
        MusicAnalyzer.Snapshot high = levelSnap(0.95);
        MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();

        long t = 0L;
        shuffle.update(t, low, 1);
        // Warmup 6000 ms at low energy
        for (int i = 0; i < 120; i++) {
            t += 50L;
            shuffle.update(t, low, 1);
        }
        assertEquals(0, shuffle.switches());

        // 3200 ms of silence -> must not trigger a drop AND must re-initialize trackers
        for (int i = 0; i < 64; i++) {
            t += 50L;
            shuffle.update(t, silence, 1);
        }
        assertEquals("silence must not trigger switch", 0, shuffle.switches());

        // Returning directly at high energy should re-init both EMAs to high, so no surge fires
        for (int i = 0; i < 60; i++) {
            t += 50L;
            shuffle.update(t, high, 1);
        }
        assertEquals("re-initialized trackers after 3 s silence must not false-surge",
                0, shuffle.switches());
    }

    @Test
    public void emptyUnknownAndSingleStyleBags() {
        MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();

        // Empty / unknown-only bag -> always SPECTRUM, never switches
        MusicShuffle empty = new MusicShuffle(new Random(1L));
        empty.configure(Arrays.asList("bogus", null, "unknown"), 2000L);
        assertEquals(MusicStyles.SPECTRUM, empty.update(0L, silence, 1));
        assertEquals(MusicStyles.SPECTRUM, empty.update(5000L, silence, 2));
        assertEquals(0, empty.switches());

        // Single valid style (with duplicates & unknowns) -> always that style
        MusicShuffle single = new MusicShuffle(new Random(1L));
        single.configure(Arrays.asList("bad", MusicStyles.RIPPLE, MusicStyles.RIPPLE), 2000L);
        assertEquals(MusicStyles.RIPPLE, single.update(0L, silence, 1));
        assertEquals(MusicStyles.RIPPLE, single.update(5000L, silence, 2));
        assertEquals(MusicStyles.RIPPLE, single.update(10000L, silence, 3));
        assertEquals(0, single.switches());
    }

    @Test
    public void deterministicWithSameSeedAndReconfigureUnchangedPreservesState() {
        MusicShuffle a = new MusicShuffle(new Random(12345L));
        MusicShuffle b = new MusicShuffle(new Random(12345L));
        List<String> bag = Arrays.asList(
                MusicStyles.SPECTRUM, MusicStyles.PULSE, MusicStyles.BURST, MusicStyles.CHASE);
        a.configure(bag, 3000L);
        b.configure(bag, 3000L);

        MusicAnalyzer.Snapshot silence = MusicAnalyzer.Snapshot.silence();
        long t = 0L;
        for (int i = 0; i < 20; i++) {
            String sa = a.update(t, silence, i + 1);
            String sb = b.update(t, silence, i + 1);
            assertEquals("same seed must produce identical sequence at step " + i, sa, sb);
            // Reconfiguring `a` with an equivalent bag (including duplicate/unknown) & same dwell
            // must NOT reset or disturb its draw pile or dwell state
            if (i == 5) {
                a.configure(Arrays.asList(
                        MusicStyles.SPECTRUM, "unknown", MusicStyles.PULSE,
                        MusicStyles.BURST, MusicStyles.PULSE, MusicStyles.CHASE), 3000L);
            }
            t += 3000L;
        }
        assertEquals(a.switches(), b.switches());

        // reset() clears everything including current, switches, and lastReason
        a.reset();
        assertNull(a.current());
        assertNull(a.lastReason());
        assertEquals(0, a.switches());

        // Reconfigure with single style after empty
        a.configure(Collections.singletonList(MusicStyles.PULSE), 100L);
        assertEquals(MusicStyles.PULSE, a.update(0L, silence, 1));
    }

    private static MusicAnalyzer.Snapshot levelSnap(double level) {
        double[] levels = new double[MusicAnalyzer.BANDS];
        Arrays.fill(levels, level);
        return MusicAnalyzer.Snapshot.of(levels, 0L, 0.0, 120.0, false);
    }
}
