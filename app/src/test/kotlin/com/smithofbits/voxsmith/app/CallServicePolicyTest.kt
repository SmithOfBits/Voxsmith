package com.smithofbits.voxsmith.app

import android.app.NotificationManager
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallServicePolicyTest {
    private fun display(status: String): CallNotificationDisplay =
        CallNotificationDisplay(visible = true, status = status)

    @Test
    fun taskRemovalEndsOnlyMatchingActiveOwnerAndToken() {
        assertEquals(
            "a",
            CallServicePolicy.taskRemovalTarget(
                activeToken = "a",
                activeOwnerToken = "a",
                sameOwner = true,
            ),
        )
        assertEquals(
            null,
            CallServicePolicy.taskRemovalTarget(
                activeToken = "a",
                activeOwnerToken = "b",
                sameOwner = true,
            ),
        )
        assertEquals(
            null,
            CallServicePolicy.taskRemovalTarget(
                activeToken = "a",
                activeOwnerToken = "a",
                sameOwner = false,
            ),
        )
        assertEquals(
            null,
            CallServicePolicy.taskRemovalTarget(
                activeToken = null,
                activeOwnerToken = "a",
                sameOwner = true,
            ),
        )
        assertEquals(
            null,
            CallServicePolicy.taskRemovalTarget(
                activeToken = "a",
                activeOwnerToken = null,
                sameOwner = true,
            ),
        )
        assertEquals(
            null,
            CallServicePolicy.taskRemovalTarget(
                activeToken = " ",
                activeOwnerToken = " ",
                sameOwner = true,
            ),
        )
    }

    @Test
    fun startDecisionsRejectStaleAndNullTokensBeforeDuplicates() {
        assertEquals(
            CallStartDecision.Stale,
            CallServicePolicy.startDecision(requested = null, owner = "a", active = null),
        )
        assertEquals(
            CallStartDecision.Stale,
            CallServicePolicy.startDecision(requested = "", owner = "a", active = null),
        )
        assertEquals(
            CallStartDecision.Stale,
            CallServicePolicy.startDecision(requested = "  ", owner = "a", active = null),
        )
        assertEquals(
            CallStartDecision.Stale,
            CallServicePolicy.startDecision(requested = "a", owner = null, active = "a"),
        )
        assertEquals(
            CallStartDecision.Stale,
            CallServicePolicy.startDecision(requested = "old", owner = "new", active = "old"),
        )
    }

    @Test
    fun matchingStartReplacesAnActiveTokenAndDuplicateIsIdempotent() {
        assertEquals(
            CallStartDecision.Start(replacesActive = false),
            CallServicePolicy.startDecision(requested = "a", owner = "a", active = null),
        )
        assertEquals(
            CallStartDecision.Start(replacesActive = true),
            CallServicePolicy.startDecision(requested = "b", owner = "b", active = "a"),
        )
        assertEquals(
            CallStartDecision.Duplicate,
            CallServicePolicy.startDecision(requested = "a", owner = "a", active = "a"),
        )
    }

    @Test
    fun confirmationIsBoundedAndCappedByRemainingTime() {
        assertEquals(ConfirmDecision.Retry(50), CallServicePolicy.confirmStep(0))
        assertEquals(ConfirmDecision.Retry(50), CallServicePolicy.confirmStep(-100))
        assertEquals(ConfirmDecision.Retry(50), CallServicePolicy.confirmStep(200))
        assertEquals(ConfirmDecision.Retry(10), CallServicePolicy.confirmStep(1_490))
        assertEquals(ConfirmDecision.Retry(1), CallServicePolicy.confirmStep(1_499))
        assertEquals(ConfirmDecision.TimedOut, CallServicePolicy.confirmStep(1_500))
        assertEquals(ConfirmDecision.TimedOut, CallServicePolicy.confirmStep(5_000))
    }

    @Test
    fun displayPolicyDeduplicatesAndThrottlesDistinctKeys() {
        val policy = CallNotificationUpdatePolicy(minIntervalMs = 500)
        policy.markPosted(display("connecting"), 0)

        assertEquals(DisplayUpdateDecision.None, policy.onDisplay(display("connecting"), 100))
        assertEquals(DisplayUpdateDecision.Schedule(450), policy.onDisplay(display("listening"), 50))
        assertEquals(DisplayUpdateDecision.Schedule(400), policy.onDisplay(display("waiting"), 100))
        assertEquals(DisplayUpdateDecision.Schedule(100), policy.onDisplay(display("speaking"), 400))
        assertEquals(DisplayUpdateDecision.PostNow, policy.onDisplay(display("speaking"), 500))
        assertEquals(DisplayUpdateDecision.None, policy.onDisplay(display("speaking"), 900))
        assertEquals(DisplayUpdateDecision.Schedule(100), policy.onDisplay(display("muted"), 900))
        assertEquals(DisplayUpdateDecision.PostNow, policy.onDisplay(display("muted"), 1_000))
    }

    @Test
    fun unstartedDisplayPolicyPostsOnceAndBoundaryIsImmediate() {
        val policy = CallNotificationUpdatePolicy(minIntervalMs = 500)
        assertEquals(DisplayUpdateDecision.PostNow, policy.onDisplay(display("first"), 100))
        assertEquals(DisplayUpdateDecision.None, policy.onDisplay(display("first"), 5_000))
        assertEquals(DisplayUpdateDecision.PostNow, policy.onDisplay(display("second"), 5_200))
        assertEquals(DisplayUpdateDecision.Schedule(499), policy.onDisplay(display("third"), 5_201))
        assertEquals(DisplayUpdateDecision.PostNow, policy.onDisplay(display("fourth"), 5_700))
    }

    @Test
    fun rapidDistinctUpdatesConflateToLatestWithoutLosingMute() {
        val policy = CallNotificationUpdatePolicy(minIntervalMs = 500)
        policy.markPosted(display("connecting"), 0)
        val posted = mutableListOf<String>()
        var pending: Pair<String, Long>? = null

        fun submit(key: String, nowMs: Long) {
            when (val decision = policy.onDisplay(display(key), nowMs)) {
                DisplayUpdateDecision.None -> pending = null
                DisplayUpdateDecision.PostNow -> {
                    pending = null
                    posted += key
                }
                is DisplayUpdateDecision.Schedule -> {
                    val deadline = pending?.second ?: (nowMs + decision.delayMs)
                    pending = key to deadline
                }
            }
        }

        submit("listening", 10)
        submit("transcribing", 200)
        submit("speaking", 450)
        assertEquals(emptyList<String>(), posted)
        assertEquals("speaking" to 500L, pending)

        submit(pending!!.first, 500)
        assertEquals(listOf("speaking"), posted)
        assertEquals(null, pending)

        submit("muted", 600)
        assertEquals(emptyList<String>(), posted.drop(1))
        assertEquals("muted" to 1_000L, pending)
        submit(pending!!.first, 1_000)
        assertEquals(listOf("speaking", "muted"), posted)
    }

    @Test
    fun revertedDisplayChangeCancelsTrailingUpdate() {
        val policy = CallNotificationUpdatePolicy(minIntervalMs = 500)
        policy.markPosted(display("listening"), 0)
        assertEquals(DisplayUpdateDecision.Schedule(400), policy.onDisplay(display("muted"), 100))
        assertEquals(DisplayUpdateDecision.None, policy.onDisplay(display("listening"), 200))
        assertEquals(DisplayUpdateDecision.Schedule(300), policy.onDisplay(display("muted"), 200))
        assertEquals(DisplayUpdateDecision.PostNow, policy.onDisplay(display("muted"), 500))
    }

    @Test
    fun audioPausedIsPartOfTheDisplayKey() {
        val base = CallState(active = true, phase = Phase.Listening)
        val paused = base.copy(audioPaused = true)
        assertNotEquals(CallNotification.display(base), CallNotification.display(paused))

        val policy = CallNotificationUpdatePolicy(minIntervalMs = 500)
        policy.markPosted(CallNotification.display(base), 0)
        assertEquals(
            DisplayUpdateDecision.Schedule(500),
            policy.onDisplay(CallNotification.display(paused), 0),
        )
    }

    @Test
    fun notificationBlockBroadcastFilterOnlyHandlesRelevantActions() {
        val channel = CallNotification.CHANNEL_ID
        assertTrue(
            CallServicePolicy.relevantNotificationBroadcast(
                NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED,
                null,
                channel,
            )
        )
        assertTrue(
            CallServicePolicy.relevantNotificationBroadcast(
                NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
                channel,
                channel,
            )
        )
        assertTrue(
            CallServicePolicy.relevantNotificationBroadcast(
                NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
                null,
                channel,
            )
        )
        assertFalse(
            CallServicePolicy.relevantNotificationBroadcast(
                NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
                "other_channel",
                channel,
            )
        )
        assertTrue(
            CallServicePolicy.relevantNotificationBroadcast(
                NotificationManager.ACTION_NOTIFICATION_CHANNEL_GROUP_BLOCK_STATE_CHANGED,
                null,
                channel,
            )
        )
        assertFalse(
            CallServicePolicy.relevantNotificationBroadcast(
                "android.intent.action.SOMETHING_ELSE",
                channel,
                channel,
            )
        )
        assertFalse(
            CallServicePolicy.relevantNotificationBroadcast(null, null, channel)
        )
    }

    @Test
    fun initialConnectingStateAndAllLossMessagesAreUsable() {
        assertEquals(true, CallServicePolicy.INITIAL_CONNECTING_STATE.active)
        assertEquals(Phase.Connecting, CallServicePolicy.INITIAL_CONNECTING_STATE.phase)
        for (loss in CallServiceLoss.values()) {
            val message = CallServicePolicy.message(loss)
            assertTrue(message.isNotBlank())
            assertFalse(message.contains('\n'))
        }
    }
}
