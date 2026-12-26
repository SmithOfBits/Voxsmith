package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smithofbits.voxsmith.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private const val BACKGROUND_DESCRIPTION =
    "Keep the call running in the background or with the screen locked. The microphone may remain active until you mute or end the call. Ongoing notification controls show call status and provide Mute, Unmute, and End. Applies to the next call."

@RunWith(AndroidJUnit4::class)
class BackgroundConversationsSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun settingsBackgroundConversationsSwitchDefaultsOffExplainsDisclosureAndToggles() {
        val changes = mutableListOf<Boolean>()
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = false) {
                    var backgroundConversations by remember { mutableStateOf(false) }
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
                        naturalInterruption = true,
                        onNaturalInterruption = {},
                        backgroundConversations = backgroundConversations,
                        onBackgroundConversations = {
                            backgroundConversations = it
                            changes += it
                        },
                    )
                }
            }
        }
        compose.onNodeWithText("v0.4.1").assertIsDisplayed()
        compose.onNodeWithText("Background conversations").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(BACKGROUND_DESCRIPTION).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("microphone may remain active until you mute or end the call", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Ongoing notification controls show call status and provide Mute, Unmute, and End", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        val toggle = compose.onNodeWithContentDescription("Background conversations")
        toggle.performScrollTo().assertIsOff()
        toggle.performClick()
        toggle.assertIsOn()
        toggle.performClick()
        toggle.assertIsOff()
        compose.runOnIdle { assertEquals(listOf(true, false), changes) }
        compose.onNodeWithText("foreground-only voice client", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun backgroundConversationsWithoutTrailingArgumentsRemainsOffByDefault() {
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = false) {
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
                        callActive = false,
                        onConnect = { _, _, _, _ -> },
                        onSpeech = { _, _ -> },
                        onStreaming = {},
                        onForget = {},
                        onBack = {},
                        onBrowseSessions = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Background conversations").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Background conversations").performScrollTo().assertIsOff()
        compose.onNodeWithText("foreground-only voice client", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun backgroundConversationsToggleIsIndependentOfStreamingAndNaturalInterruption() {
        val changes = mutableListOf<String>()
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = false) {
                    var streaming by remember { mutableStateOf(false) }
                    var naturalInterruption by remember { mutableStateOf(true) }
                    var backgroundConversations by remember { mutableStateOf(false) }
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
                            changes += "streaming=$it"
                            streaming = it
                        },
                        onForget = {},
                        onBack = {},
                        onBrowseSessions = {},
                        naturalInterruption = naturalInterruption,
                        onNaturalInterruption = {
                            changes += "natural=$it"
                            naturalInterruption = it
                        },
                        backgroundConversations = backgroundConversations,
                        onBackgroundConversations = {
                            changes += "background=$it"
                            backgroundConversations = it
                        },
                    )
                }
            }
        }
        val backgroundToggle = compose.onNodeWithContentDescription("Background conversations")
        backgroundToggle.performScrollTo().assertIsOff()
        backgroundToggle.performClick()
        backgroundToggle.assertIsOn()
        compose.runOnIdle {
            assertEquals(listOf("background=true"), changes)
        }
        // Other switches must have kept their own values.
        compose.onNodeWithContentDescription("Streaming responses").performScrollTo().assertIsOff()
        compose.onNodeWithContentDescription("Natural interruption").performScrollTo().assertIsOn()

        backgroundToggle.performScrollTo().performClick()
        backgroundToggle.assertIsOff()
        compose.runOnIdle { assertEquals(listOf("background=true", "background=false"), changes) }

        // Natural and streaming still toggle independently and do not change background.
        compose.onNodeWithContentDescription("Streaming responses").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Streaming responses").assertIsOn()
        compose.onNodeWithContentDescription("Natural interruption").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Streaming responses").performScrollTo().assertIsOn()
        compose.onNodeWithContentDescription("Natural interruption").assertIsOff()
        backgroundToggle.performScrollTo().assertIsOff()
        compose.runOnIdle {
            assertEquals(
                listOf("background=true", "background=false", "streaming=true", "natural=false"),
                changes,
            )
        }
    }

    @Test
    fun backgroundConversationsSwitchIsDisabledDuringCall() {
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = false) {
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
                        backgroundConversations = false,
                        onBackgroundConversations = {},
                    )
                }
            }
        }
        compose.onNodeWithContentDescription("Background conversations")
            .performScrollTo()
            .assertIsOff()
            .assertIsNotEnabled()
    }
}
