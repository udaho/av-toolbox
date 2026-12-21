package com.humga.avtoolbox

import android.content.Context
import android.net.Uri
import android.util.Log
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.roundToLong

internal data class VideoEditEncoding(
    val format: AppendVideoFormat = AppendVideoFormat.MP4,
    val codec: AppendVideoCodec? = null,
    val bitrate: AppendVideoBitrate = AppendVideoBitrate.AUTO,
    val resolution: AppendResolution = AppendResolution.SOURCE,
    val frameRate: AppendFrameRate = AppendFrameRate.SOURCE,
    val audioCodec: AppendVideoAudio = AppendVideoAudio.AAC,
    val audio: AudioEncoding = AudioEncoding(sampleRate = AppendSampleRate.RATE_48000),
)

internal fun editedVideoDestination(source: SourceVideo, format: AppendVideoFormat) = TagDestination(
    "${source.name.substringBeforeLast('.').ifBlank { "Video" }} - edited.${format.extension}",
    format.mime,
)

internal class VideoEdits(context: Context) {
    private val access = MediaAccess(context)
    private val cache = context.cacheDir
    private val streamCopy = TimelineStreamCopy(context)

    suspend fun saveAs(
        source: SourceVideo,
        edit: TimelineEdit,
        uri: Uri,
        encoding: VideoEditEncoding,
        copyPlan: TimelineCopyPlan.Cut?,
        preserveModified: Boolean,
        token: ExportCancellation,
        onProgress: (Float) -> Unit,
        journal: OutputJournal,
    ): AudioOutput {
        if (uri == source.uri) throw IOException("Choose a new output file")
        val target = editedVideoDestination(source, encoding.format)
        var staged: File? = null
        try {
            val temp = File.createTempFile("edited-video-", ".${encoding.format.extension}", cache)
            staged = temp
            val date = source.modified.takeIf { preserveModified }
            val streams = source.videoCopyStreams(encoding.format)
            val effects = encoding.audio.effects.forDuration(edit.kept.sumOf { it.length })
            val effectsActive = source.tracks.isNotEmpty() && effects.requiresEncoding(edit.kept.size > 1)
            if (copyPlan != null && streams != null && !effectsActive) {
                val duration = copyPlan.kept.sumOf { it.lengthUs } / 1000.0
                val copied = streamCopy.render(source, streams, copyPlan, encoding.format.muxer, temp, token,
                    onProgress = { time -> onProgress((time / duration).toFloat().coerceIn(0f, .99f)) }) { args, _ ->
                    source.tracks.forEachIndexed { index, track -> addTrackMetadata(args, source, track, index, encoding.format) }
                    addContainerMetadata(args, source, encoding.format)
                }
                if (copied) return access.publish(temp,
                    PendingOutput(uri, target.name, target.mimeType, temp.length(), date, copied = true), token, journal)
            }
            val video = source.videoStream ?: throw IOException("The source has no video stream")
            val geometry = videoGeometry(video, encoding.resolution, encoding.frameRate.value)
            val fps = frameRateValue(geometry.fps) ?: 30.0
            val ranges = videoFrameRanges(edit.kept, fps)
            val duration = (ranges.sumOf { it.end - it.start } / fps * 1000).roundToLong().coerceAtLeast(1)
            val graph = videoEditGraph(source, geometry, fps, ranges, encoding, effects)
            val automaticCodec = if (AppendVideoCodec.H264.available(encoding.format, deviceVideoEncoders())) {
                AppendVideoCodec.H264
            } else AppendVideoCodec.MPEG4
            val codec = encoding.codec ?: automaticCodec
            try {
                render(source, geometry, graph, codec, encoding, temp, duration, token, onProgress)
            } catch (ex: IOException) {
                if (encoding.codec != null || codec != AppendVideoCodec.H264) throw ex
                token.check()
                Log.w(LOG_TAG, "Retrying edited video ${source.name} with the software encoder", ex)
                render(source, geometry, graph, AppendVideoCodec.MPEG4, encoding, temp, duration, token, onProgress)
            }
            return access.publish(temp,
                PendingOutput(uri, target.name, target.mimeType, temp.length(), date, copied = false), token, journal)
        } finally {
            staged?.delete()
        }
    }

