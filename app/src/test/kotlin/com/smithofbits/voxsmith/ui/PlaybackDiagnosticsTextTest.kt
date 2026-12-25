package com.smithofbits.voxsmith.ui

import com.smithofbits.voxsmith.core.Eligibility
import com.smithofbits.voxsmith.core.PlaybackMode
import com.smithofbits.voxsmith.core.PlaybackReason
import com.smithofbits.voxsmith.core.TurnDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlaybackDiagnosticsTextTest {
    private fun diagnostics(
        enabled: Boolean = true, eligibility: Eligibility = Eligibility.ELIGIBLE,
        mode: PlaybackMode = PlaybackMode.NONE, reason: PlaybackReason? = null,
        incrementalText: Boolean = false, toolExecution: Boolean = false,
        firstTextMs: Long? = null, firstPlayMs: Long? = null, finalMs: Long? = null,
        chunksPlayed: Int = 0, settled: Boolean = false, finished: Boolean = false,
        stopped: Boolean = false,
    ) = TurnDiagnostics(
        enabled, eligibility, mode, reason, incrementalText, toolExecution,
        firstTextMs, firstPlayMs, finalMs, chunksPlayed, settled, finished, stopped,
    )

    private fun fieldsFor(d: TurnDiagnostics): Map<String, String> =
        playbackDiagnosticsFields(d).associate { it.label to it.value }

    private fun reasonDiagnostics(reason: PlaybackReason): TurnDiagnostics = when (reason) {
        PlaybackReason.DISABLED ->
            diagnostics(enabled = false, eligibility = Eligibility.NOT_CHECKED, reason = reason)
        PlaybackReason.TOOLS_AVAILABLE, PlaybackReason.UNSUPPORTED_SERVER, PlaybackReason.PENDING_REQUEST ->
            diagnostics(eligibility = Eligibility.INELIGIBLE, reason = reason)
        PlaybackReason.STOPPED ->
            diagnostics(reason = reason, stopped = true)
        PlaybackReason.FINISHED_FIRST ->
            diagnostics(reason = reason, finalMs = 1200, settled = true)
        else ->
            diagnostics(eligibility = Eligibility.UNKNOWN, reason = reason)
    }

    private val disabled = diagnostics(
        enabled = false, eligibility = Eligibility.NOT_CHECKED, reason = PlaybackReason.DISABLED,
    )
    private val stoppedDisabled = disabled.copy(stopped = true)
    private val settledPlayback = diagnostics(
        mode = PlaybackMode.SETTLED, reason = PlaybackReason.FINISHED_FIRST,
        finalMs = 1500, firstPlayMs = 4100, settled = true,
    )
    private val disabledSettled = diagnostics(
        enabled = false, eligibility = Eligibility.NOT_CHECKED, mode = PlaybackMode.SETTLED,
        reason = PlaybackReason.DISABLED, finalMs = 1800, firstPlayMs = 4100,
        settled = true, finished = true,
    )
    private val partialPlayback = diagnostics(
        mode = PlaybackMode.STREAMING, reason = PlaybackReason.CONFLICT, incrementalText = true,
        firstTextMs = 400, firstPlayMs = 1400, finalMs = 2600, chunksPlayed = 2, settled = true,
    )
    private val finishedNoPlayback = diagnostics(
        enabled = false, eligibility = Eligibility.NOT_CHECKED, reason = PlaybackReason.DISABLED,
        finalMs = 1200, settled = true, finished = true,
    )

    @Test
    fun labelsCoverTruthfulStatesAndNeverOverclaimModes() {
        val cases = listOf(
            null to "No response yet",
            disabled to "Disabled",
            diagnostics() to "Waiting",
            diagnostics(eligibility = Eligibility.CHECKING) to "Checking",
            diagnostics(reason = PlaybackReason.FINISHED_FIRST, finalMs = 1200, settled = true) to "Preparing",
            diagnostics(incrementalText = true, firstTextMs = 400) to "Text received",
            diagnostics(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE, toolExecution = true) to "Tools used",
            diagnostics(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE) to "Waiting",
            reasonDiagnostics(PlaybackReason.CHECK_UNAVAILABLE) to "Fallback",
            stoppedDisabled to "Stopped",
            diagnostics(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE, stopped = true) to "Stopped",
            finishedNoPlayback to "No playback",
            diagnostics(
                eligibility = Eligibility.UNKNOWN, reason = PlaybackReason.CHECK_UNAVAILABLE,
                finalMs = 1200, settled = true, finished = true,
            ) to "No playback",
            diagnostics(
                reason = PlaybackReason.FINISHED_FIRST, finalMs = 1200, settled = true, finished = true,
            ) to "No playback",
            finishedNoPlayback.copy(stopped = true) to "Stopped",
            diagnostics(mode = PlaybackMode.STREAMING, firstPlayMs = 1400) to "Streaming · 1.4s",
            diagnostics(mode = PlaybackMode.STREAMING, firstPlayMs = 430) to "Streaming · 430 ms",
            partialPlayback.copy(reason = PlaybackReason.STOPPED, stopped = true) to "Stopped",
            partialPlayback to "Fallback",
            settledPlayback to "Settled · 4.1s",
            disabledSettled to "Settled · 4.1s",
            settledPlayback.copy(reason = PlaybackReason.STOPPED, stopped = true) to "Stopped",
        )
        cases.forEach { (fixture, expected) ->
            val label = playbackDiagnosticsLabel(fixture)
            assertEquals(expected, label)
            if (fixture?.mode != PlaybackMode.STREAMING) {
                assertFalse("$label must not claim streaming", label.contains("Streaming"))
            }
            if (fixture?.mode != PlaybackMode.SETTLED) {
                assertFalse("$label must not claim settled", label.contains("Settled"))
            }
        }
    }

    @Test
    fun fallbackReasonsProduceFallback() {
        listOf(
            PlaybackReason.UNSUPPORTED_SERVER, PlaybackReason.CHECK_UNAVAILABLE,
            PlaybackReason.PREVIEW_UNAVAILABLE, PlaybackReason.AMBIGUOUS,
            PlaybackReason.PENDING_REQUEST, PlaybackReason.RECONNECT,
            PlaybackReason.CONFLICT, PlaybackReason.NO_STABLE_TEXT,
        ).forEach { reason ->
            assertEquals(reason.name, "Fallback", playbackDiagnosticsLabel(reasonDiagnostics(reason)))
        }
    }

    @Test
    fun detailsExposeOnlyTruthfulValues() {
        val streaming = diagnostics(
            mode = PlaybackMode.STREAMING, incrementalText = true,
            firstTextMs = 420, firstPlayMs = 1400, finalMs = 2800, chunksPlayed = 2, settled = true,
        )
        assertEquals(
            linkedMapOf(
                "Preference" to "Streaming on",
                "Actual mode" to "Streaming",
                "Initial eligibility" to "Eligible",
                "Incremental reception" to "Received",
                "Tool execution" to "Not observed",
                "First text" to "420 ms",
                "First playback" to "1.4s",
                "Completion" to "2.8s",
                "Completed speech chunks" to "2",
            ),
            fieldsFor(streaming),
        )
        val withReason = reasonDiagnostics(PlaybackReason.TOOLS_AVAILABLE).copy(toolExecution = true)
        assertEquals("Tools available", fieldsFor(withReason)["Reason"])
        assertEquals("Observed", fieldsFor(withReason)["Tool execution"])
        assertEquals("Not received", fieldsFor(withReason)["Incremental reception"])

        assertEquals(
            linkedMapOf(
                "Preference" to "Streaming off",
                "Actual mode" to "No playback yet",
                "Initial eligibility" to "Not checked",
                "Reason" to "Disabled in settings",
                "Incremental reception" to "Not received",
                "Tool execution" to "Not observed",
                "First text" to "Unavailable",
                "First playback" to "Unavailable",
                "Completion" to "Unavailable",
                "Completed speech chunks" to "0",
            ),
            fieldsFor(disabled),
        )
    }

    @Test
    fun detailsMapModesEligibilityAndReasonsTruthfully() {
        assertEquals("No playback yet", fieldsFor(diagnostics())["Actual mode"])
        assertEquals("None", fieldsFor(diagnostics(finished = true))["Actual mode"])
        assertEquals("Streaming", fieldsFor(diagnostics(mode = PlaybackMode.STREAMING, firstPlayMs = 1400))["Actual mode"])
        assertEquals("Settled", fieldsFor(settledPlayback)["Actual mode"])

        val eligibilityCases = mapOf(
            Eligibility.NOT_CHECKED to disabled,
            Eligibility.CHECKING to diagnostics(eligibility = Eligibility.CHECKING),
            Eligibility.ELIGIBLE to diagnostics(),
            Eligibility.INELIGIBLE to reasonDiagnostics(PlaybackReason.TOOLS_AVAILABLE),
            Eligibility.UNKNOWN to reasonDiagnostics(PlaybackReason.CHECK_UNAVAILABLE),
        )
        val expectedEligibility = mapOf(
            Eligibility.NOT_CHECKED to "Not checked", Eligibility.CHECKING to "Checking",
            Eligibility.ELIGIBLE to "Eligible", Eligibility.INELIGIBLE to "Ineligible",
            Eligibility.UNKNOWN to "Unknown",
        )
        eligibilityCases.forEach { (eligibility, fixture) ->
            assertEquals(expectedEligibility[eligibility], fieldsFor(fixture)["Initial eligibility"])
        }

        val expectedReasons = mapOf(
            PlaybackReason.DISABLED to "Disabled in settings",
            PlaybackReason.TOOLS_AVAILABLE to "Tools available",
            PlaybackReason.UNSUPPORTED_SERVER to "Unsupported server version",
            PlaybackReason.CHECK_UNAVAILABLE to "Eligibility check unavailable",
            PlaybackReason.PREVIEW_UNAVAILABLE to "Preview unavailable",
            PlaybackReason.AMBIGUOUS to "Ambiguous response",
            PlaybackReason.PENDING_REQUEST to "Pending request",
            PlaybackReason.RECONNECT to "Connection interrupted",
            PlaybackReason.CONFLICT to "Reply changed",
            PlaybackReason.NO_STABLE_TEXT to "No stable text",
            PlaybackReason.FINISHED_FIRST to "Turn finished before playback",
            PlaybackReason.STOPPED to "Playback stopped",
        )
        expectedReasons.forEach { (reason, text) ->
            assertEquals(reason.name, text, fieldsFor(reasonDiagnostics(reason))["Reason"])
        }
        assertEquals(PlaybackReason.entries.size, expectedReasons.size)
    }

    @Test
    fun stoppedFlagPreservesModeReasonAndReportsStop() {
        val gate = reasonDiagnostics(PlaybackReason.TOOLS_AVAILABLE).copy(stopped = true, toolExecution = true)
        assertEquals("Stopped", playbackDiagnosticsLabel(gate))
        assertEquals(
            listOf(
                "Preference", "Actual mode", "Initial eligibility", "Reason", "Stopped",
                "Incremental reception", "Tool execution", "First text", "First playback",
                "Completion", "Completed speech chunks",
            ),
            playbackDiagnosticsFields(gate).map { it.label },
        )
        assertEquals("No playback yet", fieldsFor(gate)["Actual mode"])
        assertEquals("Tools available", fieldsFor(gate)["Reason"])
        assertEquals("Observed", fieldsFor(gate)["Tool execution"])
        assertEquals("Yes", fieldsFor(gate)["Stopped"])

        val partial = partialPlayback.copy(stopped = true)
        assertEquals("Stopped", playbackDiagnosticsLabel(partial))
        assertEquals("Streaming", fieldsFor(partial)["Actual mode"])
        assertEquals("Reply changed", fieldsFor(partial)["Reason"])
        assertEquals("Yes", fieldsFor(partial)["Stopped"])

        val stoppedSettled = disabledSettled.copy(stopped = true)
        assertEquals("Stopped", playbackDiagnosticsLabel(stoppedSettled))
        assertEquals("Streaming off", fieldsFor(stoppedSettled)["Preference"])
        assertEquals("Settled", fieldsFor(stoppedSettled)["Actual mode"])
        assertEquals("Disabled in settings", fieldsFor(stoppedSettled)["Reason"])
        assertEquals("4.1s", fieldsFor(stoppedSettled)["First playback"])
        assertEquals("Yes", fieldsFor(stoppedSettled)["Stopped"])
        assertFalse(fieldsFor(settledPlayback).containsKey("Stopped"))
    }

    @Test
    fun durationsUseUnavailableForMissingValuesAndFormatRealTimes() {
        assertEquals("Unavailable", formatDiagnosticsTime(null))
        assertEquals("0 ms", formatDiagnosticsTime(0))
        assertEquals("420 ms", formatDiagnosticsTime(420))
        assertEquals("999 ms", formatDiagnosticsTime(999))
        assertEquals("1.0s", formatDiagnosticsTime(1000))
        assertEquals("1.4s", formatDiagnosticsTime(1400))
        assertEquals("2.8s", formatDiagnosticsTime(2800))
        assertEquals("10.0s", formatDiagnosticsTime(10000))
    }
}
