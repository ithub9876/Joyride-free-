package inc.`fun`.joyride.agent

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Captures spoken input via Android's SpeechRecognizer on the main thread with a fast
 * partial-transcript pause commit so commands trigger promptly after a brief pause,
 * even when background audio (such as a podcast) is active.
 */
class VoiceInputManager(private val context: Context) {

    sealed interface VoiceOutcome {
        data class Transcript(val text: String) : VoiceOutcome
        data class Failure(
            val reason: String,
            val recognizerMissing: Boolean = false,
            val errorCode: Int = 0
        ) : VoiceOutcome
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var activeCancelResume: (() -> Unit)? = null
    private var pauseCommitRunnable: Runnable? = null
    private var fallbackCommitRunnable: Runnable? = null
    @Volatile
    private var onDeviceDisabled = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    suspend fun listenOnce(
        preferOnDevice: Boolean = false,
        commitOnPause: Boolean = true,
        onRmsDb: (Float) -> Unit = {},
        onPartial: (String) -> Unit = {}
    ): VoiceOutcome {
        if (!isAvailable()) {
            return VoiceOutcome.Failure(
                reason = "Voice recognition is not available on this device. Use Type a task from More options.",
                recognizerMissing = true
            )
        }

        return suspendCancellableCoroutine { cont ->
            mainHandler.post {
                if (!cont.isActive) return@post
                cleanupImmediate(notifyCancelled = true)
                val useOnDevice = preferOnDevice &&
                    !onDeviceDisabled &&
                    Build.VERSION.SDK_INT >= 31 &&
                    runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

                val sr = runCatching {
                    if (useOnDevice && Build.VERSION.SDK_INT >= 31) {
                        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    } else {
                        SpeechRecognizer.createSpeechRecognizer(context)
                    }
                }.getOrNull() ?: runCatching {
                    onDeviceDisabled = true
                    SpeechRecognizer.createSpeechRecognizer(context)
                }.getOrNull()

                if (sr == null) {
                    if (cont.isActive) {
                        cont.resume(
                            VoiceOutcome.Failure(
                                reason = "Could not start speech recognizer.",
                                recognizerMissing = true
                            )
                        )
                    }
                    return@post
                }
                recognizer = sr
                var latestPartial = ""
                var stopRequested = false

                fun clearCommitTimers() {
                    pauseCommitRunnable?.let { mainHandler.removeCallbacks(it) }
                    pauseCommitRunnable = null
                    fallbackCommitRunnable?.let { mainHandler.removeCallbacks(it) }
                    fallbackCommitRunnable = null
                }

                activeCancelResume = {
                    clearCommitTimers()
                    if (cont.isActive) {
                        cont.resume(VoiceOutcome.Failure("Cancelled.", errorCode = -1))
                    }
                }

                fun schedulePauseCommit() {
                    if (!commitOnPause || stopRequested || latestPartial.isBlank()) return
                    pauseCommitRunnable?.let { mainHandler.removeCallbacks(it) }
                    val commit = Runnable {
                        if (!cont.isActive || recognizer !== sr || stopRequested) return@Runnable
                        stopRequested = true
                        runCatching { sr.stopListening() }
                        val fallback = Runnable {
                            if (!cont.isActive || recognizer !== sr) return@Runnable
                            val committed = latestPartial.trim()
                            clearCommitTimers()
                            activeCancelResume = null
                            cleanupImmediate(notifyCancelled = false)
                            if (committed.isNotEmpty() && cont.isActive) {
                                cont.resume(VoiceOutcome.Transcript(committed))
                            }
                        }
                        fallbackCommitRunnable = fallback
                        mainHandler.postDelayed(fallback, FINALIZE_GRACE_MS)
                    }
                    pauseCommitRunnable = commit
                    mainHandler.postDelayed(commit, PARTIAL_PAUSE_COMMIT_MS)
                }

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = onRmsDb(rmsdB)
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() {
                        pauseCommitRunnable?.let { mainHandler.removeCallbacks(it) }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (partial.isNotEmpty()) {
                            val changed = partial != latestPartial
                            latestPartial = partial
                            onPartial(partial)
                            if (changed) schedulePauseCommit()
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onError(error: Int) {
                        clearCommitTimers()
                        if (useOnDevice && (error == 12 || error == 13 || error == 14 || error == SpeechRecognizer.ERROR_SERVER)) {
                            onDeviceDisabled = true
                        }
                        activeCancelResume = null
                        cleanupImmediate(notifyCancelled = false)
                        if (!cont.isActive) return
                        // If user already spoke clear text and paused right before an audio/timeout error, use it.
                        if (stopRequested && latestPartial.isNotBlank()) {
                            cont.resume(VoiceOutcome.Transcript(latestPartial))
                            return
                        }
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network error."
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy."
                            else -> "Speech recognition failed ($error)."
                        }
                        cont.resume(VoiceOutcome.Failure(msg, errorCode = error))
                    }

                    override fun onResults(results: Bundle?) {
                        clearCommitTimers()
                        val best = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                            .ifEmpty { latestPartial }
                        activeCancelResume = null
                        cleanupImmediate(notifyCancelled = false)
                        if (!cont.isActive) return
                        if (best.isEmpty()) {
                            cont.resume(VoiceOutcome.Failure("No speech heard.", errorCode = SpeechRecognizer.ERROR_NO_MATCH))
                        } else {
                            cont.resume(VoiceOutcome.Transcript(best))
                        }
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 250L)
                }
                runCatching { sr.startListening(intent) }.onFailure {
                    clearCommitTimers()
                    if (useOnDevice) onDeviceDisabled = true
                    activeCancelResume = null
                    cleanupImmediate(notifyCancelled = false)
                    if (cont.isActive) {
                        cont.resume(VoiceOutcome.Failure("Unable to start voice listening."))
                    }
                }
            }

            cont.invokeOnCancellation { cancel() }
        }
    }

    fun cancel() {
        mainHandler.post { cleanupImmediate(notifyCancelled = true) }
    }

    private fun cleanupImmediate(notifyCancelled: Boolean) {
        pauseCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        pauseCommitRunnable = null
        fallbackCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackCommitRunnable = null

        val sr = recognizer
        recognizer = null
        if (sr != null) {
            runCatching { sr.cancel() }
            runCatching { sr.destroy() }
        }
        val resumeCancel = activeCancelResume
        activeCancelResume = null
        if (notifyCancelled) {
            resumeCancel?.invoke()
        }
    }

    private companion object {
        const val PARTIAL_PAUSE_COMMIT_MS = 650L
        const val FINALIZE_GRACE_MS = 350L
    }
}
