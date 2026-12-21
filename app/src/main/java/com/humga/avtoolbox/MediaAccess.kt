package com.humga.avtoolbox

import android.content.Context
import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.OsConstants
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.MediaInformation
import com.arthenica.ffmpegkit.MediaInformationSession
import com.arthenica.ffmpegkit.StreamInformation
import java.io.IOException
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.roundToLong

internal class MediaAccess(private val context: Context) {
    fun documentIdentity(uri: Uri): Uri {
        val authority = uri.authority ?: return uri
        val media = mediaStoreUri(uri)
        if (media != null) {
            val id = media.lastPathSegment?.toLongOrNull()
            val volume = media.pathSegments.firstOrNull()
            if (id != null && volume != null) {
                return MediaStore.Files.getContentUri(if (volume == "internal") volume else "external", id)
            }
        }
        if (!DocumentsContract.isDocumentUri(context, uri)) return uri
        return DocumentsContract.buildDocumentUri(authority, DocumentsContract.getDocumentId(uri))
    }

    private fun mediaStoreUri(uri: Uri): Uri? {
        if (uri.authority == MediaStore.AUTHORITY) return uri
        val supported = uri.authority == "com.android.externalstorage.documents" ||
            (Build.VERSION.SDK_INT >= 31 && uri.authority == "com.android.providers.media.documents")
        return if (Build.VERSION.SDK_INT >= 29 && supported) {
            try {
                MediaStore.getMediaUri(context, uri)
            } catch (ex: RuntimeException) {
                Log.d(LOG_TAG, "Checking the MediaStore identity of $uri", ex)
                null
            }
        } else null
    }

