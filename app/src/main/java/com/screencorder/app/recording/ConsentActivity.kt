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
import com.screencorder.app.R
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Transparent trampoline used for the two consent flows:
 *
 * 1. Opening the floating capsule (QS tile / settings): obtains the
 *    MediaProjection consent right away and hands the token to the idle
 *    capsule service ([RecordingService.ACTION_SHOW_CAPSULE_WITH_TOKEN]).
 *    The session then stays alive, so tapping the red circle on the capsule
 *    only runs the 3s countdown and starts recording — no dialog, no app UI.
 * 2. Starting a recording directly (audio permission missing, or the
 *    projection session was lost): requests RECORD_AUDIO if needed and the
 *    system capture consent, then starts [RecordingService] with the token.
 */
class ConsentActivity : ComponentActivity() {

    private val settingsRepository by lazy { SettingsRepository(this) }
    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private var pendingSettings: RecordingSettings? = null
    private var capsuleMode = false

    companion object {
        const val EXTRA_CAPSULE_ONLY = "capsule_only"
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (capsuleMode) {
            if (result.resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, RecordingService::class.java).setAction(
                    RecordingService.ACTION_SHOW_CAPSULE_WITH_TOKEN,
                )
                RecordingService.putProjectionToken(intent, result.resultCode, data)
                ContextCompat.startForegroundService(this, intent)
            } else {
                // Captured cancelled while opening the capsule: still show it.
                restoreCapsuleIfAvailable()
            }
            finish()
            return@registerForActivityResult
        }
        val settings = pendingSettings
        if (result.resultCode == RESULT_OK && data != null && settings != null) {
            val intent = Intent(this, RecordingService::class.java).setAction(
                RecordingService.ACTION_START,
            )
            RecordingService.putRecordingRequest(intent, result.resultCode, data, settings)
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(
                this,
                getString(R.string.recording_cancelled_permission_denied),
                Toast.LENGTH_LONG,
            ).show()
            restoreCapsuleIfAvailable()
        }
        finish()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchProjectionConsent()
        } else if (capsuleMode) {
            // Capsule still opens; the red circle will ask again when needed.
            restoreCapsuleIfAvailable()
            finish()
        } else {
            Toast.makeText(
                this,
                getString(R.string.audio_permission_required),
                Toast.LENGTH_LONG,
            ).show()
            restoreCapsuleIfAvailable()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        capsuleMode = intent.getBooleanExtra(EXTRA_CAPSULE_ONLY, false)
        if (capsuleMode) {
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

    @Suppress("DEPRECATION")
    private fun launchProjectionConsent() {
        projectionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
    }
}
