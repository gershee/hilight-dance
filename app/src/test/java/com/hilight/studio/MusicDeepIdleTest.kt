package com.hilight.studio

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** dance.10: deep-idle tier for Always-on Music Mode. */
class MusicDeepIdleTest {

    private val idleMs = MusicLimits.DEEP_IDLE_AFTER_MS
    private val alwaysOn = MusicSettings().enableAlwaysOn()

    private fun machine() = MusicDeepIdle()

    @Test
    fun defaultIsThreeMinutes() {
        assertEquals(3 * 60_000L, idleMs)
    }

    @Test
    fun entersOnlyAfterFullIdlePeriodOfContinuousSilence() {
        val m = machine()
        assertEquals(DeepIdleEvent.NONE, m.update(1_000, enabled = true, silent = true, wakeSignal = false))
        assertEquals(DeepIdleEvent.NONE, m.update(1_000 + idleMs - 1, enabled = true, silent = true, wakeSignal = false))
        assertFalse(m.idle)
        assertEquals(DeepIdleEvent.ENTER, m.update(1_000 + idleMs, enabled = true, silent = true, wakeSignal = false))
        assertTrue(m.idle)
        // Never ENTER twice.
        assertEquals(DeepIdleEvent.NONE, m.update(1_000 + idleMs + 5_000, enabled = true, silent = true, wakeSignal = false))
    }

    @Test
    fun anySoundRestartsTheSilenceTimer() {
        val m = machine()
        m.update(0, true, silent = true, wakeSignal = false)
        m.update(idleMs - 1, true, silent = false, wakeSignal = false)
        // Silence resumes: the full period has to elapse again from here.
        m.update(idleMs, true, silent = true, wakeSignal = false)
        assertEquals(DeepIdleEvent.NONE, m.update(idleMs + idleMs - 1, true, silent = true, wakeSignal = false))
        assertEquals(DeepIdleEvent.ENTER, m.update(idleMs + idleMs, true, silent = true, wakeSignal = false))
    }

    @Test
    fun playbackSignalWhileSilentBlocksEntry() {
        val m = machine()
        m.update(0, true, silent = true, wakeSignal = false)
        m.update(idleMs - 1, true, silent = true, wakeSignal = true)
        assertEquals(DeepIdleEvent.NONE, m.update(idleMs, true, silent = true, wakeSignal = false))
        assertFalse(m.idle)
    }

    @Test
    fun wakesOnPlaybackSignalAndNeedsAFreshPeriodToIdleAgain() {
        val m = machine()
        m.update(0, true, silent = true, wakeSignal = false)
        assertEquals(DeepIdleEvent.ENTER, m.update(idleMs, true, silent = true, wakeSignal = false))
        assertEquals(DeepIdleEvent.NONE, m.update(idleMs + 2_000, true, silent = false, wakeSignal = false))
        assertTrue(m.idle)
        assertEquals(DeepIdleEvent.WAKE, m.update(idleMs + 4_000, true, silent = false, wakeSignal = true))
        assertFalse(m.idle)
        val t = idleMs + 4_000
        assertEquals(DeepIdleEvent.NONE, m.update(t + 1, true, silent = true, wakeSignal = false))
        assertEquals(DeepIdleEvent.NONE, m.update(t + idleMs, true, silent = true, wakeSignal = false))
        assertEquals(DeepIdleEvent.ENTER, m.update(t + 1 + idleMs, true, silent = true, wakeSignal = false))
    }

    @Test
    fun noFramesAreAllowedWhileIdleAndTheyResumeOnWake() {
        val m = machine()
        assertTrue(m.pushesFrames)
        m.update(0, true, silent = true, wakeSignal = false)
        m.update(idleMs, true, silent = true, wakeSignal = false)
        assertFalse(m.pushesFrames)
        m.update(idleMs + 1, true, silent = false, wakeSignal = true)
        assertTrue(m.pushesFrames)
    }

    @Test
    fun leavingAlwaysOnOrChangingConfigWhileIdleWakes() {
        val m = machine()
        m.update(0, true, silent = true, wakeSignal = false)
        m.update(idleMs, true, silent = true, wakeSignal = false)
        assertEquals(DeepIdleEvent.WAKE, m.update(idleMs + 1, enabled = false, silent = false, wakeSignal = false))
        assertFalse(m.idle)
    }

    @Test
    fun disabledMachineNeverEntersNoMatterHowLongTheSilence() {
        val m = machine()
        var t = 0L
        repeat(500) {
            assertEquals(DeepIdleEvent.NONE, m.update(t, enabled = false, silent = true, wakeSignal = false))
            t += 60_000
        }
        assertFalse(m.idle)
    }

    // -------------------------------------------------------------- policy: who gets deep idle

    @Test
    fun onlyAlwaysOnWithSilenceStopOffGetsDeepIdle() {
        assertTrue(deepIdleEnabled(alwaysOn))
        assertFalse(deepIdleEnabled(MusicSettings()))                       // default: 20 s silence stop
        assertFalse(deepIdleEnabled(MusicSettings(longSession = true)))
        assertFalse(deepIdleEnabled(alwaysOn.withSilenceStop(true)))         // always-on but user wants silence stop
        assertTrue(deepIdleEnabled(MusicSettings().withSilenceStop(false).enableAlwaysOn()))
    }

