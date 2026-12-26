package com.smithofbits.voxsmith.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation coverage for the real app-private encrypted settings file and Android
 * Keystore AES-GCM cipher. Every test uses synthetic values, a unique directory under
 * noBackupFilesDir, and a unique Keystore alias, then removes both. The production "voxsmith"
 * directory and default Keystore alias are never opened or modified.
 */
@RunWith(AndroidJUnit4::class)
class AppStorageKeystoreTest {

    private class Sandbox(
        val directory: File,
        val alias: String,
        val storage: AppConfigStorage,
        val cipher: AndroidKeystoreCipher,
    ) {
        fun cleanup() {
            try {
                cipher.deleteKey()
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    private fun sandbox(): Sandbox {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = context.noBackupFilesDir
        val directory = File(base, "voxsmith-test-${UUID.randomUUID()}")
        val alias = "voxsmith.test.${UUID.randomUUID()}"
        assertNotEquals(File(base, AppConfigStorage.DIR_NAME), directory)
        assertNotEquals(AndroidKeystoreCipher.DEFAULT_ALIAS, alias)
        val cipher = AndroidKeystoreCipher(alias)
        val storage = AppConfigStorage(directory, cipher)
        return Sandbox(directory, alias, storage, cipher)
    }

    private fun configFile(sandbox: Sandbox) = File(sandbox.directory, AppConfigStorage.FILE_NAME)

    private fun syntheticSecret() = "synthetic-secret-${UUID.randomUUID()}"

    private val syntheticOrigin = "https://synthetic.invalid:8443"
    private val syntheticUsername = "opencode-synthetic"
    private val syntheticSelection = StoredSelection(
        id = "synthetic-session-id",
        title = "Synthetic session title",
        directory = "/synthetic/project dir",
        projectId = "synthetic-project-id",
    )

    @Test
    fun encryptedStorageRoundTripsWithoutPlaintextSettingsAtRest() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val innerAad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val credentialBlob = sandbox.cipher.encrypt(secret, innerAad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            assertFalse(
                "Credential blob must not contain the plaintext secret",
                containsBytes(credentialBlob, secret.toByteArray(Charsets.UTF_8))
            )
            val config = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1.25f,
                selected = syntheticSelection,
                credential = credentialBlob,
                streaming = false,
                automaticMicrophoneMute = false,
                callSoundEffects = false,
            )
            assertTrue("Encrypted config write should succeed", sandbox.storage.write(config))
            assertFalse(
                "Atomic write must not leave a temp file",
                File(sandbox.directory, AppConfigStorage.TEMP_FILE_NAME).exists()
            )
            val file = configFile(sandbox)
            assertTrue("Expected the encrypted settings file", file.exists())

            val raw = file.readBytes()
            val forbiddenAtRest = listOf(
                secret,
                syntheticOrigin,
                "synthetic.invalid",
                syntheticUsername,
                syntheticSelection.id,
                syntheticSelection.title,
                syntheticSelection.directory,
                syntheticSelection.projectId,
                "en-US",
                "1.25",
                "format=",
                "credential=",
                "selected.id",
                "opencode",
                "automaticMicrophoneMute",
                "callSoundEffects",
            )
            for (value in forbiddenAtRest) {
                assertFalse(
                    "Settings must be encrypted at rest; found $value",
                    containsBytes(raw, value.toByteArray(Charsets.UTF_8))
                )
            }
            assertFalse(
                "Inner credential blob must not be copied verbatim into the file",
                containsBytes(raw, credentialBlob)
            )

            val loaded = sandbox.storage.load()
            assertTrue("Expected a loaded config, got $loaded", loaded is ConfigLoad.Loaded)
            val stored = (loaded as ConfigLoad.Loaded).config
            assertEquals(syntheticOrigin, stored.origin)
            assertEquals(syntheticUsername, stored.username)
            assertEquals("en-US", stored.language)
            assertEquals(1.25f, stored.rate, 0f)
            assertFalse("Explicit streaming=false should round-trip", stored.streaming)
            assertFalse("Explicit automaticMicrophoneMute=false should round-trip", stored.automaticMicrophoneMute)
            assertFalse("Explicit callSoundEffects=false should round-trip", stored.callSoundEffects)
            assertEquals(syntheticSelection, stored.selected)
            assertArrayEquals(credentialBlob, stored.credential)
            assertEquals(
                secret,
                sandbox.cipher.decrypt(
                    stored.credential,
                    CredentialBinding.aad(stored.origin, stored.username)
                )
            )
            assertFalse(stored.toString().contains(secret))
            assertFalse(stored.toString().contains(syntheticOrigin))
            assertFalse(stored.toString().contains(syntheticUsername))
            assertFalse(stored.toString().contains(syntheticSelection.id))
            assertFalse(stored.toString().contains(syntheticSelection.title))
            assertFalse(stored.toString().contains(syntheticSelection.directory))
            assertFalse(stored.toString().contains(syntheticSelection.projectId))
        } finally {
            sandbox.cleanup()
        }
    }

    @Test
    fun legacySettingsMissingStreamingKeyDefaultOn() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val innerAad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val credentialBlob = sandbox.cipher.encrypt(secret, innerAad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            val config = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1f,
                selected = syntheticSelection,
                credential = credentialBlob,
                streaming = false,
            )
            val legacyPlaintext = ConfigCodec.encode(config)
                .lines()
                .filterNot { it.startsWith("streaming=") }
                .joinToString("\n")
            assertFalse(legacyPlaintext.contains("streaming="))
            val encryptedLegacy = sandbox.cipher.encrypt(legacyPlaintext, SettingsEnvelope.aad())
                ?: throw AssertionError("Android Keystore encryption should succeed")
            assertTrue("Expected sandbox directory creation", sandbox.directory.mkdirs())
            configFile(sandbox).writeBytes(encryptedLegacy)

            val loaded = sandbox.storage.load()
            assertTrue("Expected a loaded legacy config, got $loaded", loaded is ConfigLoad.Loaded)
            val stored = (loaded as ConfigLoad.Loaded).config
            assertTrue("Legacy settings without the key must default on", stored.streaming)
            assertEquals(DEFAULT_STREAMING, stored.streaming)
            assertEquals(syntheticOrigin, stored.origin)
            assertEquals(syntheticUsername, stored.username)
            assertEquals("en-US", stored.language)
            assertEquals(1f, stored.rate, 0f)
            assertEquals(syntheticSelection, stored.selected)
            assertArrayEquals(credentialBlob, stored.credential)
            assertEquals(
                "Legacy encrypted credential must still decrypt after migration",
                secret,
                sandbox.cipher.decrypt(stored.credential, innerAad)
            )
        } finally {
            sandbox.cleanup()
        }
    }

    @Test
    fun naturalInterruptionLegacyDefaultsOffAndExplicitValuesRoundTrip() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val innerAad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val credentialBlob = sandbox.cipher.encrypt(secret, innerAad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            val explicitOn = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1f,
                selected = syntheticSelection,
                credential = credentialBlob,
                streaming = true,
                naturalInterruption = true,
            )
            val legacyPlaintext = ConfigCodec.encode(explicitOn)
                .lines()
                .filterNot { it.startsWith("naturalInterruption=") }
                .joinToString("\n")
            assertFalse(legacyPlaintext.contains("naturalInterruption="))
            val encryptedLegacy = sandbox.cipher.encrypt(legacyPlaintext, SettingsEnvelope.aad())
                ?: throw AssertionError("Android Keystore encryption should succeed")
            assertTrue("Expected sandbox directory creation", sandbox.directory.mkdirs())
            configFile(sandbox).writeBytes(encryptedLegacy)

            val legacyLoaded = sandbox.storage.load()
            assertTrue("Expected a loaded legacy config, got $legacyLoaded", legacyLoaded is ConfigLoad.Loaded)
            val legacy = (legacyLoaded as ConfigLoad.Loaded).config
            assertFalse("Legacy settings without the key must default off", legacy.naturalInterruption)
            assertEquals(DEFAULT_NATURAL_INTERRUPTION, legacy.naturalInterruption)
            assertEquals(syntheticOrigin, legacy.origin)
            assertEquals(syntheticUsername, legacy.username)
            assertEquals(syntheticSelection, legacy.selected)
            assertArrayEquals(credentialBlob, legacy.credential)
            assertEquals(secret, sandbox.cipher.decrypt(legacy.credential, innerAad))

            assertTrue("Explicit naturalInterruption=true write should succeed", sandbox.storage.write(explicitOn))
            val onLoaded = sandbox.storage.load() as ConfigLoad.Loaded
            assertTrue("Explicit naturalInterruption=true should round-trip", onLoaded.config.naturalInterruption)
            assertFalse(
                "Encrypted settings must not expose the preference key",
                containsBytes(configFile(sandbox).readBytes(), "naturalInterruption".toByteArray(Charsets.UTF_8))
            )
            val explicitOff = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1f,
                selected = syntheticSelection,
                credential = credentialBlob,
                streaming = true,
                naturalInterruption = false,
            )
            assertTrue("Explicit naturalInterruption=false write should succeed", sandbox.storage.write(explicitOff))
            val offLoaded = sandbox.storage.load() as ConfigLoad.Loaded
            assertFalse("Explicit naturalInterruption=false should round-trip", offLoaded.config.naturalInterruption)
        } finally {
            sandbox.cleanup()
        }
    }

    @Test
    fun backgroundConversationsLegacyDefaultsOffExplicitRoundTripAndReset() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val innerAad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val credentialBlob = sandbox.cipher.encrypt(secret, innerAad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            val enabledConfig = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1f,
                selected = syntheticSelection,
                credential = credentialBlob,
                streaming = false,
                naturalInterruption = true,
                backgroundConversations = true,
            )
            val legacyPlaintext = ConfigCodec.encode(enabledConfig)
                .lines()
                .filterNot { it.startsWith("backgroundConversations=") }
                .joinToString("\n")
            assertFalse(legacyPlaintext.contains("backgroundConversations="))
            val encryptedLegacy = sandbox.cipher.encrypt(legacyPlaintext, SettingsEnvelope.aad())
                ?: throw AssertionError("Android Keystore encryption should succeed")
            assertTrue("Expected sandbox directory creation", sandbox.directory.mkdirs())
            configFile(sandbox).writeBytes(encryptedLegacy)

            val legacyLoaded = sandbox.storage.load()
            assertTrue("Expected a loaded legacy config, got $legacyLoaded", legacyLoaded is ConfigLoad.Loaded)
            val legacy = (legacyLoaded as ConfigLoad.Loaded).config
            assertFalse("Legacy settings without the key must default off", legacy.backgroundConversations)
            assertEquals(DEFAULT_BACKGROUND_CONVERSATIONS, legacy.backgroundConversations)
            assertFalse("Other preferences survive legacy migration", legacy.streaming)
            assertTrue("Other preferences survive legacy migration", legacy.naturalInterruption)
            assertEquals(syntheticOrigin, legacy.origin)
            assertEquals(syntheticSelection, legacy.selected)
            assertArrayEquals(credentialBlob, legacy.credential)
            assertEquals(secret, sandbox.cipher.decrypt(legacy.credential, innerAad))

            assertTrue("Explicit backgroundConversations=true write should succeed", sandbox.storage.write(enabledConfig))
            val onLoaded = sandbox.storage.load() as ConfigLoad.Loaded
            assertTrue("Explicit backgroundConversations=true should round-trip", onLoaded.config.backgroundConversations)
            assertFalse("Explicit streaming=false should survive", onLoaded.config.streaming)
            assertTrue("Explicit naturalInterruption=true should survive", onLoaded.config.naturalInterruption)
            assertFalse(
                "Encrypted settings must not expose the preference key",
                containsBytes(configFile(sandbox).readBytes(), "backgroundConversations".toByteArray(Charsets.UTF_8)),
            )

            val explicitOff = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1f,
                selected = syntheticSelection,
                credential = credentialBlob,
                streaming = true,
                naturalInterruption = false,
                backgroundConversations = false,
            )
            assertTrue("Explicit backgroundConversations=false write should succeed", sandbox.storage.write(explicitOff))
            val offLoaded = sandbox.storage.load() as ConfigLoad.Loaded
            assertFalse("Explicit backgroundConversations=false should round-trip", offLoaded.config.backgroundConversations)
            assertTrue("Other preferences stay independent", offLoaded.config.streaming)
            assertFalse("Other preferences stay independent", offLoaded.config.naturalInterruption)
            assertEquals(syntheticSelection, offLoaded.config.selected)
            assertArrayEquals(credentialBlob, offLoaded.config.credential)

            assertTrue(sandbox.storage.delete())
            assertTrue("Forget/reset should remove saved settings", sandbox.storage.load() is ConfigLoad.Missing)
            assertTrue("Forget/reset should remove the Keystore key", sandbox.cipher.deleteKey())
            assertNull(
                "Old encrypted credential must be unusable after reset",
                sandbox.cipher.decrypt(credentialBlob, innerAad),
            )
            assertFalse("Fresh/reset default stays off", DEFAULT_BACKGROUND_CONVERSATIONS)
        } finally {
            sandbox.cleanup()
        }
    }

    @Test
    fun automaticMicrophoneMuteAndCallSoundEffectsLegacyDefaultsOnRoundTripAndReset() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val innerAad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val credentialBlob = sandbox.cipher.encrypt(secret, innerAad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            fun config(mute: Boolean, effects: Boolean, streaming: Boolean = false) = StoredConfig(
                origin = syntheticOrigin, username = syntheticUsername, language = "en-US",
                rate = 1f, selected = syntheticSelection, credential = credentialBlob,
                streaming = streaming, naturalInterruption = !streaming,
                backgroundConversations = !streaming,
                automaticMicrophoneMute = mute, callSoundEffects = effects,
            )
            val legacyPlaintext = ConfigCodec.encode(config(mute = false, effects = false))
                .lines()
                .filterNot {
                    it.startsWith("automaticMicrophoneMute=") || it.startsWith("callSoundEffects=")
                }
                .joinToString("\n")
            assertFalse(legacyPlaintext.contains("automaticMicrophoneMute=") || legacyPlaintext.contains("callSoundEffects="))
            val encryptedLegacy = sandbox.cipher.encrypt(legacyPlaintext, SettingsEnvelope.aad())
                ?: throw AssertionError("Android Keystore encryption should succeed")
            assertTrue("Expected sandbox directory creation", sandbox.directory.mkdirs())
            configFile(sandbox).writeBytes(encryptedLegacy)

            val legacyLoaded = sandbox.storage.load()
            assertTrue("Expected a loaded legacy config, got $legacyLoaded", legacyLoaded is ConfigLoad.Loaded)
            val legacy = (legacyLoaded as ConfigLoad.Loaded).config
            assertTrue("Legacy missing keys must default on", legacy.automaticMicrophoneMute && legacy.callSoundEffects)
            assertFalse("Other preferences survive legacy migration", legacy.streaming)
            assertTrue(legacy.naturalInterruption && legacy.backgroundConversations)
            assertEquals(syntheticSelection, legacy.selected)
            assertArrayEquals(credentialBlob, legacy.credential)
            assertEquals(secret, sandbox.cipher.decrypt(legacy.credential, innerAad))

            assertTrue("Explicit preference write should succeed", sandbox.storage.write(
                config(mute = false, effects = true, streaming = true)
            ))
            val stored = (sandbox.storage.load() as ConfigLoad.Loaded).config
            assertFalse("Explicit automaticMicrophoneMute=false must round-trip", stored.automaticMicrophoneMute)
            assertTrue("Explicit callSoundEffects=true must round-trip", stored.callSoundEffects)
            assertTrue("Other preferences stay independent", stored.streaming)
            assertArrayEquals(credentialBlob, stored.credential)
            val raw = configFile(sandbox).readBytes()
            for (key in listOf("automaticMicrophoneMute", "callSoundEffects")) {
                assertFalse(
                    "Encrypted settings must not expose the preference key",
                    containsBytes(raw, key.toByteArray(Charsets.UTF_8)),
                )
            }

            assertTrue(sandbox.storage.delete())
            assertTrue("Forget/reset should remove saved settings", sandbox.storage.load() is ConfigLoad.Missing)
            assertTrue("Forget/reset should remove the Keystore key", sandbox.cipher.deleteKey())
            assertNull(
                "Old encrypted credential must be unusable after reset",
                sandbox.cipher.decrypt(credentialBlob, innerAad),
            )
            assertTrue("Fresh/reset default stays enabled", DEFAULT_AUTOMATIC_MICROPHONE_MUTE)
            assertTrue("Fresh/reset default stays enabled", DEFAULT_CALL_SOUND_EFFECTS)
        } finally {
            sandbox.cleanup()
        }
    }

    @Test
    fun keystoreCipherRejectsWrongBindingTamperingAndMissingKey() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val aad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val blob = sandbox.cipher.encrypt(secret, aad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            val secondBlob = sandbox.cipher.encrypt(secret, aad)
                ?: throw AssertionError("Second encryption should succeed")
            assertFalse("GCM must use a fresh random IV per write", blob.contentEquals(secondBlob))
            assertEquals(secret, sandbox.cipher.decrypt(blob, aad))
            assertEquals(secret, sandbox.cipher.decrypt(secondBlob, aad))

            assertNull(
                "A credential blob must not decrypt for another username",
                sandbox.cipher.decrypt(blob, CredentialBinding.aad(syntheticOrigin, "opencode-other"))
            )
            assertNull(
                "A credential blob must not decrypt for another origin",
                sandbox.cipher.decrypt(secondBlob, CredentialBinding.aad("https://other.invalid:8443", syntheticUsername))
            )
            assertNull(
                "A settings envelope must not decrypt with the credential AAD",
                sandbox.cipher.decrypt(blob, SettingsEnvelope.aad())
            )

            val tampered = blob.copyOf()
            tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
            assertNull("Tampered ciphertext/tag must fail authentication", sandbox.cipher.decrypt(tampered, aad))

            val truncated = blob.copyOf(blob.size - 1)
            assertNull("Truncated blob must fail authentication", sandbox.cipher.decrypt(truncated, aad))

            val wrongVersion = blob.copyOf().also { it[0] = (it[0].toInt() + 1).toByte() }
            assertNull("Unknown blob version must be rejected", sandbox.cipher.decrypt(wrongVersion, aad))
            assertNull("Empty blob must be rejected", sandbox.cipher.decrypt(ByteArray(0), aad))

            assertTrue("Key deletion should confirm alias removal", sandbox.cipher.deleteKey())
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse("Forget must delete the isolated Keystore alias", keyStore.containsAlias(sandbox.alias))
            assertNull(
                "Deleting the key must make the old credential unusable",
                sandbox.cipher.decrypt(blob, aad)
            )
        } finally {
            sandbox.cleanup()
        }
    }

    @Test
    fun corruptOrTamperedStorageFailsClosedAndForgetRemovesEverything() {
        val sandbox = sandbox()
        try {
            val secret = syntheticSecret()
            val innerAad = CredentialBinding.aad(syntheticOrigin, syntheticUsername)
            val credentialBlob = sandbox.cipher.encrypt(secret, innerAad)
                ?: throw AssertionError("Android Keystore encryption should succeed")
            val config = StoredConfig(
                origin = syntheticOrigin,
                username = syntheticUsername,
                language = "en-US",
                rate = 1f,
                selected = syntheticSelection,
                credential = credentialBlob,
            )
            assertTrue(sandbox.storage.write(config))
            val file = configFile(sandbox)
            val validBytes = file.readBytes()
            assertTrue(sandbox.storage.load() is ConfigLoad.Loaded)

            val tagTampered = validBytes.copyOf()
            tagTampered[tagTampered.lastIndex] = (tagTampered[tagTampered.lastIndex].toInt() xor 0x01).toByte()
            file.writeBytes(tagTampered)
            assertTrue("Tampered ciphertext/tag must fail closed", sandbox.storage.load() is ConfigLoad.Corrupt)

            val ivTampered = validBytes.copyOf()
            ivTampered[3] = (ivTampered[3].toInt() xor 0x01).toByte()
            file.writeBytes(ivTampered)
            assertTrue("Tampered IV must fail closed", sandbox.storage.load() is ConfigLoad.Corrupt)

            file.writeBytes(validBytes.copyOf(validBytes.size - 1))
            assertTrue("Truncated settings file must fail closed", sandbox.storage.load() is ConfigLoad.Corrupt)
            file.writeBytes(ByteArray(0))
            assertTrue("Empty settings file must fail closed", sandbox.storage.load() is ConfigLoad.Corrupt)
            file.writeText("format=1\norigin=$syntheticOrigin\ncredential=00\n", Charsets.UTF_8)
            assertTrue("Plaintext/garbage settings file must fail closed", sandbox.storage.load() is ConfigLoad.Corrupt)

            // A valid outer envelope can still carry a tampered inner credential slot;
            // authenticated decryption of the credential must fail, not fall back.
            val tamperedInner = credentialBlob.copyOf()
            tamperedInner[tamperedInner.lastIndex] = (tamperedInner[tamperedInner.lastIndex].toInt() xor 0x01).toByte()
            assertTrue(
                sandbox.storage.write(
                    StoredConfig(
                        origin = syntheticOrigin,
                        username = syntheticUsername,
                        language = "en-US",
                        rate = 1f,
                        selected = syntheticSelection,
                        credential = tamperedInner,
                    )
                )
            )
            val innerTamperedLoad = sandbox.storage.load()
            assertTrue(innerTamperedLoad is ConfigLoad.Loaded)
            assertNull(
                "Tampered inner credential must not decrypt",
                sandbox.cipher.decrypt(
                    (innerTamperedLoad as ConfigLoad.Loaded).config.credential,
                    innerAad
                )
            )

            assertTrue(sandbox.storage.write(config))
            assertTrue(sandbox.storage.load() is ConfigLoad.Loaded)

            // Forget: remove the stored file and the Keystore key.
            assertTrue(sandbox.storage.delete())
            assertTrue("Forget should confirm key removal", sandbox.cipher.deleteKey())
            assertTrue("Forget must report a missing config", sandbox.storage.load() is ConfigLoad.Missing)
            assertFalse(file.exists())
            assertFalse(File(sandbox.directory, AppConfigStorage.TEMP_FILE_NAME).exists())
            assertTrue(
                "Forget must leave no config files behind",
                sandbox.directory.walkTopDown().none { it.isFile }
            )
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse(keyStore.containsAlias(sandbox.alias))
            assertNull(sandbox.cipher.decrypt(credentialBlob, innerAad))
        } finally {
            sandbox.cleanup()
        }
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > haystack.size) return false
        outer@ for (start in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }
}
