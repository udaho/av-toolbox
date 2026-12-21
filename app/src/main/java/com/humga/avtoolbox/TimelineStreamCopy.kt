package com.humga.avtoolbox

import android.content.Context
import android.util.Log
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StreamInformation
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs

internal sealed interface TimelineCopyPlan {
    data object WholeFile : TimelineCopyPlan

    data class Cut(
        val kept: List<CopyInterval>,
        val addedUs: Long,
        val lostUs: Long,
    ) : TimelineCopyPlan
}

internal data class CopyInterval(val startUs: Long, val endUs: Long) {
    val lengthUs: Long get() = endUs - startUs
}

internal fun SourceVideo.videoCopyStreams(format: AppendVideoFormat): List<StreamInformation>? {
    val video = videoStream ?: return null
    val streams = listOf(video) + info.streams.orEmpty().filter { it.type == "audio" }
    return streams.takeIf { it.all { stream -> stream.index != null && stream.fitsVideoCopy(format) } }
}

internal class TimelineStreamCopy(context: Context) {
    private val access = MediaAccess(context)
    private val cache = context.cacheDir

    suspend fun frameWindow(source: SourceVideo, positionUs: Long, fromUs: Long, toUs: Long, token: ExportCancellation): List<Long> {
        val stream = source.videoStream?.index?.toString() ?: return emptyList()
        val origin = source.info.startTime.toMicros() ?: 0L
        val end = copyTime(origin + toUs)
        val seek = if (fromUs > 0L) copyTime(origin + fromUs) else ""
        val timestamps = mutableListOf<Long>()
        suspend fun probe(interval: String) {
            readPackets(access.inputParameter(source.uri), "saf", stream, token, interval) { packet ->
                val time = packet.ptsUs - origin
                if (time >= 0L) timestamps += time
            }
        }
        if (seek.isEmpty()) {
            probe("%$end")
        } else {
            try {
                probe("$seek%$end")
            } catch (ex: IOException) {
                Log.d(LOG_TAG, "Seeking while reading frames in ${source.name}", ex)
            }
            if (timestamps.none { it <= positionUs }) probe("%$end")
        }
        return timestamps.distinct().sorted()
    }

    suspend fun plan(source: SourceVideo, stream: Int, edit: TimelineEdit, token: ExportCancellation): TimelineCopyPlan.Cut? {
        try {
            val startUs = source.info.startTime.toMicros() ?: 0L
            val boundaries = mutableListOf<Long>()
            var endUs = 0L
            readPackets(access.inputParameter(source.uri), "saf", stream.toString(), token) { packet ->
                val position = packet.ptsUs - startUs
                endUs = maxOf(endUs, position + packet.durationUs)
                if (packet.keyframe) boundaries += position.coerceAtLeast(0L)
            }
            if (boundaries.isEmpty()) return null
            if (endUs <= boundaries.max()) endUs = edit.duration * 1_000
            return alignCopyCuts(edit, boundaries, endUs)
        } catch (ex: IOException) {
            token.check()
            Log.w(LOG_TAG, "Checking stream-copy cut boundaries for ${source.name}", ex)
            return null
        }
    }

