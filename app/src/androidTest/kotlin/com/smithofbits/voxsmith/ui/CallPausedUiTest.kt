package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private val SESSION = Session("ses-paused", "Paused project", "/synthetic/paused", "prj-paused")
private val ROUTE = Route(7, "Speaker")

@Composable
private fun TestCall(
    call: CallState,
    routes: List<Route> = listOf(ROUTE),
    selectedRoute: Int? = ROUTE.id,
    pendingStart: Boolean = false,
    onEnd: () -> Unit = {},
    onToggleMute: () -> Unit = {},
    onStopSpeaking: () -> Unit = {},
    onRoute: (Int) -> Unit = {},
    onReply: (Request, String) -> Unit = { _, _ -> },
    onResumeAudio: () -> Unit = {},
) = CallScreen(
    session = SESSION,
    call = call,
    routes = routes,
    selectedRoute = selectedRoute,
    origin = ORIGIN,
    permissionNotice = null,
    onBack = {},
    onStart = {},
    onEnd = onEnd,
    onToggleMute = onToggleMute,
    onStopSpeaking = onStopSpeaking,
    onRoute = onRoute,
    onReply = onReply,
    onOpenAppSettings = {},
    onResumeAudio = onResumeAudio,
    pendingStart = pendingStart,
)

@RunWith(AndroidJUnit4::class)
class CallPausedUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun show(content: @Composable () -> Unit) = compose.runOnUiThread {
        compose.activity.setContent { VoxsmithTheme(darkTheme = false) { content() } }
    }

    @Test
    fun pausedCallShowsResumeAudioDisablesMuteAndRouteAndPreservesEnd() {
        val events = mutableListOf<String>()
        show {
            var call by remember {
                mutableStateOf(
                    CallState(
                        active = true,
                        phase = Phase.Speaking,
                        muted = true,
                        canStopSpeaking = true,
                        audioPaused = true,
                    )
                )
            }
            TestCall(
                call = call,
                onResumeAudio = {
                    events += "resume"
                    call = call.copy(audioPaused = false)
                },
                onEnd = { events += "end" },
                onToggleMute = { events += "mute" },
                onRoute = { events += "route" },
            )
        }
        compose.onAllNodesWithText("Paused")[0].assertIsDisplayed()
        compose.onNodeWithText("Call audio is paused. Microphone is muted. Tap Resume audio to continue.")
            .assertIsDisplayed()
        compose.onNodeWithText("Resume audio").assertIsDisplayed().assertIsEnabled()
        // The user's muted preference is still shown, but Mute and Audio cannot be used while paused.
        compose.onNodeWithText("Unmute").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Audio").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Stop speaking").assertIsNotEnabled()
        compose.onNodeWithText("End").assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { assertTrue(events.isEmpty()) }

        compose.onNodeWithText("Resume audio").performClick()
        compose.runOnIdle { assertEquals(listOf("resume"), events) }
        compose.onNodeWithText("Resume audio").assertDoesNotExist()
        compose.onAllNodesWithText("Paused").assertCountEquals(0)
        compose.onNodeWithText("Unmute").assertIsEnabled()
        compose.onNodeWithText("Audio").assertIsEnabled()
        compose.onNodeWithText("End").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("resume", "end"), events) }
    }

    @Test
    fun pausedCallRequestStaysVisibleDisabledAndRequiresResumeBeforeReply() {
        val replies = mutableListOf<Pair<String, String>>()
        show {
            var call by remember {
                mutableStateOf(
                    CallState(
                        active = true,
                        phase = Phase.Waiting,
                        audioPaused = true,
                        request = Request("perm-paused", "Run command?", "", RequestKind.PERMISSION),
                    )
                )
            }
            TestCall(
                call = call,
                onResumeAudio = { call = call.copy(audioPaused = false) },
                onReply = { req, answer ->
                    replies += req.id to answer
                    call = call.copy(request = null)
                },
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("Run command?").assertIsDisplayed()
        compose.onNodeWithText("Resume audio before replying.").assertIsDisplayed()
        compose.onNodeWithText("Allow once").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Reject").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Allowing once…").assertDoesNotExist()
        compose.onNodeWithText("Rejecting…").assertDoesNotExist()
        compose.runOnIdle { assertTrue("Paused requests must never auto-reply", replies.isEmpty()) }
        compose.onNodeWithText("Resume audio").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("Resume audio before replying.").assertDoesNotExist()
        compose.onNodeWithText("Allow once").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("perm-paused" to "once"), replies) }
    }

    @Test
    fun pausedCallQuestionDisablesOptionsCustomInputAndSend() {
        val replies = mutableListOf<Pair<String, String>>()
        show {
            TestCall(
                call = CallState(
                    active = true,
                    phase = Phase.Waiting,
                    audioPaused = true,
                    request = Request(
                        id = "q-paused",
                        title = "Choose action?",
                        detail = "",
                        kind = RequestKind.QUESTION,
                        options = mapOf("a" to "Staging", "b" to "Production"),
                        custom = true,
                    ),
                ),
                onReply = { req, answer -> replies += req.id to answer },
            )
        }
        compose.onNodeWithText("Resume audio before replying.").assertIsDisplayed()
        compose.onNodeWithText("Staging").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Production").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Custom answer").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Send answer").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Sending answer…").assertDoesNotExist()
        compose.runOnIdle { assertTrue("Paused question controls must not reply", replies.isEmpty()) }
    }

    @Test
    fun activeCallWithoutAudioPauseShowsNoResumeAndKeepsControlsEnabled() {
        show {
            TestCall(
                call = CallState(active = true, phase = Phase.Speaking, canStopSpeaking = true),
            )
        }
        compose.onNodeWithText("Resume audio").assertDoesNotExist()
        compose.onNodeWithText("Paused").assertDoesNotExist()
        compose.onNodeWithText("Mute").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Audio").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("End").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun pendingBackgroundStartShowsConnectingAndCancelWithOtherActionsDisabled() {
        val events = mutableListOf<String>()
        show {
            TestCall(
                call = CallState(phase = Phase.Connecting, active = true),
                pendingStart = true,
                onEnd = { events += "cancel" },
                onToggleMute = { events += "mute" },
                onStopSpeaking = { events += "stop" },
                onRoute = { events += "route" },
            )
        }
        compose.onAllNodesWithText("Connecting…")[0].assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Mute").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Audio").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Stop speaking").assertIsNotEnabled()
        compose.onNodeWithText("End").assertDoesNotExist()
        compose.runOnIdle { assertTrue(events.isEmpty()) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(listOf("cancel"), events) }
    }

    @Test
    fun backgroundIssueDialogOffersExplicitForegroundOnlyCancelAndSettings() {
        val events = mutableListOf<String>()
        show {
            BackgroundCallIssueDialog(
                issue = "Notifications are turned off for Voxsmith.",
                onForegroundOnly = { events += "foreground" },
                onOpenSettings = { events += "settings" },
                onCancel = { events += "cancel" },
            )
        }
        compose.onNodeWithText("Background call unavailable").assertIsDisplayed()
        compose.onNodeWithText("Notifications are turned off for Voxsmith.", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText(
            "Foreground only ends the call when you leave Voxsmith or lock the phone.",
            substring = true,
        ).assertIsDisplayed()
        compose.onNodeWithText("Foreground only").assertIsEnabled().performClick()
        compose.onNodeWithText("Settings").assertIsEnabled().performClick()
        compose.onNodeWithText("Cancel").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("foreground", "settings", "cancel"), events) }
    }

    @Test
    fun backgroundIssueDialogGenericFailureDoesNotRequireSettings() {
        val events = mutableListOf<String>()
        show {
            BackgroundCallIssueDialog(
                issue = "Couldn't start the background call service. Try again.",
                onForegroundOnly = { events += "foreground" },
                onOpenSettings = { events += "settings" },
                onCancel = { events += "cancel" },
            )
        }
        compose.onNodeWithText("Couldn't start the background call service. Try again.", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText(
            "Foreground only ends the call when you leave Voxsmith or lock the phone.",
            substring = true,
        ).assertIsDisplayed()
        compose.onNodeWithText("review notification settings", substring = true).assertDoesNotExist()
        compose.runOnIdle { assertTrue(events.isEmpty()) }
        compose.onNodeWithText("Foreground only").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("foreground"), events) }
    }
}
