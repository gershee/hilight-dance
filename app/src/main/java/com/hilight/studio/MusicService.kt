package com.hilight.studio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.hilight.core.MusicAnalyzer
import com.hilight.core.MusicShuffle
import com.hilight.core.MusicStyles

/**
 * Music Mode: captures audio in the normal app process (which holds RECORD_AUDIO), analyses it and
 * streams ready-made frames to the privileged renderer at no more than 30 Hz.
 *
 * Runs as a microphone foreground service (plus mediaProjection when the user granted phone-audio
 * capture). It is never restarted by the system on its own (START_NOT_STICKY): a restart from the
 * background would capture audio without the user having asked.
 *
 * Every way out — user stop, tile, silence, session cap, no renderer, a failed input, or this
 * service being destroyed — goes through [Store.stopMusic], which switches the renderer document
 * away from music. The renderer then closes the window and runs its three-pass black cleanup; if
 * this process dies outright, the renderer stops receiving frames and does the same after
 * Engine.MUSIC_STALE_MS.
 */
class MusicService : Service() {

    private val store by lazy { Store.get(this) }
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var stopping = false
    private var loop: Thread? = null

    // Owned by the loop thread after start; created/destroyed only there (or after it is joined).
    private var mic: MusicCapture? = null
    private var phone: MusicCapture? = null
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var configuredSource: MusicSource? = null
    private var configuredPreferPlayback = false
    @Volatile private var visualizerFailed = false

    private val trackState = MusicTrackState()
    private var media: MusicMedia? = null

    private var powerManager: PowerManager? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    @Volatile private var thermalDimmed = false

