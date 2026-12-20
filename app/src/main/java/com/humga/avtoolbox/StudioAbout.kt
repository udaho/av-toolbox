package com.humga.avtoolbox

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

private val appPoem = """
    The camera kept the window,
    the microphone kept the rain.
    I let the picture go
    and played the room again.

    I cut the chair scrape out,
    kept the breath before the song.
    Two takes met at the seam.
    The rain went on.
""".trimIndent()

@Composable
internal fun StudioAbout(utc: Boolean, selectUtc: (Boolean) -> Unit) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().card().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                val tile = RoundedCornerShape(15.dp)
                Image(
                    painter = painterResource(R.drawable.avtoolbox_channel_foreground),
                    contentDescription = null,
                    modifier = Modifier.size(56.dp).background(Raised, tile).border(1.dp, Line, tile),
                )
                Text("AVToolbox", Modifier.semantics { heading() }, color = Paper,
                    style = MaterialTheme.typography.headlineSmall)
            }
            HorizontalDivider(color = Line)
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BuildDetail("Version", "${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
                    val millis = stringResource(R.string.build_timestamp).toLongOrNull()
                    BuildDetail("Built on", millis?.let { displayTimestamp(it, utc) } ?: "Unavailable")
                }
            }
            DisplayTimeZonePicker(utc, selectUtc)
        }
        Column(
            Modifier.fillMaxWidth().card().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("The Rain Went On", Modifier.semantics { heading() }, color = Lilac,
                style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Serif))
            Text(appPoem, color = Paper,
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Serif))
        }
    }
}

@Composable
private fun BuildDetail(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Muted, style = MaterialTheme.typography.labelMedium)
        Text(value, color = Paper, style = MaterialTheme.typography.bodyMedium)
    }
}
