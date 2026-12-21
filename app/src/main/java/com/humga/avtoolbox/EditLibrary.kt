package com.humga.avtoolbox

import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val EDIT_DRAFTS = "editDrafts"
internal const val AUDIO_PRESETS = "audioPresets"
internal const val LIBRARY_REFERENCES = "editLibraryReferences"
internal const val TIMELINE_UNDO_LIMIT = 24

internal data class ExportLocation(
    val template: String = DEFAULT_TEMPLATE,
    val folder: ExportFolder? = null,
)

internal data class AudioProfile(
    val format: AudioFormat?,
    val encoding: AudioEncoding,
    val preferCopy: Boolean,
    val location: ExportLocation,
)

internal data class AudioPreset(val id: String, val name: String, val profile: AudioProfile)

internal data class SavedDraft(val uri: Uri, val name: String, val hasVideo: Boolean)

internal data class EditDraft(
    val uri: Uri,
    val identity: Uri,
    val name: String,
    val duration: Long?,
    val modified: Long?,
    val hasVideo: Boolean,
    val selected: Set<Int>,
    val format: AudioFormat,
    val profile: AudioProfile,
    val hasLocationOverride: Boolean,
    val video: VideoEditEncoding,
    val preferVideoCopy: Boolean,
    val edit: TimelineEdit?,
    val undo: List<TimelineEdit>,
    val redo: List<TimelineEdit>,
) {
    fun matches(source: SourceVideo): Boolean {
        if (hasVideo != source.hasVideo || duration != source.durationMillis) return false
        val before = modified ?: return true
        val current = source.modified ?: return true
        if (before == current) return true
        return (before % 1_000L == 0L || current % 1_000L == 0L) && before / 1_000L == current / 1_000L
    }

    fun restore(state: StudioState, source: SourceVideo): StudioState {
        val available = source.tracks.map { it.index }.toSet()
        val selection = selected.intersect(available)
        val retainedSelection = if (!hasVideo && selection.isEmpty()) available.take(1).toSet() else selection
        return state.copy(selected = retainedSelection, format = format, extractionFormat = profile.format,
            audioEncoding = profile.encoding, videoEncoding = video,
            preferAudioCopy = profile.preferCopy, preferVideoCopy = preferVideoCopy,
            locationOverride = profile.location.takeIf { hasLocationOverride },
            edit = edit ?: state.edit, undoEdits = undo, redoEdits = redo)
    }

    companion object {
        fun capture(source: SourceVideo, identity: Uri, state: StudioState) = EditDraft(
            source.uri, identity, source.name, source.durationMillis, source.modified, source.hasVideo, state.selected, state.format,
            state.audioProfile, state.locationOverride != null, state.videoEncoding, state.preferVideoCopy,
            state.edit, state.undoEdits, state.redoEdits,
        )
    }
}

