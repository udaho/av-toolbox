package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

internal data class TagDestination(val name: String, val mimeType: String)

internal data class TagSaveProgress(
    val fraction: Float? = null,
    val cancelling: Boolean = false,
    val committing: Boolean = false,
)

internal data class SavedMetadata(val source: MetadataSource, val original: Boolean)

internal data class MetadataState(
    val source: MetadataSource? = null,
    val drafts: List<Map<String, String>> = emptyList(),
    val selectedScope: Int = 0,
    val loading: Boolean = false,
    val waitingForDestination: Boolean = false,
    val saving: TagSaveProgress? = null,
    val error: String? = null,
    val saved: SavedMetadata? = null,
    val recovery: TagRecovery? = null,
    val artwork: Bitmap? = null,
    val cover: CoverChange? = null,
) {
    val busy: Boolean
        get() = loading || waitingForDestination || saving != null

    val currentTags: Map<String, String>
        get() = drafts.getOrNull(selectedScope).orEmpty()

    val dirty: Boolean get() = cover != null || edits().isNotEmpty()
    val hasCover: Boolean get() = when (cover) {
        is CoverChange.Replace -> true
        CoverChange.Remove -> false
        null -> source?.hasCover == true
    }
    val preview: Bitmap? get() = when (val change = cover) {
        is CoverChange.Replace -> change.image
        CoverChange.Remove -> null
        null -> artwork
    }

    fun edits(): List<TagChange> {
        val source = source ?: return emptyList()
        return source.scopes.flatMapIndexed { index, scope ->
            val draft = drafts.getOrNull(index) ?: return@flatMapIndexed emptyList()
            (scope.tags.keys + draft.keys).mapNotNull { key ->
                val before = scope.tags[key]?.takeUnless { it.isBlank() }
                val after = draft[key]?.takeUnless { it.isBlank() }
                if (before == after) null else TagChange(scope, key, after)
            }
        }
    }
}

internal class MetadataModel(app: Application) : AndroidViewModel(app) {
    private val files = MetadataFiles(app)
    private val resolver = app.contentResolver
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val recentFiles = RecentFiles(resolver, preferences)
    private var cancellation: ExportCancellation? = null
    private var retainedUri: Uri? = null

    var state by mutableStateOf(MetadataState())
        private set

    fun open(uri: Uri) {
        if (state.busy) return
        state = MetadataState()
        load(uri)
    }

    fun sourceRenamed(old: Uri, renamed: SourceVideo) {
        val updated = state.source?.let { source ->
            if (source.uri == old) source.copy(uri = renamed.uri, name = renamed.name) else source
        }
        val saved = state.saved?.let { result ->
            if (result.source.uri == old) result.copy(source = result.source.copy(uri = renamed.uri, name = renamed.name)) else result
        }
        if (retainedUri == old) retainFile(renamed.uri)
        state = state.copy(source = updated, saved = saved)
    }

    fun load(uri: Uri) = load(uri, null)

    fun restoreOriginal() {
        val recovery = state.recovery ?: return
        if (state.busy) return
        load(recovery.uri, recovery)
    }

    private fun load(uri: Uri, recovery: TagRecovery?) {
        if (state.busy) return
        if (recovery != null && !BackgroundExports.beginSourceWrite(uri)) {
            state = state.copy(error = "This file is busy. Try restoring it after the export or edit finishes.")
            return
        }
        state = state.copy(loading = true, error = null)
        viewModelScope.launch {
            recentFiles.retain(uri)
            try {
                if (state.source == null && state.recovery == null) retainFile(null)
                val loaded = withContext(Dispatchers.IO) {
                    if (recovery != null) files.restore(recovery)
                    val pending = files.recovery(uri)
                    if (pending != null) {
                        MetadataState(recovery = pending)
                    } else {
                        val source = files.inspect(uri)
                        MetadataState(source = source, drafts = source.scopes.map { it.tags },
                            artwork = files.coverPreview(source))
                    }
                }
                retainFile(loaded.source?.uri ?: loaded.recovery?.uri)
                state = loaded
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Reading tags from $uri", ex)
                val fallback = if (recovery == null) "This file’s tags couldn’t be read." else "The backup couldn’t be restored."
                state = state.copy(error = ex.userMessage(fallback))
            } catch (ex: LinkageError) {
                Log.e(LOG_TAG, "Loading the tag engine for $uri", ex)
                state = state.copy(error = "The media engine couldn’t start on this device.")
            } finally {
                if (recovery != null) BackgroundExports.endSourceWrite(uri)
                recentFiles.release(uri)
                state = state.copy(loading = false)
            }
        }
    }

    private fun retainFile(uri: Uri?) {
        val previous = retainedUri
        if (previous == uri) return
        uri?.let(recentFiles::retain)
        retainedUri = uri
        previous?.let(recentFiles::release)
    }

    fun chooseScope(index: Int) {
        if (!state.busy && index in state.drafts.indices) state = state.copy(selectedScope = index)
    }

    fun edit(key: String, value: String) {
        if (state.busy || state.source == null) return
        val drafts = state.drafts.toMutableList()
        val tags = state.currentTags
        drafts[state.selectedScope] = tags + (key to value.replace("\u0000", ""))
        state = state.copy(drafts = drafts, saved = null, error = null)
    }

