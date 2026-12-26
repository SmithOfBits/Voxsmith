package com.smithofbits.voxsmith.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileDescriptor
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

internal data class PipeSnapshot(val totalWritten: Int, val unread: Int)
internal object BufferedAudioPolicy {
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_SAMPLE = 2
    const val MAX_INPUT_SECONDS = 30
    const val MAX_INPUT_SAMPLES = SAMPLE_RATE * MAX_INPUT_SECONDS
    const val TARGET_TRAILING_SILENCE_MS = 900
    const val TRAILING_SILENCE_ALLOWANCE_MS = 800
    const val MIN_EVIDENCE_MS = 500
    const val MIN_VOICED_MS = 5
    const val TARGET_TRAILING_SILENCE_SAMPLES = SAMPLE_RATE * TARGET_TRAILING_SILENCE_MS / 1_000
    const val TRAILING_SILENCE_ALLOWANCE_BYTES =
        SAMPLE_RATE * BYTES_PER_SAMPLE * TRAILING_SILENCE_ALLOWANCE_MS / 1_000
    const val MIN_EVIDENCE_BYTES = SAMPLE_RATE * BYTES_PER_SAMPLE * MIN_EVIDENCE_MS / 1_000
    const val MIN_VOICED_SAMPLES = SAMPLE_RATE * MIN_VOICED_MS / 1_000

    data class Plan(
        val inputSamples: Int, val writtenSamples: Int,
        val lastVoicedSample: Int, val voicedPayloadBytes: Int,
    ) { val writtenBytes: Int get() = writtenSamples * BYTES_PER_SAMPLE }

    fun plan(pcm: ShortArray, sampleCount: Int): Plan? {
        require(sampleCount in 0..pcm.size) { "sampleCount must be within pcm bounds" }
        require(sampleCount <= MAX_INPUT_SAMPLES) { "Buffered audio exceeds $MAX_INPUT_SECONDS seconds" }
        if (sampleCount == 0) return null
        var peak = 0
        for (i in 0 until sampleCount) peak = maxOf(peak, abs(pcm[i].toInt()))
        if (peak == 0) return null
        val threshold = maxOf(64, peak / 20)
        var lastVoiced = -1
        var voicedSamples = 0
        for (i in 0 until sampleCount) if (abs(pcm[i].toInt()) >= threshold) {
            lastVoiced = i
            voicedSamples++
        }
        if (lastVoiced < 0 || voicedSamples < MIN_VOICED_SAMPLES) return null
        val padded = lastVoiced + 1 + TARGET_TRAILING_SILENCE_SAMPLES
        return Plan(
            sampleCount, minOf(MAX_INPUT_SAMPLES, maxOf(sampleCount, padded)),
            lastVoiced, (lastVoiced + 1) * BYTES_PER_SAMPLE,
        )
    }

    fun requiredReadBytes(totalWrittenBytes: Int, plan: Plan): Int {
        if (totalWrittenBytes <= 0) return Int.MAX_VALUE
        return maxOf(
            MIN_EVIDENCE_BYTES,
            plan.voicedPayloadBytes,
            totalWrittenBytes - TRAILING_SILENCE_ALLOWANCE_BYTES,
        )
    }

    fun isVerifiedRead(totalWrittenBytes: Int, unreadBytes: Int?, plan: Plan): Boolean {
        if (totalWrittenBytes <= 0 || unreadBytes == null) return false
        if (unreadBytes < 0 || unreadBytes > totalWrittenBytes) return false
        return totalWrittenBytes - unreadBytes >= requiredReadBytes(totalWrittenBytes, plan)
    }

    fun isVerifiedRead(snapshot: PipeSnapshot?, plan: Plan): Boolean =
        snapshot != null && isVerifiedRead(snapshot.totalWritten, snapshot.unread, plan)

    fun terminalTimeoutMs(writtenSamples: Int, graceMs: Long, maxMs: Long): Long =
        minOf(maxMs, writtenSamples * 1_000L / SAMPLE_RATE + graceMs)
}

