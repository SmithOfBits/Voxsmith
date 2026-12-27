package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackRouteWaiterTest {
    private val earpiece = AudioRoute(1, AudioRouteKind.BUILT_IN)
    private val speaker = AudioRoute(2, AudioRouteKind.BUILT_IN)
    private val bluetooth = AudioRoute(10, AudioRouteKind.EXTERNAL)
    private val usb = AudioRoute(11, AudioRouteKind.EXTERNAL)

    private fun idlePendingSetup(): FakeAccess = FakeAccess().apply {
        preference = bluetooth
        actual = earpiece
        activeExternalId = bluetooth.id
        frameworkIdle = true
        available = listOf(earpiece, speaker, bluetooth, usb)
    }

    private fun activeFallbackSetup(): FakeAccess = FakeAccess().apply {
        preference = bluetooth
        actual = earpiece
        activeExternalId = bluetooth.id
        frameworkIdle = false
        available = listOf(earpiece, speaker, bluetooth, usb)
    }

    @Test
    fun delayedConfirmationAfter542MsCompletesOnlyWhenTargetIsReal() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(542)
            fake.actual = bluetooth
            waiter.wake()
        }
        val ready = waiter.reconcile(fake)
        assertEquals(542L, testScheduler.currentTime)
        assertEquals(bluetooth, ready.actual)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun temporaryNullDeviceDuringPendingSwitchWaitsForDelayedConfirmation() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.actual = null
            waiter.wake()
            delay(442)
            fake.actual = bluetooth
            waiter.wake()
        }
        val ready = waiter.reconcile(fake)
        assertEquals(542L, testScheduler.currentTime)
        assertEquals(bluetooth, ready.actual)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun pinnedRecoveryWaitsThroughInProgressFallbackAndWrongEvents() = runTest {
        val fake = activeFallbackSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.actual = null
            waiter.wake()
            delay(100)
            fake.actual = speaker
            waiter.wake()
            delay(100)
            fake.actual = usb
            waiter.wake()
            delay(242)
            fake.actual = bluetooth
            waiter.wake()
        }
        val ready = waiter.reconcilePinned(fake, bluetooth)
        assertEquals(542L, testScheduler.currentTime)
        assertEquals(bluetooth, ready.actual)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)
    }

    @Test
    fun pinnedRecoveryFailsInsteadOfRetargetingWhenPreferenceChanges() = runTest {
        val fake = activeFallbackSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.preference = usb
            waiter.wake()
        }
        val failure = expectVoiceFailure { waiter.reconcilePinned(fake, bluetooth) }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, failure.message)
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)
    }

    @Test
    fun pinnedRecoveryFailsOnManualSelectionAwayEvenWithQuickReturn() = runTest {
        val fake = activeFallbackSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.preference = usb
            waiter.onManualSelection(usb)
            fake.preference = bluetooth
            waiter.onManualSelection(bluetooth)
            waiter.wake()
        }
        val failure = expectVoiceFailure { waiter.reconcilePinned(fake, bluetooth) }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, failure.message)
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)
    }

    @Test
    fun pinnedRecoveryFailsWhenPreferenceCleared() = runTest {
        val fake = activeFallbackSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.preference = null
            waiter.wake()
        }
        val failure = expectVoiceFailure { waiter.reconcilePinned(fake, bluetooth) }
        assertEquals(SELECTED_ROUTE_UNAVAILABLE_ERROR, failure.message)
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)
    }

    @Test
    fun pinnedRecoveryStopsOnTargetRemovalOrMissingAvailability() = runTest {
        val disconnected = activeFallbackSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(200)
            disconnected.available = listOf(earpiece, speaker)
            waiter.wake()
        }
        val failure = expectVoiceFailure { waiter.reconcilePinned(disconnected, bluetooth) }
        assertEquals(ACTIVE_AUDIO_DEVICE_LOST_ERROR, failure.message)
        assertEquals(200L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), disconnected.requested)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)

        val missing = activeFallbackSetup().apply { available = null }
        val missingFailure = expectVoiceFailure {
            PlaybackRouteWaiter().reconcilePinned(missing, bluetooth)
        }
        assertEquals(ACTIVE_AUDIO_DEVICE_LOST_ERROR, missingFailure.message)
        assertTrue(missing.requested.isEmpty())
    }

    @Test
    fun pinnedRecoveryRejectedRequestFailsWithoutRetry() = runTest {
        val fake = activeFallbackSetup().apply {
            requestResult = { RouteSwitchResult.REJECTED }
        }
        val waiter = PlaybackRouteWaiter()
        val failure = expectVoiceFailure { waiter.reconcilePinned(fake, bluetooth) }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, failure.message)
        assertEquals(listOf(bluetooth), fake.requested)
        assertEquals(0L, testScheduler.currentTime)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)
    }

    @Test
    fun pinnedRecoveryTimesOutAndCancelsCleanly() = runTest {
        val fake = activeFallbackSetup()
        val waiter = PlaybackRouteWaiter()
        val failure = expectVoiceFailure { waiter.reconcilePinned(fake, bluetooth) }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, failure.message)
        assertEquals(3_000L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
        assertNull(waiter.pinnedTarget)
        fake.actual = bluetooth
        waiter.wake()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, fake.requested.size)

        val cancelled = activeFallbackSetup()
        val cancelWaiter = PlaybackRouteWaiter()
        var completed: AudioRoute? = null
        var cancelFailure: VoiceFailure? = null
        val job = launch {
            try {
                completed = cancelWaiter.reconcilePinned(cancelled, bluetooth).actual
            } catch (e: VoiceFailure) {
                cancelFailure = e
            }
        }
        runCurrent()
        assertEquals(listOf(bluetooth), cancelled.requested)
        cancelWaiter.cancel()
        runCurrent()
        assertEquals(CALL_AUDIO_INACTIVE_ERROR, cancelFailure?.message)
        assertNull(completed)
        assertNull(cancelWaiter.pendingTarget)
        assertNull(cancelWaiter.pinnedTarget)
        cancelled.actual = bluetooth
        cancelWaiter.wake()
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(completed)
        job.join()
    }

    @Test
    fun alreadyRoutedAndSynchronouslyAppliedSwitchDoNotWait() = runTest {
        val routed = FakeAccess().apply {
            preference = bluetooth
            actual = bluetooth
            activeExternalId = bluetooth.id
            available = null
        }
        val waiter = PlaybackRouteWaiter()
        val ready = waiter.reconcile(routed)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(bluetooth, ready.actual)
        assertTrue(routed.requested.isEmpty())
        assertNull(waiter.pendingTarget)

        val synchronous = idlePendingSetup()
        synchronous.requestResult = { target ->
            synchronous.actual = target
            RouteSwitchResult.ACCEPTED
        }
        val readyAfterRequest = PlaybackRouteWaiter().reconcile(synchronous)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(bluetooth, readyAfterRequest.actual)
        assertEquals(listOf(bluetooth), synchronous.requested)
    }

    @Test
    fun timeoutFailsClosedAtThreeSecondsWithoutPollingOrRetry() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        val failure = expectVoiceFailure { waiter.reconcile(fake) }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, failure.message)
        assertEquals(3_000L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
        fake.actual = bluetooth
        waiter.wake()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, fake.requested.size)
        assertEquals(listOf(bluetooth), fake.requested)
    }

    @Test
    fun callerCancellationCleansPendingWaitAndNeverStartsLater() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        var completed: AudioRoute? = null
        var caught: Throwable? = null
        val job = launch {
            try {
                completed = waiter.reconcile(fake).actual
            } catch (t: Throwable) {
                caught = t
                if (t is CancellationException) throw t
            }
        }
        runCurrent()
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(completed)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
        assertNull(completed)
        assertNull(waiter.pendingTarget)
        fake.actual = bluetooth
        waiter.wake()
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(completed)
    }

    @Test
    fun externalCancelFailsPromptlyAndCleansWaitState() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        var completed: AudioRoute? = null
        var failure: VoiceFailure? = null
        val job = launch {
            try {
                completed = waiter.reconcile(fake).actual
            } catch (e: VoiceFailure) {
                failure = e
            }
        }
        runCurrent()
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(failure)
        waiter.cancel()
        runCurrent()
        assertEquals(CALL_AUDIO_INACTIVE_ERROR, failure?.message)
        assertNull(completed)
        assertEquals(0L, testScheduler.currentTime)
        assertNull(waiter.pendingTarget)
        fake.actual = bluetooth
        waiter.wake()
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(completed)
        job.join()
    }

    @Test
    fun snapshotInvalidationDuringWaitFailsClosed() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.failure = VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
            waiter.wake()
        }
        val failure = expectVoiceFailure { waiter.reconcile(fake) }
        assertEquals(CALL_AUDIO_INACTIVE_ERROR, failure.message)
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun staleWrongAndDuplicateCallbacksCannotConfirmEarly() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.actual = usb
            waiter.wake()
            delay(50)
            waiter.wake()
            delay(50)
            fake.actual = speaker
            waiter.wake()
            delay(100)
            fake.actual = earpiece
            waiter.wake()
            delay(242)
            fake.actual = bluetooth
            waiter.wake()
        }
        val ready = waiter.reconcile(fake)
        assertEquals(542L, testScheduler.currentTime)
        assertEquals(bluetooth, ready.actual)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun manualSelectionWhileWaitingFollowsNewRouteWithoutStartingStaleTarget() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.preference = usb
            fake.activeExternalId = bluetooth.id
            waiter.onManualSelection(usb)
            waiter.wake()
            delay(50)
            fake.actual = bluetooth
            waiter.wake()
            delay(100)
            fake.actual = usb
            waiter.wake()
        }
        val ready = waiter.reconcile(fake)
        assertEquals(250L, testScheduler.currentTime)
        assertEquals(usb, ready.actual)
        assertEquals(listOf(bluetooth), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun retargetDoesNotExtendWaitDeadline() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(2_000)
            fake.preference = usb
            waiter.wake()
        }
        val failure = expectVoiceFailure { waiter.reconcile(fake) }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, failure.message)
        assertEquals(3_000L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth, usb), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun preferenceChangeWhileWaitingRetargetsToNewSelection() = runTest {
        val fake = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(100)
            fake.preference = usb
            waiter.wake()
            delay(200)
            fake.actual = usb
            waiter.wake()
        }
        val ready = waiter.reconcile(fake)
        assertEquals(300L, testScheduler.currentTime)
        assertEquals(usb, ready.actual)
        assertEquals(listOf(bluetooth, usb), fake.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun unavailableRejectedAndDisconnectedTargetsFailClosed() = runTest {
        val unavailable = FakeAccess().apply {
            preference = bluetooth
            actual = earpiece
            frameworkIdle = false
            available = listOf(earpiece, speaker)
        }
        val unavailableFailure = expectVoiceFailure {
            PlaybackRouteWaiter().reconcile(unavailable)
        }
        assertEquals(SELECTED_ROUTE_UNAVAILABLE_ERROR, unavailableFailure.message)
        assertTrue(unavailable.requested.isEmpty())

        val rejected = idlePendingSetup().apply {
            requestResult = { RouteSwitchResult.REJECTED }
        }
        val rejectedFailure = expectVoiceFailure {
            PlaybackRouteWaiter().reconcile(rejected)
        }
        assertEquals(ROUTE_SWITCH_FAILED_ERROR, rejectedFailure.message)
        assertEquals(listOf(bluetooth), rejected.requested)

        val requestUnavailable = idlePendingSetup().apply {
            requestResult = { RouteSwitchResult.UNAVAILABLE }
        }
        val requestUnavailableFailure = expectVoiceFailure {
            PlaybackRouteWaiter().reconcile(requestUnavailable)
        }
        assertEquals(SELECTED_ROUTE_UNAVAILABLE_ERROR, requestUnavailableFailure.message)
        assertEquals(0L, testScheduler.currentTime)

        val disconnected = idlePendingSetup()
        val waiter = PlaybackRouteWaiter()
        launch {
            delay(200)
            disconnected.available = listOf(earpiece, speaker)
            waiter.wake()
        }
        val disconnectedFailure = expectVoiceFailure { waiter.reconcile(disconnected) }
        assertEquals(ACTIVE_AUDIO_DEVICE_LOST_ERROR, disconnectedFailure.message)
        assertEquals(200L, testScheduler.currentTime)
        assertEquals(listOf(bluetooth), disconnected.requested)
        assertNull(waiter.pendingTarget)
    }

    @Test
    fun clearUnavailableBuiltInDelegatesAndFailureFailsClosed() = runTest {
        val fake = FakeAccess().apply {
            preference = speaker
            actual = earpiece
            frameworkIdle = false
            available = listOf(earpiece)
        }
        val waiter = PlaybackRouteWaiter()
        val ready = waiter.reconcile(fake)
        assertEquals(earpiece, ready.actual)
        assertEquals(1, fake.clearCalls)
        assertTrue(fake.requested.isEmpty())
        assertNull(waiter.pendingTarget)

        val failing = FakeAccess().apply {
            preference = speaker
            actual = earpiece
            frameworkIdle = false
            available = listOf(earpiece)
            clearResult = false
        }
        val failure = expectVoiceFailure { PlaybackRouteWaiter().reconcile(failing) }
        assertEquals(RESET_DEFAULT_ROUTE_ERROR, failure.message)
        assertEquals(1, failing.clearCalls)
        assertEquals(0L, testScheduler.currentTime)
    }

    private suspend fun expectVoiceFailure(block: suspend () -> Unit): VoiceFailure {
        try {
            block()
        } catch (e: VoiceFailure) {
            return e
        }
        throw AssertionError("Expected VoiceFailure")
    }

    private class FakeAccess : PlaybackRouteAccess {
        var preference: AudioRoute? = null
        var actual: AudioRoute? = null
        var activeExternalId: Int? = null
        var frameworkIdle: Boolean = false
        var available: List<AudioRoute>? = null
        var failure: VoiceFailure? = null
        var requestResult: (AudioRoute) -> RouteSwitchResult = { RouteSwitchResult.ACCEPTED }
        val requested = mutableListOf<AudioRoute>()
        var clearResult = true
        var clearCalls = 0

        override fun snapshot(awaitingTarget: AudioRoute?): PlaybackRouteSnapshot {
            failure?.let { throw it }
            val idle = frameworkIdle
            if (idle) frameworkIdle = false
            return PlaybackRouteSnapshot(
                preference = preference,
                actual = actual,
                activeExternalId = activeExternalId,
                frameworkIdle = idle,
                available = available,
            )
        }

        override fun requestSwitch(target: AudioRoute): RouteSwitchResult {
            requested += target
            return requestResult(target)
        }

        override fun clearBuiltInRoute(): Boolean {
            clearCalls++
            return clearResult
        }
    }
}
