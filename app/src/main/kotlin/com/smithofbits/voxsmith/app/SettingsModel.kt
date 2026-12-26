package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.network.Session
import java.io.StringReader
import java.io.StringWriter
import java.util.Properties

/**
 * Encrypted selected-session metadata (id, title, directory, projectId only; never transcript).
 * Redacted [toString] because session metadata is confidential configuration.
 */
internal class StoredSelection(
    val id: String,
    val title: String,
    val directory: String,
    val projectId: String,
) {
    override fun toString(): String = "StoredSelection(hidden)"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StoredSelection) return false
        return id == other.id && title == other.title &&
            directory == other.directory && projectId == other.projectId
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + directory.hashCode()
        result = 31 * result + projectId.hashCode()
        return result
    }
}

internal fun Session.toStoredSelection(): StoredSelection =
    StoredSelection(id, title, directory, projectId)

internal fun StoredSelection.toSession(): Session =
    Session(id = id, title = title, directory = directory, projectId = projectId)

/**
 * Persisted configuration. [credential] is always an AES-GCM blob produced by the Android
 * Keystore cipher, never a plaintext password; the whole payload is additionally sealed by
 * [AppConfigStorage]. [toString] is redacted.
 */
internal class StoredConfig(
    val origin: String,
    val username: String,
    val language: String,
    val rate: Float,
    val selected: StoredSelection?,
    val credential: ByteArray,
    val streaming: Boolean = DEFAULT_STREAMING,
    val naturalInterruption: Boolean = DEFAULT_NATURAL_INTERRUPTION,
    val backgroundConversations: Boolean = DEFAULT_BACKGROUND_CONVERSATIONS,
    val automaticMicrophoneMute: Boolean = DEFAULT_AUTOMATIC_MICROPHONE_MUTE,
    val callSoundEffects: Boolean = DEFAULT_CALL_SOUND_EFFECTS,
) {
    override fun toString(): String = "StoredConfig(configured=true)"
}

/** Shared default for legacy configs without a key and fresh/reset settings. */
internal const val DEFAULT_STREAMING = true

/** Optional off-by-default setting for legacy configs without a key and fresh/reset settings. */
internal const val DEFAULT_NATURAL_INTERRUPTION = false

/** Optional off-by-default background-call setting for legacy configs without a key and fresh/reset settings. */
internal const val DEFAULT_BACKGROUND_CONVERSATIONS = false

/** On-by-default microphone privacy setting for legacy configs without a key and fresh/reset settings. */
internal const val DEFAULT_AUTOMATIC_MICROPHONE_MUTE = true

/** On-by-default call sound effects setting for legacy configs without a key and fresh/reset settings. */
internal const val DEFAULT_CALL_SOUND_EFFECTS = true

internal sealed class ConfigLoad {
    object Missing : ConfigLoad()
    object Corrupt : ConfigLoad()
    class Loaded(val config: StoredConfig) : ConfigLoad()
}

