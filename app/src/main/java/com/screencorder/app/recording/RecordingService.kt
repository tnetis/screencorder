package com.screencorder.app.recording

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.screencorder.app.MainActivity
import com.screencorder.app.R
import com.screencorder.app.data.AudioSourceMode
import com.screencorder.app.data.FrameRate
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.ResolutionMode
import com.screencorder.app.data.SettingsRepository
import com.screencorder.app.data.VideoCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Foreground service that owns the recording engine and the floating capsule.
 *
 * Android 14+ contract implemented here:
 *  - `startForeground()` is called **before** `getMediaProjection(...)`.
 *  - The foreground-service type is dynamic: `mediaProjection` alone, or
 *    `mediaProjection | microphone` when audio is being captured.
 *  - The one-time `MediaProjection` token obtained by the activity is
 *    consumed exactly once; the session is then kept in [ProjectionSession]
 *    so the capsule can start further recordings without a new dialog.
 */
class RecordingService : Service() {

    private var engine: ScreenRecorderEngine? = null
    private var startedAtMs: Long = 0L
    private var screenOffReceiver: BroadcastReceiver? = null
    private var activeSummary: String? = null
    private var activeForegroundType: Int =
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    private var capsuleActive = false
    private var recordingStartedAtMs = 0L
    private var pauseStartedAtMs = 0L
    private var pausedTotalMs = 0L
    private lateinit var capsule: CapsuleOverlay

