package com.smithofbits.voxsmith.voice

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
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
 * Shared per-operation gates, intent construction, and user-facing error mapping for the
 * on-device input paths. Both tap-to-listen and buffered recognition use the same configured
 * on-device service and installed-language checks.
 */
internal object VoiceInputSupport {
    const val LANGUAGE_UNSUPPORTED_MESSAGE =
        "Voice input supports English (US), English (UK), and Greek."
    const val ON_DEVICE_UNAVAILABLE_MESSAGE =
        "On-device speech recognition is unavailable on this device. " +
            "Install an on-device speech recognition service and language pack in Settings and try again."
    const val ON_DEVICE_CREATE_FAILURE_MESSAGE =
        "On-device speech recognition couldn't start. " +
            "Install or enable an on-device speech recognition service in Settings and try again."
    const val ON_DEVICE_START_FAILURE_MESSAGE =
        "On-device speech recognition couldn't start. Try again."
    const val SUPPORT_TIMEOUT_MESSAGE = "On-device speech recognition didn't respond. Try again."
    const val CAPTURE_TIMEOUT_MESSAGE = "On-device speech recognition timed out. Try again."
    const val PERMISSION_MESSAGE =
        "Microphone permission is required for voice input. " +
            "Allow microphone access in Settings and try again."
    const val MICROPHONE_MUTED_MESSAGE =
        "The microphone is muted by the system. Unmute it and try again."

    fun canonicalLanguage(language: String): String =
        VoicePolicy.supportedLanguage(language) ?: throw VoiceFailure(LANGUAGE_UNSUPPORTED_MESSAGE)

    fun installedLanguageMessage(language: String): String =
        "On-device speech recognition for ${VoicePolicy.displayName(language)} isn't installed. " +
            "Download the language in Settings and try again."

