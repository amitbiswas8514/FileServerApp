package com.fileserver.app

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

/**
 * Quick Settings Tile allowing users to toggle the WiFi File Server
 * ON/OFF directly from the Android Quick Settings shade.
 */
@RequiresApi(Build.VERSION_CODES.N)
class FileServerTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val running = FileServerService.isServerRunning
        val intent = Intent(this, FileServerService::class.java).apply {
            action = if (running) FileServerService.ACTION_STOP else FileServerService.ACTION_START
        }

        if (running) {
            startService(intent)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        // Optimistic UI update
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.label = if (running) "File Server" else "File Server (ON)"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "Tap to start" else "Running"
        }
        tile.updateTile()
    }

    private fun updateTileState() {
        val running = FileServerService.isServerRunning
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (running) "File Server (ON)" else "File Server"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "Running" else "Tap to start"
        }
        tile.updateTile()
    }
}
