package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal enum class AppendKind(val label: String, val mimeTypes: List<String>) {
    VIDEO("Video", listOf("video/*")),
    AUDIO("Audio", listOf("audio/*", "application/ogg")),
}

internal data class AppendState(
    val kind: AppendKind = AppendKind.VIDEO,
    val items: List<SourceVideo> = emptyList(),
    val loading: Boolean = false,
    val running: Boolean = false,
    val cancelling: Boolean = false,
    val waiting: Boolean = false,
    val format: AudioFormat = AudioFormat.MP3,
    val progress: Float? = null,
    val output: AudioOutput? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || running || waiting
}

internal class AppendModel(app: Application) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private val access = MediaAccess(app)
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val cache = app.cacheDir
    private var operation: ExportCancellation? = null
    var state by mutableStateOf(AppendState())
        private set

    fun selectKind(kind: AppendKind) {
        if (!state.busy && state.items.isEmpty()) state = state.copy(kind = kind, output = null, error = null)
    }

    fun selectFormat(format: AudioFormat) {
        if (!state.busy) state = state.copy(format = format)
    }

    fun add(uris: List<Uri>) {
        if (state.busy || uris.isEmpty()) return
        val kind = state.kind
        state = state.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri ->
                        try {
                            files.inspect(uri, kind == AppendKind.VIDEO)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Log.e(LOG_TAG, "Reading append input $uri", ex)
                            null
                        }
                    }
                }
                state = state.copy(items = state.items + loaded, output = null,
                    error = if (loaded.size == uris.size) null else "Some selected files couldn’t be opened as ${kind.label.lowercase()}.")
            } catch (ex: LinkageError) {
                Log.e(LOG_TAG, "Loading the media engine for append", ex)
                state = state.copy(error = "The media engine couldn’t start on this device.")
            } finally {
                state = state.copy(loading = false)
            }
        }
    }

    fun move(index: Int, step: Int) {
        val items = state.items.toMutableList()
        val target = index + step
        if (state.busy || index !in items.indices || target !in items.indices) return
        items.add(target, items.removeAt(index))
        state = state.copy(items = items, output = null)
    }

    fun remove(index: Int) {
        if (!state.busy) state = state.copy(items = state.items.filterIndexed { i, _ -> i != index }, output = null)
    }

    fun destination(): TagDestination? {
        if (state.busy || state.items.size < 2) return null
        state = state.copy(waiting = true)
        return if (state.kind == AppendKind.VIDEO) TagDestination("Joined video.mp4", "video/mp4")
            else TagDestination("Joined audio.${state.format.extension}", state.format.mimeType)
    }

    fun save(uri: Uri?) {
        val snapshot = state
        if (!snapshot.waiting) return
        state = state.copy(waiting = false)
        if (uri == null) return
        val token = ExportCancellation()
        operation = token
        state = state.copy(running = true, cancelling = false, progress = null, output = null, error = null)
        viewModelScope.launch {
            try {
                val output = withContext(Dispatchers.IO) { append(snapshot, uri, token) }
                state = state.copy(output = output)
            } catch (ex: CancellationException) {
                if (!token.requested) throw ex
                state = state.copy(error = "Append cancelled.")
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Appending ${snapshot.items.size} files to $uri", ex)
                state = state.copy(error = ex.message.takeIf { ex is MetadataError } ?: "The files couldn’t be appended.")
            } finally {
                operation = null
                state = state.copy(running = false, cancelling = false, progress = null)
            }
        }
    }

    private suspend fun append(settings: AppendState, uri: Uri, token: ExportCancellation): AudioOutput {
        if (settings.items.any { it.uri == uri }) throw MetadataError("Choose a new output file.")
        val video = settings.kind == AppendKind.VIDEO
        val format = settings.format
        val name = if (video) "Joined video.mp4" else "Joined audio.${format.extension}"
        val mime = if (video) "video/mp4" else format.mimeType
        var temp: File? = null
        try {
            val staged = File.createTempFile("joining-", ".${if (video) "mp4" else format.extension}", cache)
            temp = staged
            val args = mutableListOf("-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-abort_on", "empty_output+empty_output_stream", "-filter_complex_threads", "2")
            for (item in settings.items) {
                args += listOf("-protocol_whitelist", "saf", "-i", access.inputParameter(item.uri))
            }
            val audioCount = if (video) settings.items.maxOf { it.tracks.size } else 1
            args += listOf("-filter_complex", appendGraph(settings, audioCount), "-map_metadata", "-1", "-map_chapters", "-1")
            if (video) args += listOf("-map", "[video]", "-c:v", "mpeg4", "-q:v", "3", "-threads:v", "2", "-movflags", "+faststart")
            if (audioCount > 0) {
                repeat(audioCount) { args += listOf("-map", "[audio$it]") }
                args += listOf("-c:a", if (video) "aac" else format.encoder)
                if (video || format in listOf(AudioFormat.MP3, AudioFormat.OPUS)) args += listOf("-b:a", "192k")
                if (!video && format == AudioFormat.VORBIS) args += listOf("-q:a", "6")
                if (!video && format == AudioFormat.MP3) args += listOf("-id3v2_version", "4")
            }
            val ogg = !video && format in listOf(AudioFormat.VORBIS, AudioFormat.OPUS)
            val container = if (ogg) TagContainer.OGG else TagContainer.MP3
            val first = settings.items.first()
            val tags = if (video) textTags(container, first.tags)
                else textTags(container, first.tags) + textTags(container, first.tracks.firstOrNull()?.tags)
            for ((key, value) in tags) args += listOf(if (ogg) "-metadata:s:a:0" else "-metadata", "$key=$value")
            if (video) first.tracks.forEachIndexed { index, track ->
                track.language?.let { args += listOf("-metadata:s:a:$index", "language=$it") }
                track.title?.let { args += listOf("-metadata:s:a:$index", "handler_name=$it") }
            }
            args += listOf("-f", if (video) "mp4" else format.muxer, staged.absolutePath)
            val durations = settings.items.mapNotNull { it.durationMillis }
            val total = durations.sum().takeIf { durations.size == settings.items.size && it > 0 }
            val session = runFfmpeg(args, token) { time ->
                if (total != null && time > 0) viewModelScope.launch {
                    if (operation === token && !state.cancelling) {
                        state = state.copy(progress = (time / total).toFloat().coerceIn(0f, .99f))
                    }
                }
            }
            token.check()
            if (!ReturnCode.isSuccess(session.returnCode) || staged.length() == 0L) {
                throw IOException("FFmpeg append failed (code ${session.returnCode}). " +
                    "${session.failStackTrace.orEmpty()} ${session.output.orEmpty()}")
            }
            val info = probeMedia(staged.absolutePath, name)
            val streams = info.streams.orEmpty()
            if (streams.count { it.type == "audio" } != audioCount ||
                (video && streams.none { it.type == "video" && !it.isAttachedPicture })) {
                throw IOException("The appended file did not contain the expected streams")
            }
            val date = first.modified.takeIf { preferences.getBoolean(PRESERVE_MODIFIED, true) }
            return access.publishDocument(staged, uri, name, mime, date, token)
        } catch (ex: Exception) {
            access.deleteIncomplete(uri, ex)
            throw ex
        } finally {
            temp?.delete()
        }
    }

    fun cancel() {
        if (state.running) state = state.copy(cancelling = true)
        operation?.cancel()
    }

    fun clearError() { state = state.copy(error = null) }

    override fun onCleared() {
        operation?.cancel()
        super.onCleared()
    }
}

