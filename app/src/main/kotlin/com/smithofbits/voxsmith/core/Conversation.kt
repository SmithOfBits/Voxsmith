package com.smithofbits.voxsmith.core

import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Main-confined call orchestrator. Every public action must be called on the main thread, and
 * [scope] must dispatch on that same thread. Speech/audio callbacks are marshaled onto [scope].
 * [state] is the single source of UI-visible conversation state.
 */
class Conversation(
    private val scope: CoroutineScope,
    private val remote: RemoteSession,
    private val input: VoiceInput,
    private val output: VoiceOutput,
    private val audio: CallAudio,
    private val prepareSpeech: suspend (String) -> String,
) {
    private val _state = MutableStateFlow(CallState())
    val state: StateFlow<CallState> = _state.asStateFlow()
    private var current: Session? = null
    private var sequence = 0L

    fun start(sessionId: String, language: String, rate: Float, hasMic: Boolean) {
        if (current != null) return
        if (!hasMic) { _state.value = CallState(phase = Phase.Error, error = MICROPHONE_REQUIRED); return }
        val session = Session(sessionId, language, rate, scope.coroutineContext)
        current = session
        _state.value = CallState(phase = Phase.Connecting, active = true)
        session.sessionScope.launch { runSession(session) }
    }

    fun end() {
        val session = current
        if (session == null) {
            if (_state.value.phase == Phase.Error) _state.value = CallState()
            return
        }
        current = null
        _state.value = CallState(phase = Phase.Ending)
        cleanup(session)
        scope.launch { yield(); if (current == null && _state.value.phase == Phase.Ending) _state.value = CallState() }
    }

    fun toggleMute() {
        val session = current ?: return
        val snapshot = _state.value
        if (!snapshot.active) return
        if (snapshot.muted) {
            val phase = if (snapshot.phase == Phase.Muted) Phase.Waiting else snapshot.phase
            _state.value = snapshot.copy(muted = false, phase = phase, error = null)
            session.unmuteSignal?.complete(Unit)
        } else {
            val phase = if (snapshot.phase == Phase.Speaking) Phase.Speaking else Phase.Muted
            _state.value = snapshot.copy(muted = true, phase = phase)
            if (session.captureSignal != null) { cancelCapture(session); safely { input.stop() } }
        }
    }

    fun stopSpeaking() {
        val session = current ?: return
        val snapshot = _state.value
        if (!snapshot.active || snapshot.phase != Phase.Speaking) return
        session.speakJob?.cancel()
        session.speakJob = null
        safely { output.stop() }
        session.speakSignal?.complete(null)
        _state.value = snapshot.copy(phase = if (snapshot.muted) Phase.Muted else Phase.Waiting, error = null)
    }

    fun reply(request: Request, answer: String) {
        val session = current ?: return
        val snapshot = _state.value
        if (!snapshot.active || snapshot.request != request || snapshot.replying || session.replyId != 0L) return
        val accepted = validateAnswer(request, answer) ?: return
        val replyId = nextId()
        session.replyId = replyId
        _state.value = snapshot.copy(replying = true, error = null)
        session.replyJob = session.sessionScope.launch {
            val isCurrent = { current === session && session.replyId == replyId }
            val failure = try {
                remote.reply(session.sessionId, request, accepted)
                null
            } catch (e: CancellationException) {
                e.takeIf { isCurrent() }
            } catch (t: Throwable) {
                t.takeIf { isCurrent() }
            }
            if (isCurrent()) {
                session.replyId = 0
                session.replyJob = null
                updateState { state ->
                    if (failure == null) waiting(state)
                    else state.copy(replying = false, error = safeMessage(failure, REPLY_ERROR))
                }
            }
        }
    }

    private suspend fun runSession(session: Session) {
        try {
            session.acquired = true
            try {
                audio.acquire { scope.launch { if (current === session) finishError(session, "Audio focus was lost.") } }
            } catch (t: Throwable) {
                session.acquired = false
                throw t
            }
            ensureCurrent(session)
            remote.check(session.sessionId)
            ensureCurrent(session)
            output.prepare(session.language, session.rate)
            ensureCurrent(session)
            session.ready = true
            runCallLoop(session)
        } catch (e: CallFailure) {
            finishError(session, e.message.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            finishError(session, safeMessage(t, if (session.ready) "Something went wrong. Try again." else "Couldn't start the call."))
        } finally {
            cleanup(session)
            if (current === session) { current = null; _state.value = CallState() }
        }
    }

    private suspend fun runCallLoop(session: Session) {
        var attempts = 0
        while (current === session) {
            ensureCurrent(session)
            if (_state.value.muted) {
                awaitUnmute(session)
                attempts = 0
                continue
            }
            when (val outcome = capture(session)) {
                CaptureOutcome.Interrupted -> Unit
                is CaptureOutcome.Failed -> {
                    if (outcome.cause is VoiceFailure) throw CallFailure(safeMessage(outcome.cause, "Voice input failed. Try again."))
                    attempts++
                    if (attempts >= MAX_INPUT_ATTEMPTS) throw CallFailure("Couldn't hear you. Check your microphone and try again.")
                    pace(attempts)
                }
                is CaptureOutcome.Heard -> {
                    val text = outcome.text.trim()
                    if (text.isNotEmpty()) {
                        attempts = 0
                        runTurn(session, text)
                    } else {
                        attempts++
                        if (attempts >= MAX_INPUT_ATTEMPTS) {
                            attempts = 0
                            _state.value = _state.value.copy(muted = true, phase = Phase.Muted, error = NO_SPEECH_HINT)
                        } else pace(attempts)
                    }
                }
            }
        }
    }

    private suspend fun capture(session: Session): CaptureOutcome {
        val captureId = nextId()
        session.captureId = captureId
        val signal = CompletableDeferred<CaptureOutcome>()
        session.captureSignal = signal
        val job = session.sessionScope.launch {
            updateState { it.copy(phase = Phase.Listening, error = null) }
            val outcome = if (session.captureId != captureId || _state.value.muted) {
                CaptureOutcome.Interrupted
            } else {
                try {
                    CaptureOutcome.Heard(input.listen(session.language) {
                        scope.launch { onInputEnd(session, captureId) }
                    })
                } catch (e: CancellationException) {
                    if (currentCoroutineContext().isActive) CaptureOutcome.Failed(e) else CaptureOutcome.Interrupted
                } catch (t: Throwable) {
                    CaptureOutcome.Failed(t)
                }
            }
            signal.complete(outcome)
        }
        session.captureJob = job
        val outcome = signal.await()
        if (session.captureSignal === signal) session.captureSignal = null
        if (session.captureJob === job) session.captureJob = null
        val stale = session.captureId != captureId || _state.value.muted
        if (session.captureId == captureId) session.captureId = 0
        if (stale) return CaptureOutcome.Interrupted
        ensureCurrent(session)
        return outcome
    }

    private fun cancelCapture(session: Session) {
        session.captureId = 0
        session.captureJob?.cancel()
        session.captureJob = null
        session.captureSignal?.complete(CaptureOutcome.Interrupted)
        session.captureSignal = null
    }

    private fun onInputEnd(session: Session, captureId: Long) {
        if (current !== session || session.captureId != captureId) return
        val snapshot = _state.value
        if (snapshot.active && !snapshot.muted && snapshot.phase == Phase.Listening) _state.value = snapshot.copy(phase = Phase.Transcribing)
    }

    private suspend fun awaitUnmute(session: Session) {
        val signal = CompletableDeferred<Unit>()
        session.unmuteSignal = signal
        try { if (_state.value.muted) signal.await() }
        finally { if (session.unmuteSignal === signal) session.unmuteSignal = null }
    }

    private suspend fun pace(attempt: Int) {
        updateState { it.copy(phase = if (it.muted) Phase.Muted else Phase.Waiting, error = null) }
        delay(RETRY_BASE_DELAY_MS * attempt)
    }

    private suspend fun runTurn(session: Session, text: String) {
        ensureCurrent(session)
        val promptId = "msg_${UUID.randomUUID()}"
        updateState {
            it.copy(phase = Phase.Transcribing, error = null, request = null, replying = false,
                transcript = bounded(it.transcript + Line(user = true, text = text)))
        }
        val finished = try {
            remote.turn(session.sessionId, promptId, text).first { update ->
                ensureCurrent(session)
                if (update is TurnUpdate.Finished) true else { handleTurnUpdate(session, update); false }
            } as TurnUpdate.Finished
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchElementException) {
            throw CallFailure("The turn ended without a response.")
        } catch (t: Throwable) {
            throw CallFailure(safeMessage(t, "Connection lost. Try again."))
        }
        ensureCurrent(session)
        clearPendingReply(session)
        val reply = finished.text
        updateState {
            it.copy(
                transcript = if (reply.isNotBlank()) bounded(it.transcript + Line(user = false, text = reply)) else it.transcript,
                phase = Phase.Speaking, request = null, replying = false, error = null,
            )
        }
        speak(session, reply)
    }

    private fun handleTurnUpdate(session: Session, update: TurnUpdate) {
        if (update is TurnUpdate.Finished) return
        clearPendingReply(session)
        when (update) {
            is TurnUpdate.Attention -> updateState { waiting(it).copy(request = update.request) }
            TurnUpdate.Waiting -> updateState { waiting(it) }
            TurnUpdate.Reconnecting -> updateState { waiting(it, Phase.Reconnecting) }
            is TurnUpdate.Finished -> Unit
        }
    }

    private fun clearPendingReply(session: Session) {
        session.replyId = 0
        session.replyJob?.cancel()
        session.replyJob = null
    }

    private suspend fun speak(session: Session, text: String) {
        val signal = CompletableDeferred<Throwable?>()
        session.speakSignal = signal
        val job = session.sessionScope.launch {
            val failure = try {
                val speech = prepareSpeech(text)
                currentCoroutineContext().ensureActive()
                if (speech.isNotBlank()) output.speak(speech)
                null
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive) e else null
            } catch (t: Throwable) {
                t
            }
            signal.complete(failure)
        }
        session.speakJob = job
        val failure = signal.await()
        if (session.speakSignal === signal) session.speakSignal = null
        if (session.speakJob === job) session.speakJob = null
        if (failure != null) throw CallFailure(safeMessage(failure, "Couldn't play the response."))
        updateState { it.copy(phase = if (it.muted) Phase.Muted else Phase.Waiting) }
        delay(ACOUSTIC_SETTLE_MS)
    }

    private fun finishError(session: Session, message: String) {
        if (current !== session) return
        current = null
        cleanup(session)
        _state.value = CallState(phase = Phase.Error, error = message.ifBlank { "Something went wrong. Try again." }, active = false)
    }

    private fun cleanup(session: Session) {
        if (session.cleaned) return
        session.cleaned = true
        session.captureId = 0
        session.replyId = 0
        session.job.cancel()
        safely { input.stop() }
        safely { output.stop() }
        safely { output.close() }
        if (session.acquired) { session.acquired = false; safely { audio.release() } }
    }

    private fun ensureCurrent(session: Session) {
        if (current !== session || !session.job.isActive) throw CancellationException("Call ended")
    }

    private fun updateState(transform: (CallState) -> CallState) {
        _state.update { if (it.active) transform(it) else it }
    }

    private fun waiting(state: CallState, phase: Phase = if (state.muted) Phase.Muted else Phase.Waiting) =
        state.copy(phase = phase, request = null, replying = false, error = null)

    private fun nextId(): Long = ++sequence

    private fun validateAnswer(request: Request, answer: String): String? = when (request.kind) {
        RequestKind.PERMISSION -> answer.takeIf { it == "once" || it == "reject" }
        RequestKind.QUESTION -> when {
            request.options.containsKey(answer) -> answer
            request.custom && answer.isNotBlank() -> answer
            else -> null
        }
        RequestKind.EXTERNAL -> null
    }

    private fun safeMessage(cause: Throwable?, fallback: String): String {
        val message = (cause as? VoiceFailure)?.message
        return if (!message.isNullOrBlank()) message else fallback
    }

    private fun bounded(lines: List<Line>): List<Line> =
        if (lines.size > MAX_TRANSCRIPT_LINES) lines.takeLast(MAX_TRANSCRIPT_LINES) else lines

    private fun safely(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }

    private class Session(val sessionId: String, val language: String, val rate: Float, parent: CoroutineContext) {
        val job = SupervisorJob(parent[Job])
        val sessionScope = CoroutineScope(parent + job)
        var acquired = false
        var cleaned = false
        var ready = false
        var captureId = 0L
        var captureJob: Job? = null
        var captureSignal: CompletableDeferred<CaptureOutcome>? = null
        var speakJob: Job? = null
        var speakSignal: CompletableDeferred<Throwable?>? = null
        var replyId = 0L
        var replyJob: Job? = null
        var unmuteSignal: CompletableDeferred<Unit>? = null
    }

    private sealed interface CaptureOutcome {
        data class Heard(val text: String) : CaptureOutcome
        data class Failed(val cause: Throwable) : CaptureOutcome
        data object Interrupted : CaptureOutcome
    }

    private class CallFailure(message: String) : Exception(message)

    companion object {
        internal const val MAX_INPUT_ATTEMPTS = 3
        internal const val RETRY_BASE_DELAY_MS = 500L
        internal const val ACOUSTIC_SETTLE_MS = 250L
        internal const val MAX_TRANSCRIPT_LINES = 100
        internal const val MICROPHONE_REQUIRED =
            "Microphone permission is required for voice calls. Allow microphone access in Settings and try again."
        internal const val NO_SPEECH_HINT = "No speech detected. Unmute to try again."
        private const val REPLY_ERROR = "Couldn't send your reply. Try again."
    }
}
