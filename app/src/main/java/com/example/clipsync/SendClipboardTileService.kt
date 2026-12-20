package com.example.clipsync

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile for one-tap phone -> laptop clipboard sending.
 * Launches the invisible ClipboardSendActivity and collapses the shade so
 * it can gain window focus to read the clipboard on Android 10+.
 */
class SendClipboardTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, ClipboardSendActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                3,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val hasDevice = DeviceStore(this).selected() != null
        val connected = ClipSyncService.snapshot().status == SessionStatus.CONNECTED

        tile.label = "Send clipboard"
        tile.state = if (hasDevice && connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !hasDevice -> "Not paired"
                connected -> "Connected"
                else -> "Tap to send"
            }
        }
        tile.updateTile()
    }
}