    fun baseRecognitionIntent(canonicalLanguage: String): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, canonicalLanguage)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

    fun bufferedRecognitionIntent(
        canonicalLanguage: String,
        audioSource: ParcelFileDescriptor,
    ): Intent = baseRecognitionIntent(canonicalLanguage).apply {
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioSource)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, BufferedAudioPolicy.SAMPLE_RATE)
        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    @Suppress("DEPRECATION")
    fun isOnDeviceAvailable(context: Context): Boolean =
        SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    @Suppress("DEPRECATION")
    fun createOnDeviceRecognizer(context: Context): SpeechRecognizer =
        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

    fun supportErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> PERMISSION_MESSAGE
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

    fun recognitionErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> PERMISSION_MESSAGE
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
}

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
        listen(language, RecognitionPolicy.LEGACY_AUTOMATIC_MICROPHONE_MUTE, onEnd)

    override suspend fun listen(
        language: String,
        automaticMicrophoneMute: Boolean,
        onEnd: () -> Unit,
    ): String =
        withContext(Dispatchers.Main.immediate) {
            val canonical = VoiceInputSupport.canonicalLanguage(language)

            active?.let { finish(it, Finish.Result("")) }
            if (!VoiceInputSupport.isOnDeviceAvailable(appContext)) {
                throw VoiceFailure(VoiceInputSupport.ON_DEVICE_UNAVAILABLE_MESSAGE)
            }
            throwUnlessMicrophoneAllowed()

            suspendCancellableCoroutine<String> { continuation ->
                val operation = ListenOperation(
                    canonical,
                    automaticMicrophoneMute,
                    onEnd,
                    continuation,
                )
                active = operation
                continuation.invokeOnCancellation {
                    onMain { finish(operation, Finish.Cancelled) }
                }
                if (operation.finished || !continuation.isActive) {
                    finish(operation, Finish.Cancelled)
                    return@suspendCancellableCoroutine
                }

                val recognizer = try {
                    VoiceInputSupport.createOnDeviceRecognizer(appContext)
                } catch (e: Exception) {
                    fail(
                        operation,
                        VoiceInputSupport.ON_DEVICE_CREATE_FAILURE_MESSAGE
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
                    val intent = VoiceInputSupport.baseRecognitionIntent(canonical)
                    operation.intent = intent
                    scheduleTimeout(operation, VoicePolicy.SUPPORT_CHECK_TIMEOUT_MS) {
                        fail(
                            operation,
                            VoiceInputSupport.SUPPORT_TIMEOUT_MESSAGE,
                            recoverable = true,
                        )
                    }
                    recognizer.checkRecognitionSupport(
                        intent,
                        mainExecutor,
                        supportCallbackFor(operation)
                    )
                } catch (e: Exception) {
                    fail(operation, VoiceInputSupport.ON_DEVICE_START_FAILURE_MESSAGE)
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
                VoiceInputSupport.installedLanguageMessage(operation.language)
            )
            return
        }

        val recognizer = operation.recognizer
        val intent = operation.intent
        if (recognizer == null || intent == null) {
            fail(operation, VoiceInputSupport.ON_DEVICE_START_FAILURE_MESSAGE)
            return
        }

        val gateFailure = gateFailureMessage(microphoneGate())
        if (gateFailure != null) {
            fail(operation, gateFailure)
            return
        }

        clearTimeout(operation)
        operation.startRequested = true
        try {
            recognizer.startListening(intent)
        } catch (e: SecurityException) {
            fail(operation, VoiceInputSupport.PERMISSION_MESSAGE)
            return
        } catch (e: Exception) {
            fail(operation, VoiceInputSupport.ON_DEVICE_START_FAILURE_MESSAGE)
            return
        }

        if (isCurrent(operation)) {
            scheduleTimeout(operation, VoicePolicy.CAPTURE_TIMEOUT_MS) {
                handleCaptureTimeout(operation)
            }
        }
    }

    private fun handleSupportError(operation: ListenOperation, error: Int) {
        if (!isCurrent(operation) || operation.supportChecked) return
        operation.supportChecked = true
        val recoverable = RecognitionPolicy.supportErrorAction(error) ==
            RecognitionPolicy.ErrorAction.RECOVERABLE_FAILURE
        fail(operation, VoiceInputSupport.supportErrorMessage(error), recoverable)
    }

    private fun handleCaptureTimeout(operation: ListenOperation) {
        val action = RecognitionPolicy.captureTimeoutAction(
            automaticMicrophoneMute = operation.automaticMicrophoneMute,
            readyForSpeech = operation.readyForSpeech,
            speechBegan = operation.speechBegan,
            speechEnded = operation.ended,
            gate = microphoneGate(),
        )
        when (action) {
            RecognitionPolicy.TimeoutAction.SILENCE ->
                finish(operation, Finish.Result(""))
            RecognitionPolicy.TimeoutAction.RECOVERABLE_FAILURE ->
                fail(operation, VoiceInputSupport.CAPTURE_TIMEOUT_MESSAGE, recoverable = true)
            RecognitionPolicy.TimeoutAction.PERMISSION_FAILURE ->
                fail(operation, VoiceInputSupport.PERMISSION_MESSAGE)
            RecognitionPolicy.TimeoutAction.MICROPHONE_MUTED_FAILURE ->
                fail(operation, VoiceInputSupport.MICROPHONE_MUTED_MESSAGE)
        }
    }

    private fun recognitionListenerFor(operation: ListenOperation): RecognitionListener =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (isCurrent(operation) && operation.startRequested) {
                    operation.readyForSpeech = true
                }
            }

            override fun onBeginningOfSpeech() {
                if (isCurrent(operation)) operation.speechBegan = true
            }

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
                when (RecognitionPolicy.recognitionErrorAction(error)) {
                    RecognitionPolicy.ErrorAction.SILENCE ->
                        finish(operation, Finish.Result(""))
                    RecognitionPolicy.ErrorAction.RECOVERABLE_FAILURE ->
                        fail(
                            operation,
                            VoiceInputSupport.recognitionErrorMessage(error),
                            recoverable = true,
                        )
                    RecognitionPolicy.ErrorAction.PERMANENT_FAILURE ->
                        fail(operation, VoiceInputSupport.recognitionErrorMessage(error))
                }
            }
        }

    private fun fail(
        operation: ListenOperation,
        message: String,
        recoverable: Boolean = false,
    ) {
        finish(operation, Finish.Error(VoiceFailure(message, recoverable)))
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

    private fun scheduleTimeout(operation: ListenOperation, delayMs: Long, onTimeout: () -> Unit) {
        clearTimeout(operation)
        val runnable = Runnable {
            if (isCurrent(operation)) onTimeout()
        }
        operation.timeout = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun clearTimeout(operation: ListenOperation) {
        operation.timeout?.let { mainHandler.removeCallbacks(it) }
        operation.timeout = null
    }

    private fun throwUnlessMicrophoneAllowed() {
        val failure = gateFailureMessage(microphoneGate())
        if (failure != null) throw VoiceFailure(failure)
    }

    private fun gateFailureMessage(gate: RecognitionPolicy.MicrophoneGate): String? = when (gate) {
        RecognitionPolicy.MicrophoneGate.ALLOWED -> null
        RecognitionPolicy.MicrophoneGate.PERMISSION_DENIED ->
            VoiceInputSupport.PERMISSION_MESSAGE
        RecognitionPolicy.MicrophoneGate.MICROPHONE_MUTED ->
            VoiceInputSupport.MICROPHONE_MUTED_MESSAGE
    }

    private fun microphoneGate(): RecognitionPolicy.MicrophoneGate =
        RecognitionPolicy.microphoneGate(
            hasPermission = MicrophoneAccess.hasRecordAudioPermission(appContext),
            hasAppOp = MicrophoneAccess.hasRecordAudioAppOp(appContext),
            microphoneMuted = MicrophoneAccess.isMicrophoneGloballyMuted(appContext),
        )

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private sealed interface Finish {
        data class Result(val text: String) : Finish
        data class Error(val failure: VoiceFailure) : Finish
        data object Cancelled : Finish
    }

    private class ListenOperation(
        val language: String,
        val automaticMicrophoneMute: Boolean,
        val onEnd: () -> Unit,
        val continuation: CancellableContinuation<String>,
    ) {
        var recognizer: SpeechRecognizer? = null
        var intent: Intent? = null
        var timeout: Runnable? = null
        var readyForSpeech = false
        var speechBegan = false
        var startRequested = false
        var ended = false
        var finished = false
        var supportChecked = false
    }
}
