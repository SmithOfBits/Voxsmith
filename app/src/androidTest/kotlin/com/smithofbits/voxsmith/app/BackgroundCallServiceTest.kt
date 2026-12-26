package com.smithofbits.voxsmith.app

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.core.CallAudio
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Conversation
import com.smithofbits.voxsmith.core.InterruptionListener
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus
import com.smithofbits.voxsmith.core.Line
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.RemoteSession
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.RequestKind
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.core.TurnTiming
import com.smithofbits.voxsmith.core.TurnUpdate
import com.smithofbits.voxsmith.core.VoiceInput
import com.smithofbits.voxsmith.core.VoiceOutput
import com.smithofbits.voxsmith.network.OpenCodeClient
import com.smithofbits.voxsmith.network.Session
import com.smithofbits.voxsmith.speech.prepareSpeech
import java.lang.reflect.Field
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://example.invalid"
private val SESSION_A = Session("ses-alpha", "Alpha project", "/synthetic/work/alpha", "prj-alpha")
private const val PROMPT_TEXT = "Synthetic first prompt"
private const val FOLLOW_UP_TEXT = "Synthetic follow up"
private const val PREVIEW_RAW = "Alpha one. Beta two. Gamma"
private const val FINAL_TEXT = "Alpha one. Beta two. Gamma three."
private const val SECOND_FINAL = "Second synthetic reply."
private val SECRET_REQUEST = Request(
    id = "request-secret-id",
    title = "Secret request title",
    detail = "Secret request detail",
    kind = RequestKind.PERMISSION,
)

/**
 * Real-service, synthetic-adapters instrumentation for v0.4.0 Background conversations.
 *
 * The test class only runs on a disposable API 37 debug qemu AVD after an explicit operator
 * grants RECORD_AUDIO and POST_NOTIFICATIONS by adb. It never grants, revokes, or changes
 * runtime permissions, notification channel importance, or system settings during tests.
 * Real [CallService], posted notifications, PendingIntents, and the shared [VoxOwners] store
 * are exercised; speech, audio, and network are bounded deterministic fakes. No real
 * microphone capture, TTS, conversation, or server request happens.
 */
