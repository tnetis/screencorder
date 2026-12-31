package com.screencorder.app.recording

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.RecordingsRepository
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Screen-recording engine: mirrors the display into a hardware video
 * encoder (`MediaCodec`, surface input) via `VirtualDisplay`, optionally
 * encodes audio (internal playback or microphone) to AAC, and multiplexes
 * everything into a single MP4 with one `MediaMuxer`.
 *
 * Threading: the video encoder is drained on its own thread, audio capture
 * runs on the encoder's thread, and every muxer call is serialised through
 * [muxerLock]. Samples that arrive before all required track formats are
 * known are queued and flushed, in order, once the muxer starts.
 *
 * Note: the display size is fixed at start. Rotating the device (or the
 * Android 15+ single-app capture resize) finishes the recording gracefully
 * instead of corrupting the file; the user can simply start again.
 */
class ScreenRecorderEngine(
    context: Context,
    private val requestedSettings: RecordingSettings,
    private val mediaProjection: MediaProjection,
    private val listener: Listener,
) {
    interface Listener {
        fun onStarted()
        fun onFinished(uri: Uri)
        fun onError(message: String, cause: Throwable? = null)
        fun onWarning(message: String) {}
        fun onPaused() {}
        fun onResumed() {}
    }

    private enum class TrackKind { VIDEO, AUDIO }

    private data class PendingSample(val kind: TrackKind, val bytes: ByteArray, val info: MediaCodec.BufferInfo)

    private val appContext = context.applicationContext
    private val recordings = RecordingsRepository(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val muxerLock = Any()
    private val pendingSamples = mutableListOf<PendingSample>()

    private val stopped = AtomicBoolean(false)
    private val finishNotified = AtomicBoolean(false)

    @Volatile
    private var running = false

    @Volatile
    private var paused = false

    @Volatile
    private var requiredAudio = false

    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioEncoder: AudioCaptureEncoder? = null
    private var muxer: MediaMuxer? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainThread: Thread? = null
    private var pendingRecording: RecordingsRepository.PendingRecording? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var effectiveConfig: EffectiveVideoConfig? = null
    private var displayDpi: Int = 0

    @Volatile
    private var resizeCallbackSeen: Boolean = false

    // All guarded by muxerLock.
    private var videoTrackId = -1
    private var audioTrackId = -1
    private var muxerStarted = false
    private var samplesWritten = 0
    private var firstVideoPtsUs: Long? = null
    private var lastVideoPtsUs = 0L
    private var lastAudioPtsUs = 0L

    fun start() {
        check(!stopped.get()) { "Engine already used" }
        val metrics = appContext.resources.displayMetrics
        val effective = EncoderCapabilities.resolve(
            requestedSettings,
            metrics.widthPixels,
            metrics.heightPixels,
        )
        val settings = effective.settings
        effectiveConfig = effective
        displayDpi = metrics.densityDpi

        try {
            val pending = recordings.createPendingRecording()
            pendingRecording = pending
            muxer = MediaMuxer(
                pending.fileDescriptor.fileDescriptor,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )

            val videoEncoder = createVideoEncoder(effective)
            encoder = videoEncoder
            // createInputSurface() is only valid in the Configured state:
            // it MUST be called after configure() and before start().
            val surface = videoEncoder.createInputSurface()
            inputSurface = surface
            videoEncoder.start()

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    // User pressed the system "stop" affordance (Android 15+).
                    // stop() joins encoder threads: keep it off the main thread.
                    mainHandler.post { Thread { stop() }.start() }
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    // Android invokes this immediately after capture begins
                    // with the current size: that first call is NOT a
                    // rotation/resize. Ignoring it is essential (see AGENTS.md §9).
                    if (!resizeCallbackSeen) {
                        resizeCallbackSeen = true
                        return
                    }
                    val cfg = effectiveConfig
                    if (cfg != null && width == cfg.width && height == cfg.height) return
                    // Real rotation / single-app window resize: finish cleanly.
                    mainHandler.post { Thread { stop() }.start() }
                }
            }
            projectionCallback = callback
            mediaProjection.registerCallback(callback, mainHandler)

            requiredAudio = settings.usesAudio
            running = true

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "ScreenRecorder",
                effective.width,
                effective.height,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler,
            )

            if (settings.usesAudio) {
                try {
                    val audio = AudioCaptureEncoder(
                        appContext = appContext,
                        mediaProjection = mediaProjection,
                        mode = settings.audioSource,
                        bitrateKbps = settings.audioBitrateKbps,
                        onFormatChanged = { format -> onAudioFormat(format) },
                        onEncodedBuffer = { bytes, info -> onAudioSample(bytes, info) },
                        onError = { error -> onAudioFailure(error) },
                    )
                    audioEncoder = audio
                    audio.start()
                } catch (e: Exception) {
                    // Degrade to video-only instead of losing the recording.
                    requiredAudio = false
                    synchronized(muxerLock) { maybeStartMuxerLocked() }
                    listener.onWarning("Audio no disponible: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            drainThread = Thread({ videoDrainLoop(videoEncoder) }, "video-encoder").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            running = false
            cleanupAfterFailedStart()
            throw e
        }
        val requestedSanitized = requestedSettings.sanitized()
        if (settings.codec != requestedSanitized.codec ||
            settings.frameRate != requestedSanitized.frameRate
        ) {
            listener.onWarning(
                "Ajustado al hardware: ${settings.codec.label} a ${settings.frameRate.fps} FPS",
            )
        }
        listener.onStarted()
    }

    fun pause() {
        if (stopped.get() || !running || paused) return
        paused = true
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
            // Already released.
        }
        virtualDisplay = null
        audioEncoder?.setPaused(true)
        listener.onPaused()
    }

    fun resume() {
        if (stopped.get() || !running || !paused) return
        val effective = effectiveConfig ?: return
        val surface = inputSurface ?: return
        try {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "ScreenRecorder",
                effective.width,
                effective.height,
                displayDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler,
            )
        } catch (e: Exception) {
            listener.onWarning("No se pudo reanudar: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        audioEncoder?.setPaused(false)
        paused = false
        listener.onResumed()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running = false
        paused = false

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
            // Already released.
        }
        virtualDisplay = null

        try {
            audioEncoder?.stop()
        } catch (_: Exception) {
            // Audio teardown must never block the video finish.
        }
        audioEncoder = null

        try {
            encoder?.signalEndOfInputStream()
        } catch (_: Exception) {
            // Encoder already torn down.
        }
        try {
            drainThread?.join(3_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        drainThread = null

        var successUri: Uri? = null
        val pending = pendingRecording
        val success = synchronized(muxerLock) {
            val m = muxer
            if (m != null && muxerStarted) {
                try {
                    m.stop()
                } catch (_: Exception) {
                    // stop() without samples throws: treat as failure below.
                }
            }
            muxerStarted && samplesWritten > 0
        }
        releaseEverythingQuietly()
        if (pending != null) {
            if (success) {
                recordings.markFinished(pending.uri)
                successUri = pending.uri
            } else {
                recordings.deleteRecording(pending.uri)
            }
        }
        pendingRecording = null

        if (finishNotified.compareAndSet(false, true)) {
            if (successUri != null) {
                listener.onFinished(successUri)
            } else {
                listener.onError("La grabación terminó vacía o fue cancelada")
            }
        }
    }

    // ------------------------------------------------------------------ video

    private fun createVideoEncoder(effective: EffectiveVideoConfig): MediaCodec {
        val settings = effective.settings
        val mime = settings.codec.mimeType

        fun buildFormat(detailed: Boolean): MediaFormat =
            MediaFormat.createVideoFormat(mime, effective.width, effective.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, settings.videoBitrateBps())
                setInteger(MediaFormat.KEY_FRAME_RATE, settings.frameRate.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (detailed) {
                    setInteger(MediaFormat.KEY_CAPTURE_RATE, settings.frameRate.fps)
                    val mode = preferredBitrateMode(mime, effective.encoderName)
                    if (mode != null) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
                    }
                }
            }

        val encoder = effective.encoderName?.let { name ->
            try {
                MediaCodec.createByCodecName(name)
            } catch (_: Exception) {
                MediaCodec.createEncoderByType(mime)
            }
        } ?: MediaCodec.createEncoderByType(mime)

        return try {
            encoder.configure(buildFormat(detailed = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder
        } catch (_: Exception) {
            // Some hardware encoders reject optional keys: retry minimal.
            try {
                encoder.release()
            } catch (_: Exception) {
                // Ignore.
            }
            MediaCodec.createEncoderByType(mime).apply {
                configure(buildFormat(detailed = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }
    }

    private fun preferredBitrateMode(mimeType: String, encoderName: String?): Int? {
        return try {
            val caps = MediaCodecListHolder.capsFor(mimeType, encoderName) ?: return null
            val encoderCaps = caps.encoderCapabilities ?: return null
            when {
                encoderCaps.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                ) -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                encoderCaps.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                ) -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun videoDrainLoop(codec: MediaCodec) {
        var stopDeadlineMs = 0L
        while (true) {
            val info = MediaCodec.BufferInfo()
            val index = try {
                codec.dequeueOutputBuffer(info, TIMEOUT_US)
            } catch (_: Exception) {
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer
                        if (m != null && videoTrackId < 0 && !muxerStarted) {
                            try {
                                videoTrackId = m.addTrack(codec.outputFormat)
                                maybeStartMuxerLocked()
                            } catch (_: Exception) {
                                // Muxer already gone.
                            }
                        }
                    }
                }
                index >= 0 -> {
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (!isConfig && info.size > 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.get(bytes)
                            onVideoSample(bytes, info)
                        }
                    }
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Exception) {
                        break
                    }
                    if (isEos) break
                }
                else -> {
                    // INFO_TRY_AGAIN_LATER
                    if (!running) {
                        if (stopDeadlineMs == 0L) {
                            stopDeadlineMs = System.currentTimeMillis() + 3_000
                        } else if (System.currentTimeMillis() > stopDeadlineMs) {
                            break
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ audio

    private fun onAudioFormat(format: MediaFormat) {
        synchronized(muxerLock) {
            val m = muxer ?: return
            if (audioTrackId < 0 && !muxerStarted) {
                try {
                    audioTrackId = m.addTrack(format)
                    maybeStartMuxerLocked()
                } catch (_: Exception) {
                    // Muxer already gone.
                }
            }
        }
    }

    private fun onAudioFailure(error: Throwable) {
        val wasRequired = requiredAudio
        requiredAudio = false
        synchronized(muxerLock) { maybeStartMuxerLocked() }
        if (wasRequired && running) {
            listener.onWarning("Audio detenido: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------------- muxing core

    private fun onVideoSample(bytes: ByteArray, rawInfo: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            val first = firstVideoPtsUs ?: rawInfo.presentationTimeUs.also { firstVideoPtsUs = it }
            var pts = (rawInfo.presentationTimeUs - first).coerceAtLeast(0L)
            if (pts < lastVideoPtsUs) pts = lastVideoPtsUs
            lastVideoPtsUs = pts
            writeOrQueueLocked(TrackKind.VIDEO, bytes, adjustedInfo(rawInfo, pts))
        }
    }

    private fun onAudioSample(bytes: ByteArray, rawInfo: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            var pts = rawInfo.presentationTimeUs.coerceAtLeast(0L)
            if (pts < lastAudioPtsUs) pts = lastAudioPtsUs
            lastAudioPtsUs = pts
            writeOrQueueLocked(TrackKind.AUDIO, bytes, adjustedInfo(rawInfo, pts))
        }
    }

    private fun adjustedInfo(raw: MediaCodec.BufferInfo, ptsUs: Long): MediaCodec.BufferInfo =
        MediaCodec.BufferInfo().apply {
            offset = 0
            size = raw.size
            presentationTimeUs = ptsUs
            flags = raw.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG.inv()
        }

    /** Caller must hold [muxerLock]. */
    private fun writeOrQueueLocked(kind: TrackKind, bytes: ByteArray, info: MediaCodec.BufferInfo) {
        val m = muxer ?: return
        val trackId = if (kind == TrackKind.VIDEO) videoTrackId else audioTrackId
        if (!muxerStarted) {
            pendingSamples.add(PendingSample(kind, bytes, info))
            maybeStartMuxerLocked()
            return
        }
        if (trackId < 0) return // Late audio after video-only start: drop it.
        try {
            m.writeSampleData(trackId, ByteBuffer.wrap(bytes), info)
            samplesWritten++
        } catch (_: Exception) {
            pendingSamples.add(PendingSample(kind, bytes, info))
        }
    }

    /** Caller must hold [muxerLock]. */
    private fun maybeStartMuxerLocked() {
        if (muxerStarted) return
        val m = muxer ?: return
        if (videoTrackId < 0) return
        if (requiredAudio && audioTrackId < 0) return
        try {
            m.start()
        } catch (_: Exception) {
            return
        }
        muxerStarted = true
        flushPendingLocked()
    }

    /** Caller must hold [muxerLock]. */
    private fun flushPendingLocked() {
        val m = muxer ?: return
        val iterator = pendingSamples.iterator()
        while (iterator.hasNext()) {
            val sample = iterator.next()
            val trackId = if (sample.kind == TrackKind.VIDEO) videoTrackId else audioTrackId
            if (trackId < 0) continue
            try {
                m.writeSampleData(trackId, ByteBuffer.wrap(sample.bytes), sample.info)
                samplesWritten++
                iterator.remove()
            } catch (_: Exception) {
                // Keep the sample queued; ordering per track is preserved.
            }
        }
    }

    // ---------------------------------------------------------------- teardown

    private fun cleanupAfterFailedStart() {
        // Suppress the onStop callback that mediaProjection.stop() will fire.
        stopped.set(true)
        releaseEverythingQuietly()
        pendingRecording?.let { pending ->
            recordings.deleteRecording(pending.uri)
        }
        pendingRecording = null
    }

    private fun releaseEverythingQuietly() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
            // Already released.
        }
        virtualDisplay = null
        try {
            audioEncoder?.stop()
        } catch (_: Exception) {
            // Already stopped.
        }
        audioEncoder = null
        try {
            encoder?.release()
        } catch (_: Exception) {
            // Already released.
        }
        encoder = null
        try {
            inputSurface?.release()
        } catch (_: Exception) {
            // Already released.
        }
        inputSurface = null
        try {
            muxer?.release()
        } catch (_: Exception) {
            // Already released.
        }
        muxer = null
        try {
            // Terminates the projection (and its callback) for good. Note:
            // unregisterCallback() does not resolve against SDK 36's stubs.
            mediaProjection.stop()
        } catch (_: Exception) {
            // Already stopped.
        }
        projectionCallback = null
        try {
            pendingRecording?.fileDescriptor?.close()
        } catch (_: Exception) {
            // Already closed.
        }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}

/** Small lookup helper kept separate so capability queries stay defensive. */
private object MediaCodecListHolder {
    fun capsFor(
        mimeType: String,
        encoderName: String?,
    ): MediaCodecInfo.CodecCapabilities? {
        val info = encoderName?.let { name ->
            try {
                android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
                    .codecInfos.firstOrNull { it.name == name }
            } catch (_: Exception) {
                null
            }
        } ?: EncoderCapabilities.findVideoEncoder(mimeType)
        return try {
            info?.getCapabilitiesForType(mimeType)
        } catch (_: Exception) {
            null
        }
    }
}
