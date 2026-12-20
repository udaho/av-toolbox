package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

private const val DISPLAY_UTC = "showDatesInUtc"
private const val EXTERNAL_MEDIA_URI = "externalMediaUri"
private const val FOLDER_URI = "folderUri"
private const val FOLDER_NAME = "folderName"
private const val FILENAME_TEMPLATE = "filenameTemplate"

internal data class ExportProgress(
    val completed: Int,
    val total: Int,
    val trackNumber: Int?,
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
    val audioEncoding: AudioEncoding = AudioEncoding(),
    val videoEncoding: VideoEditEncoding = VideoEditEncoding(),
    val defaultFormat: AudioFormat = AudioFormat.MP3,
    val defaultAudioSaveFormat: AudioFormat? = null,
    val defaultAudioEncoding: AudioEncoding = AudioEncoding(),
    val defaultVideoEncoding: VideoEditEncoding = VideoEditEncoding(),
    val filenameTemplate: String = DEFAULT_TEMPLATE,
    val folder: ExportFolder? = null,
    val progress: ExportProgress? = null,
    val result: ExportResult? = null,
    val editedVideo: AudioOutput? = null,
    val choosingAudioDestination: Boolean = false,
    val choosingVideoDestination: Boolean = false,
    val error: String? = null,
    val edit: TimelineEdit? = null,
    val preserveModified: Boolean = true,
    val utc: Boolean = false,
) {
    val busy: Boolean
        get() = reading || progress != null || choosingAudioDestination || choosingVideoDestination

    val hasVideoEdits: Boolean
        get() = source?.hasVideo == true && edit?.changed == true

    val folderName: String
        get() = folder?.name ?: if (Build.VERSION.SDK_INT >= 29) DEFAULT_FOLDER else "Choose a folder"
}

