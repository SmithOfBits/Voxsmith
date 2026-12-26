package com.smithofbits.voxsmith.integration

import com.smithofbits.voxsmith.core.*
import com.smithofbits.voxsmith.network.OpenCodeClient
import com.smithofbits.voxsmith.speech.prepareSpeech as prepareSpeechText
import com.smithofbits.voxsmith.speech.speechChunks
import com.smithofbits.voxsmith.voice.SpeechBlockChunker
import com.smithofbits.voxsmith.voice.SpeechChunk
import com.smithofbits.voxsmith.voice.SpeechQueue
import com.smithofbits.voxsmith.voice.VoicePolicy
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.*
import java.net.*
import java.net.http.*
import java.nio.charset.StandardCharsets
import java.nio.file.*
import java.security.SecureRandom
import java.time.Duration
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

private const val USERNAME = "opencode"
private const val PROVIDER_ID = "voxlab"
private const val MODEL_ID = "mock"
private const val MOCK_MODEL_ID = "mock-model"
private const val MOCK_REPLY = "Vox lab mock reply: loopback only."
private const val SYNTHETIC_TITLE = "Voxsmith integration synthetic session"
private const val UTTERANCE_ONE = "synthetic utterance one"
private const val UTTERANCE_TWO = "synthetic utterance two"
private const val LANGUAGE = "en-US"
private const val RATE = 1f
private const val TEST_TIMEOUT_MS = 90_000L
private const val STARTUP_TIMEOUT_MS = 30_000L
private const val STEP_TIMEOUT_MS = 20_000L
private const val LONG_UTTERANCE = "synthetic long reply utterance"
private const val BARGE_IN_UTTERANCE = "synthetic barge-in follow-up"
private const val LONG_FRAME_COUNT = 11
private const val LONG_FRAME_INTERVAL_MS = 180L
private const val SIMULATED_SYNTH_MS = 25L
private const val SIMULATED_PLAY_MS = 80L
private const val TOOL_INTRO = "Interim synthetic sentence."
private const val TOOL_FIXTURE_CONTENT = "VOXSMITH_SYNTHETIC_TOOL_DATA_ONLY"

