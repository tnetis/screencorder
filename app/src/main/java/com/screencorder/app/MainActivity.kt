package com.screencorder.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.screencorder.app.data.RecordingItem
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.RecordingsRepository
import com.screencorder.app.data.SettingsRepository
import com.screencorder.app.recording.RecordingService
import com.screencorder.app.ui.HomeScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val settingsRepository by lazy { SettingsRepository(this) }
    private val recordingsRepository by lazy { RecordingsRepository(this) }
    private val mediaProjectionManager by lazy {
        getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is dark by design (like the system recorder settings page):
        // force dark system-bar styles so icons stay light over dark surfaces
        // even when the device itself is in light mode.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                RecordingApp(lifecycle)
            }
        }
    }

    // getString is used inside event callbacks, not during composition.
    @Suppress("DEPRECATION")
    @SuppressLint("LocalContextGetResourceValueCall")
    @Composable
    private fun RecordingApp(lifecycle: Lifecycle) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        var settings by remember { mutableStateOf(RecordingSettings.DEFAULT) }
        var isRecording by remember { mutableStateOf(RecordingService.isRecording) }
        var isPaused by remember { mutableStateOf(RecordingService.isPaused) }
        var recordings by remember { mutableStateOf<List<RecordingItem>>(emptyList()) }
        var message by remember { mutableStateOf<String?>(null) }

        suspend fun reloadRecordings() {
            recordings = recordingsRepository.listRecordings()
        }

        fun playRecording(item: RecordingItem) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(item.uri, "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                message = context.getString(
                    R.string.error_no_video_player,
                    e.message ?: e.javaClass.simpleName,
                )
            }
        }

        fun shareRecording(item: RecordingItem) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, item.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                context.startActivity(
                    Intent.createChooser(intent, context.getString(R.string.share_recording_chooser)),
                )
            } catch (e: Exception) {
                message = context.getString(
                    R.string.error_share_failed,
                    e.message ?: e.javaClass.simpleName,
                )
            }
        }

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
                message = context.getString(R.string.recording_cancelled_permission_denied)
            }
        }

        val audioPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                projectionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
            } else {
                message = context.getString(R.string.audio_permission_required)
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
            reloadRecordings()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            // Poll only while the screen is resumed: no work in background.
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var wasRecording = RecordingService.isRecording
                while (true) {
                    isRecording = RecordingService.isRecording
                    isPaused = RecordingService.isPaused
                    if (wasRecording && !isRecording) {
                        reloadRecordings()
                    }
                    wasRecording = isRecording
                    delay(500)
                }
            }
        }

        HomeScreen(
            settings = settings,
            isRecording = isRecording,
            isPaused = isPaused,
            recordings = recordings,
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
            onPause = {
                context.startService(
                    Intent(context, RecordingService::class.java).setAction(
                        RecordingService.ACTION_PAUSE,
                    ),
                )
            },
            onResume = {
                context.startService(
                    Intent(context, RecordingService::class.java).setAction(
                        RecordingService.ACTION_RESUME,
                    ),
                )
            },
            onStop = {
                context.startService(
                    Intent(context, RecordingService::class.java).setAction(
                        RecordingService.ACTION_STOP,
                    ),
                )
            },
            onPlay = { playRecording(it) },
            onShare = { shareRecording(it) },
            onDelete = { item ->
                scope.launch {
                    recordingsRepository.deleteRecording(item.uri)
                    reloadRecordings()
                }
            },
            onRefreshRecordings = {
                scope.launch { reloadRecordings() }
            },
            onBack = {
                (context as? Activity)?.finish()
            },
        )
    }
}