@RunWith(AndroidJUnit4::class)
class BackgroundCallServiceTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Volatile private var qualified = false

    @Before fun requireDisposableEmulatorAndGrantedPermissions() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assumeTrue(
            "Requires explicit API 37 DEBUG build",
            Build.VERSION.SDK_INT == 37 &&
                (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
        assumeTrue("Requires disposable qemu AVD", isQemuAvd())
        assumeTrue(
            "RECORD_AUDIO must be granted by the operator before this class",
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
        assumeTrue(
            "POST_NOTIFICATIONS must be granted by the operator before this class",
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        assumeTrue(
            "Requires an interactive unlocked disposable emulator",
            power?.isInteractive == true &&
                keyguard != null &&
                !keyguard.isKeyguardLocked &&
                !keyguard.isDeviceLocked,
        )
        qualified = true
    }

    @After fun cleanupResidualCallAndOwner() {
        // @After also runs after an assumption skip; never touch an unqualified device.
        if (!qualified) return
        // Defensive isolation only; individual tests assert their own cleanup before returning.
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        var owner: VoxViewModel? = null
        inst.runOnMainSync {
            owner = VoxOwners.current
            runCatching { owner?.end() }
        }
        if (owner == null) {
            runCatching { context.stopService(Intent(context, CallService::class.java)) }
        }
        awaitQuiet(2_000) {
            activeCallNotification(context) == null &&
                runningCallService(context) == null &&
                owner?.backgroundToken?.value == null
        }
        if (runningCallService(context) != null) {
            runCatching { context.stopService(Intent(context, CallService::class.java)) }
            awaitQuiet(2_000) { runningCallService(context) == null }
        }
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(CallNotification.ID) }
        inst.waitForIdleSync()
    }

    @Test fun defaultsAndPolicyConstantsStayOffAndFailClosed() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val base = context.applicationContext ?: context

        assertFalse("Fresh AppState defaults Background conversations off", AppState().backgroundConversations)
        assertFalse(DEFAULT_BACKGROUND_CONVERSATIONS)
        val stored = StoredConfig(
            origin = ORIGIN,
            username = "opencode",
            language = "en-US",
            rate = 1f,
            selected = null,
            credential = byteArrayOf(1, 2, 3),
        )
        assertFalse("StoredConfig defaults Background conversations off", stored.backgroundConversations)

        assertTrue(CallNotification.ID > 0)
        assertTrue(CallNotification.CHANNEL_ID.isNotBlank())
        assertEquals(
            listOf(CallControl.MUTE, CallControl.UNMUTE, CallControl.END),
            CallControl.entries,
        )
        assertTrue(
            "Granted notification capability should be usable",
            CallNotification.available(base, create = true),
        )
        val channel = requireNotNull(callChannel(context))
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull("Call channel must be silent", channel.sound)
        assertFalse("Call channel must not vibrate", channel.shouldVibrate())
        assertTrue(CallNotification.available(base, create = false))
        assertFalse(CallNotification.posted(context, "synthetic-token"))

        val denied = FakeCallApplication(base, denyPostNotifications = true, interceptServices = true)
        assertFalse(
            "Missing notification permission must fail closed without touching the real channel",
            CallNotification.available(denied, create = true),
        )
        assertEquals(NotificationManager.IMPORTANCE_LOW, requireNotNull(callChannel(context)).importance)

        val serviceInfo = context.packageManager.getServiceInfo(
            ComponentName(context, CallService::class.java),
            0,
        )
        val requiredTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        assertTrue(
            "CallService must declare microphone|mediaPlayback",
            (serviceInfo.foregroundServiceType and requiredTypes) == requiredTypes,
        )
        assertEquals(
            "CallService must use only microphone|mediaPlayback foreground types",
            requiredTypes,
            serviceInfo.foregroundServiceType,
        )
        assertFalse("CallService must be nonexported", serviceInfo.exported)
        val receiverInfo = context.packageManager.getReceiverInfo(
            ComponentName(context, CallControlReceiver::class.java),
            0,
        )
        assertFalse("CallControlReceiver must be nonexported", receiverInfo.exported)
    }

    @Test fun enabledVisibleStartPromotesServiceBeforeConversationAndSurvivesHomeReturnRecreation() {
        val h = installActivityHarness(backgroundConversations = true)
        try {
            var firstPipelineNotifications = emptyList<Boolean>()
            var firstPipelineForeground = emptyList<Boolean>()
            h.audio.onAcquire = {
                val token = h.vm.backgroundToken.value
                firstPipelineNotifications = firstPipelineNotifications +
                    (token != null && CallNotification.posted(h.context, token))
                firstPipelineForeground = firstPipelineForeground +
                    (runningCallService(h.context)?.foreground == true)
            }
            compose.waitForIdle()
            compose.onNodeWithText("Start call").assertIsDisplayed().performClick()

            await("background token reserved") { h.token != null }
            val token = requireNotNull(h.token)
            await("service promoted and notification posted before conversation") {
                CallNotification.posted(h.context, token) &&
                    h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 1 && h.input.hasPending &&
                    h.audio.acquires == 1 && h.output.prepares == 1 &&
                    h.remote.checks == 1
            }
            await("foreground service running") { runningCallService(h.context)?.foreground == true }
            assertTrue(
                "Conversation first started before active notification posted",
                firstPipelineNotifications.isNotEmpty() && firstPipelineNotifications.all { it },
            )
            assertTrue(
                "Conversation first started before the service was foreground",
                firstPipelineForeground.isNotEmpty() && firstPipelineForeground.all { it },
            )
            assertEquals(1, callNotificationCount(h.context))
            val notification = requireNotNull(activeCallNotification(h.context))
            assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
            assertEquals(CallNotification.CHANNEL_ID, notification.channelId)
            assertNotNull(notification.contentIntent)
            assertNotNull(notification.deleteIntent)
            assertNotNull(actionPendingIntent(notification, "Mute"))
            assertNotNull(actionPendingIntent(notification, "End"))
            assertNull(actionPendingIntent(notification, "Unmute"))
            assertEquals("Voxsmith call", notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals(
                listOf(1, 0, 1, 0),
                listOf(h.input.captures, h.input.stops, h.audio.acquires, h.audio.releases),
            )
            assertEquals(listOf(1, 1, 0, 0), listOf(h.remote.checks, h.output.prepares, h.remote.submissions.size, h.output.streams))

            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("still listening after Home") {
                h.call.active && h.call.phase == Phase.Listening && h.input.hasPending &&
                    h.audio.owned && CallNotification.posted(h.context, token) &&
                    runningCallService(h.context)?.foreground == true
            }
            assertEquals(1, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, callNotificationCount(h.context))

            onMain { h.input.endSpeech() }
            await("transcribing while backgrounded") {
                h.call.active && h.call.phase == Phase.Transcribing && h.input.hasPending
            }
            assertEquals(1, h.input.captures)
            assertTrue(h.audio.owned)

            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            await("resumed same retained call") {
                h.call.active && h.call.phase == Phase.Transcribing &&
                    currentOwner() === h.vm && h.token == token
            }
            h.requireScenario().onActivity { assertSame(h.vm, it.voxModel) }
            assertEquals(1, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(0, h.remote.submissions.size)

            onMain { h.input.respond(PROMPT_TEXT) }
            await("turn waiting") {
                h.call.phase == Phase.Waiting && h.call.active &&
                    h.call.transcript == listOf(Line(true, PROMPT_TEXT)) &&
                    h.remote.submissions.size == 1 && h.remote.active == 1
            }
            val firstTurn = requireNotNull(h.remote.last)
            val submission = h.remote.submissions.single()
            assertTrue(
                submission.sessionId == SESSION_A.id && submission.text == PROMPT_TEXT &&
                    submission.streaming && submission.promptId.startsWith("msg_"),
            )
            assertEquals(1, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.output.streams)
            assertEquals(0, h.output.synthStarts)
            assertEquals(0, h.output.playStarts)

            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("waiting in background") {
                h.call.active && h.call.phase == Phase.Waiting && h.remote.active == 1
            }
            onMain { firstTurn.send(TurnUpdate.Finished(FINAL_TEXT)) }
            await("final synthesis requested in background") {
                h.output.awaitingSynth && h.call.phase == Phase.Speaking &&
                    h.call.transcript == listOf(Line(true, PROMPT_TEXT), Line(false, FINAL_TEXT))
            }
            h.output.allowSynthStart()
            await("synthesis start observed") { h.output.synthBlocked && h.output.synthStarts == 1 }
            h.output.finishSynth()
            await("playback start observed") {
                h.output.playBlocked && h.output.playStarts == 1 && h.output.synthDone == 1
            }
            h.output.finishPlay()
            await("listening after settled reply in background") {
                h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 2 && h.input.hasPending && !h.call.muted
            }
            assertEquals(listOf(1, 0, 1, 1, 0), listOf(h.audio.acquires, h.audio.releases, h.output.streams, h.output.playDone, h.remote.active))
            assertEquals(1, h.remote.submissions.size)
            assertTrue(h.audio.owned)
            awaitPosted(h.context, token)

            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            await("resumed listening") {
                h.call.active && h.call.phase == Phase.Listening && h.input.captures == 2
            }
            h.requireScenario().recreate()
            await("recreation rebinds retained call") {
                h.call.active && h.call.phase == Phase.Listening &&
                    currentOwner() === h.vm && h.token == token
            }
            h.requireScenario().onActivity { assertSame(h.vm, it.voxModel) }
            assertEquals("no duplicate capture after recreation", 2, h.input.captures)
            assertEquals("no duplicate audio after recreation", 1, h.audio.acquires)
            assertEquals("no duplicate stream after recreation", 1, h.output.streams)
            assertEquals("no duplicate prompt after recreation", 1, h.remote.submissions.size)
            assertEquals(1, callNotificationCount(h.context))

            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("second Home keeps call") {
                h.call.active && h.call.phase == Phase.Listening && h.input.hasPending &&
                    h.token == token && CallNotification.posted(h.context, token)
            }
            onMain { h.vm.start(hasMic = true) }
            assertEquals("duplicate Start ignored while active", token, h.token)
            assertEquals(2, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.output.streams)
            assertEquals(1, h.remote.submissions.size)
            assertEquals(1, callNotificationCount(h.context))

            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            await("notification status updated to Listening") {
                activeCallNotification(h.context)?.let { statusText(it) } == "Listening"
            }
            val finalNotification = requireNotNull(activeCallNotification(h.context))
            val publicText = publicNotificationText(finalNotification)
            assertFalse("notification must not include prompt text", publicText.contains(PROMPT_TEXT))
            assertFalse("notification must not include reply text", publicText.contains(FINAL_TEXT))

            onMain { h.vm.end() }
            await("enabled call cleanup") {
                h.token == null && !h.call.active && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
            assertFalse(h.audio.owned)
            assertEquals(2, h.input.captures)
            assertEquals(1, h.remote.cancels)
            assertEquals(listOf(1, 1, 1), listOf(h.input.stops, h.audio.releases, h.output.closes))
        } finally {
            cleanup(h)
        }
    }

    @Test fun repeatedBackgroundLeasesReplaceTokensIgnoreStaleCallbacksAndStayBounded() {
        val h = installActivityHarness(backgroundConversations = true)
        try {
            val tokens = mutableSetOf<String>()
            val pssBefore = Debug.getPss()
            val cpuBefore = Process.getElapsedCpuTime()
            var previousLease: LeaseActions? = null
            repeat(3) { cycle ->
                onMain { h.vm.start(hasMic = true) }
                await("cycle $cycle background listening") {
                    h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                        h.input.hasPending && CallNotification.posted(h.context, h.token!!) &&
                        runningCallService(h.context)?.foreground == true
                }
                val token = requireNotNull(h.token)
                assertTrue("token must be fresh each lease", tokens.add(token))
                val activeCaptures = h.input.captures
                val activeAcquires = h.audio.acquires
                previousLease?.let { stale ->
                    assertFalse(serviceReady(h.vm, stale.token))
                    onMain {
                        h.vm.serviceLost(stale.token, "Synthetic stale loss")
                        h.vm.control(stale.token, CallControl.MUTE)
                        h.vm.control(stale.token, CallControl.UNMUTE)
                        h.vm.control(stale.token, CallControl.END)
                    }
                    sendStale(stale.mute)
                    sendStale(stale.end)
                    sendStale(stale.delete)
                    settle()
                    assertEquals("stale PendingIntents must not replace active token", token, h.token)
                    assertTrue("stale PendingIntents must not end active call", h.call.active)
                    assertEquals(Phase.Listening, h.call.phase)
                    assertEquals("stale PendingIntents must not add capture", activeCaptures, h.input.captures)
                    assertEquals("stale PendingIntents must not add audio", activeAcquires, h.audio.acquires)
                    assertTrue(CallNotification.posted(h.context, token))
                    assertEquals(1, callNotificationCount(h.context))
                    assertTrue(runningCallService(h.context)?.foreground == true)
                    assertEquals(0, h.remote.submissions.size)
                    assertNull(h.vm.state.value.error)
                }
                val oldNotification = requireNotNull(activeCallNotification(h.context))
                val oldMute = requireNotNull(actionPendingIntent(oldNotification, "Mute"))
                val oldEnd = requireNotNull(actionPendingIntent(oldNotification, "End"))
                val oldDelete = requireNotNull(oldNotification.deleteIntent)
                val capturesBefore = h.input.captures
                val acquiresBefore = h.audio.acquires

                onMain { if (cycle % 2 == 0) h.vm.end() else oldEnd.send() }
                await("cycle $cycle ended cleanly") {
                    h.token == null && !h.call.active && activeCallNotification(h.context) == null &&
                        runningCallService(h.context) == null &&
                        h.audio.releases == acquiresBefore && h.output.closes == cycle + 1 &&
                        !h.input.hasPending
                }
                assertFalse(h.audio.owned)

                // Old token callbacks and PendingIntents must never touch the ended or next call.
                assertFalse(serviceReady(h.vm, token))
                onMain {
                    h.vm.serviceLost(token, "Synthetic stale loss")
                    h.vm.control(token, CallControl.MUTE)
                    h.vm.control(token, CallControl.UNMUTE)
                    h.vm.control(token, CallControl.END)
                }
                sendStale(oldMute)
                sendStale(oldEnd)
                sendStale(oldDelete)
                settle()
                assertNull("stale callbacks must not reserve a new token", h.token)
                assertFalse("stale callbacks must not start a call", h.call.active)
                assertEquals(capturesBefore, h.input.captures)
                assertEquals(acquiresBefore, h.audio.acquires)
                assertNull(activeCallNotification(h.context))
                assertNull(runningCallService(h.context))
                assertEquals(0, h.remote.submissions.size)
                previousLease = LeaseActions(token, oldMute, oldEnd, oldDelete)
            }
            val pssAfter = Debug.getPss()
            val cpuAfter = Process.getElapsedCpuTime()
            assertTrue("PSS sample should be numeric and positive", pssBefore > 0 && pssAfter > 0)
            assertTrue("CPU sample should be numeric and monotonic", cpuAfter >= cpuBefore && cpuBefore >= 0)
            println(
                "BackgroundCallServiceTest stress cycles=3 pssBeforeKb=$pssBefore pssAfterKb=$pssAfter " +
                    "cpuMs=${cpuAfter - cpuBefore} tokens=${tokens.size}"
            )
        } finally {
            cleanup(h)
        }
    }

    @Test fun activityDestructionKeepsOwnerStoreCallAndRelaunchRebindsWithoutDuplicates() {
        val h = installActivityHarness(backgroundConversations = true)
        var second: ActivityScenario<MainActivity>? = null
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && CallNotification.posted(h.context, h.token!!) &&
                    runningCallService(h.context)?.foreground == true
            }
            val token = requireNotNull(h.token)
            val original = h.requireScenario()
            original.close()
            h.scenarioClosed = true
            await("call survives Activity destruction with existing owner store") {
                currentOwner() === h.vm && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && h.audio.owned && h.token == token &&
                    CallNotification.posted(h.context, token) &&
                    runningCallService(h.context)?.foreground == true
            }
            assertEquals(1, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, callNotificationCount(h.context))

            val relaunched = ActivityScenario.launch(MainActivity::class.java)
            second = relaunched
            relaunched.onActivity { assertSame("relaunch must reuse existing VoxOwners model", h.vm, it.voxModel) }
            await("relaunch rebinds same active call") {
                currentOwner() === h.vm && h.call.active && h.call.phase == Phase.Listening &&
                    h.token == token && h.input.hasPending
            }
            assertEquals(1, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, callNotificationCount(h.context))
            relaunched.close()
            second = null
            await("still alive after second Activity destroyed") {
                currentOwner() === h.vm && h.call.active && h.token == token &&
                    runningCallService(h.context)?.foreground == true
            }

            val notification = requireNotNull(activeCallNotification(h.context))
            val mute = requireNotNull(actionPendingIntent(notification, "Mute"))
            onMain { mute.send() }
            await("notification Mute works while Activity destroyed") {
                h.call.muted && h.call.phase == Phase.Muted && !h.input.hasPending
            }
            await("notification updates to Unmute") {
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Unmute") } != null
            }
            val unmute = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Unmute") },
            )
            onMain { unmute.send() }
            await("notification Unmute works while Activity destroyed") {
                !h.call.muted && h.call.phase == Phase.Listening &&
                    h.input.hasPending && h.input.captures == 2
            }
            assertEquals(1, h.audio.acquires)
            assertEquals(0, h.audio.releases)
            assertTrue(h.audio.owned)
            assertEquals(0, h.output.streams)

            onMain { h.input.respond(PROMPT_TEXT) }
            await("turn runs with Activity destroyed") {
                h.call.phase == Phase.Waiting && h.call.transcript == listOf(Line(true, PROMPT_TEXT)) &&
                    h.remote.submissions.size == 1 && h.remote.active == 1
            }
            assertEquals(1, h.audio.acquires)
            assertEquals(2, h.input.captures)
            val activeNotification = requireNotNull(activeCallNotification(h.context))
            val end = requireNotNull(actionPendingIntent(activeNotification, "End"))
            onMain { end.send() }
            await("notification End cleans up destroyed Activity call") {
                h.token == null && h.audio.releases == 1 && h.output.closes == 1 &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null && currentOwner() == null &&
                    h.remote.active == 0 && h.remote.cancels == 1
            }
            assertFalse(h.audio.owned)
            assertEquals(2, h.input.captures)
            assertEquals(1, h.remote.submissions.size)
            assertEquals(0, h.remote.active)
            assertEquals(1, h.remote.cancels)
        } finally {
            second?.close()
            cleanup(h)
        }
    }

    @Test fun notificationMuteUnmuteEndAndStaleActionsAreBoundedAndClean() {
        val h = installActivityHarness(backgroundConversations = true)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && CallNotification.posted(h.context, h.token!!)
            }
            val token = requireNotNull(h.token)
            await("Listening notification posted") {
                activeCallNotification(h.context)?.let { statusText(it) } == "Listening"
            }
            val initial = requireNotNull(activeCallNotification(h.context))
            val oldMute = requireNotNull(actionPendingIntent(initial, "Mute"))
            val oldEnd = requireNotNull(actionPendingIntent(initial, "End"))
            val oldDelete = requireNotNull(initial.deleteIntent)

            onMain { oldMute.send() }
            await("notification Mute") {
                h.call.muted && h.call.phase == Phase.Muted && !h.input.hasPending &&
                    h.input.stops == 1
            }
            await("Muted notification shows Unmute") {
                activeCallNotification(h.context)?.let {
                    actionPendingIntent(it, "Unmute") != null && actionPendingIntent(it, "Mute") == null
                } == true
            }
            assertEquals("Mute must keep call and audio active", token, h.token)
            assertTrue(h.call.active)
            assertTrue(h.audio.owned)
            assertEquals(1, h.audio.acquires)
            assertEquals(0, h.audio.releases)
            assertEquals(1, callNotificationCount(h.context))
            assertEquals(0, h.remote.submissions.size)
            val unmute = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Unmute") },
            )
            onMain { unmute.send() }
            await("notification Unmute resumes listening") {
                !h.call.muted && h.call.phase == Phase.Listening &&
                    h.input.captures == 2 && h.input.hasPending
            }
            await("unmuted notification shows Mute") {
                activeCallNotification(h.context)?.let {
                    actionPendingIntent(it, "Mute") != null && actionPendingIntent(it, "Unmute") == null
                } == true
            }
            assertEquals(token, h.token)
            assertEquals(1, h.audio.acquires)
            assertEquals(0, h.audio.releases)
            val capturesBeforeEnd = h.input.captures
            val endNow = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "End") },
            )
            onMain { endNow.send() }
            await("notification End cleans up") {
                h.token == null && !h.call.active && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
            assertFalse(h.audio.owned)
            assertNull(h.vm.backgroundToken.value)
            assertEquals(capturesBeforeEnd, h.input.captures)

            // Stale token calls and old PendingIntents must be ignored without resurrection.
            assertFalse(serviceReady(h.vm, token))
            onMain {
                h.vm.serviceLost(token, "Synthetic stale loss")
                h.vm.control(token, CallControl.MUTE)
                h.vm.control(token, CallControl.UNMUTE)
                h.vm.control(token, CallControl.END)
            }
            sendStale(oldMute)
            sendStale(oldEnd)
            sendStale(oldDelete)
            settle()
            assertNull(h.token)
            assertFalse(h.call.active)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertEquals(capturesBeforeEnd, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.audio.releases)
            assertNull("stale loss must not overwrite state error", h.vm.state.value.error)
        } finally {
            cleanup(h)
        }
    }

    @Test fun staleUnmuteRejectedAcrossCoalescedReMuteAndPausedAudioNeedsUiResume() {
        val h = installActivityHarness(backgroundConversations = true)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && CallNotification.posted(h.context, h.token!!)
            }
            val token = requireNotNull(h.token)
            await("Listening notification posted") {
                activeCallNotification(h.context)?.let { statusText(it) } == "Listening"
            }
            val mute = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Mute") },
            )
            onMain { mute.send() }
            await("Muted epoch 1") {
                h.call.muted && h.call.muteRevision == 1L && !h.input.hasPending
            }
            await("muted notification shows Unmute generation 1") {
                activeCallNotification(h.context)?.let { notification ->
                    notificationGeneration(notification) == 1L &&
                        actionPendingIntent(notification, "Unmute") != null
                } == true
            }
            val staleUnmute = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Unmute") },
            )
            onMain { staleUnmute.send() }
            await("Unmute resumes epoch 2") {
                !h.call.muted && h.call.phase == Phase.Listening &&
                    h.input.captures == 2 && h.input.hasPending && h.call.muteRevision == 2L
            }
            // Re-mute immediately so the service coalesces revisions 2 and 3.
            onMain { h.vm.toggleMute() }
            await("coalesced re-mute epoch 3") {
                h.call.muted && h.call.phase == Phase.Muted &&
                    h.call.muteRevision == 3L && !h.input.hasPending
            }
            await("notification shows re-muted Unmute generation 3") {
                activeCallNotification(h.context)?.let { notification ->
                    notificationGeneration(notification) == 3L &&
                        actionPendingIntent(notification, "Unmute") != null
                } == true
            }
            val currentUnmute = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Unmute") },
            )
            sendStale(staleUnmute)
            settle()
            assertTrue("stale unmute must stay rejected in re-muted epoch", h.call.muted)
            assertEquals(3L, h.call.muteRevision)
            assertFalse(h.input.hasPending)
            assertTrue(h.audio.owned)
            assertEquals(3L, notificationGeneration(requireNotNull(activeCallNotification(h.context))))

            // Pause audio while backgrounded/muted via the fake CallAudio callback.
            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("still active muted in background") {
                h.call.active && h.call.muted && h.token == token
            }
            onMain { h.audio.pauseAudio() }
            await("audio paused releases audio") {
                h.call.active && h.call.audioPaused && h.call.muted &&
                    h.call.phase == Phase.Muted && !h.audio.owned && h.audio.releases == 1
            }
            await("paused notification offers Open app and End only") {
                activeCallNotification(h.context)?.let { notification ->
                    statusText(notification).contains("Audio paused") &&
                        actionPendingIntent(notification, "Open app") != null &&
                        actionPendingIntent(notification, "End") != null &&
                        actionPendingIntent(notification, "Unmute") == null &&
                        actionPendingIntent(notification, "Mute") == null
                } == true
            }
            sendStale(currentUnmute)
            sendStale(staleUnmute)
            settle()
            assertTrue("unmute must be blocked while audio is paused", h.call.muted)
            assertTrue(h.call.audioPaused)
            assertFalse(h.input.hasPending)
            assertFalse(h.audio.owned)

            // Explicit resume is required after returning to visible UI; hidden calls are ignored.
            onMain { h.vm.resumeAudio() }
            settle()
            assertTrue("hidden resumeAudio must not resume", h.call.audioPaused)
            assertFalse(h.audio.owned)
            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            await("visible call still paused") {
                currentOwner() === h.vm && h.call.active && h.call.audioPaused
            }
            onMain { h.vm.resumeAudio() }
            await("explicit in-app resume reacquires muted call") {
                h.call.active && !h.call.audioPaused && h.call.muted &&
                    h.call.phase == Phase.Muted && h.audio.owned &&
                    h.audio.acquires == 2 && h.audio.releases == 1 && h.input.captures == 2
            }
            await("resumed muted notification shows Unmute") {
                activeCallNotification(h.context)?.let { notification ->
                    statusText(notification) == "Muted" &&
                        actionPendingIntent(notification, "Unmute") != null
                } == true
            }
            val resumedUnmute = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "Unmute") },
            )
            onMain { resumedUnmute.send() }
            await("Unmute after pause resumes listening") {
                !h.call.muted && h.call.phase == Phase.Listening &&
                    h.input.captures == 3 && h.input.hasPending && h.audio.owned
            }
            val end = requireNotNull(
                activeCallNotification(h.context)?.let { actionPendingIntent(it, "End") },
            )
            onMain { end.send() }
            await("paused/resumed call cleans up") {
                h.token == null && !h.call.active && h.audio.releases == 2 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
            assertFalse(h.audio.owned)
            assertEquals(3, h.input.captures)
            assertEquals(0, h.remote.submissions.size)
        } finally {
            cleanup(h)
        }
    }

    @Test fun notificationDismissalDeleteIntentEndsCallAndStaleDismissCannotRevive() {
        val h = installActivityHarness(backgroundConversations = true)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    CallNotification.posted(h.context, h.token!!) &&
                    runningCallService(h.context)?.foreground == true
            }
            val token = requireNotNull(h.token)
            val notification = requireNotNull(activeCallNotification(h.context))
            val dismiss = requireNotNull(notification.deleteIntent)
            val oldMute = requireNotNull(actionPendingIntent(notification, "Mute"))
            val oldEnd = requireNotNull(actionPendingIntent(notification, "End"))
            onMain { dismiss.send() }
            await("dismissal ends the enabled call") {
                h.token == null && !h.call.active && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
            assertFalse(h.audio.owned)
            assertTrue(h.call.transcript.isEmpty())

            assertFalse(serviceReady(h.vm, token))
            onMain {
                h.vm.serviceLost(token, "Synthetic stale dismiss loss")
                h.vm.control(token, CallControl.END)
            }
            sendStale(dismiss)
            sendStale(oldMute)
            sendStale(oldEnd)
            settle()
            assertNull(h.token)
            assertFalse(h.call.active)
            assertEquals(1, h.audio.releases)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertNull(h.vm.state.value.error)
        } finally {
            cleanup(h)
        }
    }

    @Test fun serviceLostRejectsStaleTokensAndEndsActiveCallWithActionableError() {
        val h = installActivityHarness(backgroundConversations = true)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    CallNotification.posted(h.context, h.token!!) &&
                    runningCallService(h.context)?.foreground == true
            }
            val token = requireNotNull(h.token)
            val notification = requireNotNull(activeCallNotification(h.context))
            val oldMute = requireNotNull(actionPendingIntent(notification, "Mute"))
            val oldEnd = requireNotNull(actionPendingIntent(notification, "End"))
            assertFalse(serviceReady(h.vm, "stale-token"))
            onMain {
                h.vm.serviceLost("stale-token", "Synthetic stale loss")
                h.vm.control("stale-token", CallControl.MUTE)
                h.vm.control("stale-token", CallControl.UNMUTE)
                h.vm.control("stale-token", CallControl.END)
            }
            settle()
            assertEquals("stale token must not disturb active lease", token, h.token)
            assertTrue(h.call.active)
            assertTrue(h.call.phase == Phase.Listening)
            assertTrue(h.audio.owned)
            assertNull(h.vm.state.value.error)
            assertNotNull(activeCallNotification(h.context))
            assertNotNull(runningCallService(h.context))

            onMain { h.vm.serviceLost(token, "Synthetic service loss.") }
            await("service loss ends call and cleans up") {
                h.token == null && !h.call.active && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
            assertEquals("Synthetic service loss.", h.vm.state.value.error)
            assertFalse(h.audio.owned)
            assertNull(activeCallNotification(h.context))
            assertFalse(serviceReady(h.vm, token))
            onMain { h.vm.serviceLost(token, "Synthetic late loss") }
            sendStale(oldMute)
            sendStale(oldEnd)
            settle()
            assertNull(h.token)
            assertFalse(h.call.active)
            assertEquals("Synthetic service loss.", h.vm.state.value.error)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
        } finally {
            cleanup(h)
        }
    }

    @Test fun conversationErrorEndsBackgroundCallRemovesNotificationAndDropsLateUpdates() {
        val h = installActivityHarness(backgroundConversations = true, streaming = false)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && CallNotification.posted(h.context, h.token!!)
            }
            val token = requireNotNull(h.token)
            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            onMain { h.input.respond(PROMPT_TEXT) }
            await("turn waiting") {
                h.call.active && h.call.phase == Phase.Waiting &&
                    h.remote.submissions.size == 1 && h.remote.active == 1
            }
            val turn = requireNotNull(h.remote.last)
            val notification = requireNotNull(activeCallNotification(h.context))
            val oldEnd = requireNotNull(actionPendingIntent(notification, "End"))
            onMain { turn.fail(IllegalStateException("Synthetic transport error")) }
            await("conversation error ends background call") {
                !h.call.active && h.call.phase == Phase.Error &&
                    !h.call.error.isNullOrBlank() &&
                    h.token == null && h.audio.releases == 1 && h.output.closes == 1 &&
                    !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null &&
                    h.remote.active == 0 && h.remote.cancels == 1
            }
            assertFalse(h.audio.owned)
            assertEquals(0, h.remote.active)
            assertTrue(h.call.transcript.isEmpty())
            assertFalse(serviceReady(h.vm, token))
            onMain {
                h.vm.serviceLost(token, "Synthetic late loss")
                h.vm.control(token, CallControl.MUTE)
                h.vm.control(token, CallControl.END)
            }
            sendStale(oldEnd)
            settle()
            assertNull(h.token)
            assertFalse(h.call.active)
            assertEquals(Phase.Error, h.call.phase)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.audio.releases)
            assertEquals(0, h.output.playStarts)
        } finally {
            cleanup(h)
        }
    }

    @Test fun recentsRemovalOnTaskRemovedEndsBackgroundCallAndCancelsTurn() {
        val h = installActivityHarness(backgroundConversations = true, streaming = false)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    CallNotification.posted(h.context, h.token!!) &&
                    runningCallService(h.context)?.foreground == true
            }
            val token = requireNotNull(h.token)
            onMain { h.input.respond(PROMPT_TEXT) }
            await("turn waiting before task removal") {
                h.call.phase == Phase.Waiting && h.remote.submissions.size == 1 &&
                    h.remote.active == 1
            }
            val turn = requireNotNull(h.remote.last)
            val notification = requireNotNull(activeCallNotification(h.context))
            val oldMute = requireNotNull(actionPendingIntent(notification, "Mute"))
            val oldEnd = requireNotNull(actionPendingIntent(notification, "End"))
            val oldDelete = requireNotNull(notification.deleteIntent)
            h.requireScenario().onActivity { it.finishAndRemoveTask() }
            h.activityDestroyed = true
            await("Recents removal ends call and cleans up") {
                h.token == null && h.audio.releases == 1 && h.output.closes == 1 &&
                    !h.input.hasPending && h.remote.active == 0 && h.remote.cancels == 1 &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null &&
                    currentOwner() == null
            }
            assertFalse(h.audio.owned)
            assertFalse(serviceReady(h.vm, token))
            onMain {
                h.vm.serviceLost(token, "Synthetic late removal loss")
                h.vm.control(token, CallControl.MUTE)
                h.vm.control(token, CallControl.END)
            }
            sendStale(oldMute)
            sendStale(oldEnd)
            sendStale(oldDelete)
            onMain { runCatching { turn.send(TurnUpdate.Finished(FINAL_TEXT)) } }
            settle()
            assertNull(h.token)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertNull(currentOwner())
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.audio.releases)
            assertEquals(1, h.remote.submissions.size)
            assertEquals(0, h.output.playStarts)
            assertEquals(1, h.output.closes)
        } finally {
            cleanup(h)
        }
    }

    @Test fun pendingTokenStaleCallbacksAndFailedStartupDoNotStartConversation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val base = inst.targetContext.applicationContext ?: inst.targetContext
        val fakeApp = FakeCallApplication(base, denyPostNotifications = false, interceptServices = true)
        val h = installStandaloneHarness(fakeApp, backgroundConversations = true)
        try {
            assertTrue(fakeApp.startedIntents.isEmpty())
            onMain { h.vm.start(hasMic = true) }
            val token = requireNotNull(h.token)
            assertEquals(1, fakeApp.startedIntents.size)
            val intent = fakeApp.startedIntents.single()
            assertEquals(CallService::class.java.name, intent.component?.className)
            assertEquals(token, intent.getStringExtra("token"))
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(0, h.output.prepares)
            assertFalse(CallNotification.posted(base, token))
            assertNull(activeCallNotification(h.context))
            assertNull(h.vm.backgroundIssue.value)
            assertFalse(serviceReady(h.vm, "stale-token"))
            onMain {
                h.vm.serviceLost("stale-token", "Synthetic stale loss")
                h.vm.control("stale-token", CallControl.MUTE)
                h.vm.control("stale-token", CallControl.UNMUTE)
                h.vm.control("stale-token", CallControl.END)
            }
            settle()
            assertEquals("stale callbacks must keep pending token", token, h.token)
            assertFalse(h.call.active)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(1, fakeApp.startedIntents.size)

            // Pending End cancels the lease without starting a conversation or service.
            onMain { h.vm.control(token, CallControl.END) }
            await("pending End cancels token") { h.token == null }
            assertFalse(serviceReady(h.vm, token))
            onMain {
                h.vm.serviceLost(token, "Synthetic late pending loss")
                h.vm.control(token, CallControl.MUTE)
                h.vm.control(token, CallControl.END)
            }
            settle()
            assertFalse(h.call.active)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(0, h.output.prepares)
            assertNull(activeCallNotification(h.context))
            assertNull(h.vm.state.value.error)
            assertEquals(1, fakeApp.startedIntents.size)

            // Pending Mute cancels before promotion/capture/notification.
            onMain { h.vm.start(hasMic = true) }
            val muteToken = requireNotNull(h.token)
            assertNotEquals(token, muteToken)
            assertEquals(2, fakeApp.startedIntents.size)
            assertEquals(0, h.input.captures)
            onMain { h.vm.control(muteToken, CallControl.MUTE) }
            await("pending MUTE cancels token") { h.token == null }
            assertFalse(serviceReady(h.vm, muteToken))
            assertFalse(h.call.active)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(0, h.output.prepares)
            assertEquals(0, h.output.streams)
            assertEquals(0, h.remote.submissions.size)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertNull(h.vm.backgroundIssue.value)
            assertNull(h.vm.state.value.error)
            assertEquals(2, fakeApp.startedIntents.size)

            // Typed pending startup loss offers the raw failure reason for fallback UI.
            onMain { h.vm.start(hasMic = true) }
            val token2 = requireNotNull(h.token)
            assertNotEquals(token, token2)
            assertNotEquals(muteToken, token2)
            assertEquals(3, fakeApp.startedIntents.size)
            assertFalse(serviceReady(h.vm, token))
            onMain { h.vm.serviceLost(token2, CallServiceLoss.PROMOTION_REJECTED) }
            await("typed failed startup clears pending lease") { h.token == null }
            val startupIssue = requireNotNull(h.vm.backgroundIssue.value)
            assertEquals(
                "Couldn't keep the call running in the background.",
                startupIssue,
            )
            assertFalse(h.call.active)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(0, h.output.prepares)
            assertFalse(serviceReady(h.vm, token2))
            onMain {
                h.vm.serviceLost(token2, "Synthetic late startup loss")
                h.vm.control(token2, CallControl.UNMUTE)
                h.vm.control(token2, CallControl.END)
            }
            settle()
            assertNull(h.token)
            assertFalse(h.call.active)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertEquals("stale callbacks must preserve fallback offer", startupIssue, h.vm.backgroundIssue.value)
            assertEquals(3, fakeApp.startedIntents.size)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)

            // The actionable issue supports an explicit one-call foreground fallback.
            onMain { h.vm.start(hasMic = true, foregroundOnly = true) }
            await("explicit fallback after pending startup loss") {
                h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 1 && h.input.hasPending &&
                    h.audio.acquires == 1 && h.output.prepares == 1 && h.remote.checks == 1
            }
            assertNull(h.vm.backgroundIssue.value)
            assertNull(h.token)
            assertEquals(3, fakeApp.startedIntents.size)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertTrue(h.vm.state.value.backgroundConversations)
            onMain {
                h.vm.setHostVisible(false)
                h.vm.onHostStopped()
            }
            await("foreground fallback after failure ends on host stop") {
                !h.call.active && h.audio.releases == 1 && h.output.closes == 1 &&
                    !h.input.hasPending
            }
            assertFalse(h.audio.owned)
            assertNull(h.token)
            assertTrue(h.vm.state.value.backgroundConversations)
        } finally {
            cleanup(h)
        }
    }

    @Test fun pendingHostStopCancelsBeforeServiceReadyEvenAfterImmediateReturn() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val base = inst.targetContext.applicationContext ?: inst.targetContext
        val fakeApp = FakeCallApplication(base, denyPostNotifications = false, interceptServices = true)
        val h = installStandaloneHarness(fakeApp, backgroundConversations = true)
        try {
            onMain { h.vm.start(hasMic = true) }
            val token = requireNotNull(h.token)
            assertEquals(1, fakeApp.startedIntents.size)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertNull(h.vm.backgroundIssue.value)

            // Host stop cancels the pending lease; an immediate return must not revive it.
            onMain {
                h.vm.setHostVisible(false)
                h.vm.onHostStopped()
                h.vm.setHostVisible(true)
            }
            await("pending lease canceled by host stop") { h.token == null }
            assertFalse(serviceReady(h.vm, token))
            onMain {
                h.vm.serviceLost(token, "Synthetic late pending loss")
                h.vm.control(token, CallControl.MUTE)
                h.vm.control(token, CallControl.END)
            }
            settle()
            assertNull(h.token)
            assertFalse(h.call.active)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(0, h.output.prepares)
            assertEquals(0, h.output.streams)
            assertEquals(0, h.remote.submissions.size)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertNull(h.vm.backgroundIssue.value)
            assertEquals(1, fakeApp.startedIntents.size)
        } finally {
            cleanup(h)
        }
    }

    @Test fun blockedNotificationsOfferActionableForegroundFallbackWithValidMic() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val base = inst.targetContext.applicationContext ?: inst.targetContext
        val fakeApp = FakeCallApplication(base, denyPostNotifications = true, interceptServices = true)
        val h = installStandaloneHarness(fakeApp, backgroundConversations = true)
        try {
            assertFalse(CallNotification.available(fakeApp, create = true))
            onMain { h.vm.start(hasMic = true) }
            await("actionable background issue") {
                !h.vm.backgroundIssue.value.isNullOrBlank()
            }
            val issue = requireNotNull(h.vm.backgroundIssue.value)
            assertTrue(
                "Issue must be actionable for notification + foreground fallback: $issue",
                issue.contains("notification", ignoreCase = true) &&
                    issue.contains("foreground", ignoreCase = true),
            )
            assertNull(h.token)
            assertFalse(h.call.active)
            assertEquals(0, h.input.captures)
            assertEquals(0, h.audio.acquires)
            assertEquals(0, h.output.prepares)
            assertTrue("blocked notifications must not start service", fakeApp.startedIntents.isEmpty())
            assertNull(activeCallNotification(h.context))
            assertTrue(h.vm.state.value.backgroundConversations)

            // Explicit one-call foreground-only fallback uses valid microphone permission.
            onMain { h.vm.start(hasMic = true, foregroundOnly = true) }
            await("foreground fallback listening") {
                h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 1 && h.input.hasPending &&
                    h.audio.acquires == 1 && h.output.prepares == 1 && h.remote.checks == 1
            }
            assertNull(h.vm.backgroundIssue.value)
            assertNull("fallback must not acquire a background token", h.token)
            assertTrue(fakeApp.startedIntents.isEmpty())
            assertNull(activeCallNotification(h.context))
            assertTrue("setting must remain unchanged for the next call", h.vm.state.value.backgroundConversations)
            assertEquals(1, h.input.captures)

            // Foreground fallback keeps legacy lifecycle: backgrounding ends it.
            onMain {
                h.vm.setHostVisible(false)
                h.vm.onHostStopped()
            }
            await("foreground fallback stops on background") {
                !h.call.active && h.audio.releases == 1 && h.output.closes == 1 &&
                    !h.input.hasPending
            }
            assertFalse(h.audio.owned)
            assertNull(h.token)
            assertNull(activeCallNotification(h.context))
            assertTrue(fakeApp.startedIntents.isEmpty())
        } finally {
            cleanup(h)
        }
    }

    @Test fun disabledModeAndExplicitForegroundOnlyUseLegacyLifecycleWithoutService() {
        val h = installActivityHarness(backgroundConversations = false)
        try {
            compose.waitForIdle()
            compose.onNodeWithText("Start call").assertIsDisplayed().performClick()
            await("disabled mode foreground listening") {
                h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 1 && h.input.hasPending &&
                    h.audio.acquires == 1 && h.output.prepares == 1
            }
            assertNull("disabled mode must not reserve a background token", h.token)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            assertNull(h.vm.backgroundIssue.value)

            h.requireScenario().recreate()
            await("rotation/configuration retains foreground-only call") {
                h.call.active && h.call.phase == Phase.Listening &&
                    currentOwner() === h.vm && h.token == null
            }
            assertEquals(1, h.input.captures)
            assertEquals(1, h.audio.acquires)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))

            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("disabled Home ends call") {
                !h.call.active && h.audio.releases == 1 && h.output.closes == 1 &&
                    !h.input.hasPending
            }
            assertFalse(h.audio.owned)
            assertNull(h.token)
            assertNull(activeCallNotification(h.context))
            assertNull(runningCallService(h.context))
            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertFalse(h.call.active)
        } finally {
            cleanup(h)
        }

        val explicit = installActivityHarness(backgroundConversations = true)
        try {
            onMain { explicit.vm.start(hasMic = true, foregroundOnly = true) }
            await("explicit foreground-only listening despite enabled setting") {
                explicit.call.active && explicit.call.phase == Phase.Listening &&
                    explicit.input.captures == 1 && explicit.input.hasPending &&
                    explicit.audio.acquires == 1 && explicit.output.prepares == 1
            }
            assertNull("explicit fallback must not reserve a background token", explicit.token)
            assertNull(activeCallNotification(explicit.context))
            assertNull(runningCallService(explicit.context))
            assertNull(explicit.vm.backgroundIssue.value)
            assertTrue("one-call fallback must not change the stored preference", explicit.vm.state.value.backgroundConversations)
            assertEquals(1, explicit.input.captures)
            assertEquals(1, explicit.audio.acquires)
            assertTrue(explicit.audio.owned)

            explicit.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("explicit foreground-only Home ends call") {
                !explicit.call.active && explicit.audio.releases == 1 &&
                    explicit.output.closes == 1 && !explicit.input.hasPending
            }
            assertFalse(explicit.audio.owned)
            assertNull(explicit.token)
            assertNull(activeCallNotification(explicit.context))
            assertNull(runningCallService(explicit.context))
            assertTrue(explicit.vm.state.value.backgroundConversations)
        } finally {
            cleanup(explicit)
        }
    }

    @Test fun backgroundContinuityCoversWaitingRequestReconnectingPlaybackGapsAndPrivacy() {
        val h = installActivityHarness(backgroundConversations = true, streaming = true)
        try {
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && CallNotification.posted(h.context, h.token!!) &&
                    runningCallService(h.context)?.foreground == true
            }
            val token = requireNotNull(h.token)
            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            onMain { h.input.endSpeech() }
            await("end-of-speech Transcribing") {
                h.call.active && h.call.phase == Phase.Transcribing
            }
            onMain { h.input.respond(PROMPT_TEXT) }
            await("Waiting") {
                h.call.active && h.call.phase == Phase.Waiting &&
                    h.remote.submissions.size == 1 && h.remote.active == 1
            }
            val turn = requireNotNull(h.remote.last)
            await("notification shows Waiting") {
                activeCallNotification(h.context)?.let { statusText(it) } == "Waiting for reply"
            }
            onMain { turn.send(TurnUpdate.Waiting) }
            await("still Waiting") { h.call.phase == Phase.Waiting && h.call.active }
            onMain { turn.send(TurnUpdate.Reconnecting) }
            await("Reconnecting") {
                h.call.active && h.call.phase == Phase.Reconnecting && h.call.phase != Phase.Ready
            }
            await("notification shows Reconnecting") {
                activeCallNotification(h.context)?.let { statusText(it) } == "Reconnecting…"
            }
            onMain { turn.send(TurnUpdate.Attention(SECRET_REQUEST)) }
            await("Attention request surfaced in background") {
                h.call.active && h.call.request == SECRET_REQUEST &&
                    h.call.transcript == listOf(Line(true, PROMPT_TEXT))
            }
            await("notification shows generic Action required") {
                activeCallNotification(h.context)?.let { notification ->
                    statusText(notification).contains("Action required") &&
                        !publicNotificationText(notification).contains(SECRET_REQUEST.title) &&
                        !publicNotificationText(notification).contains(SECRET_REQUEST.detail) &&
                        !publicNotificationText(notification).contains(SECRET_REQUEST.id)
                } == true
            }
            assertNotNull(actionPendingIntent(requireNotNull(activeCallNotification(h.context)), "End"))
            settle()
            assertTrue("no approval may be sent automatically", h.remote.replies.isEmpty())
            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            await("return to visible UI for explicit reply") {
                currentOwner() === h.vm && h.call.active &&
                    h.call.request == SECRET_REQUEST && h.token == token
            }
            h.requireScenario().onActivity { assertSame(h.vm, it.voxModel) }
            onMain { h.vm.reply(SECRET_REQUEST, "once") }
            await("explicit reply sent once from visible UI") {
                h.remote.replies == listOf(SECRET_REQUEST.id to "once") &&
                    h.call.request == null && h.call.phase == Phase.Waiting
            }
            assertEquals(1, h.remote.submissions.size)
            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("background again for playback gaps") {
                h.call.active && h.call.phase == Phase.Waiting && h.token == token
            }

            onMain { turn.send(TurnUpdate.Preview(PREVIEW_RAW)) }
            await("preview synthesis requested") {
                h.output.awaitingSynth && h.output.nexts == 1 &&
                    h.call.phase == Phase.Speaking && h.output.blocks == listOf("Alpha one. Beta two.")
            }
            h.output.allowSynthStart()
            await("preview synthesis") { h.output.synthBlocked && h.output.synthStarts == 1 }
            h.output.finishSynth()
            await("preview playback") {
                h.output.playBlocked && h.output.playStarts == 1 && h.output.synthDone == 1
            }
            h.output.finishPlay()
            await("playback gap waits for next block without reopening mic") {
                h.output.awaitingNext && h.call.active && h.call.phase == Phase.Waiting &&
                    h.input.captures == 1 && h.audio.owned
            }
            awaitPosted(h.context, token)
            assertEquals(1, callNotificationCount(h.context))
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.output.streams)
            assertEquals(1, h.remote.submissions.size)

            onMain { turn.send(TurnUpdate.Finished(FINAL_TEXT)) }
            await("remaining suffix requested") {
                h.output.awaitingSynth && h.output.nexts == 2
            }
            assertEquals(listOf("Alpha one. Beta two.", " Gamma three."), h.output.blocks)
            h.output.allowSynthStart()
            await("second synthesis") { h.output.synthBlocked && h.output.synthStarts == 2 }
            h.output.finishSynth()
            await("second playback") {
                h.output.playBlocked && h.output.playStarts == 2 && h.output.synthDone == 2
            }
            h.output.finishPlay()
            await("resumes listening after final audio and settle") {
                h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 2 && h.input.hasPending && !h.call.muted
            }
            assertEquals(listOf(Line(true, PROMPT_TEXT), Line(false, FINAL_TEXT)), h.call.transcript)
            assertEquals(1, h.remote.submissions.size)
            assertEquals(1, h.audio.acquires)
            assertEquals(1, h.output.streams)
            assertEquals(2, h.output.playDone)
            assertEquals(0, h.remote.active)
            assertNull(h.call.request)
            awaitPosted(h.context, token)
            val privacyCheck = publicNotificationText(requireNotNull(activeCallNotification(h.context)))
            assertFalse(privacyCheck.contains(PROMPT_TEXT))
            assertFalse(privacyCheck.contains(FINAL_TEXT))
            assertFalse(privacyCheck.contains(PREVIEW_RAW))
            assertFalse(privacyCheck.contains(SECRET_REQUEST.title))

            h.requireScenario().moveToState(Lifecycle.State.RESUMED)
            await("same call retained on return") {
                h.call.active && h.call.phase == Phase.Listening &&
                    currentOwner() === h.vm && h.token == token
            }
            assertEquals(1, h.audio.acquires)
            assertEquals(2, h.input.captures)
            assertEquals(1, h.output.streams)
            assertEquals(1, h.remote.submissions.size)
            onMain { h.vm.end() }
            await("continuity cleanup") {
                h.token == null && !h.call.active && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
        } finally {
            cleanup(h)
        }
    }

    @Test fun automaticMuteOffSnapshotSurvivesBackgroundAndEmulatorScreenOffUntilSpeechThenEndCleansUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = requireNotNull(context.getSystemService(PowerManager::class.java))
        assumeTrue("Requires non-secure disposable emulator keyguard", keyguard?.isDeviceSecure == false)
        assumeTrue(
            "Requires disabled disposable emulator keyguard",
            shell("locksettings get-disabled").trim() == "true",
        )
        val h = installActivityHarness(backgroundConversations = true)
        var sleepAttempted = false
        try {
            onMain {
                h.vm.automaticMicrophoneMute(false)
                h.vm.callSoundEffects(false)
            }
            await("preferences off at rest") {
                !h.vm.state.value.automaticMicrophoneMute && !h.vm.state.value.callSoundEffects
            }
            onMain { h.vm.start(hasMic = true) }
            await("background listening") {
                h.token != null && h.call.active && h.call.phase == Phase.Listening &&
                    h.input.hasPending && CallNotification.posted(h.context, h.token!!) &&
                    runningCallService(h.context)?.foreground == true
            }
            val token = requireNotNull(h.token)
            assertFalse("snapshot automatic mute must be off", h.call.microphone.automaticMicrophoneMute)
            assertFalse("snapshot call sound effects must be off", h.call.microphone.callSoundEffects)
            assertEquals(listOf(false), h.input.automaticMuteFlags)
            // ActivityScenario CREATED simulates backgrounding; actual screen-off follows below.
            h.requireScenario().moveToState(Lifecycle.State.CREATED)
            await("live in background") {
                h.call.active && h.call.phase == Phase.Listening && h.input.hasPending &&
                    h.audio.owned && h.token == token && currentOwner() === h.vm &&
                    CallNotification.posted(h.context, token) &&
                    runningCallService(h.context)?.foreground == true
            }
            sleepAttempted = true
            shell("input keyevent KEYCODE_SLEEP")
            await("display turned off", 5_000L) { !power.isInteractive }
            repeat(3) { index ->
                onMain { h.input.respond("") }
                await("silence ${index + 1} restart while screen off") {
                    h.call.active && !h.call.muted && h.call.phase == Phase.Listening &&
                        h.input.hasPending && h.input.captures == index + 2 &&
                        h.token == token && currentOwner() === h.vm &&
                        CallNotification.posted(h.context, token) &&
                        runningCallService(h.context)?.foreground == true &&
                        !power.isInteractive
                }
            }
            assertNull("silent retries must not surface an error", h.call.error)
            assertEquals(3, h.call.microphone.restartCount)
            assertEquals(listOf(false, false, false, false), h.input.automaticMuteFlags)
            onMain { h.input.respond(PROMPT_TEXT) }
            await("speech turn while screen off") {
                h.call.active && h.call.phase == Phase.Waiting &&
                    h.call.transcript == listOf(Line(true, PROMPT_TEXT)) &&
                    h.remote.submissions.size == 1 && h.remote.active == 1 &&
                    h.token == token && currentOwner() === h.vm &&
                    CallNotification.posted(h.context, token) &&
                    runningCallService(h.context)?.foreground == true &&
                    !power.isInteractive
            }
            assertTrue("call audio must remain owned", h.audio.owned)
            assertFalse("screen must remain off during turn", power.isInteractive)
            assertEquals(4, h.input.captures)
            assertEquals(listOf(false, false, false, false), h.input.automaticMuteFlags)
            assertEquals(1, h.audio.acquires)
            assertEquals(0, h.audio.releases)
            onMain { h.vm.end() }
            await("enabled call cleanup") {
                h.token == null && !h.call.active && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending &&
                    h.remote.active == 0 && h.remote.cancels == 1 &&
                    activeCallNotification(h.context) == null &&
                    runningCallService(h.context) == null
            }
            assertFalse(h.audio.owned)
            assertEquals(4, h.input.captures)
            assertEquals(1, h.remote.submissions.size)
        } finally {
            try {
                if (sleepAttempted) {
                    shell("input keyevent KEYCODE_WAKEUP")
                    await("display interactive after wakeup", 5_000L) { power.isInteractive }
                    assertTrue("display must be interactive after wakeup", power.isInteractive)
                }
            } finally {
                cleanup(h)
            }
        }
    }

    @Test fun fourInterruptionAndBackgroundCombinationsKeepSinglePipelineAndCleanQueuedTurns() {
        for (backgroundEnabled in listOf(false, true)) {
            for (naturalInterruption in listOf(false, true)) {
                runCombination(backgroundEnabled, naturalInterruption)
            }
        }
    }

    private fun runCombination(backgroundEnabled: Boolean, naturalInterruption: Boolean) {
        val label = "background=$backgroundEnabled natural=$naturalInterruption"
        val h = installActivityHarness(
            backgroundConversations = backgroundEnabled,
            naturalInterruption = naturalInterruption,
            streaming = true,
        )
        try {
            onMain { h.vm.start(hasMic = true) }
            await("$label listening") {
                h.call.active && h.call.phase == Phase.Listening &&
                    h.input.captures == 1 && h.input.hasPending &&
                    h.audio.acquires == 1 && h.output.prepares == 1
            }
            val token = h.token
            if (backgroundEnabled) {
                assertNotNull("$label token", token)
                await("$label notification and foreground service") {
                    CallNotification.posted(h.context, token!!) &&
                        runningCallService(h.context)?.foreground == true
                }
            } else {
                assertNull("$label must not use service", token)
                assertNull("$label must not post notification", activeCallNotification(h.context))
                assertNull("$label must not run service", runningCallService(h.context))
            }

            onMain { h.input.respond(PROMPT_TEXT) }
            await("$label turn waiting") {
                h.call.active && h.call.phase == Phase.Waiting &&
                    h.remote.submissions.size == 1 && h.remote.active == 1
            }
            val turn = requireNotNull(h.remote.last)
            onMain { turn.send(TurnUpdate.Preview(PREVIEW_RAW)) }
            await("$label preview synthesis") {
                h.output.awaitingSynth && h.output.nexts == 1 &&
                    h.call.phase == Phase.Speaking
            }
            h.output.allowSynthStart()
            await("$label preview synth started") { h.output.synthBlocked && h.output.synthStarts == 1 }
            h.output.finishSynth()
            await("$label preview playback") {
                h.output.playBlocked && h.output.playStarts == 1 && h.output.synthDone == 1
            }
            if (naturalInterruption) {
                val listener = requireNotNull(h.output.currentListener) { "$label monitor listener missing" }
                assertEquals("$label listener language", "en-US", listener.language)
                onMain {
                    listener.onStatus(
                        InterruptionStatus(
                            stage = InterruptionStage.VERIFYING,
                            route = InterruptionRoute.SPEAKER,
                            aecAvailable = true,
                            aecActive = true,
                        )
                    )
                }
                await("$label verifying monitor") {
                    h.call.active && h.call.interruption.status.stage == InterruptionStage.VERIFYING
                }
                var accepted = false
                onMain { accepted = listener.onRecognized(FOLLOW_UP_TEXT, 10L, 5L, 4L) }
                assertTrue("$label positive interruption accepted", accepted)
                await("$label queued follow up") {
                    h.call.active && h.call.interruption.count == 1 &&
                        h.call.interruption.status.stage == InterruptionStage.QUEUED &&
                        !h.call.canStopSpeaking && h.output.streamCancels == 1 &&
                        h.output.streamEnds == 1 && h.remote.submissions.size == 1
                }
                assertFalse("$label queued follow-up must wait for idle", h.remote.submissions.size > 1)
                assertNull("$label queued listener detached", h.output.currentListener)
            } else {
                assertNull("$label natural interruption off must not attach listener", h.output.currentListener)
            }

            if (backgroundEnabled) {
                h.requireScenario().moveToState(Lifecycle.State.CREATED)
                await("$label continues after Home") {
                    h.call.active && h.token == token && h.audio.owned &&
                        CallNotification.posted(h.context, token!!) &&
                        runningCallService(h.context)?.foreground == true
                }
                assertEquals("$label audio single acquire across Home", 1, h.audio.acquires)
                assertEquals("$label single input capture across Home", 1, h.input.captures)
                assertEquals("$label single submission across Home", 1, h.remote.submissions.size)
                h.requireScenario().moveToState(Lifecycle.State.RESUMED)
                await("$label returned to call") {
                    h.call.active && h.token == token && currentOwner() === h.vm
                }
                h.requireScenario().recreate()
                await("$label recreation rebinds") {
                    h.call.active && h.token == token && currentOwner() === h.vm
                }
                h.requireScenario().onActivity { assertSame(h.vm, it.voxModel) }
                h.requireScenario().moveToState(Lifecycle.State.CREATED)
                await("$label still backgrounded active") {
                    h.call.active && h.token == token && h.audio.owned &&
                        CallNotification.posted(h.context, token!!)
                }
                assertEquals("$label no duplicate stream after recreation", 1, h.output.streams)
                assertEquals("$label no duplicate audio after recreation", 1, h.audio.acquires)
                assertEquals("$label no duplicate captures after recreation", 1, h.input.captures)

                if (naturalInterruption) {
                    onMain { turn.send(TurnUpdate.Finished(FINAL_TEXT)) }
                    await("$label queued follow-up posted once after idle") {
                        h.remote.submissions.size == 2 &&
                            h.remote.submissions.last().text == FOLLOW_UP_TEXT &&
                            h.remote.readyChecks == 1 &&
                            h.remote.last !== turn
                    }
                    val queued = h.remote.submissions[1]
                    assertTrue("$label queued prompt id fresh", queued.promptId.startsWith("msg_") &&
                        queued.promptId != h.remote.submissions[0].promptId)
                    assertTrue("$label queued session exact", queued.sessionId == SESSION_A.id)
                    val second = requireNotNull(h.remote.last)
                    onMain { second.send(TurnUpdate.Finished(SECOND_FINAL)) }
                    await("$label second turn synthesis") {
                        h.output.awaitingSynth && h.output.nexts == 2 &&
                            h.call.transcript.contains(Line(false, FINAL_TEXT))
                    }
                    h.output.allowSynthStart()
                    await("$label second turn synth") { h.output.synthBlocked && h.output.synthStarts == 2 }
                    h.output.finishSynth()
                    await("$label second turn playback") {
                        h.output.playBlocked && h.output.synthDone == 2 && h.output.playStarts == 2
                    }
                    h.output.finishPlay()
                    await("$label listening after second turn") {
                        h.call.active && h.call.phase == Phase.Listening &&
                            h.input.captures == 2 && h.input.hasPending
                    }
                    assertEquals(1, h.audio.acquires)
                    assertEquals(0, h.audio.releases)
                    assertEquals(2, h.output.streams)
                    assertEquals(2, h.remote.submissions.size)
                    assertEquals(2, h.input.captures)
                } else {
                    h.requireScenario().moveToState(Lifecycle.State.RESUMED)
                    await("$label resumed speaking") {
                        h.call.active && h.output.playBlocked
                    }
                    h.output.finishPlay()
                    await("$label playback gap while backgrounded") {
                        h.output.awaitingNext && h.call.active &&
                            h.call.phase == Phase.Waiting && h.input.captures == 1
                    }
                    h.requireScenario().moveToState(Lifecycle.State.CREATED)
                    onMain { turn.send(TurnUpdate.Finished(FINAL_TEXT)) }
                    await("$label final suffix requested") {
                        h.output.awaitingSynth && h.output.nexts == 2
                    }
                    h.output.allowSynthStart()
                    await("$label final synth") { h.output.synthBlocked && h.output.synthStarts == 2 }
                    h.output.finishSynth()
                    await("$label final playback") {
                        h.output.playBlocked && h.output.synthDone == 2 && h.output.playStarts == 2
                    }
                    h.output.finishPlay()
                    await("$label listening after settled turn") {
                        h.call.active && h.call.phase == Phase.Listening &&
                            h.input.captures == 2 && h.input.hasPending
                    }
                    assertEquals(listOf(1, 0), listOf(h.audio.acquires, h.audio.releases))
                    assertEquals(1, h.output.streams)
                    assertEquals(2, h.output.playDone)
                    assertEquals(1, h.remote.submissions.size)
                    assertEquals(0, h.remote.readyChecks)
                    awaitPosted(h.context, token!!)
                }

                onMain {
                    if (VoxOwners.current === h.vm && h.vm.backgroundToken.value != null) {
                        h.vm.end()
                    }
                }
                await("$label final cleanup") {
                    h.token == null && !h.call.active && !h.audio.owned &&
                        !h.input.hasPending && activeCallNotification(h.context) == null &&
                        runningCallService(h.context) == null
                }
            } else {
                h.requireScenario().moveToState(Lifecycle.State.CREATED)
                await("$label disabled Home ends call") {
                    !h.call.active && h.audio.releases == 1 && h.output.closes == 1 &&
                        !h.input.hasPending && h.remote.active == 0 &&
                        h.remote.cancels == 1 && h.output.streamCancels == 1
                }
                assertFalse(h.audio.owned)
                assertNull(h.token)
                assertNull(activeCallNotification(h.context))
                assertNull(runningCallService(h.context))
                if (naturalInterruption) {
                    assertNull("$label listener detached on end", h.output.currentListener)
                    assertTrue(h.output.listenerDetaches >= 1)
                }
                val submissionsBeforeLate = h.remote.submissions.size
                onMain { runCatching { turn.send(TurnUpdate.Finished(FINAL_TEXT)) } }
                settle()
                assertEquals("$label must not post queued follow-up after Home end", submissionsBeforeLate, h.remote.submissions.size)
                assertEquals(1, h.remote.submissions.size)
                assertEquals(1, h.audio.acquires)
                assertEquals(1, h.audio.releases)
                assertEquals(1, h.input.captures)
                assertEquals(1, h.output.streams)
            }
        } finally {
            cleanup(h)
        }
    }

    private fun currentOwner(): VoxViewModel? {
        var owner: VoxViewModel? = null
        onMain { owner = VoxOwners.current }
        return owner
    }

    private fun serviceReady(vm: VoxViewModel, token: String): Boolean {
        var ready = false
        onMain { ready = vm.serviceReady(token) }
        return ready
    }

    private fun awaitPosted(context: Context, token: String) {
        await("call notification posted") { CallNotification.posted(context, token) }
    }

    private fun installActivityHarness(
        backgroundConversations: Boolean,
        naturalInterruption: Boolean = false,
        streaming: Boolean = true,
    ): Harness {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.moveToState(Lifecycle.State.RESUMED)
        var activity: MainActivity? = null
        scenario.onActivity {
            activity = it
            it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // The test harness keeps the emulator display awake; no persistent setting is changed.
        }
        val vm = requireNotNull(activity).voxModel
        val remote = FakeCallRemote()
        val input = FakeCallInput()
        val output = FakeCallOutput()
        val audio = FakeCallAudio()
        lateinit var conversation: Conversation
        onMain {
            val client = OpenCodeClient(ORIGIN, "opencode", "synthetic")
            conversation = Conversation(vm.viewModelScope, remote, input, output, audio) { text ->
                withContext(Dispatchers.Default) { prepareSpeech(text) }
            }
            CallVmBridge.wire(
                vm,
                syntheticState(backgroundConversations, naturalInterruption, streaming),
                conversation,
                client,
            )
        }
        inst.waitForIdleSync()
        await("VoxOwners current model") { currentOwner() === vm }
        return Harness(vm, conversation, input, output, remote, audio, scenario, context, standalone = false)
    }

    private fun installStandaloneHarness(
        application: Application,
        backgroundConversations: Boolean,
        naturalInterruption: Boolean = false,
        streaming: Boolean = true,
    ): Harness {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val remote = FakeCallRemote()
        val input = FakeCallInput()
        val output = FakeCallOutput()
        val audio = FakeCallAudio()
        lateinit var vm: VoxViewModel
        lateinit var conversation: Conversation
        onMain {
            vm = VoxViewModel(application)
            val client = OpenCodeClient(ORIGIN, "opencode", "synthetic")
            conversation = Conversation(vm.viewModelScope, remote, input, output, audio) { text ->
                withContext(Dispatchers.Default) { prepareSpeech(text) }
            }
            CallVmBridge.wire(
                vm,
                syntheticState(backgroundConversations, naturalInterruption, streaming),
                conversation,
                client,
            )
            vm.setHostVisible(true)
        }
        inst.waitForIdleSync()
        return Harness(vm, conversation, input, output, remote, audio, null, context, standalone = true)
    }

    private fun syntheticState(
        backgroundConversations: Boolean,
        naturalInterruption: Boolean,
        streaming: Boolean,
    ): AppState = AppState(
        origin = ORIGIN,
        username = "opencode",
        language = "en-US",
        rate = 1f,
        streaming = streaming,
        naturalInterruption = naturalInterruption,
        backgroundConversations = backgroundConversations,
        saved = true,
        version = "2.6.7",
        sessions = listOf(SESSION_A),
        selected = SESSION_A,
    )

    private fun cleanup(h: Harness) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext

        // Finish any residual call, then assert real cleanup before touching the Activity/task.
        inst.runOnMainSync {
            if (h.vm.backgroundToken.value != null || h.vm.call.value.active) h.vm.end()
        }
        await("final cleanup: background token cleared", 5_000L) {
            h.vm.backgroundToken.value == null
        }
        await("final cleanup: fake audio released", 5_000L) {
            !h.audio.owned && h.audio.releases == h.audio.acquires
        }
        await("final cleanup: call notification removed", 5_000L) {
            activeCallNotification(context) == null && callNotificationCount(context) == 0
        }
        await("final cleanup: CallService stopped", 5_000L) {
            runningCallService(context) == null
        }
        assertFalse("final cleanup: fake audio must be inactive", h.audio.owned)
        assertNull("final cleanup: background token must be cleared", h.token)
        assertNull("final cleanup: call notification must be gone", activeCallNotification(context))
        assertNull("final cleanup: CallService must be stopped", runningCallService(context))

        if (h.standalone) {
            inst.runOnMainSync {
                CallVmBridge.clear(h.vm)
                h.vm.viewModelScope.cancel()
            }
            inst.waitForIdleSync()
            assertNull("standalone cleanup must not leave an owner", currentOwner())
            assertFalse("standalone cleanup fake audio must stay inactive", h.audio.owned)
            assertNull("standalone cleanup token must stay cleared", h.token)
            assertNull("standalone cleanup notification must stay gone", activeCallNotification(context))
            assertNull("standalone cleanup service must stay stopped", runningCallService(context))
            return
        }

        if (!h.scenarioClosed) {
            val scenario = h.requireScenario()
            if (!h.activityDestroyed) {
                val state = scenario.state
                if (state == Lifecycle.State.CREATED || state == Lifecycle.State.STARTED) {
                    scenario.moveToState(Lifecycle.State.RESUMED)
                }
            }
            scenario.close()
            h.scenarioClosed = true
        }
        await("VoxOwners released after Activity close", 5_000L) {
            currentOwner() == null
        }
        inst.waitForIdleSync()
        assertFalse("post-close fake audio must stay inactive", h.audio.owned)
        assertNull("post-close background token must stay cleared", h.token)
        assertNull("post-close call notification must stay gone", activeCallNotification(context))
        assertNull("post-close CallService must stay stopped", runningCallService(context))
    }

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun await(label: String, timeoutMs: Long = 15_000L, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            if (condition()) return
            if (SystemClock.uptimeMillis() >= deadline) throw AssertionError("Timed out waiting for $label")
            Thread.sleep(20)
        }
    }

    private fun awaitQuiet(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
    }

    private fun settle(ms: Long = 200L) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < deadline) {
            inst.waitForIdleSync()
            Thread.sleep(20)
        }
    }

    private fun sendStale(pi: PendingIntent) {
        onMain { runCatching { pi.send() } }
    }

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use {
            it.readText()
        }
    }

    private fun isQemuAvd(): Boolean {
        fun prop(name: String): String? = runCatching {
            val fd = InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("getprop $name")
            ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText().trim() }
        }.getOrNull()
        return prop("ro.kernel.qemu") == "1" &&
            prop("ro.boot.qemu.avd_name") == "voxsmith-api37"
    }

    private fun notificationManager(context: Context): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    private fun callChannel(context: Context): NotificationChannel? =
        notificationManager(context)?.getNotificationChannel(CallNotification.CHANNEL_ID)

    private fun activeCallNotification(context: Context): Notification? =
        notificationManager(context)
            ?.activeNotifications
            ?.firstOrNull { it.id == CallNotification.ID }
            ?.notification

    private fun callNotificationCount(context: Context): Int =
        notificationManager(context)
            ?.activeNotifications
            ?.count { it.id == CallNotification.ID } ?: 0

    private fun notificationGeneration(notification: Notification): Long =
        notification.extras?.getLong(CallNotification.EXTRA_GENERATION, -1L) ?: -1L

    private fun statusText(notification: Notification): String =
        notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

    private fun publicNotificationText(notification: Notification): String = buildString {
        append(notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty())
        append(' ')
        append(notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty())
        notification.actions?.forEach { action ->
            append(' ')
            append(action.title?.toString().orEmpty())
        }
    }

    private fun actionPendingIntent(notification: Notification, label: String): PendingIntent? =
        notification.actions?.firstOrNull { it.title?.toString() == label }?.actionIntent

    @Suppress("DEPRECATION") // Reads only this app's own service on the disposable API 37 emulator.
    private fun runningCallService(context: Context): ActivityManager.RunningServiceInfo? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        return try {
            manager.getRunningServices(1_000).firstOrNull {
                it.service.className == CallService::class.java.name
            }
        } catch (_: Exception) {
            null
        }
    }

    private data class Harness(
        val vm: VoxViewModel,
        val conversation: Conversation,
        val input: FakeCallInput,
        val output: FakeCallOutput,
        val remote: FakeCallRemote,
        val audio: FakeCallAudio,
        val scenario: ActivityScenario<MainActivity>?,
        val context: Context,
        val standalone: Boolean,
    ) {
        var scenarioClosed = false
        @Volatile var activityDestroyed = false
        val call: CallState get() = vm.call.value
        val token: String? get() = vm.backgroundToken.value
        fun requireScenario(): ActivityScenario<MainActivity> =
            requireNotNull(scenario) { "No Activity scenario in this harness" }
    }
}

