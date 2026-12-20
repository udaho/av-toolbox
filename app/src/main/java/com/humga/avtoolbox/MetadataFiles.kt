package com.humga.avtoolbox

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.arthenica.ffmpegkit.MediaInformation
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StreamInformation
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

internal enum class TagContainer(val label: String, val muxer: String) {
    MP3("MP3 · ID3", "mp3"),
    OGG("Ogg · Vorbis comments", "ogg"),
    MP4("MP4", "mp4"),
    MOV("QuickTime", "mov"),
    MKV("Matroska", "matroska"),
    WEBM("WebM", "webm"),
    FLAC("FLAC · Vorbis comments", "flac"),
    WAV("WAV", "wav"),
}

internal data class TagScope(
    val stream: Int?,
    val label: String,
    val tags: Map<String, String>,
    val originalNames: Map<String, List<String>>,
)

internal data class MetadataSource(
    val uri: Uri,
    val name: String,
    val container: TagContainer,
    val extension: String,
    val mimeType: String,
    val scopes: List<TagScope>,
    val duration: Long?,
    val info: MediaInformation,
    val canWriteOriginal: Boolean = false,
    val modifiedPreserved: Boolean = true,
) {
    val suggestedName: String
        get() = "${name.substringBeforeLast('.').ifBlank { "Media" }} - tagged.$extension"
    val hasCover: Boolean get() = info.streams.orEmpty().any { it.isAttachedPicture }
    val canEditCover: Boolean get() = container != TagContainer.WEBM && container != TagContainer.WAV
}

internal data class TagChange(val scope: TagScope, val key: String, val value: String?)
internal class MetadataError(message: String, cause: Throwable? = null) : IOException(message, cause)

private val technicalTags = setOf(
    "encoder", "encoder_settings", "handler_name", "vendor_id", "major_brand",
    "minor_version", "compatible_brands", "duration", "metadata_block_picture",
)

internal fun metadataKey(name: String, container: TagContainer): String =
    when (val key = name.trim().lowercase(Locale.ROOT)) {
        "albumartist", "album artist" -> "album_artist"
        "tracknumber", "track_number" -> "track"
        "discnumber", "disc_number" -> "disc"
        "year" -> "date"
        "description" -> if (container == TagContainer.OGG) "comment" else key
        else -> key
    }

internal fun validTagName(name: String): Boolean =
    name.isNotBlank() && name.length <= 64 && name.all { it in ' '..'}' && it != '=' }

internal fun editableTag(key: String): Boolean = key !in technicalTags

internal fun textTags(container: TagContainer, tags: JSONObject?): Map<String, String> =
    tagScope(container, tags, null, "").tags

internal class MetadataFiles(private val context: Context) {
    private val access = MediaAccess(context)
    private val resolver = context.contentResolver
    private val original = OriginalMedia(context)

    suspend fun recovery(uri: Uri): TagRecovery? = original.pending(uri)

    suspend fun restore(recovery: TagRecovery) = original.restore(recovery)

    suspend fun coverPreview(source: MetadataSource): Bitmap? {
        val artwork = source.info.streams.orEmpty().firstOrNull { it.isAttachedPicture } ?: return null
        return try {
            val image = embeddedPicture(inputArgs(access.inputParameter(source.uri), "saf"), artwork, context.cacheDir,
                source.name, ExportCancellation())
            picturePreview(image)
        } catch (ex: IOException) {
            Log.w(LOG_TAG, "Previewing embedded cover in ${source.name}", ex)
            null
        }
    }

    fun inspect(uri: Uri): MetadataSource {
        val name = access.displayName(uri) ?: "Selected media"
        val info = probeMedia(access.inputParameter(uri), name)
        val suffix = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = resolver.getType(uri)
        val format = readContainer(info, suffix, mime)
        return describeSource(uri, name, format, suffix, info).copy(canWriteOriginal = original.canWrite(uri))
    }

