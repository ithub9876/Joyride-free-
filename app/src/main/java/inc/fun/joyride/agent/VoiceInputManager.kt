package inc.`fun`.joyride.agent

import android.content.Context
import android.content.Intent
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
 * Captures one spoken task via Android's SpeechRecognizer on the main thread,
 * returning an honest result when speech recognition is unavailable or hears nothing.
 */
class VoiceInputManager(private val context: Context) {

    sealed interface VoiceOutcome {
        data class Transcript(val text: String) : VoiceOutcome
        data class Failure(val reason: String, val recognizerMissing: Boolean = false) : VoiceOutcome
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    suspend fun listenOnce(onRmsDb: (Float) -> Unit = {}): VoiceOutcome {
        if (!isAvailable()) {
            return VoiceOutcome.Failure(
                reason = "Voice recognition is not available on this device. Use Type a task from More options.",
                recognizerMissing = true
            )
        }

        return suspendCancellableCoroutine { cont ->
            mainHandler.post {
                if (!cont.isActive) return@post
                val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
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

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = onRmsDb(rmsdB)
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onError(error: Int) {
                        cleanup()
                        if (!cont.isActive) return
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
                        cont.resume(VoiceOutcome.Failure(msg))
                    }

                    override fun onResults(results: Bundle?) {
                        val best = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        cleanup()
                        if (!cont.isActive) return
                        if (best.isEmpty()) {
                            cont.resume(VoiceOutcome.Failure("No speech heard."))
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
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                runCatching { sr.startListening(intent) }.onFailure {
                    cleanup()
                    if (cont.isActive) {
                        cont.resume(VoiceOutcome.Failure("Unable to start voice listening."))
                    }
                }
            }

            cont.invokeOnCancellation { cancel() }
        }
    }

    fun cancel() {
        mainHandler.post { cleanup() }
    }

    private fun cleanup() {
        val sr = recognizer ?: return
        recognizer = null
        runCatching { sr.cancel() }
        runCatching { sr.destroy() }
    }
}
