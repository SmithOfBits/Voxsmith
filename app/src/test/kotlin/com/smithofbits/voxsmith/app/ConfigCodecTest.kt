package com.smithofbits.voxsmith.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigCodecTest {
    private fun sampleBlob(): ByteArray =
        CredentialBlob.encode(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12),
            ByteArray(24) { (it + 30).toByte() }
        )!!

    private fun sampleSelection() = StoredSelection(
        id = "ses_selected",
        title = "Synthetic session title",
        directory = "/synthetic/project dir",
        projectId = "project-secret",
    )

    private fun sampleConfig(
        selected: StoredSelection? = sampleSelection(),
        streaming: Boolean = DEFAULT_STREAMING,
        naturalInterruption: Boolean = DEFAULT_NATURAL_INTERRUPTION,
        backgroundConversations: Boolean = DEFAULT_BACKGROUND_CONVERSATIONS,
        automaticMicrophoneMute: Boolean = DEFAULT_AUTOMATIC_MICROPHONE_MUTE,
        callSoundEffects: Boolean = DEFAULT_CALL_SOUND_EFFECTS,
    ) = StoredConfig(
        origin = "https://vox.example.test:8443",
        username = "opencode",
        language = "en-US",
        rate = 1.25f,
        selected = selected,
        credential = sampleBlob(),
        streaming = streaming,
        naturalInterruption = naturalInterruption,
        backgroundConversations = backgroundConversations,
        automaticMicrophoneMute = automaticMicrophoneMute,
        callSoundEffects = callSoundEffects,
    )

    @Test
    fun configRoundTripsAndKeepsCredentialOpaque() {
        val original = sampleConfig()
        val decoded = ConfigCodec.decode(ConfigCodec.encode(original))
        assertNotNull(decoded)
        assertEquals(original.origin, decoded!!.origin)
        assertEquals(original.username, decoded.username)
        assertEquals(original.language, decoded.language)
        assertEquals(original.rate, decoded.rate, 0f)
        assertTrue("Fresh config default streaming should be on", decoded.streaming)
        assertFalse("Fresh config default natural interruption should be off", decoded.naturalInterruption)
        assertFalse("Fresh config default background conversations should be off", decoded.backgroundConversations)
        assertTrue("Fresh config default automatic microphone mute should be on", decoded.automaticMicrophoneMute)
        assertTrue("Fresh config default call sound effects should be on", decoded.callSoundEffects)
        assertEquals(original.backgroundConversations, decoded.backgroundConversations)
        assertEquals(original.selected, decoded.selected)
        assertEquals("ses_selected", decoded.selected?.id)
        assertEquals("Synthetic session title", decoded.selected?.title)
        assertEquals("/synthetic/project dir", decoded.selected?.directory)
        assertEquals("project-secret", decoded.selected?.projectId)
        assertArrayEquals(original.credential, decoded.credential)
        assertEquals(sampleSelection(), decoded.selected?.toSession()?.toStoredSelection())
    }

    @Test
    fun configRoundTripsWithoutSelection() {
        val decoded = ConfigCodec.decode(ConfigCodec.encode(sampleConfig(selected = null)))
        assertNotNull(decoded)
        assertNull(decoded!!.selected)
    }

    private fun assertUnchangedFields(decoded: StoredConfig) {
        val baseline = sampleConfig()
        assertEquals(baseline.origin, decoded.origin)
        assertEquals(baseline.username, decoded.username)
        assertEquals(baseline.language, decoded.language)
        assertEquals(baseline.rate, decoded.rate, 0f)
        assertEquals(baseline.selected, decoded.selected)
        assertArrayEquals(baseline.credential, decoded.credential)
    }

    @Test
    fun streamingSettingRoundTripsExplicitOnAndOff() {
        val offDecoded = ConfigCodec.decode(ConfigCodec.encode(sampleConfig(streaming = false)))
        val onDecoded = ConfigCodec.decode(ConfigCodec.encode(sampleConfig(streaming = true)))
        assertNotNull(offDecoded)
        assertNotNull(onDecoded)
        assertFalse(offDecoded!!.streaming)
        assertTrue(onDecoded!!.streaming)
        assertUnchangedFields(offDecoded)
        assertUnchangedFields(onDecoded)
    }

    @Test
    fun legacyConfigMissingStreamingKeyDefaultsOn() {
        val encoded = ConfigCodec.encode(sampleConfig(streaming = false))
        val legacy = encoded.lines().filterNot { it.startsWith("streaming=") }.joinToString("\n")
        assertFalse(legacy.contains("streaming="))
        val decoded = ConfigCodec.decode(legacy)
        assertNotNull(decoded)
        assertTrue("Legacy missing key must default on", decoded!!.streaming)
        assertEquals(DEFAULT_STREAMING, decoded.streaming)
        assertUnchangedFields(decoded)
    }

    @Test
    fun invalidStreamingValueFailsClosed() {
        val valid = ConfigCodec.encode(sampleConfig())
        assertNull(ConfigCodec.decode(replaceProperty(valid, "streaming", "yes")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "streaming", "")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "streaming", "TRUE")))
    }

    @Test
    fun naturalInterruptionSettingRoundTripsExplicitOnAndOff() {
        val offDecoded = ConfigCodec.decode(ConfigCodec.encode(sampleConfig(naturalInterruption = false)))
        val onDecoded = ConfigCodec.decode(ConfigCodec.encode(sampleConfig(naturalInterruption = true)))
        assertNotNull(offDecoded)
        assertNotNull(onDecoded)
        assertFalse("Explicit naturalInterruption=false should round-trip", offDecoded!!.naturalInterruption)
        assertTrue("Explicit naturalInterruption=true should round-trip", onDecoded!!.naturalInterruption)
        assertUnchangedFields(offDecoded)
        assertUnchangedFields(onDecoded)
    }

    @Test
    fun legacyConfigMissingNaturalInterruptionKeyDefaultsOff() {
        val encoded = ConfigCodec.encode(sampleConfig(streaming = false, naturalInterruption = true))
        val legacy = encoded.lines().filterNot { it.startsWith("naturalInterruption=") }.joinToString("\n")
        assertFalse(legacy.contains("naturalInterruption="))
        val decoded = ConfigCodec.decode(legacy)
        assertNotNull(decoded)
        assertFalse("Legacy missing key must default off", decoded!!.naturalInterruption)
        assertEquals(DEFAULT_NATURAL_INTERRUPTION, decoded.naturalInterruption)
        assertFalse("Other preferences must survive legacy migration", decoded.streaming)
        assertUnchangedFields(decoded)
    }

    @Test
    fun invalidNaturalInterruptionValueFailsClosed() {
        val valid = ConfigCodec.encode(sampleConfig(naturalInterruption = true))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "naturalInterruption", "yes")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "naturalInterruption", "")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "naturalInterruption", "TRUE")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "naturalInterruption", "1")))
    }

    @Test
    fun naturalInterruptionKeepsConfigFormatAndEnvelopeVersionUnchanged() {
        val encoded = ConfigCodec.encode(sampleConfig(naturalInterruption = true))
        assertTrue(encoded.lines().any { it.trim() == "format=2" })
        assertTrue(SettingsEnvelope.aad().contentEquals("voxsmith:settings:v1".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun backgroundConversationsRoundTripsExplicitOnAndOffAndRemainsIndependent() {
        val combinations = listOf(
            Triple(false, false, false),
            Triple(false, true, false),
            Triple(true, false, true),
            Triple(true, true, false),
            Triple(false, true, true),
        )
        for ((streaming, natural, background) in combinations) {
            val original = sampleConfig(
                streaming = streaming,
                naturalInterruption = natural,
                backgroundConversations = background,
            )
            val decoded = ConfigCodec.decode(ConfigCodec.encode(original))
            assertNotNull(decoded)
            assertEquals("streaming must stay independent", streaming, decoded!!.streaming)
            assertEquals("natural interruption must stay independent", natural, decoded.naturalInterruption)
            assertEquals("background conversations must round-trip", background, decoded.backgroundConversations)
            assertUnchangedFields(decoded)
        }
        val explicitOff = ConfigCodec.decode(
            ConfigCodec.encode(
                sampleConfig(streaming = true, naturalInterruption = true, backgroundConversations = false)
            )
        )
        assertNotNull(explicitOff)
        assertFalse("Explicit backgroundConversations=false must round-trip", explicitOff!!.backgroundConversations)
        assertTrue("Other preferences must survive explicit off", explicitOff.streaming)
        assertTrue("Other preferences must survive explicit off", explicitOff.naturalInterruption)
    }

    @Test
    fun legacyConfigMissingBackgroundConversationsKeyDefaultsOff() {
        val encoded = ConfigCodec.encode(
            sampleConfig(
                streaming = false,
                naturalInterruption = true,
                backgroundConversations = true,
            )
        )
        val legacy = encoded.lines()
            .filterNot { it.startsWith("backgroundConversations=") }
            .joinToString("\n")
        assertFalse(legacy.contains("backgroundConversations="))
        val decoded = ConfigCodec.decode(legacy)
        assertNotNull(decoded)
        assertFalse("Legacy missing key must default off", decoded!!.backgroundConversations)
        assertEquals(DEFAULT_BACKGROUND_CONVERSATIONS, decoded.backgroundConversations)
        assertFalse("Other preferences must survive legacy migration", decoded.streaming)
        assertTrue("Other preferences must survive legacy migration", decoded.naturalInterruption)
        assertUnchangedFields(decoded)
    }

    @Test
    fun invalidBackgroundConversationsValueFailsClosed() {
        val valid = ConfigCodec.encode(sampleConfig(backgroundConversations = true))
        listOf("yes", "", "TRUE", "FALSE", "1", "0").forEach { value ->
            assertNull(
                "Malformed backgroundConversations=$value must fail closed",
                ConfigCodec.decode(replaceProperty(valid, "backgroundConversations", value)),
            )
        }
    }

    @Test
    fun backgroundConversationsKeepsConfigFormatAndEnvelopeVersionUnchanged() {
        val encoded = ConfigCodec.encode(
            sampleConfig(backgroundConversations = true, naturalInterruption = true, streaming = false)
        )
        assertTrue(encoded.lines().any { it.trim() == "format=2" })
        assertTrue(encoded.lines().any { it.startsWith("backgroundConversations=true") })
        assertTrue(SettingsEnvelope.aad().contentEquals("voxsmith:settings:v1".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun automaticMicrophoneMuteAndCallSoundEffectsRoundTripIndependently() {
        val combinations = listOf(
            false to false,
            false to true,
            true to false,
            true to true,
        )
        for ((mute, effects) in combinations) {
            val original = sampleConfig(
                streaming = false,
                naturalInterruption = true,
                backgroundConversations = true,
                automaticMicrophoneMute = mute,
                callSoundEffects = effects,
            )
            val decoded = ConfigCodec.decode(ConfigCodec.encode(original))
            assertNotNull(decoded)
            assertEquals("automatic microphone mute must round-trip", mute, decoded!!.automaticMicrophoneMute)
            assertEquals("call sound effects must round-trip", effects, decoded.callSoundEffects)
            assertFalse("New preferences must not disturb streaming", decoded.streaming)
            assertTrue("New preferences must not disturb natural interruption", decoded.naturalInterruption)
            assertTrue("New preferences must not disturb background conversations", decoded.backgroundConversations)
            assertUnchangedFields(decoded)
        }
        val encoded = ConfigCodec.encode(
            sampleConfig(automaticMicrophoneMute = false, callSoundEffects = false)
        )
        assertTrue(encoded.lines().any { it.trim() == "format=2" })
        assertTrue(encoded.lines().any { it.startsWith("automaticMicrophoneMute=false") })
        assertTrue(encoded.lines().any { it.startsWith("callSoundEffects=false") })
        assertTrue(SettingsEnvelope.aad().contentEquals("voxsmith:settings:v1".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun legacyConfigMissingAutomaticMicrophoneMuteAndCallSoundEffectsDefaultsOn() {
        val encoded = ConfigCodec.encode(
            sampleConfig(
                streaming = false,
                naturalInterruption = true,
                backgroundConversations = true,
                automaticMicrophoneMute = false,
                callSoundEffects = false,
            )
        )
        val legacy = encoded.lines()
            .filterNot {
                it.startsWith("automaticMicrophoneMute=") || it.startsWith("callSoundEffects=")
            }
            .joinToString("\n")
        assertFalse(legacy.contains("automaticMicrophoneMute="))
        assertFalse(legacy.contains("callSoundEffects="))
        val decoded = ConfigCodec.decode(legacy)
        assertNotNull(decoded)
        assertTrue("Legacy missing key must default on", decoded!!.automaticMicrophoneMute)
        assertEquals(DEFAULT_AUTOMATIC_MICROPHONE_MUTE, decoded.automaticMicrophoneMute)
        assertTrue("Legacy missing key must default on", decoded.callSoundEffects)
        assertEquals(DEFAULT_CALL_SOUND_EFFECTS, decoded.callSoundEffects)
        assertFalse("Other preferences must survive legacy migration", decoded.streaming)
        assertTrue(decoded.naturalInterruption)
        assertTrue(decoded.backgroundConversations)
        assertUnchangedFields(decoded)

        val muteMissingOnly = encoded.lines()
            .filterNot { it.startsWith("automaticMicrophoneMute=") }
            .joinToString("\n")
        val muteDecoded = ConfigCodec.decode(muteMissingOnly)
        assertNotNull(muteDecoded)
        assertTrue("Only the missing key must default on", muteDecoded!!.automaticMicrophoneMute)
        assertFalse("Explicit other preference must survive", muteDecoded.callSoundEffects)

        val effectsMissingOnly = encoded.lines()
            .filterNot { it.startsWith("callSoundEffects=") }
            .joinToString("\n")
        val effectsDecoded = ConfigCodec.decode(effectsMissingOnly)
        assertNotNull(effectsDecoded)
        assertFalse("Explicit other preference must survive", effectsDecoded!!.automaticMicrophoneMute)
        assertTrue("Only the missing key must default on", effectsDecoded.callSoundEffects)
    }

    @Test
    fun invalidAutomaticMicrophoneMuteAndCallSoundEffectsValuesFailClosed() {
        val valid = ConfigCodec.encode(
            sampleConfig(automaticMicrophoneMute = false, callSoundEffects = false)
        )
        listOf("yes", "", "TRUE", "FALSE", "1", "0").forEach { value ->
            assertNull(
                "Malformed automaticMicrophoneMute=$value must fail closed",
                ConfigCodec.decode(replaceProperty(valid, "automaticMicrophoneMute", value)),
            )
            assertNull(
                "Malformed callSoundEffects=$value must fail closed",
                ConfigCodec.decode(replaceProperty(valid, "callSoundEffects", value)),
            )
        }
    }

    @Test
    fun persistedToStringDoesNotExposeConfigurationOrCredential() {
        val config = sampleConfig(automaticMicrophoneMute = false, callSoundEffects = false)
        val hex = Hex.encode(config.credential)
        val rendered = config.toString() + config.selected.toString()
        assertFalse(rendered.contains("vox.example.test"))
        assertFalse(rendered.contains("opencode"))
        assertFalse(rendered.contains(hex))
        assertFalse(rendered.contains("1.25"))
        assertFalse(rendered.contains("en-US"))
        assertFalse(rendered.contains("ses_selected"))
        assertFalse(rendered.contains("Synthetic session title"))
        assertFalse(rendered.contains("/synthetic/project dir"))
        assertFalse(rendered.contains("project-secret"))
        assertFalse(rendered.contains("automaticMicrophoneMute"))
        assertFalse(rendered.contains("callSoundEffects"))
    }

    @Test
    fun selectionMetadataRoundTripsThroughSessionMapping() {
        val selection = sampleSelection()
        val session = selection.toSession()
        assertEquals("ses_selected", session.id)
        assertEquals("Synthetic session title", session.title)
        assertEquals("/synthetic/project dir", session.directory)
        assertEquals("project-secret", session.projectId)
        assertEquals(selection, session.toStoredSelection())
    }

    private fun replaceProperty(text: String, key: String, value: String): String =
        text.lines().joinToString("\n") { line ->
            if (line.startsWith("$key=") || line.startsWith("$key:")) "$key=$value" else line
        }

    @Test
    fun malformedOrTamperedConfigFailsClosed() {
        val valid = ConfigCodec.encode(sampleConfig())
        assertNull(ConfigCodec.decode(""))
        assertNull(ConfigCodec.decode("not a properties file \u0000"))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "format", "3")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "origin", "http://vox.example.test:8443")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "origin", "https://vox.example.test:8443/path")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "origin", "https://user@vox.example.test:8443")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "username", "bad:user")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "credential", "zz")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "language", "")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "language", "en")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "language", "fr-FR")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "selected.id", "bad\u0000id")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "selected.id", "")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "selected.projectId", "")))
        assertNull(ConfigCodec.decode(replaceProperty(valid, "selected.directory", "")))
        // Partial selected metadata is corrupt rather than silently dropping the selection.
        val lines = valid.lines()
        assertNull(ConfigCodec.decode(lines.filterNot { it.startsWith("selected.title=") }.joinToString("\n")))
        assertNull(ConfigCodec.decode(lines.filterNot { it.startsWith("selected.id=") }.joinToString("\n")))
    }

    @Test
    fun invalidRateFailsClosed() {
        val low = StoredConfig("https://vox.example.test", "opencode", "en-US", 0.1f, null, sampleBlob())
        val high = StoredConfig("https://vox.example.test", "opencode", "en-US", 4f, null, sampleBlob())
        assertNull(ConfigCodec.decode(ConfigCodec.encode(low)))
        assertNull(ConfigCodec.decode(ConfigCodec.encode(high)))
        val tampered = replaceProperty(ConfigCodec.encode(sampleConfig()), "rate", "not-a-number")
        assertNull(ConfigCodec.decode(tampered))
    }

    @Test
    fun credentialBlobFramingRejectsInvalidLayouts() {
        val iv = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(32) { (it * 3).toByte() }
        val blob = CredentialBlob.encode(iv, ciphertext)
        assertNotNull(blob)
        val decoded = CredentialBlob.decode(blob!!)
        assertNotNull(decoded)
        assertArrayEquals(iv, decoded!!.iv)
        assertArrayEquals(ciphertext, decoded.ciphertext)
        assertFalse(decoded.toString().contains("1"))
        assertNull(CredentialBlob.decode(byteArrayOf()))
        assertNull(CredentialBlob.decode(byteArrayOf(1, 12, 0, 0)))
        assertNull(CredentialBlob.decode(blob.copyOf(3)))
        val wrongVersion = blob.copyOf().also { it[0] = 2 }
        assertNull(CredentialBlob.decode(wrongVersion))
        val truncated = blob.copyOf(blob.size - 1)
        assertNotNull(CredentialBlob.decode(truncated))
        assertNull(CredentialBlob.encode(byteArrayOf(), ciphertext))
        assertNull(CredentialBlob.encode(iv, byteArrayOf()))
    }

    @Test
    fun hexRoundTripsAndRejectsInvalidInput() {
        val bytes = byteArrayOf(0, 1, 15, 16, 127, -1)
        assertEquals("00010f107fff", Hex.encode(bytes))
        assertArrayEquals(bytes, Hex.decode("00010F107FFF"))
        assertNull(Hex.decode("abc"))
        assertNull(Hex.decode("zz"))
        assertArrayEquals(byteArrayOf(), Hex.decode(""))
    }

    @Test
    fun credentialAadBindsExactOriginAndUsername() {
        assertTrue(CredentialBinding.aad("https://a.test", "opencode").contentEquals(
            CredentialBinding.aad("https://a.test", "opencode")
        ))
        assertFalse(CredentialBinding.aad("https://a.test", "opencode").contentEquals(
            CredentialBinding.aad("https://b.test", "opencode")
        ))
        assertFalse(CredentialBinding.aad("https://a.test", "opencode").contentEquals(
            CredentialBinding.aad("https://a.test", "other")
        ))
        assertFalse(SettingsEnvelope.aad().contentEquals(
            CredentialBinding.aad("https://a.test", "opencode")
        ))
    }
}
