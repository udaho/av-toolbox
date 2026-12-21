package com.humga.avtoolbox

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.abs

internal class TimelineMedia(private val context: Context) {
    private val packets = TimelineStreamCopy(context)
    private var nearby = emptyList<Long>()

    suspend fun waveform(source: SourceVideo, track: Int, range: MediaRange, token: ExportCancellation): FloatArray? {
        val duration = range.length
        val sampleRate = (4_000_000L / duration.coerceAtLeast(1)).coerceIn(64L, 600L)
        val length = (duration.toDouble() * sampleRate / 1_000).toLong().coerceAtLeast(1)
        val pcm = File.createTempFile("timeline-wave-", ".pcm", context.cacheDir)
        try {
            val input = inputArgs(MediaAccess(context).inputParameter(source.uri), "saf")
            if (range.start > 0L) input.addAll(input.indexOf("-i"), listOf("-ss", ffmpegTime(range.start)))
            val args = input + listOf(
                "-map", "0:$track", "-af", "aeval=abs(val(ch)):c=same,aresample=$sampleRate:async=1:first_pts=0",
                "-ac", "1", "-c:a", "pcm_s16le",
                "-t", ffmpegTime(duration), "-f", "s16le", pcm.absolutePath,
            )
            val session = runFfmpeg(args, token) {}
            token.check()
            if (!ReturnCode.isSuccess(session.returnCode) || pcm.length() == 0L) return null
            val peaks = FloatArray(minOf(length, 1_200L).toInt())
            pcm.inputStream().buffered().use { input ->
                val buffer = ByteArray(16_384)
                var position = 0L
                var first = -1
                while (true) {
                    token.check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    for (index in 0 until count) {
                        val byte = buffer[index].toInt() and 255
                        if (first < 0) {
                            first = byte
                        } else {
                            val sample = (first or (byte shl 8)).toShort().toInt()
                            val bin = (position * peaks.size / length).coerceAtMost(peaks.lastIndex.toLong()).toInt()
                            peaks[bin] = maxOf(peaks[bin], abs(sample) / 32768f)
                            position++
                            first = -1
                        }
                    }
                }
            }
            return peaks
        } finally {
            pcm.delete()
        }
    }

    suspend fun thumbnails(source: SourceVideo, range: MediaRange, count: Int): List<Bitmap?> {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, source.uri)
            return List(count) { offset ->
                currentCoroutineContext().ensureActive()
                val timeUs = (range.start + range.length * (offset + .5) / count).toLong() * 1_000L
                val option = MediaMetadataRetriever.OPTION_CLOSEST
                if (Build.VERSION.SDK_INT >= 27) {
                    retriever.getScaledFrameAtTime(timeUs, option, 160, 96)
                } else {
                    val frame = retriever.getFrameAtTime(timeUs, option)
                    frame?.let {
                        Bitmap.createScaledBitmap(it, 160, 96, true).also { scaled -> if (it !== scaled) it.recycle() }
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
