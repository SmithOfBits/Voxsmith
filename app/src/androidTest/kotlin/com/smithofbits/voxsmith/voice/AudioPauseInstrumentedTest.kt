package com.smithofbits.voxsmith.voice

import android.app.Instrumentation
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.VoiceFailure
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioPauseInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun microphonePrivacyBroadcastPausesActiveAudioWithoutAutoResume() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(
            "API 37 disposable voxsmith-api37 emulator only",
            Build.VERSION.SDK_INT == 37 && isDisposableVoxsmithEmulator(inst),
        )
        val context = inst.targetContext
        val manager = requireNotNull(context.getSystemService(AudioManager::class.java))
        val originalMute = manager.isMicrophoneMute
        assumeTrue("Microphone must start unmuted", !originalMute)
        val speakerId = requireNotNull(
            manager.getAvailableCommunicationDevices().firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
        ) { "No built-in speaker route" }.id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var audio: AndroidCallAudio? = null
        try {
            scenario.onActivity { }
            lateinit var callAudio: AndroidCallAudio
            inst.runOnMainSync { callAudio = AndroidCallAudio(context) }
            audio = callAudio
            inst.waitForIdleSync()
            val lost = AtomicInteger(0)
            val paused = AtomicInteger(0)
            inst.runOnMainSync {
                callAudio.acquireWithPause(
                    onLost = { lost.incrementAndGet() },
                    onPause = { paused.incrementAndGet() },
                )
            }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            var selected = false
            inst.runOnMainSync { selected = callAudio.select(speakerId) }
            assertTrue(selected)
            assertTrue(
                "Selected route should become active",
                waitUntil(inst, 3_000) { manager.communicationDevice?.id == speakerId },
            )

            // Any genuine system microphone mute/privacy change fails closed to pause.
            manager.setMicrophoneMute(true)
            assertTrue(
                "Privacy/mute broadcast should pause and drop call audio",
                waitUntil(inst, 3_000) {
                    paused.get() == 1 &&
                        lost.get() == 0 &&
                        callAudio.selected.value == null &&
                        manager.mode == AudioManager.MODE_NORMAL
                },
            )
            inst.waitForIdleSync()

            // The reverse change is also a genuine change, but the listener lifetime ended:
            // it must neither duplicate the pause callback nor auto-resume/re-acquire.
            manager.setMicrophoneMute(false)
            Thread.sleep(200)
            inst.waitForIdleSync()
            assertEquals(1, paused.get())
            assertEquals(0, lost.get())
            assertNull(callAudio.selected.value)
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)

            // Reported microphone mute on acquire fails closed without registering resources.
            manager.setMicrophoneMute(true)
            var acquireFailure: Throwable? = null
            inst.runOnMainSync {
                try {
                    callAudio.acquireWithPause(
                        onLost = { lost.incrementAndGet() },
                        onPause = { paused.incrementAndGet() },
                    )
                } catch (t: Throwable) {
                    acquireFailure = t
                }
            }
            inst.waitForIdleSync()
            assertTrue("Acquire while muted should fail closed", acquireFailure is VoiceFailure)
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            manager.setMicrophoneMute(false)
            Thread.sleep(200)
            inst.waitForIdleSync()
            assertEquals(1, paused.get())

            // Only an explicit re-acquire starts audio again.
            inst.runOnMainSync {
                callAudio.acquireWithPause(
                    onLost = { lost.incrementAndGet() },
                    onPause = { paused.incrementAndGet() },
                )
            }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            selected = false
            inst.runOnMainSync { selected = callAudio.select(speakerId) }
            assertTrue(selected)
            inst.runOnMainSync { callAudio.release() }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            assertNull(callAudio.selected.value)
            assertEquals(0, lost.get())
            assertEquals(1, paused.get())
        } finally {
            runCatching { manager.setMicrophoneMute(originalMute) }
            inst.runOnMainSync { runCatching { audio?.release() } }
            inst.waitForIdleSync()
            scenario.close()
        }
    }

    @Test
    fun telephonyModePausesButIdleNormalModeDoesNot() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(
            "API 37 disposable voxsmith-api37 emulator only",
            Build.VERSION.SDK_INT == 37 && isDisposableVoxsmithEmulator(inst),
        )
        val context = inst.targetContext
        val manager = requireNotNull(context.getSystemService(AudioManager::class.java))
        val speakerId = requireNotNull(
            manager.getAvailableCommunicationDevices().firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
        ) { "No built-in speaker route" }.id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var audio: AndroidCallAudio? = null
        try {
            scenario.onActivity { }
            lateinit var callAudio: AndroidCallAudio
            inst.runOnMainSync { callAudio = AndroidCallAudio(context) }
            audio = callAudio
            inst.waitForIdleSync()
            val lost = AtomicInteger(0)
            val paused = AtomicInteger(0)

            inst.runOnMainSync {
                callAudio.acquireWithPause(
                    onLost = { lost.incrementAndGet() },
                    onPause = { paused.incrementAndGet() },
                )
            }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            var selected = false
            inst.runOnMainSync { selected = callAudio.select(speakerId) }
            assertTrue(selected)
            assertTrue(waitUntil(inst, 3_000) { manager.communicationDevice?.id == speakerId })

            // Framework idle deactivation to MODE_NORMAL is not telephony pause.
            inst.runOnMainSync { manager.mode = AudioManager.MODE_NORMAL }
            inst.waitForIdleSync()
            Thread.sleep(150)
            inst.waitForIdleSync()
            assertEquals("MODE_NORMAL idle must not pause", 0, paused.get())
            assertEquals(0, lost.get())
            assertEquals(speakerId, callAudio.selected.value)
            inst.runOnMainSync { callAudio.release() }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)

            // Fresh acquisition; entering ringtone/telephony mode pauses and drops resources.
            inst.runOnMainSync {
                callAudio.acquireWithPause(
                    onLost = { lost.incrementAndGet() },
                    onPause = { paused.incrementAndGet() },
                )
            }
            inst.waitForIdleSync()
            selected = false
            inst.runOnMainSync { selected = callAudio.select(speakerId) }
            assertTrue(selected)
            assertTrue(waitUntil(inst, 3_000) { manager.communicationDevice?.id == speakerId })
            var telephonySet = false
            inst.runOnMainSync {
                telephonySet = runCatching {
                    manager.mode = AudioManager.MODE_RINGTONE
                    manager.mode == AudioManager.MODE_RINGTONE
                }.getOrDefault(false)
            }
            inst.waitForIdleSync()
            assumeTrue("Emulator rejected MODE_RINGTONE", telephonySet)
            assertTrue(
                "Ringtone/telephony mode should pause, not hard-loss",
                waitUntil(inst, 3_000) {
                    paused.get() == 1 &&
                        lost.get() == 0 &&
                        callAudio.selected.value == null &&
                        manager.mode == AudioManager.MODE_NORMAL
                },
            )
            inst.waitForIdleSync()
            assertEquals(0, lost.get())

            // A later normal mode change does not resurrect the listener or auto-resume.
            inst.runOnMainSync { manager.mode = AudioManager.MODE_NORMAL }
            Thread.sleep(150)
            inst.waitForIdleSync()
            assertEquals(1, paused.get())
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            assertNull(callAudio.selected.value)

            // Explicit re-acquire after telephony mode clears works once.
            inst.runOnMainSync {
                callAudio.acquireWithPause(
                    onLost = { lost.incrementAndGet() },
                    onPause = { paused.incrementAndGet() },
                )
            }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            inst.runOnMainSync { callAudio.release() }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            assertEquals(1, paused.get())
            assertEquals(0, lost.get())
        } finally {
            inst.runOnMainSync {
                runCatching { manager.mode = AudioManager.MODE_NORMAL }
                runCatching { audio?.release() }
            }
            inst.waitForIdleSync()
            scenario.close()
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

    private fun shellGetprop(inst: Instrumentation, name: String): String? {
        val descriptor = try {
            inst.uiAutomation.executeShellCommand("getprop $name")
        } catch (_: Throwable) {
            return null
        }
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                stream.bufferedReader().use { it.readText().trim() }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isDisposableVoxsmithEmulator(inst: Instrumentation): Boolean =
        shellGetprop(inst, "ro.kernel.qemu") == "1" &&
            shellGetprop(inst, "ro.boot.qemu.avd_name") == "voxsmith-api37"
}