    suspend fun render(
        source: SourceVideo,
        streams: List<StreamInformation>,
        plan: TimelineCopyPlan,
        muxer: String,
        output: File,
        token: ExportCancellation,
        onProgress: (Double) -> Unit,
        addOptions: suspend (MutableList<String>, sourceInput: Int) -> Unit,
    ): Boolean {
        var directory: File? = null
        try {
            val sourceInput: Int
            val args: MutableList<String>
            if (plan is TimelineCopyPlan.Cut) {
                val parts = File(cache, "copy-cut-${UUID.randomUUID()}")
                if (!parts.mkdir()) throw IOException("Could not create a directory for the copied segments")
                directory = parts
                val manifest = copyKeptRanges(source, streams, plan, muxer, parts, token, onProgress)
                args = (copyArguments() + listOf("-protocol_whitelist", "file", "-f", "concat", "-safe", "1",
                    "-auto_convert", "0", "-i", manifest.absolutePath, "-protocol_whitelist", "saf", "-i",
                    access.inputParameter(source.uri))).toMutableList()
                args += streams.indices.flatMap { listOf("-map", "0:$it") }
                sourceInput = 1
            } else {
                args = inputArgs(access.inputParameter(source.uri), "saf")
                args += streams.flatMap { listOf("-map", "0:${it.index}") }
                sourceInput = 0
            }
            args += listOf("-c", "copy", "-map_metadata", "-1", "-map_chapters", "-1",
                "-abort_on", "empty_output+empty_output_stream")
            if (plan is TimelineCopyPlan.Cut && streams.first().type == "video") {
                args += listOf("-avoid_negative_ts", "disabled")
            }
            addOptions(args, sourceInput)
            args += listOf("-f", muxer, output.absolutePath)
            runCopy(args, token, onProgress)

            val info = probeMedia(output.absolutePath, source.name)
            if (!appendCopyMatches(streams, info.streams.orEmpty().filterNot { it.isAttachedPicture })) {
                throw IOException("Stream copy did not preserve all selected streams")
            }
            if (plan is TimelineCopyPlan.Cut) {
                val expectedUs = plan.kept.sumOf { it.lengthUs }
                val actualUs = info.duration.toMicros() ?: throw IOException("Could not verify copied duration")
                val toleranceUs = if (streams.first().type == "video") 35_000L else maxOf(120_000L, plan.kept.size * 2_000L)
                if (abs(expectedUs - actualUs) > toleranceUs) throw IOException("Copied duration differs from the cut plan")
            }
            return true
        } catch (ex: IOException) {
            token.check()
            Log.w(LOG_TAG, "Re-encoding ${source.name} after stream copy failed validation", ex)
            return false
        } finally {
            directory?.deleteRecursively()
        }
    }

    private suspend fun copyKeptRanges(
        source: SourceVideo,
        streams: List<StreamInformation>,
        plan: TimelineCopyPlan.Cut,
        muxer: String,
        directory: File,
        token: ExportCancellation,
        onProgress: (Double) -> Unit,
    ): File {
        val video = streams.first().type == "video"
        val sourceAudio = if (video && streams.size > 1) audioSpans(source, plan.kept, token) else emptyList()
        var completedMs = 0.0
        val manifest = File(directory, "kept.ffconcat")
        manifest.bufferedWriter().use { writer ->
            writer.appendLine("ffconcat version 1.0")
            for ((index, range) in plan.kept.withIndex()) {
                token.check()
                val name = "part$index.dat"
                val part = File(directory, name)
                val seekUs = (range.startUs - 1_000_000L).coerceAtLeast(0)
                val start = copyTime(range.startUs)
                val end = copyTime(range.endUs)
                // Read around the selection for reordered packets. Only retained packets
                // reach the muxer, so discarded ranges never occupy cache space.
                val window = copyTime(range.endUs - seekUs + 1_000_000L)
                val args = copyArguments() + listOf("-copyts", "-start_at_zero", "-ss", copyTime(seekUs), "-t", window,
                    "-protocol_whitelist", "saf", "-i", access.inputParameter(source.uri))
                val mapped = streams.flatMap { listOf("-map", "0:${it.index}") }
                val filter = "noise=amount=0:drop='eq(pts,nopts)+lt(pts*tb,$start-0.000002)+gte(pts*tb,$end-0.000002)'," +
                    "setts=pts=PTS-$start/TB:dts=DTS-$start/TB"
                val filters = streams.indices.flatMap { listOf("-bsf:$it", filter) }
                runCopy(args + mapped + filters + listOf("-c", "copy", "-map_metadata", "-1", "-map_chapters", "-1",
                    "-avoid_negative_ts", "disabled", "-abort_on", "empty_output+empty_output_stream",
                    "-f", muxer, part.absolutePath), token) { time ->
                    onProgress(completedMs + time.coerceIn(0.0, range.lengthUs / 1000.0))
                }
                val info = probeMedia(part.absolutePath, source.name)
                if (!appendCopyMatches(streams, info.streams.orEmpty())) throw IOException("A copied segment is missing a stream")
                if (video) {
                    checkVideoPart(part, streams, sourceAudio.getOrNull(index).orEmpty(), range, token)
                    val decode = copyArguments() + listOf("-xerror", "-err_detect", "explode", "-protocol_whitelist", "file",
                        "-i", part.absolutePath, "-map", "0:v:0", "-frames:v", "8", "-abort_on", "empty_output", "-f", "null", "-")
                    runCopy(decode, token) {}
                }
                writer.appendLine("file '$name'")
                writer.appendLine("duration ${copyTime(range.lengthUs)}")
                completedMs += range.lengthUs / 1000.0
            }
        }
        return manifest
    }

