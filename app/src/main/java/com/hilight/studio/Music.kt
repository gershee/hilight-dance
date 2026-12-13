package com.hilight.studio

import android.os.PowerManager
import androidx.annotation.StringRes
import org.json.JSONArray
import org.json.JSONObject

/**
 * Music Mode model: where the audio comes from, how it is drawn, and the safety limits around it.
 *
 * The DSP and the frame styles live in the shared core ([com.hilight.core.MusicAnalyzer],
 * [com.hilight.core.MusicStyles]) so the in-app preview and the LEDs draw with exactly the same code.
 * The app captures and renders; the privileged renderer only shows the frames it is handed, through
 * its usual safety guard and a brightness cap carried in the state document.
 */
enum class MusicSource(val key: String, @StringRes val labelRes: Int) {
    /** Room audio through the microphone (AudioRecord). */
    MIC("mic", R.string.music_source_mic),
    /** What the phone itself is playing: Visualizer on the output mix, or playback capture. */
    PHONE("phone", R.string.music_source_phone),
    /** Both, following whichever is louder. */
    BOTH("both", R.string.music_source_both);

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: MIC
    }
}

/** How the ring reacts. [beat] styles are driven by onset detection rather than band levels. */
enum class MusicStyle(
    val key: String,
    @StringRes val labelRes: Int,
    @StringRes val captionRes: Int,
    val beat: Boolean,
    /** Whole-ring flashes; the UI shows a photosensitivity note for these. */
    val flashes: Boolean = false,
) {
    SPECTRUM("spectrum", R.string.music_style_spectrum, R.string.music_style_spectrum_caption, beat = false),
    PULSE("pulse", R.string.music_style_pulse, R.string.music_style_pulse_caption, beat = true, flashes = true),
    BURST("burst", R.string.music_style_burst, R.string.music_style_burst_caption, beat = true, flashes = true),
    CHASE("chase", R.string.music_style_chase, R.string.music_style_chase_caption, beat = true),
    RIPPLE("ripple", R.string.music_style_ripple, R.string.music_style_ripple_caption, beat = true);

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: SPECTRUM
    }
}

/** Where the ring's colours come from. */
enum class MusicColorSource(val key: String, @StringRes val labelRes: Int) {
    /** Hue wheel, as before. */
    RAINBOW("rainbow", R.string.music_color_rainbow),
    /** One chosen colour. */
    SINGLE("single", R.string.music_color_single),
    /** Palette of the artwork of whatever is playing; rainbow when there is none. */
    ALBUM("album", R.string.music_color_album);

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: RAINBOW
    }

    /** The matching [com.hilight.core.MusicStyles] colour mode. */
    fun mode(): Int = when (this) {
        RAINBOW -> com.hilight.core.MusicStyles.COLOR_RAINBOW
        SINGLE -> com.hilight.core.MusicStyles.COLOR_SINGLE
        ALBUM -> com.hilight.core.MusicStyles.COLOR_PALETTE
    }
}

/** Which audio path is actually feeding the analyser right now, for the "live source" line. */
enum class MusicFeed(@StringRes val labelRes: Int) {
    NONE(R.string.music_feed_none),
    MIC(R.string.music_feed_mic),
    VISUALIZER(R.string.music_feed_visualizer),
    PLAYBACK_CAPTURE(R.string.music_feed_playback),
}

/** Why a music session ended, shown once in the UI and logged. */
enum class MusicStopReason(@StringRes val labelRes: Int) {
    USER(R.string.music_stop_user),
    SILENCE(R.string.music_stop_silence),
    SESSION_CAP(R.string.music_stop_cap),
    NO_RENDERER(R.string.music_stop_no_renderer),
    NO_PERMISSION(R.string.music_stop_no_permission),
    CAPTURE_FAILED(R.string.music_stop_capture_failed),
    MASTER_OFF(R.string.music_stop_master_off),
    SERVICE_GONE(R.string.music_stop_service_gone),
    THERMAL(R.string.music_stop_thermal),
    SHIZUKU_DISCONNECTED(R.string.music_stop_shizuku_disconnected),
}