private object CallVmBridge {
    fun wire(
        vm: VoxViewModel,
        state: AppState,
        conversation: Conversation,
        client: OpenCodeClient,
    ) {
        listOf("initLoadJob", "connectJob", "sessionsJob").forEach { name ->
            (field(name).get(vm) as? Job)?.cancel()
        }
        field("persistedConfig").set(vm, null)
        field("remote").set(vm, client)
        field("conversation").set(vm, conversation)
        field("conversationRemote").set(vm, client)
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(vm) as MutableStateFlow<AppState>).value = state
        @Suppress("UNCHECKED_CAST")
        (field("conversationRef").get(vm) as MutableStateFlow<Conversation?>).value = conversation
    }

    fun clear(vm: VoxViewModel) {
        val method = VoxViewModel::class.java.getDeclaredMethod("onCleared")
        method.isAccessible = true
        method.invoke(vm)
    }

    private fun field(name: String): Field =
        VoxViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
}

private class FakeCallApplication(
    base: Context,
    private val denyPostNotifications: Boolean = false,
    private val interceptServices: Boolean = false,
) : Application() {
    val startedIntents = CopyOnWriteArrayList<Intent>()

    init {
        attachBaseContext(base)
    }

    override fun getApplicationContext(): Context = this

    override fun checkSelfPermission(permission: String): Int {
        if (denyPostNotifications && permission == Manifest.permission.POST_NOTIFICATIONS) {
            return PackageManager.PERMISSION_DENIED
        }
        return super.checkSelfPermission(permission)
    }

    override fun startService(service: Intent): ComponentName? {
        if (interceptServices) {
            startedIntents.add(Intent(service))
            return ComponentName(this, CallService::class.java)
        }
        return super.startService(service)
    }

    override fun startForegroundService(service: Intent): ComponentName? {
        if (interceptServices) {
            startedIntents.add(Intent(service))
            return ComponentName(this, CallService::class.java)
        }
        return super.startForegroundService(service)
    }
}