    private suspend fun render(
        source: SourceVideo,
        geometry: VideoGeometry,
        graph: String,
        codec: AppendVideoCodec,
        encoding: VideoEditEncoding,
        temp: File,
        duration: Long,
        token: ExportCancellation,
        onProgress: (Float) -> Unit,
    ) {
        token.check()
        val args = inputArgs(access.inputParameter(source.uri), "saf")
        args += listOf("-filter_complex_threads", "2", "-abort_on", "empty_output+empty_output_stream",
            "-filter_complex", graph, "-map_metadata", "-1", "-map_chapters", "-1")
        args += videoEncodingArgs(codec, encoding.bitrate, geometry)
        for ((index, track) in source.tracks.withIndex()) {
            args += listOf("-map", "[audio$index]")
            if (encoding.audioCodec != AppendVideoAudio.FLAC) {
                args += listOf("-b:a:$index", "${encoding.audio.quality.bitrate}k")
            }
            val channels = encoding.audio.channels?.count
            if (channels != null) args += listOf("-ac:a:$index", channels.toString())
            if (encoding.audioCodec == AppendVideoAudio.OPUS) {
                args += opusSurroundArgs(channels ?: track.channels ?: 2, ":a:$index")
            }
            addTrackMetadata(args, source, track, index, encoding.format)
        }
        if (source.tracks.isNotEmpty()) args += listOf("-c:a", encoding.audioCodec.encoder)
        addContainerMetadata(args, source, encoding.format)
        args += listOf("-f", encoding.format.muxer, temp.absolutePath)
        val session = runFfmpeg(args, token) { time ->
            if (time > 0) onProgress((time / duration).toFloat().coerceIn(0f, .99f))
        }
        token.check()
        if (!ReturnCode.isSuccess(session.returnCode) || temp.length() == 0L) {
            throw IOException("FFmpeg video edit failed (code ${session.returnCode}). " +
                "${session.failStackTrace.orEmpty()} ${session.output.orEmpty()}")
        }
        val info = probeMedia(temp.absolutePath, source.name)
        val streams = info.streams.orEmpty()
        if (streams.count { it.type == "video" && !it.isAttachedPicture } != 1 ||
            streams.count { it.type == "audio" } != source.tracks.size) {
            throw IOException("The edited video did not contain the expected streams")
        }
    }

    private fun addTrackMetadata(args: MutableList<String>, source: SourceVideo, track: AudioTrack, index: Int, format: AppendVideoFormat) {
        track.language?.let { args += listOf("-metadata:s:a:$index", "language=$it") }
        val titleKey = if (format == AppendVideoFormat.MP4) "handler_name" else "title"
        track.title?.let { args += listOf("-metadata:s:a:$index", "$titleKey=$it") }
        val input = source.info.streams.orEmpty().firstOrNull { it.index?.toInt() == track.index }
        val dispositions = input?.allProperties?.optJSONObject("disposition")?.let { flags ->
            flags.keys().asSequence().filter { flags.optInt(it) == 1 }.joinToString("+")
        }.orEmpty()
        args += listOf("-disposition:a:$index", dispositions.ifEmpty { "0" })
    }

    private fun addContainerMetadata(args: MutableList<String>, source: SourceVideo, format: AppendVideoFormat) {
        val tagContainer = if (format == AppendVideoFormat.MP4) TagContainer.MP4 else TagContainer.MKV
        for ((key, value) in textTags(tagContainer, source.tags)) {
            args += listOf("-metadata", "$key=$value")
        }
        if (format == AppendVideoFormat.MP4) args += listOf("-movflags", "+faststart")
    }
}

private data class VideoFrameRange(val start: Long, val end: Long)

private fun videoFrameRanges(kept: List<MediaRange>, fps: Double): List<VideoFrameRange> {
    val ranges = mutableListOf<VideoFrameRange>()
    for (range in kept) {
        val start = (range.start / 1000.0 * fps).roundToLong()
        val end = (range.end / 1000.0 * fps).roundToLong().coerceAtLeast(start + 1)
        val previous = ranges.lastOrNull()
        if (previous != null && start <= previous.end) {
            ranges[ranges.lastIndex] = VideoFrameRange(previous.start, maxOf(previous.end, end))
        } else {
            ranges += VideoFrameRange(start, end)
        }
    }
    return ranges
}

