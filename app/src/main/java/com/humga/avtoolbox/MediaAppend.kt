package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StreamInformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

internal enum class AppendKind(val label: String, val mimeTypes: List<String>) {
    VIDEO("Video", listOf("video/*")),
    AUDIO("Audio", listOf("audio/*", "application/ogg")),
}

internal data class AppendState(
    val kind: AppendKind = AppendKind.VIDEO,
    val items: List<SourceVideo> = emptyList(),
    val loading: Boolean = false,
    val waiting: Boolean = false,
    val format: AudioFormat = AudioFormat.MP3,
    val videoFormat: AppendVideoFormat = AppendVideoFormat.MP4,
    val encoding: AppendEncoding = AppendEncoding(),
    val lastExportId: String? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || waiting
    val target: TagDestination
        get() = if (kind == AppendKind.VIDEO) TagDestination("Joined video.${videoFormat.extension}", videoFormat.mime)
            else TagDestination("Joined audio.${format.extension}", format.mimeType)
    val muxer: String get() = if (kind == AppendKind.VIDEO) videoFormat.muxer else format.muxer
    val sampleRate: Int get() = if (usesOpus) AppendSampleRate.RATE_48000.hz else encoding.sampleRate.hz
}

internal class AppendModel(app: Application) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private var allowCopy = true
    val videoEncoders by lazy { deviceVideoEncoders() }
    var state by mutableStateOf(AppendState())
        private set

    fun selectKind(kind: AppendKind) {
        if (!state.busy && state.items.isEmpty()) state = state.copy(kind = kind, lastExportId = null, error = null)
    }

    fun selectFormat(format: AudioFormat) {
        if (!state.busy) state = state.copy(format = format, lastExportId = null)
    }

    fun selectVideoFormat(format: AppendVideoFormat) {
        if (state.busy) return
        val encoding = state.encoding
        val video = encoding.videoCodec.takeIf { it.available(format, videoEncoders) } ?: AppendVideoCodec.MPEG4
        val audio = encoding.videoAudio.takeIf { it.available(format) } ?: AppendVideoAudio.AAC
        state = state.copy(videoFormat = format, encoding = encoding.copy(videoCodec = video, videoAudio = audio), lastExportId = null)
    }

    fun setEncoding(encoding: AppendEncoding) {
        if (!state.busy) state = state.copy(encoding = encoding, lastExportId = null)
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
                            files.inspect(uri, kind == AppendKind.VIDEO, includeStreamHashes = true)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            Log.e(LOG_TAG, "Reading append input $uri", ex)
                            null
                        }
                    }
                }
                state = state.copy(items = state.items + loaded, lastExportId = null,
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
        state = state.copy(items = items, lastExportId = null)
    }

    fun remove(index: Int) {
        if (!state.busy) state = state.copy(items = state.items.filterIndexed { i, _ -> i != index }, lastExportId = null)
    }

    fun destination(useCopy: Boolean): TagDestination? {
        if (state.busy || state.items.size < 2) return null
        allowCopy = useCopy
        state = state.copy(waiting = true)
        return state.target
    }


    fun save(uri: Uri?, folder: String? = null) {
        val snapshot = state
        if (!snapshot.waiting) {
            if (uri != null) viewModelScope.launch(Dispatchers.IO) { MediaAccess(getApplication<Application>()).removeEmptyDocument(uri) }
            return
        }
        state = state.copy(waiting = false)
        if (uri == null) return
        val app = getApplication<Application>()
        val useCopy = allowCopy
        val preserve = app.getSharedPreferences("studio", Context.MODE_PRIVATE).getBoolean(PRESERVE_MODIFIED, true)
        val id = BackgroundExports.enqueue("Append ${snapshot.kind.label.lowercase()}",
            "${snapshot.items.first().name} and ${snapshot.items.size - 1} more", folder ?: "Selected location",
            listOf(snapshot.target.name), snapshot.items.map { it.uri }, uri) {
            start(0)
            val output = withContext(Dispatchers.IO) {
                AppendProcessor(app).append(snapshot, uri, token, useCopy, preserve,
                    update = { progress(0, it) }, journal = journal(0))
            }
            saved(0, output)
        }
        state = state.copy(lastExportId = id)
    }

    fun clearError() { state = state.copy(error = null) }
}

