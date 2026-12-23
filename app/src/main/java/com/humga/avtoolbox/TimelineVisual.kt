package com.humga.avtoolbox

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
internal fun TimelineVisual(
    source: SourceVideo,
    track: Int?,
    edit: TimelineEdit,
    visible: MediaRange,
    position: Long,
    enabled: Boolean,
    gutter: Dp,
    setVisible: (MediaRange) -> Unit,
    seek: (Long) -> Unit,
) {
    val context = LocalContext.current
    val media = remember(context) { TimelineMedia(context) }
    val fullRange = MediaRange(0L, edit.duration)
    val audio = source.tracks.firstOrNull { it.index == track }
    val rate = audio?.sampleRate?.takeIf { it > 0 } ?: 48_000
    val overview = timelineWaveform(media, source, track, fullRange, rate)
    val channels = (overview?.data as? WaveformData.Peaks)?.channels?.size ?: audio?.channels?.takeIf { it > 0 }
    val laneCount = channels ?: 1
    val thumbInset = TimelineTrimThumbWidth / 2
    val laneHeight = when {
        track == null -> 17.dp
        laneCount == 1 -> 94.dp
        laneCount == 2 -> 76.dp
        else -> 57.dp
    }
    val kept = remember(edit) { edit.kept }
    val current by rememberUpdatedState(visible)
    val onSeek by rememberUpdatedState(seek)
    val onViewport by rememberUpdatedState(setVisible)
    val tapToSeek = if (!enabled) Modifier else Modifier.pointerInput(edit.duration) {
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false)
            val slop = viewConfiguration.touchSlop
            val firstPosition = first.position
            var view = current
            val viewport = TimelineViewport(view, edit.duration)
            var pinch = false
            var panning = false
            var moved = false
            var scrolling = false
            do {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == first.id }
                val touches = event.changes.count { it.pressed || it.previousPressed }
                if (touches >= 2 && !scrolling) {
                    pinch = true
                    val trackedTouches = event.changes.count { it.pressed && it.previousPressed }
                    if (trackedTouches >= 2 && size.width > 0) {
                        val pan = event.calculatePan().x / size.width
                        val anchor = (event.calculateCentroid(useCurrent = false).x / size.width).coerceIn(0f, 1f)
                        val next = viewport.transform(event.calculateZoom(), anchor, pan)
                        if (next != view) onViewport(next)
                        view = next
                        event.changes.forEach { it.consume() }
                    }
                } else if (!pinch && change != null && size.width > 0) {
                    val movement = change.position - firstPosition
                    moved = moved || abs(movement.x) > slop || abs(movement.y) > slop
                    if (!panning && (change.isConsumed || abs(movement.y) > slop && abs(movement.y) >= abs(movement.x))) {
                        scrolling = true
                    }
                    if (!scrolling && change.pressed && view.length < edit.duration &&
                        (panning || abs(movement.x) > slop && abs(movement.x) > abs(movement.y))) {
                        panning = true
                        val delta = (change.position.x - change.previousPosition.x) / size.width
                        val next = viewport.transform(1f, .5f, delta)
                        if (next != view) onViewport(next)
                        view = next
                        change.consume()
                    }
                    if (!change.pressed && !moved && !panning && !scrolling) {
                        onSeek(timeAt(view, change.position.x / size.width))
                        change.consume()
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }

    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Ink).border(1.dp, Line, shape)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = (maxWidth - gutter - TimelineTrimThumbWidth).coerceAtLeast(1.dp)
            val labelCount = ceil(width.value / 67f).toInt().coerceIn(2, 7)
            val ticks = remember(visible, labelCount) { timelineTicks(visible, labelCount) }
            val mode = waveformMode(visible, width, rate)
            val detail = if (mode != WaveformMode.Peaks && channels != null) {
                timelineWaveform(media, source, track, visible, rate, channels, debounce = true)
            } else if (visible.length.toDouble() / fullRange.length < .9) {
                timelineWaveform(media, source, track, visible, rate, debounce = true)
            } else null
            Box(Modifier.fillMaxWidth().padding(start = gutter + thumbInset, end = thumbInset).then(tapToSeek)) {
                Column(Modifier.fillMaxWidth()) {
                    TimelineRuler(visible, ticks)
                    if (source.hasVideo) {
                        TimelineFrames(media, source, visible, width)
                    }
                    TimelineWaveLane(visible, kept, ticks, detail ?: overview, mode, laneCount, laneHeight, track != null)
                }
                Canvas(Modifier.matchParentSize()) {
                    if (position in visible.start..visible.end) {
                        val inset = minOf(size.width / 2f, 1.dp.toPx())
                        val x = timelineX(visible, position, size.width).coerceIn(inset, size.width - inset)
                        drawLine(Paper, Offset(x, 19.dp.toPx()), Offset(x, size.height), 1.25.dp.toPx())
                        drawCircle(Paper, 2.25.dp.toPx(), Offset(x, 19.dp.toPx()))
                    }
                }
            }
            if (track != null) {
                TimelineWaveScale(laneCount, laneHeight, gutter + thumbInset, Modifier.align(Alignment.BottomStart))
            }
        }
        TimelineOverview(fullRange, visible, kept, position, enabled, setVisible, seek)
    }
}

