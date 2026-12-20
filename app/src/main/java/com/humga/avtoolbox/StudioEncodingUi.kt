package com.humga.avtoolbox

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun EncodingCard(title: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().card().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Configure") }
        }
        if (expanded) content()
    }
}

@Composable
internal fun AudioEncodingFields(
    encoding: AudioEncoding,
    format: AudioFormat?,
    enabled: Boolean,
    defaults: Boolean = false,
    change: (AudioEncoding) -> Unit,
) {
    if (defaults || (format != AudioFormat.FLAC && format != AudioFormat.WAV)) {
        val vorbis = format == AudioFormat.VORBIS
        val title = when {
            defaults -> "Audio quality"
            vorbis -> "Vorbis quality"
            else -> "Audio bitrate"
        }
        MediaOption(title, encoding.quality, AudioQuality.entries, { quality ->
            if (defaults) "${quality.bitrate} kbps / Vorbis ${quality.vorbisQuality}"
            else quality.details(if (vorbis) AudioFormat.VORBIS else AudioFormat.MP3)
        }, enabled) {
            change(encoding.copy(quality = it))
        }
    }
    val opus = !defaults && format == AudioFormat.OPUS
    val rate = if (opus) AppendSampleRate.RATE_48000 else encoding.sampleRate
    val rates = if (opus) listOf(rate) else listOf(null) + AppendSampleRate.entries
    MediaOption("Sample rate", rate, rates, { it?.label ?: "Source" }, enabled) {
        change(encoding.copy(sampleRate = it))
    }
    MediaOption("Channels", encoding.channels, listOf(null) + AppendChannels.entries, { it?.label ?: "Source" }, enabled) {
        change(encoding.copy(channels = it))
    }
}

@Composable
internal fun VideoEditEncodingFields(
    encoding: VideoEditEncoding,
    deviceEncoders: Set<String>,
    hasAudio: Boolean,
    enabled: Boolean,
    change: (VideoEditEncoding) -> Unit,
) {
    MediaOption("Container", encoding.format, AppendVideoFormat.entries, AppendVideoFormat::label, enabled) {
        change(encoding.copy(format = it))
    }
    val videoCodecs = listOf(null) + AppendVideoCodec.entries.filter { it.available(encoding.format, deviceEncoders) }
    MediaOption("Video codec", encoding.codec, videoCodecs, { it?.label ?: "Automatic" }, enabled) {
        change(encoding.copy(codec = it))
    }
    if (encoding.codec != AppendVideoCodec.FFV1) {
        MediaOption("Video bitrate", encoding.bitrate, AppendVideoBitrate.entries, AppendVideoBitrate::label, enabled) {
            change(encoding.copy(bitrate = it))
        }
    }
    MediaOption("Resolution", encoding.resolution, AppendResolution.entries,
        { if (it == AppendResolution.SOURCE) "Source" else it.label }, enabled) {
        change(encoding.copy(resolution = it))
    }
    MediaOption("Frame rate", encoding.frameRate, AppendFrameRate.entries,
        { if (it == AppendFrameRate.SOURCE) "Source" else it.label }, enabled) {
        change(encoding.copy(frameRate = it))
    }
    if (hasAudio) {
        HorizontalDivider(color = Line)
        val audioCodecs = AppendVideoAudio.entries.filter { it.available(encoding.format) }
        MediaOption("Audio codec", encoding.audioCodec, audioCodecs, AppendVideoAudio::label, enabled) {
            change(encoding.copy(audioCodec = it))
        }
        val audioFormat = when (encoding.audioCodec) {
            AppendVideoAudio.FLAC -> AudioFormat.FLAC
            AppendVideoAudio.OPUS -> AudioFormat.OPUS
            AppendVideoAudio.AAC -> null
        }
        AudioEncodingFields(encoding.audio, audioFormat, enabled) { change(encoding.copy(audio = it)) }
    }
}
