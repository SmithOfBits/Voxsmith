package com.smithofbits.voxsmith.ui

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smithofbits.voxsmith.MainActivity
import com.smithofbits.voxsmith.app.AppState
import com.smithofbits.voxsmith.app.VoxViewModel
import com.smithofbits.voxsmith.core.CallAudio
import com.smithofbits.voxsmith.core.CallState
import com.smithofbits.voxsmith.core.Conversation
import com.smithofbits.voxsmith.core.InterruptionListener
import com.smithofbits.voxsmith.core.InterruptionRoute
import com.smithofbits.voxsmith.core.InterruptionStage
import com.smithofbits.voxsmith.core.InterruptionStatus
import com.smithofbits.voxsmith.core.Line
import com.smithofbits.voxsmith.core.Phase
import com.smithofbits.voxsmith.core.PlaybackMode
import com.smithofbits.voxsmith.core.RemoteSession
import com.smithofbits.voxsmith.core.Request
import com.smithofbits.voxsmith.core.Route
import com.smithofbits.voxsmith.core.TurnTiming
import com.smithofbits.voxsmith.core.TurnUpdate
import com.smithofbits.voxsmith.core.VoiceInput
import com.smithofbits.voxsmith.core.VoiceOutput
import com.smithofbits.voxsmith.network.Session
import com.smithofbits.voxsmith.speech.prepareSpeech
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val ORIGIN = "https://synthetic.invalid"
private val SESSION_A = Session("ses-alpha", "Alpha project", "/synthetic/work/alpha", "prj-alpha")
private val SESSION_B = Session("ses-beta", "Beta notes", "/synthetic/work/beta", "prj-beta")
private const val PROMPT_TEXT = "First prompt"
private const val PREVIEW_RAW = "Alpha one. Beta two. Gamma"
private const val PREVIEW_BLOCK = "Alpha one. Beta two."
private const val FINAL_TEXT = "Alpha one. Beta two. Gamma three."

private data class Submission(val sessionId: String, val promptId: String, val text: String, val streaming: Boolean)

