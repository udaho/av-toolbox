package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.content.Intent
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

internal data class ExportProgress(
    val completed: Int,
    val total: Int,
    val trackNumber: Int,
    val fraction: Float? = null,
    val cancelling: Boolean = false,
)

internal data class ExportResult(
    val outputs: List<AudioOutput>,
    val failed: List<Int>,
    val cancelled: Boolean,
    val folder: String,
)

internal data class StudioState(
    val source: SourceVideo? = null,
    val reading: Boolean = false,
    val selected: Set<Int> = emptySet(),
    val format: AudioFormat = AudioFormat.MP3,
    val quality: AudioQuality = AudioQuality.STANDARD,
    val defaultFormat: AudioFormat = AudioFormat.MP3,
    val defaultQuality: AudioQuality = AudioQuality.STANDARD,
    val filenameTemplate: String = DEFAULT_TEMPLATE,
    val folder: ExportFolder? = null,
    val progress: ExportProgress? = null,
    val result: ExportResult? = null,
    val error: String? = null,
    val edit: TimelineEdit? = null,
    val preserveModified: Boolean = true,
) {
    val busy: Boolean
        get() = reading || progress != null

    val folderName: String
        get() = folder?.name ?: if (Build.VERSION.SDK_INT >= 29) DEFAULT_FOLDER else "Choose a folder"
}

