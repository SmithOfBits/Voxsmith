package com.smithofbits.voxsmith.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppConfigStorageTest {
    /** Minimal reversible test cipher; production uses AndroidKeystoreCipher. */
    private class TestCipher : SecretCipher {
        private val mask = 0x5A

        override fun encrypt(plaintext: String, aad: ByteArray): ByteArray {
            require(aad.size <= 255)
            val data = plaintext.toByteArray(Charsets.UTF_8)
            val out = ByteArray(2 + aad.size + data.size)
            out[0] = 0x7B.toByte()
            out[1] = aad.size.toByte()
            System.arraycopy(aad, 0, out, 2, aad.size)
            for (index in data.indices) {
                out[2 + aad.size + index] = (data[index].toInt() xor mask).toByte()
            }
            return out
        }

        override fun decrypt(blob: ByteArray, aad: ByteArray): String? {
            if (blob.size < 2 || (blob[0].toInt() and 0xFF) != 0x7B) return null
            val aadLength = blob[1].toInt() and 0xFF
            if (aadLength != aad.size || blob.size < 2 + aadLength) return null
            for (index in aad.indices) {
                if (blob[2 + index] != aad[index]) return null
            }
            val dataSize = blob.size - 2 - aadLength
            val out = ByteArray(dataSize)
            for (index in out.indices) {
                out[index] = (blob[2 + aadLength + index].toInt() xor mask).toByte()
            }
            return String(out, Charsets.UTF_8)
        }

        override fun deleteKey(): Boolean = true
    }

    private fun sampleBlob(seed: Int): ByteArray =
        CredentialBlob.encode(
            ByteArray(12) { (it + seed).toByte() },
            ByteArray(24) { (it + seed * 2).toByte() }
        )!!

    @Test
    fun storageEncryptsSettingsAndReportsMissingCorruptAndRoundTrips() {
        val directory = Files.createTempDirectory("voxsmith-storage-test").toFile()
        try {
            val storage = AppConfigStorage(directory, TestCipher())
            assertTrue(storage.load() is ConfigLoad.Missing)

            val firstSelection = StoredSelection(
                id = "session-1",
                title = "Synthetic session",
                directory = "/synthetic/project",
                projectId = "project-1",
            )
            val first = StoredConfig(
                origin = "https://synthetic.invalid",
                username = "opencode",
                language = "en-US",
                rate = 1f,
                selected = firstSelection,
                credential = sampleBlob(1),
                streaming = false,
                naturalInterruption = false,
                backgroundConversations = false,
                automaticMicrophoneMute = false,
                callSoundEffects = false,
            )
            assertTrue(storage.write(first))
            val file = File(directory, AppConfigStorage.FILE_NAME)
            assertTrue(file.exists())
            assertFalse(File(directory, AppConfigStorage.TEMP_FILE_NAME).exists())
            val raw = file.readBytes()
            val rawText = String(raw, Charsets.ISO_8859_1)
            assertFalse(rawText.contains("synthetic.invalid"))
            assertFalse(rawText.contains("opencode"))
            assertFalse(rawText.contains("session-1"))
            assertFalse(rawText.contains("Synthetic session"))
            assertFalse(rawText.contains("/synthetic/project"))
            assertFalse(rawText.contains("en-US"))
            assertFalse(rawText.contains("credential="))
            assertFalse(rawText.contains("naturalInterruption"))
            assertFalse(rawText.contains("backgroundConversations"))
            assertFalse(rawText.contains("automaticMicrophoneMute"))
            assertFalse(rawText.contains("callSoundEffects"))

            val loaded = storage.load()
            assertTrue(loaded is ConfigLoad.Loaded)
            val stored = (loaded as ConfigLoad.Loaded).config
            assertEquals(first.origin, stored.origin)
            assertEquals(first.username, stored.username)
            assertEquals(first.language, stored.language)
            assertEquals(first.rate, stored.rate, 0f)
            assertFalse("Explicit streaming=false should persist", stored.streaming)
            assertFalse("Explicit naturalInterruption=false should persist", stored.naturalInterruption)
            assertFalse("Explicit backgroundConversations=false should persist", stored.backgroundConversations)
            assertFalse("Explicit automaticMicrophoneMute=false should persist", stored.automaticMicrophoneMute)
            assertFalse("Explicit callSoundEffects=false should persist", stored.callSoundEffects)
            assertEquals(firstSelection, stored.selected)
            assertTrue(first.credential.contentEquals(stored.credential))

            val second = StoredConfig(
                origin = "https://other.invalid",
                username = "alice",
                language = "el-GR",
                rate = 2f,
                selected = null,
                credential = sampleBlob(2),
                streaming = true,
                naturalInterruption = true,
                backgroundConversations = true,
                automaticMicrophoneMute = true,
                callSoundEffects = true,
            )
            assertTrue("Overwriting an existing config should succeed", storage.write(second))
            val secondLoaded = storage.load() as ConfigLoad.Loaded
            assertEquals(second.origin, secondLoaded.config.origin)
            assertEquals(second.username, secondLoaded.config.username)
            assertEquals("el-GR", secondLoaded.config.language)
            assertTrue("Explicit streaming=true should persist", secondLoaded.config.streaming)
            assertTrue("Explicit naturalInterruption=true should persist", secondLoaded.config.naturalInterruption)
            assertTrue("Explicit backgroundConversations=true should persist", secondLoaded.config.backgroundConversations)
            assertTrue("Explicit automaticMicrophoneMute=true should persist", secondLoaded.config.automaticMicrophoneMute)
            assertTrue("Explicit callSoundEffects=true should persist", secondLoaded.config.callSoundEffects)
            assertNull(secondLoaded.config.selected)

            val tampered = raw.copyOf()
            tampered[0] = (tampered[0].toInt() xor 0x7F).toByte()
            file.writeBytes(tampered)
            assertTrue("Tampered envelope must fail closed", storage.load() is ConfigLoad.Corrupt)

            file.writeBytes(ByteArray(0))
            assertTrue("Empty file must fail closed", storage.load() is ConfigLoad.Corrupt)
            file.writeText("not a valid config", Charsets.UTF_8)
            assertTrue(storage.load() is ConfigLoad.Corrupt)

            assertTrue(storage.delete())
            assertTrue(storage.load() is ConfigLoad.Missing)
            assertFalse(file.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyMissingBackgroundConversationsDefaultsOffAndExplicitValuesPersist() {
        val directory = Files.createTempDirectory("voxsmith-storage-test").toFile()
        try {
            val cipher = TestCipher()
            val storage = AppConfigStorage(directory, cipher)
            val credential = sampleBlob(4)
            val original = StoredConfig(
                origin = "https://synthetic.invalid",
                username = "opencode",
                language = "en-US",
                rate = 1f,
                selected = null,
                credential = credential,
                streaming = false,
                naturalInterruption = true,
                backgroundConversations = true,
            )
            val legacy = ConfigCodec.encode(original)
                .lines()
                .filterNot { it.startsWith("backgroundConversations=") }
                .joinToString("\n")
            assertFalse(legacy.contains("backgroundConversations="))
            val encrypted = cipher.encrypt(legacy, SettingsEnvelope.aad())
            directory.mkdirs()
            val file = File(directory, AppConfigStorage.FILE_NAME)
            file.writeBytes(encrypted)
            val loaded = storage.load()
            assertTrue(loaded is ConfigLoad.Loaded)
            val legacyConfig = (loaded as ConfigLoad.Loaded).config
            assertFalse("Legacy missing key must default off", legacyConfig.backgroundConversations)
            assertEquals(DEFAULT_BACKGROUND_CONVERSATIONS, legacyConfig.backgroundConversations)
            assertFalse("Other preferences survive migration", legacyConfig.streaming)
            assertTrue("Other preferences survive migration", legacyConfig.naturalInterruption)
            assertTrue(original.credential.contentEquals(legacyConfig.credential))

            assertTrue(storage.write(original))
            val enabled = (storage.load() as ConfigLoad.Loaded).config
            assertTrue("Explicit backgroundConversations=true should persist", enabled.backgroundConversations)
            assertFalse("Other preferences stay independent", enabled.streaming)
            assertTrue("Other preferences stay independent", enabled.naturalInterruption)

            val explicitOff = StoredConfig(
                origin = original.origin,
                username = original.username,
                language = original.language,
                rate = original.rate,
                selected = original.selected,
                credential = credential,
                streaming = true,
                naturalInterruption = false,
                backgroundConversations = false,
            )
            assertTrue(storage.write(explicitOff))
            val disabled = (storage.load() as ConfigLoad.Loaded).config
            assertFalse("Explicit backgroundConversations=false should persist", disabled.backgroundConversations)
            assertTrue("Other preferences stay independent", disabled.streaming)
            assertFalse("Other preferences stay independent", disabled.naturalInterruption)

            assertTrue(storage.delete())
            assertTrue("Reset leaves no settings", storage.load() is ConfigLoad.Missing)
            assertFalse(DEFAULT_BACKGROUND_CONVERSATIONS)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storageRejectsWriteWhenTargetPathIsNotDirectory() {
        val directory = Files.createTempDirectory("voxsmith-storage-test").toFile()
        try {
            val blocked = File(directory, "not-a-directory")
            blocked.writeText("x", Charsets.UTF_8)
            assertTrue(blocked.exists())
            val storage = AppConfigStorage(blocked, TestCipher())
            val config = StoredConfig(
                origin = "https://synthetic.invalid",
                username = "opencode",
                language = "en-US",
                rate = 1f,
                selected = null,
                credential = sampleBlob(3),
            )
            assertFalse(storage.write(config))
        } finally {
            directory.deleteRecursively()
        }
    }
}
