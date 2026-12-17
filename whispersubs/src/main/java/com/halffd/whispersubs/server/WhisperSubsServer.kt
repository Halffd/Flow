package com.halffd.whispersubs.server

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Client for the WhisperSubs API server (FastAPI, `api/server.py`).
 *
 * Every method below maps to an endpoint that server actually defines:
 *
 *  - `GET  /status`                              -> [health]
 *  - `GET  /models/local`, `/adapters`           -> [localModels], [adapters]
 *  - `GET  /subtitles/list?source=`              -> [listSubtitles]
 *  - `GET  /api/v1/subs/file?path=`              -> [downloadSubtitle]
 *  - `GET  /api/v1/library`                     -> [library]
 *  - `POST /transcribe`                          -> [startTranscription]
 *  - `GET  /tasks/{task_id}`                     -> [taskStatus]
 *  - `GET  /api/v1/tasks/{task_id}/subtitles`          -> [taskSubtitles]
 *  - `GET  /api/v1/tasks/{task_id}/subtitles/stream`   -> [streamSegments]
 *  - `GET  /api/v1/tasks/{task_id}/subtitles/snapshot` -> [subtitleSnapshot]
 *  - `GET  /api/v1/media/audio/{task_id}`              -> [audioUrl]
 *
 * `source` in [TranscriptionRequest] is the server's own contract: a URL or a
 * path on the *server's* filesystem. There is no upload endpoint — a phone
 * cannot hand the server a local file, so on-device transcription (feature 1)
 * is the path for the device's own media, and this client drives the server.
 *
 * The live stream is SSE (`text/event-stream`), never WebSocket. The server
 * tails an `unfinished` SRT while transcription runs, then emits a final
 * segment with `final: true` and closes with `event: done`.
 */