private class AppendProcessor(context: Context) {
    private val files = AudioFiles(context)
    private val access = MediaAccess(context)
    private val resolver = context.contentResolver
    private val cache = context.cacheDir

    suspend fun append(settings: AppendState, uri: Uri, token: ExportCancellation, allowCopy: Boolean,
        preserve: Boolean, update: (Float) -> Unit, journal: OutputJournal): AudioOutput {
        if (settings.items.any { it.uri == uri }) throw MetadataError("Choose a new output file.")
        val target = settings.target
        val inputs = mutableListOf<AppendInput>()
        var temp: File? = null
        try {
            // A selected document can be replaced before saving. Probe and render the same
            // open descriptors so decisions never depend on the file picker's earlier probe.
            val sources = settings.items.map { item ->
                val input = openInput(item, token)
                inputs += input
                val info = probeMedia(input.url, item.name, includeStreamHashes = true, inputOptions = input.options)
                files.describe(item.uri, item.name, info, settings.kind == AppendKind.VIDEO)
            }
            val current = settings.copy(items = sources)
            val durations = sources.mapNotNull { it.durationMillis }
            val total = durations.sum().takeIf { durations.size == sources.size && it > 0 }
            val staged = File.createTempFile("joining-", ".${target.name.substringAfterLast('.')}", cache)
            temp = staged
            val copyStreams = if (allowCopy && !current.audioEffectsActive) appendCopyStreams(current) else null
            val copied = copyStreams != null && tryCopy(current, inputs, copyStreams, staged, token, total, update)
            if (!copied) {
                encode(current, inputs, staged, token, total, update)
            }
            val date = sources.first().modified.takeIf { preserve }
            return access.publish(staged,
                PendingOutput(uri, target.name, target.mimeType, staged.length(), date, copied), token, journal)
        } finally {
            for (input in inputs) {
                try {
                    input.close()
                } catch (ex: IOException) {
                    Log.w(LOG_TAG, "Closing append input", ex)
                }
            }
            temp?.delete()
        }
    }

    private suspend fun tryCopy(
        settings: AppendState,
        inputs: List<AppendInput>,
        streams: List<StreamInformation>,
        staged: File,
        token: ExportCancellation,
        total: Long?,
        update: (Float) -> Unit,
    ): Boolean {
        var manifest: File? = null
        try {
            token.check()
            manifest = File.createTempFile("append-", ".ffconcat", cache)
            inputs.forEach(AppendInput::rewind)
            writeAppendManifest(manifest, inputs)
            val args = appendArguments() + listOf(
                "-f", "concat", "-safe", "0", "-auto_convert", "0", "-protocol_whitelist", "file,fd",
                "-i", manifest.absolutePath,
            ) + streams.flatMap { listOf("-map", "0:${it.index}") } + listOf("-c", "copy")
            process(settings, AppendMethod.COPY, args, staged, token, total, update)
            val output = probeMedia(staged.absolutePath, settings.target.name)
            if (!appendCopyMatches(streams, output.streams.orEmpty())) {
                throw IOException("Stream copy changed the selected streams")
            }
            if (total != null) {
                val actual = output.duration.toMillis() ?: throw IOException("Could not verify stream-copy duration")
                val tolerance = maxOf(250L, settings.items.size * 50L)
                if (actual !in (total - tolerance)..(total + tolerance)) {
                    throw IOException("Stream copy produced $actual ms instead of about $total ms")
                }
            }
            return true
        } catch (ex: IOException) {
            token.check()
            Log.w(LOG_TAG, "Trying re-encoding after stream copy was unsuccessful", ex)
            return false
        } finally {
            manifest?.delete()
        }
    }

