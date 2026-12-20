package com.humga.avtoolbox

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StreamInformation
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

internal sealed interface CoverChange {
    data object Remove : CoverChange
    data class Replace(val image: Bitmap, val jpeg: ByteArray) : CoverChange
}

internal fun readCoverImage(resolver: ContentResolver, uri: Uri): CoverChange.Replace {
    val limit = 1_600
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw MetadataError("Choose a readable image.")
    val options = BitmapFactory.Options()
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2 * limit) sample *= 2
    options.inSampleSize = sample
    val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw MetadataError("The cover image couldn’t be decoded.")
    val orientation = runCatching {
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    }.getOrNull()
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(270f); matrix.postScale(-1f, 1f) }
    }
    val scale = minOf(1f, limit.toFloat() / maxOf(decoded.width, decoded.height))
    matrix.postScale(scale, scale)
    val image = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    if (image !== decoded) decoded.recycle()
    val buffer = ByteArrayOutputStream()
    if (!image.compress(Bitmap.CompressFormat.JPEG, 92, buffer)) throw MetadataError("The cover image couldn’t be prepared.")
    return CoverChange.Replace(image, buffer.toByteArray())
}

internal suspend fun embeddedPicture(
    input: List<String>,
    artwork: StreamInformation,
    cacheDir: File,
    name: String,
    cancellation: ExportCancellation,
): ByteArray {
    val image = File.createTempFile("cover-", ".img", cacheDir)
    try {
        val args = input + listOf("-map", "0:${artwork.index}", "-c", "copy", "-frames:v", "1",
            "-f", "image2pipe", image.absolutePath)
        val session = runFfmpeg(args, cancellation)
        cancellation.check()
        if (!ReturnCode.isSuccess(session.returnCode) || image.length() !in 1L..(16L * 1024 * 1024)) {
            throw IOException("Reading cover art from $name failed. ${session.output.orEmpty()}")
        }
        return image.readBytes()
    } finally {
        image.delete()
    }
}

internal fun picturePreview(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 960) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

internal fun pictureComment(
    bytes: ByteArray, mime: String, title: String, width: Int, height: Int, type: Int,
): String {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { data ->
        fun writeString(text: String) {
            val value = text.toByteArray(Charsets.UTF_8)
            data.writeInt(value.size)
            data.write(value)
        }
        data.writeInt(type)
        writeString(mime)
        writeString(title)
        data.writeInt(width)
        data.writeInt(height)
        data.writeInt(0)
        data.writeInt(0)
        data.writeInt(bytes.size)
        data.write(bytes)
    }
    return Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP)
}
