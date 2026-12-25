package com.smithofbits.voxsmith.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thread-safe, in-memory turn timing marks in absolute monotonic nanoseconds from [clockNanos].
 *
 * Each [Point] retains its first observed timestamp, except [Point.LAST_PLAY], which retains the
 * most recent playback completion. Missing marks return `null`. No text, identifiers, or history
 * are stored. Diagnostics derived from these marks are immutable snapshots on [diagnostics].
 */
class TurnTiming(private val clockNanos: () -> Long = System::nanoTime) {
    private val values = LongArray(Point.entries.size)
    private val seen = BooleanArray(Point.entries.size)
    private var lastPlayCount = 0

    private var diagnosticsStarted = false
    private var diagnosticsEnabled = false
    private var diagnosticsFinished = false
    private var eligibility = Eligibility.NOT_CHECKED
    private var fallbackReason: PlaybackReason? = null
    private var incremental = false
    private var tool = false
    private var stopped = false

    private val _diagnostics = MutableStateFlow<TurnDiagnostics?>(null)
    internal val diagnostics: StateFlow<TurnDiagnostics?> = _diagnostics.asStateFlow()

    @Synchronized
    fun mark(point: Point) {
        val index = point.ordinal
        if (point != Point.LAST_PLAY && seen[index]) return
        val firstMark = !seen[index]
        val timestamp = clockNanos()
        values[index] = timestamp
        seen[index] = true
        if (point == Point.LAST_PLAY) lastPlayCount += 1
        if (firstMark && point == Point.FINAL && diagnosticsStarted && !diagnosticsFinished &&
            diagnosticsEnabled && eligibility == Eligibility.CHECKING
        ) {
            eligibility = Eligibility.UNKNOWN
        }
        if (diagnosticsStarted && !diagnosticsFinished && point.affectsDiagnostics()) {
            publishLocked()
        }
    }

    @Synchronized
    operator fun get(point: Point): Long? {
        val index = point.ordinal
        return if (seen[index]) values[index] else null
    }

    @Synchronized
    internal fun beginDiagnostics(enabled: Boolean) {
        diagnosticsStarted = true
        diagnosticsEnabled = enabled
        diagnosticsFinished = false
        eligibility = when {
            !enabled -> Eligibility.NOT_CHECKED
            seen[Point.FINAL.ordinal] -> Eligibility.UNKNOWN
            else -> Eligibility.CHECKING
        }
        fallbackReason = if (enabled) null else PlaybackReason.DISABLED
        incremental = false
        tool = false
        stopped = false
        publishLocked()
    }

    @Synchronized
    internal fun eligible() {
        if (!diagnosticsStarted || diagnosticsFinished || !diagnosticsEnabled) return
        if (seen[Point.FINAL.ordinal]) return
        if (eligibility == Eligibility.ELIGIBLE || eligibility == Eligibility.INELIGIBLE) return
        eligibility = Eligibility.ELIGIBLE
        publishLocked()
    }

    @Synchronized
    internal fun fallback(reason: PlaybackReason) {
        if (!diagnosticsStarted || diagnosticsFinished) return
        if (reason == PlaybackReason.STOPPED) {
            if (stopped) return
            stopped = true
            if (fallbackReason == null) fallbackReason = reason
            if (eligibility == Eligibility.CHECKING) eligibility = Eligibility.UNKNOWN
            publishLocked()
            return
        }
        if (!diagnosticsEnabled || reason == PlaybackReason.DISABLED) return
        val current = fallbackReason
        val replace = current == null || reasonPriority(reason) > reasonPriority(current)
        var changed = false
        if (replace && current != reason) {
            fallbackReason = reason
            changed = true
        }
        if (eligibility != Eligibility.ELIGIBLE && eligibility != Eligibility.INELIGIBLE) {
            val next = when (reason) {
                PlaybackReason.TOOLS_AVAILABLE,
                PlaybackReason.UNSUPPORTED_SERVER,
                PlaybackReason.PENDING_REQUEST -> Eligibility.INELIGIBLE
                else -> Eligibility.UNKNOWN
            }
            if (next != eligibility) {
                eligibility = next
                changed = true
            }
        }
        if (changed) publishLocked()
    }

    @Synchronized
    internal fun incrementalText() {
        if (!diagnosticsStarted || diagnosticsFinished || incremental) return
        incremental = true
        publishLocked()
    }

    @Synchronized
    internal fun toolExecution() {
        if (!diagnosticsStarted || diagnosticsFinished || tool) return
        tool = true
        publishLocked()
    }

    @Synchronized
    internal fun finishDiagnostics() {
        if (!diagnosticsStarted || diagnosticsFinished) return
        if (diagnosticsEnabled && eligibility == Eligibility.CHECKING) eligibility = Eligibility.UNKNOWN
        diagnosticsFinished = true
        publishLocked()
    }

    private fun Point.affectsDiagnostics(): Boolean = when (this) {
        Point.SUBMIT, Point.FIRST_TEXT, Point.FIRST_PLAY, Point.FINAL, Point.LAST_PLAY -> true
        else -> false
    }

    // Conflict outranks reconnect/sample-unavailable, while pending/ambiguous also dispatch Invalidated.
    private fun reasonPriority(reason: PlaybackReason): Int = when (reason) {
        PlaybackReason.DISABLED -> 100
        PlaybackReason.TOOLS_AVAILABLE, PlaybackReason.UNSUPPORTED_SERVER -> 70
        PlaybackReason.PENDING_REQUEST -> 65
        PlaybackReason.AMBIGUOUS -> 60
        PlaybackReason.CONFLICT -> 55
        PlaybackReason.CHECK_UNAVAILABLE, PlaybackReason.PREVIEW_UNAVAILABLE -> 50
        PlaybackReason.RECONNECT -> 45
        PlaybackReason.STOPPED -> 40
        PlaybackReason.NO_STABLE_TEXT, PlaybackReason.FINISHED_FIRST -> 10
    }

    private fun publishLocked() {
        _diagnostics.value = snapshotLocked()
    }

    private fun snapshotLocked(): TurnDiagnostics {
        val submit = get(Point.SUBMIT)
        val final = get(Point.FINAL)
        val mode = modeLocked(final)
        return TurnDiagnostics(
            enabled = diagnosticsEnabled,
            eligibility = eligibility,
            mode = mode,
            reason = reasonLocked(final, mode),
            incrementalText = incremental,
            toolExecution = tool,
            firstTextMs = latencyMs(Point.FIRST_TEXT, submit),
            firstPlayMs = latencyMs(Point.FIRST_PLAY, submit),
            finalMs = latencyMs(Point.FINAL, submit),
            chunksPlayed = lastPlayCount,
            settled = final != null,
            finished = diagnosticsFinished,
            stopped = stopped,
        )
    }

    private fun latencyMs(point: Point, submit: Long?): Long? {
        if (submit == null) return null
        val mark = get(point) ?: return null
        val delta = mark - submit
        return if (delta < 0) null else delta / 1_000_000L
    }

    private fun modeLocked(final: Long?): PlaybackMode {
        val firstPlay = get(Point.FIRST_PLAY) ?: return PlaybackMode.NONE
        if (final == null) return PlaybackMode.STREAMING
        return if (firstPlay < final) PlaybackMode.STREAMING else PlaybackMode.SETTLED
    }

    private fun reasonLocked(final: Long?, mode: PlaybackMode): PlaybackReason? {
        if (!diagnosticsEnabled) return PlaybackReason.DISABLED
        fallbackReason?.let { return it }
        if (final == null || mode == PlaybackMode.STREAMING) return null
        return PlaybackReason.FINISHED_FIRST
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
