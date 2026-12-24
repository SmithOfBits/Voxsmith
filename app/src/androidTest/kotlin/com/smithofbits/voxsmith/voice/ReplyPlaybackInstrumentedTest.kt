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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
        val startedAt = AtomicLong()
        val completedAt = AtomicLong()
    }

    private class Started(val playback: ReplyPlayback, val fd: FileDescriptor)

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

    private fun startPlayback(
        inst: Instrumentation,
        attributes: AudioAttributes,
        probe: Probe,
        seconds: Int = 0,
        release: Boolean = false,
        beforePlayback: () -> Unit = {},
        adjust: (ParcelFileDescriptor) -> Unit = {},
    ): Started {
        lateinit var fd: FileDescriptor
        lateinit var reply: ReplyPlayback
        inst.runOnMainSync {
            reply = ReplyPlayback(
                attributes = attributes,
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
                onFailed = { probe.failed.set(it) },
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
