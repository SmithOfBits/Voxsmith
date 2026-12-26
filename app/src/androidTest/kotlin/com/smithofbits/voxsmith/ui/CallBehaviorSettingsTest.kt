package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoundEffect
import androidx.compose.ui.platform.SoundEffect
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.InterruptionDiagnostics
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus
import com.smithofbits.voxsmith.core.MicrophoneDiagnostics
import com.smithofbits.voxsmith.core.MicrophoneReason
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private val SESSION = Session("ses-behavior", "Behavior project", "/synthetic/work/behavior", "prj-behavior")
private const val AUTOMATIC_MUTE_DESCRIPTION = "Automatically mute the microphone after extended inactivity."
private const val SOUND_EFFECTS_DESCRIPTION = "Play audible feedback when the call changes state."
private const val CALL_BEHAVIOR_CAVEAT =
    "Both settings apply to the next call. With auto-mute off, listening restarts after silence until you mute or end the call. " +
        "Turning sounds off silences call controls, but Android or the recognizer may still play tones."

private class RecordingSoundEffect : SoundEffect {
    var clicks = 0
    override fun playClickSound() {
        clicks += 1
    }
}

@Composable
private fun BehaviorCall(
    call: CallState,
    callSoundEffects: Boolean = call.microphone.callSoundEffects,
    pendingStart: Boolean = false,
    onStart: () -> Unit = {},
    onEnd: () -> Unit = {},
    onToggleMute: () -> Unit = {},
) = CallScreen(
    session = SESSION,
    call = call,
    routes = emptyList(),
    selectedRoute = null,
    origin = ORIGIN,
    permissionNotice = null,
    onBack = {},
    onStart = onStart,
    onEnd = onEnd,
    onToggleMute = onToggleMute,
    onStopSpeaking = {},
    onRoute = {},
    onReply = { _, _ -> },
    onOpenAppSettings = {},
    pendingStart = pendingStart,
    callSoundEffects = callSoundEffects,
)

