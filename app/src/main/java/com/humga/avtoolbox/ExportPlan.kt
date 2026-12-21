package com.humga.avtoolbox

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

internal data class OutputPlan(
    val name: String,
    val format: String,
    val exactMillis: Long?,
    val copy: TimelineCopyPlan?,
    val reason: String,
    val exactBytes: Long?,
    val copyBytes: Long?,
) {
    val adjusted get() = (copy as? TimelineCopyPlan.Cut)?.takeIf { it.addedUs != 0L || it.lostUs != 0L }
    fun duration(useCopy: Boolean): Long? = if (useCopy && copy is TimelineCopyPlan.Cut) {
        (copy.kept.sumOf { it.lengthUs } + 500L) / 1_000
    } else exactMillis
}

internal data class ExportPlan(
    val title: String,
    val destination: String,
    val outputs: List<OutputPlan>,
    val defaultStorage: Boolean = false,
)

internal enum class StudioExport { EXTRACT, AUDIO, VIDEO }

internal data class PreparedExport(
    val operation: StudioExport,
    val settings: StudioState,
    val source: SourceVideo,
    val plan: ExportPlan,
    val tracks: List<AudioTrack> = emptyList(),
    val useCopy: Boolean = true,
)

internal suspend fun prepareStudioExport(
    context: Context,
    action: StudioExport,
    state: StudioState,
    source: SourceVideo,
    token: ExportCancellation,
): PreparedExport {
    val copy = TimelineStreamCopy(context)
    val timeline = state.edit?.takeIf { it.changed }
    val exactMillis = timeline?.kept?.sumOf { it.length }
    if (action == StudioExport.VIDEO) {
        val encoding = state.videoEncoding
        val sourceBitrate = source.info.bitrate?.toLongOrNull()
        val compatible = source.videoCopyStreams(encoding.format)
        val possible = state.preferVideoCopy && compatible != null
        val index = compatible?.firstOrNull()?.index?.toInt()
        val candidate = if (possible && index != null && timeline != null) copy.plan(source, index, timeline, token) else null
        val copyPlan = candidate?.takeIf { it.kept.isNotEmpty() }
        val reason = copyReason(state.preferVideoCopy, compatible != null, candidate, "The container can’t copy every selected stream.")
        val audioBitrate = source.tracks.size * encoding.audio.quality.bitrate * 1_000L
        val encodeBitrate = encoding.bitrate.kbps?.let { it * 1_000L + audioBitrate } ?: sourceBitrate
        val plan = OutputPlan(editedVideoDestination(source, encoding.format).name, encoding.format.label, exactMillis,
            copyPlan, reason, estimateBytes(encodeBitrate, exactMillis), estimateBytes(sourceBitrate, exactMillis))
        return PreparedExport(action, state, source, ExportPlan("Save edited video", PICK_LOCATION, listOf(plan)))
    }

    val tracks = source.tracks.filter { it.index in state.selected }
    val plans = tracks.map { track ->
        token.check()
        val format = state.outputFormat(track)
        val compatible = audioCodecFitsCopy(track.codec, format)
        val candidate = if (state.preferAudioCopy && compatible) {
            if (timeline == null) TimelineCopyPlan.WholeFile else copy.plan(source, track.index, timeline, token)
        } else null
        val copyPlan = candidate?.takeUnless { it is TimelineCopyPlan.Cut && it.kept.isEmpty() }
        val reason = copyReason(state.preferAudioCopy, compatible, candidate, "The source codec needs conversion to ${format.label}.")
        val name = if (action == StudioExport.EXTRACT) {
            exportName(state.filenameTemplate, source.name, track.number, track.language, format.extension)
        } else audioSaveName(source, format)
        val millis = exactMillis ?: track.durationMillis ?: source.durationMillis
        val inputBits = source.info.streams.orEmpty().firstOrNull { it.index?.toInt() == track.index }
            ?.allProperties?.optString("bit_rate")?.toLongOrNull()
        val encodeBits = audioBitrate(format, state.audioEncoding, track)
        OutputPlan(name, format.label, millis, copyPlan, reason, estimateBytes(encodeBits, millis), estimateBytes(inputBits, millis))
    }
    val extraction = action == StudioExport.EXTRACT
    val folder = state.folder?.uri
    val primaryStorage = folder == null || (folder.authority == "com.android.externalstorage.documents" &&
        DocumentsContract.getTreeDocumentId(folder).substringBefore(':').equals("primary", ignoreCase = true))
    val plan = ExportPlan(if (extraction) "Export audio tracks" else "Save edited audio",
        if (extraction) state.folderName else PICK_LOCATION, plans, extraction && primaryStorage)
    return PreparedExport(action, state, source, plan, tracks)
}