internal data class BufferedRecognitionTiming(
    val supportTimeoutMs: Long = VoicePolicy.SUPPORT_CHECK_TIMEOUT_MS,
    val writerStallMs: Long = 2_000L, val terminalGraceMs: Long = 5_000L,
    val maxTerminalTimeoutMs: Long = 35_000L,
    val writePollMs: Long = 10L, val chunkBytes: Int = 4_096,
) {
    init {
        require(supportTimeoutMs > 0 && writerStallMs > 0 && terminalGraceMs > 0)
        require(maxTerminalTimeoutMs > 0 && writePollMs > 0)
        require(chunkBytes >= BufferedAudioPolicy.BYTES_PER_SAMPLE)
    }

    companion object { val DEFAULT = BufferedRecognitionTiming() }
}
internal interface BufferedRecognizer {
    fun setListener(listener: RecognitionListener)
    fun checkRecognitionSupport(intent: Intent, executor: Executor, callback: RecognitionSupportCallback)
    fun startListening(intent: Intent)
    fun cancel()
    fun destroy()
}
internal interface BufferedRecognizerFactory {
    fun isOnDeviceAvailable(context: Context): Boolean
    fun create(context: Context): BufferedRecognizer
}
internal object AndroidBufferedRecognizerFactory : BufferedRecognizerFactory {
    override fun isOnDeviceAvailable(context: Context): Boolean =
        VoiceInputSupport.isOnDeviceAvailable(context)
    override fun create(context: Context): BufferedRecognizer =
        SpeechRecognizerAdapter(VoiceInputSupport.createOnDeviceRecognizer(context))
}
private class SpeechRecognizerAdapter(private val recognizer: SpeechRecognizer) : BufferedRecognizer {
    override fun setListener(listener: RecognitionListener) = recognizer.setRecognitionListener(listener)
    override fun checkRecognitionSupport(intent: Intent, executor: Executor, callback: RecognitionSupportCallback) =
        recognizer.checkRecognitionSupport(intent, executor, callback)
    override fun startListening(intent: Intent) = recognizer.startListening(intent)
    override fun cancel() = recognizer.cancel()
    override fun destroy() = recognizer.destroy()
}
internal suspend fun recognizeBuffered(
    context: Context, language: String, pcm: ShortArray, sampleCount: Int,
): String? = recognizeBufferedInternal(
    context, language, pcm, sampleCount, AndroidBufferedRecognizerFactory, BufferedRecognitionTiming.DEFAULT,
)
internal suspend fun recognizeBuffered(
    context: Context, language: String, pcm: ShortArray, sampleCount: Int,
    factory: BufferedRecognizerFactory, timing: BufferedRecognitionTiming,
): String? = recognizeBufferedInternal(context, language, pcm, sampleCount, factory, timing)

private sealed interface SupportOutcome {
    data class Available(val support: RecognitionSupport) : SupportOutcome
    data class Error(val code: Int) : SupportOutcome
    data object Timeout : SupportOutcome
}

private sealed interface SessionOutcome {
    data class Result(val text: String, val snapshot: PipeSnapshot?) : SessionOutcome
    data class NoMatch(val snapshot: PipeSnapshot?) : SessionOutcome
    data class Error(val failure: VoiceFailure) : SessionOutcome
    data class OverallTimeout(val snapshot: PipeSnapshot?) : SessionOutcome
    data object NoRead : SessionOutcome
}

private const val MAX_SEGMENT_TRANSCRIPT_UTF16 = 4096

private class SegmentAccumulator {
    private val lock = Any()
    private val segments = ArrayList<String>()
    private var charCount = 0
    private var hasUsableSegment = false
    private var overflowed = false
    private var closed = false

    fun add(segmentResults: Bundle) {
        synchronized(lock) {
            if (closed) return
            val raw = segmentResults
                .getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?: return
            val text = raw.trim()
            if (text.isEmpty()) return
            hasUsableSegment = true
            if (overflowed) return
            val space = if (segments.isEmpty()) 0 else 1
            if (charCount.toLong() + space + text.length > MAX_SEGMENT_TRANSCRIPT_UTF16) {
                overflowed = true
                segments.clear()
                charCount = 0
                return
            }
            segments.add(text)
            charCount += space + text.length
        }
    }

