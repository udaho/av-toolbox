package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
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

internal data class BatchReview(val inputs: List<PreparedExport>, val plan: ExportPlan)

internal data class BatchState(
    val sources: List<SourceVideo> = emptyList(),
    val presetId: String? = null,
    val loading: Boolean = false,
    val review: BatchReview? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || review != null
}

internal class BatchModel(app: Application) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private val recent = RecentFiles(app.contentResolver, app.getSharedPreferences("studio", Context.MODE_PRIVATE))
    private var reviewedFolder: Uri? = null
    var state by mutableStateOf(BatchState())
        private set

    fun add(uris: List<Uri>) {
        if (state.busy) return
        val pending = uris.distinct().filterNot { uri -> state.sources.any { it.uri == uri } }
        if (pending.isEmpty()) return
        state = state.copy(loading = true, error = null)
        viewModelScope.launch {
            pending.forEach { recent.retainForExport(it, writable = false) }
            var accepted = emptyList<SourceVideo>()
            try {
                accepted = withContext(Dispatchers.IO) {
                    pending.mapNotNull { uri ->
                        try {
                            files.inspect(uri, expectVideo = true).takeIf { it.tracks.isNotEmpty() }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Log.w(LOG_TAG, "Opening a batch source $uri", ex)
                            null
                        }
                    }
                }
                val message = "Some videos couldn’t be opened or had no audio tracks.".takeIf { accepted.size != pending.size }
                state = state.copy(sources = state.sources + accepted, error = message)
            } catch (ex: LinkageError) {
                Log.e(LOG_TAG, "Loading the media engine for batch extraction", ex)
                state = state.copy(error = "The media engine couldn’t start on this device.")
            } finally {
                val held = accepted.map { it.uri }.toSet()
                pending.filterNot { it in held }.forEach(recent::release)
                state = state.copy(loading = false)
            }
        }
    }

    fun selectPreset(id: String?) {
        if (!state.busy) state = state.copy(presetId = id, error = null)
    }

    fun remove(uri: Uri) {
        if (state.busy || state.sources.none { it.uri == uri }) return
        state = state.copy(sources = state.sources.filterNot { it.uri == uri })
        recent.release(uri)
    }

    fun review(profile: AudioProfile, preserveModified: Boolean) {
        if (state.busy || state.sources.isEmpty()) return
        if (profile.location.folder == null && Build.VERSION.SDK_INT < 29) {
            state = state.copy(error = "Choose a default export folder in Settings, or select a preset with a destination.")
            return
        }
        val sources = state.sources
        val app = getApplication<Application>()
        reviewedFolder = profile.location.folder?.uri
        reviewedFolder?.let(recent::retain)
        state = state.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val token = ExportCancellation()
                    sources.map { source ->
                        val settings = StudioState(source = source, selected = source.tracks.map { it.index }.toSet(),
                            extractionFormat = profile.format, audioEncoding = profile.encoding, preferAudioCopy = profile.preferCopy,
                            locationOverride = profile.location, preserveModified = preserveModified)
                        prepareStudioExport(app, StudioExport.EXTRACT, settings, source, token)
                    }
                }
                val outputs = prepared.flatMap { input -> input.plan.outputs.map { it.copy(sourceName = input.source.name) } }
                val first = prepared.first().plan
                state = state.copy(review = BatchReview(prepared,
                    ExportPlan("Batch extraction", first.destination, outputs, first.defaultStorage)))
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Preparing batch extraction for ${sources.size} files", ex)
                state = state.copy(error = "The batch summary couldn’t be prepared.")
            } finally {
                if (state.review == null) releaseFolder()
                state = state.copy(loading = false)
            }
        }
    }

    fun dismissReview() {
        state = state.copy(review = null)
        releaseFolder()
    }

    fun enqueue(useCopy: Boolean): Boolean {
        val review = state.review ?: return false
        val app = getApplication<Application>()
        try {
            for (input in review.inputs) {
                val batch = input.copy(useCopy = useCopy).audioBatch(automatic = true)
                BackgroundExports.enqueue("Export audio tracks", input.source.name, input.plan.destination,
                    input.plan.outputs.map { it.name }, listOfNotNull(batch.source, batch.folder?.uri), retry = batch) {
                    batch.export(app, this, batch.tracks.indices.toList())
                }
            }
            state.sources.forEach { recent.release(it.uri) }
            state = state.copy(sources = emptyList())
            return true
        } finally {
            dismissReview()
        }
    }

    fun clearError() {
        state = state.copy(error = null)
    }

    private fun releaseFolder() {
        reviewedFolder?.let(recent::release)
        reviewedFolder = null
    }

    override fun onCleared() {
        state.sources.forEach { recent.release(it.uri) }
        releaseFolder()
        super.onCleared()
    }
}
