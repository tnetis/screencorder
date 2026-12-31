package com.screencorder.app.recording

import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds the active [MediaProjection] captured for this app process.
 *
 * Android 14+ makes every MediaProjection consent token single-use, so
 * asking for consent on every recording would force the system dialog
 * each time. Keeping the projection alive after a recording finishes lets
 * the floating capsule start further recordings with just a 3-second
 * countdown (no dialog, no app UI). It is released explicitly when the
 * user closes the capsule (✕) or when the system stops the projection
 * (status-bar chip "Detener transmisión"), after which the next recording
 * asks for consent again.
 */
object ProjectionSession {

    private val ref = AtomicReference<MediaProjection?>(null)

    val current: MediaProjection? get() = ref.get()

    /** Stores a freshly obtained projection and clears it if the system stops it. */
    fun set(projection: MediaProjection) {
        val previous = ref.getAndSet(projection)
        if (previous != null && previous !== projection) {
            try {
                previous.stop()
            } catch (_: Exception) {
                // Already stopped.
            }
        }
        try {
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        ref.compareAndSet(projection, null)
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (_: Exception) {
            // Projection already stopped/invalid: leave holder as set and
            // let the next capture request fail into the normal error path.
        }
    }

    /** Stops and forgets the projection (used on explicit user close). */
    fun release() {
        val projection = ref.getAndSet(null) ?: return
        try {
            projection.stop()
        } catch (_: Exception) {
            // Already stopped.
        }
    }
}
