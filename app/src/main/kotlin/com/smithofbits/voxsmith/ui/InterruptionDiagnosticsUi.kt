package com.smithofbits.voxsmith.ui

import com.smithofbits.voxsmith.core.InterruptionDiagnostics
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage

internal const val INTERRUPTION_DIAGNOSTICS_TIMING_NOTE =
    "Interruption timings are measured separately from prompt submission and do not prove physical audibility. " +
        "Detection uses captured frames. Pause and cancellation are software timings, not audible silence. " +
        "AEC activation does not prove echo removal."

/**
 * True when interruption details should include the full status and timing fields.
 * A disabled, untouched preference stays compact so opening the dialog never adds
 * "Unavailable" placeholders for a feature the user has not enabled.
 */
internal fun showsInterruptionDetails(diagnostics: InterruptionDiagnostics): Boolean =
    diagnostics.enabled || diagnostics != InterruptionDiagnostics()

/**
 * Single-line feedback shown near the fixed call controls. Returns null when the
 * preference is off so disabled calls pay no layout cost. Muted calls never claim
 * to be listening, and queued work remains visible even while muted or when a
 * permission/form request is displayed elsewhere on the call screen.
 */
internal fun interruptionFeedbackText(
    interruption: InterruptionDiagnostics,
    muted: Boolean = false,
): String? {
    if (!interruption.enabled) return null
    val stage = interruption.status.stage
    if (muted) {
        return when (stage) {
            InterruptionStage.QUEUED -> "Interruption queued · unmute to continue"
            InterruptionStage.UNAVAILABLE -> "Interruption unavailable · use manual Stop"
            else -> "Interruption paused · muted"
        }
    }
    return when (stage) {
        InterruptionStage.IDLE -> "Interruption on"
        InterruptionStage.STARTING -> "Starting interruption monitoring…"
        InterruptionStage.MONITORING -> "Listening for interruption"
        InterruptionStage.VERIFYING -> "Checking interruption…"
        InterruptionStage.QUEUED -> "Interruption queued · waiting for OpenCode"
        InterruptionStage.MUTED -> "Interruption paused · muted"
        InterruptionStage.UNAVAILABLE -> "Interruption unavailable · use manual Stop"
    }
}

/**
 * Dialog rows for natural interruption. Labels and values are fixed, privacy-safe
 * strings derived only from categories, booleans, counts, and millisecond durations.
 * No route names/IDs, device details, prompt/reply text, or credentials are read.
 */
internal fun interruptionDiagnosticsFields(
    diagnostics: InterruptionDiagnostics,
): List<DiagnosticsField> {
    val status = diagnostics.status
    val fields = mutableListOf(
        DiagnosticsField("Natural interruption", if (diagnostics.enabled) "On" else "Off"),
    )
    if (!showsInterruptionDetails(diagnostics)) {
        fields += DiagnosticsField("Stage", "Idle")
        fields += DiagnosticsField("Active method", "Not active")
        return fields
    }
    fields += DiagnosticsField("Stage", interruptionStageText(status.stage))
    fields += DiagnosticsField("Active method", interruptionMethodText(diagnostics))
    fields += DiagnosticsField("Observed route", interruptionRouteText(status.route))
    fields += DiagnosticsField("AEC available", interruptionAvailabilityText(status.aecAvailable))
    fields += DiagnosticsField("AEC active", interruptionActivationText(status.aecActive))
    status.fallback?.let { fallback ->
        fields += DiagnosticsField("Fallback reason", interruptionFallbackText(fallback))
    }
    fields += DiagnosticsField("Confirmed this call", diagnostics.count.toString())
    fields += DiagnosticsField("Last detected speech span", formatDiagnosticsTime(diagnostics.detectionMs))
    fields += DiagnosticsField("Last detection to pause call", formatDiagnosticsTime(diagnostics.pauseMs))
    fields += DiagnosticsField("Last detection to recognized", formatDiagnosticsTime(diagnostics.recognitionMs))
    fields += DiagnosticsField("Last accepted to cancel", formatDiagnosticsTime(diagnostics.cancellationMs))
    fields += DiagnosticsField("Last monitor worker CPU", formatDiagnosticsTime(status.cpuMs))
    fields += DiagnosticsField("Monitored duration", formatDiagnosticsTime(status.monitoredMs))
    return fields
}

private fun interruptionStageText(stage: InterruptionStage): String = when (stage) {
    InterruptionStage.IDLE -> "Idle"
    InterruptionStage.STARTING -> "Starting"
    InterruptionStage.MONITORING -> "Monitoring"
    InterruptionStage.VERIFYING -> "Verifying"
    InterruptionStage.QUEUED -> "Queued"
    InterruptionStage.MUTED -> "Muted"
    InterruptionStage.UNAVAILABLE -> "Unavailable"
}

private fun interruptionMethodText(diagnostics: InterruptionDiagnostics): String = when {
    !diagnostics.enabled -> "Not active"
    diagnostics.status.stage == InterruptionStage.UNAVAILABLE -> "Unavailable · manual Stop fallback"
    diagnostics.status.stage == InterruptionStage.MUTED -> "Paused while muted"
    diagnostics.status.stage == InterruptionStage.MONITORING ||
        diagnostics.status.stage == InterruptionStage.VERIFYING ->
        "Communication mic + echo check + on-device recognition verification"
    else -> "Not active"
}

private fun interruptionRouteText(route: InterruptionRoute?): String = when (route) {
    InterruptionRoute.EARPIECE -> "Earpiece"
    InterruptionRoute.SPEAKER -> "Speaker"
    InterruptionRoute.OTHER -> "Other"
    InterruptionRoute.BLUETOOTH_SCO -> "Bluetooth headset"
    InterruptionRoute.BLUETOOTH_LE -> "Bluetooth LE headset"
    null -> "Unavailable"
}

private fun interruptionAvailabilityText(available: Boolean?): String = when (available) {
    true -> "Available"
    false -> "Not available"
    null -> "Unavailable"
}

private fun interruptionActivationText(active: Boolean?): String = when (active) {
    true -> "Active"
    false -> "Not active"
    null -> "Unavailable"
}

private fun interruptionFallbackText(fallback: InterruptionFallback): String = when (fallback) {
    InterruptionFallback.UNSUPPORTED -> "Not supported on this device"
    InterruptionFallback.ROUTE -> "Audio route unsupported"
    InterruptionFallback.REFERENCE -> "Echo reference unavailable"
    InterruptionFallback.CAPTURE -> "Interruption capture unavailable"
    InterruptionFallback.SILENCED -> "Monitoring silenced"
    InterruptionFallback.RECOGNIZER -> "On-device recognition unavailable"
    InterruptionFallback.AUDIO_NOT_READ -> "Recognizer did not confirm buffered input"
    InterruptionFallback.ECHO -> "Echo check failed"
    InterruptionFallback.TIMEOUT -> "Monitoring timed out"
}
