package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private val SESSION_A = Session("ses-a", "Alpha project", "/synthetic/work/alpha", "prj-alpha")
private val SESSION_B = Session("ses-b", "Beta notes", "/synthetic/work/beta", "prj-beta")

@Composable
private fun TestCall(
    call: CallState,
    onStart: () -> Unit = {},
    onEnd: () -> Unit = {},
    onToggleMute: () -> Unit = {},
    onStopSpeaking: () -> Unit = {},
    onReply: (Request, String) -> Unit = { _, _ -> },
) = CallScreen(
    session = SESSION_A, call = call, routes = emptyList(), selectedRoute = null, origin = ORIGIN,
    permissionNotice = null, onBack = {}, onStart = onStart, onEnd = onEnd,
    onToggleMute = onToggleMute, onStopSpeaking = onStopSpeaking, onRoute = {}, onReply = onReply,
    onOpenAppSettings = {},
)

@RunWith(AndroidJUnit4::class)
class VoxsmithUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun show(content: @Composable () -> Unit) = compose.runOnUiThread {
        compose.activity.setContent { VoxsmithTheme(darkTheme = false) { content() } }
    }

    @Test
    fun sessionsScreenShowsDirectoryAndSelectsSession() {
        var picked: Session? = null
        show {
            var selected by remember { mutableStateOf<Session?>(null) }
            SessionsScreen(
                sessions = listOf(SESSION_A, SESSION_B), selected = selected, busy = false,
                error = null, more = false, origin = ORIGIN, username = "opencode",
                callActive = false, onRefresh = {}, onLoadMore = {},
                onSelect = { picked = it; selected = it }, onOpenSettings = {},
                onResumeSelected = {},
            )
        }
        compose.onNodeWithText(SESSION_A.title).assertIsDisplayed()
        compose.onNodeWithText(SESSION_A.directory).assertIsDisplayed()
        compose.onNodeWithText(SESSION_B.title).performClick()
        compose.runOnIdle { assertEquals(SESSION_B, picked) }
        compose.onNodeWithText(SESSION_B.title).assertIsSelected()
    }

    @Test
    fun activePermissionRequiresExplicitOnceOrReject() {
        val replies = mutableListOf<Pair<String, String>>()
        show {
            var request by remember { mutableStateOf<Request?>(Request("perm-1", "Run?", "", RequestKind.PERMISSION)) }
            TestCall(
                call = CallState(active = true, phase = Phase.Waiting, request = request),
                onReply = { req, answer ->
                    replies += req.id to answer
                    request = if (req.id == "perm-1") req.copy(id = "perm-2", title = "Second?") else null
                },
            )
        }
        compose.runOnIdle { assertTrue(replies.isEmpty()) }
        compose.onNodeWithText("Allow once").performScrollTo().performClick()
        compose.onNodeWithText("Reject").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("perm-1" to "once", "perm-2" to "reject"), replies) }
    }

    @Test
    fun activeQuestionAnswersOptionAndCustomText() {
        val replies = mutableListOf<Pair<String, String>>()
        show {
            var request by remember {
                mutableStateOf<Request?>(
                    Request("q-1", "Choose?", "", RequestKind.QUESTION, mapOf("a" to "Staging", "b" to "Production"))
                )
            }
            TestCall(
                call = CallState(active = true, phase = Phase.Waiting, request = request),
                onReply = { req, answer ->
                    replies += req.id to answer
                    request = if (req.id == "q-1") {
                        Request("q-2", "Release?", "", RequestKind.QUESTION, custom = true)
                    } else null
                },
            )
        }
        compose.onNodeWithText("Staging").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("v0.1.0")
        compose.onNodeWithText("Send answer").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("q-1" to "a", "q-2" to "v0.1.0"), replies) }
    }

    @Test
    fun activeCallMuteStopAndEndInvokeCallbacks() {
        val events = mutableListOf<String>()
        show {
            var call by remember { mutableStateOf(CallState(active = true, phase = Phase.Speaking, canStopSpeaking = true)) }
            TestCall(
                call = call,
                onToggleMute = {
                    events += "mute"
                    call = call.copy(muted = !call.muted, phase = if (call.muted) Phase.Speaking else Phase.Muted)
                },
                onStopSpeaking = { events += "stop" },
                onEnd = { events += "end" },
            )
        }
        compose.onNodeWithText("Stop speaking").performClick()
        compose.onNodeWithText("Mute").performClick()
        compose.onNodeWithText("Unmute").assertIsDisplayed()
        compose.onNodeWithText("End").performClick()
        compose.runOnIdle { assertEquals(listOf("stop", "mute", "end"), events) }
    }

    @Test
    fun settingsStreamingSwitchTogglesAndExplainsBehavior() {
        val changes = mutableListOf<Boolean>()
        show {
            var streaming by remember { mutableStateOf(false) }
            SettingsScreen(
                saved = true,
                origin = ORIGIN,
                username = "opencode",
                language = "en-US",
                rate = 1f,
                streaming = streaming,
                serverVersion = "2.6.7",
                busy = false,
                error = null,
                callActive = false,
                onConnect = { _, _, _, _ -> },
                onSpeech = { _, _ -> },
                onStreaming = {
                    changes += it
                    streaming = it
                },
                onForget = {},
                onBack = {},
                onBrowseSessions = {},
            )
        }
        compose.onNodeWithText("Streaming responses").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(
            "Starts speech early for tool-free replies when supported. Tool-enabled sessions wait for completion."
        ).performScrollTo().assertIsDisplayed()
        val toggle = compose.onNodeWithContentDescription("Streaming responses")
        toggle.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(true), changes) }
        toggle.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(true, false), changes) }
    }

    @Test
    fun stopSpeakingUsesCanStopSpeakingDuringWaitingGaps() {
        val events = mutableListOf<String>()
        show {
            TestCall(
                call = CallState(
                    active = true,
                    phase = Phase.Waiting,
                    request = Request("perm-wait", "Waiting?", "", RequestKind.PERMISSION),
                    canStopSpeaking = true,
                ),
                onStopSpeaking = { events += "stop" },
            )
        }
        compose.onNodeWithText("Stop speaking").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("stop"), events) }
    }

    @Test
    fun stopSpeakingStaysDisabledWhenCoreFlagIsFalse() {
        show {
            TestCall(
                call = CallState(active = true, phase = Phase.Speaking, canStopSpeaking = false),
            )
        }
        compose.onNodeWithText("Stop speaking").assertIsNotEnabled()
    }

    @Test
    fun idleCallShowsStartWithoutAutomaticAction() {
        val events = mutableListOf<String>()
        show {
            TestCall(
                call = CallState(active = false, phase = Phase.Ready),
                onStart = { events += "start" }, onEnd = { events += "end" },
                onToggleMute = { events += "mute" }, onStopSpeaking = { events += "stop" },
                onReply = { _, _ -> events += "reply" },
            )
        }
        compose.onNodeWithText("Start call").assertIsDisplayed()
        compose.runOnIdle { assertTrue(events.isEmpty()) }
        compose.onNodeWithText("Start call").performClick()
        compose.runOnIdle { assertEquals(listOf("start"), events) }
    }
}
