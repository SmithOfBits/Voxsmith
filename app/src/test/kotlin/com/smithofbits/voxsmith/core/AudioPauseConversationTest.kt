package com.smithofbits.voxsmith.core

import com.smithofbits.voxsmith.speech.prepareSpeech
import com.smithofbits.voxsmith.speech.stableSpeechPrefix
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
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
class AudioPauseConversationTest {
    private data class Submission(val sessionId: String, val promptId: String, val text: String)

    private class ManualTurn {
        private val updates = Channel<TurnUpdate>(Channel.UNLIMITED)
        val cancelled = CompletableDeferred<Unit>()
        val flow: Flow<TurnUpdate> = flow {
            try {
                for (update in updates) emit(update)
            } finally {
                cancelled.complete(Unit)
            }
        }

        fun send(update: TurnUpdate) {
            check(updates.trySend(update).isSuccess)
        }
    }

    private class FakeInput : VoiceInput {
        class Capture(val language: String) {
            var onEnd: () -> Unit = {}
            var continuation: Continuation<String>? = null
            var completed = false
        }

        val captures = mutableListOf<Capture>()
        var stopCalls = 0

        override suspend fun listen(language: String, onEnd: () -> Unit): String {
            val capture = Capture(language).also { it.onEnd = onEnd }
            captures += capture
            // Intentionally non-cancellable so tests can deliver late results.
            return kotlin.coroutines.suspendCoroutine { continuation ->
                capture.continuation = continuation
            }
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

        fun completePending(text: String = "") {
            captures.forEachIndexed { index, capture ->
                if (capture.continuation != null && !capture.completed) {
                    complete(index, text)
                }
            }
        }
    }

    private class FakeOutput : VoiceOutput {
        var autoSpeak = true
        var stopCalls = 0
        var closeCalls = 0
        var streams = 0
        var listenerDetaches = 0
        val spoken = mutableListOf<String>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val listenerCalls = mutableListOf<InterruptionListener?>()
        val listener: InterruptionListener? get() = listenerCalls.lastOrNull()

        override suspend fun prepare(language: String, rate: Float) = Unit

        override suspend fun speak(text: String) {
            spoken += text
        }

        override suspend fun speakStream(
            timing: TurnTiming,
            onBusy: (Boolean) -> Unit,
            next: suspend () -> String?,
        ) {
            streams++
            while (true) {
                val text = next() ?: break
                if (text.isBlank()) continue
                onBusy(true)
                try {
                    spoken += text
                    if (!autoSpeak) {
                        val gate = CompletableDeferred<Unit>()
                        gates += gate
                        gate.await()
                    }
                } finally {
                    onBusy(false)
                }
            }
        }

        override fun stop() {
            stopCalls++
        }

        override fun close() {
            closeCalls++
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

        var acquireCalls = 0
        var releaseCalls = 0
        var selectCalls = 0
        var acquireFailure: Throwable? = null
        val rejectedRoutes = mutableSetOf<Int>()
        var lostCallback: (() -> Unit)? = null
        var pauseCallback: (() -> Unit)? = null

        override fun acquire(onLost: () -> Unit) {
            acquireWithPause(onLost, onLost)
        }

        override fun acquireWithPause(onLost: () -> Unit, onPause: () -> Unit) {
            acquireCalls++
            acquireFailure?.let { throw it }
            lostCallback = onLost
            pauseCallback = onPause
        }

        override fun select(id: Int?): Boolean {
            selectCalls++
            if (id != null && id in rejectedRoutes) return false
            selectedFlow.value = id
            return true
        }

        override fun release() {
            releaseCalls++
            lostCallback = null
            pauseCallback = null
            selectedFlow.value = null
        }

        fun loseFocus() {
            lostCallback?.invoke()
        }

        fun pause() {
            pauseCallback?.invoke()
        }
    }

    private class FakeRemote : RemoteSession {
        val checked = mutableListOf<String>()
        val submissions = mutableListOf<Submission>()
        val turns = mutableListOf<ManualTurn>()
        val replies = mutableListOf<Pair<Request, String>>()
        var turnFactory: ((Submission) -> Flow<TurnUpdate>)? = null
        var awaitCalls = 0
        var awaitHook: suspend (String, (Request?) -> Unit) -> Unit = { _, _ -> }
        val lastTurn: ManualTurn get() = turns.last()