private data class CallSubmission(
    val sessionId: String,
    val promptId: String,
    val text: String,
    val streaming: Boolean,
)

private data class LeaseActions(
    val token: String,
    val mute: PendingIntent,
    val end: PendingIntent,
    val delete: PendingIntent,
)

private class FakeCallAudio : CallAudio {
    private val _routes = MutableStateFlow(listOf(Route(1, "Phone"), Route(2, "Speaker")))
    private val _selected = MutableStateFlow<Int?>(null)
    override val routes: StateFlow<List<Route>> = _routes
    override val selected: StateFlow<Int?> = _selected
    @Volatile var acquires = 0
    @Volatile var releases = 0
    @Volatile var owned = false
    @Volatile var onAcquire: (() -> Unit)? = null
    @Volatile private var onLost: (() -> Unit)? = null
    @Volatile private var onPause: (() -> Unit)? = null

    override fun acquire(onLost: () -> Unit) = acquireWithPause(onLost, onLost)

    override fun acquireWithPause(onLost: () -> Unit, onPause: () -> Unit) {
        onAcquire?.invoke()
        acquires += 1
        owned = true
        this.onLost = onLost
        this.onPause = onPause
    }

    override fun select(id: Int?): Boolean {
        if (id != null && _routes.value.none { it.id == id }) return false
        _selected.value = id
        return true
    }

