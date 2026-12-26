package com.smithofbits.voxsmith.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoundEffect
import androidx.compose.ui.platform.SoundEffect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Eligibility
import com.smithofbits.voxsmith.core.PlaybackMode
import com.smithofbits.voxsmith.core.PlaybackReason
import com.smithofbits.voxsmith.core.TurnDiagnostics

internal const val PLAYBACK_DIAGNOSTICS_TIMING_NOTE =
    "Times are measured from prompt submission; completion is when the final reply arrived."

private val FALLBACK_REASONS = setOf(
    PlaybackReason.UNSUPPORTED_SERVER,
    PlaybackReason.CHECK_UNAVAILABLE,
    PlaybackReason.PREVIEW_UNAVAILABLE,
    PlaybackReason.AMBIGUOUS,
    PlaybackReason.PENDING_REQUEST,
    PlaybackReason.RECONNECT,
    PlaybackReason.CONFLICT,
    PlaybackReason.NO_STABLE_TEXT,
)

internal data class DiagnosticsField(val label: String, val value: String)

/**
 * Compact top-bar summary of the latest turn's playback path. It only claims streaming or
 * settled playback when the core reports that actual mode; stopped outcomes and finished
 * turns without playback take precedence while the details dialog preserves the real mode,
 * preference, and reason that occurred.
 */
internal fun playbackDiagnosticsLabel(diagnostics: TurnDiagnostics?): String {
    if (diagnostics == null) return "No response yet"
    val reason = diagnostics.reason
    if (diagnostics.stopped || reason == PlaybackReason.STOPPED) return "Stopped"
    if (diagnostics.finished && diagnostics.mode == PlaybackMode.NONE) return "No playback"
    if (diagnostics.mode == PlaybackMode.STREAMING) {
        if (reason != null && reason in FALLBACK_REASONS) return "Fallback"
        val firstPlay = diagnostics.firstPlayMs
        return if (firstPlay == null) "Streaming" else "Streaming · ${formatDiagnosticsTime(firstPlay)}"
    }
    if (diagnostics.mode == PlaybackMode.SETTLED) {
        val firstPlay = diagnostics.firstPlayMs
        return if (firstPlay == null) "Settled" else "Settled · ${formatDiagnosticsTime(firstPlay)}"
    }
    if (!diagnostics.enabled || reason == PlaybackReason.DISABLED) return "Disabled"
    if (reason == PlaybackReason.FINISHED_FIRST && diagnostics.settled) return "Preparing"
    if (reason != null && reason in FALLBACK_REASONS) return "Fallback"
    if (diagnostics.toolExecution) return "Tools used"
    if (diagnostics.eligibility == Eligibility.CHECKING) return "Checking"
    if (diagnostics.incrementalText) return "Text received"
    return "Waiting"
}

internal fun formatDiagnosticsTime(ms: Long?): String {
    if (ms == null) return "Unavailable"
    if (ms < 1000L) return "$ms ms"
    val tenths = (ms + 50L) / 100L
    return "${tenths / 10L}.${tenths % 10L}s"
}

internal fun playbackDiagnosticsFields(diagnostics: TurnDiagnostics): List<DiagnosticsField> = buildList {
    add(DiagnosticsField("Preference", if (diagnostics.enabled) "Streaming on" else "Streaming off"))
    add(DiagnosticsField("Actual mode", playbackModeText(diagnostics)))
    add(DiagnosticsField("Initial eligibility", eligibilityText(diagnostics.eligibility)))
    diagnostics.reason?.let { add(DiagnosticsField("Reason", playbackReasonText(it))) }
    if (diagnostics.stopped || diagnostics.reason == PlaybackReason.STOPPED) {
        add(DiagnosticsField("Stopped", "Yes"))
    }
    add(
        DiagnosticsField(
            "Incremental reception",
            if (diagnostics.incrementalText) "Received" else "Not received",
        ),
    )
    add(
        DiagnosticsField(
            "Tool execution",
            if (diagnostics.toolExecution) "Observed" else "Not observed",
        ),
    )
    add(DiagnosticsField("First text", formatDiagnosticsTime(diagnostics.firstTextMs)))
    add(DiagnosticsField("First playback", formatDiagnosticsTime(diagnostics.firstPlayMs)))
    add(DiagnosticsField("Completion", formatDiagnosticsTime(diagnostics.finalMs)))
    add(DiagnosticsField("Completed speech chunks", diagnostics.chunksPlayed.toString()))
}

