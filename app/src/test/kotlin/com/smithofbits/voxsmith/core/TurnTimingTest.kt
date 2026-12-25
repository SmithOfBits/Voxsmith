package com.smithofbits.voxsmith.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TurnTimingTest {
    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now
        fun advance(nanos: Long) { now += nanos }
    }

    @Test
    fun recordsFirstTimestampPerPointAndIgnoresLaterMarks() {
        val clock = FakeClock(1_000L)
        val timing = TurnTiming(clock::read)

        assertNull(timing[TurnTiming.Point.SUBMIT])
        timing.mark(TurnTiming.Point.SUBMIT)
        clock.advance(50L)
        timing.mark(TurnTiming.Point.SUBMIT)
        timing.mark(TurnTiming.Point.RESULT)

        assertEquals(1_000L, timing[TurnTiming.Point.SUBMIT])
        assertEquals(1_050L, timing[TurnTiming.Point.RESULT])
        assertNull(timing[TurnTiming.Point.FIRST_TEXT])
    }

    @Test
    fun preservesZeroTimestampAsPresent() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)

        assertNull(timing[TurnTiming.Point.END_SPEECH])
        timing.mark(TurnTiming.Point.END_SPEECH)

        assertEquals(0L, timing[TurnTiming.Point.END_SPEECH])
        assertNull(timing[TurnTiming.Point.FIRST_SEGMENT])
    }

    @Test
    fun updatesLastPlayOnEveryCompletion() {
        val clock = FakeClock(0L)
        val timing = TurnTiming(clock::read)

        timing.mark(TurnTiming.Point.LAST_PLAY)
        assertEquals(0L, timing[TurnTiming.Point.LAST_PLAY])

        clock.advance(25L)
        timing.mark(TurnTiming.Point.LAST_PLAY)
        assertEquals(25L, timing[TurnTiming.Point.LAST_PLAY])

        clock.advance(100L)
        timing.mark(TurnTiming.Point.LAST_PLAY)
        assertEquals(125L, timing[TurnTiming.Point.LAST_PLAY])
    }

    @Test
    fun tracksOutOfOrderCallbacksAndMissingPointsIndependently() {
        val clock = FakeClock(10L)
        val timing = TurnTiming(clock::read)

        timing.mark(TurnTiming.Point.FINAL)
        clock.advance(5L)
        timing.mark(TurnTiming.Point.RESUME)
        clock.advance(5L)
        timing.mark(TurnTiming.Point.FIRST_TEXT)
        clock.advance(5L)
        timing.mark(TurnTiming.Point.SUBMIT)
        clock.advance(5L)
        timing.mark(TurnTiming.Point.FINAL)

        assertEquals(10L, timing[TurnTiming.Point.FINAL])
        assertEquals(15L, timing[TurnTiming.Point.RESUME])
        assertEquals(20L, timing[TurnTiming.Point.FIRST_TEXT])
        assertEquals(25L, timing[TurnTiming.Point.SUBMIT])
        assertNull(timing[TurnTiming.Point.END_SPEECH])
        assertNull(timing[TurnTiming.Point.FIRST_SEGMENT])
        assertNull(timing[TurnTiming.Point.FIRST_SYNTH])
        assertNull(timing[TurnTiming.Point.FIRST_AUDIO])
        assertNull(timing[TurnTiming.Point.FIRST_PLAY])
    }

    @Test
    fun allPointsStoreIndependentTimestamps() {
        val clock = FakeClock(-50L)
        val timing = TurnTiming(clock::read)

        for (point in TurnTiming.Point.entries) {
            timing.mark(point)
            clock.advance(7L)
        }
        for ((index, point) in TurnTiming.Point.entries.withIndex()) {
            assertEquals(-50L + index * 7L, timing[point])
        }
    }
}
