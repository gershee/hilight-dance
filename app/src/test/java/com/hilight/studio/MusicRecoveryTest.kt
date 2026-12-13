package com.hilight.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
