package com.hilight.studio

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.scale
import androidx.core.net.toUri
import com.hilight.core.AlbumPalette

/**
 * What Music Mode knows about the track that is playing: a serial that moves when the track
 * changes, and the colours of its artwork. Pure state with no framework types, so the rules are
 * unit-testable; [MusicMedia] feeds it from the real MediaSession.
 *
 * Reads come from the 30 Hz music loop, writes from the media callback thread.
 */
class MusicTrackState {
    class View(val serial: Int, val palette: IntArray?, val access: Boolean)

    private val lock = Any()
    private var lastKey: String? = null
    private var serial = 0
    private var palette: IntArray? = null
    private var access = true

    /**
     * A session reported its current track. [playing] false means nothing is audibly playing: the
     * palette is dropped so the ring falls back to rainbow, though the track identity is kept so
     * pausing and resuming the same track is not a track change.
     */
    fun onTrack(key: String?, palette: IntArray?, playing: Boolean) {
        synchronized(lock) {
            access = true
            if (key != null && key != lastKey) {
                lastKey = key
                serial++
            }
            this.palette = if (playing) palette?.copyOf() else null
        }
    }

    /** No session at all (nothing running, or all sessions ended). */
    fun onNoSession() {
        synchronized(lock) {
            access = true
            lastKey = null
            palette = null
        }
    }

    /** Notification access is missing: no track information is available. */
    fun onAccessDenied() {
        synchronized(lock) {
            access = false
            lastKey = null
            palette = null
        }
    }

    fun view(): View = synchronized(lock) { View(serial, palette?.copyOf(), access) }
}

/** Pure helpers that choose and describe a track out of what a session reports. */
object MusicTrackKey {
    /** Stable identity of a track: the app's own media id when it gives one, else its tags. */
    fun of(pkg: String?, mediaId: String?, title: String?, artist: String?, album: String?, durationMs: Long): String? {
        val id = mediaId?.takeIf { it.isNotBlank() }
        if (id != null) return "${pkg.orEmpty()}#$id"
        if (title.isNullOrBlank() && artist.isNullOrBlank() && album.isNullOrBlank()) return null
        return "${pkg.orEmpty()}|${title.orEmpty()}|${artist.orEmpty()}|${album.orEmpty()}|$durationMs"
    }

    /** True for a playback state that is audibly (or imminently) producing sound. */
    fun isPlaying(state: Int): Boolean =
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_FAST_FORWARDING || state == PlaybackState.STATE_REWINDING
}

/**
 * Watches the active MediaSessions while a music session runs and reports the current track's
 * artwork palette and track changes into a [MusicTrackState].
 *
 * Reading other apps' sessions needs notification-listener access, which the app already asks for
 * (notification rules); [NotificationTrigger] is the listener component. Without access the state
 * says so and Music Mode keeps working with rainbow colours and energy-only shuffle.
 * Nothing here records audio or content; only the track's title/artist (for identity) and a
 * 48x48 reduction of its cover are looked at, and none of it is stored or sent anywhere.
 */