class ConversationOpenCodeIntegrationTest {
    @Test
    fun conversationCompletesTwoTurnsAgainstIsolatedOpenCode(): Unit {
        assumeTrue("Set VOXSMITH_INTEGRATION=1.", System.getenv("VOXSMITH_INTEGRATION") == "1")
        val opencode = resolveOnPath("opencode") ?: throw AssertionError("OpenCode 2.6.7 must be on PATH.")
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                LoopbackModelServer().use { model ->
                    IsolatedOpenCode(opencode, model.v1BaseUrl).use { server ->
                        server.start()
                        val sessionId = "ses_voxsmith_it_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                        server.createSyntheticSession(sessionId, SYNTHETIC_TITLE)
                        val client = OpenCodeClient.loopback(server.origin, USERNAME, server.password)
                        assertEquals("2.6.7", client.test())
                        val selected = client.sessions().items.firstOrNull { it.id == sessionId }
                            ?: throw AssertionError("Synthetic session missing from session list.")
                        assertEquals(SYNTHETIC_TITLE, selected.title)
                        assertEquals(server.cwd.toRealPath().toString(), selected.directory)

                        var waitingNotified = false
                        withTimeout(5_000) {
                            client.awaitInterruptionReady(sessionId) { waitingNotified = true }
                        }
                        assertFalse("Idle session must not report waiting.", waitingNotified)

                        val input = FakeInput(listOf(UTTERANCE_ONE, UTTERANCE_TWO))
                        val output = FakeOutput()
                        val audio = FakeAudio()
                        val scope = CoroutineScope(coroutineContext + SupervisorJob())
                        val conversation = Conversation(scope, client, input, output, audio) { prepareSpeechText(it) }
                        try {
                            conversation.start(sessionId, LANGUAGE, RATE, hasMic = true)
                            conversation.state.await(STEP_TIMEOUT_MS, "two replies and listening resume") { s ->
                                s.active && s.error == null && s.phase == Phase.Listening &&
                                    output.spoken.size == 2 && input.listens == 3
                            }
                            assertEquals(
                                listOf(
                                    Line(true, UTTERANCE_ONE), Line(false, MOCK_REPLY),
                                    Line(true, UTTERANCE_TWO), Line(false, MOCK_REPLY),
                                ),
                                conversation.state.value.transcript,
                            )
                            val prepared = prepareSpeechText(MOCK_REPLY)
                            assertTrue(prepared.isNotBlank())
                            assertEquals(listOf(prepared, prepared), output.spoken)
                            assertEquals(LANGUAGE to RATE, output.prepared)

                            val messages = server.messages(sessionId)
                            assertEquals(
                                listOf("user", "assistant", "idle", "user", "assistant", "idle"),
                                messages.map { it.type },
                            )
                            val users = messages.filter { it.type == "user" }
                            assertEquals(listOf(UTTERANCE_ONE, UTTERANCE_TWO), users.map { it.text })
                            assertTrue(users.all { it.id.startsWith("msg_") })
                            assertEquals(listOf(MOCK_REPLY, MOCK_REPLY), messages.filter { it.type == "assistant" }.map { it.text })
                            assertTrue(messages.filter { it.type == "idle" }.all { it.outcome == "succeeded" })

                            assertTrue(audio.acquired && !audio.released)
                            conversation.end()
                            conversation.state.await(5_000L, "conversation cleanup") { !it.active && it.phase == Phase.Ready }
                            assertTrue(output.closed && audio.released)
                        } finally {
                            conversation.end()
                            scope.cancel()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun streamingToggleAndToolControlAgainstIsolatedOpenCode(): Unit {
        assumeTrue("Set VOXSMITH_INTEGRATION=1.", System.getenv("VOXSMITH_INTEGRATION") == "1")
        val opencode = resolveOnPath("opencode") ?: throw AssertionError("OpenCode 2.6.7 must be on PATH.")
        val reply = syntheticLongReply()
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                LoopbackModelServer(longReply = reply).use { model ->
                    IsolatedOpenCode(opencode, model.v1BaseUrl).use { server ->
                        server.start()
                        val client = OpenCodeClient.loopback(server.origin, USERNAME, server.password)
                        assertEquals("2.6.7", client.test())

                        runTimedCase(this, client, server, model, reply, streaming = false, denyTools = true, toolStep = false)
                        runTimedCase(this, client, server, model, reply, streaming = true, denyTools = true, toolStep = false)
                        runTimedCase(this, client, server, model, reply, streaming = false, denyTools = false, toolStep = true)
                        runTimedCase(this, client, server, model, reply, streaming = true, denyTools = false, toolStep = true)
                        runTimedCase(this, client, server, model, reply, streaming = true, denyTools = false, toolStep = false)
                    }
                }
            }
        }
    }

    @Test
    fun streamingBargeInQueuesInterruptionUntilIdleAgainstIsolatedOpenCode(): Unit {
        assumeTrue("Set VOXSMITH_INTEGRATION=1.", System.getenv("VOXSMITH_INTEGRATION") == "1")
        val opencode = resolveOnPath("opencode") ?: throw AssertionError("OpenCode 2.6.7 must be on PATH.")
        val reply = syntheticLongReply()
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                LoopbackModelServer(longReply = reply).use { model ->
                    IsolatedOpenCode(opencode, model.v1BaseUrl).use { server ->
                        server.start()
                        val client = OpenCodeClient.loopback(server.origin, USERNAME, server.password)
                        assertEquals("2.6.7", client.test())
                        val sessionId = "ses_voxsmith_barge_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                        server.createSyntheticSession(sessionId, SYNTHETIC_TITLE, denyTools = true)
                        model.resetCase()
                        val input = FakeInput(listOf(LONG_UTTERANCE))
                        val output = SimulatedSpeechOutput(SIMULATED_SYNTH_MS, SIMULATED_PLAY_MS, BARGE_IN_UTTERANCE)
                        val audio = FakeAudio()
                        val scope = CoroutineScope(coroutineContext + SupervisorJob())
                        val conversation = Conversation(scope, client, input, output, audio) { prepareSpeechText(it) }
                        try {
                            conversation.start(
                                sessionId, LANGUAGE, RATE, hasMic = true,
                                streaming = true, naturalInterruption = true,
                            )
                            conversation.state.await(STEP_TIMEOUT_MS, "synthetic barge-in accepted") { s ->
                                s.active && s.interruption.count == 1
                            }
                            assertTrue("Interruption must trigger on FIRST_PLAY.", output.firstPlayNanos.get() > 0L)
                            assertTrue("First playback must cancel immediately.", output.played.isEmpty())
                            val midMessages = server.messages(sessionId)
                            assertEquals(1, midMessages.count { it.type == "user" })
                            assertTrue("No queued prompt may submit before the prior idle.", midMessages.none { it.type == "idle" })

                            conversation.state.await(STEP_TIMEOUT_MS, "queued barge-in second response and resume") { s ->
                                s.active && s.error == null && s.phase == Phase.Listening &&
                                    s.interruption.count == 1 &&
                                    input.listens == 2 && output.completedTurns == 1 &&
                                    s.transcript.size == 4
                            }
                            val messages = server.messages(sessionId)
                            assertEquals(
                                listOf("user", "assistant", "idle", "user", "assistant", "idle"),
                                messages.map { it.type },
                            )
                            val users = messages.filter { it.type == "user" }
                            assertEquals(listOf(LONG_UTTERANCE, BARGE_IN_UTTERANCE), users.map { it.text })
                            assertTrue(users.all { it.id.startsWith("msg_") })
                            assertEquals(2, users.map { it.id }.toSet().size)
                            assertEquals(listOf(reply, reply), messages.filter { it.type == "assistant" }.map { it.text })
                            assertEquals(
                                listOf("succeeded", "succeeded"),
                                messages.filter { it.type == "idle" }.map { it.outcome },
                            )
                            assertEquals(2, model.requests.size)
                            val firstProviderComplete = model.requests.first().completeNanos.get()
                            assertTrue(
                                "FIRST_PLAY must precede provider completion/FINAL.",
                                firstProviderComplete > 0L && output.firstPlayNanos.get() < firstProviderComplete,
                            )
                            assertEquals(listOf(true, false), output.interruptionResults.toList())
                            assertEquals(
                                listOf(InterruptionStage.MONITORING, InterruptionStage.VERIFYING),
                                output.interruptionStages.toList(),
                            )
                            val prepared = prepareSpeechText(reply)
                            assertEquals(prepared, output.played.joinToString(""))
                            assertEquals(
                                listOf(
                                    Line(true, LONG_UTTERANCE), Line(false, reply),
                                    Line(true, BARGE_IN_UTTERANCE), Line(false, reply),
                                ),
                                conversation.state.value.transcript,
                            )
                            assertTrue(audio.acquired && !audio.released)
                            conversation.end()
                            conversation.state.await(5_000L, "conversation cleanup") { !it.active && it.phase == Phase.Ready }
                            assertTrue(output.closed && audio.released)
                        } finally {
                            conversation.end()
                            scope.cancel()
                        }
                    }
                }
            }
        }
    }
}