    @Test
    fun nonAlwaysOnKeepsTwentySecondSilenceStopExactly() {
        val s = MusicSettings()
        assertEquals(20_000L, s.silenceStopMs())
        val tracker = MusicSilenceTracker()
        assertFalse(tracker.shouldStop(0, true, s))
        assertFalse(tracker.shouldStop(19_999, true, s))
        assertTrue(tracker.shouldStop(20_000, true, s))
        // And it would have stopped long before deep idle (3 min) could ever matter.
        assertTrue(s.silenceStopMs() < idleMs)
    }

    @Test
    fun alwaysOnNeverSilenceStops() {
        val tracker = MusicSilenceTracker()
        assertFalse(tracker.shouldStop(0, true, alwaysOn))
        assertFalse(tracker.shouldStop(24 * 3_600_000L, true, alwaysOn))
    }

    // -------------------------------------------------------------- plan: what stays, what goes

    @Test
    fun phonePlanNeverKeepsOrOpensMic() {
        val plan = deepIdlePlan(MusicSource.PHONE, micOpen = true, hasProjection = true)
        assertTrue(plan.closePhoneCapture)
        assertFalse(plan.keepMic)
        assertTrue(plan.closeMic) // defensive: a stray mic is closed, never kept
        assertFalse(plan.wakeOnMicSniff)
        assertTrue(plan.wakeOnPlayback)
        assertEquals(0, plan.fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    @Test
    fun phonePlanWithoutMicIsPlaybackSignalOnly() {
        val plan = deepIdlePlan(MusicSource.PHONE, micOpen = false, hasProjection = false)
        assertFalse(plan.keepMic)
        assertFalse(plan.closeMic)
        assertTrue(plan.wakeOnPlayback)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, plan.fgsType)
    }

    @Test
    fun mediaProjectionTokenIsKeptSoWakeNeedsNoConsent() {
        for (source in MusicSource.entries) {
            val plan = deepIdlePlan(source, micOpen = source != MusicSource.PHONE, hasProjection = true)
            assertTrue("$source keeps projection", plan.keepProjection)
            assertTrue("$source releases phone capture", plan.closePhoneCapture)
            assertTrue(
                "$source keeps mediaProjection FGS type",
                plan.fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION != 0,
            )
        }
        assertFalse(deepIdlePlan(MusicSource.PHONE, false, hasProjection = false).keepProjection)
    }

    @Test
    fun micPlanKeepsGatedMicAndIgnoresPlaybackSignals() {
        val plan = deepIdlePlan(MusicSource.MIC, micOpen = true, hasProjection = false)
        assertTrue(plan.keepMic)
        assertFalse(plan.closeMic)
        assertTrue(plan.wakeOnMicSniff)
        assertFalse(plan.wakeOnPlayback)
        assertTrue(plan.fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        assertFalse(deepIdleWakeOnPlayback(MusicSource.MIC))
    }

    @Test
    fun bothPlanKeepsMicAndWakesOnEither() {
        val plan = deepIdlePlan(MusicSource.BOTH, micOpen = true, hasProjection = false)
        assertTrue(plan.keepMic)
        assertTrue(plan.wakeOnMicSniff)
        assertTrue(plan.wakeOnPlayback)
        assertTrue(plan.closePhoneCapture)
    }

    @Test
    fun bothWithSuspendedMicFallsBackToPlaybackSignalOnly() {
        val plan = deepIdlePlan(MusicSource.BOTH, micOpen = false, hasProjection = false)
        assertFalse(plan.keepMic)
        assertFalse(plan.wakeOnMicSniff)
        assertTrue(plan.wakeOnPlayback)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, plan.fgsType)
    }

    // -------------------------------------------------------------- mic idle gate

    @Test
    fun snifferWakesOnlyAfterConsecutiveLoudChunks() {
        val s = MusicIdleSniffer()
        assertFalse(s.feed(0.0005))
        assertFalse(s.feed(0.2))          // one loud chunk (click) is not enough
        assertFalse(s.feed(0.0005))       // and the run is broken
        assertFalse(s.feed(0.2))
        assertTrue(s.feed(0.2))           // two in a row
        assertTrue(s.feed(0.2))           // stays true while loud
    }

    @Test
    fun snifferIgnoresRoomHissBelowTheAnalyzerSilenceGate() {
        val s = MusicIdleSniffer()
        repeat(1_000) { assertFalse(s.feed(MusicLimits.IDLE_SNIFF_RMS * 0.9)) }
    }

    @Test
    fun snifferResetClearsTheRun() {
        val s = MusicIdleSniffer()
        s.feed(0.2)
        s.reset()
        assertFalse(s.feed(0.2))
    }

    @Test
    fun rmsOfMatchesDefinition() {
        assertEquals(0.0, rmsOf(ShortArray(8), 8), 0.0)
        assertEquals(0.0, rmsOf(ShortArray(8), 0), 0.0)
        val full = ShortArray(4) { 16384 } // 0.5 full scale
        assertEquals(0.5, rmsOf(full, 4), 1e-9)
        // Only the first n samples count.
        val partial = shortArrayOf(16384, 16384, 32767, 32767)
        assertEquals(0.5, rmsOf(partial, 2), 1e-9)
    }

    @Test
    fun playbackWakeLatencyBudgetIsWellUnderTwoSeconds() {
        // Callback path is immediate; the poll safety net is the worst case.
        assertTrue(MusicLimits.DEEP_IDLE_POLL_MS <= 2_000L)
    }
}
