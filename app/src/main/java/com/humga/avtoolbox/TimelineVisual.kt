package com.humga.avtoolbox

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

@Composable
internal fun TimelineVisual(
    source: SourceVideo,
    track: Int?,
    edit: TimelineEdit,
    visible: MediaRange,
    position: Long,
    enabled: Boolean,
    setVisible: (MediaRange) -> Unit,
    seek: (Long) -> Unit,
) {
    val context = LocalContext.current
    val media = remember(context) { TimelineMedia(context) }
    val fullRange = MediaRange(0L, edit.duration)
    val overview = timelineWaveform(media, source, track, fullRange)
    val detail = if (visible.length < edit.duration / 6L) timelineWaveform(media, source, track, visible, debounce = true) else null
    val waveform = detail ?: overview
    val thumbs by produceState<List<Bitmap?>>(emptyList(), source.uri, visible) {
        if (!source.hasVideo) return@produceState
        delay(220L)
        value = withContext(Dispatchers.IO) {
            try {
                media.thumbnails(source, visible, 5)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.w(LOG_TAG, "Reading timeline thumbnails for ${source.name}", ex)
                emptyList()
            }
        }
    }
    val current by rememberUpdatedState(visible)
    val onSeek by rememberUpdatedState(seek)
    val onViewport by rememberUpdatedState(setVisible)
    val gestures = if (!enabled) Modifier else Modifier
        .pointerInput(edit.duration) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent()
                    if (event.changes.count { it.pressed && it.previousPressed } >= 2) {
                        val anchor = (event.calculateCentroid(useCurrent = true).x / size.width).coerceIn(0f, 1f)
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan().x / size.width
                        val range = zoomTimeline(current, edit.duration, zoom, anchor, pan)
                        onViewport(range)
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
        .pointerInput(Unit) {
            detectTapGestures { point ->
                val fraction = point.x / size.width
                onSeek((current.start + current.length * fraction).roundToLong().coerceIn(current.start, current.end))
            }
        }

    Column(Modifier.fillMaxWidth().then(gestures)) {
        if (source.hasVideo) {
            Row(Modifier.fillMaxWidth().height(48.dp).background(Raised).semantics { contentDescription = "Video thumbnails" }) {
                for (bitmap in thumbs) {
                    if (bitmap != null) {
                        Image(bitmap.asImageBitmap(), null, Modifier.weight(1f).height(48.dp), contentScale = ContentScale.Crop)
                    } else Canvas(Modifier.weight(1f).height(48.dp)) {}
                }
            }
        }
        Canvas(Modifier.fillMaxWidth().height(49.dp).semantics {
            contentDescription = if (track == null) "Timeline overview" else "Audio waveform"
        }) {
            val center = size.height / 2f
            drawRect(Raised)
            val kept = edit.kept
            for (segment in kept) {
                val left = maxOf(segment.start, visible.start)
                val right = minOf(segment.end, visible.end)
                if (right <= left) continue
                val x = ((left - visible.start).toDouble() / visible.length * size.width).toFloat()
                val w = ((right - left).toDouble() / visible.length * size.width).toFloat()
                drawRect(Lime.copy(alpha = .17f), Offset(x, 0f), Size(w, size.height))
            }
            if (waveform != null) {
                val bins = waveform.peaks
                val dataRange = waveform.range
                val columns = (size.width / 3f).toInt().coerceAtLeast(1)
                var rangeIndex = 0
                for (column in 0 until columns) {
                    val time = visible.start + visible.length * column / columns
                    val end = visible.start + visible.length * (column + 1L) / columns
                    val left = ((time - dataRange.start).toDouble() / dataRange.length * bins.size).toInt().coerceIn(bins.indices)
                    val right = ((end - dataRange.start).toDouble() / dataRange.length * bins.size).toInt().coerceIn(left, bins.lastIndex)
                    var peak = 0f
                    for (index in left..right) peak = maxOf(peak, bins[index])
                    while (rangeIndex < kept.size && kept[rangeIndex].end <= time) rangeIndex++
                    val inside = kept.getOrNull(rangeIndex)?.let { time >= it.start } == true
                    val height = (kotlin.math.sqrt(peak) * center * .92f).coerceAtLeast(1.dp.toPx())
                    val x = size.width * (column + .5f) / columns
                    drawLine(if (inside) Lime else Muted, Offset(x, center - height), Offset(x, center + height),
                        1.1.dp.toPx())
                }
            } else {
                drawLine(Muted.copy(alpha = .5f), Offset(0f, center), Offset(size.width, center), 1.dp.toPx())
            }
            if (position in visible.start..visible.end) {
                val playhead = ((position - visible.start).toDouble() / visible.length * size.width).toFloat()
                drawLine(Paper, Offset(playhead, 0f), Offset(playhead, size.height), 2.dp.toPx())
            }
        }
    }
}

private data class TimelineWaveform(val range: MediaRange, val peaks: FloatArray)

@Composable
private fun timelineWaveform(
    media: TimelineMedia,
    source: SourceVideo,
    track: Int?,
    range: MediaRange,
    debounce: Boolean = false,
): TimelineWaveform? {
    val index = track ?: return null
    val token = remember(source.uri, track, range) { ExportCancellation() }
    DisposableEffect(token) { onDispose { token.cancel() } }
    val waveform by produceState<TimelineWaveform?>(null, token) {
        value = null
        if (debounce) delay(240)
        value = withContext(Dispatchers.IO) {
            try {
                media.waveform(source, index, range, token)?.let { TimelineWaveform(range, it) }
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
    return waveform?.takeIf { it.range == range }
}

internal fun zoomTimeline(view: MediaRange, duration: Long, zoom: Float, anchor: Float, pan: Float = 0f): MediaRange {
    val span = (view.length / zoom.coerceAtLeast(.01f)).roundToLong().coerceIn(minOf(duration, 300L), duration)
    val focus = view.start + view.length.toDouble() * anchor
    val start = (focus - span * (anchor + pan).toDouble()).roundToLong().coerceIn(0L, duration - span)
    return MediaRange(start, start + span)
}
