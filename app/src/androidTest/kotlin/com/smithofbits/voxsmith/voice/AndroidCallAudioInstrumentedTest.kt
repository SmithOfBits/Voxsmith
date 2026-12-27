package com.smithofbits.voxsmith.voice

import android.app.Instrumentation
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidCallAudioInstrumentedTest {
    @Test
    fun acquireSelectReleaseAndReacquireOnAospEmulator() {
        assumeTrue("API 37 emulator only", Build.VERSION.SDK_INT == 37 && isEmulator())
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val speaker = manager.getAvailableCommunicationDevices()
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        assumeNotNull("No built-in speaker route", speaker)
        val speakerId = requireNotNull(speaker).id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var audio: AndroidCallAudio? = null
        try {
            scenario.onActivity { }
            lateinit var callAudio: AndroidCallAudio
            inst.runOnMainSync { callAudio = AndroidCallAudio(context) }
            audio = callAudio
            inst.waitForIdleSync()
            assertTrue("Routes should be non-empty", callAudio.routes.value.isNotEmpty())
            assertNull("Initially unselected", callAudio.selected.value)
            assertNotNull("Speaker route should be listed", callAudio.routes.value.firstOrNull { it.id == speakerId })
            var lost = false
            inst.runOnMainSync { callAudio.acquire { lost = true } }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            assertFalse("Focus should not be lost", lost)

            var accepted = false
            inst.runOnMainSync { accepted = callAudio.select(speakerId) }
            inst.waitForIdleSync()
            assertTrue("Speaker selection should succeed", accepted)
            assertEquals(speakerId, callAudio.selected.value)
            val deadline = SystemClock.uptimeMillis() + 3_000
            while (manager.communicationDevice?.id != speakerId && SystemClock.uptimeMillis() < deadline) {
                inst.waitForIdleSync()
                Thread.sleep(20)
            }
            assertEquals(speakerId, manager.communicationDevice?.id)

            inst.runOnMainSync {
                assertFalse(callAudio.select(Int.MAX_VALUE))
                assertFalse(callAudio.select(-42))
                assertEquals(speakerId, callAudio.selected.value)
            }
            inst.runOnMainSync { callAudio.release() }
            inst.waitForIdleSync()
            assertNull("Release resets own selection", callAudio.selected.value)
            assertEquals(AudioManager.MODE_NORMAL, manager.mode)
            inst.runOnMainSync { callAudio.release(); callAudio.release() }
            assertNull(callAudio.selected.value)

            inst.runOnMainSync { callAudio.acquire { lost = true } }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            assertTrue(callAudio.routes.value.isNotEmpty())
            assertNull("Re-acquire starts unselected", callAudio.selected.value)
            assertFalse("Stale focus loss should be ignored", lost)
        } finally {
            inst.runOnMainSync { runCatching { audio?.release() } }
            inst.waitForIdleSync()
            scenario.close()
        }
    }

    @Test
    fun beforePlaybackReacquiresIdleCallModeAndSpeakerAfterInactivity() {
        assumeTrue("API 37 emulator only", Build.VERSION.SDK_INT == 37 && isEmulator())
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val speaker = availableDevice(manager, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertNotNull("No built-in speaker route", speaker)
        val speakerId = requireNotNull(speaker).id
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var audio: AndroidCallAudio? = null
        try {
            scenario.onActivity { }
            lateinit var callAudio: AndroidCallAudio
            inst.runOnMainSync { callAudio = AndroidCallAudio(context) }
            audio = callAudio
            inst.waitForIdleSync()
            assertNotNull("Speaker route should be listed", callAudio.routes.value.firstOrNull { it.id == speakerId })
            var lost = false
            inst.runOnMainSync { callAudio.acquire { lost = true } }
            inst.waitForIdleSync()
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            assertFalse("Focus should not be lost", lost)

            selectRoute(inst, callAudio, manager, speakerId)
            assertTrue("Platform should return to idle mode", waitUntil(inst, 12_000) { manager.mode == AudioManager.MODE_NORMAL })
            inst.waitForIdleSync()
            assertEquals("Speaker preference should survive inactivity", speakerId, callAudio.selected.value)

            runBlocking {
                withContext(Dispatchers.Main.immediate) { callAudio.beforePlayback() }
            }
            inst.waitForIdleSync()
            assertTrue("beforePlayback should restore call mode and speaker", waitUntil(inst, 3_000) {
                manager.mode == AudioManager.MODE_IN_COMMUNICATION &&
                    manager.communicationDevice?.id == speakerId
            })
            assertEquals("beforePlayback should retain speaker preference", speakerId, callAudio.selected.value)

            availableDevice(manager, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)?.id
                ?.takeIf { it != speakerId }
                ?.let { earpieceId ->
                    selectRoute(inst, callAudio, manager, earpieceId)
                    selectRoute(inst, callAudio, manager, speakerId)
                }
            selectRoute(inst, callAudio, manager, null)
            inst.runOnMainSync { callAudio.release() }
            audio = null
            inst.waitForIdleSync()
            assertNull("Release should clear preference", callAudio.selected.value)
            assertEquals("Release should restore idle mode", AudioManager.MODE_NORMAL, manager.mode)
            assertFalse("No focus-loss callback after release", lost)
        } finally {
            audio?.let { active -> inst.runOnMainSync { runCatching { active.release() } } }
            inst.waitForIdleSync()
            scenario.close()
        }
    }

    private fun availableDevice(manager: AudioManager, type: Int): AudioDeviceInfo? =
        manager.getAvailableCommunicationDevices().firstOrNull { it.type == type }

    private fun selectRoute(inst: Instrumentation, callAudio: AndroidCallAudio, manager: AudioManager, id: Int?) {
        var accepted = false
        inst.runOnMainSync { accepted = callAudio.select(id) }
        inst.waitForIdleSync()
        assertTrue("Route $id selection should succeed", accepted)
        assertEquals(id, callAudio.selected.value)
        if (id != null) assertTrue(
            "Route $id should become active",
            waitUntil(inst, 3_000) { manager.communicationDevice?.id == id }
        )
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
