package com.humga.avtoolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun appendPlan(state: AppendState): ExportPlan {
    val millis = state.appendDuration
    val effects = state.encoding.effects.forDuration(millis).summary(joins = state.items.size > 1).takeIf { state.hasAudio }
    val copy = effects == null && appendCopyStreams(state) != null
    val video = state.kind == AppendKind.VIDEO
    val format = if (video) state.videoFormat.label else state.format.label
    val estimate = when {
        video -> state.encoding.videoBitrate.kbps?.let { rate ->
            val tracks = state.items.maxOf { it.tracks.size }
            (rate + tracks * state.encoding.audioQuality.bitrate) * 1_000L
        }
        state.format == AudioFormat.WAV -> state.encoding.channels.count * state.sampleRate * 24L
        state.format == AudioFormat.FLAC -> null
        else -> state.encoding.audioQuality.bitrate * 1_000L
    }
    val largest = state.items.sumOf { it.info.size?.toLongOrNull() ?: 0 }
    val method = effects ?: if (copy) "Keeps original encoded data when validation passes."
        else "The inputs’ stream settings or the output format require conversion."
    return ExportPlan("Append and save", PICK_LOCATION, listOf(OutputPlan(
        state.target.name, format, millis, if (copy) TimelineCopyPlan.WholeFile else null, method,
        estimateBytes(estimate, millis), largest.takeIf { it > 0 },
        note = state.encoding.effects.durationNote(millis).takeIf { state.hasAudio },
    )))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExportSummary(plan: ExportPlan, dismiss: () -> Unit, confirm: (Boolean) -> Unit) {
    var useCopy by remember(plan) { mutableStateOf(plan.outputs.any { it.copy != null }) }
    val context = LocalContext.current
    val lowSpace by produceState<String?>(null, plan, useCopy) {
        value = withContext(Dispatchers.IO) { storageWarning(context, plan, useCopy) }
    }
    val timing = plan.outputs.mapNotNull { it.adjusted }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Review export") },
        text = {
            Column(Modifier.heightIn(max = 470.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(plan.destination, color = Paper, style = MaterialTheme.typography.titleSmall)
                if (plan.outputs.any { it.copy != null }) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = useCopy, onClick = { useCopy = true }, label = { Text("Stream copy") })
                        FilterChip(selected = !useCopy, onClick = { useCopy = false }, label = { Text("Re-encode") })
                    }
                }
                if (useCopy && timing.isNotEmpty()) {
                    Text("Cuts align to keyframes or audio packets.", color = Warning)
                    Text("Time added  +${copyDelta(timing.sumOf { it.addedUs })}", color = Warning)
                    Text("Time removed  −${copyDelta(timing.sumOf { it.lostUs })}", color = Warning)
                }
                for (output in plan.outputs) {
                    val copy = useCopy && output.copy != null
                    HorizontalDivider(color = Line)
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(output.name, color = Paper, style = MaterialTheme.typography.titleSmall)
                        output.sourceName?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
                        val details = listOfNotNull(output.format, output.duration(copy)?.let(::exactTimestamp),
                            if (copy) "Stream copy" else "Re-encode")
                        Text(details.joinToString("  ·  "), color = Lilac, style = MaterialTheme.typography.bodySmall)
                        val timingDetail = output.adjusted?.takeIf { copy && timing.size > 1 }
                        if (timingDetail != null) Text(
                            "+${copyDelta(timingDetail.addedUs)} / −${copyDelta(timingDetail.lostUs)}",
                            color = Warning, style = MaterialTheme.typography.bodySmall)
                        if (copy || output.copy == null) Text(output.reason, color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                        output.note?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (plan.outputs.size > 1 && plan.outputs.map { it.name.lowercase() }.distinct().size < plan.outputs.size) {
                    Text("The destination provider may add suffixes to repeated filenames.", color = Muted,
                        style = MaterialTheme.typography.bodySmall)
                }
                lowSpace?.let { Text(it, color = Warning, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(onClick = { confirm(useCopy) }) { Text(if (plan.destination == PICK_LOCATION) "Choose location" else "Start export") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

private fun copyDelta(micros: Long): String = when {
    micros == 0L -> "0 ms"
    micros < 1_000L -> "<1 ms"
    else -> exactTimestamp((micros + 500L) / 1_000L)
}

@Composable
internal fun ExportHistory(
    jobs: List<ExportJob>,
    utc: Boolean,
    notificationsOff: Boolean,
    enableNotifications: () -> Unit,
    open: (AudioOutput) -> Unit,
    share: (List<AudioOutput>) -> Unit,
    editTags: (AudioOutput) -> Unit,
) {
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (notificationsOff) item {
            Row(Modifier.fillMaxWidth().card().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Get notified when exports finish", Modifier.weight(1f), color = Muted,
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = enableNotifications) { Text("Enable") }
            }
        }
        if (jobs.isEmpty()) item {
            Text("Your extraction, editing, and append jobs will appear here.", Modifier.padding(vertical = 14.dp), color = Muted)
        }
        items(jobs, key = { it.id }) { job -> ExportJobCard(job, utc, open, share, editTags) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExportJobCard(
    job: ExportJob,
    utc: Boolean,
    open: (AudioOutput) -> Unit,
    share: (List<AudioOutput>) -> Unit,
    editTags: (AudioOutput) -> Unit,
) {
    var recoveryAction by remember(job.id) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().card().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(job.title, color = Paper, style = MaterialTheme.typography.titleMedium)
                Text(job.sourceName, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            if (job.status.active) TextButton(enabled = !job.cancelling, onClick = { BackgroundExports.cancel(job.id) }) {
                Text("Cancel")
            }
        }
        val label = if (job.cancelling) "Cancelling…" else job.status.label
        Text("$label  ·  ${job.completed} of ${job.items.size} saved",
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = if (job.status == JobStatus.FAILED || job.status == JobStatus.INTERRUPTED) Warning else Lime,
            style = MaterialTheme.typography.labelLarge)
        Text("${job.destination}  ·  ${displayTimestamp(job.time, utc)}", color = Muted,
            style = MaterialTheme.typography.bodySmall)
        for ((index, item) in job.items.withIndex()) {
            val output = item.output
            val fraction = job.fraction
            HorizontalDivider(color = Line)
            Text(output?.name ?: item.name, color = Paper, style = MaterialTheme.typography.bodyMedium)
            if (output != null) {
                val method = output.streamCopied?.let { if (it) "Stream copied" else "Re-encoded" }
                method?.let { Text(it, color = Lime, style = MaterialTheme.typography.labelSmall) }
                if (!output.modifiedPreserved) Text("The provider couldn’t preserve the modified date.", color = Warning,
                    style = MaterialTheme.typography.bodySmall)
                FlowRow {
                    TextButton(onClick = { open(output) }) { Text("Open") }
                    TextButton(onClick = { editTags(output) }) { Text("Edit tags") }
                    TextButton(onClick = { share(listOf(output)) }) { Text("Share") }
                }
            } else if (job.activeItem == index && job.status.active) {
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lime, trackColor = Raised)
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = Lime, trackColor = Raised)
            } else {
                val status = item.error ?: if (job.status.active) "Waiting" else "Not saved"
                Text(status, color = if (item.error != null) Warning else Muted, style = MaterialTheme.typography.bodySmall)
                item.pending?.takeIf { !job.status.active && job.status != JobStatus.RECOVERING }?.let { pending ->
                    TextButton(onClick = { open(AudioOutput(pending.uri, pending.name, pending.mime)) }) { Text("Inspect output") }
                }
            }
        }
        val canRetry = !job.status.active && job.retry != null && job.completed < job.items.size && job.items.none { it.pending != null }
        if (job.completed > 1 || canRetry) {
            FlowRow {
                if (job.completed > 1) TextButton(onClick = { share(job.items.mapNotNull { it.output }) }) { Text("Share saved files") }
                if (canRetry) {
                    TextButton(onClick = { BackgroundExports.retry(job.id) }) { Text("Retry unsaved tracks") }
                }
            }
        }
        if (!job.status.active && job.status != JobStatus.RECOVERING && job.items.any { it.pending != null }) {
            FlowRow {
                TextButton(onClick = { BackgroundExports.checkRecovery(job.id) }) { Text("Check output again") }
                TextButton(onClick = { recoveryAction = "Remove unchecked files" }) { Text("Remove unchecked files") }
                TextButton(onClick = { recoveryAction = "Dismiss recovery" }) { Text("Dismiss recovery") }
            }
        }
    }
    recoveryAction?.let { action ->
        val remove = action == "Remove unchecked files"
        AlertDialog(onDismissRequest = { recoveryAction = null }, title = { Text("$action?") },
            text = { Text(if (remove) "This deletes the files AVToolbox couldn’t verify from the destination folder."
                else "Files stay in their current folder. Check the destination for incomplete files before retrying.") },
            dismissButton = { TextButton(onClick = { recoveryAction = null }) { Text("Cancel") } },
            confirmButton = { Button(onClick = {
                recoveryAction = null
                if (remove) BackgroundExports.removeUnresolvedOutputs(job.id) else BackgroundExports.discardRecovery(job.id)
            }) { Text(action) } })
    }
}