internal const val PICK_LOCATION = "Choose a folder and filename next"

private fun copyReason(enabled: Boolean, compatible: Boolean, copy: TimelineCopyPlan?, conversion: String): String = when {
    !compatible -> conversion
    !enabled -> "Re-encode is selected."
    copy == null -> "Couldn’t verify stream-copy boundaries."
    copy is TimelineCopyPlan.Cut && copy.kept.isEmpty() -> "No media remains after snapping to copy boundaries."
    else -> "Keeps original encoded data when validation passes."
}

internal fun estimateBytes(bitrate: Long?, millis: Long?): Long? {
    if (bitrate == null || millis == null || bitrate <= 0 || millis <= 0) return null
    return (bitrate / 8.0 * (millis / 1000.0)).toLong().coerceAtLeast(1)
}

private fun audioBitrate(format: AudioFormat, encoding: AudioEncoding, track: AudioTrack): Long? = when (format) {
    AudioFormat.WAV -> (encoding.channels?.count ?: track.channels ?: 2) *
        (encoding.sampleRate?.hz ?: track.sampleRate ?: 44_100) * 24L
    AudioFormat.FLAC -> null
    else -> encoding.quality.bitrate * 1_000L
}

internal fun storageWarning(context: Context, plan: ExportPlan, useCopy: Boolean): String? {
    val expected = plan.outputs.map { output ->
        val copying = useCopy && output.copy != null
        val length = output.duration(copying)
        if (copying && output.copyBytes != null && output.exactMillis != null && output.exactMillis > 0 && length != null) {
            (output.copyBytes.toDouble() * length / output.exactMillis).toLong()
        } else output.exactBytes
    }
    val largest = expected.filterNotNull().maxOrNull() ?: return null
    val cache = context.cacheDir.usableSpace
    val staging = if (useCopy && plan.outputs.any { it.copy is TimelineCopyPlan.Cut }) 2.0 * largest else largest.toDouble()
    if (cache > 0L && cache < staging * 1.10) return "Device storage may be too low to prepare these files."
    if (plan.defaultStorage) {
        val free = Environment.getExternalStorageDirectory().usableSpace
        val estimatedTotal = expected.filterNotNull().sumOf { it.toDouble() }
        if (free > 0L && free < (estimatedTotal + staging) * 1.10) {
            return "Device storage may be too low for the selected output files."
        }
    }
    return null
}

internal data class BatchTrack(val index: Int, val number: Int, val format: AudioFormat, val copy: TimelineCopyPlan?)

