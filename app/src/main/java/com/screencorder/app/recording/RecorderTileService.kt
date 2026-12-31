package com.screencorder.app.recording

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.screencorder.app.R

/**
 * Quick Settings tile ("Grabar pantalla") in the status-bar shade.
 *
 * Tap behaviour:
 *  - Not recording  → opens [ConsentActivity] (audio permission if the saved
 *    configuration needs it, then the system capture consent) and starts.
 *  - Recording      → stops the recording.
 *  - Paused         → resumes it.
 *
 * The tile is refreshed via [refresh] whenever the recording state changes,
 * so its state/subtitle always match reality (ACTIVE_TILE is declared in
 * the manifest).
 */
class RecorderTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        when {
            RecordingService.isPaused -> sendServiceAction(RecordingService.ACTION_RESUME)
            RecordingService.isRecording -> sendServiceAction(RecordingService.ACTION_STOP)
            !RecordingService.isCapsuleActive -> launchConsent()
            else -> Unit // Capsule already open: nothing to do.
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_record)
        tile.label = getString(R.string.tile_label)
        tile.subtitle = getString(
            when {
                RecordingService.isPaused -> R.string.tile_subtitle_paused
                RecordingService.isRecording -> R.string.tile_subtitle_recording
                else -> R.string.tile_subtitle_idle
            },
        )
        tile.state = when {
            RecordingService.isPaused -> Tile.STATE_ACTIVE // subtitle says "En pausa"
            RecordingService.isRecording -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, RecordingService::class.java).setAction(action)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
            // Service already finished between the check and the tap.
        }
    }

    // The Intent overload is required below API 34 (PendingIntent version
    // does not exist there), hence the targeted lint suppression.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchConsent() {
        val intent = Intent(this, ConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // The tile only opens the floating capsule; recording starts
            // when the user taps the red circle on it.
            putExtra(ConsentActivity.EXTRA_CAPSULE_ONLY, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CONSENT,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val REQUEST_CONSENT = 7

        /** Asks the system to re-bind listening tiles so they refresh. */
        fun refresh(context: Context) {
            try {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, RecorderTileService::class.java),
                )
            } catch (_: Exception) {
                // Tile not added by the user yet: nothing to refresh.
            }
        }
    }
}
