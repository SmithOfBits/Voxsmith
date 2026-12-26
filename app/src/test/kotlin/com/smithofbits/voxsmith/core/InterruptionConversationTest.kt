package com.smithofbits.voxsmith.core

import com.smithofbits.voxsmith.speech.prepareSpeech
import com.smithofbits.voxsmith.voice.GatedChunk
import com.smithofbits.voxsmith.voice.SpeechBlockChunker
import com.smithofbits.voxsmith.voice.SpeechQueue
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
class InterruptionConversationTest {
    private data class Submission(
        val sessionId: String,
        val promptId: String,
        val text: String,
    )

    private class Turn {
        private val events = Channel<Any>(Channel.UNLIMITED)
        val cancelled = CompletableDeferred<Unit>()

        val flow: Flow<TurnUpdate> = flow {
            try {
                for (event in events) {
                    when (event) {
                        is TurnUpdate -> emit(event)
                        is Throwable -> throw event
                        else -> error("unexpected turn event")
                    }
                }
            } finally {
                cancelled.complete(Unit)
            }
        }

        fun send(update: TurnUpdate) {
            check(events.trySend(update).isSuccess)
        }

        fun fail(error: Throwable) {
            check(events.trySend(error).isSuccess)
        }
    }

    private class FakeInput : VoiceInput {
        val prompts = Channel<String>(Channel.UNLIMITED)
        var captures = 0

        override suspend fun listen(language: String, onEnd: () -> Unit): String {
            captures++
            return prompts.receive().also { onEnd() }
        }

        override fun stop() = Unit
    }

    private class FakeOutput : VoiceOutput {
        var autoSpeak = true
        var stops = 0
        var closes = 0
        var streams = 0
        var listenerDetaches = 0
        val speakGates = mutableListOf<CompletableDeferred<Unit>>()
        val listenerCalls = mutableListOf<InterruptionListener?>()
        val listener: InterruptionListener? get() = listenerCalls.lastOrNull()
        var streamHook: (suspend (TurnTiming, (Boolean) -> Unit, suspend () -> String?) -> Unit)? = null
        var stopHook: (() -> Unit)? = null

        override suspend fun prepare(language: String, rate: Float) = Unit

        override suspend fun speak(text: String) {
            if (autoSpeak) return
            val gate = CompletableDeferred<Unit>()
            speakGates += gate
            gate.await()
        }

        override suspend fun speakStream(
            timing: TurnTiming,
            onBusy: (Boolean) -> Unit,
            next: suspend () -> String?,
        ) {
            streams++
            streamHook?.let { hook ->
                hook(timing, onBusy, next)
                return
            }
            while (true) {
                val text = next() ?: break
                if (text.isBlank()) continue
                onBusy(true)
                try {
                    speak(text)
                } finally {
                    onBusy(false)
                }
            }
        }

        override fun stop() {
            stops++
            stopHook?.invoke()
        }

        override fun close() {
            closes++
        }

        override fun setInterruption(listener: InterruptionListener?) {
            listenerCalls += listener
            if (listener == null) listenerDetaches++
        }
    }

    private class FakeAudio : CallAudio {
        private val routesFlow = MutableStateFlow(listOf(Route(1, "Phone"), Route(2, "Speaker")))
        private val selectedFlow = MutableStateFlow<Int?>(null)
        override val routes: StateFlow<List<Route>> = routesFlow
        override val selected: StateFlow<Int?> = selectedFlow
        var acquires = 0
        var releases = 0
        private var lost: (() -> Unit)? = null

        override fun acquire(onLost: () -> Unit) {
            acquires++
            lost = onLost
        }

        override fun select(id: Int?): Boolean {
            selectedFlow.value = id
            return true
        }

        override fun release() {
            releases++
            lost = null
        }

        fun loseFocus() {
            lost?.invoke()
        }
    }

    private class FakeRemote : RemoteSession {
        val checked = mutableListOf<String>()
        val submissions = mutableListOf<Submission>()
        val turns = mutableListOf<Turn>()
        val replies = mutableListOf<Pair<Request, String>>()
        val awaitCalls = mutableListOf<String>()
        var awaitHook: suspend (String, (Request?) -> Unit) -> Unit = { _, _ -> }
        var replyHook: (suspend (Request, String) -> Unit)? = null
        val lastTurn: Turn get() = turns.last()

        override suspend fun check(sessionId: String) {
            checked += sessionId
        }

        override suspend fun reply(sessionId: String, request: Request, answer: String) {
            replies += request to answer
            replyHook?.invoke(request, answer)
        }

        override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> {
            submissions += Submission(sessionId, promptId, text)
            val turn = Turn()
            turns += turn
            return turn.flow
        }

        override suspend fun awaitInterruptionReady(
            sessionId: String,
            onWaiting: (Request?) -> Unit,
        ) {
            awaitCalls += sessionId
            awaitHook(sessionId, onWaiting)
        }
    }

    private class Fixture(scope: TestScope) {
        val input = FakeInput()
        val output = FakeOutput()
        val audio = FakeAudio()
        val remote = FakeRemote()
        val conversation = Conversation(
            scope = scope,
            remote = remote,
            input = input,
            output = output,
            audio = audio,
            previewDispatcher = StandardTestDispatcher(scope.testScheduler),
        ) { prepareSpeech(it) }
        val state get() = conversation.state.value
    }

    private fun interruptionTest(
        streaming: Boolean = true,
        naturalInterruption: Boolean = true,
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        runTest {
            val f = Fixture(this)
            try {
                f.conversation.start(
                    "ses_1",
                    "en-US",
                    1f,
                    hasMic = true,
                    streaming = streaming,
                    naturalInterruption = naturalInterruption,
                )
                advanceUntilIdle()
                block(f)
            } finally {
                f.conversation.end()
                f.input.prompts.close()
                advanceUntilIdle()
            }
        }
    }

    private fun TestScope.submit(f: Fixture, text: String = "Go"): Turn {
        assertTrue(f.input.prompts.trySend(text).isSuccess)
        runCurrent()
        return f.remote.lastTurn
    }

