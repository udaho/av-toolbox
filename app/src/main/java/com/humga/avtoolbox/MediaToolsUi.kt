package com.humga.avtoolbox

import android.content.ClipData
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arthenica.ffmpegkit.StreamInformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun AudioFormatPicker(selected: AudioFormat, enabled: Boolean, choices: List<AudioFormat> = AudioFormat.entries,
    change: (AudioFormat) -> Unit) {
    MediaOption("Output format", selected, choices, AudioFormat::label, enabled,
        Modifier.fillMaxWidth().card().padding(horizontal = 12.dp), change)
}

@Composable
internal fun <T> MediaOption(
    title: String,
    selected: T,
    choices: List<T>,
    label: (T) -> String,
    enabled: Boolean,
    modifier: Modifier = Modifier.fillMaxWidth(),
    change: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(modifier.heightIn(min = 47.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.labelLarge)
        Box(Modifier.widthIn(max = 206.dp)) {
            if (choices.size == 1) {
                Text(label(choices.single()), Modifier.padding(horizontal = 12.dp), color = Muted)
            } else {
                TextButton(enabled = enabled, onClick = { expanded = true }) {
                    Text(label(selected), Modifier.weight(1f, fill = false), maxLines = 2,
                        overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End)
                    Glyph(Mark.CHEVRON, Lime, 17.dp)
                }
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                choices.forEach { choice ->
                    DropdownMenuItem(text = { Text(label(choice)) }, onClick = {
                        change(choice)
                        expanded = false
                    }, trailingIcon = { if (choice == selected) Glyph(Mark.CHECK, Lime, 17.dp) })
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
    val scroll = rememberScrollState()
    LaunchedEffect(state.output, state.error) {
        if (state.output != null || state.error != null) scroll.scrollTo(0)
    }
    Column {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.error?.let { ErrorCard(it, model::clearError) }
            state.output?.let { output ->
                Column(Modifier.fillMaxWidth().card().padding(12.dp)) {
                    Text(output.name, color = Paper, style = MaterialTheme.typography.titleMedium)
                    state.method?.let { Text(it.resultLabel, color = Lime, style = MaterialTheme.typography.labelMedium) }
                    if (!output.modifiedPreserved) Text("The provider couldn’t preserve the modified date.", color = Muted)
                    Row {
                        TextButton(onClick = { open(output) }) { Text("Open") }
                        TextButton(onClick = { share(listOf(output)) }) { Text("Share") }
                    }
                }
            }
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
            AppendOutputOptions(model, state)
        }
        HorizontalDivider(color = Line)
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            if (state.running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val label = if (state.cancelling) "Cancelling…" else state.method?.progressLabel ?: "Preparing…"
                    Text(label, Modifier.weight(1f), color = Paper)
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
private fun AppendOutputOptions(model: AppendModel, state: AppendState) {
    val video = state.kind == AppendKind.VIDEO
    val enabled = !state.busy
    val encoding = state.encoding
    val canCopy = remember(state.items, state.kind, state.format, state.videoFormat) { appendCopyStreams(state) != null }
    var expanded by rememberSaveable { mutableStateOf(false) }
    if (video) {
        MediaOption("Output container", state.videoFormat, AppendVideoFormat.entries, AppendVideoFormat::label,
            enabled, Modifier.fillMaxWidth().card().padding(horizontal = 12.dp), model::selectVideoFormat)
    } else {
        AudioFormatPicker(state.format, enabled, AudioFormat.entries.filter { it != AudioFormat.AAC }, model::selectFormat)
    }
    Column(Modifier.fillMaxWidth().card().padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (state.items.size >= 2) {
            Text(
                if (canCopy) "Stream copy available" else "Re-encoding needed",
                Modifier.padding(top = 6.dp),
                color = if (canCopy) Lime else Lilac,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Encoding options", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Configure") }
        }
        if (expanded) {
            Text("Applies when re-encoding.", color = Muted, style = MaterialTheme.typography.bodySmall)
            if (video) {
                val codecs = AppendVideoCodec.entries.filter { it.available(state.videoFormat, model.videoEncoders) }
                MediaOption("Video codec", encoding.videoCodec, codecs, AppendVideoCodec::label, enabled) {
                    model.setEncoding(encoding.copy(videoCodec = it))
                }
                if (encoding.videoCodec != AppendVideoCodec.FFV1) {
                    MediaOption("Video bitrate", encoding.videoBitrate, AppendVideoBitrate.entries, AppendVideoBitrate::label, enabled) {
                        model.setEncoding(encoding.copy(videoBitrate = it))
                    }
                }
                val first = state.items.firstOrNull()
                MediaOption("Resolution", encoding.resolution, AppendResolution.entries,
                    { if (it == AppendResolution.SOURCE) sourceResolution(first, it.label) else it.label }, enabled) {
                    model.setEncoding(encoding.copy(resolution = it))
                }
                MediaOption("Frame rate", encoding.frameRate, AppendFrameRate.entries,
                    { if (it == AppendFrameRate.SOURCE) sourceFrameRate(first, it.label) else it.label }, enabled) {
                    model.setEncoding(encoding.copy(frameRate = it))
                }
                if (state.hasAudio) {
                    HorizontalDivider(color = Line)
                    val audioCodecs = AppendVideoAudio.entries.filter { it.available(state.videoFormat) }
                    MediaOption("Audio codec", encoding.videoAudio, audioCodecs, AppendVideoAudio::label, enabled) {
                        model.setEncoding(encoding.copy(videoAudio = it))
                    }
                }
            }
            if (state.hasAudio) {
                if (!state.hasLosslessAudio) {
                    val vorbis = !video && state.format == AudioFormat.VORBIS
                    MediaOption(if (vorbis) "Vorbis quality" else "Audio bitrate",
                        encoding.audioQuality, AudioQuality.entries,
                        { if (vorbis) it.details(AudioFormat.VORBIS) else "${it.bitrate} kbps" }, enabled) {
                        model.setEncoding(encoding.copy(audioQuality = it))
                    }
                }
                val rate = if (state.usesOpus) AppendSampleRate.RATE_48000 else encoding.sampleRate
                val rates = if (state.usesOpus) listOf(rate) else AppendSampleRate.entries
                MediaOption("Sample rate", rate, rates, AppendSampleRate::label, enabled) {
                    model.setEncoding(encoding.copy(sampleRate = it))
                }
                MediaOption("Channels", encoding.channels, AppendChannels.entries, AppendChannels::label, enabled) {
                    model.setEncoding(encoding.copy(channels = it))
                }
            }
        }
    }
}

@Composable
internal fun MediaInfoDialog(source: SourceVideo, utc: Boolean, selectUtc: (Boolean) -> Unit, dismiss: () -> Unit) {
    val context = LocalContext.current
    val systemClipboard = LocalClipboard.current
    val clipboard = remember(systemClipboard, context, source.name) {
        MediaInfoClipboard(systemClipboard) { ex ->
            Log.w(LOG_TAG, "Copying MediaInfo for ${source.name}", ex)
            Toast.makeText(context, "Couldn’t copy the MediaInfo report.", Toast.LENGTH_LONG).show()
        }
    }
    val scope = rememberCoroutineScope()
    val sections = mediaInfoSections(source, utc)
    var copied by remember(source, utc) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                SelectionContainer { Text("MediaInfo") }
            }
        },
        text = {
            Column {
                DisplayTimeZonePicker(utc, selectUtc)
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    SelectionContainer(Modifier.weight(1f, fill = false)) {
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            sections.forEachIndexed { index, (title, fields) ->
                                if (index != 0) HorizontalDivider(color = Line)
                                Text(title, color = if (index == 0) Paper else Lilac,
                                    style = if (index == 0) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge)
                                fields.forEach { (label, value) -> InfoLine(label, value) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
        dismissButton = {
            TextButton(onClick = {
                val report = buildString {
                    appendLine("MediaInfo")
                    for ((title, fields) in sections) {
                        appendLine()
                        appendLine(title)
                        for ((label, value) in fields) appendLine("$label: $value")
                    }
                }.trimEnd()
                scope.launch {
                    copied = clipboard.copy(ClipEntry(ClipData.newPlainText("MediaInfo", report)))
                }
            }) { Text(if (copied) "Copied" else "Copy all") }
        },
    )
}

private class MediaInfoClipboard(
    private val delegate: Clipboard,
    private val onFailure: (RuntimeException) -> Unit,
) : Clipboard by delegate {
    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        copy(clipEntry)
    }

    suspend fun copy(entry: ClipEntry?): Boolean = try {
        delegate.setClipEntry(entry)
        true
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: RuntimeException) {
        onFailure(ex)
        false
    }
}

private data class MediaInfoSection(val title: String, val fields: List<Pair<String, String>>) {
    constructor(title: String, vararg fields: Pair<String, String?>) : this(title,
        fields.mapNotNull { (label, value) -> value?.takeIf { it.isNotBlank() }?.let { label to it } })
}

private fun mediaInfoSections(source: SourceVideo, utc: Boolean): List<MediaInfoSection> {
    val info = source.info
    val modified = source.modified?.let { displayTimestamp(it, utc) } ?: "Unavailable"
    return buildList {
        add(MediaInfoSection(source.name,
            "Modified time" to modified,
            "Container" to (info.longFormat?.takeUnless { it == "unknown" } ?: info.format),
            "Duration" to source.durationMillis?.let(::exactTimestamp),
            "Size" to info.size?.toLongOrNull()?.takeIf { it >= 0 }?.let(::displayMediaSize),
            "Bit rate" to info.bitrate?.toLongOrNull()?.let { "${it / 1000} kb/s" },
        ))
        info.streams.orEmpty().forEach { add(streamInfo(it, utc)) }
        val tags = textTags(TagContainer.MP3, info.tags)
        if (tags.isNotEmpty()) add(MediaInfoSection("Tags", tags.map { (key, value) -> key to displayTaggedTime(key, value, utc) }))
    }
}

internal fun displayMediaSize(bytes: Long): String {
    val number = NumberFormat.getNumberInstance(Locale.US)
    val exact = "${number.format(bytes)} bytes"
    if (bytes < 1_000L) return exact
    val units = listOf("kB", "MB", "GB", "TB", "PB", "EB")
    var amount = bytes / 1_000.0
    var unit = 0
    while (amount >= 1_000.0 && unit < units.lastIndex) {
        amount /= 1_000.0
        unit++
    }
    number.maximumFractionDigits = 1
    return "${number.format(amount)} ${units[unit]} ($exact)"
}

private fun streamInfo(stream: StreamInformation, utc: Boolean): MediaInfoSection {
    val kind = if (stream.isAttachedPicture) "Cover art" else stream.type?.replaceFirstChar { it.uppercaseChar() }.orEmpty()
    val dimensions = if (stream.width != null && stream.height != null) "${stream.width} × ${stream.height}" else null
    val title = if (stream.type == "audio") audioTrackTitle(stream.tags) else stream.tags?.optString("title")
    val section = MediaInfoSection("Stream ${stream.index ?: 0}  ·  $kind",
        "Codec" to (stream.codecLong?.takeUnless { it == "unknown" } ?: stream.codec),
        "Dimensions" to dimensions,
        "Frame rate" to stream.averageFrameRate?.takeUnless { it == "0/0" },
        "Sample rate" to stream.sampleRate?.let { "$it Hz" },
        "Channels" to (stream.channelLayout ?: stream.allProperties?.optString("channels")),
        "Language" to stream.tags?.optString("language"),
        "Title" to title,
    )
    val dates = textTags(TagContainer.MP3, stream.tags).filterKeys(::isTimestampTag)
    return section.copy(fields = section.fields + dates.map { (key, value) -> key to displayTaggedTime(key, value, utc) })
}

@Composable
private fun InfoLine(label: String, value: String) {
    Column {
        Text(label, color = Muted, style = MaterialTheme.typography.labelMedium)
        Text(value, color = Paper, style = MaterialTheme.typography.bodyMedium)
    }
}