private fun playbackModeText(diagnostics: TurnDiagnostics): String = when (diagnostics.mode) {
    PlaybackMode.NONE -> if (diagnostics.finished) "None" else "No playback yet"
    PlaybackMode.STREAMING -> "Streaming"
    PlaybackMode.SETTLED -> "Settled"
}

private fun eligibilityText(eligibility: Eligibility): String = when (eligibility) {
    Eligibility.NOT_CHECKED -> "Not checked"
    Eligibility.CHECKING -> "Checking"
    Eligibility.ELIGIBLE -> "Eligible"
    Eligibility.INELIGIBLE -> "Ineligible"
    Eligibility.UNKNOWN -> "Unknown"
}

private fun playbackReasonText(reason: PlaybackReason): String = when (reason) {
    PlaybackReason.DISABLED -> "Disabled in settings"
    PlaybackReason.TOOLS_AVAILABLE -> "Tools available"
    PlaybackReason.UNSUPPORTED_SERVER -> "Unsupported server version"
    PlaybackReason.CHECK_UNAVAILABLE -> "Eligibility check unavailable"
    PlaybackReason.PREVIEW_UNAVAILABLE -> "Preview unavailable"
    PlaybackReason.AMBIGUOUS -> "Ambiguous response"
    PlaybackReason.PENDING_REQUEST -> "Pending request"
    PlaybackReason.RECONNECT -> "Connection interrupted"
    PlaybackReason.CONFLICT -> "Reply changed"
    PlaybackReason.NO_STABLE_TEXT -> "No stable text"
    PlaybackReason.FINISHED_FIRST -> "Turn finished before playback"
    PlaybackReason.STOPPED -> "Playback stopped"
}

@Composable
internal fun PlaybackDiagnosticsButton(
    diagnostics: TurnDiagnostics?,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val label = playbackDiagnosticsLabel(diagnostics)
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp, maxWidth = 144.dp)
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "Playback diagnostics: $label"
                stateDescription = if (expanded) "Expanded" else "Collapsed"
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = cs.surfaceContainerHigh,
            contentColor = cs.onSurfaceVariant,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
internal fun PlaybackDiagnosticsDialog(
    call: CallState,
    onDismiss: () -> Unit,
    callSound: SoundEffect = LocalSoundEffect.current,
) {
    val cs = MaterialTheme.colorScheme
    val diagnostics = call.diagnostics
    val interruption = call.interruption
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerHigh,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = "Playback diagnostics",
                style = MaterialTheme.typography.headlineSmall,
                color = cs.onSurface,
            )
        },
        text = {
            val detailedInterruption = showsInterruptionDetails(interruption)
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (diagnostics == null) {
                    Text(
                        text = "No response yet. Details appear after a turn is accepted.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                    )
                } else {
                    playbackDiagnosticsFields(diagnostics).forEach { field ->
                        DiagnosticsFieldRow(field)
                    }
                    Text(
                        text = PLAYBACK_DIAGNOSTICS_TIMING_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Text(
                    text = "Interruption diagnostics",
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    modifier = Modifier.padding(top = 8.dp),
                )
                interruptionDiagnosticsFields(interruption).forEach { field ->
                    DiagnosticsFieldRow(field)
                }
                if (detailedInterruption) {
                    Text(
                        text = INTERRUPTION_DIAGNOSTICS_TIMING_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Text(
                    text = "Microphone diagnostics",
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.onSurface,
                    modifier = Modifier.padding(top = 8.dp),
                )
                microphoneDiagnosticsFields(call).forEach { field ->
                    DiagnosticsFieldRow(field)
                }
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalSoundEffect provides callSound) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = cs.primary),
                ) {
                    Text("Close", style = MaterialTheme.typography.labelLarge)
                }
            }
        },
    )
}

@Composable
private fun DiagnosticsFieldRow(field: DiagnosticsField) {
    val cs = MaterialTheme.colorScheme
    Column {
        Text(
            text = field.label,
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = field.value,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
        )
    }
}
