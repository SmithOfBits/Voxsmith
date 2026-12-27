package com.smithofbits.voxsmith.ui

import com.smithofbits.voxsmith.core.InterruptionDiagnostics
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InterruptionDiagnosticsUiTest {
    private val monitoring = InterruptionDiagnostics(
        enabled = true,
        status = InterruptionStatus(
            stage = InterruptionStage.MONITORING, route = InterruptionRoute.EARPIECE,
            aecAvailable = true, aecActive = false, fallback = InterruptionFallback.ECHO,
            cpuMs = 45, monitoredMs = 5000,
        ),
        count = 2, detectionMs = 350, pauseMs = 120, recognitionMs = 480, cancellationMs = 90,
    )
    private val method = "Communication mic + echo check + on-device recognition verification"

    private fun fields(d: InterruptionDiagnostics) =
        interruptionDiagnosticsFields(d).associate { it.label to it.value }
    private fun at(stage: InterruptionStage, enabled: Boolean = true) =
        InterruptionDiagnostics(enabled = enabled, status = InterruptionStatus(stage = stage))

    @Test
    fun feedbackHidesDisabledAndMapsEveryStage() {
        assertNull(interruptionFeedbackText(at(InterruptionStage.MONITORING, enabled = false)))
        val expected = mapOf(
            InterruptionStage.IDLE to "Interruption on",
            InterruptionStage.STARTING to "Starting interruption monitoring…",
            InterruptionStage.MONITORING to "Listening for interruption",
            InterruptionStage.VERIFYING to "Checking interruption…",
            InterruptionStage.QUEUED to "Interruption queued · waiting for OpenCode",
            InterruptionStage.MUTED to "Interruption paused · muted",
            InterruptionStage.UNAVAILABLE to "Interruption unavailable · use manual Stop",
        )
        assertEquals(InterruptionStage.entries.size, expected.size)
        expected.forEach { (stage, text) -> assertEquals(text, interruptionFeedbackText(at(stage))) }
        val listening = interruptionFeedbackText(monitoring)!!
        assertFalse(listening.contains("verif", ignoreCase = true))
        assertFalse(listening.contains("AEC", ignoreCase = true))
    }
    @Test
    fun mutedFeedbackPausesAndDefersQueuedWork() {
        listOf(
            InterruptionStage.IDLE, InterruptionStage.STARTING, InterruptionStage.MONITORING,
            InterruptionStage.VERIFYING, InterruptionStage.MUTED,
        ).forEach { stage ->
            val text = interruptionFeedbackText(at(stage), muted = true)!!
            assertTrue(text.contains("paused", ignoreCase = true))
            assertFalse(text.contains("Listening", ignoreCase = true))
            assertFalse(text.contains("Checking", ignoreCase = true))
        }
        assertEquals("Interruption queued · unmute to continue", interruptionFeedbackText(at(InterruptionStage.QUEUED), muted = true))
        assertEquals("Interruption unavailable · use manual Stop", interruptionFeedbackText(at(InterruptionStage.UNAVAILABLE), muted = true))
    }

    @Test
    fun detailsExposeOnlyActiveMethodForMonitoringOrVerifying() {
        assertEquals(
            mapOf(
                "Natural interruption" to "On", "Stage" to "Monitoring", "Active method" to method,
                "Observed route" to "Earpiece", "AEC available" to "Available", "AEC active" to "Not active",
                "Fallback reason" to "Echo check failed", "Confirmed this call" to "2",
                "Last detected speech span" to "350 ms", "Last detection to pause call" to "120 ms",
                "Last detection to recognized" to "480 ms", "Last accepted to cancel" to "90 ms",
                "Last monitor worker CPU" to "45 ms", "Monitored duration" to "5.0s",
            ),
            fields(monitoring),
        )
        assertFalse(method.contains("AEC", ignoreCase = true))
        assertFalse(method.contains("confirm", ignoreCase = true))
        listOf(InterruptionStage.IDLE, InterruptionStage.STARTING, InterruptionStage.QUEUED).forEach { stage ->
            assertEquals("Not active", fields(monitoring.copy(status = monitoring.status.copy(stage = stage)))["Active method"])
        }
        assertEquals(method, fields(monitoring.copy(status = monitoring.status.copy(stage = InterruptionStage.VERIFYING)))["Active method"])
        assertEquals("Unavailable · manual Stop fallback", fields(InterruptionDiagnostics(enabled = true, status = InterruptionStatus(stage = InterruptionStage.UNAVAILABLE, fallback = InterruptionFallback.ECHO)))["Active method"])
        assertEquals("Paused while muted", fields(monitoring.copy(status = monitoring.status.copy(stage = InterruptionStage.MUTED)))["Active method"])
    }
    @Test
    fun missingValuesRenderUnavailableAndFallbacksStayTruthful() {
        val missing = InterruptionDiagnostics(
            enabled = true,
            status = InterruptionStatus(stage = InterruptionStage.UNAVAILABLE, fallback = InterruptionFallback.RECOGNIZER),
        )
        val values = fields(missing)
        assertEquals("Unavailable", values["Stage"])
        listOf(
            "Observed route", "AEC available", "AEC active", "Last detected speech span",
            "Last detection to pause call", "Last detection to recognized", "Last accepted to cancel",
            "Last monitor worker CPU", "Monitored duration",
        ).forEach { assertEquals("Unavailable", values[it]) }
        assertEquals(10, values.values.count { it == "Unavailable" })
        assertEquals("Unavailable · manual Stop fallback", values["Active method"])
        assertEquals("On-device recognition unavailable", values["Fallback reason"])
        assertEquals("0", values["Confirmed this call"])
        val noFallback = fields(InterruptionDiagnostics(enabled = true))
        assertFalse(noFallback.containsKey("Fallback reason"))
        assertEquals("Unavailable", noFallback["Observed route"])
        assertEquals("Not active", noFallback["Active method"])
        val fallbacks = mapOf(
            InterruptionFallback.UNSUPPORTED to "Not supported on this device",
            InterruptionFallback.ROUTE to "Audio route unsupported",
            InterruptionFallback.REFERENCE to "Echo reference unavailable",
            InterruptionFallback.CAPTURE to "Interruption capture unavailable",
            InterruptionFallback.SILENCED to "Monitoring silenced",
            InterruptionFallback.RECOGNIZER to "On-device recognition unavailable",
            InterruptionFallback.AUDIO_NOT_READ to "Recognizer did not confirm buffered input",
            InterruptionFallback.ECHO to "Echo check failed", InterruptionFallback.TIMEOUT to "Monitoring timed out",
        )
        assertEquals(InterruptionFallback.entries.size, fallbacks.size)
        fallbacks.forEach { (fallback, text) ->
            assertEquals(text, fields(InterruptionDiagnostics(enabled = true, status = InterruptionStatus(fallback = fallback)))["Fallback reason"])
        }
    }
    @Test
    fun enumsAndBooleansMapToFixedPrivacySafeLabels() {
        val stages = mapOf(
            InterruptionStage.IDLE to "Idle", InterruptionStage.STARTING to "Starting",
            InterruptionStage.MONITORING to "Monitoring", InterruptionStage.VERIFYING to "Verifying",
            InterruptionStage.QUEUED to "Queued", InterruptionStage.MUTED to "Muted",
            InterruptionStage.UNAVAILABLE to "Unavailable",
        )
        assertEquals(InterruptionStage.entries.size, stages.size)
        stages.forEach { (stage, text) -> assertEquals(text, fields(at(stage))["Stage"]) }
        val routes = mapOf(
            InterruptionRoute.EARPIECE to "Earpiece", InterruptionRoute.SPEAKER to "Speaker",
            InterruptionRoute.OTHER to "Other",
            InterruptionRoute.BLUETOOTH_SCO to "Bluetooth headset",
            InterruptionRoute.BLUETOOTH_LE to "Bluetooth LE headset",
        )
        assertEquals(InterruptionRoute.entries.size, routes.size)
        routes.forEach { (route, text) ->
            assertEquals(text, fields(InterruptionDiagnostics(enabled = true, status = InterruptionStatus(route = route)))["Observed route"])
        }
        mapOf<Boolean?, String>(true to "Available", false to "Not available", null to "Unavailable").forEach { (value, text) ->
            assertEquals(text, fields(InterruptionDiagnostics(enabled = true, status = InterruptionStatus(aecAvailable = value)))["AEC available"])
        }
        mapOf<Boolean?, String>(true to "Active", false to "Not active", null to "Unavailable").forEach { (value, text) ->
            val status = if (value == null) {
                InterruptionStatus(stage = InterruptionStage.IDLE)
            } else {
                InterruptionStatus(
                    stage = InterruptionStage.MONITORING,
                    aecAvailable = true,
                    aecActive = value,
                )
            }
            assertEquals(text, fields(InterruptionDiagnostics(enabled = true, status = status))["AEC active"])
        }
    }
    @Test
    fun disabledPreferenceIsCompactAndTimingNoteIsHonest() {
        assertFalse(showsInterruptionDetails(InterruptionDiagnostics()))
        assertEquals(
            mapOf("Natural interruption" to "Off", "Stage" to "Idle", "Active method" to "Not active"),
            fields(InterruptionDiagnostics()),
        )
        val withData = InterruptionDiagnostics(
            status = InterruptionStatus(stage = InterruptionStage.UNAVAILABLE, fallback = InterruptionFallback.UNSUPPORTED),
        )
        assertTrue(showsInterruptionDetails(withData))
        val values = fields(withData)
        assertEquals("Off", values["Natural interruption"])
        assertEquals("Not supported on this device", values["Fallback reason"])
        assertEquals("Unavailable", values["Observed route"])
        assertNotEquals(PLAYBACK_DIAGNOSTICS_TIMING_NOTE, INTERRUPTION_DIAGNOSTICS_TIMING_NOTE)
        listOf(
            "separately", "prompt submission", "physical audibility", "captured frames",
            "software timings", "not audible silence", "does not prove echo removal",
        ).forEach { phrase ->
            assertTrue("missing $phrase", INTERRUPTION_DIAGNOSTICS_TIMING_NOTE.contains(phrase, ignoreCase = true))
        }
        assertFalse(INTERRUPTION_DIAGNOSTICS_TIMING_NOTE.contains("confirmed AEC", ignoreCase = true))
    }
}