    fun chooseDestination(): TagDestination? {
        val source = state.source ?: return null
        if (state.busy || !state.dirty) return null
        state = state.copy(waitingForDestination = true, error = null)
        return TagDestination(source.suggestedName, source.mimeType)
    }

    fun saveTo(uri: Uri?) {
        if (!state.waitingForDestination) return
        state = state.copy(waitingForDestination = false)
        if (uri != null) save(uri)
    }

    fun saveOriginal() = save(null)

    fun chooseArtwork(uri: Uri) {
        if (state.busy || state.source?.canEditCover != true) return
        state = state.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val artwork = withContext(Dispatchers.IO) { readCoverImage(resolver, uri) }
                state = state.copy(cover = artwork, saved = null)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Reading artwork from $uri", ex)
                state = state.copy(error = ex.userMessage("This image couldn’t be opened."))
            } finally {
                state = state.copy(loading = false)
            }
        }
    }

    fun removeArtwork() {
        val source = state.source ?: return
        if (state.busy || !source.canEditCover) return
        val cover = if (source.hasCover) CoverChange.Remove else null
        state = state.copy(cover = cover, error = null, saved = null)
    }

    private fun save(copyUri: Uri?) {
        val source = state.source ?: return
        if (state.busy || state.recovery != null) return
        val edits = state.edits()
        val cover = state.cover
        val preview = state.preview
        val preserveModified = preferences.getBoolean(PRESERVE_MODIFIED, true)
        if ((edits.isEmpty() && cover == null) || (copyUri == null && !source.canWriteOriginal)) return
        val operation = ExportCancellation()
        val isOriginal = copyUri == null
        if (isOriginal && !BackgroundExports.beginSourceWrite(source.uri)) {
            state = state.copy(error = "This file is busy. Try saving its tags after the export or edit finishes.")
            return
        }
        cancellation = operation
        state = state.copy(saving = TagSaveProgress(), error = null, saved = null)
        viewModelScope.launch {
            recentFiles.retain(source.uri)
            try {
                val saved = withContext(Dispatchers.IO) {
                    val progress: (Double) -> Unit = { time ->
                        val duration = source.duration
                        if (duration != null && time > 0) {
                            updateProgress(operation, (time / duration).toFloat().coerceIn(0f, 0.99f))
                        }
                    }
                    if (copyUri == null) {
                        files.saveOriginal(source, edits, cover, preserveModified, operation, progress) {
                            viewModelScope.launch {
                                if (cancellation === operation) state = state.copy(saving = TagSaveProgress(committing = true))
                            }
                        }
                    } else {
                        files.saveCopy(source, edits, cover, preserveModified, copyUri, operation, progress)
                    }
                }
                retainFile(saved.uri)
                if (!isOriginal) {
                    val hasVideo = saved.info.streams.orEmpty().any { it.type == "video" && !it.isAttachedPicture }
                    recentFiles.record(saved.uri, saved.name, hasVideo)
                }
                state = MetadataState(
                    source = saved,
                    drafts = saved.scopes.map { it.tags },
                    selectedScope = state.selectedScope.coerceAtMost(saved.scopes.lastIndex),
                    saved = SavedMetadata(saved, isOriginal),
                    artwork = preview,
                )
            } catch (ex: CancellationException) {
                if (!operation.requested) throw ex
                state = state.copy(error = "Save cancelled. Your edits are still here.")
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Saving edited tags for ${source.name} to ${copyUri ?: source.uri}", ex)
                val recovery = if (isOriginal) {
                    try {
                        withContext(Dispatchers.IO) { files.recovery(source.uri) }
                    } catch (inspection: Exception) {
                        Log.e(LOG_TAG, "Checking the retained backup for ${source.uri}", inspection)
                        null
                    }
                } else null
                val fallback = if (isOriginal) "The original couldn’t be saved." else "The tagged copy couldn’t be saved."
                state = state.copy(error = ex.userMessage(fallback), recovery = recovery)
            } finally {
                if (isOriginal) BackgroundExports.endSourceWrite(source.uri)
                recentFiles.release(source.uri)
                cancellation = null
                state = state.copy(saving = null)
            }
        }
    }

    private fun updateProgress(operation: ExportCancellation, fraction: Float) {
        viewModelScope.launch {
            val current = state.saving ?: return@launch
            if (cancellation === operation && !current.cancelling && !current.committing) {
                state = state.copy(saving = current.copy(fraction = maxOf(current.fraction ?: 0f, fraction)))
            }
        }
    }

    fun cancelSave() {
        val progress = state.saving ?: return
        if (progress.committing || cancellation?.cancel() != true) return
        state = state.copy(saving = progress.copy(cancelling = true))
    }

    fun clearError() {
        state = state.copy(error = null)
    }

    override fun onCleared() {
        cancellation?.cancel()
        retainFile(null)
        super.onCleared()
    }
}

private fun Exception.userMessage(fallback: String): String = when (this) {
    is MetadataError -> message ?: fallback
    else -> fallback
}
