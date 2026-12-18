package com.hilight.studio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.Visualizer
import android.media.projection.MediaProjection
import android.os.SystemClock
import com.hilight.core.MusicAnalyzer

/**
 * One audio input feeding one [MusicAnalyzer]. Every implementation is defensive: a failure to
 * start returns false (never throws), and [stop] is idempotent.
 */
internal interface MusicCapture {
    val feed: MusicFeed
    val analyzer: MusicAnalyzer
    fun start(): Boolean
    fun stop()
    fun pollMaintenance() = Unit
    /** Elapsed-realtime of the last buffer that carried any signal at all (not exact zeros). */
    val lastSignalMs: Long
    /** Elapsed-realtime of the last received audio chunk/callback (even if silent/zeros). */
    val lastDataMs: Long
    val startedMs: Long
    /** False once the capture has stopped or its read thread exited on error. */
    val isAlive: Boolean
}

/**
 * 16-bit mono PCM through [AudioRecord]: the microphone, or (with a MediaProjection) the phone's own
 * playback. Reads on its own thread in HOP-sized chunks.
 */
internal class PcmCapture private constructor(
    private val ctx: Context,
    override val feed: MusicFeed,
    private val build: () -> AudioRecord?,
) : MusicCapture {

    override val analyzer = MusicAnalyzer(SAMPLE_RATE)
    @Volatile private var record: AudioRecord? = null
    @Volatile private var running = false
    @Volatile private var readFailed = false
    @Volatile private var sniffer: MusicIdleSniffer? = null
    @Volatile private var onSniffWake: (() -> Unit)? = null
    private var thread: Thread? = null
    @Volatile override var lastSignalMs = 0L
        private set
    @Volatile var lastNonZeroRmsMs = 0L
        private set
    @Volatile var lastRms = 0.0
        private set
    @Volatile override var lastDataMs = 0L
        private set
    @Volatile override var startedMs = 0L
        private set
    override val isAlive: Boolean get() = running && !readFailed

    override fun start(): Boolean {
        if (running) return true
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val r = try {
            build()
        } catch (t: Throwable) {
            AppLog.w(TAG, "$feed: AudioRecord build failed", t)
            null
        } ?: return false
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.w(TAG, "$feed: AudioRecord not initialised (state ${r.state})")
            r.release()
            return false
        }
        try {
            r.startRecording()
        } catch (t: Throwable) {
            AppLog.w(TAG, "$feed: startRecording failed", t)
            r.release()
            return false
        }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            AppLog.w(TAG, "$feed: not recording after start (another app may hold the input)")
            r.release()
            return false
        }
        record = r
        running = true
        readFailed = false
        startedMs = SystemClock.elapsedRealtime()
        lastSignalMs = 0L
        lastDataMs = 0L
        thread = Thread({ readLoop(r) }, "hilight-$feed").also { it.start() }
        AppLog.i(TAG, "$feed: capturing at ${r.sampleRate} Hz")
        return true
    }

    private fun readLoop(r: AudioRecord) {
        val buf = ShortArray(IDLE_READ)
        try {
            while (running) {
                // Deep idle: bigger reads (fewer wakeups), RMS only, no FFT and no analyzer work.
                val sn = sniffer
                val n = try {
                    r.read(buf, 0, if (sn != null) IDLE_READ else MusicAnalyzer.HOP)
                } catch (t: Throwable) {
                    AppLog.w(TAG, "$feed: read failed", t)
                    -1
                }
                if (n < 0) {
                    // ERROR_DEAD_OBJECT etc.: the input is gone; mark dead so the service restarts it.
                    readFailed = true
                    AppLog.w(TAG, "$feed: read returned $n, stopping this input")
                    break
                }
                if (n == 0) continue
                val now = SystemClock.elapsedRealtime()
                lastDataMs = now
                var any = false
                for (i in 0 until n) if (buf[i].toInt() != 0) { any = true; break }
                if (any) lastSignalMs = now
                if (sn != null) {
                    if (sn.feed(rmsOf(buf, n))) onSniffWake?.invoke()
                    continue
                }
                analyzer.pushPcm16(buf, 0, n, 1)
            }
        } finally {
            running = false
        }
    }

    /**
     * Deep idle: keep the input open but stop analysing. [onWake] fires from the read thread once
     * [s] hears sustained sound. The audio HAL stream stays up (a timed open/close would not wake
     * reliably without a wakelock), but the per-hop FFT and everything behind it is skipped.
     */
    fun enterIdleSniff(s: MusicIdleSniffer, onWake: () -> Unit) {
        s.reset()
        onSniffWake = onWake
        sniffer = s
    }

    /** Back to normal analysis; the analyzer starts clean so 3+ minutes of old state is not replayed. */
    fun leaveIdleSniff() {
        sniffer = null
        onSniffWake = null
        analyzer.reset()
    }

    override fun stop() {
        running = false
        val r = record
        record = null
        runCatching { r?.stop() }
        thread?.join(300)
        thread = null
        runCatching { r?.release() }
    }

    companion object {
        const val SAMPLE_RATE = 44_100
        /** Chunk size while idle-gated: one AudioRecord buffer's worth, ~46 ms. */
        private const val IDLE_READ = 2_048
        private const val TAG = "HiLightMusic"

        private fun bufferBytes(): Int {
            val min = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            return maxOf(min, MusicAnalyzer.FFT_SIZE * 2) * 2
        }

        private fun format(): AudioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        /**
         * Single chokepoint for creating a microphone [AudioRecord]. Refuses and logs whenever
         * [source] is [MusicSource.PHONE] so no code path can open the mic unless the user selected
         * MIC or BOTH.
         */
        internal fun createMicAudioRecord(
            source: MusicSource,
            logWarning: (String) -> Unit = { AppLog.w(TAG, it) },
            factory: () -> AudioRecord?,
        ): AudioRecord? {
            if (!allowsMicrophoneCapture(source)) {
                logWarning("MIC: refused AudioRecord(MIC) because source=${source.key}")
                return null
            }
            return factory()
        }

        /** Room audio. UNPROCESSED where the device offers it: no AGC flattening the dynamics. */
        fun mic(ctx: Context, source: MusicSource): PcmCapture = PcmCapture(ctx, MusicFeed.MIC) {
            createMicAudioRecord(source) {
                if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) return@createMicAudioRecord null
                val audio = ctx.getSystemService(AudioManager::class.java)
                val unprocessed = audio?.getProperty(
                    AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED,
                ) == "true"
                AudioRecord.Builder()
                    .setAudioSource(
                        if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED
                        else MediaRecorder.AudioSource.MIC,
                    )
                    .setAudioFormat(format())
                    .setBufferSizeInBytes(bufferBytes())
                    .build()
            }
        }

        /**
         * The phone's own output through AudioPlaybackCapture. Apps that opt out of capture
         * (allowAudioPlaybackCapture=false, common for DRM streaming) simply contribute silence.
         */
        fun playback(ctx: Context, projection: MediaProjection): PcmCapture =
            PcmCapture(ctx, MusicFeed.PLAYBACK_CAPTURE) {
                if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) return@PcmCapture null
                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format())
                    .setBufferSizeInBytes(bufferBytes())
                    .build()
            }
    }
}

