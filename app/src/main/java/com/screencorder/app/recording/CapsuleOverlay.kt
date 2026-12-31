package com.screencorder.app.recording

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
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
import com.screencorder.app.R
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Floating capsule overlay (HyperOS-style pill).
 *
 * - Idle state: red record button / folder / hex nut / close.
 * - Recording state: white stop button + mm:ss timer (redrawn every 500 ms).
 * - Draggable anywhere, clamped to screen bounds.
 * - Excluded from MediaProjection capture via the hidden SurfaceControl
 *   SKIP_SCREENSHOT flag, applied on the first pre-draw (when the window has
 *   a valid SurfaceControl). If the ROM refuses the hidden call, recording
 *   mode falls back to staying hidden so it never appears in the video.
 */
class CapsuleOverlay(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onRecordTapped()
        fun onStopTapped()
        fun onSettingsTapped()
        fun onRecordingsTapped()
        fun onClosed()
    }

    private val context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var countdownView: View? = null
    private var countdownHandler: Handler? = null
    private var timerView: TextView? = null
    private var timerHandler: Handler? = null
    private var timerRunnable: Runnable? = null
    private var canSkipCapture = false
    private var hiddenApiRelaxed = false

    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var isDragging = false

    private val dragListener = object : View.OnTouchListener {
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val root = overlayView ?: return false
            val params = overlayParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartX = params.x
                    dragStartY = params.y
                    isDragging = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartRawX
                    val dy = event.rawY - dragStartRawY
                    if (!isDragging) {
                        val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                        if (dx * dx + dy * dy <= slop * slop) return false
                        isDragging = true
                    }
                    val metrics = context.resources.displayMetrics
                    val maxX = (metrics.widthPixels - root.width).coerceAtLeast(0)
                    val maxY = (metrics.heightPixels - root.height).coerceAtLeast(0)
                    params.x = (dragStartX + dx.toInt()).coerceIn(0, maxX)
                    params.y = (dragStartY + dy.toInt()).coerceIn(0, maxY)
                    try {
                        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                        wm.updateViewLayout(root, params)
                    } catch (_: Exception) {
                        // Window gone: next show resets the position.
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = isDragging
                    isDragging = false
                    return wasDragging
                }
                else -> return false
            }
        }
    }

    /** Shows the idle capsule. Returns true if it is on screen. */
    fun showIdle(): Boolean {
        if (overlayView != null) return true
        if (!Settings.canDrawOverlays(context)) return false
        val density = context.resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(context).apply {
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
            ImageView(context).apply {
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
                setOnTouchListener(dragListener)
            }

        val recordButton = pillButton(
            R.drawable.ic_floating_record,
            context.getString(R.string.cd_record),
        ) { listener.onRecordTapped() }
        recordButton.scaleType = ImageView.ScaleType.FIT_CENTER
        recordButton.setPadding(0, 0, 0, 0)
        recordButton.layoutParams = LinearLayout.LayoutParams(px(36), px(36)).apply {
            marginStart = px(1)
            marginEnd = px(1)
        }
        val folderButton = pillButton(
            R.drawable.ic_floating_folder,
            context.getString(R.string.cd_recordings),
        ) { listener.onRecordingsTapped() }
        val settingsButton = pillButton(
            R.drawable.ic_floating_settings,
            context.getString(R.string.cd_settings),
        ) { listener.onSettingsTapped() }
        val closeButton = pillButton(
            R.drawable.ic_floating_close,
            context.getString(R.string.cd_hide_controls),
        ) { listener.onClosed() }
        root.addView(recordButton)
        root.addView(folderButton)
        root.addView(settingsButton)
        root.addView(closeButton)
        root.setOnTouchListener(dragListener)

        if (!addOverlayView(root)) return false
        // Probe on first pre-draw: right after addView() the window has no
        // layout/SurfaceControl yet and the probe would always fail.
        runOnFirstPreDraw(root) {
            if (overlayView === root) {
                canSkipCapture = tryExcludeOverlayFromCapture(root)
            }
        }
        return true
    }

    /**
     * Shows the recording capsule (stop + timer). Returns false when the
     * system cannot exclude overlays from capture, keeping the video clean.
     */
    fun showRecording(elapsedMsProvider: () -> Long): Boolean {
        if (!canSkipCapture) return false
        if (!Settings.canDrawOverlays(context)) return false
        hideNow()
        val density = context.resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(px(3), px(3), px(3), px(3))
            background = GradientDrawable().apply {
                cornerRadius = px(21).toFloat()
                setColor(0xE65F6368.toInt())
            }
        }
        val stopButton = ImageView(context).apply {
            setImageResource(R.drawable.ic_capsule_stop)
            contentDescription = context.getString(R.string.cd_stop_recording)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = null
            layoutParams = LinearLayout.LayoutParams(px(36), px(36))
            isClickable = true
            isFocusable = true
            setOnClickListener { listener.onStopTapped() }
            setOnTouchListener(dragListener)
        }
        val timer = TextView(context).apply {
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
        root.setOnTouchListener(dragListener)

        if (!addOverlayView(root)) return false
        runOnFirstPreDraw(root) {
            if (overlayView !== root) return@runOnFirstPreDraw
            if (tryExcludeOverlayFromCapture(root)) {
                startTimerUpdates(timer, elapsedMsProvider)
            } else {
                hideNow()
            }
        }
        return true
    }

    fun isVisible(): Boolean = overlayView != null

    /** Removes the capsule now (safe to call from any thread). */
    fun hide() {
        if (Looper.myLooper() == Looper.getMainLooper()) hideNow()
        else mainHandler.post { hideNow() }
    }

    private fun hideNow() {
        stopTimerUpdates()
        val view = overlayView ?: return
        overlayView = null
        isDragging = false
        try {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .removeViewImmediate(view)
        } catch (_: Exception) {
            // Already removed.
        }
    }

    // ------------------------------------------------------------- countdown

    fun showCountdown(onFinished: () -> Unit) {
        if (!Settings.canDrawOverlays(context)) {
            onFinished()
            return
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            onFinished()
            return
        }
        val density = context.resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()
        val text = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 30f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC000000.toInt())
            }
        }
        val size = px(72)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((context.resources.displayMetrics.widthPixels - size) / 2).coerceAtLeast(0)
            y = ((context.resources.displayMetrics.heightPixels - size) / 2).coerceAtLeast(0)
        }
        try {
            wm.addView(text, params)
        } catch (_: Exception) {
            onFinished()
            return
        }
        val handler = Handler(Looper.getMainLooper())
        countdownHandler = handler
        countdownView = text
        var remaining = 3

        fun tick() {
            text.text = remaining.toString()
            handler.postDelayed({
                if (countdownView !== text) return@postDelayed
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

    fun cancelCountdown() {
        countdownHandler?.removeCallbacksAndMessages(null)
        countdownHandler = null
        val view = countdownView ?: return
        countdownView = null
        try {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .removeViewImmediate(view)
        } catch (_: Exception) {
            // Already removed.
        }
    }

    /** Releases every overlay, timer and countdown (service teardown). */
    fun destroy() {
        cancelCountdown()
        hide()
    }

    // ---------------------------------------------------------------- timer

    private fun startTimerUpdates(view: TextView, elapsedMsProvider: () -> Long) {
        stopTimerUpdates()
        timerView = view
        val handler = Handler(Looper.getMainLooper())
        timerHandler = handler
        val runnable = object : Runnable {
            override fun run() {
                val current = timerView ?: return
                current.text = formatElapsed(elapsedMsProvider().coerceAtLeast(0L))
                handler.postDelayed(this, 500L)
            }
        }
        timerRunnable = runnable
        view.text = formatElapsed(elapsedMsProvider().coerceAtLeast(0L))
        handler.post(runnable)
    }

    private fun stopTimerUpdates() {
        timerRunnable?.let { timerHandler?.removeCallbacks(it) }
        timerRunnable = null
        timerHandler = null
        timerView = null
    }

    private fun formatElapsed(elapsedMs: Long): String {
        val totalSeconds = elapsedMs / 1_000L
        return String.format(Locale.US, "%02d:%02d", totalSeconds / 60L, totalSeconds % 60L)
    }

    // --------------------------------------------------------------- window

    private fun addOverlayView(root: View): Boolean {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        val density = context.resources.displayMetrics.density
        fun px(value: Int): Int = (value * density).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels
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
        } catch (_: Exception) {
            overlayView = null
            false
        }
    }

    /** Runs [action] once on the first pre-draw (layout + SurfaceControl ready). */
    private fun runOnFirstPreDraw(view: View, action: () -> Unit) {
        val done = AtomicBoolean(false)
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
        view.postDelayed({
            if (view.isAttachedToWindow) runOnce()
        }, 500L)
    }

    /**
     * Excludes this window from screenshots/mirroring/recording using the
     * hidden SurfaceControl SKIP_SCREENSHOT flag via HiddenApiBypass.
     */
    private fun tryExcludeOverlayFromCapture(view: View): Boolean {
        relaxHiddenApiIfPossible()
        return try {
            val root = findViewRootImpl(view) ?: return false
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
                    null
                }
            } ?: return false
            val tx = HiddenApiBypass.newInstance(
                Class.forName("android.view.SurfaceControl\$Transaction"),
            )
            val txClass = tx.javaClass
            var applied = false
            for (methodName in listOf("setSkipScreenshot", "setSkipCapture")) {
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

    @SuppressLint("SoonBlockedPrivateApi") // guarded fallback, only if view.parent fails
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

    private fun relaxHiddenApiIfPossible() {
        if (hiddenApiRelaxed) return
        hiddenApiRelaxed = true
        try {
            HiddenApiBypass.addHiddenApiExemptions("L")
        } catch (_: Exception) {
            // Hidden APIs stay restricted: recording capsule will stay hidden.
        }
    }
}