    fun pauseAudio() {
        onPause?.invoke()
    }

    override fun release() {
        releases += 1
        owned = false
        onLost = null
        onPause = null
    }
}

private class FakeCallInput : VoiceInput {
    @Volatile var captures = 0
    @Volatile var stops = 0
    @Volatile var automaticMuteFlags: List<Boolean> = emptyList()
    @Volatile private var pending: Pending? = null
    val hasPending: Boolean get() = pending?.gate?.isActive == true

    private class Pending(val onEnd: () -> Unit) {
        val gate = CompletableDeferred<String>()
        var ended = false
        fun endSpeech() {
            if (ended) return
            ended = true
            onEnd()
        }
    }

    override suspend fun listen(language: String, onEnd: () -> Unit): String =
        listen(language, true, onEnd)

    override suspend fun listen(
        language: String,
        automaticMicrophoneMute: Boolean,
        onEnd: () -> Unit,
    ): String {
        automaticMuteFlags = automaticMuteFlags + automaticMicrophoneMute
        captures += 1
        val entry = Pending(onEnd)
        pending = entry
        try {
            return entry.gate.await()
        } finally {
            if (pending === entry) pending = null
        }
    }

    fun endSpeech() {
        pending?.endSpeech()
    }

    fun respond(text: String) {
        val entry = checkNotNull(pending) { "No pending capture" }
        entry.endSpeech()
        check(entry.gate.complete(text)) { "Capture already answered" }
    }