    suspend fun saveOriginal(
        source: MetadataSource,
        changes: List<TagChange>,
        cover: CoverChange?,
        preserveModified: Boolean,
        cancellation: ExportCancellation,
        onProgress: (Double) -> Unit,
        onCommit: () -> Unit,
    ): MetadataSource {
        val staged = File.createTempFile("tagging-", ".${source.extension}", context.cacheDir)
        try {
            val date = if (preserveModified) access.modifiedMillis(source.uri) else null
            val saved = original.replace(source.uri, source.name, staged, cancellation, onCommit) { backup ->
                val current = describeSource(source.uri, source.name, source.container, source.extension,
                    probeMedia(backup.absolutePath, source.name))
                if (current.scopes.map { it.tags } != source.scopes.map { it.tags } ||
                    streamSignatures(current.info) != streamSignatures(source.info)
                ) {
                    throw MetadataError("The original has changed. Reopen it before saving.")
                }
                stage(current, changes, cover, staged, source.uri, source.name, cancellation, onProgress) {
                    inputArgs(backup.absolutePath, "file")
                }.copy(canWriteOriginal = true)
            }
            return saved.copy(modifiedPreserved = access.setModified(source.uri, date))
        } finally {
            staged.delete()
        }
    }

    suspend fun saveCopy(
        source: MetadataSource,
        changes: List<TagChange>,
        cover: CoverChange?,
        preserveModified: Boolean,
        destination: Uri,
        cancellation: ExportCancellation,
        onProgress: (Double) -> Unit,
    ): MetadataSource {
        if (destination == source.uri) throw MetadataError("Choose a new file for the tagged copy.")
        var temp: File? = null
        try {
            cancellation.check()
            val staged = File.createTempFile("tagging-", ".${source.extension}", context.cacheDir)
            temp = staged
            val date = if (preserveModified) access.modifiedMillis(source.uri) else null
            val verified = stage(source, changes, cover, staged, destination, source.suggestedName, cancellation, onProgress) {
                inputArgs(access.inputParameter(source.uri), "saf")
            }
            cancellation.check()
            val output = resolver.openOutputStream(destination, "wt")
                ?: throw IOException("Unable to write tagged copy to $destination")
            output.use { stream ->
                staged.inputStream().use { input -> copyMedia(input, stream, cancellation) }
            }
            cancellation.check()
            val actualName = try {
                access.displayName(destination)
            } catch (ex: Exception) {
                Log.w(LOG_TAG, "Reading filename of saved media $destination", ex)
                null
            }
            return verified.copy(name = actualName ?: verified.name, canWriteOriginal = original.canWrite(destination),
                modifiedPreserved = access.setModified(destination, date))
        } catch (ex: Exception) {
            try {
                if (!DocumentsContract.deleteDocument(resolver, destination)) {
                    Log.w(LOG_TAG, "The provider did not remove incomplete tagged copy $destination")
                }
            } catch (cleanup: Exception) {
                ex.addSuppressed(cleanup)
                Log.e(LOG_TAG, "Removing incomplete tagged copy $destination", cleanup)
            }
            throw ex
        } finally {
            temp?.delete()
        }
    }

    private suspend fun stage(
        source: MetadataSource,
        changes: List<TagChange>,
        cover: CoverChange?,
        staged: File,
        uri: Uri,
        name: String,
        cancellation: ExportCancellation,
        onProgress: (Double) -> Unit,
        input: () -> MutableList<String>,
    ): MetadataSource {
        cancellation.check()
        check(changes.isNotEmpty() || cover != null) { "No tag edits to save" }
        val movie = source.container == TagContainer.MP4 || source.container == TagContainer.MOV
        val movieText = movie && needsMovieText(source, changes)
        val separateCover = movie && (movieText || source.container == TagContainer.MOV) &&
            (cover is CoverChange.Replace || (cover == null && source.hasCover))
        var image: File? = null
        try {
            if (cover is CoverChange.Replace && source.container != TagContainer.OGG && !separateCover) {
                image = File.createTempFile("artwork-", ".jpg", context.cacheDir)
                image.writeBytes(cover.jpeg)
            }
            val options = buildRemuxArguments(source, changes, if (separateCover) CoverChange.Remove else cover,
                image, staged, cancellation, movieText, separateCover, input)
            val session = runFfmpeg(options, cancellation, onProgress)
            cancellation.check()
            if (!ReturnCode.isSuccess(session.returnCode) || staged.length() == 0L) {
                throw IOException(
                    "FFmpeg could not copy ${source.name} (code ${session.returnCode}). " +
                        "${session.failStackTrace.orEmpty()} ${session.output.orEmpty()}",
                )
            }
            if (separateCover) {
                val covers = if (cover is CoverChange.Replace) {
                    listOf(MovieCover(13, cover.jpeg))
                } else {
                    source.info.streams.orEmpty().filter { it.isAttachedPicture }.map { stream ->
                        val type = when (stream.codec) {
                            "mjpeg" -> 13
                            "png" -> 14
                            "bmp" -> 27
                            else -> throw MetadataError("This movie’s existing cover image format cannot be preserved.")
                        }
                        MovieCover(type, embeddedPicture(input(), stream, context.cacheDir, source.name, cancellation))
                    }
                }
                writeMovieCovers(staged, covers)
            }
            val info = probeMedia(staged.absolutePath, source.name)
            val verified = describeSource(uri, name, source.container, source.extension, info)
            verifyCopy(source, verified, changes, cover)
            return verified
        } finally {
            image?.delete()
        }
    }