@RunWith(AndroidJUnit4::class)
class CallRecreationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private var originalRequestedOrientation: Int? = null
    private var originalConfigOrientation: Int? = null

    @Test fun recreatingWhileListeningRetainsCall() {
        val h = installHarness(FakeInput(), FakeOutput())
        try {
            openSessionViaUi(h)
            onMain { h.conversation.start(SESSION_A.id, "en-US", 1f, hasMic = true, streaming = true) }
            await("listening") { h.call.active && h.call.phase == Phase.Listening && h.input.captures == 1 && h.input.hasPending && h.audio.acquires == 1 }
            assertEquals(SESSION_A, h.vm.state.value.selected)
            assertEquals(listOf(1, 0, 0, 0), listOf(h.input.captures, h.input.stops, h.audio.releases, h.output.closes))
            compose.onNodeWithText("Mute").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertExists()
            h.recreateAndRetain(null, "listening")
            compose.onNodeWithText("Mute").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertExists()
            h.rotateAndRetain(null, "listening rotated")
            compose.onNodeWithText("Mute").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertExists()
            h.recreateAndRetain(null, "listening recreated")
            assertEquals(listOf(1, 0, 0, 0), listOf(h.input.captures, h.input.stops, h.audio.releases, h.output.closes))
        } finally { cleanup(h) }
    }

    @Test fun recreatingAcrossStagesRetainsConversationAndDiagnostics() {
        val h = installHarness(FakeInput(), FakeOutput())
        try {
            openSessionViaUi(h)
            val beforeRestore = currentActivity()
            compose.activityRule.scenario.recreate()
            assertNotSame(beforeRestore, currentActivity())
            assertInactiveSessionPage(h)
            rotateToOpposite()
            assertInactiveSessionPage(h)
            onMain { h.conversation.start(SESSION_A.id, "en-US", 1f, hasMic = true, streaming = true) }
            await("listening") { h.call.active && h.call.phase == Phase.Listening && h.input.captures == 1 && h.input.hasPending && h.audio.acquires == 1 }
            assertEquals(listOf(1, 1, 1, 0, 0), listOf(h.remote.checks, h.output.prepares, h.audio.acquires, h.audio.releases, h.remote.submissions.size))
            assertTrue(h.call.transcript.isEmpty())
            val speaker = selectSpeaker(h)
            h.recreateAndRetain(speaker, "listening")
            compose.onNodeWithText("Mute").performClick()
            await("muted") { h.call.active && h.call.muted && h.call.phase == Phase.Muted && !h.input.hasPending }
            assertEquals(listOf(1, 1), listOf(h.input.captures, h.input.stops))
            h.rotateAndRetain(speaker, "muted")
            compose.onNodeWithText("Unmute").assertIsDisplayed()
            compose.onNodeWithText("Unmute").performClick()
            await("unmuted listening") { h.call.phase == Phase.Listening && h.input.captures == 2 && h.input.hasPending }
            h.input.respond(PROMPT_TEXT)
            await("waiting") {
                h.call.phase == Phase.Waiting && h.call.transcript == listOf(Line(true, PROMPT_TEXT)) &&
                    h.remote.submissions.size == 1 && h.remote.active == 1
            }
            val submission = h.remote.submissions.single()
            assertTrue(
                submission.sessionId == SESSION_A.id && submission.text == PROMPT_TEXT &&
                    submission.streaming && submission.promptId.startsWith("msg_"),
            )
            assertEquals(listOf(1, 0, 2, 1, 0, 0), listOf(h.remote.starts, h.remote.cancels, h.input.captures, h.output.streams, h.output.synthStarts, h.output.playStarts))
            assertNotNull(h.call.diagnostics)
            h.recreateAndRetain(speaker, "waiting")
            val turn = requireNotNull(h.remote.last)
            turn.send(TurnUpdate.Preview(PREVIEW_RAW))
            await("preview prepared") { h.output.awaitingSynth && h.output.nexts == 1 && h.call.phase == Phase.Speaking }
            assertEquals(listOf(PREVIEW_BLOCK), h.output.blocks)
            assertEquals(listOf(0, 0), listOf(h.output.synthStarts, h.output.playStarts))
            h.recreateAndRetain(speaker, "preview")
            h.output.allowSynthStart()
            await("blocked synthesis") { h.output.synthBlocked && h.output.synthStarts == 1 }
            assertEquals(listOf(0, 0), listOf(h.output.synthDone, h.output.playStarts))
            h.recreateAndRetain(speaker, "blocked synthesis")
            h.output.finishSynth()
            await("playback") {
                h.output.playBlocked && h.output.playStarts == 1 &&
                    h.call.diagnostics?.mode == PlaybackMode.STREAMING
            }
            assertEquals(listOf(1, 0), listOf(h.output.synthDone, h.output.playDone))
            compose.onNodeWithContentDescription("Playback diagnostics:", substring = true).performClick()
            compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
            h.rotateAndRetain(speaker, "playback")
            compose.onNodeWithText("Playback diagnostics").assertIsDisplayed()
            compose.onNodeWithText("Close").performClick()
            compose.onNodeWithText("Playback diagnostics").assertDoesNotExist()
            compose.onNodeWithText("Mute").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertExists()
            h.output.finishPlay()
            await("gap") { h.output.playDone == 1 && h.output.nexts == 2 && h.call.phase == Phase.Waiting && h.call.active }
            assertEquals(listOf(2, 1, 0), listOf(h.input.captures, h.remote.active, h.remote.cancels))
            assertFalse(h.input.hasPending)
            assertTrue(h.call.canStopSpeaking)
            assertEquals(listOf(Line(true, PROMPT_TEXT)), h.call.transcript)
            val timing = requireNotNull(turn.timing)
            listOf(
                TurnTiming.Point.FIRST_SEGMENT, TurnTiming.Point.FIRST_SYNTH, TurnTiming.Point.FIRST_AUDIO,
                TurnTiming.Point.FIRST_PLAY, TurnTiming.Point.LAST_PLAY,
            ).forEach { assertNotNull("timing $it", timing[it]) }
            h.recreateAndRetain(speaker, "gap")
            compose.onNodeWithText("Stop speaking").assertIsEnabled().performClick()
            await("stopped") {
                h.call.active && h.call.phase == Phase.Waiting && !h.call.canStopSpeaking &&
                    h.output.stops == 1 && h.output.streamCancels == 1 && h.output.streamEnds == 1
            }
            assertEquals(listOf(1, 0, 1), listOf(h.remote.active, h.remote.cancels, h.audio.acquires))
            assertTrue(h.call.diagnostics!!.stopped)
            h.recreateAndRetain(speaker, "Stop")
            compose.onNodeWithText("Mute").assertIsDisplayed()
            compose.onNodeWithText("End").assertIsDisplayed()
            turn.send(TurnUpdate.Finished(FINAL_TEXT))
            val finalTranscript = listOf(Line(true, PROMPT_TEXT), Line(false, FINAL_TEXT))
            await("completion") {
                h.call.transcript == finalTranscript && h.remote.active == 0 &&
                    h.remote.cancels == 1 && h.call.diagnostics?.finished == true
            }
            assertEquals(listOf(1, 1, 1), listOf(h.output.synthStarts, h.output.playStarts, h.output.playDone))
            await("listening after completion") { h.call.phase == Phase.Listening && h.input.captures == 3 && h.input.hasPending }
            assertEquals(finalTranscript, h.call.transcript)
            assertTrue(h.call.diagnostics!!.finished)
            assertNotNull(timing[TurnTiming.Point.FINAL])
            assertNotNull(timing[TurnTiming.Point.RESUME])
            h.recreateAndRetain(speaker, "listening after completion")
            compose.onNodeWithText("Mute").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertExists()
            compose.onNodeWithText("End").performClick()
            await("ended via UI") {
                !h.call.active && h.call.phase == Phase.Ready && h.audio.releases == 1 &&
                    h.output.closes == 1 && !h.input.hasPending
            }
            assertTrue(h.call.transcript.isEmpty())
            assertFalse(h.audio.owned)
            assertNull(h.vm.selectedRoute.value)
            assertEquals("captures after end", 3, h.input.captures)
            assertEquals("input stops after end", 2, h.input.stops)
            assertEquals("output stops after end", 2, h.output.stops)
            assertEquals("output closes after end", 1, h.output.closes)
            assertEquals("stream cancellations after end", 1, h.output.streamCancels)
            assertEquals("remote starts after end", 1, h.remote.starts)
            assertEquals("audio acquires after end", 1, h.audio.acquires)
            assertEquals("audio releases after end", 1, h.audio.releases)
            assertEquals("active collections after end", 0, h.remote.active)
            assertEquals("remote cancels after end", 1, h.remote.cancels)
            compose.onNodeWithText("Choose a session.").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Start call").assertIsDisplayed()
            onMain { h.conversation.start(SESSION_A.id, "en-US", 1f, hasMic = true, streaming = true) }
            await("second listening") { h.call.active && h.call.phase == Phase.Listening && h.input.captures == 4 && h.input.hasPending }
            assertEquals(listOf(2, 1, 2, 2), listOf(h.audio.acquires, h.audio.releases, h.remote.checks, h.output.prepares))
            h.input.respond(PROMPT_TEXT)
            await("second waiting") { h.call.phase == Phase.Waiting && h.remote.submissions.size == 2 && h.remote.active == 1 }
            assertEquals(listOf(2, 1, 1), listOf(h.output.streams, h.output.synthStarts, h.output.playStarts))
            assertNotNull(h.call.diagnostics)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            await("background stop during waiting") {
                !h.call.active && h.call.phase == Phase.Ready && h.audio.releases == 2 &&
                    h.output.closes == 2 && !h.input.hasPending
            }
            assertFalse(h.audio.owned)
            assertEquals("captures after background stop", 4, h.input.captures)
            assertEquals("input stops after background stop", 3, h.input.stops)
            assertEquals("output stops after background stop", 3, h.output.stops)
            assertEquals("stream cancellations after background stop", 2, h.output.streamCancels)
            assertEquals("submissions after background stop", 2, h.remote.submissions.size)
            assertEquals("active collections after background stop", 0, h.remote.active)
            assertEquals("remote cancels after background stop", 2, h.remote.cancels)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertFalse(h.input.hasPending)
            assertFalse(h.call.active)
            assertEquals(Phase.Ready, h.call.phase)
            assertEquals("captures after resume", 4, h.input.captures)
            assertEquals("audio acquires after resume", 2, h.audio.acquires)
            assertEquals("audio releases after resume", 2, h.audio.releases)
            assertEquals("remote checks after resume", 2, h.remote.checks)
            assertEquals("submissions after resume", 2, h.remote.submissions.size)
            assertSame(h.vm, currentVm())
            assertEquals(SESSION_A, h.vm.state.value.selected)
            compose.onNodeWithText("Start call").assertIsDisplayed()
            compose.onNodeWithText(SESSION_A.title).assertExists()
        } finally { cleanup(h) }
    }

    @Test fun naturalInterruptionListenerRetainsAcrossRotationReattachesOnUnmuteAndQueuesUntilSettlement() {
        val h = installHarness(FakeInput(), FakeOutput(), naturalInterruption = true)
        try {
            openSessionViaUi(h)
            onMain {
                h.conversation.start(
                    SESSION_A.id, "en-US", 1f,
                    hasMic = true,
                    streaming = true,
                    naturalInterruption = true,
                )
            }
            await("listening") {
                h.call.active && h.call.phase == Phase.Listening && h.input.captures == 1 &&
                    h.input.hasPending && h.audio.acquires == 1
            }
            val speaker = selectSpeaker(h)
            h.input.respond(PROMPT_TEXT)
            await("waiting") {
                h.call.phase == Phase.Waiting && h.remote.submissions.size == 1 &&
                    h.remote.active == 1 && h.input.captures == 1
            }
            val turn = requireNotNull(h.remote.last)
            turn.send(TurnUpdate.Preview(PREVIEW_RAW))
            await("preview playback requested") {
                h.output.awaitingSynth && h.output.nexts == 1 && h.call.phase == Phase.Speaking
            }
            h.output.allowSynthStart()
            await("preview synthesis") { h.output.synthBlocked && h.output.synthStarts == 1 }
            h.output.finishSynth()
            await("preview playback") {
                h.output.playBlocked && h.output.playStarts == 1 && h.output.synthDone == 1
            }
            val listener = requireNotNull(h.output.currentListener) { "interruption listener not installed" }
            assertEquals("en-US", listener.language)
            onMain {
                listener.onStatus(
                    InterruptionStatus(
                        stage = InterruptionStage.MONITORING,
                        route = InterruptionRoute.SPEAKER,
                        aecAvailable = true,
                        aecActive = true,
                    )
                )
            }
            await("monitoring") { h.call.interruption.status.stage == InterruptionStage.MONITORING }
            val setsBeforeRotation = h.output.listenerSets
            h.rotateAndRetain(speaker, "monitoring on Speaker")
            assertSame("listener must survive rotation", listener, h.output.currentListener)
            assertEquals(setsBeforeRotation, h.output.listenerSets)

            compose.onNodeWithText("Mute").performClick()
            await("muted detach") {
                h.call.muted && h.call.interruption.status.stage == InterruptionStage.MUTED &&
                    h.output.currentListener == null
            }
            assertTrue(h.output.listenerDetaches >= 1)
            assertEquals(
                listOf(1, 1, 0, 1),
                listOf(h.output.streams, h.output.playStarts, h.output.playDone, h.remote.submissions.size),
            )
            compose.onNodeWithText("Unmute").performClick()
            await("unmuted reattach") {
                !h.call.muted && h.output.currentListener != null && h.call.phase == Phase.Speaking
            }
            val active = requireNotNull(h.output.currentListener)
            assertEquals("en-US", active.language)
            assertEquals(
                listOf(1, 1, 0, 1),
                listOf(h.output.streams, h.output.playStarts, h.output.playDone, h.remote.submissions.size),
            )
            assertEquals(1, h.input.captures)

            onMain {
                active.onStatus(
                    InterruptionStatus(
                        stage = InterruptionStage.VERIFYING,
                        route = InterruptionRoute.SPEAKER,
                        aecAvailable = true,
                        aecActive = true,
                    )
                )
            }
            await("verifying") { h.call.interruption.status.stage == InterruptionStage.VERIFYING }
            val setsBeforeVerifyingRotation = h.output.listenerSets
            h.rotateAndRetain(speaker, "VERIFYING")
            assertSame("listener must survive VERIFYING rotation", active, h.output.currentListener)
            assertEquals(setsBeforeVerifyingRotation, h.output.listenerSets)

            var accepted = false
            onMain { accepted = active.onRecognized("Follow up after pause", 120L, 45L, 60L) }
            assertTrue("verified interruption must be accepted", accepted)
            await("queued") {
                h.call.interruption.status.stage == InterruptionStage.QUEUED &&
                    h.call.interruption.count == 1 && h.output.stops >= 1 &&
                    h.output.streamCancels == 1 && h.output.streamEnds == 1
            }
            assertEquals(1, h.remote.submissions.size)
            assertEquals(1, h.input.captures)
            assertFalse(h.input.hasPending)
            h.recreateAndRetain(speaker, "queued after interruption")
            assertEquals("no POST before durable final", 1, h.remote.submissions.size)

            turn.send(TurnUpdate.Finished(FINAL_TEXT))
            await("exactly one queued POST") {
                h.remote.submissions.size == 2 &&
                    h.remote.submissions.last().text == "Follow up after pause" &&
                    h.call.transcript.containsAll(
                        listOf(Line(true, PROMPT_TEXT), Line(false, FINAL_TEXT))
                    )
            }
            compose.waitForIdle()
            assertEquals(2, h.remote.submissions.size)
            val queued = h.remote.submissions[1]
            assertTrue(
                queued.sessionId == SESSION_A.id && queued.streaming && queued.promptId.startsWith("msg_")
            )
            val second = requireNotNull(h.remote.last)
            second.send(TurnUpdate.Finished("Second final."))
            await("second synthesis requested") { h.output.awaitingSynth && h.output.nexts == 2 }
            h.output.allowSynthStart()
            await("second synthesis") { h.output.synthBlocked && h.output.synthStarts == 2 }
            h.output.finishSynth()
            await("second playback") { h.output.playStarts == 2 && h.output.synthDone == 2 }
            val secondListener = requireNotNull(h.output.currentListener)
            onMain {
                secondListener.onStatus(
                    InterruptionStatus(
                        stage = InterruptionStage.VERIFYING,
                        route = InterruptionRoute.SPEAKER,
                        aecAvailable = true,
                        aecActive = true,
                    )
                )
            }
            await("second verifying") {
                h.call.interruption.status.stage == InterruptionStage.VERIFYING && h.call.active
            }

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            await("background cleanup during verifying") {
                !h.call.active && h.call.phase == Phase.Ready && h.audio.releases == 1 &&
                    h.output.closes == 1 && h.output.currentListener == null &&
                    !h.input.hasPending && h.remote.active == 0
            }
            assertFalse(h.audio.owned)
            var lateAccepted = true
            onMain { lateAccepted = secondListener.onRecognized("Late after background", 1L, 2L, 3L) }
            assertFalse("late callback after background must be rejected", lateAccepted)
            onMain {
                secondListener.onStatus(
                    InterruptionStatus(
                        stage = InterruptionStage.MONITORING,
                        route = InterruptionRoute.SPEAKER,
                    )
                )
            }
            compose.waitForIdle()
            assertEquals(2, h.remote.submissions.size)
            assertTrue(h.call.transcript.isEmpty())
            assertEquals(1, h.input.captures)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertFalse(h.call.active)
            assertEquals(Phase.Ready, h.call.phase)
            assertEquals(2, h.remote.submissions.size)
        } finally { cleanup(h) }
    }

    @After fun restoreInitialOrientation() {
        val requested = originalRequestedOrientation ?: return
        val originalConfig = originalConfigOrientation ?: return
        runCatching {
            var current = currentActivity()
            if (current.resources.configuration.orientation != originalConfig) {
                val target = if (originalConfig == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                current = changeOrientationAndAwait(current, target, originalConfig)
            }
            if (current.requestedOrientation != requested) {
                onMain { current.requestedOrientation = requested }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            }
        }
    }
    private fun openSessionViaUi(h: Harness) {
        compose.onNodeWithText(SESSION_A.title).assertIsDisplayed()
        compose.onNodeWithText(SESSION_A.title).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Start call").assertIsDisplayed()
        await("session selected") { h.vm.state.value.selected?.id == SESSION_A.id }
    }
    private fun assertInactiveSessionPage(h: Harness) {
        compose.waitForIdle()
        assertSame(h.vm, currentVm())
        assertEquals(SESSION_A, h.vm.state.value.selected)
        assertFalse(h.call.active)
        compose.onNodeWithText("Start call").assertIsDisplayed()
        compose.onNodeWithText(SESSION_A.title).assertExists()
    }
    private fun installHarness(
        input: FakeInput,
        output: FakeOutput,
        naturalInterruption: Boolean = false,
    ): Harness {
        val activity = currentActivity()
        if (originalRequestedOrientation == null) {
            originalRequestedOrientation = activity.requestedOrientation
            originalConfigOrientation = activity.resources.configuration.orientation
        }
        val remote = FakeRemote()
        lateinit var vm: VoxViewModel
        lateinit var conversation: Conversation
        lateinit var audio: CountingAudio
        onMain {
            vm = activity.voxModel
            audio = CountingAudio(VmBridge.callAudio(vm))
            conversation = Conversation(vm.viewModelScope, remote, input, output, audio) { text -> withContext(Dispatchers.Default) { prepareSpeech(text) } }
            VmBridge.wire(vm, AppState(origin = ORIGIN, username = "opencode", language = "en-US", rate = 1f, streaming = true, naturalInterruption = naturalInterruption, saved = true, version = "2.6.7", sessions = listOf(SESSION_A, SESSION_B)), conversation)
        }
        compose.waitForIdle()
        return Harness(vm, conversation, input, output, remote, audio)
    }
    private fun selectSpeaker(h: Harness): Route {
        await("speaker route") { h.vm.routes.value.any { it.label.startsWith("Speaker") } }
        val speaker = h.vm.routes.value.first { it.label.startsWith("Speaker") }
        compose.onNodeWithText("Audio").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(speaker.label).performClick()
        await("speaker selected") { h.audio.selected.value == speaker.id && h.vm.selectedRoute.value == speaker.id }
        assertEquals(0, h.audio.releases)
        return speaker
    }
    private fun currentActivity(): MainActivity {
        lateinit var activity: MainActivity
        compose.activityRule.scenario.onActivity { activity = it }
        return activity
    }
    private fun currentVm(): VoxViewModel {
        var vm: VoxViewModel? = null
        compose.activityRule.scenario.onActivity { vm = it.voxModel }
        return requireNotNull(vm)
    }
    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    private fun cleanup(h: Harness) { onMain { runCatching { h.conversation.end() } }; compose.waitForIdle() }
    private fun await(label: String, condition: () -> Boolean) {
        try { compose.waitUntil(15_000L) { condition() } } catch (error: Throwable) { throw AssertionError("Timed out waiting for $label", error) }
    }
    private fun rotateToOpposite(): MainActivity {
        val previous = currentActivity()
        val before = previous.resources.configuration.orientation
        val landscape = before == Configuration.ORIENTATION_LANDSCAPE
        val rotated = changeOrientationAndAwait(
            previous,
            if (landscape) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            if (landscape) Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE,
        )
        assertNotSame("orientation change should create a new MainActivity", previous, rotated)
        assertTrue("actual orientation should change", before != rotated.resources.configuration.orientation)
        return rotated
    }
    private fun changeOrientationAndAwait(previous: MainActivity, target: Int, expected: Int): MainActivity {
        val application = requireNotNull(previous.application)
        val created = AtomicReference<MainActivity?>()
        val resumed = CountDownLatch(1)
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) { if (a is MainActivity && a !== previous) created.compareAndSet(null, a) }
            override fun onActivityResumed(a: Activity) { if (a is MainActivity && a !== previous && created.get() === a) resumed.countDown() }
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        }
        onMain { application.registerActivityLifecycleCallbacks(callbacks) }
        try {
            onMain { previous.requestedOrientation = target }
            if (!resumed.await(15, TimeUnit.SECONDS)) throw AssertionError("Timed out waiting for orientation recreation")
            val newActivity = checkNotNull(created.get())
            compose.waitForIdle()
            val current = currentActivity()
            assertSame("ActivityScenario should track the rotated activity", newActivity, current)
            assertEquals(expected, current.resources.configuration.orientation)
            return current
        } finally { onMain { application.unregisterActivityLifecycleCallbacks(callbacks) } }
    }
    private data class Retention(val call: CallState, val selected: Session?, val audioSelected: Int?, val selectedRoute: Int?, val counts: List<Int>)
    private inner class Harness(
        val vm: VoxViewModel, val conversation: Conversation, val input: FakeInput,
        val output: FakeOutput, val remote: FakeRemote, val audio: CountingAudio,
    ) {
        val call: CallState get() = vm.call.value
        fun retention() = Retention(
            call, vm.state.value.selected, audio.selected.value, vm.selectedRoute.value,
            listOf(input.captures, input.stops, remote.checks, remote.submissions.size, remote.starts, remote.active, remote.cancels,
                output.prepares, output.streams, output.nexts, output.synthStarts, output.synthDone, output.playStarts, output.playDone,
                output.streamCancels, output.streamEnds, output.stops, output.closes, audio.acquires, audio.releases),
        )
        fun assertRetained(before: Retention, speaker: Route?, label: String) {
            assertSame("$label: VM", vm, currentVm())
            assertEquals("$label: call", before.call, vm.call.value)
            assertEquals("$label: selected", before.selected, vm.state.value.selected)
            assertEquals("$label: speaker", speaker?.id, before.audioSelected)
            assertEquals("$label: selected route", speaker?.id, vm.selectedRoute.value)
            assertEquals("$label: audio route", speaker?.id, audio.selected.value)
            assertEquals("$label: counts", before.counts, retention().counts)
            assertTrue("$label: audio ownership", audio.owned)
        }
        fun recreateAndRetain(speaker: Route?, label: String) {
            val before = retention()
            val previous = currentActivity()
            compose.activityRule.scenario.recreate()
            assertNotSame("$label: new Activity", previous, currentActivity())
            compose.waitForIdle()
            assertRetained(before, speaker, label)
        }
        fun rotateAndRetain(speaker: Route?, label: String) {
            val before = retention()
            rotateToOpposite()
            assertRetained(before, speaker, label)
        }
    }
}

