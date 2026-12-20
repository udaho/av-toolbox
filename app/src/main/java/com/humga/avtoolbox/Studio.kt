package com.humga.avtoolbox

import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

private val CardShape = RoundedCornerShape(19.dp)
private enum class StudioPage { EXTRACT, METADATA, SETTINGS, APPEND, ABOUT }

@Composable
internal fun Studio(
    model: StudioModel,
    metadata: MetadataModel,
    append: AppendModel,
    chooseVideo: () -> Unit,
    chooseAudio: () -> Unit,
    chooseAppendFiles: (AppendKind) -> Unit,
    chooseAppendDestination: (TagDestination) -> Unit,
    chooseAudioDestination: (TagDestination) -> Unit,
    chooseVideoDestination: (TagDestination) -> Unit,
    chooseArtwork: () -> Unit,
    chooseFolder: (Boolean) -> Unit,
    chooseTagFile: () -> Unit,
    chooseTagDestination: (TagDestination) -> Unit,
    openOutput: (AudioOutput) -> Unit,
    shareOutputs: (List<AudioOutput>) -> Unit,
    openTagged: (MetadataSource) -> Unit,
    shareTagged: (MetadataSource) -> Unit,
) {
    val state = model.state
    var page by rememberSaveable { mutableStateOf(StudioPage.EXTRACT) }
    var aboutFrom by rememberSaveable { mutableStateOf(StudioPage.EXTRACT) }
    var pendingTagFile by rememberSaveable { mutableStateOf<Uri?>(null) }
    var closeFile by rememberSaveable { mutableStateOf(false) }
    var mediaInfo by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(model.externalMedia, state.busy) {
        if (model.externalMedia != null && !state.busy) {
            page = StudioPage.EXTRACT
            closeFile = false
            mediaInfo = false
            pendingTagFile = null
            scroll.scrollTo(0)
            model.openExternalMedia()
        }
    }
    val goBack = { page = if (page == StudioPage.ABOUT) aboutFrom else StudioPage.EXTRACT }
    val currentUri = state.source?.uri
    fun openTagEditor(uri: Uri?) {
        if (uri == null || uri == metadata.state.source?.uri) {
            page = StudioPage.METADATA
        } else if (!metadata.state.busy) {
            if (metadata.state.dirty) {
                pendingTagFile = uri
            } else {
                metadata.open(uri)
                page = StudioPage.METADATA
            }
        }
    }
    BackHandler(enabled = page != StudioPage.EXTRACT || state.source != null) {
        if (page != StudioPage.EXTRACT) goBack()
        else if (!state.busy) closeFile = true
    }

    Box(Modifier.fillMaxSize().background(Ink).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 620.dp).fillMaxSize()) {
            StudioBar(
                page,
                tagsEnabled = !state.busy &&
                    (!metadata.state.busy || currentUri == null || currentUri == metadata.state.source?.uri),
                openTags = { openTagEditor(currentUri) },
                openSettings = { page = StudioPage.SETTINGS },
                openAbout = {
                    aboutFrom = page
                    page = StudioPage.ABOUT
                },
                goBack = goBack,
            )
            if (page == StudioPage.SETTINGS) {
                StudioSettings(model, chooseFolder = { chooseFolder(false) })
            } else if (page == StudioPage.ABOUT) {
                StudioAbout(state.utc, model::setUtc)
            } else if (page == StudioPage.METADATA) {
                MetadataEditor(metadata, chooseTagFile, chooseTagDestination, chooseArtwork, openTagged, shareTagged)
            } else if (page == StudioPage.APPEND) {
                AppendScreen(append, chooseAppendFiles, chooseAppendDestination, openOutput, shareOutputs)
            } else {
                val source = state.source
                LaunchedEffect(state.result, state.editedVideo, source) {
                    if (state.result != null || state.editedVideo != null) {
                        snapshotFlow { scroll.maxValue }.first { it != Int.MAX_VALUE }
                        scroll.animateScrollTo(scroll.maxValue)
                    }
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(19.dp),
                ) {
                    if (source == null) {
                        ImportVideo(state.reading, chooseVideo, chooseAudio, openAppend = { page = StudioPage.APPEND })
                        state.error?.let { ErrorCard(it, model::clearError) }
                    } else {
                        SourceHeader(source, state.reading, !state.busy,
                            if (source.hasVideo) chooseVideo else chooseAudio, showInfo = { mediaInfo = true })
                        state.error?.let { ErrorCard(it, model::clearError) }
                        key(source.uri) {
                            VideoPreview(source, state.busy, state.edit, model::updateEdit, model::previewDuration)
                            if (state.hasVideoEdits) {
                                EncodingCard("Video encoding") {
                                    VideoEditEncodingFields(state.videoEncoding, model.videoEncoders,
                                        source.tracks.isNotEmpty(), !state.busy, model::setVideoEncoding)
                                }
                            }
                            if (source.hasVideo || source.tracks.size > 1) TrackList(source, state, model::toggle, model::toggleAll)
                            if (source.tracks.isNotEmpty()) {
                                if (source.hasVideo) OutputOptions(state, model::setFormat, openSettings = { page = StudioPage.SETTINGS })
                                else AudioFormatPicker(state.format, !state.busy, model::setFormat)
                                EncodingCard("Audio encoding") {
                                    AudioEncodingFields(state.audioEncoding, state.format, !state.busy, change = model::setAudioEncoding)
                                }
                            }
                        }
                        state.result?.let { result ->
                            ResultCard(result, openOutput, shareOutputs, !metadata.state.busy) { output ->
                                openTagEditor(output.uri)
                            }
                        }
                        state.editedVideo?.let { output -> EditedVideoResult(output, openOutput, shareOutputs) }
                    }
                    Spacer(Modifier.height(4.dp))
                }
                if (source != null && (source.tracks.isNotEmpty() || state.hasVideoEdits)) {
                    ExportBar(
                        state,
                        start = {
                            if (!source.hasVideo) model.audioDestination()?.let(chooseAudioDestination)
                            else if (state.folder == null && Build.VERSION.SDK_INT < 29) chooseFolder(true)
                            else model.startExport()
                        },
                        saveVideo = { model.videoDestination()?.let(chooseVideoDestination) },
                        cancel = model::cancelExport,
                    )
                }
            }
        }
    }
    if (closeFile && state.source != null) {
        AlertDialog(
            onDismissRequest = { closeFile = false },
            title = { Text("Close this file?") },
            confirmButton = { TextButton(onClick = {
                closeFile = false
                model.closeFile()
            }) { Text("Yes") } },
            dismissButton = { TextButton(onClick = { closeFile = false }) { Text("Cancel") } },
        )
    }
    if (mediaInfo) state.source?.let { source ->
        MediaInfoDialog(source, state.utc, model::setUtc) { mediaInfo = false }
    }
    pendingTagFile?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingTagFile = null },
            title = { Text("Edit a different file?") },
            text = { Text("Your unsaved tag edits will be discarded when the other file loads.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingTagFile = null
                    page = StudioPage.METADATA
                    metadata.open(uri)
                }) { Text("Edit tags") }
            },
            dismissButton = { TextButton(onClick = { pendingTagFile = null }) { Text("Keep editing") } },
        )
    }
}

