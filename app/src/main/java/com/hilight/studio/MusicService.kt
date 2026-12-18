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
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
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
 * Runs as a `specialUse` foreground service, adding `microphone` only while the microphone is
 * actually open (when source is Mic or Both) and `mediaProjection` when the user granted
 * phone-audio capture. It is never restarted by the system on its own (START_NOT_STICKY): a
 * restart from the background would capture audio without the user having asked.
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
    @Volatile private var currentFgsType = 0
    @Volatile private var micClosedReason = "init"
    @Volatile private var micSuspendedAfterFallbackExit = false

    // Always-on deep idle (see MusicIdle.kt). Written by wake callbacks on any thread; the loop sleeps
    // on [idleSignal] while idle, so a wake is immediate and nothing polls on a timer.
    @Volatile private var deepIdleActive = false
    @Volatile private var idleWakeReason: String? = null
    private val idleSignal = java.util.concurrent.Semaphore(0)
    private val trackState = MusicTrackState()
    private var media: MusicMedia? = null

    private var powerManager: PowerManager? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    @Volatile private var thermalDimmed = false

    private val recovery = MusicInputRecovery()
    private val deafVisualizer = DeafVisualizerTracker()
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var audioPlaybackCallback: AudioManager.AudioPlaybackCallback? = null
    private val knownSinkIds = mutableSetOf<Int>()
    @Volatile private var cachedPlaybackUsages: List<Int> = emptyList()
    @Volatile private var cachedMediaRouteTypes: List<Int> = emptyList()
    private var lastDiagRefreshMs = 0L
    private val mediaAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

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
        val initialSource = store.music.value.source
        val type = musicForegroundServiceType(
            source = initialSource,
            micActive = allowsMicrophoneCapture(initialSource),
            hasProjection = withProjection || projection != null,
        )
        try {
            startForeground(NOTIFICATION_ID, notification(), type)
            currentFgsType = type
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
                            syncForegroundServiceType(
                                source = store.music.value.source,
                                micActive = mic != null,
                                hasProjection = false,
                            )
                        }
                    }, main)
                }.onFailure { AppLog.w(TAG, "registerCallback failed", it) }
                projection = p
                if (deafVisualizer.onProjectionGranted()) {
                    micSuspendedAfterFallbackExit = true
                }
                cancelCaptureOfferNotification()
                syncForegroundServiceType(
                    source = store.music.value.source,
                    micActive = mic != null,
                    hasProjection = true,
                )
                // Force the loop to rebuild the phone input around the new projection.
                configuredSource = null
                AppLog.i(TAG, "media projection granted for playback capture")
            }
        }
        if (media == null) {
            // Only while a session runs: track changes and artwork colours, never stored.
            runCatching {
                media = MusicMedia(this, trackState) { playing ->
                    if (playing && deepIdleWakeOnPlayback(store.music.value.source)) {
                        signalIdleWake("media session")
                    }
                }.also { it.start() }
            }.onFailure { AppLog.w(TAG, "could not start MusicMedia", it) }
        }
        if (registerThermalGuard()) {
            // Device already SEVERE or worse before loop starts.
            return START_NOT_STICKY
        }
        registerAudioPlaybackCallback()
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
        deepIdleActive = false
        idleSignal.release()
        runCatching { unregisterThermalGuard() }
        runCatching { unregisterAudioDeviceCallback() }
        runCatching { unregisterAudioPlaybackCallback() }
        runCatching { cancelCaptureOfferNotification() }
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
        closeMic(
            source = configuredSource ?: store.music.value.source,
            reason = "session_stop",
            updateFgs = false,
        )
        phone?.stop()
        phone = null
        configuredSource = null
    }

    private fun syncForegroundServiceType(
        source: MusicSource,
        micActive: Boolean,
        hasProjection: Boolean = projection != null,
    ) {
        val desired = musicForegroundServiceType(source, micActive, hasProjection)
        if (desired == currentFgsType) return
        runCatching {
            startForeground(NOTIFICATION_ID, notification(), desired)
            currentFgsType = desired
            AppLog.i(TAG, "fgs type -> 0x${desired.toString(16)} (source=${source.key}, mic=$micActive, proj=$hasProjection)")
        }.onFailure {
            AppLog.w(TAG, "could not update foreground service type to 0x${desired.toString(16)}", it)
        }
    }

    private fun openMic(source: MusicSource, reason: String): Boolean {
        if (!allowsMicrophoneCapture(source)) {
            micClosedReason = "source_phone"
            AppLog.w(TAG, "mic open refused (reason=$reason, source=${source.key})")
            syncForegroundServiceType(source, micActive = false)
            return false
        }
        if (mic?.isAlive == true) return true
        if (mic != null) {
            closeMic(source, reason = "dead_input", updateFgs = false)
        }
        syncForegroundServiceType(source, micActive = true)
        val cap = PcmCapture.mic(this, source).takeIf { it.start() }
        if (cap == null) {
            micClosedReason = "start_failed"
            AppLog.w(TAG, "mic closed (reason=start_failed, source=${source.key})")
            syncForegroundServiceType(source, micActive = false)
            return false
        }
        mic = cap
        AppLog.i(TAG, "mic opened (reason=$reason, source=${source.key})")
        return true
    }

    private fun closeMic(source: MusicSource, reason: String, updateFgs: Boolean = true) {
        val existing = mic
        mic = null
        micClosedReason = reason
        if (existing != null) {
            existing.stop()
            AppLog.i(TAG, "mic closed (reason=$reason, source=${source.key})")
        }
        if (updateFgs && !stopping) {
            syncForegroundServiceType(source, micActive = false)
        }
    }

    // ------------------------------------------------------------------ deep idle

    /** Any thread. Ignored unless idle; the first reason wins and is logged on wake. */
    private fun signalIdleWake(reason: String) {
        if (!deepIdleActive) return
        if (idleWakeReason == null) idleWakeReason = reason
        idleSignal.release()
    }

    private fun refreshNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification())
        }.onFailure { AppLog.w(TAG, "could not refresh notification", it) }
    }

    /**
     * Music thread. Releases what [deepIdlePlan] says to release, gates the mic, and flips the
     * notification. The MediaProjection token is deliberately never touched (no consent on wake).
     * The caller has already pushed the final black frame.
     */
    private fun enterDeepIdle(settings: MusicSettings) {
        val plan = deepIdlePlan(settings.source, mic != null, projection != null)
        if (plan.closePhoneCapture) {
            phone?.stop()
            phone = null
        }
        if (plan.closeMic) {
            closeMic(settings.source, reason = "deep_idle")
        } else if (plan.keepMic) {
            (mic as? PcmCapture)?.enterIdleSniff(MusicIdleSniffer()) { signalIdleWake("mic level") }
        }
        idleWakeReason = null
        idleSignal.drainPermits()
        deepIdleActive = true
        refreshNotification()
        AppLog.i(
            TAG,
            "deep idle: entered after ${MusicLimits.DEEP_IDLE_AFTER_MS / 1000}s of silence " +
                "(source=${settings.source.key}, mic=${if (plan.keepMic) "open-gated" else "closed"}, " +
                "projection=${if (plan.keepProjection) "held" else "none"}, fgs=0x${plan.fgsType.toString(16)})",
        )
    }

    /**
     * Music thread. Forces the phone input to be rebuilt (from the kept projection, or the Visualizer)
     * on the normal configure path; a live mic is not reopened, only un-gated.
     */
    private fun exitDeepIdle(reason: String, idleForMs: Long) {
        deepIdleActive = false
        idleWakeReason = null
        idleSignal.drainPermits()
        (mic as? PcmCapture)?.leaveIdleSniff()
        recovery.discardPendingRouteChange()
        configuredSource = null
        refreshNotification()
        AppLog.i(TAG, "deep idle: wake ($reason) after ${idleForMs / 1000}s idle; resuming capture")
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
        val audio = ensureAudioManager()
        var rebuildAllPending = false
        var rebuildLogReason = "initial"
        var lastRequestedSource: MusicSource? = null
        var lastRequestedPreferPlayback = false
        var prevFrameStart = t0
        var staleDataLogged = false
        var phoneGatedLogged = false
        val deepIdle = MusicDeepIdle()
        var idleSource: MusicSource? = null
        var idlePrefer = false
        var idleSinceMs = 0L

        try {
            while (!stopping) {
                val frameStart = SystemClock.elapsedRealtime()
                val loopDtMs = (frameStart - prevFrameStart).coerceIn(1L, 500L)
                prevFrameStart = frameStart
                val settings = store.music.value

                // --- deep idle: no frames, no capture work; sleep until a wake signal ------------
                if (deepIdle.idle) {
                    val sameConfig = settings.source == idleSource &&
                        settings.preferPlaybackCapture == idlePrefer
                    // Safety net only: the playback / media-session / mic callbacks normally wake us.
                    val polled = deepIdleWakeOnPlayback(settings.source) &&
                        readPlaybackSnapshot(audio).isMediaActive
                    val reason = when {
                        idleWakeReason != null -> idleWakeReason
                        polled -> "isMusicActive poll"
                        mic?.isAlive == false -> "mic input died" // let normal recovery rebuild it
                        else -> null
                    }
                    val event = deepIdle.update(
                        frameStart,
                        enabled = deepIdleEnabled(settings) && sameConfig,
                        silent = false,
                        wakeSignal = reason != null,
                    )
                    if (event == DeepIdleEvent.WAKE) {
                        exitDeepIdle(reason ?: "settings changed", frameStart - idleSinceMs)
                        current = null
                        staleDataLogged = false
                        noRendererSinceMs = -1
                        bothSwitchCandidateSinceMs = -1
                        rebuildLogReason = "wake from deep idle"
                        // fall through: the normal path below rebuilds the phone input this pass
                    } else {
                        idleSignal.tryAcquire(MusicLimits.DEEP_IDLE_POLL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                        idleSignal.drainPermits()
                        prevFrameStart = SystemClock.elapsedRealtime()
                        continue
                    }
                }

                if (lastRequestedSource != null &&
                    (lastRequestedSource != settings.source ||
                        lastRequestedPreferPlayback != settings.preferPlaybackCapture)
                ) {
                    deafVisualizer.onSourceOrPreferenceChanged()
                    micSuspendedAfterFallbackExit = false
                    cancelCaptureOfferNotification()
                    visualizerFailed = false
                    rebuildLogReason = "source/preference changed"
                }
                lastRequestedSource = settings.source
                lastRequestedPreferPlayback = settings.preferPlaybackCapture

                if (configuredSource != settings.source ||
                    configuredPreferPlayback != settings.preferPlaybackCapture ||
                    rebuildAllPending
                ) {
                    val forceAll = rebuildAllPending
                    rebuildAllPending = false
                    if (configuredPreferPlayback && !settings.preferPlaybackCapture) {
                        visualizerFailed = false
                    }
                    val diagSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                    var configured = configureInputs(
                        settings,
                        rebuildAll = forceAll,
                        reason = rebuildLogReason,
                        diagSnap = diagSnap,
                    )
                    if (!configured && started && !stopping) {
                        // Audio HAL route transitions can briefly fail capture open; retry once.
                        Thread.sleep(500L)
                        if (!stopping) {
                            configured = configureInputs(
                                settings,
                                rebuildAll = true,
                                reason = "$rebuildLogReason retry",
                                diagSnap = readPlaybackSnapshot(audio, forceRefresh = true),
                            )
                        }
                    }
                    if (!configured) {
                        stop(MusicStopReason.CAPTURE_FAILED)
                        break
                    }
                    current = null
                    staleDataLogged = false
                    rebuildLogReason = "reconfigured"
                }
                if (!started) {
                    started = true
                    main.post { if (!stopping) store.onMusicServiceStarted() }
                }

                val playbackSnap = readPlaybackSnapshot(audio)
                val activeMedia = playbackSnap.isMediaActive
                val strictMediaActive = playbackSnap.isStrictMediaActive
                val visBefore = phone as? VisualizerCapture
                val visRms = visBefore?.analyzer?.snapshot()?.loudness ?: 0.0
                val hasRecordAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                when (
                    deafVisualizer.update(
                        nowMs = frameStart,
                        visualizerPresent = visBefore != null,
                        mediaPlaybackActive = strictMediaActive,
                        visualizerLastSignalMs = visBefore?.lastSignalMs ?: 0L,
                        hasProjection = projection != null,
                        hasRecordAudio = hasRecordAudio,
                        sourceAllowsMicFallback = allowsDeafVisualizerMicFallback(settings),
                        visualizerRms = visRms,
                    )
                ) {
                    DeafVisualizerTransition.ESCALATE_PLAYBACK_CAPTURE -> {
                        val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                        AppLog.i(TAG, "deaf visualizer: escalating to playback capture (${freshSnap.diagFields()})")
                        if (mic != null && settings.source != MusicSource.MIC) {
                            closeMic(settings.source, reason = "playback_capture")
                            micSuspendedAfterFallbackExit = true
                        }
                        visualizerFailed = true
                        cancelCaptureOfferNotification()
                        rebuildLogReason = "deaf visualizer -> playback capture"
                        rebuildAllPending = true
                        configuredSource = null
                        continue
                    }
                    DeafVisualizerTransition.ESCALATE_MIC_FALLBACK -> {
                        val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                        AppLog.i(TAG, "deaf visualizer: falling back to mic input (${freshSnap.diagFields()})")
                        if (!openMic(settings.source, reason = "deaf_visualizer_fallback")) {
                            deafVisualizer.onMicFallbackStartFailed()
                            AppLog.w(
                                TAG,
                                "deaf visualizer: mic fallback unavailable; offering playback capture (${freshSnap.diagFields()})",
                            )
                            postCaptureOfferNotification()
                        } else {
                            // Keep Visualizer running alongside mic fallback so recovery can be detected.
                            if (phone !is VisualizerCapture && projection == null) {
                                phone?.stop()
                                phone = VisualizerCapture(this) { readPlaybackSnapshot(audioManager).isMediaActive }
                                    .takeIf { it.start() }
                            }
                            current = mic
                        }
                    }
                    DeafVisualizerTransition.ESCALATE_NOTIFY_CAPTURE -> {
                        val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                        AppLog.i(TAG, "deaf visualizer: offering playback capture notification (${freshSnap.diagFields()})")
                        postCaptureOfferNotification()
                    }
                    DeafVisualizerTransition.RECOVER_TO_VISUALIZER -> {
                        val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                        AppLog.i(TAG, "deaf visualizer recovered: returning to Visualizer (${freshSnap.diagFields()})")
                        cancelCaptureOfferNotification()
                        closeMic(settings.source, reason = "visualizer_recovered")
                        micSuspendedAfterFallbackExit = true
                        if (phone !is VisualizerCapture) {
                            visualizerFailed = false
                            rebuildLogReason = "deaf visualizer -> visualizer"
                            rebuildAllPending = true
                            configuredSource = null
                            continue
                        } else {
                            current = phone
                        }
                    }
                    DeafVisualizerTransition.EXIT_MIC_FALLBACK_MEDIA_STOPPED -> {
                        val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                        AppLog.i(TAG, "deaf visualizer: media stopped; closing mic fallback (${freshSnap.diagFields()})")
                        closeMic(settings.source, reason = "media_stopped")
                        micSuspendedAfterFallbackExit = true
                        current = phone
                    }
                    DeafVisualizerTransition.EXIT_MIC_FALLBACK_TIMEOUT -> {
                        val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                        AppLog.i(TAG, "deaf visualizer: 30m mic fallback cap reached; closing mic (${freshSnap.diagFields()})")
                        closeMic(settings.source, reason = "fallback_30m_cap")
                        micSuspendedAfterFallbackExit = true
                        current = phone
                    }
                    DeafVisualizerTransition.NONE -> Unit
                }

                val deadMic = mic?.isAlive == false
                val deadPhone = phone?.isAlive == false
                val currentForWatchdog = current ?: phone ?: mic
                val watchdogVis = currentForWatchdog as? VisualizerCapture
                val watchdogMediaActive = if (watchdogVis != null) strictMediaActive else activeMedia
                val watchdogLastSignalMs = if (watchdogVis != null) {
                    maxOf(watchdogVis.lastSignalMs, watchdogVis.lastNonZeroRmsMs)
                } else {
                    currentForWatchdog?.lastSignalMs ?: 0L
                }
                val rebuildReason = recovery.pollRebuild(
                    nowMs = frameStart,
                    isMusicActive = watchdogMediaActive,
                    anyInputDead = deadMic || deadPhone,
                    currentLastSignalMs = watchdogLastSignalMs,
                    currentStartedMs = currentForWatchdog?.startedMs ?: 0L,
                    hasCurrentInput = currentForWatchdog != null,
                    suppressSilentWatchdog = deafVisualizer.mode != DeafVisualizerMode.NORMAL,
                )
                if (rebuildReason != null) {
                    val freshSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                    when (rebuildReason) {
                        InputRebuildReason.ROUTE_CHANGE -> {
                            if (deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK) {
                                closeMic(settings.source, reason = "route_change")
                                micSuspendedAfterFallbackExit = true
                            }
                            deafVisualizer.onUserRouteChanged()
                            cancelCaptureOfferNotification()
                            visualizerFailed = false
                        }
                        InputRebuildReason.SILENT_WATCHDOG -> {
                            val currentVis = phone as? VisualizerCapture
                            val currentVisRms = currentVis?.analyzer?.snapshot()?.loudness ?: 0.0
                            if (currentVis != null &&
                                strictMediaActive &&
                                currentVisRms <= DeafVisualizerTracker.DEAF_RMS_THRESHOLD
                            ) {
                                deafVisualizer.onVisualizerRebuilt(frameStart)
                            }
                        }
                        InputRebuildReason.DEAD_INPUT -> Unit
                    }
                    AppLog.i(
                        TAG,
                        "input recovery (${rebuildReason.logName}): rebuilding inputs " +
                            "(feed=${currentForWatchdog?.feed}, micDead=$deadMic, phoneDead=$deadPhone, ${freshSnap.diagFields()})",
                    )
                    rebuildLogReason = rebuildReason.logName
                    rebuildAllPending = true
                    configuredSource = null
                    continue
                }

                val vis = phone as? VisualizerCapture
                val currentVisRms = vis?.analyzer?.snapshot()?.loudness ?: 0.0
                val visualizerSilent = deafVisualizer.mode == DeafVisualizerMode.NOTIFY_CAPTURE ||
                    deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK ||
                    (vis != null && strictMediaActive &&
                        currentVisRms <= DeafVisualizerTracker.DEAF_RMS_THRESHOLD &&
                        (frameStart - maxOf(vis.lastSignalMs, vis.lastNonZeroRmsMs, vis.startedMs) > VISUALIZER_SILENT_MS ||
                            (vis.lastSignalMs == 0L && deafVisualizer.rebuildsWithoutSignal > 0)))
                val micInput = mic
                val micBlocked = micInput != null &&
                    frameStart - maxOf(micInput.lastSignalMs, micInput.startedMs) > MIC_ZERO_MS

                listOfNotNull(mic, phone).forEach {
                    it.pollMaintenance()
                    it.analyzer.setSensitivity(settings.sensitivity.toDouble())
                    it.analyzer.setSmoothing(settings.smoothing.toDouble())
                }
                var currentStale = false
                listOfNotNull(mic, phone).forEach { cap ->
                    if (recovery.isDataStale(frameStart, cap.isAlive, cap.lastDataMs, cap.startedMs)) {
                        cap.analyzer.pushSilence(loopDtMs)
                        if (cap === current || current == null) currentStale = true
                    }
                }
                if (currentStale) {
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
                    recovery.isPhoneInactiveSilent(
                        frameStart,
                        playbackSnap.isMusicActive,
                        playbackSnap.hasMediaPlaybackConfig,
                    )
                val phoneSnapSilent = phone?.analyzer?.snapshot()?.silent ?: true
                if (recovery.consumePhoneSilenceReset(phoneInactiveSilent, phoneSnapSilent)) {
                    phone?.analyzer?.reset()
                }
                if (phoneInactiveSilent) {
                    if (!phoneGatedLogged) {
                        phoneGatedLogged = true
                        AppLog.i(
                            TAG,
                            "phone audio inactive (>=${MusicInputRecovery.PHONE_INACTIVE_SILENCE_MS}ms); " +
                                "gating phone input to silence (${playbackSnap.diagFields()})",
                        )
                    }
                } else {
                    phoneGatedLogged = false
                }

                current = pickInput(
                    settings.source,
                    current,
                    phoneGatedSilent = phoneInactiveSilent,
                    forceMicFallback = deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK,
                )
                val snap = if (phoneInactiveSilent && current === phone) {
                    MusicAnalyzer.Snapshot.silence()
                } else {
                    current?.analyzer?.snapshot() ?: MusicAnalyzer.Snapshot.silence()
                }

                val now = SystemClock.elapsedRealtime()
                val cur = current
                val playbackBlocked = cur?.feed == MusicFeed.PLAYBACK_CAPTURE &&
                    activeMedia &&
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

                // --- deep idle entry (Always-on only; a no-op for every other mode) ---------------
                // A media playback signal vetoes entry for Phone/Both even when the capture is silent
                // (for example an app that blocks playback capture), so idle never hides playing audio.
                val idleBlocked = deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK ||
                    (deepIdleWakeOnPlayback(settings.source) && playbackSnap.isMediaActive)
                if (deepIdle.update(
                        now,
                        enabled = deepIdleEnabled(settings),
                        silent = isSilent && !idleBlocked,
                        wakeSignal = false,
                    ) == DeepIdleEvent.ENTER
                ) {
                    // One last dark frame so the renderer is certain to have a black frame as its
                    // newest; with no more frames it cleans up and releases after MUSIC_STALE_MS.
                    lastResult = store.pushMusicFrame(IntArray(LED_COUNT) { 0xFF000000.toInt() })
                    enterDeepIdle(settings)
                    idleSource = settings.source
                    idlePrefer = settings.preferPlaybackCapture
                    idleSinceMs = now
                    current = null
                    store.updateMusicLive(
                        MusicLive(
                            feed = mic?.feed ?: MusicFeed.NONE,
                            silent = true,
                            idle = true,
                            link = lastResult.code,
                            linkOk = lastResult.ok,
                            remainingMs = store.musicRemainingMs(),
                            style = styleKey,
                            mediaAccess = track.access,
                            thermalDimmed = thermalDimmed,
                        )
                    )
                    continue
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
                    val logSnap = readPlaybackSnapshot(audio, forceRefresh = true)
                    AppLog.i(
                        TAG,
                        "fps=$fps feed=${current?.feed} link=${lastResult.code} ok=$okFrames/$frames " +
                            "style=$styleKey art=${track.palette?.size ?: 0} track=${track.serial} " +
                            "silent=${snap.silent} silenceStop=$silenceStr bpm=${snap.bpm.toInt()} beats=${snap.beatCount} " +
                            "rms=${"%.4f".format(snap.loudness)} levels=" +
                            snap.levels.joinToString(",") { "%.2f".format(it) } +
                            " visSilent=$visualizerSilent micZeros=$micBlocked " +
                            "playbackBlocked=$playbackBlocked thermalDim=$thermalDimmed " +
                            "${logSnap.diagFields()} fallback=${deafVisualizer.mode.logName} " +
                                "mic=${formatMicStatus(mic != null, micClosedReason)} remaining=$remStr",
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
    private fun configureInputs(
        settings: MusicSettings,
        rebuildAll: Boolean = false,
        reason: String = "initial",
        diagSnap: AudioPlaybackSnapshot = readPlaybackSnapshot(audioManager),
    ): Boolean {
        val wantMic = when (settings.source) {
            MusicSource.PHONE -> false
            MusicSource.MIC -> true
            MusicSource.BOTH -> deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK ||
                !micSuspendedAfterFallbackExit
        }
        val wantPhone = settings.source != MusicSource.MIC
        val micReason = if (deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK) {
            "deaf_visualizer_fallback"
        } else {
            "source_${settings.source.key}"
        }
        if (!wantMic) {
            val closeReason = if (settings.source == MusicSource.PHONE) "source_phone" else micClosedReason
            closeMic(settings.source, reason = closeReason)
        } else {
            if (rebuildAll || mic?.isAlive == false) {
                val closeReason = if (mic?.isAlive == false) "dead_input" else "rebuild"
                closeMic(settings.source, reason = closeReason, updateFgs = false)
            }
            if (mic == null) {
                if (!openMic(settings.source, reason = micReason)) {
                    AppLog.w(TAG, "microphone input could not start")
                }
            } else {
                syncForegroundServiceType(settings.source, micActive = true)
            }
        }
        phone?.stop()
        phone = null
        if (wantPhone) {
            val p = projection
            if (deafVisualizer.mode == DeafVisualizerMode.MIC_FALLBACK && p == null) {
                visualizerFailed = false
            }
            val usePlayback = p != null && (settings.preferPlaybackCapture || visualizerFailed)
            if (usePlayback) {
                phone = PcmCapture.playback(this, p).takeIf { it.start() }
                if (phone == null) AppLog.w(TAG, "playback capture could not start")
            }
            if (phone == null) {
                phone = VisualizerCapture(this) { readPlaybackSnapshot(audioManager).isMediaActive }
                    .takeIf { it.start() }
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
        AppLog.i(
            TAG,
            "inputs ($reason): mic=${mic?.feed} phone=${phone?.feed} " +
                "(source ${settings.source.key}, mic=${formatMicStatus(mic != null, micClosedReason)}, ${diagSnap.diagFields()})",
        )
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
        forceMicFallback: Boolean = false,
    ): MusicCapture? {
        val m = mic
        val p = phone
        if (forceMicFallback && m != null) return m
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

    private fun ensureAudioManager(): AudioManager? =
        audioManager ?: getSystemService(AudioManager::class.java)?.also { audioManager = it }

    private fun refreshAudioDiagnostics(am: AudioManager?) {
        if (am == null) return
        lastDiagRefreshMs = SystemClock.elapsedRealtime()
        runCatching {
            cachedMediaRouteTypes = am.getAudioDevicesForAttributes(mediaAttributes).map { it.type }
        }
        runCatching {
            cachedPlaybackUsages = am.activePlaybackConfigurations.map { it.audioAttributes.usage }
        }
    }

    private fun readPlaybackSnapshot(am: AudioManager?, forceRefresh: Boolean = false): AudioPlaybackSnapshot {
        val now = SystemClock.elapsedRealtime()
        if (forceRefresh || audioPlaybackCallback == null || now - lastDiagRefreshMs >= DIAG_REFRESH_MS) {
            refreshAudioDiagnostics(am)
        }
        val musicActive = am?.let { runCatching { it.isMusicActive }.getOrNull() }
        return AudioPlaybackSnapshot(
            isMusicActive = musicActive,
            activePlaybackUsages = cachedPlaybackUsages,
            mediaRouteDeviceTypes = cachedMediaRouteTypes,
        )
    }

    private fun registerAudioPlaybackCallback() {
        if (audioPlaybackCallback != null) return
        val am = ensureAudioManager() ?: return
        refreshAudioDiagnostics(am)
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>?) {
                cachedPlaybackUsages = configs.orEmpty().map { it.audioAttributes.usage }
                // Primary deep-idle wake for Phone/Both: the system tells us when playback starts.
                if (deepIdleActive &&
                    deepIdleWakeOnPlayback(store.music.value.source) &&
                    cachedPlaybackUsages.any(::isMediaPlaybackUsage)
                ) {
                    signalIdleWake("playback config")
                }
            }
        }
        val registered = runCatching { am.registerAudioPlaybackCallback(cb, main) }
            .onFailure { AppLog.w(TAG, "could not register audio playback callback", it) }
            .isSuccess
        if (registered) audioPlaybackCallback = cb
    }

    private fun unregisterAudioPlaybackCallback() {
        val am = audioManager ?: return
        val cb = audioPlaybackCallback ?: return
        audioPlaybackCallback = null
        cachedPlaybackUsages = emptyList()
        cachedMediaRouteTypes = emptyList()
        runCatching { am.unregisterAudioPlaybackCallback(cb) }
            .onFailure { AppLog.w(TAG, "could not unregister audio playback callback", it) }
    }

    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallback != null) return
        val am = ensureAudioManager() ?: return
        knownSinkIds.clear()
        runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.isSink && isUserOutputDeviceType(it.type) }
                .forEach { knownSinkIds.add(it.id) }
        }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val added = addedDevices?.filter {
                    it.isSink && isUserOutputDeviceType(it.type) && knownSinkIds.add(it.id)
                }.orEmpty()
                if (added.isEmpty()) return
                refreshAudioDiagnostics(am)
                val types = added.joinToString(",") { audioDeviceTypeLabel(it.type) }
                AppLog.i(TAG, "audio output device added (types=$types); scheduling input rebuild")
                recovery.onOutputRouteChanged(SystemClock.elapsedRealtime())
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val removed = removedDevices?.filter {
                    it.isSink && isUserOutputDeviceType(it.type) && knownSinkIds.remove(it.id)
                }.orEmpty()
                if (removed.isEmpty()) return
                refreshAudioDiagnostics(am)
                val types = removed.joinToString(",") { audioDeviceTypeLabel(it.type) }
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
        postStatusNotification(
            channelId = THERMAL_CHANNEL,
            channelNameRes = R.string.music_thermal_channel,
            notificationId = THERMAL_NOTIFICATION_ID,
            titleRes = R.string.music_thermal_notice_title,
            bodyRes = R.string.music_thermal_notice_body,
            intent = Intent(this, MainActivity::class.java).setAction(MainActivity.OPEN_MUSIC_ACTION),
            requestCode = 3,
            onlyAlertOnce = false,
        )
    }

    private fun postCaptureOfferNotification() {
        postStatusNotification(
            channelId = CAPTURE_OFFER_CHANNEL,
            channelNameRes = R.string.music_capture_channel,
            notificationId = CAPTURE_OFFER_NOTIFICATION_ID,
            titleRes = R.string.music_capture_notice_title,
            bodyRes = R.string.music_capture_notice_body,
            intent = Intent(this, MusicLaunchActivity::class.java)
                .putExtra(MusicLaunchActivity.EXTRA_REQUEST_PROJECTION, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            requestCode = 4,
            onlyAlertOnce = true,
        )
    }

    private fun cancelCaptureOfferNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(CAPTURE_OFFER_NOTIFICATION_ID)
        }
    }

    private fun postStatusNotification(
        channelId: String,
        channelNameRes: Int,
        notificationId: Int,
        titleRes: Int,
        bodyRes: Int,
        intent: Intent,
        requestCode: Int,
        onlyAlertOnce: Boolean,
    ) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            if (!nm.areNotificationsEnabled()) return
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    getString(channelNameRes),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
            if (nm.getNotificationChannel(channelId)?.importance ==
                NotificationManager.IMPORTANCE_NONE
            ) return
            val open = PendingIntent.getActivity(
                this, requestCode, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val body = getString(bodyRes)
            nm.notify(
                notificationId,
                Notification.Builder(this, channelId)
                    .setSmallIcon(R.drawable.hilight_logo)
                    .setContentTitle(getString(titleRes))
                    .setContentText(body)
                    .setStyle(Notification.BigTextStyle().bigText(body))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(onlyAlertOnce)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setLocalOnly(true)
                    .build(),
            )
        }.onFailure { AppLog.w(TAG, "could not post status notification ($channelId)", it) }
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
            .setContentText(
                getString(
                    if (deepIdleActive) R.string.music_notification_text_idle
                    else R.string.music_notification_text,
                ),
            )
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
        private const val CAPTURE_OFFER_CHANNEL = "music_capture"
        private const val NOTIFICATION_ID = 0x4D55
        private const val THERMAL_NOTIFICATION_ID = 0x4D56
        private const val CAPTURE_OFFER_NOTIFICATION_ID = 0x4D57
        const val ACTION_STOP = "com.hilight.studio.music.STOP"
        const val EXTRA_RESULT_CODE = "projectionResultCode"
        const val EXTRA_RESULT_DATA = "projectionResultData"
        private const val PUBLISH_MS = 66L
        private const val LOG_MS = 5_000L
        private const val DIAG_REFRESH_MS = 1_000L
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