internal class StudioModel(app: Application) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver
    private val folderFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private var export: ExportCancellation? = null

    var state by mutableStateOf(loadSettings())
        private set

    private fun loadSettings(): StudioState {
        val format = AudioFormat.entries.firstOrNull { it.name == preferences.getString("format", null) }
            ?: AudioFormat.MP3
        val quality = AudioQuality.entries.firstOrNull { it.name == preferences.getString("quality", null) }
            ?: AudioQuality.STANDARD
        val savedUri = preferences.getString("folderUri", null)?.let(Uri::parse)
        val folder = resolver.persistedUriPermissions.firstOrNull {
            it.uri == savedUri && it.isWritePermission && it.isReadPermission
        }?.let { ExportFolder(it.uri, preferences.getString("folderName", null) ?: "Selected folder") }
        return StudioState(
            format = format,
            quality = quality,
            defaultFormat = format,
            defaultQuality = quality,
            filenameTemplate = preferences.getString("filenameTemplate", null) ?: DEFAULT_TEMPLATE,
            folder = folder,
            preserveModified = preferences.getBoolean(PRESERVE_MODIFIED, true),
        )
    }

    fun importVideo(uri: Uri) = importMedia(uri, true)

    fun importAudio(uri: Uri) = importMedia(uri, false)

    private fun importMedia(uri: Uri, video: Boolean) {
        if (state.busy) return
        state = state.copy(reading = true, error = null)
        viewModelScope.launch {
            try {
                val source = withContext(Dispatchers.IO) { files.inspect(uri, video) }
                val sourceFormat = when (source.tracks.firstOrNull()?.codec) {
                    "mp3" -> AudioFormat.MP3
                    "vorbis" -> AudioFormat.VORBIS
                    "opus" -> AudioFormat.OPUS
                    "flac" -> AudioFormat.FLAC
                    in setOf("pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le") -> AudioFormat.WAV
                    else -> state.defaultFormat
                }
                val tracks = if (source.hasVideo) source.tracks else source.tracks.take(1)
                state = state.copy(
                    source = source,
                    selected = tracks.map { it.index }.toSet(),
                    format = if (source.hasVideo) state.defaultFormat else sourceFormat,
                    quality = state.defaultQuality,
                    result = null,
                    edit = source.durationMillis?.let(::TimelineEdit),
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Reading media tracks from $uri", ex)
                state = state.copy(error = "This file couldn’t be read. Choose a different media file.")
            } catch (ex: LinkageError) {
                Log.e(LOG_TAG, "Loading the media engine for $uri", ex)
                state = state.copy(error = "The media engine couldn’t start on this device.")
            } finally {
                state = state.copy(reading = false)
            }
        }
    }

    fun closeFile() {
        if (state.busy) return
        state = state.copy(source = null, selected = emptySet(), edit = null, result = null, error = null)
    }

    fun updateEdit(edit: TimelineEdit) {
        if (!state.busy) state = state.copy(edit = edit, result = null)
    }

    fun previewDuration(duration: Long) {
        if (!state.busy && state.edit == null && duration > 0) state = state.copy(edit = TimelineEdit(duration))
    }

    fun setPreserveModified(enabled: Boolean) {
        preferences.edit().putBoolean(PRESERVE_MODIFIED, enabled).apply()
        state = state.copy(preserveModified = enabled)
    }

    fun toggle(track: AudioTrack) {
        if (state.busy) return
        val selected = state.selected
        state = state.copy(selected = when {
            state.source?.hasVideo == false -> setOf(track.index)
            track.index in selected -> selected - track.index
            else -> selected + track.index
        })
    }

    fun toggleAll() {
        if (state.busy) return
        val all = state.source?.tracks?.map { it.index }?.toSet().orEmpty()
        state = state.copy(selected = if (all == state.selected) emptySet() else all)
    }

    fun setFormat(format: AudioFormat) {
        if (!state.busy) state = state.copy(format = format)
    }

    fun setDefaultFormat(format: AudioFormat) {
        if (state.busy) return
        preferences.edit().putString("format", format.name).apply()
        state = state.copy(format = format, defaultFormat = format)
    }

    fun setDefaultQuality(quality: AudioQuality) {
        if (state.busy) return
        preferences.edit().putString("quality", quality.name).apply()
        state = state.copy(quality = quality, defaultQuality = quality)
    }

    fun setFilenameTemplate(template: String) {
        if (state.busy) return
        val normalized = template.trim().ifBlank { DEFAULT_TEMPLATE }
        preferences.edit().putString("filenameTemplate", normalized).apply()
        state = state.copy(filenameTemplate = normalized)
    }

    fun useDefaultFolder() {
        if (state.busy) return
        val previous = state.folder?.uri
        preferences.edit().remove("folderUri").remove("folderName").apply()
        state = state.copy(folder = null)
        releaseFolder(previous)
    }

    fun setFolder(uri: Uri, exportAfter: Boolean) {
        if (state.busy) return
        viewModelScope.launch {
            val folder = try {
                withContext(Dispatchers.IO) { files.folder(uri) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Reading the selected output folder $uri", ex)
                state = state.copy(error = "That folder couldn’t be opened. Choose another folder.")
                return@launch
            }
            if (state.busy) return@launch
            try {
                resolver.takePersistableUriPermission(uri, folderFlags)
            } catch (ex: SecurityException) {
                Log.e(LOG_TAG, "Keeping access to the selected output folder $uri", ex)
                state = state.copy(error = "Android couldn’t grant lasting access to that folder. Choose another folder.")
                return@launch
            }
            val previous = state.folder?.uri
            preferences.edit().putString("folderUri", folder.uri.toString()).putString("folderName", folder.name).apply()
            state = state.copy(folder = folder, error = null)
            if (previous != uri) releaseFolder(previous)
            if (exportAfter) startExport()
        }
    }

    private fun releaseFolder(uri: Uri?) {
        if (uri == null) return
        try {
            resolver.releasePersistableUriPermission(uri, folderFlags)
        } catch (ex: SecurityException) {
            Log.e(LOG_TAG, "Releasing access to the previous output folder $uri", ex)
        }
    }

    fun clearError() {
        state = state.copy(error = null)
    }

    fun audioDestination(): TagDestination? {
        val source = state.source?.takeUnless { it.hasVideo } ?: return null
        if (state.busy || state.selected.isEmpty() || state.edit?.kept?.isEmpty() == true) return null
        return TagDestination(audioSaveName(source, state.format), state.format.mimeType)
    }

    fun startExport(destination: Uri? = null) {
        val settings = state
        val source = settings.source ?: return
        val tracks = source.tracks.filter { it.index in settings.selected }
        if (settings.busy || tracks.isEmpty() || settings.edit?.kept?.isEmpty() == true) return
        if (source.hasVideo == (destination != null)) return

        val cancellation = ExportCancellation()
        export = cancellation
        state = state.copy(
            progress = ExportProgress(0, tracks.size, tracks.first().number),
            result = null,
            error = null,
        )
        viewModelScope.launch {
            val outputs = mutableListOf<AudioOutput>()
            val failed = mutableListOf<Int>()
            try {
                for ((offset, track) in tracks.withIndex()) {
                    cancellation.check()
                    state = state.copy(progress = ExportProgress(offset, tracks.size, track.number))
                    try {
                        val edit = settings.edit
                        val duration = if (edit?.changed == true) edit.kept.sumOf { it.length }
                            else track.durationMillis ?: source.durationMillis
                        outputs += withContext(Dispatchers.IO) {
                            val progress: (Double) -> Unit = { time ->
                                if (duration != null && time > 0) {
                                    val fraction = (time / duration).toFloat().coerceIn(0f, 0.99f)
                                    updateProgress(cancellation, track.number, fraction)
                                }
                            }
                            if (destination == null) {
                                files.exportTrack(source, track, settings.format, settings.quality,
                                    settings.filenameTemplate, settings.folder, edit, settings.preserveModified,
                                    cancellation, progress)
                            } else {
                                files.saveAudioAs(source, track, settings.format, settings.quality, edit, destination,
                                    settings.preserveModified, cancellation, progress)
                            }
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Log.e(LOG_TAG, "Exporting track ${track.number} from ${source.name}", ex)
                        failed += track.number
                    }
                }
            } catch (ex: CancellationException) {
                if (!cancellation.requested) throw ex
            } finally {
                export = null
                state = state.copy(
                    progress = null,
                    result = ExportResult(outputs, failed, cancellation.requested,
                        if (destination == null) settings.folderName else "Selected location"),
                )
            }
        }
    }

    private fun updateProgress(cancellation: ExportCancellation, trackNumber: Int, fraction: Float) {
        viewModelScope.launch {
            val current = state.progress ?: return@launch
            if (export === cancellation && current.trackNumber == trackNumber && !current.cancelling) {
                state = state.copy(progress = current.copy(fraction = maxOf(current.fraction ?: 0f, fraction)))
            }
        }
    }

    fun cancelExport() {
        val current = state.progress ?: return
        state = state.copy(progress = current.copy(cancelling = true))
        export?.cancel()
    }

    override fun onCleared() {
        export?.cancel()
        super.onCleared()
    }
}