    fun takeTextAndClose(): String? = synchronized(lock) {
        if (closed) {
            null
        } else {
            val text = if (overflowed) "" else segments.joinToString(" ")
            closeLocked()
            text
        }
    }

    fun closeAndHadUsableSegment(): Boolean? = synchronized(lock) {
        if (closed) {
            null
        } else {
            val hadUsable = hasUsableSegment
            closeLocked()
            hadUsable
        }
    }

    fun close() {
        synchronized(lock) { closeLocked() }
    }

    private fun closeLocked() {
        segments.clear()
        charCount = 0
        hasUsableSegment = false
        overflowed = false
        closed = true
    }
}
private suspend fun awaitRecognitionSupport(
    recognizer: BufferedRecognizer,
    intent: Intent,
    timing: BufferedRecognitionTiming,
    executor: Executor,
): SupportOutcome = withTimeoutOrNull(timing.supportTimeoutMs) {
    suspendCancellableCoroutine<SupportOutcome> { continuation ->
        val callback = object : RecognitionSupportCallback {
            override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                if (continuation.isActive) continuation.resume(SupportOutcome.Available(recognitionSupport))
            }
            override fun onError(error: Int) {
                if (continuation.isActive) continuation.resume(SupportOutcome.Error(error))
            }
        }
        try {
            recognizer.checkRecognitionSupport(intent, executor, callback)
        } catch (e: CancellationException) {
            continuation.cancel(e)
        } catch (e: Exception) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    }
} ?: SupportOutcome.Timeout
private suspend fun recognizeBufferedInternal(
    context: Context,
    language: String,
    pcm: ShortArray,
    sampleCount: Int,
    factory: BufferedRecognizerFactory,
    timing: BufferedRecognitionTiming,
): String? = withContext(Dispatchers.Main.immediate) {
    val canonical = VoiceInputSupport.canonicalLanguage(language)
    val plan = withContext(Dispatchers.Default) { BufferedAudioPolicy.plan(pcm, sampleCount) }
    if (!factory.isOnDeviceAvailable(context)) {
        throw VoiceFailure(VoiceInputSupport.ON_DEVICE_UNAVAILABLE_MESSAGE)
    }
    val recognizer = try {
        factory.create(context)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw VoiceFailure(VoiceInputSupport.ON_DEVICE_CREATE_FAILURE_MESSAGE)
    }
    var pipe: BufferedPipe? = null
    var terminalGate: AtomicBoolean? = null
    var segmentState: SegmentAccumulator? = null
    try {
        val support = try {
            awaitRecognitionSupport(
                recognizer, VoiceInputSupport.baseRecognitionIntent(canonical), timing, context.mainExecutor,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw VoiceFailure(VoiceInputSupport.ON_DEVICE_START_FAILURE_MESSAGE)
        }
        when (support) {
            is SupportOutcome.Available -> {
                val installed = VoicePolicy.installedSupportsLocale(
                    support.support.installedOnDeviceLanguages, canonical,
                )
                if (!installed) {
                    throw VoiceFailure(VoiceInputSupport.installedLanguageMessage(canonical))
                }
            }
            is SupportOutcome.Error -> {
                throw VoiceFailure(VoiceInputSupport.supportErrorMessage(support.code))
            }
            SupportOutcome.Timeout -> {
                throw VoiceFailure(VoiceInputSupport.SUPPORT_TIMEOUT_MESSAGE)
            }
        }
        if (plan == null) return@withContext null

        val audio = BufferedPipe.create()
        pipe = audio
        val outcome = CompletableDeferred<SessionOutcome>()
        val terminated = AtomicBoolean(false)
        val segments = SegmentAccumulator()
        terminalGate = terminated
        segmentState = segments

        fun completeTerminal(value: SessionOutcome): Boolean {
            if (!terminated.compareAndSet(false, true)) return false
            segments.close()
            return outcome.complete(value)
        }

        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onSegmentResults(segmentResults: Bundle) {
                if (terminated.get()) return
                segments.add(segmentResults)
            }
            override fun onEndOfSegmentedSession() {
                if (terminated.get()) return
                val text = segments.takeTextAndClose() ?: return
                completeTerminal(SessionOutcome.Result(text, audio.snapshot()))
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onResults(results: Bundle?) {
                if (terminated.get()) return
                val hadUsableSegment = segments.closeAndHadUsableSegment() ?: return
                val raw = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                val text = if (hadUsableSegment) "" else raw?.trim().orEmpty()
                completeTerminal(SessionOutcome.Result(text, audio.snapshot()))
            }
            override fun onError(error: Int) {
                if (terminated.get()) return
                val terminal = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        SessionOutcome.NoMatch(audio.snapshot())
                    else -> SessionOutcome.Error(
                        VoiceFailure(VoiceInputSupport.recognitionErrorMessage(error))
                    )
                }
                completeTerminal(terminal)
            }
        }
        val intent = VoiceInputSupport.bufferedRecognitionIntent(canonical, audio.audioSource)
        try {
            recognizer.setListener(listener)
            recognizer.startListening(intent)
        } catch (_: SecurityException) {
            throw VoiceFailure(VoiceInputSupport.PERMISSION_MESSAGE)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw VoiceFailure(VoiceInputSupport.ON_DEVICE_START_FAILURE_MESSAGE)
        }
        coroutineScope {
            val writer = launch(Dispatchers.IO) {
                try {
                    if (!writePcm(audio, plan, pcm, timing)) {
                        completeTerminal(SessionOutcome.NoRead)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    completeTerminal(SessionOutcome.NoRead)
                }
            }
            val deadline = launch {
                delay(
                    BufferedAudioPolicy.terminalTimeoutMs(
                        plan.writtenSamples, timing.terminalGraceMs, timing.maxTerminalTimeoutMs,
                    )
                )
                if (!terminated.get()) {
                    completeTerminal(SessionOutcome.OverallTimeout(audio.snapshot()))
                }
            }
            try {
                when (val terminal = outcome.await()) {
                    is SessionOutcome.Result -> {
                        val verified = BufferedAudioPolicy.isVerifiedRead(terminal.snapshot, plan)
                        if (verified) terminal.text else null
                    }
                    is SessionOutcome.NoMatch -> {
                        val verified = BufferedAudioPolicy.isVerifiedRead(terminal.snapshot, plan)
                        if (verified) "" else null
                    }
                    is SessionOutcome.Error -> throw terminal.failure
                    is SessionOutcome.OverallTimeout -> {
                        val verified = BufferedAudioPolicy.isVerifiedRead(terminal.snapshot, plan)
                        if (verified) {
                            throw VoiceFailure(VoiceInputSupport.CAPTURE_TIMEOUT_MESSAGE)
                        } else null
                    }
                    SessionOutcome.NoRead -> null
                }
            } finally {
                writer.cancel()
                deadline.cancel()
                terminated.set(true)
                segments.close()
            }
        }
    } finally {
        terminalGate?.set(true)
        segmentState?.close()
        pipe?.closeAll()
        runCatching { recognizer.cancel() }
        runCatching { recognizer.destroy() }
    }
}
private suspend fun writePcm(
    audio: BufferedPipe,
    plan: BufferedAudioPolicy.Plan,
    pcm: ShortArray,
    timing: BufferedRecognitionTiming,
): Boolean {
    val chunkSamples = maxOf(1, timing.chunkBytes / BufferedAudioPolicy.BYTES_PER_SAMPLE)
    val buffer = ByteArray(chunkSamples * BufferedAudioPolicy.BYTES_PER_SAMPLE)
    try {
        var sampleIndex = 0
        var lastProgressNs = System.nanoTime()
        while (sampleIndex < plan.writtenSamples) {
            currentCoroutineContext().ensureActive()
            val count = minOf(chunkSamples, plan.writtenSamples - sampleIndex)
            var byteCount = 0
            for (i in 0 until count) {
                val index = sampleIndex + i
                val value = if (index < plan.inputSamples) pcm[index].toInt() else 0
                buffer[byteCount++] = (value and 0xFF).toByte()
                buffer[byteCount++] = ((value shr 8) and 0xFF).toByte()
            }
            var offset = 0
            while (offset < byteCount) {
                currentCoroutineContext().ensureActive()
                val written = audio.writeNonBlocking(buffer, offset, byteCount - offset)
                if (written > 0) {
                    offset += written
                    lastProgressNs = System.nanoTime()
                } else if (written == BufferedPipe.WRITE_CLOSED) {
                    return false
                } else {
                    if (System.nanoTime() - lastProgressNs >= timing.writerStallMs * 1_000_000L) {
                        return false
                    }
                    delay(timing.writePollMs)
                }
            }
            sampleIndex += count
        }
        audio.closeWrite()
        // Fast ignored-input check even when the entire payload fit in the pipe.
        val eofNs = System.nanoTime()
        while (true) {
            currentCoroutineContext().ensureActive()
            val snapshot = audio.snapshot()
            if (snapshot != null && snapshot.totalWritten > snapshot.unread) {
                return true
            }
            if (System.nanoTime() - eofNs >= timing.writerStallMs * 1_000_000L) {
                return false
            }
            delay(timing.writePollMs)
        }
    } finally {
        buffer.fill(0)
    }
}
internal class BufferedPipe private constructor(
    val audioSource: ParcelFileDescriptor,
    private val evidenceSource: ParcelFileDescriptor,
    private val evidenceStream: ParcelFileDescriptor.AutoCloseInputStream,
    private val writeFd: FileDescriptor,
) {
    private val lock = Any()
    private var totalWritten = 0
    private var writeClosed = false
    private var closedAll = false

    fun writeNonBlocking(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
        if (writeClosed || closedAll) return WRITE_CLOSED
        try {
            val written = Os.write(writeFd, buffer, offset, length)
            if (written > 0) {
                totalWritten += written
                written
            } else WRITE_WOULD_BLOCK
        } catch (e: ErrnoException) {
            when (e.errno) {
                OsConstants.EAGAIN -> WRITE_WOULD_BLOCK
                OsConstants.EPIPE -> WRITE_CLOSED
                else -> throw e
            }
        }
    }

    fun closeWrite() {
        synchronized(lock) {
            if (writeClosed) return
            writeClosed = true
            runCatching { Os.close(writeFd) }
        }
    }

    fun snapshot(): PipeSnapshot? = synchronized(lock) {
        if (closedAll) return null
        val unread = try { evidenceStream.available() } catch (_: Throwable) { return null }
        if (unread < 0 || unread > totalWritten) return null
        PipeSnapshot(totalWritten, unread)
    }

    fun closeAll() {
        synchronized(lock) {
            if (closedAll) return
            closedAll = true
            if (!writeClosed) {
                writeClosed = true
                runCatching { Os.close(writeFd) }
            }
        }
        runCatching { audioSource.close() }
        runCatching { evidenceStream.close() }
        runCatching { evidenceSource.close() }
    }

    internal fun isEvidenceDescriptorValid(): Boolean = evidenceSource.fileDescriptor.valid()

    companion object {
        const val WRITE_WOULD_BLOCK = -1
        const val WRITE_CLOSED = -2

        fun create(): BufferedPipe {
            val fds = Os.pipe()
            val readFd = fds[0]
            val writeFd = fds[1]
            var audioSource: ParcelFileDescriptor? = null
            var evidenceSource: ParcelFileDescriptor? = null
            var evidenceStream: ParcelFileDescriptor.AutoCloseInputStream? = null
            try {
                val audio = ParcelFileDescriptor.dup(readFd)
                audioSource = audio
                val evidencePfd = ParcelFileDescriptor.dup(readFd)
                evidenceSource = evidencePfd
                val stream = ParcelFileDescriptor.AutoCloseInputStream(evidencePfd)
                evidenceStream = stream
                val flags = Os.fcntlInt(writeFd, OsConstants.F_GETFL, 0)
                Os.fcntlInt(writeFd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                return BufferedPipe(audio, evidencePfd, stream, writeFd)
            } catch (e: Throwable) {
                runCatching { evidenceStream?.close() }
                runCatching { evidenceSource?.close() }
                runCatching { audioSource?.close() }
                runCatching { Os.close(writeFd) }
                throw e
            } finally {
                runCatching { Os.close(readFd) }
            }
        }
    }
}
