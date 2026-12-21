package com.humga.avtoolbox

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

internal data class TagRecovery(val uri: Uri, val name: String, val journalUri: Uri)

internal class OriginalMedia(private val context: Context) {
    private val resolver = context.contentResolver
    private val access = MediaAccess(context)
    private val directory = File(context.noBackupFilesDir, "tag-recovery")

    fun canWrite(uri: Uri): Boolean {
        if (!DocumentsContract.isDocumentUri(context, uri)) return uri.authority == MediaStore.AUTHORITY
        val flagColumn = DocumentsContract.Document.COLUMN_FLAGS
        return try {
            resolver.query(uri, arrayOf(flagColumn), null, null, null)?.use { cursor ->
                cursor.moveToFirst() && (cursor.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
            } ?: false
        } catch (ex: Exception) {
            Log.w(LOG_TAG, "Checking write access for $uri", ex)
            false
        }
    }

    suspend fun pending(uri: Uri): TagRecovery? = lock.withLock {
        pendingLocked(uri)
    }

    suspend fun <T> withoutPendingRecovery(uri: Uri, action: () -> T): T = lock.withLock {
        if (pendingLocked(uri) != null) {
            throw MetadataError("Open Edit tags and restore the backup before renaming this file.")
        }
        action()
    }

    suspend fun <T> replace(
        uri: Uri,
        name: String,
        replacement: File,
        cancellation: ExportCancellation,
        committing: () -> Unit,
        prepare: suspend (File) -> T,
    ): T = lock.withLock {
        checkWritable(uri)
        if (pendingLocked(uri) != null) throw MetadataError("Restore the backup from the interrupted save first.")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create $directory")
        val journalUri = recoveryIdentity(uri)
        val backup = backupFor(journalUri)
        val journal = journalFor(journalUri)
        var journalWritten = false
        var restoredModified: Long? = null
        try {
            openOriginal(uri).use { original ->
                val beforeModified = original.modifiedMillis()
                val before = original.readFromStart().use { input ->
                    FileOutputStream(backup).use { file ->
                        val digest = MessageDigest.getInstance("SHA-256")
                        copyMedia(input, DigestOutputStream(file, digest), cancellation)
                        file.fd.sync()
                        digest.digest().asHex()
                    }
                }
                val result = prepare(backup)
                val after = replacement.inputStream().use { digest(it, cancellation) }
                if (original.readFromStart().use { digest(it, cancellation) } != before) {
                    throw MetadataError("The original changed during the save. Reopen it and try again.")
                }
                cancellation.beginCommit()
                committing()
                val record = JSONObject().put("name", name).put("before", before).put("after", after)
                    .put("modified", beforeModified)
                val recordBytes = record.toString().toByteArray(Charsets.UTF_8)
                val stream = journal.startWrite()
                try {
                    stream.write(recordBytes)
                    journal.finishWrite(stream)
                } catch (ex: Exception) {
                    journal.failWrite(stream)
                    throw ex
                }
                try {
                    if (!journal.readFully().contentEquals(recordBytes)) {
                        throw IOException("The recovery record could not be verified")
                    }
                } catch (ex: Exception) {
                    journal.delete()
                    throw ex
                }
                journalWritten = true
                try {
                    original.writeAndVerify(replacement, after)
                } catch (ex: Exception) {
                    try {
                        original.writeAndVerify(backup, before)
                        restoredModified = beforeModified.takeIf { it > 0 }
                        journal.delete()
                        journalWritten = false
                    } catch (restoreError: Exception) {
                        ex.addSuppressed(restoreError)
                    }
                    throw ex
                }
                result
            }.also {
                journal.delete()
                journalWritten = false
            }
        } finally {
            access.setModified(uri, restoredModified)
            if (!journalWritten) backup.delete()
        }
    }

    suspend fun restore(recovery: TagRecovery) = lock.withLock {
        val record = record(recovery.journalUri) ?: return@withLock
        val backup = backupFor(recovery.journalUri)
        val checksum = backup.inputStream().use { digest(it, ExportCancellation()) }
        if (checksum != record.getString("before")) throw IOException("The original backup failed its integrity check")
        openOriginal(recovery.uri).use { descriptor ->
            descriptor.writeAndVerify(backup, checksum)
        }
        access.setModified(recovery.uri, record.optLong("modified").takeIf { it > 0 })
        journalFor(recovery.journalUri).delete()
        backup.delete()
    }

    private fun pendingLocked(uri: Uri): TagRecovery? {
        val checksum by lazy {
            try {
                resolver.openInputStream(uri)?.use { digest(it, ExportCancellation()) }
            } catch (_: IOException) {
                null
            }
        }
        for (journalUri in recoveryLocations(uri)) {
            val record = record(journalUri) ?: continue
            if (checksum == record.getString("before") || checksum == record.getString("after")) {
                journalFor(journalUri).delete()
                backupFor(journalUri).delete()
            } else {
                return TagRecovery(uri, record.getString("name"), journalUri)
            }
        }
        return null
    }

    private fun recoveryIdentity(uri: Uri): Uri {
        val authority = uri.authority ?: return uri
        if (!DocumentsContract.isDocumentUri(context, uri)) return uri
        return DocumentsContract.buildDocumentUri(authority, DocumentsContract.getDocumentId(uri))
    }

    private fun recoveryLocations(uri: Uri): Sequence<Uri> = sequence {
        val identity = recoveryIdentity(uri)
        yield(identity)
        yield(uri)
        if (DocumentsContract.isDocumentUri(context, uri)) {
            val id = DocumentsContract.getDocumentId(uri)
            // Older versions used the exact picker or export URI as their recovery key.
            for (grant in resolver.persistedUriPermissions) {
                val root = grant.uri
                if (root.authority == uri.authority && DocumentsContract.isTreeUri(root)) {
                    yield(DocumentsContract.buildDocumentUriUsingTree(root, id))
                }
            }
        }
    }.distinct()

    private fun record(uri: Uri): JSONObject? = try {
        JSONObject(journalFor(uri).readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) {
        null
    }

    private fun checkWritable(uri: Uri) {
        if (!canWrite(uri)) throw MetadataError("This file is read-only. Use Save tagged copy.")
    }

    private fun openOriginal(uri: Uri): ParcelFileDescriptor {
        val descriptor = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (ex: SecurityException) {
            throw MetadataError("Android denied write access. Use Save tagged copy.", ex)
        } catch (ex: FileNotFoundException) {
            throw MetadataError("This provider couldn’t open the original for writing. Use Save tagged copy.", ex)
        } ?: throw MetadataError("This provider couldn’t open the original for writing. Use Save tagged copy.")
        try {
            val stat = Os.fstat(descriptor.fileDescriptor)
            if (!OsConstants.S_ISREG(stat.st_mode)) {
                throw MetadataError("This provider offers a stream for this file. Use Save tagged copy.")
            }
            return descriptor
        } catch (ex: Exception) {
            descriptor.close()
            throw ex
        }
    }

    private fun ParcelFileDescriptor.readFromStart(): InputStream {
        Os.lseek(fileDescriptor, 0L, OsConstants.SEEK_SET)
        return ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fileDescriptor))
    }

    private fun ParcelFileDescriptor.writeAndVerify(file: File, expected: String) {
        val operation = ExportCancellation()
        Os.lseek(fileDescriptor, 0L, OsConstants.SEEK_SET)
        ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fileDescriptor)).use { output ->
            file.inputStream().use { input -> copyMedia(input, output, operation) }
        }
        Os.ftruncate(fileDescriptor, file.length())
        Os.fsync(fileDescriptor)
        if (readFromStart().use { digest(it, operation) } != expected) {
            throw IOException("The original file did not match the verified replacement")
        }
    }

    private fun journalFor(uri: Uri) = AtomicFile(File(directory, "${fileKey(uri)}.json"))

    private fun backupFor(uri: Uri) = File(directory, "${fileKey(uri)}.original")

    private fun fileKey(uri: Uri): String =
        MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray(Charsets.UTF_8)).asHex()

    private companion object {
        val lock = Mutex()
    }
}

private fun digest(input: InputStream, cancellation: ExportCancellation): String {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        cancellation.check()
        val count = input.read(buffer)
        if (count < 0) return hash.digest().asHex()
        hash.update(buffer, 0, count)
    }
}

private fun ByteArray.asHex(): String = joinToString("") { "%02x".format(it) }
