package com.hilight.studio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.android.awaitFrame
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Music Mode: drive the ring from room audio or the phone's own playback. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MusicScreen(store: Store, onOpenSetup: () -> Unit = {}) {
    val context = LocalContext.current
    val settings by store.music.collectAsStateWithLifecycle()
    val active by store.musicActive.collectAsStateWithLifecycle()
    val live by store.musicLive.collectAsStateWithLifecycle()
    val lastStop by store.musicLastStop.collectAsStateWithLifecycle()
    val blocked by store.musicBlocked.collectAsStateWithLifecycle()
    val status by store.status.collectAsStateWithLifecycle()
    val activeTransport by store.activeTransport.collectAsStateWithLifecycle()
    val selectedTransport by store.transport.collectAsStateWithLifecycle()
    val shizukuStoppedNotice by store.shizuku.stoppedNotice.collectAsStateWithLifecycle()
    val connected = store.isRendererConnectedForUi(status)
    val shizukuStopped = !connected && shizukuStoppedNotice && selectedTransport != Transport.ADB
    fun update(block: (MusicSettings) -> MusicSettings) = store.setMusic(block(settings))

    // ---------------------------------------------------------------- hero + switch
    PixelCard(tone = 0) {
        MusicRing(active = active, live = live, settings = settings)
        PixelToggleRow(
            title = stringResource(R.string.music_title),
            subtitle = when {
                active && settings.alwaysOn && live.idle -> stringResource(R.string.music_status_idle)
                active && settings.alwaysOn -> stringResource(
                    R.string.music_status_live_always_on,
                    stringResource(live.feed.labelRes),
                    if (live.bpm > 0) stringResource(R.string.music_bpm, live.bpm) else "—",
                    live.fps,
                )
                active -> stringResource(
                    R.string.music_status_live,
                    stringResource(live.feed.labelRes),
                    if (live.bpm > 0) stringResource(R.string.music_bpm, live.bpm) else "—",
                    live.fps,
                    formatDuration(live.remainingMs.coerceAtLeast(0L).toInt()),
                )
                lastStop != null -> stringResource(
                    R.string.music_status_stopped, stringResource(lastStop!!.labelRes),
                )
                else -> stringResource(R.string.music_status_off)
            },
            checked = active,
            onChange = { on ->
                if (on) store.requestMusicStart(context) else store.stopMusic(MusicStopReason.USER)
            },
        )
        if (active) {
            Caption(
                stringResource(
                    R.string.music_link_line,
                    stringResource(activeTransport.labelRes),
                    live.link,
                )
            )
        }
        if (!connected) {
            Caption(
                stringResource(
                    if (shizukuStopped) R.string.shizuku_error_stopped else R.string.music_no_renderer
                )
            )
            TextButton(onClick = {
                if (shizukuStopped) store.reconnectShizuku()
                onOpenSetup()
            }) {
                ButtonLabel(
                    stringResource(
                        if (shizukuStopped) R.string.shizuku_reconnect else R.string.live_status_open_setup
                    )
                )
            }
        } else if (activeTransport == Transport.ADB || activeTransport == Transport.ROOT) {
            Caption(stringResource(R.string.music_adb_note))
        }
        blocked?.let { Caption(stringResource(R.string.music_blocked, stringResource(it.shortRes))) }
        if (active && live.linkOk.not() && live.link == MusicLink.Result.NO_ENDPOINT.code) {
            Caption(stringResource(R.string.music_no_stream))
        }
        if (active && live.visualizerSilent) {
            Caption(stringResource(R.string.music_visualizer_silent))
            TextButton(onClick = { store.requestMusicStart(context, requestProjection = true) }) {
                ButtonLabel(stringResource(R.string.music_grant_capture))
            }
        }
        if (active && live.playbackBlocked) {
            Caption(stringResource(R.string.music_playback_blocked))
            if (settings.preferPlaybackCapture) {
                TextButton(onClick = { store.setPreferPlaybackCapture(false) }) {
                    ButtonLabel(stringResource(R.string.music_use_visualizer))
                }
            }
        }
        if (active && live.micBlocked) Caption(stringResource(R.string.music_mic_blocked))
        if (active && live.thermalDimmed) Caption(stringResource(R.string.music_thermal_dimmed))
    }

    // ---------------------------------------------------------------- source
    PixelCard {
        SectionTitle(stringResource(R.string.music_source))
        SegmentedSelector(
            options = MusicSource.entries,
            selected = settings.source,
            label = { stringResource(it.labelRes) },
            onSelect = { s -> update { it.copy(source = s) } },
        )
        Caption(
            stringResource(
                when (settings.source) {
                    MusicSource.MIC -> R.string.music_source_mic_caption
                    MusicSource.PHONE -> R.string.music_source_phone_caption
                    MusicSource.BOTH -> R.string.music_source_both_caption
                }
            )
        )
        if (settings.source != MusicSource.MIC) {
            ToggleRow(
                stringResource(R.string.music_prefer_capture),
                settings.preferPlaybackCapture,
            ) { v -> update { it.copy(preferPlaybackCapture = v) } }
            Caption(stringResource(R.string.music_prefer_capture_caption))
        }
    }

    // ---------------------------------------------------------------- style
    PixelCard {
        SectionTitle(stringResource(R.string.music_style))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MusicStyle.entries.forEach { s ->
                FilterChip(
                    selected = settings.style == s,
                    onClick = { update { it.copy(style = s) } },
                    label = { Text(stringResource(s.labelRes)) },
                )
            }
        }
        Caption(stringResource(settings.style.captionRes))
        if (settings.mayFlash()) {
            Caption(
                stringResource(
                    if (settings.shuffle) R.string.music_photosensitive_shuffle else R.string.music_photosensitive,
                )
            )
        }
    }

    // ---------------------------------------------------------------- colours
    PixelCard {
        SectionTitle(stringResource(R.string.music_colors))
        SegmentedSelector(
            options = MusicColorSource.entries,
            selected = settings.colorSource,
            label = { stringResource(it.labelRes) },
            onSelect = { c -> update { it.copy(colorSource = c) } },
        )
        when (settings.colorSource) {
            MusicColorSource.RAINBOW -> Unit
            MusicColorSource.SINGLE ->
                ColorPicker(settings.color, onColor = { c -> update { it.copy(color = c) } })
            MusicColorSource.ALBUM -> {
                Caption(stringResource(R.string.music_color_album_caption))
                val access = MusicMedia.hasAccess(context)
                if (!access || (active && !live.mediaAccess)) {
                    Caption(stringResource(R.string.music_album_no_access))
                    TextButton(onClick = onOpenSetup) {
                        ButtonLabel(stringResource(R.string.music_album_open_setup))
                    }
                } else if (active && live.albumColors.isNotEmpty()) {
                    Caption(stringResource(R.string.music_album_now))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        live.albumColors.forEach { c ->
                            Canvas(Modifier.size(28.dp)) { drawCircle(Color(c or 0xFF000000.toInt())) }
                        }
                    }
                } else if (active) {
                    Caption(stringResource(R.string.music_album_none))
                }
            }
        }
    }

    // ---------------------------------------------------------------- shuffle
    PixelCard {
        SectionTitle(stringResource(R.string.music_shuffle))
        ToggleRow(stringResource(R.string.music_shuffle), settings.shuffle) { v ->
            update { it.copy(shuffle = v) }
        }
        Caption(stringResource(R.string.music_shuffle_caption))
        if (settings.shuffle) {
            Caption(stringResource(R.string.music_shuffle_bag))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MusicStyle.entries.forEach { s ->
                    val inBag = s in settings.shuffleStyles
                    FilterChip(
                        selected = inBag,
                        onClick = {
                            // The bag is never allowed to go empty.
                            val next = if (inBag) settings.shuffleStyles - s else settings.shuffleStyles + s
                            if (next.isNotEmpty()) update { it.copy(shuffleStyles = next) }
                        },
                        label = { Text(stringResource(s.labelRes)) },
                    )
                }
            }
            PixelSlider(
                label = stringResource(R.string.music_shuffle_dwell),
                value = settings.shuffleDwellSec.toFloat(),
                range = MusicLimits.SHUFFLE_DWELL_MIN_S.toFloat()..MusicLimits.SHUFFLE_DWELL_MAX_S.toFloat(),
                onChange = { v -> update { it.copy(shuffleDwellSec = v.toInt()) } },
                format = { "${it.toInt()} s" },
            )
            if (active && live.style.isNotEmpty()) {
                Caption(
                    stringResource(
                        R.string.music_shuffle_now, stringResource(MusicStyle.of(live.style).labelRes),
                    )
                )
            }
        }
    }

    // ---------------------------------------------------------------- response
    PixelCard {
        SectionTitle(stringResource(R.string.music_response))
        PixelSlider(
            label = stringResource(R.string.music_sensitivity),
            value = settings.sensitivity,
            range = 0f..1f,
            onChange = { v -> update { it.copy(sensitivity = v) } },
            format = { "${(it * 100).toInt()}%" },
        )
        PixelSlider(
            label = stringResource(R.string.music_smoothing),
            value = settings.smoothing,
            range = 0f..1f,
            onChange = { v -> update { it.copy(smoothing = v) } },
            format = { "${(it * 100).toInt()}%" },
        )
        Caption(stringResource(R.string.music_autogain_caption))
        if (active) LevelBars(live.levels)
    }

    // ---------------------------------------------------------------- safety
    PixelCard {
        SectionTitle(stringResource(R.string.music_safety))
        if (settings.alwaysOn) {
            PixelSlider(
                label = stringResource(R.string.music_max_brightness),
                value = settings.clampedAlwaysOnBrightness(),
                range = MusicLimits.BRIGHTNESS_MIN..MusicLimits.ALWAYS_ON_BRIGHTNESS_MAX,
                onChange = { v -> update { it.copy(alwaysOnBrightness = v) } },
                format = { "${(it * 100).toInt()}%" },
            )
            Caption(stringResource(R.string.music_always_on_brightness_note))
        } else {
            PixelSlider(
                label = stringResource(R.string.music_max_brightness),
                value = settings.maxBrightness,
                range = MusicLimits.BRIGHTNESS_MIN..1f,
                onChange = { v -> update { it.copy(maxBrightness = v) } },
                format = { "${(it * 100).toInt()}%" },
            )
        }
        var askingAlwaysOn by remember { mutableStateOf(false) }
        ToggleRow(stringResource(R.string.music_always_on), settings.alwaysOn) { wanted ->
            if (wanted) askingAlwaysOn = true else update { it.copy(alwaysOn = false) }
        }
        if (settings.alwaysOn) {
            Caption(stringResource(R.string.music_always_on_caption))
        }
        ToggleRow(stringResource(R.string.music_silence_stop), settings.silenceStop) { wanted ->
            update { it.withSilenceStop(wanted) }
        }
        if (settings.silenceStop) {
            PixelSlider(
                label = stringResource(R.string.music_silence_stop_delay),
                value = settings.silenceStopSec.toFloat(),
                range = MusicLimits.SILENCE_MIN_S.toFloat()..MusicLimits.SILENCE_MAX_S.toFloat(),
                onChange = { v -> update { it.copy(silenceStopSec = v.toInt()) } },
                format = { "${it.toInt()} s" },
            )
        } else {
            Caption(stringResource(R.string.music_silence_stop_off_caption))
        }
        if (!settings.alwaysOn) {
            ToggleRow(stringResource(R.string.music_long_session), settings.longSession) { wanted ->
                update { it.copy(longSession = wanted) }
            }
            if (settings.longSession) {
                PixelSlider(
                    label = stringResource(R.string.music_long_session_minutes),
                    value = settings.longSessionMinutes.toFloat(),
                    range = MusicLimits.LONG_SESSION_MIN_MIN.toFloat()..MusicLimits.LONG_SESSION_MAX_MIN.toFloat(),
                    onChange = { v -> update { it.copy(longSessionMinutes = v.toInt()) } },
                    format = { "${it.toInt()} min" },
                )
            }
            Caption(
                if (settings.longSession) {
                    stringResource(R.string.music_session_long_caption, settings.longSessionMinutes)
                } else {
                    stringResource(R.string.music_session_short_caption)
                }
            )
        }
        if (askingAlwaysOn) {
            AlertDialog(
                onDismissRequest = { askingAlwaysOn = false },
                shape = MaterialTheme.shapes.extraLarge,
                title = { Text(stringResource(R.string.music_always_on_warn_title)) },
                text = {
                    Text(
                        stringResource(R.string.music_always_on_warn_body),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            askingAlwaysOn = false
                            update { it.enableAlwaysOn() }
                        },
                    ) { ButtonLabel(stringResource(R.string.music_always_on_warn_confirm)) }
                },
                dismissButton = {
                    TextButton(onClick = { askingAlwaysOn = false }) {
                        ButtonLabel(stringResource(R.string.common_cancel))
                    }
                },
            )
        }
    }
}