    override fun onCreate() {
        super.onCreate()
        capsule = CapsuleOverlay(
            context = this,
            listener = object : CapsuleOverlay.Listener {
                override fun onRecordTapped() = onCapsuleRecordTap()

                override fun onStopTapped() = stopRecording()

                override fun onSettingsTapped() {
                    startActivity(
                        Intent(this@RecordingService, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }

                override fun onRecordingsTapped() = openRecordingsFolder()

                override fun onClosed() {
                    capsuleActive = false
                    isCapsuleActive = false
                    ProjectionSession.release()
                    capsule.hide()
                    stopSelf()
                }
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                refreshForegroundIfRecording()
                stopRecording()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                refreshForegroundIfRecording()
                engine?.pause()
                return START_STICKY
            }
            ACTION_RESUME -> {
                refreshForegroundIfRecording()
                engine?.resume()
                return START_STICKY
            }
            ACTION_SHOW_CAPSULE, ACTION_SHOW_CAPSULE_WITH_TOKEN -> {
                if (engine == null) {
                    showCapsuleService(intent)
                }
                return START_STICKY
            }
            ACTION_HIDE_CAPSULE -> {
                capsuleActive = false
                isCapsuleActive = false
                ProjectionSession.release()
                capsule.hide()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (engine != null) return START_STICKY
                startRecording(intent)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        isRecording = false
        isPaused = false
        unregisterScreenOffReceiver()
        capsule.destroy()
        RecorderTileService.refresh(this)
        val currentEngine = engine
        engine = null
        capsuleActive = false
        isCapsuleActive = false
        if (currentEngine != null) {
            // stop() joins encoder/audio threads: never block the main thread.
            // The projection session is released once the engine finished.
            try {
                Thread {
                    try {
                        currentEngine.stop()
                    } finally {
                        ProjectionSession.release()
                    }
                }.start()
            } catch (_: Exception) {
                ProjectionSession.release()
            }
        } else {
            ProjectionSession.release()
        }
        super.onDestroy()
    }

    private fun startRecording(intent: Intent?) {
        val settings = settingsFromIntent(intent)
        @Suppress("DEPRECATION")
        val resultData: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, RESULT_CANCELED_FALLBACK)
            ?: RESULT_CANCELED_FALLBACK
        if (resultData == null) {
            stopSelf()
            return
        }
        beginRecording(
            settings = settings,
            resultCode = resultCode,
            resultData = resultData,
            existingProjection = null,
        )
    }

    /**
     * Starts the engine either with a projection just obtained from the
     * system consent token ([existingProjection] == null) or with the
     * session kept alive between recordings by [ProjectionSession].
     */
    private fun beginRecording(
        settings: RecordingSettings,
        resultCode: Int,
        resultData: Intent?,
        existingProjection: MediaProjection?,
    ) {
        val metricsForSummary = resources.displayMetrics
        val resolvedForSummary = EncoderCapabilities.resolve(
            settings,
            metricsForSummary.widthPixels,
            metricsForSummary.heightPixels,
        )
        activeSummary = settings.summaryLine(resolvedForSummary.width, resolvedForSummary.height)
        createNotificationChannel()

        // Must run before getMediaProjection() on Android 14+.
        val foregroundType = if (settings.usesAudio) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        startedAtMs = System.currentTimeMillis()
        activeForegroundType = foregroundType
        startForeground(
            NOTIFICATION_ID,
            buildNotification(startedAtMs),
            foregroundType,
        )

        val mediaProjection: MediaProjection? = if (existingProjection != null) {
            existingProjection
        } else {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val obtained: MediaProjection? = try {
                manager.getMediaProjection(resultCode, resultData ?: return)
            } catch (e: Exception) {
                finishWithError(getString(R.string.error_capture_start_failed, e.message))
                return
            }
            if (obtained != null) {
                ProjectionSession.set(obtained)
            }
            obtained
        }
        if (mediaProjection == null) {
            finishWithError(getString(R.string.error_capture_invalid_token))
            return
        }

        val recorder = ScreenRecorderEngine(
            context = this,
            requestedSettings = settings,
            mediaProjection = mediaProjection,
            listener = object : ScreenRecorderEngine.Listener {
                override fun onStarted() {
                    isRecording = true
                    recordingStartedAtMs = System.currentTimeMillis()
                    pauseStartedAtMs = 0L
                    pausedTotalMs = 0L
                    RecorderTileService.refresh(this@RecordingService)
                    // Capsule returns in its recording state (stop + timer).
                    // It stays visible only if the system accepts excluding
                    // it from the capture, so it never appears in the video.
                    capsule.showRecording { currentElapsedMs() }
                }

                override fun onFinished(uri: android.net.Uri) {
                    val summary = activeSummary
                    activeSummary = null
                    isRecording = false
                    isPaused = false
                    engine = null
                    unregisterScreenOffReceiver()
                    runOnMain {
                        if (capsuleActive) {
                            returnToIdleCapsule()
                        } else {
                            capsule.hide()
                            RecorderTileService.refresh(this@RecordingService)
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                    showToast(
                        if (summary != null) {
                            getString(R.string.notification_recording_saved_summary, summary)
                        } else {
                            getString(R.string.recording_saved_toast)
                        },
                    )
                }

                override fun onError(message: String, cause: Throwable?) {
                    finishWithError(message)
                }

                override fun onWarning(message: String) {
                    showToast(message)
                }

                override fun onPaused() {
                    isPaused = true
                    pauseStartedAtMs = System.currentTimeMillis()
                    refreshNotification()
                    RecorderTileService.refresh(this@RecordingService)
                }

                override fun onResumed() {
                    if (pauseStartedAtMs > 0) {
                        pausedTotalMs += System.currentTimeMillis() - pauseStartedAtMs
                        pauseStartedAtMs = 0L
                    }
                    isPaused = false
                    refreshNotification()
                    RecorderTileService.refresh(this@RecordingService)
                }
            },
        )
        engine = recorder
        // Remove the capsule BEFORE the VirtualDisplay is created.
        capsule.hide()
        try {
            recorder.start()
            registerScreenOffReceiverIfNeeded(settings)
        } catch (e: Exception) {
            engine = null
            finishWithError(
                getString(R.string.error_record_failed, e.message ?: e.javaClass.simpleName),
            )
        }
    }

    private fun currentElapsedMs(): Long {
        val now = System.currentTimeMillis()
        var elapsed = now - recordingStartedAtMs - pausedTotalMs
        if (isPaused && pauseStartedAtMs > 0) {
            elapsed -= now - pauseStartedAtMs
        }
        return elapsed.coerceAtLeast(0L)
    }

    /**
     * Optional "finish when the screen locks" behaviour: a receiver for
     * ACTION_SCREEN_OFF lives only for the duration of one recording.
     */
    private fun registerScreenOffReceiverIfNeeded(settings: RecordingSettings) {
        if (!settings.stopOnScreenOff || screenOffReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    stopRecording()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }
            screenOffReceiver = receiver
        } catch (_: Exception) {
            // Receiver registration is best-effort; recording continues anyway.
        }
    }

    private fun unregisterScreenOffReceiver() {
        val receiver = screenOffReceiver ?: return
        screenOffReceiver = null
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
            // Already unregistered.
        }
    }

    /**
     * Re-asserts foreground state when an external action (QS tile) targets
     * the already-running service via startForegroundService().
     */
    private fun refreshForegroundIfRecording() {
        if (engine == null) return
        try {
            startForeground(NOTIFICATION_ID, buildNotification(startedAtMs), activeForegroundType)
        } catch (_: Exception) {
            // Service is finishing anyway.
        }
    }

    // ------------------------------------------------------------ capsule

    private fun showCapsuleService(intent: Intent? = null) {
        createNotificationChannel()
        @Suppress("DEPRECATION")
        val tokenData: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        val tokenCode = intent?.getIntExtra(EXTRA_RESULT_CODE, RESULT_CANCELED_FALLBACK)
            ?: RESULT_CANCELED_FALLBACK
        if (tokenData != null) {
            // Consent just granted while opening the capsule: keep the
            // foreground service typed as mediaProjection so the session
            // stays valid for instant recordings from the red circle.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    activeForegroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    startForeground(
                        NOTIFICATION_ID,
                        buildIdleNotification(),
                        activeForegroundType,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIFICATION_ID, buildIdleNotification())
                }
            } catch (e: Exception) {
                showToast(getString(R.string.error_floating_controls_failed, e.message))
                return
            }
            try {
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = manager.getMediaProjection(tokenCode, tokenData)
                if (projection != null) {
                    ProjectionSession.set(projection)
                }
            } catch (_: Exception) {
                // Session not stored: the red circle will ask for consent again.
            }
        } else {
            startIdleForeground()
        }
        startedAtMs = System.currentTimeMillis()
        showFloatingControlsNow()
        RecorderTileService.refresh(this)
    }

