package com.humga.avtoolbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException

internal const val SHOW_EXPORTS = "com.humga.avtoolbox.SHOW_EXPORTS"
private const val HISTORY_LIMIT = 24
internal const val EXPORT_CHANNEL_ID = "media_exports"
private const val RUNNING_NOTICE = 1
private const val FINISHED_NOTICE = 2

internal enum class JobStatus(val label: String) {
    QUEUED("Queued"), RUNNING("Running"), COMPLETE("Completed"), FAILED("Needs attention"),
    CANCELLED("Cancelled"), INTERRUPTED("Interrupted"), RECOVERING("Checking interrupted output"),
    ;

    val active get() = this == QUEUED || this == RUNNING
}

internal data class ExportItem(
    val name: String,
    val output: AudioOutput? = null,
    val error: String? = null,
    val pending: PendingOutput? = null,
)

internal data class PendingOutput(
    val uri: Uri,
    val name: String,
    val mime: String,
    val bytes: Long,
    val modified: Long?,
    val copied: Boolean,
    val mediaStore: Boolean = false,
)

internal data class ExportJob(
    val id: String,
    val title: String,
    val sourceName: String,
    val destination: String,
    val time: Long,
    val items: List<ExportItem>,
    val status: JobStatus = JobStatus.QUEUED,
    val activeItem: Int? = null,
    val fraction: Float? = null,
    val cancelling: Boolean = false,
    val retry: AudioBatch? = null,
    val pendingUri: Uri? = null,
) {
    val completed get() = items.count { it.output != null }
}

internal object BackgroundExports {
    private val state = MutableStateFlow<List<ExportJob>>(emptyList())
    val jobs = state.asStateFlow()

    private lateinit var app: Context
    private lateinit var recents: RecentFiles
    private val queue = ArrayDeque<ExportWork>()
    private val sourceWrites = mutableMapOf<Uri, Uri>()
    private val main = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var running: ExportWork? = null
    private var stopping = false

    fun initialize(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        val prefs = app.getSharedPreferences("studio", Context.MODE_PRIVATE)
        recents = RecentFiles(app.contentResolver, prefs)
        val previous = app.getSharedPreferences("exports", Context.MODE_PRIVATE).getString("history", null)
        if (previous != null) {
            try {
                val array = JSONArray(previous)
                state.value = (0 until array.length()).mapNotNull { index ->
                    try {
                        readJob(array.getJSONObject(index))
                    } catch (ex: Exception) {
                        Log.w(LOG_TAG, "Reading export history entry $index", ex)
                        null
                    }
                }
            } catch (ex: Exception) {
                Log.w(LOG_TAG, "Reading export history", ex)
            }
        }
        val abandoned = state.value.filter { it.status.active && it.items.none { out -> out.pending != null } }
            .mapNotNull { it.pendingUri }
        abandoned.forEach(recents::retain)
        val recovering = state.value.filter { job -> job.items.any { it.pending != null } }
        state.value = state.value.map { item ->
            when {
                item in recovering -> item.copy(status = JobStatus.RECOVERING, pendingUri = null)
                item.status.active -> item.copy(status = JobStatus.INTERRUPTED, pendingUri = null)
                else -> item
            }
        }
        persist()
        for (uri in abandoned) {
            main.launch {
                try {
                    withContext(Dispatchers.IO) { MediaAccess(app).removeEmptyDocument(uri) }
                } finally {
                    recents.release(uri)
                }
            }
        }
        for (entry in recovering) {
            recoverInterrupted(entry.id)
        }
    }

    fun enqueue(
        title: String,
        sourceName: String,
        destination: String,
        names: List<String>,
        inputs: List<Uri>,
        outputUri: Uri? = null,
        retry: AudioBatch? = null,
        run: suspend ExportTask.() -> Unit,
    ): String? {
        val item = ExportJob(UUID.randomUUID().toString(), title, sourceName, destination, System.currentTimeMillis(),
            names.map { ExportItem(it) }, retry = retry, pendingUri = outputUri)
        return submit(item, inputs, run)
    }

