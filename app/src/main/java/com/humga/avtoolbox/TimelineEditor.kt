package com.humga.avtoolbox

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimelineEditor(
    edit: TimelineEdit,
    position: Long,
    enabled: Boolean,
    update: (TimelineEdit) -> Unit,
    previewEdited: Boolean,
    togglePreview: () -> Unit,
    seek: (Long) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var selection by rememberSaveable { mutableStateOf(-1) }
    var precise by rememberSaveable { mutableStateOf(false) }
    val selectedCut = edit.cuts.getOrNull(selection)
    val range = selectedCut ?: edit.window
    val title = if (selectedCut == null) "Export range" else "Cut ${selection + 1}"
    val total = edit.duration.toDouble()
    val kept = edit.kept

    fun change(range: MediaRange) {
        if (selectedCut == null) {
            update(edit.copy(window = range))
        } else {
            val cuts = edit.cuts.toMutableList()
            cuts[selection] = range
            update(edit.copy(cuts = cuts))
        }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 13.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Timeline", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide trim" else "Trim & cut") }
        }
        if (!expanded) return@Column

        if (edit.changed && kept.isNotEmpty()) {
            FilterChip(selected = previewEdited, enabled = enabled, onClick = togglePreview, label = { Text("Preview edits") })
        }

        Canvas(Modifier.fillMaxWidth().height(16.dp).padding(vertical = 4.dp)) {
            drawRoundRect(Muted.copy(alpha = 0.22f), cornerRadius = CornerRadius(4.dp.toPx()))
            for (segment in kept) {
                val left = (segment.start / total * size.width).toFloat()
                val width = (segment.length / total * size.width).toFloat()
                drawRect(Lime, Offset(left, 0f), Size(width, size.height))
            }
            val playhead = (position.coerceIn(0, edit.duration) / total * size.width).toFloat()
            drawLine(Paper, Offset(playhead, 0f), Offset(playhead, size.height), 2.dp.toPx())
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Lilac, style = MaterialTheme.typography.labelLarge)
            TextButton(enabled = enabled, onClick = { precise = true }) { Text("Exact times") }
        }
        RangeSlider(
            value = (range.start / total).toFloat()..(range.end / total).toFloat(),
            onValueChange = { values ->
                val start = (values.start * total).roundToLong().coerceIn(0, edit.duration - 1)
                val end = (values.endInclusive * total).roundToLong().coerceIn(start + 1, edit.duration)
                change(MediaRange(start, end))
            },
            onValueChangeFinished = { seek(range.start) },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$title handles" },
            enabled = enabled,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(exactTimestamp(range.start), color = Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            Text(exactTimestamp(range.end), color = Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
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
