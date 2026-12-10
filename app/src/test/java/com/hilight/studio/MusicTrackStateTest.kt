package com.hilight.studio

import android.media.session.PlaybackState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicTrackStateTest {

    private val red = intArrayOf(0xFFFF0000.toInt())
    private val blue = intArrayOf(0xFF0000FF.toInt())

    @Test
    fun `a new track bumps the serial and exposes its palette`() {
        val s = MusicTrackState()
        assertEquals(0, s.view().serial)
        s.onTrack("a", red, playing = true)
        assertEquals(1, s.view().serial)
        assertArrayEquals(red, s.view().palette)
        s.onTrack("b", blue, playing = true)
        assertEquals(2, s.view().serial)
        assertArrayEquals(blue, s.view().palette)
    }

    @Test
    fun `art arriving late for the same track is not a track change`() {
        val s = MusicTrackState()
        s.onTrack("a", null, playing = true)
        assertNull(s.view().palette)
        s.onTrack("a", red, playing = true)
        assertEquals(1, s.view().serial)
        assertArrayEquals(red, s.view().palette)
    }

    @Test
    fun `pausing drops the palette so the ring falls back to rainbow, resuming is not a change`() {
        val s = MusicTrackState()
        s.onTrack("a", red, playing = true)
        s.onTrack("a", red, playing = false)
        assertNull(s.view().palette)
        assertEquals(1, s.view().serial)
        s.onTrack("a", red, playing = true)
        assertArrayEquals(red, s.view().palette)
        assertEquals(1, s.view().serial)
    }

    @Test
    fun `no session clears the palette and the next track counts as a change`() {
        val s = MusicTrackState()
        s.onTrack("a", red, playing = true)
        s.onNoSession()
        assertNull(s.view().palette)
        assertTrue(s.view().access)
        s.onTrack("a", red, playing = true)
        assertEquals(2, s.view().serial)
    }

    @Test
    fun `denied access is reported and yields no palette`() {
        val s = MusicTrackState()
        s.onTrack("a", red, playing = true)
        s.onAccessDenied()
        assertFalse(s.view().access)
        assertNull(s.view().palette)
    }

    @Test
    fun `the view hands out copies, not the live array`() {
        val s = MusicTrackState()
        s.onTrack("a", red, playing = true)
        s.view().palette!![0] = 0
        assertArrayEquals(red, s.view().palette)
        val input = red.copyOf()
        s.onTrack("b", input, playing = true)
        input[0] = 0
        assertArrayEquals(red, s.view().palette)
    }

    @Test
    fun `track identity prefers the app's media id and ignores tracks with no tags at all`() {
        assertEquals("pkg#42", MusicTrackKey.of("pkg", "42", "Song", "Artist", "Album", 100))
        assertEquals("pkg|Song|Artist|Album|100", MusicTrackKey.of("pkg", null, "Song", "Artist", "Album", 100))
        assertEquals("pkg|Song|Artist|Album|100", MusicTrackKey.of("pkg", " ", "Song", "Artist", "Album", 100))
        assertNull(MusicTrackKey.of("pkg", null, null, "", null, 0))
        // The same title from a different app is a different track.
        assertFalse(
            MusicTrackKey.of("a", null, "S", "A", "B", 1) == MusicTrackKey.of("b", null, "S", "A", "B", 1)
        )
    }

    @Test
    fun `only audibly playing states count as playing`() {
        assertTrue(MusicTrackKey.isPlaying(PlaybackState.STATE_PLAYING))
        assertTrue(MusicTrackKey.isPlaying(PlaybackState.STATE_BUFFERING))
        assertFalse(MusicTrackKey.isPlaying(PlaybackState.STATE_PAUSED))
        assertFalse(MusicTrackKey.isPlaying(PlaybackState.STATE_STOPPED))
        assertFalse(MusicTrackKey.isPlaying(PlaybackState.STATE_NONE))
    }
}