    private suspend fun audioSpans(source: SourceVideo, ranges: List<CopyInterval>, token: ExportCancellation): List<Map<Int, CopyInterval>> {
        val spans = ranges.map { mutableMapOf<Int, CopyInterval>() }
        val origin = source.info.startTime.toMicros() ?: 0L
        readPackets(access.inputParameter(source.uri), "saf", "a", token) { packet ->
            val start = packet.ptsUs - origin
            val end = start + packet.durationUs
            val match = ranges.binarySearchBy(start) { it.endUs }
            var index = if (match < 0) -match - 1 else match + 1
            while (index < ranges.size && ranges[index].startUs < end) {
                val range = ranges[index]
                val available = CopyInterval(maxOf(range.startUs, start) - range.startUs, minOf(range.endUs, end) - range.startUs)
                if (available.lengthUs > 0L) spans[index].mergeSpan(packet.stream, available)
                index++
            }
        }
        return spans
    }

    private suspend fun checkVideoPart(part: File, streams: List<StreamInformation>, expectedAudio: Map<Int, CopyInterval>,
        range: CopyInterval, token: ExportCancellation) {
        val spans = mutableMapOf<Int, CopyInterval>()
        var firstVideoKey = false
        readPackets(part.absolutePath, "file", null, token) { packet ->
            if (packet.stream == 0 && !spans.containsKey(0)) firstVideoKey = packet.keyframe
            spans.mergeSpan(packet.stream, CopyInterval(packet.ptsUs, packet.ptsUs + packet.durationUs))
        }
        val picture = spans[0] ?: throw IOException("No video packets in a copied segment")
        if (!firstVideoKey || abs(picture.startUs) > 2_000 || abs(picture.endUs - range.lengthUs) > 2_000) {
            throw IOException("A copied video segment did not start and end at the selected frame boundaries")
        }
        for (index in 1 until streams.size) {
            val inputIndex = streams[index].index?.toInt() ?: throw IOException("Missing input audio stream index")
            val original = expectedAudio[inputIndex] ?: throw IOException("Could not verify source audio timing")
            val output = spans[index] ?: throw IOException("No audio packets in a copied segment")
            if (abs(original.startUs - output.startUs) > 35_000 || abs(original.endUs - output.endUs) > 35_000) {
                throw IOException("Audio packets cross a cut by more than the allowed timing tolerance")
            }
        }
    }

    private suspend fun readPackets(input: String, protocol: String, selector: String?, token: ExportCancellation, interval: String? = null,
        accept: (TimedPacket) -> Unit) {
        val packets = File.createTempFile("copy-packets-", ".txt", cache)
        try {
            val args = mutableListOf("-v", "error", "-protocol_whitelist", protocol)
            if (selector != null) args += listOf("-select_streams", selector)
            if (interval != null) args += listOf("-read_intervals", interval)
            args += listOf("-show_packets", "-show_entries", "packet=stream_index,pts_time,duration_time,flags",
                "-of", "compact=p=0", "-o", packets.absolutePath, "-i", input)
            token.check()
            val session = suspendCoroutine { continuation ->
                val probe = FFprobeKit.executeWithArgumentsAsync(args.toTypedArray()) { completed -> continuation.resume(completed) }
                token.attach(probe.sessionId)
            }
            token.detach()
            token.check()
            if (!ReturnCode.isSuccess(session.returnCode)) {
                throw IOException("Reading packet boundaries failed (code ${session.returnCode}). ${session.output.orEmpty()}")
            }
            packets.useLines { lines ->
                for (line in lines) {
                    token.check()
                    val stream = packetField(line, "stream_index")?.toIntOrNull() ?: continue
                    val pts = packetField(line, "pts_time").toMicros() ?: continue
                    val flags = packetField(line, "flags").orEmpty()
                    if ('D' in flags || 'C' in flags) continue
                    val duration = packetField(line, "duration_time").toMicros() ?: 0L
                    accept(TimedPacket(stream, pts, duration, 'K' in flags))
                }
            }
        } finally {
            packets.delete()
        }
    }