private suspend fun runTimedCase(
    parentScope: CoroutineScope,
    client: OpenCodeClient,
    server: IsolatedOpenCode,
    model: LoopbackModelServer,
    reply: String,
    streaming: Boolean,
    denyTools: Boolean,
    toolStep: Boolean,
) {
    val sessionId = "ses_voxsmith_cmp_${UUID.randomUUID().toString().replace("-", "").take(16)}"
    server.createSyntheticSession(sessionId, SYNTHETIC_TITLE, denyTools)
    val toolFixturePath = if (toolStep) {
        val fixture = server.cwd.resolve("voxsmith-synthetic-tool-fixture.txt")
        check(fixture.startsWith(server.cwd)) { "Tool fixture must stay inside the isolated working directory." }
        Files.writeString(fixture, "$TOOL_FIXTURE_CONTENT\n", StandardCharsets.UTF_8)
        fixture.toRealPath().toString()
    } else {
        ""
    }
    model.resetCase(tool = toolStep, fixturePath = toolFixturePath)
    val input = FakeInput(listOf(LONG_UTTERANCE))
    val output = SimulatedSpeechOutput(SIMULATED_SYNTH_MS, SIMULATED_PLAY_MS)
    val audio = FakeAudio()
    val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob())
    val conversation = Conversation(scope, client, input, output, audio) { prepareSpeechText(it) }
    try {
        conversation.start(sessionId, LANGUAGE, RATE, hasMic = true, streaming = streaming)
        conversation.state.await(STEP_TIMEOUT_MS, "timed reply playback and listening resume") { s ->
            s.active && s.error == null && s.phase == Phase.Listening &&
                input.listens == 2 && output.completedTurns == 1 &&
                conversation.lastTiming?.get(TurnTiming.Point.RESUME) != null
        }
        val timing = conversation.lastTiming ?: throw AssertionError("Missing turn timing.")
        val provider = validateProviderRequests(model, toolStep, denyTools)
        assertTrue("Model fixture request errors: ${model.requestErrors}", model.requestErrors.isEmpty())
        printTiming(timing, provider, output.maxLiveChunks, output.playGapMs)

        val prepared = prepareSpeechText(reply)
        assertTrue("Prepared reply was unexpectedly short.", prepared.length > 1500)
        val expectedChunks = speechChunks(prepared, VoicePolicy.MAX_SPEECH_CHUNK_CHARS).toList()
        assertTrue("Expected multiple speech chunks.", expectedChunks.size >= 3)
        if (!streaming) assertEquals(expectedChunks, output.played)
        assertTrue(
            "Played chunks must be nonblank and within the speech chunk limit.",
            output.played.isNotEmpty() && output.played.all {
                it.isNotBlank() && it.length <= VoicePolicy.MAX_SPEECH_CHUNK_CHARS
            },
        )
        assertEquals(prepared, output.played.joinToString(""))
        assertEquals(
            listOf(Line(true, LONG_UTTERANCE), Line(false, reply)),
            conversation.state.value.transcript,
        )
        assertTrue("Queue depth must remain at most two.", output.maxLiveChunks in 1..2)

        val messages = server.messages(sessionId)
        if (toolStep) {
            assertEquals(listOf("user", "assistant", "assistant", "idle"), messages.map { it.type })
            assertEquals(LONG_UTTERANCE, messages[0].text)
            assertEquals("tool-calls", messages[1].finish)
            assertTrue(messages[1].partTypes.contains("tool"))
            assertEquals(TOOL_INTRO, messages[1].text)
            assertEquals("stop", messages[2].finish)
            assertEquals(reply, messages[2].text)
            assertFalse(messages[2].partTypes.contains("tool"))
            assertEquals("succeeded", messages[3].outcome)
            assertFalse(prepared.contains(TOOL_INTRO))
            assertFalse(prepared.contains(TOOL_FIXTURE_CONTENT))
            assertFalse(output.played.joinToString("").contains(TOOL_FIXTURE_CONTENT))
        } else {
            assertEquals(listOf("user", "assistant", "idle"), messages.map { it.type })
            assertEquals(LONG_UTTERANCE, messages[0].text)
            assertEquals("stop", messages[1].finish)
            assertEquals(reply, messages[1].text)
            assertEquals("succeeded", messages[2].outcome)
        }

        val firstPlay = timing.nanos(TurnTiming.Point.FIRST_PLAY)
        val lastPlay = timing.nanos(TurnTiming.Point.LAST_PLAY)
        val resume = timing.nanos(TurnTiming.Point.RESUME)
        val providerFinish = provider.completeNanos.get()
        assertTrue(
            "Provider timing missing.",
            provider.firstTextNanos.get() > 0L && providerFinish > provider.firstTextNanos.get(),
        )
        if (streaming && denyTools) {
            assertTrue("Enabled playback must start before model completion.", firstPlay < providerFinish)
        } else {
            assertTrue("Playback must wait for model completion.", firstPlay >= providerFinish)
            assertTrue(
                "Fallback playback must not queue a segment before the final reply.",
                timing.nanos(TurnTiming.Point.FIRST_SEGMENT) >= timing.nanos(TurnTiming.Point.FINAL),
            )
        }
        assertTrue("Playback must finish before listening resumes.", resume > lastPlay)
        assertTrue("Listening resume must wait for acoustic settle.", resume - lastPlay >= 200_000_000L)
        assertTrue(audio.acquired && !audio.released)

        val diagnostics = conversation.state.value.diagnostics
            ?: throw AssertionError("Missing turn diagnostics.")
        assertEquals(streaming, diagnostics.enabled)
        assertFalse("Completed turn is not a manual stop.", diagnostics.stopped)
        assertTrue("Turn diagnostics must finish after drain.", diagnostics.finished)
        assertTrue("Turn diagnostics must record FINAL settlement.", diagnostics.settled)
        assertNotNull("Missing first text diagnostic.", diagnostics.firstTextMs)
        assertNotNull("Missing first play diagnostic.", diagnostics.firstPlayMs)
        assertNotNull("Missing final diagnostic.", diagnostics.finalMs)
        assertTrue("Diagnostics must count completed audio chunks.", diagnostics.chunksPlayed > 0)
        assertEquals("Diagnostic chunk count must match played chunks.", output.played.size, diagnostics.chunksPlayed)
        if (streaming && denyTools) {
            assertEquals(Eligibility.ELIGIBLE, diagnostics.eligibility)
            assertEquals(PlaybackMode.STREAMING, diagnostics.mode)
            assertNull("Successful streaming must not report a fallback reason.", diagnostics.reason)
            assertTrue("Partial preview text must be recorded.", diagnostics.incrementalText)
            assertFalse("Tool-free turn must not report tool execution.", diagnostics.toolExecution)
            assertTrue("Eligible early playback must precede final.", diagnostics.firstPlayMs!! < diagnostics.finalMs!!)
        } else if (!streaming) {
            assertEquals(Eligibility.NOT_CHECKED, diagnostics.eligibility)
            assertEquals(PlaybackMode.SETTLED, diagnostics.mode)
            assertEquals(PlaybackReason.DISABLED, diagnostics.reason)
            assertEquals("Tool execution evidence must come from history.", toolStep, diagnostics.toolExecution)
            assertTrue("Settled playback must start after final.", diagnostics.firstPlayMs!! >= diagnostics.finalMs!!)
        } else if (toolStep) {
            assertEquals(Eligibility.INELIGIBLE, diagnostics.eligibility)
            assertEquals(PlaybackMode.SETTLED, diagnostics.mode)
            assertEquals(PlaybackReason.TOOLS_AVAILABLE, diagnostics.reason)
            assertTrue("Tool execution evidence must come from history.", diagnostics.toolExecution)
            assertTrue("Settled playback must start after final.", diagnostics.firstPlayMs!! >= diagnostics.finalMs!!)
        } else {
            assertEquals(Eligibility.INELIGIBLE, diagnostics.eligibility)
            assertEquals(PlaybackMode.SETTLED, diagnostics.mode)
            assertEquals(PlaybackReason.TOOLS_AVAILABLE, diagnostics.reason)
            assertFalse("Tool availability alone is not execution evidence.", diagnostics.toolExecution)
            assertTrue("Settled playback must start after final.", diagnostics.firstPlayMs!! >= diagnostics.finalMs!!)
        }

        conversation.end()
        conversation.state.await(5_000L, "conversation cleanup") { !it.active && it.phase == Phase.Ready }
        assertTrue(output.closed && audio.released)
    } finally {
        conversation.end()
        scope.cancel()
    }
}

