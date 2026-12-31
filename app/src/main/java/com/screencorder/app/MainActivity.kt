package com.screencorder.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.SettingsRepository
import com.screencorder.app.recording.RecordingService
import com.screencorder.app.ui.HomeScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val settingsRepository by lazy { SettingsRepository(this) }
    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                RecordingApp()
            }
        }
    }

    @Suppress("DEPRECATION") // createScreenCaptureIntent() with no config still works.
    @Composable
    private fun RecordingApp() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        var settings by remember { mutableStateOf(RecordingSettings.DEFAULT) }
        var isRecording by remember { mutableStateOf(RecordingService.isRecording) }
        var message by remember { mutableStateOf<String?>(null) }

        val projectionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                val intent = Intent(context, RecordingService::class.java).setAction(
                    RecordingService.ACTION_START,
                )
                RecordingService.putRecordingRequest(intent, result.resultCode, data, settings)
                ContextCompat.startForegroundService(context, intent)
                message = null
            } else {
                message = "Grabación cancelada: permiso denegado"
            }
        }

        val audioPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                projectionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
            } else {
                message = "Se necesita el permiso de audio para grabar con sonido"
            }
        }

        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { /* Recording works either way; the notification may just be hidden. */ }

        fun hasPermission(permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED

        LaunchedEffect(Unit) {
            settings = settingsRepository.settings.first()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            while (true) {
                isRecording = RecordingService.isRecording
                delay(400)
            }
        }

        HomeScreen(
            settings = settings,
            isRecording = isRecording,
            message = message,
            onSettingsChange = { changed ->
                settings = changed
                scope.launch { settingsRepository.save(changed) }
            },
            onRecord = {
                message = null
                if (settings.usesAudio && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    projectionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
                }
            },
            onStop = {
                context.startService(
                    Intent(context, RecordingService::class.java).setAction(
                        RecordingService.ACTION_STOP,
                    ),
                )
            },
        )
    }
}