    private suspend fun buildRemuxArguments(
        source: MetadataSource,
        changes: List<TagChange>,
        cover: CoverChange?,
        image: File?,
        output: File,
        cancellation: ExportCancellation,
        movieText: Boolean,
        separateCover: Boolean,
        input: () -> MutableList<String>,
    ): List<String> {
        val args = input()
        val ogg = source.container == TagContainer.OGG
        val matroska = source.container == TagContainer.MKV
        val streams = source.info.streams.orEmpty()
        val withoutCover = streams.filterNot { it.isAttachedPicture }
        if (image != null && !matroska) args += listOf("-protocol_whitelist", "file", "-i", image.absolutePath)
        if (ogg) {
            val artwork = streams.filter { it.isAttachedPicture }
            withoutCover.forEach { args += listOf("-map", "0:${it.index}") }
            val coverStream = source.scopes.first().stream
            if (cover is CoverChange.Replace) {
                val picture = pictureComment(cover.jpeg, "image/jpeg", "", cover.image.width, cover.image.height, 3)
                args += listOf("-metadata:s:$coverStream", "METADATA_BLOCK_PICTURE=$picture")
            } else if (cover == null && artwork.isNotEmpty()) {
                if (artwork.size != 1) {
                    throw MetadataError("This Ogg file’s artwork cannot be preserved in a tagged copy.")
                }
                val picture = encodeOggPicture(input(), artwork.single(), context.cacheDir, source.name, cancellation)
                args += listOf("-metadata:s:$coverStream", "METADATA_BLOCK_PICTURE=$picture")
            }
        } else if (cover == null) {
            args += listOf("-map", "0")
        } else {
            withoutCover.forEach { args += listOf("-map", "0:${it.index}") }
            if (image != null) {
                if (matroska) {
                    val attachment = withoutCover.count { it.type == "attachment" }
                    args += listOf("-attach", image.absolutePath, "-metadata:s:t:$attachment", "filename=cover.jpg",
                        "-metadata:s:t:$attachment", "mimetype=image/jpeg")
                } else {
                    val video = withoutCover.count { it.type == "video" }
                    args += listOf("-map", "1:v:0", "-disposition:v:$video", "attached_pic")
                    if (source.container == TagContainer.MP3 || source.container == TagContainer.FLAC) {
                        args += listOf("-metadata:s:v:$video", "comment=Cover (front)")
                    }
                }
            }
        }
        args += listOf("-map_metadata", "0", "-map_chapters", "0", "-c", "copy", "-copy_unknown")
        for (change in changes) {
            val selector = change.scope.stream?.let { "-metadata:s:$it" } ?: "-metadata"
            val originalNames = change.scope.originalNames[change.key].orEmpty()
            for (oldName in originalNames) {
                args += listOf(selector, "$oldName=")
            }
            if (change.value != null) {
                args += listOf(selector, "${change.key}=${change.value}")
            }
        }
        if (source.container == TagContainer.MP3) {
            args += listOf("-id3v2_version", "4")
        }
        if (source.container == TagContainer.MP4 || source.container == TagContainer.MOV) {
            if (movieText) {
                for (tag in listOf("major_brand", "minor_version", "compatible_brands")) {
                    args += listOf("-metadata", "$tag=")
                }
            }
            if (!separateCover) args += listOf("-movflags", "+faststart")
            if (movieText) args += listOf("-movflags", "+use_metadata_tags")
        }
        return args + listOf("-f", source.container.muxer, output.absolutePath)
    }

}

