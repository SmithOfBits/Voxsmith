package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.network.Session

/**
 * UI-visible app state. It never contains a password, pairing code, transcript, or raw audio.
 * [toString] is intentionally redacted because origin, account, session metadata, and errors
 * are confidential configuration and can end up in framework crash/debug output.
 */
data class AppState(
    val origin: String = "",
    val username: String = "opencode",
    val language: String = "en-US",
    val rate: Float = 1f,
    val streaming: Boolean = DEFAULT_STREAMING,
    val naturalInterruption: Boolean = DEFAULT_NATURAL_INTERRUPTION,
    val backgroundConversations: Boolean = DEFAULT_BACKGROUND_CONVERSATIONS,
    val automaticMicrophoneMute: Boolean = DEFAULT_AUTOMATIC_MICROPHONE_MUTE,
    val callSoundEffects: Boolean = DEFAULT_CALL_SOUND_EFFECTS,
    val saved: Boolean = false,
    val version: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val sessions: List<Session> = emptyList(),
    val more: Boolean = false,
    val selected: Session? = null,
) {
    override fun toString(): String =
        "AppState(saved=$saved, busy=$busy, version=${if (version != null) "set" else "none"}, " +
            "error=${if (error != null) "set" else "none"}, sessions=${sessions.size}, " +
            "more=$more, selected=${selected != null}, language=${if (language.isNotEmpty()) "set" else "none"}, " +
            "rate=${if (rate.isFinite()) "set" else "invalid"}, streaming=$streaming, " +
            "naturalInterruption=$naturalInterruption, " +
            "backgroundConversations=$backgroundConversations, " +
            "automaticMicrophoneMute=$automaticMicrophoneMute, " +
            "callSoundEffects=$callSoundEffects)"
}
