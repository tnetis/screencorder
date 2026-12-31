package com.screencorder.app.recording

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.screencorder.app.data.AudioSourceMode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures PCM audio (stereo when possible, mono as fallback) from either
 * the device's internal playback (`AudioPlaybackCapture`, Android 10+) or
 * the microphone, and encodes it to AAC-LC for the MP4 muxer.
 *
 * Encoded samples are delivered through [onEncodedBuffer] *without* the
 * muxer being touched here: [com.screencorder.app.recording.ScreenRecorderEngine]
 * owns it and queues samples until every track format is known.
 */
class AudioCaptureEncoder(
    private val appContext: Context,
    private val mediaProjection: MediaProjection,
    private val mode: AudioSourceMode,
    private val bitrateKbps: Int,
    private val onFormatChanged: (MediaFormat) -> Unit,
    private val onEncodedBuffer: (ByteArray, MediaCodec.BufferInfo) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val sampleRate = 48_000

    @Volatile
    private var running = false

    /**
     * While paused the capture loop keeps reading (and counting) frames but
     * discards them instead of feeding the encoder. Presentation timestamps
     * therefore keep advancing across the pause, matching the real-time gap
     * the video track gets from the display timestamps, so A/V sync holds.
     */
    @Volatile
    private var paused = false

    fun setPaused(value: Boolean) {
        paused = value
    }

    private val started = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    private var codec: MediaCodec? = null
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private var outputChannels = 2

    /** CLOCK_MONOTONIC timestamp (µs) of the first captured audio frame. */
    @Volatile
    private var baseTimestampUs = 0L

    fun start() {
        require(mode != AudioSourceMode.NONE) { "AudioCaptureEncoder with no audio source" }
        check(started.compareAndSet(false, true)) { "AudioCaptureEncoder already started" }

        val (audioRecord, channels) = createRecorder()
        recorder = audioRecord
        outputChannels = channels

        var encoder: MediaCodec? = null
        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                channels,
            ).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1_000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8_192)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            codec = encoder

            running = true
            audioRecord.startRecording()
            baseTimestampUs = System.nanoTime() / 1_000L
            thread = Thread({ captureLoop() }, "audio-capture").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            // Release partially created resources: start() can fail here
            // (e.g. RECORD_AUDIO revoked, codec busy) and the engine degrades
            // to video-only.
            running = false
            try {
                encoder?.release()
            } catch (_: Exception) {
                // Ignore.
            }
            codec = null
            try {
                audioRecord.release()
            } catch (_: Exception) {
                // Ignore.
            }
            recorder = null
            throw e
        }
    }

    /** Stops capture, queues end-of-stream and drains pending AAC samples. */
    fun stop() {
        if (!started.get()) return
        running = false
        try {
            recorder?.stop()
        } catch (_: Exception) {
            // Already stopped.
        }
        try {
            thread?.join(2_500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        releaseResources()
    }

    private fun captureLoop() {
        val encoder = codec ?: return
        var totalFrames = 0L
        var eosQueued = false
        val discardBuffer = ByteArray(4_096)
        fun ptsForFrames(frames: Long): Long =
            baseTimestampUs + frames * 1_000_000L / sampleRate
        try {
            while (running) {
                if (paused) {
                    val record = recorder
                    if (record != null) {
                        val read = try {
                            record.read(discardBuffer, 0, discardBuffer.size)
                        } catch (_: Exception) {
                            0
                        }
                        if (read > 0) {
                            totalFrames += read / (outputChannels * 2)
                        }
                    }
                    drainAvailable(encoder, timeoutUs = 0)
                    continue
                }
                val inputIndex = encoder.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val input = encoder.getInputBuffer(inputIndex)
                    val record = recorder
                    if (input != null && record != null) {
                        val read = try {
                            record.read(input, input.capacity())
                        } catch (_: Exception) {
                            -1
                        }
                        if (read < 0) {
                            val ptsUs = ptsForFrames(totalFrames)
                            queueSafely(encoder, inputIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                            break
                        }
                        val ptsUs = ptsForFrames(totalFrames)
                        queueSafely(encoder, inputIndex, 0, read, ptsUs, 0)
                        totalFrames += read / (outputChannels * 2)
                    }
                }
                // Keep the encoder drained while capturing so it never stalls.
                drainAvailable(encoder, timeoutUs = 0)
            }
            if (!eosQueued) {
                // Planned stop: signal EOS so the remaining samples flush out.
                var attempts = 0
                while (!eosQueued && attempts < 50) {
                    val inputIndex = encoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val ptsUs = ptsForFrames(totalFrames)
                        queueSafely(encoder, inputIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    }
                    attempts++
                }
            }
        } catch (e: Exception) {
            if (running) onError(e)
        } finally {
            drainAvailable(encoder, timeoutUs = 10_000, untilStreamDone = true)
            releaseResources()
        }
    }

    private fun queueSafely(
        encoder: MediaCodec,
        index: Int,
        offset: Int,
        size: Int,
        presentationTimeUs: Long,
        flags: Int,
    ) {
        try {
            encoder.queueInputBuffer(index, offset, size, presentationTimeUs, flags)
        } catch (_: Exception) {
            // Encoder already torn down (stop raced with capture).
        }
    }

    /** Handles at most one output event; returns true on end-of-stream. */
    private fun drainAvailable(
        encoder: MediaCodec,
        timeoutUs: Int,
        untilStreamDone: Boolean = false,
    ): Boolean {
        var streamDone = false
        var iterations = 0
        while (!streamDone) {
            val info = MediaCodec.BufferInfo()
            val index = try {
                encoder.dequeueOutputBuffer(info, timeoutUs.toLong())
            } catch (_: Exception) {
                return true
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        onFormatChanged(encoder.outputFormat)
                    } catch (_: Exception) {
                        // Muxer already gone.
                    }
                }
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val copy = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(copy)
                        onEncodedBuffer(copy, cloneInfo(info))
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        encoder.releaseOutputBuffer(index, false)
                    } catch (_: Exception) {
                        // Encoder already released.
                    }
                    if (eos) streamDone = true
                }
                else -> {
                    // INFO_TRY_AGAIN_LATER: nothing more right now.
                    if (!untilStreamDone) return false
                }
            }
            iterations++
            if (iterations > 2_000) return true // Safety valve against spinning.
        }
        return streamDone
    }

    private fun cloneInfo(info: MediaCodec.BufferInfo): MediaCodec.BufferInfo =
        MediaCodec.BufferInfo().apply {
            offset = 0
            size = info.size
            presentationTimeUs = info.presentationTimeUs
            flags = info.flags
        }

    private fun releaseResources() {
        if (!released.compareAndSet(false, true)) return
        try {
            codec?.release()
        } catch (_: Exception) {
            // Already released.
        }
        codec = null
        try {
            recorder?.release()
        } catch (_: Exception) {
            // Already released.
        }
        recorder = null
    }

    private fun createRecorder(): Pair<AudioRecord, Int> {
        var lastError: Exception? = null
        for (channels in listOf(2, 1)) {
            try {
                val record = buildRecorder(channels)
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    return record to channels
                }
                record.release()
                lastError = IllegalStateException("AudioRecord not initialized (channels=$channels)")
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException("Could not initialise AudioRecord", lastError)
    }

    private fun buildRecorder(channels: Int): AudioRecord {
        // The UI asks for RECORD_AUDIO before starting, but it can be revoked
        // in Settings at any moment: fail loudly instead of building blindly.
        if (ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }
        val channelMask = if (channels == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        require(minBuffer > 0) { "Invalid minimum buffer size: $minBuffer" }

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(channelMask)
            .build()

        val builder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes((minBuffer * 2).coerceAtLeast(8_192))

        when (mode) {
            AudioSourceMode.INTERNAL -> builder.setAudioPlaybackCaptureConfig(
                buildInternalCaptureConfig(),
            )
            AudioSourceMode.MICROPHONE -> builder.setAudioSource(MediaRecorder.AudioSource.MIC)
            AudioSourceMode.NONE -> error("No audio source")
        }
        return builder.build()
    }

    private fun buildInternalCaptureConfig(): AudioPlaybackCaptureConfiguration =
        AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
}