private fun validateProviderRequests(
    model: LoopbackModelServer,
    toolStep: Boolean,
    denyTools: Boolean,
): ProviderRecord {
    val requests = model.requests
    if (toolStep) {
        assertEquals("Expected tool-call and final provider requests.", 2, requests.size)
        val first = requests[0]
        val second = requests[1]
        assertTrue("Tool-enabled provider request must include tools.", first.toolCount > 0 && second.toolCount > 0)
        assertFalse("First tool request must not include a tool result.", first.hasToolRole)
        assertFalse("First tool request must not include fixture tool output.", first.toolFixtureReturned)
        assertTrue("Second tool request must include a tool result.", second.hasToolRole)
        assertTrue("Second tool request must include fixture tool output.", second.toolFixtureReturned)
        assertEquals("tool", second.lastRole)
        return second
    }
    assertEquals("Expected a single provider request.", 1, requests.size)
    val only = requests[0]
    if (denyTools) assertEquals("Denied session must expose zero tools.", 0, only.toolCount)
    else assertTrue("Tool-capable session must expose tools.", only.toolCount > 0)
    assertFalse("Non-tool step must not include a tool result.", only.hasToolRole)
    assertFalse("Non-tool step must not include fixture tool output.", only.toolFixtureReturned)
    return only
}

