package com.humga.avtoolbox

import android.media.MediaCodecList
import android.util.Log

internal enum class AppendMethod(val progressLabel: String, val resultLabel: String) {
    COPY("Copying streams…", "Stream copied"),
    ENCODE("Re-encoding…", "Re-encoded"),
}

internal enum class AppendVideoFormat(val label: String, val extension: String, val mime: String, val muxer: String) {
    MP4("MP4", "mp4", "video/mp4", "mp4"),
    MKV("Matroska (MKV)", "mkv", "video/x-matroska", "matroska"),
}

internal enum class AppendVideoCodec(val label: String, val encoder: String, val hardwareMime: String? = null) {
    MPEG4("MPEG-4", "mpeg4"),
    H264("H.264", "h264_mediacodec", "video/avc"),
    HEVC("H.265 / HEVC", "hevc_mediacodec", "video/hevc"),
    FFV1("FFV1 (lossless)", "ffv1");

    fun available(format: AppendVideoFormat, deviceEncoders: Set<String>): Boolean =
        (this != FFV1 || format == AppendVideoFormat.MKV) && (hardwareMime == null || hardwareMime in deviceEncoders)
}

internal fun deviceVideoEncoders(): Set<String> = try {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder }.flatMap { it.supportedTypes.asIterable() }.toSet()
} catch (ex: RuntimeException) {
    Log.w(LOG_TAG, "Checking device video encoders", ex)
    emptySet()
}

internal enum class AppendVideoBitrate(val label: String, val kbps: Int? = null) {
    AUTO("Automatic"),
    SMALL("2 Mbps", 2_000),
    BALANCED("4 Mbps", 4_000),
    HIGH("8 Mbps", 8_000),
    VERY_HIGH("16 Mbps", 16_000),
    MAXIMUM("32 Mbps", 32_000),
}

internal enum class AppendResolution(val label: String, val maxWidth: Int?, val maxHeight: Int?) {
    SOURCE("First clip", null, null),
    HD("Up to 720p", 1280, 720),
    FULL_HD("Up to 1080p", 1920, 1080),
    UHD("Up to 2160p", 3840, 2160),
}

internal enum class AppendFrameRate(val label: String, val value: String?) {
    SOURCE("First clip", null),
    FPS24("24 fps", "24"),
    FPS25("25 fps", "25"),
    FPS30("30 fps", "30"),
    FPS50("50 fps", "50"),
    FPS60("60 fps", "60"),
}

internal enum class AppendVideoAudio(val label: String, val encoder: String) {
    AAC("AAC", "aac"),
    OPUS("Opus", "libopus"),
    FLAC("FLAC", "flac");

    fun available(format: AppendVideoFormat): Boolean = this == AAC || format == AppendVideoFormat.MKV
}

internal enum class AppendSampleRate(val label: String, val hz: Int) {
    RATE_44100("44.1 kHz", 44_100),
    RATE_48000("48 kHz", 48_000),
}

internal enum class AppendChannels(val label: String, val layout: String, val count: Int) {
    MONO("Mono", "mono", 1),
    STEREO("Stereo", "stereo", 2),
}

internal data class AppendEncoding(
    val videoCodec: AppendVideoCodec = AppendVideoCodec.MPEG4,
    val videoBitrate: AppendVideoBitrate = AppendVideoBitrate.AUTO,
    val resolution: AppendResolution = AppendResolution.FULL_HD,
    val frameRate: AppendFrameRate = AppendFrameRate.FPS30,
    val videoAudio: AppendVideoAudio = AppendVideoAudio.AAC,
    val audioQuality: AudioQuality = AudioQuality.STANDARD,
    val sampleRate: AppendSampleRate = AppendSampleRate.RATE_48000,
    val channels: AppendChannels = AppendChannels.STEREO,
    val effects: AudioEffects = AudioEffects(),
)

internal val AppendState.hasAudio: Boolean
    get() = kind == AppendKind.AUDIO || items.isEmpty() || items.any { it.tracks.isNotEmpty() }

internal val AppendState.audioEffectsActive: Boolean
    get() = hasAudio && encoding.effects.forDuration(appendDuration).requiresEncoding(items.size > 1)

internal val AppendState.appendDuration: Long?
    get() {
        val durations = items.map { item ->
            if (kind == AppendKind.AUDIO) item.tracks.firstOrNull()?.durationMillis ?: item.durationMillis
            else item.videoStream?.allProperties?.optString("duration").toMillis() ?: item.durationMillis
        }
        return durations.filterNotNull().sum().takeIf { durations.none { it == null } && it > 0 }
    }

internal val AppendState.usesOpus: Boolean
    get() = if (kind == AppendKind.VIDEO) encoding.videoAudio == AppendVideoAudio.OPUS else format == AudioFormat.OPUS

internal val AppendState.hasLosslessAudio: Boolean
    get() = if (kind == AppendKind.VIDEO) encoding.videoAudio == AppendVideoAudio.FLAC
        else format == AudioFormat.FLAC || format == AudioFormat.WAV
