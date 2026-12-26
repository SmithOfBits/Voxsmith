package com.smithofbits.voxsmith.app

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.R
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Line
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Denied-permission notification checks. Nothing here grants or revokes runtime permissions,
 * posts notifications, creates/deletes channels, or changes system/test settings; the settings
 * and controls are inspected as built objects and immutable PendingIntents.
 */
@RunWith(AndroidJUnit4::class)
class CallNotificationInstrumentedTest {
    private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun actionsOf(notification: Notification): List<Notification.Action> =
        notification.actions?.toList().orEmpty()

    private fun titlesOf(notification: Notification): List<String> =
        actionsOf(notification).map { it.title.toString() }

    @Test
    fun availableFailsClosedWithoutExplicitPostNotificationGrant() {
        val context = context()
        assumeTrue(
            "POST_NOTIFICATIONS must remain denied for this check",
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED,
        )
        assertFalse(CallNotification.available(context))
        assertFalse(CallNotification.available(context, create = false))
        assertFalse(CallNotification.available(context, create = true))
        assertFalse(CallNotification.posted(context, "posted-token-${System.nanoTime()}"))
    }

    @Test
    fun notificationChannelSpecIsLowSilentPublicAndUnbadged() {
        val channel = CallNotification.newChannel()
        assertEquals(CallNotification.CHANNEL_ID, channel.id)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.shouldShowLights())
        assertFalse(channel.canShowBadge())
        assertEquals(Notification.VISIBILITY_PUBLIC, channel.lockscreenVisibility)
        assertFalse(channel.description.isNullOrBlank())
    }

    @Test
    fun buildShowsGenericStatusControlsIconAndNoSensitiveContent() {
        val context = context()
        val request = Request(
            id = "request-id-secret",
            title = "Secret approval title",
            detail = "Secret approval detail",
            kind = RequestKind.PERMISSION,
            options = mapOf("Secret allow option" to "Secret option value"),
        )
        val state = CallState(
            active = true,
            phase = Phase.Speaking,
            muted = true,
            request = request,
            transcript = listOf(Line(true, "Secret prompt text"), Line(false, "Secret reply text")),
            error = "Secret error text",
            muteRevision = 5L,
        )
        val token = "synthetic-token-${System.nanoTime()}"
        val notification = CallNotification.build(context, token, state)

        assertEquals(CallNotification.CHANNEL_ID, notification.channelId)
        assertEquals(R.drawable.ic_call_status, notification.smallIcon.resId)
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
        assertEquals(Notification.CATEGORY_SERVICE, notification.category)
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue((notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertTrue((notification.flags and Notification.FLAG_LOCAL_ONLY) != 0)
        assertEquals(0, notification.flags and Notification.FLAG_AUTO_CANCEL)
        @Suppress("DEPRECATION")
        val sound = notification.sound
        @Suppress("DEPRECATION")
        val vibrate = notification.vibrate
        assertNull("Call notification must not add sound", sound)
        assertNull("Call notification must not vibrate", vibrate)

        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertEquals("Voxsmith call", title)
        assertEquals("Speaking · Action required · Muted", text)
        assertEquals(token, extras.getString(CallNotification.EXTRA_TOKEN))
        assertEquals(5L, extras.getLong(CallNotification.EXTRA_GENERATION, -1L))

        val sensitive = listOf(
            "request-id-secret",
            "Secret approval title",
            "Secret approval detail",
            "Secret allow option",
            "Secret option value",
            "Secret prompt text",
            "Secret reply text",
            "Secret error text",
        )
        for (value in sensitive) {
            assertFalse("title leaked $value", title.contains(value))
            assertFalse("text leaked $value", text.contains(value))
            for (key in extras.keySet()) {
                @Suppress("DEPRECATION")
                val extra = extras.get(key)
                if (extra is CharSequence) {
                    assertFalse("extras $key leaked $value", extra.toString().contains(value))
                } else if (extra is Array<*>) {
                    for (item in extra) {
                        if (item is CharSequence) {
                            assertFalse("extras $key leaked $value", item.toString().contains(value))
                        }
                    }
                }
            }
        }

        assertEquals(listOf("Unmute", "End"), titlesOf(notification))
        val actions = actionsOf(notification)
        assertTrue("Unmute must require authentication", actions[0].isAuthenticationRequired)
        assertFalse("End must work without unlock authentication", actions[1].isAuthenticationRequired)
        for (action in actions) {
            assertTrue(action.actionIntent.isBroadcast)
            assertTrue(action.actionIntent.isImmutable)
            assertFalse(action.actionIntent.isActivity)
        }
        assertNotNull(notification.contentIntent)
        assertNotNull(notification.deleteIntent)
        assertTrue(notification.contentIntent.isActivity)
        assertTrue(notification.contentIntent.isImmutable)
        assertTrue(notification.deleteIntent.isBroadcast)
        assertTrue(notification.deleteIntent.isImmutable)
    }

    @Test
    fun buildKeepsControlsForDefaultStateAndEveryUpdate() {
        val context = context()
        val token = "update-token-${System.nanoTime()}"

        val first = CallNotification.build(context, token, CallState(active = true))
        assertEquals("Call active", first.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(listOf("Mute", "End"), titlesOf(first))
        assertEquals(0L, first.extras.getLong(CallNotification.EXTRA_GENERATION, -1L))
        actionsOf(first).forEach { assertFalse(it.isAuthenticationRequired) }
        assertNotNull(first.contentIntent)
        assertNotNull(first.deleteIntent)

        for (phase in Phase.entries) {
            val notification = CallNotification.build(
                context,
                token,
                CallState(active = true, phase = phase),
            )
            assertEquals("phase $phase", listOf("Mute", "End"), titlesOf(notification))
            assertTrue(notification.contentIntent.isActivity)
            assertTrue(notification.deleteIntent.isBroadcast)
        }
        val mutedRevision = 2L
        for (phase in Phase.entries) {
            val notification = CallNotification.build(
                context,
                token,
                CallState(active = true, phase = phase, muted = true, muteRevision = mutedRevision),
            )
            assertEquals("muted phase $phase", listOf("Unmute", "End"), titlesOf(notification))
            assertTrue(actionsOf(notification)[0].isAuthenticationRequired)
            assertFalse(actionsOf(notification)[1].isAuthenticationRequired)
            assertTrue(notification.deleteIntent.isBroadcast)
            assertEquals(
                mutedRevision,
                notification.extras.getLong(CallNotification.EXTRA_GENERATION, -1L),
            )
        }

        val paused = CallNotification.build(
            context,
            token,
            CallState(
                active = true,
                phase = Phase.Speaking,
                muted = true,
                audioPaused = true,
                muteRevision = mutedRevision,
            ),
        )
        assertEquals(listOf("Open app", "End"), titlesOf(paused))
        assertTrue(actionsOf(paused)[0].actionIntent.isActivity)
        assertTrue(actionsOf(paused)[0].actionIntent.isImmutable)
        assertTrue(actionsOf(paused)[1].actionIntent.isBroadcast)
        assertEquals(
            "Speaking · Audio paused · Muted",
            paused.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )

        val mutedWaitingState = CallState(
            active = true,
            phase = Phase.Waiting,
            muted = true,
            muteRevision = mutedRevision,
        )
        val mutedWaiting = CallNotification.build(context, token, mutedWaitingState)
        val mutedWaitingGeneration = mutedWaiting.extras.getLong(CallNotification.EXTRA_GENERATION, -1L)
        val mutedSpeakingState = mutedWaitingState.copy(phase = Phase.Speaking)
        val mutedSpeaking = CallNotification.build(context, token, mutedSpeakingState)
        val mutedSpeakingGeneration = mutedSpeaking.extras.getLong(CallNotification.EXTRA_GENERATION, -1L)
        assertEquals(mutedRevision, mutedWaitingGeneration)
        assertEquals(
            "Status updates in the same mute revision must keep Unmute current",
            mutedWaitingGeneration,
            mutedSpeakingGeneration,
        )
        assertEquals(listOf("Unmute", "End"), titlesOf(mutedSpeaking))

        val updatedRevision = 3L
        val updatedState = CallState(
            active = true,
            phase = Phase.Waiting,
            muted = false,
            muteRevision = updatedRevision,
        )
        val updated = CallNotification.build(context, token, updatedState)
        val updatedGeneration = updated.extras.getLong(CallNotification.EXTRA_GENERATION, -1L)
        assertEquals(updatedRevision, updatedGeneration)
        assertTrue(
            "Changing mute revision must advance the action generation",
            updatedGeneration > mutedSpeakingGeneration,
        )
        assertEquals(listOf("Mute", "End"), titlesOf(updated))
        assertEquals(token, updated.extras.getString(CallNotification.EXTRA_TOKEN))
        assertNotEquals(
            CallNotification.display(mutedSpeakingState),
            CallNotification.display(updatedState),
        )
        assertFalse(
            "A stale Unmute revision must not match the updated call state",
            CallNotification.unmuteStateMatches(updatedState, sameToken = true, generation = mutedRevision),
        )
        assertTrue(CallNotification.muteStateMatches(updatedState, true, updatedRevision))
        assertFalse(CallNotification.canDeliverUnmute(context, token, mutedRevision))
    }

    @Test
    fun controlPendingIntentsAreExplicitImmutableAndAllowlisted() {
        val context = context()
        val token = "control-token-${System.nanoTime()}"
        val notification = CallNotification.build(
            context,
            token,
            CallState(active = true, phase = Phase.Muted, muted = true, muteRevision = 3L),
        )
        assertEquals(
            3L,
            notification.extras.getLong(CallNotification.EXTRA_GENERATION, -1L),
        )
        val actions = actionsOf(notification)
        assertEquals(listOf("Unmute", "End"), actions.map { it.title.toString() })
        for (action in actions) {
            val pending = action.actionIntent
            assertTrue(pending.isBroadcast)
            assertTrue(pending.isImmutable)
            assertFalse(pending.isActivity)
            assertFalse(pending.isService)
            assertFalse(pending.isForegroundService)
        }
        assertTrue(notification.deleteIntent.isBroadcast)
        assertTrue(notification.deleteIntent.isImmutable)

        val open = CallNotification.openAppIntent(context)
        assertEquals(MainActivity::class.java.name, open.component?.className)
        assertEquals(context.packageName, open.component?.packageName)
        assertTrue((open.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0)
        assertTrue((open.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)
        assertTrue((open.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        fun controlIntent(
            control: String,
            tokenValue: String? = token,
            generation: Long = 1L,
            action: String = CallNotification.ACTION_CONTROL,
        ): Intent = Intent(context, CallControlReceiver::class.java).apply {
            this.action = action
            if (tokenValue != null) putExtra(CallNotification.EXTRA_TOKEN, tokenValue)
            putExtra(CallNotification.EXTRA_CONTROL, control)
            putExtra(CallNotification.EXTRA_GENERATION, generation)
        }

        assertEquals(
            CallControlRequest(token, CallControl.MUTE, 1L),
            CallNotification.parseControlIntent(controlIntent("mute")),
        )
        assertEquals(CallControl.UNMUTE, CallNotification.parseControlIntent(controlIntent("unmute"))?.control)
        assertEquals(CallControl.END, CallNotification.parseControlIntent(controlIntent("end"))?.control)
        assertEquals(CallControl.END, CallNotification.parseControlIntent(controlIntent("dismiss"))?.control)

        assertNull(CallNotification.parseControlIntent(null))
        assertNull(CallNotification.parseControlIntent(controlIntent("mute", action = "wrong.action")))
        assertNull(CallNotification.parseControlIntent(controlIntent("mute", tokenValue = null)))
        assertNull(CallNotification.parseControlIntent(controlIntent("mute", tokenValue = "   ")))
        for (raw in listOf("Mute", "Unmute", "End", "open", "start-service", "")) {
            assertNull(
                "control $raw must be rejected",
                CallNotification.parseControlIntent(controlIntent(raw)),
            )
        }

        val receiver = CallControlReceiver()
        receiver.onReceive(context, null)
        receiver.onReceive(context, controlIntent("mute", action = "wrong.action"))
        receiver.onReceive(context, controlIntent("mute", tokenValue = "   "))
        receiver.onReceive(context, controlIntent("unknown"))

        val generation = 3L
        assertFalse(CallNotification.posted(context, token))
        assertFalse(CallNotification.notificationPosted(context, token, generation))
        assertFalse(CallNotification.canDeliverUnmute(context, token, generation))
        receiver.onReceive(context, controlIntent("unmute", generation = generation))

        val coalescedToken = "coalesced-token-${System.nanoTime()}"
        val oldMuted = CallState(active = true, phase = Phase.Muted, muted = true, muteRevision = 2L)
        val remuted = CallState(active = true, phase = Phase.Muted, muted = true, muteRevision = 4L)
        val oldNotification = CallNotification.build(context, coalescedToken, oldMuted)
        val remutedNotification = CallNotification.build(context, coalescedToken, remuted)
        assertEquals(2L, oldNotification.extras.getLong(CallNotification.EXTRA_GENERATION, -1L))
        assertEquals(4L, remutedNotification.extras.getLong(CallNotification.EXTRA_GENERATION, -1L))
        assertNotEquals(CallNotification.display(oldMuted), CallNotification.display(remuted))
        assertFalse(
            "An older PendingIntent must not unmute a later mute revision",
            CallNotification.unmuteStateMatches(
                remuted,
                sameToken = true,
                generation = 2L,
            ),
        )
        assertTrue(
            CallNotification.unmuteStateMatches(
                remuted,
                sameToken = true,
                generation = 4L,
            ),
        )
    }

    @Test
    fun unmuteGuardRequiresUnlockedInteractiveMicAndCurrentAction() {
        assertTrue(
            CallNotification.unmuteAllowed(
                keyguardLocked = false,
                interactive = true,
                micPermissionGranted = true,
                micOpAllowed = true,
                microphoneMuted = false,
                actionCurrent = true,
            )
        )
        val rejected = listOf(
            CallNotification.unmuteAllowed(true, true, true, true, false, true),
            CallNotification.unmuteAllowed(false, false, true, true, false, true),
            CallNotification.unmuteAllowed(false, true, false, true, false, true),
            CallNotification.unmuteAllowed(false, true, true, false, false, true),
            CallNotification.unmuteAllowed(false, true, true, true, true, true),
            CallNotification.unmuteAllowed(false, true, true, true, false, false),
        )
        rejected.forEach { assertFalse(it) }

        val context = context()
        assumeTrue(
            "RECORD_AUDIO must remain denied for this check",
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED,
        )
        val keyguard = requireNotNull(context.getSystemService(KeyguardManager::class.java))
        val power = requireNotNull(context.getSystemService(PowerManager::class.java))
        val unlocked = !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
        val interactive = power.isInteractive
        assertFalse(
            "Denied microphone permission must block Unmute even when unlocked and interactive",
            CallNotification.unmuteAllowed(
                keyguardLocked = !unlocked,
                interactive = interactive,
                micPermissionGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED,
                micOpAllowed = true,
                microphoneMuted = false,
                actionCurrent = true,
            )
        )
        assertFalse(CallNotification.canDeliverUnmute(context, "no-active-token", Long.MAX_VALUE))
        assertFalse(CallNotification.canDeliverUnmute(context, "", 1L))
        assertFalse(CallNotification.canDeliverUnmute(context, "no-active-token", 0L))
    }
}
