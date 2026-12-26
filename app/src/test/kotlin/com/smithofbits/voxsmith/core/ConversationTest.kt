package com.smithofbits.voxsmith.core

import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import com.smithofbits.voxsmith.speech.prepareSpeech
import com.smithofbits.voxsmith.speech.speechChunks
import com.smithofbits.voxsmith.voice.GatedChunk
import com.smithofbits.voxsmith.voice.SpeechQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationTest {
    @Test
    fun halfDuplexStartsListeningSpeaksOnceAndSettlesBeforeNextCapture() = runTest {
        val f = Fixture(this)
        f.output.autoSpeak = false
        f.remote.turnFactory = {
            flowOf(TurnUpdate.Waiting, TurnUpdate.Finished("Hello there"))
        }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1.2f, hasMic = true)
        assertEquals(Phase.Connecting, conversation.state.value.phase)
        assertTrue(conversation.state.value.active)

        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(listOf("ses_1"), f.remote.checked)
        assertEquals(listOf("en-US" to 1.2f), f.output.prepares)
        assertEquals(1, f.audio.acquireCalls)
        assertEquals(1, f.input.captures.size)
        assertEquals("en-US", f.input.captures[0].language)

        f.input.end(0)
        runCurrent()
        assertEquals(Phase.Transcribing, conversation.state.value.phase)

        f.input.complete(0, "  Hello  ")
        advanceUntilIdle()

        val speaking = conversation.state.value
        assertEquals(Phase.Speaking, speaking.phase)
        assertEquals(listOf(Line(true, "Hello"), Line(false, "Hello there")), speaking.transcript)
        assertEquals(listOf("Hello there"), f.prepared)
        assertEquals(listOf("speech:Hello there"), f.output.spoken)
        assertEquals(1, f.output.speaks.size)
        assertEquals(1, f.input.captures.size)
        assertEquals(1, f.remote.turnCalls)
        val submission = f.remote.submitted.single()
        assertEquals("ses_1", submission.sessionId)
        assertEquals("Hello", submission.text)
        assertMsgId(submission.promptId)

        f.output.completeSpeak(0)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(1, f.input.captures.size)

        advanceTimeBy(Conversation.ACOUSTIC_SETTLE_MS - 1)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(1, f.input.captures.size)

        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)

        // A late end-of-speech callback from the first capture must be ignored.
        f.input.end(0)
        runCurrent()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(1, f.remote.submitted.size)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertTrue(conversation.state.value.transcript.isEmpty())
    }

    @Test
    fun everyAcceptedUtteranceGetsAUniqueMsgUuid() = runTest {
        val f = Fixture(this)
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("ok")) }
        val conversation = f.conversation

        conversation.start("ses_1", "en-GB", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "first")
        advanceUntilIdle()
        f.input.complete(1, "second")
        advanceUntilIdle()

        assertEquals(2, f.remote.turnCalls)
        assertEquals(2, f.remote.submitted.size)
        val ids = f.remote.submitted.map { it.promptId }
        assertNotEquals(ids[0], ids[1])
        ids.forEach(::assertMsgId)
        assertEquals(listOf("first", "second"), f.remote.submitted.map { it.text })
        assertEquals(
            listOf(Line(true, "first"), Line(false, "ok"), Line(true, "second"), Line(false, "ok")),
            conversation.state.value.transcript,
        )

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun transcriptIsBoundedInMemoryAndClearedOnEnd() = runTest {
        val f = Fixture(this)
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("reply")) }
        val conversation = f.conversation
        val turns = Conversation.MAX_TRANSCRIPT_LINES / 2 + 5

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        repeat(turns) { index ->
            f.input.complete(f.input.captures.lastIndex, "u$index")
            advanceUntilIdle()
        }

        val transcript = conversation.state.value.transcript
        assertEquals(Conversation.MAX_TRANSCRIPT_LINES, transcript.size)
        assertEquals(Line(true, "u5"), transcript.first())
        assertEquals(Line(false, "reply"), transcript.last())
        assertEquals(turns, f.remote.submitted.size)
        assertEquals(turns, f.remote.submitted.map { it.promptId }.toSet().size)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
        assertTrue(conversation.state.value.transcript.isEmpty())
    }

    @Test
    fun muteStopsCapturePreventsRecordingAndIgnoresLateCaptureResults() = runTest {
        val f = Fixture(this)
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(1, f.input.captures.size)
        val oldCapture = f.input.captures[0]

        conversation.toggleMute()
        assertTrue(conversation.state.value.muted)
        assertEquals(Phase.Muted, conversation.state.value.phase)
        assertTrue(conversation.state.value.active)
        assertEquals(1, f.input.stopCalls)

        runCurrent()
        oldCapture.onEnd()
        f.input.complete(0, "late utterance")
        advanceUntilIdle()

        assertEquals(Phase.Muted, conversation.state.value.phase)
        assertTrue(conversation.state.value.muted)
        assertTrue(conversation.state.value.transcript.isEmpty())
        assertEquals(0, f.remote.turnCalls)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(1, f.input.captures.size)

        conversation.toggleMute()
        assertFalse(conversation.state.value.muted)
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        runCurrent()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals("en-US", f.input.captures[1].language)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun manualStopEndsPlaybackAndResumesListeningOnceAfterSettling() = runTest {
        val f = Fixture(this)
        f.output.autoSpeak = false
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Read me")) }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "Go")
        advanceUntilIdle()
        assertEquals(Phase.Speaking, conversation.state.value.phase)
        assertEquals(1, f.output.speaks.size)

        conversation.stopSpeaking()
        assertTrue(conversation.state.value.active)
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(1, f.output.stopCalls)
        assertEquals(0, f.audio.releaseCalls)
        runCurrent()
        assertEquals(1, f.input.captures.size)

        // A stubborn output may still complete late; it must not drive state.
        f.output.completeSpeak(0)
        advanceTimeBy(Conversation.ACOUSTIC_SETTLE_MS - 1)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(1, f.input.captures.size)

        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(1, f.remote.submitted.size)
        assertEquals(1, f.remote.turnCalls)
        assertEquals(listOf("speech:Read me"), f.output.spoken)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun endStopsEverythingClearsTranscriptAndIgnoresLateCallbacksAndRestarts() = runTest {
        val f = Fixture(this)
        f.output.autoSpeak = false
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Bye")) }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "Hello")
        advanceUntilIdle()
        assertEquals(2, conversation.state.value.transcript.size)
        assertEquals(Phase.Speaking, conversation.state.value.phase)

        conversation.end()
        assertEquals(Phase.Ending, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertTrue(conversation.state.value.transcript.isEmpty())
        assertNull(conversation.state.value.request)
        assertFalse(conversation.state.value.replying)
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)

        f.input.end(0)
        f.output.completeSpeak(0)
        f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertEquals(1, f.remote.submitted.size)
        assertEquals(1, f.input.captures.size)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.output.closeCalls)

        // End while the microphone is actually open; its late result is discarded.
        conversation.start("ses_2", "el-GR", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(2, f.input.captures.size)
        val capture = f.input.captures[1]

        conversation.end()
        assertEquals(Phase.Ending, conversation.state.value.phase)
        assertEquals(2, f.input.stopCalls)
        capture.onEnd()
        f.input.completePending("too late")
        advanceUntilIdle()

        assertEquals(Phase.Ready, conversation.state.value.phase)
        assertEquals(1, f.remote.submitted.size)
        assertEquals(2, f.input.captures.size)
        assertEquals(2, f.audio.releaseCalls)
        assertEquals(2, f.output.closeCalls)
    }

    @Test
    fun focusLossCleansUpShowsSafeErrorAndAllowsRestart() = runTest {
        val f = Fixture(this)
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("unused")) }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        val capture = f.input.captures[0]

        f.audio.loseFocus()
        advanceUntilIdle()
        val error = conversation.state.value
        assertEquals(Phase.Error, error.phase)
        assertFalse(error.active)
        assertEquals("Audio focus was lost.", error.error)
        assertTrue(error.transcript.isEmpty())
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)

        capture.onEnd()
        f.input.complete(0, "late after focus loss")
        advanceUntilIdle()
        assertEquals(Phase.Error, conversation.state.value.phase)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(1, f.audio.releaseCalls)

        conversation.start("ses_2", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(2, f.input.captures.size)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
    }

    @Test
    fun silenceRetriesWithPacingThenAutoMutesAndUnmuteResumes() = callTest { f ->
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(1, f.input.captures.size)
        val initialMicrophone = conversation.state.value.microphone
        assertTrue(initialMicrophone.automaticMicrophoneMute)
        assertTrue(initialMicrophone.callSoundEffects)
        assertNull(initialMicrophone.lastFailureRecoverable)

        f.input.complete(0, "   ")
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertNull(conversation.state.value.error)

        advanceTimeBy(Conversation.RETRY_BASE_DELAY_MS - 1)
        runCurrent()
        assertEquals(1, f.input.captures.size)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)

        f.input.complete(1, "")
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        advanceTimeBy(Conversation.RETRY_BASE_DELAY_MS * 2 - 1)
        runCurrent()
        assertEquals(2, f.input.captures.size)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(3, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)

        f.input.complete(2, "   ")
        runCurrent()
        val paused = conversation.state.value
        assertEquals(Phase.Muted, paused.phase)
        assertTrue(paused.muted)
        assertTrue(paused.active)
        assertEquals(Conversation.NO_SPEECH_HINT, paused.error)
        assertEquals(1L, paused.muteRevision)
        assertEquals(MicrophoneReason.AUTO_MUTED, paused.microphone.lastTransition)
        assertEquals(2, paused.microphone.restartCount)
        assertEquals(listOf(true, true, true), f.input.automaticMuteFlags)
        assertEquals(3, f.input.captures.size)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(0, f.output.closeCalls)
        assertEquals(0, f.audio.releaseCalls)

        advanceTimeBy(10_000)
        advanceUntilIdle()
        assertEquals(3, f.input.captures.size)
        assertEquals(Phase.Muted, conversation.state.value.phase)

        conversation.toggleMute()
        assertFalse(conversation.state.value.muted)
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertNull(conversation.state.value.error)
        assertEquals(2L, conversation.state.value.muteRevision)
        runCurrent()
        assertEquals(4, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(2, conversation.state.value.microphone.restartCount)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
    }

    @Test
    fun automaticMuteOffRestartsProlongedSilenceWithCappedBackoffThenSpeaksWithSoundOff() = callTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Reply")) }
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            automaticMicrophoneMute = false, callSoundEffects = false,
        )
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        val startedAt = testScheduler.currentTime
        var restarts = 0
        while (testScheduler.currentTime - startedAt < 600_000L) {
            val expectedDelay = when (restarts) {
                0 -> 500L
                1 -> 1_000L
                else -> 2_000L
            }
            completeBlank(f, conversation)
            assertEquals(MicrophoneReason.SILENCE, conversation.state.value.microphone.lastTransition)
            awaitRestart(f, conversation, expectedDelay)
            restarts++
            assertEquals(restarts, conversation.state.value.microphone.restartCount)
            assertEquals(MicrophoneReason.RETRY, conversation.state.value.microphone.lastTransition)
        }
        assertTrue(testScheduler.currentTime - startedAt >= 600_000L)
        val totalRestarts = restarts
        assertEquals(totalRestarts, conversation.state.value.microphone.restartCount)
        assertEquals(totalRestarts + 1, f.input.captures.size)
        assertFalse(conversation.state.value.muted)
        assertNull(conversation.state.value.error)
        assertEquals(0, f.remote.submitted.size)
        assertTrue(conversation.state.value.transcript.isEmpty())

        f.input.complete(f.input.captures.lastIndex, "  Hello  ")
        advanceUntilIdle()
        assertEquals(1, f.remote.submitted.size)
        assertEquals("Hello", f.remote.submitted.single().text)
        assertEquals(
            listOf(Line(true, "Hello"), Line(false, "Reply")),
            conversation.state.value.transcript,
        )
        assertEquals(listOf("speech:Reply"), f.output.spoken)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(totalRestarts, conversation.state.value.microphone.restartCount)
        assertFalse(conversation.state.value.microphone.automaticMicrophoneMute)
        assertFalse(conversation.state.value.microphone.callSoundEffects)
        assertEquals(totalRestarts + 2, f.input.captures.size)
        assertEquals(f.input.captures.size, f.input.automaticMuteFlags.size)
        assertTrue(f.input.automaticMuteFlags.all { !it })
    }

    @Test
    fun manualMuteDuringBackoffStaysUntilUnmutedAndReentryOrTurnAreNotRestarts() = callTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Reply")) }
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            automaticMicrophoneMute = false,
        )
        advanceUntilIdle()
        completeBlank(f, conversation)
        awaitRestart(f, conversation, Conversation.RETRY_BASE_DELAY_MS)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        completeBlank(f, conversation)
        conversation.toggleMute()
        val muted = conversation.state.value
        assertTrue(muted.muted)
        assertEquals(Phase.Muted, muted.phase)
        assertEquals(1L, muted.muteRevision)
        assertEquals(MicrophoneReason.USER_MUTED, muted.microphone.lastTransition)
        assertEquals(1, muted.microphone.restartCount)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, f.input.captures.size)
        assertTrue(conversation.state.value.muted)
        assertEquals(1L, conversation.state.value.muteRevision)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        assertEquals(0, f.remote.submitted.size)

        conversation.toggleMute()
        assertFalse(conversation.state.value.muted)
        assertEquals(2L, conversation.state.value.muteRevision)
        runCurrent()
        assertEquals(3, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(1, conversation.state.value.microphone.restartCount)

        f.input.complete(f.input.captures.lastIndex, "Hello")
        advanceUntilIdle()
        assertEquals(1, f.remote.submitted.size)
        assertEquals(
            listOf(Line(true, "Hello"), Line(false, "Reply")),
            conversation.state.value.transcript,
        )
        assertEquals(4, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(1, conversation.state.value.microphone.restartCount)

        completeBlank(f, conversation)
        awaitRestart(f, conversation, 500L)
        assertEquals(2, conversation.state.value.microphone.restartCount)
    }

    @Test
    fun endDuringPendingSilenceRestartCancelsRestartAndCleansUp() = callTest { f ->
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            automaticMicrophoneMute = false,
        )
        advanceUntilIdle()
        completeBlank(f, conversation)
        awaitRestart(f, conversation, Conversation.RETRY_BASE_DELAY_MS)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        completeBlank(f, conversation)
        assertEquals(MicrophoneReason.SILENCE, conversation.state.value.microphone.lastTransition)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        conversation.end()
        assertEquals(Phase.Ending, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertEquals(
            listOf(1, 1, 1, 1),
            listOf(f.input.stopCalls, f.output.stopCalls, f.output.closeCalls, f.audio.releaseCalls),
        )
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(Phase.Ready, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertEquals(2, f.input.captures.size)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(0, conversation.state.value.microphone.restartCount)
    }

    @Test
    fun audioPauseDuringPendingSilenceRestartRequiresResumeAndIsNotRestart() = callTest { f ->
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            automaticMicrophoneMute = false,
        )
        advanceUntilIdle()
        completeBlank(f, conversation)
        awaitRestart(f, conversation, Conversation.RETRY_BASE_DELAY_MS)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        completeBlank(f, conversation)
        f.audio.pause()
        runCurrent()
        val paused = conversation.state.value
        assertTrue(paused.active)
        assertTrue(paused.audioPaused)
        assertEquals(Phase.Waiting, paused.phase)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.input.stopCalls)
        assertEquals(MicrophoneReason.AUDIO_PAUSED, paused.microphone.lastTransition)
        assertEquals(1, paused.microphone.restartCount)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, f.input.captures.size)
        assertTrue(conversation.state.value.audioPaused)
        assertEquals(MicrophoneReason.AUDIO_PAUSED, conversation.state.value.microphone.lastTransition)
        conversation.resumeAudio()
        runCurrent()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertFalse(conversation.state.value.audioPaused)
        assertEquals(3, f.input.captures.size)
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, conversation.state.value.microphone.restartCount)
    }

    @Test
    fun terminalVoiceFailureEndsImmediatelyWithSnapshotDiagnostics() = callTest { f ->
        val conversation = f.conversation
        conversation.start(
            "ses_1", "el-GR", 1f, hasMic = true,
            automaticMicrophoneMute = false, callSoundEffects = false,
        )
        advanceUntilIdle()
        f.input.fail(
            0,
            VoiceFailure(
                "On-device speech recognition for Greek isn't installed.",
                recoverable = false,
            ),
        )
        runCurrent()
        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals("On-device speech recognition for Greek isn't installed.", failed.error)
        assertEquals(1, f.input.captures.size)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(
            listOf(1, 1, 1, 1),
            listOf(f.input.stopCalls, f.output.stopCalls, f.output.closeCalls, f.audio.releaseCalls),
        )
        assertEquals(0, failed.microphone.restartCount)
        assertEquals(false, failed.microphone.lastFailureRecoverable)
        assertEquals(MicrophoneReason.FAILURE, failed.microphone.lastTransition)
        assertFalse(failed.microphone.automaticMicrophoneMute)
        assertFalse(failed.microphone.callSoundEffects)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(Phase.Error, conversation.state.value.phase)
        assertEquals(1, f.input.captures.size)
    }

    @Test
    fun recoverableVoiceFailureRetriesWithBackoffThenSpeaksNormally() = callTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Reply")) }
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            automaticMicrophoneMute = false,
        )
        advanceUntilIdle()
        f.input.fail(
            0,
            VoiceFailure("Speech recognition is busy. Wait a moment and try again.", recoverable = true),
        )
        runCurrent()
        val failedOnce = conversation.state.value
        assertTrue(failedOnce.active)
        assertEquals(Phase.Waiting, failedOnce.phase)
        assertNull(failedOnce.error)
        assertEquals(true, failedOnce.microphone.lastFailureRecoverable)
        assertEquals(0, failedOnce.microphone.restartCount)
        assertEquals(0, f.remote.submitted.size)
        awaitRestart(f, conversation, 500L)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        f.input.complete(1, "Hello")
        advanceUntilIdle()
        assertEquals(1, f.remote.submitted.size)
        assertEquals("Hello", f.remote.submitted.single().text)
        assertEquals(
            listOf(Line(true, "Hello"), Line(false, "Reply")),
            conversation.state.value.transcript,
        )
        assertEquals(listOf("speech:Reply"), f.output.spoken)
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertNull(conversation.state.value.error)
        assertEquals(true, conversation.state.value.microphone.lastFailureRecoverable)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        assertEquals(3, f.input.captures.size)
    }

    @Test
    fun recoverableVoiceFailureEndsAfterThreeAttemptsWithBackoff() = callTest { f ->
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            automaticMicrophoneMute = false,
        )
        advanceUntilIdle()
        val failure = VoiceFailure("Speech recognition is busy. Wait a moment and try again.", recoverable = true)
        f.input.fail(0, failure)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(true, conversation.state.value.microphone.lastFailureRecoverable)
        assertEquals(0, conversation.state.value.microphone.restartCount)
        awaitRestart(f, conversation, 500L)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        f.input.fail(1, failure)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(true, conversation.state.value.microphone.lastFailureRecoverable)
        assertEquals(1, conversation.state.value.microphone.restartCount)
        awaitRestart(f, conversation, 1_000L)
        assertEquals(2, conversation.state.value.microphone.restartCount)
        f.input.fail(2, failure)
        runCurrent()
        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals(failure.message, failed.error)
        assertEquals(3, f.input.captures.size)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(
            listOf(1, 1, 1, 1),
            listOf(f.input.stopCalls, f.output.stopCalls, f.output.closeCalls, f.audio.releaseCalls),
        )
        assertEquals(2, failed.microphone.restartCount)
        assertEquals(true, failed.microphone.lastFailureRecoverable)
        assertEquals(MicrophoneReason.FAILURE, failed.microphone.lastTransition)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(Phase.Error, conversation.state.value.phase)
        assertEquals(3, f.input.captures.size)
    }

    @Test
    fun mixedBlankAndFailureSequencesResetStreaksSeparatelyWithCumulativeRestarts() = callTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Reply")) }
        val conversation = f.conversation
        val failure = VoiceFailure("Synthetic transient failure.", recoverable = true)
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        completeBlank(f, conversation)
        awaitRestart(f, conversation, 500L)
        completeBlank(f, conversation)
        awaitRestart(f, conversation, 1_000L)
        f.input.fail(f.input.captures.lastIndex, failure)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(true, conversation.state.value.microphone.lastFailureRecoverable)
        awaitRestart(f, conversation, 500L)
        completeBlank(f, conversation)
        awaitRestart(f, conversation, 500L)
        assertFalse(conversation.state.value.muted)
        assertNull(conversation.state.value.error)
        assertEquals(4, conversation.state.value.microphone.restartCount)

        f.input.fail(f.input.captures.lastIndex, failure)
        runCurrent()
        awaitRestart(f, conversation, 500L)
        f.input.fail(f.input.captures.lastIndex, failure)
        runCurrent()
        awaitRestart(f, conversation, 1_000L)
        f.input.complete(f.input.captures.lastIndex, "Hello")
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertTrue(conversation.state.value.active)
        assertNull(conversation.state.value.error)
        assertEquals(
            listOf(Line(true, "Hello"), Line(false, "Reply")),
            conversation.state.value.transcript,
        )
        assertEquals(1, f.remote.submitted.size)
        assertEquals(6, conversation.state.value.microphone.restartCount)
        assertEquals(true, conversation.state.value.microphone.lastFailureRecoverable)
    }

    @Test
    fun captureErrorRetriesWithPacingThenFailsWithSanitizedMessage() = runTest {
        val f = Fixture(this)
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()

        f.input.fail(0, IllegalStateException("private microphone detail one"))
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertNull(conversation.state.value.error)
        advanceTimeBy(Conversation.RETRY_BASE_DELAY_MS - 1)
        runCurrent()
        assertEquals(1, f.input.captures.size)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)

        f.input.fail(1, IllegalStateException("private microphone detail two"))
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertNull(conversation.state.value.error)
        advanceTimeBy(Conversation.RETRY_BASE_DELAY_MS * 2 - 1)
        runCurrent()
        assertEquals(2, f.input.captures.size)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(3, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)

        f.input.fail(2, IllegalStateException("private microphone detail three"))
        runCurrent()
        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals("Couldn't hear you. Check your microphone and try again.", failed.error)
        assertFalse(failed.error.orEmpty().contains("private"))
        assertTrue(failed.transcript.isEmpty())
        assertEquals(3, f.input.captures.size)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)
    }

    @Test
    fun voiceFailureDuringCaptureFailsImmediatelyWithoutRetries() = runTest {
        val f = Fixture(this)
        val conversation = f.conversation
        conversation.start("ses_1", "el-GR", 1f, hasMic = true)
        advanceUntilIdle()

        f.input.fail(0, VoiceFailure("On-device speech recognition for Greek isn't installed."))
        runCurrent()
        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals("On-device speech recognition for Greek isn't installed.", failed.error)
        assertEquals(1, f.input.captures.size)
        assertEquals(0, f.remote.submitted.size)
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)

        conversation.end()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
    }

    @Test
    fun missingOfflineVoiceFailsClosedWithoutRetries() = runTest {
        val f = Fixture(this)
        f.output.prepareFailure = VoiceFailure("No offline voice is installed for Greek.")
        val conversation = f.conversation
        conversation.start("ses_1", "el-GR", 1f, hasMic = true)
        advanceUntilIdle()
        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals("No offline voice is installed for Greek.", failed.error)
        assertEquals(1, f.output.prepares.size)
        assertEquals(1, f.remote.checked.size)
        assertTrue(f.input.captures.isEmpty())
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)

        advanceUntilIdle()
        assertEquals(1, f.output.prepares.size)
        assertEquals(1, f.remote.checked.size)
    }

    @Test
    fun terminalErrorsUseOnlySafeMessagesAndRemoteTurnIsCollectedOnce() = runTest {
        val f = Fixture(this)
        val conversation = f.conversation

        f.remote.checkFailure = VoiceFailure("This session is no longer available.")
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        val safe = conversation.state.value
        assertEquals(Phase.Error, safe.phase)
        assertFalse(safe.active)
        assertEquals("This session is no longer available.", safe.error)
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)

        f.remote.checkFailure = IllegalStateException("Authorization: Basic secret-token")
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals("Couldn't start the call.", conversation.state.value.error)
        assertFalse(conversation.state.value.error.orEmpty().contains("secret"))

        f.remote.checkFailure = null
        f.remote.turnFactory = { flow { throw IllegalStateException("raw upstream payload") } }
        conversation.start("ses_2", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        f.input.complete(f.input.captures.lastIndex, "hello")
        advanceUntilIdle()
        val networkError = conversation.state.value
        assertEquals(Phase.Error, networkError.phase)
        assertFalse(networkError.active)
        assertEquals("Connection lost. Try again.", networkError.error)
        assertFalse(networkError.error.orEmpty().contains("payload"))
        assertTrue(networkError.transcript.isEmpty())
        assertEquals(1, f.remote.turnCalls)
        assertEquals(1, f.remote.submitted.size)
        assertEquals("ses_2", f.remote.submitted.single().sessionId)
        advanceUntilIdle()
        assertEquals(1, f.remote.submitted.size)

        f.output.prepareFailure = VoiceFailure("No offline voice is installed.")
        conversation.start("ses_3", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals("No offline voice is installed.", conversation.state.value.error)

        f.output.prepareFailure = null
        f.output.speakFailure = IllegalStateException("raw tts engine detail")
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Speak this")) }
        conversation.start("ses_4", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(f.input.captures.lastIndex, "say it")
        advanceUntilIdle()
        val playbackError = conversation.state.value
        assertEquals(Phase.Error, playbackError.phase)
        assertEquals("Couldn't play the response.", playbackError.error)
        assertFalse(playbackError.error.orEmpty().contains("tts"))
        assertTrue(playbackError.transcript.isEmpty())
    }

    @Test
    fun permissionReplyIsExplicitValidatedRetryableAndRejectsStaleRequest() = runTest {
        val f = Fixture(this)
        val permission = Request(
            id = "req_1",
            title = "Allow command",
            detail = "Run a shell command?",
            kind = RequestKind.PERMISSION,
        )
        f.remote.turnFactory = {
            flow {
                emit(TurnUpdate.Attention(permission))
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "please run it")
        advanceUntilIdle()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(permission, conversation.state.value.request)
        assertFalse(conversation.state.value.replying)
        assertEquals(1, f.remote.submitted.size)

        conversation.reply(permission.copy(id = "req_stale"), "once")
        conversation.reply(permission, "always")
        runCurrent()
        assertTrue(f.remote.replyCalls.isEmpty())
        assertFalse(conversation.state.value.replying)
        assertEquals(permission, conversation.state.value.request)

        val gate = CompletableDeferred<Unit>()
        f.remote.replyGate = gate
        f.remote.replyFailure = IllegalStateException("raw permission failure detail")
        conversation.reply(permission, "once")
        assertTrue(conversation.state.value.replying)
        assertNull(conversation.state.value.error)
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        assertEquals(
            FakeRemoteSession.ReplyCall("ses_1", permission, "once"),
            f.remote.replyCalls[0],
        )
        assertTrue(conversation.state.value.replying)

        conversation.reply(permission, "reject")
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        assertTrue(conversation.state.value.replying)

        gate.complete(Unit)
        runCurrent()
        val failed = conversation.state.value
        assertFalse(failed.replying)
        assertEquals(permission, failed.request)
        assertEquals(Phase.Waiting, failed.phase)
        assertEquals("Couldn't send your reply. Try again.", failed.error)
        assertFalse(failed.error.orEmpty().contains("raw permission"))

        f.remote.replyGate = null
        f.remote.replyFailure = null
        conversation.reply(permission, "reject")
        assertTrue(conversation.state.value.replying)
        assertNull(conversation.state.value.error)
        runCurrent()
        val replied = conversation.state.value
        assertFalse(replied.replying)
        assertNull(replied.request)
        assertNull(replied.error)
        assertEquals(Phase.Waiting, replied.phase)
        assertEquals(2, f.remote.replyCalls.size)
        assertEquals("reject", f.remote.replyCalls[1].answer)

        conversation.reply(permission, "once")
        runCurrent()
        assertEquals(2, f.remote.replyCalls.size)
        assertFalse(conversation.state.value.replying)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
    }

    @Test
    fun questionReplyUsesOptionKeysAndOnlyAllowsCustomWhenRequested() = runTest {
        val f = Fixture(this)
        val updates = Channel<TurnUpdate>(Channel.UNLIMITED)
        f.remote.turnFactory = { updates.receiveAsFlow() }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "ask me")
        runCurrent()
        assertEquals(Phase.Transcribing, conversation.state.value.phase)

        val question = Request(
            id = "q1",
            title = "Pick one",
            detail = "Which option?",
            kind = RequestKind.QUESTION,
            options = mapOf("opt_a" to "Option A"),
        )
        updates.trySend(TurnUpdate.Attention(question))
        runCurrent()
        assertEquals(question, conversation.state.value.request)

        conversation.reply(question, "Option A")
        runCurrent()
        assertTrue(f.remote.replyCalls.isEmpty())
        assertFalse(conversation.state.value.replying)

        conversation.reply(question, "opt_a")
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        assertEquals("opt_a", f.remote.replyCalls[0].answer)
        assertNull(conversation.state.value.request)
        assertEquals(Phase.Waiting, conversation.state.value.phase)

        val customQuestion = Request(
            id = "q2",
            title = "Describe",
            detail = "What should I do?",
            kind = RequestKind.QUESTION,
            custom = true,
        )
        updates.trySend(TurnUpdate.Attention(customQuestion))
        runCurrent()
        assertEquals(customQuestion, conversation.state.value.request)

        conversation.reply(customQuestion, "   ")
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        assertFalse(conversation.state.value.replying)

        conversation.reply(customQuestion, "custom words")
        runCurrent()
        assertEquals(2, f.remote.replyCalls.size)
        assertEquals(customQuestion, f.remote.replyCalls[1].request)
        assertEquals("custom words", f.remote.replyCalls[1].answer)
        assertNull(conversation.state.value.request)

        val external = Request(
            id = "ext1",
            title = "External form",
            detail = "Complete this in OpenCode.",
            kind = RequestKind.EXTERNAL,
            fieldKey = "note",
            custom = true,
        )
        updates.trySend(TurnUpdate.Attention(external))
        runCurrent()
        assertEquals(external, conversation.state.value.request)
        conversation.reply(external, "anything")
        runCurrent()
        assertEquals(2, f.remote.replyCalls.size)
        assertFalse(conversation.state.value.replying)
        assertEquals(external, conversation.state.value.request)

        updates.trySend(TurnUpdate.Finished("All set"))
        advanceUntilIdle()
        assertEquals(1, f.remote.submitted.size)
        assertEquals(
            listOf(Line(true, "ask me"), Line(false, "All set")),
            conversation.state.value.transcript,
        )
        assertEquals(Phase.Listening, conversation.state.value.phase)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun reconnectingUpdatesDoNotResubmitAndFinishedSpeaksRecoveredText() = runTest {
        val f = Fixture(this)
        f.output.autoSpeak = false
        val updates = Channel<TurnUpdate>(Channel.UNLIMITED)
        f.remote.turnFactory = { updates.receiveAsFlow() }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "retry me")
        runCurrent()
        assertEquals(Phase.Transcribing, conversation.state.value.phase)
        assertEquals(1, f.remote.turnCalls)
        assertEquals(1, f.remote.submitted.size)

        updates.trySend(TurnUpdate.Reconnecting)
        runCurrent()
        assertEquals(Phase.Reconnecting, conversation.state.value.phase)
        assertTrue(conversation.state.value.active)

        updates.trySend(TurnUpdate.Waiting)
        runCurrent()
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        assertEquals(1, f.remote.turnCalls)
        assertEquals(1, f.remote.submitted.size)

        updates.trySend(TurnUpdate.Finished("Recovered"))
        runCurrent()
        assertEquals(Phase.Speaking, conversation.state.value.phase)
        assertEquals(listOf("speech:Recovered"), f.output.spoken)
        assertEquals(
            listOf(Line(true, "retry me"), Line(false, "Recovered")),
            conversation.state.value.transcript,
        )
        assertEquals(1, f.remote.turnCalls)
        assertEquals(1, f.remote.submitted.size)

        f.output.completeSpeak(0)
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(2, f.input.captures.size)
        assertEquals(1, f.remote.turnCalls)
        assertEquals(1, f.remote.submitted.size)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun muteDuringSpeakingStillFinishesPlaybackButDoesNotStartCaptureUntilUnmuted() = runTest {
        val f = Fixture(this)
        f.output.autoSpeak = false
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Reply")) }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "Ask")
        advanceUntilIdle()
        assertEquals(Phase.Speaking, conversation.state.value.phase)

        conversation.toggleMute()
        assertTrue(conversation.state.value.muted)
        assertEquals(Phase.Speaking, conversation.state.value.phase)
        runCurrent()

        f.output.completeSpeak(0)
        advanceUntilIdle()
        assertEquals(Phase.Muted, conversation.state.value.phase)
        assertTrue(conversation.state.value.muted)
        assertEquals(1, f.input.captures.size)

        conversation.toggleMute()
        assertFalse(conversation.state.value.muted)
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        runCurrent()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun missingMicFailsImmediatelyWithoutTouchingDependencies() = runTest {
        val f = Fixture(this)
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = false)
        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals(Conversation.MICROPHONE_REQUIRED, failed.error)
        assertTrue(failed.error.orEmpty().contains("Microphone permission"))
        assertEquals(0, f.audio.acquireCalls)
        assertEquals(0, f.audio.releaseCalls)
        assertTrue(f.remote.checked.isEmpty())
        assertEquals(0, f.remote.turnCalls)
        assertEquals(0, f.remote.submitted.size)
        assertTrue(f.input.captures.isEmpty())
        assertEquals(0, f.input.stopCalls)
        assertTrue(f.output.prepares.isEmpty())
        assertEquals(0, f.output.stopCalls)
        assertEquals(0, f.output.closeCalls)

        advanceUntilIdle()
        assertEquals(Phase.Error, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertTrue(f.input.captures.isEmpty())

        conversation.end()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
    }

    @Test
    fun emptyRemoteFlowWithoutFinishedFailsExplicitly() = runTest {
        val f = Fixture(this)
        f.remote.turnFactory = { flowOf() }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "hello")
        advanceUntilIdle()

        val failed = conversation.state.value
        assertEquals(Phase.Error, failed.phase)
        assertFalse(failed.active)
        assertEquals("The turn ended without a response.", failed.error)
        assertTrue(failed.transcript.isEmpty())
        assertEquals(1, f.remote.turnCalls)
        assertEquals(1, f.remote.submitted.size)
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)
    }

    @Test
    fun waitingAndReconnectingClearRequestsAndInvalidateStaleReplies() = runTest {
        val f = Fixture(this)
        val updates = Channel<TurnUpdate>(Channel.UNLIMITED)
        f.remote.turnFactory = { updates.receiveAsFlow() }
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "ask")
        runCurrent()

        val permission = Request(
            id = "req_p1",
            title = "Allow",
            detail = "Run?",
            kind = RequestKind.PERMISSION,
        )
        updates.trySend(TurnUpdate.Attention(permission))
        runCurrent()
        assertEquals(permission, conversation.state.value.request)

        val gate = CompletableDeferred<Unit>()
        f.remote.replyGate = gate
        conversation.reply(permission, "once")
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        assertTrue(conversation.state.value.replying)

        updates.trySend(TurnUpdate.Waiting)
        runCurrent()
        assertNull(conversation.state.value.request)
        assertFalse(conversation.state.value.replying)
        assertEquals(Phase.Waiting, conversation.state.value.phase)
        conversation.reply(permission, "once")
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)
        assertNull(conversation.state.value.request)
        assertFalse(conversation.state.value.replying)

        val second = Request(
            id = "req_p2",
            title = "Allow again",
            detail = "Run another?",
            kind = RequestKind.PERMISSION,
        )
        f.remote.replyGate = null
        updates.trySend(TurnUpdate.Attention(second))
        runCurrent()
        assertEquals(second, conversation.state.value.request)

        updates.trySend(TurnUpdate.Reconnecting)
        runCurrent()
        assertNull(conversation.state.value.request)
        assertFalse(conversation.state.value.replying)
        assertEquals(Phase.Reconnecting, conversation.state.value.phase)
        conversation.reply(second, "reject")
        runCurrent()
        assertEquals(1, f.remote.replyCalls.size)

        updates.trySend(TurnUpdate.Finished("Done"))
        advanceUntilIdle()
        assertEquals(1, f.remote.submitted.size)
        assertEquals(1, f.remote.turnCalls)
        assertEquals(
            listOf(Line(true, "ask"), Line(false, "Done")),
            conversation.state.value.transcript,
        )
        assertEquals(Phase.Listening, conversation.state.value.phase)

        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }

    @Test
    fun parentScopeCancellationCleansUpAndReturnsToReady() = runTest {
        val parentJob = SupervisorJob(coroutineContext[Job])
        val parentScope = CoroutineScope(coroutineContext + parentJob)
        val f = Fixture(parentScope)
        val conversation = f.conversation

        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, conversation.state.value.phase)
        assertEquals(1, f.input.captures.size)

        parentScope.cancel()
        advanceUntilIdle()
        assertEquals(Phase.Ready, conversation.state.value.phase)
        assertFalse(conversation.state.value.active)
        assertTrue(conversation.state.value.transcript.isEmpty())
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.output.stopCalls)
        assertEquals(1, f.output.closeCalls)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(0, f.remote.submitted.size)

        f.input.completePending()
        advanceUntilIdle()
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(0, f.remote.submitted.size)
    }

    @Test
    fun endDuringSuspendedNetworkAndNewCallIgnoreLateUpdates() = runTest {
        val f = Fixture(this)
        val oldTurn = LateTurnFlow()
        val conversation = f.conversation
        try {
            f.remote.turnFactory = { submission ->
                if (submission.sessionId == "ses_old") oldTurn else flowOf(TurnUpdate.Finished("new reply"))
            }

            conversation.start("ses_old", "en-US", 1f, hasMic = true)
            advanceUntilIdle()
            f.input.complete(0, "first call")
            runCurrent()
            oldTurn.awaitStarted()
            assertEquals(Phase.Transcribing, conversation.state.value.phase)
            assertEquals(1, f.remote.submitted.size)

            conversation.end()
            f.input.completePending()
            advanceUntilIdle()
            assertEquals(Phase.Ready, conversation.state.value.phase)

            conversation.start("ses_new", "en-US", 1f, hasMic = true)
            advanceUntilIdle()
            assertEquals(Phase.Listening, conversation.state.value.phase)
            assertEquals(2, f.input.captures.size)

            oldTurn.emitLate(TurnUpdate.Reconnecting)
            oldTurn.emitLate(
                TurnUpdate.Attention(
                    Request("late_req", "Late request", "Should be ignored", RequestKind.PERMISSION),
                ),
            )
            oldTurn.emitLate(TurnUpdate.Finished("late old reply"))
            runCurrent()
            assertEquals(Phase.Listening, conversation.state.value.phase)
            assertTrue(conversation.state.value.transcript.isEmpty())
            assertNull(conversation.state.value.request)
            assertFalse(conversation.state.value.replying)
            assertEquals(listOf("ses_old", "ses_new"), f.remote.checked)
            assertEquals(1, f.remote.submitted.size)
            assertEquals(0, f.prepared.size)
            assertEquals(0, f.output.spoken.size)

            oldTurn.cancel()
            advanceUntilIdle()
            assertEquals(Phase.Listening, conversation.state.value.phase)
            assertTrue(conversation.state.value.transcript.isEmpty())

            f.input.complete(1, "second call")
            advanceUntilIdle()
            assertEquals(2, f.remote.submitted.size)
            assertEquals("ses_new", f.remote.submitted[1].sessionId)
            assertEquals(
                listOf(Line(true, "second call"), Line(false, "new reply")),
                conversation.state.value.transcript,
            )
        } finally {
            oldTurn.cancel()
            conversation.end()
            f.input.completePending()
            advanceUntilIdle()
        }
    }

    @Test
    fun chunkedMarkdownReplyWaitsForLastChunkSettlesOnceKeepsTranscriptAndAudio() = runTest {
        val c = ChunkedFixture(this)
        assertTrue(c.reply.length > 1_200)
        assertFalse(c.prepared.contains("```"))
        val expected = speechChunks(c.prepared, 600).toList()
        assertTrue(expected.size >= 2)
        startChunkedTurn(c)
        assertEquals(listOf(Line(true, "Go"), Line(false, c.reply)), c.conversation.state.value.transcript)
        assertEquals(listOf(c.prepared), c.f.output.spoken)
        for (index in expected.indices) {
            val chunk = c.chunks[index]
            assertEquals(expected[index], chunk.text)
            completeAndRun(chunk.synth)
            assertEquals(1, chunk.playCalls)
            assertEquals(Phase.Speaking, c.conversation.state.value.phase)
            completeAndRun(chunk.play)
            assertEquals(1, chunk.releaseCalls)
        }
        assertEquals(Phase.Waiting to 1, c.conversation.state.value.phase to c.f.input.captures.size)
        assertEquals(Triple(1, 0, 2), Triple(c.f.audio.acquireCalls, c.f.audio.releaseCalls, c.f.audio.selected.value))
        finishSettle(c.f)
        finishCall(c)
    }

    @Test
    fun stopSpeakingDuringChunksPreventsFutureChunksAndKeepsCallAudio() = runTest {
        val c = ChunkedFixture(this)
        startChunkedTurn(c)
        completeAndRun(c.chunks[0].synth)
        val first = c.chunks[0]
        val pending = c.chunks[1]
        assertEquals(1 to 1, first.playCalls to pending.synthCalls)
        assertEquals(0, pending.playCalls)
        c.conversation.stopSpeaking()
        val stopped = c.conversation.state.value
        assertEquals(Phase.Waiting to true, stopped.phase to stopped.active)
        assertEquals(1 to 0, c.f.output.stopCalls to c.f.audio.releaseCalls)
        assertEquals(2, c.f.audio.selected.value)
        runCurrent()
        assertEquals(1 to 1, first.releaseCalls to pending.releaseCalls)
        val created = c.chunks.size
        first.play.complete(Unit)
        pending.synth.complete(Unit)
        runCurrent()
        assertEquals(created to 0, c.chunks.size to pending.playCalls)
        finishSettle(c.f)
        assertEquals(listOf(c.prepared), c.f.output.spoken)
        finishCall(c)
    }

    @Test
    fun endDuringChunkedPlaybackPreventsFutureChunksAndReleasesAudio() = runTest {
        val c = ChunkedFixture(this)
        startChunkedTurn(c)
        completeAndRun(c.chunks[0].synth)
        val first = c.chunks[0]
        val pending = c.chunks[1]
        assertEquals(1 to 1, first.playCalls to pending.synthCalls)
        c.conversation.end()
        val ending = c.conversation.state.value
        assertEquals(Triple(Phase.Ending, false, true), Triple(ending.phase, ending.active, ending.transcript.isEmpty()))
        assertEquals(listOf(1, 1, 1, 1), listOf(c.f.input.stopCalls, c.f.output.stopCalls, c.f.output.closeCalls, c.f.audio.releaseCalls))
        runCurrent()
        val created = c.chunks.size
        first.play.complete(Unit)
        pending.synth.complete(Unit)
        c.f.input.completePending()
        advanceUntilIdle()
        assertEquals(Phase.Ready to 1, c.conversation.state.value.phase to c.f.audio.releaseCalls)
        assertEquals(created to 0, c.chunks.size to pending.playCalls)
        assertEquals(1 to 1, first.releaseCalls to pending.releaseCalls)
    }

    @Test
    fun chunkPlaybackFailureExitsSpeakingWithSafeErrorAndReleasesResources() = runTest {
        val c = ChunkedFixture(this)
        assertTrue(speechChunks(c.prepared, 600).toList().size >= 3)
        startChunkedTurn(c)
        completeAndRun(c.chunks[0].synth)
        completeAndRun(c.chunks[0].play)
        completeAndRun(c.chunks[1].synth)
        val pending = c.chunks[2]
        assertEquals(1, pending.synthCalls)
        c.chunks[1].play.completeExceptionally(VoiceFailure("Speech playback failed. Try again."))
        advanceUntilIdle()
        val failed = c.conversation.state.value
        assertEquals(Phase.Error to false, failed.phase to failed.active)
        assertEquals("Speech playback failed. Try again." to true, failed.error to failed.transcript.isEmpty())
        assertEquals(listOf(1, 1, 1, 1), listOf(c.f.input.stopCalls, c.f.output.stopCalls, c.f.output.closeCalls, c.f.audio.releaseCalls))
        val created = c.chunks.size
        c.chunks.forEach { it.synth.complete(Unit) }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(Phase.Error to created, c.conversation.state.value.phase to c.chunks.size)
        assertEquals(0, pending.playCalls)
        assertTrue(c.chunks.all { it.releaseCalls == 1 })
    }

    @Test
    fun stopSpeakingWhilePreparingNeverStartsLateOutput() = runTest {
        var late: Continuation<String>? = null
        val f = Fixture(this) { _: String ->
            suspendCoroutine<String> { continuation -> late = continuation }
        }
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Late reply")) }
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.input.complete(0, "Go")
        runCurrent()
        assertEquals(Phase.Speaking, conversation.state.value.phase)
        val continuation = requireNotNull(late)
        conversation.stopSpeaking()
        continuation.resume("late prepared output")
        runCurrent()
        assertTrue(f.output.spoken.isEmpty() && f.output.speaks.isEmpty())
        finishSettle(f)
        conversation.end()
        f.input.completePending()
        advanceUntilIdle()
    }
    private fun callTest(block: suspend TestScope.(Fixture) -> Unit) = runTest {
        val f = Fixture(this)
        try {
            block(f)
        } finally {
            f.conversation.end()
            f.input.completePending()
            advanceUntilIdle()
        }
    }

    private fun TestScope.completeBlank(f: Fixture, conversation: Conversation) {
        f.input.complete(f.input.captures.lastIndex, "   ")
        runCurrent()
        val state = conversation.state.value
        assertEquals(Phase.Waiting, state.phase)
        assertTrue(state.active)
        assertFalse(state.muted)
        assertNull(state.error)
    }

    private fun TestScope.awaitRestart(
        f: Fixture,
        conversation: Conversation,
        delayMs: Long,
    ) {
        val before = f.input.captures.size
        advanceTimeBy(delayMs - 1)
        runCurrent()
        assertEquals(before, f.input.captures.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(before + 1, f.input.captures.size)
        assertEquals(Phase.Listening, conversation.state.value.phase)
    }

    private fun assertMsgId(promptId: String) {
        assertTrue(promptId.startsWith("msg_"))
        val raw = promptId.removePrefix("msg_")
        assertEquals(36, raw.length)
        assertNotNull(UUID.fromString(raw))
    }

    private class Fixture(
        scope: CoroutineScope,
        private val prepare: suspend (String) -> String = { "speech:$it" },
    ) {
        val input = FakeVoiceInput()
        val output = FakeVoiceOutput()
        val audio = FakeCallAudio()
        val remote = FakeRemoteSession()
        val prepared = mutableListOf<String>()
        val conversation = Conversation(scope, remote, input, output, audio) { text ->
            prepared += text
            prepare(text)
        }
    }

    private class FakeVoiceInput : VoiceInput {
        class Capture(val language: String) {
            lateinit var onEnd: () -> Unit
            var continuation: Continuation<String>? = null
            var completed = false
        }

        val captures = mutableListOf<Capture>()
        val automaticMuteFlags = mutableListOf<Boolean>()
        var stopCalls = 0

        override suspend fun listen(
            language: String,
            automaticMicrophoneMute: Boolean,
            onEnd: () -> Unit,
        ): String {
            automaticMuteFlags += automaticMicrophoneMute
            return listen(language, onEnd)
        }

        override suspend fun listen(language: String, onEnd: () -> Unit): String {
            val capture = Capture(language)
            capture.onEnd = onEnd
            captures += capture
            // Intentionally non-cancellable so tests can deliver late results.
            return suspendCoroutine { continuation -> capture.continuation = continuation }
        }

        override fun stop() {
            stopCalls++
        }

        fun end(index: Int) {
            captures[index].onEnd()
        }

        fun complete(index: Int, text: String) {
            val capture = captures[index]
            capture.completed = true
            capture.continuation!!.resume(text)
        }

        fun fail(index: Int, cause: Throwable) {
            val capture = captures[index]
            capture.completed = true
            capture.continuation!!.resumeWithException(cause)
        }

        fun completePending(text: String = "") {
            captures.forEachIndexed { index, capture ->
                if (capture.continuation != null && !capture.completed) {
                    complete(index, text)
                }
            }
        }
    }

    private class FakeVoiceOutput : VoiceOutput {
        class Speak(val text: String) {
            var continuation: Continuation<Unit>? = null
        }

        var prepareFailure: Throwable? = null
        var speakFailure: Throwable? = null
        var autoSpeak = true
        var speakHook: (suspend (String) -> Unit)? = null
        var stopHook: (() -> Unit)? = null
        val prepares = mutableListOf<Pair<String, Float>>()
        val spoken = mutableListOf<String>()
        val speaks = mutableListOf<Speak>()
        var stopCalls = 0
        var closeCalls = 0

        override suspend fun prepare(language: String, rate: Float) {
            prepares += language to rate
            prepareFailure?.let { throw it }
        }

        override suspend fun speak(text: String) {
            spoken += text
            speakFailure?.let { throw it }
            speakHook?.let { hook ->
                hook(text)
                return
            }
            if (autoSpeak) return
            val speak = Speak(text)
            speaks += speak
            suspendCoroutine { continuation -> speak.continuation = continuation }
        }

        override fun stop() {
            stopCalls++
            stopHook?.invoke()
        }

        override fun close() {
            closeCalls++
        }

        fun completeSpeak(index: Int) {
            speaks[index].continuation!!.resume(Unit)
        }
    }

    private class ChunkedFixture(scope: CoroutineScope) {
        val reply = buildString {
            append("# Results\n\n")
            repeat(32) { append("- Segment $it keeps **useful prose** and context.\n") }
            append("Read [the guide](https://example.com/guide).\n\n")
            append("```kotlin\nval hidden = 42\n```\n")
            append("Final closing sentence about the outcome.")
        }
        val prepared = prepareSpeech(reply)
        val f = Fixture(scope) { prepareSpeech(it) }
        val conversation = f.conversation
        val chunks = mutableListOf<GatedChunk>()

        init {
            val queue = SpeechQueue { text -> GatedChunk(text).also { chunks += it } }
            f.output.speakHook = { text -> queue.speak(speechChunks(text, 600)) }
            f.output.stopHook = { queue.stop() }
        }
    }

    private fun TestScope.completeAndRun(gate: CompletableDeferred<Unit>) {
        gate.complete(Unit)
        runCurrent()
    }

    private suspend fun TestScope.startChunkedTurn(c: ChunkedFixture) {
        c.f.remote.turnFactory = { flowOf(TurnUpdate.Finished(c.reply)) }
        c.conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertTrue(c.f.audio.select(2))
        c.f.input.complete(0, "Go")
        runCurrent()
        assertEquals(Phase.Speaking, c.conversation.state.value.phase)
    }

    private fun TestScope.finishSettle(f: Fixture) {
        advanceTimeBy(Conversation.ACOUSTIC_SETTLE_MS - 1)
        runCurrent()
        assertEquals(1, f.input.captures.size)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(Phase.Listening, f.conversation.state.value.phase)
        assertEquals(2, f.input.captures.size)
    }

    private fun TestScope.finishCall(c: ChunkedFixture) {
        c.conversation.end()
        c.f.input.completePending()
        advanceUntilIdle()
    }

    private class FakeCallAudio : CallAudio {
        private val mutableRoutes = MutableStateFlow(
            listOf(Route(1, "Phone"), Route(2, "Speaker")),
        )
        override val routes: StateFlow<List<Route>> = mutableRoutes
        private val mutableSelected = MutableStateFlow<Int?>(null)
        override val selected: StateFlow<Int?> = mutableSelected

        private var onLost: (() -> Unit)? = null
        private var onPause: (() -> Unit)? = null
        var acquireCalls = 0
        var releaseCalls = 0

        override fun acquire(onLost: () -> Unit) {
            acquireWithPause(onLost, onLost)
        }

        override fun acquireWithPause(onLost: () -> Unit, onPause: () -> Unit) {
            acquireCalls++
            this.onLost = onLost
            this.onPause = onPause
        }

        override fun select(id: Int?): Boolean {
            mutableSelected.value = id
            return true
        }

        override fun release() {
            releaseCalls++
            onLost = null
            onPause = null
        }

        fun loseFocus() {
            onLost?.invoke()
        }

        fun pause() {
            onPause?.invoke()
        }
    }

    private class LateTurnFlow : Flow<TurnUpdate> {
        private val started = CompletableDeferred<Unit>()
        private var collector: FlowCollector<TurnUpdate>? = null
        private var continuation: Continuation<Nothing>? = null

        override suspend fun collect(collector: FlowCollector<TurnUpdate>) {
            this.collector = collector
            started.complete(Unit)
            suspendCoroutine<Nothing> { continuation = it }
        }

        suspend fun awaitStarted() = started.await()

        suspend fun emitLate(update: TurnUpdate) {
            awaitStarted()
            try {
                collector?.emit(update)
            } catch (_: CancellationException) {
                // Expected: the old session is no longer current and rejects the update.
            }
        }

        fun cancel() {
            val pending = continuation ?: return
            continuation = null
            pending.resumeWithException(CancellationException("test cleanup"))
        }
    }

    private class FakeRemoteSession : RemoteSession {
        data class Submission(val sessionId: String, val promptId: String, val text: String)
        data class ReplyCall(val sessionId: String, val request: Request, val answer: String)

        var checkFailure: Throwable? = null
        val checked = mutableListOf<String>()
        var turnCalls = 0
        var turnFactory: (Submission) -> Flow<TurnUpdate> = { flowOf() }
        val submitted = mutableListOf<Submission>()
        val replyCalls = mutableListOf<ReplyCall>()
        var replyGate: CompletableDeferred<Unit>? = null
        var replyFailure: Throwable? = null

        override suspend fun check(sessionId: String) {
            checked += sessionId
            checkFailure?.let { throw it }
        }

        override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> {
            turnCalls++
            val submission = Submission(sessionId, promptId, text)
            submitted += submission
            return turnFactory(submission)
        }

        override suspend fun reply(sessionId: String, request: Request, answer: String) {
            replyCalls += ReplyCall(sessionId, request, answer)
            replyGate?.await()
            replyFailure?.let { throw it }
        }
    }
}
