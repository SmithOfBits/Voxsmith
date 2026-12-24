package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.core.VoiceFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRulesTest {
    @Test
    fun acceptsOnlyExplicitHttpsOrigins() {
        assertNull(ConnectionRules.originError("https://vox.example.test"))
        assertNull(ConnectionRules.originError("https://vox.example.test:8443"))
        assertNull(ConnectionRules.originError("https://vox.example.test/"))
        assertNull(ConnectionRules.originError("  https://vox.example.test  "))

        assertNotNull(ConnectionRules.originError(""))
        assertNotNull(ConnectionRules.originError("vox.example.test"))
        assertNotNull(ConnectionRules.originError("http://vox.example.test"))
        assertNotNull(ConnectionRules.originError("https://"))
        assertNotNull(ConnectionRules.originError("https://user:pass@vox.example.test"))
        assertNotNull(ConnectionRules.originError("https://vox.example.test/path"))
        assertNotNull(ConnectionRules.originError("https://vox.example.test/?q=1"))
        assertNotNull(ConnectionRules.originError("https://vox.example.test/#frag"))
        assertNotNull(ConnectionRules.originError("https://vox.example.test/a b"))
        assertNotNull(ConnectionRules.originError("https://vox.example.test:99999"))
    }

    @Test
    fun pairAlwaysUsesOpencodeUsername() {
        val paired = ConnectionRules.parse(" https://vox.example.test ", "someone", pair = true)
        assertTrue(paired is ConnectionRequest.Valid)
        paired as ConnectionRequest.Valid
        assertEquals("https://vox.example.test", paired.origin)
        assertEquals("opencode", paired.username)
        assertTrue(paired.pair)

        val password = ConnectionRules.parse("https://vox.example.test", "  alice  ", pair = false)
        assertTrue(password is ConnectionRequest.Valid)
        password as ConnectionRequest.Valid
        assertEquals("alice", password.username)
        assertFalse(password.pair)
    }

    @Test
    fun rejectsInvalidOriginOrUsernameOrSecret() {
        assertTrue(ConnectionRules.parse("http://vox.example.test", "opencode", false) is ConnectionRequest.Invalid)
        assertTrue(ConnectionRules.parse("https://vox.example.test", "   ", false) is ConnectionRequest.Invalid)
        assertTrue(ConnectionRules.parse("https://vox.example.test", "bad\nuser", false) is ConnectionRequest.Invalid)
        assertTrue(ConnectionRules.parse("https://vox.example.test", "bad:user", false) is ConnectionRequest.Invalid)
        assertNotNull(ConnectionRules.secretError("bad\nsecret", false))
        assertNotNull(ConnectionRules.secretError("bad\u0000", false))
        assertNull(ConnectionRules.secretError("", false))
        assertNull(ConnectionRules.secretError("pass word", false))
        assertNull(ConnectionRules.secretError("code-123", true))
    }

    @Test
    fun storedSecretReusesOnlyForExactOriginAndUsernameAndNotForPairing() {
        val origin = "https://vox.example.test"
        assertTrue(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", true, origin, "opencode", secretBlank = true, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", true, origin, "opencode", secretBlank = true, pair = true
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", true, origin, "alice", secretBlank = true, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", true, "https://other.example.test", "opencode", secretBlank = true, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", true, "$origin/", "opencode", secretBlank = true, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                "HTTPS://VOX.EXAMPLE.TEST", "opencode", true, origin, "opencode", secretBlank = true, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", true, origin, "opencode", secretBlank = false, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                origin, "opencode", false, origin, "opencode", secretBlank = true, pair = false
            )
        )
        assertFalse(
            ConnectionRules.canReuseStoredSecret(
                null, null, false, origin, "opencode", secretBlank = true, pair = false
            )
        )
    }

    @Test
    fun targetEqualityIsExact() {
        assertTrue(ConnectionRules.isSameTarget("https://a.test", "opencode", "https://a.test", "opencode"))
        assertFalse(ConnectionRules.isSameTarget("https://a.test", "opencode", "https://a.test/", "opencode"))
        assertFalse(ConnectionRules.isSameTarget("https://a.test", "opencode", "https://a.test", "alice"))
        assertFalse(ConnectionRules.isSameTarget(null, null, "https://a.test", "opencode"))
    }

    @Test
    fun speechRulesRejectInvalidLanguageAndRate() {
        assertNull(SpeechRules.languageError("en-US"))
        assertNull(SpeechRules.languageError("en-GB"))
        assertNull(SpeechRules.languageError(" el-GR "))
        assertEquals("el-GR", SpeechRules.normalizeLanguage(" el-GR "))
        assertNotNull(SpeechRules.languageError(""))
        assertNotNull(SpeechRules.languageError("en"))
        assertNotNull(SpeechRules.languageError("el"))
        assertNotNull(SpeechRules.languageError("en-us"))
        assertNotNull(SpeechRules.languageError("fr-FR"))
        assertNotNull(SpeechRules.languageError("en-US extra"))

        assertNull(SpeechRules.rateError(0.5f))
        assertNull(SpeechRules.rateError(1f))
        assertNull(SpeechRules.rateError(2f))
        assertNotNull(SpeechRules.rateError(0.49f))
        assertNotNull(SpeechRules.rateError(2.01f))
        assertNotNull(SpeechRules.rateError(Float.NaN))
        assertNotNull(SpeechRules.rateError(Float.POSITIVE_INFINITY))
    }

    @Test
    fun safeErrorsExposeOnlyVoiceFailureMessages() {
        assertEquals("Server unavailable.", safeErrorMessage(VoiceFailure("Server unavailable."), "Fallback"))
        assertEquals("Fallback", safeErrorMessage(IllegalStateException("password=hunter2"), "Fallback"))
        assertEquals("Fallback", safeErrorMessage(VoiceFailure(""), "Fallback"))
        assertEquals("Fallback", safeErrorMessage(RuntimeException("secret-token"), "Fallback"))
        assertFalse(safeErrorMessage(RuntimeException("secret-token"), "Fallback").contains("secret-token"))
    }
}