private fun syntheticLongReply(): String {
    val reply = (1..22).joinToString(" ") {
        "Synthetic sentence $it confirms the complete spoken reply remains ordered without truncation."
    }
    check(reply.length in 1900..2100) { "Unexpected long reply length: ${reply.length}" }
    return reply
}

private fun TurnTiming.nanos(point: TurnTiming.Point): Long {
    @Suppress("USELESS_ELVIS")
    return this[point] ?: throw AssertionError("Missing timing point: ${point.name}")
}

private fun printTiming(timing: TurnTiming, provider: ProviderRecord, maxDepth: Int, playGapMs: Long) {
    val origin = timing.nanos(TurnTiming.Point.END_SPEECH)
    val events = listOf(
        origin,
        timing.nanos(TurnTiming.Point.RESULT),
        timing.nanos(TurnTiming.Point.SUBMIT),
        provider.firstTextNanos.get(),
        timing.nanos(TurnTiming.Point.FIRST_TEXT),
        timing.nanos(TurnTiming.Point.FIRST_SEGMENT),
        timing.nanos(TurnTiming.Point.FIRST_SYNTH),
        timing.nanos(TurnTiming.Point.FIRST_AUDIO),
        timing.nanos(TurnTiming.Point.FIRST_PLAY),
        provider.completeNanos.get(),
        timing.nanos(TurnTiming.Point.FINAL),
        timing.nanos(TurnTiming.Point.LAST_PLAY),
        timing.nanos(TurnTiming.Point.RESUME),
    )
    val offsets = events.map { (it - origin) / 1_000_000L }
    val firstPlay = timing.nanos(TurnTiming.Point.FIRST_PLAY)
    val lastPlay = timing.nanos(TurnTiming.Point.LAST_PLAY)
    val playbackMs = (lastPlay - firstPlay) / 1_000_000L
    val startGapMs = (firstPlay - provider.completeNanos.get()) / 1_000_000L
    // Fixed numeric columns: 13 offsets from user speech end (endSpeech, result, submit,
    // provider first, client first text, first segment, first synth, first audio, first play,
    // provider complete, client final, last play, resume), total playback ms, first-play gap
    // vs provider completion ms (negative = early), max live speech chunks, sum of play gaps ms.
    println((offsets + listOf(playbackMs, startGapMs, maxDepth.toLong(), playGapMs)).joinToString(" "))
}

private class SimulatedSpeechOutput(
    private val synthDelayMs: Long,
    private val playDelayMs: Long,
    private val interruptionText: String? = null,
) : VoiceOutput {
    val played = mutableListOf<String>()
    var closed = false
    var completedTurns = 0
    private var liveChunks = 0
    var maxLiveChunks = 0
    private var nextChunkIndex = 0
    private var activeTiming: TurnTiming? = null
    private var previousPlayCompleteNanos: Long? = null
    var playGapNanos = 0L
        private set
    val playGapMs: Long get() = playGapNanos / 1_000_000L
    private var interruptionListener: InterruptionListener? = null
    private var interruptionSent = false
    val interruptionStages = CopyOnWriteArrayList<InterruptionStage>()
    val interruptionResults = CopyOnWriteArrayList<Boolean>()
    val firstPlayNanos = AtomicLong(0L)
    private val queue = SpeechQueue(::createChunk)

    private fun createChunk(text: String): SpeechChunk {
        val index = nextChunkIndex++
        val timing = activeTiming
        liveChunks++
        if (liveChunks > maxLiveChunks) maxLiveChunks = liveChunks
        return object : SpeechChunk {
            private var released = false
            override suspend fun synthesize() {
                if (index == 0) timing?.mark(TurnTiming.Point.FIRST_SYNTH)
                delay(synthDelayMs)
                if (index == 0) timing?.mark(TurnTiming.Point.FIRST_AUDIO)
            }

            override suspend fun play() {
                val started = System.nanoTime()
                if (index == 0) timing?.mark(TurnTiming.Point.FIRST_PLAY)
                if (interruptionText != null && !interruptionSent && index == 0) {
                    interruptionListener?.let { listener ->
                        interruptionSent = true
                        firstPlayNanos.compareAndSet(0L, started)
                        interruptionStages.add(InterruptionStage.MONITORING)
                        interruptionStages.add(InterruptionStage.VERIFYING)
                        listener.onStatus(InterruptionStatus(InterruptionStage.MONITORING))
                        listener.onStatus(InterruptionStatus(InterruptionStage.VERIFYING))
                        val accepted = listener.onRecognized(interruptionText, 12L, 8L, 15L)
                        interruptionResults.add(accepted)
                        interruptionResults.add(listener.onRecognized(interruptionText, 12L, 8L, 15L))
                    }
                }
                previousPlayCompleteNanos?.let { previous ->
                    val gap = started - previous
                    if (gap > 0L) playGapNanos += gap
                }
                delay(playDelayMs)
                played += text
                val completed = System.nanoTime()
                timing?.mark(TurnTiming.Point.LAST_PLAY)
                previousPlayCompleteNanos = completed
            }

            override fun release() {
                if (!released) {
                    released = true
                    liveChunks--
                }
            }
        }
    }

    override suspend fun prepare(language: String, rate: Float) = Unit

    override suspend fun speak(text: String) {
        if (text.isBlank()) return
        val chunks = speechChunks(text, VoicePolicy.MAX_SPEECH_CHUNK_CHARS).iterator()
        queue.speak(next = { if (chunks.hasNext()) chunks.next() else null })
        completedTurns++
    }

    override suspend fun speakStream(
        timing: TurnTiming,
        onBusy: (Boolean) -> Unit,
        next: suspend () -> String?,
    ) {
        activeTiming = timing
        val chunker = SpeechBlockChunker(VoicePolicy.MAX_SPEECH_CHUNK_CHARS, next)
        try {
            queue.speak(onBusy = onBusy, next = chunker::next)
            completedTurns++
        } finally {
            activeTiming = null
        }
    }

    override fun stop() {
        queue.stop()
    }

    override fun setInterruption(listener: InterruptionListener?) {
        interruptionListener = listener
    }

    override fun close() {
        queue.stop()
        closed = true
    }
}