    fun retry(id: String) {
        val item = state.value.firstOrNull { it.id == id && !it.status.active && it.items.none { out -> out.pending != null } } ?: return
        val batch = item.retry ?: return
        val missing = item.items.indices.filter { item.items[it].output == null }
        if (missing.isEmpty()) return
        val queued = item.copy(status = JobStatus.QUEUED, time = System.currentTimeMillis(),
            items = item.items.map { if (it.output == null) it.copy(error = null) else it })
        submit(queued, listOfNotNull(batch.source, batch.folder?.uri)) { batch.export(app, this, missing) }
    }

    fun checkRecovery(id: String) {
        val item = state.value.firstOrNull { it.id == id } ?: return
        if (item.status.active || item.status == JobStatus.RECOVERING || item.items.none { it.pending != null }) return
        recoverInterrupted(id)
    }

    fun discardRecovery(id: String) {
        update(id, save = true) { job ->
            if (job.status.active || job.status == JobStatus.RECOVERING) job else job.copy(items = job.items.map {
                if (it.pending == null) it else it.copy(pending = null, error = "Check the destination before retrying this file.")
            })
        }
    }

    fun removeUnresolvedOutputs(id: String) {
        val job = state.value.firstOrNull { it.id == id } ?: return
        if (job.status.active || job.status == JobStatus.RECOVERING) return
        update(id) { it.copy(status = JobStatus.RECOVERING) }
        main.launch {
            for ((index, item) in job.items.withIndex()) {
                val pending = item.pending ?: continue
                try {
                    withContext(Dispatchers.IO) { MediaAccess(app).removePublication(pending.uri) }
                    publicationRemoved(id, index, pending.uri)
                } catch (ex: Exception) {
                    Log.e(LOG_TAG, "Removing unresolved output ${pending.uri}", ex)
                    update(id, save = true) { current -> current.copy(items = current.items.mapIndexed { slot, row ->
                        if (slot == index) row.copy(error = "The provider couldn’t remove this output.") else row
                    }) }
                }
            }
            update(id, save = true) { it.copy(status = JobStatus.INTERRUPTED) }
        }
    }

    private fun recoverInterrupted(id: String) {
        update(id, save = true) { it.copy(status = JobStatus.RECOVERING) }
        main.launch {
            recoverPending(id)
            update(id, save = true) {
                val status = if (it.completed == it.items.size) JobStatus.COMPLETE else JobStatus.INTERRUPTED
                it.copy(status = status)
            }
        }
    }

    fun beginSourceWrite(uri: Uri): Boolean {
        val identity = documentIdentity(uri)
        if (running?.identities?.contains(identity) == true || queue.any { identity in it.identities }) return false
        if (sourceWrites.containsValue(identity) || state.value.any { job ->
                job.items.any { it.pending?.uri?.let(::documentIdentity) == identity }
            }) return false
        sourceWrites[uri] = identity
        return true
    }

    fun endSourceWrite(uri: Uri) {
        sourceWrites.remove(uri)
    }

    fun renamed(old: Uri, renamed: SourceVideo) {
        val identity = sourceWrites[old] ?: documentIdentity(old)
        var changed = false
        state.value = state.value.map { job ->
            val retry = job.retry?.takeIf { it.source == old || documentIdentity(it.source) == identity }
            val items = job.items.map { item ->
                val output = item.output
                if (output != null && (output.uri == old || documentIdentity(output.uri) == identity)) {
                    changed = true
                    item.copy(output = output.copy(uri = renamed.uri, name = renamed.name))
                } else item
            }
            if (retry != null) changed = true
            job.copy(items = items, sourceName = if (retry != null) renamed.name else job.sourceName,
                retry = retry?.copy(source = renamed.uri, modified = renamed.modified) ?: job.retry)
        }
        if (changed) persist()
    }

