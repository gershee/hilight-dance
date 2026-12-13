package com.hilight.studio

import com.hilight.core.MusicAnalyzer
import com.hilight.core.MusicStyles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicRecoveryTest {

    @Test
    fun outputRouteChangeDebouncesBurstAndTriggersRebuildAfterOneSecond() {
        val recovery = MusicInputRecovery()
        recovery.onOutputRouteChanged(1_000L)
        // A second event 400 ms later restarts the 1 s debounce window.
        assertNull(
            recovery.pollRebuild(
                nowMs = 1_400L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        recovery.onOutputRouteChanged(1_400L)
        assertNull(
            recovery.pollRebuild(
                nowMs = 2_399L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertEquals(
            InputRebuildReason.ROUTE_CHANGE,
            recovery.pollRebuild(
                nowMs = 2_400L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        // Consumed once triggered.
        assertNull(
            recovery.pollRebuild(
                nowMs = 2_500L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
    }

    @Test
    fun watchdogRebuildsSilentInputWhileMusicActiveWithoutProjectionAndRespectsTenSecondBackoff() {
        val recovery = MusicInputRecovery()
        // Before 4 s threshold (ref = max(lastSignalMs=1000, startedMs=500) = 1000 -> triggers at > 5000).
        assertNull(
            recovery.pollRebuild(
                nowMs = 5_000L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertEquals(
            InputRebuildReason.SILENT_WATCHDOG,
            recovery.pollRebuild(
                nowMs = 5_001L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        // Inside 10 s backoff -> suppressed even if still silent.
        assertNull(
            recovery.pollRebuild(
                nowMs = 15_000L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 5_100L,
                hasCurrentInput = true,
            ),
        )
        // Once 10 s backoff elapses and input has still been silent > 4 s -> fires again.
        assertEquals(
            InputRebuildReason.SILENT_WATCHDOG,
            recovery.pollRebuild(
                nowMs = 15_001L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 5_100L,
                hasCurrentInput = true,
            ),
        )
    }

    @Test
    fun watchdogDoesNotFireWhenMediaIsInactive() {
        val recovery = MusicInputRecovery()
        assertNull(
            recovery.pollRebuild(
                nowMs = 100_000L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
    }

    @Test
    fun deadPcmCaptureTriggersImmediateRebuildThenRespectsBackoff() {
        val recovery = MusicInputRecovery()
        assertEquals(
            InputRebuildReason.DEAD_INPUT,
            recovery.pollRebuild(
                nowMs = 2_000L,
                isMusicActive = false,
                anyInputDead = true,
                currentLastSignalMs = 1_900L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertNull(
            recovery.pollRebuild(
                nowMs = 11_999L,
                isMusicActive = false,
                anyInputDead = true,
                currentLastSignalMs = 1_900L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertEquals(
            InputRebuildReason.DEAD_INPUT,
            recovery.pollRebuild(
                nowMs = 12_000L,
                isMusicActive = false,
                anyInputDead = true,
                currentLastSignalMs = 1_900L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
    }

    @Test
    fun routeChangeOverridesWatchdogWaitAndClearsPendingState() {
        val recovery = MusicInputRecovery()
        // Trigger watchdog at t=5001 -> starts 10 s watchdog backoff until 15001.
        assertEquals(
            InputRebuildReason.SILENT_WATCHDOG,
            recovery.pollRebuild(
                nowMs = 5_001L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        // Route change arrives during backoff -> fires immediately once debounced (1 s).
        recovery.onOutputRouteChanged(6_000L)
        assertNull(
            recovery.pollRebuild(
                nowMs = 6_999L,
                isMusicActive = true,
                anyInputDead = true,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertEquals(
            InputRebuildReason.ROUTE_CHANGE,
            recovery.pollRebuild(
                nowMs = 7_000L,
                isMusicActive = true,
                anyInputDead = true,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        // Watchdog backoff now measured from 7000 -> suppressed at 16999.
        assertNull(
            recovery.pollRebuild(
                nowMs = 16_999L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 1_000L,
                currentStartedMs = 7_100L,
                hasCurrentInput = true,
            ),
        )
    }

    @Test
    fun dataStaleTriggersAfter1500MsOrWhenDead() {
        val recovery = MusicInputRecovery()
        assertFalse(recovery.isDataStale(nowMs = 2_500L, alive = true, lastDataMs = 1_000L, startedMs = 500L))
        assertTrue(recovery.isDataStale(nowMs = 2_501L, alive = true, lastDataMs = 1_000L, startedMs = 500L))
        // Before any callback arrives, staleness is measured against startedMs.
        assertFalse(recovery.isDataStale(nowMs = 2_000L, alive = true, lastDataMs = 0L, startedMs = 500L))
        assertTrue(recovery.isDataStale(nowMs = 2_001L, alive = true, lastDataMs = 0L, startedMs = 500L))
        // Dead capture is immediately stale.
        assertTrue(recovery.isDataStale(nowMs = 1_001L, alive = false, lastDataMs = 1_000L, startedMs = 500L))
    }

    @Test
    fun phoneInactiveSilenceGateEngagesAtThreeSecondsAndClearsOnPlayback() {
        val recovery = MusicInputRecovery()
        assertFalse(recovery.isPhoneInactiveSilent(nowMs = 1_000L, isMusicActive = true))
        assertFalse(recovery.isPhoneInactiveSilent(nowMs = 2_000L, isMusicActive = false))
        assertFalse(recovery.isPhoneInactiveSilent(nowMs = 4_999L, isMusicActive = false))
        assertTrue(recovery.isPhoneInactiveSilent(nowMs = 5_000L, isMusicActive = false))
        // Null AudioManager never gates to silence.
        assertFalse(recovery.isPhoneInactiveSilent(nowMs = 5_500L, isMusicActive = null))
        assertFalse(recovery.isPhoneInactiveSilent(nowMs = 6_000L, isMusicActive = false))
        assertTrue(recovery.isPhoneInactiveSilent(nowMs = 9_000L, isMusicActive = false))
        // Playback resumes -> clears immediately.
        assertFalse(recovery.isPhoneInactiveSilent(nowMs = 9_100L, isMusicActive = true))
    }

    @Test
    fun staleFrozenAnalyzerDecaysToAllBlackInsteadOfStaticRainbow() {
        val analyzer = MusicAnalyzer(44_100)
        val recovery = MusicInputRecovery()
        val styles = MusicStyles()
        val fft = ByteArray(1024)
        for (k in 1 until 512) fft[2 * k] = 45
        for (i in 0 until 20) analyzer.pushVisualizerFft(fft, 44_100_000, 20L)
        assertFalse(analyzer.snapshot().silent)

        val lastDataMs = 1_000L
        var frame = styles.frame(
            MusicStyles.SPECTRUM,
            analyzer.snapshot(),
            lastDataMs,
            LED_COUNT,
            MusicStyles.COLOR_RAINBOW,
            0xFFFFFFFF.toInt(),
        )
        assertTrue("expected lit rainbow frame before callbacks stop", frame.any { (it and 0xFFFFFF) != 0 })

        // Simulate 4 seconds of render ticks with NO further audio callbacks arriving.
        var now = 1_033L
        while (now <= 5_000L) {
            if (recovery.isDataStale(now, alive = true, lastDataMs = lastDataMs, startedMs = 500L)) {
                analyzer.pushSilence(33L)
            }
            val snap = analyzer.snapshot()
            frame = styles.frame(
                MusicStyles.SPECTRUM,
                snap,
                now,
                LED_COUNT,
                MusicStyles.COLOR_RAINBOW,
                0xFFFFFFFF.toInt(),
            )
            now += 33L
        }

        val finalSnap = analyzer.snapshot()
        assertTrue("stale analyzer must flip to silent", finalSnap.silent)
        assertTrue("all LEDs must settle to black", frame.all { it == 0xFF000000.toInt() })
        assertEquals(
            MusicLimits.SILENT_IDLE_FRAME_MS,
            musicFramePeriodMs(isSilent = finalSnap.silent, frame = frame),
        )
    }

    @Test
    fun normalizedNoiseWhilePhoneInactiveFadesToBlackInsteadOfStaticRainbow() {
        val analyzer = MusicAnalyzer(44_100)
        val fft = ByteArray(1024)
        for (k in 1 until 512) fft[2 * k] = 12
        // Steady normalized noise keeps raw analyzer non-silent and pushes AGC levels to 1.0.
        for (i in 0 until 150) analyzer.pushVisualizerFft(fft, 44_100_000, 20L)
        val noisySnap = analyzer.snapshot()
        assertFalse("raw analyzer sees normalized noise as non-silent", noisySnap.silent)
        assertTrue(noisySnap.average() > 0.8)

        for (style in MusicStyle.entries) {
            for (colorSource in MusicColorSource.entries) {
                val styles = MusicStyles()
                val rec = MusicInputRecovery()
                styles.setPalette(null) // rainbow fallback when track cleared
                var now = 1_000L
                var gated = false
                var frame = IntArray(LED_COUNT) { 0xFF000000.toInt() }
                // 3 s until phone-inactive gate trips + 2.5 s fade window.
                while (now <= 6_500L) {
                    gated = rec.isPhoneInactiveSilent(now, isMusicActive = false)
                    val snap = if (gated) MusicAnalyzer.Snapshot.silence() else noisySnap
                    frame = styles.frame(
                        style.key,
                        snap,
                        now,
                        LED_COUNT,
                        colorSource.mode(),
                        0xFF7C4DFF.toInt(),
                    )
                    now += 33L
                }
                assertTrue(gated)
                assertTrue(
                    "$style / $colorSource must be all-black once phone playback is inactive",
                    frame.all { it == 0xFF000000.toInt() },
                )
                assertEquals(
                    MusicLimits.SILENT_IDLE_FRAME_MS,
                    musicFramePeriodMs(isSilent = true, frame = frame),
                )
            }
        }
    }
}
