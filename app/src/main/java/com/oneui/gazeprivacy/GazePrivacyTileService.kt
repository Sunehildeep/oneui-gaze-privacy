package com.oneui.gazeprivacy

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class GazePrivacyTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = Prefs(this)
        val hasCamera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
            return
        }

        val next = !prefs.enabled
        prefs.enabled = next
        if (next) {
            GazeMonitorService.start(this)
        } else {
            GazeMonitorService.stop(this)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val prefs = Prefs(this)
        val hasCamera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        tile.icon = Icon.createWithResource(this, R.drawable.ic_eye_shield)
        tile.label = "Gaze Privacy"
        tile.state = when {
            !hasCamera -> Tile.STATE_INACTIVE
            prefs.enabled -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.subtitle = when {
            !hasCamera -> "Setup needed"
            !prefs.enabled -> "Off"
            LiveServiceState.peepActive -> "Peep detected"
            LiveServiceState.cameraState == GazeCameraMonitor.CameraState.ACTIVE -> "Watching"
            LiveServiceState.statusText != "Off" -> LiveServiceState.statusText
            else -> prefs.triggerMode.label
        }
        tile.updateTile()
    }
}