enum class ThermalAction { NORMAL, DIM_HALF, STOP }

fun thermalActionForStatus(status: Int): ThermalAction = when {
    status >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalAction.STOP
    status >= PowerManager.THERMAL_STATUS_MODERATE -> ThermalAction.DIM_HALF
    else -> ThermalAction.NORMAL
}

fun thermalScaleForAction(action: ThermalAction): Float = when (action) {
    ThermalAction.NORMAL -> 1.0f
    ThermalAction.DIM_HALF -> 0.5f
    ThermalAction.STOP -> 0.0f
}

/** Smooth styles only: flashing ones (Pulse, Burst) have to be added to the bag on purpose. */
val DEFAULT_SHUFFLE_STYLES: Set<MusicStyle> =
    setOf(MusicStyle.SPECTRUM, MusicStyle.CHASE, MusicStyle.RIPPLE)

object MusicLimits {
    const val SHUFFLE_DWELL_DEFAULT_S = 8
    const val SHUFFLE_DWELL_MIN_S = 4
    const val SHUFFLE_DWELL_MAX_S = 60
    /** Highest frame rate the array accepts (33 ms minimum update period). */
    const val FRAME_MS = 33L
    /** Low idle loop period (~5 fps) while silent and dark, well under Engine.MUSIC_STALE_MS (750 ms). */
    const val SILENT_IDLE_FRAME_MS = 200L
    /** Session length without the long-session opt-in: the renderer's ordinary ambient ceiling. */
    const val SHORT_SESSION_MS = 5 * 60_000L
    const val LONG_SESSION_DEFAULT_MIN = 60
    const val LONG_SESSION_MIN_MIN = 10
    /** Matches the renderer's own ceiling, Engine.MAX_MUSIC_SESSION_MS. */
    const val LONG_SESSION_MAX_MIN = 60
    const val SILENCE_DEFAULT_S = 20
    const val SILENCE_MIN_S = 5
    const val SILENCE_MAX_S = 120
    const val BRIGHTNESS_MIN = 0.1f
    const val BRIGHTNESS_DEFAULT = 0.7f
    const val ALWAYS_ON_BRIGHTNESS_MAX = 0.4f
    const val UNLIMITED_REMAINING_MS = -1L
    /** Without a renderer to show anything, stop holding the microphone after this long. */
    const val NO_RENDERER_STOP_MS = 15_000L
}