    override fun stop() {
        stops += 1
    }
}

private class FakeCallRemote : RemoteSession {
    @Volatile var checks = 0
    @Volatile var readyChecks = 0
    @Volatile var submissions: List<CallSubmission> = emptyList()
    @Volatile var replies: List<Pair<String, String>> = emptyList()
    @Volatile var last: FakeTurn? = null
    @Volatile var starts = 0
    @Volatile var active = 0
    @Volatile var cancels = 0

    inner class FakeTurn(val timing: TurnTiming?) {
        private val updates = Channel<TurnUpdate>(16)
        init {
            check(updates.trySend(TurnUpdate.Waiting).isSuccess)
        }

        fun send(update: TurnUpdate) {
            check(updates.trySend(update).isSuccess) { "Fake remote update buffer full" }
        }

        fun fail(error: Throwable) {
            updates.close(error)
        }

        fun flow(): Flow<TurnUpdate> = flow {
            starts += 1
            active += 1
            var completed = false
            try {
                timing?.mark(TurnTiming.Point.SUBMIT)
                for (update in updates) emit(update)
                completed = true
            } finally {
                active -= 1
                if (!completed) cancels += 1
            }
        }
    }

    override suspend fun check(sessionId: String) {
        checks += 1
    }

    override suspend fun awaitInterruptionReady(sessionId: String, onWaiting: (Request?) -> Unit) {
        readyChecks += 1
    }

