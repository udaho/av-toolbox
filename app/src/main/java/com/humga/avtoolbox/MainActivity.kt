package com.humga.avtoolbox

import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

class MainActivity : ComponentActivity() {
    private val model: StudioModel by viewModels()
    private val metadata: MetadataModel by viewModels()
    private val append: AppendModel by viewModels()
    private val batch: BatchModel by viewModels()
    private var showExports by mutableStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BackgroundExports.initialize(this)
        if (savedInstanceState == null) receiveMedia(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            val notificationPermission = android.Manifest.permission.POST_NOTIFICATIONS
            val notificationManager = getSystemService(NotificationManager::class.java)
            fun notificationsDisabled(): Boolean {
                if (!notificationManager.areNotificationsEnabled()) return true
                return Build.VERSION.SDK_INT >= 26 &&
                    notificationManager.getNotificationChannel(EXPORT_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
            }
            var notificationsOff by remember { mutableStateOf(notificationsDisabled()) }
            val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                notificationsOff = notificationsDisabled()
            }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { notificationsOff = notificationsDisabled() }
            val exportPreferences = getSharedPreferences("exports", MODE_PRIVATE)
            fun requestNotifications() {
                exportPreferences.edit().putBoolean("askedForNotifications", true).apply()
                notifications.launch(notificationPermission)
            }
            val jobs by BackgroundExports.jobs.collectAsStateWithLifecycle()
            LaunchedEffect(jobs.isNotEmpty()) {
                if (Build.VERSION.SDK_INT < 33 || jobs.isEmpty() || !notificationsOff) return@LaunchedEffect
                if (checkSelfPermission(notificationPermission) != PackageManager.PERMISSION_GRANTED &&
                    !exportPreferences.getBoolean("askedForNotifications", false)) {
                    requestNotifications()
                }
            }
            var exportAfterFolder by rememberSaveable { mutableStateOf(false) }
            val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) model.importVideo(uri)
            }
            val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) model.importAudio(uri)
            }
            val appendPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), append::add)
            val batchPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), batch::add)
            val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) metadata.chooseArtwork(uri)
            }
            val audioDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val uri = result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }
                model.saveEditedAudio(uri, uri?.let(::pickedFolder))
            }
            val videoDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val uri = result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }
                model.saveEditedVideo(uri, uri?.let(::pickedFolder))
            }
            val appendDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val uri = result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }
                append.save(uri, uri?.let(::pickedFolder))
            }
            val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) model.setFolder(uri, exportAfterFolder)
                exportAfterFolder = false
            }
            val tagPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) metadata.load(uri)
            }
            val tagDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
                metadata.saveTo(uri)
            }
            AVToolboxTheme {
                Studio(
                    model = model,
                    metadata = metadata,
                    append = append,
                    batch = batch,
                    showExports = showExports,
                    notificationsOff = notificationsOff,
                    enableNotifications = {
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(notificationPermission) != PackageManager.PERMISSION_GRANTED &&
                            (!exportPreferences.getBoolean("askedForNotifications", false) ||
                                shouldShowRequestPermissionRationale(notificationPermission))) {
                            requestNotifications()
                        } else {
                            val settings = if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                                else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                            launchOutput(settings, "Android couldn’t open notification settings.")
                        }
                    },
                    chooseVideo = { videoPicker.launch(arrayOf("video/*")) },
                    chooseAudio = { audioPicker.launch(arrayOf("audio/*", "application/ogg")) },
                    chooseBatchVideos = { batchPicker.launch(arrayOf("video/*")) },
                    chooseAppendFiles = { kind -> appendPicker.launch(kind.mimeTypes.toTypedArray()) },
                    chooseAppendDestination = { target ->
                        launchDestination(target, onError = { append.save(null) }, launch = appendDestination::launch)
                    },
                    chooseAudioDestination = { target ->
                        launchDestination(target, onError = { model.saveEditedAudio(null) }, launch = audioDestination::launch)
                    },
                    chooseVideoDestination = { target ->
                        launchDestination(target, onError = { model.saveEditedVideo(null) }, launch = videoDestination::launch)
                    },
                    chooseArtwork = { coverPicker.launch(arrayOf("image/*")) },
                    chooseFolder = { export ->
                        exportAfterFolder = export
                        folderPicker.launch(model.state.folder?.uri)
                    },
                    chooseTagFile = { tagPicker.launch(arrayOf("audio/*", "video/*", "application/ogg")) },
                    chooseTagDestination = { target ->
                        launchDestination(target, onError = { metadata.saveTo(null) }, launch = tagDestination::launch)
                    },
                    openOutput = { openMedia(it.uri, it.mimeType, "No app could open this media file.") },
                    shareOutputs = ::shareOutputs,
                    openTagged = { openMedia(it.uri, it.mimeType, "No app could open this media file.") },
                    shareTagged = { shareMedia(listOf(it.uri), it.mimeType, "Share tagged copy") },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveMedia(intent)
    }

    private fun receiveMedia(intent: Intent) {
        if (intent.action == SHOW_EXPORTS) showExports = SystemClock.elapsedRealtime()
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (uri.scheme == ContentResolver.SCHEME_CONTENT || uri.scheme == ContentResolver.SCHEME_FILE) {
            model.requestExternalMedia(uri)
        }
    }

    private fun pickedFolder(uri: Uri): String? {
        if (uri.authority != "com.android.externalstorage.documents" || !DocumentsContract.isDocumentUri(this, uri)) return null
        return DocumentsContract.getDocumentId(uri).substringAfter(':').substringBeforeLast('/', "").nonBlank()
    }

    private fun launchDestination(target: TagDestination, onError: () -> Unit, launch: (Intent) -> Unit) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = target.mimeType
            putExtra(Intent.EXTRA_TITLE, target.name)
        }
        try {
            launch(intent)
        } catch (ex: Exception) {
            onError()
            Log.e(LOG_TAG, "Opening the destination picker for ${target.name}", ex)
            Toast.makeText(this, "The Android file picker is unavailable.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openMedia(uri: Uri, mimeType: String, error: String) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        launchOutput(intent, error)
    }

    private fun shareOutputs(outputs: List<AudioOutput>) {
        if (outputs.isEmpty()) return
        val formats = outputs.map { it.mimeType }.distinct()
        val families = formats.map { it.substringBefore('/') }.distinct()
        val mimeType = formats.singleOrNull() ?: families.singleOrNull()?.let { "$it/*" } ?: "*/*"
        shareMedia(outputs.map { it.uri }, mimeType, "Share media")
    }

    private fun shareMedia(uris: List<Uri>, mimeType: String, title: String) {
        val first = uris.first()
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, first)
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.type = mimeType
        send.clipData = ClipData.newUri(contentResolver, "Media files", first).apply {
            for (uri in uris.drop(1)) addItem(ClipData.Item(uri))
        }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        launchOutput(Intent.createChooser(send, title), "Sharing is unavailable on this device.")
    }

    private fun launchOutput(intent: Intent, error: String) {
        try {
            startActivity(intent)
        } catch (ex: Exception) {
            Log.e(LOG_TAG, "Opening an exported media file with ${intent.action}", ex)
            Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
        }
    }
}
