package com.smithofbits.voxsmith.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePolicyTest {
    @Test
    fun supportedLanguageNormalizesAndRejectsUnsupported() {
        assertEquals("en-US", VoicePolicy.supportedLanguage("en-us"))
        assertEquals("en-GB", VoicePolicy.supportedLanguage("en_gb"))
        assertEquals("el-GR", VoicePolicy.supportedLanguage("EL-gr"))
        assertEquals("en", VoicePolicy.supportedLanguage("en"))
        assertEquals("el", VoicePolicy.supportedLanguage("el"))
        assertNull(VoicePolicy.supportedLanguage("fr-FR"))
        assertNull(VoicePolicy.supportedLanguage(""))
        assertNull(VoicePolicy.supportedLanguage("not a locale"))
    }

    @Test
    fun installedLocaleRequiresExactRegionOrLanguageOnlyEntry() {
        assertTrue(VoicePolicy.installedSupportsLocale(listOf("en-US"), "en-US"))
        assertTrue(VoicePolicy.installedSupportsLocale(listOf("EN_us"), "en-US"))
        assertFalse(VoicePolicy.installedSupportsLocale(listOf("en-US"), "en-GB"))
        assertTrue(VoicePolicy.installedSupportsLocale(listOf("en"), "en-US"))
        assertTrue(VoicePolicy.installedSupportsLocale(listOf("en"), "en-GB"))
        assertTrue(VoicePolicy.installedSupportsLocale(listOf("el-GR"), "el"))
        assertTrue(VoicePolicy.installedSupportsLocale(listOf("el"), "el-GR"))
        assertFalse(VoicePolicy.installedSupportsLocale(listOf("en-US"), "el-GR"))
        assertFalse(VoicePolicy.installedSupportsLocale(emptyList(), "en-US"))
    }

    @Test
    fun voiceLocaleMatchHonorsRequestedRegionAndLanguageOnlyVoices() {
        assertTrue(VoicePolicy.voiceMatchesLanguage("en", "US", "en-US"))
        assertTrue(VoicePolicy.voiceMatchesLanguage("EN", "us", "en-US"))
        assertTrue(VoicePolicy.voiceMatchesLanguage("en", "", "en-US"))
        assertTrue(VoicePolicy.voiceMatchesLanguage("en", "GB", "en"))
        assertFalse(VoicePolicy.voiceMatchesLanguage("en", "GB", "en-US"))
        assertFalse(VoicePolicy.voiceMatchesLanguage("el", "GR", "en-US"))
        assertFalse(VoicePolicy.voiceMatchesLanguage("fr", "FR", "en-US"))
    }

    @Test
    fun rateValidationFailsClosed() {
        assertTrue(VoicePolicy.isSupportedRate(0.5f))
        assertTrue(VoicePolicy.isSupportedRate(1.0f))
        assertTrue(VoicePolicy.isSupportedRate(2.0f))
        assertFalse(VoicePolicy.isSupportedRate(0.49f))
        assertFalse(VoicePolicy.isSupportedRate(2.01f))
        assertFalse(VoicePolicy.isSupportedRate(Float.NaN))
        assertFalse(VoicePolicy.isSupportedRate(Float.POSITIVE_INFINITY))
    }

    @Test
    fun speakTimeoutIsPositiveAndBounded() {
        assertTrue(VoicePolicy.speakTimeoutMs(-5) > 0)
        assertTrue(VoicePolicy.speakTimeoutMs(10) >= VoicePolicy.speakTimeoutMs(1))
        assertEquals(
            VoicePolicy.SPEAK_TIMEOUT_MAX_MS,
            VoicePolicy.speakTimeoutMs(Int.MAX_VALUE)
        )
    }
}
