package com.humga.avtoolbox

import android.os.Build
import com.arthenica.ffmpegkit.StreamInformation
import kotlin.math.roundToInt

internal data class VideoGeometry(val width: Int, val height: Int, val fps: String)

internal fun videoGeometry(
    stream: StreamInformation?,
    resolution: AppendResolution = AppendResolution.SOURCE,
    preferredFps: String? = null,
): VideoGeometry {
    val rotation = stream?.allProperties?.optJSONArray("side_data_list")?.let { data ->
        (0 until data.length()).firstNotNullOfOrNull { i ->
            data.optJSONObject(i)?.takeIf { it.has("rotation") }?.optInt("rotation")
        }
    } ?: 0
    val sideways = rotation % 180 != 0
    val pixelAspect = stream?.allProperties?.optString("sample_aspect_ratio")?.split(':', limit = 2)
    val numerator = pixelAspect?.getOrNull(0)?.toIntOrNull() ?: 0
    val denominator = pixelAspect?.getOrNull(1)?.toIntOrNull() ?: 0
    val pixelWidth = if (numerator > 0 && denominator > 0) numerator.toDouble() / denominator else 1.0
    val displayWidth = ((stream?.width ?: 1280L) * pixelWidth).coerceAtLeast(2.0)
    val displayHeight = (stream?.height ?: 720L).toDouble().coerceAtLeast(2.0)
    val firstWidth = if (sideways) displayHeight else displayWidth
    val firstHeight = if (sideways) displayWidth else displayHeight
    val scale = if (resolution.maxWidth != null && resolution.maxHeight != null) {
        minOf(1.0, resolution.maxWidth / maxOf(firstWidth, firstHeight),
            resolution.maxHeight / minOf(firstWidth, firstHeight))
    } else 1.0
    val width = ((firstWidth * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    val height = ((firstHeight * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    val sourceFps = stream?.averageFrameRate?.takeIf { frameRateValue(it) != null }
    return VideoGeometry(width, height, preferredFps ?: sourceFps ?: "30")
}

internal fun fitVideo(geometry: VideoGeometry): String {
    val (width, height) = geometry
    return "scale=$width:$height:force_original_aspect_ratio=decrease:" +
        "force_divisible_by=2:reset_sar=1,pad=$width:$height:(ow-iw)/2:(oh-ih)/2"
}

internal fun videoEncodingArgs(codec: AppendVideoCodec, bitrate: AppendVideoBitrate, geometry: VideoGeometry): List<String> = buildList {
    addAll(listOf("-map", "[video]", "-c:v", codec.encoder, "-threads:v", "2"))
    if (codec.hardwareMime != null) {
        // Extract the headers from actual packets. Some Android encoders do not resume after
        // FFmpeg drains a dummy frame to obtain the global header.
        addAll(listOf("-flags:v", "-global_header", "-bsf:v", "extract_extradata"))
        if (Build.VERSION.SDK_INT >= 28) addAll(listOf("-ndk_codec", "1", "-ndk_async", "1"))
    }
    if (codec == AppendVideoCodec.FFV1) return@buildList
    val selectedBitrate = bitrate.kbps
    when {
        selectedBitrate != null -> addAll(listOf("-b:v", "${selectedBitrate}k"))
        codec == AppendVideoCodec.MPEG4 -> addAll(listOf("-q:v", "3"))
        else -> {
            val framesPerSecond = frameRateValue(geometry.fps) ?: 30.0
            val bitsPerPixel = if (codec == AppendVideoCodec.HEVC) 0.09 else 0.14
            val kbps = (geometry.width.toDouble() * geometry.height * framesPerSecond * bitsPerPixel / 1_000)
                .roundToInt().coerceIn(500, 40_000)
            addAll(listOf("-b:v", "${kbps}k"))
        }
    }
}

internal fun frameRateValue(value: String?): Double? {
    val rates = value?.split('/', limit = 2) ?: return null
    val numerator = rates.first().toIntOrNull() ?: return null
    val denominator = if (rates.size == 2) rates[1].toIntOrNull() ?: return null else 1
    if (numerator <= 0 || denominator <= 0) return null
    return (numerator.toDouble() / denominator).takeIf { it in 1.0..240.0 }
}