    private fun openInput(item: SourceVideo, token: ExportCancellation): AppendInput {
        token.check()
        val descriptor = resolver.openFileDescriptor(item.uri, "r")
            ?: throw IOException("Could not open ${item.name} for append")
        // FFmpeg's fd protocol is seekable for regular files and avoids calling the
        // Android provider from a concat worker thread.
        if (isSeekableFile(descriptor)) return AppendInput.Descriptor(descriptor)
        var cached: File? = null
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { source ->
                val suffix = item.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,8}")) }
                    ?: "media"
                val local = File.createTempFile("append-input-", ".$suffix", cache)
                cached = local
                local.outputStream().use { copyMedia(source, it, token) }
                AppendInput.CachedFile(local)
            }
        } catch (ex: Exception) {
            cached?.delete()
            throw ex
        }
    }

    private fun isSeekableFile(descriptor: ParcelFileDescriptor): Boolean = try {
        OsConstants.S_ISREG(Os.fstat(descriptor.fileDescriptor).st_mode) &&
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET) == 0L
    } catch (ex: ErrnoException) {
        Log.d(LOG_TAG, "Checking whether the append input is seekable", ex)
        false
    }

    private suspend fun encode(
        settings: AppendState,
        inputs: List<AppendInput>,
        staged: File,
        token: ExportCancellation,
        total: Long?,
        update: (Float) -> Unit,
    ) {
        val video = settings.kind == AppendKind.VIDEO
        val geometry = if (video) {
            videoGeometry(settings.items.first().videoStream, settings.encoding.resolution, settings.encoding.frameRate.value)
        } else null
        val audioCount = if (video) settings.items.maxOf { it.tracks.size } else 1
        val args = appendArguments()
        args += listOf("-filter_complex_threads", "2")
        for (input in inputs) {
            token.check()
            input.rewind()
            args += input.options + listOf("-i", input.url)
        }
        args += listOf("-filter_complex", appendGraph(settings, audioCount, geometry))
        if (geometry != null) args += videoEncodingArgs(settings.encoding.videoCodec, settings.encoding.videoBitrate, geometry)
        if (audioCount > 0) {
            repeat(audioCount) { args += listOf("-map", "[audio$it]") }
            args += audioEncodingArgs(settings)
        }
        if (video && settings.videoFormat == AppendVideoFormat.MKV && settings.encoding.videoCodec.hardwareMime != null) {
            // Matroska needs the codec headers up front. MP4 can collect them from
            // MediaCodec's packets, then the completed stream can be remuxed.
            val intermediate = File.createTempFile("append-video-", ".mp4", cache)
            try {
                if (settings.encoding.videoAudio == AppendVideoAudio.FLAC) args += listOf("-strict", "experimental")
                process(settings, AppendMethod.ENCODE, args, intermediate, token, total, update, muxer = "mp4")
                val remux = appendArguments() + listOf(
                    "-protocol_whitelist", "file", "-i", intermediate.absolutePath, "-map", "0", "-c", "copy",
                )
                process(settings, AppendMethod.ENCODE, remux, staged, token, total = null, update = update)
            } finally {
                intermediate.delete()
            }
        } else {
            process(settings, AppendMethod.ENCODE, args, staged, token, total, update)
        }
        val streams = probeMedia(staged.absolutePath, settings.target.name).streams.orEmpty()
        if (streams.count { it.type == "audio" } != audioCount ||
            (video && streams.none { it.type == "video" && !it.isAttachedPicture })) {
            throw IOException("The appended file did not contain the expected streams")
        }
    }

    private suspend fun process(
        settings: AppendState,
        method: AppendMethod,
        args: List<String>,
        staged: File,
        token: ExportCancellation,
        total: Long?,
        update: (Float) -> Unit,
        muxer: String = settings.muxer,
    ) {
        token.check()
        val session = runFfmpeg(args + appendOutputArgs(settings, staged, muxer), token) { time ->
            if (total != null && time > 0) update((time / total).toFloat())
        }
        token.check()
        if (!ReturnCode.isSuccess(session.returnCode) || staged.length() == 0L) {
            val failure = IOException("FFmpeg append failed (code ${session.returnCode}). " +
                "${session.failStackTrace.orEmpty()} ${session.output.orEmpty()}")
            val codec = settings.encoding.videoCodec
            if (method == AppendMethod.ENCODE && muxer == "mp4" && settings.kind == AppendKind.VIDEO && codec.hardwareMime != null) {
                throw MetadataError("The device couldn’t encode ${codec.label} with these settings. Try a lower resolution or MPEG-4.", failure)
            }
            throw failure
        }
    }

}

private fun appendArguments() = mutableListOf(
    "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-abort_on", "empty_output+empty_output_stream",
)