    /**
     * Foreground state for the idle capsule: stays typed mediaProjection
     * while a projection session is alive (keeps it valid for instant
     * recording); otherwise uses specialUse (mediaProjection would be
     * rejected without a consent token on Android 14+).
     */
    private fun startIdleForeground() {
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (ProjectionSession.current != null) {
                try {
                    activeForegroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    startForeground(
                        NOTIFICATION_ID,
                        buildIdleNotification(),
                        activeForegroundType,
                    )
                    return
                } catch (_: Exception) {
                    // Projection no longer valid: fall through to specialUse.
                }
            }
            try {
                activeForegroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                startForeground(
                    NOTIFICATION_ID,
                    buildIdleNotification(),
                    activeForegroundType,
                )
            } catch (e: Exception) {
                showToast(getString(R.string.error_floating_controls_failed, e.message))
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, buildIdleNotification())
            } catch (e: Exception) {
                showToast(getString(R.string.error_floating_controls_failed, e.message))
            }
        }
    }

    private fun showFloatingControlsNow() {
        if (capsule.showIdle()) {
            capsuleActive = true
            isCapsuleActive = true
        }
    }

    /**
     * Recording ended or failed while the capsule stays alive: go back to
     * the idle capsule (record/folder/settings/close) and idle notification
     * instead of stopping the service.
     */
    private fun returnToIdleCapsule() {
        capsule.hide()
        activeSummary = null
        // Keeps the mediaProjection foreground type when the session is
        // still alive, so the next red-circle tap records instantly.
        startIdleForeground()
        showFloatingControlsNow()
        RecorderTileService.refresh(this)
    }

    /**
     * Red circle tapped on the capsule: load saved settings off the main
     * thread. If the chosen configuration needs the microphone and that
     * runtime permission is still missing, the (transparent) ConsentActivity
     * has to ask for it; otherwise start the 3-2-1 countdown right away.
     */
    private fun onCapsuleRecordTap() {
        Thread {
            val settings = try {
                runBlocking { SettingsRepository(this@RecordingService).settings.first() }
            } catch (_: Exception) {
                RecordingSettings.DEFAULT
            }
            val needsAudioPermission = settings.usesAudio &&
                ContextCompat.checkSelfPermission(
                    this@RecordingService,
                    Manifest.permission.RECORD_AUDIO,
                ) != PackageManager.PERMISSION_GRANTED
            Handler(Looper.getMainLooper()).post {
                if (needsAudioPermission) {
                    launchConsentActivity()
                } else {
                    startCountdownAndRecord(settings)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Hides the capsule, shows a centered 3-2-1 overlay, then records. */
    private fun startCountdownAndRecord(settings: RecordingSettings) {
        capsule.hide()
        capsule.showCountdown {
            val cached = ProjectionSession.current
            if (cached != null) {
                // Reuse the projection session already granted: no system
                // dialog, no app screen, recording starts right here.
                beginRecording(
                    settings = settings,
                    resultCode = RESULT_OK_FALLBACK,
                    resultData = null,
                    existingProjection = cached,
                )
            } else {
                // First time (or the session was stopped): Android requires
                // the system consent dialog; ConsentActivity only shows that.
                launchConsentActivity()
            }
        }
    }

    private fun openRecordingsFolder() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            showToast(getString(R.string.error_no_gallery_app))
        }
    }

    /** Opens the consent trampoline via PendingIntent (background-safe). */
    private fun launchConsentActivity() {
        val intent = Intent(this, ConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CONSENT_ACTIVITY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            pendingIntent.send()
        } catch (_: Exception) {
            try {
                startActivity(intent)
            } catch (_: Exception) {
                showToast(getString(R.string.error_open_capture_consent))
            }
        }
    }

    private fun stopRecording() {
        val current = engine ?: run {
            if (!capsuleActive) stopSelf()
            return
        }
        // Blocking joins happen on the engine thread, never on main.
        Thread { current.stop() }.start()
    }

    private fun finishWithError(message: String) {
        isRecording = false
        isPaused = false
        engine = null
        activeSummary = null
        unregisterScreenOffReceiver()
        runOnMain {
            if (capsuleActive) {
                returnToIdleCapsule()
            } else {
                capsule.hide()
                RecorderTileService.refresh(this@RecordingService)
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                    // Service may already be stopped.
                }
                stopSelf()
            }
        }
        showToast(message)
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else Handler(Looper.getMainLooper()).post(action)
    }

    /** Toasts must be shown from a thread with a Looper: engine callbacks are not. */
    private fun showToast(message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun refreshNotification() {
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification(startedAtMs))
        } catch (_: Exception) {
            // Notification may have been dismissed; service keeps running.
        }
    }

    private fun buildIdleNotification(): Notification {
        val hideIntent = Intent(this, RecordingService::class.java).setAction(ACTION_HIDE_CAPSULE)
        val hidePendingIntent = PendingIntent.getService(
            this,
            REQUEST_HIDE_CAPSULE,
            hideIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(getString(R.string.tile_label))
            .setContentText(getString(R.string.notification_idle_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.notification_hide_capsule), hidePendingIntent)
            .build()
    }

    private fun buildNotification(startedAtMs: Long): Notification {
        fun actionIntent(action: String, requestCode: Int): PendingIntent {
            val intent = Intent(this, RecordingService::class.java).setAction(action)
            return PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val stopPendingIntent = actionIntent(ACTION_STOP, REQUEST_STOP)
        val pauseResumePendingIntent = actionIntent(
            if (isPaused) ACTION_RESUME else ACTION_PAUSE,
            REQUEST_PAUSE_RESUME,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(
                getString(
                    if (isPaused) {
                        R.string.notification_paused_title
                    } else {
                        R.string.notification_recording_title
                    },
                ),
            )
            .setContentText(
                if (isPaused) {
                    getString(R.string.notification_paused_text)
                } else {
                    activeSummary ?: getString(R.string.notification_recording_text)
                },
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(startedAtMs)
            .setUsesChronometer(!isPaused)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0,
                getString(if (isPaused) R.string.notification_resume else R.string.notification_pause),
                pauseResumePendingIntent,
            )
            .addAction(0, getString(R.string.notification_stop), stopPendingIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.screencorder.app.recording.START"
        const val ACTION_STOP = "com.screencorder.app.recording.STOP"
        const val ACTION_PAUSE = "com.screencorder.app.recording.PAUSE"
        const val ACTION_RESUME = "com.screencorder.app.recording.RESUME"
        const val ACTION_SHOW_CAPSULE = "com.screencorder.app.recording.SHOW_CAPSULE"
        const val ACTION_SHOW_CAPSULE_WITH_TOKEN = "com.screencorder.app.recording.SHOW_CAPSULE_WITH_TOKEN"
        const val ACTION_HIDE_CAPSULE = "com.screencorder.app.recording.HIDE_CAPSULE"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_FRAME_RATE = "frame_rate"
        private const val EXTRA_VIDEO_BITRATE = "video_bitrate_mbps"
        private const val EXTRA_RESOLUTION = "resolution"
        private const val EXTRA_CODEC = "codec"
        private const val EXTRA_AUDIO_SOURCE = "audio_source"
        private const val EXTRA_AUDIO_BITRATE = "audio_bitrate_kbps"
        private const val EXTRA_STOP_ON_SCREEN_OFF = "stop_on_screen_off"
        private const val EXTRA_SHOW_FLOATING_CONTROLS = "show_floating_controls"

        private const val RESULT_CANCELED_FALLBACK = 0 // Activity.RESULT_CANCELED
        private const val RESULT_OK_FALLBACK = -1 // Activity.RESULT_OK (unused when reusing session)
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1001
        private const val REQUEST_STOP = 1
        private const val REQUEST_PAUSE_RESUME = 2
        private const val REQUEST_HIDE_CAPSULE = 3
        private const val REQUEST_CONSENT_ACTIVITY = 9

        /** Set while a recording is alive; polled by the UI. */
        @Volatile
        var isRecording: Boolean = false

        /** Set while the idle/recording capsule is open (for the QS tile). */
        @Volatile
        var isCapsuleActive: Boolean = false

        /** Set while the current recording is paused. */
        @Volatile
        var isPaused: Boolean = false

        fun putProjectionToken(intent: Intent, resultCode: Int, resultData: Intent) {
            intent.putExtra(EXTRA_RESULT_CODE, resultCode)
            intent.putExtra(EXTRA_RESULT_DATA, resultData)
        }

        fun putRecordingRequest(
            intent: Intent,
            resultCode: Int,
            resultData: Intent,
            settings: RecordingSettings,
        ) {
            val s = settings.sanitized()
            intent.putExtra(EXTRA_RESULT_CODE, resultCode)
            intent.putExtra(EXTRA_RESULT_DATA, resultData)
            intent.putExtra(EXTRA_FRAME_RATE, s.frameRate.name)
            intent.putExtra(EXTRA_VIDEO_BITRATE, s.videoBitrateMbps)
            intent.putExtra(EXTRA_RESOLUTION, s.resolution.name)
            intent.putExtra(EXTRA_CODEC, s.codec.name)
            intent.putExtra(EXTRA_AUDIO_SOURCE, s.audioSource.name)
            intent.putExtra(EXTRA_AUDIO_BITRATE, s.audioBitrateKbps)
            intent.putExtra(EXTRA_STOP_ON_SCREEN_OFF, s.stopOnScreenOff)
            intent.putExtra(EXTRA_SHOW_FLOATING_CONTROLS, s.showFloatingControls)
        }

        private fun settingsFromIntent(intent: Intent?): RecordingSettings {
            if (intent == null) return RecordingSettings.DEFAULT
            fun frameRate(): FrameRate = try {
                FrameRate.valueOf(intent.getStringExtra(EXTRA_FRAME_RATE) ?: "")
            } catch (_: Exception) {
                FrameRate.FPS_30
            }
            fun resolution(): ResolutionMode = try {
                ResolutionMode.valueOf(intent.getStringExtra(EXTRA_RESOLUTION) ?: "")
            } catch (_: Exception) {
                ResolutionMode.FULL_HD
            }
            fun codec(): VideoCodec = try {
                VideoCodec.valueOf(intent.getStringExtra(EXTRA_CODEC) ?: "")
            } catch (_: Exception) {
                VideoCodec.AVC
            }
            fun audioSource(): AudioSourceMode = try {
                AudioSourceMode.valueOf(intent.getStringExtra(EXTRA_AUDIO_SOURCE) ?: "")
            } catch (_: Exception) {
                AudioSourceMode.NONE
            }
            return RecordingSettings(
                frameRate = frameRate(),
                videoBitrateMbps = intent.getIntExtra(
                    EXTRA_VIDEO_BITRATE,
                    RecordingSettings.DEFAULT_VIDEO_BITRATE_MBPS,
                ),
                resolution = resolution(),
                codec = codec(),
                audioSource = audioSource(),
                audioBitrateKbps = intent.getIntExtra(
                    EXTRA_AUDIO_BITRATE,
                    RecordingSettings.DEFAULT_AUDIO_BITRATE_KBPS,
                ),
                stopOnScreenOff = intent.getBooleanExtra(EXTRA_STOP_ON_SCREEN_OFF, true),
                showFloatingControls = intent.getBooleanExtra(EXTRA_SHOW_FLOATING_CONTROLS, true),
            ).sanitized()
        }
    }
}