data class MusicSettings(
    val source: MusicSource = MusicSource.MIC,
    val style: MusicStyle = MusicStyle.SPECTRUM,
    val colorSource: MusicColorSource = MusicColorSource.RAINBOW,
    val color: Int = 0xFF7C4DFF.toInt(),
    /** 0..1; maps to the analyser's gain. */
    val sensitivity: Float = 0.5f,
    /** 0..1; asymmetric attack/release smoothing of the band levels. */
    val smoothing: Float = 0.5f,
    /** Global brightness cap, applied by the renderer to every music frame. */
    val maxBrightness: Float = MusicLimits.BRIGHTNESS_DEFAULT,
    /** Long session (default on, 60 min on new installs). */
    val longSession: Boolean = true,
    val longSessionMinutes: Int = MusicLimits.LONG_SESSION_DEFAULT_MIN,
    /** Explicit opt-in to unlimited duration with lower brightness cap and thermal guard. */
    val alwaysOn: Boolean = false,
    val alwaysOnBrightness: Float = MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX,
    /** Stop on its own after continuous silence. */
    val silenceStop: Boolean = true,
    /** Whether the user has explicitly toggled [silenceStop] themselves. */
    val silenceStopUserSet: Boolean = false,
    /** Stop on its own after this much continuous silence when [silenceStop] is on. */
    val silenceStopSec: Int = MusicLimits.SILENCE_DEFAULT_S,
    /** Phone audio: prefer playback capture (screen-capture consent) over the Visualizer. */
    val preferPlaybackCapture: Boolean = false,
    /** Switch styles by itself on musical events (phrase boundaries, track changes). */
    val shuffle: Boolean = false,
    /** The shuffle bag. Never empty. Flashing styles are opt-in. */
    val shuffleStyles: Set<MusicStyle> = DEFAULT_SHUFFLE_STYLES,
    /** Minimum time on one style before shuffle may switch. */
    val shuffleDwellSec: Int = MusicLimits.SHUFFLE_DWELL_DEFAULT_S,
) {
    val rainbow: Boolean get() = colorSource == MusicColorSource.RAINBOW

    /** Shuffle bag as style keys, in declaration order so the order is stable. */
    fun shuffleKeys(): List<String> =
        MusicStyle.entries.filter { it in shuffleStyles }.map { it.key }.ifEmpty { listOf(style.key) }

    fun shuffleDwellMs(): Long = shuffleDwellSec.coerceIn(
        MusicLimits.SHUFFLE_DWELL_MIN_S, MusicLimits.SHUFFLE_DWELL_MAX_S,
    ) * 1000L

    /** True when the user's choices can put a flashing style on the ring. */
    fun mayFlash(): Boolean = if (shuffle) shuffleStyles.any { it.flashes } else style.flashes

    /** The hard session length the app enforces (and asks the renderer to enforce too). */
    fun sessionMs(): Long = when {
        alwaysOn -> Long.MAX_VALUE
        longSession -> longSessionMinutes.coerceIn(
            MusicLimits.LONG_SESSION_MIN_MIN,
            MusicLimits.LONG_SESSION_MAX_MIN,
        ) * 60_000L
        else -> MusicLimits.SHORT_SESSION_MS
    }

    /** Continuous silence before auto-stopping, or [Long.MAX_VALUE] when silence auto-stop is off. */
    fun silenceStopMs(): Long = if (!silenceStop) {
        Long.MAX_VALUE
    } else {
        silenceStopSec.coerceIn(MusicLimits.SILENCE_MIN_S, MusicLimits.SILENCE_MAX_S) * 1000L
    }

    /** Records an explicit user choice on the "Stop after silence" toggle. */
    fun withSilenceStop(enabled: Boolean): MusicSettings = copy(
        silenceStop = enabled,
        silenceStopUserSet = true,
    )

    /**
     * Enables Always-on with its 40% brightness ceiling and defaults "Stop after silence" to off
     * unless the user has already set it explicitly.
     */
    fun enableAlwaysOn(): MusicSettings = copy(
        alwaysOn = true,
        alwaysOnBrightness = minOf(alwaysOnBrightness, maxBrightness)
            .coerceIn(MusicLimits.BRIGHTNESS_MIN, MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX),
        silenceStop = if (silenceStopUserSet) silenceStop else false,
    )

    fun clampedBrightness(): Float = maxBrightness.coerceIn(MusicLimits.BRIGHTNESS_MIN, 1f)

    fun clampedAlwaysOnBrightness(): Float =
        alwaysOnBrightness.coerceIn(MusicLimits.BRIGHTNESS_MIN, MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX)

    fun effectiveBrightness(thermalScale: Float = 1f): Float {
        val base = if (alwaysOn) clampedAlwaysOnBrightness() else clampedBrightness()
        val cap = if (alwaysOn) MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX else 1f
        return (base * thermalScale.coerceIn(0f, 1f)).coerceIn(0.05f, cap)
    }

    /** The ambient config the renderer sees while music is on. */
    fun rendererJson(thermalScale: Float = 1f): JSONObject = JSONObject().apply {
        put("mode", "music")
        put("brightness", effectiveBrightness(thermalScale).toDouble())
        put("longSession", longSession || alwaysOn)
        put("alwaysOn", alwaysOn)
        put("style", style.key)
    }

    fun toPrefsJson(): JSONObject = JSONObject().apply {
        put("source", source.key)
        put("style", style.key)
        put("colorSource", colorSource.key)
        put("rainbow", rainbow) // kept so an older build reading the same prefs still works
        put("color", color.toUInt().toLong())
        put("sensitivity", sensitivity.toDouble())
        put("smoothing", smoothing.toDouble())
        put("maxBrightness", maxBrightness.toDouble())
        put("longSession", longSession)
        put("longSessionMinutes", longSessionMinutes)
        put("alwaysOn", alwaysOn)
        put("alwaysOnBrightness", alwaysOnBrightness.toDouble())
        put("silenceStop", silenceStop)
        put("silenceStopUserSet", silenceStopUserSet)
        put("silenceStopSec", silenceStopSec)
        put("preferPlaybackCapture", preferPlaybackCapture)
        put("shuffle", shuffle)
        put("shuffleStyles", JSONArray(MusicStyle.entries.filter { it in shuffleStyles }.map { it.key }))
        put("shuffleDwellSec", shuffleDwellSec)
    }

    companion object {
        /** Tolerant of missing and malformed fields: anything odd falls back to the safe default. */
        fun fromJson(o: JSONObject): MusicSettings {
            val d = MusicSettings()
            return MusicSettings(
                source = MusicSource.of(o.optString("source", d.source.key)),
                style = MusicStyle.of(o.optString("style", d.style.key)),
                colorSource = if (o.has("colorSource")) {
                    MusicColorSource.of(o.optString("colorSource"))
                } else if (o.optBoolean("rainbow", true)) {
                    MusicColorSource.RAINBOW
                } else {
                    MusicColorSource.SINGLE
                },
                color = o.optLong("color", d.color.toUInt().toLong()).toInt(),
                sensitivity = o.optDouble("sensitivity", d.sensitivity.toDouble())
                    .toFloat().coerceIn(0f, 1f).let { if (it.isNaN()) d.sensitivity else it },
                smoothing = o.optDouble("smoothing", d.smoothing.toDouble())
                    .toFloat().coerceIn(0f, 1f).let { if (it.isNaN()) d.smoothing else it },
                maxBrightness = o.optDouble("maxBrightness", d.maxBrightness.toDouble())
                    .toFloat().coerceIn(MusicLimits.BRIGHTNESS_MIN, 1f)
                    .let { if (it.isNaN()) d.maxBrightness else it },
                longSession = o.optBoolean("longSession", d.longSession),
                longSessionMinutes = o.optInt("longSessionMinutes", d.longSessionMinutes)
                    .coerceIn(MusicLimits.LONG_SESSION_MIN_MIN, MusicLimits.LONG_SESSION_MAX_MIN),
                alwaysOn = o.optBoolean("alwaysOn", d.alwaysOn),
                alwaysOnBrightness = o.optDouble("alwaysOnBrightness", d.alwaysOnBrightness.toDouble())
                    .toFloat().let { if (it.isNaN()) d.alwaysOnBrightness else it }
                    .coerceIn(MusicLimits.BRIGHTNESS_MIN, MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX),
                silenceStop = o.optBoolean("silenceStop", d.silenceStop),
                silenceStopUserSet = o.optBoolean("silenceStopUserSet", d.silenceStopUserSet),
                silenceStopSec = o.optInt("silenceStopSec", d.silenceStopSec)
                    .coerceIn(MusicLimits.SILENCE_MIN_S, MusicLimits.SILENCE_MAX_S),
                preferPlaybackCapture = o.optBoolean("preferPlaybackCapture", false),
                shuffle = o.optBoolean("shuffle", false),
                shuffleStyles = parseShuffleStyles(o.optJSONArray("shuffleStyles")),
                shuffleDwellSec = o.optInt("shuffleDwellSec", d.shuffleDwellSec)
                    .coerceIn(MusicLimits.SHUFFLE_DWELL_MIN_S, MusicLimits.SHUFFLE_DWELL_MAX_S),
            )
        }

        /** Unknown keys are dropped; an absent or empty bag means the default bag. */
        private fun parseShuffleStyles(a: JSONArray?): Set<MusicStyle> {
            if (a == null) return DEFAULT_SHUFFLE_STYLES
            val keys = (0 until a.length()).map { a.optString(it) }
            return MusicStyle.entries.filter { it.key in keys }.toSet()
                .ifEmpty { DEFAULT_SHUFFLE_STYLES }
        }
    }
}