class WhisperSubsServerClient(
    private val baseUrl: String,
    private val apiKey: String? = null,
    private val httpClient: HttpClient? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val client: HttpClient = httpClient ?: HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            requestTimeoutMillis = 60_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 60_000
        }
    }

    /** Raw client with no read timeout, for SSE streams that never end. */
    private val streamClient: HttpClient = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            socketTimeoutMillis = 0
            connectTimeoutMillis = 10_000
        }
    }

    private suspend fun HttpResponse.text(): String = bodyAsText()

    // ---------------------------------------------------------------- server

    suspend fun health(): ServerHealth = json.decodeFromString(getText("/status"))

    /** Local whisper models the server can run, e.g. `large-v3`. */
    suspend fun localModels(): List<String> = json.decodeFromString(getText("/models/local"))

    suspend fun adapters(): List<String> = json.decodeFromString(getText("/adapters"))

    // -------------------------------------------------------------- subtitles

    suspend fun listSubtitles(source: String? = null): List<SubtitleEntry> {
        val query = if (source != null) "?source=$source" else ""
        return json.decodeFromString(getText("/subtitles/list$query"))
    }

    /** Rich library entries from the server's transcriptions folder. */
    suspend fun library(): List<LibraryEntry> {
        // The server wraps the array: {"library": [ ... ]}.
        val wrapper = json.decodeFromString(LibraryWrapper.serializer(), getText("/api/v1/library"))
        return wrapper.library
    }

    /**
     * Fetches one SRT's text by its server-relative path.
     *
     * The path is a URL query parameter, not a path segment: the endpoint is
     * `/api/v1/subs/file?path=<encoded>`. Spelling it as a segment 404s.
     */
    suspend fun downloadSubtitle(path: String): String {
        val encoded = encodePath(path)
        return getText("/api/v1/subs/file?path=$encoded")
    }

    // ------------------------------------------------------------- transcribe

    suspend fun startTranscription(
        source: String,
        modelName: String,
        language: String? = null,
        device: String? = null,
        computeType: String? = null,
        subLang: String? = null,
        vadFilter: Boolean = true,
        ignoreSubs: Boolean = false,
    ): TaskResponse {
        val body = json.encodeToString(
            TranscriptionRequest(
                source = source,
                model_name = modelName,
                language = language,
                device = device,
                compute_type = computeType,
                sub_lang = subLang,
                vad_filter = vadFilter,
                ignore_subs = ignoreSubs,
            )
        )
        val response = client.post("$baseUrl/transcribe") {
            apiKey?.let { header("X-API-Key", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        check(response.status.value in 200..299) { "POST /transcribe -> HTTP ${response.status.value}" }
        return json.decodeFromString(response.text())
    }

    suspend fun taskStatus(taskId: String): TaskStatusResponse =
        json.decodeFromString(getText("/tasks/$taskId"))

    suspend fun taskSubtitles(taskId: String): String =
        getText("/api/v1/tasks/$taskId/subtitles")

    // -------------------------------------------------------------- streaming

    /**
     * Live subtitle segments for a task, as SSE.
     *
     * The server tails an `unfinished` SRT while transcription runs, then
     * sends a final `segment` with `final: true` and closes with `done`.
     * Flow collects this while the video plays, so captions arrive in order
     * and each block carries its own wall-clock window.
     */
    fun streamSegments(taskId: String): Flow<SubtitleSegment> = callbackFlow {
        val response = streamClient.get("$baseUrl/api/v1/tasks/$taskId/subtitles/stream") {
            apiKey?.let { header("X-API-Key", it) }
            header("Accept", "text/event-stream")
        }

        if (response.status.value !in 200..299) {
            close()
            return@callbackFlow
        }

        var eventType = ""
        var data = ""

        try {
            response.bodyAsChannel()?.let { channel ->
                while (true) {
                    val line = try {
                        channel.readUTF8Line() ?: break
                    } catch (e: Exception) {
                        break
                    }
                    when {
                        line.startsWith("event:") -> eventType = line.substring(6).trim()
                        line.startsWith("data:") -> data += line.substring(5).trim()
                        line.isEmpty() -> {
                            if (eventType == "segment" && data.isNotBlank()) {
                                SubtitleSegment.decode(data)?.let { trySend(it) }
                            } else if (eventType == "done") {
                                close()
                            }
                            eventType = ""
                            data = ""
                        }
                    }
                }
            }
        } finally {
            close()
        }
    }

    /** Polling fallback: current subtitle blocks as JSON, for clients that cannot hold SSE. */
    suspend fun subtitleSnapshot(taskId: String): List<SubtitleSegment> =
        json.decodeFromString(getText("/api/v1/tasks/$taskId/subtitles/snapshot"))

    // ------------------------------------------------------------- media URLs

    /** Audio the server decoded for a task — an absolute URL, usable as a media source. */
    fun audioUrl(taskId: String): String = "$baseUrl/api/v1/media/audio/$taskId"

    /** Where the server wrote the finished SRT, as an absolute URL. */
    fun subtitleUrl(path: String): String =
        "$baseUrl/api/v1/subs/file?path=${encodePath(path)}"

    // ------------------------------------------------------------------ transport

    /**
     * Percent-encodes a server-relative path for a query parameter. The server
     * truncates paths at separators, so the slash must stay.
     */
    private fun encodePath(path: String): String =
        java.net.URLEncoder.encode(path, "UTF-8").replace("+", "%20")

    private suspend fun getText(path: String): String {
        val response = client.get("$baseUrl$path") {
            apiKey?.let { header("X-API-Key", it) }
        }
        check(response.status.value in 200..299) {
            "GET $path -> HTTP ${response.status.value}"
        }
        return response.text()
    }
}

@Serializable
data class ServerHealth(
    val status: String = "",
    @SerialName("available_adapters") val availableAdapters: List<String> = emptyList(),
    @SerialName("available_models") val availableModels: List<String> = emptyList(),
)

@Serializable
data class SubtitleEntry(
    val filename: String,
    val path: String,
    val created: String = "",
)

@Serializable
data class LibraryEntry(
    /** Server-side id, unique across the folder: `<channel>/<...>.srt`. */
    val id: String,
    val title: String = "",
    val channel: String = "",
    /** Path to the SRT relative to the server's OUTPUT_DIR. */
    val path: String = "",
    @SerialName("srt_path") val srtPath: String = "",
    @SerialName("has_video") val hasVideo: Boolean = false,
    @SerialName("has_audio") val hasAudio: Boolean = false,
    @SerialName("thumbnail_path") val thumbnailPath: String? = null,
    @SerialName("source_url") val sourceUrl: String? = null,
    @SerialName("size_bytes") val sizeBytes: Long = 0,
    val urls: LibraryUrls? = null,
) {
    /** Ready-to-fetch SRT path: the plain path is already relative to OUTPUT_DIR. */
    val srt: String get() = srtPath.ifBlank { path }

    /** A stable key for lists/Compose. */
    val key: String get() = id

    /** The YouTube id in [sourceUrl], else the entry's own id. */
    val videoId: String
        get() = sourceUrl
            ?.substringAfter("v=")
            ?.substringBefore('&')
            ?.takeIf { it.isNotBlank() }
            ?: id
}

@Serializable
data class LibraryWrapper(val library: List<LibraryEntry> = emptyList())

@Serializable
data class LibraryUrls(
    val srt: String = "",
    val media: List<String> = emptyList(),
    val thumbnail: String = "",
    val play: String = "",
)

@Serializable
data class TranscriptionRequest(
    val source: String,
    @SerialName("model_name") val model_name: String,
    val language: String? = null,
    val device: String? = null,
    @SerialName("compute_type") val compute_type: String? = null,
    @SerialName("sub_lang") val sub_lang: String? = null,
    @SerialName("vad_filter") val vad_filter: Boolean = true,
    @SerialName("ignore_subs") val ignore_subs: Boolean = false,
    @SerialName("extra_models") val extra_models: List<String> = emptyList(),
)

@Serializable
data class TaskResponse(
    @SerialName("task_id") val taskId: String,
    val status: String,
    val source: String,
    @SerialName("model_name") val modelName: String = "",
    @SerialName("created_at") val createdAt: String = "",
)

@Serializable
data class TaskStatusResponse(
    @SerialName("task_id") val taskId: String,
    val status: String = "",
    val progress: Double? = null,
    val result: JsonObject? = null,
    val error: String? = null,
)

/** One subtitle block from the SSE stream. */
@Serializable
data class SubtitleSegment(
    val index: Int,
    val start: Double,
    val end: Double,
    val text: String,
    val final: Boolean = false,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(raw: String): SubtitleSegment? =
            try {
                json.decodeFromString(raw)
            } catch (e: Exception) {
                null
            }
    }
}

/** Which server Flow should talk to, saved as a user preference. */
@Serializable
data class ServerConfig(
    val baseUrl: String = "http://10.0.2.2:8000",
    val apiKey: String? = null,
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank()
}