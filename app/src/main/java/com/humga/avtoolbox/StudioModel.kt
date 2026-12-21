package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.util.Log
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
private const val FOLDER_NAME = "folderName"
private const val FILENAME_TEMPLATE = "filenameTemplate"

internal data class StudioState(
    val source: SourceVideo? = null,
    val recentFiles: List<RecentFile> = emptyList(),
    val drafts: List<SavedDraft> = emptyList(),
    val draftAccessUri: Uri? = null,
    val presets: List<AudioPreset> = emptyList(),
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
    val locationOverride: ExportLocation? = null,
    val preparingExport: Boolean = false,
    val preparedExport: PreparedExport? = null,
    val lastExportId: String? = null,
    val choosingAudioDestination: Boolean = false,
    val choosingVideoDestination: Boolean = false,
    val renaming: Boolean = false,
    val renameError: String? = null,
    val error: String? = null,
    val edit: TimelineEdit? = null,
    val undoEdits: List<TimelineEdit> = emptyList(),
    val redoEdits: List<TimelineEdit> = emptyList(),
    val preserveModified: Boolean = true,
    val utc: Boolean = false,
    val preferAudioCopy: Boolean = true,
    val preferVideoCopy: Boolean = true,
) {
    val busy: Boolean
        get() = reading || preparingExport || preparedExport != null || choosingAudioDestination || choosingVideoDestination || renaming

    val hasVideoEdits: Boolean
        get() = source?.hasVideo == true && edit?.changed == true

    val folderName: String
        get() = folder?.name ?: if (Build.VERSION.SDK_INT >= 29) DEFAULT_FOLDER else "Choose a folder"

    val exportLocation: ExportLocation get() = locationOverride ?: ExportLocation(filenameTemplate, folder)
    val exportFolderName: String get() = exportLocation.folder?.name ?: if (Build.VERSION.SDK_INT >= 29) DEFAULT_FOLDER else "Choose a folder"
    val audioProfile: AudioProfile get() = AudioProfile(extractionFormat, audioEncoding, preferAudioCopy, exportLocation)
    val defaultProfile: AudioProfile get() = AudioProfile(defaultFormat, defaultAudioEncoding, true, ExportLocation(filenameTemplate, folder))

    fun outputFormat(track: AudioTrack): AudioFormat = if (source?.hasVideo == true) {
        extractionFormat ?: matchingAudioFormat(track.codec) ?: AudioFormat.MP3
    } else format
}

