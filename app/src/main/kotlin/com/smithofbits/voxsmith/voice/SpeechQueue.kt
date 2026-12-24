package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

internal interface SpeechChunk {
    suspend fun synthesize()
    suspend fun play()
    fun release()
}

/**
 * Main-confined speaker for one settled reply split into chunks. While a chunk plays, at most
 * one following chunk is synthesized ahead. [stop] cancels only the active sequence, releasing
 * live chunks without cancelling the caller.
 */
internal class SpeechQueue(private val createChunk: (String) -> SpeechChunk) {
    private var active: Active? = null

    suspend fun speak(chunks: Sequence<String>) {
        active?.let { previous ->
            previous.stop()
            if (active === previous) active = null
        }
        val run = Active()
        active = run
        try {
            coroutineScope {
                run.job = currentCoroutineContext()[Job]
                val iterator = chunks.iterator()
                if (!iterator.hasNext()) return@coroutineScope
                currentCoroutineContext().ensureActive()
                val firstText = iterator.next()
                var current = run.track(createChunk(firstText))
                current.synthesizeBounded(firstText.length)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val next = if (iterator.hasNext()) {
                        async(start = CoroutineStart.UNDISPATCHED) {
                            val text = iterator.next()
                            val chunk = run.track(createChunk(text))
                            try {
                                chunk.synthesizeBounded(text.length)
                                chunk
                            } catch (e: Exception) {
                                run.release(chunk)
                                throw e
                            }
                        }
                    } else {
                        null
                    }
                    currentCoroutineContext().ensureActive()
                    try {
                        current.playBounded()
                    } finally {
                        run.release(current)
                    }
                    if (next == null) break
                    current = next.await()
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            if (!run.stopped) throw wrapFailure(e)
        } catch (e: Exception) {
            throw wrapFailure(e)
        } finally {
            run.releaseAll()
            if (active === run) active = null
        }
    }

    fun stop() {
        active?.stop()
    }

    private suspend fun SpeechChunk.synthesizeBounded(length: Int) {
        val completed = withTimeoutOrNull(VoicePolicy.speakTimeoutMs(length)) { synthesize() }
        if (completed == null) throw VoiceFailure("Speech synthesis timed out. Try again.")
    }

    private suspend fun SpeechChunk.playBounded() {
        val completed = withTimeoutOrNull(VoicePolicy.SPEAK_TIMEOUT_MAX_MS) { play() }
        if (completed == null) throw VoiceFailure("Speech playback timed out. Try again.")
    }

    private fun wrapFailure(cause: Throwable): VoiceFailure =
        cause as? VoiceFailure ?: VoiceFailure("Speech playback failed. Try again.")

    private class Active {
        var job: Job? = null
        var stopped = false
        private val live = ArrayList<SpeechChunk>()

        fun track(chunk: SpeechChunk): SpeechChunk {
            if (stopped) releaseChunk(chunk) else live.add(chunk)
            return chunk
        }

        fun release(chunk: SpeechChunk) {
            if (live.remove(chunk)) releaseChunk(chunk)
        }

        fun releaseAll() {
            if (live.isEmpty()) return
            val pending = live.toList()
            live.clear()
            pending.forEach(::releaseChunk)
        }

        fun stop() {
            stopped = true
            job?.cancel()
            releaseAll()
        }

        private fun releaseChunk(chunk: SpeechChunk) {
            runCatching { chunk.release() }
        }
    }
}
