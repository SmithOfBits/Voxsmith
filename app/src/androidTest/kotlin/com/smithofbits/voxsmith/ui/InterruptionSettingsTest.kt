package com.smithofbits.voxsmith.ui

import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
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
private const val DESCRIPTION =
    "Interrupt the assistant by speaking while it replies. The microphone remains active during playback."

@RunWith(AndroidJUnit4::class)
class InterruptionSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun settingsNaturalInterruptionSwitchDefaultsOffExplainsAndToggles() {
        val changes = mutableListOf<Boolean>()
        compose.runOnUiThread {
            compose.activity.setContent {
                VoxsmithTheme(darkTheme = false) {
                    var naturalInterruption by remember { mutableStateOf(false) }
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
                        naturalInterruption = naturalInterruption,
                        onNaturalInterruption = {
                            naturalInterruption = it
                            changes += it
                        },
                    )
                }
            }
        }
        compose.onNodeWithText("Natural interruption").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(DESCRIPTION).performScrollTo().assertIsDisplayed()
        val toggle = compose.onNodeWithContentDescription("Natural interruption")
        toggle.performScrollTo().assertIsOff()
        toggle.performClick()
        toggle.assertIsOn()
        toggle.performClick()
        toggle.assertIsOff()
        compose.runOnIdle { assertEquals(listOf(true, false), changes) }
    }

    @Test
    fun settingsWithoutNaturalInterruptionArgumentsRemainOffByDefault() {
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
        compose.onNodeWithText("Natural interruption").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Natural interruption").performScrollTo().assertIsOff()
    }
}
