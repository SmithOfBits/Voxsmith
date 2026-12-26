package com.smithofbits.voxsmith.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Safe non-recording checks for the real [CommunicationCapture] lifecycle. The microphone
 * permission is neither requested nor changed; open() is only exercised when RECORD_AUDIO is
 * absent or the capture was already closed, so no automated microphone recording occurs.
 */
@RunWith(AndroidJUnit4::class)
class CommunicationCaptureInstrumentedTest {
    @Test
    fun readAndRouteChecksBeforeOpenAndAfterCloseFailClosedAndClearFrames() {
        val capture: MonitorCapture = CommunicationCapture(targetContext())
        val frame = ShortArray(INTERRUPTION_FRAME_SAMPLES) { 9.toShort() }
        try {
            assertEquals(InterruptionFallback.CAPTURE, offMain { capture.read(frame) })
            assertTrue(frame.all { it.toInt() == 0 })
            assertEquals(InterruptionFallback.CAPTURE, offMain { capture.checkRoute() })

            val wrongSize = ShortArray(INTERRUPTION_FRAME_SAMPLES - 1) { 3.toShort() }
            assertEquals(InterruptionFallback.CAPTURE, offMain { capture.read(wrongSize) })
            assertTrue(wrongSize.all { it.toInt() == 0 })
        } finally {
            capture.close()
            capture.close()
        }

        assertEquals(InterruptionFallback.CAPTURE, offMain { capture.checkRoute() })
        val afterClose = ShortArray(INTERRUPTION_FRAME_SAMPLES) { 4.toShort() }
        assertEquals(InterruptionFallback.CAPTURE, offMain { capture.read(afterClose) })
        assertTrue(afterClose.all { it.toInt() == 0 })
    }

    @Test
    fun closeBeforeOpenIsIdempotentAndOpenFailsClosedWithoutRecording() {
        val capture: MonitorCapture = CommunicationCapture(targetContext())
        try {
            capture.close()
            capture.close()

            val status = offMain { capture.open() }
            assertEquals(InterruptionStage.UNAVAILABLE, status.stage)
            assertEquals(InterruptionFallback.CAPTURE, status.fallback)
            assertNull(status.route)
            assertNull(status.aecAvailable)
            assertNull(status.aecActive)

            val frame = ShortArray(INTERRUPTION_FRAME_SAMPLES) { 7.toShort() }
            assertEquals(InterruptionFallback.CAPTURE, offMain { capture.read(frame) })
            assertTrue(frame.all { it.toInt() == 0 })
            assertEquals(InterruptionFallback.CAPTURE, offMain { capture.checkRoute() })
        } finally {
            capture.close()
        }
    }

    @Test
    fun openWithoutRecordPermissionReturnsUnavailableCapture() {
        val context = targetContext()
        assumeTrue(
            "RECORD_AUDIO must remain denied for this non-recording check",
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED,
        )
        val capture: MonitorCapture = CommunicationCapture(context)
        val status = try {
            offMain { capture.open() }
        } finally {
            capture.close()
        }
        assertEquals(InterruptionStage.UNAVAILABLE, status.stage)
        assertEquals(InterruptionFallback.CAPTURE, status.fallback)
        assertNull(status.route)
        assertNull(status.aecAvailable)
        assertNull(status.aecActive)

        val frame = ShortArray(INTERRUPTION_FRAME_SAMPLES) { 5.toShort() }
        assertEquals(InterruptionFallback.CAPTURE, offMain { capture.read(frame) })
        assertTrue(frame.all { it.toInt() == 0 })
        assertEquals(InterruptionFallback.CAPTURE, offMain { capture.checkRoute() })
    }

    @Test
    fun closeFromMainDuringOpenWithoutPermissionIsSafeAndIdempotent() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assumeTrue(
            "RECORD_AUDIO must remain denied for this non-recording check",
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED,
        )
        val capture: MonitorCapture = CommunicationCapture(context)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val opening = executor.submit(Callable { capture.open() })
            inst.runOnMainSync { capture.close() }
            val status = opening.get(5, TimeUnit.SECONDS)
            assertEquals(InterruptionStage.UNAVAILABLE, status.stage)
            assertEquals(InterruptionFallback.CAPTURE, status.fallback)
        } finally {
            capture.close()
            executor.shutdownNow()
        }
        assertEquals(InterruptionFallback.CAPTURE, offMain { capture.checkRoute() })
        val frame = ShortArray(INTERRUPTION_FRAME_SAMPLES) { 8.toShort() }
        assertEquals(InterruptionFallback.CAPTURE, offMain { capture.read(frame) })
        assertTrue(frame.all { it.toInt() == 0 })
    }

    private fun targetContext(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    private fun <T> offMain(block: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        try {
            return executor.submit(Callable { block() }).get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }
}