/** Live view of a running session, published by [MusicService] for the UI and the tile. */
data class MusicLive(
    val feed: MusicFeed = MusicFeed.NONE,
    val levels: List<Float> = List(8) { 0f },
    val frame: List<Int> = List(LED_COUNT) { 0xFF000000.toInt() },
    val bpm: Int = 0,
    val silent: Boolean = true,
    val fps: Int = 0,
    val linkOk: Boolean = false,
    /** Short fixed-code description of the frame link (shizuku / socket / none). */
    val link: String = "none",
    val remainingMs: Long = 0,
    /** Phone audio requested but the Visualizer is delivering nothing while media plays. */
    val visualizerSilent: Boolean = false,
    /** Playback capture delivering silence while media plays (for example, an app blocking capture). */
    val playbackBlocked: Boolean = false,
    /** Microphone delivering exact digital zeros: Android is withholding it (background start). */
    val micBlocked: Boolean = false,
    /** The style on the ring right now (differs from the setting while shuffle is on). */
    val style: String = "",
    /** Artwork palette in use, empty when none (rainbow fallback). */
    val albumColors: List<Int> = emptyList(),
    /** Notification access is what lets us see the playing track; false = denied or off. */
    val mediaAccess: Boolean = true,
    /** Thermal guard reduced brightness to 50% of the cap due to MODERATE thermal status. */
    val thermalDimmed: Boolean = false,
)