private data class TimelineTick(val timeUs: Long, val label: String?)

private val rulerStepsUs = longArrayOf(100, 200, 500) + longArrayOf(
    1, 2, 5, 10, 20, 50, 100, 200, 250, 500, 1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000,
    600_000, 900_000, 1_800_000, 3_600_000, 7_200_000, 14_400_000, 28_800_000, 86_400_000,
).map { it * 1_000L }

private fun timelineTicks(visible: MediaRange, labels: Int): List<TimelineTick> {
    val startUs = visible.start * 1_000L
    val endUs = visible.end * 1_000L
    val target = ceil((endUs - startUs).toDouble() / labels).toLong()
    val major = rulerStepsUs.firstOrNull { it >= target } ?: target
    val minor = (if (major % 5 == 0L) major / 5 else major / 2).coerceAtLeast(1L)
    val digits = when {
        major % 1_000_000L == 0L -> 0
        major % 100_000L == 0L -> 1
        major % 10_000L == 0L -> 2
        major % 1_000L == 0L -> 3
        else -> 4
    }
    val base = startUs - startUs % major
    return buildList {
        var mark = base
        while (mark <= endUs) {
            if (mark >= startUs) add(TimelineTick(mark, timelineLabel(mark, digits)))
            for (step in 1..4) {
                val time = mark + step * minor
                if (time >= mark + major || time > endUs) break
                if (time >= startUs) add(TimelineTick(time, null))
            }
            mark += major
        }
    }
}

private fun timelineLabel(timeUs: Long, digits: Int): String {
    val base = playbackTime(timeUs / 1_000L)
    if (digits == 0) return base
    val fraction = (timeUs % 1_000_000L).toString().padStart(6, '0').take(digits)
    return "$base.$fraction"
}

internal fun timelineSpan(time: Long): String = when {
    time >= 60_000L -> playbackTime(time) + if (time % 1_000L != 0L) "." + (time % 1_000L / 100L) else ""
    time >= 1_000L && time % 1_000L == 0L -> "${time / 1_000L} s"
    time >= 1_000L -> String.format(Locale.ROOT, "%.1f s", time / 1_000.0)
    else -> "$time ms"
}

@Composable
private fun TimelineRuler(visible: MediaRange, ticks: List<TimelineTick>) {
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = Paper.copy(alpha = .78f), fontFamily = FontFamily.Monospace, fontSize = 10.sp)
    val markColor = Muted.copy(alpha = .50f)
    Canvas(Modifier.fillMaxWidth().height(23.dp).background(Panel).semantics {
        contentDescription = "Timeline ruler"
        stateDescription = "${exactTimestamp(visible.start)} to ${exactTimestamp(visible.end)}"
    }) {
        var labelEnd = -8.dp.toPx()
        for (tick in ticks) {
            val x = tick.x(visible, size.width)
            val height = if (tick.label != null) 6.dp.toPx() else 3.dp.toPx()
            drawLine(markColor, Offset(x, size.height - height), Offset(x, size.height), 1.dp.toPx())
            val label = tick.label ?: continue
            val text = measurer.measure(label, style, maxLines = 1)
            val left = (x - text.size.width / 2f).coerceIn(4.dp.toPx(), maxOf(4.dp.toPx(), size.width - text.size.width - 4.dp.toPx()))
            if (left >= labelEnd + 6.dp.toPx()) {
                drawText(text, topLeft = Offset(left, 2.dp.toPx()))
                labelEnd = left + text.size.width
            }
        }
    }
}

