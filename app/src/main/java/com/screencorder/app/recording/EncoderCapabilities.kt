package com.screencorder.app.recording

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import com.screencorder.app.data.FrameRate
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.ResolutionMode
import com.screencorder.app.data.VideoCodec
import kotlin.math.min

/** A [RecordingSettings] choice validated against the actual hardware. */
data class EffectiveVideoConfig(
    val settings: RecordingSettings,
    val width: Int,
    val height: Int,
    val encoderName: String?,
)

/**
 * Queries the device's hardware encoders so a recording never asks for
 * something the phone cannot do (notably 60 FPS): the chosen codec, size
 * and frame rate are checked against `MediaCodecList` capabilities and
 * gracefully downgraded (HEVC -> H.264, 60 -> 30 FPS) when unsupported.
 */
object EncoderCapabilities {

    fun resolve(
        requested: RecordingSettings,
        displayWidth: Int,
        displayHeight: Int,
    ): EffectiveVideoConfig {
        val s = requested.sanitized()
        val (width, height) = fitSize(displayWidth, displayHeight, s.resolution)

        val attempts = listOf(
            s.codec to s.frameRate,
            s.codec to FrameRate.FPS_30,
            VideoCodec.AVC to s.frameRate,
            VideoCodec.AVC to FrameRate.FPS_30,
        ).distinct()

        for ((codec, frameRate) in attempts) {
            val encoder = findVideoEncoder(codec.mimeType) ?: continue
            val effective = if (codec == s.codec && frameRate == s.frameRate) s
                else s.copy(codec = codec, frameRate = frameRate)
            if (isSupported(encoder, codec.mimeType, width, height, frameRate.fps)) {
                return EffectiveVideoConfig(effective, width, height, encoder.name)
            }
        }
        // Last resort: let MediaCodec.createEncoderByType decide at configure time.
        return EffectiveVideoConfig(
            s.copy(codec = VideoCodec.AVC, frameRate = FrameRate.FPS_30),
            width,
            height,
            encoderName = null,
        )
    }

    /**
     * Size that fits the requested [mode] without ever upscaling, even-aligned.
     * Limits apply to the long/short edges, so portrait screens get e.g.
     * 864x1920 for FULL_HD instead of being squeezed into a landscape box.
     */
    fun fitSize(displayWidth: Int, displayHeight: Int, mode: ResolutionMode): Pair<Int, Int> {
        val longLimit = maxOf(mode.maxWidth, mode.maxHeight).toDouble()
        val shortLimit = minOf(mode.maxWidth, mode.maxHeight).toDouble()
        val displayLong = maxOf(displayWidth, displayHeight).coerceAtLeast(1).toDouble()
        val displayShort = minOf(displayWidth, displayHeight).coerceAtLeast(1).toDouble()
        val scale = min(1.0, min(longLimit / displayLong, shortLimit / displayShort))
        val width = alignDownEven((displayWidth * scale).toInt())
        val height = alignDownEven((displayHeight * scale).toInt())
        return width to height
    }

    private fun alignDownEven(value: Int): Int = ((value / 2) * 2).coerceAtLeast(2)

    /**
     * Picks a hardware encoder for [mimeType] when one exists. Software
     * encoders (the `google` / `c2.android` ones) are only used as fallback
     * because they cannot sustain 60 FPS at high bitrates.
     */
    fun findVideoEncoder(mimeType: String): MediaCodecInfo? {
        val candidates = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
            }
        } catch (_: Exception) {
            return null
        }
        return candidates.minByOrNull { info ->
            val name = info.name.lowercase()
            if (name.contains("google") || name.startsWith("c2.android")) 1 else 0
        }
    }

    private fun isSupported(
        encoder: MediaCodecInfo,
        mimeType: String,
        width: Int,
        height: Int,
        fps: Int,
    ): Boolean {
        val caps = try {
            encoder.getCapabilitiesForType(mimeType)
        } catch (_: Exception) {
            return false
        }
        val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        }
        val formatOk = try {
            caps.isFormatSupported(format)
        } catch (_: Exception) {
            true // Unknown: let configure() be the judge.
        }
        if (!formatOk) return false

        val videoCaps = try {
            caps.videoCapabilities
        } catch (_: Exception) {
            null
        } ?: return true
        val fpsOk = try {
            // Per-size range (Double) when available; generic range is Int.
            val forSize = videoCaps.getSupportedFrameRatesFor(width, height)
            forSize?.contains(fps.toDouble())
                ?: videoCaps.supportedFrameRates?.contains(fps)
                ?: true
        } catch (_: Exception) {
            true
        }
        return fpsOk
    }
}