private fun videoEditGraph(
    source: SourceVideo,
    geometry: VideoGeometry,
    fps: Double,
    ranges: List<VideoFrameRange>,
    encoding: VideoEditEncoding,
    effects: AudioEffects,
): String {
    val graph = mutableListOf<String>()
    val videoStream = source.videoStream ?: throw IOException("The source has no video stream")
    val end = frameTime(ranges.last().end, fps)
    val pixelFormat = if (encoding.codec == AppendVideoCodec.FFV1) "" else "format=yuv420p,"
    val video = "[0:${videoStream.index}]${fitVideo(geometry)},${pixelFormat}fps=${geometry.fps}:start_time=0," +
        "tpad=stop_mode=clone:stop_duration=$end"
    graph += splitEditInput(video, "v", "split", ranges.size)
    val audioRates = source.tracks.map { track ->
        if (encoding.audioCodec == AppendVideoAudio.OPUS) 48_000 else encoding.audio.sampleRate?.hz ?: track.sampleRate ?: 48_000
    }
    val audioLabel = if (effects.loudness == LoudnessTarget.OFF) "audio" else "joinedAudio"
    for ((index, track) in source.tracks.withIndex()) {
        // Align audio to the source timeline before splitting. This also keeps delayed
        // and shorter tracks aligned to segments where they contain silence.
        val sampleRate = audioRates[index]
        val audio = "[0:${track.index}]aresample=$sampleRate:async=1:first_pts=0,apad=whole_dur=$end"
        graph += splitEditInput(audio, "a${index}_", "asplit", ranges.size)
    }
    for ((index, range) in ranges.withIndex()) {
        val videoLabel = if (ranges.size == 1) "video" else "video$index"
        graph += "[v$index]trim=start_frame=${range.start}:end_frame=${range.end},setpts=PTS-STARTPTS[$videoLabel]"
        val length = ((range.end - range.start) / fps * 1_000).roundToLong()
        for (track in source.tracks.indices) {
            val output = if (ranges.size == 1) "$audioLabel$track" else "partAudio${track}_$index"
            val filters = listOf("atrim=start=${frameTime(range.start, fps)}:end=${frameTime(range.end, fps)}", "asetpts=PTS-STARTPTS") +
                effects.fade.filters(length, index, ranges.size)
            graph += "[a${track}_$index]" + filters.joinToString(",") + "[$output]"
        }
    }
    if (ranges.size > 1) {
        val segments = buildString {
            for (index in ranges.indices) {
                append("[video$index]")
                for (track in source.tracks.indices) append("[partAudio${track}_$index]")
            }
        }
        val audio = source.tracks.indices.joinToString("") { "[$audioLabel$it]" }
        graph += "${segments}concat=n=${ranges.size}:v=1:a=${source.tracks.size}[joined]$audio"
        // With no audio, concat can give adjacent segments the same timestamp when a
        // kept segment contains a single frame. Number the frames at the chosen cadence.
        graph += "[joined]settb=expr=1/(${geometry.fps}),setpts=N[video]"
    }
    if (effects.loudness != LoudnessTarget.OFF) {
        val duration = (ranges.sumOf { it.end - it.start } / fps * 1_000).roundToLong()
        for (track in source.tracks.indices) {
            val filters = effects.loudness.filters(audioRates[track], duration, encoding.audio.channels)
            graph += "[$audioLabel$track]" + filters.joinToString(",") + "[audio$track]"
        }
    }
    return graph.joinToString(";")
}

private fun splitEditInput(input: String, label: String, filter: String, count: Int): String =
    if (count == 1) "$input[${label}0]" else {
        "$input,$filter=$count" + (0 until count).joinToString("") { "[$label$it]" }
    }

private fun frameTime(frame: Long, fps: Double): String =
    BigDecimal.valueOf(frame / fps).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
