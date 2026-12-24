package com.smithofbits.voxsmith.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.smithofbits.voxsmith.core.VoiceFailure
import com.smithofbits.voxsmith.core.VoiceInput
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device-only speech input. Each listen creates one fresh on-device recognizer and
 * destroys it through a single idempotent finish path on completion, error, timeout, stop,
 * or cancellation. onEnd fires only for the recognizer's real onEndOfSpeech callback.
 */
class AndroidVoiceInput(context: Context) : VoiceInput {
    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { command -> mainHandler.post(command) }

    private var active: ListenOperation? = null

    override suspend fun listen(language: String, onEnd: () -> Unit): String =
        withContext(Dispatchers.Main.immediate) {
            val canonical = VoicePolicy.supportedLanguage(language)
                ?: throw VoiceFailure(
                    "Voice input supports English (US), English (UK), and Greek."
                )

            active?.let { finish(it, Finish.Result("")) }
            if (!isOnDeviceAvailable(appContext)) {
                throw VoiceFailure(
                    "On-device speech recognition is unavailable on this device. " +
                        "Install an on-device speech recognition service and language pack in Settings and try again."
                )
            }

            suspendCancellableCoroutine<String> { continuation ->
                val operation = ListenOperation(canonical, onEnd, continuation)
                active = operation
                continuation.invokeOnCancellation {
                    onMain { finish(operation, Finish.Cancelled) }
                }
                if (operation.finished || !continuation.isActive) {
                    finish(operation, Finish.Cancelled)
                    return@suspendCancellableCoroutine
                }

                val recognizer = try {
                    createOnDevice(appContext)
                } catch (e: Exception) {
                    fail(
                        operation,
                        "On-device speech recognition couldn't start. " +
                            "Install or enable an on-device speech recognition service in Settings and try again."
                    )
                    return@suspendCancellableCoroutine
                }
                operation.recognizer = recognizer
                if (operation.finished || !continuation.isActive) {
                    finish(operation, Finish.Cancelled)
                    return@suspendCancellableCoroutine
                }

                try {
                    recognizer.setRecognitionListener(recognitionListenerFor(operation))
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, canonical)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    }
                    operation.intent = intent
                    scheduleTimeout(
                        operation,
                        VoicePolicy.SUPPORT_CHECK_TIMEOUT_MS,
                        "On-device speech recognition didn't respond. Try again."
                    )
                    recognizer.checkRecognitionSupport(
                        intent,
                        mainExecutor,
                        supportCallbackFor(operation)
                    )
                } catch (e: Exception) {
                    fail(operation, "On-device speech recognition couldn't start. Try again.")
                }
            }
        }

    override fun stop() {
        onMain {
            active?.let { finish(it, Finish.Result("")) }
        }
    }

    private fun supportCallbackFor(operation: ListenOperation): RecognitionSupportCallback =
        object : RecognitionSupportCallback {
            override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                handleSupportResult(operation, recognitionSupport)
            }

            override fun onError(error: Int) {
                handleSupportError(operation, error)
            }
        }

    private fun handleSupportResult(operation: ListenOperation, support: RecognitionSupport) {
        if (!isCurrent(operation) || operation.supportChecked) return
        operation.supportChecked = true

        val installed = support.installedOnDeviceLanguages
        if (!VoicePolicy.installedSupportsLocale(installed, operation.language)) {
            fail(
                operation,
                "On-device speech recognition for " +
                    "${VoicePolicy.displayName(operation.language)} isn't installed. " +
                    "Download the language in Settings and try again."
            )
            return
        }

        val recognizer = operation.recognizer
        val intent = operation.intent
        if (recognizer == null || intent == null) {
            fail(operation, "On-device speech recognition couldn't start. Try again.")
            return
        }

        clearTimeout(operation)
        try {
            recognizer.startListening(intent)
        } catch (e: SecurityException) {
            fail(
                operation,
                "Microphone permission is required for voice input. " +
                    "Allow microphone access in Settings and try again."
            )
            return
        } catch (e: Exception) {
            fail(operation, "On-device speech recognition couldn't start. Try again.")
            return
        }

        if (isCurrent(operation)) {
            scheduleTimeout(
                operation,
                VoicePolicy.CAPTURE_TIMEOUT_MS,
                "On-device speech recognition timed out. Try again."
            )
        }
    }

    private fun handleSupportError(operation: ListenOperation, error: Int) {
        if (!isCurrent(operation) || operation.supportChecked) return
        operation.supportChecked = true
        fail(operation, supportErrorMessage(error))
    }

    private fun recognitionListenerFor(operation: ListenOperation): RecognitionListener =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onEndOfSpeech() {
                if (!isCurrent(operation) || operation.ended) return
                operation.ended = true
                operation.onEnd()
            }

            override fun onResults(results: Bundle?) {
                if (!isCurrent(operation)) return
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                finish(operation, Finish.Result(text))
            }

            override fun onError(error: Int) {
                if (!isCurrent(operation)) return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        finish(operation, Finish.Result(""))
                    else -> fail(operation, recognitionErrorMessage(error))
                }
            }
        }

    private fun fail(operation: ListenOperation, message: String) {
        finish(operation, Finish.Error(VoiceFailure(message)))
    }

    private fun finish(operation: ListenOperation, outcome: Finish) {
        if (operation.finished) return
        operation.finished = true
        if (active === operation) active = null
        clearTimeout(operation)

        val recognizer = operation.recognizer
        operation.recognizer = null
        if (recognizer != null) {
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }

        val continuation = operation.continuation
        if (!continuation.isActive) return
        when (outcome) {
            is Finish.Result -> continuation.resume(outcome.text)
            is Finish.Error -> continuation.resumeWithException(outcome.failure)
            Finish.Cancelled -> Unit
        }
    }

    private fun isCurrent(operation: ListenOperation): Boolean =
        active === operation && !operation.finished && operation.continuation.isActive

    private fun scheduleTimeout(operation: ListenOperation, delayMs: Long, message: String) {
        clearTimeout(operation)
        val runnable = Runnable {
            if (isCurrent(operation)) fail(operation, message)
        }
        operation.timeout = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun clearTimeout(operation: ListenOperation) {
        operation.timeout?.let { mainHandler.removeCallbacks(it) }
        operation.timeout = null
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private fun recognitionErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission is required for voice input. Allow microphone access in Settings and try again."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "On-device speech recognition for this language isn't available. Download the language in Settings and try again."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Speech recognition is busy. Wait a moment and try again."
        SpeechRecognizer.ERROR_AUDIO ->
            "Speech recognition couldn't use the microphone. Check that no other app is using it and try again."
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
            "On-device speech recognition is unavailable right now. Try again."
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT ->
            "This device can't verify on-device speech recognition support. Install or enable it in Settings and try again."
        else ->
            "Speech recognition stopped unexpectedly. Try again."
    }

    private fun supportErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission is required for voice input. Allow microphone access in Settings and try again."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "On-device speech recognition for this language isn't installed. Download the language in Settings and try again."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Speech recognition is busy. Wait a moment and try again."
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT ->
            "This device can't verify on-device speech recognition support. Install or enable it in Settings and try again."
        else ->
            "On-device speech recognition isn't ready. Install or enable it in Settings and try again."
    }

    @Suppress("DEPRECATION")
    private fun createOnDevice(context: Context): SpeechRecognizer =
        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

    @Suppress("DEPRECATION")
    private fun isOnDeviceAvailable(context: Context): Boolean =
        SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    private sealed interface Finish {
        data class Result(val text: String) : Finish
        data class Error(val failure: VoiceFailure) : Finish
        data object Cancelled : Finish
    }

    private class ListenOperation(
        val language: String,
        val onEnd: () -> Unit,
        val continuation: CancellableContinuation<String>,
    ) {
        var recognizer: SpeechRecognizer? = null
        var intent: Intent? = null
        var timeout: Runnable? = null
        var ended = false
        var finished = false
        var supportChecked = false
    }
}
