package com.humga.avtoolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    val zoomed = visible.length < edit.duration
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
        val start = (visible.start + direction * visible.length / 2).coerceIn(0L, edit.duration - visible.length)
        setViewport(MediaRange(start, start + visible.length))
    }
    val kept = edit.kept

    fun withRange(range: MediaRange): TimelineEdit = if (selectedCut == null) edit.copy(window = range)
        else edit.copy(cuts = edit.cuts.mapIndexed { index, cut -> if (index == selection) range else cut })

    fun change(range: MediaRange) = update(withRange(range))

    Column(Modifier.fillMaxWidth().padding(horizontal = 13.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Timeline", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide trim" else "Trim & cut") }
        }
        if (!expanded) return@Column

        Row {
            TextButton(enabled = enabled && canUndo, onClick = { selection = -1; undo() }) { Text("Undo") }
            TextButton(enabled = enabled && canRedo, onClick = { selection = -1; redo() }) { Text("Redo") }
        }

        if (edit.changed && kept.isNotEmpty()) {
            FilterChip(selected = previewEdited, enabled = enabled, onClick = togglePreview, label = { Text("Preview edits") })
        }

        val loopCut = selectedCut?.takeIf { loopAtCut(kept, it).isNotEmpty() }
        if (loopCut != null || loop != null) {
            FilterChip(selected = loop != null, enabled = enabled, onClick = { toggleLoop(if (loop != null) null else loopCut) },
                label = { Text("Loop across cut") })
        }
        TimelineVisual(source, track, dragged?.let(::withRange) ?: edit, visible, position, enabled, setVisible = ::setViewport, seek = seek)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(enabled = enabled && visible.length > minOf(edit.duration, 300L), onClick = { zoomBy(2f) }) {
                Text("Zoom in")
            }
            TextButton(enabled = enabled && zoomed, onClick = { zoomBy(.5f) }) { Text("Zoom out") }
            if (zoomed) {
                TextButton(enabled = enabled && visible.start > 0, onClick = { panBy(-1) }) { Text("Earlier") }
                TextButton(enabled = enabled && visible.end < edit.duration, onClick = { panBy(1) }) { Text("Later") }
            }
            if (stepFrame != null) {
                TextButton(enabled = enabled, onClick = { stepFrame(-1) }) { Text("Previous frame") }
                TextButton(enabled = enabled, onClick = { stepFrame(1) }) { Text("Next frame") }
            }
        }
        if (zoomed) {
            Text("${exactTimestamp(visible.start)} – ${exactTimestamp(visible.end)}",
                color = Muted, style = MaterialTheme.typography.labelSmall)
        }
        Text("Playhead  ${exactTimestamp(position.coerceIn(0, edit.duration))}", color = Paper,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace))

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Lilac, style = MaterialTheme.typography.labelLarge)
            TextButton(enabled = enabled, onClick = { precise = true }) { Text("Exact times") }
        }
        if (range.start <= visible.end && range.end >= visible.start) {
            val startFraction = ((range.start - visible.start) / span).toFloat().coerceIn(0f, 1f)
            val endFraction = ((range.end - visible.start) / span).toFloat().coerceIn(0f, 1f)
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
                        change(finished)
                        seek(finished.start)
                    }
                },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$title handles" },
                enabled = enabled,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(exactTimestamp(range.start), color = Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            Text(exactTimestamp(range.end), color = Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        }
        if (zoomed) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(enabled = enabled && position in 0 until range.end, onClick = { change(MediaRange(position, range.end)) }) {
                    Text("Start at playhead")
                }
                TextButton(enabled = enabled && position in (range.start + 1)..edit.duration,
                    onClick = { change(MediaRange(range.start, position)) }) { Text("End at playhead") }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = enabled && edit.newCut(position) != null, onClick = {
                val cut = edit.newCut(position) ?: return@TextButton
                selection = edit.cuts.size
                update(edit.copy(cuts = edit.cuts + cut))
            }) { Text("Add cut at playhead") }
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
        seek(it.start)
        precise = false
    }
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