    fun isOwnedMedia(uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < 29 || uri.authority != MediaStore.AUTHORITY) return false
        return try {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)
                ?.use { it.moveToFirst() && it.getString(0) == context.packageName } == true
        } catch (ex: RuntimeException) {
            Log.d(LOG_TAG, "Checking ownership of $uri", ex)
            false
        }
    }

    fun displayName(uri: Uri): String? = context.contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() && it != "null" }
        }

    fun inputParameter(uri: Uri): String =
        FFmpegKitConfig.getSafParameterForRead(context, uri)
            ?: throw IOException("Unable to open the selected file: $uri")

    fun rename(source: SourceVideo, name: String, preserveModified: Boolean): SourceVideo {
        require(validMediaName(name))
        val resolver = context.contentResolver
        val uri = source.uri
        val renamed = when {
            DocumentsContract.isDocumentUri(context, uri) -> {
                DocumentsContract.renameDocument(resolver, uri, name)
                    ?: throw MediaRenameError("The file provider couldn’t rename this file.")
            }
            uri.authority == MediaStore.AUTHORITY -> {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
                if (resolver.update(uri, values, null, null) != 1) throw MediaRenameError("Android couldn’t rename this file.")
                uri
            }
            uri.scheme == ContentResolver.SCHEME_FILE && Build.VERSION.SDK_INT >= 26 -> {
                val from = File(uri.path ?: throw MediaRenameError("The file has no local path."))
                val parent = from.parentFile ?: throw MediaRenameError("The file has no parent folder.")
                val to = File(parent, name)
                if (to.exists()) throw MediaRenameError("A file with this name already exists.")
                Files.move(from.toPath(), to.toPath())
                Uri.fromFile(to)
            }
            else -> throw MediaRenameError("The file provider doesn’t support renaming from AVToolbox.")
        }
        val actualName = try {
            displayName(renamed) ?: name
        } catch (ex: RuntimeException) {
            Log.w(LOG_TAG, "Reading the new name for $renamed", ex)
            name
        }
        val modified = modifiedMillis(renamed)
        val previous = source.modified
        val keepDate = preserveModified && previous != null && (modified == previous || setModified(renamed, previous))
        return source.copy(uri = renamed, name = actualName, modified = if (keepDate) previous else modified)
    }

    fun modifiedMillis(uri: Uri): Long? {
        try {
            val media = uri.authority == MediaStore.AUTHORITY
            val column = if (media) MediaStore.MediaColumns.DATE_MODIFIED else DocumentsContract.Document.COLUMN_LAST_MODIFIED
            val reported = context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
            }
            if (reported != null && reported > 0) return if (media) reported * 1_000 else reported
        } catch (ex: Exception) {
            Log.d(LOG_TAG, "Reading the provider’s modified date for $uri", ex)
        }
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use {
                it.modifiedMillis().takeIf { time -> time > 0 }
            }
        } catch (ex: Exception) {
            Log.w(LOG_TAG, "Reading the file’s modified date for $uri", ex)
            null
        }
    }

    fun setModified(uri: Uri, millis: Long?): Boolean {
        if (millis == null) return true
        return try {
            val resolver = context.contentResolver
            val set = resolver.openFileDescriptor(uri, "rw")?.use { it.setModified(millis) } == true
            if (set) return true
            val mediaUri = mediaStoreUri(uri) ?: return false
            val path = resolver.query(mediaUri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            path != null && File(path).setLastModified(millis)
        } catch (ex: Exception) {
            Log.w(LOG_TAG, "Preserving the modified date for $uri", ex)
            false
        }
    }

    suspend fun publish(file: File, pending: PendingOutput, cancellation: ExportCancellation,
        journal: OutputJournal): AudioOutput {
        try {
            journal.begin(pending)
            cancellation.check()
            val output = context.contentResolver.openOutputStream(pending.uri, "wt")
                ?: throw IOException("Unable to write ${pending.uri}")
            output.use { stream -> file.inputStream().use { copyMedia(it, stream, cancellation) } }
            cancellation.check()
            return finishPublication(pending)
        } catch (ex: Exception) {
            if (deleteIncomplete(pending.uri, ex)) journal.removed(pending.uri)
            throw ex
        }
    }

    fun recoverPublication(pending: PendingOutput): AudioOutput? {
        val resolver = context.contentResolver
        val size = try {
            val descriptor = resolver.openFileDescriptor(pending.uri, "r") ?: throw IOException("Can’t read ${pending.uri}")
            descriptor.use { it.statSize }.takeIf { it >= 0 } ?: run {
                val input = resolver.openInputStream(pending.uri) ?: throw IOException("Can’t read ${pending.uri}")
                input.buffered().use {
                    val buffer = ByteArray(64 * 1024)
                    var length = 0L
                    while (length <= pending.bytes) {
                        val read = it.read(buffer)
                        if (read < 0) break
                        length += read
                    }
                    length
                }
            }
        } catch (ex: FileNotFoundException) {
            if (pending.mediaStore && resolver.query(pending.uri, arrayOf(MediaStore.Audio.Media._ID), null, null, null)
                    ?.use { !it.moveToFirst() } == true) return null
            throw ex
        }
        if (size == pending.bytes) return finishPublication(pending)
        if (pending.mediaStore && Build.VERSION.SDK_INT >= 29 && resolver.query(pending.uri,
                arrayOf(MediaStore.Audio.Media.IS_PENDING), null, null, null)?.use { it.moveToFirst() && it.getInt(0) == 1 } == true) {
            removePublication(pending.uri)
            return null
        }
        throw IOException("The existing file has $size bytes out of ${pending.bytes}; it may have been changed.")
    }

    private fun finishPublication(pending: PendingOutput): AudioOutput {
        val uri = pending.uri
        val name = runCatching { displayName(uri) }.getOrNull() ?: pending.name
        if (pending.mediaStore && Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            if (context.contentResolver.update(uri, values, null, null) != 1) {
                throw IOException("MediaStore could not publish $uri")
            }
        }
        return AudioOutput(uri, name, pending.mime, setModified(uri, pending.modified), pending.copied)
    }

    fun removePublication(uri: Uri) {
        val resolver = context.contentResolver
        val deleted = if (uri.authority == MediaStore.AUTHORITY) resolver.delete(uri, null, null) == 1
            else DocumentsContract.deleteDocument(resolver, uri)
        if (!deleted) throw IOException("The provider did not remove $uri")
    }

    private fun deleteIncomplete(uri: Uri, failure: Exception): Boolean = try {
        removePublication(uri)
        true
    } catch (ex: Exception) {
        failure.addSuppressed(ex)
        Log.e(LOG_TAG, "Removing incomplete output $uri", ex)
        false
    }

    fun removeEmptyDocument(uri: Uri) {
        try {
            val empty = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize == 0L } == true
            if (empty) deleteIncomplete(uri, IOException("The save was interrupted before writing $uri"))
        } catch (ex: Exception) {
            Log.w(LOG_TAG, "Checking the interrupted output $uri", ex)
        }
    }
}