internal fun inputArgs(input: String, protocol: String): MutableList<String> = mutableListOf(
    "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
    "-protocol_whitelist", protocol, "-i", input,
)

internal suspend fun encodeOggPicture(
    input: List<String>,
    artwork: StreamInformation,
    cacheDir: File,
    name: String,
    cancellation: ExportCancellation,
): String {
    val mime = when (artwork.codec) {
        "mjpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> throw MetadataError("This Ogg file’s cover image format cannot be preserved.")
    }
    val bytes = embeddedPicture(input, artwork, cacheDir, name, cancellation)
    val type = pictureTypes.indexOf(artwork.tags?.optString("comment").orEmpty()).coerceAtLeast(0)
    return pictureComment(bytes, mime, artwork.tags?.optString("title").orEmpty(),
        artwork.width?.toInt() ?: 0, artwork.height?.toInt() ?: 0, type)
}

private val nativeMovieTags = setOf(
    "title", "artist", "album_artist", "album", "composer", "date", "comment", "genre",
    "copyright", "grouping", "lyrics", "description", "synopsis", "show", "episode_id",
    "network", "creation_time", "track", "disc",
)
private val numericMovieTags = setOf("track", "disc")

private fun needsMovieText(source: MetadataSource, changes: List<TagChange>): Boolean {
    val tags = source.scopes.single().tags.toMutableMap()
    for (change in changes) {
        if (change.value == null) tags.remove(change.key) else tags[change.key] = change.value
    }
    return tags.any { (key, value) ->
        key !in nativeMovieTags || (key in numericMovieTags && !validMovieNumber(value))
    }
}
private val pictureTypes = listOf(
    "Other", "32x32 pixels 'file icon'", "Other file icon", "Cover (front)", "Cover (back)",
    "Leaflet page", "Media (e.g. label side of CD)", "Lead artist/lead performer/soloist",
    "Artist/performer", "Conductor", "Band/Orchestra", "Composer", "Lyricist/text writer",
    "Recording Location", "During recording", "During performance", "Movie/video screen capture",
    "A bright coloured fish", "Illustration", "Band/artist logotype", "Publisher/Studio logotype",
)

private fun validMovieNumber(value: String): Boolean {
    val parts = value.split('/')
    return parts.size <= 2 && parts.all { part ->
        val number = part.toIntOrNull() ?: return@all false
        number in 1..65_535 && number.toString() == part
    }
}

private fun readContainer(info: MediaInformation, suffix: String, mime: String?): TagContainer {
    val formats = info.format.orEmpty().split(',')
    return when {
        "mp3" in formats -> TagContainer.MP3
        "ogg" in formats -> TagContainer.OGG
        "flac" in formats -> TagContainer.FLAC
        "wav" in formats -> TagContainer.WAV
        "mov" in formats && (suffix == "mov" || mime == "video/quicktime" ||
            info.tags?.optString("major_brand")?.trim() == "qt") -> TagContainer.MOV
        "mov" in formats -> TagContainer.MP4
        "webm" in formats && (suffix == "webm" || mime == "video/webm") -> TagContainer.WEBM
        "matroska" in formats -> TagContainer.MKV
        else -> throw MetadataError("Choose an MP3, Ogg, FLAC, WAV, MP4, MOV, MKV, or WebM file to edit its tags.")
    }
}

