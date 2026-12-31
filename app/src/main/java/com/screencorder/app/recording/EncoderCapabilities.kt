package com.screencorder.app.recording

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.ResolutionMode
import kotlin.math.min

/** Capture size + requested settings, before encoder negotiation. */
data class EffectiveVideoConfig(
    val settings: RecordingSettings,
    val width: Int,
    val height: Int,
    val encoderName: String?,
)

/**
 * Resolves the capture size for a recording and locates hardware encoders.
 *
 * Codec/FPS negotiation deliberately does NOT happen here: several OEM
 * encoders (notably MediaTek HEVC) report `isFormatSupported=false` for
 * surface formats they can actually configure, so capability checks alone
 * reject combinations the hardware handles fine (verified on a Redmi
 * Note 14 4G: HEVC was discarded without ever being tried). Instead,
 * `ScreenRecorderEngine` tries codec/FPS candidates against real
 * `configure()` calls and only downgrades when configuring truly fails.
 */
object EncoderCapabilities {

    fun resolve(
        requested: RecordingSettings,
        displayWidth: Int,
        displayHeight: Int,
    ): EffectiveVideoConfig {
        val s = requested.sanitized()
        val (width, height) = fitSize(displayWidth, displayHeight, s.resolution)
        return EffectiveVideoConfig(
            settings = s,
            width = width,
            height = height,
            encoderName = findVideoEncoder(s.codec.mimeType)?.name,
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
}