internal class MediaRenameError(message: String) : IOException(message)

internal fun validMediaName(name: String): Boolean = name.isNotBlank() && name != "." && name != ".." &&
    !name.endsWith('.') && name.toByteArray(Charsets.UTF_8).size <= 255 &&
    name.none { it.isISOControl() || it in "\\/:*?\"<>|" }

internal const val PRESERVE_MODIFIED = "preserveModifiedDate"

private object ModificationTime {
    init { System.loadLibrary("avtoolbox_dates") }
    external fun set(fd: Int, millis: Long): Int
    external fun get(fd: Int): Long
}

internal fun ParcelFileDescriptor.modifiedMillis(): Long = ModificationTime.get(fd)

internal fun ParcelFileDescriptor.setModified(millis: Long): Boolean {
    val errno = ModificationTime.set(fd, millis)
    if (errno != 0) Log.d(LOG_TAG, "Preserving date through the provider: ${OsConstants.errnoName(errno)}")
    return errno == 0
}

internal fun probeMedia(
    input: String,
    name: String,
    includeStreamHashes: Boolean = false,
    inputOptions: List<String> = emptyList(),
): MediaInformation {
    val session = if (includeStreamHashes) {
        val args = listOf(
            "-v", "error", "-of", "json", "-show_format", "-show_streams", "-show_chapters",
            "-show_data_hash", "SHA256",
        ) + inputOptions + listOf("-i", input)
        MediaInformationSession.create(args.toTypedArray()).also { FFmpegKitConfig.getMediaInformationExecute(it, 5_000) }
    } else {
        FFprobeKit.getMediaInformation(input)
    }
    return session.mediaInformation ?: throw IOException(
        "FFprobe could not read $name (code ${session.returnCode}). " +
            "${session.failStackTrace.orEmpty()} ${session.output.orEmpty()}",
    )
}

internal val StreamInformation.isAttachedPicture: Boolean
    get() = allProperties?.optJSONObject("disposition")?.optInt("attached_pic") == 1

internal fun String?.toMillis(): Long? = this?.toDoubleOrNull()
    ?.takeIf { it.isFinite() && it > 0.0 && it <= Long.MAX_VALUE / 1_000.0 }
    ?.let { (it * 1_000.0).roundToLong() }

internal suspend fun runFfmpeg(
    args: List<String>,
    cancellation: ExportCancellation,
    onProgress: (Double) -> Unit = {},
): FFmpegSession = suspendCoroutine { continuation ->
    val session = FFmpegKit.executeWithArgumentsAsync(
        args.toTypedArray(),
        { completed -> continuation.resume(completed) },
        {},
        { stats -> onProgress(stats.time.toDouble()) },
    )
    cancellation.attach(session.sessionId)
}.also { cancellation.detach() }

internal fun copyMedia(input: InputStream, output: OutputStream, cancellation: ExportCancellation) {
    val buffer = ByteArray(64 * 1024)
    while (true) {
        cancellation.check()
        val count = input.read(buffer)
        if (count < 0) return
        output.write(buffer, 0, count)
    }
}
