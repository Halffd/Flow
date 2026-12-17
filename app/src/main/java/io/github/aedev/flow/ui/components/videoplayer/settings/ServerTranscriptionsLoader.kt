package io.github.aedev.flow.ui.components.videoplayer.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.halffd.whispersubs.server.LibraryEntry
import com.halffd.whispersubs.server.ServerConfig
import io.github.aedev.flow.data.whisper.WhisperServerPreferences
import io.github.aedev.flow.player.WhisperServerController
import kotlinx.coroutines.launch

/**
 * Fetches the server's transcriptions folder and shows it, so a phone can play
 * a transcript the desktop produced. The fetch happens once per composition of
 * this page; a retry re-runs the effect.
 */
@Composable
internal fun ServerTranscriptionsLoader(onEntrySelected: (LibraryEntry) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember { WhisperServerController() }

    var entries by remember { mutableStateOf<List<LibraryEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }

    // The address is the user's to set, not this screen's to know.
    val preferences = remember { WhisperServerPreferences(context) }
    val serverConfig by preferences.config.collectAsStateWithLifecycle(
        initialValue = ServerConfig(),
    )

    val baseUrl = serverConfig.baseUrl
    val apiKey = serverConfig.apiKey

    LaunchedEffect(reload, baseUrl, apiKey) {
        loading = true
        error = null
        try {
            entries = controller.library(baseUrl, apiKey)
        } catch (e: Exception) {
            entries = emptyList()
            error = e.message ?: "Cannot reach the server"
        } finally {
            loading = false
        }
    }

    PlayerSettingsServerTranscriptionsPage(
        entries = entries,
        loading = loading,
        error = error,
        onEntrySelected = { entry ->
            // Download it first, so the caption track has content on device.
            scope.launch {
                val downloaded = controller.download(
                    context = context,
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    path = entry.srt,
                    localName = "${entry.key}.srt",
                )
                if (downloaded != null) onEntrySelected(entry)
            }
        },
    )
}