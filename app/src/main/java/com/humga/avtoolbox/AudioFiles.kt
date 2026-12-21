package com.humga.avtoolbox

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.MediaInformation
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StreamInformation
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException

internal const val LOG_TAG = "AVToolbox"
internal const val DEFAULT_FOLDER = "Music/AVToolbox"
internal const val DEFAULT_TEMPLATE = "{video}_track_{track}"

internal enum class AudioFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
    val encoder: String,
    val muxer: String,
    val description: String,
) {
    MP3("MP3", "mp3", "audio/mpeg", "libmp3lame", "mp3", "LAME · Broad compatibility"),
    VORBIS("Ogg Vorbis", "ogg", "audio/ogg", "libvorbis", "ogg", "Vorbis · Open audio format"),
    OPUS("Ogg Opus", "ogg", "audio/ogg", "libopus", "ogg", "Opus · Efficient encoding"),
    FLAC("FLAC", "flac", "audio/flac", "flac", "flac", "Lossless compression"),
    WAV("WAV", "wav", "audio/wav", "pcm_s24le", "wav", "Uncompressed PCM"),
    AAC("M4A (AAC)", "m4a", "audio/mp4", "aac", "mp4", "AAC audio"),
}

internal fun matchingAudioFormat(codec: String?): AudioFormat? = when (codec) {
    "mp3" -> AudioFormat.MP3
    "vorbis" -> AudioFormat.VORBIS
    "opus" -> AudioFormat.OPUS
    "flac" -> AudioFormat.FLAC
    "aac" -> AudioFormat.AAC
    else -> if (codec?.startsWith("pcm_") == true) AudioFormat.WAV else null
}

internal fun audioSaveName(source: SourceVideo, format: AudioFormat): String =
    "${source.name.substringBeforeLast('.').ifBlank { "Audio" }} - edited.${format.extension}"

internal enum class AudioQuality(val label: String, val bitrate: Int, val vorbisQuality: Int) {
    COMPACT("Compact", 128, 4),
    STANDARD("Balanced", 192, 6),
    HIGH("High", 256, 8),
    ;

    fun details(format: AudioFormat): String = if (format == AudioFormat.VORBIS) {
        "Level $vorbisQuality"
    } else {
        "$bitrate kbps"
    }
}

internal data class AudioEncoding(
    val quality: AudioQuality = AudioQuality.STANDARD,
    val sampleRate: AppendSampleRate? = null,
    val channels: AppendChannels? = null,
)

internal fun opusSurroundArgs(channels: Int, stream: String = ""): List<String> {
    // Mapping family 1 accepts the Vorbis speaker layouts. An equal channel count
    // alone does not make a source layout such as 5.1(side) compatible.
    val layout = when (channels) {
        3 -> "3.0"
        4 -> "quad"
        5 -> "5.0"
        6 -> "5.1"
        7 -> "6.1"
        8 -> "7.1"
        else -> return emptyList()
    }
    return listOf("-mapping_family$stream", "1", "-ch_layout$stream", layout)
}

internal data class AudioTrack(
    val index: Int,
    val number: Int,
    val containerId: Int?,
    val title: String?,
    val language: String?,
    val codec: String?,
    val channels: Int?,
    val sampleRate: Int?,
    val durationMillis: Long?,
    val tags: JSONObject?,
) {
    val label: String
        get() = title ?: languageName(language) ?: "Track $number"

    val details: String
        get() = listOfNotNull(
            codec?.uppercase(Locale.ROOT),
            when (channels) {
                null -> null
                1 -> "Mono"
                2 -> "Stereo"
                else -> "$channels channels"
            },
            if (title != null) languageName(language) else null,
        ).joinToString("  ·  ")
}

internal data class SourceVideo(
    val uri: Uri,
    val name: String,
    val durationMillis: Long?,
    val tracks: List<AudioTrack>,
    val tags: JSONObject?,
    val artwork: List<StreamInformation>,
    val info: MediaInformation,
    val modified: Long?,
) {
    val videoStream: StreamInformation?
        get() = info.streams.orEmpty().firstOrNull { it.type == "video" && !it.isAttachedPicture }
    val hasVideo: Boolean get() = videoStream != null
}

internal data class ExportFolder(val uri: Uri, val name: String)
internal data class AudioOutput(
    val uri: Uri, val name: String, val mimeType: String, val modifiedPreserved: Boolean = true,
    val streamCopied: Boolean? = null,
)

internal fun languageName(language: String?): String? {
    if (language.isNullOrBlank() || language == "und") {
        return null
    }
    return Locale.forLanguageTag(language.replace('_', '-')).getDisplayLanguage()
        .takeIf { it.isNotBlank() }
}

