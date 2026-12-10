package com.hilight.studio

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: Music Mode on/off.
 *
 * Turning it on opens [MusicLaunchActivity] (collapsing the panel) because only a visible activity
 * may start microphone capture; turning it off is immediate.
 */
class MusicTile : TileService() {

    private val store by lazy { Store.get(this) }

    override fun onStartListening() {
        super.onStartListening()
        store.refreshStatus()
        render()
    }

    override fun onClick() {
        super.onClick()
        if (store.musicActive.value) {
            store.stopMusic(MusicStopReason.USER)
            render()
            return
        }
        val intent = Intent(this, MusicLaunchActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        startActivityAndCollapse(pending)
    }

    private fun render() {
        val tile = qsTile ?: return
        val on = store.musicActive.value
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.music_tile_label)
        val live = store.musicLive.value
        tile.subtitle = when {
            !on -> getString(R.string.tile_off)
            else -> getString(store.music.value.style.labelRes) + " · " + getString(live.feed.labelRes)
        }
        tile.updateTile()
    }

    companion object {
        fun refresh(ctx: Context) {
            runCatching {
                requestListeningState(ctx, ComponentName(ctx, MusicTile::class.java))
            }
        }
    }
}
