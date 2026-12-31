package com.screencorder.app

import com.screencorder.app.data.AudioSourceMode
import com.screencorder.app.data.FrameRate
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.ResolutionMode
import com.screencorder.app.data.VideoCodec
import com.screencorder.app.recording.EncoderCapabilities
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingSettingsTest {

    @Test
    fun estimatedSizeIncludesAudioOnlyWhenEnabled() {
        val videoOnly = RecordingSettings(videoBitrateMbps = 12, audioSource = AudioSourceMode.NONE)
        val withAudio = videoOnly.copy(
            audioSource = AudioSourceMode.MICROPHONE,
            audioBitrateKbps = 192,
        )

        assertEquals(90.0, videoOnly.estimatedMegabytesPerMinute(), 0.01)
        assertEquals(91.44, withAudio.estimatedMegabytesPerMinute(), 0.01)
    }

    @Test
    fun summaryLineDescribesEffectiveSetup() {
        val settings = RecordingSettings(
            frameRate = FrameRate.FPS_60,
            videoBitrateMbps = 24,
            codec = VideoCodec.HEVC,
            audioSource = AudioSourceMode.INTERNAL,
            audioBitrateKbps = 128,
        )
        assertEquals(
            "610×1280 · 60 FPS · H.265 · 24 Mbps · Audio del teléfono · 128 kbps",
            settings.summaryLine(610, 1280),
        )
        assertEquals(
            "610×1280 · 60 FPS · H.265 · 24 Mbps · Sin audio",
            settings.copy(audioSource = AudioSourceMode.NONE).summaryLine(610, 1280),
        )
    }

    @Test
    fun sanitizedClampsBitrates() {
        val clamped = RecordingSettings(
            videoBitrateMbps = 500,
            audioBitrateKbps = 1,
        ).sanitized()

        assertEquals(RecordingSettings.MAX_VIDEO_BITRATE_MBPS, clamped.videoBitrateMbps)
        assertEquals(RecordingSettings.MIN_AUDIO_BITRATE_KBPS, clamped.audioBitrateKbps)
    }

    @Test
    fun fitSizeDownscalesWithoutUpscaling() {
        assertEquals(
            1920 to 864,
            EncoderCapabilities.fitSize(2400, 1080, ResolutionMode.FULL_HD),
        )
        assertEquals(
            1280 to 720,
            EncoderCapabilities.fitSize(1920, 1080, ResolutionMode.HD),
        )
        assertEquals(
            1080 to 2400,
            EncoderCapabilities.fitSize(1080, 2400, ResolutionMode.NATIVE),
        )
        assertEquals(
            864 to 1920,
            EncoderCapabilities.fitSize(1080, 2400, ResolutionMode.FULL_HD),
        )
    }
}
