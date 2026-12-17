package io.github.aedev.flow.player

import android.content.Context
import android.util.Log
import com.halffd.whispersubs.server.LibraryEntry
import com.halffd.whispersubs.server.ServerHealth
import com.halffd.whispersubs.server.SubtitleEntry
import com.halffd.whispersubs.server.SubtitleSegment
import com.halffd.whispersubs.server.TaskResponse
import com.halffd.whispersubs.server.WhisperSubsServerClient
import io.github.aedev.flow.utils.PerformanceDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File

/**
 * Flow's bridge to a WhisperSubs API server.
 *
 * This is the server half of transcription: the phone asks a desktop to do
 * the heavy whisper run, then consumes the result. Three distinct workflows:
 *
 *  1. **Submit** — a YouTube/URL source is sent to [startTranscription]; the
 *     task id comes back immediately and progress/segments follow.
 *  2. **Stream** — [streamSegments] collects the server's SSE for a running
 *     task, so a Flow player can show captions while transcription writes them.
 *  3. **Browse** — [listSubtitles]/[library] read the server's transcriptions
 *     folder (its `OUTPUT_DIR`) over HTTP, and [download] fetches one SRT.
 *
 * The server client holds no state, so a new instance per call is cheap and
 * the URL/API key can change between calls.
 */
class WhisperServerController {

    fun client(baseUrl: String, apiKey: String? = null): WhisperSubsServerClient =
        WhisperSubsServerClient(baseUrl, apiKey)

    // ------------------------------------------------------------------ browse

    /**
     * Everything in the server's transcriptions folder, newest first (server order).
     *
     * Empty when the server is unreachable or has no transcriptions yet.
     */
    suspend fun library(baseUrl: String, apiKey: String?): List<LibraryEntry> =
        client(baseUrl, apiKey).library()

    /** Flat SRT listing, optionally filtered by a substring of the path. */
    suspend fun listSubtitles(
        baseUrl: String,
        apiKey: String?,
        source: String? = null,
    ): List<SubtitleEntry> = client(baseUrl, apiKey).listSubtitles(source)

    suspend fun health(baseUrl: String, apiKey: String?): ServerHealth =
        client(baseUrl, apiKey).health()

    suspend fun localModels(baseUrl: String, apiKey: String?): List<String> =
        client(baseUrl, apiKey).localModels()

    // ------------------------------------------------------------------ submit

    /**
     * Starts a transcription on the server for [source] — a URL, or a path on
     * the server's own filesystem.
     */
    suspend fun startTranscription(
        baseUrl: String,
        apiKey: String?,
        source: String,
        modelName: String,
        language: String? = null,
        subLang: String? = null,
        vadFilter: Boolean = true,
        ignoreSubs: Boolean = false,
    ): TaskResponse = client(baseUrl, apiKey).startTranscription(
        source = source,
        modelName = modelName,
        language = language,
        subLang = subLang,
        vadFilter = vadFilter,
        ignoreSubs = ignoreSubs,
    )

    suspend fun taskStatus(baseUrl: String, apiKey: String?, taskId: String) =
        client(baseUrl, apiKey).taskStatus(taskId)

    // ------------------------------------------------------------------ stream

    /**
     * Live subtitle segments for a running task, as they are transcribed.
     *
     * Flow's subtitle pipeline consumes these as caption blocks; the flow
     * closes by itself when the server ends the stream.
     */
    fun streamSegments(
        baseUrl: String,
        apiKey: String?,
        taskId: String,
    ): Flow<SubtitleSegment> =
        client(baseUrl, apiKey).streamSegments(taskId).flowOn(PerformanceDispatcher.diskIO)

    // ----------------------------------------------------------------- download

    /**
     * Fetches one SRT from the server into the app's transcription folder.
     *
     * @param path server-relative subtitle path, e.g. `chan/Video.srt`
     * @return the fetched SRT file, or null when it could not be written.
     */
    suspend fun download(
        context: Context,
        baseUrl: String,
        apiKey: String?,
        path: String,
        localName: String = path.substringAfterLast('/').ifBlank { "subtitle.srt" },
    ): File? {
        return try {
            val text = client(baseUrl, apiKey).downloadSubtitle(path)
            val out = File(File(context.filesDir, "transcriptions"), localName)
            out.parentFile?.mkdirs()
            out.writeText(text)
            out
        } catch (e: Exception) {
            Log.e(TAG, "Download of $path failed: ${e.message}", e)
            null
        }
    }

    /** Current blocks for a task, polled instead of streamed. */
    suspend fun subtitleSnapshot(
        baseUrl: String,
        apiKey: String?,
        taskId: String,
    ): List<SubtitleSegment> = client(baseUrl, apiKey).subtitleSnapshot(taskId)

    /** URL of the audio the server decoded for a task — usable as a media source. */
    fun audioUrl(baseUrl: String, taskId: String): String =
        client(baseUrl).audioUrl(taskId)

    /** Server URL that resolves a subtitle path to its raw SRT. */
    fun subtitleUrl(baseUrl: String, path: String): String =
        client(baseUrl).subtitleUrl(path)

    companion object {
        private const val TAG = "WhisperServerController"

        /** Default host when the server runs on the developer's own machine. */
        const val DEFAULT_SERVER = "http://10.0.2.2:8000"
    }
}