    override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> =
        flowOf(TurnUpdate.Finished("unused"))

    override fun turn(
        sessionId: String,
        promptId: String,
        text: String,
        streaming: Boolean,
        timing: TurnTiming,
    ): Flow<TurnUpdate> {
        submissions = submissions + CallSubmission(sessionId, promptId, text, streaming)
        return FakeTurn(timing).also { last = it }.flow()
    }

    override suspend fun reply(sessionId: String, request: Request, answer: String) {
        replies = replies + (request.id to answer)
    }
}

private class FakeCallOutput : VoiceOutput {
    @Volatile var prepares = 0
    @Volatile var streams = 0
    @Volatile var nexts = 0
    @Volatile var awaitingSynth = false
    @Volatile var synthStarts = 0
    @Volatile var synthBlocked = false
    @Volatile var synthDone = 0
    @Volatile var playStarts = 0
    @Volatile var playBlocked = false
    @Volatile var playDone = 0
    @Volatile var awaitingNext = false
    @Volatile var streamCancels = 0
    @Volatile var streamEnds = 0
    @Volatile var stops = 0
    @Volatile var closes = 0
    @Volatile var blocks: List<String> = emptyList()
    @Volatile var currentListener: InterruptionListener? = null
    @Volatile var listenerSets = 0
    @Volatile var listenerDetaches = 0
    private val gates = List(3) { Channel<Unit>(1) }

