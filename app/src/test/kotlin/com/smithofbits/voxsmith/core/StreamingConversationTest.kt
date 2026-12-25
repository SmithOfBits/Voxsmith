package com.smithofbits.voxsmith.core

import com.smithofbits.voxsmith.speech.prepareSpeech
import com.smithofbits.voxsmith.speech.stableSpeechPrefix
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingConversationTest {
    private data class Submission(val sessionId: String, val promptId: String, val text: String)

    private class Turn {
        val updates = Channel<TurnUpdate>(Channel.UNLIMITED)
        val cancelled = CompletableDeferred<Unit>()
        val flow: Flow<TurnUpdate> = flow {
            try { for (update in updates) emit(update) } finally { cancelled.complete(Unit) }
        }
        fun send(update: TurnUpdate) { check(updates.trySend(update).isSuccess) }
    }

    private class Fake : VoiceInput, VoiceOutput, CallAudio, RemoteSession {
        val prompts = Channel<String>(Channel.UNLIMITED)
        val spoken = mutableListOf<String>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val turns = mutableListOf<Turn>()
        val submissions = mutableListOf<Submission>()
        val replies = mutableListOf<Pair<Request, String>>()
        private val routesFlow = MutableStateFlow(listOf(Route(1, "Phone"), Route(2, "Speaker")))
        private val selectedFlow = MutableStateFlow<Int?>(null)
        private var onLost: (() -> Unit)? = null
        var captures = 0; var stopCalls = 0; var closeCalls = 0
        var acquireCalls = 0; var releaseCalls = 0
        var autoSpeak = true; var speakFailure: Throwable? = null
        override val routes: StateFlow<List<Route>> = routesFlow
        override val selected: StateFlow<Int?> = selectedFlow
        val lastTurn get() = turns.last()
        fun release(index: Int) { check(gates[index].complete(Unit)) }
        fun loseFocus() { onLost?.invoke() }
        override suspend fun listen(language: String, onEnd: () -> Unit): String {
            captures++; return prompts.receive()
        }
        override suspend fun prepare(language: String, rate: Float) = Unit
        override suspend fun speak(text: String) {
            spoken += text; speakFailure?.let { throw it }
            if (!autoSpeak) CompletableDeferred<Unit>().also { gates += it }.await()
        }
        override fun stop() { stopCalls++ }
        override fun close() { closeCalls++ }
        override fun acquire(onLost: () -> Unit) { acquireCalls++; this.onLost = onLost }
        override fun select(id: Int?): Boolean { selectedFlow.value = id; return true }
        override fun release() { releaseCalls++; onLost = null }
        override suspend fun check(sessionId: String) = Unit
        override suspend fun reply(sessionId: String, request: Request, answer: String) {
            replies += request to answer
        }
        override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> {
            submissions += Submission(sessionId, promptId, text)
            return Turn().also { turns += it }.flow
        }
    }

    private class Fixture(scope: TestScope) {
        val fake = Fake()
        val conversation = Conversation(
            scope, fake, fake, fake, fake,
            previewDispatcher = StandardTestDispatcher(scope.testScheduler),
        ) { prepareSpeech(it) }
        val state get() = conversation.state.value
    }

    private fun streamingTest(streaming: Boolean = true, block: suspend TestScope.(Fixture) -> Unit) {
        runTest {
            val f = Fixture(this)
            try {
                f.conversation.start("ses_1", "en-US", 1f, hasMic = true, streaming = streaming)
                advanceUntilIdle(); block(f)
            } finally {
                f.conversation.end(); f.fake.prompts.close(); advanceUntilIdle()
            }
        }
    }
    private fun TestScope.submit(f: Fixture, text: String = "Go"): Turn {
        assertTrue(f.fake.prompts.trySend(text).isSuccess); runCurrent(); return f.fake.lastTurn
    }
    private fun TestScope.pump() { runCurrent(); runCurrent() }
    private fun said(f: Fixture): String = f.fake.spoken.joinToString("")
    private fun TestScope.settleToListening(f: Fixture) {
        val captures = f.fake.captures
        advanceTimeBy(Conversation.ACOUSTIC_SETTLE_MS - 1); pump()
        assertEquals(captures, f.fake.captures)
        advanceTimeBy(1); advanceUntilIdle()
        assertEquals(captures + 1, f.fake.captures); assertEquals(Phase.Listening, f.state.phase)
    }

    @Test fun previewsAndFinalizedSpeechConcatenateExactlyWithReconnectGaps() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        assertTrue(f.state.canStopSpeaking)
        turn.send(TurnUpdate.Reconnecting); pump(); assertTrue(f.fake.spoken.isEmpty())
        val raw1 = "Alpha one. Beta two. Gamma"
        val first = stableSpeechPrefix(raw1)
        assertTrue("first preview should make progress", first.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw1)); pump(); assertEquals(first, said(f))
        turn.send(TurnUpdate.Waiting); pump()
        val raw2 = "Alpha one. Beta two. Gamma three. Delta"
        val second = stableSpeechPrefix(raw2)
        assertTrue(second.length > first.length)
        turn.send(TurnUpdate.Preview(raw2)); pump()
        assertEquals("next block waits for playback", first, said(f))
        turn.send(TurnUpdate.Reconnecting); pump(); assertEquals(0, f.fake.releaseCalls)
        f.fake.release(0); pump()
        assertEquals(second, said(f)); assertEquals(second.removePrefix(first), f.fake.spoken.last())
        val finalText = "Alpha one. Beta two. Gamma three. Delta four."
        turn.send(TurnUpdate.Finished(finalText)); pump()
        assertEquals("final suffix waits for playback", second, said(f))
        f.fake.release(1); pump()
        assertEquals(prepareSpeech(finalText), said(f))
        assertEquals(prepareSpeech(finalText).removePrefix(second), f.fake.spoken.last())
        f.fake.release(2); pump(); assertFalse(f.state.canStopSpeaking)
        settleToListening(f)
        assertEquals(listOf(Line(true, "Go"), Line(false, finalText)), f.state.transcript)
        assertEquals(1, f.fake.submissions.size)
    }

    @Test fun stopBeforeGapAndPlaybackSuppressesSpeechAndIsolatesNextTurn() {
        for (stage in listOf("before", "gap", "play")) streamingTest { f ->
            if (stage == "play") f.fake.autoSpeak = false
            val turn = submit(f)
            val raw1 = "Alpha one. Beta two. Gamma"
            val first = stableSpeechPrefix(raw1)
            assertTrue(first.isNotEmpty())
            if (stage != "before") { turn.send(TurnUpdate.Preview(raw1)); pump() }
            if (stage == "gap") { turn.send(TurnUpdate.Waiting); pump() }
            if (stage != "before") assertEquals(first, said(f))
            f.conversation.stopSpeaking()
            assertTrue(f.state.active); assertFalse(f.state.canStopSpeaking)
            assertEquals(0, f.fake.releaseCalls)
            if (stage == "play") { f.fake.release(0); pump() }
            val stopped = said(f)
            advanceTimeBy(10_000); pump()
            assertTrue(f.state.active); assertFalse(f.state.canStopSpeaking)
            assertEquals(stopped, said(f)); assertEquals(1, f.fake.captures)
            val finalText = "Alpha one. Beta two. Gamma three."
            turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma three. Delta"))
            turn.send(TurnUpdate.Finished(finalText)); pump()
            assertEquals(stopped, said(f))
            assertEquals(listOf(Line(true, "Go"), Line(false, finalText)), f.state.transcript)
            settleToListening(f)
            f.fake.autoSpeak = true
            val next = submit(f, "Next")
            val nextRaw = "Next one. Next two. Tail"
            val nextPrefix = stableSpeechPrefix(nextRaw)
            assertTrue(nextPrefix.isNotEmpty())
            next.send(TurnUpdate.Preview(nextRaw)); pump()
            assertEquals(stopped + nextPrefix, said(f))
            val nextFinal = "Next one. Next two. Tail three."
            next.send(TurnUpdate.Finished(nextFinal)); pump()
            assertEquals(stopped + prepareSpeech(nextFinal), said(f))
            assertEquals(2, f.fake.submissions.size)
            assertNotEquals(f.fake.submissions[0].promptId, f.fake.submissions[1].promptId)
            settleToListening(f)
        }
    }

    @Test fun endMidStreamCancelsTurnAndIgnoresLateEvents() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw)); pump(); assertEquals(prefix, said(f))
        f.conversation.end()
        assertFalse(f.state.active); assertFalse(f.state.canStopSpeaking); assertTrue(f.state.transcript.isEmpty())
        assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
        advanceUntilIdle(); assertTrue(turn.cancelled.isCompleted)
        turn.send(TurnUpdate.Preview("Late one. Late two. Tail"))
        turn.send(TurnUpdate.Invalidated); turn.send(TurnUpdate.Waiting)
        turn.send(TurnUpdate.Attention(Request("late", "Late", "Ignored", RequestKind.PERMISSION)))
        turn.send(TurnUpdate.Finished("Late final."))
        f.fake.release(0); pump()
        assertEquals(Phase.Ready, f.state.phase); assertFalse(f.state.active)
        assertTrue(f.state.transcript.isEmpty()); assertNull(f.state.request)
        assertEquals(prefix, said(f)); assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
        assertEquals(1, f.fake.captures); assertEquals(1, f.fake.submissions.size)
    }

    @Test fun invalidationAndMismatchNeverReplaySpokenSpeech() {
        streamingTest { f ->
            val turn = submit(f)
            val raw = "Alpha one. Beta two. Gamma"
            val prefix = stableSpeechPrefix(raw)
            assertTrue(prefix.isNotEmpty())
            turn.send(TurnUpdate.Preview(raw)); pump(); assertEquals(prefix, said(f))
            turn.send(TurnUpdate.Preview("Alpha one. Beta")); pump(); assertEquals(prefix, said(f))
            turn.send(TurnUpdate.Invalidated); pump()
            assertTrue(f.state.active); assertEquals(0, f.fake.releaseCalls)
            turn.send(TurnUpdate.Preview("Authorization: Basic dXNlcjpwYXNz. Replaced. Beta two. Gamma")); pump()
            assertEquals(prefix, said(f)); assertFalse(said(f).contains("dXNlcjpwYXNz"))
            turn.send(TurnUpdate.Finished("Replacement final reply.")); pump()
            assertEquals("mismatching final must not replay", prefix, said(f))
            assertEquals(listOf(Line(true, "Go"), Line(false, "Replacement final reply.")), f.state.transcript)
            settleToListening(f)
        }
        streamingTest { f ->
            val turn = submit(f)
            val blank = "```kotlin\nval hidden = 42\n```"
            assertEquals("", stableSpeechPrefix(blank))
            turn.send(TurnUpdate.Preview(blank)); pump(); assertTrue(f.fake.spoken.isEmpty())
            turn.send(TurnUpdate.Invalidated); pump()
            val latePreview = "Fresh one. Fresh two. Tail"
            assertTrue(stableSpeechPrefix(latePreview).isNotEmpty())
            turn.send(TurnUpdate.Preview(latePreview)); pump()
            assertTrue("late preview after invalidation must be ignored", f.fake.spoken.isEmpty())
            turn.send(TurnUpdate.Finished("Fresh final reply.")); pump()
            assertEquals(prepareSpeech("Fresh final reply."), said(f))
            assertEquals(listOf(Line(true, "Go"), Line(false, "Fresh final reply.")), f.state.transcript)
            settleToListening(f)
        }
    }

    @Test fun correctedFinalAfterUncommittedDraftTailSpeaksOnlyRemainingSuffix() = streamingTest { f ->
        val turn = submit(f)
        val preview = "Alpha one. Beta two. Draft"
        val prefix = stableSpeechPrefix(preview)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(preview)); pump(); assertEquals(prefix, said(f))
        val finalText = "Alpha one. Beta two. Corrected answer."
        val prepared = prepareSpeech(finalText)
        turn.send(TurnUpdate.Finished(finalText)); pump()
        assertEquals(prepared, said(f))
        val suffix = prepared.removePrefix(prefix)
        assertTrue(suffix.isNotEmpty()); assertEquals(suffix, f.fake.spoken.last())
        assertEquals(1, f.fake.spoken.count { it == suffix })
        assertEquals(listOf(Line(true, "Go"), Line(false, finalText)), f.state.transcript)
        settleToListening(f)
    }

    @Test fun incompatibleFinalDuringGatedPlaybackCancelsSpeechWithoutReplay() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        val preview = "Alpha one. Beta two. Draft"
        val prefix = stableSpeechPrefix(preview)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(preview)); pump(); assertEquals(prefix, said(f))
        val finalText = "Completely different final answer."
        turn.send(TurnUpdate.Finished(finalText)); pump()
        assertTrue(f.state.active); assertFalse(f.state.canStopSpeaking); assertEquals(prefix, said(f))
        assertEquals(listOf(Line(true, "Go"), Line(false, finalText)), f.state.transcript)
        assertTrue(f.fake.stopCalls >= 1); assertEquals(1, f.fake.captures)
        f.fake.release(0); pump(); assertEquals(prefix, said(f)); assertEquals(1, f.fake.captures)
        settleToListening(f)
    }

    @Test fun pendingRequestSurvivesStopAndAcceptsExplicitReply() = streamingTest { f ->
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw)); pump()
        val permission = Request("req_1", "Allow", "Run?", RequestKind.PERMISSION)
        turn.send(TurnUpdate.Attention(permission)); pump()
        assertEquals(permission, f.state.request); assertTrue(f.state.canStopSpeaking)
        f.conversation.stopSpeaking()
        assertTrue(f.state.active); assertFalse(f.state.canStopSpeaking); assertEquals(permission, f.state.request)
        f.conversation.reply(permission, "once"); pump()
        assertEquals("once", f.fake.replies.single().second); assertNull(f.state.request)
        turn.send(TurnUpdate.Finished("Handled.")); pump()
        assertEquals(listOf(Line(true, "Go"), Line(false, "Handled.")), f.state.transcript)
        assertEquals(prefix, said(f)); settleToListening(f); assertEquals(0, f.fake.releaseCalls)
    }

    @Test fun muteKeepsReplyAudibleAndStopLeavesCallMuted() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        f.conversation.toggleMute()
        assertTrue(f.state.muted); assertEquals(Phase.Muted, f.state.phase)
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw)); pump(); assertEquals(prefix, said(f))
        f.conversation.stopSpeaking()
        assertTrue(f.state.muted); assertEquals(Phase.Muted, f.state.phase)
        assertTrue(f.state.active); assertFalse(f.state.canStopSpeaking)
        f.fake.release(0); pump()
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma three. Delta"))
        turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three. Delta four.")); pump()
        assertEquals(prefix, said(f))
        assertEquals(
            listOf(Line(true, "Go"), Line(false, "Alpha one. Beta two. Gamma three. Delta four.")),
            f.state.transcript,
        )
        advanceTimeBy(Conversation.ACOUSTIC_SETTLE_MS); advanceUntilIdle()
        assertTrue(f.state.muted); assertEquals(Phase.Muted, f.state.phase); assertEquals(1, f.fake.captures)
        f.conversation.toggleMute(); assertFalse(f.state.muted); pump()
        assertEquals(2, f.fake.captures); assertEquals(Phase.Listening, f.state.phase)
    }

    @Test fun streamingSpeechFailureEndsCallWhileRemoteTurnRemainsOpen() = streamingTest { f ->
        f.fake.speakFailure = VoiceFailure("Speech output disconnected.")
        val turn = submit(f)
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma")); advanceUntilIdle()
        assertEquals(Phase.Error, f.state.phase); assertFalse(f.state.active)
        assertFalse(f.state.canStopSpeaking); assertEquals("Speech output disconnected.", f.state.error)
        assertTrue(f.state.transcript.isEmpty()); assertTrue(turn.cancelled.isCompleted)
        assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
        val spoken = f.fake.spoken.toList()
        turn.send(TurnUpdate.Preview("Late one. Late two. Tail"))
        turn.send(TurnUpdate.Finished("Late final.")); pump()
        assertEquals(Phase.Error, f.state.phase); assertTrue(f.state.transcript.isEmpty())
        assertEquals(spoken, f.fake.spoken); assertEquals(1, f.fake.submissions.size)
        assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
    }

    @Test fun streamingKeepsCallAudioAndRouteUntilEnd() = streamingTest { f ->
        f.fake.autoSpeak = false
        assertTrue(f.fake.select(2)); assertEquals(2, f.fake.selected.value)
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw)); pump(); assertEquals(prefix, said(f))
        turn.send(TurnUpdate.Waiting); turn.send(TurnUpdate.Reconnecting); pump()
        assertEquals(1 to 0, f.fake.acquireCalls to f.fake.releaseCalls)
        assertEquals(2, f.fake.selected.value)
        f.conversation.stopSpeaking(); assertTrue(f.state.active)
        assertEquals(0, f.fake.releaseCalls); f.fake.release(0); pump()
        turn.send(TurnUpdate.Finished("Final answer.")); pump()
        settleToListening(f)
        assertEquals(1 to 0, f.fake.acquireCalls to f.fake.releaseCalls)
        assertEquals(2, f.fake.selected.value)
        f.conversation.end(); assertEquals(1, f.fake.releaseCalls); assertEquals(1, f.fake.closeCalls)
        advanceUntilIdle(); assertEquals(Phase.Ready, f.state.phase)
        assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
    }

    @Test fun streamingDisabledIgnoresPreviewsAndSpeaksOnlyFinal() = streamingTest(streaming = false) { f ->
        val turn = submit(f)
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma"))
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma three. Delta"))
        turn.send(TurnUpdate.Invalidated); pump(); assertTrue(f.fake.spoken.isEmpty())
        val finalText = "Final reply."
        turn.send(TurnUpdate.Finished(finalText)); pump()
        assertEquals(prepareSpeech(finalText), said(f))
        assertEquals(listOf(Line(true, "Go"), Line(false, finalText)), f.state.transcript)
        settleToListening(f); assertEquals(0, f.fake.releaseCalls)
    }

    @Test fun audioLossDuringStreamingPlaybackFailsClosedAndReleases() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma")); pump()
        f.fake.loseFocus(); advanceUntilIdle()
        assertEquals(Phase.Error, f.state.phase); assertEquals("Audio focus was lost.", f.state.error)
        assertTrue(turn.cancelled.isCompleted); assertTrue(f.state.transcript.isEmpty())
        assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
    }

    @Test fun stopThenLongPauseStillEndsCleanly() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma")); pump()
        f.conversation.stopSpeaking()
        advanceTimeBy(10_000); pump()
        assertEquals(1, f.fake.captures); assertTrue(f.state.active); assertFalse(f.state.canStopSpeaking)
        f.conversation.end(); advanceUntilIdle()
        assertEquals(Phase.Ready, f.state.phase)
        assertTrue(turn.cancelled.isCompleted)
        assertEquals(1 to 1, f.fake.releaseCalls to f.fake.closeCalls)
    }

    @Test fun diagnosticsPersistThroughListeningMuteAndEmptyCapturesUntilNextAcceptedTurn() = streamingTest { f ->
        val first = submit(f, "First")
        first.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma")); pump()
        first.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three.")); pump()
        settleToListening(f)
        val completed = requireNotNull(f.state.diagnostics)
        assertTrue(completed.enabled)
        assertTrue(completed.incrementalText)
        assertTrue(completed.settled)
        assertTrue(completed.finished)
        assertEquals(completed, f.state.diagnostics)

        assertTrue(f.fake.prompts.trySend("   ").isSuccess); pump()
        assertEquals(Phase.Waiting, f.state.phase)
        assertEquals(completed, f.state.diagnostics)
        advanceTimeBy(Conversation.RETRY_BASE_DELAY_MS - 1); pump()
        assertEquals(completed, f.state.diagnostics)
        advanceTimeBy(1); advanceUntilIdle()
        assertEquals(Phase.Listening, f.state.phase)
        assertEquals(completed, f.state.diagnostics)

        f.conversation.toggleMute(); pump()
        assertEquals(Phase.Muted, f.state.phase)
        assertEquals(completed, f.state.diagnostics)
        f.conversation.toggleMute(); pump()
        assertEquals(Phase.Listening, f.state.phase)
        assertEquals(completed, f.state.diagnostics)

        val second = submit(f, "Second"); pump()
        val fresh = requireNotNull(f.state.diagnostics)
        assertNotEquals(completed, fresh)
        assertTrue(fresh.enabled)
        assertFalse(fresh.settled)
        assertFalse(fresh.finished)
        assertNull(fresh.firstPlayMs)
        assertEquals(0, fresh.chunksPlayed)
        second.send(TurnUpdate.Finished("Second reply.")); pump()
        settleToListening(f)
        assertTrue(requireNotNull(f.state.diagnostics).finished)
    }

    @Test fun partialPreviewRegressionReportsConflictFallback() = streamingTest { f ->
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw)); pump()
        assertEquals(prefix, said(f))
        turn.send(TurnUpdate.Preview("Alpha one. Beta")); pump()
        assertEquals(PlaybackReason.CONFLICT, requireNotNull(f.state.diagnostics).reason)
        assertEquals(prefix, said(f))
    }

    @Test fun invalidationAfterCommittedPreviewReportsConflictFallback() = streamingTest { f ->
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw)); pump()
        assertEquals(prefix, said(f))
        turn.send(TurnUpdate.Invalidated); pump()
        assertEquals(PlaybackReason.CONFLICT, requireNotNull(f.state.diagnostics).reason)
        assertEquals(prefix, said(f))
    }

    @Test fun heldEmptyPreviewReportsNoStableTextWhenFinished() = streamingTest { f ->
        val turn = submit(f)
        val blank = "```kotlin\nval hidden = 42\n```"
        assertEquals("", stableSpeechPrefix(blank))
        turn.send(TurnUpdate.Preview(blank)); pump()
        assertTrue(f.fake.spoken.isEmpty())
        val preview = requireNotNull(f.state.diagnostics)
        assertTrue(preview.incrementalText)
        assertNull(preview.reason)
        turn.send(TurnUpdate.Finished("Fresh final reply.")); pump()
        settleToListening(f)
        val done = requireNotNull(f.state.diagnostics)
        assertEquals(PlaybackReason.NO_STABLE_TEXT, done.reason)
        assertTrue(done.finished)
        assertTrue(done.settled)
        assertTrue(done.incrementalText)
        assertFalse(done.stopped)
    }

    @Test fun conflictingFinalReportsConflictFallback() = streamingTest { f ->
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        turn.send(TurnUpdate.Preview(raw)); pump()
        val prefix = stableSpeechPrefix(raw)
        assertEquals(prefix, said(f))
        turn.send(TurnUpdate.Finished("Completely different final reply.")); pump()
        assertEquals(PlaybackReason.CONFLICT, requireNotNull(f.state.diagnostics).reason)
        settleToListening(f)
        val done = requireNotNull(f.state.diagnostics)
        assertEquals(PlaybackReason.CONFLICT, done.reason)
        assertTrue(done.settled)
        assertTrue(done.finished)
    }

    @Test fun reconnectReportsReconnectFallback() = streamingTest { f ->
        val turn = submit(f)
        turn.send(TurnUpdate.Reconnecting); pump()
        assertEquals(PlaybackReason.RECONNECT, requireNotNull(f.state.diagnostics).reason)
        assertEquals(Phase.Reconnecting, f.state.phase)
    }

    @Test fun stopDiagnosticPersistsAndLateUpdatesDoNotRestoreIt() = streamingTest { f ->
        f.fake.autoSpeak = false
        val turn = submit(f)
        val raw = "Alpha one. Beta two. Gamma"
        turn.send(TurnUpdate.Preview(raw)); pump()
        assertEquals(stableSpeechPrefix(raw), said(f))
        f.conversation.stopSpeaking(); pump()
        assertTrue(requireNotNull(f.state.diagnostics).stopped)
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma three. Delta"))
        turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three. Delta four.")); pump()
        assertTrue(requireNotNull(f.state.diagnostics).stopped)
        f.fake.release(0); pump()
        settleToListening(f)
        val stopped = requireNotNull(f.state.diagnostics)
        assertTrue(stopped.stopped)
        assertTrue(stopped.settled)
        assertTrue(stopped.finished)
        assertTrue(stopped.incrementalText)
    }

    @Test fun stopWithStreamingDisabledRecordsStoppedWithDisabledReason() = streamingTest(streaming = false) { f ->
        val turn = submit(f)
        f.conversation.stopSpeaking(); pump()
        val stopped = requireNotNull(f.state.diagnostics)
        assertTrue(stopped.stopped)
        assertFalse(stopped.enabled)
        assertEquals(PlaybackReason.DISABLED, stopped.reason)
        turn.send(TurnUpdate.Finished("Final reply.")); pump()
        settleToListening(f)
        val done = requireNotNull(f.state.diagnostics)
        assertTrue(done.stopped)
        assertEquals(PlaybackReason.DISABLED, done.reason)
        assertTrue(done.finished)
    }

    @Test fun lateUpdatesAfterEndDoNotRestoreDiagnostics() = streamingTest { f ->
        val turn = submit(f)
        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma")); pump()
        assertNotNull(f.state.diagnostics)
        f.conversation.end()
        assertNull(f.state.diagnostics)
        advanceUntilIdle()
        turn.send(TurnUpdate.Preview("Late one. Late two. Tail"))
        turn.send(TurnUpdate.Invalidated)
        turn.send(TurnUpdate.Reconnecting)
        turn.send(TurnUpdate.Finished("Late final."))
        pump()
        assertEquals(Phase.Ready, f.state.phase)
        assertNull(f.state.diagnostics)
        assertTrue(f.state.transcript.isEmpty())
    }

    @Test fun diagnosticsCarryNoPromptReplyOrSecretText() = streamingTest { f ->
        val prompt = "private prompt token-123"
        val turn = submit(f, prompt)
        val raw = "Alpha one. Beta two. Gamma"
        turn.send(TurnUpdate.Preview(raw)); pump()
        turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three. private final token-456.")); pump()
        settleToListening(f)
        val rendered = requireNotNull(f.state.diagnostics).toString()
        for (sensitive in listOf("private prompt", "token-123", "private final", "token-456", "Alpha one", "Beta two")) {
            assertFalse("Diagnostics leaked sensitive text: $sensitive", rendered.contains(sensitive))
        }
    }
}
