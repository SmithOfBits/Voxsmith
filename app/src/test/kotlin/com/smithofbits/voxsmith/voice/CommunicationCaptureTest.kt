package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.core.InterruptionFallback
import com.smithofbits.voxsmith.core.InterruptionRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommunicationCaptureTest {
    private val earpiece = InterruptionRoute.EARPIECE
    private val speaker = InterruptionRoute.SPEAKER
    private val other = InterruptionRoute.OTHER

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
