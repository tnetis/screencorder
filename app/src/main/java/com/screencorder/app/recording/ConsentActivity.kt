package com.screencorder.app.recording

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Transparent trampoline launched by the Quick Settings tile.
 *
 * A tile cannot show the MediaProjection consent dialog itself, so this
 * activity: (1) loads the saved settings, (2) requests RECORD_AUDIO first
 * when the saved configuration needs it, (3) shows the system capture
 * consent, and (4) starts [RecordingService] with the one-time token.
 * It finishes immediately afterwards and never enters the recents list.
 */
class ConsentActivity : ComponentActivity() {

    private val settingsRepository by lazy { SettingsRepository(this) }
    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private var pendingSettings: RecordingSettings? = null

    companion object {
        /** QS tile mode: only show the floating capsule, do not record yet. */
        const val EXTRA_CAPSULE_ONLY = "capsule_only"
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val settings = pendingSettings
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null && settings != null) {
            val intent = Intent(this, RecordingService::class.java).setAction(
                RecordingService.ACTION_START,
            )
            RecordingService.putRecordingRequest(intent, result.resultCode, data, settings)
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "Grabación cancelada: permiso denegado", Toast.LENGTH_LONG).show()
            restoreCapsuleIfAvailable()
        }
        finish()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchProjectionConsent()
        } else {
            Toast.makeText(
                this,
                "Se necesita el permiso de audio para grabar con sonido",
                Toast.LENGTH_LONG,
            ).show()
            restoreCapsuleIfAvailable()
            finish()
        }
    }

    /** Brings the idle capsule back if the consent flow was cancelled/failed. */
    private fun restoreCapsuleIfAvailable() {
        if (!Settings.canDrawOverlays(this)) return
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, RecordingService::class.java).setAction(
                    RecordingService.ACTION_SHOW_CAPSULE,
                ),
            )
        } catch (_: Exception) {
            // Service already gone: user can reopen the capsule from the tile.
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra(EXTRA_CAPSULE_ONLY, false)) {
            if (!Settings.canDrawOverlays(this)) {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                } catch (_: Exception) {
                    // No settings app available: nothing else we can do.
                }
            } else {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, RecordingService::class.java).setAction(
                        RecordingService.ACTION_SHOW_CAPSULE,
                    ),
                )
            }
            finish()
            return
        }
        lifecycleScope.launch {
            val settings = settingsRepository.settings.first()
            pendingSettings = settings
            val needsAudioPermission = settings.usesAudio &&
                ContextCompat.checkSelfPermission(
                    this@ConsentActivity,
                    Manifest.permission.RECORD_AUDIO,
                ) != PackageManager.PERMISSION_GRANTED
            if (needsAudioPermission) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                launchProjectionConsent()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun launchProjectionConsent() {
        projectionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
    }
}
