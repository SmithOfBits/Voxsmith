package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Eligibility
import com.smithofbits.voxsmith.core.InterruptionDiagnostics
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus
import com.smithofbits.voxsmith.core.Line
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.PlaybackMode
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.TurnDiagnostics
import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private val SESSION_A = Session("ses-interrupt", "Interruption project", "/synthetic/work/interrupt", "prj-interrupt")
private val PLAYBACK = TurnDiagnostics(
    enabled = true, eligibility = Eligibility.ELIGIBLE, mode = PlaybackMode.STREAMING,
    firstTextMs = 400, firstPlayMs = 1400, finalMs = 2800, chunksPlayed = 3, settled = true, finished = true,
)
private val MONITORING = InterruptionDiagnostics(
    enabled = true, status = InterruptionStatus(
        stage = InterruptionStage.MONITORING, route = InterruptionRoute.EARPIECE,
        aecAvailable = true, aecActive = false, fallback = InterruptionFallback.ECHO, cpuMs = 45, monitoredMs = 5000,
    ),
    count = 2, detectionMs = 350, pauseMs = 120, recognitionMs = 480, cancellationMs = 90,
)
private val MISSING = InterruptionDiagnostics(
    enabled = true,
    status = InterruptionStatus(stage = InterruptionStage.UNAVAILABLE, fallback = InterruptionFallback.RECOGNIZER),
)
private val VERIFYING = MONITORING.copy(
    status = InterruptionStatus(
        stage = InterruptionStage.VERIFYING, route = InterruptionRoute.SPEAKER,
        aecAvailable = true, aecActive = true, cpuMs = 30, monitoredMs = 1500,
    ),
    count = 1, detectionMs = 300, pauseMs = 80, recognitionMs = 200, cancellationMs = 50,
)

private fun call(
    interruption: InterruptionDiagnostics, phase: Phase = Phase.Listening,
    muted: Boolean = false, request: Request? = null, transcript: List<Line> = emptyList(),
) = CallState(
    phase = phase, muted = muted, request = request, transcript = transcript, active = true,
    canStopSpeaking = phase == Phase.Speaking, diagnostics = PLAYBACK, interruption = interruption,
)

@Composable
private fun InterruptionCall(
    call: CallState, onEnd: () -> Unit = {}, onToggleMute: () -> Unit = {},
    onStopSpeaking: () -> Unit = {}, onReply: (Request, String) -> Unit = { _, _ -> },
) = CallScreen(
    session = SESSION_A, call = call, routes = emptyList(), selectedRoute = null,
    origin = ORIGIN, permissionNotice = null, onBack = {}, onStart = {}, onEnd = onEnd,
    onToggleMute = onToggleMute, onStopSpeaking = onStopSpeaking, onRoute = {},
    onReply = onReply, onOpenAppSettings = {},
)