    private fun TestScope.startSettledPlayback(
        f: Fixture,
        prompt: String = "Go",
        reply: String = "Reply.",
    ): Turn {
        val turn = submit(f, prompt)
        turn.send(TurnUpdate.Finished(reply))
        runCurrent()
        assertEquals(Phase.Speaking, f.state.phase)
        return turn
    }

    private fun TestScope.startPreviewPlayback(
        f: Fixture,
        prompt: String = "Go",
        preview: String = "Alpha one. Beta two. Gamma",
    ): Turn {
        val turn = submit(f, prompt)
        turn.send(TurnUpdate.Preview(preview))
        runCurrent()
        assertEquals(Phase.Speaking, f.state.phase)
        return turn
    }

    private fun TestScope.settleToListening(f: Fixture) {
        val captures = f.input.captures
        advanceTimeBy(Conversation.ACOUSTIC_SETTLE_MS - 1)
        runCurrent()
        assertEquals(captures, f.input.captures)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals(captures + 1, f.input.captures)
        assertEquals(Phase.Listening, f.state.phase)
    }

    private fun verifying(route: InterruptionRoute = InterruptionRoute.SPEAKER) =
        InterruptionStatus(
            stage = InterruptionStage.VERIFYING,
            route = route,
            aecAvailable = true,
            aecActive = true,
            cpuMs = 12L,
            monitoredMs = 400L,
        )

    private fun monitoring(route: InterruptionRoute = InterruptionRoute.SPEAKER) =
        InterruptionStatus(
            stage = InterruptionStage.MONITORING,
            route = route,
            aecAvailable = true,
            aecActive = true,
            cpuMs = 10L,
            monitoredMs = 250L,
        )

    private fun currentListener(f: Fixture): InterruptionListener = requireNotNull(f.output.listener)

    private fun TestScope.emitStatus(listener: InterruptionListener, status: InterruptionStatus) {
        listener.onStatus(status)
        runCurrent()
    }

    private fun TestScope.recognize(
        listener: InterruptionListener,
        text: String,
        detectionMs: Long = 11L,
        pauseMs: Long = 22L,
        recognitionMs: Long = 33L,
    ): Boolean {
        val accepted = listener.onRecognized(text, detectionMs, pauseMs, recognitionMs)
        runCurrent()
        return accepted
    }

    private fun TestScope.accept(
        f: Fixture,
        text: String = "Interrupt",
        detectionMs: Long = 11L,
        pauseMs: Long = 22L,
        recognitionMs: Long = 33L,
        listener: InterruptionListener = currentListener(f),
    ): InterruptionListener {
        emitStatus(listener, verifying())
        assertTrue(recognize(listener, text, detectionMs, pauseMs, recognitionMs))
        return listener
    }

    private fun TestScope.releasePlayback(f: Fixture, index: Int = 0) {
        f.output.speakGates[index].complete(Unit)
        runCurrent()
    }

    private fun assertQueued(f: Fixture, submissions: Int, captures: Int = 1) {
        assertTrue(f.state.active)
        assertEquals(submissions, f.remote.submissions.size)
        assertEquals(captures, f.input.captures)
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
    }

    private fun assertTimings(f: Fixture, count: Int, detection: Long, pause: Long, recognition: Long) {
        val diag = f.state.interruption
        assertEquals(count, diag.count)
        assertEquals(
            listOf(detection, pause, recognition),
            listOf(diag.detectionMs, diag.pauseMs, diag.recognitionMs),
        )
        assertNotNull(diag.cancellationMs)
        assertTrue(diag.cancellationMs!! >= 0L)
    }

    private fun assertFresh(f: Fixture) {
        assertTrue(f.state.interruption.enabled)
        assertEquals(0, f.state.interruption.count)
        assertNull(f.state.interruption.detectionMs)
        assertNull(f.state.interruption.pauseMs)
        assertNull(f.state.interruption.recognitionMs)
        assertNull(f.state.interruption.cancellationMs)
    }

    private fun assertTranscript(f: Fixture, vararg lines: Line) {
        assertEquals(lines.toList(), f.state.transcript)
    }

    @Test
    fun disabledNaturalInterruptionDoesNoMonitorWork() = interruptionTest(naturalInterruption = false) { f ->
        assertTrue(f.output.listenerCalls.isEmpty())
        assertEquals(0, f.remote.awaitCalls.size)
        assertEquals(InterruptionDiagnostics(), f.state.interruption)
        f.output.autoSpeak = false
        val turn = submit(f, "Go")
        turn.send(TurnUpdate.Finished("Reply one."))
        runCurrent()
        assertEquals(Phase.Speaking, f.state.phase)
        assertTrue(f.output.listenerCalls.isEmpty())
        releasePlayback(f)
        settleToListening(f)
        assertTrue(f.output.listenerCalls.isEmpty())
        assertEquals(1, f.remote.submissions.size)
    }

