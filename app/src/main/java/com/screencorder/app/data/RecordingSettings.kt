package com.screencorder.app.data

/** Frames per second for the video encoder. */
enum class FrameRate(val fps: Int, val label: String) {
    FPS_30(30, "30 FPS"),
    FPS_60(60, "60 FPS"),
}

/** Capture size relative to the device screen. */
enum class ResolutionMode(val label: String, val maxWidth: Int, val maxHeight: Int) {
    NATIVE("Nativa", Int.MAX_VALUE, Int.MAX_VALUE),
    FULL_HD("1080p", 1920, 1080),
    HD("720p", 1280, 720),
}

/** Hardware video codec used for encoding. */
enum class VideoCodec(val mimeType: String, val label: String) {
    AVC("video/avc", "H.264"),
    HEVC("video/hevc", "H.265"),
}

/** Which audio source (if any) is recorded alongside the video. */
enum class AudioSourceMode(val label: String) {
    NONE("Sin audio"),
    INTERNAL("Audio del teléfono"),
    MICROPHONE("Micrófono"),
}

/**
 * Immutable snapshot of every recording option.
 *
 * Defaults favour good quality with broad compatibility: 30 FPS at
 * 12 Mbps downscaled to at most 1080p, H.264 (plays everywhere) and no
 * audio (so no microphone permission is needed unless the user asks).
 */
data class RecordingSettings(
    val frameRate: FrameRate = FrameRate.FPS_30,
    val videoBitrateMbps: Int = DEFAULT_VIDEO_BITRATE_MBPS,
    val resolution: ResolutionMode = ResolutionMode.FULL_HD,
    val codec: VideoCodec = VideoCodec.AVC,
    val audioSource: AudioSourceMode = AudioSourceMode.NONE,
    val audioBitrateKbps: Int = DEFAULT_AUDIO_BITRATE_KBPS,
    val stopOnScreenOff: Boolean = true,
    val showFloatingControls: Boolean = true,
) {
    val usesAudio: Boolean get() = audioSource != AudioSourceMode.NONE

    fun videoBitrateBps(): Int = sanitized().videoBitrateMbps * 1_000_000

    fun audioBitrateBps(): Int = if (usesAudio) sanitized().audioBitrateKbps * 1_000 else 0

    /** One-line human summary, e.g. for the sticky bar, notification and saved toast. */
    fun summaryLine(width: Int, height: Int): String {
        val s = sanitized()
        val audio = if (s.usesAudio) {
            "${s.audioSource.label} · ${s.audioBitrateKbps} kbps"
        } else {
            "Sin audio"
        }
        return "${width}×${height} · ${s.frameRate.fps} FPS · ${s.codec.label} · " +
            "${s.videoBitrateMbps} Mbps · $audio"
    }

    /** Rough output size per recorded minute, in decimal megabytes. */
    fun estimatedMegabytesPerMinute(): Double {
        val s = sanitized()
        val totalBps = s.videoBitrateMbps * 1_000_000L +
            if (s.usesAudio) s.audioBitrateKbps * 1_000L else 0L
        return totalBps * 60.0 / 8.0 / 1_000_000.0
    }

    /** Returns a copy with values clamped to the ranges supported by the UI. */
    fun sanitized(): RecordingSettings = copy(
        videoBitrateMbps = videoBitrateMbps.coerceIn(MIN_VIDEO_BITRATE_MBPS, MAX_VIDEO_BITRATE_MBPS),
        audioBitrateKbps = audioBitrateKbps.coerceIn(MIN_AUDIO_BITRATE_KBPS, MAX_AUDIO_BITRATE_KBPS),
    )

    companion object {
        const val DEFAULT_VIDEO_BITRATE_MBPS = 12
        const val DEFAULT_AUDIO_BITRATE_KBPS = 192
        const val MIN_VIDEO_BITRATE_MBPS = 1
        const val MAX_VIDEO_BITRATE_MBPS = 64
        const val MIN_AUDIO_BITRATE_KBPS = 64
        const val MAX_AUDIO_BITRATE_KBPS = 320

        val VIDEO_BITRATE_PRESETS_MBPS = listOf(4, 8, 12, 16, 24, 32)
        val AUDIO_BITRATE_PRESETS_KBPS = listOf(128, 192, 256)

        val DEFAULT = RecordingSettings()
    }
}
