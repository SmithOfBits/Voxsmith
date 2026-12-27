package com.smithofbits.voxsmith.voice

import android.app.Instrumentation
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.VoiceFailure
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyPlaybackInstrumentedTest {
    private class Probe {
        val started = AtomicBoolean()
        val completed = AtomicBoolean()
        val failed = AtomicReference<VoiceFailure?>()
        val onStartedCount = AtomicInteger()
        val failedCount = AtomicInteger()
        val startedAt = AtomicLong()
        val completedAt = AtomicLong()
    }

    private class Started(val playback: ReplyPlayback, val fd: FileDescriptor)

    private data class ChunkEvent(val text: String, val completed: Boolean)

    @Before
    fun emulatorOnly() = assumeTrue("API 37 emulator only", Build.VERSION.SDK_INT == 37 && isEmulator())

    @Test
    fun silentPlaybackStaysOnSpeakerPastSixSecondsAndCompletionClosesSink() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val speakerId = requireNotNull(manager.getAvailableCommunicationDevices()
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) {
            "No built-in speaker route"
        }.id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var callAudio: AndroidCallAudio? = null
        var started: Started? = null
        try {
            scenario.onActivity { }
            var selected = false
            lateinit var call: AndroidCallAudio
            inst.runOnMainSync {
                call = AndroidCallAudio(context)
                call.acquire { }
                selected = call.select(speakerId)
            }
            callAudio = call
            inst.waitForIdleSync()
            assertTrue("Speaker should select", selected)
            assertTrue("Speaker should activate", waitUntil(inst, 3_000) { manager.communicationDevice?.id == speakerId })

            val probe = Probe()
            val run = startPlayback(
                inst, communicationAttributes(), probe,
                seconds = 9, beforePlayback = { call.beforePlayback() },
            )
            started = run
            assertTrue("Playback should start", waitUntil(inst, 5_000) { probe.started.get() || probe.failed.get() != null })
            assertNull("Playback failed", probe.failed.get())
            val startAt = probe.startedAt.get()
            assertTrue("Playback should reach 7s", waitUntil(inst, 10_000) {
                SystemClock.uptimeMillis() >= startAt + 7_000 || probe.completed.get() || probe.failed.get() != null
            })
            assertNull("Playback failed early", probe.failed.get())
            assertFalse("Completion must wait for playback end", probe.completed.get())
            assertEquals("Call mode should remain", AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            assertEquals("Speaker route should remain", speakerId, manager.communicationDevice?.id)
            assertTrue("Playback should complete", waitUntil(inst, 8_000) { probe.completed.get() || probe.failed.get() != null })
            assertNull("Playback failed", probe.failed.get())
            assertTrue("Completion callback missing", probe.completed.get())
            assertTrue("Completion should follow playback", probe.completedAt.get() - startAt >= 8_000)
            assertFalse("Completed playback should close sink", run.fd.valid())
        } finally {
            cleanup(inst, started, callAudio)
            scenario.close()
        }
    }

    @Test
    fun releaseBeforePreparedCancelsPlaybackAndClosesSink() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        var started: Started? = null
        try {
            val run = startPlayback(
                inst, communicationAttributes(), probe,
                seconds = 1, release = true,
            )
            started = run
            assertFalse("Released playback must not start or complete", waitUntil(inst, 500) {
                probe.started.get() || probe.completed.get() || probe.failed.get() != null
            })
            assertFalse("Released sink should close", run.fd.valid())
        } finally {
            cleanup(inst, started)
        }
    }

    @Test
    fun bluetoothRecoveryWithoutActiveOutputPlaybackReturnsFalse() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val confirmCalls = AtomicInteger()
        var output: AndroidVoiceOutput? = null
        var handled = true
        try {
            inst.runOnMainSync {
                val created = AndroidVoiceOutput(context)
                output = created
                handled = created.recoverBluetoothPlayback {
                    confirmCalls.incrementAndGet()
                }
            }
            assertFalse("No active output playback should not be handled", handled)
            assertEquals("Confirmation must not run without playback", 0, confirmCalls.get())
        } finally {
            val created = output
            if (created != null) inst.runOnMainSync { created.close() }
        }
    }

    @Test
    fun emptyAndOversizedSinksFailWithoutPlayback() {
        val inst = InstrumentationRegistry.getInstrumentation()
        for (oversized in listOf(false, true)) {
            val probe = Probe()
            var started: Started? = null
            try {
                val run = startPlayback(
                    inst, communicationAttributes(), probe,
                    adjust = { if (oversized) Os.ftruncate(it.fileDescriptor, ReplyPlayback.MAX_AUDIO_BYTES + 1) },
                )
                started = run
                val label = if (oversized) "Oversized" else "Empty"
                assertNotNull("$label sink should fail", probe.failed.get())
                assertFalse("$label sink must not play", probe.started.get())
                assertFalse("$label sink must not complete", probe.completed.get())
                assertFalse("$label sink should close", run.fd.valid())
            } finally {
                cleanup(inst, started)
            }
        }
    }

    @Test
    fun beforePlaybackFailureFailsPlaybackAndClosesSink() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val called = AtomicBoolean()
        val rejection = VoiceFailure("Route rejected")
        var started: Started? = null
        try {
            val run = startPlayback(
                inst, communicationAttributes(), probe,
                seconds = 1,
                beforePlayback = {
                    called.set(true)
                    throw rejection
                },
            )
            started = run
            assertTrue("Playback should report result", waitUntil(inst, 5_000) {
                probe.failed.get() != null || probe.completed.get()
            })
            assertTrue("beforePlayback should run", called.get())
            assertSame(rejection, probe.failed.get())
            assertFalse("Rejected playback must not start", probe.started.get())
            assertFalse("Rejected playback must not complete", probe.completed.get())
            assertFalse("Rejected sink should close", run.fd.valid())
        } finally {
            cleanup(inst, started)
        }
    }

    @Test
    fun delayedBeforePlaybackWaitsThenStartsActualPlayerOnce() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val entered = AtomicBoolean()
        val duplicateCallback = AtomicBoolean()
        val calls = AtomicInteger()
        var started: Started? = null
        try {
            val run = startPlayback(
                inst, communicationAttributes(), probe,
                seconds = 1,
                beforePlayback = {
                    calls.incrementAndGet()
                    entered.set(true)
                    gate.await()
                },
            )
            started = run
            assertTrue("beforePlayback should wait", waitUntil(inst, 2_000) { entered.get() })
            assertEquals("One route request while waiting", 1, calls.get())
            inst.runOnMainSync {
                run.playback.start(
                    onCompleted = { duplicateCallback.set(true) },
                    onFailed = { duplicateCallback.set(true) },
                )
            }
            assertFalse("Player must not start before route confirmation", waitUntil(inst, 300) {
                probe.onStartedCount.get() > 0 || probe.completed.get() || probe.failedCount.get() > 0
            })
            gate.complete(Unit)
            assertTrue("Playback should start after confirmation", waitUntil(inst, 5_000) {
                probe.onStartedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            assertNull(probe.failed.get())
            assertEquals("Route check should run once", 1, calls.get())
            assertTrue("Playback should complete", waitUntil(inst, 5_000) {
                probe.completed.get() || probe.failedCount.get() > 0
            })
            assertTrue("Completion callback missing", probe.completed.get())
            assertEquals("Start callback should run once", 1, probe.onStartedCount.get())
            assertEquals("Route check should stay single", 1, calls.get())
            assertFalse("Duplicate start callbacks must be ignored", duplicateCallback.get())
            assertFalse("Completed playback should close sink", run.fd.valid())
        } finally {
            gate.complete(Unit)
            cleanup(inst, started)
        }
    }

    @Test
    fun releaseWhileAwaitingRouteConfirmationCancelsWithoutCallbacks() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val entered = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val calls = AtomicInteger()
        var started: Started? = null
        try {
            val run = startPlayback(
                inst, communicationAttributes(), probe,
                seconds = 1,
                beforePlayback = {
                    calls.incrementAndGet()
                    entered.set(true)
                    try {
                        gate.await()
                    } catch (e: CancellationException) {
                        cancelled.set(true)
                        throw e
                    }
                },
            )
            started = run
            assertTrue("beforePlayback should wait", waitUntil(inst, 2_000) { entered.get() })
            inst.runOnMainSync { run.playback.release() }
            assertFalse("Released sink should close", run.fd.valid())
            assertTrue("Pending route wait should be canceled", waitUntil(inst, 1_000) { cancelled.get() })
            gate.complete(Unit)
            assertFalse("Released playback must not start, complete, or fail", waitUntil(inst, 400) {
                probe.onStartedCount.get() > 0 || probe.started.get() || probe.completed.get() ||
                    probe.failedCount.get() > 0
            })
            assertEquals("Route check should stay single", 1, calls.get())
        } finally {
            gate.complete(Unit)
            cleanup(inst, started)
        }
    }

    @Test
    fun beforePlaybackFailureAfterSuspensionFailsOnceAndClosesSink() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val entered = AtomicBoolean()
        val rejection = VoiceFailure("Route rejected after wait")
        var started: Started? = null
        try {
            val run = startPlayback(
                inst, communicationAttributes(), probe,
                seconds = 1,
                beforePlayback = {
                    entered.set(true)
                    gate.await()
                    throw rejection
                },
            )
            started = run
            assertTrue("beforePlayback should wait", waitUntil(inst, 2_000) { entered.get() })
            assertFalse("No callback before failure", waitUntil(inst, 300) {
                probe.onStartedCount.get() > 0 || probe.completed.get() || probe.failedCount.get() > 0
            })
            gate.complete(Unit)
            assertTrue("Failure should be delivered", waitUntil(inst, 5_000) {
                probe.failedCount.get() > 0 || probe.completed.get()
            })
            assertSame(rejection, probe.failed.get())
            assertEquals("Failure should be delivered once", 1, probe.failedCount.get())
            assertFalse("Failed playback must not start", probe.started.get())
            assertEquals("Failed playback must not invoke onStarted", 0, probe.onStartedCount.get())
            assertFalse("Failed playback must not complete", probe.completed.get())
            assertFalse("Failed sink should close", run.fd.valid())
            assertFalse("Failure must not repeat or start late", waitUntil(inst, 200) {
                probe.failedCount.get() > 1 || probe.onStartedCount.get() > 0 ||
                    probe.completed.get() || probe.started.get()
            })
        } finally {
            gate.complete(Unit)
            cleanup(inst, started)
        }
    }

    @Test
    fun speechQueueKeepsSpeakerAndCleansChunksAcrossConsecutivePlaybacks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val speakerId = requireNotNull(manager.getAvailableCommunicationDevices()
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) {
            "No built-in speaker route"
        }.id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { }
            runBlocking {
                withContext(Dispatchers.Main.immediate) {
                    val events = ArrayList<ChunkEvent>()
                    val startedEvents = ArrayList<String>()
                    val chunks = ArrayList<SilentSpeechChunk>()
                    val callAudio = AndroidCallAudio(context)
                    var queue: SpeechQueue? = null
                    var feeder: Job? = null
                    var lost = false
                    try {
                        callAudio.acquire { lost = true }
                        assertTrue("Speaker should select", callAudio.select(speakerId))
                        val texts = listOf(
                            "Android playback stays on the selected speaker — πρώτη πρόταση.",
                            "Δεύτερη πρόταση με σημεία στίξης; Second sentence!",
                            "Τρίτη πρόταση… final bounded chunk.",
                        )
                        val blocks = Channel<String?>()
                        val completed = Channel<Unit>(1)
                        val speechQueue = SpeechQueue { text ->
                            SilentSpeechChunk(
                                seconds = 1,
                                beforePlayback = {
                                    callAudio.beforePlayback()
                                    if (manager.communicationDevice?.id != speakerId ||
                                        callAudio.selected.value != speakerId ||
                                        manager.mode != AudioManager.MODE_IN_COMMUNICATION
                                    ) throw VoiceFailure("Selected speaker route was lost")
                                    events.add(ChunkEvent(text, completed = false))
                                },
                                onStarted = { startedEvents.add(text) },
                                onCompleted = {
                                    events.add(ChunkEvent(text, completed = true))
                                    completed.trySend(Unit)
                                },
                            ).also { chunks.add(it) }
                        }
                        queue = speechQueue
                        feeder = launch {
                            for (text in texts) {
                                blocks.send(text)
                                completed.receive()
                            }
                            blocks.send(null)
                        }
                        withTimeout(12_000) {
                            speechQueue.speak(next = { blocks.receive() })
                        }
                        feeder.join()

                        val expected = texts.flatMap {
                            listOf(ChunkEvent(it, completed = false), ChunkEvent(it, completed = true))
                        }
                        assertEquals("Chunk playback order", expected, events)
                        assertEquals("Chunk start order", texts, startedEvents)
                        assertEquals("Chunk count", texts.size, chunks.size)
                        for (chunk in chunks) {
                            assertNotNull("Chunk sink should open", chunk.fd)
                            assertFalse("Chunk sink should close", chunk.fd?.valid() ?: true)
                        }
                        assertEquals("Speaker selection", speakerId, callAudio.selected.value)
                        assertEquals("Call mode", AudioManager.MODE_IN_COMMUNICATION, manager.mode)
                        assertEquals("Speaker route", speakerId, manager.communicationDevice?.id)
                        assertFalse("Call audio should not be lost", lost)
                    } finally {
                        runCatching { feeder?.cancel() }
                        runCatching { queue?.stop() }
                        chunks.forEach { runCatching { it.release() } }
                        runCatching { callAudio.release() }
                    }
                }
            }
        } finally {
            scenario.close()
        }
    }

    private inner class SilentSpeechChunk(
        private val seconds: Int,
        private val beforePlayback: suspend () -> Unit,
        private val onCompleted: () -> Unit,
        private val onStarted: () -> Unit = {},
    ) : SpeechChunk {
        private var playback: ReplyPlayback? = null
        var fd: FileDescriptor? = null

        override suspend fun synthesize() {
            val created = ReplyPlayback(
                attributes = communicationAttributes(),
                onStarted = onStarted,
                beforePlayback = beforePlayback,
            )
            playback = created
            val sink = created.openSink() ?: error("Chunk sink unavailable")
            fd = sink.fileDescriptor
            writeSilentWav(sink, seconds)
        }

        override suspend fun play() {
            val current = playback ?: error("Chunk played before synthesis")
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { current.release() }
                current.start(
                    onCompleted = {
                        onCompleted()
                        if (continuation.isActive) continuation.resume(Unit)
                    },
                    onFailed = { failure ->
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    },
                )
            }
        }

        override fun release() {
            playback?.release()
        }
    }

    private fun startPlayback(
        inst: Instrumentation,
        attributes: AudioAttributes,
        probe: Probe,
        seconds: Int = 0,
        release: Boolean = false,
        beforePlayback: suspend () -> Unit = {},
        adjust: (ParcelFileDescriptor) -> Unit = {},
    ): Started {
        lateinit var fd: FileDescriptor
        lateinit var reply: ReplyPlayback
        inst.runOnMainSync {
            reply = ReplyPlayback(
                attributes = attributes,
                onStarted = { probe.onStartedCount.incrementAndGet() },
                beforePlayback = {
                    beforePlayback()
                    probe.startedAt.set(SystemClock.uptimeMillis())
                    probe.started.set(true)
                },
            )
            val sink = requireNotNull(reply.openSink())
            fd = sink.fileDescriptor
            if (seconds > 0) writeSilentWav(sink, seconds)
            adjust(sink)
            reply.start(
                onCompleted = { probe.completedAt.set(SystemClock.uptimeMillis()); probe.completed.set(true) },
                onFailed = {
                    probe.failed.set(it)
                    probe.failedCount.incrementAndGet()
                },
            )
            if (release) reply.release()
        }
        return Started(reply, fd)
    }

    private fun cleanup(inst: Instrumentation, started: Started?, callAudio: AndroidCallAudio? = null) {
        inst.runOnMainSync {
            runCatching { started?.playback?.release() }
            runCatching { callAudio?.release() }
        }
        inst.waitForIdleSync()
    }

    private fun communicationAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun writeSilentWav(sink: ParcelFileDescriptor, seconds: Int) {
        val dataBytes = seconds * 16_000
        val bytes = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(1.toShort())
            .putInt(8_000).putInt(16_000).putShort(2.toShort()).putShort(16.toShort())
            .put("data".toByteArray()).putInt(dataBytes).array()
        val fd = sink.fileDescriptor
        var offset = 0
        while (offset < bytes.size) {
            val written = Os.write(fd, bytes, offset, bytes.size - offset)
            if (written <= 0) error("short WAV write")
            offset += written
        }
    }

    private fun waitUntil(inst: Instrumentation, timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            inst.waitForIdleSync()
            if (condition()) return true
            if (SystemClock.uptimeMillis() >= deadline) return false
            Thread.sleep(25)
        } while (true)
    }

    private fun isEmulator(): Boolean =
        Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") ||
            Build.FINGERPRINT.contains("generic", true) || Build.FINGERPRINT.contains("emulator", true) ||
            Build.DEVICE.contains("emu") || Build.PRODUCT.contains("sdk")
}
