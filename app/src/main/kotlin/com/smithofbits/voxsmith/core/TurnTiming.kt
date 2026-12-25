package com.smithofbits.voxsmith.core

/**
 * Thread-safe, in-memory turn timing marks in absolute monotonic nanoseconds from [clockNanos].
 *
 * Each [Point] retains its first observed timestamp, except [Point.LAST_PLAY], which retains the
 * most recent playback completion. Missing marks return `null`. No text, identifiers, or history
 * are stored.
 */
class TurnTiming(private val clockNanos: () -> Long = System::nanoTime) {
    private val values = LongArray(Point.entries.size)
    private val seen = BooleanArray(Point.entries.size)

    @Synchronized
    fun mark(point: Point) {
        val index = point.ordinal
        if (point == Point.LAST_PLAY || !seen[index]) {
            values[index] = clockNanos()
            seen[index] = true
        }
    }

    @Synchronized
    operator fun get(point: Point): Long? {
        val index = point.ordinal
        return if (seen[index]) values[index] else null
    }

    enum class Point {
        END_SPEECH,
        RESULT,
        SUBMIT,
        FIRST_TEXT,
        FIRST_SEGMENT,
        FIRST_SYNTH,
        FIRST_AUDIO,
        FIRST_PLAY,
        FINAL,
        LAST_PLAY,
        RESUME,
    }
}
