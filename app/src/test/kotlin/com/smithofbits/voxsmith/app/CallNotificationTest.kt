package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Line
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallNotificationTest {
    private val secretRequest = Request(
        id = "request-id-secret",
        title = "Secret request title",
        detail = "Secret request detail",
        kind = RequestKind.PERMISSION,
        options = mapOf("Secret option key" to "Secret option value"),
    )
    private val secretValues = listOf(
        "request-id-secret",
        "Secret request title",
        "Secret request detail",
        "Secret option key",
        "Secret option value",
        "Secret prompt",
        "Secret reply",
        "Secret error detail",
    )

    @Test
    fun constantsAndControlEnumMatchTheAgreedInterface() {
        assertTrue(CallNotification.ID > 0)
        assertTrue(CallNotification.CHANNEL_ID.isNotBlank())
        assertEquals(
            listOf(CallControl.MUTE, CallControl.UNMUTE, CallControl.END),
            CallControl.entries,
        )
    }

    @Test
    fun inactiveStatesCollapseToHiddenForCoalescing() {
        val inactive = listOf(
            CallState(),
            CallState(phase = Phase.Error, error = "Secret error detail"),
            CallState(phase = Phase.Ending),
            CallState(
                active = false,
                phase = Phase.Speaking,
                muted = true,
                audioPaused = true,
                request = secretRequest,
                transcript = listOf(Line(true, "Secret prompt"), Line(false, "Secret reply")),
            ),
        )
        for (state in inactive) {
            val display = CallNotification.display(state)
            assertEquals(CallNotificationDisplay(), display)
            assertFalse(display.visible)
            assertEquals("", display.title)
            assertEquals("", display.status)
        }
    }

    @Test
    fun displayMapsEveryPhaseToGenericPublicSafeStatus() {
        val expected = mapOf(
            Phase.Ready to "Call active",
            Phase.Connecting to "Connecting…",
            Phase.Listening to "Listening",
            Phase.Transcribing to "Transcribing",
            Phase.Waiting to "Waiting for reply",
            Phase.Speaking to "Speaking",
            Phase.Muted to "Muted",
            Phase.Reconnecting to "Reconnecting…",
            Phase.Error to "Call error",
            Phase.Ending to "Ending",
        )
        assertEquals(Phase.entries.size, expected.size)
        for ((phase, status) in expected) {
            val display = CallNotification.display(CallState(active = true, phase = phase))
            assertTrue(display.visible)
            assertEquals("Voxsmith call", display.title)
            assertEquals(status, display.status)
            assertFalse(display.muted)
            assertFalse(display.audioPaused)
            assertFalse(display.actionRequired)
        }
    }

    @Test
    fun mutedStatusStaysVisibleWhileSpeakingWithoutDuplication() {
        val speakingMuted = CallNotification.display(
            CallState(active = true, phase = Phase.Speaking, muted = true)
        )
        assertEquals("Speaking · Muted", speakingMuted.status)
        assertTrue(speakingMuted.muted)
        assertFalse(speakingMuted.audioPaused)
        assertFalse(speakingMuted.actionRequired)

        val listeningMuted = CallNotification.display(
            CallState(active = true, phase = Phase.Listening, muted = true)
        )
        assertEquals("Listening · Muted", listeningMuted.status)

        val mutedPhase = CallNotification.display(
            CallState(active = true, phase = Phase.Muted, muted = true)
        )
        assertEquals("Muted", mutedPhase.status)
        assertTrue(mutedPhase.muted)
    }

    @Test
    fun actionRequiredAndAudioPausedStatusesNeverIncludeSensitiveContent() {
        val sensitiveState = CallState(
            active = true,
            phase = Phase.Speaking,
            muted = true,
            request = secretRequest,
            transcript = listOf(Line(true, "Secret prompt"), Line(false, "Secret reply")),
            error = "Secret error detail",
        )
        val display = CallNotification.display(sensitiveState)
        assertTrue(display.visible)
        assertTrue(display.actionRequired)
        assertTrue(display.muted)
        assertFalse(display.audioPaused)
        assertEquals("Speaking · Action required · Muted", display.status)
        for (value in secretValues) {
            assertFalse("title leaked $value", display.title.contains(value))
            assertFalse("status leaked $value", display.status.contains(value))
            val rendered = display.toString()
            assertFalse("toString leaked $value", rendered.contains(value))
        }

        val paused = CallNotification.display(
            CallState(
                active = true,
                phase = Phase.Waiting,
                audioPaused = true,
                muted = true,
                request = secretRequest,
            )
        )
        assertTrue(paused.visible)
        assertTrue(paused.audioPaused)
        assertTrue(paused.actionRequired)
        assertTrue(paused.muted)
        assertEquals("Waiting for reply · Audio paused · Action required · Muted", paused.status)

        val pausedQuiet = CallNotification.display(
            CallState(active = true, phase = Phase.Speaking, audioPaused = true)
        )
        assertEquals("Speaking · Audio paused", pausedQuiet.status)
    }

    @Test
    fun displayEqualityCoalescesIrrelevantStateChanges() {
        val base = CallNotification.display(
            CallState(
                active = true,
                phase = Phase.Waiting,
                request = secretRequest,
                transcript = listOf(Line(true, "Secret prompt")),
                error = "Secret error detail",
            )
        )
        val changedButEquivalent = CallNotification.display(
            CallState(
                active = true,
                phase = Phase.Waiting,
                request = secretRequest.copy(
                    id = "other-id",
                    title = "Other request title",
                    detail = "Other request detail",
                    options = mapOf("Other key" to "Other value"),
                ),
                transcript = listOf(Line(false, "Different reply")),
                error = "Different error detail",
                replying = true,
                canStopSpeaking = true,
            )
        )
        assertEquals(base, changedButEquivalent)

        assertNotEquals(base, CallNotification.display(CallState(active = true, phase = Phase.Waiting)))
        assertNotEquals(
            base,
            CallNotification.display(
                CallState(active = true, phase = Phase.Waiting, request = secretRequest, muteRevision = 1L)
            ),
        )
        assertNotEquals(
            base,
            CallNotification.display(
                CallState(active = true, phase = Phase.Speaking, request = secretRequest)
            ),
        )
        assertNotEquals(
            base,
            CallNotification.display(
                CallState(active = true, phase = Phase.Waiting, request = secretRequest, muted = true)
            ),
        )
        assertNotEquals(
            base,
            CallNotification.display(
                CallState(active = true, phase = Phase.Waiting, request = secretRequest, audioPaused = true)
            ),
        )
        assertNotEquals(
            base,
            CallNotification.display(
                CallState(active = false, phase = Phase.Waiting, request = secretRequest)
            ),
        )
    }

    @Test
    fun controlAllowlistIsExactAndDismissMapsToEnd() {
        val action = CallNotification.ACTION_CONTROL
        assertEquals(CallControl.MUTE, CallNotification.parseControl(action, "token", "mute", 1L)?.control)
        assertEquals(CallControl.UNMUTE, CallNotification.parseControl(action, "token", "unmute", 1L)?.control)
        assertEquals(CallControl.END, CallNotification.parseControl(action, "token", "end", 1L)?.control)
        assertEquals(CallControl.END, CallNotification.parseControl(action, "token", "dismiss", 1L)?.control)
        assertEquals(
            CallControlRequest(token = "token", control = CallControl.UNMUTE, generation = 7L),
            CallNotification.parseControl(action, "token", "unmute", 7L),
        )

        assertNull(CallNotification.parseControl(null, "token", "mute", 1L))
        assertNull(CallNotification.parseControl("other.action", "token", "mute", 1L))
        assertNull(CallNotification.parseControl(action, null, "mute", 1L))
        assertNull(CallNotification.parseControl(action, "", "mute", 1L))
        assertNull(CallNotification.parseControl(action, "  ", "mute", 1L))
        assertNull(CallNotification.parseControl(action, "token", "mute", -1L))
        for (raw in listOf(null, "", "MUTE", "Unmute", "END", "mute ", " dismiss", "start", "open", "service")) {
            assertNull("control $raw must be rejected", CallNotification.parseControl(action, "token", raw, 1L))
        }
        assertEquals(CallControl.END, CallNotification.controlFor("dismiss"))
    }

    @Test
    fun muteRevisionIsAuthoritativeForCoalescedDisplayAndStaleUnmute() {
        val oldMuted = CallState(
            active = true,
            phase = Phase.Muted,
            muted = true,
            muteRevision = 1L,
        )
        val staleDisplay = CallNotification.display(oldMuted)
        assertEquals(1L, staleDisplay.generation)
        assertEquals("Muted", staleDisplay.status)

        // An unmute succeeds (revision 2) and a rapid re-mute (revision 3) restores the same
        // public muted status; the revision must still make the display key unequal so the
        // service does not coalesce away the update.
        val unmuted = oldMuted.copy(muted = false, phase = Phase.Waiting, muteRevision = 2L)
        val remuted = oldMuted.copy(muteRevision = 3L)
        val currentDisplay = CallNotification.display(remuted)
        assertEquals(3L, currentDisplay.generation)
        assertEquals(staleDisplay.status, currentDisplay.status)
        assertNotEquals("Revision must survive status-only coalescing", staleDisplay, currentDisplay)
        assertNotEquals(CallNotification.display(unmuted), currentDisplay)

        assertTrue(CallNotification.unmuteStateMatches(oldMuted, sameToken = true, generation = 1L))
        assertFalse(
            "An older notification's Unmute must not match the re-muted revision",
            CallNotification.unmuteStateMatches(remuted, sameToken = true, generation = 1L),
        )
        assertTrue(CallNotification.unmuteStateMatches(remuted, sameToken = true, generation = 3L))
    }

    @Test
    fun inactivePendingCallAllowsInitialMuteOnlyForTokenAndGenerationZero() {
        val inactive = CallState()
        assertTrue(
            CallNotification.muteRequestAllowed(
                inactive,
                sameToken = true,
                generation = 0L,
                notificationPosted = true,
            )
        )
        assertFalse(CallNotification.muteRequestAllowed(inactive, false, 0L, true))
        assertFalse(CallNotification.muteRequestAllowed(inactive, true, 1L, true))
        assertFalse(CallNotification.muteRequestAllowed(inactive, true, 0L, false))

        val activeConnecting = CallState(active = true, phase = Phase.Connecting)
        assertTrue(CallNotification.muteRequestAllowed(activeConnecting, true, 0L, true))
        assertFalse(
            CallNotification.muteRequestAllowed(
                activeConnecting.copy(muteRevision = 1L),
                true,
                0L,
                true,
            )
        )
    }

    @Test
    fun unmuteAndMuteStateGuardsMatchTheAuthoritativeCallState() {
        val muted = CallState(
            active = true,
            phase = Phase.Muted,
            muted = true,
            muteRevision = 4L,
        )
        assertTrue(CallNotification.unmuteStateMatches(muted, sameToken = true, generation = 4L))
        assertFalse(CallNotification.unmuteStateMatches(muted, sameToken = false, generation = 4L))
        assertFalse(CallNotification.unmuteStateMatches(muted, sameToken = true, generation = 3L))
        assertFalse(CallNotification.unmuteStateMatches(muted.copy(active = false), true, 4L))
        assertFalse(CallNotification.unmuteStateMatches(muted.copy(muted = false), true, 4L))
        assertFalse(CallNotification.unmuteStateMatches(muted.copy(audioPaused = true), true, 4L))

        val unmuted = muted.copy(muted = false, phase = Phase.Listening)
        assertTrue(CallNotification.muteStateMatches(unmuted, sameToken = true, generation = 4L))
        assertTrue("Mute remains idempotent when already muted", CallNotification.muteStateMatches(muted, true, 4L))
        assertFalse(CallNotification.muteStateMatches(unmuted, sameToken = false, generation = 4L))
        assertFalse(CallNotification.muteStateMatches(unmuted, sameToken = true, generation = 3L))
        assertFalse(CallNotification.muteStateMatches(unmuted.copy(active = false), true, 4L))
        assertFalse(CallNotification.muteStateMatches(unmuted.copy(audioPaused = true), true, 4L))
        assertTrue(CallNotification.muteRequestAllowed(unmuted, true, 4L, notificationPosted = true))
        assertFalse(CallNotification.muteRequestAllowed(unmuted, true, 4L, notificationPosted = false))
    }

    @Test
    fun unmutePolicyFailsClosedForEveryGuard() {
        assertTrue(CallNotification.unmuteAllowed(false, true, true, true, false, true))
        assertFalse(CallNotification.unmuteAllowed(true, true, true, true, false, true))
        assertFalse(CallNotification.unmuteAllowed(false, false, true, true, false, true))
        assertFalse(CallNotification.unmuteAllowed(false, true, false, true, false, true))
        assertFalse(CallNotification.unmuteAllowed(false, true, true, false, false, true))
        assertFalse(CallNotification.unmuteAllowed(false, true, true, true, true, true))
        assertFalse(CallNotification.unmuteAllowed(false, true, true, true, false, false))
        assertFalse(CallNotification.unmuteAllowed(true, false, false, false, true, false))
    }
}
