package com.humga.avtoolbox

import android.content.Context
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
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.roundToLong

internal class MediaAccess(private val context: Context) {
    fun displayName(uri: Uri): String? = context.contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() && it != "null" }
        }

    fun inputParameter(uri: Uri): String =
        FFmpegKitConfig.getSafParameterForRead(context, uri)
            ?: throw IOException("Unable to open the selected file: $uri")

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
            val mediaUri = when {
                uri.authority == MediaStore.AUTHORITY -> uri
                Build.VERSION.SDK_INT >= 29 && uri.authority == "com.android.externalstorage.documents" ->
                    MediaStore.getMediaUri(context, uri)
                Build.VERSION.SDK_INT >= 31 && uri.authority == "com.android.providers.media.documents" ->
                    MediaStore.getMediaUri(context, uri)
                else -> null
            } ?: return false
            val path = resolver.query(mediaUri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            path != null && File(path).setLastModified(millis)
        } catch (ex: Exception) {
            Log.w(LOG_TAG, "Preserving the modified date for $uri", ex)
            false
        }
    }

    fun publishDocument(
        file: File,
        uri: Uri,
        name: String,
        mimeType: String,
        modified: Long?,
        cancellation: ExportCancellation,
    ): AudioOutput {
        val output = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("Unable to write $uri")
        output.use { stream -> file.inputStream().use { copyMedia(it, stream, cancellation) } }
        cancellation.check()
        val actualName = runCatching { displayName(uri) }.getOrNull() ?: name
        return AudioOutput(uri, actualName, mimeType, setModified(uri, modified))
    }

    fun deleteIncomplete(uri: Uri, failure: Exception) {
        try {
            if (!DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                Log.w(LOG_TAG, "Provider did not remove incomplete output $uri")
            }
        } catch (ex: Exception) {
            failure.addSuppressed(ex)
            Log.e(LOG_TAG, "Removing incomplete output $uri", ex)
        }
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
