package com.hilight.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONObject;
import org.junit.Test;

/** Music Mode on the renderer side: streamed frames, staleness, session window and safety. */
public final class EngineMusicTest {

    private static final int[] LEDS = {1, 2, 3, 4, 5, 6, 7, 8};
    private static final int RED = 0xFFFF0000;

    private static String musicState(boolean arm, boolean longSession, long timeoutMs, double cap) {
        return musicState(arm, longSession, false, timeoutMs, cap);
    }

    private static String musicState(
            boolean arm, boolean longSession, boolean alwaysOn, long timeoutMs, double cap) {
        return "{\"enabled\":true,\"arm\":" + arm + ",\"ambientTimeoutMs\":" + timeoutMs
                + ",\"selfPackage\":\"com.hilight.studio\""
                + ",\"ambient\":{\"mode\":\"music\",\"brightness\":" + cap
                + ",\"longSession\":" + longSession
                + ",\"alwaysOn\":" + alwaysOn + "}}";
    }

    private static int[] fill(int color) {
        int[] f = new int[8];
        java.util.Arrays.fill(f, color);
        return f;
    }

    @Test
    public void freshMusicFramesAreShownThroughTheBrightnessCap() throws Exception {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 300_000, 0.5));
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);

        assertTrue(rig.lights.isSessionOpen());
        assertEquals(Renderer.scale(RED, 0.5), rig.io.lastColor());
        JSONObject status = new JSONObject(engine.status());
        assertEquals(1, status.getLong("musicFramesReceived"));
    }

    @Test
    public void brightnessCapCannotBeRaisedAboveFullOrBelowTheFloor() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 300_000, 0.0));
        engine.pushMusicFrame(fill(0xFFFFFFFF));
        rig.tick(engine, 1_010);
        assertEquals(Renderer.scale(0xFFFFFFFF, Engine.MUSIC_MIN_BRIGHTNESS), rig.io.lastColor());
    }

    @Test
    public void noFrameMeansNothingIsLit() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 300_000, 1.0));
        rig.tick(engine, 1_010);
        assertFalse(rig.lights.isSessionOpen());
        assertTrue(rig.io.firstColors.isEmpty() || rig.io.lastColor() == 0xFF000000
                || (rig.io.lastColor() & 0x00FFFFFF) == 0);
    }

    @Test
    public void aStalledStreamGoesDarkAndReleasesTheArray() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 300_000, 1.0));
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);
        assertTrue(rig.lights.isSessionOpen());
        assertEquals(RED, rig.io.lastColor());

        // The app died: no frame for longer than the stale limit.
        long t = 1_010 + Engine.MUSIC_STALE_MS + 50;
        rig.driveToTerminal(engine, t);
        assertFalse(rig.lights.isSessionOpen());
        assertTrue(rig.lights.isBlackClearTerminal());
        assertEquals(0, rig.io.lastColor() & 0x00FFFFFF);
    }

    @Test
    public void aDarkTroughInsideALiveStreamIsOnlyATransientRelease() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 300_000, 1.0));
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);
        int closesBefore = rig.io.closes;

        rig.at(1_040);
        engine.pushMusicFrame(fill(0xFF000000));
        rig.tick(engine, 1_043);
        assertFalse(rig.lights.isSessionOpen());
        assertTrue(rig.io.closes > closesBefore);

        // The next beat takes the array straight back.
        rig.at(1_070);
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_076);
        assertTrue(rig.lights.isSessionOpen());
        assertEquals(RED, rig.io.lastColor());
    }

    @Test
    public void stoppingMusicClosesItsWindowSoTheOrdinaryLookDoesNotInheritIt() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 300_000, 1.0));
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);
        assertTrue(rig.lights.isSessionOpen());

        // Music stops; master switch stays on with a solid green look and no new arm.
        rig.at(2_000);
        engine.setState("{\"enabled\":true,\"arm\":false,\"ambientTimeoutMs\":300000,"
                + "\"ambient\":{\"mode\":\"solid\",\"color\":4278255360}}");
        rig.driveToTerminal(engine, 2_010);
        assertFalse(rig.lights.isSessionOpen());
        assertTrue(rig.io.firstColors.stream().noneMatch(c -> c == 0xFF00FF00));
    }

    @Test
    public void musicFramesAreIgnoredOutsideMusicMode() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState("{\"enabled\":true,\"arm\":true,\"ambient\":{\"mode\":\"solid\","
                + "\"color\":4278190335}}");
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);
        assertEquals(0xFF0000FF, rig.io.lastColor());
    }

    @Test
    public void onlyAnOptedInMusicSessionMayExceedTheAmbientCeiling() throws Exception {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        long thirtyMin = 30 * 60_000L;

        engine.setState(musicState(false, true, thirtyMin, 1.0));
        assertEquals(thirtyMin, new JSONObject(engine.status()).getLong("timeoutMs"));
        assertTrue(new JSONObject(engine.status()).getBoolean("musicLongSession"));

        engine.setState(musicState(false, true, Long.MAX_VALUE, 1.0));
        assertEquals(Engine.MAX_MUSIC_SESSION_MS,
                new JSONObject(engine.status()).getLong("timeoutMs"));

        engine.setState(musicState(false, false, thirtyMin, 1.0));
        assertEquals(Engine.MAX_AMBIENT_TIMEOUT_MS,
                new JSONObject(engine.status()).getLong("timeoutMs"));

        // A raw document cannot smuggle longSession or alwaysOn onto a non-music look.
        engine.setState("{\"enabled\":false,\"ambientTimeoutMs\":" + thirtyMin
                + ",\"ambient\":{\"mode\":\"solid\",\"longSession\":true,\"alwaysOn\":true}}");
        assertEquals(Engine.MAX_AMBIENT_TIMEOUT_MS,
                new JSONObject(engine.status()).getLong("timeoutMs"));
        assertFalse(new JSONObject(engine.status()).getBoolean("musicAlwaysOn"));
    }

    @Test
    public void alwaysOnMusicAllowsUnlimitedWindowAndCapsBrightness() throws Exception {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, true, true, Engine.MAX_MUSIC_SESSION_MS, 1.0));
        assertTrue(new JSONObject(engine.status()).getBoolean("musicAlwaysOn"));

        // Even asking for 1.0 brightness is capped at 0.4 in always-on mode.
        engine.pushMusicFrame(fill(0xFFFFFFFF));
        rig.tick(engine, 1_010);
        assertTrue(rig.lights.isSessionOpen());
        assertEquals(
                Renderer.scale(0xFFFFFFFF, Engine.MUSIC_ALWAYS_ON_MAX_BRIGHTNESS),
                rig.io.lastColor());

        // Transient dark trough before a long pause so SafetyGuard does not count a 5-hour stall.
        rig.at(1_040);
        engine.pushMusicFrame(fill(0xFF000000));
        rig.tick(engine, 1_043);
        assertFalse(rig.lights.isSessionOpen());

        // Still running 5 hours later as long as fresh frames arrive (well past MAX_MUSIC_SESSION_MS).
        long fiveHoursLater = 5 * 60 * 60_000L;
        rig.at(fiveHoursLater);
        engine.pushMusicFrame(fill(0xFFFFFFFF));
        rig.tick(engine, fiveHoursLater + 10);
        assertTrue(rig.lights.isSessionOpen());

        // Thermal-dimmed brightness (50% of 0.4 = 0.2) is respected below the 0.4 cap.
        engine.setState(musicState(false, true, true, Engine.MAX_MUSIC_SESSION_MS, 0.2));
        rig.at(fiveHoursLater + 40);
        engine.pushMusicFrame(fill(0xFFFFFFFF));
        rig.tick(engine, fiveHoursLater + 45);
        assertEquals(Renderer.scale(0xFFFFFFFF, 0.2), rig.io.lastColor());

        // Stale-frame cleanup still releases the LEDs cleanly in always-on mode.
        rig.driveToTerminal(engine, fiveHoursLater + 45 + Engine.MUSIC_STALE_MS + 50);
        assertFalse(rig.lights.isSessionOpen());
        assertTrue(rig.lights.isBlackClearTerminal());
    }

    @Test
    public void leavingAlwaysOnMusicClosesItsUnlimitedWindow() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, true, true, Engine.MAX_MUSIC_SESSION_MS, 0.4));
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);
        assertTrue(rig.lights.isSessionOpen());

        rig.at(2_000);
        engine.setState("{\"enabled\":true,\"arm\":false,\"ambientTimeoutMs\":300000,"
                + "\"ambient\":{\"mode\":\"solid\",\"color\":4278255360}}");
        rig.driveToTerminal(engine, 2_010);
        assertFalse(rig.lights.isSessionOpen());
        assertTrue(rig.io.firstColors.stream().noneMatch(c -> c == 0xFF00FF00));
    }

    @Test
    public void theMusicWindowStillExpires() {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        rig.at(1_000);
        engine.setState(musicState(true, false, 5_000, 1.0));
        engine.pushMusicFrame(fill(RED));
        rig.tick(engine, 1_010);
        assertTrue(rig.lights.isSessionOpen());

        // Frames keep arriving, but the window armed at start is over.
        rig.at(6_100);
        engine.pushMusicFrame(fill(RED));
        rig.driveToTerminal(engine, 6_110);
        assertFalse(rig.lights.isSessionOpen());
    }

    @Test
    public void oversizedOrEmptyFramesAreDropped() throws Exception {
        Rig rig = new Rig();
        Engine engine = rig.newEngine();
        engine.pushMusicFrame(new int[Engine.MAX_MUSIC_LEDS + 1]);
        engine.pushMusicFrame(new int[0]);
        engine.pushMusicFrame(null);
        assertEquals(0, new JSONObject(engine.status()).getLong("musicFramesReceived"));
    }

    @Test
    public void ourOwnMicrophoneUseIsInvisibleToPrivacyRules() {
        Set<PrivacyScheduler.Use> uses = new HashSet<>();
        uses.add(new PrivacyScheduler.Use(
                PrivacyScheduler.Activity.MICROPHONE, 10_100, "com.hilight.studio"));
        uses.add(new PrivacyScheduler.Use(
                PrivacyScheduler.Activity.MICROPHONE, 10_200, "com.example.recorder"));

        Set<PrivacyScheduler.Use> filtered = Engine.withoutPackage(uses, "com.hilight.studio");
        assertEquals(1, filtered.size());
        assertEquals("com.example.recorder", filtered.iterator().next().packageName);
        // No package configured: nothing is hidden.
        assertEquals(2, Engine.withoutPackage(uses, "").size());
    }

    // ------------------------------------------------------------------ fakes

    private static final class Rig {
        final FakeIo io = new FakeIo();
        final FakeClock clock = new FakeClock();
        final FakeElapsed elapsed = new FakeElapsed();
        final LightsBackend lights = new LightsBackend(io, LEDS, 33, clock, millis -> { });

        Rig() {
            for (int i = 0; i < LightsBackend.MAX_CLEANUP_BORROWS; i++) {
                if (i > 0) clock.now += LightsBackend.CLEANUP_RETRY_MS;
                lights.forceBlack();
            }
            assertTrue(lights.isBlackClearTerminal());
            io.firstColors.clear();
            io.closes = 0;
        }

        Engine newEngine() {
            return new Engine(lights, elapsed);
        }

        void at(long elapsedMs) {
            elapsed.now = elapsedMs;
        }

        void tick(Engine engine, long elapsedMs) {
            elapsed.now = elapsedMs;
            engine.tickForTest(elapsedMs, elapsedMs);
        }

        void driveToTerminal(Engine engine, long start) {
            for (int i = 0; i < LightsBackend.MAX_CLEANUP_BORROWS + 3; i++) {
                tick(engine, start + i * 33L);
                if (lights.isBlackClearTerminal() && !lights.isSessionOpen()) return;
                clock.now += LightsBackend.CLEANUP_RETRY_MS;
            }
            throw new AssertionError("cleanup did not reach a closed terminal state");
        }
    }

    private static final class FakeElapsed implements Engine.ElapsedRealtimeClock {
        long now;

        @Override
        public long nowMs() {
            return now;
        }
    }

    private static final class FakeClock implements LightsBackend.Clock {
        long now;

        @Override
        public long nowMs() {
            return now;
        }
    }

    private static final class FakeIo implements LightsBackend.SessionIo {
        int closes;
        final List<Integer> firstColors = new ArrayList<>();

        @Override
        public boolean open(int priority) {
            return true;
        }

        @Override
        public boolean close() {
            closes++;
            return true;
        }

        @Override
        public boolean set(int[] ids, int[] colors) {
            firstColors.add(colors[0]);
            return true;
        }

        int lastColor() {
            if (firstColors.isEmpty()) throw new AssertionError("no LED frame was written");
            return firstColors.get(firstColors.size() - 1);
        }
    }
}
