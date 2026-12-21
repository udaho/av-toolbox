package com.humga.avtoolbox

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.arthenica.ffmpegkit.StreamInformation
import java.io.Closeable
import java.io.File

internal fun appendCopyStreams(settings: AppendState): List<StreamInformation>? {
    if (settings.items.size < 2 || settings.items.any { it.durationMillis == null }) return null
    val video = settings.kind == AppendKind.VIDEO
    val streams = settings.items.map { source ->
        if (video) {
            listOfNotNull(source.videoStream) + source.info.streams.orEmpty().filter { it.type == "audio" }
        } else {
            listOfNotNull(source.info.streams.orEmpty().firstOrNull { it.type == "audio" })
        }
    }
    val first = streams.first()
    if (first.isEmpty() || first.any { !copyFitsOutput(it, settings) }) return null
    val signature = first.map { it.copySignature() ?: return null }
    return first.takeIf { streams.all { group -> group.map { it.copySignature() } == signature } }
}

private fun copyFitsOutput(stream: StreamInformation, settings: AppendState): Boolean {
    return if (settings.kind == AppendKind.VIDEO) stream.fitsVideoCopy(settings.videoFormat)
    else audioCodecFitsCopy(stream.codec, settings.format)
}

internal fun StreamInformation.fitsVideoCopy(format: AppendVideoFormat): Boolean {
    val codec = codec?.takeIf { it.isNotBlank() && it != "unknown" } ?: return false
    if (format == AppendVideoFormat.MKV) return true
    return when (type) {
        "video" -> codec in setOf("h264", "hevc", "mpeg4", "av1", "vp9", "mjpeg")
        "audio" -> codec in setOf("aac", "mp3", "alac", "ac3", "eac3", "opus")
        else -> false
    }
}

internal fun audioCodecFitsCopy(codec: String?, format: AudioFormat): Boolean =
    when (format) {
        AudioFormat.MP3 -> codec == "mp3"
        AudioFormat.VORBIS -> codec == "vorbis"
        AudioFormat.OPUS -> codec == "opus"
        AudioFormat.FLAC -> codec == "flac"
        AudioFormat.AAC -> codec == "aac"
        AudioFormat.WAV -> codec?.startsWith("pcm_") == true
    }

private val audioParameters = listOf("sample_fmt", "sample_rate", "channels", "channel_layout", "bits_per_sample")
private val videoParameters = listOf(
    "width", "height", "pix_fmt", "sample_aspect_ratio", "field_order",
    "color_range", "color_space", "color_transfer", "color_primaries", "chroma_location",
)
private val codecsWithConfiguration = setOf("aac", "alac", "vorbis", "opus", "flac", "h264", "hevc", "av1", "ffv1")

private fun StreamInformation.copySignature(): List<String>? {
    val properties = allProperties ?: return null
    val position = index ?: return null
    val codec = codec?.takeIf { it.isNotBlank() && it != "unknown" } ?: return null
    val timeBase = properties.optString("time_base")
    if (timeBase.isBlank() || timeBase.startsWith("0/")) return null
    val configuration = properties.optString("extradata_hash")
    if (configuration.isEmpty() && (codec in codecsWithConfiguration || properties.optInt("extradata_size") > 0)) return null
    // The concat demuxer pairs input streams by index. Extra artwork is fine if the mapped indices match.
    val parameters = if (type == "video") videoParameters else audioParameters
    if (type == "video" && (width == null || height == null)) return null
    if (type == "audio" && properties.optInt("sample_rate") <= 0) return null
    val sideData = properties.optJSONArray("side_data_list")
    val streamSideData = (0 until (sideData?.length() ?: 0)).mapNotNull { index ->
        sideData?.optJSONObject(index)?.takeUnless {
            // Replay Gain describes playback loudness. It doesn't change the encoded audio.
            type == "audio" && it.optString("side_data_type") == "Replay Gain"
        }?.toString()
    }
    return listOf(position.toString(), type.orEmpty(), codec, timeBase, configuration, properties.optString("profile")) +
        parameters.map { properties.optString(it) } + streamSideData
}

internal sealed interface AppendInput : Closeable {
    val url: String
    val options: List<String>
    fun rewind()

    data class Descriptor(val file: ParcelFileDescriptor) : AppendInput {
        val number: Int get() = file.fd
        override val url = "fd:"
        override val options: List<String> get() = listOf("-protocol_whitelist", "fd", "-fd", number.toString())
        override fun rewind() { Os.lseek(file.fileDescriptor, 0, OsConstants.SEEK_SET) }
        override fun close() = file.close()
    }

    data class CachedFile(val file: File) : AppendInput {
        override val url: String get() = file.absolutePath
        override val options = listOf("-protocol_whitelist", "file")
        override fun rewind() {}
        override fun close() { file.delete() }
    }
}

internal fun writeAppendManifest(manifest: File, inputs: List<AppendInput>) {
    manifest.bufferedWriter(Charsets.UTF_8).use { writer ->
        writer.appendLine("ffconcat version 1.0")
        for (input in inputs) {
            when (input) {
                is AppendInput.Descriptor -> {
                    writer.appendLine("file 'fd:'")
                    writer.appendLine("option fd ${input.number}")
                }
                is AppendInput.CachedFile -> writer.appendLine("file '${input.file.name}'")
            }
        }
    }
}

internal fun appendCopyMatches(expected: List<StreamInformation>, actual: List<StreamInformation>): Boolean =
    expected.size == actual.size && expected.zip(actual).all { (input, output) ->
        if (input.type != output.type || input.codec != output.codec) return@all false
        if (input.type == "video") {
            input.width == output.width && input.height == output.height &&
                input.displayTransform() == output.displayTransform()
        } else {
            input.sampleRate == output.sampleRate &&
                input.allProperties.optInt("channels") == output.allProperties.optInt("channels")
        }
    }

private fun StreamInformation.displayTransform(): Pair<String, String> {
    val sar = allProperties.optString("sample_aspect_ratio")
        .takeUnless { it.isEmpty() || it == "N/A" || it == "0:1" } ?: "1:1"
    val sideData = allProperties.optJSONArray("side_data_list")
    val matrix = (0 until (sideData?.length() ?: 0)).firstNotNullOfOrNull {
        sideData?.optJSONObject(it)?.optString("displaymatrix")?.takeIf(String::isNotEmpty)
    }
    return sar to matrix.orEmpty()
}
