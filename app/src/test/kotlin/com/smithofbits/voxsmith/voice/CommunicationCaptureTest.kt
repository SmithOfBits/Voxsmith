package com.smithofbits.voxsmith.voice

import android.media.AudioDeviceInfo
import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommunicationCaptureTest {
    private val earpiece = InterruptionRoute.EARPIECE
    private val speaker = InterruptionRoute.SPEAKER
    private val sco = InterruptionRoute.BLUETOOTH_SCO
    private val le = InterruptionRoute.BLUETOOTH_LE
    private val other = InterruptionRoute.OTHER

    private val bluetoothRoute = BluetoothRouteSnapshot(
        expectedCommunicationId = 10,
        expectedRoute = sco,
        expectedInputId = 21,
        communicationId = 10,
        communicationRoute = sco,
        matchingOutputId = 10,
        inputId = 21,
        inputRoute = sco,
        matchingInputId = 21,
        silenced = false,
    )

    @Test
    fun frameIsTwentyMillisecondsOfMonoPcm16() {
        assertEquals(16_000, INTERRUPTION_SAMPLE_RATE)
        assertEquals(320, INTERRUPTION_FRAME_SAMPLES)
        assertEquals(
            20,
            INTERRUPTION_FRAME_SAMPLES * 1_000 / INTERRUPTION_SAMPLE_RATE,
        )
    }

    @Test
    fun closedRouteCheckComparesStoredSupportedBaseline() {
        assertNull(CommunicationCapturePolicy.checkCommunicationRoute(7, speaker, 7, speaker))
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkCommunicationRoute(7, speaker, 8, speaker),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkCommunicationRoute(7, speaker, null, null),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkCommunicationRoute(7, speaker, 9, other),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkCommunicationRoute(null, null, 7, speaker),
        )
    }

    @Test
    fun initialRouteNeedsBuiltInEarpieceOrSpeaker() {
        assertNull(CommunicationCapturePolicy.initialRouteFallback(earpiece))
        assertNull(CommunicationCapturePolicy.initialRouteFallback(speaker))
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.initialRouteFallback(other),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.initialRouteFallback(null),
        )
    }

    @Test
    fun communicationRouteMustRemainSameSupportedBuiltInDevice() {
        assertNull(
            CommunicationCapturePolicy.checkCommunicationRoute(4, earpiece, 4, earpiece),
        )
        assertNull(
            CommunicationCapturePolicy.checkCommunicationRoute(5, speaker, 5, speaker),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkCommunicationRoute(4, earpiece, 6, earpiece),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkCommunicationRoute(4, earpiece, 4, speaker),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkCommunicationRoute(4, earpiece, null, null),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkCommunicationRoute(4, earpiece, 9, other),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkCommunicationRoute(null, earpiece, 4, earpiece),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkCommunicationRoute(4, null, 4, earpiece),
        )
    }

    @Test
    fun recorderRouteAllowsInitialNullThenRequiresAvailableBuiltInMic() {
        assertNull(
            CommunicationCapturePolicy.checkRecorderRoute(
                devicePresent = false,
                builtInMic = false,
                available = false,
                recordingStarted = false,
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkRecorderRoute(
                devicePresent = false,
                builtInMic = false,
                available = false,
                recordingStarted = true,
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkRecorderRoute(
                devicePresent = true,
                builtInMic = false,
                available = false,
                recordingStarted = false,
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkRecorderRoute(
                devicePresent = true,
                builtInMic = false,
                available = true,
                recordingStarted = true,
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkRecorderRoute(
                devicePresent = true,
                builtInMic = true,
                available = false,
                recordingStarted = true,
            ),
        )
        assertNull(
            CommunicationCapturePolicy.checkRecorderRoute(
                devicePresent = true,
                builtInMic = true,
                available = true,
                recordingStarted = true,
            ),
        )
    }

    @Test
    fun checkRouteFailsClosedInPriorityOrder() {
        assertNull(validRouteCheck())

        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 6,
                actualCommunicationRoute = earpiece,
                recorderPresent = false,
                recorderBuiltInMic = false,
                recorderAvailable = false,
                recordingStarted = true,
                silenced = true,
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 9,
                actualCommunicationRoute = other,
                recorderPresent = true,
                recorderBuiltInMic = true,
                recorderAvailable = true,
                recordingStarted = true,
                silenced = false,
            ),
        )
        assertEquals(
            InterruptionFallback.SILENCED,
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 4,
                actualCommunicationRoute = earpiece,
                recorderPresent = false,
                recorderBuiltInMic = false,
                recorderAvailable = false,
                recordingStarted = true,
                silenced = true,
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 4,
                actualCommunicationRoute = earpiece,
                recorderPresent = false,
                recorderBuiltInMic = false,
                recorderAvailable = false,
                recordingStarted = true,
                silenced = false,
            ),
        )
        assertNull(
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 4,
                actualCommunicationRoute = earpiece,
                recorderPresent = false,
                recorderBuiltInMic = false,
                recorderAvailable = false,
                recordingStarted = false,
                silenced = false,
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 4,
                actualCommunicationRoute = earpiece,
                recorderPresent = true,
                recorderBuiltInMic = false,
                recorderAvailable = true,
                recordingStarted = true,
                silenced = false,
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkRoute(
                expectedCommunicationId = 4,
                expectedCommunicationRoute = earpiece,
                actualCommunicationId = 4,
                actualCommunicationRoute = earpiece,
                recorderPresent = true,
                recorderBuiltInMic = true,
                recorderAvailable = false,
                recordingStarted = true,
                silenced = false,
            ),
        )
    }

    @Test
    fun initialRouteAcceptsBluetoothCallProfiles() {
        assertNull(CommunicationCapturePolicy.initialRouteFallback(sco))
        assertNull(CommunicationCapturePolicy.initialRouteFallback(le))
    }

    @Test
    fun androidAudioTypesMapToSupportedCallProfilesOnly() {
        assertNull(CommunicationCapturePolicy.routeForDeviceType(null))
        assertEquals(
            earpiece,
            CommunicationCapturePolicy.routeForDeviceType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE),
        )
        assertEquals(
            speaker,
            CommunicationCapturePolicy.routeForDeviceType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
        )
        assertEquals(
            speaker,
            CommunicationCapturePolicy.routeForDeviceType(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
            ),
        )
        assertEquals(
            sco,
            CommunicationCapturePolicy.routeForDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
        )
        assertEquals(
            le,
            CommunicationCapturePolicy.routeForDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET),
        )
        listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_MIC,
        ).forEach {
            assertEquals(other, CommunicationCapturePolicy.routeForDeviceType(it))
        }
    }

    @Test
    fun openRouteRequiresExplicitBluetoothSelectionAndUniqueOutput() {
        assertNull(CommunicationCapturePolicy.openRouteFallback(null, 4, earpiece))
        assertNull(CommunicationCapturePolicy.openRouteFallback(10, 10, sco, 10))
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.openRouteFallback(10, 4, earpiece),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.openRouteFallback(null, 10, sco, 10),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.openRouteFallback(11, 10, sco, 10),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.openRouteFallback(10, 10, sco, null),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.openRouteFallback(10, 10, sco, 11),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.openRouteFallback(10, null, sco, null),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.openRouteFallback(10, 10, other, 10),
        )
    }

    @Test
    fun bluetoothInputResolverRejectsDisagreementAndNeedsActiveRecording() {
        val routed = RecorderInput(21, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        val otherId = RecorderInput(22, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        val otherType = RecorderInput(21, AudioDeviceInfo.TYPE_BLE_HEADSET)
        assertNull(CommunicationCapturePolicy.resolveBluetoothInput(null, null, true))
        assertEquals(
            routed,
            CommunicationCapturePolicy.resolveBluetoothInput(routed, null, false),
        )
        assertEquals(
            routed,
            CommunicationCapturePolicy.resolveBluetoothInput(routed, routed, true),
        )
        assertEquals(
            routed,
            CommunicationCapturePolicy.resolveBluetoothInput(null, routed, true),
        )
        assertNull(CommunicationCapturePolicy.resolveBluetoothInput(null, routed, false))
        assertNull(CommunicationCapturePolicy.resolveBluetoothInput(routed, otherId, true))
        assertNull(CommunicationCapturePolicy.resolveBluetoothInput(routed, otherType, true))
    }

    @Test
    fun bluetoothRouteRequiresExplicitPinnedProfilesAndUniqueEndpoints() {
        assertNull(CommunicationCapturePolicy.checkBluetoothRoute(bluetoothRoute))
        assertNull(
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(expectedInputId = null),
            ),
        )
        assertNull(
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(
                    expectedCommunicationId = 30,
                    expectedRoute = le,
                    communicationId = 30,
                    communicationRoute = le,
                    matchingOutputId = 30,
                    expectedInputId = 41,
                    inputId = 41,
                    inputRoute = le,
                    matchingInputId = 41,
                ),
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(inputRoute = other),
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(inputRoute = le),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(expectedCommunicationId = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(communicationId = null, communicationRoute = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(communicationRoute = le),
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(communicationRoute = other),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(communicationId = 11, matchingOutputId = 11),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(matchingOutputId = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(expectedInputId = 20),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(inputId = 22, matchingInputId = 22),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(matchingInputId = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(inputId = null, inputRoute = null),
            ),
        )
        assertEquals(
            InterruptionFallback.UNSUPPORTED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(expectedRoute = other),
            ),
        )
        assertEquals(
            InterruptionFallback.SILENCED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(silenced = true),
            ),
        )
        assertEquals(
            InterruptionFallback.SILENCED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(silenced = true, inputRoute = other),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(silenced = true, matchingOutputId = null),
            ),
        )
    }

    @Test
    fun closedBluetoothRouteKeepsPinnedInputAndOutputAvailable() {
        assertNull(CommunicationCapturePolicy.checkBluetoothRoute(bluetoothRoute))
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(matchingOutputId = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(matchingInputId = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(matchingInputId = 22),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(inputId = null),
            ),
        )
        assertEquals(
            InterruptionFallback.ROUTE,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(communicationId = 11, matchingOutputId = 11),
            ),
        )
        assertEquals(
            InterruptionFallback.SILENCED,
            CommunicationCapturePolicy.checkBluetoothRoute(
                bluetoothRoute.copy(silenced = true),
            ),
        )
    }

    private fun validRouteCheck(): InterruptionFallback? =
        CommunicationCapturePolicy.checkRoute(
            expectedCommunicationId = 4,
            expectedCommunicationRoute = speaker,
            actualCommunicationId = 4,
            actualCommunicationRoute = speaker,
            recorderPresent = true,
            recorderBuiltInMic = true,
            recorderAvailable = true,
            recordingStarted = true,
            silenced = false,
        )
}
