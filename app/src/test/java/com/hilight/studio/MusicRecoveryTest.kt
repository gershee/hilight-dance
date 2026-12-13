package com.hilight.studio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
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

    @Test
    fun remoteSubmixAndNonUserSinksAreIgnoredByRouteFilter() {
        assertFalse(isUserOutputDeviceType(AudioDeviceInfo.TYPE_REMOTE_SUBMIX))
        assertFalse(isUserOutputDeviceType(AudioDeviceInfo.TYPE_TELEPHONY))
        assertFalse(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BUS))
        assertFalse(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        assertFalse(isUserOutputDeviceType(AudioDeviceInfo.TYPE_UNKNOWN))
        assertFalse(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC))

        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertTrue(isUserOutputDeviceType(AudioDeviceInfo.TYPE_HDMI))

        val recovery = MusicInputRecovery()
        // Repeated TYPE_REMOTE_SUBMIX churn every 500 ms never schedules a route rebuild.
        for (t in 1_000L..10_000L step 500L) {
            assertFalse(
                recovery.onOutputDeviceEvent(
                    nowMs = t,
                    isSink = true,
                    deviceType = AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
                ),
            )
            assertFalse(
                recovery.onOutputDeviceEvent(
                    nowMs = t,
                    isSink = true,
                    deviceType = AudioDeviceInfo.TYPE_TELEPHONY,
                ),
            )
            assertFalse(
                recovery.onOutputDeviceEvent(
                    nowMs = t,
                    isSink = false,
                    deviceType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                ),
            )
        }
        assertNull(
            recovery.pollRebuild(
                nowMs = 15_000L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 14_500L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )

        // Real BT A2DP and built-in speaker sinks are accepted and trigger a debounced rebuild.
        assertTrue(
            recovery.onOutputDeviceEvent(
                nowMs = 15_100L,
                isSink = true,
                deviceType = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            ),
        )
        assertNull(
            recovery.pollRebuild(
                nowMs = 16_099L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 15_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertEquals(
            InputRebuildReason.ROUTE_CHANGE,
            recovery.pollRebuild(
                nowMs = 16_100L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 15_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertTrue(
            recovery.onOutputDeviceEvent(
                nowMs = 20_000L,
                isSink = true,
                deviceType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            ),
        )
        assertEquals(
            InputRebuildReason.ROUTE_CHANGE,
            recovery.pollRebuild(
                nowMs = 21_000L,
                isMusicActive = true,
                anyInputDead = false,
                currentLastSignalMs = 19_000L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
    }

    @Test
    fun routeRebuildsAreRateCappedToAtLeastThreeSecondsApart() {
        val recovery = MusicInputRecovery()
        recovery.onOutputRouteChanged(1_000L)
        assertEquals(
            InputRebuildReason.ROUTE_CHANGE,
            recovery.pollRebuild(
                nowMs = 2_000L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )

        // Second route change arrives 500 ms later; 1 s debounce expires at t=3500,
        // but 3 s rate cap from t=2000 holds it until t=5000.
        recovery.onOutputRouteChanged(2_500L)
        assertNull(
            recovery.pollRebuild(
                nowMs = 3_500L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )
        assertNull(
            recovery.pollRebuild(
                nowMs = 4_999L,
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
                nowMs = 5_000L,
                isMusicActive = false,
                anyInputDead = false,
                currentLastSignalMs = 0L,
                currentStartedMs = 500L,
                hasCurrentInput = true,
            ),
        )

        // Rapid real-route churn every 1.2 s over 15 s never rebuilds closer than 3 s apart.
        val rebuildTimes = mutableListOf<Long>()
        for (t in 6_000L..21_000L step 100L) {
            if ((t - 6_000L) % 1_200L == 0L) {
                recovery.onOutputRouteChanged(t)
            }
            if (
                recovery.pollRebuild(
                    nowMs = t,
                    isMusicActive = false,
                    anyInputDead = false,
                    currentLastSignalMs = 0L,
                    currentStartedMs = 500L,
                    hasCurrentInput = true,
                ) == InputRebuildReason.ROUTE_CHANGE
            ) {
                rebuildTimes.add(t)
            }
        }
        assertTrue("expected multiple route rebuilds over 15 s", rebuildTimes.size >= 2)
        for (i in 1 until rebuildTimes.size) {
            assertTrue(
                "rebuild gap ${rebuildTimes[i] - rebuildTimes[i - 1]} < 3000 ms",
                rebuildTimes[i] - rebuildTimes[i - 1] >= MusicInputRecovery.ROUTE_MIN_INTERVAL_MS,
            )
        }
    }

    @Test
    fun phoneInactiveGateDoesNotFireWhenMediaPlaybackConfigIsActiveAndResetsOnlyOncePerSilence() {
        val recovery = MusicInputRecovery()
        // isMusicActive is false for 10+ s, but USAGE_MEDIA playback config is active -> never gates.
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 1_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = true,
            ),
        )
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 15_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = true,
            ),
        )

        // Once both are inactive for 3 s, gate trips; reset runs exactly ONCE even if isMusicActive flaps.
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 20_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = false,
            ),
        )
        assertTrue(
            recovery.isPhoneInactiveSilent(
                nowMs = 23_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = false,
            ),
        )
        assertTrue(recovery.consumePhoneSilenceReset(phoneInactiveSilent = true, phoneSnapSilent = true))
        assertFalse(recovery.consumePhoneSilenceReset(phoneInactiveSilent = true, phoneSnapSilent = true))

        // isMusicActive briefly flaps true while analyzer is still silent -> does not re-arm reset.
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 23_500L,
                isMusicActive = true,
                hasActiveMediaPlayback = false,
            ),
        )
        assertFalse(recovery.consumePhoneSilenceReset(phoneInactiveSilent = false, phoneSnapSilent = true))

        // Back to false for 3 s -> gated again, but analyzer.reset() must NOT fire a second time.
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 24_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = false,
            ),
        )
        assertTrue(
            recovery.isPhoneInactiveSilent(
                nowMs = 27_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = false,
            ),
        )
        assertFalse(recovery.consumePhoneSilenceReset(phoneInactiveSilent = true, phoneSnapSilent = true))

        // Real non-silent audio arrives -> re-arms for future silence period.
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 27_500L,
                isMusicActive = true,
                hasActiveMediaPlayback = true,
            ),
        )
        assertFalse(recovery.consumePhoneSilenceReset(phoneInactiveSilent = false, phoneSnapSilent = false))
        assertFalse(
            recovery.isPhoneInactiveSilent(
                nowMs = 28_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = false,
            ),
        )
        assertTrue(
            recovery.isPhoneInactiveSilent(
                nowMs = 31_000L,
                isMusicActive = false,
                hasActiveMediaPlayback = false,
            ),
        )
        assertTrue(recovery.consumePhoneSilenceReset(phoneInactiveSilent = true, phoneSnapSilent = true))

        // Snapshot usage filtering & privacy-safe diagnostics formatting.
        val mediaSnap = AudioPlaybackSnapshot(
            isMusicActive = false,
            activePlaybackUsages = listOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME),
            mediaRouteDeviceTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
        )
        assertTrue(mediaSnap.hasMediaPlaybackConfig)
        assertTrue(mediaSnap.isMediaActive)
        assertEquals(
            "musicActive=false playbacks=2/MEDIA,GAME route=2:SPEAKER",
            mediaSnap.diagFields(),
        )

        val nonMediaSnap = AudioPlaybackSnapshot(
            isMusicActive = false,
            activePlaybackUsages = listOf(
                AudioAttributes.USAGE_NOTIFICATION,
                AudioAttributes.USAGE_ALARM,
                AudioAttributes.USAGE_VOICE_COMMUNICATION,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            ),
            mediaRouteDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
        )
        assertFalse(nonMediaSnap.hasMediaPlaybackConfig)
        assertFalse(nonMediaSnap.isMediaActive)
        assertTrue(
            AudioPlaybackSnapshot(false, listOf(AudioAttributes.USAGE_UNKNOWN)).hasMediaPlaybackConfig,
        )
    }

    @Test
    fun deafVisualizerEscalatesAfterTwoRebuildsAndSixSecondsAndRecoversOnSignal() {
        // 0 or 1 rebuild never escalates even after 20 s.
        val tracker = DeafVisualizerTracker()
        tracker.onVisualizerRebuilt(4_000L)
        assertEquals(
            DeafVisualizerTransition.NONE,
            tracker.update(
                nowMs = 5_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(
            DeafVisualizerTransition.NONE,
            tracker.update(
                nowMs = 25_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )

        // After 2nd rebuild, requires >6 s while mediaPlaybackActive == true.
        tracker.onVisualizerRebuilt(26_000L)
        assertEquals(
            DeafVisualizerTransition.NONE,
            tracker.update(
                nowMs = 27_000L,
                visualizerPresent = true,
                mediaPlaybackActive = false,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        // Media active starts silence window at t=30000; still NONE at t=36000 (6000 ms).
        assertEquals(
            DeafVisualizerTransition.NONE,
            tracker.update(
                nowMs = 30_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(
            DeafVisualizerTransition.NONE,
            tracker.update(
                nowMs = 36_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        // Path (ii): >6 s -> automatic mic fallback when RECORD_AUDIO is granted and source allows.
        assertEquals(
            DeafVisualizerTransition.ESCALATE_MIC_FALLBACK,
            tracker.update(
                nowMs = 36_001L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(DeafVisualizerMode.MIC_FALLBACK, tracker.mode)

        // Visualizer produces signal again -> recovers back to NORMAL / Visualizer.
        assertEquals(
            DeafVisualizerTransition.RECOVER_TO_VISUALIZER,
            tracker.update(
                nowMs = 40_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 39_950L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(DeafVisualizerMode.NORMAL, tracker.mode)
        assertEquals(0, tracker.rebuildsWithoutSignal)

        // Path (i): MediaProjection held -> escalates to AudioPlaybackCapture.
        val projTracker = DeafVisualizerTracker()
        projTracker.onVisualizerRebuilt(1_000L)
        projTracker.onVisualizerRebuilt(2_000L)
        assertEquals(
            DeafVisualizerTransition.NONE,
            projTracker.update(
                nowMs = 3_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = true,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(
            DeafVisualizerTransition.ESCALATE_PLAYBACK_CAPTURE,
            projTracker.update(
                nowMs = 9_001L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = true,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(DeafVisualizerMode.PLAYBACK_CAPTURE, projTracker.mode)
        // If projection stops -> resets back to Visualizer.
        assertEquals(
            DeafVisualizerTransition.RECOVER_TO_VISUALIZER,
            projTracker.update(
                nowMs = 10_000L,
                visualizerPresent = false,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = true,
            ),
        )
        assertEquals(DeafVisualizerMode.NORMAL, projTracker.mode)

        // Path (iii): No projection and source forbids mic fallback (or mic missing) -> notification.
        val notifyTracker = DeafVisualizerTracker()
        notifyTracker.onVisualizerRebuilt(1_000L)
        notifyTracker.onVisualizerRebuilt(2_000L)
        assertEquals(
            DeafVisualizerTransition.NONE,
            notifyTracker.update(
                nowMs = 3_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = false,
            ),
        )
        assertEquals(
            DeafVisualizerTransition.ESCALATE_NOTIFY_CAPTURE,
            notifyTracker.update(
                nowMs = 9_001L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = false,
            ),
        )
        assertEquals(DeafVisualizerMode.NOTIFY_CAPTURE, notifyTracker.mode)
        // Repeated ticks stay NONE until user grants projection or Visualizer yields signal.
        assertEquals(
            DeafVisualizerTransition.NONE,
            notifyTracker.update(
                nowMs = 12_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = false,
                hasRecordAudio = true,
                sourceAllowsMicFallback = false,
            ),
        )
        // User taps notification and grants projection -> switches to playback capture.
        assertEquals(
            DeafVisualizerTransition.ESCALATE_PLAYBACK_CAPTURE,
            notifyTracker.update(
                nowMs = 15_000L,
                visualizerPresent = true,
                mediaPlaybackActive = true,
                visualizerLastSignalMs = 0L,
                hasProjection = true,
                hasRecordAudio = true,
                sourceAllowsMicFallback = false,
            ),
        )
        assertEquals(DeafVisualizerMode.PLAYBACK_CAPTURE, notifyTracker.mode)

        // User route change clears rebuild count & fallback mode.
        notifyTracker.onUserRouteChanged()
        assertEquals(DeafVisualizerMode.NORMAL, notifyTracker.mode)
        assertEquals(0, notifyTracker.rebuildsWithoutSignal)

        // Source policy check for mic fallback.
        assertTrue(allowsDeafVisualizerMicFallback(MusicSettings(source = MusicSource.PHONE, preferPlaybackCapture = false)))
        assertFalse(allowsDeafVisualizerMicFallback(MusicSettings(source = MusicSource.PHONE, preferPlaybackCapture = true)))
        assertTrue(allowsDeafVisualizerMicFallback(MusicSettings(source = MusicSource.BOTH, preferPlaybackCapture = true)))
        assertFalse(allowsDeafVisualizerMicFallback(MusicSettings(source = MusicSource.MIC)))
    }
}
