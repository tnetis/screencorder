package com.screencorder.app.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.Locale

/**
 * Foreground service that owns the recording engine.
 *
 * Android 14+ contract implemented here:
 *  - `startForeground()` is called **before** `getMediaProjection(...)`.
 *  - The foreground-service type is dynamic: `mediaProjection` alone, or
 *    `mediaProjection | microphone` when audio is being captured.
 *  - The one-time `MediaProjection` token obtained by the activity is
 *    consumed exactly once; every new recording asks for consent again.
 */
class RecordingService : Service() {

    private var engine: ScreenRecorderEngine? = null
    private var startedAtMs: Long = 0L
    private var screenOffReceiver: BroadcastReceiver? = null
    private var activeSummary: String? = null
    private var activeForegroundType: Int =
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var countdownView: View? = null
    private var countdownHandler: android.os.Handler? = null
    private var capsuleActive = false
    private var recordingStartedAtMs = 0L
    private var pauseStartedAtMs = 0L
    private var pausedTotalMs = 0L
    private var timerHandler: Handler? = null
    private var timerRunnable: Runnable? = null
    private var timerView: TextView? = null
    private var canSkipCapture = false
    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var isDraggingOverlay = false

    /**
     * Drag handling shared by the capsule root and its buttons: once the
     * finger moves past touch slop the capsule follows it (clamped to the
     * screen) and the eventual UP is consumed so no button click fires.
     * Plain taps (no significant movement) fall through to the buttons.
     */
    private val overlayDragListener = object : View.OnTouchListener {
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val root = overlayView ?: return false
            val params = overlayParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartX = params.x
                    dragStartY = params.y
                    isDraggingOverlay = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartRawX
                    val dy = event.rawY - dragStartRawY
                    if (!isDraggingOverlay) {
                        val slop = ViewConfiguration.get(this@RecordingService)
                            .scaledTouchSlop.toFloat()
                        if (dx * dx + dy * dy <= slop * slop) return false
                        isDraggingOverlay = true
                    }
                    val metrics = this@RecordingService.resources.displayMetrics
                    val maxX = (metrics.widthPixels - root.width).coerceAtLeast(0)
                    val maxY = (metrics.heightPixels - root.height).coerceAtLeast(0)
                    params.x = (dragStartX + dx.toInt()).coerceIn(0, maxX)
                    params.y = (dragStartY + dy.toInt()).coerceIn(0, maxY)
                    try {
                        val wm = this@RecordingService
                            .getSystemService(WINDOW_SERVICE) as WindowManager
                        wm.updateViewLayout(root, params)
                    } catch (_: Exception) {
                        // Window gone: next show resets the position.
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = isDraggingOverlay
                    isDraggingOverlay = false
                    return wasDragging
                }
                else -> return false
            }
        }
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
            ACTION_SHOW_CAPSULE -> {
                if (engine == null) {
                    showCapsuleService(intent)
                }
                return START_STICKY
            }
            ACTION_SHOW_CAPSULE_WITH_TOKEN -> {
                if (engine == null) {
                    showCapsuleService(intent)
                }
                return START_STICKY
            }
            ACTION_HIDE_CAPSULE -> {
                capsuleActive = false
                isCapsuleActive = false
                ProjectionSession.release()
                hideFloatingControls()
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
        cancelCountdown()
        stopTimerUpdates()
        capsuleActive = false
        isCapsuleActive = false
        hideFloatingControls()
        RecorderTileService.refresh(this)
        try {
            engine?.stop()
        } catch (_: Exception) {
            // Teardown errors must never crash the system killing us.
        }
        engine = null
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
     * session kept alive between recordings by [ProjectionSession]
     * (instant start from the capsule after the 3s countdown).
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
                finishWithError("Could not start capture: ${e.message}")
                return
            }
            if (obtained != null) {
                ProjectionSession.set(obtained)
            }
            obtained
        }
        if (mediaProjection == null) {
            finishWithError("Could not start capture: invalid token")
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
                    // Keep the capsule visible in its recording state
                    // (stop + timer). The capsule was removed before the
                    // engine started; it is only shown again if the system
                    // can exclude it from the capture (skip-capture), so it
                    // never appears in the recorded video.
                    showRecordingCapsule()
                }

                override fun onFinished(uri: android.net.Uri) {
                    val summary = activeSummary
                    activeSummary = null
                    isRecording = false
                    isPaused = false
                    engine = null
                    unregisterScreenOffReceiver()
                    stopTimerUpdates()
                    if (capsuleActive) {
                        // May arrive from the engine's stop thread: UI work on main.
                        Handler(Looper.getMainLooper()).post { returnToIdleCapsule() }
                    } else {
                        hideFloatingControls()
                        RecorderTileService.refresh(this@RecordingService)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    showToast(
                        if (summary != null) {
                            "Recording saved\n$summary"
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
        // Remove the capsule synchronously BEFORE the VirtualDisplay is
        // created (we are on the main thread here): an overlay window would
        // otherwise be mirrored into the recording. Third-party apps cannot
        // exclude a window from MediaProjection reliably (the exclusion
        // APIs are hidden/system-only), so hiding is the guarantee.
        hideFloatingControlsNow()
        try {
            recorder.start()
            registerScreenOffReceiverIfNeeded(settings)
        } catch (e: Exception) {
            engine = null
            finishWithError("Could not record: ${e.message ?: e.javaClass.simpleName}")
        }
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

    // ------------------------------------------------------- floating controls

    /**
     * Idle capsule mode: foreground service showing only the floating pill
     * (red record button / settings / close). No engine is running; tapping
     * the red circle opens the consent flow, which transitions this same
     * service into a recording (hiding the pill first, see startRecording).
     */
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
                showToast("Could not open floating controls: ${e.message}")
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
                showToast("Could not open floating controls: ${e.message}")
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, buildIdleNotification())
            } catch (e: Exception) {
                showToast("Could not open floating controls: ${e.message}")
            }
        }
    }

    private fun showFloatingControlsNow() {
        if (overlayView != null) return
        if (!Settings.canDrawOverlays(this)) return
        val density = resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(px(3), px(3), px(3), px(3))
            background = GradientDrawable().apply {
                cornerRadius = px(21).toFloat()
                setColor(0xE65F6368.toInt())
            }
        }

        fun pillButton(drawableRes: Int, description: String, onClick: () -> Unit): ImageView =
            ImageView(this).apply {
                setImageResource(drawableRes)
                contentDescription = description
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(px(6), px(6), px(6), px(6))
                background = null
                layoutParams = LinearLayout.LayoutParams(px(32), px(32)).apply {
                    marginStart = px(1)
                    marginEnd = px(1)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
                setOnTouchListener(overlayDragListener)
            }

        val recordButton = pillButton(R.drawable.ic_floating_record, "Record") {
            onCapsuleRecordTap()
        }
        recordButton.scaleType = ImageView.ScaleType.FIT_CENTER
        recordButton.setPadding(0, 0, 0, 0)
        recordButton.layoutParams = LinearLayout.LayoutParams(px(36), px(36)).apply {
            marginStart = px(1)
            marginEnd = px(1)
        }
        val folderButton = pillButton(R.drawable.ic_floating_folder, "Recordings") {
            openRecordingsFolder()
        }
        val settingsButton = pillButton(R.drawable.ic_floating_settings, "Settings") {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
        val closeButton = pillButton(R.drawable.ic_floating_close, "Hide controls") {
            capsuleActive = false
            isCapsuleActive = false
            ProjectionSession.release()
            hideFloatingControls()
            stopSelf()
        }
        root.addView(recordButton)
        root.addView(folderButton)
        root.addView(settingsButton)
        root.addView(closeButton)
        root.setOnTouchListener(overlayDragListener)

        if (addOverlayView(root)) {
            capsuleActive = true
            isCapsuleActive = true
            // Probe once whether this ROM lets us exclude our own overlay
            // from MediaProjection (hidden SurfaceControl skip-capture API).
            // Must run on first pre-draw: right after addView() the window has
            // no layout/SurfaceControl yet and the probe would return false.
            runOnFirstPreDraw(root) {
                if (overlayView === root) {
                    canSkipCapture = tryExcludeOverlayFromCapture(root)
                }
            }
        }
    }

    /** Runs [action] once on the first pre-draw pass (layout + SurfaceControl ready). */
    private fun runOnFirstPreDraw(view: View, action: () -> Unit) {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        fun runOnce() {
            if (done.compareAndSet(false, true)) action()
        }
        view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (view.viewTreeObserver.isAlive) {
                    view.viewTreeObserver.removeOnPreDrawListener(this)
                }
                runOnce()
                return true
            }
        })
        // Safety net in case the first frame never reaches pre-draw.
        view.postDelayed({
            if (view.isAttachedToWindow) runOnce()
        }, 500L)
    }

    /** Adds an overlay view keeping the capsule's last dragged position. */
    private fun addOverlayView(root: View): Boolean {
        val windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return false
        val density = resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val previous = overlayParams
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (previous != null) {
                x = previous.x.coerceIn(0, (screenWidth - root.measuredWidth).coerceAtLeast(0))
                y = previous.y.coerceIn(0, (screenHeight - root.measuredHeight).coerceAtLeast(0))
            } else {
                x = ((screenWidth - root.measuredWidth) / 2).coerceAtLeast(0)
                y = (screenHeight - root.measuredHeight - px(24)).coerceAtLeast(0)
            }
        }
        return try {
            windowManager.addView(root, params)
            overlayView = root
            overlayParams = params
            true
        } catch (e: Exception) {
            overlayView = null
            showToast("Could not show capsule: ${e.message}")
            false
        }
    }

    /**
     * Recording state of the capsule (reference design): one white circle
     * with a red rounded-square stop button plus an mm:ss timer, on the same
     * grey pill. Only shown while recording AND when the system accepts
     * excluding the overlay from the capture; otherwise the capsule stays
     * hidden so it can never appear in the video.
     */
    private fun showRecordingCapsule() {
        if (!capsuleActive || !Settings.canDrawOverlays(this) || !canSkipCapture) return
        hideFloatingControlsNow()
        val density = resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(px(3), px(3), px(3), px(3))
            background = GradientDrawable().apply {
                cornerRadius = px(21).toFloat()
                setColor(0xE65F6368.toInt())
            }
        }
        val stopButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_capsule_stop)
            contentDescription = "Stop recording"
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = null
            layoutParams = LinearLayout.LayoutParams(px(36), px(36))
            isClickable = true
            isFocusable = true
            setOnClickListener { stopRecording() }
            setOnTouchListener(overlayDragListener)
        }
        val timer = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(px(5), 0, px(11), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            text = "00:00"
        }
        root.addView(stopButton)
        root.addView(timer)
        root.setOnTouchListener(overlayDragListener)

        if (addOverlayView(root)) {
            // Apply skip-capture BEFORE the window's first frame is drawn;
            // until then keep the timer stopped and hide on failure.
            runOnFirstPreDraw(root) {
                if (overlayView !== root) return@runOnFirstPreDraw
                if (tryExcludeOverlayFromCapture(root)) {
                    startTimerUpdates(timer)
                } else {
                    hideFloatingControlsNow()
                }
            }
        }
    }

    /**
     * Best-effort exclusion of a window from screen capture. Android has no
     * public API for this; SurfaceControl.Transaction#setSkipCapture()
     * (API 33+) / setSkipScreenshot() are system-hidden. They are invoked
     * via reflection after relaxing hidden-API checks (works on debug
     * builds / permissive ROMs). Returns false if unavailable.
     */
    private fun tryExcludeOverlayFromCapture(view: View): Boolean {
        relaxHiddenApiIfPossible()
        return try {
            val root = findViewRootImpl(view) ?: return false
            val scClass = Class.forName("android.view.SurfaceControl")
            val surfaceControl: Any? = try {
                HiddenApiBypass.invoke(
                    Class.forName("android.view.ViewRootImpl"),
                    root,
                    "getSurfaceControl",
                )
            } catch (_: Exception) {
                try {
                    root.javaClass.getMethod("getSurfaceControl").invoke(root)
                } catch (_: Exception) {
                    try {
                        val field = root.javaClass.getDeclaredField("mSurfaceControl")
                        field.isAccessible = true
                        field.get(root)
                    } catch (_: Exception) {
                        null
                    }
                }
            } ?: return false

            val tx = HiddenApiBypass.newInstance(
                Class.forName("android.view.SurfaceControl\$Transaction"),
            )
            val txClass = tx.javaClass
            var applied = false
            for (methodName in listOf("setSkipCapture", "setSkipScreenshot")) {
                try {
                    HiddenApiBypass.invoke(txClass, tx, methodName, surfaceControl, true)
                    applied = true
                    break
                } catch (_: Exception) {
                    // Try next hidden method name.
                }
            }
            if (!applied) return false
            var committed = false
            for (applyName in listOf("apply", "commit")) {
                try {
                    HiddenApiBypass.invoke(txClass, tx, applyName)
                    committed = true
                    break
                } catch (_: Exception) {
                    // Try next.
                }
            }
            committed
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("SoonBlockedPrivateApi") // guarded fallback, only used if view.parent fails
    private fun findViewRootImpl(view: View): Any? {
        val parent = view.parent
        if (parent != null && parent.javaClass.name.contains("ViewRootImpl")) return parent
        return try {
            val attachField = View::class.java.getDeclaredField("mAttachInfo")
            attachField.isAccessible = true
            val attachInfo = attachField.get(view) ?: return null
            val rootField = attachInfo.javaClass.getDeclaredField("mViewRootImpl")
            rootField.isAccessible = true
            rootField.get(attachInfo)
        } catch (_: Exception) {
            null
        }
    }

    private var hiddenApiRelaxed = false

    private fun relaxHiddenApiIfPossible() {
        if (hiddenApiRelaxed) return
        hiddenApiRelaxed = true
        try {
            // Reliable bypass (pure Java) even on non-debuggable builds:
            // exempt every hidden API for this process, so the reflection
            // in tryExcludeOverlayFromCapture is allowed.
            HiddenApiBypass.addHiddenApiExemptions("L")
        } catch (_: Exception) {
            // Fall back to the plain VMRuntime reflection below.
        }
    }

    private fun startTimerUpdates(view: TextView) {
        stopTimerUpdates()
        timerView = view
        val handler = Handler(Looper.getMainLooper())
        timerHandler = handler
        val runnable = object : Runnable {
            override fun run() {
                updateTimerText()
                handler.postDelayed(this, 250L)
            }
        }
        timerRunnable = runnable
        updateTimerText()
        handler.post(runnable)
    }

    private fun updateTimerText() {
        val view = timerView ?: return
        val now = System.currentTimeMillis()
        var elapsed = now - recordingStartedAtMs - pausedTotalMs
        if (isPaused && pauseStartedAtMs > 0) {
            elapsed -= now - pauseStartedAtMs
        }
        val totalSeconds = (elapsed.coerceAtLeast(0L)) / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        view.text = String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun stopTimerUpdates() {
        timerRunnable?.let { timerHandler?.removeCallbacks(it) }
        timerRunnable = null
        timerHandler = null
        timerView = null
    }

    /**
     * Recording ended or failed while the capsule stays alive: go back to
     * the idle capsule (record/folder/settings/close) and idle notification
     * instead of stopping the service.
     */
    private fun returnToIdleCapsule() {
        stopTimerUpdates()
        hideFloatingControlsNow()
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
            android.os.Handler(Looper.getMainLooper()).post {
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
        hideFloatingControlsNow()
        showCountdownOverlay {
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

    private fun showCountdownOverlay(onFinished: () -> Unit) {
        if (!Settings.canDrawOverlays(this)) {
            onFinished()
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            onFinished()
            return
        }
        val density = resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()
        val text = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 34f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC000000.toInt())
            }
        }
        val size = px(84)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((resources.displayMetrics.widthPixels - size) / 2).coerceAtLeast(0)
            y = ((resources.displayMetrics.heightPixels - size) / 2).coerceAtLeast(0)
        }
        try {
            wm.addView(text, params)
        } catch (_: Exception) {
            onFinished()
            return
        }
        val handler = android.os.Handler(Looper.getMainLooper())
        countdownHandler = handler
        countdownView = text
        var remaining = 3

        fun tick() {
            text.text = remaining.toString()
            handler.postDelayed({
                if (countdownView !== text) return@postDelayed // cancelled
                if (remaining <= 1) {
                    try {
                        wm.removeViewImmediate(text)
                    } catch (_: Exception) {
                        // Already removed.
                    }
                    if (countdownView === text) countdownView = null
                    countdownHandler = null
                    onFinished()
                } else {
                    remaining--
                    tick()
                }
            }, 1_000L)
        }
        tick()
    }

    private fun cancelCountdown() {
        countdownHandler?.removeCallbacksAndMessages(null)
        countdownHandler = null
        val view = countdownView ?: return
        countdownView = null
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        } catch (_: Exception) {
            // Already removed.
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
            showToast("No gallery app available")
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
                showToast("Could not open capture consent")
            }
        }
    }

    private fun hideFloatingControls() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideFloatingControlsNow()
        } else {
            android.os.Handler(Looper.getMainLooper()).post { hideFloatingControlsNow() }
        }
    }

    private fun hideFloatingControlsNow() {
        val view = overlayView ?: return
        overlayView = null
        isDraggingOverlay = false
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        } catch (_: Exception) {
            // Already removed.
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
        stopTimerUpdates()
        if (capsuleActive) {
            Handler(Looper.getMainLooper()).post { returnToIdleCapsule() }
        } else {
            hideFloatingControls()
            RecorderTileService.refresh(this)
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
                // Service may already be stopped.
            }
            stopSelf()
        }
        showToast(message)
    }

    /** Toasts must be shown from a thread with a Looper: engine callbacks are not. */
    private fun showToast(message: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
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

        /** Set while a recording is alive; polled by the simple Phase-2 UI. */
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
