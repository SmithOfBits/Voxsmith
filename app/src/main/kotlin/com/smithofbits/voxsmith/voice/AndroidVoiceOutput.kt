package com.smithofbits.voxsmith.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.smithofbits.voxsmith.core.VoiceFailure
import com.smithofbits.voxsmith.core.VoiceOutput
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Offline-only TTS output. The engine is created lazily, configured with a local
 * communication voice, and shut down by close(); a later prepare() creates a fresh engine.
 * Each reply is synthesized into an anonymous RAM descriptor and played by an app-owned
 * MediaPlayer so playback stays under Voxsmith's UID and communication audio attributes.
 */
class AndroidVoiceOutput(
    context: Context,
    private val beforePlayback: () -> Unit = {},
) : VoiceOutput {
    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val communicationAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private var tts: TextToSpeech? = null
    private var prepared = false
    private var activeInit: InitOperation? = null
    private var activeSpeak: SpeakOperation? = null

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            onCurrentUtterance(utteranceId) { operation ->
                onSynthesisDone(operation)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            onCurrentUtterance(utteranceId) { operation ->
                failSynthesis(operation, VoiceFailure("Speech playback failed. Try again."))
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            onCurrentUtterance(utteranceId) { operation ->
                failSynthesis(operation, VoiceFailure(ttsErrorMessage(errorCode)))
            }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            onCurrentUtterance(utteranceId) { operation ->
                failSynthesis(
                    operation,
                    VoiceFailure("Speech playback was interrupted. Try again.")
                )
            }
        }
    }

    private fun onCurrentUtterance(utteranceId: String?, block: (SpeakOperation) -> Unit) {
        onMain {
            activeSpeak
                ?.takeIf {
                    it.utteranceId == utteranceId &&
                        it.synthesisPending &&
                        !it.finished &&
                        it.continuation.isActive
                }
                ?.let(block)
        }
    }

    private fun onSynthesisDone(operation: SpeakOperation) {
        operation.synthesisPending = false
        operation.playback.start(
            onCompleted = {
                if (activeSpeak === operation && !operation.finished) {
                    finishSpeak(operation)
                }
            },
            onFailed = { failure ->
                if (activeSpeak === operation && !operation.finished) {
                    finishSpeak(operation, failure)
                }
            },
        )
    }

    private fun failSynthesis(operation: SpeakOperation, failure: VoiceFailure) {
        operation.synthesisPending = false
        finishSpeak(operation, failure)
    }

    override suspend fun prepare(language: String, rate: Float) {
        withContext(Dispatchers.Main.immediate) {
            val canonical = VoicePolicy.supportedLanguage(language)
                ?: throw VoiceFailure(
                    "Speech output supports English (US), English (UK), and Greek."
                )
            if (!VoicePolicy.isSupportedRate(rate)) {
                throw VoiceFailure(
                    "Speech speed must be between ${VoicePolicy.MIN_RATE} and ${VoicePolicy.MAX_RATE}."
                )
            }

            activeSpeak?.let { finishSpeak(it, cancelSynthesis = true) }
            if (tts == null) ensureEngine()
            val engine = tts ?: throw VoiceFailure(
                "Text-to-speech isn't available on this device. Install a speech engine in Settings and try again."
            )
            val voice = selectOfflineVoice(engine, canonical)
            if (voice == null) {
                shutdownEngine()
                throw VoiceFailure(
                    "No offline text-to-speech voice is installed for " +
                        "${VoicePolicy.displayName(canonical)}. Download one in Settings and try again."
                )
            }

            try {
                requireSuccess(
                    engine.setAudioAttributes(communicationAttributes),
                    "Speech output couldn't be configured. Try again."
                )
                requireSuccess(
                    engine.setVoice(voice),
                    "Speech output couldn't use the selected voice. Try again."
                )
                requireSuccess(
                    engine.setSpeechRate(rate),
                    "Speech output couldn't set the speech speed. Try again."
                )
                requireSuccess(
                    engine.setOnUtteranceProgressListener(progressListener),
                    "Speech output couldn't be configured. Try again."
                )
            } catch (e: Exception) {
                shutdownEngine()
                val failure = e as? VoiceFailure
                    ?: VoiceFailure("Speech output couldn't be configured. Try again.")
                throw failure
            }
            prepared = true
        }
    }

    override suspend fun speak(text: String) {
        withContext(Dispatchers.Main.immediate) {
            if (!prepared || tts == null) {
                throw VoiceFailure("Speech output isn't ready yet. Try again.")
            }
            if (text.isBlank()) return@withContext
            if (text.length > TextToSpeech.getMaxSpeechInputLength()) {
                throw VoiceFailure("This message is too long to read aloud.")
            }

            activeSpeak?.let { finishSpeak(it, cancelSynthesis = true) }
            val engine = tts
            if (!prepared || engine == null) {
                throw VoiceFailure("Speech output isn't ready yet. Try again.")
            }

            awaitReply(engine, text)
        }
    }

    override fun stop() {
        onMain {
            activeSpeak?.let { finishSpeak(it, cancelSynthesis = true) }
        }
    }

    override fun close() {
        onMain {
            val init = activeInit
            val speak = activeSpeak
            activeInit = null
            activeSpeak = null
            init?.finished = true
            if (speak != null) {
                speak.finished = true
                speak.synthesisPending = false
                speak.playback.release()
            }

            val initEngine = init?.tts
            init?.tts = null
            val engine = tts
            tts = null
            prepared = false

            shutdownEngineQuietly(initEngine)
            stopEngineQuietly(engine)
            shutdownEngineQuietly(engine)

            if (init != null && init.continuation.isActive) {
                init.continuation.resumeWithException(VoiceFailure("Speech output was closed."))
            }
            if (speak != null && speak.continuation.isActive) {
                speak.continuation.resume(Unit)
            }
        }
    }

    private fun selectOfflineVoice(engine: TextToSpeech, language: String): Voice? {
        val voices: Set<Voice> = try {
            engine.voices ?: emptySet()
        } catch (e: Exception) {
            emptySet()
        }
        return voices
            .filter { candidate ->
                !candidate.isNetworkConnectionRequired &&
                    candidate.features
                        ?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true &&
                    VoicePolicy.voiceMatchesLanguage(
                        candidate.locale.language,
                        candidate.locale.country,
                        language
                    )
            }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { it.latency }
                    .thenBy { it.name }
            )
            .firstOrNull()
    }

    private suspend fun ensureEngine() {
        if (tts != null) return
        activeInit?.let {
            abortInit(it, VoiceFailure("Speech output was restarted. Try again."))
        }
        val completed = withTimeoutOrNull(VoicePolicy.INIT_TIMEOUT_MS) { awaitEngineInit() }
        if (completed == null) {
            throw VoiceFailure(
                "Text-to-speech didn't start. Check that a speech engine is installed in Settings and try again."
            )
        }
    }

    private suspend fun awaitEngineInit() {
        suspendCancellableCoroutine<Unit> { continuation ->
            val operation = InitOperation(continuation)
            activeInit = operation
            continuation.invokeOnCancellation {
                onMain { abortInit(operation) }
            }
            if (operation.finished || !continuation.isActive) {
                abortInit(operation)
                return@suspendCancellableCoroutine
            }

            val created: TextToSpeech = try {
                TextToSpeech(appContext) { status ->
                    onMain { handleInitStatus(operation, status) }
                }
            } catch (e: Exception) {
                abortInit(
                    operation,
                    VoiceFailure(
                        "Text-to-speech couldn't start. Install a speech engine in Settings and try again."
                    )
                )
                return@suspendCancellableCoroutine
            }
            operation.tts = created
            if (operation.finished || !continuation.isActive) {
                abortInit(operation)
                return@suspendCancellableCoroutine
            }
            operation.initStatus?.let { completeInit(operation, it) }
        }
    }

    private fun handleInitStatus(operation: InitOperation, status: Int) {
        if (operation.finished || activeInit !== operation) return
        operation.initStatus = status
        completeInit(operation, status)
    }

    private fun completeInit(operation: InitOperation, status: Int) {
        if (operation.finished || activeInit !== operation) return
        val engine = operation.tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            abortInit(
                operation,
                VoiceFailure(
                    "Text-to-speech engine couldn't start. Install or enable a speech engine in Settings and try again."
                )
            )
            return
        }
        operation.finished = true
        activeInit = null
        operation.tts = null
        if (!operation.continuation.isActive) {
            shutdownEngineQuietly(engine)
            return
        }
        tts = engine
        prepared = false
        if (operation.continuation.isActive) {
            operation.continuation.resume(Unit)
        }
    }

    private fun abortInit(operation: InitOperation, failure: VoiceFailure? = null) {
        if (operation.finished) return
        operation.finished = true
        if (activeInit === operation) activeInit = null
        val engine = operation.tts
        operation.tts = null
        shutdownEngineQuietly(engine)
        if (failure != null && operation.continuation.isActive) {
            operation.continuation.resumeWithException(failure)
        }
    }

    private suspend fun awaitReply(engine: TextToSpeech, text: String) {
        var operation: SpeakOperation? = null
        val completed = withTimeoutOrNull(VoicePolicy.speakTimeoutMs(text.length)) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val utteranceId = "voxsmith-tts-${utteranceCounter.incrementAndGet()}"
                val checkRoute = beforePlayback
                val playback = ReplyPlayback(
                    attributes = communicationAttributes,
                    beforePlayback = {
                        if (!continuation.isActive) {
                            throw CancellationException("Speech playback was canceled.")
                        }
                        checkRoute()
                        if (!continuation.isActive) {
                            throw CancellationException("Speech playback was canceled.")
                        }
                    },
                )
                val current = SpeakOperation(utteranceId, continuation, playback)
                operation = current
                activeSpeak = current
                continuation.invokeOnCancellation {
                    onMain { finishSpeak(current, cancelSynthesis = true) }
                }
                if (current.finished || !continuation.isActive) {
                    finishSpeak(current, cancelSynthesis = true)
                    return@suspendCancellableCoroutine
                }

                val sink = playback.openSink()
                if (sink == null) {
                    finishSpeak(
                        current,
                        VoiceFailure("Speech playback couldn't start. Try again."),
                    )
                    return@suspendCancellableCoroutine
                }

                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
                }
                val result = try {
                    current.synthesisPending = true
                    engine.synthesizeToFile(text, params, sink, utteranceId)
                } catch (_: Exception) {
                    TextToSpeech.ERROR
                }
                if (result != TextToSpeech.SUCCESS) {
                    finishSpeak(
                        current,
                        VoiceFailure("Speech playback couldn't start. Try again."),
                        cancelSynthesis = true,
                    )
                }
            }
        }
        if (completed == null) {
            operation?.let { finishSpeak(it, cancelSynthesis = true) }
            throw VoiceFailure("Speech playback timed out. Try again.")
        }
    }

    private fun finishSpeak(
        operation: SpeakOperation,
        failure: VoiceFailure? = null,
        cancelSynthesis: Boolean = false,
    ) {
        if (operation.finished) return
        operation.finished = true
        if (activeSpeak === operation) activeSpeak = null
        val synthesisPending = operation.synthesisPending
        operation.synthesisPending = false
        if (cancelSynthesis && synthesisPending) stopEngineQuietly(tts)
        operation.playback.release()
        if (!operation.continuation.isActive) return
        if (failure != null) {
            operation.continuation.resumeWithException(failure)
        } else {
            operation.continuation.resume(Unit)
        }
    }

    private fun shutdownEngine() {
        val engine = tts
        tts = null
        prepared = false
        stopEngineQuietly(engine)
        shutdownEngineQuietly(engine)
    }

    private fun requireSuccess(result: Int, message: String) {
        if (result != TextToSpeech.SUCCESS) throw VoiceFailure(message)
    }

    private fun stopEngineQuietly(engine: TextToSpeech?) {
        if (engine == null) return
        runCatching { engine.stop() }
    }

    private fun shutdownEngineQuietly(engine: TextToSpeech?) {
        if (engine == null) return
        runCatching { engine.shutdown() }
    }

    private fun ttsErrorMessage(errorCode: Int): String = when (errorCode) {
        TextToSpeech.ERROR_NOT_INSTALLED_YET ->
            "The speech voice isn't fully downloaded. Download it in Settings and try again."
        TextToSpeech.ERROR_NETWORK,
        TextToSpeech.ERROR_NETWORK_TIMEOUT ->
            "Offline speech playback failed. Try again."
        TextToSpeech.ERROR_OUTPUT ->
            "Speech playback couldn't use the audio output. Try again."
        TextToSpeech.ERROR_SERVICE ->
            "The text-to-speech service stopped. Try again."
        else ->
            "Speech playback failed. Try again."
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class InitOperation(
        val continuation: CancellableContinuation<Unit>,
    ) {
        var tts: TextToSpeech? = null
        var initStatus: Int? = null
        var finished = false
    }

    private class SpeakOperation(
        val utteranceId: String,
        val continuation: CancellableContinuation<Unit>,
        val playback: ReplyPlayback,
    ) {
        var finished = false
        var synthesisPending = false
    }

    private companion object {
        val utteranceCounter = AtomicLong(0)
    }
}