internal class StudioModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private companion object {
        // Activity instances share persisted grants. These are accessed on the main thread.
        val exportsByFolder = mutableMapOf<Uri, Int>()
        val pendingFolderReleases = mutableSetOf<Uri>()
    }

    private val files = AudioFiles(app)
    private val videoEdits = VideoEdits(app)
    private val mediaAccess = MediaAccess(app)
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver
    private val folderFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private var export: ExportCancellation? = null
    val videoEncoders by lazy(::deviceVideoEncoders)

    var state by mutableStateOf(loadSettings())
        private set

    var externalMedia by mutableStateOf(savedState.get<Uri>(EXTERNAL_MEDIA_URI))
        private set

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        state = when (key) {
            DISPLAY_UTC -> state.copy(utc = prefs.getBoolean(DISPLAY_UTC, false))
            FOLDER_URI, FOLDER_NAME -> state.copy(folder = savedFolder())
            FILENAME_TEMPLATE -> state.copy(filenameTemplate = savedFilenameTemplate())
            PRESERVE_MODIFIED -> state.copy(preserveModified = prefs.getBoolean(PRESERVE_MODIFIED, true))
            else -> state.withEncodingDefaults()
        }
    }

    init {
        preferences.registerOnSharedPreferenceChangeListener(settingsListener)
    }

    private fun StudioState.withEncodingDefaults(): StudioState {
        val format = AudioFormat.entries.firstOrNull { it.name == preferences.getString("format", null) }
            ?: AudioFormat.MP3
        val audio = AudioEncoding(
            preferences.selection<AudioQuality>("quality") ?: AudioQuality.STANDARD,
            sampleRate = preferences.selection<AppendSampleRate>("audioSampleRate"),
            channels = preferences.selection<AppendChannels>("audioChannels"),
        )
        val video = VideoEditEncoding(
            format = preferences.selection<AppendVideoFormat>("editVideoFormat") ?: AppendVideoFormat.MP4,
            codec = preferences.selection<AppendVideoCodec>("editVideoCodec"),
            bitrate = preferences.selection<AppendVideoBitrate>("editVideoBitrate") ?: AppendVideoBitrate.AUTO,
            resolution = preferences.selection<AppendResolution>("editVideoResolution") ?: AppendResolution.SOURCE,
            frameRate = preferences.selection<AppendFrameRate>("editVideoFrameRate") ?: AppendFrameRate.SOURCE,
            audioCodec = preferences.selection<AppendVideoAudio>("editVideoAudioCodec") ?: AppendVideoAudio.AAC,
            audio = AudioEncoding(
                preferences.selection<AudioQuality>("editVideoAudioQuality") ?: AudioQuality.STANDARD,
                if (preferences.contains("editVideoSampleRate")) preferences.selection<AppendSampleRate>("editVideoSampleRate")
                else AppendSampleRate.RATE_48000,
                preferences.selection<AppendChannels>("editVideoChannels"),
            ),
        ).compatible()
        return copy(defaultFormat = format, defaultAudioSaveFormat = preferences.selection<AudioFormat>("audioSaveFormat"),
            defaultAudioEncoding = audio, defaultVideoEncoding = video)
    }

    private fun loadSettings(): StudioState {
        return StudioState(
            filenameTemplate = savedFilenameTemplate(),
            folder = savedFolder(),
            preserveModified = preferences.getBoolean(PRESERVE_MODIFIED, true),
            utc = preferences.getBoolean(DISPLAY_UTC, false),
        ).withEncodingDefaults()
    }

    private fun savedFolder(): ExportFolder? {
        val uri = preferences.getString(FOLDER_URI, null)?.let(Uri::parse) ?: return null
        val savedGrant = resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission && it.isReadPermission }
        if (!savedGrant) return null
        return ExportFolder(uri, preferences.getString(FOLDER_NAME, null) ?: "Selected folder")
    }

    private fun savedFilenameTemplate() = preferences.getString(FILENAME_TEMPLATE, null) ?: DEFAULT_TEMPLATE

    fun importVideo(uri: Uri) = importMedia(uri, true)

    fun importAudio(uri: Uri) = importMedia(uri, false)

    fun requestExternalMedia(uri: Uri) {
        savedState[EXTERNAL_MEDIA_URI] = uri
        externalMedia = uri
    }

    fun openExternalMedia() {
        val uri = externalMedia ?: return
        if (state.busy) return
        externalMedia = null
        if (uri != state.source?.uri) importMedia(uri, video = null)
    }

    private fun importMedia(uri: Uri, video: Boolean?) {
        if (state.busy) return
        state = state.copy(reading = true, error = null)
        viewModelScope.launch {
            try {
                val source = withContext(Dispatchers.IO) { files.inspect(uri, video) }
                val tracks = if (source.hasVideo) source.tracks else source.tracks.take(1)
                if (video != null && externalMedia == null) savedState.remove<Uri>(EXTERNAL_MEDIA_URI)
                state = state.copy(
                    source = source,
                    selected = tracks.map { it.index }.toSet(),
                    format = if (source.hasVideo) state.defaultFormat else state.defaultAudioSaveFormat ?: sourceAudioFormat(source),
                    audioEncoding = state.defaultAudioEncoding,
                    videoEncoding = state.defaultVideoEncoding,
                    result = null,
                    editedVideo = null,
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

    private fun sourceAudioFormat(source: SourceVideo): AudioFormat = when (source.tracks.firstOrNull()?.codec) {
        "mp3" -> AudioFormat.MP3
        "vorbis" -> AudioFormat.VORBIS
        "opus" -> AudioFormat.OPUS
        "flac" -> AudioFormat.FLAC
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le" -> AudioFormat.WAV
        else -> state.defaultFormat
    }

    fun closeFile() {
        if (state.busy) return
        if (externalMedia == null) savedState.remove<Uri>(EXTERNAL_MEDIA_URI)
        state = state.copy(source = null, selected = emptySet(), edit = null, result = null, editedVideo = null, error = null)
    }

    fun updateEdit(edit: TimelineEdit) {
        if (!state.busy) state = state.copy(edit = edit, result = null, editedVideo = null)
    }

    fun previewDuration(duration: Long) {
        if (!state.busy && state.edit == null && duration > 0) state = state.copy(edit = TimelineEdit(duration))
    }

    fun setPreserveModified(enabled: Boolean) {
        preferences.edit().putBoolean(PRESERVE_MODIFIED, enabled).apply()
    }

    fun setUtc(utc: Boolean) {
        preferences.edit().putBoolean(DISPLAY_UTC, utc).apply()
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
    }

    fun setDefaultAudioSaveFormat(format: AudioFormat?) {
        if (state.busy) return
        preferences.edit().putString("audioSaveFormat", format?.name).apply()
    }

    fun setAudioEncoding(encoding: AudioEncoding) {
        if (!state.busy) state = state.copy(audioEncoding = encoding)
    }

    fun setDefaultAudioEncoding(encoding: AudioEncoding) {
        if (state.busy) return
        preferences.edit().putString("quality", encoding.quality.name)
            .putString("audioSampleRate", encoding.sampleRate?.name)
            .putString("audioChannels", encoding.channels?.name).apply()
    }

    fun setVideoEncoding(encoding: VideoEditEncoding) {
        if (!state.busy) state = state.copy(videoEncoding = encoding.compatible())
    }

    fun setDefaultVideoEncoding(encoding: VideoEditEncoding) {
        if (state.busy) return
        val video = encoding.compatible()
        preferences.edit().putString("editVideoFormat", video.format.name)
            .putString("editVideoCodec", video.codec?.name)
            .putString("editVideoBitrate", video.bitrate.name)
            .putString("editVideoResolution", video.resolution.name)
            .putString("editVideoFrameRate", video.frameRate.name)
            .putString("editVideoAudioCodec", video.audioCodec.name)
            .putString("editVideoAudioQuality", video.audio.quality.name)
            .putString("editVideoSampleRate", video.audio.sampleRate?.name ?: "source")
            .putString("editVideoChannels", video.audio.channels?.name).apply()
    }

    private fun VideoEditEncoding.compatible(): VideoEditEncoding {
        val videoCodec = codec?.takeIf { it.available(format, videoEncoders) }
        val availableAudio = if (audioCodec.available(format)) audioCodec else AppendVideoAudio.AAC
        return copy(codec = videoCodec, audioCodec = availableAudio)
    }

    fun setFilenameTemplate(template: String) {
        if (state.busy) return
        val normalized = template.trim().ifBlank { DEFAULT_TEMPLATE }
        preferences.edit().putString(FILENAME_TEMPLATE, normalized).apply()
    }

    fun useDefaultFolder() {
        if (state.busy) return
        val previous = state.folder?.uri
        preferences.edit().remove(FOLDER_URI).remove(FOLDER_NAME).apply()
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
            preferences.edit().putString(FOLDER_URI, folder.uri.toString()).putString(FOLDER_NAME, folder.name).apply()
            state = state.copy(error = null)
            if (previous != uri) releaseFolder(previous)
            if (exportAfter) startExport()
        }
    }

    private fun releaseFolder(uri: Uri?) {
        if (uri == null) return
        if (uri in exportsByFolder) {
            pendingFolderReleases.add(uri)
            return
        }
        try {
            resolver.releasePersistableUriPermission(uri, folderFlags)
        } catch (ex: SecurityException) {
            Log.e(LOG_TAG, "Releasing access to the previous output folder $uri", ex)
        }
    }

    private fun finishFolderExport(uri: Uri) {
        val remaining = exportsByFolder.getValue(uri) - 1
        if (remaining > 0) {
            exportsByFolder[uri] = remaining
            return
        }
        exportsByFolder.remove(uri)
        if (pendingFolderReleases.remove(uri) && preferences.getString(FOLDER_URI, null) != uri.toString()) {
            releaseFolder(uri)
        }
    }

    fun clearError() {
        state = state.copy(error = null)
    }

    fun audioDestination(): TagDestination? {
        val source = state.source?.takeUnless { it.hasVideo } ?: return null
        if (state.busy || state.selected.isEmpty() || state.edit?.kept?.isEmpty() == true) return null
        state = state.copy(choosingAudioDestination = true, error = null)
        return TagDestination(audioSaveName(source, state.format), state.format.mimeType)
    }

    fun saveEditedAudio(destination: Uri?) {
        if (!state.choosingAudioDestination) {
            if (destination != null) discardInterruptedSave(destination)
            return
        }
        state = state.copy(choosingAudioDestination = false)
        if (destination != null) startExport(destination)
    }

    fun videoDestination(): TagDestination? {
        val source = state.source ?: return null
        if (state.busy || !state.hasVideoEdits || state.edit?.kept.isNullOrEmpty()) return null
        state = state.copy(choosingVideoDestination = true, error = null)
        return editedVideoDestination(source, state.videoEncoding.format)
    }

    fun saveEditedVideo(destination: Uri?) {
        val settings = state
        if (!settings.choosingVideoDestination) {
            if (destination != null) discardInterruptedSave(destination)
            return
        }
        state = settings.copy(choosingVideoDestination = false)
        val source = settings.source ?: return
        val edit = settings.edit?.takeIf { it.changed && it.kept.isNotEmpty() } ?: return
        if (destination == null || !source.hasVideo) return

        val cancellation = ExportCancellation()
        export = cancellation
        state = state.copy(progress = ExportProgress(0, 1, trackNumber = null), editedVideo = null, error = null)
        viewModelScope.launch {
            try {
                val output = withContext(Dispatchers.IO) {
                    videoEdits.saveAs(source, edit, destination, settings.videoEncoding, settings.preserveModified, cancellation) { fraction ->
                        updateProgress(cancellation, null, fraction)
                    }
                }
                state = state.copy(editedVideo = output)
            } catch (ex: CancellationException) {
                if (!cancellation.requested) throw ex
                state = state.copy(error = "Video save cancelled.")
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Saving edited video ${source.name} to $destination", ex)
                state = state.copy(error = "The edited video couldn’t be saved.")
            } finally {
                export = null
                state = state.copy(progress = null)
            }
        }
    }

    private fun discardInterruptedSave(destination: Uri) {
        Toast.makeText(getApplication<Application>(), "Android interrupted the save. Open the file and try again.",
            Toast.LENGTH_LONG).show()
        viewModelScope.launch(Dispatchers.IO) { mediaAccess.removeEmptyDocument(destination) }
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
            val folderUri = if (destination == null) settings.folder?.uri else null
            if (folderUri != null) exportsByFolder[folderUri] = (exportsByFolder[folderUri] ?: 0) + 1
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
                                files.exportTrack(source, track, settings.format, settings.audioEncoding,
                                    settings.filenameTemplate, settings.folder, edit, settings.preserveModified,
                                    cancellation, progress)
                            } else {
                                files.saveAudioAs(source, track, settings.format, settings.audioEncoding, edit, destination,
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
                if (folderUri != null) finishFolderExport(folderUri)
                export = null
                state = state.copy(
                    progress = null,
                    result = ExportResult(outputs, failed, cancellation.requested,
                        if (destination == null) settings.folderName else "Selected location"),
                )
            }
        }
    }

    private fun updateProgress(cancellation: ExportCancellation, trackNumber: Int?, fraction: Float) {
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
        preferences.unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onCleared()
    }
}

private inline fun <reified T : Enum<T>> SharedPreferences.selection(key: String): T? {
    val saved = getString(key, null)
    return enumValues<T>().firstOrNull { it.name == saved }
}
