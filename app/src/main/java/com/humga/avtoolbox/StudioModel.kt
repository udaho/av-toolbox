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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

private const val DISPLAY_UTC = "showDatesInUtc"
private const val EXTERNAL_MEDIA_URI = "externalMediaUri"
private const val OUTPUT_IN_PROGRESS = "outputInProgress"
private const val FOLDER_NAME = "folderName"
private const val FILENAME_TEMPLATE = "filenameTemplate"

internal data class ExportProgress(
    val completed: Int,
    val total: Int,
    val trackNumber: Int?,
    val fraction: Float? = null,
    val cancelling: Boolean = false,
    val checkingCopy: Boolean = false,
)

internal data class CopyAdjustment(val label: String, val addedUs: Long, val lostUs: Long, val canCopy: Boolean)

internal data class ExportResult(
    val outputs: List<AudioOutput>,
    val failed: List<Int>,
    val cancelled: Boolean,
    val folder: String,
)

internal data class StudioState(
    val source: SourceVideo? = null,
    val recentFiles: List<RecentFile> = emptyList(),
    val reading: Boolean = false,
    val selected: Set<Int> = emptySet(),
    val format: AudioFormat = AudioFormat.MP3,
    val audioEncoding: AudioEncoding = AudioEncoding(),
    val videoEncoding: VideoEditEncoding = VideoEditEncoding(),
    val extractionFormat: AudioFormat? = null,
    val defaultFormat: AudioFormat? = null,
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
    val renaming: Boolean = false,
    val renameError: String? = null,
    val error: String? = null,
    val edit: TimelineEdit? = null,
    val preserveModified: Boolean = true,
    val utc: Boolean = false,
    val preferAudioCopy: Boolean = true,
    val preferVideoCopy: Boolean = true,
    val copyAdjustments: List<CopyAdjustment>? = null,
) {
    val busy: Boolean
        get() = reading || progress != null || choosingAudioDestination || choosingVideoDestination || renaming

    val hasVideoEdits: Boolean
        get() = source?.hasVideo == true && edit?.changed == true

    val folderName: String
        get() = folder?.name ?: if (Build.VERSION.SDK_INT >= 29) DEFAULT_FOLDER else "Choose a folder"

    fun outputFormat(track: AudioTrack): AudioFormat = if (source?.hasVideo == true) {
        extractionFormat ?: matchingAudioFormat(track.codec) ?: AudioFormat.MP3
    } else format
}