private fun describeSource(
    uri: Uri,
    name: String,
    container: TagContainer,
    suffix: String,
    info: MediaInformation,
): MetadataSource {
    val streams = info.streams.orEmpty().filterNot { it.isAttachedPicture }
    val hasVideo = streams.any { it.type == "video" }
    if (streams.none { it.type == "audio" || it.type == "video" }) {
        throw MetadataError("This file has no audio or video tracks to tag.")
    }
    val extension = when (container) {
        TagContainer.MP3 -> "mp3"
        TagContainer.OGG -> when {
            hasVideo -> "ogv"
            suffix in setOf("ogg", "oga", "opus") -> suffix
            streams.all { it.codec == "opus" } -> "opus"
            else -> "ogg"
        }
        TagContainer.MP4 -> if (hasVideo) {
            if (suffix == "m4v") suffix else "mp4"
        } else {
            if (suffix == "m4b") suffix else "m4a"
        }
        TagContainer.MOV -> "mov"
        TagContainer.MKV -> if (!hasVideo && suffix == "mka") "mka" else "mkv"
        TagContainer.WEBM -> "webm"
        TagContainer.FLAC -> "flac"
        TagContainer.WAV -> "wav"
    }
    val mime = when (container) {
        TagContainer.MP3 -> "audio/mpeg"
        TagContainer.OGG -> if (hasVideo) "video/ogg" else "audio/ogg"
        TagContainer.MP4 -> if (hasVideo) "video/mp4" else "audio/mp4"
        TagContainer.MOV -> "video/quicktime"
        TagContainer.MKV -> if (extension == "mka") "audio/x-matroska" else "video/x-matroska"
        TagContainer.WEBM -> if (hasVideo) "video/webm" else "audio/webm"
        TagContainer.FLAC -> "audio/flac"
        TagContainer.WAV -> "audio/wav"
    }
    val scopes = if (container == TagContainer.OGG) {
        streams.mapIndexedNotNull { index, stream ->
            if (stream.type != "video" && stream.type != "audio") return@mapIndexedNotNull null
            val type = if (stream.type == "video") "Video" else "Audio"
            val codec = stream.codec.orEmpty().uppercase(Locale.ROOT)
            tagScope(container, stream.tags, index, "$type stream ${index + 1} · $codec")
        }
    } else {
        listOf(tagScope(container, info.tags, null, "File tags"))
    }
    return MetadataSource(uri, name, container, extension, mime, scopes, info.duration.toMillis(), info)
}

private fun tagScope(container: TagContainer, tags: JSONObject?, stream: Int?, label: String): TagScope {
    val names = linkedMapOf<String, MutableList<String>>()
    val values = linkedMapOf<String, String>()
    tags?.keys()?.forEach { original ->
        val key = metadataKey(original, container)
        if (editableTag(key) && validTagName(key) && !tags.isNull(original)) {
            names.getOrPut(key) { mutableListOf() }.add(original)
            val value = tags.optString(original)
            val previous = values[key]
            values[key] = if (previous == null || previous == value) value else "$previous; $value"
        }
    }
    return TagScope(stream, label, values, names)
}

private fun streamSignatures(info: MediaInformation) = info.streams.orEmpty().map {
    Triple(it.type, it.codec, it.isAttachedPicture)
}

private fun verifyCopy(source: MetadataSource, copy: MetadataSource, changes: List<TagChange>, cover: CoverChange?) {
    val before = streamSignatures(source.info)
    val after = streamSignatures(copy.info)
    val streamsMatch = if (cover == null) before == after else {
        val expectedPictures = if (cover is CoverChange.Replace) 1 else 0
        before.filterNot { it.third } == after.filterNot { it.third } && after.count { it.third } == expectedPictures
    }
    if (!streamsMatch || source.info.chapters.orEmpty().size != copy.info.chapters.orEmpty().size) {
        throw MetadataError("A media track, cover image, or chapter could not be preserved in the copy.")
    }
    val editsByScope = changes.groupBy { it.scope.stream }
    for (originalScope in source.scopes) {
        val savedScope = copy.scopes.firstOrNull { it.stream == originalScope.stream }
            ?: throw MetadataError("A tag track was missing from the copy.")
        val expected = originalScope.tags.toMutableMap<String, String?>()
        val edits = editsByScope[originalScope.stream].orEmpty()
        for (edit in edits) expected[edit.key] = edit.value
        for ((key, value) in expected) {
            val stored = savedScope.tags[key]?.takeUnless { it.isBlank() }
            if (stored != value?.takeUnless { it.isBlank() }) {
                throw MetadataError("The copy could not preserve the requested “$key” tag.")
            }
        }
    }
}
