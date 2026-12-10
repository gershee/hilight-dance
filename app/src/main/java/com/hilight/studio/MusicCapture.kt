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
import android.util.Log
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
    /** Elapsed-realtime of the last buffer that carried any signal at all (not exact zeros). */
    val lastSignalMs: Long
    val startedMs: Long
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
    private var thread: Thread? = null
    @Volatile override var lastSignalMs = 0L
        private set
    @Volatile override var startedMs = 0L
        private set

    override fun start(): Boolean {
        if (running) return true
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val r = try {
            build()
        } catch (t: Throwable) {
            Log.w(TAG, "$feed: AudioRecord build failed", t)
            null
        } ?: return false
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "$feed: AudioRecord not initialised (state ${r.state})")
            r.release()
            return false
        }
        try {
            r.startRecording()
        } catch (t: Throwable) {
            Log.w(TAG, "$feed: startRecording failed", t)
            r.release()
            return false
        }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            Log.w(TAG, "$feed: not recording after start (another app may hold the input)")
            r.release()
            return false
        }
        record = r
        running = true
        startedMs = SystemClock.elapsedRealtime()
        lastSignalMs = 0L
        thread = Thread({ readLoop(r) }, "hilight-$feed").also { it.start() }
        Log.i(TAG, "$feed: capturing at ${r.sampleRate} Hz")
        return true
    }

    private fun readLoop(r: AudioRecord) {
        val buf = ShortArray(MusicAnalyzer.HOP)
        while (running) {
            val n = try {
                r.read(buf, 0, buf.size)
            } catch (t: Throwable) {
                Log.w(TAG, "$feed: read failed", t)
                -1
            }
            if (n < 0) {
                // ERROR_DEAD_OBJECT etc.: the input is gone; the service notices via lastSignalMs.
                Log.w(TAG, "$feed: read returned $n, stopping this input")
                break
            }
            if (n == 0) continue
            var any = false
            for (i in 0 until n) if (buf[i].toInt() != 0) { any = true; break }
            if (any) lastSignalMs = SystemClock.elapsedRealtime()
            analyzer.pushPcm16(buf, 0, n, 1)
        }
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

        /** Room audio. UNPROCESSED where the device offers it: no AGC flattening the dynamics. */
        fun mic(ctx: Context): PcmCapture = PcmCapture(ctx, MusicFeed.MIC) {
            if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) return@PcmCapture null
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
internal class VisualizerCapture(private val ctx: Context) : MusicCapture {

    override val feed = MusicFeed.VISUALIZER
    override val analyzer = MusicAnalyzer(PcmCapture.SAMPLE_RATE)
    private var visualizer: Visualizer? = null
    @Volatile override var lastSignalMs = 0L
        private set
    @Volatile override var startedMs = 0L
        private set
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
            v.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
            val rateMilliHz = Visualizer.getMaxCaptureRate()
            val stepMs = (1_000_000L / rateMilliHz.coerceAtLeast(1)).coerceIn(10L, 200L)
            val status = v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, w: ByteArray?, rate: Int) = Unit
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, rate: Int) {
                        if (fft == null) return
                        callbacks++
                        // Skip DC/Nyquist (indices 0, 1): an idle mix can carry a DC offset.
                        var any = false
                        for (i in 2 until fft.size) if (fft[i].toInt() != 0) { any = true; break }
                        if (any) lastSignalMs = SystemClock.elapsedRealtime()
                        analyzer.pushVisualizerFft(fft, rate, stepMs)
                    }
                },
                rateMilliHz, false, true,
            )
            if (status != Visualizer.SUCCESS) {
                Log.w(TAG, "visualizer: setDataCaptureListener returned $status")
                v.release()
                return false
            }
            v.enabled = true
            visualizer = v
            startedMs = SystemClock.elapsedRealtime()
            lastSignalMs = 0L
            Log.i(TAG, "visualizer: session 0, capture ${v.captureSize}, ${rateMilliHz / 1000.0} Hz")
            true
        } catch (t: Throwable) {
            // RuntimeException / UnsupportedOperationException when the output mix is not allowed.
            Log.w(TAG, "visualizer: unavailable on session 0", t)
            false
        }
    }

    override fun stop() {
        val v = visualizer ?: return
        visualizer = null
        runCatching { v.enabled = false }
        runCatching { v.release() }
    }

    companion object {
        private const val TAG = "HiLightMusic"
    }
}