internal fun audioTrackTitle(tags: JSONObject?): String? {
    val title = tags?.optString("title").nonBlank()
    if (title != null) return title
    return tags?.optString("handler_name").nonBlank()?.takeUnless { name ->
        name.equals("SoundHandler", ignoreCase = true) || name.equals("Core Media Audio", ignoreCase = true)
    }
}

internal class ExportCancellation {
    @Volatile
    var requested = false
        private set
    private var sessionId: Long? = null
    private var committing = false

    @Synchronized
    fun attach(id: Long) {
        sessionId = id
        if (requested) {
            FFmpegKit.cancel(id)
        }
    }

    @Synchronized
    fun detach() {
        sessionId = null
    }

    @Synchronized
    fun cancel(): Boolean {
        if (committing) return false
        requested = true
        sessionId?.let { FFmpegKit.cancel(it) }
        return true
    }

    @Synchronized
    fun beginCommit() {
        check()
        committing = true
    }

    fun check() {
        if (requested) {
            throw CancellationException("Media operation cancelled")
        }
    }
}

internal class AudioFiles(private val context: Context) {
    private val resolver = context.contentResolver
    private val access = MediaAccess(context)
    private val streamCopy = TimelineStreamCopy(context)

    fun inspect(uri: Uri, expectVideo: Boolean? = true, includeStreamHashes: Boolean = false): SourceVideo {
        val name = access.displayName(uri) ?: uri.lastPathSegment?.takeIf { uri.scheme == "file" } ?: "Selected media"
        val info = probeMedia(access.inputParameter(uri), name, includeStreamHashes)
        return describe(uri, name, info, expectVideo)
    }

    fun describe(uri: Uri, name: String, info: MediaInformation, expectVideo: Boolean?): SourceVideo {
        val streams = info.streams.orEmpty()
        val hasVideo = streams.any { it.type == "video" && !it.isAttachedPicture }
        if (expectVideo == true && !hasVideo) throw IOException("The selected file has no video stream: $name")
        val audio = streams.filter { it.type == "audio" }.mapIndexed { number, stream ->
            val properties = stream.allProperties
            val tags = properties?.optJSONObject("tags")
            val language = tags?.optString("language").nonBlank()
            val containerId = properties?.optString("id").nonBlank()
            AudioTrack(
                index = stream.index?.toInt() ?: throw IOException("Missing audio stream index in $name"),
                number = number + 1,
                containerId = if (containerId?.startsWith("0x") == true) {
                    containerId.drop(2).toIntOrNull(16)
                } else {
                    containerId?.toIntOrNull()
                },
                title = audioTrackTitle(tags),
                language = language,
                codec = stream.codec.nonBlank(),
                channels = properties?.optInt("channels")?.takeIf { it > 0 },
                sampleRate = properties?.optString("sample_rate")?.toIntOrNull(),
                durationMillis = properties?.optString("duration").toMillis(),
                tags = tags,
            )
        }
        if (expectVideo == false && hasVideo) throw IOException("Choose an audio file: $name")
        if (!hasVideo && audio.isEmpty()) throw IOException("The selected file has no audio or video stream: $name")
        val duration = info.duration.toMillis() ?: audio.mapNotNull { it.durationMillis }.maxOrNull()
        return SourceVideo(uri, name, duration, audio, info.tags, streams.filter { it.isAttachedPicture },
            info, access.modifiedMillis(uri))
    }

