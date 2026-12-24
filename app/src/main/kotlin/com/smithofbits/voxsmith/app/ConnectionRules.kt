package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.core.VoiceFailure
import java.net.URI

/** A validated connection request. Secrets are never part of this type. */
internal sealed class ConnectionRequest {
    abstract val origin: String
    abstract val username: String
    abstract val pair: Boolean

    class Valid(
        override val origin: String,
        override val username: String,
        override val pair: Boolean,
    ) : ConnectionRequest() {
        override fun toString(): String = "ConnectionRequest(origin=<hidden>, username=<hidden>, pair=$pair)"
    }

    class Invalid(val message: String) : ConnectionRequest() {
        override val origin: String = ""
        override val username: String = ""
        override val pair: Boolean = false

        override fun toString(): String = "ConnectionRequest(invalid)"
    }
}

/**
 * Pure connection and credential-reuse rules. Keeping these free of Android APIs lets unit tests
 * pin the "never reuse a stored secret for a different origin or account" invariant.
 */
internal object ConnectionRules {
    const val PAIR_USERNAME = "opencode"

    fun parse(origin: String, username: String, pair: Boolean): ConnectionRequest {
        val cleanedOrigin = origin.trim()
        val error = originError(cleanedOrigin)
        if (error != null) return ConnectionRequest.Invalid(error)

        val effectiveUsername = if (pair) PAIR_USERNAME else username.trim()
        if (effectiveUsername.isEmpty()) return ConnectionRequest.Invalid("Enter a username.")
        if (effectiveUsername.contains(':')) {
            return ConnectionRequest.Invalid("Username can't contain ':'.")
        }
        if (effectiveUsername.length > 128 || effectiveUsername.any { it.isISOControl() }) {
            return ConnectionRequest.Invalid("Enter a valid username.")
        }
        return ConnectionRequest.Valid(cleanedOrigin, effectiveUsername, pair)
    }

    fun originError(origin: String): String? {
        val cleaned = origin.trim()
        if (cleaned.isEmpty()) return "Enter a server address."
        if (cleaned.length > 2048) return "Server address is too long."
        if (cleaned.any { it.isWhitespace() || it.isISOControl() }) return "Enter a valid server address."

        val uri = try {
            URI(cleaned)
        } catch (_: Exception) {
            return "Enter a valid server address."
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return "Server address must use HTTPS."
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
            return "Enter a valid server address."
        }
        if (uri.host.isNullOrBlank()) return "Enter a valid server address."
        if (uri.rawQuery != null || uri.rawFragment != null) return "Enter a valid server address."
        val path = uri.rawPath
        if (!path.isNullOrEmpty() && path != "/") return "Server address must not include a path."
        val port = uri.port
        if (port != -1 && port !in 1..65535) return "Enter a valid server address."
        return null
    }

    fun isValidOrigin(origin: String): Boolean = originError(origin) == null

    fun secretError(secret: String, pair: Boolean): String? {
        if (secret.isBlank()) return null
        if (secret.any { it.isISOControl() }) {
            return if (pair) "Enter a valid pairing code." else "Enter a valid password."
        }
        return null
    }

    fun normalizeUsername(username: String, pair: Boolean): String =
        if (pair) PAIR_USERNAME else username.trim()

    fun isSameTarget(
        storedOrigin: String?,
        storedUsername: String?,
        origin: String,
        username: String,
    ): Boolean =
        storedOrigin != null && storedUsername != null &&
            storedOrigin == origin && storedUsername == username

    /**
     * A blank secret may only reuse the stored credential when the exact origin and exact
     * username match the stored target and a stored credential actually exists. Pairing mode
     * requires a fresh one-time code and never reuses a stored password.
     */
    fun canReuseStoredSecret(
        storedOrigin: String?,
        storedUsername: String?,
        hasStoredCredential: Boolean,
        origin: String,
        username: String,
        secretBlank: Boolean,
        pair: Boolean,
    ): Boolean =
        secretBlank && !pair && hasStoredCredential &&
            storedOrigin != null && storedUsername != null &&
            storedOrigin == origin && storedUsername == username
}

/** Pure speech-preference validation, aligned with the offline voice policy. */
internal object SpeechRules {
    const val MIN_RATE = 0.5f
    const val MAX_RATE = 2.0f
    val SUPPORTED_LANGUAGES = setOf("en-US", "en-GB", "el-GR")

    fun normalizeLanguage(language: String): String = language.trim()

    fun languageError(language: String): String? =
        if (normalizeLanguage(language) !in SUPPORTED_LANGUAGES) {
            "Choose English (US), English (UK), or Greek."
        } else {
            null
        }

    fun rateError(rate: Float): String? =
        if (!rate.isFinite() || rate < MIN_RATE || rate > MAX_RATE) {
            "Speech speed must be between $MIN_RATE and $MAX_RATE."
        } else {
            null
        }
}

/** Maps failures to user-safe messages; unknown exception text is never exposed. */
internal fun safeErrorMessage(error: Throwable, fallback: String): String {
    val message = (error as? VoiceFailure)?.message
    return if (!message.isNullOrBlank()) message else fallback
}
