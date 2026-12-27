package com.smithofbits.voxsmith.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.smithofbits.voxsmith.core.InterruptionListener
import com.smithofbits.voxsmith.core.TurnTiming
import com.smithofbits.voxsmith.core.VoiceFailure
import com.smithofbits.voxsmith.core.VoiceOutput
import com.smithofbits.voxsmith.speech.speechChunks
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
 * Lazily turns prepared cumulative suffix blocks from a streaming reply into bounded chunks,
 * splitting each block before pulling the next one.
 */
internal class SpeechBlockChunker(
    private val maxChars: Int,
    private val nextBlock: suspend () -> String?,
) {
    private var iterator: Iterator<String>? = null

    init {
        require(maxChars > 0) { "maxChars must be positive" }
    }

    suspend fun next(): String? {
        while (true) {
            val current = iterator
            if (current != null && current.hasNext()) {
                val chunk = current.next()
                if (chunk.isNotBlank()) return chunk
                continue
            }
            val block = nextBlock() ?: return null
            iterator = speechChunks(block, maxChars).iterator()
        }
    }
}

/**
 * Offline-only TTS output. The engine is created lazily, configured with a local
 * communication voice, and shut down by close(); a later prepare() creates a fresh engine.
 * Each reply is chunked, synthesized into an anonymous RAM descriptor, and played by an
 * app-owned MediaPlayer so playback stays under Voxsmith's UID and communication attributes.
 */
