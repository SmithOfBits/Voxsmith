package com.smithofbits.voxsmith.ui

import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.MicrophoneDiagnostics
import com.smithofbits.voxsmith.core.MicrophoneReason
import com.smithofbits.voxsmith.core.Phase

/**
 * Dialog rows for automatic microphone mute, call sound effects, and the logical microphone
 * state. Labels and values are fixed, privacy-safe strings derived only from categories,
 * booleans, and counts. No raw audio, transcripts, prompts, replies, routes, or credentials
 * are read.
 */
internal fun microphoneDiagnosticsFields(call: CallState): List<DiagnosticsField> {
    val microphone = call.microphone
    return listOf(
        DiagnosticsField(
            "Automatic microphone mute",
            if (microphone.automaticMicrophoneMute) "Enabled" else "Disabled",
        ),
        DiagnosticsField(
            "Call sound effects",
            if (microphone.callSoundEffects) "Enabled" else "Disabled",
        ),
        DiagnosticsField("Microphone state", microphoneStateText(call)),
        DiagnosticsField(
            "Latest microphone transition",
            microphoneTransitionText(microphone.lastTransition),
        ),
        DiagnosticsField("Recognition restart count", restartCountText(microphone.restartCount)),
        DiagnosticsField(
            "Last recognition failure recoverable",
            failureRecoverabilityText(microphone),
        ),
    )
}

internal fun microphoneStateText(call: CallState): String {
    if (!call.active) return "Rest"
    if (call.audioPaused) return "Paused"
    if (call.muted) return "Muted"
    if (call.interruption.enabled) {
        when (call.interruption.status.stage) {
            InterruptionStage.MONITORING -> return "Natural monitor"
            InterruptionStage.VERIFYING -> return "Verifying interruption"
            InterruptionStage.STARTING -> return "Starting monitor"
            else -> Unit
        }
    }
    if (call.phase == Phase.Listening) return "Listening"
    if (call.microphone.lastTransition == MicrophoneReason.RETRY ||
        call.microphone.lastTransition == MicrophoneReason.SILENCE
    ) {
        return "Retry"
    }
    return "Gated"
}

internal fun microphoneTransitionText(reason: MicrophoneReason): String = when (reason) {
    MicrophoneReason.IDLE -> "None yet"
    MicrophoneReason.CALL_START -> "Call started"
    MicrophoneReason.LISTENING -> "Started listening"
    MicrophoneReason.SPEECH_ENDED -> "Speech ended"
    MicrophoneReason.PROCESSING -> "Processing turn"
    MicrophoneReason.PLAYBACK -> "Speech playback"
    MicrophoneReason.SILENCE -> "No speech detected"
    MicrophoneReason.AUTO_MUTED -> "Auto-muted after silence"
    MicrophoneReason.USER_MUTED -> "Muted by user"
    MicrophoneReason.USER_UNMUTED -> "Unmuted by user"
    MicrophoneReason.RETRY -> "Retrying capture"
    MicrophoneReason.AUDIO_PAUSED -> "Audio paused"
    MicrophoneReason.AUDIO_RESUMED -> "Audio resumed"
    MicrophoneReason.FAILURE -> "Recognition failed"
    MicrophoneReason.MONITORING -> "Natural monitor active"
}

private fun restartCountText(count: Int): String =
    if (count == 1) "1 restart" else "${count.coerceAtLeast(0)} restarts"

private fun failureRecoverabilityText(microphone: MicrophoneDiagnostics): String =
    when (microphone.lastFailureRecoverable) {
        true -> "Recoverable"
        false -> "Not recoverable"
        null -> if (microphone.lastTransition == MicrophoneReason.FAILURE) {
            "Unavailable"
        } else {
            "No failure recorded"
        }
    }