    private suspend fun runCopy(args: List<String>, token: ExportCancellation, progress: (Double) -> Unit) {
        token.check()
        val session = runFfmpeg(args, token, progress)
        token.check()
        if (!ReturnCode.isSuccess(session.returnCode)) {
            throw IOException("FFmpeg could not copy the streams (code ${session.returnCode}). ${session.output.orEmpty()}")
        }
    }
}

private data class TimedPacket(val stream: Int, val ptsUs: Long, val durationUs: Long, val keyframe: Boolean)

private fun MutableMap<Int, CopyInterval>.mergeSpan(stream: Int, interval: CopyInterval) {
    val previous = this[stream]
    this[stream] = if (previous == null) interval else CopyInterval(minOf(previous.startUs, interval.startUs), maxOf(previous.endUs, interval.endUs))
}

internal fun alignCopyCuts(edit: TimelineEdit, points: List<Long>, endUs: Long): TimelineCopyPlan.Cut? {
    val boundaries = points.filter { it in 0 until endUs }.distinct().sorted() + endUs
    if (boundaries.size < 2) return null
    val intended = edit.kept.map { CopyInterval(it.start * 1_000, it.end * 1_000) }
    val adjusted = mutableListOf<CopyInterval>()
    for (interval in intended) {
        val start = nearestBoundary(boundaries, interval.startUs)
        val end = nearestBoundary(boundaries, interval.endUs)
        if (end <= start) continue
        val previous = adjusted.lastOrNull()
        if (previous != null && previous.endUs >= start) {
            adjusted[adjusted.lastIndex] = CopyInterval(previous.startUs, maxOf(previous.endUs, end))
        } else {
            adjusted += CopyInterval(start, end)
        }
    }
    val commonUs = adjusted.sumOf { range ->
        intended.sumOf { requested -> (minOf(range.endUs, requested.endUs) - maxOf(range.startUs, requested.startUs)).coerceAtLeast(0L) }
    }
    return TimelineCopyPlan.Cut(adjusted,
        addedUs = adjusted.sumOf { it.lengthUs } - commonUs, lostUs = intended.sumOf { it.lengthUs } - commonUs)
}

private fun nearestBoundary(points: List<Long>, time: Long): Long {
    val index = points.binarySearch(time)
    if (index >= 0) return points[index]
    val after = -index - 1
    val earlier = points.getOrNull(after - 1) ?: return points.first()
    val later = points.getOrNull(after) ?: return earlier
    return if (time - earlier <= later - time) earlier else later
}

private fun String?.toMicros(): Long? = this?.toBigDecimalOrNull()
    ?.movePointRight(6)?.setScale(0, RoundingMode.HALF_UP)?.toLong()

private fun packetField(line: String, key: String): String? {
    val index = line.indexOf("$key=")
    if (index < 0) return null
    val start = index + key.length + 1
    val end = line.indexOf('|', start)
    return if (end < 0) line.substring(start) else line.substring(start, end)
}

private fun copyTime(timeUs: Long): String = BigDecimal.valueOf(timeUs, 6).stripTrailingZeros().toPlainString()

private fun copyArguments() = mutableListOf("-hide_banner", "-loglevel", "error", "-nostdin", "-y")