internal object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(DIGITS[value ushr 4])
            out.append(DIGITS[value and 0x0F])
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray? {
        if (text.length % 2 != 0) return null
        val out = ByteArray(text.length / 2)
        for (index in out.indices) {
            val high = digit(text[index * 2])
            val low = digit(text[index * 2 + 1])
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private fun digit(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }
}

/** AAD binding for the encrypted on-disk settings envelope. */
internal object SettingsEnvelope {
    fun aad(): ByteArray = "voxsmith:settings:v1".toByteArray(Charsets.UTF_8)
}

/** AAD binding so an encrypted credential cannot be moved to another server or account. */
internal object CredentialBinding {
    fun aad(origin: String, username: String): ByteArray =
        "voxsmith:credential:v1\u0000$origin\u0000$username".toByteArray(Charsets.UTF_8)
}

internal class DecodedCredential(val iv: ByteArray, val ciphertext: ByteArray) {
    override fun toString(): String = "DecodedCredential(hidden)"
}

/** Versioned framing for [ivLength][iv][ciphertext+tag]. Pure and unit-testable. */
internal object CredentialBlob {
    private const val VERSION = 1
    private const val MAX_IV_LENGTH = 32

    fun encode(iv: ByteArray, ciphertext: ByteArray): ByteArray? {
        if (iv.isEmpty() || iv.size > MAX_IV_LENGTH || ciphertext.isEmpty()) return null
        val blob = ByteArray(2 + iv.size + ciphertext.size)
        blob[0] = VERSION.toByte()
        blob[1] = iv.size.toByte()
        System.arraycopy(iv, 0, blob, 2, iv.size)
        System.arraycopy(ciphertext, 0, blob, 2 + iv.size, ciphertext.size)
        return blob
    }

    fun decode(blob: ByteArray): DecodedCredential? {
        if (blob.size < 4) return null
        if ((blob[0].toInt() and 0xFF) != VERSION) return null
        val ivLength = blob[1].toInt() and 0xFF
        if (ivLength !in 1..MAX_IV_LENGTH) return null
        if (blob.size <= 2 + ivLength) return null
        val iv = blob.copyOfRange(2, 2 + ivLength)
        val ciphertext = blob.copyOfRange(2 + ivLength, blob.size)
        return DecodedCredential(iv, ciphertext)
    }
}

/**
 * Canonical settings payload (origin, account, preferences, encrypted credential slot). This is
 * only ever persisted inside the AES-GCM [SettingsEnvelope]; it is never written as plaintext.
 */
internal object ConfigCodec {
    private const val FORMAT = "2"
    private val SELECTED_KEYS = listOf(
        "selected.id",
        "selected.title",
        "selected.directory",
        "selected.projectId",
    )
    private const val MAX_ID_CHARS = 512
    private const val MAX_TEXT_CHARS = 8_192

    fun encode(config: StoredConfig): String {
        val properties = Properties()
        properties.setProperty("format", FORMAT)
        properties.setProperty("origin", config.origin)
        properties.setProperty("username", config.username)
        properties.setProperty("language", config.language)
        properties.setProperty("rate", config.rate.toString())
        properties.setProperty("streaming", config.streaming.toString())
        properties.setProperty("naturalInterruption", config.naturalInterruption.toString())
        properties.setProperty("backgroundConversations", config.backgroundConversations.toString())
        properties.setProperty("automaticMicrophoneMute", config.automaticMicrophoneMute.toString())
        properties.setProperty("callSoundEffects", config.callSoundEffects.toString())
        config.selected?.let { selected ->
            properties.setProperty("selected.id", selected.id)
            properties.setProperty("selected.title", selected.title)
            properties.setProperty("selected.directory", selected.directory)
            properties.setProperty("selected.projectId", selected.projectId)
        }
        properties.setProperty("credential", Hex.encode(config.credential))
        val writer = StringWriter()
        properties.store(writer, null)
        return writer.toString()
    }

    fun decode(text: String): StoredConfig? {
        val properties = Properties()
        try {
            properties.load(StringReader(text))
        } catch (_: Exception) {
            return null
        }
        if (properties.getProperty("format") != FORMAT) return null

        val origin = properties.getProperty("origin")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (ConnectionRules.originError(origin) != null) return null

        val username = properties.getProperty("username")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (username.contains(':') || username.length > 128 || username.any { it.isISOControl() }) return null

        val language = properties.getProperty("language")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (SpeechRules.languageError(language) != null) return null

        val rate = properties.getProperty("rate")?.toFloatOrNull() ?: return null
        if (!rate.isFinite() || rate < SpeechRules.MIN_RATE || rate > SpeechRules.MAX_RATE) return null

        val streaming = when (properties.getProperty("streaming")) {
            null -> DEFAULT_STREAMING
            "true" -> true
            "false" -> false
            else -> return null
        }

        val naturalInterruption = when (properties.getProperty("naturalInterruption")) {
            null -> DEFAULT_NATURAL_INTERRUPTION
            "true" -> true
            "false" -> false
            else -> return null
        }

        val backgroundConversations = when (properties.getProperty("backgroundConversations")) {
            null -> DEFAULT_BACKGROUND_CONVERSATIONS
            "true" -> true
            "false" -> false
            else -> return null
        }

        val automaticMicrophoneMute = when (properties.getProperty("automaticMicrophoneMute")) {
            null -> DEFAULT_AUTOMATIC_MICROPHONE_MUTE
            "true" -> true
            "false" -> false
            else -> return null
        }

        val callSoundEffects = when (properties.getProperty("callSoundEffects")) {
            null -> DEFAULT_CALL_SOUND_EFFECTS
            "true" -> true
            "false" -> false
            else -> return null
        }

        val hasSelected = SELECTED_KEYS.any { properties.getProperty(it) != null }
        val selected = if (hasSelected) decodeSelection(properties) ?: return null else null

        val credentialHex = properties.getProperty("credential") ?: return null
        val credential = Hex.decode(credentialHex) ?: return null
        if (CredentialBlob.decode(credential) == null) return null

        return StoredConfig(
            origin = origin,
            username = username,
            language = language,
            rate = rate,
            selected = selected,
            credential = credential,
            streaming = streaming,
            naturalInterruption = naturalInterruption,
            backgroundConversations = backgroundConversations,
            automaticMicrophoneMute = automaticMicrophoneMute,
            callSoundEffects = callSoundEffects,
        )
    }

    private fun decodeSelection(properties: Properties): StoredSelection? {
        val id = properties.getProperty("selected.id") ?: return null
        val title = properties.getProperty("selected.title") ?: return null
        val directory = properties.getProperty("selected.directory") ?: return null
        val projectId = properties.getProperty("selected.projectId") ?: return null
        if (id.isBlank() || directory.isBlank() || projectId.isBlank()) return null
        if (id.length > MAX_ID_CHARS || projectId.length > MAX_ID_CHARS ||
            title.length > MAX_TEXT_CHARS || directory.length > MAX_TEXT_CHARS
        ) {
            return null
        }
        if (id.any { it.isISOControl() } || directory.any { it.isISOControl() } ||
            projectId.any { it.isISOControl() }
        ) {
            return null
        }
        return StoredSelection(id = id, title = title, directory = directory, projectId = projectId)
    }
}
