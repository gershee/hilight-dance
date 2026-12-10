package com.hilight.studio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.hilight.core.MusicFrameServer

/**
 * App side of the loopback music stream to an adb- or root-started renderer.
 *
 * Confined to the music thread ([push], [close]); [closeAsync] may be called from anywhere. Reads
 * the port and token from the helper's status file, reconnects at most once a second, and treats
 * every failure as "try again later" so a restarting helper never breaks the audio loop.
 */
class MusicLink(private val ctx: Context) {

    enum class Result(val code: String, val ok: Boolean) {
        OK_SHIZUKU("shizuku", true),
        OK_SOCKET("socket", true),
        CONNECTING("connecting", false),
        /** The running helper publishes no music endpoint (an old helper, or bind failed). */
        NO_ENDPOINT("no-stream", false),
        FAILED("failed", false),
        NO_RENDERER("none", false),
        INACTIVE("off", false),
    }

    @Volatile private var client: MusicFrameServer.Client? = null
    private var nextAttemptMs = 0L
    private var connectedPort = -1
    @Volatile private var closeRequested = false

    fun push(colors: IntArray): Result {
        if (closeRequested) {
            closeRequested = false
            close()
        }
        val now = SystemClock.elapsedRealtime()
        client?.let { c ->
            if (c.send(colors)) return Result.OK_SOCKET
            Log.i(TAG, "music stream: send failed on port $connectedPort, reconnecting")
            close()
            nextAttemptMs = now + RETRY_FAST_MS
        }
        if (now < nextAttemptMs) return Result.CONNECTING
        nextAttemptMs = now + RETRY_MS
        val endpoint = Bridge.readMusicEndpoint(ctx) ?: return Result.NO_ENDPOINT
        val fresh = MusicFrameServer.Client.connect(endpoint.port, endpoint.token, CONNECT_TIMEOUT_MS)
            ?: run {
                Log.w(TAG, "music stream: connect to 127.0.0.1:${endpoint.port} refused or failed")
                return Result.FAILED
            }
        Log.i(TAG, "music stream: connected to renderer ${endpoint.rendererInstanceId} on ${endpoint.port}")
        client = fresh
        connectedPort = endpoint.port
        return if (fresh.send(colors)) Result.OK_SOCKET else Result.FAILED
    }

    /** Music thread only. */
    fun close() {
        val c = client ?: return
        client = null
        connectedPort = -1
        runCatching { c.close() }
    }

    /** Any thread: the next [push] (or the service's own teardown) closes the socket. */
    fun closeAsync() {
        closeRequested = true
    }

    companion object {
        private const val TAG = "HiLightMusic"
        private const val RETRY_MS = 1_000L
        private const val RETRY_FAST_MS = 200L
        private const val CONNECT_TIMEOUT_MS = 300
    }
}
