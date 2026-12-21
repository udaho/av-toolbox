package com.humga.avtoolbox

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    private val model: StudioModel by viewModels()
    private val metadata: MetadataModel by viewModels()
    private val append: AppendModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) receiveMedia(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            var exportAfterFolder by rememberSaveable { mutableStateOf(false) }
            val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) model.importVideo(uri)
            }
            val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) model.importAudio(uri)
            }
            val appendPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), append::add)
            val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) metadata.chooseArtwork(uri)
            }
            val audioDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                model.saveEditedAudio(if (result.resultCode == Activity.RESULT_OK) result.data?.data else null)
            }
            val videoDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                model.saveEditedVideo(if (result.resultCode == Activity.RESULT_OK) result.data?.data else null)
            }
            val appendDestination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                append.save(if (result.resultCode == Activity.RESULT_OK) result.data?.data else null)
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
                    chooseVideo = { videoPicker.launch(arrayOf("video/*")) },
                    chooseAudio = { audioPicker.launch(arrayOf("audio/*", "application/ogg")) },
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
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (uri.scheme == ContentResolver.SCHEME_CONTENT || uri.scheme == ContentResolver.SCHEME_FILE) {
            model.requestExternalMedia(uri)
        }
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
