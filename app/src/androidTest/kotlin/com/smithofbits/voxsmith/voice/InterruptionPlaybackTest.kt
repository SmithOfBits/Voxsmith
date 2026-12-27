package com.smithofbits.voxsmith.voice

import android.app.Instrumentation
import android.media.AudioAttributes
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.core.VoiceFailure
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * API 37 emulator checks for interruption playback control on silent memfd WAV data.
 * These checks prove player pause/resume, route re-checks, and reference extraction behavior
 * only; they do not establish audibility or physical-device routing.
 */
@RunWith(AndroidJUnit4::class)
class InterruptionPlaybackTest {
    private class Probe {
        val startedCount = AtomicInteger()
        val completedCount = AtomicInteger()
        val failedCount = AtomicInteger()
        val failed = AtomicReference<VoiceFailure?>()
        val beforePlaybackCount = AtomicInteger()
        val bluetoothRecoveredCount = AtomicInteger()
        val startedAt = AtomicLong()
        val completedAt = AtomicLong()
    }

    private class Started(
        val playback: ReplyPlayback,
        val fd: FileDescriptor,
    )

    @Before
    fun emulatorOnly() = assumeTrue("API 37 emulator only", Build.VERSION.SDK_INT == 37 && isEmulator())

    @Test
    fun pauseAndResumeKeepPlayerPositionRouteCheckAndSingleStartCallback() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 4)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            assertNull(probe.failed.get())
            assertEquals("Initial route check", 1, probe.beforePlaybackCount.get())
            assertTrue("Playback should advance", waitUntil(inst, 4_000) {
                (positionMs(inst, started.playback) ?: -1) >= 1_500
            })

            val beforePause = requireNotNull(positionMs(inst, started.playback))
            assertTrue("Pause should succeed", pause(inst, started.playback))
            val pausedAt = requireNotNull(positionMs(inst, started.playback))
            assertTrue("Pause must not reset position", pausedAt >= beforePause)
            assertTrue("Repeated pause should remain idempotent", pause(inst, started.playback))
            Thread.sleep(350)
            val stillPaused = requireNotNull(positionMs(inst, started.playback))
            assertTrue(
                "Paused position drifted from $pausedAt to $stillPaused",
                kotlin.math.abs(stillPaused - pausedAt) <= 100,
            )
            assertEquals("Paused audio must not complete", 0, probe.completedCount.get())
            assertEquals("Pause must not rerun route check", 1, probe.beforePlaybackCount.get())

            assertTrue("Resume should succeed", resume(inst, started.playback))
            assertEquals("Resume must rerun guarded route check", 2, probe.beforePlaybackCount.get())
            assertEquals("Resume must not duplicate start callback", 1, probe.startedCount.get())
            assertFalse("Repeated resume must not start again", resume(inst, started.playback))
            val advanced = waitUntil(inst, 1_000) {
                (positionMs(inst, started.playback) ?: -1) > pausedAt
            }
            assertTrue("Resume must continue from paused position $pausedAt without restarting", advanced)
            val resumedAt = requireNotNull(positionMs(inst, started.playback))
            assertTrue("Resumed position must not move backwards", resumedAt >= pausedAt)
            assertEquals("Resume must still keep one start callback", 1, probe.startedCount.get())

            assertTrue("Playback should complete", waitUntil(inst, 6_000) {
                probe.completedCount.get() > 0 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            assertNull(probe.failed.get())
            assertEquals("Completion should be delivered once", 1, probe.completedCount.get())
            assertEquals("Start should not be duplicated", 1, probe.startedCount.get())
            assertFalse("Completed playback cannot pause", pause(inst, started.playback))
            assertFalse("Completed playback cannot resume", resume(inst, started.playback))
            assertNull("Completed playback has no position", positionMs(inst, started.playback))
            val lateSource = onMain(inst) { started.playback.referenceSource() }
            assertNull("Completed playback has no reference source", lateSource)
            lateSource?.close()
            Thread.sleep(150)
            assertEquals("Late completion must not duplicate", 1, probe.completedCount.get())
            assertEquals("Route check must not run late", 2, probe.beforePlaybackCount.get())
        } finally {
            cleanup(inst, run)
        }
    }

    @Test
    fun resumeRouteFailureFailsPlaybackVisiblyInsteadOfHanging() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val routeFailure = VoiceFailure("Call audio route was lost")
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3) { count ->
                if (count >= 2) throw routeFailure
            }
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail initially", 0, probe.failedCount.get())
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("Pause should succeed", pause(inst, started.playback))
            assertFalse("Resume should fail visibly", resume(inst, started.playback))
            assertEquals("Route failure should fail playback once", 1, probe.failedCount.get())
            assertSame("Route failure should be preserved", routeFailure, probe.failed.get())
            assertEquals("Failed playback must not complete", 0, probe.completedCount.get())
            assertEquals("Start callback must stay single", 1, probe.startedCount.get())
            assertNull("Failed playback releases position", positionMs(inst, started.playback))
            val source = onMain(inst) { started.playback.referenceSource() }
            assertNull("Failed playback releases reference source", source)
            source?.close()
            assertFalse("Failed playback cannot resume", resume(inst, started.playback))
            Thread.sleep(150)
            assertEquals("Failure must not be delivered twice", 1, probe.failedCount.get())
        } finally {
            cleanup(inst, run)
        }
    }

    @Test
    fun releaseWhilePausedNeverResumesOrDeliversLateCallbacks() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("Pause should succeed", pause(inst, started.playback))
            assertNotNull("Paused playback has a position", positionMs(inst, started.playback))
            onMain(inst) { started.playback.release() }
            assertFalse("Released sink should close", started.fd.valid())
            assertNull("Released playback has no position", positionMs(inst, started.playback))
            val source = onMain(inst) { started.playback.referenceSource() }
            assertNull("Released playback has no reference source", source)
            source?.close()
            assertFalse("Released playback cannot pause", pause(inst, started.playback))
            assertFalse("Released playback cannot resume", resume(inst, started.playback))
            onMain(inst) { started.playback.release() }
            onMain(inst) {
                started.playback.start(
                    onCompleted = { probe.completedCount.incrementAndGet() },
                    onFailed = { probe.failedCount.incrementAndGet() },
                )
            }
            Thread.sleep(400)
            assertEquals("Start must not repeat", 1, probe.startedCount.get())
            assertEquals("Released playback must not complete", 0, probe.completedCount.get())
            assertEquals("Released playback must not fail", 0, probe.failedCount.get())
            assertNull(probe.failed.get())
            assertEquals("Release must not rerun route check", 1, probe.beforePlaybackCount.get())
        } finally {
            cleanup(inst, run)
        }
    }

    @Test
    fun preStartActionsAreUnavailableAndReleaseBeforeStartStaysInert() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        var run: Started? = null
        try {
            val started = createPlayback(inst, probe, seconds = 1)
            run = started
            assertFalse("Pre-start pause must fail", pause(inst, started.playback))
            assertFalse("Pre-start resume must fail", resume(inst, started.playback))
            assertFalse("Pre-start recovery must be unavailable", onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    throw AssertionError("Pre-start confirmation must not run")
                }
            })
            assertNull("Pre-start position must be unavailable", positionMs(inst, started.playback))
            val source = onMain(inst) { started.playback.referenceSource() }
            assertNull("Pre-start reference source must be unavailable", source)
            source?.close()
            onMain(inst) { started.playback.release() }
            assertFalse("Released sink should close", started.fd.valid())
            onMain(inst) {
                started.playback.start(
                    onCompleted = { probe.completedCount.incrementAndGet() },
                    onFailed = { probe.failedCount.incrementAndGet() },
                )
            }
            Thread.sleep(150)
            assertEquals("Released playback must not start", 0, probe.startedCount.get())
            assertEquals("Released playback must not complete", 0, probe.completedCount.get())
            assertEquals("Released playback must not fail", 0, probe.failedCount.get())
            assertFalse("Released playback cannot pause", pause(inst, started.playback))
            assertFalse("Released playback cannot resume", resume(inst, started.playback))
            assertFalse("Released playback cannot recover", onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    throw AssertionError("Released confirmation must not run")
                }
            })
            assertNull("Released playback has no position", positionMs(inst, started.playback))
            val late = onMain(inst) { started.playback.referenceSource() }
            assertNull("Released playback has no reference source", late)
            late?.close()
        } finally {
            cleanup(inst, run)
        }
    }

    @Test
    fun delayedResumeWaitsForRouteConfirmationWithoutDuplicateRequestOrPauseSuccess() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val enteredResume = AtomicBoolean()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3) { count ->
                if (count >= 2) {
                    enteredResume.set(true)
                    gate.await()
                }
            }
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("Pause should succeed", pause(inst, started.playback))
            val pausedAt = requireNotNull(positionMs(inst, started.playback))
            assertTrue("Resume request should be accepted while waiting", resume(inst, started.playback))
            assertTrue("Resume route check should wait", waitUntil(inst, 2_000) { enteredResume.get() })
            assertEquals("Initial and pending resume route checks", 2, probe.beforePlaybackCount.get())
            assertEquals("Resume must not duplicate start callback", 1, probe.startedCount.get())
            assertFalse("New pause must be refused while resume is pending", pause(inst, started.playback))
            assertTrue("Duplicate pending resume should be accepted without a new check",
                resume(inst, started.playback))
            assertEquals("Duplicate resume must not recheck route", 2, probe.beforePlaybackCount.get())
            assertFalse("Pending resume must not start or fail early", waitUntil(inst, 250) {
                probe.failedCount.get() > 0 || probe.startedCount.get() > 1
            })
            val stillPaused = requireNotNull(positionMs(inst, started.playback))
            assertTrue(
                "Pending resume must stay paused from $pausedAt to $stillPaused",
                kotlin.math.abs(stillPaused - pausedAt) <= 100,
            )
            gate.complete(Unit)
            assertTrue("Resume must continue from paused position", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) > pausedAt || probe.failedCount.get() > 0
            })
            assertEquals("Resume should not fail", 0, probe.failedCount.get())
            assertEquals("Resume must not rerun route check", 2, probe.beforePlaybackCount.get())
            assertEquals("Resume must keep a single start callback", 1, probe.startedCount.get())
            assertTrue("Resumed playback should complete", waitUntil(inst, 6_000) {
                probe.completedCount.get() > 0 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            assertNull(probe.failed.get())
            assertEquals("Completion should be delivered once", 1, probe.completedCount.get())
            assertEquals("Start callback must stay single", 1, probe.startedCount.get())
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun delayedResumeFailureAfterSuspensionFailsOnceAndReleasesSink() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val enteredResume = AtomicBoolean()
        val routeFailure = VoiceFailure("Delayed route lost")
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3) { count ->
                if (count >= 2) {
                    enteredResume.set(true)
                    gate.await()
                    throw routeFailure
                }
            }
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("Pause should succeed", pause(inst, started.playback))
            assertTrue("Resume request should be accepted while waiting", resume(inst, started.playback))
            assertTrue("Resume route check should wait", waitUntil(inst, 2_000) { enteredResume.get() })
            assertEquals("Pending resume must not fail early", 0, probe.failedCount.get())
            assertFalse("New pause must be refused while resume is pending", pause(inst, started.playback))
            gate.complete(Unit)
            assertTrue("Delayed resume failure should arrive", waitUntil(inst, 5_000) {
                probe.failedCount.get() > 0 || probe.completedCount.get() > 0
            })
            assertEquals("Failure should be delivered once", 1, probe.failedCount.get())
            assertSame("Route failure should be preserved", routeFailure, probe.failed.get())
            assertEquals("Failed resume must not complete", 0, probe.completedCount.get())
            assertEquals("Start callback must stay single", 1, probe.startedCount.get())
            assertFalse("Failed playback sink should close", started.fd.valid())
            assertNull("Failed playback releases position", positionMs(inst, started.playback))
            val source = onMain(inst) { started.playback.referenceSource() }
            assertNull("Failed playback releases reference source", source)
            source?.close()
            assertFalse("Failed playback cannot resume", resume(inst, started.playback))
            assertFalse("Failed playback cannot pause", pause(inst, started.playback))
            Thread.sleep(150)
            assertEquals("Failure must not be delivered twice", 1, probe.failedCount.get())
            assertEquals("Route check must stay single", 2, probe.beforePlaybackCount.get())
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun bluetoothFallbackRecoveryPausesImmediatelyThenResumesSamePlayerOnce() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val confirmCalls = AtomicInteger()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            val handled = onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    confirmCalls.incrementAndGet()
                    gate.await()
                }
            }
            assertTrue("Active playback fallback should be handled", handled)
            assertEquals("Confirmation should start inline once", 1, confirmCalls.get())
            assertEquals("Recovery must not run normal beforePlayback", 1, probe.beforePlaybackCount.get())
            assertEquals("Recovery must not repeat start callback", 1, probe.startedCount.get())
            assertEquals("Pending recovery must not signal callback", 0, probe.bluetoothRecoveredCount.get())
            val pausedAt = requireNotNull(positionMs(inst, started.playback))
            assertFalse("New pause must be refused during recovery", pause(inst, started.playback))
            assertFalse("Interruption resume must not interfere with recovery",
                resume(inst, started.playback))
            assertFalse("Pending recovery must not complete or fail early", waitUntil(inst, 250) {
                probe.failedCount.get() > 0 || probe.completedCount.get() > 0 ||
                    probe.startedCount.get() > 1
            })
            val stillPaused = requireNotNull(positionMs(inst, started.playback))
            assertTrue(
                "Recovery must pause immediately from $pausedAt to $stillPaused",
                kotlin.math.abs(stillPaused - pausedAt) <= 100,
            )
            gate.complete(Unit)
            assertTrue("Recovery must resume the same player", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) > pausedAt || probe.failedCount.get() > 0
            })
            assertEquals("Recovery should not fail", 0, probe.failedCount.get())
            assertEquals("Confirmation should stay single", 1, confirmCalls.get())
            assertEquals("Resume must not rerun normal beforePlayback", 1, probe.beforePlaybackCount.get())
            assertEquals("Recovery must keep one start callback", 1, probe.startedCount.get())
            assertEquals("Recovery success callback must run once", 1, probe.bluetoothRecoveredCount.get())
            assertTrue("Recovered playback should complete", waitUntil(inst, 6_000) {
                probe.completedCount.get() > 0 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            assertNull(probe.failed.get())
            assertEquals("Completion should be delivered once", 1, probe.completedCount.get())
            assertEquals("Start callback must stay single", 1, probe.startedCount.get())
            assertEquals("Recovery callback must stay single", 1, probe.bluetoothRecoveredCount.get())
            assertFalse("Completed playback should close sink", started.fd.valid())
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun bluetoothFallbackRecoveryFailureFailsOnceAndReleasesPlayer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val confirmCalls = AtomicInteger()
        val routeFailure = VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            val handled = onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    confirmCalls.incrementAndGet()
                    gate.await()
                    throw routeFailure
                }
            }
            assertTrue("Active playback fallback should be handled", handled)
            assertEquals("Confirmation should wait once", 1, confirmCalls.get())
            assertEquals("Pending recovery must not fail early", 0, probe.failedCount.get())
            gate.complete(Unit)
            assertTrue("Delayed recovery failure should arrive", waitUntil(inst, 5_000) {
                probe.failedCount.get() > 0 || probe.completedCount.get() > 0
            })
            assertEquals("Failure should be delivered once", 1, probe.failedCount.get())
            assertSame("Route failure should be preserved", routeFailure, probe.failed.get())
            assertEquals("Failed recovery must not complete", 0, probe.completedCount.get())
            assertEquals("Failed recovery must not run normal beforePlayback", 1,
                probe.beforePlaybackCount.get())
            assertEquals("Start callback must stay single", 1, probe.startedCount.get())
            assertEquals("Failed recovery must not signal callback", 0,
                probe.bluetoothRecoveredCount.get())
            assertFalse("Failed recovery should close sink", started.fd.valid())
            assertNull("Failed recovery releases position", positionMs(inst, started.playback))
            val source = onMain(inst) { started.playback.referenceSource() }
            assertNull("Failed recovery releases reference source", source)
            source?.close()
            assertFalse("Failed recovery cannot resume", resume(inst, started.playback))
            assertFalse("Failed recovery cannot pause", pause(inst, started.playback))
            Thread.sleep(150)
            assertEquals("Failure must not be delivered twice", 1, probe.failedCount.get())
            assertEquals("Confirmation must not rerun", 1, confirmCalls.get())
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun releaseDuringBluetoothFallbackRecoveryCancelsConfirmWithoutCallbacks() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val confirmCalls = AtomicInteger()
        val confirmCancelled = AtomicBoolean()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            val handled = onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    confirmCalls.incrementAndGet()
                    try {
                        gate.await()
                    } catch (e: CancellationException) {
                        confirmCancelled.set(true)
                        throw e
                    }
                }
            }
            assertTrue("Active playback fallback should be handled", handled)
            assertTrue("Confirmation should wait", waitUntil(inst, 2_000) { confirmCalls.get() == 1 })
            onMain(inst) { started.playback.release() }
            assertFalse("Released sink should close", started.fd.valid())
            assertTrue("Pending confirmation should be canceled",
                waitUntil(inst, 1_000) { confirmCancelled.get() })
            gate.complete(Unit)
            Thread.sleep(200)
            inst.waitForIdleSync()
            assertNull("Released recovery must not fail", probe.failed.get())
            assertEquals("Released recovery must not fail", 0, probe.failedCount.get())
            assertEquals("Released recovery must not complete", 0, probe.completedCount.get())
            assertEquals("Released recovery must not restart", 1, probe.startedCount.get())
            assertEquals("Released recovery must not signal callback", 0,
                probe.bluetoothRecoveredCount.get())
            assertEquals("Confirmation must not rerun", 1, confirmCalls.get())
            assertNull("Released playback has no position", positionMs(inst, started.playback))
            assertFalse("Released playback cannot resume", resume(inst, started.playback))
            assertFalse("Released playback cannot pause", pause(inst, started.playback))
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun repeatBluetoothFallbackFailsClosedWithoutSecondRecovery() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val secondConfirmCalls = AtomicInteger()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("First recovery should be handled", onMain(inst) {
                started.playback.recoverBluetoothPlayback { gate.await() }
            })
            val pausedAt = requireNotNull(positionMs(inst, started.playback))
            gate.complete(Unit)
            assertTrue("First recovery should resume", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) > pausedAt || probe.failedCount.get() > 0
            })
            assertEquals("First recovery should not fail", 0, probe.failedCount.get())
            assertEquals("First recovery callback should run once", 1,
                probe.bluetoothRecoveredCount.get())
            assertTrue("Repeat fallback should be handled as fail-closed", onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    secondConfirmCalls.incrementAndGet()
                }
            })
            assertEquals("Repeat fallback must not run confirmation", 0, secondConfirmCalls.get())
            assertEquals("Repeat fallback should fail once", 1, probe.failedCount.get())
            assertEquals("Route-specific failure expected",
                SELECTED_ROUTE_UNAVAILABLE_ERROR, probe.failed.get()?.message)
            assertEquals("Repeat fallback must not complete", 0, probe.completedCount.get())
            assertEquals("Start callback must stay single", 1, probe.startedCount.get())
            assertEquals("Repeat failure must not signal callback", 1,
                probe.bluetoothRecoveredCount.get())
            assertFalse("Repeat fallback should close sink", started.fd.valid())
            assertNull("Repeat fallback releases position", positionMs(inst, started.playback))
            Thread.sleep(150)
            assertEquals("Repeat failure must not duplicate", 1, probe.failedCount.get())
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun bluetoothFallbackWhileInterruptionPausedFailsClosedWithoutResume() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val confirmCalls = AtomicInteger()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("Natural/user pause should succeed", pause(inst, started.playback))
            assertTrue("Fallback while paused should be handled as fail-closed", onMain(inst) {
                started.playback.recoverBluetoothPlayback {
                    confirmCalls.incrementAndGet()
                }
            })
            assertEquals("Paused playback must not run confirmation", 0, confirmCalls.get())
            assertEquals("Paused fallback should fail once", 1, probe.failedCount.get())
            assertEquals("Route-specific failure expected",
                SELECTED_ROUTE_UNAVAILABLE_ERROR, probe.failed.get()?.message)
            assertEquals("Paused fallback must not complete", 0, probe.completedCount.get())
            assertEquals("Paused fallback must not resume start callback", 1, probe.startedCount.get())
            assertEquals("Paused fallback must not signal callback", 0,
                probe.bluetoothRecoveredCount.get())
            assertFalse("Paused fallback should close sink", started.fd.valid())
            assertNull("Paused fallback releases position", positionMs(inst, started.playback))
            Thread.sleep(150)
            assertEquals("Paused fallback must not resume audio", 1, probe.failedCount.get())
        } finally {
            cleanup(inst, run)
        }
    }

    @Test
    fun releaseWhileResumeAwaitsRouteConfirmationNeverStartsOrFails() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        val gate = CompletableDeferred<Unit>()
        val enteredResume = AtomicBoolean()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3) { count ->
                if (count >= 2) {
                    enteredResume.set(true)
                    gate.await()
                }
            }
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertTrue("Playback should advance", waitUntil(inst, 2_000) {
                (positionMs(inst, started.playback) ?: -1) >= 150
            })
            assertTrue("Pause should succeed", pause(inst, started.playback))
            assertTrue("Resume request should be accepted while waiting", resume(inst, started.playback))
            assertTrue("Resume route check should wait", waitUntil(inst, 2_000) { enteredResume.get() })
            onMain(inst) { started.playback.release() }
            assertFalse("Released sink should close", started.fd.valid())
            gate.complete(Unit)
            Thread.sleep(200)
            inst.waitForIdleSync()
            assertNull("Released pending resume must not fail", probe.failed.get())
            assertEquals("Released pending resume must not fail", 0, probe.failedCount.get())
            assertEquals("Released pending resume must not complete", 0, probe.completedCount.get())
            assertEquals("Release must not duplicate start callback", 1, probe.startedCount.get())
            assertEquals("Release must not rerun route check", 2, probe.beforePlaybackCount.get())
            assertNull("Released playback has no position", positionMs(inst, started.playback))
            assertFalse("Released playback cannot resume", resume(inst, started.playback))
            assertFalse("Released playback cannot pause", pause(inst, started.playback))
        } finally {
            gate.complete(Unit)
            cleanup(inst, run)
        }
    }

    @Test
    fun referenceSourceDuplicatesStartedMemfdAndUnsupportedWavIsRejected() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val probe = Probe()
        var run: Started? = null
        try {
            val started = startPlayback(inst, probe, seconds = 3)
            run = started
            assertTrue("Playback should start", waitUntil(inst, 5_000) {
                probe.startedCount.get() == 1 || probe.failedCount.get() > 0
            })
            assertEquals("Playback should not fail", 0, probe.failedCount.get())
            val reference = onMain(inst) { started.playback.referenceSource() }
            assertNotNull("Started playback should expose a reference source", reference)
            val ref = requireNotNull(reference)
            try {
                assertTrue("Reference duplicate should be valid", ref.fileDescriptor.valid())
                val first = requireNotNull(readPlaybackReference(ref))
                assertEquals("Three seconds at 8 kHz resample to 16 kHz", 48_000, first.size)
                assertTrue("Silent reference should stay silent", first.all { it.toInt() == 0 })
                val second = requireNotNull(readPlaybackReference(ref))
                assertArrayEquals("Repeated extraction should match", first, second)
                assertTrue("Reading reference must not close owner sink", started.fd.valid())
            } finally {
                ref.close()
            }
            assertTrue("Closing duplicate must not close owner sink", started.fd.valid())
            onMain(inst) { started.playback.release() }
            assertFalse("Owner sink should close on release", started.fd.valid())
            val late = onMain(inst) { started.playback.referenceSource() }
            assertNull("Released playback has no reference source", late)
            late?.close()

            verifyUnsupportedReference("float WAV", unsupportedFloatWav())
            verifyUnsupportedReference("garbage", "not a wave file".toByteArray())
            verifyUnsupportedReference(
                "truncated WAV",
                silentWavBytes(seconds = 1).copyOf(44 + 10),
            )
        } finally {
            cleanup(inst, run)
        }
    }

    private fun verifyUnsupportedReference(name: String, bytes: ByteArray) {
        val memfd = createMemfd("voxsmith-ref")
        try {
            writeAll(memfd, bytes)
            assertNull("$name must be rejected", readPlaybackReference(memfd))
            assertTrue("$name must leave the owner open", memfd.fileDescriptor.valid())
        } finally {
            memfd.close()
        }
    }

    private fun startPlayback(
        inst: Instrumentation,
        probe: Probe,
        seconds: Int,
        onBeforePlayback: suspend (Int) -> Unit = { _ -> },
    ): Started {
        val created = createPlayback(inst, probe, seconds, onBeforePlayback)
        onMain(inst) {
            created.playback.start(
                onCompleted = {
                    probe.completedAt.set(SystemClock.uptimeMillis())
                    probe.completedCount.incrementAndGet()
                },
                onFailed = { failure ->
                    probe.failed.set(failure)
                    probe.failedCount.incrementAndGet()
                },
            )
        }
        return created
    }

    private fun createPlayback(
        inst: Instrumentation,
        probe: Probe,
        seconds: Int,
        onBeforePlayback: suspend (Int) -> Unit = { _ -> },
    ): Started {
        lateinit var playback: ReplyPlayback
        lateinit var fd: FileDescriptor
        inst.runOnMainSync {
            playback = ReplyPlayback(
                attributes = communicationAttributes(),
                onStarted = {
                    probe.startedAt.set(SystemClock.uptimeMillis())
                    probe.startedCount.incrementAndGet()
                },
                beforePlayback = {
                    val count = probe.beforePlaybackCount.incrementAndGet()
                    onBeforePlayback(count)
                },
                onBluetoothRecovered = {
                    probe.bluetoothRecoveredCount.incrementAndGet()
                },
            )
            val sink = requireNotNull(playback.openSink())
            writeSilentWav(sink, seconds)
            fd = sink.fileDescriptor
        }
        return Started(playback, fd)
    }

    private fun pause(inst: Instrumentation, playback: ReplyPlayback): Boolean =
        onMain(inst) { playback.pauseForInterruption() }

    private fun resume(inst: Instrumentation, playback: ReplyPlayback): Boolean =
        onMain(inst) { playback.resumeAfterInterruption() }

    private fun positionMs(inst: Instrumentation, playback: ReplyPlayback): Int? =
        onMain(inst) { playback.positionMs() }

    @Suppress("UNCHECKED_CAST")
    private fun <T> onMain(inst: Instrumentation, block: () -> T): T {
        val value = AtomicReference<Any?>()
        val failure = AtomicReference<Throwable?>()
        inst.runOnMainSync {
            try {
                value.set(block())
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        failure.get()?.let { throw it }
        return value.get() as T
    }

    private fun cleanup(inst: Instrumentation, started: Started?) {
        inst.runOnMainSync {
            runCatching { started?.playback?.release() }
        }
        inst.waitForIdleSync()
    }

    private fun communicationAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun createMemfd(name: String): ParcelFileDescriptor {
        val raw = Os.memfd_create(name, OsConstants.MFD_CLOEXEC)
        return try {
            ParcelFileDescriptor.dup(raw)
        } finally {
            Os.close(raw)
        }
    }

    private fun writeSilentWav(sink: ParcelFileDescriptor, seconds: Int) {
        writeAll(sink, silentWavBytes(seconds))
    }

    private fun writeAll(sink: ParcelFileDescriptor, bytes: ByteArray) {
        val fd = sink.fileDescriptor
        var offset = 0
        while (offset < bytes.size) {
            val written = Os.write(fd, bytes, offset, bytes.size - offset)
            if (written <= 0) error("short test write")
            offset += written
        }
    }

    private fun silentWavBytes(seconds: Int): ByteArray {
        val dataBytes = seconds * 16_000
        return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(1.toShort())
            .putInt(8_000).putInt(16_000).putShort(2.toShort()).putShort(16.toShort())
            .put("data".toByteArray()).putInt(dataBytes).array()
    }

    private fun unsupportedFloatWav(): ByteArray {
        val dataBytes = 16
        return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16)
            .putShort(3.toShort()).putShort(1.toShort())
            .putInt(16_000).putInt(64_000)
            .putShort(4.toShort()).putShort(32.toShort())
            .put("data".toByteArray()).putInt(dataBytes).array()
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
            Build.FINGERPRINT.contains("generic", true) ||
            Build.FINGERPRINT.contains("emulator", true) ||
            Build.DEVICE.contains("emu") || Build.PRODUCT.contains("sdk")
}
