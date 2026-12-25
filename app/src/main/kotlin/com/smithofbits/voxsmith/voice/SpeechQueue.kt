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
 * Main-confined speaker for one reply supplied as chunks or by a suspending streaming source.
 * While a chunk plays, at most one following chunk is resolved and synthesized ahead. [stop]
 * cancels only the active sequence, releasing live chunks without cancelling the caller.
 */
internal class SpeechQueue(private val createChunk: (String) -> SpeechChunk) {
    private var active: Active? = null

    suspend fun speak(chunks: Sequence<String>) {
        val iterator = chunks.iterator()
        speak(next = { if (iterator.hasNext()) iterator.next() else null })
    }

    suspend fun speak(
        onBusy: (Boolean) -> Unit = {},
        next: suspend () -> String?,
    ) {
        active?.let { previous ->
            previous.stop()
            if (active === previous) active = null
        }
        val run = Active(onBusy)
        active = run
        try {
            coroutineScope {
                run.job = currentCoroutineContext()[Job]
                currentCoroutineContext().ensureActive()
                val firstText = next() ?: return@coroutineScope
                currentCoroutineContext().ensureActive()
                if (run.stopped) return@coroutineScope
                var current = run.track(createChunk(firstText))
                run.setBusy(true)
                currentCoroutineContext().ensureActive()
                current.synthesizeBounded(firstText.length)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    var fetched = false
                    val lookahead = async(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val text = next() ?: return@async null
                            currentCoroutineContext().ensureActive()
                            if (run.stopped) return@async null
                            fetched = true
                            val chunk = run.track(createChunk(text))
                            run.setBusy(true)
                            try {
                                chunk.synthesizeBounded(text.length)
                                chunk
                            } catch (e: Exception) {
                                run.release(chunk)
                                throw e
                            }
                        } catch (e: Exception) {
                            if (e !is CancellationException) run.recordFailure(e)
                            throw e
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    try {
                        current.playBounded()
                    } finally {
                        run.release(current)
                    }
                    if (!fetched) run.setBusy(false)
                    val nextChunk = lookahead.await()
                    if (nextChunk == null) {
                        run.setBusy(false)
                        break
                    }
                    current = nextChunk
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            if (!run.stopped) throw wrapFailure(run.failure ?: e)
        } catch (e: Exception) {
            throw wrapFailure(run.failure ?: e)
        } finally {
            run.releaseAll()
            run.setBusy(false)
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

    private inner class Active(private val onBusy: (Boolean) -> Unit) {
        var job: Job? = null
        var stopped = false
        var failure: Throwable? = null
        private var busy = false
        private val live = ArrayList<SpeechChunk>()

        fun recordFailure(cause: Throwable) {
            if (failure == null) failure = cause
        }

        fun setBusy(value: Boolean) {
            if (stopped || active !== this || busy == value) return
            busy = value
            onBusy(value)
        }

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