    override suspend fun prepare(language: String, rate: Float) {
        prepares += 1
    }

    override suspend fun speak(text: String) = Unit

    override fun setInterruption(listener: InterruptionListener?) {
        currentListener = listener
        listenerSets += 1
        if (listener == null) listenerDetaches += 1
    }

    override suspend fun speakStream(
        timing: TurnTiming,
        onBusy: (Boolean) -> Unit,
        next: suspend () -> String?,
    ) {
        streams += 1
        try {
            while (true) {
                nexts += 1
                awaitingNext = true
                val block = try {
                    next()
                } finally {
                    awaitingNext = false
                } ?: return
                if (block.isBlank()) continue
                blocks = blocks + block
                awaitingSynth = true
                gates[0].receive()
                awaitingSynth = false
                synthStarts += 1
                timing.mark(TurnTiming.Point.FIRST_SYNTH)
                synthBlocked = true
                gates[1].receive()
                synthBlocked = false
                synthDone += 1
                timing.mark(TurnTiming.Point.FIRST_AUDIO)
                playStarts += 1
                timing.mark(TurnTiming.Point.FIRST_PLAY)
                onBusy(true)
                playBlocked = true
                gates[2].receive()
                playBlocked = false
                timing.mark(TurnTiming.Point.LAST_PLAY)
                playDone += 1
                onBusy(false)
            }
        } catch (error: CancellationException) {
            streamCancels += 1
            throw error
        } finally {
            awaitingSynth = false
            synthBlocked = false
            playBlocked = false
            streamEnds += 1
        }
    }

    override fun stop() {
        stops += 1
    }

    override fun close() {
        closes += 1
    }

    fun allowSynthStart() {
        check(gates[0].trySend(Unit).isSuccess) { "Synth gate already armed" }
    }

    fun finishSynth() {
        check(gates[1].trySend(Unit).isSuccess) { "Finish synth gate already armed" }
    }

    fun finishPlay() {
        check(gates[2].trySend(Unit).isSuccess) { "Finish play gate already armed" }
    }
}