        override suspend fun check(sessionId: String) {
            checked += sessionId
        }

        override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> {
            val submission = Submission(sessionId, promptId, text)
            submissions += submission
            turnFactory?.let { return it(submission) }
            return ManualTurn().also { turns += it }.flow
        }

        override suspend fun reply(sessionId: String, request: Request, answer: String) {
            replies += request to answer
        }

        override suspend fun awaitInterruptionReady(
            sessionId: String,
            onWaiting: (Request?) -> Unit,
        ) {
            awaitCalls++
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

    private fun fixtureTest(block: suspend TestScope.(Fixture) -> Unit) = runTest {
        val f = Fixture(this)
        try {
            block(f)
        } finally {
            // Cleanup must not hang non-cancellable test captures if an assertion fails first.
            runCatching { f.conversation.end() }
            runCatching { f.input.completePending() }
            runCatching { advanceUntilIdle() }
        }
    }

    private fun TestScope.submit(f: Fixture, text: String = "Go"): ManualTurn {
        f.input.complete(f.input.captures.lastIndex, text)
        runCurrent()
        advanceUntilIdle()
        return f.remote.lastTurn
    }

    private fun TestScope.completeRest(f: Fixture) {
        f.input.completePending()
        advanceUntilIdle()
    }

    private fun verifying(route: InterruptionRoute = InterruptionRoute.SPEAKER) = InterruptionStatus(
        stage = InterruptionStage.VERIFYING,
        route = route,
        aecAvailable = true,
        aecActive = true,
    )

    @Test
    fun pauseCancelsLiveCaptureIgnoresLateResultsAndExplicitResumeRestoresRouteOnce() = fixtureTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Reply.")) }
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, f.state.phase)
        assertEquals(1, f.input.captures.size)
        assertTrue(f.audio.select(2))

        val oldLost = f.audio.lostCallback
        val oldPause = f.audio.pauseCallback
        f.audio.pause()
        runCurrent()

        val paused = f.state
        assertTrue(paused.active)
        assertTrue(paused.audioPaused)
        assertFalse(paused.muted)
        assertEquals(Phase.Waiting, paused.phase)
        assertFalse(paused.canStopSpeaking)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.input.captures.size)
        assertTrue(f.remote.submissions.isEmpty())

        // Late capture callbacks/results are discarded; old callbacks cannot resurrect or end the call.
        f.input.end(0)
        f.input.complete(0, "late utterance")
        oldLost?.invoke()
        oldPause?.invoke()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, f.input.captures.size)
        assertTrue(f.remote.submissions.isEmpty())
        assertTrue(f.state.active && f.state.audioPaused)
        assertNull(f.state.error)
        assertEquals(1, f.audio.acquireCalls)

        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(1, f.audio.releaseCalls)
        assertFalse(f.state.audioPaused)
        assertNull(f.state.error)
        assertEquals(2, f.audio.selected.value)
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, f.state.phase)

        conversation.resumeAudio()
        runCurrent()
        assertEquals(2, f.audio.acquireCalls)

        f.input.complete(1, "hello")
        advanceUntilIdle()
        assertEquals(listOf("Reply."), f.output.spoken)
        assertEquals(
            listOf(Line(true, "hello"), Line(false, "Reply.")),
            f.state.transcript,
        )

