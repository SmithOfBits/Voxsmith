package com.smithofbits.voxsmith.core

enum class Eligibility { NOT_CHECKED, CHECKING, ELIGIBLE, INELIGIBLE, UNKNOWN }

enum class PlaybackMode { NONE, STREAMING, SETTLED }

enum class PlaybackReason {
    DISABLED,
    TOOLS_AVAILABLE,
    UNSUPPORTED_SERVER,
    CHECK_UNAVAILABLE,
    PREVIEW_UNAVAILABLE,
    AMBIGUOUS,
    PENDING_REQUEST,
    RECONNECT,
    CONFLICT,
    NO_STABLE_TEXT,
    FINISHED_FIRST,
    STOPPED,
}

data class TurnDiagnostics(
    val enabled: Boolean,
    val eligibility: Eligibility,
    val mode: PlaybackMode = PlaybackMode.NONE,
    val reason: PlaybackReason? = null,
    val incrementalText: Boolean = false,
    val toolExecution: Boolean = false,
    val firstTextMs: Long? = null,
    val firstPlayMs: Long? = null,
    val finalMs: Long? = null,
    val chunksPlayed: Int = 0,
    val settled: Boolean = false,
    val finished: Boolean = false,
    val stopped: Boolean = false,
)
