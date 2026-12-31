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
import com.screencorder.app.R
import com.screencorder.app.data.FrameRate
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.RecordingsRepository
import com.screencorder.app.data.VideoCodec
import java.lang.ref.WeakReference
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
 * Note: the output size is fixed at start. Rotating the device, entering
 * fullscreen video or resizing an app capture does NOT stop the recording:
 * Android letterboxes the new content aspect ratio into the fixed-size
 * surface (black bars) while the same MP4 keeps recording.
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
    private val earlyAudioSamples = mutableListOf<PendingSample>()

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
        var settings = effective.settings
        effectiveConfig = effective
        displayDpi = metrics.densityDpi

        try {
            val pending = recordings.createPendingRecording()
            pendingRecording = pending
            muxer = MediaMuxer(
                pending.fileDescriptor.fileDescriptor,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )

            val created = createVideoEncoder(effective)
            val videoEncoder = created.first
            settings = created.second
            effectiveConfig = effective.copy(settings = created.second)
            encoder = videoEncoder
            // createInputSurface() is only valid in the Configured state:
            // it MUST be called after configure() and before start().
            val surface = videoEncoder.createInputSurface()
            inputSurface = surface
            videoEncoder.start()

            // Weak reference: this callback stays registered on the reused
            // MediaProjection session, so it must not retain finished engines.
            val engineRef = WeakReference(this)
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    // User pressed the system "stop" affordance (Android 15+).
                    // stop() joins encoder threads: keep it off the main thread.
                    val engine = engineRef.get() ?: return
                    engine.mainHandler.post { Thread { engine.stop() }.start() }
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    // Keep recording through rotation / fullscreen video /
                    // calls. The VirtualDisplay and encoder surface stay at
                    // their initial size and Android letterboxes the new
                    // aspect ratio into them automatically.
                }
            }
            projectionCallback = callback
            mediaProjection.registerCallback(callback, mainHandler)

            requiredAudio = settings.usesAudio
            running = true

            // Start audio BEFORE the VirtualDisplay: configuring the AAC
            // encoder can take ~0.5-0.8s on some devices (MediaTek), and
            // starting it after the display would lose that much sound at
            // the head of the track (measured: audio 0.79s shorter than
            // video, and shifted early by the same amount).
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
                    try {
                        audioEncoder?.stop()
                    } catch (_: Exception) {
                        // Audio never started.
                    }
                    audioEncoder = null
                    requiredAudio = false
                    synchronized(muxerLock) { maybeStartMuxerLocked() }
                    listener.onWarning(
                        appContext.getString(
                            R.string.warning_audio_unavailable,
                            e.message ?: e.javaClass.simpleName,
                        ),
                    )
                }
            }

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
                appContext.getString(
                    R.string.warning_adjusted_hardware,
                    settings.codec.label,
                    settings.frameRate.fps,
                ),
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
            listener.onWarning(
                appContext.getString(
                    R.string.error_resume_failed,
                    e.message ?: e.javaClass.simpleName,
                ),
            )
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
                listener.onError(appContext.getString(R.string.error_recording_empty))
            }
        }
    }

    // ------------------------------------------------------------------ video

    /**
     * Tries codec/FPS candidates against real `configure()` calls, in order:
     * requested codec+FPS, requested codec at 30 FPS, H.264 at requested FPS,
     * H.264 at 30 FPS. Capability pre-checks (`isFormatSupported`) are too
     * pessimistic on some OEM encoders (e.g. MediaTek HEVC rejects surface
     * formats it can actually configure), so `configure()` is ground truth.
     * Returns the working encoder plus the settings actually used (the caller
     * warns the user when they differ from what was requested).
     */
    private fun createVideoEncoder(
        effective: EffectiveVideoConfig,
    ): Pair<MediaCodec, RecordingSettings> {
        val requested = effective.settings
        val candidates = listOf(
            requested.codec to requested.frameRate,
            requested.codec to FrameRate.FPS_30,
            VideoCodec.AVC to requested.frameRate,
            VideoCodec.AVC to FrameRate.FPS_30,
        ).distinct()

        fun buildFormat(codec: VideoCodec, frameRate: FrameRate, detailed: Boolean): MediaFormat =
            MediaFormat.createVideoFormat(codec.mimeType, effective.width, effective.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, requested.videoBitrateBps())
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (detailed) {
                    setInteger(MediaFormat.KEY_CAPTURE_RATE, frameRate.fps)
                    // Make the 30/60 FPS choice real: in surface-input mode
                    // the display feeds frames at its refresh rate (120 Hz on
                    // some phones), so without this the MP4 ends up with far
                    // more frames than requested. The encoder drops excess.
                    setInteger(MediaFormat.KEY_MAX_FPS_TO_ENCODER, frameRate.fps)
                    val encoderName = EncoderCapabilities.findVideoEncoder(codec.mimeType)?.name
                    val mode = preferredBitrateMode(codec.mimeType, encoderName)
                    if (mode != null) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
                    }
                }
            }

        fun newEncoder(codec: VideoCodec): MediaCodec {
            val mime = codec.mimeType
            val name = EncoderCapabilities.findVideoEncoder(mime)?.name
            return if (name != null) {
                try {
                    MediaCodec.createByCodecName(name)
                } catch (_: Exception) {
                    MediaCodec.createEncoderByType(mime)
                }
            } else {
                MediaCodec.createEncoderByType(mime)
            }
        }

        fun releaseQuietly(codec: MediaCodec?) {
            try {
                codec?.release()
            } catch (_: Exception) {
                // Already released.
            }
        }

        for ((codec, frameRate) in candidates) {
            val chosen = requested.copy(codec = codec, frameRate = frameRate)
            // Detailed format first (capture rate + bitrate mode), then minimal:
            // some hardware encoders reject the optional keys.
            for (detailed in listOf(true, false)) {
                val encoder = try {
                    newEncoder(codec)
                } catch (_: Exception) {
                    null
                } ?: break
                try {
                    encoder.configure(
                        buildFormat(codec, frameRate, detailed),
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE,
                    )
                    return encoder to chosen
                } catch (_: Exception) {
                    releaseQuietly(encoder)
                }
            }
        }
        throw IllegalStateException(
            "No usable video encoder for ${requested.codec.label} ${requested.frameRate.fps} FPS",
        )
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
            listener.onWarning(
                appContext.getString(
                    R.string.warning_audio_stopped,
                    error.message ?: error.javaClass.simpleName,
                ),
            )
        }
    }

    // ------------------------------------------------------------- muxing core

    private fun onVideoSample(bytes: ByteArray, rawInfo: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            val first = firstVideoPtsUs ?: rawInfo.presentationTimeUs.also {
                firstVideoPtsUs = it
                flushEarlyAudioLocked()
            }
            var pts = (rawInfo.presentationTimeUs - first).coerceAtLeast(0L)
            if (pts < lastVideoPtsUs) pts = lastVideoPtsUs
            lastVideoPtsUs = pts
            writeOrQueueLocked(TrackKind.VIDEO, bytes, adjustedInfo(rawInfo, pts))
        }
    }

    private fun onAudioSample(bytes: ByteArray, rawInfo: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            val base = firstVideoPtsUs
            if (base == null) {
                // Audio was captured before the first video frame: wait for
                // the video time origin before deciding the relative PTS.
                earlyAudioSamples.add(PendingSample(TrackKind.AUDIO, bytes, rawInfo))
                return
            }
            val pts = rawInfo.presentationTimeUs - base
            if (pts < 0L) return // Audio before video start: drop to keep A/V sync.
            var adjusted = pts
            if (adjusted < lastAudioPtsUs) adjusted = lastAudioPtsUs
            lastAudioPtsUs = adjusted
            writeOrQueueLocked(TrackKind.AUDIO, bytes, adjustedInfo(rawInfo, adjusted))
        }
    }

    /** Aligns buffered pre-video audio with the first video frame. */
    private fun flushEarlyAudioLocked() {
        val base = firstVideoPtsUs ?: return
        val iterator = earlyAudioSamples.iterator()
        while (iterator.hasNext()) {
            val sample = iterator.next()
            val pts = sample.info.presentationTimeUs - base
            iterator.remove()
            if (pts < 0L) continue // Before video start: discard.
            var adjusted = pts
            if (adjusted < lastAudioPtsUs) adjusted = lastAudioPtsUs
            lastAudioPtsUs = adjusted
            writeOrQueueLocked(TrackKind.AUDIO, sample.bytes, adjustedInfo(sample.info, adjusted))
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
        // Do NOT stop the projection here: it is kept alive so the floating
        // capsule can start further recordings without the consent dialog.
        // ProjectionSession.release() stops it when the user closes the capsule.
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