@Composable
private fun StudioBar(
    page: StudioPage,
    tagsEnabled: Boolean,
    openTags: () -> Unit,
    openSettings: () -> Unit,
    openAbout: () -> Unit,
    goBack: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp).height(61.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (page != StudioPage.EXTRACT) {
            IconButton(onClick = goBack) { Glyph(Mark.BACK, Paper, description = "Back") }
            val title = when (page) {
                StudioPage.SETTINGS -> "Settings"
                StudioPage.METADATA -> "Metadata"
                StudioPage.APPEND -> "Append files"
                StudioPage.ABOUT -> "About"
                StudioPage.EXTRACT -> "AVToolbox"
            }
            Text(title, color = Paper, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            if (page == StudioPage.SETTINGS) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = openAbout) { Text("About") }
            }
        } else {
            val tile = RoundedCornerShape(11.dp)
            IconButton(onClick = openAbout, modifier = Modifier.size(48.dp)) {
                Image(
                    painter = painterResource(R.drawable.avtoolbox_channel_foreground),
                    contentDescription = "About AVToolbox",
                    modifier = Modifier.size(35.dp).background(Panel, tile).border(1.dp, Line, tile),
                )
            }
            Text("AVToolbox", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = openTags, enabled = tagsEnabled, contentPadding = PaddingValues(horizontal = 7.dp)) {
                Text("Edit tags", style = MaterialTheme.typography.labelMedium)
            }
            IconButton(onClick = openSettings) {
                Box(Modifier.size(38.dp).border(1.dp, Line, CircleShape), contentAlignment = Alignment.Center) {
                    Glyph(Mark.SETTINGS, Lilac, 18.dp, "Settings")
                }
            }
        }
    }
}

