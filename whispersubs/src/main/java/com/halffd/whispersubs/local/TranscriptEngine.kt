package com.halffd.whispersubs.local

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** One progress sample from the decoder side of the relay. */
private data class ProgressUpdate(val progress: Float, val segments: Int)

/**
 * Progress of a running transcription, reported per audio block.
 *
 * @param progress 0..1 over the whole file when the container advertised a duration, else the
 *   decoder's own view.
 * @param segments the transcript produced so far, cumulative.
 */
data class TranscriptProgress(
    val progress: Float,
    val segments: List<TranscriptSegment>,
)

/**
 * The result of a transcription, with the SRT written on disk.
 *
 * @param srt the SRT file, null when the audio produced no speech.
 * @param segments the raw transcript, which the SRT above is written from.
 */
data class TranscriptResult(
    val srt: File?,
    val segments: List<TranscriptSegment>,
)

/**
 * On-device speech-to-text over a media file, for Flow's player and subtitle paths.
 *
 * The algorithm is the file branch of the original WhisperSubs
 * `TranscriptionService`, extracted so it can run without a Service, a
 * notification or a UI: a caller hands it a URI and receives an SRT.
 *
 * Audio is handed to whisper.cpp in 30 s blocks — the context it is trained
 * for; smaller blocks wreck accuracy. One block that fails to decode is
 * logged and skipped rather than abandoning the file, matching the original.
 */
object TranscriptEngine {

    private const val TAG = "TranscriptEngine"

    /** Whole-file transcription has no latency budget: 30 s of context per call. */
    private const val FILE_BLOCK_MS = 30_000

    const val DEFAULT_MODEL_ID = "ggml-base.en"
    const val DEFAULT_LANGUAGE = "en"
    private const val DEFAULT_THREADS = 4

    /**
     * Transcribes [sourceUri] and writes an SRT beside the app's other model files.
     *
     * @param modelPath absolute path to a ggml model file.
     * @param onProgress invoked per block with cumulative progress and transcript; runs on the
     *   IO dispatcher, so a caller must marshal it itself.
     * @return the written SRT and the raw segments, or null when no speech was found.
     */
    suspend fun transcribe(
        context: Context,
        sourceUri: Uri,
        modelPath: String,
        language: String? = DEFAULT_LANGUAGE,
        translate: Boolean = false,
        threads: Int = DEFAULT_THREADS,
        onProgress: suspend (TranscriptProgress) -> Unit = {},
    ): TranscriptResult? =
        withContext(Dispatchers.IO) {
            if (!File(modelPath).exists()) {
                Log.e(TAG, "Model missing: $modelPath")
                return@withContext null
            }

            val whisper = WhisperNative.init(modelPath, threads, translate, language)
                ?: run {
                    Log.e(TAG, "Whisper init failed for $modelPath")
                    return@withContext null
                }

            val segments = ArrayList<TranscriptSegment>()
            // The decode callback is a plain lambda, so per-block progress cannot be
            // pushed directly into the caller's suspend onProgress. This channel is the
            // bridge: the decoder offers without blocking, the drainer delivers.
            val progressChannel = Channel<ProgressUpdate>(Channel.BUFFERED)
            // The decoder's chunk callback is a plain lambda, so it cannot call
            // ensureActive() itself. Instead the coroutine's cancellation is mirrored into
            // the decoder's own stop flag, which it checks between blocks.
            val cancelled = AtomicBoolean(false)
            currentCoroutineContext()[Job]?.invokeOnCompletion { cancelled.set(true) }
            var segmentIdx = 0
            var totalSamples = 0
            var fedSamples = 0

            try {
                // Relay the decoder's per-block progress into the caller's suspend
                // callback. This runs inside withContext(Dispatchers.IO), so it is
                // cancelled with the transcription.
                val drainer = launch {
                    progressChannel.consumeEach { update ->
                        onProgress(
                            TranscriptProgress(update.progress.coerceIn(0f, 1f), emptyList())
                        )
                    }
                }

                AudioDecoder.decode(
                    context = context,
                    uri = sourceUri,
                    blockMs = FILE_BLOCK_MS,
                    onTotal = { totalSamples = it },
                    onChunk = { chunk ->
                        fedSamples += chunk.size
                        try {
                            whisper.transcribe(chunk)
                        } catch (e: Exception) {
                            Log.w(TAG, "Chunk failed: ${e.message}")
                        }
                        while (segmentIdx < whisper.getSegmentCount()) {
                            whisper.getSegment(segmentIdx)?.let { segments.add(it) }
                            segmentIdx++
                        }
                        // onChunk is a plain lambda, so it cannot call the suspend
                        // onProgress. trySend never blocks the decoder thread, and a
                        // drainer below hands each update to the caller.
                        if (totalSamples > 0) {
                            progressChannel.trySend(
                                ProgressUpdate(
                                    progress = fedSamples.toFloat() / totalSamples,
                                    segments = segments.size,
                                )
                            )
                        }
                    },
                    cancelled = cancelled,
                )
                // The decode is over, so the relay has nothing left to deliver.
                progressChannel.close()
                // Deliver every queued update before the caller reads the
                // final transcript, so progress never skips ahead.
                drainer.join()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Transcription failed", e)
                return@withContext null
            }

            if (cancelled.get() && segments.isEmpty()) {
                whisper.free()
                return@withContext null
            }

            // Whisper can emit trailing segments after the last chunk's drain,
            // so one final read closes the loop without a second decode.
            var n = whisper.getSegmentCount()
            while (segmentIdx < n) {
                whisper.getSegment(segmentIdx)?.let { segments.add(it) }
                segmentIdx++
            }

            val overall = if (totalSamples > 0) fedSamples.toFloat() / totalSamples else 0f
            onProgress(TranscriptProgress(overall.coerceIn(0f, 1f), segments.toList()))

            if (segments.isEmpty()) {
                Log.i(TAG, "No speech detected in $sourceUri")
                whisper.free()
                return@withContext null
            }

            val result = TranscriptResult(
                srt = SrtWriter.writeSrt(context, segments, baseNameFor(sourceUri)),
                segments = segments.toList(),
            )
            whisper.free()
            result
        }

    /** A stable, filesystem-safe name for the SRT, derived from the source. */
    private fun baseNameFor(uri: Uri): String {
        val raw = uri.lastPathSegment?.substringAfterLast('/') ?: "transcript"
        val stem = raw.substringBeforeLast('.').ifBlank { "transcript" }
        return stem.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "transcript" }
    }
}