    private fun documentIdentity(uri: Uri): Uri {
        val authority = uri.authority ?: return uri
        val supportsMediaUri = authority == "com.android.externalstorage.documents" ||
            (Build.VERSION.SDK_INT >= 31 && authority == "com.android.providers.media.documents")
        val mediaUri = if (authority == MediaStore.AUTHORITY) uri
        else if (Build.VERSION.SDK_INT >= 29 && supportsMediaUri) {
            try {
                MediaStore.getMediaUri(app, uri)
            } catch (ex: RuntimeException) {
                Log.d(LOG_TAG, "Checking the MediaStore identity of $uri", ex)
                null
            }
        } else null
        if (mediaUri != null) {
            val id = mediaUri.lastPathSegment?.toLongOrNull()
            val volume = mediaUri.pathSegments.firstOrNull()
            if (id != null && volume != null) return MediaStore.Files.getContentUri(if (volume == "internal") volume else "external", id)
        }
        if (!DocumentsContract.isDocumentUri(app, uri)) return uri
        return DocumentsContract.buildDocumentUri(authority, DocumentsContract.getDocumentId(uri))
    }

    private fun submit(item: ExportJob, inputs: List<Uri>, run: suspend ExportTask.() -> Unit): String? {
        val references = (inputs + listOfNotNull(item.pendingUri)).distinct()
        val identities = references.map(::documentIdentity).toSet()
        val unavailable = when {
            stopping -> "Android is stopping the previous export. Try again in a moment."
            identities.any(sourceWrites::containsValue) -> "A file is being edited. Try again after the edit finishes."
            else -> null
        }
        if (unavailable != null) {
            val failed = item.copy(status = JobStatus.FAILED, pendingUri = null, items = item.items.map {
                if (it.output == null) it.copy(error = unavailable) else it
            })
            item.pendingUri?.let { uri -> main.launch(Dispatchers.IO) { MediaAccess(app).removeEmptyDocument(uri) } }
            insert(failed)
            return failed.id
        }
        val work = ExportWork(item.id, references, identities, item.pendingUri, run = run)
        references.forEach { recents.retainForExport(it, writable = it == item.pendingUri) }
        queue.addLast(work)
        try {
            val documents = inputs.filter { it.scheme == ContentResolver.SCHEME_CONTENT }
            val output = item.pendingUri?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
            startService(documents, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (output != null) startService(listOf(output), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (ex: RuntimeException) {
            Log.e(LOG_TAG, "Starting export for ${item.sourceName}", ex)
            queue.remove(work)
            references.forEach(recents::release)
            work.destination?.let { uri -> main.launch(Dispatchers.IO) { MediaAccess(app).removeEmptyDocument(uri) } }
            val failed = item.copy(status = JobStatus.FAILED, pendingUri = null, items = item.items.map {
                if (it.output == null) it.copy(error = "Android couldn’t start the background export. Try again from the app.") else it
            })
            insert(failed)
            return failed.id
        }
        insert(item)
        return item.id
    }

    private fun startService(uris: List<Uri>, flags: Int) {
        val intent = Intent(app, ExportService::class.java)
        if (uris.isNotEmpty()) {
            intent.clipData = ClipData.newRawUri("Export documents", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            intent.addFlags(flags)
        }
        if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
    }

    private fun insert(item: ExportJob) {
        val others = state.value.filterNot { it.id == item.id }
        val active = others.filter { it.status.active || it.items.any { out -> out.pending != null } }
        val finished = others.filterNot { it in active }.take((HISTORY_LIMIT - 1 - active.size).coerceAtLeast(0))
        state.value = (listOf(item) + active + finished).sortedByDescending { it.time }
        persist()
    }

    fun cancel(id: String) {
        val work = running?.takeIf { it.id == id } ?: queue.firstOrNull { it.id == id } ?: return
        if (work.token.cancel()) update(id) { it.copy(cancelling = true) }
    }

    fun stopProcessing() {
        stopping = running != null
        running?.let { cancel(it.id) }
        failToStart()
    }

    fun next(): ExportWork? {
        if (running != null || queue.isEmpty()) return null
        val work = queue.removeFirst()
        running = work
        update(work.id) { it.copy(status = JobStatus.RUNNING) }
        return work
    }

    fun hasWork() = running != null || queue.isNotEmpty()

    fun failToStart() {
        while (queue.isNotEmpty()) {
            val work = queue.removeFirst()
            val destination = work.destination
            update(work.id, save = true) { item ->
                item.copy(status = JobStatus.FAILED, pendingUri = null, items = item.items.map {
                    if (it.output == null) it.copy(error = "Android couldn’t start the background export.") else it
                })
            }
            main.launch {
                if (destination != null) withContext(Dispatchers.IO) { MediaAccess(app).removeEmptyDocument(destination) }
                work.references.forEach(recents::release)
            }
        }
    }

    suspend fun execute(work: ExportWork): ExportJob? {
        val task = ExportTask(work.id, work.token)
        try {
            work.token.check()
            task.workBlock(work)
        } catch (ex: CancellationException) {
            if (!work.token.requested) failRemaining(work.id, "Android interrupted the export.")
        } catch (ex: Exception) {
            Log.e(LOG_TAG, "Running export ${work.id}", ex)
            failRemaining(work.id, ex.message.takeIf { ex is MetadataError } ?: "The output couldn’t be saved.")
        } catch (ex: LinkageError) {
            Log.e(LOG_TAG, "Starting the media engine for export ${work.id}", ex)
            failRemaining(work.id, "The media engine couldn’t start on this device.")
        } finally {
            recoverPending(work.id)
            val item = state.value.firstOrNull { it.id == work.id }
            if (item?.completed == 0) work.destination?.let { uri ->
                withContext(Dispatchers.IO) { MediaAccess(app).removeEmptyDocument(uri) }
            }
            update(work.id, save = true) {
                val status = when {
                    it.completed == it.items.size -> JobStatus.COMPLETE
                    work.token.requested -> JobStatus.CANCELLED
                    else -> JobStatus.FAILED
                }
                it.copy(status = status, activeItem = null, fraction = null, pendingUri = null, cancelling = false)
            }
            work.references.forEach(recents::release)
            running = null
            stopping = false
        }
        return state.value.firstOrNull { it.id == work.id }
    }

    private fun failRemaining(id: String, message: String) {
        update(id) { job -> job.copy(items = job.items.map {
            if (it.output == null && it.error == null) it.copy(error = message) else it
        }) }
    }

    internal fun update(id: String, save: Boolean = false, change: (ExportJob) -> ExportJob) {
        state.value = state.value.map { if (it.id == id) change(it) else it }
        if (save) persist()
    }

    internal fun record(id: String, index: Int, output: AudioOutput) {
        update(id, save = true) { job ->
            job.copy(items = job.items.mapIndexed { slot, item ->
                if (slot == index) item.copy(output = output, error = null, pending = null) else item
            })
        }
        recents.record(output)
    }

    fun stage(id: String, index: Int, pending: PendingOutput) {
        update(id) { job -> job.copy(items = job.items.mapIndexed { slot, item ->
            if (slot == index) item.copy(pending = pending) else item
        }) }
        if (!persist(durable = true)) throw IOException("Couldn’t record the file being published.")
    }

    fun publicationRemoved(id: String, index: Int, uri: Uri) {
        update(id, save = true) { job -> job.copy(items = job.items.mapIndexed { slot, item ->
            if (slot == index && item.pending?.uri == uri) item.copy(pending = null) else item
        }) }
    }

    private suspend fun recoverPending(id: String) {
        val current = state.value.firstOrNull { it.id == id } ?: return
        for ((index, item) in current.items.withIndex()) {
            val pending = item.pending ?: continue
            try {
                val output = withContext(Dispatchers.IO) { MediaAccess(app).recoverPublication(pending) }
                if (output == null) {
                    update(id, save = true) { job -> job.copy(items = job.items.mapIndexed { slot, row ->
                        if (slot == index) row.copy(pending = null) else row
                    }) }
                } else record(id, index, output)
            } catch (ex: Exception) {
                Log.e(LOG_TAG, "Recovering interrupted audio export ${pending.uri}", ex)
                update(id, save = true) { job -> job.copy(items = job.items.mapIndexed { slot, row ->
                    if (slot == index) row.copy(error = "AVToolbox couldn’t verify this file. Restore folder access or inspect the output before retrying.")
                    else row
                }) }
            }
        }
    }

    private fun persist(durable: Boolean = false): Boolean {
        val references = state.value.flatMap { job ->
            job.items.mapNotNull { it.output?.uri ?: it.pending?.uri } +
                listOfNotNull(job.retry?.source, job.retry?.folder?.uri, job.pendingUri)
        }.toSet()
        recents.setHistoryReferences(references)
        val records = JSONArray(state.value.map(::writeJob))
        val edit = app.getSharedPreferences("exports", Context.MODE_PRIVATE).edit().putString("history", records.toString())
        if (durable) return edit.commit()
        edit.apply()
        return true
    }

    private fun writeJob(job: ExportJob): JSONObject = JSONObject()
        .put("id", job.id).put("title", job.title).put("source", job.sourceName)
        .put("destination", job.destination).put("time", job.time).put("status", job.status.name)
        .put("pending", job.pendingUri?.toString()).put("retry", job.retry?.toJson())
        .put("items", JSONArray(job.items.map { item ->
            JSONObject().put("name", item.name).put("error", item.error).put("publishing", item.pending?.let {
                JSONObject().put("uri", it.uri.toString()).put("name", it.name).put("mime", it.mime).put("bytes", it.bytes)
                    .put("modified", it.modified).put("copied", it.copied).put("mediaStore", it.mediaStore)
            }).put("output", item.output?.let {
                JSONObject().put("uri", it.uri.toString()).put("name", it.name).put("mime", it.mimeType)
                    .put("preserved", it.modifiedPreserved).put("copied", it.streamCopied)
            })
        }))

    private fun readJob(data: JSONObject): ExportJob {
        val items = data.getJSONArray("items")
        return ExportJob(data.getString("id"), data.getString("title"), data.getString("source"), data.getString("destination"),
            data.getLong("time"), (0 until items.length()).map { index ->
                val item = items.getJSONObject(index)
                val output = item.optJSONObject("output")?.let {
                    AudioOutput(Uri.parse(it.getString("uri")), it.getString("name"), it.getString("mime"),
                        it.optBoolean("preserved", true), if (it.has("copied")) it.getBoolean("copied") else null)
                }
                val pending = item.optJSONObject("publishing")?.let {
                    PendingOutput(Uri.parse(it.getString("uri")), it.getString("name"), it.getString("mime"),
                        it.getLong("bytes"), it.optLong("modified", -1L).takeIf { millis -> millis >= 0L }, it.getBoolean("copied"), it.optBoolean("mediaStore"))
                }
                ExportItem(item.getString("name"), output, item.optString("error").nonBlank(), pending)
            }, JobStatus.valueOf(data.getString("status")), retry = data.optJSONObject("retry")?.let(AudioBatch::fromJson),
            pendingUri = data.optString("pending").nonBlank()?.let(Uri::parse))
    }
}

internal class OutputJournal(
    val begin: suspend (PendingOutput) -> Unit,
    val removed: suspend (Uri) -> Unit,
)

internal data class ExportWork(
    val id: String,
    val references: List<Uri>,
    val identities: Set<Uri>,
    val destination: Uri?,
    val token: ExportCancellation = ExportCancellation(),
    val run: suspend ExportTask.() -> Unit,
)

internal class ExportTask(private val id: String, val token: ExportCancellation) {
    private val main = CoroutineScope(Dispatchers.Main.immediate)
    private var lastUpdate = 0L
    private var slot = -1

    suspend fun workBlock(work: ExportWork) = work.run(this)

    fun start(index: Int) {
        slot = index
        BackgroundExports.update(id) { it.copy(activeItem = index, fraction = null) }
    }

    fun progress(index: Int, fraction: Float) {
        val time = SystemClock.elapsedRealtime()
        if (time - lastUpdate < 175) return
        lastUpdate = time
        main.launch {
            if (slot != index) return@launch
            BackgroundExports.update(id) { job ->
                if (!job.status.active || job.activeItem != index || job.cancelling) job
                else job.copy(fraction = maxOf(job.fraction ?: 0f, fraction.coerceIn(0f, .99f)))
            }
        }
    }

    fun saved(index: Int, output: AudioOutput) = BackgroundExports.record(id, index, output)

    fun journal(index: Int) = OutputJournal(
        begin = { pending ->
            withContext(Dispatchers.Main.immediate) { BackgroundExports.stage(id, index, pending) }
        },
        removed = { uri ->
            withContext(Dispatchers.Main.immediate) { BackgroundExports.publicationRemoved(id, index, uri) }
        },
    )

    fun failed(index: Int, message: String) {
        BackgroundExports.update(id, save = true) { job ->
            job.copy(items = job.items.mapIndexed { i, item -> if (i == index) item.copy(error = message) else item })
        }
    }
}

class ExportService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var processing = false
    private var timedOut = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BackgroundExports.initialize(this)
        if (processing) return START_NOT_STICKY
        if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(NotificationChannel(EXPORT_CHANNEL_ID, "Media exports", NotificationManager.IMPORTANCE_LOW))
        }
        try {
            val initial = notice("Preparing export", null, true)
            when {
                Build.VERSION.SDK_INT >= 35 -> startForeground(RUNNING_NOTICE, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                Build.VERSION.SDK_INT >= 29 -> startForeground(RUNNING_NOTICE, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(RUNNING_NOTICE, initial)
            }
        } catch (ex: RuntimeException) {
            Log.e(LOG_TAG, "Promoting the export service", ex)
            BackgroundExports.failToStart()
            stopSelf()
            return START_NOT_STICKY
        }
        processing = true
        scope.launch {
            val updates = launch {
                BackgroundExports.jobs.collect { jobs ->
                    val item = jobs.firstOrNull { it.status == JobStatus.RUNNING } ?: return@collect
                    val current = item.activeItem?.let { item.items[it].name } ?: item.sourceName
                    if (!timedOut) notifications.notify(RUNNING_NOTICE, notice(current, item, true))
                }
            }
            try {
                while (!timedOut && BackgroundExports.hasWork()) {
                    val work = BackgroundExports.next() ?: break
                    val result = BackgroundExports.execute(work)
                    if (result != null && !timedOut) notifications.notify(result.id, FINISHED_NOTICE, notice(
                        "${result.completed} of ${result.items.size} files saved · ${result.status.label}", result, false))
                }
            } finally {
                updates.cancel()
                processing = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        BackgroundExports.stopProcessing()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notice(message: String, entry: ExportJob?, active: Boolean): Notification {
        val link = Intent(this, MainActivity::class.java).setAction(SHOW_EXPORTS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(this, 0, link, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, EXPORT_CHANNEL_ID) else Notification.Builder(this)
        builder.setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle(entry?.title ?: "AVToolbox")
            .setContentText(message).setContentIntent(open).setOnlyAlertOnce(active).setOngoing(active).setAutoCancel(!active)
        if (active && entry != null) {
            val position = (entry.completed + (entry.fraction ?: 0f)) / entry.items.size
            builder.setProgress(100, (position * 100).toInt(), entry.fraction == null)
        }
        return builder.build()
    }
}
