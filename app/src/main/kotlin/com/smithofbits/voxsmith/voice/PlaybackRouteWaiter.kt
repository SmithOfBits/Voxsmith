package com.smithofbits.voxsmith.voice

import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

internal const val PLAYBACK_ROUTE_WAIT_TIMEOUT_MS = 3_000L
internal const val CALL_AUDIO_INACTIVE_ERROR =
    "Call audio is no longer active. Start the call again."
internal const val ACTIVE_AUDIO_DEVICE_LOST_ERROR =
    "The active audio device was lost. Start the call again."
internal const val SELECTED_ROUTE_UNAVAILABLE_ERROR =
    "The selected audio route isn't available. Choose another route and try again."
internal const val ROUTE_SWITCH_FAILED_ERROR =
    "Call audio couldn't switch to the selected audio route. Try again."
internal const val RESET_DEFAULT_ROUTE_ERROR =
    "Call audio couldn't reset to the default route. Try again."

internal data class PlaybackRouteSnapshot(
    val preference: AudioRoute?,
    val actual: AudioRoute?,
    val activeExternalId: Int?,
    val frameworkIdle: Boolean,
    val available: List<AudioRoute>?,
)

internal enum class RouteSwitchResult { ACCEPTED, REJECTED, UNAVAILABLE }

internal data class PlaybackRouteReady(val actual: AudioRoute?)

/**
 * Platform access for one playback route reconciliation. [snapshot] rechecks the real device,
 * preference, availability and call-audio validity; [requestSwitch] accepts one explicit
 * communication-device switch; [clearBuiltInRoute] clears an unavailable built-in preference.
 */
internal interface PlaybackRouteAccess {
    fun snapshot(awaitingTarget: AudioRoute?): PlaybackRouteSnapshot
    fun requestSwitch(target: AudioRoute): RouteSwitchResult
    fun clearBuiltInRoute(): Boolean
}

/**
 * Main-confined waiter for an accepted communication-device switch whose route change arrives
 * asynchronously. A conflated [Channel] coalesces wakeups without losing them; every wake
 * re-reads the real platform state. The whole reconciliation (including manual retargets) is
 * bounded by [timeoutMs], with no polling or delayed playback.
 *
 * [reconcile] is the initial startup path and may follow a new explicit selection.
 * [reconcilePinned] is the active-playback recovery path: it never retargets or clears, fails
 * on any manual selection, and only succeeds once the exact pinned target is the real device.
 */