private suspend fun StateFlow<CallState>.await(timeoutMs: Long, description: String, predicate: (CallState) -> Boolean): CallState =
    withTimeoutOrNull(timeoutMs) {
        first { state ->
            if (state.phase == Phase.Error) throw AssertionError("Conversation failed: ${state.error ?: "unknown error"}")
            predicate(state)
        }
    } ?: throw AssertionError("Timed out waiting for $description.")

private fun resolveOnPath(name: String): Path? =
    System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).asSequence()
        .filter { it.isNotBlank() }.map { Path.of(it, name) }
        .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }?.toAbsolutePath()

private fun newPassword(): String =
    ByteArray(32).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

private fun basicAuth(username: String, password: String): String =
    "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(StandardCharsets.UTF_8))

private class ProviderRecord(
    val toolCount: Int,
    val roles: List<String>,
    val toolFixtureReturned: Boolean,
) {
    val firstTextNanos = AtomicLong(0L)
    val completeNanos = AtomicLong(0L)
    val lastRole: String? get() = roles.lastOrNull()
    val hasToolRole: Boolean get() = roles.any { it == "tool" }
}

private class LoopbackModelServer(private val longReply: String? = null) : Closeable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private val executor = Executors.newFixedThreadPool(2) { Thread(it, "voxsmith-it-mock").apply { isDaemon = true } }
    val v1BaseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"
    val requests: MutableList<ProviderRecord> = CopyOnWriteArrayList()
    val requestErrors: MutableList<String> = CopyOnWriteArrayList()
    @Volatile private var toolScenario = false
    @Volatile private var toolFixturePath = ""

    init {
        server.executor = executor
        server.createContext("/v1/chat/completions") { exchange -> handleCompletion(exchange) }
        server.start()
    }

    fun resetCase(tool: Boolean = false, fixturePath: String = "") {
        requests.clear()
        toolScenario = tool
        toolFixturePath = fixturePath
    }

    private fun handleCompletion(exchange: HttpExchange) {
        try {
            val body = exchange.requestBody.use { it.readBytes() }
            val requested = try {
                Json.parseToJsonElement(String(body, StandardCharsets.UTF_8)).jsonObject
            } catch (_: Exception) {
                rejectRequest(exchange, "Malformed provider request body")
                return
            }
            val tools: List<JsonElement> = when (val value = requested["tools"]) {
                null -> emptyList()
                is JsonArray -> value
                else -> {
                    rejectRequest(exchange, "Provider request tools was not an array")
                    return
                }
            }
            val messages = (requested["messages"] as? JsonArray).orEmpty()
            val roles = messages.mapNotNull { message ->
                (message as? JsonObject)?.optString("role")
            }
            val toolFixtureReturned = messages.any { element ->
                val message = element as? JsonObject ?: return@any false
                message.optString("role") == "tool" && requestMessageText(message).contains(TOOL_FIXTURE_CONTENT)
            }
            val record = ProviderRecord(tools.size, roles, toolFixtureReturned)
            requests += record
            val toolFirstStep = toolScenario && roles.none { it == "tool" }
            val useLongReply = longReply != null && !toolFirstStep
            val reply = longReply ?: MOCK_REPLY
            val frames = when {
                toolFirstStep -> listOf(TOOL_INTRO)
                useLongReply -> (0 until LONG_FRAME_COUNT).map { index ->
                    reply.substring(reply.length * index / LONG_FRAME_COUNT, reply.length * (index + 1) / LONG_FRAME_COUNT)
                }
                else -> MOCK_REPLY.split(" ").mapIndexed { i, word -> if (i == 0) word else " $word" }
            }
            val intervalMs = if (useLongReply) LONG_FRAME_INTERVAL_MS else 0L
            val id = "chatcmpl-${UUID.randomUUID()}"
            val created = System.currentTimeMillis() / 1000L
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            fun send(payload: String) {
                out.write("data: $payload\n\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            fun event(delta: String, finish: String = "null") = send(
                """{"id":"$id","object":"chat.completion.chunk","created":$created,"model":"$MOCK_MODEL_ID","choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]}""",
            )
            event("""{"role":"assistant","content":""}""")
            val startNanos = System.nanoTime()
            frames.forEachIndexed { index, frame ->
                if (intervalMs > 0 && index > 0) {
                    sleepUntil(startNanos + TimeUnit.MILLISECONDS.toNanos(index * intervalMs))
                }
                event("""{"content":${JsonPrimitive(frame)}}""")
                if (useLongReply && index == 0) record.firstTextNanos.compareAndSet(0L, System.nanoTime())
            }
            if (toolFirstStep) {
                val args = buildJsonObject { put(readArgumentKey(tools), toolFixturePath) }.toString()
                val callId = "call_${UUID.randomUUID().toString().replace("-", "").take(8)}"
                event("""{"tool_calls":[{"index":0,"id":"$callId","type":"function","function":{"name":"read","arguments":${JsonPrimitive(args)}}}]}""")
                event("{}", "\"tool_calls\"")
            } else {
                event("{}", "\"stop\"")
            }
            val completionTokens = if (useLongReply) reply.length else frames.size
            send("""{"id":"$id","object":"chat.completion.chunk","created":$created,"model":"$MOCK_MODEL_ID","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":$completionTokens,"total_tokens":${10 + completionTokens}}}""")
            send("[DONE]")
            if (useLongReply) record.completeNanos.set(System.nanoTime())
        } catch (_: IOException) {
        } finally {
            exchange.close()
        }
    }

    private fun requestMessageText(message: JsonObject): String =
        when (val content = message["content"]) {
            is JsonPrimitive -> if (content.isString) content.content else ""
            is JsonArray -> content.joinToString("") { part ->
                when (part) {
                    is JsonPrimitive -> if (part.isString) part.content else ""
                    is JsonObject -> part.optString("text").orEmpty()
                    else -> ""
                }
            }
            else -> ""
        }

    private fun readArgumentKey(tools: List<JsonElement>): String {
        val candidates = listOf("filePath", "path", "file", "file_path", "filename")
        for (element in tools) {
            val tool = element as? JsonObject ?: continue
            val function = tool["function"] as? JsonObject ?: tool
            if (function.optString("name") != "read") continue
            val properties = ((function["parameters"] as? JsonObject)?.get("properties")) as? JsonObject
            candidates.firstOrNull { properties?.containsKey(it) == true }?.let { return it }
        }
        return "path"
    }

    private fun rejectRequest(exchange: HttpExchange, message: String) {
        requestErrors += message
        exchange.sendResponseHeaders(400, -1)
    }

    private fun sleepUntil(deadlineNanos: Long) {
        while (true) {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0) return
            Thread.sleep(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
        }
    }

    override fun close() {
        try { server.stop(0) } finally { executor.shutdownNow() }
    }
}

