package com.humga.avtoolbox

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private data class TagField(val key: String, val label: String, val multiline: Boolean = false)

private val primaryFields = listOf(
    TagField("title", "Title"),
    TagField("artist", "Artists"),
    TagField("album", "Album"),
    TagField("album_artist", "Album artist"),
    TagField("genre", "Genre"),
    TagField("date", "Year or date"),
)

private val additionalFields = listOf(
    TagField("track", "Track number"),
    TagField("disc", "Disc number"),
    TagField("composer", "Composer"),
    TagField("comment", "Comment", multiline = true),
    TagField("description", "Description", multiline = true),
    TagField("lyrics", "Lyrics", multiline = true),
    TagField("copyright", "Copyright"),
    TagField("grouping", "Grouping"),
    TagField("bpm", "BPM"),
    TagField("label", "Record label"),
)
private val knownFields = (primaryFields + additionalFields).map { it.key }.toSet()

@Composable
internal fun MetadataEditor(
    model: MetadataModel,
    chooseMedia: () -> Unit,
    chooseDestination: (TagDestination) -> Unit,
    chooseArtwork: () -> Unit,
    openSaved: (MetadataSource) -> Unit,
    shareSaved: (MetadataSource) -> Unit,
) {
    val state = model.state
    val source = state.source
    val focus = LocalFocusManager.current
    val scroll = rememberScrollState()
    var more by rememberSaveable(source?.uri?.toString()) { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var confirmChange by rememberSaveable { mutableStateOf(false) }
    val dirty = state.dirty
    LaunchedEffect(source?.uri, state.error) { scroll.scrollTo(0) }

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            state.error?.let { ErrorCard(it, model::clearError) }
            if (state.loading) {
                Text("Reading tags…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = Muted, style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lime, trackColor = Raised)
            }
            val recovery = state.recovery
            if (recovery != null) {
                RecoveryCard(recovery, !state.busy, model::restoreOriginal, chooseMedia)
            } else if (source == null) {
                EmptyTagEditor(state.loading, chooseMedia)
            } else {
                state.saved?.let { SavedTags(it, openSaved, shareSaved) }
                MetadataHeader(source, !state.busy, change = {
                    focus.clearFocus()
                    if (dirty) confirmChange = true else chooseMedia()
                })
                ArtworkCard(state, choose = {
                    focus.clearFocus()
                    chooseArtwork()
                }, remove = model::removeArtwork)
                if (source.scopes.size > 1) {
                    TagScopePicker(source.scopes, state.selectedScope, !state.busy, model::chooseScope)
                }
                key(state.selectedScope, source.uri) {
                    val tags = state.currentTags
                    var visibleTags by rememberSaveable { mutableStateOf(ArrayList(tags.filterValues { it.isNotBlank() }.keys)) }
                    val saved = state.saved
                    LaunchedEffect(saved) {
                        if (saved?.source?.uri == source.uri) {
                            visibleTags = ArrayList(source.scopes.getOrNull(state.selectedScope)?.tags.orEmpty()
                                .filterValues { it.isNotBlank() }.keys)
                        }
                    }
                    val optional = additionalFields.filter { field ->
                        source.container != TagContainer.OGG || field.key != "description"
                    } + tags.keys.filter { it !in knownFields }.sorted().map { TagField(it, it, multiline = true) }
                    val shown = primaryFields.filter { it.key in visibleTags } +
                        optional.filter { it.key in visibleTags } + primaryFields.filterNot { it.key in visibleTags }
                    shown.forEach { field ->
                        key(field.key) {
                            TagInput(field, tags[field.key].orEmpty(), !state.busy) { model.edit(field.key, it) }
                        }
                    }
                    TextButton(enabled = !state.busy, onClick = {
                        if (more) {
                            focus.clearFocus()
                            visibleTags = ArrayList(tags.filterValues { it.isNotBlank() }.keys)
                        }
                        more = !more
                    }) {
                        Glyph(Mark.CHEVRON, Lime, 16.dp)
                        Text(if (more) "Hide more tags" else "More tags", Modifier.padding(start = 8.dp))
                    }
                    if (more) {
                        optional.filterNot { it.key in visibleTags }.forEach { field ->
                            key(field.key) {
                                TagInput(field, tags[field.key].orEmpty(), !state.busy) { model.edit(field.key, it) }
                            }
                        }
                        TextButton(enabled = !state.busy, onClick = { adding = true }) { Text("Add custom tag") }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
        if (source != null && state.recovery == null) {
            MetadataFooter(state, dirty, model::cancelSave,
                saveOriginal = {
                    focus.clearFocus()
                    model.saveOriginal()
                },
                saveCopy = {
                    focus.clearFocus()
                    model.chooseDestination()?.let(chooseDestination)
                },
            )
        }
    }
    if (confirmChange) {
        AlertDialog(
            onDismissRequest = { confirmChange = false },
            title = { Text("Choose another file?") },
            text = { Text("Your unsaved tag edits will be discarded when another file loads.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmChange = false
                    chooseMedia()
                }) { Text("Choose file") }
            },
            dismissButton = { TextButton(onClick = { confirmChange = false }) { Text("Keep editing") } },
        )
    }
    if (adding && source != null) {
        AddCustomTag(source.container, state.currentTags.keys, dismiss = { adding = false }) { name, value ->
            model.edit(name, value)
            adding = false
        }
    }
}

@Composable
private fun ArtworkCard(state: MetadataState, choose: () -> Unit, remove: () -> Unit) {
    val source = state.source ?: return
    val image = state.preview
    Row(
        Modifier.fillMaxWidth().card().padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(72.dp).clip(RoundedCornerShape(10.dp)).background(Raised),
            contentAlignment = Alignment.Center,
        ) {
            if (image == null) {
                Glyph(Mark.WAVE, Muted)
            } else {
                Image(image.asImageBitmap(), "Cover artwork", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Cover artwork", style = MaterialTheme.typography.titleSmall)
            if (source.canEditCover) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !state.busy, onClick = choose) {
                        Text(if (state.hasCover) "Replace artwork" else "Add artwork")
                    }
                    if (state.hasCover) TextButton(enabled = !state.busy, onClick = remove) { Text("Remove") }
                }
            } else {
                Text("Artwork editing is unavailable for this format.", color = Muted,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun RecoveryCard(recovery: TagRecovery, enabled: Boolean, restore: () -> Unit, chooseMedia: () -> Unit) {
    Column(Modifier.fillMaxWidth().card().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Restore original?", color = Paper, style = MaterialTheme.typography.titleLarge)
        Text("A save was interrupted. Restoring the backup replaces the current contents of ${recovery.name}.",
            color = Muted, style = MaterialTheme.typography.bodyMedium)
        StudioButton("Restore original", Mark.REPLAY, enabled = enabled, onClick = restore)
        TextButton(onClick = chooseMedia, enabled = enabled) { Text("Choose another file") }
    }
}

@Composable
private fun EmptyTagEditor(loading: Boolean, chooseMedia: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().card().padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(44.dp).background(Raised, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
            Glyph(Mark.FILE, Lilac, 22.dp)
        }
        Text("Edit media tags", Modifier.semantics { heading() }, color = Paper, style = MaterialTheme.typography.headlineSmall)
        Text("Choose an MP3, Ogg, or video file to edit its title, artists, album, and other tags.",
            color = Muted, style = MaterialTheme.typography.bodyLarge)
        StudioButton("Choose media file", Mark.FOLDER, enabled = !loading, onClick = chooseMedia)
    }
}

@Composable
private fun MetadataHeader(source: MetadataSource, enabled: Boolean, change: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().card().padding(start = 12.dp, end = 5.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Glyph(Mark.FILE, Lilac)
        Column(Modifier.weight(1f)) {
            Text(source.name, color = Paper, style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(source.container.label, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        TextButton(enabled = enabled, onClick = change) { Text("Change file") }
    }
}

@Composable
private fun TagScopePicker(scopes: List<TagScope>, selected: Int, enabled: Boolean, choose: (Int) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Tag track", Modifier.weight(1f), color = Muted, style = MaterialTheme.typography.labelLarge)
        Box {
            TextButton(enabled = enabled, onClick = { expanded = true }) {
                Text(scopes[selected].label)
                Glyph(Mark.CHEVRON, Lilac, 16.dp)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                scopes.forEachIndexed { index, scope ->
                    DropdownMenuItem(
                        text = { Text(scope.label) },
                        trailingIcon = { if (index == selected) Glyph(Mark.CHECK, Lime, 17.dp) },
                        onClick = {
                            choose(index)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TagInput(field: TagField, value: String, enabled: Boolean, edit: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = edit,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        label = { Text(field.label) },
        singleLine = !field.multiline,
        maxLines = if (field.multiline) 4 else 1,
    )
}

@Composable
private fun AddCustomTag(
    container: TagContainer,
    existing: Set<String>,
    dismiss: () -> Unit,
    add: (String, String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var value by rememberSaveable { mutableStateOf("") }
    val key = metadataKey(name, container)
    val issue = when {
        name.isBlank() -> null
        !validTagName(key) -> "Use a tag name without an equals sign or control characters."
        key in knownFields || key in existing -> "This tag already has a field."
        !editableTag(key) -> "This tag is managed by the media format."
        else -> null
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Add custom tag") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Tag name") }, singleLine = true, isError = issue != null)
                if (issue != null) Text(issue, color = Warning, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value, { value = it }, label = { Text("Tag value") }, maxLines = 3)
            }
        },
        confirmButton = {
            Button(enabled = key.isNotBlank() && issue == null && value.isNotBlank(), onClick = { add(key, value) }) {
                Text("Add")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SavedTags(saved: SavedMetadata, open: (MetadataSource) -> Unit, share: (MetadataSource) -> Unit) {
    Column(Modifier.fillMaxWidth().card().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(Mark.CHECK, Lime)
            Text(if (saved.original) "Tags saved to original" else "Tagged copy saved",
                color = Paper, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(saved.source.name, Modifier.weight(1f), color = Muted, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { open(saved.source) }) { Text("Open") }
            IconButton(onClick = { share(saved.source) }) { Glyph(Mark.SHARE, Lime, description = "Share tagged file") }
        }
        if (!saved.source.modifiedPreserved) {
            Text("The provider couldn’t preserve the modified date.", color = Muted,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MetadataFooter(
    state: MetadataState,
    dirty: Boolean,
    cancel: () -> Unit,
    saveOriginal: () -> Unit,
    saveCopy: () -> Unit,
) {
    HorizontalDivider(color = Line)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        val progress = state.saving
        if (progress == null) {
            val canWrite = state.source?.canWriteOriginal == true
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = saveOriginal,
                    enabled = canWrite && dirty && !state.busy,
                    modifier = Modifier.weight(1f).heightIn(min = 49.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text("Save original") }
                OutlinedButton(
                    onClick = saveCopy,
                    enabled = dirty && !state.busy,
                    modifier = Modifier.weight(1.25f).heightIn(min = 49.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text("Save tagged copy") }
            }
            if (dirty) {
                val hint = if (canWrite) "Clear a field to remove its tag." else "Android gave this file read-only access."
                Text(hint, color = Muted, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp).align(Alignment.CenterHorizontally))
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        progress.committing -> "Writing original…"
                        progress.cancelling -> "Cancelling…"
                        else -> "Preparing tags…"
                    },
                    Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!progress.committing) TextButton(enabled = !progress.cancelling, onClick = cancel) { Text("Cancel") }
            }
            val fraction = progress.fraction
            if (fraction == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lime, trackColor = Raised)
            } else {
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = Lime, trackColor = Raised)
            }
        }
    }
}