/**
 * Whether starting Music Mode needs the invisible [MusicLaunchActivity] trampoline (e.g. from the
 * Quick Settings tile, when RECORD_AUDIO is not yet granted, or when MediaProjection consent is
 * needed). Skipping it from a visible Activity avoids an unnecessary window-focus transition.
 */
internal fun needsMusicLaunchActivity(
    fromActivity: Boolean,
    hasRecordAudioPermission: Boolean,
    requestProjection: Boolean,
    settings: MusicSettings,
): Boolean = !fromActivity || !hasRecordAudioPermission || requestProjection ||
    (settings.source != MusicSource.MIC && settings.preferPlaybackCapture)

/**
 * Tracks continuous silence for [MusicService]'s render loop and decides when silence auto-stop
 * should fire. Resets cleanly whenever audio returns or [MusicSettings.silenceStop] is turned off.
 */
internal class MusicSilenceTracker {
    var silentSinceMs: Long = -1L
        private set

    fun shouldStop(nowMs: Long, isSilent: Boolean, settings: MusicSettings): Boolean {
        if (!isSilent || !settings.silenceStop) {
            silentSinceMs = -1L
            return false
        }
        if (silentSinceMs < 0L) silentSinceMs = nowMs
        return nowMs - silentSinceMs >= settings.silenceStopMs()
    }

    fun silentDurationMs(nowMs: Long): Long =
        if (silentSinceMs < 0L) 0L else (nowMs - silentSinceMs).coerceAtLeast(0L)
}

/**
 * Target render-loop period for [MusicService]: 30 fps ([MusicLimits.FRAME_MS]) while audio is
 * active or the ring is still fading out; 5 fps ([MusicLimits.SILENT_IDLE_FRAME_MS]) once silent
 * and settled to black, well under [com.hilight.core.Engine.MUSIC_STALE_MS] (750 ms).
 */
internal fun musicFramePeriodMs(isSilent: Boolean, frame: IntArray): Long {
    if (!isSilent) return MusicLimits.FRAME_MS
    val dark = frame.all { (it and 0xFFFFFF) == 0 }
    return if (dark) MusicLimits.SILENT_IDLE_FRAME_MS else MusicLimits.FRAME_MS
}

internal enum class InputRebuildReason(val logName: String) {
    ROUTE_CHANGE("audio output route changed"),
    DEAD_INPUT("capture read thread died"),
    SILENT_WATCHDOG("media active but input silent"),
}

/**
 * Pure recovery & staleness state machine for [MusicService]:
 * - debounces output route changes ([ROUTE_DEBOUNCE_MS]) before rebuilding inputs,
 * - restarts dead captures or inputs stuck silent while media plays ([WATCHDOG_SILENT_MS]) with
 *   backoff ([WATCHDOG_BACKOFF_MS]),
 * - detects stale analyzer feeds ([ANALYZER_STALE_MS]) and inactive phone playback
 *   ([PHONE_INACTIVE_SILENCE_MS]) so the ring never freezes lit during silence.
 */
