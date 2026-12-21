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
import java.math.BigDecimal
import java.math.RoundingMode

@Composable
internal fun EncodingCard(title: String, summary: String? = null, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().card().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(title, color = Paper, style = MaterialTheme.typography.titleMedium)
                if (summary != null) Text(summary, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Configure") }
        }
        if (expanded) content()
    }
}

@Composable
internal fun ExportMethod(compatible: Boolean, preferCopy: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val methods = if (compatible) listOf(true, false) else listOf(false)
    MediaOption("Method", compatible && preferCopy, methods, { if (it) "Stream copy" else "Re-encode" }, enabled, change = change)
    if (compatible && preferCopy) {
        Text("Encoding options apply when re-encoding.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun AudioEncodingFields(
    encoding: AudioEncoding,
    format: AudioFormat?,
    enabled: Boolean,
    defaults: Boolean = false,
    sourceTracks: List<AudioTrack> = emptyList(),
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
    val sourceRate = audioSourceLabel(sourceTracks) { track ->
        track.sampleRate?.let { "${BigDecimal.valueOf(it.toLong(), 3).stripTrailingZeros().toPlainString()} kHz" }
    }
    val sourceChannels = audioSourceLabel(sourceTracks) { track ->
        when (val channels = track.channels) {
            null -> null
            1 -> "Mono"
            2 -> "Stereo"
            else -> "$channels channels"
        }
    }
    MediaOption("Sample rate", rate, rates, { it?.label ?: sourceRate }, enabled) {
        change(encoding.copy(sampleRate = it))
    }
    MediaOption("Channels", encoding.channels, listOf(null) + AppendChannels.entries, { it?.label ?: sourceChannels }, enabled) {
        change(encoding.copy(channels = it))
    }
    AudioEffectFields(encoding.effects, enabled) { change(encoding.copy(effects = it)) }
}

@Composable
internal fun AudioEffectFields(effects: AudioEffects, enabled: Boolean, change: (AudioEffects) -> Unit) {
    MediaOption("Fades at joins", effects.fade, JoinFade.entries, JoinFade::label, enabled) {
        change(effects.copy(fade = it))
    }
    MediaOption("Normalize loudness", effects.loudness, LoudnessTarget.entries, LoudnessTarget::label, enabled) {
        change(effects.copy(loudness = it))
    }
}

@Composable
internal fun VideoEditEncodingFields(
    encoding: VideoEditEncoding,
    deviceEncoders: Set<String>,
    hasAudio: Boolean,
    enabled: Boolean,
    source: SourceVideo? = null,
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
        { if (it == AppendResolution.SOURCE) sourceResolution(source) else it.label }, enabled) {
        change(encoding.copy(resolution = it))
    }
    MediaOption("Frame rate", encoding.frameRate, AppendFrameRate.entries,
        { if (it == AppendFrameRate.SOURCE) sourceFrameRate(source) else it.label }, enabled) {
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
        AudioEncodingFields(encoding.audio, audioFormat, enabled, sourceTracks = source?.tracks.orEmpty()) {
            change(encoding.copy(audio = it))
        }
    }
}

private fun audioSourceLabel(tracks: List<AudioTrack>, value: (AudioTrack) -> String?): String {
    if (tracks.isEmpty()) return "Source"
    val values = tracks.map { value(it) ?: "unknown" }.distinct()
    return "Source (${values.joinToString(" / ")})"
}

internal fun sourceResolution(source: SourceVideo?, label: String = "Source"): String {
    val stream = source?.videoStream ?: return label
    if (stream.width == null || stream.height == null) return "$label (unknown)"
    val geometry = videoGeometry(stream)
    return "$label (${geometry.width} × ${geometry.height})"
}

internal fun sourceFrameRate(source: SourceVideo?, label: String = "Source"): String {
    val stream = source?.videoStream ?: return label
    val rate = frameRateValue(stream.averageFrameRate) ?: return "$label (unknown)"
    val fps = BigDecimal.valueOf(rate).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    return "$label ($fps fps)"
}
