package com.hilight.studio

import android.os.PowerManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicSettingsTest {

    @Test
    fun `settings round trip and new installs default to 60 min long session`() {
        val defaults = MusicSettings()
        assertTrue(defaults.longSession)
        assertEquals(60, defaults.longSessionMinutes)
        assertFalse(defaults.alwaysOn)
        assertEquals(MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX, defaults.alwaysOnBrightness, 1e-6f)

        val s = MusicSettings(
            source = MusicSource.BOTH,
            style = MusicStyle.RIPPLE,
            colorSource = MusicColorSource.SINGLE,
            color = 0xFF00E676.toInt(),
            sensitivity = 0.8f,
            smoothing = 0.2f,
            maxBrightness = 0.4f,
            longSession = true,
            longSessionMinutes = 45,
            alwaysOn = true,
            alwaysOnBrightness = 0.25f,
            silenceStopSec = 60,
            preferPlaybackCapture = true,
            shuffle = true,
            shuffleStyles = setOf(MusicStyle.PULSE, MusicStyle.RIPPLE),
            shuffleDwellSec = 15,
        )
        val back = MusicSettings.fromJson(JSONObject(s.toPrefsJson().toString()))
        assertEquals(s, back)
    }

    @Test
    fun `malformed values fall back to safe bounds`() {
        val back = MusicSettings.fromJson(
            JSONObject(
                """{"source":"radio","style":"strobe","sensitivity":9,"smoothing":-3,
                   "maxBrightness":7,"alwaysOnBrightness":0.95,"longSessionMinutes":9999,"silenceStopSec":0}"""
            )
        )
        assertEquals(MusicSource.MIC, back.source)
        assertEquals(MusicStyle.SPECTRUM, back.style)
        assertEquals(1f, back.sensitivity)
        assertEquals(0f, back.smoothing)
        assertEquals(1f, back.maxBrightness)
        assertEquals(MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX, back.alwaysOnBrightness, 1e-6f)
        assertEquals(MusicLimits.LONG_SESSION_MAX_MIN, back.longSessionMinutes)
        assertEquals(MusicLimits.SILENCE_MIN_S, back.silenceStopSec)
    }

    @Test
    fun `session length respects short, long, and always-on modes`() {
        assertEquals(60 * 60_000L, MusicSettings().sessionMs())
        assertEquals(5 * 60_000L, MusicSettings(longSession = false).sessionMs())
        assertEquals(30 * 60_000L, MusicSettings(longSession = true, longSessionMinutes = 30).sessionMs())
        assertEquals(
            MusicLimits.LONG_SESSION_MAX_MIN * 60_000L,
            MusicSettings(longSession = true, longSessionMinutes = 500).sessionMs(),
        )
        assertEquals(Long.MAX_VALUE, MusicSettings(alwaysOn = true).sessionMs())
    }

    @Test
    fun `always-on caps brightness at 0_4 and thermal guard scales appropriately`() {
        val alwaysOn = MusicSettings(maxBrightness = 0.9f, alwaysOn = true, alwaysOnBrightness = 0.4f)
        assertEquals(0.4f, alwaysOn.effectiveBrightness(1.0f), 1e-6f)
        assertEquals(0.2f, alwaysOn.effectiveBrightness(0.5f), 1e-6f)
        val doc = alwaysOn.rendererJson(0.5f)
        assertTrue(doc.getBoolean("alwaysOn"))
        assertTrue(doc.getBoolean("longSession"))
        assertEquals(0.2, doc.getDouble("brightness"), 1e-6)

        // Floor of 0.05 applies even if dimmed below 0.1.
        val lowAlwaysOn = MusicSettings(alwaysOn = true, alwaysOnBrightness = 0.1f)
        assertEquals(0.05f, lowAlwaysOn.effectiveBrightness(0.5f), 1e-6f)
    }

    @Test
    fun `thermal status maps to normal, half dim, and stop`() {
        assertEquals(ThermalAction.NORMAL, thermalActionForStatus(PowerManager.THERMAL_STATUS_NONE))
        assertEquals(ThermalAction.NORMAL, thermalActionForStatus(PowerManager.THERMAL_STATUS_LIGHT))
        assertEquals(ThermalAction.DIM_HALF, thermalActionForStatus(PowerManager.THERMAL_STATUS_MODERATE))
        assertEquals(ThermalAction.STOP, thermalActionForStatus(PowerManager.THERMAL_STATUS_SEVERE))
        assertEquals(ThermalAction.STOP, thermalActionForStatus(PowerManager.THERMAL_STATUS_CRITICAL))
        assertEquals(ThermalAction.STOP, thermalActionForStatus(PowerManager.THERMAL_STATUS_EMERGENCY))
        assertEquals(ThermalAction.STOP, thermalActionForStatus(PowerManager.THERMAL_STATUS_SHUTDOWN))

        assertEquals(1.0f, thermalScaleForAction(ThermalAction.NORMAL), 1e-6f)
        assertEquals(0.5f, thermalScaleForAction(ThermalAction.DIM_HALF), 1e-6f)
        assertEquals(0.0f, thermalScaleForAction(ThermalAction.STOP), 1e-6f)
    }

    @Test
    fun `colour source migrates from the old rainbow flag and album art round trips`() {
        assertEquals(
            MusicColorSource.SINGLE,
            MusicSettings.fromJson(JSONObject("""{"rainbow":false}""")).colorSource,
        )
        assertEquals(
            MusicColorSource.RAINBOW,
            MusicSettings.fromJson(JSONObject("""{"rainbow":true}""")).colorSource,
        )
        assertEquals(MusicColorSource.RAINBOW, MusicSettings.fromJson(JSONObject("{}")).colorSource)
        val album = MusicSettings(colorSource = MusicColorSource.ALBUM)
        val back = MusicSettings.fromJson(JSONObject(album.toPrefsJson().toString()))
        assertEquals(MusicColorSource.ALBUM, back.colorSource)
        // A garbage value falls back to rainbow rather than to something surprising.
        assertEquals(
            MusicColorSource.RAINBOW,
            MusicSettings.fromJson(JSONObject("""{"colorSource":"disco"}""")).colorSource,
        )
        assertEquals(com.hilight.core.MusicStyles.COLOR_PALETTE, MusicColorSource.ALBUM.mode())
        assertEquals(com.hilight.core.MusicStyles.COLOR_SINGLE, MusicColorSource.SINGLE.mode())
        assertEquals(com.hilight.core.MusicStyles.COLOR_RAINBOW, MusicColorSource.RAINBOW.mode())
    }

    @Test
    fun `shuffle defaults to off with only the non flashing styles in the bag`() {
        val d = MusicSettings()
        assertFalse(d.shuffle)
        assertEquals(setOf(MusicStyle.SPECTRUM, MusicStyle.CHASE, MusicStyle.RIPPLE), d.shuffleStyles)
        assertEquals(8_000L, d.shuffleDwellMs())
        assertFalse(d.shuffleStyles.any { it.flashes })
        assertFalse(d.mayFlash())
        // Opting a flashing style into the bag brings the photosensitivity note back.
        assertTrue(d.copy(shuffle = true, shuffleStyles = setOf(MusicStyle.BURST)).mayFlash())
        assertFalse(d.copy(shuffle = false, shuffleStyles = setOf(MusicStyle.BURST)).mayFlash())
    }

    @Test
    fun `shuffle settings are bounded and an empty or unknown bag falls back to the default`() {
        val back = MusicSettings.fromJson(
            JSONObject("""{"shuffle":true,"shuffleStyles":["strobe","laser"],"shuffleDwellSec":1}""")
        )
        assertTrue(back.shuffle)
        assertEquals(DEFAULT_SHUFFLE_STYLES, back.shuffleStyles)
        assertEquals(MusicLimits.SHUFFLE_DWELL_MIN_S, back.shuffleDwellSec)
        assertEquals(
            MusicLimits.SHUFFLE_DWELL_MAX_S,
            MusicSettings.fromJson(JSONObject("""{"shuffleDwellSec":99999}""")).shuffleDwellSec,
        )
        assertEquals(DEFAULT_SHUFFLE_STYLES, MusicSettings.fromJson(JSONObject("""{"shuffleStyles":[]}""")).shuffleStyles)
        val mixed = MusicSettings.fromJson(JSONObject("""{"shuffleStyles":["burst","nope","spectrum"]}"""))
        assertEquals(setOf(MusicStyle.BURST, MusicStyle.SPECTRUM), mixed.shuffleStyles)
        // Keys come out in declaration order, whatever order they were stored in.
        assertEquals(listOf("spectrum", "burst"), mixed.shuffleKeys())
    }

    @Test
    fun `renderer document carries the music look, cap and our package`() {
        val music = MusicSettings(maxBrightness = 0.05f, longSession = true)
        val doc = JSONObject(
            Bridge.stateJson(
                enabled = true, priority = 0, ambient = Ambient(), alert = null,
                ambientTimeoutMs = music.sessionMs().toInt(), arm = true,
                ambientOverride = music.rendererJson(), selfPackage = "com.hilight.studio",
            )
        )
        val amb = doc.getJSONObject("ambient")
        assertEquals("music", amb.getString("mode"))
        assertEquals(MusicLimits.BRIGHTNESS_MIN.toDouble(), amb.getDouble("brightness"), 1e-6)
        assertTrue(amb.getBoolean("longSession"))
        assertEquals("com.hilight.studio", doc.getString("selfPackage"))
        assertEquals(60 * 60_000, doc.getInt("ambientTimeoutMs"))
    }

    @Test
    fun `ordinary documents are unchanged by the music fields`() {
        val doc = JSONObject(
            Bridge.stateJson(
                enabled = true, priority = 0, ambient = Ambient(pattern = Pattern.SOLID), alert = null,
            )
        )
        assertEquals("solid", doc.getJSONObject("ambient").getString("mode"))
        assertFalse(doc.has("selfPackage"))
    }

    @Test
    fun `music endpoint parsing rejects missing or weak values`() {
        assertNull(Bridge.parseMusicEndpoint("{}"))
        assertNull(Bridge.parseMusicEndpoint("""{"musicPort":0,"musicToken":"0123456789abcdef"}"""))
        assertNull(Bridge.parseMusicEndpoint("""{"musicPort":4000,"musicToken":"short"}"""))
        assertNull(Bridge.parseMusicEndpoint("not json"))
        val ok = Bridge.parseMusicEndpoint(
            """{"musicPort":40123,"musicToken":"0123456789abcdef0123","rendererInstanceId":"adb-1"}"""
        )!!
        assertEquals(40123, ok.port)
        assertEquals("adb-1", ok.rendererInstanceId)
    }

    @Test
    fun `demo preview animates every style without touching hardware`() {
        MusicStyle.entries.forEach { style ->
            val preview = MusicPreview()
            val settings = MusicSettings(style = style)
            var lit = false
            for (t in 0L..2_000L step 33L) {
                val f = preview.frame(t, settings)
                assertEquals(LED_COUNT, f.size)
                if (f.any { (it and 0xFFFFFF) != 0 }) lit = true
            }
            assertTrue("$style never lit in the demo", lit)
        }
    }

    @Test
    fun `launch activity trampoline is skipped when already in an activity with mic permission`() {
        assertFalse(
            needsMusicLaunchActivity(
                fromActivity = true,
                hasRecordAudioPermission = true,
                requestProjection = false,
                settings = MusicSettings(source = MusicSource.MIC),
            )
        )
        assertFalse(
            needsMusicLaunchActivity(
                fromActivity = true,
                hasRecordAudioPermission = true,
                requestProjection = false,
                settings = MusicSettings(source = MusicSource.PHONE, preferPlaybackCapture = false),
            )
        )
        assertTrue(
            needsMusicLaunchActivity(
                fromActivity = false,
                hasRecordAudioPermission = true,
                requestProjection = false,
                settings = MusicSettings(source = MusicSource.MIC),
            )
        )
        assertTrue(
            needsMusicLaunchActivity(
                fromActivity = true,
                hasRecordAudioPermission = false,
                requestProjection = false,
                settings = MusicSettings(source = MusicSource.MIC),
            )
        )
        assertTrue(
            needsMusicLaunchActivity(
                fromActivity = true,
                hasRecordAudioPermission = true,
                requestProjection = true,
                settings = MusicSettings(source = MusicSource.PHONE),
            )
        )
        assertTrue(
            needsMusicLaunchActivity(
                fromActivity = true,
                hasRecordAudioPermission = true,
                requestProjection = false,
                settings = MusicSettings(source = MusicSource.PHONE, preferPlaybackCapture = true),
            )
        )
    }
}
