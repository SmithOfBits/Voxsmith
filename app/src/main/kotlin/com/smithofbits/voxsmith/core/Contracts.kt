package com.smithofbits.voxsmith.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface VoiceInput {
    suspend fun listen(language: String, onEnd: () -> Unit): String
    suspend fun listen(
        language: String,
        automaticMicrophoneMute: Boolean,
        onEnd: () -> Unit,
    ): String = listen(language, onEnd)
    fun stop()
}

interface VoiceOutput {
    suspend fun prepare(language: String, rate: Float)
    suspend fun speak(text: String)
    suspend fun speakStream(
        timing: TurnTiming,
        onBusy: (Boolean) -> Unit,
        next: suspend () -> String?,
    ) {
        while (true) {
            val text = next() ?: return
            if (text.isBlank()) continue
            onBusy(true)
            try {
                speak(text)
            } finally {
                onBusy(false)
            }
        }
    }
    fun setInterruption(listener: InterruptionListener?) {
        listener?.onStatus(
            InterruptionStatus(
                stage = InterruptionStage.UNAVAILABLE,
                fallback = InterruptionFallback.UNSUPPORTED,
            )
        )
    }
    fun stop()
    fun close()
}

data class Route(val id: Int, val label: String)

interface CallAudio {
    val routes: StateFlow<List<Route>>
    val selected: StateFlow<Int?>
    fun acquire(onLost: () -> Unit)
    fun acquireWithPause(onLost: () -> Unit, onPause: () -> Unit) = acquire(onLost)
    fun select(id: Int?): Boolean
    fun release()
}

/** The message is safe to show to the user. */
class VoiceFailure(message: String, val recoverable: Boolean = false) : Exception(message)

interface RemoteSession {
    suspend fun check(sessionId: String)
    fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate>
    fun turn(
        sessionId: String,
        promptId: String,
        text: String,
        streaming: Boolean,
        timing: TurnTiming,
    ): Flow<TurnUpdate> = turn(sessionId, promptId, text)
    suspend fun reply(sessionId: String, request: Request, answer: String)
    suspend fun awaitInterruptionReady(sessionId: String, onWaiting: (Request?) -> Unit) {
        check(sessionId)
    }
}

sealed interface TurnUpdate {
    data class Preview(val text: String) : TurnUpdate
    data object Invalidated : TurnUpdate
    data class Finished(val text: String) : TurnUpdate
    data class Attention(val request: Request) : TurnUpdate
    data object Waiting : TurnUpdate
    data object Reconnecting : TurnUpdate
}

enum class RequestKind { PERMISSION, QUESTION, EXTERNAL }

data class Request(
    val id: String,
    val title: String,
    val detail: String,
    val kind: RequestKind,
    val options: Map<String, String> = emptyMap(),
    val fieldKey: String? = null,
    val custom: Boolean = false,
)

data class Line(val user: Boolean, val text: String)

enum class Phase { Ready, Connecting, Listening, Transcribing, Waiting, Speaking, Muted, Reconnecting, Error, Ending }

enum class MicrophoneReason {
    IDLE,
    CALL_START,
    LISTENING,
    SPEECH_ENDED,
    PROCESSING,
    PLAYBACK,
    SILENCE,
    AUTO_MUTED,
    USER_MUTED,
    USER_UNMUTED,
    RETRY,
    AUDIO_PAUSED,
    AUDIO_RESUMED,
    FAILURE,
    MONITORING,
}

data class MicrophoneDiagnostics(
    val automaticMicrophoneMute: Boolean = true,
    val callSoundEffects: Boolean = true,
    val lastTransition: MicrophoneReason = MicrophoneReason.IDLE,
    val restartCount: Int = 0,
    val lastFailureRecoverable: Boolean? = null,
)

data class CallState(
    val phase: Phase = Phase.Ready,
    val muted: Boolean = false,
    val error: String? = null,
    val request: Request? = null,
    val transcript: List<Line> = emptyList(),
    val active: Boolean = false,
    val replying: Boolean = false,
    val canStopSpeaking: Boolean = phase == Phase.Speaking,
    val diagnostics: TurnDiagnostics? = null,
    val interruption: InterruptionDiagnostics = InterruptionDiagnostics(),
    val audioPaused: Boolean = false,
    val muteRevision: Long = 0L,
    val microphone: MicrophoneDiagnostics = MicrophoneDiagnostics(),
)