    @Test
    fun streamingInterruptionPreservesReplyAndWaitsForFinalThenReadiness() = interruptionTest { f ->
        f.output.autoSpeak = false
        val ready = CompletableDeferred<Unit>()
        var waited = false
        f.remote.awaitHook = { _, onWaiting ->
            onWaiting(null)
            waited = true
            ready.await()
        }
        val turn = startPreviewPlayback(f)
        val listener = currentListener(f)
        assertEquals("en-US", listener.language)
        assertTrue(f.state.interruption.enabled)

        emitStatus(listener, verifying())
        assertEquals(verifying(), f.state.interruption.status)
        assertTrue(recognize(listener, "Stop and explain", 120L, 45L, 60L))
        assertEquals(1, f.output.stops)
        assertTimings(f, 1, 120L, 45L, 60L)
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
        assertTranscript(f, Line(true, "Go"))

        assertFalse(recognize(listener, "Duplicate", 1L, 2L, 3L))
        assertEquals(1, f.state.interruption.count)
        assertQueued(f, 1)

        turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three."))
        advanceUntilIdle()
        assertTrue(waited)
        assertEquals(listOf("ses_1"), f.remote.checked)
        assertEquals(listOf("ses_1"), f.remote.awaitCalls)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures)
        assertTranscript(
            f,
            Line(true, "Go"),
            Line(false, "Alpha one. Beta two. Gamma three."),
        )
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)

        ready.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        val queued = f.remote.submissions[1]
        assertEquals("Stop and explain", queued.text)
        assertEquals("ses_1", queued.sessionId)
        assertNotEquals(f.remote.submissions[0].promptId, queued.promptId)
        assertEquals(1, f.input.captures)
        assertTranscript(
            f,
            Line(true, "Go"),
            Line(false, "Alpha one. Beta two. Gamma three."),
            Line(true, "Stop and explain"),
        )

        f.output.autoSpeak = true
        f.remote.lastTurn.send(TurnUpdate.Finished("Queued reply."))
        runCurrent()
        settleToListening(f)
        assertEquals(2, f.input.captures)
        assertEquals(4, f.state.transcript.size)
    }

    @Test
    fun lookaheadInterruptionReleasesQueueChunksWithoutAdvancingSynthWatchdogs() = interruptionTest { f ->
        val chunks = mutableListOf<GatedChunk>()
        val queue = SpeechQueue { text ->
            GatedChunk(text).also { chunks += it }
        }
        f.output.streamHook = { _, onBusy, next ->
            val chunker = SpeechBlockChunker(24) { next() }
            queue.speak(onBusy) { chunker.next() }
        }
        f.output.stopHook = { queue.stop() }
        val preview = "Alpha one. Beta two. Gamma three. Delta four."
        val finalReply = "$preview Epsilon five. Zeta six."
        val turn = startPreviewPlayback(f, preview = preview)
        assertEquals(1, chunks.size)
        assertEquals(1, chunks[0].synthCalls)

        chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(2, chunks.size)
        assertEquals(1 to 1, chunks[0].playCalls to chunks[1].synthCalls)
        assertEquals(0, chunks[1].playCalls)
        chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(2, chunks.size)

        accept(f, "Interrupt chunk", 31L, 41L, 51L)
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
        assertTimings(f, 1, 31L, 41L, 51L)
        assertEquals(1 to 1, chunks[0].releaseCalls to chunks[1].releaseCalls)
        val created = chunks.size
        chunks[0].play.complete(Unit)
        runCurrent()
        assertEquals(created, chunks.size)
        assertEquals(0, chunks[1].playCalls)
        assertQueued(f, 1)

        turn.send(TurnUpdate.Finished(finalReply))
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("Interrupt chunk", f.remote.submissions[1].text)
        assertTrue(f.state.transcript.contains(Line(false, finalReply)))
        assertEquals(1, f.input.captures)
    }

    @Test
    fun acceptedInterruptionWhileSecondChunkPlaysReleasesInFlightLookaheadSynth() = interruptionTest { f ->
        val chunks = mutableListOf<GatedChunk>()
        val queue = SpeechQueue { text ->
            GatedChunk(text).also { chunks += it }
        }
        f.output.streamHook = { _, onBusy, next ->
            val chunker = SpeechBlockChunker(16) { next() }
            queue.speak(onBusy) { chunker.next() }
        }
        f.output.stopHook = { queue.stop() }
        val preview = "Alpha one. Beta two. Gamma three. Delta four. Epsilon five."
        val turn = startPreviewPlayback(f, preview = preview)
        assertEquals(1, chunks.size)
        assertEquals(1, chunks[0].synthCalls)

        chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(2, chunks.size)
        assertEquals(1, chunks[0].playCalls)
        assertEquals(1, chunks[1].synthCalls)

        chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(2, chunks.size)
        chunks[0].play.complete(Unit)
        runCurrent()
        assertEquals(3, chunks.size)
        assertEquals(1, chunks[0].releaseCalls)
        assertEquals(1, chunks[1].playCalls)
        assertEquals(1, chunks[2].synthCalls)
        assertEquals(0, chunks[2].playCalls)

        accept(f, "Interrupt second chunk", 21L, 22L, 23L)
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
        assertTimings(f, 1, 21L, 22L, 23L)
        assertEquals(1 to 1, chunks[1].releaseCalls to chunks[2].releaseCalls)
        val created = chunks.size
        chunks[2].synth.complete(Unit)
        runCurrent()
        assertEquals(created, chunks.size)
        assertEquals(0, chunks[2].playCalls)
        chunks[1].play.complete(Unit)
        runCurrent()
        assertEquals(1, chunks[1].releaseCalls)
        assertEquals(1, chunks[2].releaseCalls)
        assertQueued(f, 1)

        turn.send(TurnUpdate.Finished("Done."))
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("Interrupt second chunk", f.remote.submissions[1].text)
        assertEquals(1, f.input.captures)
    }

    @Test
    fun queuedInterruptionWaitsForExternalBusyReadinessAndPostsOnce() = interruptionTest { f ->
        f.output.autoSpeak = false
        val ready = CompletableDeferred<Unit>()
        f.remote.awaitHook = { _, onWaiting ->
            onWaiting(null)
            ready.await()
        }
        startSettledPlayback(f, reply = "Reply before interrupt.")
        accept(f, "Queued prompt", 5L, 6L, 7L)
        advanceUntilIdle()

        assertEquals(listOf("ses_1"), f.remote.awaitCalls)
        assertQueued(f, 1)
        assertNull(f.state.request)
        advanceTimeBy(10_000)
        advanceUntilIdle()
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures)
        assertEquals(listOf("ses_1"), f.remote.awaitCalls)

        ready.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("Queued prompt", f.remote.submissions[1].text)
        assertEquals(listOf("ses_1"), f.remote.checked)
        assertEquals(1, f.input.captures)
    }

    @Test
    fun pendingPermissionIsSurfacedWithoutAutoReplyWhileQueued() = interruptionTest { f ->
        f.output.autoSpeak = false
        val permission = Request("req_1", "Allow", "Run?", RequestKind.PERMISSION)
        val gate = CompletableDeferred<Unit>()
        f.remote.awaitHook = { _, onWaiting ->
            onWaiting(permission)
            gate.await()
        }
        startSettledPlayback(f, reply = "First reply.")
        accept(f, "After permission", 1L, 2L, 3L)
        advanceUntilIdle()

        assertEquals(listOf("ses_1"), f.remote.awaitCalls)
        assertEquals(permission, f.state.request)
        assertTrue(f.remote.replies.isEmpty())
        assertQueued(f, 1)

        gate.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertNull(f.state.request)
        assertEquals(2, f.remote.submissions.size)
        assertEquals("After permission", f.remote.submissions[1].text)
        assertTrue(f.remote.replies.isEmpty())
    }

    @Test
    fun pendingReplyRaceRequiresFreshReadinessBeforeQueuedPost() = interruptionTest { f ->
        f.output.autoSpeak = false
        val permission = Request("req_reply_race", "Allow", "Run?", RequestKind.PERMISSION)
        val firstReady = CompletableDeferred<Unit>()
        val secondReady = CompletableDeferred<Unit>()
        val replyGate = CompletableDeferred<Unit>()
        var readyCycles = 0
        f.remote.awaitHook = { _, onWaiting ->
            readyCycles++
            if (readyCycles == 1) {
                onWaiting(permission)
                firstReady.await()
            } else {
                onWaiting(null)
                secondReady.await()
            }
        }
        var replyCalls = 0
        f.remote.replyHook = { _, _ ->
            replyCalls++
            replyGate.await()
        }
        startSettledPlayback(f, reply = "First reply.")
        accept(f, "Queued after reply race", 1L, 2L, 3L)
        advanceUntilIdle()
        assertEquals(permission, f.state.request)
        assertTrue(f.remote.replies.isEmpty())
        assertQueued(f, 1)

        f.conversation.reply(permission, "once")
        runCurrent()
        assertEquals(listOf(permission to "once"), f.remote.replies)
        assertTrue(f.state.replying)
        f.conversation.reply(permission, "reject")
        runCurrent()
        assertEquals(1, replyCalls)
        assertEquals(listOf(permission to "once"), f.remote.replies)

        firstReady.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertTrue(f.state.active)
        assertTrue(f.state.replying)
        assertEquals(1, f.remote.awaitCalls.size)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures)
        assertQueued(f, 1)

        replyGate.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.replying)
        assertNull(f.state.request)
        assertEquals(2, f.remote.awaitCalls.size)
        assertEquals(1, f.remote.submissions.size)
        assertQueued(f, 1)

        secondReady.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals(
            listOf("Go", "Queued after reply race"),
            f.remote.submissions.map { it.text },
        )
        assertEquals("ses_1", f.remote.submissions[1].sessionId)
        assertEquals(listOf("ses_1", "ses_1"), f.remote.awaitCalls)
        assertEquals(listOf(permission to "once"), f.remote.replies)
        assertEquals(1, f.input.captures)
    }

    @Test
    fun newPendingRequestFromPollingSurvivesInFlightReplyAndGatesQueuedPost() = interruptionTest { f ->
        f.output.autoSpeak = false
        val first = Request("req_a", "Allow A", "Run A?", RequestKind.PERMISSION)
        val second = Request("req_b", "Allow B", "Run B?", RequestKind.PERMISSION)
        var emitWaiting: ((Request?) -> Unit)? = null
        val firstReady = CompletableDeferred<Unit>()
        val secondReady = CompletableDeferred<Unit>()
        var readyCycles = 0
        f.remote.awaitHook = { _, onWaiting ->
            readyCycles++
            if (readyCycles == 1) {
                emitWaiting = onWaiting
                onWaiting(first)
                firstReady.await()
            } else {
                onWaiting(null)
                secondReady.await()
            }
        }
        val replyGates = mapOf(
            first.id to CompletableDeferred<Unit>(),
            second.id to CompletableDeferred<Unit>(),
        )
        f.remote.replyHook = { request, _ ->
            requireNotNull(replyGates[request.id]).await()
        }
        startSettledPlayback(f, reply = "First reply.")
        accept(f, "Queued after request swap", 1L, 2L, 3L)
        advanceUntilIdle()
        assertEquals(first, f.state.request)
        assertQueued(f, 1)

        f.conversation.reply(first, "once")
        runCurrent()
        assertTrue(f.state.replying)
        assertEquals(listOf(first to "once"), f.remote.replies)

        val waiting = requireNotNull(emitWaiting)
        waiting(second)
        runCurrent()
        assertTrue(f.state.active)

        replyGates.getValue(first.id).complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(second, f.state.request)
        assertFalse(f.state.replying)
        assertEquals(listOf(first to "once"), f.remote.replies)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures)

        f.conversation.reply(second, "reject")
        runCurrent()
        assertTrue(f.state.replying)
        assertEquals(
            listOf(first to "once", second to "reject"),
            f.remote.replies,
        )
        assertEquals(1, f.remote.submissions.size)

        firstReady.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(1, f.remote.submissions.size)
        assertTrue(f.state.replying)
        assertEquals(1, f.input.captures)

        replyGates.getValue(second.id).complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.replying)
        assertNull(f.state.request)
        assertEquals(2, f.remote.awaitCalls.size)
        assertEquals(1, f.remote.submissions.size)
        assertQueued(f, 1)

        secondReady.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("Queued after request swap", f.remote.submissions[1].text)
        assertEquals(
            listOf(first to "once", second to "reject"),
            f.remote.replies,
        )
        assertEquals(listOf("ses_1", "ses_1"), f.remote.awaitCalls)
        assertEquals(1, f.input.captures)
    }

    @Test
    fun reconnectDuringQueuedInterruptionNeverResubmitsPrompt() = interruptionTest { f ->
        f.output.autoSpeak = false
        val ready = CompletableDeferred<Unit>()
        f.remote.awaitHook = { _, onWaiting ->
            onWaiting(null)
            ready.await()
        }
        val turn = startPreviewPlayback(f)
        accept(f, "After reconnect", 10L, 20L, 30L)
        turn.send(TurnUpdate.Reconnecting)
        runCurrent()
        assertEquals(Phase.Reconnecting, f.state.phase)
        assertQueued(f, 1)

        turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three."))
        advanceUntilIdle()
        assertEquals(1, f.remote.submissions.size)
        assertEquals(listOf("ses_1"), f.remote.awaitCalls)
        assertTrue(f.state.transcript.contains(Line(false, "Alpha one. Beta two. Gamma three.")))

        ready.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("After reconnect", f.remote.submissions[1].text)
        val second = f.remote.lastTurn
        second.send(TurnUpdate.Reconnecting)
        runCurrent()
        assertEquals(Phase.Reconnecting, f.state.phase)
        assertEquals(2, f.remote.submissions.size)
        assertEquals(listOf("ses_1"), f.remote.awaitCalls)

        f.output.autoSpeak = true
        second.send(TurnUpdate.Finished("Second answer."))
        runCurrent()
        settleToListening(f)
        assertTranscript(
            f,
            Line(true, "Go"),
            Line(false, "Alpha one. Beta two. Gamma three."),
            Line(true, "After reconnect"),
            Line(false, "Second answer."),
        )
    }

    @Test
    fun ambiguousFailuresNeverRetryOrPostQueuedText() {
        interruptionTest { f ->
            f.output.autoSpeak = false
            val turn = startPreviewPlayback(f)
            val listener = accept(f, "Never post", 1L, 2L, 3L)
            turn.fail(IllegalStateException("raw ambiguous original failure"))
            advanceUntilIdle()
            assertEquals(Phase.Error, f.state.phase)
            assertFalse(f.state.active)
            assertEquals("Connection lost. Try again.", f.state.error)
            assertNull(f.output.listener)
            assertEquals(1, f.remote.submissions.size)
            assertEquals(0, f.remote.submissions.count { it.text == "Never post" })
            assertEquals(1, f.input.captures)
            assertEquals(1, f.audio.releases)
            assertFalse(recognize(listener, "Late after error", 1L, 2L, 3L))
            advanceTimeBy(10_000)
            advanceUntilIdle()
            assertEquals(1, f.remote.submissions.size)
            assertEquals(1, f.audio.releases)
        }
        interruptionTest { f ->
            f.output.autoSpeak = false
            startSettledPlayback(f, reply = "First reply.")
            val listener = accept(f, "Queued prompt", 1L, 2L, 3L)
            advanceUntilIdle()
            assertEquals(2, f.remote.submissions.size)
            assertEquals(1, f.remote.awaitCalls.size)
            f.remote.lastTurn.fail(IllegalStateException("raw ambiguous queued failure"))
            advanceUntilIdle()
            assertEquals(Phase.Error, f.state.phase)
            assertEquals("Connection lost. Try again.", f.state.error)
            assertNull(f.output.listener)
            assertEquals(2, f.remote.submissions.size)
            assertEquals(1, f.remote.awaitCalls.size)
            assertEquals(1, f.audio.releases)
            assertFalse(recognize(listener, "Late after queued error", 1L, 2L, 3L))
            advanceTimeBy(10_000)
            advanceUntilIdle()
            assertEquals(2, f.remote.submissions.size)
            assertFalse(f.state.active)
        }
    }

    @Test
    fun blankAndUnavailableCandidatesKeepPlaybackAndResumeNormally() = interruptionTest(streaming = false) { f ->
        f.output.autoSpeak = false
        startSettledPlayback(f, prompt = "First", reply = "First reply.")
        val firstListener = currentListener(f)
        val monitored = monitoring()
        emitStatus(firstListener, monitored)
        assertEquals(monitored, f.state.interruption.status)
        assertFalse(recognize(firstListener, "   ", 1L, 2L, 3L))
        assertEquals(0, f.state.interruption.count)
        assertEquals(0, f.output.stops)
        assertEquals(Phase.Speaking, f.state.phase)
        assertEquals(1, f.remote.submissions.size)
        releasePlayback(f)
        settleToListening(f)

        startSettledPlayback(f, prompt = "Second", reply = "Second reply.")
        assertEquals(2, f.output.speakGates.size)
        val secondListener = currentListener(f)
        val unavailable = InterruptionStatus(
            stage = InterruptionStage.UNAVAILABLE,
            route = InterruptionRoute.OTHER,
            aecAvailable = false,
            fallback = InterruptionFallback.RECOGNIZER,
        )
        emitStatus(secondListener, unavailable)
        assertEquals(InterruptionStage.UNAVAILABLE, f.state.interruption.status.stage)
        assertEquals(InterruptionFallback.RECOGNIZER, f.state.interruption.status.fallback)
        assertFalse(recognize(secondListener, "Do not accept", 4L, 5L, 6L))
        assertEquals(0, f.state.interruption.count)
        assertEquals(0, f.output.stops)
        assertEquals(2, f.remote.submissions.size)
        assertEquals(2, f.input.captures)

        val recovered = monitoring()
        emitStatus(secondListener, recovered)
        assertEquals(recovered, f.state.interruption.status)
        releasePlayback(f, 1)
        settleToListening(f)
        assertTrue(f.state.active)
        assertEquals(0, f.state.interruption.count)
        assertEquals(2, f.remote.submissions.size)
    }

    @Test
    fun audioNotReadFallbackDowngradesCurrentCallAndFreshCallReenablesMonitor() = interruptionTest { f ->
        f.output.autoSpeak = false
        startSettledPlayback(f, prompt = "Go", reply = "First reply.")
        val listener = currentListener(f)
        val installsBeforeFallback = f.output.listenerCalls.count { it != null }
        val fallback = InterruptionStatus(
            stage = InterruptionStage.UNAVAILABLE,
            route = InterruptionRoute.SPEAKER,
            aecAvailable = false,
            aecActive = false,
            fallback = InterruptionFallback.AUDIO_NOT_READ,
        )
        emitStatus(listener, fallback)
        assertEquals(InterruptionStage.UNAVAILABLE, f.state.interruption.status.stage)
        assertEquals(InterruptionFallback.AUDIO_NOT_READ, f.state.interruption.status.fallback)
        assertNull(f.output.listener)
        assertTrue(f.output.listenerDetaches >= 1)

        emitStatus(listener, monitoring())
        assertEquals(InterruptionStage.UNAVAILABLE, f.state.interruption.status.stage)
        assertEquals(InterruptionFallback.AUDIO_NOT_READ, f.state.interruption.status.fallback)
        assertFalse(recognize(listener, "Late after audio not read", 1L, 2L, 3L))
        assertEquals(0, f.state.interruption.count)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(0, f.output.stops)

        val stopsBeforeMute = f.output.stops
        f.conversation.toggleMute()
        runCurrent()
        assertTrue(f.state.muted)
        assertNull(f.output.listener)
        f.conversation.toggleMute()
        runCurrent()
        assertFalse(f.state.muted)
        assertNull(f.output.listener)
        assertEquals(installsBeforeFallback, f.output.listenerCalls.count { it != null })
        assertEquals(InterruptionStage.UNAVAILABLE, f.state.interruption.status.stage)
        assertEquals(InterruptionFallback.AUDIO_NOT_READ, f.state.interruption.status.fallback)
        assertEquals(stopsBeforeMute, f.output.stops)

        releasePlayback(f)
        settleToListening(f)
        assertEquals(2, f.input.captures)
        assertEquals(Phase.Listening, f.state.phase)

        val secondTurn = submit(f, "Second")
        secondTurn.send(TurnUpdate.Finished("Second reply."))
        runCurrent()
        assertEquals(Phase.Speaking, f.state.phase)
        assertEquals(2, f.output.speakGates.size)
        assertNull(f.output.listener)
        assertEquals(installsBeforeFallback, f.output.listenerCalls.count { it != null })
        assertEquals(InterruptionStage.UNAVAILABLE, f.state.interruption.status.stage)
        assertEquals(InterruptionFallback.AUDIO_NOT_READ, f.state.interruption.status.fallback)
        emitStatus(listener, verifying())
        assertEquals(InterruptionStage.UNAVAILABLE, f.state.interruption.status.stage)
        assertEquals(InterruptionFallback.AUDIO_NOT_READ, f.state.interruption.status.fallback)
        assertFalse(recognize(listener, "Cannot interrupt next reply", 1L, 2L, 3L))
        assertEquals(2, f.remote.submissions.size)
        assertEquals(0, f.state.interruption.count)

        f.conversation.toggleMute()
        runCurrent()
        assertTrue(f.state.muted)
        assertNull(f.output.listener)
        f.conversation.toggleMute()
        runCurrent()
        assertFalse(f.state.muted)
        assertNull(f.output.listener)

        val stopsBeforeStop = f.output.stops
        f.conversation.stopSpeaking()
        runCurrent()
        assertTrue(f.state.active)
        assertFalse(f.state.canStopSpeaking)
        assertEquals(stopsBeforeStop + 1, f.output.stops)
        assertEquals(Phase.Waiting, f.state.phase)
        assertFalse(recognize(listener, "Too late after stop", 1L, 2L, 3L))
        settleToListening(f)
        assertEquals(3, f.input.captures)
        assertEquals(Phase.Listening, f.state.phase)
        assertTrue(f.state.active)
        assertTranscript(
            f,
            Line(true, "Go"),
            Line(false, "First reply."),
            Line(true, "Second"),
            Line(false, "Second reply."),
        )

        f.conversation.end()
        advanceUntilIdle()
        assertEquals(Phase.Ready, f.state.phase)
        assertFalse(f.state.active)
        f.conversation.start(
            "ses_2",
            "en-US",
            1f,
            hasMic = true,
            streaming = true,
            naturalInterruption = true,
        )
        advanceUntilIdle()
        assertFresh(f)
        startPreviewPlayback(f, prompt = "Fresh", preview = "Fresh one. Fresh two.")
        val freshListener = currentListener(f)
        assertEquals("en-US", freshListener.language)
        emitStatus(freshListener, monitoring())
        assertEquals(monitoring(), f.state.interruption.status)
        accept(f, "Fresh interrupt", 5L, 6L, 7L, freshListener)
        assertEquals(1, f.state.interruption.count)
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
        assertEquals(listOf("ses_1", "ses_2"), f.remote.checked)
    }

    @Test
    fun stopAndMuteRejectStaleCallbacksWhileUnmuteReattachesWithoutDuplicatePlayback() {
        interruptionTest { f ->
            f.output.autoSpeak = false
            val turn = startPreviewPlayback(f)
            val listener = currentListener(f)
            emitStatus(listener, verifying())
            f.conversation.stopSpeaking()
            runCurrent()
            assertTrue(f.state.active)
            assertFalse(f.state.canStopSpeaking)
            assertEquals(1, f.output.stops)
            assertFalse(recognize(listener, "Too late", 1L, 2L, 3L))
            assertEquals(0, f.state.interruption.count)
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(1, f.input.captures)
            assertEquals(1, f.remote.submissions.size)

            turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three."))
            runCurrent()
            settleToListening(f)
            assertEquals(2, f.input.captures)
            assertFalse(recognize(listener, "After settle", 1L, 2L, 3L))
            assertEquals(0, f.state.interruption.count)
            assertEquals(1, f.remote.submissions.size)
        }
        interruptionTest { f ->
            f.output.autoSpeak = false
            val turn = startPreviewPlayback(f)
            val listener = currentListener(f)
            emitStatus(listener, monitoring())
            val streamsBefore = f.output.streams
            val gatesBefore = f.output.speakGates.size
            f.conversation.toggleMute()
            runCurrent()
            assertTrue(f.state.muted)
            assertEquals(Phase.Speaking, f.state.phase)
            assertNull(f.output.listener)
            assertTrue(f.output.listenerDetaches >= 1)
            assertEquals(InterruptionStage.MUTED, f.state.interruption.status.stage)
            assertFalse(recognize(listener, "Muted speech", 1L, 2L, 3L))
            emitStatus(listener, monitoring())
            assertEquals(InterruptionStage.MUTED, f.state.interruption.status.stage)
            assertEquals(0, f.state.interruption.count)
            assertEquals(0, f.output.stops)
            assertEquals(1, f.input.captures)
            assertEquals(streamsBefore, f.output.streams)
            assertEquals(gatesBefore, f.output.speakGates.size)

            f.conversation.toggleMute()
            runCurrent()
            assertFalse(f.state.muted)
            val reattached = currentListener(f)
            assertEquals("en-US", reattached.language)
            assertEquals(streamsBefore, f.output.streams)
            assertEquals(gatesBefore, f.output.speakGates.size)
            assertEquals(1, f.input.captures)
            accept(f, "After unmute", 10L, 20L, 30L, reattached)
            assertEquals(1, f.state.interruption.count)
            assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
            assertEquals(1, f.remote.submissions.size)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(1, f.remote.submissions.size)
            assertEquals(1, f.input.captures)

            turn.send(TurnUpdate.Finished("Alpha one. Beta two. Gamma three."))
            advanceUntilIdle()
            assertEquals(2, f.remote.submissions.size)
            assertEquals("After unmute", f.remote.submissions[1].text)
            assertEquals(1, f.input.captures)
        }
    }

    @Test
    fun endAndFocusLossDetachListenerAndRejectLateCallbacks() {
        interruptionTest { f ->
            f.output.autoSpeak = false
            startPreviewPlayback(f)
            val listener = currentListener(f)
            emitStatus(listener, verifying())
            f.conversation.end()
            assertNull(f.output.listener)
            advanceUntilIdle()
            assertEquals(Phase.Ready, f.state.phase)
            assertFalse(f.state.active)
            assertEquals(1, f.output.closes)
            assertEquals(1, f.audio.releases)
            assertTrue(f.output.listenerDetaches >= 1)
            assertFalse(recognize(listener, "Late", 1L, 2L, 3L))
            emitStatus(listener, monitoring())
            assertEquals(InterruptionStatus(), f.state.interruption.status)
            assertEquals(1, f.remote.submissions.size)
            assertEquals(1, f.input.captures)
        }
        interruptionTest { f ->
            f.output.autoSpeak = false
            startPreviewPlayback(f)
            val listener = currentListener(f)
            emitStatus(listener, verifying())
            f.audio.loseFocus()
            advanceUntilIdle()
            assertEquals(Phase.Error, f.state.phase)
            assertFalse(f.state.active)
            assertEquals("Audio focus was lost.", f.state.error)
            assertNull(f.output.listener)
            assertEquals(1, f.audio.releases)
            assertEquals(1, f.output.closes)
            assertFalse(recognize(listener, "Late focus", 1L, 2L, 3L))
            emitStatus(listener, monitoring())
            assertEquals(InterruptionStatus(), f.state.interruption.status)
            assertEquals(1, f.remote.submissions.size)
            assertEquals(1, f.input.captures)
        }
    }

    @Test
    fun nearCompletionRejectsLateRecognitionAndAcceptsPausedFinalChunk() {
        interruptionTest { f ->
            f.output.autoSpeak = false
            startSettledPlayback(f, reply = "Almost done.")
            val listener = currentListener(f)
            emitStatus(listener, verifying())
            releasePlayback(f)
            settleToListening(f)
            assertFalse(recognize(listener, "Too late", 1L, 2L, 3L))
            assertEquals(0, f.state.interruption.count)
            assertEquals(1, f.remote.submissions.size)
            assertEquals(2, f.input.captures)
            assertEquals(Phase.Listening, f.state.phase)
        }
        interruptionTest { f ->
            f.output.autoSpeak = false
            startSettledPlayback(f, reply = "Final reply.")
            accept(f, "Near end", 9L, 8L, 7L)
            advanceUntilIdle()
            assertEquals(1, f.state.interruption.count)
            assertEquals(1, f.output.stops)
            assertEquals(2, f.remote.submissions.size)
            assertEquals("Near end", f.remote.submissions[1].text)
            assertEquals(1, f.input.captures)
            assertTranscript(
                f,
                Line(true, "Go"),
                Line(false, "Final reply."),
                Line(true, "Near end"),
            )
            f.output.autoSpeak = true
            f.remote.lastTurn.send(TurnUpdate.Finished("Second final."))
            runCurrent()
            settleToListening(f)
            assertEquals(4, f.state.transcript.size)
        }
    }

    @Test
    fun sixtyInterruptionsStayBoundedRejectStaleListenersAndPostEachQueuedTextOnce() = interruptionTest { f ->
        f.output.autoSpeak = false
        val turns = 60
        val first = submit(f, "Start")
        first.send(TurnUpdate.Finished("Reply 0."))
        runCurrent()
        for (i in 1..turns) {
            val listener = currentListener(f)
            accept(f, "Q$i", 10L * i, 20L * i, 30L * i, listener)
            assertTimings(f, i, 10L * i, 20L * i, 30L * i)
            assertFalse(recognize(listener, "Dup$i", 1L, 2L, 3L))
            assertEquals(1, f.input.captures)
            advanceUntilIdle()
            assertEquals(i + 1, f.remote.submissions.size)
            assertEquals("Q$i", f.remote.submissions.last().text)
            val next = f.remote.lastTurn
            if (i < turns) {
                next.send(TurnUpdate.Finished("Reply $i."))
                runCurrent()
                advanceUntilIdle()
                assertEquals(Phase.Speaking, f.state.phase)
            } else {
                f.output.autoSpeak = true
                next.send(TurnUpdate.Finished("Final reply."))
                runCurrent()
                settleToListening(f)
            }
        }
        assertEquals(2, f.input.captures)
        assertEquals(turns + 1, f.remote.submissions.size)
        assertEquals(
            listOf("Start") + (1..turns).map { "Q$it" },
            f.remote.submissions.map { it.text },
        )
        assertEquals(turns + 1, f.remote.submissions.map { it.promptId }.toSet().size)
        assertTrue(f.remote.submissions.all { it.sessionId == "ses_1" })
        assertEquals(turns, f.remote.awaitCalls.size)
        assertTrue(f.remote.awaitCalls.all { it == "ses_1" })
        assertEquals(turns, f.output.stops)
        assertEquals(1, f.audio.acquires)
        assertEquals(0, f.audio.releases)
        assertTimings(f, turns, 600L, 1200L, 1800L)

        val allLines = buildList {
            add(Line(true, "Start"))
            add(Line(false, "Reply 0."))
            for (i in 1..turns) {
                add(Line(true, "Q$i"))
                add(Line(false, if (i == turns) "Final reply." else "Reply $i."))
            }
        }
        assertEquals(Conversation.MAX_TRANSCRIPT_LINES, f.state.transcript.size)
        assertEquals(allLines.takeLast(Conversation.MAX_TRANSCRIPT_LINES), f.state.transcript)
        val stale = f.output.listenerCalls.filterNotNull().distinct()
        stale.forEach { assertFalse(recognize(it, "Stale", 1L, 2L, 3L)) }
        assertEquals(turns + 1, f.remote.submissions.size)
        assertEquals(turns, f.state.interruption.count)
        assertEquals(2, f.input.captures)
        assertEquals(Phase.Listening, f.state.phase)
    }

    @Test
    fun freshTimingsAndCountResetAcrossTurnsCallsAndStaleFirstCallListener() {
        runTest {
            val f = Fixture(this)
            try {
                f.conversation.start(
                    "ses_1",
                    "en-US",
                    1f,
                    hasMic = true,
                    streaming = true,
                    naturalInterruption = true,
                )
                advanceUntilIdle()
                f.output.autoSpeak = false
                startPreviewPlayback(f, prompt = "First")
                val firstListener = currentListener(f)
                accept(f, "First interrupt", 111L, 222L, 333L, firstListener)
                assertTimings(f, 1, 111L, 222L, 333L)

                f.conversation.end()
                advanceUntilIdle()
                assertEquals(Phase.Ready, f.state.phase)
                assertFalse(f.state.interruption.enabled)
                assertEquals(InterruptionDiagnostics(), f.state.interruption)

                f.conversation.start(
                    "ses_2",
                    "el-GR",
                    1f,
                    hasMic = true,
                    streaming = true,
                    naturalInterruption = true,
                )
                advanceUntilIdle()
                assertFresh(f)
                startPreviewPlayback(f, prompt = "Second", preview = "Second one. Second two. Second three")
                assertFalse(recognize(firstListener, "Stale first call", 1L, 2L, 3L))
                emitStatus(firstListener, monitoring())
                assertEquals(0, f.state.interruption.count)
                assertEquals(2, f.remote.submissions.size)

                val secondListener = currentListener(f)
                assertEquals("el-GR", secondListener.language)
                val noAec = InterruptionStatus(
                    stage = InterruptionStage.VERIFYING,
                    route = InterruptionRoute.SPEAKER,
                    aecAvailable = false,
                    aecActive = false,
                )
                emitStatus(secondListener, noAec)
                assertEquals(noAec, f.state.interruption.status)
                assertTrue(recognize(secondListener, "Second interrupt", 7L, 8L, 9L))
                assertTimings(f, 1, 7L, 8L, 9L)

                f.conversation.end()
                advanceUntilIdle()
                val installs = f.output.listenerCalls.count { it != null }
                f.conversation.start(
                    "ses_3",
                    "en-US",
                    1f,
                    hasMic = true,
                    streaming = true,
                    naturalInterruption = false,
                )
                advanceUntilIdle()
                assertFalse(f.state.interruption.enabled)
                assertEquals(0, f.state.interruption.count)
                assertNull(f.state.interruption.detectionMs)
                assertEquals(installs, f.output.listenerCalls.count { it != null })
                assertEquals(listOf("ses_1", "ses_2", "ses_3"), f.remote.checked)
            } finally {
                f.conversation.end()
                f.input.prompts.close()
                advanceUntilIdle()
            }
        }
    }

    @Test
    fun queuedInterruptionRechecksReadinessAfterMuteAndUnmute() = interruptionTest { f ->
        f.output.autoSpeak = false
        val gates = List(2) { CompletableDeferred<Unit>() }
        f.remote.awaitHook = { _, onWaiting ->
            onWaiting(null)
            gates[f.remote.awaitCalls.size - 1].await()
        }
        startSettledPlayback(f, reply = "First reply.")
        accept(f, "Queued while muted", 1L, 2L, 3L)
        advanceUntilIdle()
        assertQueued(f, 1)
        assertEquals(1, f.remote.awaitCalls.size)
        val stopsAtQueue = f.output.stops

        f.conversation.toggleMute()
        runCurrent()
        assertTrue(f.state.muted)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures)
        gates[0].complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertTrue(f.state.muted)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.remote.awaitCalls.size)

        f.conversation.toggleMute()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.muted)
        assertQueued(f, 1)
        assertEquals(2, f.remote.awaitCalls.size)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(stopsAtQueue, f.output.stops)

        gates[1].complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("Queued while muted", f.remote.submissions[1].text)
        assertEquals(2, f.remote.awaitCalls.size)
        assertEquals(1, f.input.captures)
        assertEquals(stopsAtQueue, f.output.stops)
    }

    @Test
    fun endWhileQueuedWaitingForReadinessOrFinalDiscardsLateWork() {
        interruptionTest { f ->
            f.output.autoSpeak = false
            val ready = CompletableDeferred<Unit>()
            f.remote.awaitHook = { _, _ -> ready.await() }
            val turn = startSettledPlayback(f, reply = "First reply.")
            accept(f, "Queued before end", 1L, 2L, 3L)
            advanceUntilIdle()
            assertQueued(f, 1)
            f.conversation.end()
            assertNull(f.output.listener)
            advanceUntilIdle()
            assertEquals(Phase.Ready, f.state.phase)
            assertFalse(f.state.active)
            assertEquals(1 to 1, f.audio.releases to f.output.closes)
            assertTrue(turn.cancelled.isCompleted)
            ready.complete(Unit)
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, f.remote.submissions.size)
            assertEquals(1, f.input.captures)
            assertEquals(1, f.audio.releases)
        }
        interruptionTest { f ->
            f.output.autoSpeak = false
            val turn = startPreviewPlayback(f)
            accept(f, "Queued pre-final", 1L, 2L, 3L)
            assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)
            f.conversation.end()
            advanceUntilIdle()
            turn.send(TurnUpdate.Finished("Late final."))
            runCurrent()
            advanceUntilIdle()
            assertEquals(1, f.remote.submissions.size)
            assertTrue(f.state.transcript.isEmpty())
            assertFalse(f.state.active)
            assertNull(f.output.listener)
            assertEquals(1, f.audio.releases)
            assertEquals(1, f.input.captures)
            assertTrue(turn.cancelled.isCompleted)
        }
    }
}
