package com.smithofbits.voxsmith.voice

internal enum class AudioRouteKind { BUILT_IN, EXTERNAL }
internal data class AudioRoute(val id: Int, val kind: AudioRouteKind)

internal sealed interface RouteAction {
    data object Ready : RouteAction
    data class Select(val route: AudioRoute) : RouteAction
    data object ClearBuiltIn : RouteAction
    data object FailExternalLost : RouteAction
    data object FailUnavailable : RouteAction
}

internal object CallAudioRoutePolicy {
    /**
     * [switchTargetId] is set only while playback reconciliation is restoring or switching to
     * an explicit selected route. While that target is still positively listed as available, a
     * temporary built-in fallback or absent current device is not mistaken for permanent
     * external loss; a missing target still fails closed and calls without a switch in progress
     * keep the strict rules.
     */
    fun playbackRoute(
        preference: AudioRoute?,
        actual: AudioRoute?,
        activeExternalId: Int?,
        frameworkIdle: Boolean,
        available: List<AudioRoute>?,
        switchTargetId: Int? = null,
    ): RouteAction {
        val switchMatchesPreference = switchTargetId != null && preference?.id == switchTargetId
        val switchTargetAvailable = switchMatchesPreference &&
            available != null && available.any { it.id == switchTargetId }
        if (preference != null && actual?.id == preference.id) {
            if (switchMatchesPreference && !switchTargetAvailable) {
                return RouteAction.FailUnavailable
            }
            return RouteAction.Ready
        }
        if (activeExternalId != null && actual?.id != activeExternalId) {
            val explicitBuiltIn = preference?.kind == AudioRouteKind.BUILT_IN &&
                (actual == null || actual.kind != AudioRouteKind.EXTERNAL)
            if (!explicitBuiltIn) {
                if (actual == null || actual.kind != AudioRouteKind.EXTERNAL) {
                    val idleExternal = frameworkIdle && preference?.kind == AudioRouteKind.EXTERNAL
                    val transientSwitch = transientSwitchFallback(
                        preference,
                        switchTargetId,
                        actual,
                        available,
                    )
                    if (!idleExternal && !transientSwitch) return RouteAction.FailExternalLost
                } else if (available == null || available.none { it.id == activeExternalId }) {
                    return RouteAction.FailExternalLost
                }
            }
        }
        if (switchMatchesPreference && !switchTargetAvailable) {
            return RouteAction.FailUnavailable
        }
        if (preference == null) return RouteAction.Ready
        if (available == null) return RouteAction.FailUnavailable
        val desired = available.firstOrNull { it.id == preference.id }
        return when {
            desired != null -> RouteAction.Select(desired)
            preference.kind == AudioRouteKind.EXTERNAL -> RouteAction.FailUnavailable
            else -> RouteAction.ClearBuiltIn
        }
    }

    fun externalRoute(
        preference: AudioRoute?,
        previousExternalId: Int?,
        actual: AudioRoute?,
        frameworkIdle: Boolean,
        available: List<AudioRoute>?,
        switchTargetId: Int? = null,
    ): RouteAction {
        val newExternalId = actual?.takeIf { it.kind == AudioRouteKind.EXTERNAL }?.id
        if (previousExternalId == null || newExternalId == previousExternalId) {
            return RouteAction.Ready
        }
        if (preference != null && actual != null && preference.id == actual.id) {
            return RouteAction.Ready
        }
        if (preference?.kind == AudioRouteKind.BUILT_IN &&
            (actual == null || actual.kind != AudioRouteKind.EXTERNAL)
        ) return RouteAction.Ready
        if (newExternalId == null) {
            val selectedId = preference?.id
            if (preference?.kind != AudioRouteKind.EXTERNAL) {
                return RouteAction.FailExternalLost
            }
            val transientSwitch = transientSwitchFallback(
                preference,
                switchTargetId,
                actual,
                available,
            )
            if (!frameworkIdle && !transientSwitch) {
                return RouteAction.FailExternalLost
            }
            return if (available == null || available.any { it.id == selectedId }) {
                RouteAction.Ready
            } else {
                RouteAction.FailExternalLost
            }
        }
        return if (available != null && available.any { it.id == previousExternalId }) {
            RouteAction.Ready
        } else {
            RouteAction.FailExternalLost
        }
    }

    fun transientSwitchFallback(
        preference: AudioRoute?,
        switchTargetId: Int?,
        actual: AudioRoute?,
        available: List<AudioRoute>?,
    ): Boolean {
        if (switchTargetId == null || preference?.id != switchTargetId) return false
        if (preference.kind != AudioRouteKind.EXTERNAL) return false
        if (actual != null && actual.kind != AudioRouteKind.BUILT_IN) return false
        return available != null && available.any { it.id == switchTargetId }
    }

    /**
     * Returns the explicit external target when the current route has fallen back to a built-in
     * or absent device. Callers decide whether this is a privacy pause, missing-availability
     * guard, or eligible Bluetooth recovery.
     */
    fun explicitExternalFallback(
        preference: AudioRoute?,
        actual: AudioRoute?,
    ): AudioRoute? {
        if (preference == null || preference.kind != AudioRouteKind.EXTERNAL) return null
        if (actual != null &&
            (actual.kind != AudioRouteKind.BUILT_IN || actual.id == preference.id)
        ) return null
        return preference
    }

    /**
     * Returns the explicit external target when fallback coincides with a failed availability
     * query. This is fail-closed for active playback without changing existing idle policy when
     * no active playback handles it.
     */
    fun missingAvailabilityFallbackTarget(
        preference: AudioRoute?,
        actual: AudioRoute?,
        available: List<AudioRoute>?,
    ): AudioRoute? {
        val target = explicitExternalFallback(preference, actual) ?: return null
        return target.takeIf { available == null }
    }

    /**
     * Returns the explicit Bluetooth-headset target when an active playback route falls back to
     * a built-in or absent device while that same target remains positively available. Callers
     * still gate on acquisition, focus, microphone/privacy and phone-mode state, and keep the
     * existing pre-playback idle policy when no active playback handles the fallback.
     */
    fun bluetoothFallbackTarget(
        preference: AudioRoute?,
        activeExternalId: Int?,
        actual: AudioRoute?,
        available: List<AudioRoute>?,
        targetIsBluetoothHeadset: Boolean,
    ): AudioRoute? {
        val target = explicitExternalFallback(preference, actual) ?: return null
        if (activeExternalId != target.id) return null
        if (!targetIsBluetoothHeadset) return null
        if (available == null || available.none { it.id == target.id }) return null
        return target
    }

    fun selectionRoute(preference: AudioRoute?, available: List<AudioRoute>?): RouteAction {
        if (preference == null || available == null) return RouteAction.Ready
        if (available.any { it.id == preference.id }) return RouteAction.Ready
        return if (preference.kind == AudioRouteKind.EXTERNAL) {
            RouteAction.FailExternalLost
        } else {
            RouteAction.ClearBuiltIn
        }
    }
}
