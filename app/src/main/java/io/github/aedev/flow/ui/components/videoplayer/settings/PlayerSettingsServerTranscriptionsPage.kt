package io.github.aedev.flow.ui.components.videoplayer.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.halffd.whispersubs.server.LibraryEntry
import io.github.aedev.flow.R
import io.github.aedev.flow.ui.components.shared.FlowRowGroup
import io.github.aedev.flow.ui.components.shared.FlowSelectionRow

/**
 * Transcriptions that live on the WhisperSubs server, browsed over HTTP.
 *
 * Reads the server's transcriptions folder (its OUTPUT_DIR) through
 * `/api/v1/library`, so a phone can play a transcript a desktop produced
 * without any sync. Picking one downloads the SRT and offers it as a caption
 * track for the playing video.
 */
@Composable
internal fun PlayerSettingsServerTranscriptionsPage(
    entries: List<LibraryEntry>,
    loading: Boolean,
    error: String?,
    onEntrySelected: (LibraryEntry) -> Unit,
) {
    androidx.compose.foundation.layout.Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp)
    ) {
        Text(
            text = stringResource(R.string.whisper_server_transcriptions),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(R.string.whisper_server_transcriptions_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(12.dp))

        when {
            loading -> CircularProgressIndicator()

            error != null -> Text(
                text = error,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )

            entries.isEmpty() -> Text(
                text = stringResource(R.string.whisper_server_transcriptions_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries, key = { it.key }) { entry ->
                    FlowRowGroup {
                        FlowSelectionRow(
                            title = entry.title.ifBlank { entry.id },
                            selected = false,
                            onClick = { onEntrySelected(entry) },
                            supportingText = entry.channel.ifBlank { entry.path },
                        )
                    }
                }
            }
        }
    }
}