internal class StudioModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private val mediaAccess = MediaAccess(app)
    private val originalMedia = OriginalMedia(app)
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver
    private val recentFiles = RecentFiles(resolver, preferences)
    private val library = EditLibrary(preferences, recentFiles, mediaAccess::documentIdentity)
    private val folderFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private var preparation: ExportCancellation? = null
    private var pendingExport: PreparedExport? = null
    private var reviewedFolder: Uri? = null
    private var openedUri: Uri? = null
    val videoEncoders by lazy(::deviceVideoEncoders)

    var state by mutableStateOf(loadSettings())
        private set

    var externalMedia by mutableStateOf(savedState.get<Uri>(EXTERNAL_MEDIA_URI))
        private set

    var recentRemoval by mutableStateOf<RemovedRecentFile?>(null)
        private set

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == RETIRED_EXPORT_FOLDERS || key == PENDING_RECENT_GRANTS || key == EXPORT_HISTORY_REFERENCES || key == LIBRARY_REFERENCES) {
            return@OnSharedPreferenceChangeListener
        }
        state = when (key) {
            DISPLAY_UTC -> state.copy(utc = prefs.getBoolean(DISPLAY_UTC, false))
            EXPORT_FOLDER_URI, FOLDER_NAME -> state.copy(folder = savedFolder())
            FILENAME_TEMPLATE -> state.copy(filenameTemplate = savedFilenameTemplate())
            PRESERVE_MODIFIED -> state.copy(preserveModified = prefs.getBoolean(PRESERVE_MODIFIED, true))
            RECENT_FILES -> state.copy(recentFiles = recentFiles.load())
            EDIT_DRAFTS -> state.copy(drafts = library.drafts())
            AUDIO_PRESETS -> state.copy(presets = library.presets())
            else -> state.withEncodingDefaults()
        }
    }

    init {
        preferences.registerOnSharedPreferenceChangeListener(settingsListener)
    }

    private fun StudioState.withEncodingDefaults(): StudioState {
        val format = preferences.selection<AudioFormat>("format")
        val audio = AudioEncoding(
            preferences.selection<AudioQuality>("quality") ?: AudioQuality.STANDARD,
            sampleRate = preferences.selection<AppendSampleRate>("audioSampleRate"),
            channels = preferences.selection<AppendChannels>("audioChannels"),
            effects = defaultEffects("audio"),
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
                defaultEffects("editVideo"),
            ),
        ).compatible()
        return copy(defaultFormat = format, defaultAudioSaveFormat = preferences.selection<AudioFormat>("audioSaveFormat"),
            defaultAudioEncoding = audio, defaultVideoEncoding = video)
    }

    private fun defaultEffects(prefix: String) = AudioEffects(
        preferences.selection<JoinFade>("${prefix}JoinFade") ?: JoinFade.OFF,
        preferences.selection<LoudnessTarget>("${prefix}Loudness") ?: LoudnessTarget.OFF,
    )

    private fun loadSettings(): StudioState {
        return StudioState(
            recentFiles = recentFiles.load(),
            drafts = library.drafts(),
            presets = library.presets(),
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
                val draft = library.draft(uri)
                val alternateDraft = draft?.takeUnless { it.uri == uri }
                val canRekey = alternateDraft != null && (recentFiles.ensurePersistentRead(uri) || mediaAccess.isOwnedMedia(uri))
                if (!fromExternal && externalMedia == null) savedState.remove<Uri>(EXTERNAL_MEDIA_URI)
                recentFiles.record(source.uri, source.name, source.hasVideo, replaces = alternateDraft?.uri.takeIf { canRekey })
                recentRemoval?.takeIf { it.file.uri == uri }?.let { finishRecentRemoval(it, undo = false) }
                openedUri?.let(recentFiles::release)
                openedUri = uri
                opened = true
                val compatible = draft?.matches(source) == true
                if (canRekey && compatible) library.moveDraftAccess(alternateDraft, source)
                val fresh = freshEditor(source).copy(draftAccessUri = alternateDraft?.uri.takeUnless { canRekey })
                state = when {
                    draft == null -> fresh
                    compatible -> draft.restore(fresh, source).let { it.copy(videoEncoding = it.videoEncoding.compatible()) }
                    else -> fresh.copy(error = "This file changed. Check the timeline before making a new draft.")
                }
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

    private fun freshEditor(source: SourceVideo): StudioState {
        val tracks = if (source.hasVideo) source.tracks else source.tracks.take(1)
        return state.copy(source = source, draftAccessUri = null, selected = tracks.map { it.index }.toSet(),
            format = state.defaultAudioSaveFormat ?: matchingAudioFormat(source.tracks.firstOrNull()?.codec) ?: AudioFormat.MP3,
            extractionFormat = state.defaultFormat, audioEncoding = state.defaultAudioEncoding, videoEncoding = state.defaultVideoEncoding,
            lastExportId = null, preferAudioCopy = true, preferVideoCopy = true, locationOverride = null,
            edit = source.durationMillis?.let(::TimelineEdit), undoEdits = emptyList(), redoEdits = emptyList())
    }

    fun closeFile() {
        if (state.busy) return
        if (externalMedia == null) savedState.remove<Uri>(EXTERNAL_MEDIA_URI)
        openedUri?.let(recentFiles::release)
        openedUri = null
        state = state.copy(source = null, selected = emptySet(), edit = null, lastExportId = null, error = null,
            locationOverride = null, draftAccessUri = null, undoEdits = emptyList(), redoEdits = emptyList())
    }

    fun clearRenameError() {
        if (!state.renaming) state = state.copy(renameError = null)
    }

    fun renameFile(name: String, onRename: (Uri, SourceVideo) -> Unit) {
        val source = state.source ?: return
        if (state.busy || !validMediaName(name) || name == source.name) return
        if (!BackgroundExports.beginSourceWrite(source.uri)) {
            state = state.copy(renameError = "This file is busy. Try again after the export or edit finishes.")
            return
        }
        val preserveModified = state.preserveModified
        state = state.copy(renaming = true, renameError = null)
        viewModelScope.launch {
            try {
                val (before, renamed) = withContext(Dispatchers.IO) {
                    originalMedia.withoutPendingRecovery(source.uri) {
                        val latest = source.copy(modified = mediaAccess.modifiedMillis(source.uri))
                        latest to mediaAccess.rename(latest, name, preserveModified)
                    }
                }
                if (source.uri != renamed.uri) {
                    recentFiles.retain(renamed.uri)
                    openedUri = renamed.uri
                }
                recentFiles.record(renamed.uri, renamed.name, renamed.hasVideo, replaces = source.uri)
                if (source.uri != renamed.uri) recentFiles.release(source.uri)
                if (savedState.get<Uri>(EXTERNAL_MEDIA_URI) == source.uri) savedState[EXTERNAL_MEDIA_URI] = renamed.uri
                BackgroundExports.renamed(source.uri, renamed)
                val previousAlias = state.draftAccessUri
                val retainedAlias = previousAlias?.takeIf { alias ->
                    mediaAccess.documentIdentity(alias) == mediaAccess.documentIdentity(renamed.uri) &&
                        !recentFiles.ensurePersistentRead(renamed.uri) && !mediaAccess.isOwnedMedia(renamed.uri)
                }
                library.renameDraft(before, renamed, previousAlias, retainedAlias)
                state = state.copy(source = renamed, draftAccessUri = retainedAlias)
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
                BackgroundExports.endSourceWrite(source.uri)
                state = state.copy(renaming = false)
            }
        }
    }

    fun updateEdit(edit: TimelineEdit) {
        val previous = state.edit ?: return
        if (state.busy || previous == edit) return
        changeDraft(state.copy(edit = edit, undoEdits = (state.undoEdits + previous).takeLast(TIMELINE_UNDO_LIMIT),
            redoEdits = emptyList(), lastExportId = null))
    }

    fun undoEdit() {
        val current = state.edit ?: return
        val previous = state.undoEdits.lastOrNull() ?: return
        if (state.busy) return
        changeDraft(state.copy(edit = previous, undoEdits = state.undoEdits.dropLast(1),
            redoEdits = (state.redoEdits + current).takeLast(TIMELINE_UNDO_LIMIT), lastExportId = null))
    }

    fun redoEdit() {
        val current = state.edit ?: return
        val next = state.redoEdits.lastOrNull() ?: return
        if (state.busy) return
        changeDraft(state.copy(edit = next, redoEdits = state.redoEdits.dropLast(1),
            undoEdits = (state.undoEdits + current).takeLast(TIMELINE_UNDO_LIMIT), lastExportId = null))
    }

    private fun changeDraft(updated: StudioState) {
        if (updated == state) return
        state = updated
        val source = state.source ?: return
        val draft = EditDraft.capture(source, mediaAccess.documentIdentity(source.uri), state)
        library.saveDraft(draft.copy(uri = state.draftAccessUri ?: source.uri))
    }

    fun discardDraft(uri: Uri) {
        if (state.busy) return
        library.removeDraft(uri)
        val source = state.source
        if (source != null && (source.uri == uri || state.draftAccessUri == uri)) state = freshEditor(source).copy(error = null)
    }

    fun savePreset(name: String, useDefaults: Boolean = false) {
        val normalized = name.trim()
        if (state.busy || normalized.isEmpty()) return
        val profile = if (!useDefaults && state.source?.hasVideo == true) state.audioProfile else state.defaultProfile
        library.savePreset(normalized, profile)
    }

    fun applyPreset(preset: AudioPreset) {
        if (state.busy || state.source?.hasVideo != true) return
        val profile = preset.profile
        changeDraft(state.copy(extractionFormat = profile.format, audioEncoding = profile.encoding,
            preferAudioCopy = profile.preferCopy, locationOverride = profile.location, lastExportId = null))
    }

    fun removePreset(id: String) {
        library.removePreset(id)
    }

    fun useDefaultExportLocation() {
        if (!state.busy) changeDraft(state.copy(locationOverride = null))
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
        changeDraft(state.copy(selected = when {
            state.source?.hasVideo == false -> setOf(track.index)
            track.index in selected -> selected - track.index
            else -> selected + track.index
        }))
    }

    fun toggleAll() {
        if (state.busy) return
        val all = state.source?.tracks?.map { it.index }?.toSet().orEmpty()
        changeDraft(state.copy(selected = if (all == state.selected) emptySet() else all))
    }

    fun setFormat(format: AudioFormat) {
        if (!state.busy) changeDraft(state.copy(format = format))
    }

    fun setExtractionFormat(format: AudioFormat?) {
        if (!state.busy) changeDraft(state.copy(extractionFormat = format))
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
        if (!state.busy) changeDraft(state.copy(audioEncoding = encoding))
    }

    fun preferAudioCopy(enabled: Boolean) {
        if (!state.busy) changeDraft(state.copy(preferAudioCopy = enabled))
    }

    fun preferVideoCopy(enabled: Boolean) {
        if (!state.busy) changeDraft(state.copy(preferVideoCopy = enabled))
    }

    fun setDefaultAudioEncoding(encoding: AudioEncoding) {
        if (state.busy) return
        preferences.edit().putString("quality", encoding.quality.name)
            .putString("audioSampleRate", encoding.sampleRate?.name)
            .putString("audioChannels", encoding.channels?.name)
            .putString("audioJoinFade", encoding.effects.fade.name)
            .putString("audioLoudness", encoding.effects.loudness.name).apply()
    }

    fun setVideoEncoding(encoding: VideoEditEncoding) {
        if (!state.busy) changeDraft(state.copy(videoEncoding = encoding.compatible()))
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
            .putString("editVideoChannels", video.audio.channels?.name)
            .putString("editVideoJoinFade", video.audio.effects.fade.name)
            .putString("editVideoLoudness", video.audio.effects.loudness.name).apply()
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
            if (exportAfter) {
                state.locationOverride?.let { changeDraft(state.copy(locationOverride = it.copy(folder = folder))) }
                prepareExport(StudioExport.EXTRACT)
            }
        }
    }

    fun clearError() {
        state = state.copy(error = null)
    }


    fun prepareExport(operation: StudioExport) {
        val settings = state
        val source = settings.source ?: return
        if (settings.busy || settings.edit?.kept?.isEmpty() == true) return
        if (operation == StudioExport.VIDEO && !settings.hasVideoEdits) return
        if (operation != StudioExport.VIDEO && settings.selected.isEmpty()) return
        val token = ExportCancellation()
        preparation = token
        if (operation == StudioExport.EXTRACT) {
            reviewedFolder = settings.exportLocation.folder?.uri
            reviewedFolder?.let(recentFiles::retain)
        }
        state = state.copy(preparingExport = true, error = null)
        viewModelScope.launch {
            recentFiles.retain(source.uri)
            try {
                val plan = withContext(Dispatchers.IO) {
                    prepareStudioExport(getApplication(), operation, settings, source, token)
                }
                token.check()
                state = state.copy(preparedExport = plan)
            } catch (ex: CancellationException) {
                if (!token.requested) throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Preparing an export from ${source.name}", ex)
                state = state.copy(error = "The export summary couldn’t be prepared.")
            } catch (ex: LinkageError) {
                Log.e(LOG_TAG, "Loading the media engine for ${source.name}", ex)
                state = state.copy(error = "The media engine couldn’t start on this device.")
            } finally {
                recentFiles.release(source.uri)
                preparation = null
                if (state.preparedExport == null) releaseReviewedFolder()
                state = state.copy(preparingExport = false)
            }
        }
    }

    fun dismissExport() {
        preparation?.cancel()
        state = state.copy(preparedExport = null)
        if (!state.preparingExport) releaseReviewedFolder()
    }

    private fun releaseReviewedFolder() {
        reviewedFolder?.let(recentFiles::release)
        reviewedFolder = null
    }

    fun confirmExport(useCopy: Boolean): TagDestination? {
        val plan = state.preparedExport?.copy(useCopy = useCopy) ?: return null
        state = state.copy(preparedExport = null)
        if (plan.operation == StudioExport.EXTRACT) {
            try {
                queueExport(plan, null, null)
            } finally {
                releaseReviewedFolder()
            }
            return null
        }
        pendingExport = plan
        state = state.copy(choosingAudioDestination = plan.operation == StudioExport.AUDIO,
            choosingVideoDestination = plan.operation == StudioExport.VIDEO)
        return if (plan.operation == StudioExport.AUDIO) TagDestination(plan.plan.outputs.single().name, plan.settings.format.mimeType)
            else editedVideoDestination(plan.source, plan.settings.videoEncoding.format)
    }

    fun saveEditedAudio(uri: Uri?, folder: String? = null) = acceptDestination(StudioExport.AUDIO, uri, folder)

    fun saveEditedVideo(uri: Uri?, folder: String? = null) = acceptDestination(StudioExport.VIDEO, uri, folder)

    private fun acceptDestination(operation: StudioExport, uri: Uri?, folder: String?) {
        val plan = pendingExport
        if (plan?.operation != operation) {
            if (uri != null) viewModelScope.launch(Dispatchers.IO) { mediaAccess.removeEmptyDocument(uri) }
            return
        }
        pendingExport = null
        state = state.copy(choosingAudioDestination = false, choosingVideoDestination = false)
        if (uri != null) queueExport(plan, uri, folder)
    }

    private fun queueExport(prepared: PreparedExport, destination: Uri?, location: String?) {
        val app = getApplication<Application>()
        val settings = prepared.settings
        val source = prepared.source
        val plan = prepared.plan
        val inputs = listOfNotNull(source.uri, settings.exportLocation.folder?.uri.takeIf { destination == null })
        val destinationName = location ?: if (destination == null) plan.destination else "Selected location"
        val id = if (prepared.operation == StudioExport.VIDEO && destination != null) {
            BackgroundExports.enqueue(plan.title, source.name, destinationName, plan.outputs.map { it.name }, inputs, destination) {
                start(0)
                val copy = plan.outputs.single().copy.takeIf { prepared.useCopy } as? TimelineCopyPlan.Cut
                val output = withContext(Dispatchers.IO) {
                    VideoEdits(app).saveAs(source, checkNotNull(settings.edit), destination, settings.videoEncoding, copy,
                        settings.preserveModified, token, onProgress = { progress(0, it) }, journal = journal(0))
                }
                saved(0, output)
            }
        } else {
            val batch = prepared.audioBatch(automatic = destination == null)
            BackgroundExports.enqueue(plan.title, source.name, destinationName, plan.outputs.map { it.name }, inputs, destination,
                retry = batch.takeIf { destination == null }) {
                batch.export(app, this, batch.tracks.indices.toList(), destination, loaded = source)
            }
        }
        state = state.copy(lastExportId = id)
    }

    override fun onCleared() {
        preparation?.cancel()
        releaseReviewedFolder()
        openedUri?.let(recentFiles::release)
        openedUri = null
        recentRemoval?.let { recentFiles.release(it.file.uri) }
        preferences.unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onCleared()
    }
}

private inline fun <reified T : Enum<T>> SharedPreferences.selection(key: String): T? {
    val saved = getString(key, null)
    return enumValues<T>().firstOrNull { it.name == saved }
}