@RunWith(AndroidJUnit4::class)
class InterruptionDiagnosticsUiInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun show(darkTheme: Boolean = false, content: @Composable () -> Unit) {
        compose.runOnUiThread { compose.activity.setContent { VoxsmithTheme(darkTheme = darkTheme) { content() } } }
        compose.waitForIdle()
    }
    private fun feedbackNode(label: String) = compose.onNode(
        hasText(label).and(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)),
    )
    private fun dialogText(text: String) = compose.onNode(hasText(text).and(hasAnyAncestor(isDialog())))
    private fun openDiagnostics() {
        compose.onNodeWithContentDescription("Playback diagnostics: Streaming · 1.4s").performClick()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
    }
    private fun closeDiagnostics() {
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Playback diagnostics").assertDoesNotExist()
    }
    private fun assertField(label: String, value: String) {
        dialogText(label).performScrollTo().assertIsDisplayed()
        dialogText(value).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun feedbackStagesHideDisabledAndPauseForMute() {
        val state = mutableStateOf(call(InterruptionDiagnostics(status = InterruptionStatus(stage = InterruptionStage.MONITORING))))
        show { InterruptionCall(state.value) }
        compose.onAllNodesWithText("Listening for interruption").assertCountEquals(0)
        compose.onAllNodesWithText("Interruption on").assertCountEquals(0)
        compose.onNodeWithText("Mute").assertIsDisplayed()
        compose.onNodeWithText("End").assertIsDisplayed()
        mapOf(
            InterruptionStage.IDLE to "Interruption on", InterruptionStage.STARTING to "Starting interruption monitoring…",
            InterruptionStage.MONITORING to "Listening for interruption", InterruptionStage.VERIFYING to "Checking interruption…",
            InterruptionStage.QUEUED to "Interruption queued · waiting for OpenCode",
            InterruptionStage.MUTED to "Interruption paused · muted",
            InterruptionStage.UNAVAILABLE to "Interruption unavailable · use manual Stop",
        ).forEach { (stage, label) ->
            val muted = stage == InterruptionStage.MUTED
            val phase = when (stage) {
                InterruptionStage.QUEUED -> Phase.Waiting
                InterruptionStage.MUTED -> Phase.Muted
                else -> Phase.Listening
            }
            compose.runOnUiThread {
                state.value = call(
                    InterruptionDiagnostics(enabled = true, status = InterruptionStatus(stage = stage)),
                    phase = phase,
                    muted = muted,
                )
            }
            compose.waitForIdle()
            feedbackNode(label).assertIsDisplayed()
            if (stage != InterruptionStage.MONITORING) {
                compose.onAllNodesWithText("Listening for interruption").assertCountEquals(0)
            }
        }
        compose.runOnUiThread {
            state.value = call(
                InterruptionDiagnostics(enabled = true, status = InterruptionStatus(stage = InterruptionStage.MONITORING)),
                phase = Phase.Muted, muted = true,
            )
        }
        compose.waitForIdle()
        feedbackNode("Interruption paused · muted").assertIsDisplayed()
        compose.onAllNodesWithText("Listening for interruption").assertCountEquals(0)
        compose.runOnUiThread {
            state.value = call(
                InterruptionDiagnostics(enabled = true, status = InterruptionStatus(stage = InterruptionStage.QUEUED)),
                phase = Phase.Muted, muted = true,
            )
        }
        compose.waitForIdle()
        feedbackNode("Interruption queued · unmute to continue").assertIsDisplayed()
    }
    @Test
    fun queuedFeedbackShowsWithPendingRequest() {
        val replies = mutableListOf<Pair<String, String>>()
        val request = Request("perm-1", "Allow tool?", "Synthetic detail", RequestKind.PERMISSION)
        show {
            InterruptionCall(
                call = call(
                    InterruptionDiagnostics(enabled = true, status = InterruptionStatus(stage = InterruptionStage.QUEUED)),
                    phase = Phase.Waiting, request = request,
                ),
                onReply = { req, answer -> replies += req.id to answer },
            )
        }
        feedbackNode("Interruption queued · waiting for OpenCode").assertIsDisplayed()
        compose.onNodeWithText("Allow tool?").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Allow once").performScrollTo().performClick()
        compose.onNodeWithText("Reject").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Stop speaking").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("perm-1" to "once"), replies) }
    }
    @Test
    fun narrowLayoutKeepsFeedbackAndFixedControlsAccessible() {
        val events = mutableListOf<String>()
        show {
            Box(Modifier.width(320.dp).fillMaxHeight()) {
                InterruptionCall(
                    call = call(
                        InterruptionDiagnostics(
                            enabled = true,
                            status = InterruptionStatus(
                                stage = InterruptionStage.UNAVAILABLE,
                                fallback = InterruptionFallback.UNSUPPORTED,
                            ),
                        ),
                        phase = Phase.Speaking,
                    ),
                    onToggleMute = { events += "mute" }, onStopSpeaking = { events += "stop" },
                    onEnd = { events += "end" },
                )
            }
        }
        feedbackNode("Interruption unavailable · use manual Stop").assertIsDisplayed()
        compose.onNodeWithText("Mute").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("End").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Stop speaking").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Audio").assertIsDisplayed()
        compose.onNodeWithText("Stop speaking").performClick()
        compose.onNodeWithText("Mute").performClick()
        compose.onNodeWithText("End").performClick()
        compose.runOnIdle { assertEquals(listOf("stop", "mute", "end"), events) }
    }
    @Test
    fun dialogShowsInterruptionDataAndPreservesOldDetailsAndPrivacy() {
        val prompt = "SYNTHETIC_PROMPT_ALPHA"
        val reply = "SYNTHETIC_REPLY_BETA"
        show {
            InterruptionCall(
                call = call(MONITORING, phase = Phase.Speaking, transcript = listOf(Line(true, prompt), Line(false, reply))),
            )
        }
        compose.onAllNodesWithText(prompt, substring = true).assertCountEquals(1)
        compose.onAllNodesWithText(reply, substring = true).assertCountEquals(1)
        openDiagnostics()
        mapOf(
            "Preference" to "Streaming on", "Actual mode" to "Streaming", "Completed speech chunks" to "3",
            "Natural interruption" to "On", "Stage" to "Monitoring",
            "Active method" to "Communication mic + echo check + on-device recognition verification",
            "Observed route" to "Earpiece", "AEC available" to "Available", "AEC active" to "Not active",
            "Fallback reason" to "Echo check failed", "Confirmed this call" to "2",
            "Last detected speech span" to "350 ms", "Last detection to pause call" to "120 ms",
            "Last detection to recognized" to "480 ms", "Last accepted to cancel" to "90 ms",
            "Last monitor worker CPU" to "45 ms", "Monitored duration" to "5.0s",
        ).forEach { (label, value) -> assertField(label, value) }
        dialogText(INTERRUPTION_DIAGNOSTICS_TIMING_NOTE).performScrollTo().assertIsDisplayed()
        listOf(prompt, reply, SESSION_A.title, SESSION_A.directory).forEach { text ->
            compose.onNode(hasText(text, substring = true).and(hasAnyAncestor(isDialog()))).assertDoesNotExist()
        }
        closeDiagnostics()
    }
    @Test
    fun missingValuesShowUnavailableAndFallbackIsOptional() {
        val state = mutableStateOf(call(MISSING, phase = Phase.Waiting))
        show { InterruptionCall(state.value) }
        openDiagnostics()
        listOf(
            "Natural interruption", "Stage", "Active method", "Observed route", "AEC available",
            "AEC active", "Confirmed this call", "Last detected speech span", "Last detection to pause call",
            "Last detection to recognized", "Last accepted to cancel", "Last monitor worker CPU", "Monitored duration",
        ).forEach { dialogText(it).performScrollTo().assertIsDisplayed() }
        assertField("Active method", "Unavailable · manual Stop fallback")
        assertField("Fallback reason", "On-device recognition unavailable")
        assertField("Confirmed this call", "0")
        compose.onAllNodesWithText("Unavailable").assertCountEquals(10)
        compose.runOnUiThread {
            state.value = call(MISSING.copy(status = MISSING.status.copy(fallback = null)), phase = Phase.Waiting)
        }
        compose.waitForIdle()
        dialogText("Fallback reason").assertDoesNotExist()
        closeDiagnostics()
    }
    @Test
    fun disabledDialogShowsCompactPreferenceOffWithoutUnavailableNoise() {
        show { InterruptionCall(call(InterruptionDiagnostics(), phase = Phase.Waiting)) }
        openDiagnostics()
        assertField("Natural interruption", "Off")
        assertField("Stage", "Idle")
        assertField("Active method", "Not active")
        compose.onAllNodesWithText("Unavailable").assertCountEquals(0)
        listOf("Observed route", "AEC available", "Fallback reason").forEach { dialogText(it).assertDoesNotExist() }
        dialogText(INTERRUPTION_DIAGNOSTICS_TIMING_NOTE).assertDoesNotExist()
        closeDiagnostics()
    }
    @Test
    fun feedbackAndDialogRenderInBothThemes() {
        val dark = mutableStateOf(false)
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = dark.value) { InterruptionCall(call(VERIFYING, phase = Phase.Speaking)) }
            }
        }
        compose.waitForIdle()
        feedbackNode("Checking interruption…").assertIsDisplayed()
        openDiagnostics()
        assertField("Stage", "Verifying")
        assertField("AEC available", "Available")
        assertField("AEC active", "Active")
        assertField("Monitored duration", "1.5s")
        compose.runOnUiThread { dark.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        assertField("Stage", "Verifying")
        closeDiagnostics()
        feedbackNode("Checking interruption…").assertIsDisplayed()
        compose.onNodeWithText("Mute").assertIsDisplayed()
    }
}
