package com.humga.avtoolbox

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal sealed interface WaveformData {
    data class ChannelPeaks(val minimum: FloatArray, val maximum: FloatArray)
    data class Peaks(val channels: List<ChannelPeaks>, val samplesPerBucket: Long) : WaveformData
    data class Samples(val channels: List<FloatArray>) : WaveformData
}

private const val WAVEFORM_BUCKETS = 2_048
internal const val MAX_WAVEFORM_SAMPLES = 8_192
private val channelLevel = Regex("lavfi\\.astats\\.(\\d+)\\.(Min|Max)_level=(.+)")

internal class TimelineMedia(private val context: Context) {
    private val packets = TimelineStreamCopy(context)
    private var nearby = emptyList<Long>()

    suspend fun waveform(
        source: SourceVideo,
        track: Int,
        range: MediaRange,
        rate: Int,
        sampleChannels: Int?,
        token: ExportCancellation,
    ): WaveformData? {
        val samples = sampleChannels != null
        val count = ceil(range.length.toDouble() * rate / 1_000.0).toLong().coerceAtLeast(1)
        require(!samples || count <= MAX_WAVEFORM_SAMPLES)
        val file = File.createTempFile("timeline-wave-", if (samples) ".pcm" else ".txt", context.cacheDir)
        try {
            val args = inputArgs(MediaAccess(context).inputParameter(source.uri), "saf")
            if (range.start > 0L) args.addAll(args.indexOf("-i"), listOf("-ss", ffmpegTime(range.start)))

            val sourceFilter = "aresample=$rate:async=1:first_pts=0," +
                "apad=whole_len=$count,atrim=end_sample=$count,aformat=sample_fmts=flt"
            val bucket = if (samples) 1L else (count / WAVEFORM_BUCKETS + if (count % WAVEFORM_BUCKETS == 0L) 0 else 1)
            val filter = if (samples) sourceFilter else "$sourceFilter,asetnsamples=n=$bucket:p=0," +
                "astats=metadata=1:reset=1:measure_perchannel=Min_level+Max_level:measure_overall=none," +
                "ametadata=mode=print:file=${file.absolutePath}"
            args += listOf("-map", "0:$track", "-af", filter)
            args += if (samples) listOf("-c:a", "pcm_f32le", "-f", "f32le", file.absolutePath) else listOf("-f", "null", "-")
            val session = runFfmpeg(args, token) {}
            token.check()
            if (!ReturnCode.isSuccess(session.returnCode) || file.length() == 0L) return null
            return if (sampleChannels != null) {
                val pcm = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val frames = pcm.limit() / sampleChannels
                WaveformData.Samples(List(sampleChannels) { channel ->
                    FloatArray(frames) { index -> pcm[index * sampleChannels + channel].let { if (it.isFinite()) it else 0f } }
                })
            } else {
                readPeaks(file, bucket)
            }
        } finally {
            file.delete()
        }
    }

    private fun readPeaks(file: File, bucket: Long): WaveformData.Peaks? {
        val minimum = sortedMapOf<Int, MutableList<Float>>()
        val maximum = sortedMapOf<Int, MutableList<Float>>()
        file.forEachLine { line ->
            val (_, channel, bound, level) = channelLevel.matchEntire(line)?.groupValues ?: return@forEachLine
            val value = level.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
            val levels = if (bound == "Min") minimum else maximum
            levels.getOrPut(channel.toInt()) { mutableListOf() }.add(value)
        }
        if (minimum.isEmpty() || minimum.keys != maximum.keys) return null
        val channels = minimum.map { (channel, low) ->
            val high = maximum.getValue(channel)
            if (low.size != high.size) return null
            WaveformData.ChannelPeaks(low.toFloatArray(), high.toFloatArray())
        }
        return WaveformData.Peaks(channels, bucket)
    }

    suspend fun thumbnails(source: SourceVideo, range: MediaRange, count: Int): List<Bitmap?> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, source.uri)
            val slotDurationUs = range.length * 1_000.0 / count
            return List(count) { offset ->
                currentCoroutineContext().ensureActive()
                val timeUs = range.start * 1_000L + ((offset + .5) * slotDurationUs).roundToLong()
                val option = MediaMetadataRetriever.OPTION_CLOSEST
                if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(timeUs, option, 400, 400)
                } else {
                    val frame = retriever.getFrameAtTime(timeUs, option)
                    frame?.let {
                        val factor = 400f / maxOf(it.width, it.height)
                        if (factor >= 1f) it else Bitmap.createScaledBitmap(it, (it.width * factor).roundToInt().coerceAtLeast(1),
                            (it.height * factor).roundToInt().coerceAtLeast(1), true).also { scaled -> if (it !== scaled) it.recycle() }
                    }
                }
            }
        } finally {
            retriever.release()
        }
    }

    suspend fun stepFrame(source: SourceVideo, positionUs: Long, direction: Int, durationUs: Long, token: ExportCancellation): Long? {
        fun neighbor(): Long? = if (direction > 0) nearby.firstOrNull { it > positionUs }
            else nearby.lastOrNull { it < positionUs }

        if (nearby.isNotEmpty() && positionUs in nearby.first()..nearby.last()) neighbor()?.let { return it }
        val limit = maxOf(durationUs, positionUs, 0L) + 1L
        var span = 3_000_000L
        while (true) {
            val from = (positionUs - if (direction < 0) span else 2_000_000L).coerceAtLeast(0L)
            val to = (positionUs + if (direction > 0) span else 2_000_000L).coerceAtMost(limit)
            nearby = packets.frameWindow(source, positionUs, from, to, token)
            neighbor()?.let { return it }
            if (span >= limit || if (direction > 0) to >= limit else from == 0L) return null
            span = minOf(span * 4, limit)
        }
    }
}

internal fun loopAtCut(kept: List<MediaRange>, cut: MediaRange): List<MediaRange> {
    val pair = kept.zipWithNext().firstOrNull { (before, after) -> cut.start < after.start && cut.end > before.end }
        ?: return emptyList()
    return listOf(MediaRange(maxOf(pair.first.start, pair.first.end - 1_200L), pair.first.end),
        MediaRange(pair.second.start, minOf(pair.second.end, pair.second.start + 1_200L)))
}
