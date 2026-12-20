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

@Composable
internal fun DisplayTimeZonePicker(utc: Boolean, selectUtc: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !utc, onClick = { selectUtc(false) }, label = { Text("Local time") })
        FilterChip(selected = utc, onClick = { selectUtc(true) }, label = { Text("UTC") })
    }
}