internal class PlaybackRouteWaiter(
    private val timeoutMs: Long = PLAYBACK_ROUTE_WAIT_TIMEOUT_MS,
) {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var canceled = false
    private var manualSelectionDuringPinned = false

    var pendingTarget: AudioRoute? = null
        private set

    var pinnedTarget: AudioRoute? = null
        private set

    /** Wakes a suspended reconciliation after an accepted switch or platform route event. */
    fun wake() {
        changes.trySend(Unit)
    }

    /** Records an accepted manual route selection before waking; null clears to the default. */
    fun onManualSelection(target: AudioRoute?) {
        if (pinnedTarget != null) {
            manualSelectionDuringPinned = true
            wake()
        } else {
            pendingTarget = target
        }
    }

    /** Target id for policy transient-fallback handling while this waiter is active. */
    fun switchTargetIdFor(preference: AudioRoute?): Int? {
        val target = pinnedTarget ?: pendingTarget ?: return null
        return target.id.takeIf { preference != null && it == preference.id }
    }

    /**
     * Cancels any wait. Android teardown passes `wakeNow = false` and posts [wake] so playback
     * does not resume synchronously inside release, pause, loss, or re-acquire.
     */
    fun cancel(wakeNow: Boolean = true) {
        canceled = true
        if (wakeNow) wake()
    }

    suspend fun reconcile(access: PlaybackRouteAccess): PlaybackRouteReady =
        reconcileInternal(access, pinned = null)

    suspend fun reconcilePinned(
        access: PlaybackRouteAccess,
        target: AudioRoute,
    ): PlaybackRouteReady = reconcileInternal(access, pinned = target)

    private suspend fun reconcileInternal(
        access: PlaybackRouteAccess,
        pinned: AudioRoute?,
    ): PlaybackRouteReady {
        pinnedTarget = pinned
        manualSelectionDuringPinned = false
        try {
            val ready = withTimeoutOrNull(timeoutMs) { reconcileLoop(access) }
            return ready ?: throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
        } finally {
            pendingTarget = null
            pinnedTarget = null
            manualSelectionDuringPinned = false
            changes.close()
        }
    }

    private suspend fun reconcileLoop(access: PlaybackRouteAccess): PlaybackRouteReady {
        while (true) {
            if (canceled) throw VoiceFailure(CALL_AUDIO_INACTIVE_ERROR)
            val pinned = pinnedTarget
            val pending = pendingTarget
            val state = access.snapshot(pending ?: pinned)
            val switchTarget = if (pinned != null) {
                if (manualSelectionDuringPinned) throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
                if (state.preference == null) throw VoiceFailure(SELECTED_ROUTE_UNAVAILABLE_ERROR)
                if (state.preference != pinned) throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
                pinned
            } else {
                val selectionChanged = pending != null && state.preference?.id != pending.id
                if (selectionChanged) {
                    // A selection cleared without an accepted manual replacement (for example a
                    // built-in route removed while switching) fails closed. A different explicit
                    // preference is followed below as a retarget within the same deadline.
                    if (state.preference == null) {
                        throw VoiceFailure(SELECTED_ROUTE_UNAVAILABLE_ERROR)
                    }
                    pendingTarget = null
                }
                val effectivePending = pendingTarget
                when {
                    effectivePending != null && state.preference?.id == effectivePending.id ->
                        effectivePending
                    selectionChanged -> state.preference
                    else -> null
                }
            }
            val decision = CallAudioRoutePolicy.playbackRoute(
                preference = state.preference,
                actual = state.actual,
                activeExternalId = state.activeExternalId,
                frameworkIdle = state.frameworkIdle,
                available = state.available,
                switchTargetId = switchTarget?.id,
            )
            when (decision) {
                RouteAction.Ready -> {
                    if (pinned != null && state.actual != pinned) {
                        throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
                    }
                    return PlaybackRouteReady(state.actual)
                }
                RouteAction.FailExternalLost ->
                    throw VoiceFailure(ACTIVE_AUDIO_DEVICE_LOST_ERROR)
                RouteAction.FailUnavailable ->
                    throw VoiceFailure(SELECTED_ROUTE_UNAVAILABLE_ERROR)
                RouteAction.ClearBuiltIn -> {
                    if (pinned != null) throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
                    pendingTarget = null
                    if (!access.clearBuiltInRoute()) {
                        throw VoiceFailure(RESET_DEFAULT_ROUTE_ERROR)
                    }
                    return PlaybackRouteReady(state.actual)
                }
                is RouteAction.Select -> {
                    val target = decision.route
                    if (pinned != null && target.id != pinned.id) {
                        throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
                    }
                    if (pendingTarget?.id == target.id) {
                        changes.receive()
                    } else {
                        if (state.available == null || state.available.none { it.id == target.id }) {
                            throw VoiceFailure(SELECTED_ROUTE_UNAVAILABLE_ERROR)
                        }
                        when (access.requestSwitch(target)) {
                            RouteSwitchResult.ACCEPTED -> pendingTarget = target
                            RouteSwitchResult.REJECTED ->
                                throw VoiceFailure(ROUTE_SWITCH_FAILED_ERROR)
                            RouteSwitchResult.UNAVAILABLE ->
                                throw VoiceFailure(SELECTED_ROUTE_UNAVAILABLE_ERROR)
                        }
                    }
                }
            }
        }
    }
}
