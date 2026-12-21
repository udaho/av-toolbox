package com.humga.avtoolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal fun displayTimestamp(millis: Long, utc: Boolean): String {
    val pattern = if (millis % 1000L == 0L) "yyyy-MM-dd HH:mm:ss z" else "yyyy-MM-dd HH:mm:ss.SSS z"
    return SimpleDateFormat(pattern, Locale.getDefault()).apply {
        timeZone = if (utc) TimeZone.getTimeZone("UTC") else TimeZone.getDefault()
    }.format(Date(millis))
}

private val taggedTimestamp = Regex(
    """(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}:\d{2})(?:\.(\d+))?\s*(Z|UTC|GMT|[+-]\d{2}:?\d{2})""",
    RegexOption.IGNORE_CASE,
)

internal fun isTimestampTag(name: String): Boolean {
    val key = name.trim().lowercase(Locale.ROOT).substringAfterLast('.').replace(' ', '_')
    return key in setOf("date", "datetime", "creationdate", "creationtime", "timestamp") ||
        key.endsWith("_date") || key.endsWith("_time") || key.endsWith("_at") || key.endsWith("_timestamp")
}

internal fun displayTaggedTime(name: String, value: String, utc: Boolean): String {
    if (!isTimestampTag(name)) return value
    val match = taggedTimestamp.matchEntire(value.trim()) ?: return value
    val (date, clock, fraction, zone) = match.destructured
    val offset = when {
        zone.length < 5 -> "+00:00"
        zone.length == 5 -> "${zone.take(3)}:${zone.takeLast(2)}"
        else -> zone
    }
    val parser = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSXXX", Locale.ROOT).apply { isLenient = false }
    val instant = runCatching { parser.parse("$date $clock.${fraction.take(3).padEnd(3, '0')}$offset") }.getOrNull()
    return instant?.let { displayTimestamp(it.time, utc) } ?: value
}

@Composable
internal fun DisplayTimeZonePicker(utc: Boolean, selectUtc: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !utc, onClick = { selectUtc(false) }, label = { Text("Local time") })
        FilterChip(selected = utc, onClick = { selectUtc(true) }, label = { Text("UTC") })
    }
}