private object VmBridge {
    fun callAudio(vm: VoxViewModel): CallAudio = field("audio").get(vm) as CallAudio
    fun wire(vm: VoxViewModel, state: AppState, conversation: Conversation) {
        listOf("initLoadJob", "connectJob", "sessionsJob").forEach { (field(it).get(vm) as? Job)?.cancel() }
        field("persistedConfig").set(vm, null)
        field("conversation").set(vm, conversation)
        @Suppress("UNCHECKED_CAST")
        (field("conversationRef").get(vm) as MutableStateFlow<Conversation?>).value = conversation
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(vm) as MutableStateFlow<AppState>).value = state
    }
    private fun field(name: String): Field =
        VoxViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
}

private class CountingAudio(private val delegate: CallAudio) : CallAudio by delegate {
    @Volatile var acquires = 0
    @Volatile var releases = 0
    @Volatile var owned = false
    override fun acquire(onLost: () -> Unit) { delegate.acquire(onLost); acquires += 1; owned = true }
    override fun acquireWithPause(onLost: () -> Unit, onPause: () -> Unit) {
        delegate.acquireWithPause(onLost, onPause)
        acquires += 1
        owned = true
    }
    override fun release() { try { delegate.release() } finally { releases += 1; owned = false } }
}

private class FakeInput : VoiceInput {
    @Volatile var captures = 0; @Volatile var stops = 0
    @Volatile private var pending: CompletableDeferred<String>? = null
    val hasPending: Boolean get() = pending?.isActive == true
    override suspend fun listen(language: String, onEnd: () -> Unit): String {
        captures += 1
        val gate = CompletableDeferred<String>()
        pending = gate
        try { return gate.await().also { onEnd() } } finally { if (pending === gate) pending = null }
    }
    fun respond(text: String) { check(checkNotNull(pending).complete(text)) { "Capture already answered" } }
    override fun stop() { stops += 1 }
}

