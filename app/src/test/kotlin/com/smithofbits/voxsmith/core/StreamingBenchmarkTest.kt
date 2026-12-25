package com.smithofbits.voxsmith.core

import com.smithofbits.voxsmith.speech.prepareSpeech
import com.smithofbits.voxsmith.voice.SpeechBlockChunker
import com.smithofbits.voxsmith.voice.SpeechChunk
import com.smithofbits.voxsmith.voice.SpeechQueue
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PROMPT = "Tell me the details."
private const val PREVIEW_TICK_MS = 350L

private data class Case(
    val name: String,
    val reply: String,
    val previews: Boolean = true,
    val stepChars: Int = 24,
    val stepMs: Long = 60,
    val firstDelayMs: Long = stepMs,
    val pauseBeforeStep: Int = -1,
    val pauseMs: Long = 0,
    val finishMs: Long = 20,
    val noPreviewMs: Long = 3000,
    val synthMsPerChar: Int = 4,
    val playMsPerChar: Int = 10,
    val rate: Float = 1f,
    val overlap: Boolean = false,
    val gap: Boolean = false,
)

private fun prose(target: Int): String = buildString {
    var index = 0
    while (length < target) {
        if (isNotEmpty()) append(' ')
        append("Detail note ${(index++).toString().padStart(2, '0')} says the morning ferry leaves on time and the harbor market opens with fresh bread, calm water, and bright baskets of fruit.")
    }
}

private fun snapshotEnds(length: Int, step: Int): List<Int> {
    require(length > 0 && step > 0)
    return (step until length step step).toList() + length
}

private data class ProviderPlan(val firstTextAt: Long, val finishedAt: Long, val previews: List<Pair<Long, String>>)

// Idealized zero-transport simulation: merge token generation times with 350 ms read ticks
// starting at t=0; a nonempty read becomes an eligible Preview on the next read if changed.
// Finish remains exact at last token + finishMs (no waiting for a tick).
private fun providerPlan(case: Case): ProviderPlan {
    if (!case.previews) return ProviderPlan(case.noPreviewMs, case.noPreviewMs, emptyList())
    val tokens = mutableListOf<Pair<Long, String>>()
    var at = 0L
    snapshotEnds(case.reply.length, case.stepChars).forEachIndexed { step, end ->
        at += when {
            step == 0 -> case.firstDelayMs
            step == case.pauseBeforeStep -> case.pauseMs
            else -> case.stepMs
        }
        tokens += at to case.reply.substring(0, end)
    }
    val finishedAt = tokens.last().first + case.finishMs
    val previews = mutableListOf<Pair<Long, String>>()
    var token = 0
    var current = ""
    var previous = ""
    var exposed = ""
    var tick = 0L
    while (tick < finishedAt) {
        while (token < tokens.size && tokens[token].first <= tick) current = tokens[token++].second
        if (current.isNotBlank()) {
            if (previous.isNotBlank() && previous != exposed) {
                previews += tick to previous
                exposed = previous
            }
            previous = current
        }
        tick += PREVIEW_TICK_MS
    }
    return ProviderPlan(tokens.first().first, finishedAt, previews)
}

