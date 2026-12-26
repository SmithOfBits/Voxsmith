package com.smithofbits.voxsmith.voice

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private fun resultBundle(vararg hypotheses: String): Bundle = Bundle().apply {
    putStringArrayList(
        SpeechRecognizer.RESULTS_RECOGNITION,
        arrayListOf(*hypotheses),
    )
}

/**
 * Focused emulator/instrumentation checks for buffered recognition. Uses synthetic PCM and a
 * synthetic RecognitionService consumer; never opens a real microphone or real recognizer.
 */
@RunWith(AndroidJUnit4::class)
class BufferedRecognitionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val testTiming = BufferedRecognitionTiming(
        supportTimeoutMs = 2_000L,
        writerStallMs = 250L,
        terminalGraceMs = 100L,
        maxTerminalTimeoutMs = 750L,
        writePollMs = 5L,
    )

    private enum class FakeMode {
        CONSUME_ALL,
        IGNORE,
        PARTIAL_THEN_RESULT,
        READ_PARTIAL_SILENT,
        TRICKLE_READER,
        PARTIAL_CALLBACK_THEN_DRAIN,
        READ_ALL_NO_MATCH,
        READ_ALL_ERROR,
        READ_ALL_BLANK,
        READ_ALL_NULL_BUNDLE,
        READ_ALL_MISSING_LIST,
        RESULT_WITHOUT_READ,
        SCRIPTED_FULL_READ,
        SCRIPTED_NO_READ,
        SCRIPTED_PARTIAL_DRAIN,
    }

    private class FakeFactory(
        private val recognizer: FakeRecognizer,
        private val available: Boolean = true,
    ) : BufferedRecognizerFactory {
        val createCalls = AtomicInteger(0)
        override fun isOnDeviceAvailable(context: Context): Boolean = available
        override fun create(context: Context): BufferedRecognizer {
            createCalls.incrementAndGet()
            return recognizer
        }
    }

    private class FakeRecognizer(
        private val mainHandler: Handler,
        private val mode: FakeMode = FakeMode.CONSUME_ALL,
        private val installedLanguages: List<String> = listOf("en-US"),
        private val resultText: String = "hello world",
        private val partialReadBytes: Int = 8_000,
        private val withLifecycleCallbacks: Boolean = false,
        private val withPartialCallbacks: Boolean = false,
        private val callbackScript: ((RecognitionListener) -> Unit)? = null,
    ) : BufferedRecognizer {
        @Volatile
        var activeListener: RecognitionListener? = null
        val supportIntent = AtomicReference<Intent?>()
        val startIntent = AtomicReference<Intent?>()
        val started = AtomicBoolean(false)
        val supportChecks = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)
        val bytesRead = AtomicInteger(0)
        val sawEof = AtomicBoolean(false)
        val providerFdClosed = AtomicBoolean(false)
        private val providerFd = AtomicReference<ParcelFileDescriptor?>()
        private val reader = AtomicReference<Thread?>()

        override fun setListener(listener: RecognitionListener) {
            activeListener = listener
        }

        override fun checkRecognitionSupport(
            intent: Intent,
            executor: Executor,
            callback: RecognitionSupportCallback,
        ) {
            supportIntent.set(intent)
            supportChecks.incrementAndGet()
            executor.execute {
                callback.onSupportResult(
                    RecognitionSupport.Builder()
                        .setInstalledOnDeviceLanguages(installedLanguages)
                        .build()
                )
            }
        }

        override fun startListening(intent: Intent) {
            startIntent.set(intent)
            val passed = intent.getParcelableExtra(
                RecognizerIntent.EXTRA_AUDIO_SOURCE,
                ParcelFileDescriptor::class.java,
            )
            val owned = passed?.let { runCatching { ParcelFileDescriptor.dup(it.fileDescriptor) }.getOrNull() }
            providerFd.set(owned)
            started.set(true)
            if (owned == null) {
                postError(SpeechRecognizer.ERROR_CLIENT)
                return
            }
            when (mode) {
                FakeMode.IGNORE -> Unit
                FakeMode.RESULT_WITHOUT_READ -> postResults(resultText)
                FakeMode.CONSUME_ALL -> launchReader(owned, null) { postResults(resultText) }
                FakeMode.READ_ALL_NO_MATCH -> launchReader(owned, null) {
                    postError(SpeechRecognizer.ERROR_NO_MATCH)
                }
                FakeMode.READ_ALL_ERROR -> launchReader(owned, null) {
                    postError(SpeechRecognizer.ERROR_SERVER)
                }
                FakeMode.READ_ALL_BLANK -> launchReader(owned, null) { postResults("") }
                FakeMode.READ_ALL_NULL_BUNDLE -> launchReader(owned, null) {
                    postRawResults(null)
                }
                FakeMode.READ_ALL_MISSING_LIST -> launchReader(owned, null) {
                    postRawResults(Bundle())
                }
                FakeMode.PARTIAL_THEN_RESULT -> launchReader(owned, partialReadBytes) {
                    postResults(resultText)
                }
                FakeMode.READ_PARTIAL_SILENT -> launchReader(owned, partialReadBytes) {}
                FakeMode.TRICKLE_READER -> launchTrickleReader(owned)
                FakeMode.PARTIAL_CALLBACK_THEN_DRAIN -> launchLateDrainReader(owned, partialReadBytes)
                FakeMode.SCRIPTED_FULL_READ -> launchReader(owned, null) {
                    callbackScript?.invoke(requireNotNull(activeListener))
                }
                FakeMode.SCRIPTED_NO_READ -> mainHandler.post {
                    callbackScript?.invoke(requireNotNull(activeListener))
                }
                FakeMode.SCRIPTED_PARTIAL_DRAIN -> launchScriptedPartialDrainReader(owned, partialReadBytes)
            }
        }

        private fun launchReader(
            pfd: ParcelFileDescriptor,
            limit: Int?,
            onDone: () -> Unit,
        ) {
            val thread = Thread {
                var total = 0
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        val buffer = ByteArray(4_096)
                        while (true) {
                            val max = if (limit == null) buffer.size else minOf(buffer.size, limit - total)
                            if (max <= 0) break
                            val read = input.read(buffer, 0, max)
                            if (read < 0) {
                                sawEof.set(true)
                                break
                            }
                            if (read == 0) continue
                            total += read
                            bytesRead.set(total)
                        }
                    }
                } catch (_: Throwable) {
                    // Closing the read end during cleanup/cancellation is expected.
                } finally {
                    mainHandler.post { onDone() }
                }
            }
            reader.set(thread)
            thread.start()
        }

        private fun launchTrickleReader(pfd: ParcelFileDescriptor) {
            val thread = Thread {
                var total = 0
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        val buffer = ByteArray(4_096)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) {
                                sawEof.set(true)
                                break
                            }
                            if (read == 0) continue
                            total += read
                            bytesRead.set(total)
                            Thread.sleep(150)
                        }
                    }
                } catch (_: Throwable) {
                    // Cleanup cancels the trickling reader.
                }
            }
            reader.set(thread)
            thread.start()
        }

        private fun launchLateDrainReader(pfd: ParcelFileDescriptor, partialBytes: Int) {
            val thread = Thread {
                var total = 0
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        val buffer = ByteArray(4_096)
                        while (total < partialBytes) {
                            val max = minOf(buffer.size, partialBytes - total)
                            val read = input.read(buffer, 0, max)
                            if (read < 0) break
                            if (read == 0) continue
                            total += read
                            bytesRead.set(total)
                        }
                        Thread.sleep(50)
                        // Deliver the callback at partial consumption, then drain the rest late.
                        val bundle = Bundle().apply {
                            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(resultText))
                        }
                        activeListener?.onResults(bundle)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) {
                                sawEof.set(true)
                                break
                            }
                            if (read == 0) continue
                            total += read
                            bytesRead.set(total)
                        }
                    }
                } catch (_: Throwable) {
                    // Cleanup may close the pipe while the late drain is running.
                }
            }
            reader.set(thread)
            thread.start()
        }

        private fun launchScriptedPartialDrainReader(pfd: ParcelFileDescriptor, partialBytes: Int) {
            val thread = Thread {
                var total = 0
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        val buffer = ByteArray(4_096)
                        while (total < partialBytes) {
                            val max = minOf(buffer.size, partialBytes - total)
                            val read = input.read(buffer, 0, max)
                            if (read < 0) {
                                sawEof.set(true)
                                break
                            }
                            if (read == 0) continue
                            total += read
                            bytesRead.set(total)
                        }
                        if (total >= partialBytes) {
                            callbackScript?.invoke(requireNotNull(activeListener))
                        }
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) {
                                sawEof.set(true)
                                break
                            }
                            if (read == 0) continue
                            total += read
                            bytesRead.set(total)
                        }
                    }
                } catch (_: Throwable) {
                    // Closing the read end during cleanup/cancellation is expected.
                }
            }
            reader.set(thread)
            thread.start()
        }

        private fun postResults(text: String) {
            val bundle = resultBundle(text)
            mainHandler.post {
                if (withPartialCallbacks) {
                    activeListener?.onPartialResults(Bundle())
                }
                if (withLifecycleCallbacks) {
                    activeListener?.onReadyForSpeech(null)
                    activeListener?.onBeginningOfSpeech()
                    activeListener?.onEndOfSpeech()
                }
                activeListener?.onResults(bundle)
            }
        }

        private fun postRawResults(bundle: Bundle?) {
            mainHandler.post { activeListener?.onResults(bundle) }
        }

        private fun postError(error: Int) {
            mainHandler.post { activeListener?.onError(error) }
        }

        override fun cancel() {
            cancelCalls.incrementAndGet()
        }

        override fun destroy() {
            destroyCalls.incrementAndGet()
            providerFd.getAndSet(null)?.let { pfd ->
                runCatching { pfd.close() }
                providerFdClosed.set(true)
            }
        }

        fun awaitReaderFinished(timeoutMs: Long) {
            reader.get()?.join(timeoutMs)
        }
    }

    private fun syntheticPcm(
        preRollMs: Int = 200,
        voicedMs: Int = 1_000,
        trailingMs: Int = 1_000,
        amplitude: Short = 8_000,
    ): ShortArray {
        fun samples(ms: Int) = ms * BufferedAudioPolicy.SAMPLE_RATE / 1_000
        val pre = samples(preRollMs)
        val voiced = samples(voicedMs)
        val trailing = samples(trailingMs)
        val pcm = ShortArray(pre + voiced + trailing)
        for (i in pre until pre + voiced) {
            pcm[i] = if (((i - pre) / 16) % 2 == 0) amplitude else (-amplitude).toShort()
        }
        return pcm
    }

    private fun runBuffered(
        fake: FakeRecognizer,
        pcm: ShortArray = syntheticPcm(),
        language: String = "en-US",
        timing: BufferedRecognitionTiming = testTiming,
        available: Boolean = true,
    ): Result<String?> = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                recognizeBuffered(
                    context = context,
                    language = language,
                    pcm = pcm,
                    sampleCount = pcm.size,
                    factory = FakeFactory(fake, available),
                    timing = timing,
                )
            }
        }
    }

    @Test
    fun injectedConsumerReceivesPcmUntilEofAndReturnsTextThenCleansUp() {
        val pcm = syntheticPcm()
        val fake = FakeRecognizer(mainHandler, FakeMode.CONSUME_ALL)
        val outcome = runBuffered(fake, pcm = pcm)

        assertEquals("hello world", outcome.getOrThrow())
        assertTrue("Synthetic consumer should read to writer EOF", fake.sawEof.get())
        assertEquals(pcm.size * BufferedAudioPolicy.BYTES_PER_SAMPLE, fake.bytesRead.get())
        assertEquals(1, fake.supportChecks.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
        assertTrue("Provider descriptor should be closed", fake.providerFdClosed.get())
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, fake.supportIntent.get()?.action)
        assertEquals(
            "Provider ignored the segmented request and returned ordinary onResults",
            RecognizerIntent.EXTRA_AUDIO_SOURCE,
            fake.startIntent.get()?.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
        )
    }

    @Test
    fun installedLanguageIsCheckedBeforeAudioSourceIsProvided() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.CONSUME_ALL,
            installedLanguages = listOf("el-GR"),
        )
        val outcome = runBuffered(fake)

        val failure = outcome.exceptionOrNull()
        assertTrue("Expected VoiceFailure, got $failure", failure is VoiceFailure)
        assertTrue(failure?.message?.contains("isn't installed") == true)
        assertEquals(1, fake.supportChecks.get())
        assertNotNull(fake.supportIntent.get())
        assertFalse(
            "Support check must happen before an audio source PFD is attached",
            fake.supportIntent.get()!!.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE),
        )
        assertNull("startListening must not run for an uninstalled language", fake.startIntent.get())
        assertEquals(1, fake.destroyCalls.get())
    }

    @Test
    fun unavailableOnDeviceServiceFailsBeforeSupportOrAudioSource() {
        val fake = FakeRecognizer(mainHandler, FakeMode.CONSUME_ALL)
        val factory = FakeFactory(fake, available = false)
        val pcm = syntheticPcm()
        val outcome = runBlocking {
            withContext(Dispatchers.Main.immediate) {
                runCatching {
                    recognizeBuffered(
                        context = context,
                        language = "en-US",
                        pcm = pcm,
                        sampleCount = pcm.size,
                        factory = factory,
                        timing = testTiming,
                    )
                }
            }
        }
        assertTrue(outcome.exceptionOrNull() is VoiceFailure)
        assertEquals(0, factory.createCalls.get())
        assertEquals(0, fake.supportChecks.get())
        assertNull(fake.startIntent.get())
    }

    @Test
    fun ignoredAudioSourceReturnsNullQuicklyWithoutHanging() {
        val timing = testTiming.copy(
            writerStallMs = 200L,
            terminalGraceMs = 100L,
            maxTerminalTimeoutMs = 750L,
        )
        val cases = listOf(
            "large" to syntheticPcm(voicedMs = 1_000, trailingMs = 1_000),
            "small" to syntheticPcm(preRollMs = 50, voicedMs = 200, trailingMs = 900),
        )
        for ((label, pcm) in cases) {
            val fake = FakeRecognizer(mainHandler, FakeMode.IGNORE)
            val startedAt = SystemClock.uptimeMillis()
            val outcome = runBuffered(fake, pcm = pcm, timing = timing)
            val elapsed = SystemClock.uptimeMillis() - startedAt

            assertTrue("$label: ignored source must succeed with null", outcome.isSuccess)
            assertNull("$label: ignored source must return null", outcome.getOrNull())
            assertTrue("$label: ignored source took ${elapsed}ms", elapsed < 2_500L)
            assertEquals("$label: cleanup destroy", 1, fake.destroyCalls.get())
            assertEquals("$label: cleanup cancel", 1, fake.cancelCalls.get())
            val start = fake.startIntent.get()
            assertNotNull("$label: attempt still used the on-device service", start)
            assertNotNull(
                "$label: EXTRA_AUDIO_SOURCE must be attached",
                start!!.getParcelableExtra(
                    RecognizerIntent.EXTRA_AUDIO_SOURCE,
                    ParcelFileDescriptor::class.java,
                ),
            )
            fake.awaitReaderFinished(500)
        }
    }

    @Test
    fun partialReadReturnsNullEvenWhenProviderReturnsText() {
        val pcm = syntheticPcm(preRollMs = 100, voicedMs = 500, trailingMs = 900)
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.PARTIAL_THEN_RESULT,
            partialReadBytes = 8_000,
        )
        val outcome = runBuffered(fake, pcm = pcm)

        assertTrue(outcome.isSuccess)
        assertNull("Insufficient read evidence must not accept recognized text", outcome.getOrNull())
        assertTrue("Partial consumer should have read only its limit", fake.bytesRead.get() <= 8_000)
        assertEquals(1, fake.destroyCalls.get())
        fake.awaitReaderFinished(1_000)
    }

    @Test
    fun ignoredSmallInputFailsAtWriterStallBeforeTerminalTimeout() {
        val timing = testTiming.copy(
            writerStallMs = 200L,
            terminalGraceMs = 4_000L,
            maxTerminalTimeoutMs = 4_000L,
        )
        val pcm = syntheticPcm(preRollMs = 50, voicedMs = 200, trailingMs = 900)
        val fake = FakeRecognizer(mainHandler, FakeMode.IGNORE)
        val startedAt = SystemClock.uptimeMillis()
        val outcome = runBuffered(fake, pcm = pcm, timing = timing)
        val elapsed = SystemClock.uptimeMillis() - startedAt

        assertTrue(outcome.isSuccess)
        assertNull("Ignored small input must return null", outcome.getOrNull())
        assertTrue("EOF-no-read should decide near writerStallMs, took ${elapsed}ms", elapsed < 1_500L)
        assertEquals(1, fake.destroyCalls.get())
        fake.awaitReaderFinished(500)
    }

    @Test
    fun tricklingReaderIsBoundedByImmediateTerminalDeadline() {
        val timing = testTiming.copy(
            writerStallMs = 1_000L,
            terminalGraceMs = 100L,
            maxTerminalTimeoutMs = 400L,
            writePollMs = 10L,
        )
        val pcm = syntheticPcm()
        val fake = FakeRecognizer(mainHandler, FakeMode.TRICKLE_READER)
        val startedAt = SystemClock.uptimeMillis()
        val outcome = runBuffered(fake, pcm = pcm, timing = timing)
        val elapsed = SystemClock.uptimeMillis() - startedAt

        assertTrue(outcome.isSuccess)
        assertNull("Trickling partial reader must return null", outcome.getOrNull())
        assertTrue("Trickle should be bounded by maxTerminalTimeoutMs, took ${elapsed}ms", elapsed < 1_500L)
        assertTrue("Trickle should have read some bytes", fake.bytesRead.get() > 0)
        assertEquals(1, fake.destroyCalls.get())
        fake.awaitReaderFinished(1_000)
    }

    @Test
    fun partialReaderSilentStallReturnsNullWithinBoundedStall() {
        val pcm = syntheticPcm(preRollMs = 200, voicedMs = 2_000, trailingMs = 800)
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.READ_PARTIAL_SILENT,
            partialReadBytes = 8_000,
        )
        val startedAt = SystemClock.uptimeMillis()
        val outcome = runBuffered(fake, pcm = pcm)
        val elapsed = SystemClock.uptimeMillis() - startedAt

        assertTrue(outcome.isSuccess)
        assertNull("Partial reader that stops must return null", outcome.getOrNull())
        assertTrue("Stalled partial reader took ${elapsed}ms", elapsed < 2_000L)
        assertEquals(1, fake.destroyCalls.get())
        fake.awaitReaderFinished(1_000)
    }

    @Test
    fun lateDrainAfterCallbackDoesNotTurnPartialReadIntoSupersededEvidence() {
        val pcm = syntheticPcm(preRollMs = 100, voicedMs = 500, trailingMs = 900)
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.PARTIAL_CALLBACK_THEN_DRAIN,
            partialReadBytes = 8_000,
        )
        val outcome = runBuffered(fake, pcm = pcm)

        assertTrue(outcome.isSuccess)
        assertNull("Evidence must be snapshotted at callback time, not after late drain", outcome.getOrNull())
        fake.awaitReaderFinished(2_000)
        assertEquals(1, fake.destroyCalls.get())
    }

    @Test
    fun resultWithoutReadReturnsNull() {
        val fake = FakeRecognizer(mainHandler, FakeMode.RESULT_WITHOUT_READ)
        val outcome = runBuffered(fake)
        assertTrue(outcome.isSuccess)
        assertNull(outcome.getOrNull())
        assertEquals(1, fake.destroyCalls.get())
    }

    @Test
    fun verifiedReadWithNoMatchReturnsEmptyString() {
        val fake = FakeRecognizer(mainHandler, FakeMode.READ_ALL_NO_MATCH)
        val outcome = runBuffered(fake)
        assertEquals("", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
    }

    @Test
    fun verifiedReadWithBlankResultsReturnsEmptyString() {
        val fake = FakeRecognizer(mainHandler, FakeMode.READ_ALL_BLANK)
        val outcome = runBuffered(fake)
        assertEquals("", outcome.getOrThrow())
        assertEquals(1, fake.destroyCalls.get())
    }

    @Test
    fun providerErrorAfterReadThrowsVoiceFailure() {
        val fake = FakeRecognizer(mainHandler, FakeMode.READ_ALL_ERROR)
        val outcome = runBuffered(fake)
        val failure = outcome.exceptionOrNull()
        assertTrue("Expected VoiceFailure, got $failure", failure is VoiceFailure)
        assertFalse(failure?.message.isNullOrBlank())
        assertEquals(1, fake.destroyCalls.get())
    }

    @Test
    fun cancellationPropagatesAndCleansUpWriterAndRecognizer() = runBlocking {
        val fake = FakeRecognizer(mainHandler, FakeMode.IGNORE)
        val slowTiming = BufferedRecognitionTiming(
            supportTimeoutMs = 2_000L,
            writerStallMs = 10_000L,
            terminalGraceMs = 10_000L,
            maxTerminalTimeoutMs = 20_000L,
            writePollMs = 10L,
        )
        val pcm = syntheticPcm()
        withContext(Dispatchers.Main.immediate) {
            val deferred = async {
                recognizeBuffered(
                    context = context,
                    language = "en-US",
                    pcm = pcm,
                    sampleCount = pcm.size,
                    factory = FakeFactory(fake),
                    timing = slowTiming,
                )
            }
            withTimeout(3_000) {
                while (!fake.started.get()) delay(5)
            }
            deferred.cancel()
            deferred.join()
            val outcome = runCatching { deferred.await() }
            assertTrue(
                "Expected CancellationException, got ${outcome.exceptionOrNull()}",
                outcome.exceptionOrNull() is CancellationException,
            )
        }
        assertEquals(1, fake.cancelCalls.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(0, fake.bytesRead.get())
        assertTrue(fake.providerFdClosed.get())
    }

    @Test
    fun originalListenIntentIsUnchangedAndBufferedIntentOnlyAddsAudioSource() {
        val base = VoiceInputSupport.baseRecognitionIntent("en-US")
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, base.action)
        assertEquals(
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            base.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
        )
        assertEquals("en-US", base.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertTrue(base.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertEquals(1, base.getIntExtra(RecognizerIntent.EXTRA_MAX_RESULTS, -1))
        assertFalse(base.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE))
        assertFalse(base.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
        assertFalse(base.hasExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS))
        assertFalse(base.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT))
        assertFalse(base.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING))
        assertFalse(base.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE))

        val fake = FakeRecognizer(mainHandler, FakeMode.CONSUME_ALL)
        val outcome = runBuffered(fake)
        assertEquals("hello world", outcome.getOrThrow())
        val buffered = requireNotNull(fake.startIntent.get())
        val support = requireNotNull(fake.supportIntent.get())
        assertFalse(support.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE))
        assertFalse(support.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION))
        assertFalse(support.hasExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS))
        assertEquals(base.action, buffered.action)
        assertEquals(
            base.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
            buffered.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
        )
        assertEquals(
            base.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE),
            buffered.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE),
        )
        assertEquals(
            base.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false),
            buffered.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false),
        )
        assertEquals(
            base.getIntExtra(RecognizerIntent.EXTRA_MAX_RESULTS, -1),
            buffered.getIntExtra(RecognizerIntent.EXTRA_MAX_RESULTS, -1),
        )
        assertEquals(
            1,
            buffered.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, -1),
        )
        assertEquals(
            AudioFormat.ENCODING_PCM_16BIT,
            buffered.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, -1),
        )
        assertEquals(
            16_000,
            buffered.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, -1),
        )
        assertNotNull(
            buffered.getParcelableExtra(
                RecognizerIntent.EXTRA_AUDIO_SOURCE,
                ParcelFileDescriptor::class.java,
            )
        )
        assertEquals(
            "Buffered recognition requests an audio-source segmented session",
            RecognizerIntent.EXTRA_AUDIO_SOURCE,
            buffered.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
        )
        assertFalse(
            "Segmented audio-source recognition must not request partial results",
            buffered.hasExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS),
        )
    }

    @Test
    fun realPipeAvailableMatchesUnreadBytesAndCleanupClosesDescriptors() {
        val pipe = BufferedPipe.create()
        val consumer = ParcelFileDescriptor.AutoCloseInputStream(
            ParcelFileDescriptor.dup(pipe.audioSource.fileDescriptor)
        )
        try {
            val payload = ByteArray(300) { (it and 0xFF).toByte() }
            var offset = 0
            while (offset < payload.size) {
                val wrote = pipe.writeNonBlocking(payload, offset, payload.size - offset)
                assertTrue("Nonblocking pipe write should progress", wrote > 0)
                offset += wrote
            }
            val initial = requireNotNull(pipe.snapshot())
            assertEquals(300, initial.totalWritten)
            assertEquals(300, initial.unread)
            assertEquals(
                "FileInputStream.available() on a pipe should reflect FIONREAD",
                300,
                consumer.available(),
            )

            val first = ByteArray(40)
            assertEquals(40, consumer.read(first))
            val afterRead = requireNotNull(pipe.snapshot())
            assertEquals(300, afterRead.totalWritten)
            assertEquals(260, afterRead.unread)
            assertEquals(260, consumer.available())

            pipe.closeWrite()
            val remainder = consumer.readBytes()
            assertEquals(260, remainder.size)
            assertEquals(-1, consumer.read())
            val afterEof = requireNotNull(pipe.snapshot())
            assertEquals(300, afterEof.totalWritten)
            assertEquals(0, afterEof.unread)
        } finally {
            runCatching { consumer.close() }
            pipe.closeAll()
        }
        assertNull("Closed pipe must report ambiguous/no snapshot", pipe.snapshot())
        assertFalse("ParcelFileDescriptor should be closed", pipe.audioSource.fileDescriptor.valid())
        assertFalse("Retained evidence descriptor should be closed", pipe.isEvidenceDescriptorValid())

        // Repeated closes must remain idempotent and leave descriptors invalidated.
        pipe.closeAll()
        runCatching { consumer.close() }
        assertNull(pipe.snapshot())
        assertFalse(pipe.audioSource.fileDescriptor.valid())
        assertFalse(pipe.isEvidenceDescriptorValid())
    }

    @Test
    fun ordinaryLifecycleAndPartialCallbacksReturnFinalTextAndCleanUp() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.CONSUME_ALL,
            withLifecycleCallbacks = true,
            withPartialCallbacks = true,
        )
        val outcome = runBuffered(fake)

        assertEquals("hello world", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
        assertTrue(fake.providerFdClosed.get())
    }

    @Test
    fun verifiedReadBlankNullMissingListAndNoMatchResultsReturnEmptyString() {
        val modes = listOf(
            FakeMode.READ_ALL_BLANK,
            FakeMode.READ_ALL_NULL_BUNDLE,
            FakeMode.READ_ALL_MISSING_LIST,
            FakeMode.READ_ALL_NO_MATCH,
        )
        for (mode in modes) {
            val fake = FakeRecognizer(mainHandler, mode)
            val outcome = runBuffered(fake)

            assertEquals("$mode should return empty string", "", outcome.getOrThrow())
            assertTrue("$mode should consume input to EOF", fake.sawEof.get())
            assertEquals("$mode cleanup destroy", 1, fake.destroyCalls.get())
            assertEquals("$mode cleanup cancel", 1, fake.cancelCalls.get())
        }
    }

    @Test
    fun partialCallbacksWithMissingListOrdinaryResultStayBlankNotActionable() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                repeat(24) { index ->
                    listener.onPartialResults(resultBundle("hidden partial $index"))
                }
                listener.onResults(Bundle())
            },
        )
        val outcome = runBuffered(fake)

        assertEquals("", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun segmentedResultsTrimTopHypothesesJoinInOrderAndFinalizeOnEnd() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onPartialResults(resultBundle("hidden partial"))
                listener.onSegmentResults(resultBundle("  alpha  ", "alternative"))
                listener.onSegmentResults(resultBundle("", "hidden blank"))
                listener.onSegmentResults(Bundle())
                listener.onSegmentResults(resultBundle("   "))
                listener.onSegmentResults(resultBundle(" beta ", "other"))
                listener.onSegmentResults(resultBundle("gamma"))
                listener.onEndOfSegmentedSession()
            },
        )
        val outcome = runBuffered(fake)

        assertEquals("alpha beta gamma", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun blankSegmentsAndPartialOnlyOrEmptyEndReturnVerifiedBlank() {
        val partialOnly: (RecognitionListener) -> Unit = { listener ->
            listener.onPartialResults(resultBundle("hidden partial"))
            listener.onEndOfSegmentedSession()
        }
        val blankSegments: (RecognitionListener) -> Unit = { listener ->
            listener.onSegmentResults(resultBundle(""))
            listener.onSegmentResults(resultBundle("   ", "hidden blank"))
            listener.onSegmentResults(Bundle())
            listener.onEndOfSegmentedSession()
        }
        val emptyEnd: (RecognitionListener) -> Unit = { listener ->
            listener.onEndOfSegmentedSession()
        }
        for (script in listOf(partialOnly, blankSegments, emptyEnd)) {
            val fake = FakeRecognizer(
                mainHandler,
                FakeMode.SCRIPTED_FULL_READ,
                callbackScript = script,
            )
            val outcome = runBuffered(fake)

            assertEquals("", outcome.getOrThrow())
            assertTrue(fake.sawEof.get())
            assertEquals(1, fake.destroyCalls.get())
            assertEquals(1, fake.cancelCalls.get())
        }
    }

    @Test
    fun segmentedEndRequiresVerifiedSnapshotEvenWithTextAndLateDrainCannotFixIt() {
        val unreadPcm = syntheticPcm(preRollMs = 50, voicedMs = 200, trailingMs = 900)
        val unreadFake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_NO_READ,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("hello"))
                listener.onEndOfSegmentedSession()
            },
        )
        val unreadOutcome = runBuffered(unreadFake, pcm = unreadPcm)
        assertTrue(unreadOutcome.isSuccess)
        assertNull("Unread segmented result must not accept text", unreadOutcome.getOrNull())
        assertEquals(1, unreadFake.destroyCalls.get())
        assertEquals(1, unreadFake.cancelCalls.get())

        val partialPcm = syntheticPcm(preRollMs = 100, voicedMs = 500, trailingMs = 900)
        val partialFake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_PARTIAL_DRAIN,
            partialReadBytes = 8_000,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("hello"))
                listener.onEndOfSegmentedSession()
            },
        )
        val partialOutcome = runBuffered(partialFake, pcm = partialPcm)
        assertTrue(partialOutcome.isSuccess)
        assertNull("Partial-read segmented end must not accept text", partialOutcome.getOrNull())
        assertTrue(partialFake.bytesRead.get() >= 8_000)
        partialFake.awaitReaderFinished(2_000)
        assertEquals(1, partialFake.destroyCalls.get())
    }

    @Test
    fun segmentThenErrorBeforeEndFailsWithoutReturningSegmentText() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("hello"))
                listener.onError(SpeechRecognizer.ERROR_SERVER)
            },
        )
        val outcome = runBuffered(fake)

        val failure = outcome.exceptionOrNull()
        assertTrue("Expected VoiceFailure, got $failure", failure is VoiceFailure)
        assertFalse(failure?.message.isNullOrBlank())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun segmentsWithoutEndTimeOutInsteadOfReturningSegmentText() {
        val timing = testTiming.copy(
            terminalGraceMs = 50L,
            maxTerminalTimeoutMs = 500L,
        )
        val pcm = syntheticPcm(preRollMs = 50, voicedMs = 200, trailingMs = 900)
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("hello"))
            },
        )
        val startedAt = SystemClock.uptimeMillis()
        val outcome = runBuffered(fake, pcm = pcm, timing = timing)
        val elapsed = SystemClock.uptimeMillis() - startedAt
        val failure = outcome.exceptionOrNull()
        assertTrue("Expected timeout VoiceFailure, got $failure", failure is VoiceFailure)
        assertFalse(failure?.message.isNullOrBlank())
        assertTrue("Segmented timeout took ${elapsed}ms", elapsed < 2_000L)
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun cancellationAfterSegmentBeforeEndDoesNotReturnSuccess() = runBlocking {
        val segmentDelivered = AtomicBoolean(false)
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("hello"))
                segmentDelivered.set(true)
            },
        )
        val slowTiming = BufferedRecognitionTiming(
            supportTimeoutMs = 2_000L,
            writerStallMs = 10_000L,
            terminalGraceMs = 10_000L,
            maxTerminalTimeoutMs = 20_000L,
            writePollMs = 10L,
        )
        val pcm = syntheticPcm()
        withContext(Dispatchers.Main.immediate) {
            val deferred = async {
                recognizeBuffered(
                    context = context,
                    language = "en-US",
                    pcm = pcm,
                    sampleCount = pcm.size,
                    factory = FakeFactory(fake),
                    timing = slowTiming,
                )
            }
            withTimeout(3_000) {
                while (!segmentDelivered.get()) delay(5)
            }
            deferred.cancel()
            deferred.join()
            val outcome = runCatching { deferred.await() }
            assertTrue(
                "Expected CancellationException, got ${outcome.exceptionOrNull()}",
                outcome.exceptionOrNull() is CancellationException,
            )
        }
        assertEquals(1, fake.cancelCalls.get())
        assertEquals(1, fake.destroyCalls.get())
        assertTrue(fake.providerFdClosed.get())
    }

    @Test
    fun lateAndDuplicateCallbacksAfterSegmentedEndAreInert() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("first"))
                listener.onSegmentResults(resultBundle("second"))
                listener.onEndOfSegmentedSession()
                listener.onSegmentResults(resultBundle("late segment"))
                listener.onEndOfSegmentedSession()
                listener.onPartialResults(resultBundle("late partial"))
                listener.onResults(resultBundle("late ordinary"))
                listener.onError(SpeechRecognizer.ERROR_SERVER)
            },
        )
        val outcome = runBuffered(fake)

        assertEquals("first second", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun lateSegmentedCallbacksAfterOrdinaryResultAreInert() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onResults(resultBundle("ordinary success"))
                listener.onSegmentResults(resultBundle("late segment"))
                listener.onEndOfSegmentedSession()
                listener.onResults(resultBundle("late ordinary"))
                listener.onError(SpeechRecognizer.ERROR_SERVER)
            },
        )
        val outcome = runBuffered(fake)

        assertEquals("ordinary success", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun usableSegmentsThenOrdinaryResultsFailClosedToBlank() {
        val fake = FakeRecognizer(
            mainHandler,
            FakeMode.SCRIPTED_FULL_READ,
            callbackScript = { listener ->
                listener.onSegmentResults(resultBundle("hidden usable"))
                listener.onResults(resultBundle("hidden ordinary"))
            },
        )
        val outcome = runBuffered(fake)

        assertEquals("", outcome.getOrThrow())
        assertTrue(fake.sawEof.get())
        assertEquals(1, fake.destroyCalls.get())
        assertEquals(1, fake.cancelCalls.get())
    }

    @Test
    fun segmentedAggregateLimitCountsUtf16UnitsIncludingSpaces() {
        val first = "😀".repeat(1024)
        val exact = first + " " + "b".repeat(2047)
        val over = first + " " + "b".repeat(2048)
        assertEquals(4096, exact.length)
        assertEquals(4097, over.length)
        val cases = listOf(
            listOf(first, "b".repeat(2047)) to exact,
            listOf(first, "b".repeat(2048)) to "",
        )
        for ((segments, expected) in cases) {
            val fake = FakeRecognizer(
                mainHandler,
                FakeMode.SCRIPTED_FULL_READ,
                callbackScript = { listener ->
                    for (segment in segments) {
                        listener.onSegmentResults(resultBundle(segment))
                    }
                    listener.onEndOfSegmentedSession()
                },
            )
            val outcome = runBuffered(fake)

            assertEquals(expected, outcome.getOrThrow())
            assertTrue(fake.sawEof.get())
            assertEquals(1, fake.destroyCalls.get())
            assertEquals(1, fake.cancelCalls.get())
        }
    }
}
