package com.smithofbits.voxsmith.voice

import android.speech.SpeechRecognizer
import com.smithofbits.voxsmith.voice.RecognitionPolicy.ErrorAction
import com.smithofbits.voxsmith.voice.RecognitionPolicy.MicrophoneGate
import com.smithofbits.voxsmith.voice.RecognitionPolicy.TimeoutAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionPolicyTest {
    private fun timeoutAction(
        automaticMicrophoneMute: Boolean = false,
        readyForSpeech: Boolean = true,
        speechBegan: Boolean = false,
        speechEnded: Boolean = false,
        gate: MicrophoneGate = MicrophoneGate.ALLOWED,
    ): TimeoutAction = RecognitionPolicy.captureTimeoutAction(
        automaticMicrophoneMute = automaticMicrophoneMute,
        readyForSpeech = readyForSpeech,
        speechBegan = speechBegan,
        speechEnded = speechEnded,
        gate = gate,
    )

    @Test
    fun legacyDefaultsToAutomaticMuteAndCaptureSilenceNeedsReadyIdle() {
        assertTrue(RecognitionPolicy.LEGACY_AUTOMATIC_MICROPHONE_MUTE)
        assertEquals(TimeoutAction.SILENCE, timeoutAction())
        assertEquals(
            TimeoutAction.RECOVERABLE_FAILURE,
            timeoutAction(automaticMicrophoneMute = RecognitionPolicy.LEGACY_AUTOMATIC_MICROPHONE_MUTE),
        )
        assertEquals(TimeoutAction.RECOVERABLE_FAILURE, timeoutAction(readyForSpeech = false))
        assertEquals(TimeoutAction.RECOVERABLE_FAILURE, timeoutAction(speechBegan = true))
        assertEquals(TimeoutAction.RECOVERABLE_FAILURE, timeoutAction(speechEnded = true))
    }

    @Test
    fun microphoneGateRequiresPermissionAllowedAppOpAndUnmutedMicrophone() {
        assertEquals(MicrophoneGate.ALLOWED, RecognitionPolicy.microphoneGate(true, true, false))
        assertEquals(MicrophoneGate.PERMISSION_DENIED, RecognitionPolicy.microphoneGate(false, true, false))
        assertEquals(MicrophoneGate.PERMISSION_DENIED, RecognitionPolicy.microphoneGate(true, false, false))
        assertEquals(MicrophoneGate.PERMISSION_DENIED, RecognitionPolicy.microphoneGate(false, false, true))
        assertEquals(MicrophoneGate.MICROPHONE_MUTED, RecognitionPolicy.microphoneGate(true, true, true))
    }

    @Test
    fun captureTimeoutFailsClosedForPermissionLossAndMicrophoneBlock() {
        assertEquals(
            TimeoutAction.PERMISSION_FAILURE,
            timeoutAction(gate = MicrophoneGate.PERMISSION_DENIED),
        )
        assertEquals(
            TimeoutAction.MICROPHONE_MUTED_FAILURE,
            timeoutAction(gate = MicrophoneGate.MICROPHONE_MUTED),
        )
        assertEquals(
            TimeoutAction.PERMISSION_FAILURE,
            timeoutAction(automaticMicrophoneMute = true, gate = MicrophoneGate.PERMISSION_DENIED),
        )
        assertEquals(
            TimeoutAction.MICROPHONE_MUTED_FAILURE,
            timeoutAction(readyForSpeech = false, speechBegan = true, gate = MicrophoneGate.MICROPHONE_MUTED),
        )
    }

    @Test
    fun noMatchAndSpeechTimeoutAreSilence() {
        assertEquals(
            ErrorAction.SILENCE,
            RecognitionPolicy.recognitionErrorAction(SpeechRecognizer.ERROR_NO_MATCH),
        )
        assertEquals(
            ErrorAction.SILENCE,
            RecognitionPolicy.recognitionErrorAction(SpeechRecognizer.ERROR_SPEECH_TIMEOUT),
        )
    }

    @Test
    fun busyAndDisconnectedRecoverForRecognitionAndSupportOnly() {
        val transient = listOf(
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
        )
        for (code in transient) {
            assertEquals(
                ErrorAction.RECOVERABLE_FAILURE,
                RecognitionPolicy.recognitionErrorAction(code),
            )
            assertEquals(
                ErrorAction.RECOVERABLE_FAILURE,
                RecognitionPolicy.supportErrorAction(code),
            )
        }
        val permanent = listOf(
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT,
            SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS,
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            12_345,
        )
        for (code in permanent) {
            assertEquals(
                "Speech error $code must fail closed",
                ErrorAction.PERMANENT_FAILURE,
                RecognitionPolicy.recognitionErrorAction(code),
            )
            assertEquals(
                "Support error $code must fail closed",
                ErrorAction.PERMANENT_FAILURE,
                RecognitionPolicy.supportErrorAction(code),
            )
        }
    }
}