private data class WireMessage(
    val id: String,
    val type: String,
    val text: String?,
    val outcome: String?,
    val finish: String? = null,
    val partTypes: List<String> = emptyList(),
)

private class IsolatedOpenCode(
    private val executable: Path,
    private val modelBaseUrl: String,
) : Closeable {
    private val root: Path = Files.createTempDirectory("voxsmith-opencode-it-")
    val cwd: Path = root.resolve("cwd")
    val password: String = newPassword()
    private val authorization = basicAuth(USERNAME, password)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private var process: Process? = null
    private var port = 0
    val origin: String get() = "http://127.0.0.1:$port"

    fun start() {
        listOf(root.resolve("home"), root.resolve("xdg/config/opencode"), root.resolve("xdg/data"),
            root.resolve("xdg/state"), root.resolve("xdg/cache"), root.resolve("run"), root.resolve("tmp"), cwd)
            .forEach { Files.createDirectories(it) }
        port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val config = """
            {"update":"disable","snapshots":false,"model":"$PROVIDER_ID/$MODEL_ID","plugins":["-opencode.provider.*"],
             "providers":{"$PROVIDER_ID":{"name":"Voxsmith Integration Loopback Model","package":"@opencode/ai/providers/openai-compatible",
             "settings":{"baseURL":${JsonPrimitive(modelBaseUrl)}},"models":{"$MODEL_ID":{"modelID":"$MOCK_MODEL_ID","name":"Voxsmith IT Mock",
             "capabilities":{"tools":true,"input":["text"],"output":["text"]},"limit":{"context":32768,"output":8192}}}}}}
        """.trimIndent()
        Files.writeString(root.resolve("xdg/config/opencode/opencode.json"), config, StandardCharsets.UTF_8)
        val env = mapOf(
            "HOME" to root.resolve("home").toString(), "XDG_CONFIG_HOME" to root.resolve("xdg/config").toString(),
            "XDG_DATA_HOME" to root.resolve("xdg/data").toString(), "XDG_STATE_HOME" to root.resolve("xdg/state").toString(),
            "XDG_CACHE_HOME" to root.resolve("xdg/cache").toString(), "XDG_RUNTIME_DIR" to root.resolve("run").toString(),
            "TMPDIR" to root.resolve("tmp").toString(), "PATH" to "/usr/local/bin:/usr/bin:/bin", "NO_COLOR" to "1",
            "OPENCODE_DISABLE_AUTOUPDATE" to "1", "OPENCODE_DISABLE_MODELS_FETCH" to "1",
            "OPENCODE_DISABLE_FREE_MODELS" to "1", "OPENCODE_DISABLE_CHANNEL_DB" to "1",
            "OPENCODE_DB" to root.resolve("opencode.db").toString(), "OPENCODE_SERVER_PASSWORD" to password,
            "HTTP_PROXY" to "http://127.0.0.1:9", "HTTPS_PROXY" to "http://127.0.0.1:9",
            "NO_PROXY" to "127.0.0.1,localhost,::1",
        )
        val builder = ProcessBuilder(executable.toString(), "serve", "--hostname", "127.0.0.1", "--port", port.toString())
            .directory(cwd.toFile()).redirectErrorStream(true)
            .redirectOutput(root.resolve("opencode.log").toFile())
        builder.environment().apply { clear(); putAll(env) }
        process = builder.start()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTUP_TIMEOUT_MS)
        while (System.nanoTime() < deadline) {
            val running = process ?: error("OpenCode was not started.")
            check(running.isAlive) { "OpenCode exited during startup (${running.exitValue()})." }
            val ready = try {
                getJson("/api/model").let { it.statusCode() == 200 && "\"providerID\":\"$PROVIDER_ID\"" in it.body() && "\"id\":\"$MODEL_ID\"" in it.body() }
            } catch (_: IOException) { false }
            if (ready) return
            Thread.sleep(100)
        }
        throw AssertionError("OpenCode did not become ready.")
    }

    fun createSyntheticSession(id: String, title: String, denyTools: Boolean = false) {
        val permissions = if (denyTools) ""","permissions":[{"action":"*","resource":"*","effect":"deny"}]""" else ""
        val body = """{"id":${JsonPrimitive(id)},"title":${JsonPrimitive(title)},"location":{"directory":${JsonPrimitive(cwd.toRealPath().toString())}}$permissions}"""
        val request = HttpRequest.newBuilder(URI.create("$origin/api/session"))
            .header("Authorization", authorization).header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        check(response.statusCode() == 200) { "Session setup failed (HTTP ${response.statusCode()})." }
        check(Json.parseToJsonElement(response.body()).jsonObject["data"]?.jsonObject?.optString("id") == id) {
            "Session setup returned an unexpected id."
        }
    }

    fun messages(sessionId: String): List<WireMessage> {
        val response = getJson("/api/session/$sessionId/message?order=asc")
        check(response.statusCode() == 200) { "Message history failed (HTTP ${response.statusCode()})." }
        val data = Json.parseToJsonElement(response.body()).jsonObject["data"]?.jsonArray
            ?: throw AssertionError("Message history response was missing data.")
        return data.map { element ->
            val message = element.jsonObject
            val type = message.optString("type") ?: throw AssertionError("Message missing type.")
            val id = message.optString("id") ?: throw AssertionError("Message missing id.")
            val parts = (message["content"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            val text = when (type) {
                "user" -> message.optString("text")
                "assistant" -> parts.filter { it.optString("type") == "text" }
                    .mapNotNull { it.optString("text") }.joinToString("\n")
                else -> null
            }
            val finish = if (type == "assistant") message.optString("finish") else null
            val partTypes = if (type == "assistant") parts.mapNotNull { it.optString("type") } else emptyList()
            WireMessage(id, type, text, if (type == "idle") message.optString("outcome") else null, finish, partTypes)
        }
    }

    private fun getJson(path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create(origin + path))
            .header("Authorization", authorization).header("Accept", "application/json")
            .timeout(Duration.ofSeconds(3)).GET().build(),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
    )

    override fun close() {
        val running = process
        process = null
        try {
            if (running != null) {
                running.destroy()
                if (!running.waitFor(5, TimeUnit.SECONDS)) { running.destroyForcibly(); running.waitFor(5, TimeUnit.SECONDS) }
            }
        } finally {
            val paths = Files.walk(root)
            try { paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } } finally { paths.close() }
        }
    }
}

private fun JsonObject.optString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private class FakeInput(private val utterances: List<String>) : VoiceInput {
    var listens = 0
    override suspend fun listen(language: String, onEnd: () -> Unit): String =
        if (listens++ < utterances.size) { onEnd(); utterances[listens - 1] } else awaitCancellation()
    override fun stop() = Unit
}

private class FakeOutput : VoiceOutput {
    var prepared: Pair<String, Float>? = null
    val spoken = mutableListOf<String>()
    var closed = false
    override suspend fun prepare(language: String, rate: Float) { prepared = language to rate }
    override suspend fun speak(text: String) { spoken += text }
    override fun stop() = Unit
    override fun close() { closed = true }
}

private class FakeAudio : CallAudio {
    var acquired = false; var released = false
    override val routes: StateFlow<List<Route>> = MutableStateFlow(listOf(Route(1, "Loopback")))
    override val selected: StateFlow<Int?> = MutableStateFlow<Int?>(null)
    override fun acquire(onLost: () -> Unit) { acquired = true }
    override fun select(id: Int?): Boolean = true
    override fun release() { released = true }
}
