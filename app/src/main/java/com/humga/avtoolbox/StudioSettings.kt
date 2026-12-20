package com.humga.avtoolbox

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun StudioSettings(model: StudioModel, chooseFolder: () -> Unit) {
    val state = model.state
    var editTemplate by rememberSaveable { mutableStateOf(false) }
    val demo = state.source
    val demoTrack = demo?.tracks?.firstOrNull()
    val example = exportName(
        state.filenameTemplate, demo?.name ?: "Interview.mp4", demoTrack?.number ?: 1,
        demoTrack?.language ?: "eng", state.defaultFormat.extension,
    )
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        state.error?.let { ErrorCard(it, model::clearError) }
        SettingsHeading("Default output")
        Column(Modifier.fillMaxWidth().card().selectableGroup()) {
            videoAudioFormats.forEachIndexed { index, format ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 13.dp), color = Line)
                SettingChoice(format.label, format.description, state.defaultFormat == format, !state.busy) {
                    model.setDefaultFormat(format)
                }
            }
        }
        SettingsHeading("Default quality")
        Column(Modifier.fillMaxWidth().card().selectableGroup()) {
            AudioQuality.entries.forEachIndexed { index, quality ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 13.dp), color = Line)
                SettingChoice(quality.label, quality.details(state.defaultFormat), state.defaultQuality == quality, !state.busy) {
                    model.setDefaultQuality(quality)
                }
            }
        }
        SettingsHeading("File dates")
        Row(Modifier.fillMaxWidth().card().padding(13.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Preserve modified date", color = Paper, style = MaterialTheme.typography.titleMedium)
                Text("Use the source file’s date when saving or exporting.", color = Muted,
                    style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = state.preserveModified, onCheckedChange = model::setPreserveModified)
        }
        SettingsHeading("Export folder")
        Column(Modifier.fillMaxWidth().card().padding(horizontal = 13.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Glyph(Mark.FOLDER, Lilac)
                Text(state.folderName, Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium)
                TextButton(enabled = !state.busy, onClick = chooseFolder) { Text("Choose") }
            }
            Text("Android grants access to the folder you select.", color = Muted, style = MaterialTheme.typography.bodySmall)
            if (state.folder != null && Build.VERSION.SDK_INT >= 29) {
                TextButton(enabled = !state.busy, onClick = model::useDefaultFolder) { Text("Use $DEFAULT_FOLDER") }
            }
        }
        SettingsHeading("File naming")
        Column(Modifier.fillMaxWidth().card().padding(horizontal = 13.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Glyph(Mark.FILE, Lilac)
                Column(Modifier.weight(1f)) {
                    Text(state.filenameTemplate, color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                    Text(example, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
                TextButton(enabled = !state.busy, onClick = { editTemplate = true }) { Text("Edit") }
            }
        }
        Spacer(Modifier.height(5.dp))
    }
    if (editTemplate) {
        TemplateEditor(
            current = state.filenameTemplate,
            preview = { template ->
                exportName(template, demo?.name ?: "Interview.mp4", demoTrack?.number ?: 1,
                    demoTrack?.language ?: "eng", state.defaultFormat.extension)
            },
            save = {
                model.setFilenameTemplate(it)
                editTemplate = false
            },
            dismiss = { editTemplate = false },
        )
    }
}

@Composable
private fun SettingsHeading(title: String) {
    Text(title, Modifier.semantics { heading() }, color = Paper, style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun SettingChoice(
    label: String,
    details: String,
    selected: Boolean,
    enabled: Boolean,
    choose: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = choose)
            .heightIn(min = 55.dp).padding(horizontal = 13.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = Lime, unselectedColor = Muted),
        )
        Column {
            Text(label, color = Paper, style = MaterialTheme.typography.titleMedium)
            Text(details, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun TemplateEditor(
    current: String,
    preview: (String) -> String,
    save: (String) -> Unit,
    dismiss: () -> Unit,
) {
    var draft by rememberSaveable { mutableStateOf(current) }
    val unknownToken = filenameTokens.replace(draft, "").any { it == '{' || it == '}' }
    val valid = draft.isNotBlank() && !unknownToken
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("File name template") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.replace("\n", "").replace("\r", "").take(120) },
                    label = { Text("Template") },
                    singleLine = true,
                    isError = unknownToken,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
                Text(
                    if (unknownToken) "Use {video}, {track}, or {language} inside braces."
                    else "Use {video}, {track}, or {language} to insert details automatically.",
                    color = if (unknownToken) Warning else Muted,
                )
                if (valid) Text(preview(draft), color = Lilac, style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { draft = DEFAULT_TEMPLATE }) { Text("Reset template") }
            }
        },
        confirmButton = { Button(enabled = valid, onClick = { save(draft) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
