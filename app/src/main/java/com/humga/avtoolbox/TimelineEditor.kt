package com.humga.avtoolbox

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToLong

internal val TimelineTrimThumbWidth = 4.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimelineEditor(
    source: SourceVideo,
    track: Int?,
    edit: TimelineEdit,
    position: Long,
    enabled: Boolean,
    update: (TimelineEdit) -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    undo: () -> Unit,
    redo: () -> Unit,
    previewEdited: Boolean,
    togglePreview: () -> Unit,
    loop: MediaRange?,
    toggleLoop: (MediaRange?) -> Unit,
    stepFrame: ((Int) -> Unit)?,
    seek: (Long) -> Unit,
    playbackButton: @Composable () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(edit.changed || canUndo || canRedo) }
    var selection by rememberSaveable { mutableStateOf(-1) }
    var precise by rememberSaveable { mutableStateOf(false) }
    val selectedCut = edit.cuts.getOrNull(selection)
    val title = if (selectedCut == null) "Export range" else "Cut ${selection + 1}"
    var visibleStart by rememberSaveable(edit.duration) { mutableLongStateOf(0L) }
    var visibleEnd by rememberSaveable(edit.duration) { mutableLongStateOf(edit.duration) }
    val visible = MediaRange(visibleStart, visibleEnd)
    var dragged by remember(edit, selection, visible) { mutableStateOf<MediaRange?>(null) }
    val range = dragged ?: selectedCut ?: edit.window
    val span = visible.length.toDouble()
    val gutter = when {
        track == null -> 0.dp
        source.tracks.firstOrNull { it.index == track }?.channels == 1 -> 33.dp
        else -> 42.dp
    }
    fun setViewport(range: MediaRange) {
        visibleStart = range.start
        visibleEnd = range.end
    }
    fun zoomBy(factor: Float) {
        val focus = (position - visible.start) / span
        val anchor = if (focus in 0.0..1.0) focus.toFloat() else .5f
        setViewport(zoomTimeline(visible, edit.duration, factor, anchor))
    }
    fun panBy(direction: Int) {
        val step = (visible.length / 2).coerceAtLeast(1L)
        val start = (visible.start + direction * step).coerceIn(0L, edit.duration - visible.length)
        setViewport(MediaRange(start, start + visible.length))
    }
    fun goTo(time: Long) {
        if (time !in visible.start..visible.end) {
            val start = (time - visible.length / 2).coerceIn(0L, edit.duration - visible.length)
            setViewport(MediaRange(start, start + visible.length))
        }
        seek(time)
    }
    val kept = edit.kept

    fun withRange(range: MediaRange): TimelineEdit = if (selectedCut == null) edit.copy(window = range)
        else edit.copy(cuts = edit.cuts.mapIndexed { index, cut -> if (index == selection) range else cut })

    fun change(range: MediaRange) = update(withRange(range))

    Column(Modifier.fillMaxWidth().padding(horizontal = 13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Timeline", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium)
            if (expanded) TimelineTool(Mark.COLLAPSE, "Hide trim", true) { expanded = false }
            else TextButton(onClick = { expanded = true }) { Text("Trim & cut") }
        }
        if (!expanded) return@Column

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TimelineTool(Mark.UNDO, "Undo", enabled && canUndo) {
                selection = -1
                undo()
            }
            TimelineTool(Mark.REDO, "Redo", enabled && canRedo) {
                selection = -1
                redo()
            }
            val playhead = position.coerceIn(0L, edit.duration)
            Box(Modifier.weight(1f).clip(RoundedCornerShape(7.dp)).background(Ink)
                .padding(horizontal = 3.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                Text(timelineTimecode(playhead), Modifier.semantics { contentDescription = "Playhead ${exactTimestamp(playhead)}" }, color = Paper,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (source.hasVideo) {
                TimelineTool(Mark.PREVIOUS_FRAME, "Previous frame", enabled && stepFrame != null) { stepFrame?.invoke(-1) }
                TimelineTool(Mark.NEXT_FRAME, "Next frame", enabled && stepFrame != null) { stepFrame?.invoke(1) }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TimelineTool(Mark.EARLIER, "Earlier", enabled && visible.start > 0) { panBy(-1) }
            TimelineTool(Mark.ZOOM_OUT, "Zoom out", enabled && visible.length < edit.duration) { zoomBy(.5f) }
            val zoom = edit.duration.toDouble() / visible.length
            val magnification = if (zoom < 10) String.format(Locale.ROOT, "%.1f", zoom).removeSuffix(".0")
                else zoom.roundToLong().toString()
            val duration = timelineSpan(visible.length)
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = "Zoom ${magnification}×, $duration visible" },
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${magnification}×", color = Lilac, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                Text("$duration visible", color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            TimelineTool(Mark.ZOOM_IN, "Zoom in", enabled && visible.length > MIN_TIMELINE_SPAN_MS) { zoomBy(2f) }
            TimelineTool(Mark.LATER, "Later", enabled && visible.end < edit.duration) { panBy(1) }
        }

        TimelineVisual(source, track, dragged?.let(::withRange) ?: edit, visible, position, enabled, gutter,
            setVisible = ::setViewport, seek = seek)
        val loopCut = selectedCut?.takeIf { loopAtCut(kept, it).isNotEmpty() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            playbackButton()
            FilterChip(
                selected = previewEdited,
                enabled = enabled && edit.changed && kept.isNotEmpty(),
                onClick = togglePreview,
                label = {
                    Text("Preview edits", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                modifier = Modifier.weight(1.3f),
            )
            FilterChip(
                selected = loop != null,
                enabled = enabled && (loopCut != null || loop != null),
                onClick = { toggleLoop(if (loop == null) loopCut else null) },
                label = {
                    Text("Loop cut", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                modifier = Modifier.weight(1f),
            )
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Lilac, style = MaterialTheme.typography.labelLarge)
            TextButton(enabled = enabled, onClick = { precise = true }) { Text("Exact times") }
        }
        val startFraction = ((range.start - visible.start) / span).toFloat().coerceIn(0f, 1f)
        val endFraction = ((range.end - visible.start) / span).toFloat().coerceIn(0f, 1f)
        val rangeEnabled = enabled && range.start < visible.end && range.end > visible.start
        val startInteraction = remember { MutableInteractionSource() }
        val endInteraction = remember { MutableInteractionSource() }
        RangeSlider(
            value = startFraction..endFraction,
            onValueChange = { values ->
                val start = if (values.start == startFraction) range.start else
                    (visible.start + values.start * span).roundToLong().coerceIn(0, range.end - 1)
                val end = if (values.endInclusive == endFraction) range.end else
                    (visible.start + values.endInclusive * span).roundToLong().coerceIn(start + 1, edit.duration)
                if (start != range.start || end != range.end) dragged = MediaRange(start, end)
            },
            onValueChangeFinished = {
                dragged?.let { finished ->
                    dragged = null
                    val before = selectedCut ?: edit.window
                    change(finished)
                    goTo(if (finished.start == before.start) finished.end else finished.start)
                }
            },
            modifier = Modifier.fillMaxWidth().padding(start = gutter).semantics { contentDescription = "$title handles" },
            enabled = rangeEnabled,
            startInteractionSource = startInteraction,
            endInteractionSource = endInteraction,
            startThumb = { TimelineTrimThumb(startInteraction, rangeEnabled) },
            endThumb = { TimelineTrimThumb(endInteraction, rangeEnabled) },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            TimelineTool(Mark.SET_START, "Set start at playhead", enabled && position in 0 until range.end) {
                change(MediaRange(position, range.end))
            }
            TimelineEndpoint("Start", range.start, enabled, Modifier.weight(1f)) { goTo(range.start) }
            TimelineEndpoint("End", range.end, enabled, Modifier.weight(1f)) { goTo(range.end) }
            TimelineTool(Mark.SET_END, "Set end at playhead", enabled && position in (range.start + 1)..edit.duration) {
                change(MediaRange(range.start, position))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = enabled && edit.newCut(position) != null, onClick = {
                val cut = edit.newCut(position) ?: return@TextButton
                selection = edit.cuts.size
                update(edit.copy(cuts = edit.cuts + cut))
            }) { Text("Add cut") }
            TextButton(enabled = enabled && edit.changed, onClick = {
                selection = -1
                update(TimelineEdit(edit.duration))
            }) { Text("Reset") }
        }
        if (edit.cuts.isNotEmpty()) {
            FilterChip(selected = selectedCut == null, onClick = { selection = -1 }, label = { Text("Export range") })
            edit.cuts.forEachIndexed { index, cut ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = selection == index, onClick = { selection = index },
                        modifier = Modifier.weight(1f),
                        label = { Text("Cut ${index + 1}  ·  ${playbackTime(cut.start)}–${playbackTime(cut.end)}") })
                    TextButton(enabled = enabled, onClick = {
                        selection = -1
                        update(edit.copy(cuts = edit.cuts.filterIndexed { i, _ -> i != index }))
                    }) { Text("Remove") }
                }
            }
        }
        val message = if (kept.isEmpty()) "Keep at least part of the timeline to save."
            else "${exactTimestamp(kept.sumOf { it.length })} to save"
        Text(message, Modifier.padding(bottom = 10.dp), color = if (kept.isEmpty()) Warning else Muted,
            style = MaterialTheme.typography.bodySmall)
    }
    if (precise) ExactRangeDialog(title, range, edit.duration, dismiss = { precise = false }) {
        change(it)
        goTo(it.start)
        precise = false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimelineTrimThumb(interactionSource: MutableInteractionSource, enabled: Boolean) {
    // The thumb centers define the slider's time bounds. Keep those bounds fixed during a drag.
    Box(Modifier.width(TimelineTrimThumbWidth), contentAlignment = Alignment.Center) {
        SliderDefaults.Thumb(interactionSource = interactionSource, enabled = enabled)
    }
}

@Composable
private fun TimelineTool(mark: Mark, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(44.dp).semantics { contentDescription = label }) {
        Glyph(mark, if (enabled) Lilac else Muted.copy(alpha = .40f), 20.dp)
    }
}

@Composable
private fun TimelineEndpoint(label: String, time: Long, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = modifier, contentPadding = PaddingValues(0.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            Text(timelineTimecode(time), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace))
        }
    }
}

private fun timelineTimecode(time: Long): String = exactTimestamp(time).let { stamp ->
    if (time < 3_600_000L) stamp.drop(3) else stamp
}

@Composable
private fun ExactRangeDialog(
    title: String,
    range: MediaRange,
    duration: Long,
    dismiss: () -> Unit,
    accept: (MediaRange) -> Unit,
) {
    var startText by rememberSaveable { mutableStateOf(exactTimestamp(range.start)) }
    var endText by rememberSaveable { mutableStateOf(exactTimestamp(range.end)) }
    val start = parseTimestamp(startText)
    val end = parseTimestamp(endText)
    val valid = start != null && end != null && start < end && end <= duration
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(startText, { startText = it }, label = { Text("Start time") }, singleLine = true)
                OutlinedTextField(endText, { endText = it }, label = { Text("End time") }, singleLine = true)
                Text("Use seconds or HH:MM:SS.mmm. File ends at ${exactTimestamp(duration)}.",
                    color = if (valid) Muted else Warning, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(enabled = valid, onClick = {
            if (start != null && end != null) accept(MediaRange(start, end))
        }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