    fun folder(tree: Uri): ExportFolder {
        val directory = DocumentsContract.buildDocumentUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree),
        )
        return ExportFolder(tree, access.displayName(directory) ?: "Selected folder")
    }

    suspend fun exportTrack(
        source: SourceVideo,
        track: AudioTrack,
        format: AudioFormat,
        encoding: AudioEncoding,
        nameTemplate: String,
        folder: ExportFolder?,
        edit: TimelineEdit?,
        copyPlan: TimelineCopyPlan?,
        preserveModified: Boolean,
        cancellation: ExportCancellation,
        onProgress: (Double) -> Unit,
    ): AudioOutput {
        cancellation.check()
        val temp = File.createTempFile("encoding-", ".${format.extension}", context.cacheDir)
        try {
            val copied = renderTrack(source, track, format, encoding, edit, copyPlan, temp, cancellation, onProgress)
            val name = exportName(nameTemplate, source.name, track.number, track.language, format.extension)
            return save(temp, name, format, folder, source.modified.takeIf { preserveModified }, cancellation)
                .copy(streamCopied = copied)
        } finally {
            temp.delete()
        }
    }

    suspend fun saveAudioAs(
        source: SourceVideo,
        track: AudioTrack,
        format: AudioFormat,
        encoding: AudioEncoding,
        edit: TimelineEdit?,
        copyPlan: TimelineCopyPlan?,
        destination: Uri,
        preserveModified: Boolean,
        cancellation: ExportCancellation,
        onProgress: (Double) -> Unit,
    ): AudioOutput {
        if (source.uri == destination) throw IOException("Choose a new output file")
        var temp: File? = null
        try {
            val staged = File.createTempFile("editing-", ".${format.extension}", context.cacheDir)
            temp = staged
            val copied = renderTrack(source, track, format, encoding, edit, copyPlan, staged, cancellation, onProgress)
            return access.publishDocument(staged, destination, audioSaveName(source, format), format.mimeType,
                source.modified.takeIf { preserveModified }, cancellation).copy(streamCopied = copied)
        } catch (ex: Exception) {
            access.deleteIncomplete(destination, ex)
            throw ex
        } finally {
            temp?.delete()
        }
    }

    private suspend fun renderTrack(
        source: SourceVideo,
        track: AudioTrack,
        format: AudioFormat,
        encoding: AudioEncoding,
        edit: TimelineEdit?,
        copyPlan: TimelineCopyPlan?,
        temp: File,
        cancellation: ExportCancellation,
        onProgress: (Double) -> Unit,
    ): Boolean {
        if (copyPlan != null) {
            val stream = source.info.streams.orEmpty().firstOrNull { it.index?.toInt() == track.index }
            if (stream != null && audioCodecFitsCopy(stream.codec, format)) {
                val copied = streamCopy.render(source, listOf(stream), copyPlan, format.muxer, temp, cancellation, onProgress) { args, input ->
                    args += listOf("-sn", "-dn", "-map_metadata:s:a:0", "-1")
                    addInheritedTags(args, source, track, format, cancellation, artworkInput = input)
                }
                if (copied) return true
            }
        }
        val args = inputArgs(access.inputParameter(source.uri), "saf")
        if (edit?.changed == true) {
            val ranges = edit.kept
            if (ranges.isEmpty()) throw IOException("No audio remains inside the selected range")
            args += listOf("-filter_complex", audioCutGraph(track.index, ranges), "-map", "[edited]")
        } else {
            args += listOf("-map", "0:${track.index}")
        }
        args += listOf(
            "-abort_on", "empty_output+empty_output_stream",
            "-sn", "-dn", "-map_chapters", "-1", "-map_metadata", "-1",
            "-map_metadata:s:a:0", "-1",
            "-c:a", format.encoder,
        )
        addInheritedTags(args, source, track, format, cancellation)
        val quality = encoding.quality
        if (format == AudioFormat.VORBIS) {
            args += listOf("-q:a", quality.vorbisQuality.toString())
        } else if (format == AudioFormat.MP3 || format == AudioFormat.OPUS || format == AudioFormat.AAC) {
            args += listOf("-b:a", "${quality.bitrate}k")
        }
        val channels = encoding.channels?.count ?: track.channels ?: 2
        if (format == AudioFormat.MP3 && channels > 2) {
            args += listOf("-ac", "2")
        } else if (encoding.channels != null) {
            args += listOf("-ac", channels.toString())
        }
        val sampleRate = when {
            format == AudioFormat.OPUS -> 48_000
            encoding.sampleRate != null -> encoding.sampleRate.hz
            format == AudioFormat.MP3 && (track.sampleRate ?: 44_100) < 32_000 && quality.bitrate > 160 -> 44_100
            else -> null
        }
        sampleRate?.let { args += listOf("-ar", it.toString()) }
        if (format == AudioFormat.OPUS) args += opusSurroundArgs(channels)
        args += listOf("-f", format.muxer, temp.absolutePath)
        val session = runFfmpeg(args, cancellation, onProgress)
        cancellation.check()
        if (!ReturnCode.isSuccess(session.returnCode) || temp.length() == 0L) {
            throw IOException(
                "FFmpeg failed for stream ${track.index} (code ${session.returnCode}). " +
                    "${session.failStackTrace.orEmpty()} ${session.output.orEmpty()}",
            )
        }
        return false
    }

    private suspend fun addInheritedTags(
        args: MutableList<String>,
        source: SourceVideo,
        track: AudioTrack,
        format: AudioFormat,
        cancellation: ExportCancellation,
        artworkInput: Int = 0,
    ) {
        val mp3 = format == AudioFormat.MP3
        val ogg = format == AudioFormat.VORBIS || format == AudioFormat.OPUS
        val m4a = format == AudioFormat.AAC
        val container = when {
            ogg -> TagContainer.OGG
            m4a -> TagContainer.MP4
            else -> TagContainer.MP3
        }
        val trackTags = textTags(container, track.tags).filter { (key, value) ->
            value.isNotBlank() && (key != "language" || value != "und")
        }
        val tags = textTags(container, source.tags) + trackTags
        val selector = if (ogg) "-metadata:s:a:0" else "-metadata"
        tags.forEach { (key, value) ->
            val destination = if (m4a && key == "language") "-metadata:s:a:0" else selector
            args += listOf(destination, "$key=$value")
        }

        if (m4a) args += listOf("-movflags", "+faststart")
        if (mp3 || m4a || format == AudioFormat.FLAC) {
            if (mp3) args += listOf("-id3v2_version", "4")
            val pictures = source.artwork.filter { it.codec == "mjpeg" || it.codec == "png" }
            if (pictures.isEmpty()) return
            args += listOf("-c:v", "copy", "-disposition:v", "attached_pic")
            pictures.forEachIndexed { index, picture ->
                args += listOf("-map", "$artworkInput:${picture.index}")
                listOf("title", "comment").forEach { key ->
                    val value = picture.tags?.optString(key).nonBlank() ?: return@forEach
                    args += listOf("-metadata:s:v:$index", "$key=$value")
                }
            }
        } else if (ogg) {
            val picture = source.artwork.firstOrNull { it.codec in setOf("mjpeg", "png", "webp") } ?: return
            try {
                val encoded = encodeOggPicture(inputArgs(access.inputParameter(source.uri), "saf"),
                    picture, context.cacheDir, source.name, cancellation)
                args += listOf(selector, "METADATA_BLOCK_PICTURE=$encoded")
            } catch (ex: IOException) {
                Log.w(LOG_TAG, "Reading inherited cover art for ${source.name}", ex)
            }
        }
    }

    private fun save(
        temp: File,
        name: String,
        format: AudioFormat,
        folder: ExportFolder?,
        modified: Long?,
        cancellation: ExportCancellation,
    ): AudioOutput {
        val pendingUri = if (folder != null) {
            createDocument(folder.uri, name, format.mimeType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, format.mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, DEFAULT_FOLDER)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        } else {
            throw IOException("An output folder is required on this device")
        }
        val destination = pendingUri ?: throw IOException("Unable to create $name in the output folder")

        try {
            val output = resolver.openOutputStream(destination, "w")
                ?: throw IOException("Unable to open output $destination")
            output.use { stream ->
                temp.inputStream().use { input -> copyMedia(input, stream, cancellation) }
            }
            cancellation.check()
            val actualName = access.displayName(destination) ?: name
            if (folder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                if (resolver.update(destination, values, null, null) != 1) {
                    throw IOException("MediaStore could not publish $destination")
                }
            }
            return AudioOutput(destination, actualName, format.mimeType, access.setModified(destination, modified))
        } catch (ex: Exception) {
            try {
                if (folder != null) {
                    DocumentsContract.deleteDocument(resolver, destination)
                } else {
                    resolver.delete(destination, null, null)
                }
            } catch (cleanup: Exception) {
                ex.addSuppressed(cleanup)
                Log.e(LOG_TAG, "Deleting incomplete audio $destination", cleanup)
            }
            throw ex
        }
    }

    private fun createDocument(tree: Uri, name: String, mimeType: String): Uri? {
        val parentId = DocumentsContract.getTreeDocumentId(tree)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val existing = hashSetOf<String>()
        resolver.query(children, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.lowercase(Locale.ROOT)?.let(existing::add)
                }
            }
        var availableName = name
        var suffix = 2
        while (availableName.lowercase(Locale.ROOT) in existing) {
            availableName = "${name.substringBeforeLast('.')} (${suffix++}).${name.substringAfterLast('.')}"
        }
        return DocumentsContract.createDocument(resolver, parent, mimeType, availableName)
    }
}

private fun String?.nonBlank(): String? = this?.trim()?.takeIf { it.isNotBlank() && it != "null" }

private val fileNameCharacters = Regex("""[\p{Cc}<>:"/\\|?*]""")
internal val filenameTokens = Regex("""\{(video|track|language)\}""")

internal fun exportName(
    template: String,
    sourceName: String,
    trackNumber: Int,
    language: String?,
    extension: String,
): String {
    val stem = filenameTokens.replace(template) { match ->
        when (match.groupValues[1]) {
            "video" -> sourceName.substringBeforeLast('.').take(48).trimEndHighSurrogate()
            "track" -> trackNumber.toString().padStart(2, '0')
            else -> language?.takeUnless { it == "und" } ?: "und"
        }
    }
        .replace(fileNameCharacters, "_")
        .trim(' ', '.')
        .take(80).trimEndHighSurrogate()
        .ifBlank { "Audio" }
    return "$stem.$extension"
}

private fun String.trimEndHighSurrogate(): String = if (lastOrNull()?.isHighSurrogate() == true) dropLast(1) else this
