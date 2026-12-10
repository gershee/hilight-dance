package com.hilight.studio

import androidx.annotation.StringRes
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
}

object MusicLimits {
    /** Highest frame rate the array accepts (33 ms minimum update period). */
    const val FRAME_MS = 33L
    /** Session length without the long-session opt-in: the renderer's ordinary ambient ceiling. */
    const val SHORT_SESSION_MS = 5 * 60_000L
    const val LONG_SESSION_DEFAULT_MIN = 30
    const val LONG_SESSION_MIN_MIN = 10
    /** Matches the renderer's own ceiling, Engine.MAX_MUSIC_SESSION_MS. */
    const val LONG_SESSION_MAX_MIN = 60
    const val SILENCE_DEFAULT_S = 20
    const val SILENCE_MIN_S = 5
    const val SILENCE_MAX_S = 120
    const val BRIGHTNESS_MIN = 0.1f
    const val BRIGHTNESS_DEFAULT = 0.7f
    /** Without a renderer to show anything, stop holding the microphone after this long. */
    const val NO_RENDERER_STOP_MS = 15_000L
}

data class MusicSettings(
    val source: MusicSource = MusicSource.MIC,
    val style: MusicStyle = MusicStyle.SPECTRUM,
    val rainbow: Boolean = true,
    val color: Int = 0xFF7C4DFF.toInt(),
    /** 0..1; maps to the analyser's gain. */
    val sensitivity: Float = 0.5f,
    /** 0..1; asymmetric attack/release smoothing of the band levels. */
    val smoothing: Float = 0.5f,
    /** Global brightness cap, applied by the renderer to every music frame. */
    val maxBrightness: Float = MusicLimits.BRIGHTNESS_DEFAULT,
    /** Explicit opt-in to sessions longer than the ordinary five-minute ceiling. */
    val longSession: Boolean = false,
    val longSessionMinutes: Int = MusicLimits.LONG_SESSION_DEFAULT_MIN,
    /** Stop on its own after this much continuous silence. */
    val silenceStopSec: Int = MusicLimits.SILENCE_DEFAULT_S,
    /** Phone audio: prefer playback capture (screen-capture consent) over the Visualizer. */
    val preferPlaybackCapture: Boolean = false,
) {
    /** The hard session length the app enforces (and asks the renderer to enforce too). */
    fun sessionMs(): Long =
        if (longSession) {
            longSessionMinutes.coerceIn(
                MusicLimits.LONG_SESSION_MIN_MIN,
                MusicLimits.LONG_SESSION_MAX_MIN,
            ) * 60_000L
        } else {
            MusicLimits.SHORT_SESSION_MS
        }

    fun silenceStopMs(): Long =
        silenceStopSec.coerceIn(MusicLimits.SILENCE_MIN_S, MusicLimits.SILENCE_MAX_S) * 1000L

    fun clampedBrightness(): Float = maxBrightness.coerceIn(MusicLimits.BRIGHTNESS_MIN, 1f)

    /** The ambient config the renderer sees while music is on. */
    fun rendererJson(): JSONObject = JSONObject().apply {
        put("mode", "music")
        put("brightness", clampedBrightness().toDouble())
        put("longSession", longSession)
        put("style", style.key)
    }

    fun toPrefsJson(): JSONObject = JSONObject().apply {
        put("source", source.key)
        put("style", style.key)
        put("rainbow", rainbow)
        put("color", color.toUInt().toLong())
        put("sensitivity", sensitivity.toDouble())
        put("smoothing", smoothing.toDouble())
        put("maxBrightness", maxBrightness.toDouble())
        put("longSession", longSession)
        put("longSessionMinutes", longSessionMinutes)
        put("silenceStopSec", silenceStopSec)
        put("preferPlaybackCapture", preferPlaybackCapture)
    }

    companion object {
        /** Tolerant of missing and malformed fields: anything odd falls back to the safe default. */
        fun fromJson(o: JSONObject): MusicSettings {
            val d = MusicSettings()
            return MusicSettings(
                source = MusicSource.of(o.optString("source", d.source.key)),
                style = MusicStyle.of(o.optString("style", d.style.key)),
                rainbow = o.optBoolean("rainbow", d.rainbow),
                color = o.optLong("color", d.color.toUInt().toLong()).toInt(),
                sensitivity = o.optDouble("sensitivity", d.sensitivity.toDouble())
                    .toFloat().coerceIn(0f, 1f).let { if (it.isNaN()) d.sensitivity else it },
                smoothing = o.optDouble("smoothing", d.smoothing.toDouble())
                    .toFloat().coerceIn(0f, 1f).let { if (it.isNaN()) d.smoothing else it },
                maxBrightness = o.optDouble("maxBrightness", d.maxBrightness.toDouble())
                    .toFloat().coerceIn(MusicLimits.BRIGHTNESS_MIN, 1f)
                    .let { if (it.isNaN()) d.maxBrightness else it },
                // The long-session opt-in is deliberately never restored from storage: each app
                // process starts with the safe five-minute ceiling until the user opts in again.
                longSession = false,
                longSessionMinutes = o.optInt("longSessionMinutes", d.longSessionMinutes)
                    .coerceIn(MusicLimits.LONG_SESSION_MIN_MIN, MusicLimits.LONG_SESSION_MAX_MIN),
                silenceStopSec = o.optInt("silenceStopSec", d.silenceStopSec)
                    .coerceIn(MusicLimits.SILENCE_MIN_S, MusicLimits.SILENCE_MAX_S),
                preferPlaybackCapture = o.optBoolean("preferPlaybackCapture", false),
            )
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
    /** Microphone delivering exact digital zeros: Android is withholding it (background start). */
    val micBlocked: Boolean = false,
)