internal class EditLibrary(
    private val preferences: SharedPreferences,
    private val recent: RecentFiles,
    private val identity: (Uri) -> Uri,
) {
    fun drafts(): List<SavedDraft> = readEntries(EDIT_DRAFTS) {
        val uri = Uri.parse(it.getString("uri"))
        SavedDraft(uri, it.optString("name").nonBlank() ?: "Saved media", it.getBoolean("video"))
    }

    fun draft(uri: Uri): EditDraft? {
        val entries = readDrafts()
        entries.firstOrNull { it.uri == uri }?.let { return it }
        val target = identity(uri)
        return entries.firstOrNull { it.identity == target || identity(it.uri) == target }
    }

    fun saveDraft(draft: EditDraft) {
        val others = readDrafts().filterNot { it.uri == draft.uri || it.identity == draft.identity ||
            (it.identity.authority != draft.identity.authority && identity(it.uri) == draft.identity) }
        write(drafts = listOf(draft) + others)
    }

    fun moveDraftAccess(draft: EditDraft, source: SourceVideo) {
        if (draft.uri == source.uri) return
        replaceAccess(draft.copy(modified = source.modified), source)
    }

    fun renameDraft(source: SourceVideo, renamed: SourceVideo, previousAlias: Uri?, retainedAlias: Uri?) {
        val draft = draft(previousAlias ?: source.uri) ?: return
        val stamp = if (draft.matches(source)) renamed.modified else draft.modified
        replaceAccess(draft.copy(modified = stamp), renamed.copy(uri = retainedAlias ?: renamed.uri))
    }

    private fun replaceAccess(draft: EditDraft, source: SourceVideo) {
        val current = identity(source.uri)
        val others = readDrafts().filterNot { it.uri == draft.uri || it.uri == source.uri || it.identity == current }
        write(drafts = listOf(draft.copy(uri = source.uri, identity = current, name = source.name)) + others)
    }

    fun removeDraft(uri: Uri) {
        write(drafts = readDrafts().filterNot { it.uri == uri })
    }

    fun presets(): List<AudioPreset> = readEntries(AUDIO_PRESETS) {
        AudioPreset(it.getString("id"), it.getString("name"), it.getJSONObject("profile").readProfile())
    }

    fun savePreset(name: String, profile: AudioProfile) {
        val existing = presets()
        val match = existing.firstOrNull { it.name.equals(name, ignoreCase = true) }
        val item = AudioPreset(match?.id ?: UUID.randomUUID().toString(), name, profile)
        write(presets = (existing.filterNot { it.id == item.id } + item).sortedBy { it.name.lowercase() })
    }

    fun removePreset(id: String) {
        write(presets = presets().filterNot { it.id == id })
    }

    private fun readDrafts(): List<EditDraft> = readEntries(EDIT_DRAFTS) { json ->
        val selected = json.getJSONArray("selected")
        val uri = Uri.parse(json.getString("uri"))
        val key = json.optString("identity").nonBlank()?.let(Uri::parse) ?: uri
        EditDraft(uri, key, json.optString("name").nonBlank() ?: "Saved media",
            json.optionalLong("duration"), json.optionalLong("modified"),
            json.getBoolean("video"), (0 until selected.length()).map { selected.getInt(it) }.toSet(),
            AudioFormat.valueOf(json.getString("format")), json.getJSONObject("profile").readProfile(),
            json.optBoolean("hasLocationOverride"), json.getJSONObject("videoEncoding").readVideoEncoding(),
            json.optBoolean("copyVideo", true), json.optJSONObject("edit")?.readTimeline(),
            json.optJSONArray("undo").readTimelines(), json.optJSONArray("redo").readTimelines())
    }

    private fun <T> readEntries(key: String, read: (JSONObject) -> T): List<T> {
        return try {
            val values = JSONArray(preferences.getString(key, null) ?: "[]")
            (0 until values.length()).mapNotNull { index ->
                try {
                    read(values.getJSONObject(index))
                } catch (ex: Exception) {
                    Log.w(LOG_TAG, "Reading saved entry $index for $key", ex)
                    null
                }
            }
        } catch (ex: Exception) {
            Log.w(LOG_TAG, "Reading $key", ex)
            emptyList()
        }
    }

    private fun write(drafts: List<EditDraft>? = null, presets: List<AudioPreset>? = null) {
        val effectiveDrafts = drafts ?: readDrafts()
        val effectivePresets = presets ?: presets()
        val references = (effectiveDrafts.map { it.uri.toString() } +
            effectivePresets.mapNotNull { it.profile.location.folder?.uri?.toString() } +
            effectiveDrafts.mapNotNull { draft ->
                draft.profile.location.folder?.uri?.toString().takeIf { draft.hasLocationOverride }
            }).toSet()
        val previous = preferences.getStringSet(LIBRARY_REFERENCES, emptySet()).orEmpty()
        val editor = preferences.edit().putStringSet(LIBRARY_REFERENCES, references)
        if (drafts != null) editor.putString(EDIT_DRAFTS, JSONArray(drafts.map(::writeDraft)).toString())
        if (presets != null) editor.putString(AUDIO_PRESETS, JSONArray(presets.map {
            JSONObject().put("id", it.id).put("name", it.name).put("profile", it.profile.toJson())
        }).toString())
        editor.apply()
        if (previous != references) recent.releaseUnusedReferences((previous - references).map(Uri::parse))
    }

    private fun writeDraft(draft: EditDraft) = JSONObject()
        .put("uri", draft.uri.toString()).put("identity", draft.identity.toString())
        .put("name", draft.name).put("duration", draft.duration).put("modified", draft.modified)
        .put("video", draft.hasVideo).put("selected", JSONArray(draft.selected.toList()))
        .put("format", draft.format.name).put("profile", draft.profile.toJson()).put("hasLocationOverride", draft.hasLocationOverride)
        .put("videoEncoding", draft.video.toJson()).put("copyVideo", draft.preferVideoCopy)
        .put("edit", draft.edit?.toJson()).put("undo", JSONArray(draft.undo.map { it.toJson() }))
        .put("redo", JSONArray(draft.redo.map { it.toJson() }))
}

