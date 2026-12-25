package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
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
import com.smithofbits.voxsmith.core.Line
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.PlaybackMode
import com.smithofbits.voxsmith.core.PlaybackReason
import com.smithofbits.voxsmith.core.TurnDiagnostics
import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private const val TIMING_NOTE =
    "Times are measured from prompt submission; completion is when the final reply arrived."
private val SESSION_A = Session("ses-diag", "Diagnostics project", "/synthetic/work/diag", "prj-diag")

private fun playback(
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

/** MainActivity sets its own content in onCreate, so drive activity.setContent for restoration tests. */
private class ActivityContentRule(
    private val rule: ComposeContentTestRule,
    private val activity: MainActivity,
) : ComposeContentTestRule by rule {
    override fun setContent(composable: @Composable () -> Unit) {
        rule.runOnUiThread {
            activity.setContent {
                VoxsmithTheme(darkTheme = false) { composable() }
            }
        }
        rule.waitForIdle()
    }
}

@Composable
private fun DiagnosticsCall(
    call: CallState,
    onBack: () -> Unit = {},
    onEnd: () -> Unit = {},
    onToggleMute: () -> Unit = {},
    onStopSpeaking: () -> Unit = {},
) = CallScreen(
    session = SESSION_A, call = call, routes = emptyList(), selectedRoute = null,
    origin = ORIGIN, permissionNotice = null, onBack = onBack, onStart = {}, onEnd = onEnd,
    onToggleMute = onToggleMute, onStopSpeaking = onStopSpeaking, onRoute = {},
    onReply = { _, _ -> }, onOpenAppSettings = {},
)

@RunWith(AndroidJUnit4::class)
class PlaybackDiagnosticsTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val disabled = playback(
        enabled = false, eligibility = Eligibility.NOT_CHECKED, reason = PlaybackReason.DISABLED,
    )
    private val disabledSettled = playback(
        enabled = false, eligibility = Eligibility.NOT_CHECKED, mode = PlaybackMode.SETTLED,
        reason = PlaybackReason.DISABLED, finalMs = 1800, firstPlayMs = 4100,
        chunksPlayed = 4, settled = true, finished = true,
    )
    private val partialPlayback = playback(
        mode = PlaybackMode.STREAMING, reason = PlaybackReason.CONFLICT, incrementalText = true,
        firstTextMs = 400, firstPlayMs = 1400, finalMs = 2600, chunksPlayed = 2, settled = true,
    )
    private val toolSettled = playback(
        eligibility = Eligibility.INELIGIBLE, mode = PlaybackMode.SETTLED,
        reason = PlaybackReason.TOOLS_AVAILABLE, finalMs = 1800, firstPlayMs = 4100, settled = true,
    )

    private fun show(darkTheme: Boolean = false, content: @Composable () -> Unit) {
        compose.runOnUiThread {
            compose.activity.setContent { VoxsmithTheme(darkTheme = darkTheme) { content() } }
        }
        compose.waitForIdle()
    }

    private fun showCall(call: CallState) = show { DiagnosticsCall(call = call) }

    private fun assertMinTouchTarget(description: String) {
        val node = compose.onNodeWithContentDescription(description).fetchSemanticsNode()
        val minPx = with(compose.density) { 48.dp.toPx() }
        assertTrue("$description width ${node.size.width}px < $minPx px", node.size.width >= minPx)
        assertTrue("$description height ${node.size.height}px < $minPx px", node.size.height >= minPx)
    }

    private fun chip(label: String) =
        compose.onNodeWithContentDescription("Playback diagnostics: $label")

    private fun assertChip(label: String) = chip(label).assertIsDisplayed().assertHasClickAction()

    private fun openDiagnostics(label: String) {
        assertChip(label)
        chip(label).performClick()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
    }

    private fun closeDiagnostics() {
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Playback diagnostics").assertDoesNotExist()
    }

    private fun dialogText(text: String) =
        compose.onNode(hasText(text).and(hasAnyAncestor(isDialog())))

    private fun assertFields(vararg fields: Pair<String, String>) {
        fields.forEach { (label, value) ->
            dialogText(label).performScrollTo().assertIsDisplayed()
            dialogText(value).performScrollTo().assertIsDisplayed()
        }
    }

    private fun assertUnavailableCount(expected: Int) {
        compose.onAllNodesWithText("Unavailable").assertCountEquals(expected)
    }

    @Test
    fun noResponseYetBeforeFirstTurnAndInactiveCallHasNoLabel() {
        val call = mutableStateOf(CallState(active = true, phase = Phase.Waiting))
        show { DiagnosticsCall(call = call.value) }

        assertMinTouchTarget("Playback diagnostics: No response yet")
        chip("No response yet").performClick()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        compose.onNodeWithText("No response yet. Details appear after a turn is accepted.").assertIsDisplayed()
        compose.onNodeWithText("Preference").assertDoesNotExist()
        closeDiagnostics()

        compose.runOnUiThread { call.value = CallState(active = false, phase = Phase.Ready) }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Playback diagnostics", substring = true).assertCountEquals(0)
    }

    @Test
    fun topBarLabelsCoverDistinctStates() {
        val diag = mutableStateOf<TurnDiagnostics?>(null)
        show { DiagnosticsCall(CallState(active = true, phase = Phase.Waiting, diagnostics = diag.value)) }
        val steps = listOf<Pair<TurnDiagnostics?, String>>(
            null to "No response yet",
            disabled to "Disabled",
            playback(eligibility = Eligibility.CHECKING) to "Checking",
            playback(incrementalText = true, firstTextMs = 400) to "Text received",
            playback(reason = PlaybackReason.FINISHED_FIRST, finalMs = 1200, settled = true) to "Preparing",
            playback(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE, toolExecution = true) to "Tools used",
            playback(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE) to "Waiting",
            playback(eligibility = Eligibility.UNKNOWN, reason = PlaybackReason.CHECK_UNAVAILABLE) to "Fallback",
            disabled.copy(finalMs = 1200, settled = true, finished = true, stopped = true) to "Stopped",
            disabled.copy(mode = PlaybackMode.SETTLED, finalMs = 1800, firstPlayMs = 4100, settled = true, finished = true, stopped = true) to "Stopped",
            disabled.copy(finalMs = 1200, settled = true, finished = true) to "No playback",
            playback(mode = PlaybackMode.STREAMING, firstPlayMs = 1400) to "Streaming · 1.4s",
            playback(mode = PlaybackMode.STREAMING, firstPlayMs = 430) to "Streaming · 430 ms",
            toolSettled.copy(finished = true) to "Settled · 4.1s",
        )
        steps.forEach { (value, label) ->
            compose.runOnUiThread { diag.value = value }
            compose.waitForIdle()
            assertChip(label)
        }
        assertMinTouchTarget("Playback diagnostics: Settled · 4.1s")
    }

    @Test
    fun streamingDetailsShowAllFieldsAndScroll() {
        val diagnostics = playback(
            mode = PlaybackMode.STREAMING, incrementalText = true, firstTextMs = 420,
            firstPlayMs = 1400, finalMs = 2800, chunksPlayed = 2, settled = true,
        )
        showCall(CallState(active = true, phase = Phase.Waiting, diagnostics = diagnostics))
        assertMinTouchTarget("Playback diagnostics: Streaming · 1.4s")
        openDiagnostics("Streaming · 1.4s")
        assertFields(
            "Preference" to "Streaming on", "Actual mode" to "Streaming",
            "Initial eligibility" to "Eligible", "Incremental reception" to "Received",
            "Tool execution" to "Not observed", "First text" to "420 ms",
            "First playback" to "1.4s", "Completion" to "2.8s", "Completed speech chunks" to "2",
        )
        dialogText("Reason").assertDoesNotExist()
        compose.onNodeWithText(TIMING_NOTE).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Settled").assertCountEquals(0)
        closeDiagnostics()
    }

    @Test
    fun noneModeMissingValuesAndEligibilityWithoutPlayback() {
        val diag = mutableStateOf<TurnDiagnostics?>(null)
        show { DiagnosticsCall(CallState(active = true, phase = Phase.Waiting, diagnostics = diag.value)) }
        val cases = listOf(
            Triple(playback(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE), "Waiting", "Ineligible" to "Tools available"),
            Triple(playback(eligibility = Eligibility.UNKNOWN, reason = PlaybackReason.CHECK_UNAVAILABLE), "Fallback", "Unknown" to "Eligibility check unavailable"),
        )
        cases.forEach { (fixture, label, eligibilityReason) ->
            compose.runOnUiThread { diag.value = fixture }
            compose.waitForIdle()
            openDiagnostics(label)
            assertFields(
                "Preference" to "Streaming on", "Actual mode" to "No playback yet",
                "Initial eligibility" to eligibilityReason.first, "Reason" to eligibilityReason.second,
                "Incremental reception" to "Not received", "Tool execution" to "Not observed",
            )
            compose.onNodeWithText("First text").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("First playback").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Completion").performScrollTo().assertIsDisplayed()
            assertUnavailableCount(3)
            compose.onAllNodesWithText("0 ms").assertCountEquals(0)
            compose.onAllNodesWithText("0.0s").assertCountEquals(0)
            compose.onAllNodesWithText("Tools used").assertCountEquals(0)
            compose.onAllNodesWithText("Settled").assertCountEquals(0)
            assertFields("Completed speech chunks" to "0")
            closeDiagnostics()
        }
    }

    @Test
    fun finishedTurnWithoutPlaybackPrioritizesNoPlaybackAndKeepsDetails() {
        showCall(CallState(active = true, phase = Phase.Waiting, diagnostics = disabled.copy(finalMs = 1200, settled = true, finished = true)))
        openDiagnostics("No playback")
        assertFields(
            "Preference" to "Streaming off", "Actual mode" to "None",
            "Initial eligibility" to "Not checked", "Reason" to "Disabled in settings",
            "Incremental reception" to "Not received", "Tool execution" to "Not observed",
            "Completion" to "1.2s",
        )
        assertUnavailableCount(2)
        assertFields("Completed speech chunks" to "0")
    }

    @Test
    fun settledPlaybackShowsElapsedTimeEvenWhenPreferenceOff() {
        showCall(CallState(active = true, phase = Phase.Speaking, diagnostics = disabledSettled))
        openDiagnostics("Settled · 4.1s")
        assertFields(
            "Preference" to "Streaming off", "Actual mode" to "Settled",
            "Initial eligibility" to "Not checked", "Reason" to "Disabled in settings",
            "First playback" to "4.1s", "Completion" to "1.8s", "Completed speech chunks" to "4",
        )
    }

    @Test
    fun stoppedFlagPreservesRealModeReasonAndPrecedence() {
        val state = mutableStateOf(CallState(active = true, phase = Phase.Waiting, diagnostics = partialPlayback))
        show { DiagnosticsCall(call = state.value) }
        fun update(value: TurnDiagnostics) {
            compose.runOnUiThread { state.value = state.value.copy(diagnostics = value) }
            compose.waitForIdle()
        }

        openDiagnostics("Fallback")
        assertFields("Actual mode" to "Streaming", "Reason" to "Reply changed")
        dialogText("Stopped").assertDoesNotExist()
        closeDiagnostics()

        update(partialPlayback.copy(stopped = true))
        openDiagnostics("Stopped")
        assertFields(
            "Actual mode" to "Streaming", "Reason" to "Reply changed",
            "Stopped" to "Yes", "First playback" to "1.4s", "Completed speech chunks" to "2",
        )
        closeDiagnostics()

        update(playback(eligibility = Eligibility.INELIGIBLE, reason = PlaybackReason.TOOLS_AVAILABLE, toolExecution = true, stopped = true))
        openDiagnostics("Stopped")
        assertFields(
            "Preference" to "Streaming on", "Actual mode" to "No playback yet",
            "Initial eligibility" to "Ineligible", "Reason" to "Tools available",
            "Stopped" to "Yes", "Tool execution" to "Observed",
        )
        closeDiagnostics()

        update(disabledSettled.copy(stopped = true))
        openDiagnostics("Stopped")
        assertFields(
            "Preference" to "Streaming off", "Actual mode" to "Settled",
            "Initial eligibility" to "Not checked", "Reason" to "Disabled in settings",
            "Stopped" to "Yes", "First playback" to "4.1s",
        )
        closeDiagnostics()
    }

    @Test
    fun diagnosticsDetailsExcludeTranscriptAndSessionText() {
        val prompt = "SYNTHETIC_PROMPT_TOKEN_ALPHA"
        val reply = "SYNTHETIC_REPLY_TOKEN_BETA"
        val diagnostics = playback(
            eligibility = Eligibility.INELIGIBLE, mode = PlaybackMode.SETTLED,
            reason = PlaybackReason.TOOLS_AVAILABLE, toolExecution = true, firstTextMs = 900,
            firstPlayMs = 2100, finalMs = 1900, chunksPlayed = 3, settled = true, finished = true,
        )
        showCall(
            CallState(
                active = true, phase = Phase.Speaking,
                transcript = listOf(Line(true, prompt), Line(false, reply)),
                diagnostics = diagnostics,
            ),
        )
        fun assertNoLeak() {
            compose.onAllNodesWithText(prompt, substring = true).assertCountEquals(1)
            compose.onAllNodesWithText(reply, substring = true).assertCountEquals(1)
            compose.onAllNodesWithText(SESSION_A.title, substring = true).assertCountEquals(1)
        }
        assertNoLeak()
        openDiagnostics("Settled · 2.1s")
        assertFields(
            "Actual mode" to "Settled", "Reason" to "Tools available",
            "Incremental reception" to "Not received", "Tool execution" to "Observed",
            "First playback" to "2.1s", "Completed speech chunks" to "3",
        )
        assertNoLeak()
    }

    @Test
    fun expansionSurvivesRestoreAndUsesLatestDiagnostics() {
        val diagnostics = mutableStateOf(
            playback(mode = PlaybackMode.STREAMING, incrementalText = true, firstTextMs = 400, firstPlayMs = 1400),
        )
        val tester = StateRestorationTester(ActivityContentRule(compose, compose.activity))
        tester.setContent {
            DiagnosticsCall(CallState(active = true, phase = Phase.Waiting, diagnostics = diagnostics.value))
        }
        openDiagnostics("Streaming · 1.4s")
        assertFields("Actual mode" to "Streaming")

        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        assertFields("Actual mode" to "Streaming")

        compose.runOnUiThread { diagnostics.value = disabledSettled }
        compose.waitForIdle()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        assertFields(
            "Preference" to "Streaming off", "Actual mode" to "Settled",
            "Initial eligibility" to "Not checked", "Reason" to "Disabled in settings",
            "First playback" to "4.1s", "Completion" to "1.8s", "Completed speech chunks" to "4",
        )
        closeDiagnostics()
        tester.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("Playback diagnostics").assertDoesNotExist()
        assertChip("Settled · 4.1s")
    }

    @Test
    fun controlsRemainFunctionalAfterDiagnostics() {
        val events = mutableListOf<String>()
        show {
            var call by remember {
                mutableStateOf(
                    CallState(
                        active = true, phase = Phase.Speaking, canStopSpeaking = true,
                        diagnostics = toolSettled.copy(
                            finalMs = 900, firstPlayMs = 2300, chunksPlayed = 2, finished = false,
                        ),
                    ),
                )
            }
            DiagnosticsCall(
                call = call, onBack = { events += "back" }, onEnd = { events += "end" },
                onToggleMute = {
                    events += "mute"
                    call = call.copy(muted = !call.muted, phase = if (call.muted) Phase.Speaking else Phase.Muted)
                },
                onStopSpeaking = { events += "stop" },
            )
        }
        openDiagnostics("Settled · 2.3s")
        closeDiagnostics()
        compose.onNodeWithText("Stop speaking").assertIsEnabled().performClick()
        compose.onNodeWithText("Mute").performClick()
        compose.onNodeWithText("Unmute").assertIsDisplayed()
        compose.onNodeWithText("End").performClick()
        compose.onNodeWithContentDescription("End call and go back")
            .assertIsDisplayed().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(listOf("stop", "mute", "end", "back"), events) }
    }

    @Test
    fun narrowLayoutKeepsTopBarAndDockAccessible() {
        val diagnostics = playback(mode = PlaybackMode.STREAMING, firstPlayMs = 430)
        show {
            Box(Modifier.width(320.dp).fillMaxHeight()) {
                DiagnosticsCall(CallState(active = true, phase = Phase.Ready, diagnostics = diagnostics))
            }
        }
        assertMinTouchTarget("Playback diagnostics: Streaming · 430 ms")
        compose.onNodeWithContentDescription("End call and go back").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("In call").assertIsDisplayed()
        assertChip("Streaming · 430 ms")
        compose.onNodeWithText("Mute").assertIsDisplayed()
        compose.onNodeWithText("End").assertIsDisplayed()
        openDiagnostics("Streaming · 430 ms")
        assertFields("Preference" to "Streaming on", "Actual mode" to "Streaming")
        closeDiagnostics()
    }

    @Test
    fun diagnosticsWorkInLightAndDarkThemes() {
        val dark = mutableStateOf(false)
        val events = mutableListOf<String>()
        val diagnostics = playback(mode = PlaybackMode.STREAMING, firstPlayMs = 1400)
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = dark.value) {
                    DiagnosticsCall(
                        call = CallState(active = true, phase = Phase.Speaking, diagnostics = diagnostics),
                        onToggleMute = { events += "mute" },
                    )
                }
            }
        }
        compose.waitForIdle()
        openDiagnostics("Streaming · 1.4s")
        assertFields("Preference" to "Streaming on", "Actual mode" to "Streaming")
        compose.runOnUiThread { dark.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        assertFields("Preference" to "Streaming on", "Actual mode" to "Streaming")
        closeDiagnostics()
        assertChip("Streaming · 1.4s")
        compose.onNodeWithText("Mute").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("mute"), events) }
    }
}