internal class StudioModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private val videoEdits = VideoEdits(app)
    private val mediaAccess = MediaAccess(app)
    private val originalMedia = OriginalMedia(app)
    private val streamCopy = TimelineStreamCopy(app)
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver
    private val recentFiles = RecentFiles(resolver, preferences)
    private val folderFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private var export: ExportCancellation? = null
    private var copyDecision: CompletableDeferred<Boolean?>? = null
    private var openedUri: Uri? = null
    val videoEncoders by lazy(::deviceVideoEncoders)

    var state by mutableStateOf(loadSettings())
        private set

    var externalMedia by mutableStateOf(savedState.get<Uri>(EXTERNAL_MEDIA_URI))
        private set

    var recentRemoval by mutableStateOf<RemovedRecentFile?>(null)
        private set

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == RETIRED_EXPORT_FOLDERS || key == PENDING_RECENT_GRANTS) return@OnSharedPreferenceChangeListener
        state = when (key) {
            DISPLAY_UTC -> state.copy(utc = prefs.getBoolean(DISPLAY_UTC, false))
            EXPORT_FOLDER_URI, FOLDER_NAME -> state.copy(folder = savedFolder())
            FILENAME_TEMPLATE -> state.copy(filenameTemplate = savedFilenameTemplate())
            PRESERVE_MODIFIED -> state.copy(preserveModified = prefs.getBoolean(PRESERVE_MODIFIED, true))
            RECENT_FILES -> state.copy(recentFiles = recentFiles.load())
            else -> state.withEncodingDefaults()
        }
    }

    init {
        preferences.registerOnSharedPreferenceChangeListener(settingsListener)
        savedState.remove<Uri>(OUTPUT_IN_PROGRESS)?.let(::discardInterruptedSave)
    }

    private fun StudioState.withEncodingDefaults(): StudioState {
        val format = preferences.selection<AudioFormat>("format")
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
            recentFiles = recentFiles.load(),
            filenameTemplate = savedFilenameTemplate(),
            folder = savedFolder(),
            preserveModified = preferences.getBoolean(PRESERVE_MODIFIED, true),
            utc = preferences.getBoolean(DISPLAY_UTC, false),
        ).withEncodingDefaults()
    }

    private fun savedFolder(): ExportFolder? {
        val uri = preferences.getString(EXPORT_FOLDER_URI, null)?.let(Uri::parse) ?: return null
        val savedGrant = resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission && it.isReadPermission }
        if (!savedGrant) return null
        return ExportFolder(uri, preferences.getString(FOLDER_NAME, null) ?: "Selected folder")
    }

    private fun savedFilenameTemplate() = preferences.getString(FILENAME_TEMPLATE, null) ?: DEFAULT_TEMPLATE

    fun importVideo(uri: Uri) = importMedia(uri, true)

    fun importAudio(uri: Uri) = importMedia(uri, false)

    fun openRecent(uri: Uri) = importMedia(uri, video = null, fromRecent = true)

    fun removeRecent(uri: Uri) {
        if (state.busy) return
        val removed = recentFiles.remove(uri) ?: return
        recentRemoval?.let { recentFiles.release(it.file.uri) }
        recentRemoval = removed
    }

    fun finishRecentRemoval(removed: RemovedRecentFile, undo: Boolean) {
        if (recentRemoval !== removed) return
        recentRemoval = null
        if (undo) recentFiles.undo(removed) else recentFiles.release(removed.file.uri)
    }

    fun requestExternalMedia(uri: Uri) {
        savedState[EXTERNAL_MEDIA_URI] = uri
        externalMedia = uri
    }

    fun openExternalMedia() {
        val uri = externalMedia ?: return
        if (state.busy) return
        externalMedia = null
        if (uri != state.source?.uri) importMedia(uri, video = null, fromExternal = true)
    }

    private fun importMedia(uri: Uri, video: Boolean?, fromExternal: Boolean = false, fromRecent: Boolean = false) {
        if (state.busy) return
        state = state.copy(reading = true, error = null)
        viewModelScope.launch {
            recentFiles.retain(uri)
            var opened = false
            try {
                val source = withContext(Dispatchers.IO) { files.inspect(uri, video) }
                val tracks = if (source.hasVideo) source.tracks else source.tracks.take(1)
                if (!fromExternal && externalMedia == null) savedState.remove<Uri>(EXTERNAL_MEDIA_URI)
                recentFiles.record(source)
                recentRemoval?.takeIf { it.file.uri == uri }?.let { finishRecentRemoval(it, undo = false) }
                openedUri?.let(recentFiles::release)
                openedUri = uri
                opened = true
                state = state.copy(
                    source = source,
                    selected = tracks.map { it.index }.toSet(),
                    format = state.defaultAudioSaveFormat ?: matchingAudioFormat(source.tracks.firstOrNull()?.codec) ?: AudioFormat.MP3,
                    extractionFormat = state.defaultFormat,
                    audioEncoding = state.defaultAudioEncoding,
                    videoEncoding = state.defaultVideoEncoding,
                    result = null,
                    editedVideo = null,
                    preferAudioCopy = true,
                    preferVideoCopy = true,
                    edit = source.durationMillis?.let(::TimelineEdit),
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Reading media tracks from $uri", ex)
                val message = if (fromRecent) "Couldn’t reopen this file. Choose it again to restore access."
                else "This file couldn’t be read. Choose a different media file."
                state = state.copy(error = message)
            } catch (ex: LinkageError) {
                Log.e(LOG_TAG, "Loading the media engine for $uri", ex)
                state = state.copy(error = "The media engine couldn’t start on this device.")
            } finally {
                if (!opened) recentFiles.release(uri)
                state = state.copy(reading = false)
            }
        }
    }

    fun closeFile() {
        if (state.busy) return
        if (externalMedia == null) savedState.remove<Uri>(EXTERNAL_MEDIA_URI)
        openedUri?.let(recentFiles::release)
        openedUri = null
        state = state.copy(source = null, selected = emptySet(), edit = null, result = null, editedVideo = null, error = null)
    }

    fun clearRenameError() {
        if (!state.renaming) state = state.copy(renameError = null)
    }

    fun renameFile(name: String, onRename: (Uri, SourceVideo) -> Unit) {
        val source = state.source ?: return
        if (state.busy || !validMediaName(name) || name == source.name) return
        val preserveModified = state.preserveModified
        state = state.copy(renaming = true, renameError = null)
        viewModelScope.launch {
            try {
                val renamed = withContext(Dispatchers.IO) {
                    originalMedia.withoutPendingRecovery(source.uri) {
                        mediaAccess.rename(source, name, preserveModified)
                    }
                }
                if (source.uri != renamed.uri) {
                    recentFiles.retain(renamed.uri)
                    openedUri = renamed.uri
                }
                recentFiles.record(renamed.uri, renamed.name, renamed.hasVideo, replaces = source.uri)
                if (source.uri != renamed.uri) recentFiles.release(source.uri)
                if (savedState.get<Uri>(EXTERNAL_MEDIA_URI) == source.uri) savedState[EXTERNAL_MEDIA_URI] = renamed.uri
                state = state.copy(source = renamed)
                onRename(source.uri, renamed)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Renaming ${source.name} at ${source.uri}", ex)
                val message = when (ex) {
                    is SecurityException -> "Android hasn’t granted rename access. Open this file again through Android Files."
                    is MediaRenameError -> ex.message
                    is MetadataError -> ex.message
                    else -> "The file couldn’t be renamed. Check the name and try again."
                }
                state = state.copy(renameError = message)
            } finally {
                state = state.copy(renaming = false)
            }
        }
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

    fun setExtractionFormat(format: AudioFormat?) {
        if (!state.busy) state = state.copy(extractionFormat = format)
    }

    fun setDefaultFormat(format: AudioFormat?) {
        if (state.busy) return
        preferences.edit().putString("format", format?.name).apply()
    }

    fun setDefaultAudioSaveFormat(format: AudioFormat?) {
        if (state.busy) return
        preferences.edit().putString("audioSaveFormat", format?.name).apply()
    }

    fun setAudioEncoding(encoding: AudioEncoding) {
        if (!state.busy) state = state.copy(audioEncoding = encoding)
    }

    fun preferAudioCopy(enabled: Boolean) {
        if (!state.busy) state = state.copy(preferAudioCopy = enabled)
    }

    fun preferVideoCopy(enabled: Boolean) {
        if (!state.busy) state = state.copy(preferVideoCopy = enabled)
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
        preferences.edit().remove(EXPORT_FOLDER_URI).remove(FOLDER_NAME).apply()
        previous?.let(recentFiles::retireExportFolder)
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
            preferences.edit().putString(EXPORT_FOLDER_URI, folder.uri.toString()).putString(FOLDER_NAME, folder.name).apply()
            state = state.copy(error = null)
            if (previous != null && previous != uri) recentFiles.retireExportFolder(previous)
            if (exportAfter) startExport()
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

        savedState[OUTPUT_IN_PROGRESS] = destination
        val cancellation = ExportCancellation()
        export = cancellation
        val copyReference = if (settings.preferVideoCopy) source.videoCopyStreams(settings.videoEncoding.format)?.firstOrNull() else null
        state = state.copy(progress = ExportProgress(0, 1, trackNumber = null, checkingCopy = copyReference != null),
            editedVideo = null, error = null)
        viewModelScope.launch {
            try {
                val candidate = copyReference?.index?.let { index ->
                    withContext(Dispatchers.IO) { streamCopy.plan(source, index.toInt(), edit, cancellation) }
                }
                val copyPlan = candidate?.takeIf { confirmCopies(listOf(it.adjustment("Video")), cancellation) && it.kept.isNotEmpty() }
                state = state.copy(progress = ExportProgress(0, 1, trackNumber = null))
                val output = withContext(Dispatchers.IO) {
                    videoEdits.saveAs(source, edit, destination, settings.videoEncoding, copyPlan, settings.preserveModified, cancellation) { fraction ->
                        updateProgress(cancellation, null, fraction)
                    }
                }
                recentFiles.record(output)
                state = state.copy(editedVideo = output)
            } catch (ex: CancellationException) {
                if (!cancellation.requested) throw ex
                withContext(Dispatchers.IO) { mediaAccess.removeEmptyDocument(destination) }
                state = state.copy(error = "Video save cancelled.")
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Saving edited video ${source.name} to $destination", ex)
                withContext(Dispatchers.IO) { mediaAccess.removeEmptyDocument(destination) }
                state = state.copy(error = "The edited video couldn’t be saved.")
            } finally {
                savedState.remove<Uri>(OUTPUT_IN_PROGRESS)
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

        if (destination != null) savedState[OUTPUT_IN_PROGRESS] = destination
        val cancellation = ExportCancellation()
        export = cancellation
        val compatible = if (settings.preferAudioCopy) tracks.filter { audioCodecFitsCopy(it.codec, settings.outputFormat(it)) } else emptyList()
        val timeline = settings.edit?.takeIf { it.changed }
        state = state.copy(
            progress = ExportProgress(0, tracks.size, tracks.first().number, checkingCopy = timeline != null && compatible.isNotEmpty()),
            result = null,
            error = null,
        )
        viewModelScope.launch {
            val outputs = mutableListOf<AudioOutput>()
            val failed = mutableListOf<Int>()
            val folderUri = if (destination == null) settings.folder?.uri else null
            folderUri?.let(recentFiles::retain)
            try {
                val candidates = withContext(Dispatchers.IO) {
                    compatible.mapNotNull { track ->
                        val plan = if (timeline == null) TimelineCopyPlan.WholeFile
                        else streamCopy.plan(source, track.index, timeline, cancellation)
                        plan?.let { track.index to it }
                    }.toMap()
                }
                val timing = tracks.mapNotNull { track ->
                    (candidates[track.index] as? TimelineCopyPlan.Cut)?.adjustment(track.label)
                }
                val copyPlans = if (confirmCopies(timing, cancellation)) {
                    candidates.filterValues { it !is TimelineCopyPlan.Cut || it.kept.isNotEmpty() }
                } else emptyMap()
                for ((offset, track) in tracks.withIndex()) {
                    cancellation.check()
                    state = state.copy(progress = ExportProgress(offset, tracks.size, track.number))
                    try {
                        val edit = settings.edit
                        val duration = if (edit?.changed == true) edit.kept.sumOf { it.length }
                            else track.durationMillis ?: source.durationMillis
                        val output = withContext(Dispatchers.IO) {
                            val progress: (Double) -> Unit = { time ->
                                if (duration != null && time > 0) {
                                    val fraction = (time / duration).toFloat().coerceIn(0f, 0.99f)
                                    updateProgress(cancellation, track.number, fraction)
                                }
                            }
                            if (destination == null) {
                                files.exportTrack(source, track, settings.outputFormat(track), settings.audioEncoding,
                                    settings.filenameTemplate, settings.folder, edit, copyPlans[track.index], settings.preserveModified,
                                    cancellation, progress)
                            } else {
                                files.saveAudioAs(source, track, settings.format, settings.audioEncoding, edit, copyPlans[track.index], destination,
                                    settings.preserveModified, cancellation, progress)
                            }
                        }
                        outputs += output
                        recentFiles.record(output)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        Log.e(LOG_TAG, "Exporting track ${track.number} from ${source.name}", ex)
                        failed += track.number
                    }
                }
            } catch (ex: CancellationException) {
                if (!cancellation.requested) throw ex
                if (destination != null) withContext(Dispatchers.IO) { mediaAccess.removeEmptyDocument(destination) }
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Preparing audio export from ${source.name}", ex)
                if (destination != null) withContext(Dispatchers.IO) { mediaAccess.removeEmptyDocument(destination) }
                failed += tracks.filterNot { it.number in failed }.map { it.number }
            } finally {
                folderUri?.let(recentFiles::release)
                if (destination != null) savedState.remove<Uri>(OUTPUT_IN_PROGRESS)
                export = null
                state = state.copy(
                    progress = null,
                    result = ExportResult(outputs, failed, cancellation.requested,
                        if (destination == null) settings.folderName else "Selected location"),
                )
            }
        }
    }

    private suspend fun confirmCopies(adjustments: List<CopyAdjustment>, cancellation: ExportCancellation): Boolean {
        cancellation.check()
        if (adjustments.none { it.addedUs > 0 || it.lostUs > 0 }) return true
        val decision = CompletableDeferred<Boolean?>()
        copyDecision = decision
        state = state.copy(copyAdjustments = adjustments)
        try {
            val result = decision.await()
            cancellation.check()
            return result == true
        } finally {
            copyDecision = null
            state = state.copy(copyAdjustments = null)
        }
    }

    fun chooseCopy(keepCopy: Boolean) {
        copyDecision?.complete(keepCopy)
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
        copyDecision?.complete(null)
    }

    override fun onCleared() {
        export?.cancel()
        openedUri?.let(recentFiles::release)
        openedUri = null
        recentRemoval?.let { recentFiles.release(it.file.uri) }
        preferences.unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onCleared()
    }
}

private fun TimelineCopyPlan.Cut.adjustment(label: String) = CopyAdjustment(label, addedUs, lostUs, kept.isNotEmpty())

private inline fun <reified T : Enum<T>> SharedPreferences.selection(key: String): T? {
    val saved = getString(key, null)
    return enumValues<T>().firstOrNull { it.name == saved }
}
