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
 * Captures spoken input via Android's SpeechRecognizer on the main thread with live RMS
 * levels, partial results for instant wake-word UI feedback, and optional on-device mode.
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
    @Volatile
    private var onDeviceDisabled = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    suspend fun listenOnce(
        preferOnDevice: Boolean = false,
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
                activeCancelResume = {
                    if (cont.isActive) {
                        cont.resume(VoiceOutcome.Failure("Cancelled.", errorCode = -1))
                    }
                }

                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = onRmsDb(rmsdB)
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (partial.isNotEmpty()) {
                            onPartial(partial)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onError(error: Int) {
                        if (useOnDevice && (error == 12 || error == 13 || error == 14 || error == SpeechRecognizer.ERROR_SERVER)) {
                            onDeviceDisabled = true
                        }
                        activeCancelResume = null
                        cleanupImmediate(notifyCancelled = false)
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
                        cont.resume(VoiceOutcome.Failure(msg, errorCode = error))
                    }

                    override fun onResults(results: Bundle?) {
                        val best = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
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
                    if (preferOnDevice) {
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 8_000L)
                    }
                }
                runCatching { sr.startListening(intent) }.onFailure {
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
}