class MusicMedia(
    private val ctx: Context,
    private val state: MusicTrackState,
    /** Called with true when a session is playing, false otherwise (Always-on deep idle wake). */
    private val onPlaying: ((Boolean) -> Unit)? = null,
) {

    private val thread = HandlerThread("hilight-music-media").apply { start() }
    private val handler = Handler(thread.looper)
    private val component = ComponentName(ctx, NotificationTrigger::class.java)
    private val manager: MediaSessionManager? = ctx.getSystemService(MediaSessionManager::class.java)

    private var controllers: List<MediaController> = emptyList()
    private var started = false
    private var cachedArt: Bitmap? = null
    private var cachedArtKey: String? = null
    private var cachedPalette: IntArray? = null

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        rebind(list.orEmpty())
    }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
        override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
        override fun onSessionDestroyed() = refresh()
    }

    fun start() {
        handler.post {
            if (started) return@post
            started = true
            if (!hasAccess(ctx)) {
                state.onAccessDenied()
                return@post
            }
            val m = manager
            if (m == null) {
                state.onNoSession()
                return@post
            }
            try {
                m.addOnActiveSessionsChangedListener(sessionsListener, component, handler)
                rebind(m.getActiveSessions(component))
            } catch (e: SecurityException) {
                AppLog.w(TAG, "no notification-listener access for media sessions", e)
                state.onAccessDenied()
            } catch (t: Throwable) {
                AppLog.w(TAG, "media session watch failed", t)
                state.onNoSession()
            }
        }
    }

    fun stop() {
        handler.post {
            started = false
            runCatching { manager?.removeOnActiveSessionsChangedListener(sessionsListener) }
            controllers.forEach { runCatching { it.unregisterCallback(callback) } }
            controllers = emptyList()
            cachedArt = null
            cachedPalette = null
            cachedArtKey = null
            state.onNoSession()
            thread.quitSafely()
        }
    }

    private fun rebind(list: List<MediaController>) {
        controllers.forEach { runCatching { it.unregisterCallback(callback) } }
        controllers = list
        list.forEach { runCatching { it.registerCallback(callback, handler) } }
        refresh()
    }

    /** Prefer a session that is playing; the order Android reports is most-recent first. */
    private fun refresh() {
        if (!started) return
        val playing = controllers.firstOrNull { c ->
            MusicTrackKey.isPlaying(runCatching { c.playbackState?.state }.getOrNull() ?: PlaybackState.STATE_NONE)
        }
        runCatching { onPlaying?.invoke(playing != null) }
        val c = playing ?: controllers.firstOrNull()
        if (c == null) {
            state.onNoSession()
            return
        }
        val md = runCatching { c.metadata }.getOrNull()
        val key = MusicTrackKey.of(
            c.packageName,
            md?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
            md?.getString(MediaMetadata.METADATA_KEY_TITLE),
            md?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            md?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
        )
        val palette = if (playing != null && md != null) paletteFor(key, md) else null
        state.onTrack(key, palette, playing != null)
    }

    private fun paletteFor(key: String?, md: MediaMetadata): IntArray? {
        val art = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON,
        ).firstNotNullOfOrNull { runCatching { md.getBitmap(it) }.getOrNull() }
        if (art != null) {
            if (art === cachedArt && key == cachedArtKey) return cachedPalette
            val pal = runCatching { AlbumPalette.extract(pixelsOf(art), PALETTE_COLORS) }.getOrNull()
            cachedArt = art
            cachedArtKey = key
            cachedPalette = pal
            return pal
        }
        // Some apps only give a content:// URI. Same key as last time = same cover.
        if (key != null && key == cachedArtKey && cachedArt == null) return cachedPalette
        val uri = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
        ).firstNotNullOfOrNull { md.getString(it)?.takeIf(String::isNotBlank) }
        val pal = uri?.let { runCatching { AlbumPalette.extract(pixelsFromUri(it), PALETTE_COLORS) }.getOrNull() }
        cachedArt = null
        cachedArtKey = key
        cachedPalette = pal
        return pal
    }

    private fun pixelsFromUri(raw: String): IntArray? {
        val uri = raw.toUri()
        // Only local providers: this never reaches out to the network.
        if (uri.scheme != "content" && uri.scheme != "file") return null
        val resolver = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= SIZE && bounds.outHeight / (sample * 2) >= SIZE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        return try { pixelsOf(bmp) } finally { bmp.recycle() }
    }

    companion object {
        private const val TAG = "HiLightMedia"
        private const val SIZE = 48
        private const val PALETTE_COLORS = 4

        /** Whether the notification listener (which also unlocks other apps' sessions) is enabled. */
        fun hasAccess(ctx: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

        /** 48x48 ARGB reduction of [bmp], or null if it cannot be read (e.g. recycled). */
        internal fun pixelsOf(bmp: Bitmap): IntArray? {
            if (bmp.isRecycled) return null
            val soft = if (bmp.config == Bitmap.Config.HARDWARE) {
                bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                bmp
            }
            val scaled = soft.scale(SIZE, SIZE, true)
            val out = IntArray(SIZE * SIZE)
            scaled.getPixels(out, 0, SIZE, 0, 0, SIZE, SIZE)
            if (scaled !== soft) scaled.recycle()
            if (soft !== bmp) soft.recycle()
            return out
        }
    }
}
