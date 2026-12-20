package com.humga.avtoolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arthenica.ffmpegkit.StreamInformation

@Composable
internal fun AudioFormatPicker(selected: AudioFormat, enabled: Boolean, change: (AudioFormat) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().card().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Output format", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.labelLarge)
        Box {
            TextButton(enabled = enabled, onClick = { expanded = true }) {
                Text(selected.label)
                Glyph(Mark.CHEVRON, Lime, 17.dp)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                AudioFormat.entries.forEach { format ->
                    DropdownMenuItem(text = { Text(format.label) }, onClick = {
                        change(format)
                        expanded = false
                    }, trailingIcon = { if (format == selected) Glyph(Mark.CHECK, Lime, 17.dp) })
                }
            }
        }
    }
}

@Composable
internal fun AppendScreen(
    model: AppendModel,
    chooseFiles: (AppendKind) -> Unit,
    chooseDestination: (TagDestination) -> Unit,
    open: (AudioOutput) -> Unit,
    share: (List<AudioOutput>) -> Unit,
) {
    val state = model.state
    Column {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.error?.let { ErrorCard(it, model::clearError) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppendKind.entries.forEach { kind ->
                    FilterChip(selected = state.kind == kind, enabled = !state.busy && state.items.isEmpty(),
                        onClick = { model.selectKind(kind) }, label = { Text(kind.label) })
                }
            }
            Text("Files play in the order shown. Move them up or down before saving.",
                color = Muted, style = MaterialTheme.typography.bodyMedium)
            StudioButton("Add ${state.kind.label.lowercase()} files", Mark.FOLDER, enabled = !state.busy,
                onClick = { chooseFiles(state.kind) })
            if (state.loading) Text("Reading files…", color = Muted)
            state.items.forEachIndexed { index, source ->
                Column(Modifier.fillMaxWidth().card().padding(10.dp)) {
                    Text(source.name, color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(source.durationMillis?.let(::playbackTime) ?: "Unknown length",
                            Modifier.weight(1f), color = Muted, style = MaterialTheme.typography.bodySmall)
                        TextButton(enabled = !state.busy && index > 0, onClick = { model.move(index, -1) }) { Text("Up") }
                        TextButton(enabled = !state.busy && index < state.items.lastIndex,
                            onClick = { model.move(index, 1) }) { Text("Down") }
                        TextButton(enabled = !state.busy, onClick = { model.remove(index) }) { Text("Remove") }
                    }
                }
            }
            if (state.kind == AppendKind.AUDIO) AudioFormatPicker(state.format, !state.busy, model::selectFormat)
            if (state.kind == AppendKind.VIDEO && state.items.isNotEmpty()) {
                Text("Saves to MP4. Audio tracks are matched by track order.", color = Muted,
                    style = MaterialTheme.typography.bodySmall)
            }
            state.output?.let { output ->
                Column(Modifier.fillMaxWidth().card().padding(12.dp)) {
                    Text(output.name, color = Paper, style = MaterialTheme.typography.titleMedium)
                    if (!output.modifiedPreserved) Text("The provider couldn’t preserve the modified date.", color = Muted)
                    Row {
                        TextButton(onClick = { open(output) }) { Text("Open") }
                        TextButton(onClick = { share(listOf(output)) }) { Text("Share") }
                    }
                }
            }
        }
        HorizontalDivider(color = Line)
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            if (state.running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (state.cancelling) "Cancelling…" else "Appending…", Modifier.weight(1f), color = Paper)
                    TextButton(enabled = !state.cancelling, onClick = model::cancel) { Text("Cancel") }
                }
                val fraction = state.progress
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lime)
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = Lime)
            } else {
                StudioButton("Append and save as", Mark.DOWNLOAD, enabled = state.items.size >= 2 && !state.busy,
                    onClick = { model.destination()?.let(chooseDestination) })
            }
        }
    }
}

@Composable
internal fun MediaInfoDialog(source: SourceVideo, dismiss: () -> Unit) {
    val info = source.info
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("MediaInfo") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(source.name, color = Paper, style = MaterialTheme.typography.titleMedium)
                InfoLine("Container", info.longFormat?.takeUnless { it == "unknown" } ?: info.format)
                InfoLine("Duration", source.durationMillis?.let(::exactTimestamp))
                InfoLine("Size", info.size?.toLongOrNull()?.let { "$it bytes" })
                InfoLine("Bit rate", info.bitrate?.toLongOrNull()?.let { "${it / 1000} kb/s" })
                info.streams.orEmpty().forEach { StreamInfo(it) }
                val tags = textTags(TagContainer.MP3, info.tags)
                if (tags.isNotEmpty()) {
                    HorizontalDivider(color = Line)
                    Text("Tags", color = Lilac, style = MaterialTheme.typography.titleMedium)
                    tags.forEach { (key, value) -> InfoLine(key, value) }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
    )
}

@Composable
private fun StreamInfo(stream: StreamInformation) {
    HorizontalDivider(color = Line)
    val kind = if (stream.isAttachedPicture) "Cover art" else stream.type?.replaceFirstChar { it.uppercaseChar() }.orEmpty()
    Text("Stream ${stream.index ?: 0}  ·  $kind", color = Lilac, style = MaterialTheme.typography.labelLarge)
    InfoLine("Codec", stream.codecLong?.takeUnless { it == "unknown" } ?: stream.codec)
    if (stream.width != null && stream.height != null) InfoLine("Dimensions", "${stream.width} × ${stream.height}")
    InfoLine("Frame rate", stream.averageFrameRate?.takeUnless { it == "0/0" })
    InfoLine("Sample rate", stream.sampleRate?.let { "$it Hz" })
    InfoLine("Channels", stream.channelLayout ?: stream.allProperties?.optString("channels"))
    InfoLine("Language", stream.tags?.optString("language"))
    InfoLine("Title", stream.tags?.optString("title"))
}

@Composable
private fun InfoLine(label: String, value: String?) {
    if (!value.isNullOrBlank()) {
        Column {
            Text(label, color = Muted, style = MaterialTheme.typography.labelMedium)
            Text(value, color = Paper, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