        conversation.end()
        completeRest(f)
        assertEquals(Phase.Ready, f.state.phase)
        assertEquals(2, f.audio.releaseCalls)
    }

    @Test
    fun pauseAndResumeKeepUserMutedAndGateListeningUntilExplicitUnmute() = fixtureTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("unused")) }
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(1, f.input.captures.size)

        conversation.toggleMute()
        runCurrent()
        assertTrue(f.state.muted)
        assertEquals(Phase.Muted, f.state.phase)
        assertEquals(1, f.input.stopCalls)

        f.audio.pause()
        runCurrent()
        assertTrue(f.state.active)
        assertTrue(f.state.audioPaused)
        assertTrue(f.state.muted)
        assertEquals(Phase.Muted, f.state.phase)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.input.captures.size)

        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertTrue(f.state.muted)
        assertEquals(Phase.Muted, f.state.phase)
        assertEquals(1, f.input.captures.size)
        assertEquals(2, f.audio.acquireCalls)

        // Unmute while still paused does not listen until resumeAudio is explicit.
        f.audio.pause()
        runCurrent()
        assertTrue(f.state.audioPaused)
        conversation.toggleMute()
        runCurrent()
        assertFalse(f.state.muted)
        assertTrue(f.state.audioPaused)
        assertEquals(Phase.Waiting, f.state.phase)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, f.input.captures.size)

        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertFalse(f.state.muted)
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, f.state.phase)

        conversation.end()
        completeRest(f)
    }

    @Test
    fun pauseDuringPendingTurnRetainsRemoteFlowRequestTranscriptAndNeverSpeaksLateReply() = fixtureTest { f ->
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true, streaming = true)
        advanceUntilIdle()
        val turn = submit(f, "Go")
        val request = Request("req_1", "Allow", "Run?", RequestKind.PERMISSION)
        turn.send(TurnUpdate.Attention(request))
        runCurrent()
        assertEquals(request, f.state.request)
        assertEquals(1, f.remote.submissions.size)

        f.audio.pause()
        runCurrent()
        assertEquals(1, f.audio.releaseCalls)
        assertTrue(f.state.active && f.state.audioPaused)
        assertEquals(request, f.state.request)
        assertEquals(listOf(Line(true, "Go")), f.state.transcript)
        assertFalse(turn.cancelled.isCompleted)
        assertEquals(1, f.input.captures.size)

        // Explicit permission/form POSTs are gated while paused and the request is retained.
        conversation.reply(request, "once")
        runCurrent()
        assertTrue(f.remote.replies.isEmpty())
        assertEquals(request, f.state.request)

        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma"))
        runCurrent()
        assertTrue("paused turn must not speak", f.output.spoken.isEmpty())

        turn.send(TurnUpdate.Finished("Late settled reply."))
        runCurrent()
        advanceUntilIdle()
        assertTrue("paused turn must not speak final", f.output.spoken.isEmpty())
        assertTrue(f.state.active && f.state.audioPaused)
        assertNull(f.state.request)
        assertEquals(
            listOf(Line(true, "Go"), Line(false, "Late settled reply.")),
            f.state.transcript,
        )
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures.size)

        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertTrue("resume must not replay old reply", f.output.spoken.isEmpty())
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, f.state.phase)

        conversation.end()
        completeRest(f)
    }

    @Test
    fun pauseStopsStreamingPlaybackAndInterruptionMonitorWhileKeepingActiveTurn() = fixtureTest { f ->
        f.output.autoSpeak = false
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            streaming = true, naturalInterruption = true,
        )
        advanceUntilIdle()
        val turn = submit(f, "Go")
        val raw = "Alpha one. Beta two. Gamma"
        val prefix = stableSpeechPrefix(raw)
        assertTrue(prefix.isNotEmpty())
        turn.send(TurnUpdate.Preview(raw))
        advanceUntilIdle()
        assertEquals(prefix, f.output.spoken.single())
        val listener = requireNotNull(f.output.listener)
        listener.onStatus(verifying())

        f.audio.pause()
        runCurrent()
        assertTrue(f.state.active && f.state.audioPaused)
        assertFalse(f.state.canStopSpeaking)
        assertEquals(1, f.output.stopCalls)
        assertNull(f.output.listener)
        assertTrue(f.output.listenerDetaches >= 1)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.input.captures.size)

        // Late monitor callbacks cannot mutate or queue while paused.
        assertFalse(listener.onRecognized("Late interruption", 1L, 2L, 3L))
        listener.onStatus(verifying())
        runCurrent()
        assertEquals(0, f.state.interruption.count)
        assertEquals(1, f.remote.submissions.size)

        // STOP remains a no-op because local speech is already stopped.
        val stopsBefore = f.output.stopCalls
        conversation.stopSpeaking()
        runCurrent()
        assertEquals(stopsBefore, f.output.stopCalls)

        turn.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma three. Delta"))
        turn.send(TurnUpdate.Finished("Final answer."))
        runCurrent()
        advanceUntilIdle()
        assertEquals(listOf(prefix), f.output.spoken)
        assertEquals(
            listOf(Line(true, "Go"), Line(false, "Final answer.")),
            f.state.transcript,
        )
        assertTrue(f.state.active && f.state.audioPaused)

        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertEquals(listOf(prefix), f.output.spoken)
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, f.state.phase)

        conversation.end()
        completeRest(f)
    }

    @Test
    fun queuedInterruptionIsRetainedWhilePausedAndRevalidatedAfterResume() = fixtureTest { f ->
        f.output.autoSpeak = false
        val gates = List(2) { CompletableDeferred<Unit>() }
        f.remote.awaitHook = { _, onWaiting ->
            val index = f.remote.awaitCalls - 1
            onWaiting(null)
            gates[index].await()
        }
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            streaming = true, naturalInterruption = true,
        )
        advanceUntilIdle()
        val first = submit(f, "Start")
        first.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma"))
        advanceUntilIdle()
        val listener = f.output.listener
        assertNotNull(listener)
        listener!!.onStatus(verifying())
        assertTrue(listener.onRecognized("Follow up", 11L, 22L, 33L))
        runCurrent()
        assertEquals(InterruptionStage.QUEUED, f.state.interruption.status.stage)

        first.send(TurnUpdate.Finished("First reply."))
        runCurrent()
        advanceUntilIdle()
        // Wait for readiness loop to enter its first gated check.
        assertEquals(1, f.remote.awaitCalls)
        assertEquals(1, f.remote.submissions.size)

        f.audio.pause()
        runCurrent()
        assertTrue(f.state.active && f.state.audioPaused)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.remote.submissions.size)
        assertEquals("pause must not open another capture", 1, f.input.captures.size)
        gates[0].complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals("paused call must not POST queued text", 1, f.remote.submissions.size)
        assertEquals(1, f.input.captures.size)

        conversation.resumeAudio()
        runCurrent()
        // Resume restarts readiness from scratch (fresh validation).
        advanceUntilIdle()
        assertEquals(2, f.remote.awaitCalls)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures.size)
        gates[1].complete(Unit)
        runCurrent()
        advanceUntilIdle()

        assertEquals(2, f.remote.submissions.size)
        assertEquals("Follow up", f.remote.submissions[1].text)
        assertEquals("ses_1", f.remote.submissions[1].sessionId)
        assertNotEquals(f.remote.submissions[0].promptId, f.remote.submissions[1].promptId)
        assertEquals("queued follow-up must not open the microphone", 1, f.input.captures.size)
        assertTrue(
            f.state.transcript.containsAll(
                listOf(Line(true, "Start"), Line(false, "First reply."), Line(true, "Follow up"))
            )
        )
        assertTrue(f.state.active)
        assertFalse(f.state.audioPaused)

        f.output.autoSpeak = true
        f.remote.lastTurn.send(TurnUpdate.Finished("Second reply."))
        advanceUntilIdle()
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, f.state.phase)

        conversation.end()
        completeRest(f)
    }

    @Test
    fun staleReadinessCallbackCannotSetRequestOrPostAcrossPauseAndResume() = fixtureTest { f ->
        f.output.autoSpeak = false
        val gates = List(2) { CompletableDeferred<Unit>() }
        val callbacks = mutableListOf<(Request?) -> Unit>()
        f.remote.awaitHook = { _, onWaiting ->
            callbacks += onWaiting
            val index = f.remote.awaitCalls - 1
            onWaiting(null)
            gates[index].await()
        }
        val conversation = f.conversation
        conversation.start(
            "ses_1", "en-US", 1f, hasMic = true,
            streaming = true, naturalInterruption = true,
        )
        advanceUntilIdle()
        val first = submit(f, "Start")
        first.send(TurnUpdate.Preview("Alpha one. Beta two. Gamma"))
        advanceUntilIdle()
        val listener = requireNotNull(f.output.listener)
        listener.onStatus(verifying())
        assertTrue(listener.onRecognized("Follow up", 11L, 22L, 33L))
        runCurrent()
        first.send(TurnUpdate.Finished("First reply."))
        runCurrent()
        advanceUntilIdle()
        assertEquals(1, f.remote.awaitCalls)
        assertEquals(1, f.remote.submissions.size)
        val staleOnWaiting = callbacks.single()

        f.audio.pause()
        runCurrent()
        gates[0].complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(1, f.remote.submissions.size)

        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.awaitCalls)
        assertEquals(1, f.remote.submissions.size)
        assertEquals(1, f.input.captures.size)

        // Deliver the retained callback from the pre-pause readiness check while the new check runs.
        staleOnWaiting(Request("stale_req", "Stale request", "Old detail", RequestKind.PERMISSION))
        runCurrent()
        assertNull("stale onWaiting must not surface a request", f.state.request)
        assertEquals("stale readiness must not POST", 1, f.remote.submissions.size)
        assertFalse(f.state.audioPaused)

        gates[1].complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, f.remote.submissions.size)
        assertEquals("Follow up", f.remote.submissions[1].text)
        assertEquals(1, f.input.captures.size)
        // A late delivery after the new POST is also ignored.
        staleOnWaiting(Request("stale_req_2", "Stale request 2", "Old detail", RequestKind.PERMISSION))
        runCurrent()
        assertNull(f.state.request)
        assertEquals(2, f.remote.submissions.size)

        conversation.end()
        completeRest(f)
    }

    @Test
    fun endWhilePausedDoesNotDoubleReleaseAndLateCallbacksCannotAffectNextCall() = fixtureTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("Fresh reply.")) }
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        val oldLost = f.audio.lostCallback
        val oldPause = f.audio.pauseCallback
        f.audio.pause()
        runCurrent()
        assertEquals(1, f.audio.releaseCalls)
        assertTrue(f.state.audioPaused)

        conversation.end()
        assertEquals(Phase.Ending, f.state.phase)
        assertFalse(f.state.active)
        assertTrue(f.state.transcript.isEmpty())
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.output.closeCalls)

        oldLost?.invoke()
        oldPause?.invoke()
        f.input.completePending("late")
        advanceUntilIdle()
        assertEquals(Phase.Ready, f.state.phase)
        assertEquals(1, f.audio.releaseCalls)

        conversation.start("ses_2", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, f.state.phase)
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(2, f.input.captures.size)

        oldLost?.invoke()
        oldPause?.invoke()
        runCurrent()
        assertEquals(Phase.Listening, f.state.phase)
        assertTrue(f.state.active)
        assertFalse(f.state.audioPaused)
        assertNull(f.state.error)

        conversation.end()
        completeRest(f)
        assertEquals(2, f.audio.releaseCalls)
    }

    @Test
    fun muteRevisionIncrementsOnEveryActualUserOrAutomaticMuteTransitionNotAudioPause() = fixtureTest { f ->
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(0L, f.state.muteRevision)

        conversation.toggleMute()
        runCurrent()
        assertTrue(f.state.muted)
        assertEquals(1L, f.state.muteRevision)

        conversation.toggleMute()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.muted)
        assertEquals(2L, f.state.muteRevision)

        conversation.toggleMute()
        runCurrent()
        assertTrue(f.state.muted)
        assertEquals(3L, f.state.muteRevision)

        // Audio pause/resume alone does not change the mute revision.
        f.audio.pause()
        runCurrent()
        assertTrue(f.state.audioPaused)
        assertEquals(3L, f.state.muteRevision)
        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertTrue(f.state.muted)
        assertEquals(3L, f.state.muteRevision)

        conversation.toggleMute()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.muted)
        assertEquals(4L, f.state.muteRevision)
        assertEquals(3, f.input.captures.size)

        // Three consecutive blanks auto-mute and increment the revision.
        f.input.complete(2, "   ")
        runCurrent()
        advanceUntilIdle()
        assertEquals(4, f.input.captures.size)
        f.input.complete(3, "   ")
        runCurrent()
        advanceUntilIdle()
        assertEquals(5, f.input.captures.size)
        f.input.complete(4, "   ")
        runCurrent()
        val autoMuted = f.state
        assertTrue(autoMuted.muted)
        assertEquals(Phase.Muted, autoMuted.phase)
        assertEquals(Conversation.NO_SPEECH_HINT, autoMuted.error)
        assertEquals(5L, autoMuted.muteRevision)

        f.audio.pause()
        runCurrent()
        assertEquals(5L, f.state.muteRevision)
        conversation.end()
        completeRest(f)
    }

    @Test
    fun hardLossStillFailsClosedWithBaselineError() = fixtureTest { f ->
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        val capture = f.input.captures[0]

        f.audio.loseFocus()
        advanceUntilIdle()
        val error = f.state
        assertEquals(Phase.Error, error.phase)
        assertFalse(error.active)
        assertEquals("Audio focus was lost.", error.error)
        assertTrue(error.transcript.isEmpty())
        assertEquals(1, f.input.stopCalls)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.output.closeCalls)

        capture.onEnd()
        f.input.complete(0, "late after loss")
        advanceUntilIdle()
        assertEquals(Phase.Error, f.state.phase)
        assertEquals(0, f.remote.submissions.size)
        assertEquals(1, f.audio.releaseCalls)

        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("again")) }
        conversation.start("ses_2", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertEquals(Phase.Listening, f.state.phase)
        assertEquals(2, f.audio.acquireCalls)
        conversation.end()
        completeRest(f)
    }

    @Test
    fun unavailableResumeStaysPausedWithSafeErrorAndNeverRetriesAutomatically() = fixtureTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("ok")) }
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        f.audio.pause()
        runCurrent()
        assertEquals(1, f.audio.releaseCalls)
        assertTrue(f.state.audioPaused)

        f.audio.acquireFailure = VoiceFailure("Call audio is unavailable during a phone call. End it and try again.")
        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertTrue(f.state.active)
        assertTrue(f.state.audioPaused)
        assertEquals("Call audio is unavailable during a phone call. End it and try again.", f.state.error)
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(1, f.audio.releaseCalls)
        assertEquals(1, f.input.captures.size)

        advanceTimeBy(10_000)
        advanceUntilIdle()
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(1, f.input.captures.size)

        f.audio.acquireFailure = null
        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertNull(f.state.error)
        assertEquals(3, f.audio.acquireCalls)
        assertEquals(2, f.input.captures.size)
        assertEquals(Phase.Listening, f.state.phase)

        conversation.end()
        completeRest(f)
        assertEquals(2, f.audio.releaseCalls)
    }

    @Test
    fun routeReapplyFailureReleasesReacquiredAudioAndStaysPausedUntilRetry() = fixtureTest { f ->
        f.remote.turnFactory = { flowOf(TurnUpdate.Finished("ok")) }
        val conversation = f.conversation
        conversation.start("ses_1", "en-US", 1f, hasMic = true)
        advanceUntilIdle()
        assertTrue(f.audio.select(2))
        f.audio.pause()
        runCurrent()
        assertEquals(1, f.audio.releaseCalls)

        f.audio.rejectedRoutes += 2
        conversation.resumeAudio()
        runCurrent()
        assertTrue(f.state.active)
        assertTrue(f.state.audioPaused)
        val routeError = requireNotNull(f.state.error)
        assertTrue(routeError.contains("Reconnect"))
        assertTrue(routeError.contains("start a new one"))
        assertEquals(2, f.audio.acquireCalls)
        assertEquals(2, f.audio.releaseCalls)
        assertEquals(1, f.input.captures.size)
        assertNull(f.audio.selected.value)

        f.audio.rejectedRoutes -= 2
        conversation.resumeAudio()
        runCurrent()
        advanceUntilIdle()
        assertFalse(f.state.audioPaused)
        assertNull(f.state.error)
        assertEquals(3, f.audio.acquireCalls)
        assertEquals(2, f.audio.selected.value)
        assertEquals(2, f.input.captures.size)

        conversation.end()
        completeRest(f)
        assertEquals(3, f.audio.releaseCalls)
    }
}