private fun appendOutputArgs(settings: AppendState, staged: File, muxer: String): List<String> = buildList {
    addAll(listOf("-map_metadata", "-1", "-map_chapters", "-1"))
    val video = settings.kind == AppendKind.VIDEO
    val ogg = !video && settings.format in listOf(AudioFormat.VORBIS, AudioFormat.OPUS)
    val container = if (ogg) TagContainer.OGG else TagContainer.MP3
    val first = settings.items.first()
    val tags = if (video) textTags(container, first.tags)
        else textTags(container, first.tags) + textTags(container, first.tracks.firstOrNull()?.tags)
    for ((key, value) in tags) addAll(listOf(if (ogg) "-metadata:s:a:0" else "-metadata", "$key=$value"))
    if (video) {
        first.tracks.forEachIndexed { index, track ->
            track.language?.let { addAll(listOf("-metadata:s:a:$index", "language=$it")) }
            track.title?.let { addAll(listOf("-metadata:s:a:$index", "handler_name=$it")) }
        }
        if (settings.videoFormat == AppendVideoFormat.MP4) addAll(listOf("-movflags", "+faststart"))
    } else if (settings.format == AudioFormat.MP3) {
        addAll(listOf("-id3v2_version", "4"))
    }
    addAll(listOf("-f", muxer, staged.absolutePath))
}

private fun audioEncodingArgs(settings: AppendState): List<String> = buildList {
    val video = settings.kind == AppendKind.VIDEO
    val quality = settings.encoding.audioQuality
    addAll(listOf("-c:a", if (video) settings.encoding.videoAudio.encoder else settings.format.encoder))
    if (!settings.hasLosslessAudio) {
        if (!video && settings.format == AudioFormat.VORBIS) {
            addAll(listOf("-q:a", quality.vorbisQuality.toString()))
        } else {
            addAll(listOf("-b:a", "${quality.bitrate}k"))
        }
    }
}

private fun appendGraph(settings: AppendState, audioCount: Int, geometry: VideoGeometry?): String {
    val video = geometry != null
    val sampleRate = settings.sampleRate
    val layout = settings.encoding.channels.layout
    val effects = settings.encoding.effects.forDuration(settings.appendDuration)
    val pixelFormat = if (settings.encoding.videoCodec == AppendVideoCodec.FFV1) "" else "format=yuv420p,"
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
        if (geometry != null) {
            val stream = videoStream ?: throw MetadataError("Choose video files for video append.")
            graph += "[$i:${stream.index}]${fitVideo(geometry)},fps=${geometry.fps}," +
                "${pixelFormat}settb=AVTB,setpts=PTS-STARTPTS[v$i]"
            segments.append("[v$i]")
        }
        repeat(audioCount) { track ->
            val stream = source.tracks.getOrNull(track)
            val filters = if (stream == null) {
                if (duration == null) throw MetadataError("A silent video needs a known duration to append with audio.")
                "anullsrc=r=$sampleRate:cl=$layout,atrim=duration=${ffmpegTime(duration)}"
            } else {
                val resample = when {
                    video -> "asetpts=PTS-(${ffmpegTime(videoOffset)})/TB,aresample=$sampleRate:async=1:first_pts=0"
                    settings.audioEffectsActive -> "asetpts=PTS-STARTPTS,aresample=$sampleRate:async=1:first_pts=0"
                    else -> "aresample=$sampleRate"
                }
                val fit = if (duration != null) ",apad,atrim=duration=${ffmpegTime(duration)}" else ""
                "[$i:${stream.index}]$resample,aformat=channel_layouts=$layout$fit"
            }
            val clipLength = duration ?: stream?.durationMillis ?: source.durationMillis
            if (effects.fade != JoinFade.OFF && clipLength == null) {
                throw MetadataError("Join fades need a known duration for every input. Turn off fades to append these files.")
            }
            val fades = clipLength?.let { effects.fade.filters(it, i, settings.items.size) }.orEmpty()
            val audioFilters = listOf(filters, "asetpts=PTS-STARTPTS") + fades
            graph += audioFilters.joinToString(",") + "[a${i}_$track]"
            segments.append("[a${i}_$track]")
        }
    }
    val videoLabel = if (video) "[video]" else ""
    val normalize = effects.loudness.filters(sampleRate, settings.appendDuration)
    val label = if (normalize.isEmpty()) "audio" else "joinedAudio"
    val audioLabels = (0 until audioCount).joinToString("") { "[$label$it]" }
    graph += "${segments}concat=n=${settings.items.size}:v=${if (video) 1 else 0}:" +
        "a=$audioCount$videoLabel$audioLabels"
    if (normalize.isNotEmpty()) {
        for (track in 0 until audioCount) graph += "[$label$track]" + normalize.joinToString(",") + "[audio$track]"
    }
    return graph.joinToString(";")
}
