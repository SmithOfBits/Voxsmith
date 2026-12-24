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
    fun playbackRoute(
        preference: AudioRoute?,
        actual: AudioRoute?,
        activeExternalId: Int?,
        frameworkIdle: Boolean,
        available: List<AudioRoute>?,
    ): RouteAction {
        if (preference != null && actual?.id == preference.id) return RouteAction.Ready
        if (activeExternalId != null && actual?.id != activeExternalId) {
            val explicitBuiltIn = preference?.kind == AudioRouteKind.BUILT_IN &&
                (actual == null || actual.kind != AudioRouteKind.EXTERNAL)
            if (!explicitBuiltIn) {
                if (actual == null || actual.kind != AudioRouteKind.EXTERNAL) {
                    val idleExternal = frameworkIdle && preference?.kind == AudioRouteKind.EXTERNAL
                    if (!idleExternal) return RouteAction.FailExternalLost
                } else if (available == null || available.none { it.id == activeExternalId }) {
                    return RouteAction.FailExternalLost
                }
            }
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
            if (preference?.kind != AudioRouteKind.EXTERNAL || !frameworkIdle) {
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
