package io.github.aedev.flow.ui.components.videoplayer.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.halffd.whispersubs.local.WhisperModel
import io.github.aedev.flow.R
import io.github.aedev.flow.player.TranscriptionJobState
import io.github.aedev.flow.player.WhisperTranscriptionController
import io.github.aedev.flow.ui.components.shared.FlowNavRow
import io.github.aedev.flow.ui.components.shared.FlowRowGroup
import io.github.aedev.flow.ui.components.shared.FlowSelectionRow
import io.github.aedev.flow.ui.components.shared.flowRowGroupShape

/**
 * The "Transcribe" page of Flow's player subtitle settings.
 *
 * Lists the whisper models, marks the ones already on the device, and starts a
 * transcription for the playing video when one is picked. When it finishes the
 * generated SRT appears in the subtitle list above, under "Generated (Whisper)".
 */
@Composable
internal fun PlayerSettingsTranscribePage(
    models: List<WhisperModel>,
    downloadedModelIds: Set<String>,
    activeModelId: String?,
    state: TranscriptionJobState?,
    onModelSelected: (WhisperModel) -> Unit,
    onDownloadModel: (WhisperModel) -> Unit,
    onTranscribe: () -> Unit,
    onCancel: () -> Unit,
) {
    // A download and a transcription both report through Running, so one
    // progress surface covers both; the label below tells them apart.
    val busy = state is TranscriptionJobState.Running || state is TranscriptionJobState.Downloading

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (busy) {
            TranscriptProgressCard(state)
        } else {
            Text(
                text = stringResource(R.string.whisper_transcribe_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        FlowRowGroup {
            models.forEachIndexed { index, model ->
                val downloaded = model.id in downloadedModelIds
                val active = model.id == activeModelId
                FlowSelectionRow(
                    title = model.name,
                    supportingText =
                        if (downloaded) {
                            model.description
                        } else {
                            stringResource(R.string.whisper_model_download_hint, model.sizeMb)
                        },
                    selected = active,
                    shape = flowRowGroupShape(index, models.size),
                    onClick = { if (downloaded) onModelSelected(model) else onDownloadModel(model) },
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        FlowRowGroup {
            FlowNavRow(
                title = stringResource(R.string.whisper_transcribe_action),
                leadingIcon = Icons.Rounded.GraphicEq,
                shape = flowRowGroupShape(0, if (busy) 2 else 1),
                enabled = !busy,
                onClick = onTranscribe,
            )
            if (busy) {
                FlowNavRow(
                    title = stringResource(R.string.action_cancel),
                    leadingIcon = Icons.Filled.Close,
                    shape = flowRowGroupShape(1, 2),
                    onClick = onCancel,
                )
            }
        }
    }
}

@Composable
private fun TranscriptProgressCard(state: TranscriptionJobState?) {
    val downloading = state is TranscriptionJobState.Downloading
    val progress =
        when (state) {
            is TranscriptionJobState.Downloading -> state.progress
            is TranscriptionJobState.Running -> state.progress
            else -> 0f
        }
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier.height(40.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text =
                    if (downloading) {
                        stringResource(R.string.whisper_downloading, (progress * 100).toInt())
                    } else {
                        stringResource(R.string.whisper_transcribing, (progress * 100).toInt())
                    },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}