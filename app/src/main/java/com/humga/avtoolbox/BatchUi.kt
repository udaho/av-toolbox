package com.humga.avtoolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun PresetsDialog(
    presets: List<AudioPreset>,
    current: AudioProfile,
    apply: ((AudioPreset) -> Unit)?,
    save: (String) -> Unit,
    remove: (String) -> Unit,
    dismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    val normalized = name.trim()
    val replaces = presets.any { it.name.equals(normalized, ignoreCase = true) }
    val pending = presets.firstOrNull { it.id == removeId }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Audio presets") },
        text = {
            Column(Modifier.heightIn(max = 450.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(profileDetails(current), color = Muted, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { if (it.length <= 48) name = it }, label = { Text("Preset name") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                if (presets.isNotEmpty()) HorizontalDivider(color = Line)
                for (preset in presets) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(preset.name, color = Paper, style = MaterialTheme.typography.titleSmall)
                            Text(profileDetails(preset.profile), color = Muted, style = MaterialTheme.typography.bodySmall)
                        }
                        if (apply != null) TextButton(onClick = { apply(preset); dismiss() }) { Text("Apply") }
                        TextButton(onClick = { removeId = preset.id }) { Text("Delete") }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = normalized.isNotEmpty(), onClick = {
                save(normalized)
                name = ""
            }) { Text(if (replaces) "Replace preset" else "Save preset") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Done") } },
    )
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { removeId = null },
            title = { Text("Delete ${pending.name}?") },
            confirmButton = {
                Button(onClick = {
                    remove(pending.id)
                    removeId = null
                }) { Text("Delete preset") }
            },
            dismissButton = { TextButton(onClick = { removeId = null }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun BatchScreen(
    model: BatchModel,
    presets: List<AudioPreset>,
    defaultProfile: AudioProfile,
    preserveModified: Boolean,
    chooseVideos: () -> Unit,
    openSettings: () -> Unit,
    openHistory: () -> Unit,
) {
    val state = model.state
    val selected = presets.firstOrNull { it.id == state.presetId }
    val profile = selected?.profile ?: defaultProfile
    Column(Modifier.padding(horizontal = 20.dp)) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Column(Modifier.fillMaxWidth().card().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    MediaOption("Audio preset", selected, listOf(null) + presets, { it?.name ?: "Current defaults" }, !state.busy) {
                        model.selectPreset(it?.id)
                    }
                    Text(profileDetails(profile), color = Muted, style = MaterialTheme.typography.bodySmall)
                    Text(profile.location.template, color = Muted, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = openSettings, enabled = !state.busy) { Text("Export settings") }
                }
            }
            item {
                StudioButton("Add videos", Mark.FOLDER, !state.busy, working = state.loading, onClick = chooseVideos)
            }
            state.error?.let { message -> item { ErrorCard(message, model::clearError) } }
            items(state.sources, key = { it.uri.toString() }) { source ->
                Row(Modifier.fillMaxWidth().card().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(source.name, color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val count = source.tracks.size
                        Text(if (count == 1) "1 audio track" else "$count audio tracks", color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(enabled = !state.busy, onClick = { model.remove(source.uri) }) { Text("Remove") }
                }
            }
        }
        HorizontalDivider(color = Line)
        val count = state.sources.size
        StudioButton(if (count > 0) "Review $count ${if (count == 1) "video" else "videos"}" else "Review batch",
            Mark.DOWNLOAD, !state.busy && count > 0, onClick = { model.review(profile, preserveModified) })
    }
    state.review?.let { review ->
        ExportSummary(review.plan, model::dismissReview) { useCopy ->
            if (model.enqueue(useCopy)) openHistory()
        }
    }
}

private fun profileDetails(profile: AudioProfile): String {
    val effects = profile.encoding.effects.summary(joins = true)
    val destination = profile.location.folder?.name ?: if (android.os.Build.VERSION.SDK_INT >= 29) DEFAULT_FOLDER else "Choose a folder"
    return listOfNotNull(profile.format?.label ?: "Match source", profile.encoding.quality.label, destination, effects)
        .joinToString(" · ")
}