/**
 * The output mix through [Visualizer] on session 0. Cheap and consent-free, but deprecated for the
 * global session and not guaranteed to deliver data on every build; the service watches
 * [lastSignalMs] while media is playing and falls back to playback capture when it stays empty.
 */
internal class VisualizerCapture(
    private val ctx: Context,
    private val isMediaActive: () -> Boolean = {
        ctx.getSystemService(AudioManager::class.java)?.isMusicActive == true
    },
) : MusicCapture {

    override val feed = MusicFeed.VISUALIZER
    override val analyzer = MusicAnalyzer(PcmCapture.SAMPLE_RATE)
    private val visLock = Any()
    private var visualizer: Visualizer? = null
    @Volatile private var currentScalingMode = Visualizer.SCALING_MODE_NORMALIZED
    @Volatile private var pendingNormalizedSwitch = false
    private var quietSinceMs = 0L
    @Volatile override var lastSignalMs = 0L
        private set
    @Volatile var lastNonZeroRmsMs = 0L
        private set
    @Volatile var lastRms = 0.0
        private set
    @Volatile override var lastDataMs = 0L
        private set
    @Volatile override var startedMs = 0L
        private set
    override val isAlive: Boolean get() = visualizer != null
    @Volatile var callbacks = 0L
        private set

    override fun start(): Boolean {
        if (visualizer != null) return true
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val v = Visualizer(0)
            v.enabled = false
            val range = Visualizer.getCaptureSizeRange()
            v.captureSize = MusicAnalyzer.FFT_SIZE.coerceIn(range[0], range[1])
            currentScalingMode = runCatching {
                val rc = v.setScalingMode(Visualizer.SCALING_MODE_AS_PLAYED)
                if (rc == Visualizer.SUCCESS) {
                    Visualizer.SCALING_MODE_AS_PLAYED
                } else {
                    AppLog.w(TAG, "visualizer: SCALING_MODE_AS_PLAYED returned $rc; keeping default")
                    v.scalingMode
                }
            }.onFailure {
                AppLog.w(TAG, "visualizer: SCALING_MODE_AS_PLAYED unsupported; keeping default", it)
            }.getOrElse {
                runCatching { v.scalingMode }.getOrDefault(Visualizer.SCALING_MODE_NORMALIZED)
            }
            quietSinceMs = 0L
            pendingNormalizedSwitch = false
            val rateMilliHz = Visualizer.getMaxCaptureRate()
            val stepMs = (1_000_000L / rateMilliHz.coerceAtLeast(1)).coerceIn(10L, 200L)
            val status = v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, w: ByteArray?, rate: Int) = Unit
                    override fun onFftDataCapture(vis: Visualizer?, fft: ByteArray?, rate: Int) {
                        if (fft == null) return
                        callbacks++
                        val now = SystemClock.elapsedRealtime()
                        lastDataMs = now
                        analyzer.pushVisualizerFft(fft, rate, stepMs)
                        val snap = analyzer.snapshot()
                        lastRms = snap.loudness
                        if (snap.loudness > DeafVisualizerTracker.DEAF_RMS_THRESHOLD) {
                            lastNonZeroRmsMs = now
                        }
                        val snapSilent = snap.silent
                        // Ignore 1-LSB idle dither below VISUALIZER_SILENCE_RMS so a deaf Visualizer
                        // cannot mask itself from the silent-media watchdog.
                        if (!snapSilent) lastSignalMs = now
                        // Never mutate Visualizer state synchronously on the AudioEffect callback
                        // thread; defer scaling-mode changes to the service loop via pollMaintenance().
                        if (currentScalingMode == Visualizer.SCALING_MODE_AS_PLAYED &&
                            isMediaActive() &&
                            snapSilent
                        ) {
                            if (quietSinceMs == 0L) {
                                quietSinceMs = now
                            } else if (now - quietSinceMs > AS_PLAYED_QUIET_MS) {
                                pendingNormalizedSwitch = true
                                quietSinceMs = 0L
                            }
                        } else {
                            quietSinceMs = 0L
                        }
                    }
                },
                rateMilliHz, false, true,
            )
            if (status != Visualizer.SUCCESS) {
                AppLog.w(TAG, "visualizer: setDataCaptureListener returned $status")
                v.release()
                return false
            }
            v.enabled = true
            visualizer = v
            startedMs = SystemClock.elapsedRealtime()
            lastSignalMs = 0L
            lastNonZeroRmsMs = 0L
            lastRms = 0.0
            lastDataMs = 0L
            AppLog.i(
                TAG,
                "visualizer: session 0, capture ${v.captureSize}, ${rateMilliHz / 1000.0} Hz, scalingMode=$currentScalingMode",
            )
            true
        } catch (t: Throwable) {
            // RuntimeException / UnsupportedOperationException when the output mix is not allowed.
            AppLog.w(TAG, "visualizer: unavailable on session 0", t)
            false
        }
    }

    override fun pollMaintenance() {
        if (!pendingNormalizedSwitch) return
        synchronized(visLock) {
            if (!pendingNormalizedSwitch) return
            pendingNormalizedSwitch = false
            val target = visualizer ?: return
            if (currentScalingMode != Visualizer.SCALING_MODE_AS_PLAYED) return
            val switched = runCatching {
                check(target.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) == Visualizer.SUCCESS)
                true
            }.recoverCatching {
                target.enabled = false
                try {
                    target.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED) == Visualizer.SUCCESS
                } finally {
                    runCatching { target.enabled = true }
                }
            }.onFailure {
                AppLog.w(TAG, "visualizer: failed to switch to SCALING_MODE_NORMALIZED", it)
            }.getOrDefault(false)
            currentScalingMode = Visualizer.SCALING_MODE_NORMALIZED
            AppLog.i(
                TAG,
                "visualizer: AS_PLAYED quiet while media plays; switched to SCALING_MODE_NORMALIZED (ok=$switched)",
            )
        }
    }

    override fun stop() {
        synchronized(visLock) {
            pendingNormalizedSwitch = false
            quietSinceMs = 0L
            lastNonZeroRmsMs = 0L
            lastRms = 0.0
            val v = visualizer ?: return
            visualizer = null
            runCatching { v.enabled = false }
            runCatching { v.release() }
        }
    }

    companion object {
        private const val TAG = "HiLightMusic"
        private const val AS_PLAYED_QUIET_MS = 1_500L
    }
}