private class FakeRemote : RemoteSession {
    @Volatile var checks = 0; @Volatile var submissions: List<Submission> = emptyList(); @Volatile var last: FakeTurn? = null
    @Volatile var starts = 0; @Volatile var active = 0; @Volatile var cancels = 0
    inner class FakeTurn(val timing: TurnTiming?) {
        private val updates = Channel<TurnUpdate>(Channel.UNLIMITED)
        init { check(updates.trySend(TurnUpdate.Waiting).isSuccess) }
        fun send(update: TurnUpdate) { check(updates.trySend(update).isSuccess) }
        fun flow(): Flow<TurnUpdate> = flow {
            starts += 1; active += 1
            var completed = false
            try {
                timing?.mark(TurnTiming.Point.SUBMIT)
                for (update in updates) emit(update)
                completed = true
            } finally { active -= 1; if (!completed) cancels += 1 }
        }
    }
    override suspend fun check(sessionId: String) { checks += 1 }
    override fun turn(sessionId: String, promptId: String, text: String): Flow<TurnUpdate> = flowOf(TurnUpdate.Finished("unused"))
    override fun turn(sessionId: String, promptId: String, text: String, streaming: Boolean, timing: TurnTiming): Flow<TurnUpdate> {
        submissions = submissions + Submission(sessionId, promptId, text, streaming)
        return FakeTurn(timing).also { last = it }.flow()
    }
    override suspend fun reply(sessionId: String, request: Request, answer: String) = Unit
}

