package com.halffd.whispersubs.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Transcribes a file that lives on *this device*.
 *
 * The engine takes any [Uri], so nothing new is needed to support the phone's
 * own media: a MediaStore song, an SAF document from the system picker, or a
 * path in Flow's download folder. This adapter resolves a device item to that
 * Uri, runs the engine, and exposes progress as a cold [Flow] so the UI can
 * drive it from a coroutine and cancel it.
 *
 * The SRT is written beside the whisper models in [TranscriptEngine]'s output
 * directory, named after the source file, so a second transcription of the
 * same file is stable and a UI can look it up without a database.
 *
 * This module has no Hilt dependency — Flow's graph constructs it with the
 * application context, so it stays usable outside a Hilt project.
 */
class LocalTranscriber(
    private val context: Context,
) {

    /**
     * Starts an on-device transcription of [sourceUri].
     *
     * Emits [TranscriptEvent.Started], then [TranscriptEvent.Progress] once
     * per audio block, then a terminal [TranscriptEvent.Done] — or
     * [TranscriptEvent.Failed] when no speech was found or the model/audio
     * could not be read. Collecting the flow twice starts two transcriptions:
     * the engine holds no state between calls beyond the model file it loads.
     */
    fun transcribe(
        sourceUri: Uri,
        modelPath: String,
        language: String? = null,
    ): Flow<TranscriptEvent> = channelFlow {
        trySend(TranscriptEvent.Started)

        val result = withContext(Dispatchers.IO) {
            TranscriptEngine.transcribe(
                context = context,
                sourceUri = sourceUri,
                modelPath = modelPath,
                language = language ?: TranscriptEngine.DEFAULT_LANGUAGE,
                onProgress = { progress ->
                    // Runs on the engine's IO thread. send is a suspend, so it
                    // must not be called from there: the collector's scope owns
                    // the channel and is not reachable from this lambda.
                    trySend(TranscriptEvent.Progress(progress.progress, progress.segments.size))
                },
            )
        }

        if (result == null) {
            trySend(TranscriptEvent.Failed("No speech found"))
            return@channelFlow
        }

        if (result.srt == null) {
            trySend(TranscriptEvent.Failed("Transcription produced no subtitle file"))
            return@channelFlow
        }

        trySend(
            TranscriptEvent.Done(
                srt = result.srt,
                segments = result.segments,
            )
        )
    }

    /**
     * Whether a cached SRT already exists for [sourceUri], so the UI can offer
     * "show existing" instead of a fresh run.
     */
    fun existingSrt(sourceUri: Uri): File? {
        val name = sourceUri.toDiskName()
        val candidate = File(File(context.filesDir, TRANSCRIPTION_DIR), "$name.srt")
        return candidate.takeIf { it.isFile }
    }

    /**
     * A display name for the source, from the content resolver when the Uri is
     * a document, else the file name.
     */
    fun displayName(sourceUri: Uri): String? =
        when (sourceUri.scheme) {
            "content" -> queryDisplayName(sourceUri)
            "file" -> sourceUri.lastPathSegment
            else -> sourceUri.lastPathSegment
        }

    private fun queryDisplayName(uri: Uri): String? =
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read display name for $uri: ${e.message}")
            null
        }

    companion object {
        private const val TAG = "LocalTranscriber"

        /** Where SRT files for device media land, under the app's private files. */
        const val TRANSCRIPTION_DIR = "transcriptions"

        fun Uri.toDiskName(): String =
            lastPathSegment
                ?.substringAfterLast('/')
                ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                ?.takeIf { it.isNotBlank() }
                ?: "transcription"
    }
}

sealed interface TranscriptEvent {
    data object Started : TranscriptEvent
    data class Progress(val progress: Float, val segments: Int) : TranscriptEvent
    data class Done(val srt: File, val segments: List<TranscriptSegment>) : TranscriptEvent
    data class Failed(val reason: String) : TranscriptEvent
}