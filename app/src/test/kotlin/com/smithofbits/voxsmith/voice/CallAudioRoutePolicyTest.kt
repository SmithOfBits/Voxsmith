package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.voice.RouteAction.ClearBuiltIn
import com.smithofbits.voxsmith.voice.RouteAction.FailExternalLost
import com.smithofbits.voxsmith.voice.RouteAction.FailUnavailable
import com.smithofbits.voxsmith.voice.RouteAction.Ready
import com.smithofbits.voxsmith.voice.RouteAction.Select
import org.junit.Assert.assertEquals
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