internal class MusicInputRecovery(
    private val routeDebounceMs: Long = ROUTE_DEBOUNCE_MS,
    private val watchdogSilentMs: Long = WATCHDOG_SILENT_MS,
    private val watchdogBackoffMs: Long = WATCHDOG_BACKOFF_MS,
    private val dataStaleMs: Long = ANALYZER_STALE_MS,
    private val phoneInactiveSilenceMs: Long = PHONE_INACTIVE_SILENCE_MS,
) {
    private val lock = Any()
    private var pendingRouteChangeAtMs = -1L
    private var lastWatchdogOrDeadRebuildMs = Long.MIN_VALUE
    private var phoneInactiveSinceMs = -1L

    /** Records an output route change; repeated events within the debounce window reset the timer. */
    fun onOutputRouteChanged(nowMs: Long) {
        synchronized(lock) {
            pendingRouteChangeAtMs = nowMs
        }
    }

    /** True when the capture has died or produced no chunks/callbacks for longer than [dataStaleMs]. */
    fun isDataStale(nowMs: Long, alive: Boolean, lastDataMs: Long, startedMs: Long): Boolean {
        if (!alive) return true
        val ref = if (lastDataMs > 0L) lastDataMs else startedMs
        return ref > 0L && nowMs - ref > dataStaleMs
    }

    /**
     * True once [isMusicActive] has remained false for at least [phoneInactiveSilenceMs].
     * Null (AudioManager unavailable) or true resets the timer.
     */
    fun isPhoneInactiveSilent(nowMs: Long, isMusicActive: Boolean?): Boolean {
        synchronized(lock) {
            if (isMusicActive != false) {
                phoneInactiveSinceMs = -1L
                return false
            }
            if (phoneInactiveSinceMs < 0L) phoneInactiveSinceMs = nowMs
            return nowMs - phoneInactiveSinceMs >= phoneInactiveSilenceMs
        }
    }

    /**
     * Returns an [InputRebuildReason] when inputs should be rebuilt right now, or null otherwise.
     * Route changes bypass watchdog backoff; dead-input and silent-media rebuilds obey [watchdogBackoffMs].
     */
    fun pollRebuild(
        nowMs: Long,
        isMusicActive: Boolean,
        anyInputDead: Boolean,
        currentLastSignalMs: Long,
        currentStartedMs: Long,
        hasCurrentInput: Boolean,
    ): InputRebuildReason? {
        synchronized(lock) {
            val routeAt = pendingRouteChangeAtMs
            if (routeAt >= 0L) {
                if (nowMs - routeAt >= routeDebounceMs) {
                    pendingRouteChangeAtMs = -1L
                    lastWatchdogOrDeadRebuildMs = nowMs
                    return InputRebuildReason.ROUTE_CHANGE
                }
                return null
            }
            val backoffClear = lastWatchdogOrDeadRebuildMs == Long.MIN_VALUE ||
                nowMs - lastWatchdogOrDeadRebuildMs >= watchdogBackoffMs
            if (!backoffClear) return null
            if (anyInputDead) {
                lastWatchdogOrDeadRebuildMs = nowMs
                return InputRebuildReason.DEAD_INPUT
            }
            if (isMusicActive) {
                val ref = maxOf(currentLastSignalMs, currentStartedMs)
                if (!hasCurrentInput || (ref > 0L && nowMs - ref > watchdogSilentMs)) {
                    lastWatchdogOrDeadRebuildMs = nowMs
                    return InputRebuildReason.SILENT_WATCHDOG
                }
            }
            return null
        }
    }

    companion object {
        const val ROUTE_DEBOUNCE_MS = 1_000L
        const val WATCHDOG_SILENT_MS = 4_000L
        const val WATCHDOG_BACKOFF_MS = 10_000L
        const val ANALYZER_STALE_MS = 1_500L
        const val PHONE_INACTIVE_SILENCE_MS = 3_000L
    }
}
