package com.smithofbits.voxsmith.core

import com.smithofbits.voxsmith.speech.stableSpeechPrefix
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private val previewDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val prepareSpeech: suspend (String) -> String,
) {
    private val _state = MutableStateFlow(CallState())
    val state: StateFlow<CallState> = _state.asStateFlow()
    internal var lastTiming: TurnTiming? = null
    private var lastTimingOwner: Session? = null
    private var current: Session? = null
    private var sequence = 0L

    fun start(
        sessionId: String,
        language: String,
        rate: Float,
        hasMic: Boolean,
        streaming: Boolean = false,
        naturalInterruption: Boolean = false,
        automaticMicrophoneMute: Boolean = true,
        callSoundEffects: Boolean = true,
    ) {
        if (current != null) return
        if (!hasMic) {
            _state.value = CallState(phase = Phase.Error, error = MICROPHONE_REQUIRED)
            return
        }
        lastTiming = null
        lastTimingOwner = null
        val session = Session(
            sessionId,
            language,
            rate,
            streaming,
            naturalInterruption,
            automaticMicrophoneMute,
            scope.coroutineContext,
        )
        current = session
        _state.value = CallState(
            phase = Phase.Connecting,
            active = true,
            interruption = InterruptionDiagnostics(enabled = naturalInterruption),
            audioPaused = false,
            microphone = MicrophoneDiagnostics(
                automaticMicrophoneMute = automaticMicrophoneMute,
                callSoundEffects = callSoundEffects,
                lastTransition = MicrophoneReason.CALL_START,
            ),
        )
        session.sessionScope.launch { runSession(session) }
    }

    fun resumeAudio() {
        val session = current ?: return
        val snapshot = _state.value
        if (!snapshot.active || !session.audioPaused || session.cleaned || session.resumingAudio) return
        session.resumingAudio = true
        session.resumeInterrupted = false
        val previousRoute = session.resumeRoute
        try {
            acquireAudio(session)
            session.acquired = true
            if (session.resumeInterrupted) {
                abortResume(session)
                return
            }
            if (previousRoute != null) {
                val selected = try {
                    audio.select(previousRoute)
                } catch (_: Throwable) {
                    false
                }
                if (!selected || session.resumeInterrupted) {
                    session.acquired = false
                    safely { audio.release() }
                    failResume(session, AUDIO_ROUTE_RESUME_ERROR)
                    return
                }
            }
            if (current !== session || session.cleaned || !_state.value.active) {
                if (session.acquired) {
                    session.acquired = false
                    safely { audio.release() }
                }
                session.resumingAudio = false
                return
            }
            session.audioPaused = false
            session.resumeRoute = null
            session.resumingAudio = false
            session.resumeInterrupted = false
            _state.update { state ->
                if (!state.active) state else state.copy(
                    phase = if (state.muted) Phase.Muted else Phase.Waiting,
                    audioPaused = false,
                    error = null,
                    canStopSpeaking = false,
                    microphone = state.microphone.copy(
                        lastTransition = MicrophoneReason.AUDIO_RESUMED,
                    ),
                )
            }
            clearRetryCounters(session)
            val signal = session.resumeSignal
            session.resumeSignal = null
            signal?.complete(Unit)
        } catch (e: VoiceFailure) {
            if (session.acquired) {
                session.acquired = false
                safely { audio.release() }
            }
            failResume(session, e.message ?: AUDIO_RESUME_ERROR)
        } catch (t: Throwable) {
            if (session.acquired) {
                session.acquired = false
                safely { audio.release() }
            }
            failResume(session, safeMessage(t, AUDIO_RESUME_ERROR))
        }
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
            _state.value = snapshot.copy(
                muted = false,
                phase = phase,
                error = if (snapshot.audioPaused) snapshot.error else null,
                muteRevision = snapshot.muteRevision + 1,
                microphone = snapshot.microphone.copy(
                    lastTransition = MicrophoneReason.USER_UNMUTED,
                ),
            )
            if (session.naturalInterruption) {
                session.muteVersion += 1
                restoreInterruptionAfterUnmute(session)
            }
            clearRetryCounters(session)
            session.unmuteSignal?.complete(Unit)
        } else {
            val phase = if (snapshot.phase == Phase.Speaking) Phase.Speaking else Phase.Muted
            _state.value = snapshot.copy(
                muted = true,
                phase = phase,
                muteRevision = snapshot.muteRevision + 1,
                microphone = snapshot.microphone.copy(
                    lastTransition = MicrophoneReason.USER_MUTED,
                ),
            )
            if (session.naturalInterruption) {
                session.muteVersion += 1
                suspendInterruptionForMute(session)
            }
            clearRetryCounters(session)
            if (session.captureSignal != null) { cancelCapture(session); safely { input.stop() } }
        }
    }

    fun stopSpeaking() {
        val session = current ?: return
        val snapshot = _state.value
        val turn = session.turn
        if (!snapshot.active || !snapshot.canStopSpeaking || turn == null || !isCurrentTurn(session, turn)) return
        turn.timing.fallback(PlaybackReason.STOPPED)
        stopLocalSpeech(turn)
        updateTurn(turn) {
            it.copy(
                phase = if (it.muted) Phase.Muted else Phase.Waiting,
                error = null,
            ).withMicrophoneReason(MicrophoneReason.PROCESSING)
        }
        maybeCompleteTurn(turn)
    }

    fun reply(request: Request, answer: String) {
        val session = current ?: return
        val snapshot = _state.value
        if (!snapshot.active || snapshot.audioPaused || snapshot.request != request || snapshot.replying || session.replyId != 0L) return
        val accepted = validateAnswer(request, answer) ?: return
        val readinessPrompt = if (session.turn == null) session.queuedPrompt else null
        val replyId = nextId()
        session.replyId = replyId
        if (readinessPrompt != null) readinessPrompt.replyGeneration += 1
        updateState { it.copy(replying = true, error = null) }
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
                val turn = session.turn?.takeIf { !it.closed }
                val waitingPrompt = readinessPrompt?.takeIf {
                    turn == null && session.queuedPrompt === it
                }
                if (failure == null) {
                    when {
                        turn != null -> {
                            if (turn.remoteMode == RemoteMode.ATTENTION) turn.remoteMode = RemoteMode.WAITING
                            updateTurn(turn) { waiting(it) }
                        }
                        waitingPrompt != null -> finishQueuedReply(waitingPrompt, request)
                        else -> updateState { waiting(it).copy(canStopSpeaking = false) }
                    }
                } else {
                    val message = safeMessage(failure, REPLY_ERROR)
                    when {
                        turn != null -> updateTurn(turn) { it.copy(replying = false, error = message) }
                        waitingPrompt != null -> failQueuedReply(waitingPrompt, message)
                        else -> updateState { it.copy(replying = false, error = message) }
                    }
                }
            }
        }
    }

    private fun finishQueuedReply(prompt: QueuedPrompt, request: Request) {
        val preserveLatest = prompt.waitingReported && prompt.waitingRequest != request
        val latest = if (preserveLatest) prompt.waitingRequest else null
        if (!preserveLatest) {
            prompt.waitingReported = true
            prompt.waitingRequest = null
        }
        updateState { state ->
            state.copy(
                phase = if (state.muted) Phase.Muted else Phase.Waiting,
                request = latest,
                replying = false,
                error = null,
                canStopSpeaking = false,
            )
        }
    }

    private fun failQueuedReply(prompt: QueuedPrompt, message: String) {
        val latest = if (prompt.waitingReported) prompt.waitingRequest else _state.value.request
        updateState { state ->
            state.copy(
                phase = if (state.muted) Phase.Muted else Phase.Waiting,
                request = latest,
                replying = false,
                error = message,
                canStopSpeaking = false,
            )
        }
    }

    private suspend fun runSession(session: Session) {
        try {
            session.acquired = true
            try {
                acquireAudio(session)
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
            finishError(session, e.message.orEmpty(), e.recognitionFailure, e.recoverable)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            finishError(session, safeMessage(t, if (session.ready) "Something went wrong. Try again." else "Couldn't start the call."))
        } finally {
            cleanup(session)
            if (current === session) { current = null; _state.value = CallState() }
        }
    }

    private fun acquireAudio(session: Session) {
        val generation = ++session.audioGeneration
        audio.acquireWithPause(
            onLost = {
                scope.launch {
                    if (current === session && session.audioGeneration == generation) {
                        finishError(session, "Audio focus was lost.")
                    }
                }
            },
            onPause = {
                val route = audio.selected.value
                scope.launch {
                    if (current === session && session.audioGeneration == generation) {
                        onAudioPaused(session, route)
                    }
                }
            },
        )
    }

    private fun onAudioPaused(session: Session, route: Int?) {
        if (current !== session || session.cleaned) return
        if (session.resumingAudio) {
            session.resumeInterrupted = true
            return
        }
        val snapshot = _state.value
        if (!snapshot.active || session.audioPaused || snapshot.phase == Phase.Ending) return
        session.audioPaused = true
        session.audioGeneration += 1
        session.resumeRoute = route
        cancelCapture(session)
        safely { input.stop() }
        session.readinessJob?.let { job ->
            session.readinessCancelledForPause = true
            job.cancel()
        }
        session.readinessJob = null
        val turn = session.turn
        if (turn != null && !turn.closed) {
            if (!turn.speechAborted) turn.timing.fallback(PlaybackReason.STOPPED)
            stopLocalSpeech(turn)
            maybeCompleteTurn(turn)
        } else {
            detachInterruption(session, InterruptionStage.IDLE)
        }
        if (session.acquired) {
            session.acquired = false
            safely { audio.release() }
        }
        updateState { state ->
            if (!state.active) state else state.copy(
                phase = if (state.muted) Phase.Muted else Phase.Waiting,
                audioPaused = true,
                canStopSpeaking = false,
                microphone = state.microphone.copy(
                    lastTransition = MicrophoneReason.AUDIO_PAUSED,
                ),
            )
        }
        clearRetryCounters(session)
    }

    private fun abortResume(session: Session) {
        if (session.acquired) {
            session.acquired = false
            safely { audio.release() }
        }
        session.resumingAudio = false
        session.resumeInterrupted = false
        failResume(session, AUDIO_RESUME_ERROR)
    }

    private fun failResume(session: Session, message: String) {
        session.resumingAudio = false
        session.resumeInterrupted = false
        if (current !== session || session.cleaned) return
        updateState { state ->
            if (!state.active) state else state.copy(
                phase = if (state.muted) Phase.Muted else Phase.Waiting,
                audioPaused = true,
                error = message.ifBlank { AUDIO_RESUME_ERROR },
                canStopSpeaking = false,
            )
        }
    }

    private suspend fun awaitResume(session: Session) {
        if (!session.audioPaused) return
        val signal = CompletableDeferred<Unit>()
        session.resumeSignal = signal
        try {
            if (session.audioPaused) signal.await()
        } finally {
            if (session.resumeSignal === signal) session.resumeSignal = null
        }
    }

    private fun clearRetryCounters(session: Session) {
        session.silenceAttempts = 0
        session.failureAttempts = 0
        session.retryRestartPending = false
        session.retryWake?.complete(Unit)
        session.retryWake = null
    }

    private fun retryDelayMs(level: Int): Long =
        RETRY_BASE_DELAY_MS shl (level - 1).coerceIn(0, 2)

    private fun incrementRestartCount(count: Int): Int =
        if (count == Int.MAX_VALUE) count else count + 1

    private fun CallState.withMicrophoneReason(reason: MicrophoneReason): CallState =
        if (muted || audioPaused) this else copy(microphone = microphone.copy(lastTransition = reason))

    private fun CallState.withRecoverableFailure(): CallState =
        if (muted || audioPaused) this else copy(microphone = microphone.copy(lastFailureRecoverable = true))

    private fun captureCurrent(session: Session, captureId: Long, state: CallState): Boolean =
        current === session &&
            session.captureId == captureId &&
            !session.cleaned &&
            state.active &&
            !state.muted &&
            !state.audioPaused &&
            !session.audioPaused

    private suspend fun handleSilence(session: Session) {
        session.failureAttempts = 0
        session.silenceAttempts = (session.silenceAttempts + 1).coerceAtMost(MAX_INPUT_ATTEMPTS)
        if (session.automaticMicrophoneMute && session.silenceAttempts >= MAX_INPUT_ATTEMPTS) {
            updateState { state ->
                if (!state.active) state else state.copy(
                    muted = true,
                    phase = Phase.Muted,
                    error = NO_SPEECH_HINT,
                    muteRevision = state.muteRevision + 1,
                    microphone = state.microphone.copy(lastTransition = MicrophoneReason.AUTO_MUTED),
                )
            }
            clearRetryCounters(session)
            return
        }
        session.retryRestartPending = true
        pace(session, retryDelayMs(session.silenceAttempts), MicrophoneReason.SILENCE, false)
    }

    private suspend fun handleFailure(session: Session, cause: Throwable) {
        session.silenceAttempts = 0
        if (cause is VoiceFailure && !cause.recoverable) {
            throw CallFailure(
                safeMessage(cause, "Voice input failed. Try again."),
                recognitionFailure = true,
                recoverable = false,
            )
        }
        session.failureAttempts = (session.failureAttempts + 1).coerceAtMost(MAX_INPUT_ATTEMPTS)
        if (session.failureAttempts >= MAX_INPUT_ATTEMPTS) {
            throw CallFailure(
                safeMessage(cause, "Couldn't hear you. Check your microphone and try again."),
                recognitionFailure = true,
                recoverable = true,
            )
        }
        session.retryRestartPending = true
        pace(session, retryDelayMs(session.failureAttempts), MicrophoneReason.RETRY, true)
    }

    private suspend fun runCallLoop(session: Session) {
        while (current === session) {
            ensureCurrent(session)
            if (session.audioPaused) {
                awaitResume(session)
                clearRetryCounters(session)
                continue
            }
            if (_state.value.muted) {
                awaitUnmute(session)
                clearRetryCounters(session)
                continue
            }
            val queued = session.queuedPrompt
            if (queued != null) {
                clearRetryCounters(session)
                runQueuedInterruption(session, queued)
                continue
            }
            when (val outcome = capture(session)) {
                CaptureOutcome.Interrupted -> Unit
                is CaptureOutcome.Failed -> handleFailure(session, outcome.cause)
                is CaptureOutcome.Heard -> {
                    val text = outcome.text.trim()
                    if (text.isNotEmpty()) {
                        clearRetryCounters(session)
                        runTurn(session, text)
                    } else {
                        handleSilence(session)
                    }
                }
            }
        }
    }

    private suspend fun capture(session: Session): CaptureOutcome {
        val captureId = nextId()
        session.captureId = captureId
        val timing = TurnTiming()
        session.captureTiming = timing
        val signal = CompletableDeferred<CaptureOutcome>()
        session.captureSignal = signal
        val job = session.sessionScope.launch {
            if (!captureCurrent(session, captureId, _state.value)) {
                signal.complete(CaptureOutcome.Interrupted)
                return@launch
            }
            val isRetry = session.retryRestartPending
            if (isRetry) session.retryRestartPending = false
            _state.update { state ->
                if (!captureCurrent(session, captureId, state)) {
                    state
                } else {
                    state.copy(
                        phase = Phase.Listening,
                        error = null,
                        canStopSpeaking = false,
                        microphone = state.microphone.copy(
                            lastTransition = if (isRetry) MicrophoneReason.RETRY else MicrophoneReason.LISTENING,
                            restartCount = if (isRetry) incrementRestartCount(state.microphone.restartCount)
                                else state.microphone.restartCount,
                        ),
                    )
                }
            }
            if (!captureCurrent(session, captureId, _state.value)) {
                signal.complete(CaptureOutcome.Interrupted)
                return@launch
            }
            val outcome = try {
                session.awaitingResume?.let { awaiting ->
                    awaiting.mark(TurnTiming.Point.RESUME)
                    if (session.awaitingResume === awaiting) session.awaitingResume = null
                }
                val text = input.listen(session.language, session.automaticMicrophoneMute) {
                    timing.mark(TurnTiming.Point.END_SPEECH)
                    scope.launch { onInputEnd(session, captureId) }
                }
                if (current === session && session.captureId == captureId && !session.cleaned) {
                    timing.mark(TurnTiming.Point.RESULT)
                }
                CaptureOutcome.Heard(text)
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive) CaptureOutcome.Failed(e) else CaptureOutcome.Interrupted
            } catch (t: Throwable) {
                CaptureOutcome.Failed(t)
            }
            signal.complete(outcome)
        }
        session.captureJob = job
        val outcome = signal.await()
        if (session.captureSignal === signal) session.captureSignal = null
        if (session.captureJob === job) session.captureJob = null
        val stale = !captureCurrent(session, captureId, _state.value)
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
        _state.update { snapshot ->
            if (!captureCurrent(session, captureId, snapshot) || snapshot.phase != Phase.Listening) {
                snapshot
            } else {
                snapshot.copy(
                    phase = Phase.Transcribing,
                    microphone = snapshot.microphone.copy(lastTransition = MicrophoneReason.SPEECH_ENDED),
                )
            }
        }
    }

    private suspend fun awaitUnmute(session: Session) {
        val signal = CompletableDeferred<Unit>()
        session.unmuteSignal = signal
        try { if (_state.value.muted) signal.await() }
        finally { if (session.unmuteSignal === signal) session.unmuteSignal = null }
    }

    private suspend fun pace(
        session: Session,
        delayMs: Long,
        reason: MicrophoneReason,
        recoverableFailure: Boolean,
    ) {
        if (current !== session || session.cleaned) return
        updateState { state ->
            if (!state.active) {
                state
            } else {
                val updated = state.copy(
                    phase = if (state.muted) Phase.Muted else Phase.Waiting,
                    error = null,
                    canStopSpeaking = false,
                ).withMicrophoneReason(reason)
                if (recoverableFailure) updated.withRecoverableFailure() else updated
            }
        }
        if (delayMs <= 0L) return
        val wake = CompletableDeferred<Unit>()
        session.retryWake = wake
        try {
            withTimeoutOrNull(delayMs) { wake.await() }
        } finally {
            if (session.retryWake === wake) session.retryWake = null
        }
    }

    private suspend fun runTurn(session: Session, text: String) {
        ensureCurrent(session)
        val promptId = "msg_${UUID.randomUUID()}"
        val timing = session.captureTiming ?: TurnTiming().also { session.captureTiming = it }
        lastTiming = timing
        lastTimingOwner = session
        timing.beginDiagnostics(session.streaming)
        val turn = Turn(session, promptId, timing)
        session.turn = turn
        updateState {
            it.copy(
                phase = Phase.Transcribing, error = null, request = null, replying = false,
                transcript = bounded(it.transcript + Line(user = true, text = text)),
                canStopSpeaking = true,
                diagnostics = timing.diagnostics.value,
            ).withMicrophoneReason(MicrophoneReason.PROCESSING)
        }
        startDiagnosticsCollection(turn)
        if (session.naturalInterruption) attachInterruption(session, turn)
        startSpeechStream(turn)
        turn.remoteJob = session.sessionScope.launch { collectRemote(session, turn, text) }
        var completed = false
        try {
            val failure = turn.result.await()
            ensureCurrent(session)
            if (failure != null) throw failure
            completed = true
        } finally {
            closeTurn(turn, detachListener = completed)
            if (session.turn === turn) session.turn = null
        }
        ensureCurrent(session)
        updateState { it.copy(phase = if (it.muted) Phase.Muted else Phase.Waiting, canStopSpeaking = false) }
        if (session.queuedPrompt == null) {
            session.awaitingResume = timing
            delay(ACOUSTIC_SETTLE_MS)
        }
    }

    private suspend fun collectRemote(session: Session, turn: Turn, text: String) {
        try {
            remote.turn(session.sessionId, turn.promptId, text, session.streaming, turn.timing).collect { update ->
                if (!isCurrentTurn(session, turn) || turn.remoteDone) return@collect
                when (update) {
                    is TurnUpdate.Preview -> handlePreview(turn, update.text)
                    TurnUpdate.Invalidated -> handleInvalidated(turn)
                    is TurnUpdate.Finished -> handleFinished(turn, update.text)
                    is TurnUpdate.Attention -> handleRemote(turn, RemoteMode.ATTENTION, update.request)
                    TurnUpdate.Waiting -> handleRemote(turn, RemoteMode.WAITING, null)
                    TurnUpdate.Reconnecting -> handleRemote(turn, RemoteMode.RECONNECTING, null)
                }
            }
            if (!turn.closed && !turn.remoteDone) failTurn(turn, CallFailure("The turn ended without a response."))
        } catch (t: Throwable) {
            if (!turn.closed && !turn.remoteDone &&
                (t !is CancellationException || currentCoroutineContext().isActive)
            ) {
                failTurn(turn, CallFailure(safeMessage(t, "Connection lost. Try again.")))
            }
        }
    }

    private fun handleRemote(turn: Turn, mode: RemoteMode, request: Request?) {
        clearPendingReply(turn.session)
        turn.remoteMode = mode
        when (mode) {
            RemoteMode.ATTENTION -> turn.timing.fallback(PlaybackReason.PENDING_REQUEST)
            RemoteMode.RECONNECTING -> turn.timing.fallback(PlaybackReason.RECONNECT)
            else -> Unit
        }
        updateTurn(turn) { state ->
            when (mode) {
                RemoteMode.ATTENTION -> waiting(state).copy(request = request)
                RemoteMode.WAITING -> waiting(state)
                RemoteMode.RECONNECTING -> waiting(state, Phase.Reconnecting)
                RemoteMode.INITIAL -> state
            }
        }
    }

    private fun handlePreview(turn: Turn, text: String) {
        if (!turn.session.streaming || turn.previewsBlocked || turn.session.audioPaused) return
        if (text == turn.latestPreviewRaw) return
        if (text.isNotBlank()) {
            turn.timing.mark(TurnTiming.Point.FIRST_TEXT)
            turn.timing.incrementalText()
        }
        val previous = turn.latestPreviewRaw
        if (previous != null && !text.startsWith(previous)) {
            if (turn.committedPrefix.isNotEmpty()) {
                suppressSpeech(turn)
                return
            }
            turn.previewEpoch++
            turn.targetPrepared = ""
        }
        turn.latestPreviewRaw = text
        turn.previewUpdates.trySend(PreviewInput(text, turn.previewEpoch))
        ensurePreviewConsumer(turn)
    }

    private fun handleInvalidated(turn: Turn) {
        if (!turn.session.streaming || turn.previewsBlocked || turn.session.audioPaused) return
        if (turn.committedPrefix.isNotEmpty()) {
            suppressSpeech(turn)
        } else {
            turn.timing.fallback(PlaybackReason.CONFLICT)
            blockPreviews(turn)
            turn.targetPrepared = ""
        }
    }

    private fun previewCurrent(turn: Turn, input: PreviewInput): Boolean {
        if (!isCurrentTurn(turn.session, turn) || turn.previewsBlocked || turn.session.audioPaused) return false
        if (input.epoch != turn.previewEpoch) return false
        val latest = turn.latestPreviewRaw ?: return false
        return latest.startsWith(input.text)
    }

    private fun ensurePreviewConsumer(turn: Turn) {
        if (turn.previewJob?.isActive == true) return
        val session = turn.session
        val job = session.sessionScope.launch(start = CoroutineStart.LAZY) {
            while (true) {
                val input = turn.previewUpdates.receiveCatching().getOrNull() ?: break
                if (!previewCurrent(turn, input)) continue
                val prepared = try {
                    withContext(previewDispatcher) { stableSpeechPrefix(input.text) }
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) return@launch
                    continue
                } catch (_: Throwable) {
                    continue
                }
                if (previewCurrent(turn, input)) onPreviewPrepared(turn, prepared)
            }
        }
        turn.previewJob = job
        job.start()
    }

    private fun onPreviewPrepared(turn: Turn, prepared: String) {
        if (prepared.isBlank()) {
            turn.previewHeldEmpty = true
            return
        }
        turn.timing.mark(TurnTiming.Point.FIRST_SEGMENT)
        val committed = turn.committedPrefix
        if (prepared.length <= committed.length) {
            if (!committed.startsWith(prepared)) suppressSpeech(turn)
            return
        }
        if (!prepared.startsWith(committed)) {
            suppressSpeech(turn)
            return
        }
        turn.targetPrepared = prepared
        wakeSpeech(turn)
    }

    private fun handleFinished(turn: Turn, text: String) {
        if (turn.remoteDone) return
        turn.remoteDone = true
        if (text.isNotBlank()) turn.timing.mark(TurnTiming.Point.FIRST_TEXT)
        turn.timing.mark(TurnTiming.Point.FINAL)
        reportHeldPreview(turn)
        blockPreviews(turn)
        turn.targetPrepared = turn.committedPrefix
        clearPendingReply(turn.session)
        val reply = text
        val withReply = { state: CallState ->
            if (reply.isNotBlank()) bounded(state.transcript + Line(user = false, text = reply)) else state.transcript
        }
        if (turn.speechAborted) {
            updateTurn(turn) { state -> state.copy(transcript = withReply(state), request = null, replying = false, error = null) }
            maybeCompleteTurn(turn)
            return
        }
        updateTurn(turn) { state ->
            state.copy(
                transcript = withReply(state),
                phase = Phase.Speaking,
                request = null,
                replying = false,
                error = null,
            ).withMicrophoneReason(MicrophoneReason.PLAYBACK)
        }
        launchFinalPreparation(turn, reply)
    }

    private fun launchFinalPreparation(turn: Turn, text: String) {
        if (turn.finalPrepJob != null || turn.closed) return
        val session = turn.session
        turn.finalPrepJob = session.sessionScope.launch {
            val prepared = try {
                prepareSpeech(text)
            } catch (t: Throwable) {
                if (isCurrentTurn(session, turn) && !turn.speechAborted &&
                    (t !is CancellationException || currentCoroutineContext().isActive)
                ) {
                    failTurn(turn, CallFailure(safeMessage(t, "Couldn't play the response.")))
                }
                return@launch
            }
            if (!currentCoroutineContext().isActive || !isCurrentTurn(session, turn) || turn.speechAborted) return@launch
            onFinalPrepared(turn, prepared)
        }
    }

    private fun onFinalPrepared(turn: Turn, prepared: String) {
        if (prepared.isNotBlank()) turn.timing.mark(TurnTiming.Point.FIRST_SEGMENT)
        if (!prepared.startsWith(turn.committedPrefix)) {
            suppressSpeech(turn)
            return
        }
        turn.targetPrepared = prepared
        turn.terminal = true
        wakeSpeech(turn)
    }

    private fun startSpeechStream(turn: Turn) {
        if (turn.speakJob != null || turn.closed || turn.speechAborted) return
        val session = turn.session
        val job = session.sessionScope.launch(start = CoroutineStart.LAZY) {
            var failure: Throwable? = null
            try {
                output.speakStream(
                    timing = turn.timing,
                    onBusy = { busy -> onSpeechBusy(turn, busy) },
                    next = { nextSpeech(turn) },
                )
            } catch (t: Throwable) {
                if (t !is CancellationException || currentCoroutineContext().isActive) failure = t
            }
            val self = currentCoroutineContext()[Job]
            if (turn.speakJob !== self) return@launch
            turn.speakJob = null
            if (failure != null) {
                if (isCurrentTurn(session, turn) && !turn.speechAborted) {
                    failTurn(turn, CallFailure(safeMessage(failure, "Couldn't play the response.")))
                }
            } else if (isCurrentTurn(session, turn) && !turn.speechAborted) {
                onSpeechStreamEnded(turn)
            }
        }
        turn.speakJob = job
        job.start()
    }

    private suspend fun nextSpeech(turn: Turn): String? {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (turn.closed || turn.speechAborted) throw CancellationException("Speech was canceled.")
            val committed = turn.committedPrefix
            val target = turn.targetPrepared
            if (target.length > committed.length && target.startsWith(committed)) {
                val suffix = target.substring(committed.length)
                if (suffix.isNotBlank() || turn.terminal) {
                    turn.committedPrefix = target
                    updateTurn(turn) { state ->
                        state.copy(phase = Phase.Speaking)
                            .withMicrophoneReason(MicrophoneReason.PLAYBACK)
                    }
                    return suffix
                }
            }
            if (turn.terminal) return null
            turn.speechWake.receive()
        }
    }

    private fun wakeSpeech(turn: Turn) {
        turn.speechWake.trySend(Unit)
    }

    private fun onSpeechBusy(turn: Turn, busy: Boolean) {
        if (!isCurrentTurn(turn.session, turn) || turn.speechAborted || turn.speechFinished) return
        if (busy) {
            updateTurn(turn) { state ->
                state.copy(phase = Phase.Speaking)
                    .withMicrophoneReason(MicrophoneReason.PLAYBACK)
            }
        } else if (!turn.remoteDone) {
            updateTurn(turn) { it.copy(phase = gapPhase(turn, it)) }
        }
    }

    private fun onSpeechStreamEnded(turn: Turn) {
        if (!turn.terminal) {
            failTurn(turn, CallFailure("Couldn't play the response."))
            return
        }
        turn.speechFinished = true
        updateTurn(turn) { it }
        maybeCompleteTurn(turn)
    }

    private fun stopLocalSpeech(turn: Turn) {
        if (turn.speechAborted) return
        turn.speechAborted = true
        turn.finalPrepJob?.cancel()
        turn.finalPrepJob = null
        abortLocalSpeech(turn)
    }

    private fun suppressSpeech(turn: Turn) {
        if (turn.speechAborted) return
        turn.timing.fallback(PlaybackReason.CONFLICT)
        turn.speechAborted = true
        abortLocalSpeech(turn)
        updateTurn(turn) { it.copy(phase = gapPhase(turn, it)) }
        maybeCompleteTurn(turn)
    }

    private fun abortLocalSpeech(turn: Turn) {
        turn.speechFinished = true
        blockPreviews(turn)
        cancelSpeechJob(turn)
        turn.targetPrepared = ""
        safely { output.stop() }
        detachInterruption(turn.session, InterruptionStage.IDLE)
    }

    private fun cancelSpeechJob(turn: Turn) {
        val job = turn.speakJob
        turn.speakJob = null
        job?.cancel()
    }

    private fun blockPreviews(turn: Turn) {
        if (turn.previewsBlocked) return
        turn.previewsBlocked = true
        turn.latestPreviewRaw = null
        turn.previewUpdates.cancel()
        turn.previewJob?.cancel()
        turn.previewJob = null
    }

    private fun failTurn(turn: Turn, error: CallFailure) {
        if (!turn.closed) turn.result.complete(error)
    }

    private fun maybeCompleteTurn(turn: Turn) {
        if (!turn.closed && turn.remoteDone && turn.speechFinished) {
            turn.result.complete(null)
        }
    }

    private fun closeTurn(turn: Turn, detachListener: Boolean = true) {
        if (turn.closed) return
        turn.closed = true
        blockPreviews(turn)
        turn.finalPrepJob?.cancel()
        turn.finalPrepJob = null
        turn.remoteJob?.cancel()
        turn.remoteJob = null
        turn.diagnosticsJob?.cancel()
        turn.diagnosticsJob = null
        cancelSpeechJob(turn)
        if (detachListener) detachInterruption(turn.session, InterruptionStage.IDLE)
        turn.timing.finishDiagnostics()
        publishFinishedDiagnostics(turn)
    }

    private fun reportHeldPreview(turn: Turn) {
        if (!turn.previewHeldEmpty) return
        val timing = turn.timing
        val final = timing[TurnTiming.Point.FINAL] ?: return
        val firstPlay = timing[TurnTiming.Point.FIRST_PLAY]
        if (firstPlay != null && firstPlay < final) return
        val segment = timing[TurnTiming.Point.FIRST_SEGMENT]
        if (segment != null && segment < final) return
        timing.fallback(PlaybackReason.NO_STABLE_TEXT)
    }

    private fun startDiagnosticsCollection(turn: Turn) {
        val session = turn.session
        turn.diagnosticsJob = session.sessionScope.launch {
            turn.timing.diagnostics.collect { snapshot ->
                if (snapshot != null && isCurrentTurn(session, turn)) {
                    _state.update { state ->
                        if (state.active) state.copy(diagnostics = snapshot) else state
                    }
                }
            }
        }
    }

    private fun publishFinishedDiagnostics(turn: Turn) {
        val session = turn.session
        val snapshot = turn.timing.diagnostics.value ?: return
        if (current !== session || session.cleaned || session.turn !== turn) return
        _state.update { state -> if (state.active) state.copy(diagnostics = snapshot) else state }
    }

    private fun isCurrentTurn(session: Session, turn: Turn): Boolean =
        current === session && !session.cleaned && session.job.isActive && session.turn === turn && !turn.closed

    private fun canStopSpeaking(turn: Turn): Boolean =
        !turn.closed && !turn.speechAborted && (!turn.remoteDone || !turn.speechFinished)

    private fun gapPhase(turn: Turn, state: CallState): Phase = when {
        turn.remoteMode == RemoteMode.RECONNECTING -> Phase.Reconnecting
        state.muted -> Phase.Muted
        turn.committedPrefix.isNotEmpty() || turn.remoteMode != RemoteMode.INITIAL -> Phase.Waiting
        else -> Phase.Transcribing
    }

    private fun updateTurn(turn: Turn, transform: (CallState) -> CallState) {
        val session = turn.session
        if (current !== session || session.turn !== turn || turn.closed) return
        _state.update { state ->
            if (!state.active) state else transform(state).copy(canStopSpeaking = canStopSpeaking(turn))
        }
    }

    private fun clearPendingReply(session: Session) {
        session.replyId = 0
        session.replyJob?.cancel()
        session.replyJob = null
    }

    private fun finishError(
        session: Session,
        message: String,
        recognitionFailure: Boolean = false,
        failureRecoverable: Boolean? = null,
    ) {
        if (current !== session) return
        val previousMicrophone = _state.value.microphone
        current = null
        cleanup(session)
        val microphone = if (recognitionFailure) {
            previousMicrophone.copy(
                lastTransition = MicrophoneReason.FAILURE,
                lastFailureRecoverable = failureRecoverable,
            )
        } else {
            MicrophoneDiagnostics()
        }
        _state.value = CallState(
            phase = Phase.Error,
            error = message.ifBlank { "Something went wrong. Try again." },
            active = false,
            microphone = microphone,
        )
    }

    private fun cleanup(session: Session) {
        if (session.cleaned) return
        session.cleaned = true
        session.captureId = 0
        session.replyId = 0
        session.queuedPrompt = null
        session.readinessJob?.cancel()
        session.readinessJob = null
        session.turn?.let { closeTurn(it, detachListener = false) }
        session.turn = null
        if (lastTimingOwner === session) {
            lastTiming = null
            lastTimingOwner = null
        }
        session.job.cancel()
        safely { input.stop() }
        safely { output.stop() }
        detachInterruption(session, InterruptionStage.IDLE)
        safely { output.close() }
        if (session.acquired) { session.acquired = false; safely { audio.release() } }
    }

    private fun ensureCurrent(session: Session) {
        if (current !== session || !session.job.isActive) throw CancellationException("Call ended")
    }

    private fun updateState(transform: (CallState) -> CallState) {
        _state.update { if (it.active) transform(it) else it }
    }

    private fun markMicrophoneReason(session: Session, reason: MicrophoneReason) {
        if (current !== session || session.cleaned) return
        _state.update { state ->
            if (!state.active) state else state.withMicrophoneReason(reason)
        }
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

    private fun updateInterruption(session: Session, transform: (InterruptionDiagnostics) -> InterruptionDiagnostics) {
        if (!session.naturalInterruption || current !== session || session.cleaned) return
        _state.update { state -> if (state.active) state.copy(interruption = transform(state.interruption)) else state }
    }

    private suspend fun runQueuedInterruption(session: Session, prompt: QueuedPrompt) {
        ensureCurrent(session)
        if (!session.naturalInterruption || session.queuedPrompt !== prompt) return
        if (session.audioPaused) return
        val audioGeneration = session.audioGeneration
        val muteVersion = session.muteVersion
        val replyVersion = prompt.replyGeneration
        prompt.awaiting = true
        session.readinessCancelledForPause = false
        try {
            val readiness = session.sessionScope.async {
                remote.awaitInterruptionReady(session.sessionId) { request ->
                    onReadinessWaiting(session, prompt, request, audioGeneration)
                }
            }
            session.readinessJob = readiness
            try {
                readiness.await()
            } catch (e: CancellationException) {
                ensureCurrent(session)
                if (session.readinessCancelledForPause) return
                throw e
            } finally {
                if (session.readinessJob === readiness) session.readinessJob = null
                session.readinessCancelledForPause = false
            }
        } finally {
            prompt.awaiting = false
        }
        ensureCurrent(session)
        if (session.queuedPrompt !== prompt) return
        if (session.audioPaused || session.audioGeneration != audioGeneration) return
        if (_state.value.muted || session.muteVersion != muteVersion) return
        val pendingReply = session.replyJob
        if (pendingReply != null && pendingReply.isActive) {
            pendingReply.join()
            ensureCurrent(session)
            return
        }
        if (pendingReply != null && session.replyJob === pendingReply) session.replyJob = null
        if (session.replyId != 0L) {
            session.replyId = 0
            if (_state.value.replying) updateState { it.copy(replying = false) }
        }
        ensureCurrent(session)
        if (session.queuedPrompt !== prompt) return
        if (session.audioPaused || session.audioGeneration != audioGeneration) return
        if (prompt.replyGeneration != replyVersion) return
        clearWaitingRequest(session, prompt)
        if (_state.value.muted || session.audioPaused || session.audioGeneration != audioGeneration) return
        session.queuedPrompt = null
        session.captureTiming = null
        markInterruptionStage(session, InterruptionStage.IDLE)
        runTurn(session, prompt.text)
    }

    private fun onReadinessWaiting(
        session: Session,
        prompt: QueuedPrompt,
        request: Request?,
        audioGeneration: Long,
    ) {
        if (!session.naturalInterruption || current !== session || session.cleaned) return
        if (session.audioPaused || session.audioGeneration != audioGeneration) return
        if (session.queuedPrompt !== prompt || !prompt.awaiting) return
        prompt.waitingReported = true
        prompt.waitingRequest = request
        _state.update { state ->
            if (!state.active || session.audioPaused || session.audioGeneration != audioGeneration) state
            else state.copy(
                phase = if (state.muted) Phase.Muted else Phase.Waiting,
                request = request,
                error = if (request == null) state.error else null,
                canStopSpeaking = false,
            )
        }
    }

    private fun clearWaitingRequest(session: Session, prompt: QueuedPrompt) {
        if (current !== session || session.cleaned || _state.value.replying) return
        if (!prompt.waitingReported) return
        val latest = prompt.waitingRequest
        prompt.waitingReported = false
        prompt.waitingRequest = null
        _state.update { state ->
            if (!state.active || state.replying || state.request == null) state
            else if (latest != null && state.request != latest) state
            else state.copy(request = null)
        }
    }

    private fun attachInterruption(session: Session, turn: Turn) {
        if (!session.naturalInterruption || session.interruptionUnavailable || session.audioPaused ||
            current !== session || session.cleaned || session.interruptionListener != null
        ) return
        val state = _state.value
        if (!state.active || state.muted || state.audioPaused || turn.closed || turn.speechAborted || turn.speechFinished) return
        val listener = TurnInterruptionListener(turn)
        session.interruptionListener = listener
        _state.value = state.copy(
            interruption = state.interruption.copy(
                enabled = true,
                status = InterruptionStatus(InterruptionStage.IDLE, fallback = state.interruption.status.fallback),
            ),
        )
        safely { output.setInterruption(listener) }
    }

    private fun detachInterruption(session: Session, stage: InterruptionStage? = InterruptionStage.IDLE) {
        session.interruptionListener ?: return
        session.interruptionListener = null
        if (stage != null) markInterruptionStage(session, stage)
        safely { output.setInterruption(null) }
    }

    private fun suspendInterruptionForMute(session: Session) {
        val queued = session.queuedPrompt != null && !session.interruptionUnavailable
        val stage = if (queued) InterruptionStage.QUEUED else InterruptionStage.MUTED
        if (session.interruptionListener != null) detachInterruption(session, stage)
        else markInterruptionStage(session, stage)
    }

    private fun restoreInterruptionAfterUnmute(session: Session) {
        if (session.audioPaused) {
            return markInterruptionStage(
                session,
                if (session.queuedPrompt != null) InterruptionStage.QUEUED else InterruptionStage.IDLE,
            )
        }
        if (session.interruptionUnavailable) return markInterruptionStage(session, InterruptionStage.UNAVAILABLE)
        if (session.queuedPrompt != null) return markInterruptionStage(session, InterruptionStage.QUEUED)
        val turn = session.turn
        if (turn != null && !turn.speechFinished && canStopSpeaking(turn) && !_state.value.muted) {
            attachInterruption(session, turn)
        } else {
            markInterruptionStage(session, InterruptionStage.IDLE)
        }
    }

    private fun activeInterruptionTurn(listener: TurnInterruptionListener): Turn? {
        val turn = listener.turn
        val session = turn.session
        if (!session.naturalInterruption || session.interruptionUnavailable ||
            session.audioPaused || session.interruptionListener !== listener
        ) return null
        if (current !== session || session.cleaned || !isCurrentTurn(session, turn)) return null
        val snapshot = _state.value
        if (!snapshot.active || snapshot.muted || snapshot.audioPaused || turn.speechAborted) return null
        return turn
    }

    private fun onInterruptionStatus(listener: TurnInterruptionListener, reported: InterruptionStatus) {
        val turn = activeInterruptionTurn(listener) ?: return
        val session = turn.session
        val stage = reported.stage
        val previousStage = _state.value.interruption.status.stage
        updateInterruption(session) { diagnostics ->
            diagnostics.copy(enabled = true, status = mergeReportedStatus(diagnostics.status, reported))
        }
        if (stage == InterruptionStage.MONITORING) {
            markMicrophoneReason(session, MicrophoneReason.MONITORING)
        } else if ((previousStage == InterruptionStage.MONITORING ||
                previousStage == InterruptionStage.VERIFYING) &&
            (stage == InterruptionStage.UNAVAILABLE || stage == InterruptionStage.IDLE)
        ) {
            val reason = if (_state.value.phase == Phase.Speaking) MicrophoneReason.PLAYBACK
            else MicrophoneReason.PROCESSING
            markMicrophoneReason(session, reason)
        }
        if (reported.stage == InterruptionStage.UNAVAILABLE &&
            reported.fallback == InterruptionFallback.AUDIO_NOT_READ
        ) {
            session.interruptionUnavailable = true
            detachInterruption(session, stage = null)
        }
    }

    private fun onInterruptionRecognized(
        listener: TurnInterruptionListener,
        text: String,
        detectionMs: Long,
        pauseMs: Long,
        recognitionMs: Long,
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val turn = activeInterruptionTurn(listener) ?: return false
        val session = turn.session
        val status = _state.value.interruption.status
        if (status.stage != InterruptionStage.VERIFYING || status.fallback != null) return false
        if (turn.speechFinished || session.queuedPrompt != null) return false
        turn.timing.fallback(PlaybackReason.STOPPED)
        val started = System.nanoTime()
        stopLocalSpeech(turn)
        val elapsed = System.nanoTime() - started
        val cancellationMs = if (elapsed > 0L) elapsed / 1_000_000L else 0L
        if (current !== session || session.cleaned || !_state.value.active) {
            maybeCompleteTurn(turn)
            return true
        }
        session.queuedPrompt = QueuedPrompt(trimmed)
        val previous = _state.value.interruption
        updateState { state ->
            state.copy(
                phase = if (state.muted) Phase.Muted else Phase.Waiting,
                error = null,
                canStopSpeaking = false,
                interruption = previous.copy(
                    enabled = true,
                    status = previous.status.stoppedAt(InterruptionStage.QUEUED),
                    count = previous.count + 1,
                    detectionMs = detectionMs,
                    pauseMs = pauseMs,
                    recognitionMs = recognitionMs,
                    cancellationMs = cancellationMs,
                ),
            ).withMicrophoneReason(MicrophoneReason.PROCESSING)
        }
        maybeCompleteTurn(turn)
        return true
    }

    private fun markInterruptionStage(session: Session, stage: InterruptionStage) {
        val effective = if (session.interruptionUnavailable && stage == InterruptionStage.IDLE) {
            InterruptionStage.UNAVAILABLE
        } else {
            stage
        }
        updateInterruption(session) { diagnostics ->
            diagnostics.copy(enabled = true, status = diagnostics.status.stoppedAt(effective))
        }
    }

    private fun mergeReportedStatus(previous: InterruptionStatus, reported: InterruptionStatus): InterruptionStatus {
        val stage = reported.stage
        val evidence = if (stage == InterruptionStage.STARTING ||
            (previous.stage.isInactive() && !stage.isInactive())
        ) null else previous
        val active = reported.aecActive ?: evidence?.aecActive
        return InterruptionStatus(
            stage = stage,
            route = reported.route ?: evidence?.route,
            aecAvailable = reported.aecAvailable ?: evidence?.aecAvailable,
            aecActive = if (active != null && stage.isInactive()) false else active,
            fallback = reported.fallback ?: if (stage == InterruptionStage.IDLE) previous.fallback else null,
            cpuMs = reported.cpuMs ?: evidence?.cpuMs,
            monitoredMs = reported.monitoredMs ?: evidence?.monitoredMs,
        )
    }

    private fun InterruptionStatus.stoppedAt(stage: InterruptionStage): InterruptionStatus =
        copy(stage = stage, aecActive = if (aecActive == null) null else false)

    private fun InterruptionStage.isInactive(): Boolean =
        this == InterruptionStage.IDLE || this == InterruptionStage.QUEUED ||
            this == InterruptionStage.MUTED || this == InterruptionStage.UNAVAILABLE

    private inner class TurnInterruptionListener(val turn: Turn) : InterruptionListener {
        override val language: String get() = turn.session.language

        override fun onStatus(status: InterruptionStatus) = onInterruptionStatus(this, status)

        override fun onRecognized(
            text: String,
            detectionMs: Long,
            pauseMs: Long,
            recognitionMs: Long,
        ): Boolean = onInterruptionRecognized(this, text, detectionMs, pauseMs, recognitionMs)
    }

    private enum class RemoteMode { INITIAL, WAITING, RECONNECTING, ATTENTION }

    private data class PreviewInput(val text: String, val epoch: Long)

    private class QueuedPrompt(val text: String) {
        var awaiting = false
        var waitingReported = false
        var waitingRequest: Request? = null
        var replyGeneration = 0L
    }

    private class Session(
        val sessionId: String,
        val language: String,
        val rate: Float,
        val streaming: Boolean,
        val naturalInterruption: Boolean,
        val automaticMicrophoneMute: Boolean,
        parent: CoroutineContext,
    ) {
        val job = SupervisorJob(parent[Job])
        val sessionScope = CoroutineScope(parent + job)
        var acquired = false
        var cleaned = false
        var ready = false
        var captureId = 0L
        var captureJob: Job? = null
        var captureSignal: CompletableDeferred<CaptureOutcome>? = null
        var captureTiming: TurnTiming? = null
        var awaitingResume: TurnTiming? = null
        var turn: Turn? = null
        var replyId = 0L
        var replyJob: Job? = null
        var unmuteSignal: CompletableDeferred<Unit>? = null
        var interruptionListener: InterruptionListener? = null
        var queuedPrompt: QueuedPrompt? = null
        var muteVersion = 0L
        var interruptionUnavailable = false
        var audioPaused = false
        var resumingAudio = false
        var resumeInterrupted = false
        var audioGeneration = 0L
        var resumeRoute: Int? = null
        var resumeSignal: CompletableDeferred<Unit>? = null
        var readinessJob: Job? = null
        var readinessCancelledForPause = false
        var silenceAttempts = 0
        var failureAttempts = 0
        var retryRestartPending = false
        var retryWake: CompletableDeferred<Unit>? = null
    }

    private class Turn(
        val session: Session,
        val promptId: String,
        val timing: TurnTiming,
    ) {
        val result = CompletableDeferred<CallFailure?>()
        val previewUpdates = Channel<PreviewInput>(Channel.CONFLATED)
        val speechWake = Channel<Unit>(Channel.CONFLATED)
        var remoteJob: Job? = null
        var previewJob: Job? = null
        var finalPrepJob: Job? = null
        var speakJob: Job? = null
        var diagnosticsJob: Job? = null
        var remoteMode = RemoteMode.INITIAL
        var previewEpoch = 0L
        var latestPreviewRaw: String? = null
        var previewsBlocked = false
        var previewHeldEmpty = false
        var targetPrepared = ""
        var committedPrefix = ""
        var terminal = false
        var remoteDone = false
        var speechAborted = false
        var speechFinished = false
        var closed = false
    }

    private sealed interface CaptureOutcome {
        data class Heard(val text: String) : CaptureOutcome
        data class Failed(val cause: Throwable) : CaptureOutcome
        data object Interrupted : CaptureOutcome
    }

    private class CallFailure(
        message: String,
        val recognitionFailure: Boolean = false,
        val recoverable: Boolean? = null,
    ) : Exception(message)

    companion object {
        internal const val MAX_INPUT_ATTEMPTS = 3
        internal const val RETRY_BASE_DELAY_MS = 500L
        internal const val ACOUSTIC_SETTLE_MS = 250L
        internal const val MAX_TRANSCRIPT_LINES = 100
        internal const val MICROPHONE_REQUIRED =
            "Microphone permission is required for voice calls. Allow microphone access in Settings and try again."
        internal const val NO_SPEECH_HINT = "No speech detected. Unmute to try again."
        private const val REPLY_ERROR = "Couldn't send your reply. Try again."
        private const val AUDIO_RESUME_ERROR = "Call audio couldn't resume. Try again."
        private const val AUDIO_ROUTE_RESUME_ERROR =
            "The previous audio device isn't available. Reconnect it, or end the call and start a new one."
    }
}
