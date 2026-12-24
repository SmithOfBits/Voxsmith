package com.smithofbits.voxsmith.voice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

/**
 * API 37 AOSP emulator checks for fail-closed missing-engine behavior. These tests never
 * start recording or synthesize audio; they skip entirely when a relevant engine exists.
 */
@RunWith(AndroidJUnit4::class)
class AndroidVoiceMissingEngineTest {

    @Test
    fun voiceInputWithoutRecognizerFailsClosed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val hasRecognizer =
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ||
                SpeechRecognizer.isRecognitionAvailable(context)
        assumeFalse("Skipping: device has a speech recognition service", hasRecognizer)

        val input = AndroidVoiceInput(context)
        var endCalls = 0
        val failure = runCatching {
            runBlocking {
                input.listen("en-US") { endCalls++ }
            }
        }.exceptionOrNull()

        assertTrue("Expected VoiceFailure, got $failure", failure is VoiceFailure)
        assertTrue("Failure message should be actionable", !failure?.message.isNullOrBlank())
        assertEquals("Missing engine must not signal end-of-speech", 0, endCalls)

        input.stop()
        instrumentation.waitForIdleSync()
    }

    @Test
    fun voiceOutputWithoutTtsEngineFailsClosed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeFalse("Skipping: device has a text-to-speech engine", hasTtsEngine(context))

        val output = AndroidVoiceOutput(context)
        val failure = runCatching {
            runBlocking {
                output.prepare("en-US", 1.0f)
            }
        }.exceptionOrNull()

        assertTrue("Expected VoiceFailure, got $failure", failure is VoiceFailure)
        assertTrue("Failure message should be actionable", !failure?.message.isNullOrBlank())

        val speakFailure = runCatching {
            runBlocking {
                output.speak("hello")
            }
        }.exceptionOrNull()
        assertTrue("Expected unprepared output to fail closed", speakFailure is VoiceFailure)

        output.stop()
        output.close()
        output.close()
        instrumentation.waitForIdleSync()
    }

    private fun hasTtsEngine(context: Context): Boolean {
        val services = context.packageManager.queryIntentServices(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            PackageManager.MATCH_ALL
        )
        return services.isNotEmpty()
    }
}
