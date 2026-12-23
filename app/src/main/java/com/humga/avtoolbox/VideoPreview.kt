package com.humga.avtoolbox

import android.util.Log
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.CancellationException

private data class PreviewAudio(
    val group: Tracks.Group,
    val index: Int,
    val label: String,
    val streamIndex: Int?,
) {
    val selected: Boolean get() = group.isTrackSelected(index)
    val supported: Boolean get() = group.isTrackSupported(index)
}

@OptIn(UnstableApi::class)
@Composable
internal fun VideoPreview(
    source: SourceVideo,
    exportActive: Boolean,
    edit: TimelineEdit?,
    updateEdit: (TimelineEdit) -> Unit,
    onDuration: (Long) -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    undo: () -> Unit,
    redo: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val mediaTools = remember(context, source.uri) { TimelineMedia(context) }
    val steppingToken = remember(source.uri) { ExportCancellation() }
    DisposableEffect(steppingToken) { onDispose { steppingToken.cancel() } }
    val player = remember(source.uri) {
        ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
        }
    }
    var position by rememberSaveable(source.uri.toString()) { mutableLongStateOf(0L) }
    var savedTrack by rememberSaveable(source.uri.toString()) { mutableStateOf<Int?>(null) }
    var previewEdits by rememberSaveable(source.uri.toString()) { mutableStateOf(false) }
    var activeRanges by remember(source.uri) { mutableStateOf(emptyList<MediaRange>()) }
    var duration by remember(source.uri) { mutableLongStateOf(source.durationMillis ?: 0L) }
    var drag by remember(source.uri) { mutableStateOf<Float?>(null) }
    var ready by remember(source.uri) { mutableStateOf(false) }
    var ended by remember(source.uri) { mutableStateOf(false) }
    var buffering by remember(source.uri) { mutableStateOf(true) }
    var playRequested by remember(source.uri) { mutableStateOf(false) }
    var hasFrame by remember(source.uri) { mutableStateOf(false) }
    var failure by remember(source.uri) { mutableStateOf(false) }
    var ratio by remember(source.uri) { mutableFloatStateOf(16f / 9f) }
    var choices by remember(source.uri) { mutableStateOf(emptyList<PreviewAudio>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var loop by remember(source.uri) { mutableStateOf<MediaRange?>(null) }
    var stepping by remember(source.uri) { mutableStateOf(false) }
    var lastFrameUs by remember(source.uri) { mutableStateOf<Long?>(null) }
    var frameError by remember(source.uri) { mutableStateOf(false) }
    var seekGeneration by remember(source.uri) { mutableLongStateOf(0L) }
    val kept = remember(edit) { edit?.takeIf { it.changed }?.kept.orEmpty() }
    val loopRanges = loop?.takeIf { it in edit?.cuts.orEmpty() }?.let { loopAtCut(kept, it) }.orEmpty()
    val requested = loopRanges.ifEmpty { if (previewEdits) kept else emptyList() }

    fun seekSource(time: Long) {
        if (ready && player.isCurrentMediaItemSeekable) {
            seekGeneration++
            lastFrameUs = null
            frameError = false
            player.seekTo(activeRanges.previewTime(time))
        }
    }

    fun step(direction: Int) {
        if (!ready || !player.isCurrentMediaItemSeekable || stepping) return
        val durationUs = (edit?.duration ?: return) * 1_000L
        val ranges = activeRanges
        val generation = seekGeneration
        val at = lastFrameUs ?: (ranges.sourceTime(player.currentPosition) * 1_000L + 500L)
        player.pause()
        stepping = true
        frameError = false
        scope.launch {
            try {
                val target = withContext(Dispatchers.IO) {
                    var pivot = at
                    var retainedFrame: Long? = null
                    while (retainedFrame == null) {
                        val frame = mediaTools.stepFrame(source, pivot, direction, durationUs, steppingToken) ?: break
                        if (ranges.isEmpty() || ranges.any { frame / 1_000L in it.start until it.end }) {
                            retainedFrame = frame
                        } else if (direction > 0) {
                            val next = ranges.firstOrNull { it.start * 1_000L > frame } ?: break
                            pivot = next.start * 1_000L - 1
                        } else {
                            val previous = ranges.lastOrNull { it.end * 1_000L <= frame } ?: break
                            pivot = previous.end * 1_000L
                        }
                    }
                    retainedFrame
                }
                if (activeRanges == ranges && ready && generation == seekGeneration) {
                    if (target != null) {
                        lastFrameUs = target
                        val time = target / 1_000L
                        position = time
                        player.seekTo(ranges.previewTime(time))
                    } else frameError = true
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Log.w(LOG_TAG, "Stepping through video frames for ${source.name}", ex)
                if (generation == seekGeneration) frameError = true
            } finally {
                stepping = false
            }
        }
    }

    DisposableEffect(player, lifecycle) {
        fun select(choice: PreviewAudio) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index))
                .build()
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                ended = playbackState == Player.STATE_ENDED
                if (playbackState == Player.STATE_READY || ended) {
                    ready = true
                    if (player.duration > 0L) {
                        duration = player.duration
                        if (activeRanges.isEmpty()) onDuration(duration)
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playRequested = playWhenReady
                if (playWhenReady) {
                    seekGeneration++
                    lastFrameUs = null
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                choices = previewChoices(tracks, source.tracks)
                val preferred = savedTrack?.let(choices::getOrNull)
                if (preferred != null && preferred.supported && !preferred.selected) select(preferred)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val frameRatio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    if (frameRatio.isFinite() && frameRatio > 0f) ratio = frameRatio
                }
            }

            override fun onRenderedFirstFrame() {
                hasFrame = true
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(LOG_TAG, "Previewing ${source.name}", error)
                failure = true
                buffering = false
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player, requested, loopRanges.isNotEmpty()) {
        val looping = loopRanges.isNotEmpty()
        val repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        if (player.mediaItemCount > 0 && requested == activeRanges && repeatMode == player.repeatMode) return@LaunchedEffect
        if (requested.isNotEmpty() && activeRanges.isNotEmpty()) delay(180)
        val wasPlaying = (looping || player.playWhenReady && !ended) && !exportActive
        val media = MediaItem.fromUri(source.uri)
        val previousPosition = position
        activeRanges = requested
        seekGeneration++
        player.repeatMode = repeatMode
        lastFrameUs = null
        frameError = false
        ready = false
        ended = false
        failure = false
        hasFrame = false
        buffering = true
        drag = null
        if (requested.isEmpty()) {
            duration = source.durationMillis ?: 0L
            player.setMediaItem(media, previousPosition)
        } else {
            val builder = ConcatenatingMediaSource2.Builder().useDefaultMediaSourceFactory(context)
            for (range in requested) {
                val clip = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(range.start).setEndPositionMs(range.end).build()
                builder.add(media.buildUpon().setClippingConfiguration(clip).build(), range.length)
            }
            duration = requested.sumOf { it.length }
            val target = if (looping) 0L else requested.previewTime(previousPosition).takeIf { it < duration } ?: 0L
            position = requested.sourceTime(target)
            player.setMediaSource(builder.build(), target)
        }
        player.playWhenReady = wasPlaying
        player.prepare()
    }

    LaunchedEffect(player) {
        while (true) {
            val elapsed = player.currentPosition.coerceAtLeast(0L)
            position = activeRanges.sourceTime(elapsed)
            delay(200)
        }
    }
    LaunchedEffect(exportActive) {
        if (exportActive) player.pause()
    }

    val playbackEnabled = ready && !failure && !exportActive
    val playbackMark = if (ended) Mark.REPLAY else if (playRequested) Mark.PAUSE else Mark.PLAY
    val playbackLabel = if (ended) "Replay" else if (playRequested) "Pause" else "Play"
    val toggle = { togglePlayback(player) }
    val shape = RoundedCornerShape(22.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Panel).border(1.dp, Line, shape)) {
        if (source.hasVideo) BoxWithConstraints(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color(0xFF0C0A11)),
            contentAlignment = Alignment.Center,
        ) {
            val width = minOf(maxWidth, maxHeight * ratio)
            val height = minOf(maxHeight, maxWidth / ratio)
            AndroidView(
                factory = { TextureView(it).also(player::setVideoTextureView) },
                modifier = Modifier.size(width, height),
            )
            if (failure) {
                Column(
                    Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Glyph(Mark.VIDEO, Lilac, 24.dp)
                    Text("Preview unavailable for this video", color = Paper, style = MaterialTheme.typography.bodyMedium)
                }
            } else if (!hasFrame && buffering) {
                CircularProgressIndicator(Modifier.size(25.dp), color = Lilac, strokeWidth = 2.dp)
            } else if ((!playRequested || ended) && ready && !exportActive) {
                IconButton(
                    onClick = toggle,
                    modifier = Modifier.size(56.dp).background(Ink.copy(alpha = 0.86f), CircleShape)
                        .border(1.dp, Paper.copy(alpha = 0.32f), CircleShape),
                ) {
                    Glyph(if (ended) Mark.REPLAY else Mark.PLAY, Paper, 25.dp, if (ended) "Replay" else "Play preview")
                }
            }
        }
        if (!failure) {
            Row(
                Modifier.fillMaxWidth().padding(start = 5.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                IconButton(enabled = playbackEnabled, onClick = toggle) {
                    Glyph(playbackMark, if (playbackEnabled) Paper else Muted, 16.dp, playbackLabel)
                }
                val elapsed = activeRanges.previewTime(position)
                val progress = if (duration > 0) (elapsed.toDouble() / duration).toFloat().coerceIn(0f, 1f) else 0f
                Slider(
                    value = drag ?: progress,
                    onValueChange = { drag = it },
                    onValueChangeFinished = {
                        drag?.let { seekSource(activeRanges.sourceTime((it * duration).toLong())) }
                        drag = null
                    },
                    modifier = Modifier.weight(1f).semantics {
                        contentDescription = if (activeRanges.isEmpty()) "Seek preview" else "Seek edited preview"
                    },
                    enabled = ready && duration > 0L && player.isCurrentMediaItemSeekable && !exportActive,
                )
                val displayed = drag?.let { (it * duration).toLong() } ?: elapsed
                Text(
                    "${playbackTime(displayed)} / ${playbackTime(duration)}",
                    color = Muted,
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
            if (choices.isNotEmpty()) {
                HorizontalDivider(color = Line)
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(Mark.WAVE, Lilac, 17.dp)
                    Text("Preview audio", color = Muted, style = MaterialTheme.typography.labelMedium)
                    val current = choices.firstOrNull { it.selected }?.label ?: "Unavailable"
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        if (choices.size == 1) {
                            Text(current, Modifier.padding(12.dp), color = Paper, style = MaterialTheme.typography.labelLarge)
                        } else {
                            TextButton(enabled = !exportActive, onClick = { menuOpen = true }) {
                                Text(current, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Glyph(Mark.CHEVRON, if (exportActive) Muted else Lime, 16.dp)
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                choices.forEachIndexed { index, choice ->
                                    DropdownMenuItem(
                                        text = { Text(if (choice.supported) choice.label else "${choice.label} · unavailable") },
                                        enabled = choice.supported,
                                        trailingIcon = { if (choice.selected) Glyph(Mark.CHECK, Lime, 17.dp) },
                                        onClick = {
                                            savedTrack = index
                                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                                .setOverrideForType(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index))
                                                .build()
                                            menuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (failure && !source.hasVideo) {
            Text("Audio preview unavailable", Modifier.padding(13.dp), color = Muted)
        }
        if (edit != null) {
            HorizontalDivider(color = Line)
            val waveformStream = choices.firstOrNull { it.selected }?.streamIndex ?: source.tracks.firstOrNull()?.index
            val frameStep = if (source.hasVideo && ready && !stepping && player.isCurrentMediaItemSeekable) ::step else null
            TimelineEditor(source, waveformStream, edit, position, !exportActive, updateEdit,
                canUndo = canUndo, canRedo = canRedo, undo = undo, redo = redo,
                previewEdited = previewEdits && kept.isNotEmpty() && loopRanges.isEmpty(),
                togglePreview = {
                    previewEdits = loopRanges.isNotEmpty() || !previewEdits
                    loop = null
                }, loop = loop.takeIf { loopRanges.isNotEmpty() }, toggleLoop = { loop = it }, stepFrame = frameStep,
                seek = ::seekSource,
                playbackButton = {
                    FilledIconButton(
                        enabled = playbackEnabled,
                        onClick = toggle,
                        modifier = Modifier.size(48.dp).semantics { contentDescription = "$playbackLabel timeline preview" },
                    ) {
                        Glyph(playbackMark, if (playbackEnabled) Ink else Muted, 20.dp)
                    }
                })
            if (frameError) Text("No frame to step to here.", Modifier.padding(horizontal = 13.dp, vertical = 5.dp), color = Muted,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun List<MediaRange>.previewTime(sourcePosition: Long): Long {
    if (isEmpty()) return sourcePosition
    var elapsed = 0L
    for (range in this) {
        if (sourcePosition < range.end) return elapsed + (sourcePosition - range.start).coerceAtLeast(0L)
        elapsed += range.length
    }
    return elapsed
}

private fun List<MediaRange>.sourceTime(previewPosition: Long): Long {
    if (isEmpty()) return previewPosition
    var remaining = previewPosition
    for (range in this) {
        if (remaining < range.length) return range.start + remaining
        remaining -= range.length
    }
    return last().end
}

@OptIn(UnstableApi::class)
private fun previewChoices(tracks: Tracks, export: List<AudioTrack>): List<PreviewAudio> {
    val formats = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
        (0 until group.length).map { index -> group to index }
    }
    val byContainerId = formats.map { (group, index) ->
        val id = group.getTrackFormat(index).id?.toIntOrNull()
        export.singleOrNull { id != null && it.containerId == id }
    }
    val completeIdMatch = byContainerId.none { it == null } && byContainerId.toSet().size == formats.size
    val sameTrackCount = formats.size == export.size
    return formats.mapIndexed { ordinal, (group, index) ->
        val format = group.getTrackFormat(index)
        val corresponding = when {
            completeIdMatch -> byContainerId[ordinal]
            sameTrackCount -> export[ordinal]
            else -> null
        }
        val name = corresponding?.label ?: format.label ?: languageName(format.language) ?: "Track ${ordinal + 1}"
        val matchedNumber = corresponding?.number ?: ordinal + 1
        val label = if (name == "Track $matchedNumber") name else "$matchedNumber · $name"
        PreviewAudio(group, index, label, corresponding?.index)
    }
}

private fun togglePlayback(player: Player) {
    if (player.playbackState == Player.STATE_ENDED) {
        player.seekTo(0L)
        player.play()
    } else if (player.playWhenReady) {
        player.pause()
    } else {
        player.play()
    }
}

internal fun playbackTime(millis: Long): String {
    val seconds = millis / 1_000L
    if (seconds >= 3_600L) {
        return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}
