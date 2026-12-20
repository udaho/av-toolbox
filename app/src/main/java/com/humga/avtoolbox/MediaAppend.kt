package com.humga.avtoolbox

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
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
    val videoFormat: AppendVideoFormat = AppendVideoFormat.MP4,
    val encoding: AppendEncoding = AppendEncoding(),
    val method: AppendMethod? = null,
    val progress: Float? = null,
    val output: AudioOutput? = null,
    val error: String? = null,
) {
    val busy: Boolean get() = loading || running || waiting
    val target: TagDestination
        get() = if (kind == AppendKind.VIDEO) TagDestination("Joined video.${videoFormat.extension}", videoFormat.mime)
            else TagDestination("Joined audio.${format.extension}", format.mimeType)
    val muxer: String get() = if (kind == AppendKind.VIDEO) videoFormat.muxer else format.muxer
    val sampleRate: Int get() = if (usesOpus) AppendSampleRate.RATE_48000.hz else encoding.sampleRate.hz
}

internal class AppendModel(app: Application) : AndroidViewModel(app) {
    private val files = AudioFiles(app)
    private val access = MediaAccess(app)
    private val resolver = app.contentResolver
    private val preferences = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
    private val cache = app.cacheDir
    private var operation: ExportCancellation? = null
    val videoEncoders by lazy { deviceVideoEncoders() }
    var state by mutableStateOf(AppendState())
        private set

    fun selectKind(kind: AppendKind) {
        if (!state.busy && state.items.isEmpty()) state = state.copy(kind = kind, output = null, error = null)
    }

    fun selectFormat(format: AudioFormat) {
        if (!state.busy) state = state.copy(format = format, output = null)
    }

    fun selectVideoFormat(format: AppendVideoFormat) {
        if (state.busy) return
        val encoding = state.encoding
        val video = encoding.videoCodec.takeIf { it.available(format, videoEncoders) } ?: AppendVideoCodec.MPEG4
        val audio = encoding.videoAudio.takeIf { it.available(format) } ?: AppendVideoAudio.AAC
        state = state.copy(videoFormat = format, encoding = encoding.copy(videoCodec = video, videoAudio = audio), output = null)
    }

    fun setEncoding(encoding: AppendEncoding) {
        if (!state.busy) state = state.copy(encoding = encoding, output = null)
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
        return state.target
    }