private fun AudioProfile.toJson() = JSONObject()
    .put("format", format?.name).put("audio", encoding.toJson()).put("copy", preferCopy)
    .put("template", location.template).put("folder", location.folder?.uri?.toString()).put("folderName", location.folder?.name)

private fun JSONObject.readProfile() = AudioProfile(enumOrNull<AudioFormat>("format"),
    getJSONObject("audio").readAudioEncoding(), optBoolean("copy", true),
    ExportLocation(getString("template"), optString("folder").nonBlank()?.let {
        ExportFolder(Uri.parse(it), getString("folderName"))
    }))

internal fun AudioEncoding.toJson() = JSONObject()
    .put("quality", quality.name).put("rate", sampleRate?.name).put("channels", channels?.name)
    .put("fade", effects.fade.name).put("loudness", effects.loudness.name)

internal fun JSONObject.readAudioEncoding() = AudioEncoding(
    enumOrNull<AudioQuality>("quality") ?: AudioQuality.STANDARD,
    enumOrNull<AppendSampleRate>("rate"), enumOrNull<AppendChannels>("channels"),
    AudioEffects(enumOrNull<JoinFade>("fade") ?: JoinFade.OFF,
        enumOrNull<LoudnessTarget>("loudness") ?: LoudnessTarget.OFF),
)

private fun VideoEditEncoding.toJson() = JSONObject()
    .put("format", format.name).put("codec", codec?.name).put("bitrate", bitrate.name).put("resolution", resolution.name)
    .put("frameRate", frameRate.name).put("audioCodec", audioCodec.name).put("audio", audio.toJson())

private fun JSONObject.readVideoEncoding() = VideoEditEncoding(
    AppendVideoFormat.valueOf(getString("format")), enumOrNull<AppendVideoCodec>("codec"),
    AppendVideoBitrate.valueOf(getString("bitrate")), AppendResolution.valueOf(getString("resolution")),
    AppendFrameRate.valueOf(getString("frameRate")), AppendVideoAudio.valueOf(getString("audioCodec")),
    getJSONObject("audio").readAudioEncoding(),
)

internal fun TimelineEdit.toJson() = JSONObject().put("duration", duration).put("start", window.start).put("end", window.end)
    .put("cuts", JSONArray(cuts.map { JSONArray(listOf(it.start, it.end)) }))

internal fun JSONObject.readTimeline(): TimelineEdit {
    val duration = getLong("duration")
    val start = getLong("start")
    val end = getLong("end")
    require(duration > 0 && start in 0 until end && end <= duration)
    val values = getJSONArray("cuts")
    val cuts = (0 until values.length()).map { index ->
        val range = values.getJSONArray(index)
        val left = range.getLong(0)
        val right = range.getLong(1)
        require(left in 0 until right && right <= duration)
        MediaRange(left, right)
    }
    return TimelineEdit(duration, MediaRange(start, end), cuts)
}

private fun JSONArray?.readTimelines(): List<TimelineEdit> =
    if (this == null) emptyList() else (0 until minOf(length(), TIMELINE_UNDO_LIMIT)).map { getJSONObject(it).readTimeline() }

private fun JSONObject.optionalLong(key: String): Long? = optLong(key, -1L).takeIf { it >= 0L }

private inline fun <reified T : Enum<T>> JSONObject.enumOrNull(key: String): T? {
    val value = optString(key)
    return enumValues<T>().firstOrNull { it.name == value }
}
