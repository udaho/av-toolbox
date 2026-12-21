package com.humga.avtoolbox

import android.content.ContentResolver
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal const val RECENT_FILES = "recentFiles"
internal const val RETIRED_EXPORT_FOLDERS = "retiredExportFolders"
internal const val PENDING_RECENT_GRANTS = "pendingRecentGrants"
internal const val EXPORT_FOLDER_URI = "folderUri"
private const val RECENT_LIMIT = 32
internal const val EXPORT_HISTORY_REFERENCES = "exportHistoryReferences"
private const val READ_GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION
private const val WRITE_GRANT = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

internal data class RecentFile(val uri: Uri, val name: String, val hasVideo: Boolean, val ownedGrants: Int)

internal data class RemovedRecentFile(val file: RecentFile, val index: Int, val next: Uri?)

internal class RecentFiles(private val resolver: ContentResolver, private val preferences: SharedPreferences) {
    private companion object {
        // Studio instances share grants. Their file selections are managed on the main thread.
        val openFiles = mutableMapOf<Uri, Int>()
    }

    init {
        val entries = load()
        val pending = pendingGrants()
        for (key in pending.keys().asSequence().toList()) {
            val uri = Uri.parse(key)
            if (uri in openFiles || uri in durableReferences()) continue
            val flags = pending.remove(key) as? Int ?: continue
            if (entries.none { it.uri == uri }) dropAccess(uri, flags)
        }
        savePendingGrants(pending)
        releaseUnusedFolders(entries)
    }

    fun load(): List<RecentFile> {
        val saved = preferences.getString(RECENT_FILES, null) ?: return emptyList()
        return try {
            val entries = JSONArray(saved)
            (0 until minOf(entries.length(), RECENT_LIMIT)).mapNotNull { index ->
                val entry = entries.optJSONObject(index) ?: return@mapNotNull null
                val uri = entry.optString("uri").takeIf(String::isNotBlank) ?: return@mapNotNull null
                val grants = entry.optInt("ownedGrants", if (entry.optBoolean("ownsGrant")) READ_GRANT else 0)
                RecentFile(Uri.parse(uri), entry.optString("name"), entry.optBoolean("video"), grants)
            }
        } catch (ex: JSONException) {
            Log.w(LOG_TAG, "Reading recent files", ex)
            emptyList()
        }
    }

    fun record(source: SourceVideo) = record(source.uri, source.name, source.hasVideo)

    fun record(output: AudioOutput) = record(output.uri, output.name, output.mimeType.startsWith("video/"))

    fun record(uri: Uri, name: String, hasVideo: Boolean, replaces: Uri? = null) {
        val entries = load()
        val inherited = entries.firstOrNull { it.uri == replaces && it.uri != uri }
        val existing = entries.firstOrNull { it.uri == uri }
        val keep = keepAccess(uri)
        val owned = (existing?.ownedGrants ?: 0) or reclaimGrant(uri) or keep
        val moved = if (inherited != null) inherited.ownedGrants and persistedGrants(uri) else 0
        val updated = listOf(RecentFile(uri, name, hasVideo, owned or moved)) + entries.filterNot { it.uri == uri || it.uri == replaces }
        store(updated.take(RECENT_LIMIT))
        updated.drop(RECENT_LIMIT).forEach(::releaseGrant)
        inherited?.let(::releaseGrant)
    }

    fun remove(uri: Uri): RemovedRecentFile? {
        val entries = load()
        val index = entries.indexOfFirst { it.uri == uri }
        if (index < 0) return null
        val removed = entries[index]
        retain(uri)
        store(entries.filterNot { it.uri == uri })
        releaseGrant(removed)
        return RemovedRecentFile(removed, index, entries.getOrNull(index + 1)?.uri)
    }

    fun undo(removal: RemovedRecentFile) {
        val uri = removal.file.uri
        val entries = load().toMutableList()
        if (entries.none { it.uri == uri }) {
            val next = entries.indexOfFirst { it.uri == removal.next }
            val index = if (next >= 0) next else removal.index.coerceAtMost(minOf(entries.size, RECENT_LIMIT - 1))
            reclaimGrant(uri)
            entries.add(index, removal.file)
            store(entries.take(RECENT_LIMIT))
            entries.drop(RECENT_LIMIT).forEach(::releaseGrant)
        }
        release(uri)
    }

    fun retain(uri: Uri) {
        openFiles[uri] = (openFiles[uri] ?: 0) + 1
    }

    fun retainForExport(uri: Uri, writable: Boolean) {
        retain(uri)
        val flags = keepAccess(uri, READ_GRANT or if (writable) WRITE_GRANT else 0)
        if (flags != 0) deferGrant(uri, flags)
    }

    fun ensurePersistentRead(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val granted = keepAccess(uri, READ_GRANT)
        if (granted != 0) deferGrant(uri, granted)
        if (persistedGrants(uri) and READ_GRANT != 0) return true
        if (!DocumentsContract.isTreeUri(uri)) return false
        val provider = uri.authority ?: return false
        val tree = DocumentsContract.buildTreeDocumentUri(provider, DocumentsContract.getTreeDocumentId(uri))
        return persistedGrants(tree) and READ_GRANT != 0
    }

    fun release(uri: Uri) {
        val remaining = (openFiles[uri] ?: return) - 1
        if (remaining > 0) {
            openFiles[uri] = remaining
        } else {
            openFiles.remove(uri)
            if (uri !in durableReferences()) {
                val flags = reclaimGrant(uri)
                if (flags != 0) dropAccess(uri, flags)
            }
            releaseUnusedFolders(load())
        }
    }