private fun appendGraph(settings: AppendState, audioCount: Int): String {
    val video = settings.kind == AppendKind.VIDEO
    val first = settings.items.first().videoStream
    val rotation = first?.allProperties?.optJSONArray("side_data_list")?.let { data ->
        (0 until data.length()).firstNotNullOfOrNull { i ->
            data.optJSONObject(i)?.takeIf { it.has("rotation") }?.optInt("rotation")
        }
    } ?: 0
    val sideways = rotation % 180 != 0
    val pixelAspect = first?.allProperties?.optString("sample_aspect_ratio")?.split(':', limit = 2)
    val numerator = pixelAspect?.getOrNull(0)?.toIntOrNull() ?: 0
    val denominator = pixelAspect?.getOrNull(1)?.toIntOrNull() ?: 0
    val pixelWidth = if (numerator > 0 && denominator > 0) numerator.toDouble() / denominator else 1.0
    val displayWidth = ((first?.width ?: 1280L) * pixelWidth).coerceAtLeast(2.0)
    val displayHeight = (first?.height ?: 720L).toDouble().coerceAtLeast(2.0)
    val firstWidth = if (sideways) displayHeight else displayWidth
    val firstHeight = if (sideways) displayWidth else displayHeight
    val scale = minOf(1.0, 1920.0 / maxOf(firstWidth, firstHeight))
    val width = ((firstWidth * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    val height = ((firstHeight * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    val graph = mutableListOf<String>()
    val segments = StringBuilder()
    settings.items.forEachIndexed { i, source ->
        val videoStream = source.videoStream
        val duration = if (video) videoStream?.allProperties?.optString("duration").toMillis()
            ?: source.durationMillis else null
        val fileStart = source.info.startTime?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        val videoStart = videoStream?.allProperties?.optString("start_time")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() } ?: fileStart
        val videoOffset = ((videoStart - fileStart) * 1000).roundToLong()
        if (video) {
            val stream = videoStream ?: throw MetadataError("Choose video files for video append.")
            graph += "[$i:${stream.index}]scale=$width:$height:force_original_aspect_ratio=decrease:" +
                "force_divisible_by=2:reset_sar=1,pad=$width:$height:(ow-iw)/2:(oh-ih)/2,fps=30,format=yuv420p," +
                "settb=AVTB,setpts=PTS-STARTPTS[v$i]"
            segments.append("[v$i]")
        }
        repeat(audioCount) { track ->
            val stream = source.tracks.getOrNull(track)
            val filters = if (stream == null) {
                if (duration == null) throw MetadataError("A silent video needs a known duration to append with audio.")
                "anullsrc=r=48000:cl=stereo,atrim=duration=${ffmpegTime(duration)}"
            } else {
                val resample = if (video) {
                    "asetpts=PTS-(${ffmpegTime(videoOffset)})/TB,aresample=48000:async=1:first_pts=0"
                } else {
                    "aresample=48000"
                }
                val fit = if (duration != null) ",apad,atrim=duration=${ffmpegTime(duration)}" else ""
                "[$i:${stream.index}]$resample,aformat=channel_layouts=stereo$fit"
            }
            graph += "$filters,asetpts=PTS-STARTPTS[a${i}_$track]"
            segments.append("[a${i}_$track]")
        }
    }
    val videoLabel = if (video) "[video]" else ""
    val audioLabels = (0 until audioCount).joinToString("") { "[audio$it]" }
    graph += "${segments}concat=n=${settings.items.size}:v=${if (video) 1 else 0}:" +
        "a=$audioCount$videoLabel$audioLabels"
    return graph.joinToString(";")
}
