package io.github.aedev.flow.player

import android.content.Context
import android.net.Uri
import android.util.Log
import com.halffd.whispersubs.local.ModelManager
import com.halffd.whispersubs.local.StreamSource
import com.halffd.whispersubs.local.TranscriptEngine
import com.halffd.whispersubs.local.TranscriptResult
import com.halffd.whispersubs.local.WhisperModel
import io.github.aedev.flow.utils.PerformanceDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Drives the "Transcribe this video" workflow from Flow's player.
 *
 * The player cannot hand whisper a stream it has not fetched, so the flow is:
 * fetch the audio stream into the app cache, run whisper over it, rename the
 * SRT to the video id, then reload captions so it shows in the picker.
 *
 * Model choice is deliberately not persisted here: the caller passes which
 * model each time, and the sheet remembers the last pick for the session.
 */
@Singleton
class WhisperTranscriptionController
    @Inject
    constructor() {

        /** The ggml models a user can pick, smallest first. */
        fun models(): List<WhisperModel> = ModelManager.AVAILABLE_MODELS

        /** The models already on the device, so the sheet preselects a usable one. */
        fun downloadedModels(context: Context): List<WhisperModel> = ModelManager.getDownloadedModels(context)

        fun isDownloaded(context: Context, modelId: String): Boolean = ModelManager.isModelDownloaded(context, modelId)

        /**
         * Downloads a model, emitting progress. A model that is already present
         * completes immediately.
         */
        fun downloadModel(context: Context, modelId: String): Flow<TranscriptionJobState> = channelFlow {
            if (ModelManager.isModelDownloaded(context, modelId)) {
                send(TranscriptionJobState.Completed(0))
                return@channelFlow
            }
            val model = ModelManager.getModelById(modelId)
                ?: run {
                    send(TranscriptionJobState.Failed("Unknown model $modelId"))
                    return@channelFlow
                }
            // ModelManager reports through a plain callback, not a flow; bridge it so the
            // UI sees a real bar instead of an indeterminate spinner.
            send(TranscriptionJobState.Downloading(0f))
            var last = 0f
            val ok =
                ModelManager.downloadModel(context, model) { fraction ->
                    if (fraction - last >= 0.01f || fraction == 1f) {
                        last = fraction
                        channel.trySend(TranscriptionJobState.Downloading(fraction))
                    }
                }
            if (!ok) {
                send(TranscriptionJobState.Failed("Download failed"))
                return@channelFlow
            }
            send(TranscriptionJobState.Completed(0))
        }

        /**
         * Runs the full transcription for [videoId].
         *
         * @param audioUrl the audio stream the player resolved, or a local file path.
         * @param modelId a downloaded ggml model.
         * @param language whisper language hint, or null to keep its auto-detection.
         */
        fun transcribe(
            context: Context,
            videoId: String,
            audioUrl: String,
            modelId: String,
            language: String? = null,
        ): Flow<TranscriptionJobState> =
            flow {
                emit(TranscriptionJobState.Running(0f))

                // Stage the audio: whisper needs a local file it can seek in, and a
                // live stream's partial tail is exactly the partial transcript wanted.
                val cancelled = AtomicBoolean(false)
                val source: Uri? =
                    if (StreamSource.isFetchable(audioUrl)) {
                        val fetchProgress = MutableStateFlow(0f)
                        coroutineScope {
                            val progressJob =
                                launch {
                                    fetchProgress.collectLatest { fraction ->
                                        // Staging is the first 8% of the job, then whisper takes over.
                                        emit(TranscriptionJobState.Running(0.02f + fraction * 0.08f))
                                    }
                                }
                            try {
                                StreamSource.fetch(context, audioUrl, cancelled) { written, total ->
                                    if (total > 0) fetchProgress.value = written.toFloat() / total
                                }
                            } finally {
                                progressJob.cancel()
                            }
                        }
                    } else {
                        Uri.fromFile(File(audioUrl))
                    }

                if (source == null) {
                    emit(TranscriptionJobState.Failed("Could not fetch the audio stream"))
                    return@flow
                }

                val modelPath = ModelManager.getModelPath(context, modelId).absolutePath

                if (!File(modelPath).exists()) {
                    emit(TranscriptionJobState.Failed("Model $modelId is not downloaded"))
                    return@flow
                }

                // The engine reports its progress once the decode finishes, so the decode phase reads as a
                // single indeterminate step rather than a bar. Making it fine-grained means
                // changing the engine's callback into a flow, which is out of scope here.
                val result: TranscriptResult? =
                    TranscriptEngine.transcribe(
                        context = context,
                        sourceUri = source,
                        modelPath = modelPath,
                        language = language,
                    )
                emit(TranscriptionJobState.Running(1f))

                if (result == null) {
                    emit(TranscriptionJobState.Failed("No speech found"))
                    return@flow
                }

                // The engine names its SRT after the source it was handed; a fetched
                // stream's own name is meaningless, so key it by the video instead.
                val engineSrt = result.srt
                var placed = false
                if (engineSrt != null) {
                    val target = File(File(context.filesDir, "transcriptions"), "$videoId.srt")
                    target.parentFile?.mkdirs()
                    if (target.exists()) target.delete()
                    try {
                        engineSrt.copyTo(target, overwrite = true)
                        engineSrt.delete()
                        placed = true
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not place SRT for $videoId", e)
                    }
                }

                if (!placed) {
                    emit(TranscriptionJobState.Failed("Could not write the subtitle file"))
                    return@flow
                }

                emit(TranscriptionJobState.Completed(result.segments.size))
            }.flowOn(PerformanceDispatcher.diskIO)

        companion object {
            private const val TAG = "WhisperTranscriptionController"
        }
    }

/**
 * What the transcription UI observes. Named apart from Flow's own
 * [io.github.aedev.flow.ui.screens.player.TranscriptState], which is the
 * caption-track readback surface.
 */
sealed interface TranscriptionJobState {
    /** A model is being downloaded; [progress] is 0..1 of its bytes. */
    data class Downloading(val progress: Float) : TranscriptionJobState

    /** Whisper is decoding; [progress] is 0..1 of the whole job. */
    data class Running(val progress: Float) : TranscriptionJobState

    /** The SRT is written; [segments] is how many cues it holds. */
    data class Completed(val segments: Int) : TranscriptionJobState

    data class Failed(val reason: String) : TranscriptionJobState
}