    fun setHistoryReferences(references: Set<Uri>) {
        val previous = historyReferences()
        if (references == previous) return
        preferences.edit().putStringSet(EXPORT_HISTORY_REFERENCES, references.map { it.toString() }.toSet()).apply()
        releaseUnusedReferences(previous - references)
    }

    fun releaseUnusedReferences(candidates: Collection<Uri>) {
        val entries = load()
        val retained = durableReferences()
        for (uri in candidates) {
            if (uri !in openFiles && uri !in retained && entries.none { it.uri == uri }) {
                val flags = reclaimGrant(uri)
                if (flags != 0) dropAccess(uri, flags)
            }
        }
        releaseUnusedFolders(entries)
    }

    private fun historyReferences(): Set<Uri> = preferences.getStringSet(EXPORT_HISTORY_REFERENCES, emptySet())
        .orEmpty().map(Uri::parse).toSet()

    private fun durableReferences(): Set<Uri> = historyReferences() +
        preferences.getStringSet(LIBRARY_REFERENCES, emptySet()).orEmpty().map(Uri::parse)

    fun retireExportFolder(uri: Uri) {
        val retired = preferences.getStringSet(RETIRED_EXPORT_FOLDERS, emptySet()).orEmpty()
        preferences.edit().putStringSet(RETIRED_EXPORT_FOLDERS, retired + uri.toString()).apply()
        releaseUnusedFolders(load())
    }

    private fun store(entries: List<RecentFile>) {
        val values = JSONArray()
        for (entry in entries) {
            values.put(JSONObject().put("uri", entry.uri.toString()).put("name", entry.name)
                .put("video", entry.hasVideo).put("ownedGrants", entry.ownedGrants))
        }
        preferences.edit().putString(RECENT_FILES, values.toString()).apply()
        releaseUnusedFolders(entries)
    }

    private fun persistedGrants(uri: Uri): Int = try {
        val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
        (if (grant?.isReadPermission == true) READ_GRANT else 0) or (if (grant?.isWritePermission == true) WRITE_GRANT else 0)
    } catch (ex: RuntimeException) {
        Log.d(LOG_TAG, "Checking access for a recent file $uri", ex)
        0
    }

    private fun keepAccess(uri: Uri, requested: Int = READ_GRANT or WRITE_GRANT): Int {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return 0
        val existing = persistedGrants(uri)
        val missing = requested and existing.inv()
        if (missing == 0) return 0
        return try {
            resolver.takePersistableUriPermission(uri, missing)
            missing
        } catch (ex: RuntimeException) {
            Log.d(LOG_TAG, "Keeping read and write access for a recent file $uri", ex)
            if (missing and READ_GRANT == 0 || missing == READ_GRANT) return 0
            try {
                resolver.takePersistableUriPermission(uri, READ_GRANT)
                READ_GRANT
            } catch (readError: RuntimeException) {
                Log.d(LOG_TAG, "Keeping read access for a recent file $uri", readError)
                0
            }
        }
    }

    private fun releaseGrant(entry: RecentFile) {
        if (entry.ownedGrants == 0) return
        if (entry.uri in openFiles || entry.uri in durableReferences()) {
            deferGrant(entry.uri, entry.ownedGrants)
        } else dropAccess(entry.uri, entry.ownedGrants)
    }

    private fun deferGrant(uri: Uri, flags: Int) {
        val pending = pendingGrants()
        val key = uri.toString()
        pending.put(key, pending.optInt(key) or flags)
        savePendingGrants(pending)
    }

    private fun releaseUnusedFolders(entries: List<RecentFile>) {
        val retired = preferences.getStringSet(RETIRED_EXPORT_FOLDERS, emptySet()).orEmpty()
        if (retired.isEmpty()) return
        val inUse = (entries.map { it.uri } + openFiles.keys + durableReferences()).mapNotNull { uri ->
            if (DocumentsContract.isTreeUri(uri)) {
                uri.authority?.let { DocumentsContract.buildTreeDocumentUri(it, DocumentsContract.getTreeDocumentId(uri)).toString() }
            } else null
        }.toSet()
        val current = preferences.getString(EXPORT_FOLDER_URI, null)
        val releasable = retired.filter { it != current && it !in inUse }
        if (releasable.isEmpty()) return
        releasable.forEach { dropAccess(Uri.parse(it), READ_GRANT or WRITE_GRANT) }
        preferences.edit().putStringSet(RETIRED_EXPORT_FOLDERS, retired - releasable.toSet()).apply()
    }


    private fun pendingGrants(): JSONObject = try {
        JSONObject(preferences.getString(PENDING_RECENT_GRANTS, "{}").orEmpty())
    } catch (ex: JSONException) {
        Log.w(LOG_TAG, "Reading deferred recent-file grants", ex)
        JSONObject()
    }

    private fun reclaimGrant(uri: Uri): Int {
        val pending = pendingGrants()
        val flags = pending.remove(uri.toString()) as? Int ?: return 0
        savePendingGrants(pending)
        return flags
    }

    private fun savePendingGrants(pending: JSONObject) {
        val saved = pending.takeIf { it.length() != 0 }?.toString()
        preferences.edit().putString(PENDING_RECENT_GRANTS, saved).apply()
    }

    private fun dropAccess(uri: Uri, grants: Int) {
        try {
            resolver.releasePersistableUriPermission(uri, grants)
        } catch (ex: RuntimeException) {
            Log.d(LOG_TAG, "Releasing read access for a recent file $uri", ex)
        }
    }
}