internal data class AudioBatch(
    val source: Uri,
    val modified: Long?,
    val tracks: List<BatchTrack>,
    val encoding: AudioEncoding,
    val template: String,
    val folder: ExportFolder?,
    val edit: TimelineEdit?,
    val preserveDate: Boolean,
) {
    suspend fun export(context: Context, task: ExportTask, slots: List<Int>, destination: Uri? = null, loaded: SourceVideo? = null) {
        val files = AudioFiles(context)
        val input = loaded ?: withContext(Dispatchers.IO) { files.inspect(source, expectVideo = null) }
        if (modified != null && input.modified != null && modified != input.modified) {
            throw MetadataError("The source file changed. Open it again to start a new export.")
        }
        for (slot in slots) {
            task.token.check()
            task.start(slot)
            val spec = tracks[slot]
            val track = input.tracks.firstOrNull { it.index == spec.index && it.number == spec.number }
            if (track == null) {
                task.failed(slot, "This audio track is no longer available.")
                continue
            }
            val duration = edit?.kept?.sumOf { it.length } ?: track.durationMillis ?: input.durationMillis
            try {
                val output = withContext(Dispatchers.IO) {
                    val progress: (Double) -> Unit = { time ->
                        if (duration != null && duration > 0 && time > 0) task.progress(slot, (time / duration).toFloat())
                    }
                    if (destination == null) {
                        files.exportTrack(input, track, spec.format, encoding, template, folder, edit, spec.copy, preserveDate,
                            task.token, progress, task.journal(slot))
                    } else {
                        files.saveAudioAs(input, track, spec.format, encoding, edit, spec.copy, destination, preserveDate,
                            task.token, progress, task.journal(slot))
                    }
                }
                task.saved(slot, output)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Exporting track ${track.number} from ${input.name}", ex)
                task.failed(slot, "This audio track couldn’t be saved.")
            }
        }
    }

    fun toJson(): JSONObject = JSONObject().put("uri", source.toString()).put("modified", modified)
        .put("quality", encoding.quality.name).put("rate", encoding.sampleRate?.name).put("channels", encoding.channels?.name)
        .put("template", template).put("folder", folder?.uri?.toString()).put("folderName", folder?.name)
        .put("preserve", preserveDate).put("edit", edit?.let { timeline ->
            JSONObject().put("duration", timeline.duration).put("start", timeline.window.start).put("end", timeline.window.end)
                .put("cuts", JSONArray(timeline.cuts.map { JSONArray(listOf(it.start, it.end)) }))
        }).put("tracks", JSONArray(tracks.map { track ->
            JSONObject().put("index", track.index).put("number", track.number).put("format", track.format.name)
                .put("whole", track.copy == TimelineCopyPlan.WholeFile)
                .put("copy", (track.copy as? TimelineCopyPlan.Cut)?.let { plan ->
                    JSONArray(plan.kept.map { JSONArray(listOf(it.startUs, it.endUs)) })
                })
        }))

    companion object {
        fun fromJson(json: JSONObject): AudioBatch {
            val edit = json.optJSONObject("edit")?.let { data ->
                TimelineEdit(data.getLong("duration"), MediaRange(data.getLong("start"), data.getLong("end")),
                    data.getJSONArray("cuts").readPairs { start, end -> MediaRange(start, end) })
            }
            val array = json.getJSONArray("tracks")
            val tracks = (0 until array.length()).map { index ->
                val track = array.getJSONObject(index)
                val cut = track.optJSONArray("copy")?.readPairs { start, end -> CopyInterval(start, end) }
                val plan = if (track.getBoolean("whole")) TimelineCopyPlan.WholeFile
                    else cut?.let { TimelineCopyPlan.Cut(it, 0, 0) }
                BatchTrack(track.getInt("index"), track.getInt("number"), AudioFormat.valueOf(track.getString("format")), plan)
            }
            val encoding = AudioEncoding(AudioQuality.valueOf(json.getString("quality")),
                json.optString("rate").nonBlank()?.let(AppendSampleRate::valueOf),
                json.optString("channels").nonBlank()?.let(AppendChannels::valueOf))
            return AudioBatch(Uri.parse(json.getString("uri")), json.optLong("modified", -1L).takeIf { it >= 0 }, tracks, encoding,
                json.getString("template"), json.optString("folder").nonBlank()?.let {
                    ExportFolder(Uri.parse(it), json.getString("folderName"))
                }, edit, json.getBoolean("preserve"))
        }
    }
}

private inline fun <T> JSONArray.readPairs(make: (Long, Long) -> T): List<T> = (0 until length()).map { index ->
    val item = getJSONArray(index)
    make(item.getLong(0), item.getLong(1))
}
