package com.hilight.studio

import android.Manifest
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Invisible trampoline that starts Music Mode from a visible activity.
 *
 * Android only lets an app start a microphone foreground service (and use the mic at all) while it
 * is in the foreground, and only an activity can ask for the RECORD_AUDIO permission or the
 * screen-capture consent that phone-audio playback capture needs. The Quick Settings tile, the
 * notification and the in-app switch all come through here, so there is exactly one start path.
 */
class MusicLaunchActivity : ComponentActivity() {

    private val store by lazy { Store.get(this) }

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) afterMicPermission() else {
            Toast.makeText(this, R.string.music_mic_denied, Toast.LENGTH_LONG).show()
            store.stopMusic(MusicStopReason.NO_PERMISSION)
            finish()
        }
    }

    private val askProjection =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                Log.i(TAG, "screen-capture consent granted for phone audio")
                MusicService.start(this, result.resultCode, result.data)
            } else {
                // Declined: phone audio falls back to the Visualizer (and the mic, for Both).
                Log.i(TAG, "screen-capture consent declined; using the Visualizer")
                MusicService.start(this)
            }
            finishSilently()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // a result is already on its way
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            afterMicPermission()
        } else {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun afterMicPermission() {
        val settings = store.music.value
        val wantProjection = intent.getBooleanExtra(EXTRA_REQUEST_PROJECTION, false) ||
            (settings.source != MusicSource.MIC && settings.preferPlaybackCapture)
        if (wantProjection) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            // Default to full-display capture rather than single-app sharing so playback capture
            // does not tear down when the user switches away from the music player.
            runCatching {
                askProjection.launch(
                    mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                )
            }
                .onFailure {
                    Log.w(TAG, "could not ask for screen-capture consent", it)
                    MusicService.start(this)
                    finishSilently()
                }
        } else {
            if (!MusicService.start(this)) {
                Toast.makeText(this, R.string.music_start_failed, Toast.LENGTH_LONG).show()
            }
            finishSilently()
        }
    }

    private fun finishSilently() {
        finish()
        runCatching { overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0) }
    }

    companion object {
        private const val TAG = "HiLightMusic"
        const val EXTRA_REQUEST_PROJECTION = "requestProjection"
    }
}