@Composable
private fun TimelineFrames(
    media: TimelineMedia,
    source: SourceVideo,
    visible: MediaRange,
    width: Dp,
) {
    val geometry = remember(source.videoStream) { videoGeometry(source.videoStream) }
    val aspect = geometry.width.toFloat() / geometry.height
    val gap = 1.dp
    val targetWidth = 62.dp * aspect
    val count = ((width + gap) / (targetWidth + gap)).roundToInt().coerceIn(2, 18)
    val tileWidth = (width - gap * (count - 1)) / count
    val height = (tileWidth / aspect).coerceIn(32.dp, 90.dp)
    val frames = key(source.uri, visible, count) {
        val thumbnails by produceState<List<Bitmap?>?>(null) {
            delay(180L)
            value = withContext(Dispatchers.IO) {
                try {
                    media.thumbnails(source, visible, count)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Log.w(LOG_TAG, "Reading timeline thumbnails for ${source.name}", ex)
                    emptyList()
                }
            }
        }
        thumbnails
    }
    Box(Modifier.fillMaxWidth().height(height).background(Ink).semantics {
        contentDescription = "Video thumbnails"
        stateDescription = if (frames == null) "Loading" else "${frames.count { it != null }} frames"
    }) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            repeat(count) { slot ->
                Box(Modifier.weight(1f).fillMaxSize().background(Panel)) {
                    val frame = frames?.getOrNull(slot)
                    if (frame != null) {
                        Image(frame.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                            filterQuality = FilterQuality.Medium)
                    }
                }
            }
        }
        if (frames != null && frames.all { it == null }) {
            Text("Frames unavailable", Modifier.align(Alignment.Center), color = Muted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun TimelineWaveScale(laneCount: Int, laneHeight: Dp, gutter: Dp, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = Paper.copy(alpha = .70f), fontFamily = FontFamily.Monospace, fontSize = 9.sp)
    Canvas(modifier.width(gutter).height(laneHeight * laneCount).background(Ink)) {
        val height = size.height / laneCount
        val edge = size.width - .5f
        drawLine(Line, Offset(edge, 0f), Offset(edge, size.height), 1f)
        repeat(laneCount) { channel ->
            val top = channel * height
            val levels = if (laneCount <= 2) waveLevels else listOf(waveLevels[0], waveLevels[2], waveLevels[4])
            for ((level, label) in levels) {
                val y = top + waveY(level, height)
                val text = measurer.measure(label, style, maxLines = 1)
                drawText(text, topLeft = Offset(size.width - text.size.width - 5.dp.toPx(), y - text.size.height / 2f))
                drawLine(Line, Offset(size.width - 3.dp.toPx(), y), Offset(size.width, y), 1f)
            }
            if (laneCount > 1) {
                val label = if (laneCount == 2) listOf("L", "R")[channel] else (channel + 1).toString()
                val text = measurer.measure(label, style, maxLines = 1)
                drawText(text, topLeft = Offset(3.dp.toPx(), top + (height - text.size.height) / 2f))
            }
            if (channel > 0) drawLine(Line, Offset(0f, top), Offset(size.width, top), 1f)
        }
    }
}

private val waveLevels = listOf(1f to "1.0", .5f to "0.5", 0f to "0.0", -.5f to "−0.5", -1f to "−1.0")

private enum class WaveformMode(val description: String) {
    Peaks("Signed peaks"), Trace("Connected samples"), Stems("Discrete samples"),
}

private fun waveformMode(visible: MediaRange, width: Dp, rate: Int): WaveformMode {
    val samples = visible.length * (rate / 1_000.0)
    val spacing = width.value / samples
    val deepestSpacing = width.value / (MIN_TIMELINE_SPAN_MS * rate / 1_000.0)
    return when {
        samples > MAX_WAVEFORM_SAMPLES || spacing < .30 -> WaveformMode.Peaks
        spacing >= minOf(5.0, deepestSpacing).coerceAtLeast(1.0) -> WaveformMode.Stems
        else -> WaveformMode.Trace
    }
}

private fun waveY(value: Float, height: Float): Float = height * (.5f - .39f * value.coerceIn(-1f, 1f))

@Composable
private fun TimelineWaveLane(
    visible: MediaRange,
    kept: List<MediaRange>,
    ticks: List<TimelineTick>,
    waveform: TimelineWaveform?,
    mode: WaveformMode,
    laneCount: Int,
    laneHeight: Dp,
    hasAudio: Boolean,
) {
    val renderedMode = if (waveform?.data is WaveformData.Samples) mode else WaveformMode.Peaks
    Canvas(Modifier.fillMaxWidth().height(laneHeight * laneCount).background(Panel).semantics {
        contentDescription = if (hasAudio) "Audio waveform" else "Edit ranges"
        if (hasAudio) stateDescription = "${renderedMode.description}, $laneCount ${if (laneCount == 1) "channel" else "channels"}"
    }) {
        for (segment in kept) {
            val start = maxOf(segment.start, visible.start)
            val end = minOf(segment.end, visible.end)
            if (end <= start) continue
            val x = timelineX(visible, start, size.width)
            val w = timelineX(visible, end, size.width) - x
            drawRect(Lime.copy(alpha = if (hasAudio) .025f else .28f), Offset(x, 0f), Size(w, size.height))
        }
        for (tick in ticks) {
            if (tick.label == null) continue
            val x = tick.x(visible, size.width)
            drawLine(Muted.copy(alpha = .21f), Offset(x, 0f), Offset(x, size.height), 1f)
        }
        if (!hasAudio) return@Canvas
        val height = size.height / laneCount
        repeat(laneCount) { channel ->
            translate(top = channel * height) {
                for ((level, _) in waveLevels) {
                    val y = waveY(level, height)
                    drawLine(Muted.copy(alpha = if (level == 0f) .66f else .18f), Offset(0f, y), Offset(size.width, y), 1f)
                }
                if (channel > 0) drawLine(Line, Offset.Zero, Offset(size.width, 0f), 1f)
                if (waveform != null) clipRect(bottom = height) {
                    drawSignedWaveform(visible, kept, waveform, renderedMode, channel, height)
                }
            }
        }
    }
}

private fun DrawScope.drawSignedWaveform(
    visible: MediaRange,
    kept: List<MediaRange>,
    waveform: TimelineWaveform,
    mode: WaveformMode,
    channel: Int,
    height: Float,
) {
    fun y(value: Float) = waveY(value, height)
    val paint: DrawScope.(Color) -> Unit = when (val data = waveform.data) {
        is WaveformData.Samples -> {
            val values = data.channels.getOrNull(channel) ?: return
            if (values.isEmpty()) return
            val spacing = (1_000.0 * size.width / (waveform.rate * visible.length)).toFloat()
            if (mode == WaveformMode.Stems) {
                val tips = values.mapIndexed { index, value -> Offset(index * spacing, y(value)) }
                val stems = tips.flatMap { listOf(Offset(it.x, y(0f)), it) }
                val radius = minOf(1.65.dp.toPx(), spacing * .30f)
                val drawStems: DrawScope.(Color) -> Unit = { color ->
                    drawPoints(stems, PointMode.Lines, color.copy(alpha = color.alpha * .75f), strokeWidth = 1f)
                    for (tip in tips) drawCircle(color, radius, tip)
                }
                drawStems
            } else {
                val trace = Path().apply {
                    moveTo(0f, y(values.first()))
                    for (index in 1 until values.size) lineTo(index * spacing, y(values[index]))
                }
                val drawTrace: DrawScope.(Color) -> Unit = { color ->
                    drawPath(trace, color, style = Stroke(maxOf(1f, .7.dp.toPx())))
                }
                drawTrace
            }
        }
        is WaveformData.Peaks -> {
            val peaks = data.channels.getOrNull(channel) ?: return
            val columns = size.width.toInt().coerceAtLeast(1)
            val bucketsPerMs = waveform.rate / (1_000.0 * data.samplesPerBucket)
            val spacing = size.width / columns
            val firstBucket = (visible.start - waveform.range.start) * bucketsPerMs
            val bucketsPerColumn = visible.length * bucketsPerMs / columns
            val lines = buildList(columns * 2) {
                for (column in 0 until columns) {
                    val first = (firstBucket + bucketsPerColumn * column).toInt().coerceIn(peaks.minimum.indices)
                    val end = (firstBucket + bucketsPerColumn * (column + 1)).toInt().coerceIn(first + 1, peaks.minimum.size)
                    var minimum = peaks.minimum[first]
                    var maximum = peaks.maximum[first]
                    for (index in first + 1 until end) {
                        minimum = minOf(minimum, peaks.minimum[index])
                        maximum = maxOf(maximum, peaks.maximum[index])
                    }
                    val x = (column + .5f) * spacing
                    val top = y(maximum)
                    add(Offset(x, top))
                    add(Offset(x, maxOf(y(minimum), top + 1f)))
                }
            }
            val drawPeaks: DrawScope.(Color) -> Unit = { color ->
                drawPoints(lines, PointMode.Lines, color, strokeWidth = spacing)
            }
            drawPeaks
        }
    }
    paint(Muted)
    for (range in kept) {
        val left = maxOf(range.start, visible.start)
        val right = minOf(range.end, visible.end)
        if (right > left) clipRect(left = timelineX(visible, left, size.width), right = timelineX(visible, right, size.width)) {
            paint(Lilac)
        }
    }
}

@Composable
private fun TimelineOverview(
    fullRange: MediaRange,
    visible: MediaRange,
    kept: List<MediaRange>,
    position: Long,
    enabled: Boolean,
    setVisible: (MediaRange) -> Unit,
    seek: (Long) -> Unit,
) {
    val current by rememberUpdatedState(visible)
    val onViewport by rememberUpdatedState(setVisible)
    val onSeek by rememberUpdatedState(seek)
    val gestures = if (!enabled) Modifier else Modifier
        .pointerInput(fullRange) {
            detectTapGestures { point ->
                val inset = 7.dp.toPx()
                val time = timeAt(fullRange, (point.x - inset) / (size.width - 2 * inset).coerceAtLeast(1f))
                if (current == fullRange) onSeek(time)
                else {
                    val start = (time - current.length / 2).coerceIn(0, fullRange.length - current.length)
                    onViewport(MediaRange(start, start + current.length))
                }
            }
        }
        .pointerInput(fullRange) {
            var position = 0.0
            var length = fullRange.length
            detectHorizontalDragGestures(onDragStart = {
                position = current.start.toDouble()
                length = current.length
            }) { change, dx ->
                change.consume()
                val inset = 7.dp.toPx()
                val usableWidth = (size.width - 2 * inset).coerceAtLeast(1f)
                if (length == fullRange.length) onSeek(timeAt(fullRange, (change.position.x - inset) / usableWidth))
                else {
                    position = (position + dx.toDouble() / usableWidth * fullRange.length).coerceIn(0.0, (fullRange.length - length).toDouble())
                    val start = position.roundToLong()
                    onViewport(MediaRange(start, start + length))
                }
            }
        }
    Canvas(Modifier.fillMaxWidth().height(25.dp).background(Ink).then(gestures).semantics {
        contentDescription = "Full timeline overview"
        stateDescription = "${timelineSpan(visible.length)} visible"
    }) {
        val left = 7.dp.toPx()
        val width = size.width - 2 * left
        val top = 7.dp.toPx()
        val height = size.height - 2 * top
        drawRoundRect(Raised, Offset(left, top), Size(width, height), CornerRadius(2.dp.toPx()))
        for (segment in kept) {
            val x = timelineX(fullRange, segment.start, width)
            val right = timelineX(fullRange, segment.end, width)
            drawRect(Lime.copy(alpha = .25f), Offset(left + x, top + 2.dp.toPx()), Size(right - x, height - 4.dp.toPx()))
        }
        val frameLeft = timelineX(fullRange, visible.start, width)
        val frameRight = timelineX(fullRange, visible.end, width)
        if (visible != fullRange) {
            drawRect(Ink.copy(alpha = .56f), Offset(left, top), Size(frameLeft, height))
            drawRect(Ink.copy(alpha = .56f), Offset(left + frameRight, top), Size(width - frameRight, height))
        }
        val cursor = left + timelineX(fullRange, position.coerceIn(0L, fullRange.end), width)
        drawLine(Paper.copy(alpha = .7f), Offset(cursor, top), Offset(cursor, top + height), 1.dp.toPx())
        if (visible != fullRange) {
            val highlight = maxOf(frameRight - frameLeft, 3.dp.toPx()).coerceAtMost(width)
            val start = (left + (frameLeft + frameRight - highlight) / 2).coerceIn(left, left + width - highlight)
            drawRoundRect(Lilac, Offset(start, top - 1.dp.toPx()), Size(highlight, height + 2.dp.toPx()),
                CornerRadius(2.dp.toPx()), style = Stroke(1.25.dp.toPx()))
        }
    }
}

private data class TimelineWaveform(val range: MediaRange, val rate: Int, val data: WaveformData)

@Composable
private fun timelineWaveform(
    media: TimelineMedia,
    source: SourceVideo,
    track: Int?,
    range: MediaRange,
    rate: Int,
    sampleChannels: Int? = null,
    debounce: Boolean = false,
): TimelineWaveform? {
    val index = track ?: return null
    val token = remember(source.uri, track, range, rate, sampleChannels) { ExportCancellation() }
    DisposableEffect(token) { onDispose { token.cancel() } }
    return key(token) {
        val waveform by produceState<TimelineWaveform?>(null) {
            if (debounce) delay(170)
            value = withContext(Dispatchers.IO) {
                try {
                    media.waveform(source, index, range, rate, sampleChannels, token)?.let { TimelineWaveform(range, rate, it) }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    Log.w(LOG_TAG, "Reading the timeline waveform for ${source.name}", ex)
                    null
                } catch (ex: LinkageError) {
                    Log.w(LOG_TAG, "Loading the waveform engine for ${source.name}", ex)
                    null
                }
            }
        }
        waveform
    }
}

private fun timeAt(range: MediaRange, fraction: Float): Long =
    (range.start + range.length.toDouble() * fraction.coerceIn(0f, 1f)).roundToLong()

private fun timelineX(range: MediaRange, time: Long, width: Float): Float =
    ((time - range.start).toDouble() / range.length * width).toFloat()

private fun TimelineTick.x(range: MediaRange, width: Float): Float =
    ((timeUs - range.start * 1_000L).toDouble() / (range.length * 1_000L) * width).toFloat()

internal const val MIN_TIMELINE_SPAN_MS = 1L

internal fun zoomTimeline(view: MediaRange, duration: Long, zoom: Float, anchor: Float): MediaRange =
    TimelineViewport(view, duration).transform(zoom, anchor)

private class TimelineViewport(view: MediaRange, private val duration: Long) {
    private var start = view.start.toDouble()
    private var span = view.length.toDouble()

    fun transform(zoom: Float, anchor: Float, pan: Float = 0f): MediaRange {
        val focus = start + span * anchor
        span = (span / zoom.coerceAtLeast(.01f)).coerceIn(MIN_TIMELINE_SPAN_MS.toDouble(), duration.toDouble())
        start = (focus - span * (anchor + pan)).coerceIn(0.0, duration - span)
        val length = span.roundToLong()
        val left = start.roundToLong().coerceAtMost(duration - length)
        return MediaRange(left, left + length)
    }
}
