package com.smithofbits.voxsmith.voice

import android.speech.SpeechRecognizer

/**
 * Pure decision rules for ordinary on-device listening. Android framework calls (permission,
 * AppOps, AudioManager, and recognizer lifecycle) stay in [MicrophoneAccess] and
 * [AndroidVoiceInput]; this object maps observed callbacks, microphone gates, and platform
 * error codes to adapter actions.
 */
internal object RecognitionPolicy {
    const val LEGACY_AUTOMATIC_MICROPHONE_MUTE = true

    enum class MicrophoneGate {
        ALLOWED,
        PERMISSION_DENIED,
        MICROPHONE_MUTED,
    }

    enum class TimeoutAction {
        SILENCE,
        RECOVERABLE_FAILURE,
        PERMISSION_FAILURE,
        MICROPHONE_MUTED_FAILURE,
    }

    enum class ErrorAction {
        SILENCE,
        RECOVERABLE_FAILURE,
        PERMANENT_FAILURE,
    }

    fun microphoneGate(
        hasPermission: Boolean,
        hasAppOp: Boolean,
        microphoneMuted: Boolean,
    ): MicrophoneGate = when {
        !hasPermission || !hasAppOp -> MicrophoneGate.PERMISSION_DENIED
        microphoneMuted -> MicrophoneGate.MICROPHONE_MUTED
        else -> MicrophoneGate.ALLOWED
    }

    fun captureTimeoutAction(
        automaticMicrophoneMute: Boolean,
        readyForSpeech: Boolean,
        speechBegan: Boolean,
        speechEnded: Boolean,
        gate: MicrophoneGate,
    ): TimeoutAction = when (gate) {
        MicrophoneGate.PERMISSION_DENIED -> TimeoutAction.PERMISSION_FAILURE
        MicrophoneGate.MICROPHONE_MUTED -> TimeoutAction.MICROPHONE_MUTED_FAILURE
        MicrophoneGate.ALLOWED -> {
            val idleWithoutSpeech = !automaticMicrophoneMute &&
                readyForSpeech &&
                !speechBegan &&
                !speechEnded
            if (idleWithoutSpeech) TimeoutAction.SILENCE else TimeoutAction.RECOVERABLE_FAILURE
        }
    }

    fun recognitionErrorAction(error: Int): ErrorAction = when {
        error == SpeechRecognizer.ERROR_NO_MATCH ||
            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ErrorAction.SILENCE
        isTransientServiceError(error) -> ErrorAction.RECOVERABLE_FAILURE
        else -> ErrorAction.PERMANENT_FAILURE
    }

    fun supportErrorAction(error: Int): ErrorAction =
        if (isTransientServiceError(error)) ErrorAction.RECOVERABLE_FAILURE
        else ErrorAction.PERMANENT_FAILURE

    private fun isTransientServiceError(error: Int): Boolean =
        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
}
