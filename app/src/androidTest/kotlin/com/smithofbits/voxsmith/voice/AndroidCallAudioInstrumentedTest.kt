package com.smithofbits.voxsmith.voice

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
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
    private fun isEmulator(): Boolean =
        Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") ||
            Build.FINGERPRINT.contains("generic", true) || Build.FINGERPRINT.contains("emulator", true) ||
            Build.DEVICE.contains("emu") || Build.PRODUCT.contains("sdk")
}