private fun benchmarkCases(): List<Case> {
    val base = Case("about500_normal_rate05", prose(500), rate = 0.5f)
    val normal = Case("about2000", prose(2000), stepMs = 70, firstDelayMs = 70, overlap = true)
    val slow = normal.copy(
        name = "slow_provider",
        stepChars = 10,
        stepMs = 160,
        firstDelayMs = 160,
        pauseBeforeStep = -1,
        gap = true,
    )
    val fast = Case("fast_provider", prose(2000), stepChars = 64, stepMs = 20, firstDelayMs = 20)
    // Provider cadence (normal/slow/fast) x playback rate (0.5/1.0/2.0), with varied synthesis speed.
    return listOf(
        base.copy(name = "short", reply = "Yes, the quick check passed.", stepChars = 20, rate = 1f),
        base,
        normal,
        normal.copy(name = "over5000", reply = prose(5100), stepChars = 64, stepMs = 120, firstDelayMs = 120),
        slow,
        fast,
        normal.copy(name = "delayed_first_normal_rate2", firstDelayMs = 1800, rate = 2f),
        normal.copy(name = "mid_turn_pause", pauseBeforeStep = 7, pauseMs = 3000, gap = true),
        Case("tool_fallback_no_previews", prose(1400), previews = false, noPreviewMs = 3000),
        slow.copy(name = "slow_provider_fast_playback_slow_synth", reply = prose(1400), stepChars = 12, synthMsPerChar = 8, rate = 2f),
        fast.copy(name = "fast_provider_slow_playback", reply = prose(1400), synthMsPerChar = 2, rate = 0.5f),
        fast.copy(name = "fast_provider_fast_playback", reply = prose(1100), synthMsPerChar = 2, rate = 2f),
        slow.copy(name = "slow_provider_slow_playback", reply = prose(1000), synthMsPerChar = 2, rate = 0.5f, gap = false),
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingBenchmarkTest {
    @Test
    fun streamingAndSettledRunsProduceDeterministicMetrics() = runTest {
        // CSV columns (numeric only; virtual ms from run start):
        // case, mode(0=settled,1=streaming), chars, chunks, firstText, firstSegment, firstSynth,
        // firstAudio, firstPlay, finalAudio, providerFinished, playbackSpan, totalGaps,
        // resumeListening, settleTail, maxLiveChunks.
        // playbackSpan = finalAudio - firstPlay; totalGaps sums silent intervals between played
        // chunks; settleTail = resumeListening - finalAudio.
        // firstText = actual provider first token creation offset in both modes (not the delayed
        // confirmed tick, or Finished time when no previews); providerFinished = exact last token + finishMs.
        // Preview schedules are idealized zero-transport 350 ms sample ticks from t=0 with two-read
        // prefix confirmation; both modes receive the same confirmed previews.
        val cases = benchmarkCases()
        assertTrue(cases[0].reply.length in 20..80 && cases[1].reply.length in 450..620)
        assertTrue(cases[2].reply.length in 1900..2150 && cases[3].reply.length > 5_000)
        for (case in cases) assertEquals("prose ${case.name}", case.reply, prepareSpeech(case.reply))
        for ((index, case) in cases.withIndex()) {
            for (mode in 0..1) println(runCase(index, mode, case).joinToString(","))
        }
    }

    private suspend fun TestScope.runCase(index: Int, mode: Int, case: Case): List<Number> {
        val base = testScheduler.currentTime
        fun clock(): Long = testScheduler.currentTime - base
        val input = FakeVoiceInput(::clock, PROMPT)
        val audio = FakeCallAudio()
        val output = SimulatedOutput(::clock, case)
        val plan = providerPlan(case)
        val remote = ScheduledRemote(case, plan, ::clock)
        val conversation = Conversation(
            scope = this, remote = remote, input = input, output = output, audio = audio,
            previewDispatcher = this.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        ) { prepareSpeech(it) }
        val row = try {
            conversation.start("ses_1", "en-US", case.rate, hasMic = true, streaming = mode == 1)
            advanceUntilIdle()
            val prepared = prepareSpeech(case.reply)
            val state = conversation.state.value
            assertEquals("turn", 1, remote.turnCalls)
            assertEquals("prepare", listOf("en-US" to case.rate), output.prepares)
            assertEquals("preview schedule", plan.previews.size, remote.previewCount)
            assertEquals("phase", Phase.Listening, state.phase)
            assertTrue("call active", state.active)
            assertEquals("transcript", listOf(Line(true, PROMPT), Line(false, case.reply)), state.transcript)
            assertEquals("captures", 2, input.captures.size)
            assertTrue("capture language", input.captures.all { it.language == "en-US" })

            assertEquals("played text without truncation or duplication", prepared, output.playedText)
            assertEquals("completed order matches allocated", output.chunks, output.played)
            assertTrue("chunks nonblank and bounded", output.chunks.isNotEmpty() &&
                output.chunks.all { it.text.isNotBlank() && it.text.length <= 600 })
            assertEquals("audio released", 0, output.live)
            assertTrue("max live audio depth <= 2", output.maxLive in 1..2)

            val providerEnd = remote.finishedAt
            val firstText = remote.firstTextAt
            assertTrue("first text recorded", firstText >= 0)
            val marks = listOf(firstText, output.firstSegmentAt, output.firstSynthAt, output.firstAudioAt, output.firstPlayAt, output.finalAt)
            assertTrue("stage order ${marks}", marks.zipWithNext().all { (a, b) -> b >= a })
            assertTrue("provider end after first text", providerEnd >= firstText)

            val gaps = output.totalGaps
            assertTrue("gaps nonnegative", gaps >= 0)
            if (mode == 1 && case.gap) assertTrue("${case.name}: streaming gap", gaps > 0)
            if (mode == 1 && case.overlap) assertTrue("${case.name}: start before end", output.firstPlayAt < providerEnd)
            if (mode == 1 && !case.previews) {
                assertTrue("${case.name}: no-preview wait", output.firstPlayAt >= providerEnd)
                assertEquals("${case.name}: fallback first text", providerEnd, firstText)
            }
            if (mode == 0) assertTrue("${case.name}: settled wait", output.firstPlayAt >= providerEnd)
            assertEquals("${case.name}: one output run", 1, output.speakCalls + output.speakStreamCalls)

            val resume = input.captures[1].at
            val settleBase = maxOf(providerEnd, output.finalAt)
            assertTrue("no mic before settle", resume >= settleBase + Conversation.ACOUSTIC_SETTLE_MS)
            assertEquals("call audio held", 1 to 0, audio.acquires to audio.releases)
            listOf(
                index, mode, prepared.length, output.chunks.size, firstText, output.firstSegmentAt,
                output.firstSynthAt, output.firstAudioAt, output.firstPlayAt, output.finalAt,
                providerEnd, output.finalAt - output.firstPlayAt, gaps, resume,
                resume - output.finalAt, output.maxLive,
            )
        } finally {
            conversation.end()
            advanceUntilIdle()
        }
        assertEquals("audio released on end", 1, audio.releases)
        return row
    }
}
private class FakeVoiceInput(private val clock: () -> Long, private val prompt: String) : VoiceInput {
    data class Capture(val language: String, val at: Long)
    val captures = mutableListOf<Capture>()
    override suspend fun listen(language: String, onEnd: () -> Unit): String {
        captures += Capture(language, clock())
        return if (captures.size == 1) prompt else awaitCancellation()
    }
    override fun stop() = Unit
}
private class FakeCallAudio : CallAudio {
    override val routes: StateFlow<List<Route>> = MutableStateFlow(listOf(Route(1, "Phone")))
    override val selected: StateFlow<Int?> = MutableStateFlow<Int?>(null)
    var acquires = 0
    var releases = 0
    override fun acquire(onLost: () -> Unit) { acquires++ }
    override fun select(id: Int?): Boolean = true
    override fun release() { releases++ }
}
private class ScheduledRemote(
    private val case: Case,
    private val plan: ProviderPlan,
    private val clock: () -> Long,
) : RemoteSession {
    var firstTextAt = -1L
    var finishedAt = -1L
    var previewCount = 0
    var turnCalls = 0
    override suspend fun check(sessionId: String) = Unit
    override suspend fun reply(sessionId: String, request: Request, answer: String) = Unit
    override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> {
        turnCalls++
        return flow {
            val started = clock()
            firstTextAt = started + plan.firstTextAt
            var elapsed = 0L
            for ((at, preview) in plan.previews) {
                delay(at - elapsed)
                elapsed = at
                previewCount++
                emit(TurnUpdate.Preview(preview))
            }
            delay(plan.finishedAt - elapsed)
            finishedAt = started + plan.finishedAt
            emit(TurnUpdate.Finished(case.reply))
        }
    }
}
private class SimulatedOutput(private val clock: () -> Long, private val case: Case) : VoiceOutput {
    inner class Chunk(val text: String) : SpeechChunk {
        private var released = false
        override suspend fun synthesize() {
            if (firstSynthAt < 0) firstSynthAt = clock()
            delay(ceil(text.length * case.synthMsPerChar.toDouble()).toLong().coerceAtLeast(1L))
            if (firstAudioAt < 0) firstAudioAt = clock()
        }
        override suspend fun play() {
            val start = clock()
            if (firstPlayAt < 0) firstPlayAt = start
            delay(ceil(text.length * case.playMsPerChar / rate.toDouble()).toLong().coerceAtLeast(1L))
            val end = clock()
            intervals += start to end
            played += this // only after successful playback
            finalAt = end
        }
        override fun release() {
            if (!released) {
                released = true
                live--
            }
        }
    }
    val prepares = mutableListOf<Pair<String, Float>>()
    val chunks = mutableListOf<Chunk>()
    val played = mutableListOf<Chunk>()
    val intervals = mutableListOf<Pair<Long, Long>>()
    var live = 0
    var maxLive = 0
    var firstSegmentAt = -1L
    var firstSynthAt = -1L
    var firstAudioAt = -1L
    var firstPlayAt = -1L
    var finalAt = -1L
    var speakCalls = 0
    var speakStreamCalls = 0
    private var rate = 1f
    private val queue = SpeechQueue { text ->
        Chunk(text).also { chunk ->
            chunks += chunk
            live++
            if (live > maxLive) maxLive = live
        }
    }
    val playedText: String get() = played.joinToString("") { it.text }
    val totalGaps: Long get() = intervals.zipWithNext().sumOf { (a, b) -> maxOf(0L, b.first - a.second) }
    override suspend fun prepare(language: String, rate: Float) {
        prepares += language to rate
        this.rate = rate
    }
    override suspend fun speak(text: String) {
        speakCalls++
        var sent = false
        val chunker = SpeechBlockChunker(600) {
            if (sent) null else {
                sent = true
                noteSegment()
                text
            }
        }
        queue.speak(next = chunker::next)
    }
    override suspend fun speakStream(timing: TurnTiming, onBusy: (Boolean) -> Unit, next: suspend () -> String?) {
        speakStreamCalls++
        val timedNext: suspend () -> String? = { next()?.also { noteSegment() } }
        val chunker = SpeechBlockChunker(600, timedNext)
        queue.speak(onBusy = onBusy, next = chunker::next)
    }
    override fun stop() = queue.stop()
    override fun close() = queue.stop()
    private fun noteSegment() {
        if (firstSegmentAt < 0) firstSegmentAt = clock()
    }
}
