package com.hilight.studio

/**
 * Deep idle for Always-on Music Mode (1.0.19-dance.10).
 *
 * After [MusicLimits.DEEP_IDLE_AFTER_MS] of continuous silence the service stops pushing frames,
 * releases its heavy captures and sleeps until something cheap says audio is back. Everything here
 * is pure (no Android types) so the rules are unit-testable; [MusicService] does the I/O.
 */

/** Only Always-on with "Stop after silence" off ever idles; every other mode keeps its old path. */
internal fun deepIdleEnabled(settings: MusicSettings): Boolean =
    settings.alwaysOn && !settings.silenceStop

/**
 * Playback signals (AudioPlaybackCallback / isMusicActive / MediaSession) wake every source except
 * MIC: Mic listens to the room, and a phone playback signal says nothing about the room.
 */
internal fun deepIdleWakeOnPlayback(source: MusicSource): Boolean = source != MusicSource.MIC

internal enum class DeepIdleEvent { NONE, ENTER, WAKE }

/** Idle state machine. The loop feeds it once per pass; it never touches audio or the link. */
internal class MusicDeepIdle(private val idleAfterMs: Long = MusicLimits.DEEP_IDLE_AFTER_MS) {
    var idle = false
        private set
    private var quietSinceMs = -1L

    /** The service must not push frames while idle. */
    val pushesFrames: Boolean get() = !idle

    /**
     * @param enabled [deepIdleEnabled] and the source/preference are what idle started with;
     *   false while idle wakes (so a settings change always goes through the normal rebuild path).
     * @param silent the ring is silent this pass and nothing says audio is about to start.
     * @param wakeSignal a cheap "audio is back" signal; while not idle it also vetoes entry.
     */
    fun update(nowMs: Long, enabled: Boolean, silent: Boolean, wakeSignal: Boolean): DeepIdleEvent {
        if (!enabled) {
            quietSinceMs = -1L
            if (!idle) return DeepIdleEvent.NONE
            idle = false
            return DeepIdleEvent.WAKE
        }
        if (idle) {
            if (!wakeSignal) return DeepIdleEvent.NONE
            idle = false
            quietSinceMs = -1L
            return DeepIdleEvent.WAKE
        }
        if (!silent || wakeSignal) {
            quietSinceMs = -1L
            return DeepIdleEvent.NONE
        }
        if (quietSinceMs < 0L) quietSinceMs = nowMs
        if (nowMs - quietSinceMs < idleAfterMs) return DeepIdleEvent.NONE
        idle = true
        return DeepIdleEvent.ENTER
    }
}

/** What deep idle keeps and releases, given what is open. Pure so the invariants are testable. */
internal data class DeepIdlePlan(
    /** Visualizer / playback-capture AudioRecord: always released. */
    val closePhoneCapture: Boolean,
    /** The mic stays open (gated: no FFT, no frames) only when the source allows a mic at all. */
    val keepMic: Boolean,
    /** A mic that is open but not allowed for this source (defensive): closed, never kept. */
    val closeMic: Boolean,
    /** The MediaProjection token is never stopped, so waking needs no consent prompt. */
    val keepProjection: Boolean,
    val wakeOnPlayback: Boolean,
    val wakeOnMicSniff: Boolean,
    val fgsType: Int,
)

internal fun deepIdlePlan(source: MusicSource, micOpen: Boolean, hasProjection: Boolean): DeepIdlePlan {
    val keepMic = micOpen && allowsMicrophoneCapture(source)
    return DeepIdlePlan(
        closePhoneCapture = true,
        keepMic = keepMic,
        closeMic = micOpen && !keepMic,
        keepProjection = hasProjection,
        wakeOnPlayback = deepIdleWakeOnPlayback(source),
        wakeOnMicSniff = keepMic,
        fgsType = musicForegroundServiceType(source, keepMic, hasProjection),
    )
}

/** Mic idle gate: wake after [wakeChunks] CONSECUTIVE chunks with rms at or above [threshold]. */
internal class MusicIdleSniffer(
    private val threshold: Double = MusicLimits.IDLE_SNIFF_RMS,
    private val wakeChunks: Int = MusicLimits.IDLE_SNIFF_WAKE_CHUNKS,
) {
    private var loudRun = 0

    /** True once the run reaches [wakeChunks]; stays true while the input stays loud. */
    fun feed(rms: Double): Boolean {
        loudRun = if (rms >= threshold) loudRun + 1 else 0
        return loudRun >= wakeChunks
    }

    fun reset() {
        loudRun = 0
    }
}

/** Root-mean-square of the first [n] samples, normalised to full scale 1.0. */
internal fun rmsOf(buf: ShortArray, n: Int): Double {
    val count = n.coerceAtMost(buf.size)
    if (count <= 0) return 0.0
    var sum = 0.0
    for (i in 0 until count) {
        val v = buf[i] / 32768.0
        sum += v * v
    }
    return Math.sqrt(sum / count)
}
