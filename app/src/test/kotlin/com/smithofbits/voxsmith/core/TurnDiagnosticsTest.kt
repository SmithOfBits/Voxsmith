package com.smithofbits.voxsmith.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnDiagnosticsTest {
    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now
        fun advance(nanos: Long) { now += nanos }
    }

    @Test
    fun timesAreSubmitRelativeWithMissingNullAndRealZero() {
        val clock = FakeClock(1_000_000_000L)
        val timing = TurnTiming(clock::read)
        assertNull(timing.diagnostics.value)

        timing.beginDiagnostics(enabled = true)
        val initial = requireNotNull(timing.diagnostics.value)
        assertTrue(initial.enabled)
        assertNull(initial.reason)
        assertNull(initial.firstTextMs)
        assertNull(initial.firstPlayMs)
        assertNull(initial.finalMs)
        assertEquals(0, initial.chunksPlayed)
        assertFalse(initial.settled)
        assertFalse(initial.finished)

        timing.mark(TurnTiming.Point.SUBMIT)
        timing.mark(TurnTiming.Point.FIRST_TEXT)
        val zero = requireNotNull(timing.diagnostics.value)
        assertEquals(0L, zero.firstTextMs)
        assertNull(zero.firstPlayMs)
        assertNull(zero.finalMs)

        clock.advance(50_000_000L)
        timing.mark(TurnTiming.Point.FIRST_PLAY)
        clock.advance(25_000_000L)
        timing.mark(TurnTiming.Point.FINAL)
        val done = requireNotNull(timing.diagnostics.value)
        assertEquals(0L, done.firstTextMs)
        assertEquals(50L, done.firstPlayMs)
        assertEquals(75L, done.finalMs)
        assertTrue(done.settled)
        assertFalse(done.finished)
    }

    @Test
    fun modeComparesRawNanosAndEqualStartAndFinalIsSettled() {
        val earlyClock = FakeClock(100L)
        val early = TurnTiming(earlyClock::read)
        early.beginDiagnostics(true)
        early.mark(TurnTiming.Point.SUBMIT)
        earlyClock.advance(5_000_000L)
        early.mark(TurnTiming.Point.FIRST_PLAY)
        assertEquals(PlaybackMode.STREAMING, requireNotNull(early.diagnostics.value).mode)
        earlyClock.advance(500_000L)
        early.mark(TurnTiming.Point.FINAL)
        val earlyDiagnostics = requireNotNull(early.diagnostics.value)
        assertEquals(5L, earlyDiagnostics.firstPlayMs)
        assertEquals(5L, earlyDiagnostics.finalMs)
        assertEquals(PlaybackMode.STREAMING, earlyDiagnostics.mode)

        val finalFirstClock = FakeClock(100L)
        val finalFirst = TurnTiming(finalFirstClock::read)
        finalFirst.beginDiagnostics(true)
        finalFirst.mark(TurnTiming.Point.SUBMIT)
        finalFirstClock.advance(5_000_000L)
        finalFirst.mark(TurnTiming.Point.FINAL)
        finalFirst.mark(TurnTiming.Point.FIRST_PLAY)
        val finalFirstDiagnostics = requireNotNull(finalFirst.diagnostics.value)
        assertEquals(5L, finalFirstDiagnostics.firstPlayMs)
        assertEquals(5L, finalFirstDiagnostics.finalMs)
        assertEquals(PlaybackMode.SETTLED, finalFirstDiagnostics.mode)

        val playFirstClock = FakeClock(100L)
        val playFirst = TurnTiming(playFirstClock::read)
        playFirst.beginDiagnostics(true)
        playFirst.mark(TurnTiming.Point.SUBMIT)
        playFirstClock.advance(5_000_000L)
        playFirst.mark(TurnTiming.Point.FIRST_PLAY)
        playFirst.mark(TurnTiming.Point.FINAL)
        val playFirstDiagnostics = requireNotNull(playFirst.diagnostics.value)
        assertEquals(5L, playFirstDiagnostics.firstPlayMs)
        assertEquals(5L, playFirstDiagnostics.finalMs)
        assertEquals(PlaybackMode.SETTLED, playFirstDiagnostics.mode)
    }

    @Test
    fun chunksPlayedCountsOnlyLastPlayCompletions() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)
        timing.beginDiagnostics(true)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.mark(TurnTiming.Point.FIRST_SEGMENT)
        timing.mark(TurnTiming.Point.FIRST_SYNTH)
        timing.mark(TurnTiming.Point.FIRST_AUDIO)
        timing.mark(TurnTiming.Point.FIRST_PLAY)
        assertEquals(0, requireNotNull(timing.diagnostics.value).chunksPlayed)

        timing.mark(TurnTiming.Point.LAST_PLAY)
        timing.mark(TurnTiming.Point.LAST_PLAY)
        assertEquals(2, requireNotNull(timing.diagnostics.value).chunksPlayed)

        clock.advance(1_000_000L)
        timing.mark(TurnTiming.Point.LAST_PLAY)
        assertEquals(3, requireNotNull(timing.diagnostics.value).chunksPlayed)
    }

    @Test
    fun preSynthesisAndIncrementalTextAloneAreNotStreaming() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)
        timing.beginDiagnostics(true)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.eligible()
        timing.incrementalText()
        timing.mark(TurnTiming.Point.FIRST_SEGMENT)
        timing.mark(TurnTiming.Point.FIRST_SYNTH)
        timing.mark(TurnTiming.Point.FIRST_AUDIO)

        val diagnostics = requireNotNull(timing.diagnostics.value)
        assertEquals(Eligibility.ELIGIBLE, diagnostics.eligibility)
        assertTrue(diagnostics.incrementalText)
        assertEquals(PlaybackMode.NONE, diagnostics.mode)
        assertEquals(0, diagnostics.chunksPlayed)
        assertNull(diagnostics.firstPlayMs)
    }

    @Test
    fun completedNoPlayIsNotSettledPlayback() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)
        timing.beginDiagnostics(true)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.eligible()
        clock.advance(100_000_000L)
        timing.mark(TurnTiming.Point.FINAL)
        timing.finishDiagnostics()

        val diagnostics = requireNotNull(timing.diagnostics.value)
        assertEquals(PlaybackMode.NONE, diagnostics.mode)
        assertEquals(0, diagnostics.chunksPlayed)
        assertNull(diagnostics.firstPlayMs)
        assertEquals(100L, diagnostics.finalMs)
        assertTrue(diagnostics.settled)
        assertTrue(diagnostics.finished)
    }

    @Test
    fun earlyPlaybackThenFallbackKeepsStreamingModeAndReason() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)
        timing.beginDiagnostics(true)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.eligible()
        timing.incrementalText()
        clock.advance(10_000_000L)
        timing.mark(TurnTiming.Point.FIRST_PLAY)
        clock.advance(5_000_000L)
        timing.mark(TurnTiming.Point.LAST_PLAY)
        timing.fallback(PlaybackReason.CONFLICT)
        clock.advance(5_000_000L)
        timing.mark(TurnTiming.Point.FINAL)
        timing.finishDiagnostics()

        val diagnostics = requireNotNull(timing.diagnostics.value)
        assertEquals(PlaybackMode.STREAMING, diagnostics.mode)
        assertEquals(PlaybackReason.CONFLICT, diagnostics.reason)
        assertTrue(diagnostics.incrementalText)
        assertEquals(1, diagnostics.chunksPlayed)
        assertEquals(10L, diagnostics.firstPlayMs)
        assertEquals(20L, diagnostics.finalMs)
        assertTrue(diagnostics.settled)
        assertTrue(diagnostics.finished)
    }

    @Test
    fun disabledAndToolExecutionAreRecordedIndependently() {
        val disabled = TurnTiming { 0L }
        disabled.beginDiagnostics(enabled = false)
        disabled.toolExecution()
        disabled.finishDiagnostics()
        val skipped = requireNotNull(disabled.diagnostics.value)
        assertFalse(skipped.enabled)
        assertEquals(Eligibility.NOT_CHECKED, skipped.eligibility)
        assertEquals(PlaybackReason.DISABLED, skipped.reason)
        assertEquals(PlaybackMode.NONE, skipped.mode)
        assertTrue(skipped.toolExecution)
        assertTrue(skipped.finished)

        val gated = TurnTiming { 0L }
        gated.beginDiagnostics(enabled = true)
        assertNotEquals(Eligibility.ELIGIBLE, requireNotNull(gated.diagnostics.value).eligibility)
        gated.eligible()
        assertEquals(Eligibility.ELIGIBLE, requireNotNull(gated.diagnostics.value).eligibility)

        val tools = TurnTiming { 0L }
        tools.beginDiagnostics(enabled = true)
        tools.fallback(PlaybackReason.TOOLS_AVAILABLE)
        tools.toolExecution()
        tools.finishDiagnostics()
        val toolDiagnostics = requireNotNull(tools.diagnostics.value)
        assertEquals(Eligibility.INELIGIBLE, toolDiagnostics.eligibility)
        assertEquals(PlaybackReason.TOOLS_AVAILABLE, toolDiagnostics.reason)
        assertTrue(toolDiagnostics.toolExecution)
    }

    @Test
    fun finalMarksUnresolvedCheckingEligibilityUnknown() {
        val timing = TurnTiming { 0L }
        timing.beginDiagnostics(enabled = true)
        assertEquals(Eligibility.CHECKING, requireNotNull(timing.diagnostics.value).eligibility)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.mark(TurnTiming.Point.FINAL)
        val diagnostics = requireNotNull(timing.diagnostics.value)
        assertEquals(Eligibility.UNKNOWN, diagnostics.eligibility)
        assertTrue(diagnostics.settled)
        assertFalse(diagnostics.finished)
    }

    @Test
    fun manualStopIsIndependentOfDisabledAndToolsGateReasons() {
        val disabled = TurnTiming { 0L }
        disabled.beginDiagnostics(enabled = false)
        disabled.fallback(PlaybackReason.STOPPED)
        val skipped = requireNotNull(disabled.diagnostics.value)
        assertTrue(skipped.stopped)
        assertEquals(PlaybackReason.DISABLED, skipped.reason)
        assertFalse(skipped.enabled)

        val tools = TurnTiming { 0L }
        tools.beginDiagnostics(enabled = true)
        tools.fallback(PlaybackReason.TOOLS_AVAILABLE)
        tools.fallback(PlaybackReason.STOPPED)
        val gated = requireNotNull(tools.diagnostics.value)
        assertTrue(gated.stopped)
        assertEquals(PlaybackReason.TOOLS_AVAILABLE, gated.reason)
        assertEquals(Eligibility.INELIGIBLE, gated.eligibility)

        val stopped = TurnTiming { 0L }
        stopped.beginDiagnostics(enabled = true)
        stopped.fallback(PlaybackReason.STOPPED)
        assertTrue(requireNotNull(stopped.diagnostics.value).stopped)
    }

    @Test
    fun incrementalTextAloneDoesNotClaimNoStableTextHold() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)
        timing.beginDiagnostics(enabled = true)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.eligible()
        timing.incrementalText()
        clock.advance(100_000_000L)
        timing.mark(TurnTiming.Point.FINAL)
        timing.finishDiagnostics()
        val diagnostics = requireNotNull(timing.diagnostics.value)
        assertTrue(diagnostics.incrementalText)
        assertNotEquals(PlaybackReason.NO_STABLE_TEXT, diagnostics.reason)
        assertEquals(PlaybackReason.FINISHED_FIRST, diagnostics.reason)
    }

    @Test
    fun reconnectConflictPrecedenceAndFinishedSnapshotStability() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)
        timing.beginDiagnostics(enabled = true)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.eligible()
        timing.incrementalText()
        clock.advance(10_000_000L)
        timing.mark(TurnTiming.Point.FIRST_PLAY)
        timing.fallback(PlaybackReason.RECONNECT)
        clock.advance(5_000_000L)
        timing.mark(TurnTiming.Point.LAST_PLAY)
        clock.advance(5_000_000L)
        timing.mark(TurnTiming.Point.FINAL)
        timing.fallback(PlaybackReason.CONFLICT)
        timing.finishDiagnostics()

        val finished = requireNotNull(timing.diagnostics.value)
        assertEquals(PlaybackMode.STREAMING, finished.mode)
        assertEquals(PlaybackReason.CONFLICT, finished.reason)
        assertEquals(1, finished.chunksPlayed)
        assertTrue(finished.settled)
        assertTrue(finished.finished)

        timing.mark(TurnTiming.Point.LAST_PLAY)
        timing.mark(TurnTiming.Point.FIRST_TEXT)
        timing.fallback(PlaybackReason.PENDING_REQUEST)
        timing.incrementalText()
        timing.toolExecution()
        timing.finishDiagnostics()
        assertEquals(finished, timing.diagnostics.value)

        val pending = TurnTiming { 0L }
        pending.beginDiagnostics(enabled = true)
        pending.mark(TurnTiming.Point.SUBMIT)
        pending.fallback(PlaybackReason.PENDING_REQUEST)
        pending.fallback(PlaybackReason.CONFLICT)
        val pendingDiagnostics = requireNotNull(pending.diagnostics.value)
        assertEquals(PlaybackReason.PENDING_REQUEST, pendingDiagnostics.reason)
        assertEquals(Eligibility.INELIGIBLE, pendingDiagnostics.eligibility)
    }
}