    private val recovery = MusicInputRecovery()
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val knownSinkIds = mutableSetOf<Int>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            store.stopMusic(MusicStopReason.USER)
            stopSelf()
            return START_NOT_STICKY
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AppLog.w(TAG, "start refused: RECORD_AUDIO not granted")
            store.stopMusic(MusicStopReason.NO_PERMISSION)
            stopSelf()
            return START_NOT_STICKY
        }
        val projectionCode = runCatching { intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0 }.getOrDefault(0)
        val projectionData: Intent? = runCatching {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        }.getOrNull()
        val withProjection = projectionData != null && projectionCode == android.app.Activity.RESULT_OK
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            (if (withProjection || projection != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        try {
            startForeground(NOTIFICATION_ID, notification(), type)
        } catch (t: Throwable) {
            // ForegroundServiceStartNotAllowedException / SecurityException: started from the
            // background without a visible activity. MusicLaunchActivity exists to avoid this.
            AppLog.w(TAG, "startForeground failed", t)
            runCatching { store.stopMusic(MusicStopReason.CAPTURE_FAILED) }
            stopSelf()
            return START_NOT_STICKY
        }
        if (withProjection) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = if (mpm != null) {
                runCatching { mpm.getMediaProjection(projectionCode, projectionData) }
                    .onFailure { AppLog.w(TAG, "getMediaProjection failed", it) }
                    .getOrNull()
            } else null
            if (p != null) {
                runCatching { projection?.stop() }
                runCatching {
                    p.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() {
                            AppLog.i(TAG, "media projection stopped by the system or user")
                            projection = null
                            configuredSource = null
                            runCatching {
                                startForeground(
                                    NOTIFICATION_ID,
                                    notification(),
                                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                                )
                            }.onFailure {
                                AppLog.w(TAG, "could not drop mediaProjection foreground service type", it)
                            }
                        }
                    }, main)
                }.onFailure { AppLog.w(TAG, "registerCallback failed", it) }
                projection = p
                // Force the loop to rebuild the phone input around the new projection.
                configuredSource = null
                AppLog.i(TAG, "media projection granted for playback capture")
            }
        }
        if (media == null) {
            // Only while a session runs: track changes and artwork colours, never stored.
            runCatching { media = MusicMedia(this, trackState).also { it.start() } }
                .onFailure { AppLog.w(TAG, "could not start MusicMedia", it) }
        }
        if (registerThermalGuard()) {
            // Device already SEVERE or worse before loop starts.
            return START_NOT_STICKY
        }
        registerAudioDeviceCallback()
        if (loop == null) {
            stopping = false
            runCatching {
                loop = Thread(::runLoop, "hilight-music").also { it.start() }
            }.onFailure {
                AppLog.w(TAG, "could not start music thread", it)
                runCatching { store.stopMusic(MusicStopReason.CAPTURE_FAILED) }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.w(TAG, "foreground service timeout (startId=$startId type=$fgsType); stopping cleanly")
        runCatching { stop(MusicStopReason.SERVICE_GONE) }
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        stopping = true
        runCatching { unregisterThermalGuard() }
        runCatching { unregisterAudioDeviceCallback() }
        runCatching { loop?.interrupt() }
        runCatching { loop?.join(1_000) }
        loop = null
        runCatching { media?.stop() }
        media = null
        runCatching { releaseInputs() }
        projection?.let { p -> runCatching { p.stop() } }
        projection = null
        runCatching { store.closeMusicLinkAfterServiceStop() }
        runCatching { store.onMusicServiceGone() }
        AppLog.i(TAG, "service destroyed")
        super.onDestroy()
    }

    private fun releaseInputs() {
        mic?.stop()
        mic = null
        phone?.stop()
        phone = null
        configuredSource = null
    }

    // ------------------------------------------------------------------ loop

    private fun runLoop() {
        val styles = MusicStyles()
        val t0 = SystemClock.elapsedRealtime()
        var started = false
        var frames = 0
        var okFrames = 0
        var lastLogMs = t0
        var lastPublishMs = 0L
        val silenceTracker = MusicSilenceTracker()
        var noRendererSinceMs = -1L
        var lastStyle: String? = null
        val shuffle = MusicShuffle(java.util.Random())
        var wasShuffling = false
        var current: MusicCapture? = null
        var fpsWindowStart = t0
        var fpsCount = 0
        var fps = 0
        var lastResult = MusicLink.Result.INACTIVE
        val audio = getSystemService(AudioManager::class.java)
        var rebuildAllPending = false
        var visualizerWatchdogTrips = 0
        var prevFrameStart = t0
        var staleDataLogged = false
        var phoneGatedLogged = false

        try {
            while (!stopping) {
                val frameStart = SystemClock.elapsedRealtime()
                val loopDtMs = (frameStart - prevFrameStart).coerceIn(1L, 500L)
                prevFrameStart = frameStart
                val settings = store.music.value

                if (configuredSource != settings.source ||
                    configuredPreferPlayback != settings.preferPlaybackCapture ||
                    rebuildAllPending
                ) {
                    val forceAll = rebuildAllPending
                    rebuildAllPending = false
                    if (configuredPreferPlayback && !settings.preferPlaybackCapture) {
                        visualizerFailed = false
                    }
                    var configured = configureInputs(settings, rebuildAll = forceAll)
                    if (!configured && started && !stopping) {
                        // Audio HAL route transitions can briefly fail capture open; retry once.
                        Thread.sleep(500L)
                        if (!stopping) {
                            configured = configureInputs(settings, rebuildAll = true)
                        }
                    }
                    if (!configured) {
                        stop(MusicStopReason.CAPTURE_FAILED)
                        break
                    }
                    current = null
                    staleDataLogged = false
                }
                if (!started) {
                    started = true
                    main.post { if (!stopping) store.onMusicServiceStarted() }
                }

                val activeMedia = audio?.isMusicActive == true
                val deadMic = mic?.isAlive == false
                val deadPhone = phone?.isAlive == false
                val currentForWatchdog = current ?: phone ?: mic
                val rebuildReason = recovery.pollRebuild(
                    nowMs = frameStart,
                    isMusicActive = activeMedia,
                    anyInputDead = deadMic || deadPhone,
                    currentLastSignalMs = currentForWatchdog?.lastSignalMs ?: 0L,
                    currentStartedMs = currentForWatchdog?.startedMs ?: 0L,
                    hasCurrentInput = currentForWatchdog != null,
                )
                if (rebuildReason != null) {
                    if (rebuildReason == InputRebuildReason.SILENT_WATCHDOG &&
                        phone is VisualizerCapture && projection != null && !visualizerFailed
                    ) {
                        AppLog.i(TAG, "input recovery (${rebuildReason.logName}): switching visualizer to playback capture")
                        visualizerFailed = true
                    } else {
                        if (rebuildReason == InputRebuildReason.SILENT_WATCHDOG && phone is VisualizerCapture) {
                            visualizerWatchdogTrips++
                        } else if (rebuildReason == InputRebuildReason.ROUTE_CHANGE) {
                            visualizerWatchdogTrips = 0
                        }
                        AppLog.i(
                            TAG,
                            "input recovery (${rebuildReason.logName}): rebuilding inputs " +
                                "(feed=${currentForWatchdog?.feed}, micDead=$deadMic, phoneDead=$deadPhone)",
                        )
                    }
                    rebuildAllPending = true
                    configuredSource = null
                    continue
                }

                val vis = phone as? VisualizerCapture
                if (vis != null && vis.lastSignalMs > 0L) {
                    visualizerWatchdogTrips = 0
                }
                val visualizerSilent = vis != null && activeMedia &&
                    (frameStart - maxOf(vis.lastSignalMs, vis.startedMs) > VISUALIZER_SILENT_MS ||
                        (vis.lastSignalMs == 0L && visualizerWatchdogTrips > 0))
                val micInput = mic
                val micBlocked = micInput != null &&
                    frameStart - maxOf(micInput.lastSignalMs, micInput.startedMs) > MIC_ZERO_MS

                listOfNotNull(mic, phone).forEach {
                    it.pollMaintenance()
                    it.analyzer.setSensitivity(settings.sensitivity.toDouble())
                    it.analyzer.setSmoothing(settings.smoothing.toDouble())
                }
                var anyStale = false
                listOfNotNull(mic, phone).forEach { cap ->
                    if (recovery.isDataStale(frameStart, cap.isAlive, cap.lastDataMs, cap.startedMs)) {
                        cap.analyzer.pushSilence(loopDtMs)
                        anyStale = true
                    }
                }
                if (anyStale) {
                    if (!staleDataLogged) {
                        staleDataLogged = true
                        AppLog.i(
                            TAG,
                            "capture data stale (>${MusicInputRecovery.ANALYZER_STALE_MS}ms); " +
                                "decaying analyzer to silence",
                        )
                    }
                } else {
                    staleDataLogged = false
                }

                val phoneInactiveSilent = phone != null &&
                    recovery.isPhoneInactiveSilent(frameStart, audio?.isMusicActive)
                if (phoneInactiveSilent) {
                    if (!phoneGatedLogged) {
                        phoneGatedLogged = true
                        phone?.analyzer?.reset()
                        AppLog.i(
                            TAG,
                            "phone audio inactive (>=${MusicInputRecovery.PHONE_INACTIVE_SILENCE_MS}ms); " +
                                "gating phone input to silence",
                        )
                    }
                } else {
                    phoneGatedLogged = false
                }

                current = pickInput(settings.source, current, phoneGatedSilent = phoneInactiveSilent)
                val snap = if (phoneInactiveSilent && current === phone) {
                    MusicAnalyzer.Snapshot.silence()
                } else {
                    current?.analyzer?.snapshot() ?: MusicAnalyzer.Snapshot.silence()
                }

                val now = SystemClock.elapsedRealtime()
                val cur = current
                val playbackBlocked = cur?.feed == MusicFeed.PLAYBACK_CAPTURE &&
                    audio?.isMusicActive == true &&
                    now - maxOf(cur.lastSignalMs, cur.startedMs) >= PLAYBACK_BLOCKED_MS
                val track = trackState.view()
                val styleKey = if (settings.shuffle) {
                    shuffle.configure(settings.shuffleKeys(), settings.shuffleDwellMs())
                    shuffle.update(now - t0, snap, track.serial).also { wasShuffling = true }
                } else {
                    if (wasShuffling) {
                        shuffle.reset()
                        wasShuffling = false
                    }
                    settings.style.key
                }
                if (lastStyle != styleKey) {
                    styles.reset()
                    lastStyle = styleKey
                    AppLog.i(TAG, "style -> $styleKey" + if (settings.shuffle) " (${shuffle.lastReason()})" else "")
                }
                styles.setPalette(track.palette)
                val frame = styles.frame(
                    styleKey, snap, now - t0, LED_COUNT, settings.colorSource.mode(), settings.color,
                )
                lastResult = store.pushMusicFrame(frame)
                frames++
                fpsCount++
                if (lastResult.ok) okFrames++
                if (now - fpsWindowStart >= 1000) {
                    fps = fpsCount
                    fpsCount = 0
                    fpsWindowStart = now
                }

                // --- stop conditions -------------------------------------------------------
                val isSilent = snap.silent || current == null
                if (silenceTracker.shouldStop(now, isSilent, settings)) {
                    AppLog.i(TAG, "silent for ${silenceTracker.silentDurationMs(now) / 1000}s, stopping")
                    stop(MusicStopReason.SILENCE)
                    break
                }
                val remainingMs = store.musicRemainingMs()
                if (!settings.alwaysOn && store.musicActive.value && remainingMs <= 0) {
                    AppLog.i(TAG, "session cap reached, stopping")
                    stop(MusicStopReason.SESSION_CAP)
                    break
                }
                if (!lastResult.ok && lastResult != MusicLink.Result.INACTIVE) {
                    if (noRendererSinceMs < 0) noRendererSinceMs = now
                    if (now - noRendererSinceMs >= MusicLimits.NO_RENDERER_STOP_MS) {
                        AppLog.w(TAG, "no renderer accepted frames for 15 s (${lastResult.code}), stopping")
                        stop(MusicStopReason.NO_RENDERER)
                        break
                    }
                } else {
                    noRendererSinceMs = -1
                }

                // --- publish + log ---------------------------------------------------------
                if (now - lastPublishMs >= PUBLISH_MS) {
                    lastPublishMs = now
                    store.updateMusicLive(
                        MusicLive(
                            feed = current?.feed ?: MusicFeed.NONE,
                            levels = snap.levels.map { it.toFloat() },
                            frame = frame.toList(),
                            bpm = if (snap.beatCount >= 3) snap.bpm.toInt() else 0,
                            silent = snap.silent,
                            fps = fps,
                            linkOk = lastResult.ok,
                            link = lastResult.code,
                            remainingMs = store.musicRemainingMs(),
                            visualizerSilent = visualizerSilent,
                            playbackBlocked = playbackBlocked,
                            micBlocked = micBlocked,
                            style = styleKey,
                            albumColors = track.palette?.toList().orEmpty(),
                            mediaAccess = track.access,
                            thermalDimmed = thermalDimmed,
                        )
                    )
                }
                if (now - lastLogMs >= LOG_MS) {
                    lastLogMs = now
                    val remStr = if (settings.alwaysOn) "always-on" else "${store.musicRemainingMs() / 1000}s"
                    val silenceStr = if (settings.silenceStop) "${settings.silenceStopSec}s" else "off"
                    AppLog.i(
                        TAG,
                        "fps=$fps feed=${current?.feed} link=${lastResult.code} ok=$okFrames/$frames " +
                            "style=$styleKey art=${track.palette?.size ?: 0} track=${track.serial} " +
                            "silent=${snap.silent} silenceStop=$silenceStr bpm=${snap.bpm.toInt()} beats=${snap.beatCount} " +
                            "rms=${"%.4f".format(snap.loudness)} levels=" +
                            snap.levels.joinToString(",") { "%.2f".format(it) } +
                            " visSilent=$visualizerSilent micZeros=$micBlocked " +
                            "playbackBlocked=$playbackBlocked thermalDim=$thermalDimmed " +
                            "remaining=$remStr",
                    )
                }

                val spent = SystemClock.elapsedRealtime() - frameStart
                val periodMs = musicFramePeriodMs(isSilent, frame)
                val sleep = periodMs - spent
                if (sleep > 0) Thread.sleep(sleep)
            }
        } catch (_: InterruptedException) {
            // shutting down
        } catch (t: Throwable) {
            AppLog.w(TAG, "music loop failed", t)
            runCatching { stop(MusicStopReason.CAPTURE_FAILED) }
        } finally {
            AppLog.i(TAG, "loop ended after $frames frames ($okFrames delivered, last ${lastResult.code})")
        }
    }

    /** (Re)builds the inputs for [settings]. Returns false only when nothing at all could start. */
    private fun configureInputs(settings: MusicSettings, rebuildAll: Boolean = false): Boolean {
        val wantMic = settings.source != MusicSource.PHONE
        val wantPhone = settings.source != MusicSource.MIC
        if (!wantMic || rebuildAll || mic?.isAlive == false) {
            mic?.stop()
            mic = null
        }
        if (wantMic && mic == null) {
            mic = PcmCapture.mic(this).takeIf { it.start() }
            if (mic == null) AppLog.w(TAG, "microphone input could not start")
        }
        phone?.stop()
        phone = null
        if (wantPhone) {
            val p = projection
            val usePlayback = p != null && (settings.preferPlaybackCapture || visualizerFailed)
            if (usePlayback) {
                phone = PcmCapture.playback(this, p).takeIf { it.start() }
                if (phone == null) AppLog.w(TAG, "playback capture could not start")
            }
            if (phone == null) {
                phone = VisualizerCapture(this).takeIf { it.start() }
                if (phone == null) {
                    visualizerFailed = true
                    AppLog.w(TAG, "visualizer could not start" +
                        if (p == null) "; grant phone-audio capture to use playback capture" else "")
                    if (p != null) {
                        phone = PcmCapture.playback(this, p).takeIf { it.start() }
                    }
                }
            }
        }
        configuredSource = settings.source
        configuredPreferPlayback = settings.preferPlaybackCapture
        AppLog.i(TAG, "inputs: mic=${mic?.feed} phone=${phone?.feed} (source ${settings.source.key})")
        return mic != null || phone != null
    }

    /**
     * Mic or phone as asked; for BOTH, whichever is louder after auto-gain, with hysteresis so the
     * ring does not flicker between sources. A silent input always yields to a live one.
     */
    private var bothSwitchCandidateSinceMs = -1L

    private fun pickInput(
        source: MusicSource,
        current: MusicCapture?,
        phoneGatedSilent: Boolean = false,
    ): MusicCapture? {
        val m = mic
        val p = phone
        return when (source) {
            MusicSource.MIC -> m
            MusicSource.PHONE -> p
            MusicSource.BOTH -> {
                if (m == null) return p
                if (p == null) return m
                val ms = m.analyzer.snapshot()
                val ps = if (phoneGatedSilent) MusicAnalyzer.Snapshot.silence() else p.analyzer.snapshot()
                val validCurrent = if (current === m || current === p) current else null
                val cur = validCurrent ?: (if (ps.silent) m else p)
                val other = if (cur === m) p else m
                val curSnap = if (cur === m) ms else ps
                val otherSnap = if (cur === m) ps else ms
                val otherWins = !otherSnap.silent &&
                    (curSnap.silent || otherSnap.average() > curSnap.average() * 1.25 + 0.02)
                val now = SystemClock.elapsedRealtime()
                if (!otherWins) {
                    bothSwitchCandidateSinceMs = -1
                    cur
                } else if (curSnap.silent) {
                    bothSwitchCandidateSinceMs = -1
                    other
                } else {
                    if (bothSwitchCandidateSinceMs < 0) bothSwitchCandidateSinceMs = now
                    if (now - bothSwitchCandidateSinceMs >= BOTH_HYSTERESIS_MS) {
                        bothSwitchCandidateSinceMs = -1
                        other
                    } else cur
                }
            }
        }
    }

    private fun stop(reason: MusicStopReason) {
        stopping = true
        store.stopMusic(reason)
    }

    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallback != null) return
        val am = audioManager ?: getSystemService(AudioManager::class.java)?.also { audioManager = it }
            ?: return
        knownSinkIds.clear()
        runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.isSink }
                .forEach { knownSinkIds.add(it.id) }
        }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val added = addedDevices?.filter { it.isSink && knownSinkIds.add(it.id) }.orEmpty()
                if (added.isEmpty()) return
                val types = added.joinToString(",") { it.type.toString() }
                AppLog.i(TAG, "audio output device added (types=$types); scheduling input rebuild")
                recovery.onOutputRouteChanged(SystemClock.elapsedRealtime())
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val removed = removedDevices?.filter { it.isSink && knownSinkIds.remove(it.id) }.orEmpty()
                if (removed.isEmpty()) return
                val types = removed.joinToString(",") { it.type.toString() }
                AppLog.i(TAG, "audio output device removed (types=$types); scheduling input rebuild")
                recovery.onOutputRouteChanged(SystemClock.elapsedRealtime())
            }
        }
        val registered = runCatching { am.registerAudioDeviceCallback(cb, main) }
            .onFailure { AppLog.w(TAG, "could not register audio device callback", it) }
            .isSuccess
        if (registered) audioDeviceCallback = cb
    }

    private fun unregisterAudioDeviceCallback() {
        val am = audioManager ?: return
        val cb = audioDeviceCallback ?: return
        audioDeviceCallback = null
        knownSinkIds.clear()
        runCatching { am.unregisterAudioDeviceCallback(cb) }
            .onFailure { AppLog.w(TAG, "could not unregister audio device callback", it) }
    }

    /** Returns true if the device is already too hot and the service is stopping immediately. */
    private fun registerThermalGuard(): Boolean {
        val pm = powerManager ?: getSystemService(PowerManager::class.java)?.also { powerManager = it }
            ?: return false
        if (thermalListener == null) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                handleThermalStatus(status)
            }
            val registered = runCatching { pm.addThermalStatusListener(mainExecutor, listener) }
                .onFailure { AppLog.w(TAG, "could not register thermal status listener", it) }
                .isSuccess
            if (registered) thermalListener = listener
        }
        val current = runCatching { pm.currentThermalStatus }
            .onFailure { AppLog.w(TAG, "could not read current thermal status", it) }
            .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        return handleThermalStatus(current)
    }

    private fun unregisterThermalGuard() {
        val pm = powerManager ?: return
        val listener = thermalListener ?: return
        thermalListener = null
        runCatching { pm.removeThermalStatusListener(listener) }
            .onFailure { AppLog.w(TAG, "could not unregister thermal status listener", it) }
    }

    private fun handleThermalStatus(status: Int): Boolean {
        return when (thermalActionForStatus(status)) {
            ThermalAction.STOP -> {
                AppLog.w(TAG, "thermal status=$status (SEVERE+); stopping Music Mode")
                thermalDimmed = false
                store.setMusicThermalState(0f, false)
                postThermalStopNotification()
                stop(MusicStopReason.THERMAL)
                stopSelf()
                true
            }
            ThermalAction.DIM_HALF -> {
                if (!thermalDimmed) AppLog.i(TAG, "thermal status=$status (MODERATE); dimming to 50% of cap")
                thermalDimmed = true
                store.setMusicThermalState(0.5f, true)
                false
            }
            ThermalAction.NORMAL -> {
                if (thermalDimmed) AppLog.i(TAG, "thermal status=$status (normal); restoring cap")
                thermalDimmed = false
                store.setMusicThermalState(1.0f, false)
                false
            }
        }
    }

    private fun postThermalStopNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            if (!nm.areNotificationsEnabled()) return
            nm.createNotificationChannel(
                NotificationChannel(
                    THERMAL_CHANNEL,
                    getString(R.string.music_thermal_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
            if (nm.getNotificationChannel(THERMAL_CHANNEL)?.importance ==
                NotificationManager.IMPORTANCE_NONE
            ) return
            val open = PendingIntent.getActivity(
                this, 3,
                Intent(this, MainActivity::class.java).setAction(MainActivity.OPEN_MUSIC_ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val body = getString(R.string.music_thermal_notice_body)
            nm.notify(
                THERMAL_NOTIFICATION_ID,
                Notification.Builder(this, THERMAL_CHANNEL)
                    .setSmallIcon(R.drawable.hilight_logo)
                    .setContentTitle(getString(R.string.music_thermal_notice_title))
                    .setContentText(body)
                    .setStyle(Notification.BigTextStyle().bigText(body))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setLocalOnly(true)
                    .build(),
            )
        }.onFailure { AppLog.w(TAG, "could not post thermal stop notification", it) }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.music_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, MusicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).setAction(MainActivity.OPEN_MUSIC_ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.music_notification_title))
            .setContentText(getString(R.string.music_notification_text))
            .setSmallIcon(R.drawable.hilight_logo)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.music_notification_stop), stop,
                ).build()
            )
            .build()
    }

    companion object {
        private const val TAG = "HiLightMusic"
        private const val CHANNEL = "music"
        private const val THERMAL_CHANNEL = "music_thermal"
        private const val NOTIFICATION_ID = 0x4D55
        private const val THERMAL_NOTIFICATION_ID = 0x4D56
        const val ACTION_STOP = "com.hilight.studio.music.STOP"
        const val EXTRA_RESULT_CODE = "projectionResultCode"
        const val EXTRA_RESULT_DATA = "projectionResultData"
        private const val PUBLISH_MS = 66L
        private const val LOG_MS = 5_000L
        private const val VISUALIZER_SILENT_MS = 4_000L
        private const val PLAYBACK_BLOCKED_MS = 3_000L
        private const val MIC_ZERO_MS = 3_000L
        private const val BOTH_HYSTERESIS_MS = 1_000L

        /** Must be called while one of our activities is visible (see MusicLaunchActivity). */
        fun start(ctx: Context, projectionResultCode: Int = 0, projectionData: Intent? = null): Boolean {
            val intent = Intent(ctx, MusicService::class.java)
            if (projectionData != null) {
                intent.putExtra(EXTRA_RESULT_CODE, projectionResultCode)
                intent.putExtra(EXTRA_RESULT_DATA, projectionData)
            }
            return runCatching { ctx.startForegroundService(intent); true }
                .onFailure { AppLog.w(TAG, "could not start music service", it) }
                .getOrDefault(false)
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, MusicService::class.java)) }
        }
    }
}