@Composable
private fun ImportVideo(reading: Boolean, chooseVideo: () -> Unit, chooseAudio: () -> Unit, openAppend: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(17.dp)) {
        Spacer(Modifier.height(2.dp))
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("Extract audio\nfrom video.", color = Paper, style = MaterialTheme.typography.displaySmall,
                modifier = Modifier.semantics { heading() })
            Text("Preview the video, pick the tracks you want, and save each as a separate audio file.",
                color = Muted, style = MaterialTheme.typography.bodyLarge)
        }
        AudioArtwork()
        StudioButton(
            label = if (reading) "Reading file…" else "Choose video",
            mark = Mark.FOLDER,
            enabled = !reading,
            working = reading,
            onClick = chooseVideo,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton(onClick = chooseAudio, enabled = !reading) { Text("Choose audio") }
            TextButton(onClick = openAppend, enabled = !reading) { Text("Append files") }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(Mark.LOCK, Muted, 15.dp)
            Text("Processed on your device", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun AudioArtwork() {
    val shape = RoundedCornerShape(24.dp)
    Canvas(Modifier.fillMaxWidth().height(173.dp).clip(shape).border(1.dp, Line, shape)) {
        val w = size.width
        val h = size.height
        val unit = minOf(w / 300f, h / 165f)
        val floor = h * 0.54f
        val center = Offset(w * 0.62f, floor)
        drawRect(Brush.linearGradient(listOf(Color(0xFF241F36), Color(0xFF302446), Color(0xFF201B2E))))
        drawCircle(
            Brush.radialGradient(listOf(Color(0xFF493A62), Color.Transparent), center, h * 0.85f),
            radius = h * 0.85f,
            center = center,
        )
        for (column in 1..20) {
            for (row in 1..10) {
                drawCircle(Lilac.copy(alpha = 0.16f), 0.85f * unit, Offset(w * column / 21f, h * row / 11f))
            }
        }
        for (step in 1..4) {
            drawCircle(Lilac.copy(alpha = 0.11f), (24f + 17 * step) * unit, center, style = Stroke(unit))
        }
        drawLine(Lilac.copy(alpha = 0.2f), Offset(w * 0.07f, floor), Offset(w * 0.93f, floor), unit)

        val videoLeft = w * 0.10f
        val videoWidth = 104f * unit
        val videoHeight = 72f * unit
        val corner = CornerRadius(13f * unit)
        val videoTop = floor - videoHeight * 0.5f
        drawRoundRect(Color(0xFF3B2F51), Offset(videoLeft + 8 * unit, videoTop - 9 * unit), Size(videoWidth, videoHeight), corner)
        drawRoundRect(Lilac.copy(alpha = 0.33f), Offset(videoLeft + 8 * unit, videoTop - 9 * unit),
            Size(videoWidth, videoHeight), corner, style = Stroke(unit))
        drawRoundRect(Color(0xFF282137), Offset(videoLeft, videoTop), Size(videoWidth, videoHeight), corner)
        drawRoundRect(Lilac.copy(alpha = 0.68f), Offset(videoLeft, videoTop), Size(videoWidth, videoHeight), corner, style = Stroke(unit))
        val videoCenter = Offset(videoLeft + videoWidth / 2, floor)
        drawCircle(Lilac.copy(alpha = 0.14f), 19f * unit, videoCenter)
        val triangle = Path().apply {
            moveTo(videoCenter.x - 4f * unit, floor - 8f * unit)
            lineTo(videoCenter.x + 9f * unit, floor)
            lineTo(videoCenter.x - 4f * unit, floor + 8f * unit)
            close()
        }
        drawPath(triangle, Lilac)

        val heights = listOf(11, 22, 16, 32, 57, 42, 22, 65, 88, 56, 31, 46, 29, 19, 10)
        val left = maxOf(videoLeft + videoWidth + 13f * unit, w * 0.47f)
        val right = w * 0.92f
        val cell = (right - left) / (heights.size - 1)
        heights.forEachIndexed { index, value ->
            val x = left + index * cell
            val half = value * unit / 2f
            val color = if (index in 3..11) Lime else Color(0xFFA8B763)
            drawLine(color.copy(alpha = 0.15f), Offset(x, floor - half), Offset(x, floor + half),
                8f * unit, StrokeCap.Round)
            drawLine(color, Offset(x, floor - half), Offset(x, floor + half), 3f * unit, StrokeCap.Round)
        }
    }
}

@Composable
private fun SourceHeader(source: SourceVideo, reading: Boolean, enabled: Boolean, chooseVideo: () -> Unit, showInfo: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(43.dp).background(Raised, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
                Glyph(if (source.hasVideo) Mark.VIDEO else Mark.WAVE, Lilac)
            }
            Column(Modifier.weight(1f)) {
                Text(source.name, color = Paper, style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                val details = listOfNotNull(
                    source.durationMillis?.let(::playbackTime),
                    if (source.tracks.size == 1) "1 audio track" else "${source.tracks.size} audio tracks",
                )
                Text(details.joinToString("  ·  "), color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = showInfo) { Text("MediaInfo") }
            TextButton(enabled = enabled, onClick = chooseVideo) {
                Glyph(Mark.FOLDER, if (enabled) Lilac else Muted, 17.dp)
                Spacer(Modifier.width(7.dp))
                val label = when {
                    reading -> "Reading file…"
                    source.hasVideo -> "Change video"
                    else -> "Change audio"
                }
                Text(label)
            }
        }
    }
}

@Composable
private fun TrackList(
    source: SourceVideo,
    state: StudioState,
    toggle: (AudioTrack) -> Unit,
    toggleAll: () -> Unit,
) {
    val group = if (source.hasVideo) Modifier else Modifier.selectableGroup()
    Column(group, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Audio tracks", Modifier.weight(1f).semantics { heading() }, color = Paper,
                style = MaterialTheme.typography.titleLarge)
            if (source.hasVideo && source.tracks.size > 1) {
                val allSelected = state.selected.size == source.tracks.size
                TextButton(enabled = !state.busy, onClick = toggleAll) {
                    Text(if (allSelected) "Deselect all" else "Select all")
                }
            }
        }
        if (source.tracks.isEmpty()) {
            Text("This video has no audio tracks to export.",
                Modifier.card().padding(15.dp).fillMaxWidth(), color = Muted, style = MaterialTheme.typography.bodyMedium)
        }
        source.tracks.forEach { track ->
            val selected = track.index in state.selected
            val background = if (selected) Raised else Panel
            val outline = if (selected) Lilac.copy(alpha = 0.46f) else Line
            val selection = if (source.hasVideo) {
                Modifier.toggleable(selected, enabled = !state.busy, role = Role.Checkbox) { toggle(track) }
            } else {
                Modifier.selectable(selected, enabled = !state.busy, role = Role.RadioButton) { toggle(track) }
            }
            Row(
                Modifier.fillMaxWidth().clip(CardShape).background(background).border(1.dp, outline, CardShape)
                    .then(selection)
                    .heightIn(min = 60.dp).padding(horizontal = 13.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(34.dp).background(Ink.copy(alpha = 0.7f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center) { Glyph(Mark.WAVE, Lilac, 18.dp) }
                Column(Modifier.weight(1f)) {
                    val label = if (track.label == "Track ${track.number}") track.label else "${track.number} · ${track.label}"
                    Text(label, color = Paper, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (track.details.isNotEmpty()) {
                        Text(track.details, color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Box(
                    Modifier.size(21.dp).background(if (selected) Lime else Color.Transparent, RoundedCornerShape(6.dp))
                        .border(1.dp, if (selected) Lime else Muted, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) Glyph(Mark.CHECK, Ink, 16.dp)
                }
            }
        }
    }
}

@Composable
private fun OutputOptions(state: StudioState, chooseFormat: (AudioFormat) -> Unit, openSettings: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Output format", Modifier.semantics { heading() }, color = Paper, style = MaterialTheme.typography.titleLarge)
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            videoAudioFormats.forEach { format ->
                val active = state.format == format
                val shape = RoundedCornerShape(13.dp)
                Box(
                    Modifier.weight(1f).clip(shape).background(if (active) Lime else Panel)
                        .border(1.dp, if (active) Lime else Line, shape)
                        .selectable(active, enabled = !state.busy, role = Role.RadioButton) { chooseFormat(format) }
                        .defaultMinSize(minHeight = 48.dp).padding(horizontal = 3.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(format.label, color = if (active) Ink else Paper, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        val source = state.source
        val firstTrack = source?.tracks?.firstOrNull { it.index in state.selected }
        val previewName = if (source != null && firstTrack != null) {
            exportName(state.filenameTemplate, source.name, firstTrack.number, firstTrack.language, state.format.extension)
        } else null
        Row(
            Modifier.fillMaxWidth().card().clickable(enabled = !state.busy, onClickLabel = "Edit export settings", onClick = openSettings)
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Glyph(Mark.FOLDER, Lilac, 20.dp)
            Column(Modifier.weight(1f)) {
                Text(state.folderName, color = Paper, style = MaterialTheme.typography.labelLarge)
                if (previewName != null) {
                    Text(previewName, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Glyph(Mark.SETTINGS, Lilac, 17.dp)
        }
    }
}

@Composable
private fun ExportBar(state: StudioState, start: () -> Unit, saveVideo: () -> Unit, cancel: () -> Unit) {
    val progress = state.progress
    HorizontalDivider(color = Line)
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 8.dp)) {
        if (progress == null) {
            val count = state.selected.size
            val canSave = !state.busy && state.edit?.kept?.isEmpty() != true
            if (state.hasVideoEdits) {
                StudioButton("Save edited video as", Mark.DOWNLOAD, enabled = canSave, onClick = saveVideo)
                if (state.source?.tracks?.isNotEmpty() == true) {
                    val audioLabel = when (count) {
                        0 -> "Select audio tracks to export"
                        1 -> "Export 1 audio track"
                        else -> "Export $count audio tracks"
                    }
                    TextButton(onClick = start, enabled = count > 0 && canSave, modifier = Modifier.fillMaxWidth()) {
                        Text(audioLabel)
                    }
                }
            } else {
                val label = when {
                    count == 0 -> "Select tracks to export"
                    state.source?.hasVideo == false -> "Save As"
                    count == 1 -> "Export 1 track"
                    else -> "Export $count tracks"
                }
                StudioButton(label, Mark.DOWNLOAD, enabled = count > 0 && canSave, onClick = start)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                    val label = when {
                        progress.cancelling -> "Cancelling…"
                        progress.trackNumber == null -> "Saving edited video…"
                        else -> "Exporting track ${progress.trackNumber}"
                    }
                    Text(label, color = Paper, style = MaterialTheme.typography.titleMedium)
                    if (progress.trackNumber != null) {
                        Text("${progress.completed} of ${progress.total} processed", color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                TextButton(enabled = !progress.cancelling, onClick = cancel) { Text("Cancel") }
            }
            if (progress.fraction == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lime, trackColor = Raised)
            } else {
                LinearProgressIndicator(
                    progress = { (progress.completed + progress.fraction) / progress.total },
                    modifier = Modifier.fillMaxWidth(),
                    color = Lime,
                    trackColor = Raised,
                )
            }
        }
    }
}

@Composable
private fun EditedVideoResult(output: AudioOutput, open: (AudioOutput) -> Unit, share: (List<AudioOutput>) -> Unit) {
    Column(Modifier.fillMaxWidth().card().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(Mark.CHECK, Lime)
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text("Edited video saved", Modifier.semantics { heading() }, color = Paper,
                    style = MaterialTheme.typography.titleMedium)
                Text(output.name, color = Muted, style = MaterialTheme.typography.bodyMedium)
            }
            IconButton(onClick = { share(listOf(output)) }) {
                Glyph(Mark.SHARE, Lime, description = "Share edited video")
            }
        }
        if (!output.modifiedPreserved) {
            Text("The provider couldn’t preserve the modified date.", color = Muted,
                style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = { open(output) }) { Text("Open video") }
    }
}

@Composable
private fun ResultCard(
    result: ExportResult,
    open: (AudioOutput) -> Unit,
    share: (List<AudioOutput>) -> Unit,
    editEnabled: Boolean,
    editTags: (AudioOutput) -> Unit,
) {
    val title = when {
        result.cancelled -> "Export cancelled"
        result.outputs.isEmpty() -> "Export failed"
        result.outputs.size == 1 -> "1 audio file saved"
        else -> "${result.outputs.size} audio files saved"
    }
    Column(Modifier.fillMaxWidth().card().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (result.outputs.isNotEmpty()) Glyph(Mark.CHECK, Lime)
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(title, Modifier.semantics { heading() }, color = if (result.outputs.isNotEmpty()) Paper else Warning,
                    style = MaterialTheme.typography.titleMedium)
                if (result.outputs.isNotEmpty()) Text(result.folder, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            if (result.outputs.isNotEmpty()) {
                IconButton(onClick = { share(result.outputs) }) {
                    Glyph(Mark.SHARE, Lime, description = "Share exported audio")
                }
            }
        }
        if (result.failed.isNotEmpty()) {
            val tracks = result.failed.joinToString()
            Text("Couldn’t save audio for track ${if (result.failed.size == 1) tracks else "numbers $tracks"}.",
                color = Warning, style = MaterialTheme.typography.bodyMedium)
        }
        if (result.outputs.any { !it.modifiedPreserved }) {
            Text("The provider couldn’t preserve the modified date on every output.", color = Muted,
                style = MaterialTheme.typography.bodySmall)
        }
        result.outputs.forEach { output ->
            HorizontalDivider(color = Line)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClickLabel = "Open audio file") { open(output) }
                        .heightIn(min = 48.dp).padding(horizontal = 5.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(Mark.FILE, Lilac, 17.dp)
                    Text(output.name, Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Glyph(Mark.PLAY, Muted, 14.dp)
                }
                TextButton(
                    enabled = editEnabled,
                    onClick = { editTags(output) },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.semantics { contentDescription = "Edit tags for ${output.name}" },
                ) { Text("Edit tags", style = MaterialTheme.typography.labelMedium) }
            }
        }
    }
}

@Composable
internal fun ErrorCard(message: String, dismiss: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().card().padding(start = 13.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = Warning, style = MaterialTheme.typography.bodyMedium)
        IconButton(onClick = dismiss) { Glyph(Mark.CLOSE, Warning, description = "Dismiss message") }
    }
}

@Composable
internal fun StudioButton(
    label: String,
    mark: Mark,
    enabled: Boolean,
    working: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 53.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Ink,
            disabledContainerColor = Raised, disabledContentColor = Muted),
    ) {
        if (working) CircularProgressIndicator(Modifier.size(18.dp), color = Lilac, strokeWidth = 2.dp)
        else Glyph(mark, if (enabled) Ink else Muted, 18.dp)
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold))
    }
}

internal fun Modifier.card(): Modifier = clip(CardShape).background(Panel).border(1.dp, Line, CardShape)