private class FakeOutput : VoiceOutput {
    @Volatile var prepares = 0; @Volatile var streams = 0; @Volatile var nexts = 0
    @Volatile var awaitingSynth = false; @Volatile var synthStarts = 0; @Volatile var synthBlocked = false
    @Volatile var synthDone = 0; @Volatile var playStarts = 0; @Volatile var playBlocked = false
    @Volatile var playDone = 0; @Volatile var streamCancels = 0; @Volatile var streamEnds = 0
    @Volatile var stops = 0; @Volatile var closes = 0; @Volatile var blocks: List<String> = emptyList()
    @Volatile var currentListener: InterruptionListener? = null
    @Volatile var listenerSets = 0; @Volatile var listenerDetaches = 0
    private val gates = List(3) { Channel<Unit>(Channel.UNLIMITED) }
    override suspend fun prepare(language: String, rate: Float) { prepares += 1 }
    override fun setInterruption(listener: InterruptionListener?) {
        currentListener = listener
        listenerSets += 1
        if (listener == null) listenerDetaches += 1
    }
    override suspend fun speak(text: String) = Unit
    override suspend fun speakStream(timing: TurnTiming, onBusy: (Boolean) -> Unit, next: suspend () -> String?) {
        streams += 1
        try {
            while (true) {
                nexts += 1
                val block = next() ?: return
                if (block.isBlank()) continue
                blocks = blocks + block
                awaitingSynth = true; gates[0].receive(); awaitingSynth = false
                synthStarts += 1; timing.mark(TurnTiming.Point.FIRST_SYNTH); synthBlocked = true
                gates[1].receive(); synthBlocked = false
                synthDone += 1; timing.mark(TurnTiming.Point.FIRST_AUDIO)
                playStarts += 1; timing.mark(TurnTiming.Point.FIRST_PLAY); onBusy(true)
                playBlocked = true; gates[2].receive(); playBlocked = false
                timing.mark(TurnTiming.Point.LAST_PLAY); playDone += 1; onBusy(false)
            }
        } catch (error: CancellationException) { streamCancels += 1; throw error } finally { streamEnds += 1 }
    }
    override fun stop() { stops += 1 }
    override fun close() { closes += 1 }
    fun allowSynthStart() { check(gates[0].trySend(Unit).isSuccess) }
    fun finishSynth() { check(gates[1].trySend(Unit).isSuccess) }
    fun finishPlay() { check(gates[2].trySend(Unit).isSuccess) }
}