@RunWith(AndroidJUnit4::class)
class CallBehaviorSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun show(content: @Composable () -> Unit) {
        compose.runOnUiThread {
            compose.activity.setContent { VoxsmithTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    private fun showWithSound(sound: SoundEffect, content: @Composable () -> Unit) {
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalSoundEffect provides sound) { content() }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun dialogText(text: String) =
        compose.onNode(hasText(text).and(hasAnyAncestor(isDialog())))

    private fun assertField(label: String, value: String) {
        dialogText(label).performScrollTo().assertIsDisplayed()
        dialogText(value).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun callBehaviorSwitchesDefaultOnShowExactCopyAndCaveatAndToggleIndependently() {
        val changes = mutableListOf<String>()
        show {
            var automaticMute by remember { mutableStateOf(true) }
            var soundEffects by remember { mutableStateOf(true) }
            SettingsScreen(
                saved = true,
                origin = ORIGIN,
                username = "opencode",
                language = "en-US",
                rate = 1f,
                streaming = false,
                serverVersion = "2.6.7",
                busy = false,
                error = null,
                callActive = false,
                onConnect = { _, _, _, _ -> },
                onSpeech = { _, _ -> },
                onStreaming = {},
                onForget = {},
                onBack = {},
                onBrowseSessions = {},
                automaticMicrophoneMute = automaticMute,
                onAutomaticMicrophoneMute = {
                    changes += "automatic=$it"
                    automaticMute = it
                },
                callSoundEffects = soundEffects,
                onCallSoundEffects = {
                    changes += "sound=$it"
                    soundEffects = it
                },
            )
        }
        compose.onNodeWithText("Automatic microphone mute").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(AUTOMATIC_MUTE_DESCRIPTION).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Call sound effects").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(SOUND_EFFECTS_DESCRIPTION).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(CALL_BEHAVIOR_CAVEAT).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Both settings apply to the next call", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("listening restarts after silence until you mute or end the call", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Android or the recognizer may still play tones", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        val automaticToggle = compose.onNodeWithContentDescription("Automatic microphone mute")
        val soundToggle = compose.onNodeWithContentDescription("Call sound effects")
        automaticToggle.performScrollTo().assertIsOn()
        soundToggle.performScrollTo().assertIsOn()

        automaticToggle.performClick()
        automaticToggle.assertIsOff()
        soundToggle.assertIsOn()
        compose.runOnIdle { assertEquals(listOf("automatic=false"), changes) }

        soundToggle.performScrollTo().performClick()
        automaticToggle.performScrollTo().assertIsOff()
        soundToggle.assertIsOff()
        compose.runOnIdle { assertEquals(listOf("automatic=false", "sound=false"), changes) }

        automaticToggle.performScrollTo().performClick()
        automaticToggle.assertIsOn()
        soundToggle.performScrollTo().assertIsOff()
        compose.runOnIdle { assertEquals(listOf("automatic=false", "sound=false", "automatic=true"), changes) }

        soundToggle.performScrollTo().performClick()
        automaticToggle.performScrollTo().assertIsOn()
        soundToggle.assertIsOn()
        compose.runOnIdle {
            assertEquals(
                listOf("automatic=false", "sound=false", "automatic=true", "sound=true"),
                changes,
            )
        }
    }

    @Test
    fun callBehaviorSwitchesRemainOnByDefaultAndAreDisabledDuringBusyCall() {
        show {
            SettingsScreen(
                saved = true,
                origin = ORIGIN,
                username = "opencode",
                language = "en-US",
                rate = 1f,
                streaming = true,
                serverVersion = "2.6.7",
                busy = false,
                error = null,
                callActive = true,
                onConnect = { _, _, _, _ -> },
                onSpeech = { _, _ -> },
                onStreaming = {},
                onForget = {},
                onBack = {},
                onBrowseSessions = {},
            )
        }
        compose.onNodeWithContentDescription("Automatic microphone mute")
            .performScrollTo()
            .assertIsOn()
            .assertIsNotEnabled()
        compose.onNodeWithContentDescription("Call sound effects")
            .performScrollTo()
            .assertIsOn()
            .assertIsNotEnabled()
        compose.onNodeWithText(CALL_BEHAVIOR_CAVEAT).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun callSoundEffectsGateReadyStartAndPendingCancelClicks() {
        val sound = RecordingSoundEffect()
        val enabled = mutableStateOf(false)
        val pending = mutableStateOf(false)
        var starts = 0
        var cancels = 0
        showWithSound(sound) {
            if (pending.value) {
                BehaviorCall(
                    call = CallState(phase = Phase.Connecting, active = true),
                    callSoundEffects = enabled.value,
                    pendingStart = true,
                    onStart = { starts += 1 },
                    onEnd = { cancels += 1 },
                )
            } else {
                BehaviorCall(
                    call = CallState(active = false, phase = Phase.Ready),
                    callSoundEffects = enabled.value,
                    onStart = { starts += 1 },
                    onEnd = { cancels += 1 },
                )
            }
        }

        compose.onNodeWithText("Start call").performClick()
        compose.runOnIdle {
            assertEquals(1, starts)
            assertEquals(0, sound.clicks)
        }

        compose.runOnUiThread { enabled.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Start call").performClick()
        compose.runOnIdle {
            assertEquals(2, starts)
            assertEquals(1, sound.clicks)
        }

        compose.runOnUiThread {
            enabled.value = false
            pending.value = true
        }
        compose.waitForIdle()
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, cancels)
            assertEquals(1, sound.clicks)
        }

        compose.runOnUiThread { enabled.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(2, cancels)
            assertEquals(2, sound.clicks)
        }
    }

    @Test
    fun callSoundEffectsUseActiveSnapshotAndGateDiagnosticsDialogClicks() {
        val sound = RecordingSoundEffect()
        val call = mutableStateOf(
            CallState(
                active = true,
                phase = Phase.Waiting,
                microphone = MicrophoneDiagnostics(callSoundEffects = true),
            ),
        )
        var muteEvents = 0
        showWithSound(sound) {
            BehaviorCall(
                call = call.value,
                callSoundEffects = false,
                onToggleMute = { muteEvents += 1 },
            )
        }

        // Once active, the call's snapshot wins over the pre-start preference.
        compose.onNodeWithText("Mute").performClick()
        compose.runOnIdle {
            assertEquals(1, muteEvents)
            assertEquals(1, sound.clicks)
        }

        compose.runOnUiThread {
            call.value = call.value.copy(
                microphone = call.value.microphone.copy(callSoundEffects = false),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("Mute").performClick()
        compose.onNodeWithContentDescription("Playback diagnostics: No response yet").performClick()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(2, muteEvents)
            assertEquals(1, sound.clicks)
        }
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Playback diagnostics").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, sound.clicks) }

        compose.runOnUiThread {
            call.value = call.value.copy(
                microphone = call.value.microphone.copy(callSoundEffects = true),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Playback diagnostics: No response yet").performClick()
        compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, sound.clicks) }
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Playback diagnostics").assertDoesNotExist()
        compose.runOnIdle { assertEquals(3, sound.clicks) }
    }

    @Test
    fun routePopupChoiceClickRespectsCallSoundEffectsOffAndOn() {
        val sound = RecordingSoundEffect()
        val call = mutableStateOf(
            CallState(
                active = true,
                phase = Phase.Waiting,
                microphone = MicrophoneDiagnostics(callSoundEffects = false),
            ),
        )
        val chosen = mutableListOf<Int>()
        showWithSound(sound) {
            CallScreen(
                session = SESSION,
                call = call.value,
                routes = listOf(Route(7, "Speaker")),
                selectedRoute = null,
                origin = ORIGIN,
                permissionNotice = null,
                onBack = {},
                onStart = {},
                onEnd = {},
                onToggleMute = {},
                onStopSpeaking = {},
                onRoute = { chosen += it },
                onReply = { _, _ -> },
                onOpenAppSettings = {},
            )
        }

        compose.onNodeWithText("Audio").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Speaker").performClick()
        compose.runOnIdle {
            assertEquals(listOf(7), chosen)
            assertEquals(0, sound.clicks)
        }

        compose.runOnUiThread {
            call.value = call.value.copy(
                microphone = call.value.microphone.copy(callSoundEffects = true),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("Audio").performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, sound.clicks) }
        compose.onNodeWithText("Speaker").performClick()
        compose.runOnIdle {
            assertEquals(listOf(7, 7), chosen)
            assertEquals(2, sound.clicks)
        }
    }

    @Test
    fun backgroundFallbackDialogButtonsRespectCallSoundEffectsOffAndOn() {
        val sound = RecordingSoundEffect()
        val enabled = mutableStateOf(false)
        var foreground = 0
        var settings = 0
        var cancel = 0
        showWithSound(sound) {
            SoundEffectOnInteraction(enabled = enabled.value) {
                val callSound = LocalSoundEffect.current
                BackgroundCallIssueDialog(
                    issue = "Synthetic background issue.",
                    onForegroundOnly = { foreground += 1 },
                    onOpenSettings = { settings += 1 },
                    onCancel = { cancel += 1 },
                    callSound = callSound,
                )
            }
        }

        compose.onNodeWithText("Foreground only").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(listOf(1, 1, 1), listOf(foreground, settings, cancel))
            assertEquals(0, sound.clicks)
        }

        compose.runOnUiThread { enabled.value = true }
        compose.waitForIdle()
        compose.onNodeWithText("Foreground only").performClick()
        compose.runOnIdle {
            assertEquals(2, foreground)
            assertEquals(1, sound.clicks)
        }
        compose.onNodeWithText("Settings").performClick()
        compose.runOnIdle {
            assertEquals(2, settings)
            assertEquals(2, sound.clicks)
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(2, cancel)
            assertEquals(3, sound.clicks)
        }
    }

    @Test
    fun callDiagnosticsShowMicrophoneFieldsBeforeFirstTurnAndAfterRecognitionFailure() {
        val call = mutableStateOf(
            CallState(
                active = true,
                phase = Phase.Waiting,
                microphone = MicrophoneDiagnostics(
                    automaticMicrophoneMute = false,
                    callSoundEffects = true,
                    lastTransition = MicrophoneReason.RETRY,
                    restartCount = 2,
                    lastFailureRecoverable = true,
                ),
            ),
        )
        show { BehaviorCall(call = call.value) }

        compose.onNodeWithContentDescription("Playback diagnostics: No response yet").performClick()
        compose.onNodeWithText("No response yet. Details appear after a turn is accepted.").assertIsDisplayed()
        assertField("Automatic microphone mute", "Disabled")
        assertField("Call sound effects", "Enabled")
        assertField("Microphone state", "Retry")
        assertField("Latest microphone transition", "Retrying capture")
        assertField("Recognition restart count", "2 restarts")
        assertField("Last recognition failure recoverable", "Recoverable")
        compose.onNodeWithText("Close").performClick()

        compose.runOnUiThread {
            call.value = CallState(
                active = false,
                phase = Phase.Error,
                error = "Recognition failed.",
                microphone = MicrophoneDiagnostics(
                    automaticMicrophoneMute = false,
                    callSoundEffects = true,
                    lastTransition = MicrophoneReason.FAILURE,
                    lastFailureRecoverable = false,
                ),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Playback diagnostics: No response yet").performClick()
        assertField("Microphone state", "Rest")
        assertField("Latest microphone transition", "Recognition failed")
        assertField("Last recognition failure recoverable", "Not recoverable")
        assertField("Automatic microphone mute", "Disabled")
        compose.onNodeWithText("Close").performClick()

        compose.runOnUiThread {
            call.value = CallState(active = false, phase = Phase.Error, error = "Other failure.")
        }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Playback diagnostics", substring = true)
            .assertCountEquals(0)
    }

    @Test
    fun microphoneDiagnosticsCoverFixedLogicalStatesTransitionsRestartsAndRecoverability() {
        assertEquals("Rest", microphoneStateText(CallState(active = false)))
        assertEquals(
            "Gated",
            microphoneStateText(
                CallState(
                    active = true,
                    phase = Phase.Waiting,
                    microphone = MicrophoneDiagnostics(lastTransition = MicrophoneReason.PROCESSING),
                ),
            ),
        )
        assertEquals(
            "Natural monitor",
            microphoneStateText(
                CallState(
                    active = true,
                    phase = Phase.Speaking,
                    interruption = InterruptionDiagnostics(
                        enabled = true,
                        status = InterruptionStatus(stage = InterruptionStage.MONITORING),
                    ),
                ),
            ),
        )
        assertEquals(
            "Verifying interruption",
            microphoneStateText(
                CallState(
                    active = true,
                    phase = Phase.Speaking,
                    interruption = InterruptionDiagnostics(
                        enabled = true,
                        status = InterruptionStatus(stage = InterruptionStage.VERIFYING),
                    ),
                ),
            ),
        )
        assertEquals(
            "Starting monitor",
            microphoneStateText(
                CallState(
                    active = true,
                    phase = Phase.Speaking,
                    interruption = InterruptionDiagnostics(
                        enabled = true,
                        status = InterruptionStatus(stage = InterruptionStage.STARTING),
                    ),
                ),
            ),
        )
        // Stale transition, disabled monitoring, idle, and unavailable stages must not claim monitoring.
        listOf(
            CallState(
                active = true,
                phase = Phase.Speaking,
                microphone = MicrophoneDiagnostics(lastTransition = MicrophoneReason.MONITORING),
            ),
            CallState(
                active = true,
                phase = Phase.Speaking,
                interruption = InterruptionDiagnostics(
                    enabled = false,
                    status = InterruptionStatus(stage = InterruptionStage.MONITORING),
                ),
            ),
            CallState(
                active = true,
                phase = Phase.Speaking,
                interruption = InterruptionDiagnostics(
                    enabled = true,
                    status = InterruptionStatus(stage = InterruptionStage.IDLE),
                ),
                microphone = MicrophoneDiagnostics(lastTransition = MicrophoneReason.MONITORING),
            ),
            CallState(
                active = true,
                phase = Phase.Speaking,
                interruption = InterruptionDiagnostics(
                    enabled = true,
                    status = InterruptionStatus(stage = InterruptionStage.UNAVAILABLE),
                ),
            ),
        ).forEach { state ->
            assertEquals("Gated", microphoneStateText(state))
        }
        assertEquals(
            "Paused",
            microphoneStateText(CallState(active = true, phase = Phase.Waiting, audioPaused = true)),
        )
        assertEquals(
            "Muted",
            microphoneStateText(CallState(active = true, phase = Phase.Muted, muted = true)),
        )
        assertEquals(
            "Listening",
            microphoneStateText(CallState(active = true, phase = Phase.Listening)),
        )
        assertEquals(
            "Retry",
            microphoneStateText(
                CallState(
                    active = true,
                    phase = Phase.Waiting,
                    microphone = MicrophoneDiagnostics(lastTransition = MicrophoneReason.SILENCE),
                ),
            ),
        )
        assertEquals(
            "Retry",
            microphoneStateText(
                CallState(
                    active = true,
                    phase = Phase.Waiting,
                    microphone = MicrophoneDiagnostics(lastTransition = MicrophoneReason.RETRY),
                ),
            ),
        )

        val transitions = mapOf(
            MicrophoneReason.IDLE to "None yet",
            MicrophoneReason.CALL_START to "Call started",
            MicrophoneReason.LISTENING to "Started listening",
            MicrophoneReason.SPEECH_ENDED to "Speech ended",
            MicrophoneReason.PROCESSING to "Processing turn",
            MicrophoneReason.PLAYBACK to "Speech playback",
            MicrophoneReason.SILENCE to "No speech detected",
            MicrophoneReason.AUTO_MUTED to "Auto-muted after silence",
            MicrophoneReason.USER_MUTED to "Muted by user",
            MicrophoneReason.USER_UNMUTED to "Unmuted by user",
            MicrophoneReason.RETRY to "Retrying capture",
            MicrophoneReason.AUDIO_PAUSED to "Audio paused",
            MicrophoneReason.AUDIO_RESUMED to "Audio resumed",
            MicrophoneReason.FAILURE to "Recognition failed",
            MicrophoneReason.MONITORING to "Natural monitor active",
        )
        assertEquals(MicrophoneReason.entries.size, transitions.size)
        transitions.forEach { (reason, text) ->
            assertEquals(text, microphoneTransitionText(reason))
        }

        val failureFields = microphoneDiagnosticsFields(
            CallState(
                active = false,
                phase = Phase.Error,
                microphone = MicrophoneDiagnostics(
                    automaticMicrophoneMute = false,
                    callSoundEffects = false,
                    lastTransition = MicrophoneReason.FAILURE,
                    restartCount = 1,
                    lastFailureRecoverable = null,
                ),
            ),
        ).associate { it.label to it.value }
        assertEquals("Disabled", failureFields["Automatic microphone mute"])
        assertEquals("Disabled", failureFields["Call sound effects"])
        assertEquals("Rest", failureFields["Microphone state"])
        assertEquals("Recognition failed", failureFields["Latest microphone transition"])
        assertEquals("1 restart", failureFields["Recognition restart count"])
        assertEquals("Unavailable", failureFields["Last recognition failure recoverable"])

        val idleFields = microphoneDiagnosticsFields(CallState(active = true, phase = Phase.Waiting))
            .associate { it.label to it.value }
        assertEquals("Enabled", idleFields["Automatic microphone mute"])
        assertEquals("Enabled", idleFields["Call sound effects"])
        assertEquals("0 restarts", idleFields["Recognition restart count"])
        assertEquals("No failure recorded", idleFields["Last recognition failure recoverable"])

        // Restart count stays cumulative for the call and a failure flag survives a later success.
        val recoveredFields = microphoneDiagnosticsFields(
            CallState(
                active = true,
                phase = Phase.Listening,
                microphone = MicrophoneDiagnostics(
                    lastTransition = MicrophoneReason.LISTENING,
                    restartCount = 2,
                    lastFailureRecoverable = true,
                ),
            ),
        ).associate { it.label to it.value }
        assertEquals("Listening", recoveredFields["Microphone state"])
        assertEquals("Started listening", recoveredFields["Latest microphone transition"])
        assertEquals("2 restarts", recoveredFields["Recognition restart count"])
        assertEquals("Recoverable", recoveredFields["Last recognition failure recoverable"])
    }
}