class AndroidVoiceOutput(
    context: Context,
    private val beforePlayback: suspend () -> Unit = {},
    private val selectedDeviceId: () -> Int? = { null },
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
    private var activeSynthesis: SynthesisOperation? = null
    private var speechQueue: SpeechQueue? = null
    private var interruptionListener: InterruptionListener? = null
    private var interruption: AndroidInterruption? = null
    private var playingChunk: AndroidSpeechChunk? = null
    private var playingPlayback: ReplyPlayback? = null
    private var bluetoothRecoveryUsed = false
    private var bluetoothRecoveryPending = false

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            onCurrentSynthesis(utteranceId) { operation ->
                finishSynthesis(operation)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            onCurrentSynthesis(utteranceId) { operation ->
                finishSynthesis(operation, failure = VoiceFailure("Speech playback failed. Try again."))
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            onCurrentSynthesis(utteranceId) { operation ->
                finishSynthesis(operation, failure = VoiceFailure(ttsErrorMessage(errorCode)))
            }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            onCurrentSynthesis(utteranceId) { operation ->
                finishSynthesis(
                    operation,
                    failure = VoiceFailure("Speech playback was interrupted. Try again."),
                )
            }
        }
    }

    private fun onCurrentSynthesis(utteranceId: String?, block: (SynthesisOperation) -> Unit) {
        onMain {
            activeSynthesis
                ?.takeIf {
                    it.utteranceId == utteranceId &&
                        !it.finished &&
                        it.continuation.isActive
                }
                ?.let(block)
        }
    }

    private fun finishSynthesis(
        operation: SynthesisOperation,
        failure: VoiceFailure? = null,
        cancelEngine: Boolean = false,
        cancelContinuation: Boolean = false,
    ) {
        if (operation.finished) return
        operation.finished = true
        val wasPending = operation.pending
        operation.pending = false
        if (activeSynthesis === operation) activeSynthesis = null
        if (cancelEngine && wasPending) stopEngineQuietly(operation.engine)
        if (!operation.continuation.isActive) return
        when {
            cancelContinuation -> operation.continuation.cancel()
            failure != null -> operation.continuation.resumeWithException(failure)
            else -> operation.continuation.resume(Unit)
        }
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

            speechQueue?.stop()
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
        var pending: String? = text
        speakStream(
            timing = TurnTiming(),
            onBusy = {},
            next = {
                val block = pending
                pending = null
                block
            },
        )
    }

    override suspend fun speakStream(
        timing: TurnTiming,
        onBusy: (Boolean) -> Unit,
        next: suspend () -> String?,
    ) {
        withContext(Dispatchers.Main.immediate) {
            if (!prepared || tts == null) {
                throw VoiceFailure("Speech output isn't ready yet. Try again.")
            }
            runSpeech(timing, onBusy, next)
        }
    }

    private suspend fun runSpeech(
        timing: TurnTiming,
        onBusy: (Boolean) -> Unit,
        next: suspend () -> String?,
    ) {
        val chunker = SpeechBlockChunker(
            minOf(VoicePolicy.MAX_SPEECH_CHUNK_CHARS, TextToSpeech.getMaxSpeechInputLength()),
            next,
        )
        val queue = SpeechQueue { text -> AndroidSpeechChunk(text, timing) }
        try {
            speechQueue?.stop()
            speechQueue = queue
            bluetoothRecoveryUsed = false
            bluetoothRecoveryPending = false
            queue.speak(onBusy) { chunker.next() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw e as? VoiceFailure ?: VoiceFailure("Speech playback failed. Try again.")
        } finally {
            if (speechQueue === queue) speechQueue = null
        }
    }

    override fun stop() {
        onMain {
            speechQueue?.stop()
            playingChunk = null
            playingPlayback = null
            bluetoothRecoveryPending = false
            interruptionListener = null
            closeInterruption(resume = false)
        }
    }

    internal fun recoverBluetoothPlayback(confirm: suspend () -> Unit): Boolean {
        val chunk = playingChunk
        val playback = playingPlayback
        if (chunk == null || playback == null ||
            chunk.activePlaybackForInterruption() !== playback
        ) {
            return false
        }
        val continuation = chunk.activePlayContinuation()
        val recoveryAllowed = !bluetoothRecoveryUsed &&
            continuation != null && continuation.isActive

        fun stillActive(): Boolean =
            playingChunk === chunk && playingPlayback === playback &&
                chunk.activePlaybackForInterruption() === playback &&
                continuation?.let { chunk.matchesActiveContinuation(it) } == true

        val guardedConfirm: suspend () -> Unit = {
            if (!stillActive()) {
                throw CancellationException("Speech playback was canceled.")
            }
            interruption?.finish(playback)
            if (!stillActive()) {
                throw CancellationException("Speech playback was canceled.")
            }
            confirm()
            if (!stillActive()) {
                throw CancellationException("Speech playback was canceled.")
            }
        }
        bluetoothRecoveryPending = true
        bluetoothRecoveryUsed = true
        val handled = playback.recoverBluetoothPlayback(
            allowRecovery = recoveryAllowed,
            confirm = guardedConfirm,
        )
        if (!handled) bluetoothRecoveryPending = false
        return handled
    }

    override fun setInterruption(listener: InterruptionListener?) {
        onMain {
            val next = listener
            if (next == null) {
                if (interruptionListener == null && interruption == null) return@onMain
                interruptionListener = null
                closeInterruption(resume = true)
                return@onMain
            }
            if (next === interruptionListener && interruption != null) return@onMain
            if (next !== interruptionListener) {
                closeInterruption(resume = true)
                interruptionListener = next
            }
            if (bluetoothRecoveryPending) return@onMain
            ensureInterruption()
        }
    }

    private fun ensureInterruption() {
        if (interruption != null) return
        val listener = interruptionListener ?: return
        val created = runCatching {
            AndroidInterruption(
                context = appContext,
                listener = listener,
                createCapture = {
                    CommunicationCapture(appContext, expectedDeviceId = selectedDeviceId())
                },
            )
        }.getOrNull() ?: return
        interruption = created
        val chunk = playingChunk
        val playback = playingPlayback
        if (chunk != null && playback != null &&
            chunk.activePlaybackForInterruption() === playback
        ) {
            runCatching { created.start(playback, chunk.text) }
        }
    }

    private fun closeInterruption(resume: Boolean) {
        val current = interruption
        interruption = null
        if (current != null) runCatching { current.close(resume) }
    }

    private fun onPlaybackStarted(chunk: AndroidSpeechChunk) {
        val playback = chunk.activePlaybackForInterruption() ?: return
        playingChunk = chunk
        playingPlayback = playback
        if (bluetoothRecoveryPending) return
        val monitoring = interruption ?: return
        runCatching { monitoring.start(playback, chunk.text) }
    }

    private fun onPlaybackFinished(chunk: AndroidSpeechChunk, playback: ReplyPlayback) {
        if (playingChunk !== chunk || playingPlayback !== playback) return
        playingChunk = null
        playingPlayback = null
        bluetoothRecoveryPending = false
        val monitoring = interruption ?: return
        runCatching { monitoring.finish(playback) }
    }

    private fun onBluetoothPlaybackRecovered(chunk: AndroidSpeechChunk) {
        val playback = chunk.activePlaybackForInterruption() ?: return
        if (playingChunk !== chunk || playingPlayback !== playback) return
        val continuation = chunk.activePlayContinuation()
        if (continuation == null || !continuation.isActive) return
        if (!bluetoothRecoveryPending) return
        bluetoothRecoveryPending = false
        if (interruptionListener == null) return
        val existing = interruption
        if (existing != null) {
            runCatching { existing.start(playback, chunk.text) }
        } else {
            ensureInterruption()
        }
    }

    override fun close() {
        onMain {
            val init = activeInit
            val initEngine = init?.tts
            val engine = tts
            activeInit = null
            init?.finished = true
            init?.tts = null
            speechQueue?.stop()
            playingChunk = null
            playingPlayback = null
            bluetoothRecoveryPending = false
            interruptionListener = null
            closeInterruption(resume = false)
            activeSynthesis?.let {
                finishSynthesis(it, cancelEngine = true, cancelContinuation = true)
            }
            activeSynthesis = null
            tts = null
            prepared = false

            shutdownEngineQuietly(initEngine)
            stopEngineQuietly(engine)
            shutdownEngineQuietly(engine)

            if (init != null && init.continuation.isActive) {
                init.continuation.resumeWithException(VoiceFailure("Speech output was closed."))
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

    private inner class AndroidSpeechChunk(
        val text: String,
        private val timing: TurnTiming,
    ) : SpeechChunk {
        private val utteranceId = "voxsmith-tts-${utteranceCounter.incrementAndGet()}"
        private var playback: ReplyPlayback? = null
        private var synthesis: SynthesisOperation? = null
        private var playContinuation: CancellableContinuation<Unit>? = null
        private var synthesized = false
        private var released = false

        fun activePlaybackForInterruption(): ReplyPlayback? =
            if (released) null else playback

        fun activePlayContinuation(): CancellableContinuation<Unit>? =
            if (released) null else playContinuation

        fun matchesActiveContinuation(continuation: CancellableContinuation<Unit>): Boolean =
            !released && playContinuation === continuation && continuation.isActive

        override suspend fun synthesize() {
            if (released) throw CancellationException("Speech playback was canceled.")
            if (!prepared) throw VoiceFailure("Speech output isn't ready yet. Try again.")
            val engine = tts ?: throw VoiceFailure("Speech output isn't ready yet. Try again.")
            val checkRoute = beforePlayback
            val reply = ReplyPlayback(
                attributes = communicationAttributes,
                onStarted = {
                    timing.mark(TurnTiming.Point.FIRST_PLAY)
                    onPlaybackStarted(this@AndroidSpeechChunk)
                },
                beforePlayback = {
                    val continuation = playContinuation
                    if (released || continuation == null || !continuation.isActive) {
                        throw CancellationException("Speech playback was canceled.")
                    }
                    checkRoute()
                    if (released || playContinuation !== continuation || !continuation.isActive) {
                        throw CancellationException("Speech playback was canceled.")
                    }
                },
                onBluetoothRecovered = {
                    onBluetoothPlaybackRecovered(this@AndroidSpeechChunk)
                },
            )
            playback = reply
            val sink = reply.openSink()
            if (sink == null) {
                reply.release()
                playback = null
                throw VoiceFailure("Speech playback couldn't start. Try again.")
            }
            try {
                suspendCancellableCoroutine<Unit> { continuation ->
                    if (released) {
                        continuation.resumeWithException(
                            CancellationException("Speech playback was canceled.")
                        )
                        return@suspendCancellableCoroutine
                    }
                    val operation = SynthesisOperation(utteranceId, engine, continuation)
                    synthesis = operation
                    activeSynthesis = operation
                    continuation.invokeOnCancellation {
                        onMain { finishSynthesis(operation, cancelEngine = true) }
                    }
                    if (released || operation.finished || !continuation.isActive) {
                        finishSynthesis(
                            operation,
                            cancelEngine = true,
                            cancelContinuation = true,
                        )
                        return@suspendCancellableCoroutine
                    }
                    val params = Bundle().apply {
                        putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
                    }
                    val result = try {
                        operation.pending = true
                        timing.mark(TurnTiming.Point.FIRST_SYNTH)
                        engine.synthesizeToFile(text, params, sink, utteranceId)
                    } catch (_: Exception) {
                        TextToSpeech.ERROR
                    }
                    if (result != TextToSpeech.SUCCESS) {
                        finishSynthesis(
                            operation,
                            failure = VoiceFailure("Speech playback couldn't start. Try again."),
                            cancelEngine = true,
                        )
                    }
                }
                if (released) throw CancellationException("Speech playback was canceled.")
                synthesized = true
                timing.mark(TurnTiming.Point.FIRST_AUDIO)
            } finally {
                if (synthesis?.finished == true) synthesis = null
            }
        }

        override suspend fun play() {
            if (released) throw CancellationException("Speech playback was canceled.")
            if (!synthesized) {
                throw VoiceFailure("Speech playback couldn't start. Try again.")
            }
            val reply = playback
                ?: throw VoiceFailure("Speech playback couldn't start. Try again.")
            suspendCancellableCoroutine<Unit> { continuation ->
                playContinuation = continuation
                continuation.invokeOnCancellation {
                    onMain {
                        val current = playback
                        if (current != null) {
                            if (playback === current) playback = null
                            current.release()
                            onPlaybackFinished(this@AndroidSpeechChunk, current)
                        }
                        if (playContinuation === continuation) playContinuation = null
                    }
                }
                if (!continuation.isActive) {
                    continuation.cancel()
                    return@suspendCancellableCoroutine
                }
                reply.start(
                    onCompleted = {
                        timing.mark(TurnTiming.Point.LAST_PLAY)
                        onPlaybackFinished(this@AndroidSpeechChunk, reply)
                        if (continuation.isActive) {
                            if (playContinuation === continuation) playContinuation = null
                            continuation.resume(Unit)
                        }
                    },
                    onFailed = { failure ->
                        onPlaybackFinished(this@AndroidSpeechChunk, reply)
                        if (continuation.isActive) {
                            if (playContinuation === continuation) playContinuation = null
                            continuation.resumeWithException(failure)
                        }
                    },
                )
            }
        }

        override fun release() {
            if (released) return
            released = true
            synthesis?.let {
                finishSynthesis(it, cancelEngine = true, cancelContinuation = true)
            }
            synthesis = null
            val continuation = playContinuation
            playContinuation = null
            val reply = playback
            playback = null
            if (continuation != null && continuation.isActive) continuation.cancel()
            if (reply != null) {
                reply.release()
                onPlaybackFinished(this, reply)
            }
        }
    }

    private class InitOperation(
        val continuation: CancellableContinuation<Unit>,
    ) {
        var tts: TextToSpeech? = null
        var initStatus: Int? = null
        var finished = false
    }

    private class SynthesisOperation(
        val utteranceId: String,
        val engine: TextToSpeech,
        val continuation: CancellableContinuation<Unit>,
    ) {
        var finished = false
        var pending = false
    }

    private companion object {
        val utteranceCounter = AtomicLong(0)
    }
}