    fun save(uri: Uri?) {
        val snapshot = state
        if (!snapshot.waiting) return
        state = state.copy(waiting = false)
        if (uri == null) return
        val token = ExportCancellation()
        operation = token
        state = state.copy(running = true, cancelling = false, progress = null, method = null, output = null, error = null)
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
            val copyStreams = appendCopyStreams(current)
            val copied = copyStreams != null && tryCopy(current, inputs, copyStreams, staged, token, total)
            if (!copied) {
                encode(current, inputs, staged, token, total)
            }
            val date = sources.first().modified.takeIf { preferences.getBoolean(PRESERVE_MODIFIED, true) }
            return access.publishDocument(staged, uri, target.name, target.mimeType, date, token)
        } catch (ex: Exception) {
            access.deleteIncomplete(uri, ex)
            throw ex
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
            process(settings, AppendMethod.COPY, args, staged, token, total)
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
    ) {
        val video = settings.kind == AppendKind.VIDEO
        val geometry = if (video) appendGeometry(settings) else null
        val audioCount = if (video) settings.items.maxOf { it.tracks.size } else 1
        val args = appendArguments()
        args += listOf("-filter_complex_threads", "2")
        for (input in inputs) {
            token.check()
            input.rewind()
            args += input.options + listOf("-i", input.url)
        }
        args += listOf("-filter_complex", appendGraph(settings, audioCount, geometry))
        if (geometry != null) args += videoEncodingArgs(settings.encoding, geometry)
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
                process(settings, AppendMethod.ENCODE, args, intermediate, token, total, muxer = "mp4")
                val remux = appendArguments() + listOf(
                    "-protocol_whitelist", "file", "-i", intermediate.absolutePath, "-map", "0", "-c", "copy",
                )
                process(settings, AppendMethod.ENCODE, remux, staged, token, total = null)
            } finally {
                intermediate.delete()
            }
        } else {
            process(settings, AppendMethod.ENCODE, args, staged, token, total)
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
        muxer: String = settings.muxer,
    ) {
        token.check()
        withContext(Dispatchers.Main.immediate) {
            if (operation === token) state = state.copy(method = method, progress = null)
        }
        val session = runFfmpeg(args + appendOutputArgs(settings, staged, muxer), token) { time ->
            if (total != null && time > 0) viewModelScope.launch {
                if (operation === token && state.method == method && !state.cancelling) {
                    state = state.copy(progress = (time / total).toFloat().coerceIn(0f, .99f))
                }
            }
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

private data class AppendGeometry(val width: Int, val height: Int, val fps: String)

private fun videoEncodingArgs(encoding: AppendEncoding, geometry: AppendGeometry): List<String> = buildList {
    val codec = encoding.videoCodec
    addAll(listOf("-map", "[video]", "-c:v", codec.encoder, "-threads:v", "2"))
    if (codec.hardwareMime != null) {
        // Extract the headers from actual packets. Some Android encoders do not resume after
        // FFmpeg drains a dummy frame to obtain the global header.
        addAll(listOf("-flags:v", "-global_header", "-bsf:v", "extract_extradata"))
        if (Build.VERSION.SDK_INT >= 28) addAll(listOf("-ndk_codec", "1", "-ndk_async", "1"))
    }
    if (codec == AppendVideoCodec.FFV1) return@buildList
    val selectedBitrate = encoding.videoBitrate.kbps
    when {
        selectedBitrate != null -> addAll(listOf("-b:v", "${selectedBitrate}k"))
        codec == AppendVideoCodec.MPEG4 -> addAll(listOf("-q:v", "3"))
        else -> {
            val framesPerSecond = frameRateValue(geometry.fps) ?: 30.0
            val bitsPerPixel = if (codec == AppendVideoCodec.HEVC) 0.09 else 0.14
            val kbps = (geometry.width.toDouble() * geometry.height * framesPerSecond * bitsPerPixel / 1_000)
                .roundToInt().coerceIn(500, 40_000)
            addAll(listOf("-b:v", "${kbps}k"))
        }
    }
}

private fun frameRateValue(value: String?): Double? {
    val rates = value?.split('/', limit = 2) ?: return null
    val numerator = rates.first().toIntOrNull() ?: return null
    val denominator = if (rates.size == 2) rates[1].toIntOrNull() ?: return null else 1
    if (numerator <= 0 || denominator <= 0) return null
    return (numerator.toDouble() / denominator).takeIf { it in 1.0..240.0 }
}

private fun appendGeometry(settings: AppendState): AppendGeometry {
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
    val resolution = settings.encoding.resolution
    val scale = if (resolution.maxWidth != null && resolution.maxHeight != null) {
        minOf(1.0, resolution.maxWidth / maxOf(firstWidth, firstHeight),
            resolution.maxHeight / minOf(firstWidth, firstHeight))
    } else 1.0
    val width = ((firstWidth * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    val height = ((firstHeight * scale / 2).roundToInt() * 2).coerceAtLeast(2)
    val sourceFps = first?.averageFrameRate?.takeIf { frameRateValue(it) != null }
    val fps = settings.encoding.frameRate.value ?: sourceFps ?: "30"
    return AppendGeometry(width, height, fps)
}

private fun appendGraph(settings: AppendState, audioCount: Int, geometry: AppendGeometry?): String {
    val video = geometry != null
    val sampleRate = settings.sampleRate
    val layout = settings.encoding.channels.layout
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
            val (width, height, fps) = geometry
            graph += "[$i:${stream.index}]scale=$width:$height:force_original_aspect_ratio=decrease:" +
                "force_divisible_by=2:reset_sar=1,pad=$width:$height:(ow-iw)/2:(oh-ih)/2,fps=$fps," +
                "${pixelFormat}settb=AVTB,setpts=PTS-STARTPTS[v$i]"
            segments.append("[v$i]")
        }
        repeat(audioCount) { track ->
            val stream = source.tracks.getOrNull(track)
            val filters = if (stream == null) {
                if (duration == null) throw MetadataError("A silent video needs a known duration to append with audio.")
                "anullsrc=r=$sampleRate:cl=$layout,atrim=duration=${ffmpegTime(duration)}"
            } else {
                val resample = if (video) {
                    "asetpts=PTS-(${ffmpegTime(videoOffset)})/TB,aresample=$sampleRate:async=1:first_pts=0"
                } else {
                    "aresample=$sampleRate"
                }
                val fit = if (duration != null) ",apad,atrim=duration=${ffmpegTime(duration)}" else ""
                "[$i:${stream.index}]$resample,aformat=channel_layouts=$layout$fit"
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