/** Eight dots around a ring, like the HiLight array: live frames while running, else a demo. */
@Composable
private fun MusicRing(active: Boolean, live: MusicLive, settings: MusicSettings) {
    val preview = remember { MusicPreview() }
    var t by remember { mutableLongStateOf(0L) }
    LaunchedEffect(active) {
        if (active) return@LaunchedEffect
        val start = System.nanoTime()
        while (true) {
            awaitFrame()
            t = (System.nanoTime() - start) / 1_000_000L
        }
    }
    val frame: List<Int> = if (active) {
        val cap = settings.effectiveBrightness(if (live.thermalDimmed) 0.5f else 1f).toDouble()
        live.frame.map { Renderer.scale(it, cap) }
    } else {
        preview.frame(t, settings).toList()
    }
    val outline = MaterialTheme.colorScheme.outlineVariant
    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(170.dp)) {
            val r = min(size.width, size.height) / 2f - 22.dp.toPx()
            val c = Offset(size.width / 2f, size.height / 2f)
            drawCircle(outline, radius = r, center = c, style = Stroke(width = 2.dp.toPx()))
            val n = frame.size.coerceAtLeast(1)
            for (i in 0 until n) {
                // LED 0 at the top, clockwise, matching how the renderer indexes the ring.
                val a = Math.toRadians(-90.0 + i * 360.0 / n)
                val p = Offset(c.x + (r * cos(a)).toFloat(), c.y + (r * sin(a)).toFloat())
                val color = Color(frame[i] or 0xFF000000.toInt())
                drawCircle(color.copy(alpha = 0.35f), radius = 18.dp.toPx(), center = p)
                drawCircle(color, radius = 11.dp.toPx(), center = p)
                drawCircle(outline, radius = 11.dp.toPx(), center = p, style = Stroke(1.dp.toPx()))
            }
        }
        if (!active) Caption(stringResource(R.string.music_demo))
    }
}

@Composable
private fun LevelBars(levels: List<Float>) {
    val bar = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(Modifier.fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        levels.forEach { v ->
            Canvas(Modifier.weight(1f).height(56.dp)) {
                drawRect(track)
                val h = size.height * v.coerceIn(0f, 1f)
                drawRect(bar, topLeft = Offset(0f, size.height - h), size = size.copy(height = h))
            }
        }
    }
}
