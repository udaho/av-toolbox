package com.humga.avtoolbox

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

internal data class MediaRange(val start: Long, val end: Long) {
    val length: Long get() = end - start
}

internal data class TimelineEdit(
    val duration: Long,
    val window: MediaRange = MediaRange(0, duration),
    val cuts: List<MediaRange> = emptyList(),
) {
    val kept: List<MediaRange>
        get() {
            var position = window.start
            return buildList {
                for (cut in cuts.sortedBy { it.start }) {
                    if (cut.end <= position || cut.start >= window.end) continue
                    if (cut.start > position) add(MediaRange(position, cut.start))
                    position = maxOf(position, minOf(cut.end, window.end))
                }
                if (position < window.end) add(MediaRange(position, window.end))
            }
        }

    val changed: Boolean get() = kept != listOf(MediaRange(0, duration))

    fun newCut(playhead: Long): MediaRange? {
        val available = kept.firstOrNull { playhead in it.start until it.end && it.length > 1 }
            ?: kept.maxByOrNull { it.length }?.takeIf { it.length > 1 } ?: return null
        val length = (available.length / 5).coerceIn(1, minOf(2_000, available.length - 1))
        val start = playhead.coerceIn(available.start, available.end - length)
        return MediaRange(start, start + length)
    }
}

internal fun parseTimestamp(text: String): Long? {
    val parts = text.trim().split(':')
    if (parts.size > 3 || parts.any { it.isEmpty() }) return null
    if (!parts.last().matches(Regex("""\d+(?:\.\d{1,3})?"""))) return null
    val seconds = parts.last().toBigDecimalOrNull() ?: return null
    if (parts.size > 1 && seconds >= BigDecimal.valueOf(60)) return null
    var wholeSeconds = BigDecimal.ZERO
    parts.dropLast(1).forEachIndexed { index, part ->
        if (!part.matches(Regex("""\d+"""))) return null
        val value = part.toBigDecimalOrNull() ?: return null
        if (index > 0 && value >= BigDecimal.valueOf(60)) return null
        wholeSeconds = wholeSeconds.multiply(BigDecimal.valueOf(60)).add(value)
    }
    return try {
        wholeSeconds.multiply(BigDecimal.valueOf(60)).add(seconds)
            .movePointRight(3).setScale(0, RoundingMode.UNNECESSARY).longValueExact()
    } catch (_: ArithmeticException) {
        null
    }
}

internal fun exactTimestamp(time: Long): String = String.format(
    Locale.ROOT, "%02d:%02d:%02d.%03d", time / 3_600_000, time / 60_000 % 60,
    time / 1_000 % 60, time % 1_000,
)

internal fun ffmpegTime(time: Long): String = BigDecimal.valueOf(time, 3).toPlainString()

internal fun audioCutGraph(track: Int, ranges: List<MediaRange>, effects: AudioEffects, rate: Int, mix: AppendChannels?): String {
    val graph = mutableListOf<String>()
    val normalize = effects.loudness.filters(rate, ranges.sumOf { it.length }, mix)
    val finalLabel = if (normalize.isEmpty()) "edited" else "joined"
    val align = normalize.isNotEmpty() || (effects.fade != JoinFade.OFF && ranges.size > 1)
    val input = if (align) {
        val end = ffmpegTime(ranges.last().end)
        "[0:$track]aresample=$rate:async=1:first_pts=0,apad=whole_dur=$end"
    } else "[0:$track]"
    if (ranges.size > 1) {
        val separator = if (align) "," else ""
        graph += "$input${separator}asplit=${ranges.size}" + ranges.indices.joinToString("") { "[in$it]" }
    }
    ranges.forEachIndexed { index, range ->
        val segment = if (ranges.size == 1) input else "[in$index]"
        val output = if (ranges.size == 1) "[$finalLabel]" else "[part$index]"
        val filters = listOf("atrim=start=${ffmpegTime(range.start)}:end=${ffmpegTime(range.end)}", "asetpts=PTS-STARTPTS") +
            effects.fade.filters(range.length, index, ranges.size)
        val separator = if (ranges.size == 1 && align) "," else ""
        graph += segment + separator + filters.joinToString(",") + output
    }
    if (ranges.size > 1) {
        graph += ranges.indices.joinToString("") { "[part$it]" } + "concat=n=${ranges.size}:v=0:a=1[$finalLabel]"
    }
    if (normalize.isNotEmpty()) graph += "[$finalLabel]" + normalize.joinToString(",") + "[edited]"
    return graph.joinToString(";")
}
