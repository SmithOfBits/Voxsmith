package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class GatedChunk(
    val text: String,
    private val onSynthStart: () -> Unit = {},
    private val onSynthExit: () -> Unit = {},
    private val onPlayStart: () -> Unit = {},
    private val onPlayExit: () -> Unit = {},
    private val onFirstRelease: () -> Unit = {},
) : SpeechChunk {
    val synth = CompletableDeferred<Unit>()
    val play = CompletableDeferred<Unit>()
    var synthDelayMs: Long? = null
    var playDelayMs: Long? = null
    var synthCalls = 0
    var playCalls = 0
    var playOk = 0
    var releaseCalls = 0

    override suspend fun synthesize() {
        synthCalls++
        onSynthStart()
        try { synthDelayMs?.let { delay(it) } ?: synth.await() } finally { onSynthExit() }
    }

    override suspend fun play() {
        playCalls++
        onPlayStart()
        try {
            playDelayMs?.let { delay(it) } ?: play.await()
            playOk++
        } finally { onPlayExit() }
    }

    override fun release() {
        releaseCalls++
        if (releaseCalls == 1) onFirstRelease()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechQueueTest {
    @Test
    fun orderedPlaybackOverlapsOneLookaheadWithAtMostTwoLiveChunks() = runTest {
        val h = Harness(this)
        val job = h.speak("one", "two", "three")
        runCurrent()
        assertEquals(1, h.chunks.size)
        h.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(1 to 1, h.chunks[0].playCalls to h.chunks[1].synthCalls)
        assertEquals(2, h.live)
        h.chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(2, h.chunks.size)
        h.chunks[0].play.complete(Unit)
        runCurrent()
        assertEquals(1, h.chunks[0].releaseCalls)
        assertEquals(1, h.chunks[1].playCalls)
        assertEquals(3, h.chunks.size)
        h.chunks[2].synth.complete(Unit)
        runCurrent()
        h.chunks[1].play.complete(Unit)
        runCurrent()
        assertEquals(1, h.chunks[1].releaseCalls)
        assertEquals(1, h.chunks[2].playCalls)
        h.chunks[2].play.complete(Unit)
        runCurrent()
        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals(listOf(0, 1, 2), h.playOrder)
        assertEquals(3, h.chunks.count { it.playOk == 1 })
        h.assertReleasedOnce()
        assertEquals(Triple(2, 1, 1), Triple(h.maxLive, h.maxSynthing, h.maxPlaying))
    }

    @Test
    fun stopDuringPlaybackReleasesImmediatelySkipsLateCallbacksAndAllowsReuse() = runTest {
        val h = Harness(this)
        h.queue.stop()
        assertTrue(h.chunks.isEmpty())
        val first = h.speak("one", "two", "three")
        runCurrent()
        h.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(1 to 1, h.chunks[0].playCalls to h.chunks[1].synthCalls)
        assertEquals(1 to 1, h.playing to h.synthing)
        h.queue.stop()
        assertEquals(listOf(1, 1), h.chunks.map { it.releaseCalls })
        assertEquals(0, h.live)
        runCurrent()
        assertTrue(first.isCompleted)
        assertFalse(first.isCancelled)
        h.chunks[0].play.complete(Unit)
        h.chunks[1].synth.complete(Unit)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, h.chunks.size)
        assertEquals(listOf(1, 1), h.chunks.map { it.releaseCalls })
        val second = h.speak("four", "five")
        runCurrent()
        h.chunks[2].synth.complete(Unit)
        runCurrent()
        h.chunks[3].synth.complete(Unit)
        runCurrent()
        h.chunks[2].play.complete(Unit)
        h.chunks[3].play.complete(Unit)
        runCurrent()
        assertTrue(second.isCompleted && !second.isCancelled)
        assertEquals(listOf("one", "two", "four", "five"), h.chunks.map { it.text })
        assertEquals(listOf(0, 2, 3), h.playOrder)
        h.assertReleasedOnce()
    }

    @Test
    fun callerCancellationDuringSynthesisReleasesChunkWithoutPlayback() = runTest {
        val h = Harness(this)
        val job = h.speak("one", "two")
        runCurrent()
        val chunk = h.chunks.single()
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled && job.isCompleted)
        assertEquals(1, chunk.releaseCalls)
        assertEquals(1, h.chunks.size)
        assertEquals(0, chunk.playCalls)
        h.assertReleasedOnce()
    }

    @Test
    fun synthesisAndPlaybackFailuresCancelRemainingChunksAndPropagateVoiceFailure() = runTest {
        val prefetch = Harness(this)
        val prefetchResult = prefetch.result("one", "two", "three")
        runCurrent()
        prefetch.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(1, prefetch.chunks[0].playCalls)
        prefetch.chunks[1].synth.completeExceptionally(VoiceFailure("synth failed"))
        runCurrent()
        assertTrue(prefetchResult.isCompleted)
        val synthFailure = prefetchResult.await()
        assertEquals("synth failed", (synthFailure as? VoiceFailure)?.message)
        assertEquals(2, prefetch.chunks.size)
        assertEquals(0, prefetch.chunks[0].playOk)
        prefetch.assertReleasedOnce()
        val play = Harness(this)
        val playResult = play.result("one", "two", "three")
        runCurrent()
        play.chunks[0].synth.complete(Unit)
        runCurrent()
        play.chunks[0].play.complete(Unit)
        runCurrent()
        play.chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(3 to 1, play.chunks.size to play.chunks[2].synthCalls)
        play.chunks[1].play.completeExceptionally(VoiceFailure("play failed"))
        runCurrent()
        assertTrue(playResult.isCompleted)
        val playbackFailure = playResult.await()
        assertEquals("play failed", (playbackFailure as? VoiceFailure)?.message)
        assertEquals(0, play.chunks[2].playCalls)
        play.assertReleasedOnce()
        assertEquals(0, play.synthing)
        assertEquals(0, play.playing)
    }

    @Test
    fun synthesisAndPlaybackWatchdogsTimeoutAndRelease() = runTest {
        val synth = Harness(this)
        val synthResult = synth.result("one")
        runCurrent()
        advanceTimeBy(VoicePolicy.SPEAK_TIMEOUT_MAX_MS + 1)
        runCurrent()
        assertTrue(synthResult.isCompleted)
        assertTrue(synthResult.await() is VoiceFailure)
        synth.assertReleasedOnce()
        assertEquals(0, synth.chunks[0].playCalls)
        val play = Harness(this)
        val playResult = play.result("one", "two")
        runCurrent()
        play.chunks[0].synth.complete(Unit)
        runCurrent()
        play.chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(1, play.chunks[0].playCalls)
        advanceTimeBy(VoicePolicy.SPEAK_TIMEOUT_MAX_MS + 1)
        runCurrent()
        assertTrue(playResult.isCompleted)
        assertTrue(playResult.await() is VoiceFailure)
        assertEquals(0, play.chunks[1].playCalls)
        play.assertReleasedOnce()
        assertEquals(0, play.playing)
    }

    @Test
    fun longTimedSequenceExceeding180SecondsCompletesWithoutTimeout() = runTest {
        val h = Harness(this)
        h.synthDelay = 0L
        h.playDelay = 10_000L
        val result = h.result(*Array(20) { "chunk $it " + "x".repeat(30) })
        runCurrent()
        advanceUntilIdle()
        assertNull(result.await())
        assertTrue(testScheduler.currentTime > 180_000L)
        assertEquals((0 until 20).toList(), h.playOrder)
        assertEquals(20, h.chunks.count { it.playOk == 1 })
        h.assertReleasedOnce()
        assertEquals(Triple(2, 1, 1), Triple(h.maxLive, h.maxPlaying, h.maxSynthing))
    }

    @Test
    fun streamingStarvationReleasesCurrentBeforeAwaitingNextAndResumesLookahead() = runTest {
        val h = Harness(this)
        val source = StreamSource()
        val busy = mutableListOf<Boolean>()
        source.offer("one")
        val job = h.speakStream({ busy += it }, source::next)
        runCurrent()
        assertEquals(listOf(true), busy)
        h.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(2 to 1, source.calls to h.chunks[0].playCalls)
        h.chunks[0].play.complete(Unit)
        runCurrent()
        assertEquals(0, h.live)
        assertEquals(listOf(true, false), busy)
        assertTrue(job.isActive)
        source.offer("two")
        runCurrent()
        assertEquals(2 to 1, h.chunks.size to h.live)
        assertEquals(listOf(true, false, true), busy)
        h.chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(1 to 3, h.chunks[1].playCalls to source.calls)
        h.chunks[1].play.complete(Unit)
        runCurrent()
        assertEquals(listOf(true, false, true, false), busy)
        assertTrue(job.isActive)
        source.offer(null)
        runCurrent()
        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals(listOf(true, false, true, false), busy)
        assertEquals(2, h.chunks.size)
        h.assertReleasedOnce()
    }

    @Test
    fun streamingKeepsBusyAndPullsAtMostOneLookaheadWithTwoLiveChunks() = runTest {
        val h = Harness(this)
        val source = StreamSource()
        val busy = mutableListOf<Boolean>()
        source.offer("one")
        source.offer("two")
        source.offer("three")
        val job = h.speakStream({ busy += it }, source::next)
        runCurrent()
        assertEquals(listOf(true), busy)
        h.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(2 to 2, source.calls to h.live)
        assertEquals(1 to 0, h.chunks[0].playCalls to h.chunks[1].playCalls)
        h.chunks[1].synth.complete(Unit)
        runCurrent()
        assertEquals(2, source.calls)
        assertEquals(listOf(true), busy)
        h.chunks[0].play.complete(Unit)
        runCurrent()
        assertEquals(3 to 2, source.calls to h.live)
        assertEquals(1 to 1, h.chunks[0].releaseCalls to h.chunks[1].playCalls)
        assertEquals(1, h.chunks[2].synthCalls)
        assertEquals(listOf(true), busy)
        source.offer(null)
        h.chunks[2].synth.complete(Unit)
        runCurrent()
        h.chunks[1].play.complete(Unit)
        runCurrent()
        assertEquals(4 to 1, source.calls to h.live)
        assertEquals(1, h.chunks[1].releaseCalls)
        assertEquals(1, h.chunks[2].playCalls)
        assertEquals(listOf(true), busy)
        h.chunks[2].play.complete(Unit)
        runCurrent()
        assertTrue(job.isCompleted && !job.isCancelled)
        assertEquals(listOf(true, false), busy)
        assertEquals(Triple(2, 1, 1), Triple(h.maxLive, h.maxSynthing, h.maxPlaying))
        h.assertReleasedOnce()
    }

    @Test
    fun stopDuringStreamingReleasesResourcesAndSuppressesCallbacks() = runTest {
        for (stage in StopStage.entries) {
            val h = Harness(this)
            val source = StreamSource()
            val busy = mutableListOf<Boolean>()
            when (stage) {
                StopStage.WAITING_FOR_FIRST -> Unit
                StopStage.LOOKAHEAD_SYNTHESIZING -> { source.offer("one"); source.offer("two") }
                else -> source.offer("one")
            }
            val job = h.speakStream({ busy += it }, source::next)
            runCurrent()
            when (stage) {
                StopStage.WAITING_FOR_FIRST -> {
                    assertTrue(job.isActive)
                    assertTrue(h.chunks.isEmpty() && busy.isEmpty())
                }
                StopStage.FIRST_SYNTHESIS -> {
                    assertEquals(1, h.chunks[0].synthCalls)
                    assertEquals(0, h.chunks[0].playCalls)
                    assertEquals(listOf(true), busy)
                }
                else -> {
                    h.chunks[0].synth.complete(Unit)
                    runCurrent()
                    assertEquals(1, h.chunks[0].playCalls)
                }
            }
            if (stage == StopStage.LOOKAHEAD_SYNTHESIZING) {
                assertEquals(2 to 1, h.chunks.size to h.chunks[1].synthCalls)
                assertEquals(2, h.live)
            }
            if (stage == StopStage.STARVED_AFTER_PLAY) {
                h.chunks[0].play.complete(Unit)
                runCurrent()
                assertEquals(0, h.live)
                assertTrue(job.isActive)
            }
            val expectedBusy = when (stage) {
                StopStage.WAITING_FOR_FIRST -> emptyList()
                StopStage.STARVED_AFTER_PLAY -> listOf(true, false)
                else -> listOf(true)
            }
            val stagedChunks = h.chunks.size
            assertEquals(expectedBusy, busy)
            h.queue.stop()
            assertEquals(stagedChunks, h.chunks.count { it.releaseCalls == 1 })
            runCurrent()
            assertTrue(job.isCompleted && !job.isCancelled)
            assertEquals(expectedBusy, busy)
            source.offer("late")
            runCurrent()
            assertEquals(stagedChunks, h.chunks.size)
            assertEquals(expectedBusy, busy)
            h.assertReleasedOnce()
        }
    }

    @Test
    fun streamingNextFailurePropagatesVoiceFailureAndCleansUp() = runTest {
        val h = Harness(this)
        val second = CompletableDeferred<String?>()
        var calls = 0
        val busy = mutableListOf<Boolean>()
        val result = h.streamResult({ busy += it }) {
            calls++
            if (calls == 1) "one" else second.await()
        }
        runCurrent()
        h.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals(1 to 2, h.chunks[0].playCalls to calls)
        second.completeExceptionally(VoiceFailure("stream failed"))
        runCurrent()
        assertEquals("stream failed", (result.await() as? VoiceFailure)?.message)
        assertEquals(0, h.chunks[0].playOk)
        assertEquals(listOf(true, false), busy)
        h.assertReleasedOnce()

        val early = Harness(this)
        val earlyBusy = mutableListOf<Boolean>()
        val earlyResult = early.streamResult({ earlyBusy += it }) {
            throw VoiceFailure("early failed")
        }
        runCurrent()
        assertEquals("early failed", (earlyResult.await() as? VoiceFailure)?.message)
        assertTrue(earlyBusy.isEmpty() && early.chunks.isEmpty())

        val immediate = Harness(this)
        var immediateCalls = 0
        val immediateResult = immediate.streamResult {
            immediateCalls++
            if (immediateCalls == 1) "one" else throw VoiceFailure("immediate failed")
        }
        runCurrent()
        immediate.chunks[0].synth.complete(Unit)
        runCurrent()
        assertEquals("immediate failed", (immediateResult.await() as? VoiceFailure)?.message)
        assertEquals(0, immediate.chunks[0].playCalls)
        immediate.assertReleasedOnce()
    }

    @Test
    fun speechBlockChunkerSplitsEachBlockBeforePullingTheNext() = runTest {
        val blocks = mutableListOf<String?>("abcdefghij", "   ", "klmno", null)
        var pulls = 0
        val chunker = SpeechBlockChunker(5) {
            pulls++
            blocks.removeAt(0)
        }
        assertEquals("abcde" to 1, chunker.next() to pulls)
        assertEquals("fghij" to 1, chunker.next() to pulls)
        assertEquals("klmno" to 3, chunker.next() to pulls)
        assertNull(chunker.next())
        assertEquals(4, pulls)
    }

    private enum class StopStage {
        WAITING_FOR_FIRST,
        FIRST_SYNTHESIS,
        PLAYING_STARVED,
        LOOKAHEAD_SYNTHESIZING,
        STARVED_AFTER_PLAY,
    }

    private class StreamSource {
        private val channel = Channel<String?>(3)
        var calls = 0
            private set

        fun offer(value: String?) {
            check(channel.trySend(value).isSuccess)
        }

        suspend fun next(): String? {
            calls++
            return channel.receive()
        }
    }

    private class Harness(private val scope: TestScope) {
        val queue = SpeechQueue(::create)
        val chunks = mutableListOf<GatedChunk>()
        val playOrder = mutableListOf<Int>()
        var live = 0
        var maxLive = 0
        var synthing = 0
        var maxSynthing = 0
        var playing = 0
        var maxPlaying = 0
        var synthDelay: Long? = null
        var playDelay: Long? = null
        fun speak(vararg texts: String): Job = scope.launch { queue.speak(texts.asSequence()) }
        fun result(vararg texts: String): Deferred<Throwable?> = scope.async {
            try { queue.speak(texts.asSequence()); null } catch (t: Throwable) { t }
        }
        fun speakStream(
            onBusy: (Boolean) -> Unit = {},
            next: suspend () -> String?,
        ): Job = scope.launch { queue.speak(onBusy, next) }
        fun streamResult(
            onBusy: (Boolean) -> Unit = {},
            next: suspend () -> String?,
        ): Deferred<Throwable?> = scope.async {
            try { queue.speak(onBusy, next); null } catch (t: Throwable) { t }
        }
        private fun create(text: String): SpeechChunk {
            val index = chunks.size
            return GatedChunk(
                text = text,
                onSynthStart = { synthing++; maxSynthing = maxOf(maxSynthing, synthing) },
                onSynthExit = { synthing-- },
                onPlayStart = { playing++; maxPlaying = maxOf(maxPlaying, playing); playOrder += index },
                onPlayExit = { playing-- },
                onFirstRelease = { live-- },
            ).also {
                it.synthDelayMs = synthDelay
                it.playDelayMs = playDelay
                chunks += it
                live++
                maxLive = maxOf(maxLive, live)
            }
        }
    }

    private fun Harness.assertReleasedOnce() {
        assertEquals(0, live)
        assertEquals(0 to 0, synthing to playing)
        assertTrue("release must be called exactly once per chunk", chunks.all { it.releaseCalls == 1 })
    }
}
