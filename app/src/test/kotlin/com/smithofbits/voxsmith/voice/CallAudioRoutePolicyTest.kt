package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.voice.RouteAction.ClearBuiltIn
import com.smithofbits.voxsmith.voice.RouteAction.FailExternalLost
import com.smithofbits.voxsmith.voice.RouteAction.FailUnavailable
import com.smithofbits.voxsmith.voice.RouteAction.Ready
import com.smithofbits.voxsmith.voice.RouteAction.Select
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioRoutePolicyTest {
    private val earpiece = AudioRoute(1, AudioRouteKind.BUILT_IN)
    private val speaker = AudioRoute(2, AudioRouteKind.BUILT_IN)
    private val bluetooth = AudioRoute(10, AudioRouteKind.EXTERNAL)
    private val usb = AudioRoute(11, AudioRouteKind.EXTERNAL)

    @Test
    fun selectedPreferenceSurvivesMoreThanFiveTurnsAndReselectsOnlyOnMismatch() {
        val selected: AudioRoute = speaker
        var actual: AudioRoute = speaker
        repeat(7) { turn ->
            if (turn % 2 == 0) {
                assertEquals(
                    Ready,
                    CallAudioRoutePolicy.playbackRoute(selected, actual, null, false, null)
                )
            } else {
                actual = earpiece
                val action = CallAudioRoutePolicy.playbackRoute(
                    preference = selected,
                    actual = actual,
                    activeExternalId = null,
                    frameworkIdle = true,
                    available = listOf(earpiece, speaker),
                )
                assertEquals(Select(speaker), action)
                actual = (action as Select).route
            }
            assertEquals(speaker, selected)
        }
        assertEquals(Ready, CallAudioRoutePolicy.playbackRoute(selected, actual, null, false, null))
        assertEquals(Ready, CallAudioRoutePolicy.selectionRoute(selected, listOf(earpiece, speaker)))
    }

    @Test
    fun explicitExternalHeadsetIsRetainedThroughIdleFallbackForNextPlayback() {
        val available = listOf(earpiece, speaker, bluetooth)
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(bluetooth, bluetooth.id, earpiece, true, available)
        )
        assertEquals(Ready, CallAudioRoutePolicy.selectionRoute(bluetooth, available))
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(bluetooth, earpiece, null, true, available)
        )

        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(bluetooth, bluetooth.id, earpiece, true, null)
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(bluetooth, earpiece, null, true, null)
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                bluetooth,
                bluetooth.id,
                earpiece,
                true,
                listOf(earpiece, speaker)
            )
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                bluetooth,
                earpiece,
                null,
                true,
                listOf(earpiece, speaker)
            )
        )
    }

    @Test
    fun activeExternalFallbackAndDisconnectionFailClosed() {
        val available = listOf(earpiece, speaker, bluetooth)
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(bluetooth, bluetooth.id, earpiece, false, available)
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.playbackRoute(bluetooth, earpiece, bluetooth.id, false, available)
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(null, bluetooth.id, earpiece, true, available)
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.playbackRoute(null, earpiece, bluetooth.id, true, available)
        )
        assertEquals(FailExternalLost, CallAudioRoutePolicy.selectionRoute(bluetooth, listOf(earpiece)))
    }

    @Test
    fun differentExternalSwitchNeedsPreviousDeviceStillAvailable() {
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(null, bluetooth.id, usb, false, listOf(bluetooth, usb))
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(null, bluetooth.id, usb, false, listOf(usb))
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(null, bluetooth.id, usb, false, null)
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.playbackRoute(null, usb, bluetooth.id, false, listOf(bluetooth, usb))
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.playbackRoute(null, usb, bluetooth.id, false, listOf(usb))
        )
    }

    @Test
    fun missingBuiltInClearsWhileUnavailableOrMissingExternalPreservesPreference() {
        val withoutSpeaker = listOf(earpiece)
        assertEquals(
            ClearBuiltIn,
            CallAudioRoutePolicy.playbackRoute(speaker, earpiece, null, false, withoutSpeaker)
        )
        assertEquals(ClearBuiltIn, CallAudioRoutePolicy.selectionRoute(speaker, withoutSpeaker))
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(speaker, earpiece, null, false, null)
        )
        assertEquals(Ready, CallAudioRoutePolicy.selectionRoute(speaker, null))

        val withoutExternal = listOf(earpiece, speaker)
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(bluetooth, earpiece, null, false, withoutExternal)
        )
        assertEquals(Ready, CallAudioRoutePolicy.selectionRoute(bluetooth, null))
        assertEquals(Ready, CallAudioRoutePolicy.playbackRoute(null, earpiece, null, false, null))
    }

    @Test
    fun temporaryBuiltInFallbackWhileSwitchingToAvailableExternalIsNotExternalLoss() {
        val available = listOf(earpiece, speaker, bluetooth, usb)
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = earpiece,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = speaker,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = usb,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = false,
                available = available,
            ),
        )
        assertTrue(
            CallAudioRoutePolicy.transientSwitchFallback(bluetooth, bluetooth.id, earpiece, available)
        )
        assertFalse(
            CallAudioRoutePolicy.transientSwitchFallback(bluetooth, usb.id, earpiece, available)
        )
    }

    @Test
    fun missingOrDisconnectedPendingSwitchTargetStillFailsClosed() {
        val withoutBluetooth = listOf(earpiece, speaker, usb)
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = earpiece,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = false,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = earpiece,
                activeExternalId = null,
                frameworkIdle = false,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = earpiece,
                activeExternalId = bluetooth.id,
                frameworkIdle = true,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
    }

    @Test
    fun pendingTargetAvailabilityCheckedEvenWhenActualMatches() {
        val withoutBluetooth = listOf(earpiece, speaker)
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = bluetooth,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = bluetooth,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = null,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                preference = speaker,
                actual = speaker,
                activeExternalId = null,
                frameworkIdle = false,
                available = listOf(earpiece),
                switchTargetId = speaker.id,
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = bluetooth,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = withoutBluetooth,
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = bluetooth,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = null,
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = bluetooth,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = listOf(earpiece, speaker, bluetooth),
                switchTargetId = bluetooth.id,
            ),
        )
    }

    @Test
    fun temporaryNullDeviceWhilePendingExternalTargetAvailableWaitsButStrictLossIsPreserved() {
        val available = listOf(earpiece, speaker, bluetooth)
        val withoutBluetooth = listOf(earpiece, speaker)
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = null,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = null,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = null,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = null,
                frameworkIdle = false,
                available = withoutBluetooth,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = null,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = null,
                frameworkIdle = false,
                available = available,
            ),
        )
    }

    @Test
    fun bluetoothFallbackTargetRequiresExplicitActiveHeadsetWithAvailableFallback() {
        val available = listOf(earpiece, speaker, bluetooth, usb)
        assertEquals(
            bluetooth,
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, earpiece, available, targetIsBluetoothHeadset = true
            ),
        )
        assertEquals(
            bluetooth,
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, null, available, targetIsBluetoothHeadset = true
            ),
        )
        assertEquals(
            bluetooth,
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, speaker, available, targetIsBluetoothHeadset = true
            ),
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                null, bluetooth.id, earpiece, available, targetIsBluetoothHeadset = true
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                speaker, null, earpiece, available, targetIsBluetoothHeadset = true
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, null, earpiece, available, targetIsBluetoothHeadset = true
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, usb.id, earpiece, available, targetIsBluetoothHeadset = true
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, usb, available, targetIsBluetoothHeadset = true
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, bluetooth, available, targetIsBluetoothHeadset = true
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth,
                bluetooth.id,
                AudioRoute(bluetooth.id, AudioRouteKind.BUILT_IN),
                available,
                targetIsBluetoothHeadset = true,
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, earpiece, available, targetIsBluetoothHeadset = false
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth,
                bluetooth.id,
                earpiece,
                listOf(earpiece, speaker),
                targetIsBluetoothHeadset = true,
            )
        )
        assertNull(
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, earpiece, null, targetIsBluetoothHeadset = true
            )
        )
    }

    @Test
    fun explicitExternalFallbackAndMissingAvailabilityGuardCoverFallbackOnly() {
        val withoutBluetooth = listOf(earpiece, speaker)
        assertEquals(bluetooth, CallAudioRoutePolicy.explicitExternalFallback(bluetooth, earpiece))
        assertEquals(bluetooth, CallAudioRoutePolicy.explicitExternalFallback(bluetooth, null))
        assertNull(CallAudioRoutePolicy.explicitExternalFallback(null, earpiece))
        assertNull(CallAudioRoutePolicy.explicitExternalFallback(speaker, earpiece))
        assertNull(CallAudioRoutePolicy.explicitExternalFallback(bluetooth, usb))
        assertNull(CallAudioRoutePolicy.explicitExternalFallback(bluetooth, bluetooth))
        assertNull(
            CallAudioRoutePolicy.explicitExternalFallback(
                bluetooth,
                AudioRoute(bluetooth.id, AudioRouteKind.BUILT_IN),
            )
        )

        assertEquals(
            bluetooth,
            CallAudioRoutePolicy.missingAvailabilityFallbackTarget(bluetooth, earpiece, null),
        )
        assertEquals(
            bluetooth,
            CallAudioRoutePolicy.missingAvailabilityFallbackTarget(bluetooth, null, null),
        )
        assertNull(
            CallAudioRoutePolicy.missingAvailabilityFallbackTarget(
                bluetooth, earpiece, withoutBluetooth
            )
        )
        assertNull(CallAudioRoutePolicy.missingAvailabilityFallbackTarget(bluetooth, usb, null))
        assertNull(CallAudioRoutePolicy.missingAvailabilityFallbackTarget(speaker, earpiece, null))

        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = true,
                available = null,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = false,
                available = null,
            ),
        )
    }

    @Test
    fun idleAndActiveBluetoothFallbackKeepExistingPolicyBoundaries() {
        val available = listOf(earpiece, speaker, bluetooth)
        assertEquals(
            bluetooth,
            CallAudioRoutePolicy.bluetoothFallbackTarget(
                bluetooth, bluetooth.id, earpiece, available, targetIsBluetoothHeadset = true
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = true,
                available = available,
            ),
        )
        assertEquals(
            FailExternalLost,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = false,
                available = available,
            ),
        )
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(
                preference = bluetooth,
                previousExternalId = bluetooth.id,
                actual = earpiece,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = earpiece,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
        assertEquals(
            Select(bluetooth),
            CallAudioRoutePolicy.playbackRoute(
                preference = bluetooth,
                actual = null,
                activeExternalId = bluetooth.id,
                frameworkIdle = false,
                available = available,
                switchTargetId = bluetooth.id,
            ),
        )
    }

    @Test
    fun pendingBuiltInSwitchFailsUnavailableButExistingClearBehaviorIsUnchanged() {
        val withoutSpeaker = listOf(earpiece)
        assertEquals(
            ClearBuiltIn,
            CallAudioRoutePolicy.playbackRoute(speaker, earpiece, null, false, withoutSpeaker)
        )
        assertEquals(
            FailUnavailable,
            CallAudioRoutePolicy.playbackRoute(
                preference = speaker,
                actual = earpiece,
                activeExternalId = null,
                frameworkIdle = false,
                available = withoutSpeaker,
                switchTargetId = speaker.id,
            ),
        )
        assertEquals(
            Select(speaker),
            CallAudioRoutePolicy.playbackRoute(
                preference = speaker,
                actual = earpiece,
                activeExternalId = null,
                frameworkIdle = false,
                available = listOf(earpiece, speaker),
                switchTargetId = speaker.id,
            ),
        )
    }

    @Test
    fun switchDuringPlaybackAndStaleFallbackPreserveNewSelection() {
        val available = listOf(earpiece, speaker, bluetooth, usb)
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(usb, bluetooth.id, usb, false, available)
        )
        assertEquals(Ready, CallAudioRoutePolicy.playbackRoute(usb, usb, bluetooth.id, false, null))
        assertEquals(
            Select(speaker),
            CallAudioRoutePolicy.playbackRoute(speaker, earpiece, null, true, available)
        )
        assertEquals(Ready, CallAudioRoutePolicy.selectionRoute(speaker, available))
        assertEquals(
            Ready,
            CallAudioRoutePolicy.externalRoute(speaker, bluetooth.id, speaker, false, available)
        )
        assertEquals(Ready, CallAudioRoutePolicy.playbackRoute(usb, usb, null, false, null))
    }
}
