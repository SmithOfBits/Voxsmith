package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateTest {
    @Test
    fun defaultsMatchUiContractAndHoldNoSecrets() {
        val state = AppState()
        assertEquals("", state.origin)
        assertEquals("opencode", state.username)
        assertEquals("en-US", state.language)
        assertEquals(1f, state.rate, 0f)
        assertTrue(DEFAULT_STREAMING)
        assertTrue("Fresh settings default streaming on", state.streaming)
        assertFalse(DEFAULT_NATURAL_INTERRUPTION)
        assertFalse("Fresh settings default natural interruption off", state.naturalInterruption)
        assertFalse(DEFAULT_BACKGROUND_CONVERSATIONS)
        assertFalse("Fresh settings default background conversations off", state.backgroundConversations)
        assertFalse(state.saved)
        assertNull(state.version)
        assertFalse(state.busy)
        assertNull(state.error)
        assertTrue(state.sessions.isEmpty())
        assertFalse(state.more)
        assertNull(state.selected)

        val rendered = state.toString()
        assertFalse(rendered.contains("opencode"))
        assertFalse(rendered.contains("en-US"))
    }

    @Test
    fun copyUpdatesOnlyRequestedFields() {
        val session = Session("id", "title", "dir", "project")
        val updated = AppState().copy(
            origin = "https://vox.example.test",
            streaming = false,
            naturalInterruption = true,
            backgroundConversations = true,
            saved = true,
            busy = true,
            version = "2.6.7",
            sessions = listOf(session),
            more = true,
            selected = session,
            error = "Something failed",
        )
        assertEquals("https://vox.example.test", updated.origin)
        assertEquals("opencode", updated.username)
        assertEquals("en-US", updated.language)
        assertEquals(1f, updated.rate, 0f)
        assertFalse(updated.streaming)
        assertTrue(updated.naturalInterruption)
        assertTrue(updated.backgroundConversations)
        assertTrue(updated.saved)
        assertTrue(updated.busy)
        assertEquals("2.6.7", updated.version)
        assertEquals(listOf(session), updated.sessions)
        assertTrue(updated.more)
        assertEquals(session, updated.selected)
        assertEquals("Something failed", updated.error)
    }

    @Test
    fun resetStateRestoresNaturalInterruptionOffDefault() {
        val enabled = AppState(streaming = false, naturalInterruption = true, saved = true)
        assertTrue(enabled.naturalInterruption)
        val reset = AppState()
        assertEquals(DEFAULT_NATURAL_INTERRUPTION, reset.naturalInterruption)
        assertFalse(reset.naturalInterruption)
        assertFalse(reset.saved)
    }

    @Test
    fun resetStateRestoresBackgroundConversationsOffDefault() {
        val enabled = AppState(
            streaming = false,
            naturalInterruption = true,
            backgroundConversations = true,
            saved = true,
        )
        assertTrue(enabled.backgroundConversations)
        val reset = AppState()
        assertEquals(DEFAULT_BACKGROUND_CONVERSATIONS, reset.backgroundConversations)
        assertFalse(reset.backgroundConversations)
        assertTrue("Reset restores streaming default on", reset.streaming)
        assertFalse(reset.saved)
    }

    @Test
    fun backgroundConversationsIsIndependentOfStreamingAndNaturalInterruption() {
        val state = AppState(
            streaming = false,
            naturalInterruption = true,
            backgroundConversations = true,
        )
        val onlyBackgroundOff = state.copy(backgroundConversations = false)
        assertFalse(onlyBackgroundOff.backgroundConversations)
        assertFalse("Turning background off must keep streaming", onlyBackgroundOff.streaming)
        assertTrue("Turning background off must keep natural interruption", onlyBackgroundOff.naturalInterruption)
        val onlyNaturalOff = state.copy(naturalInterruption = false)
        assertFalse(onlyNaturalOff.naturalInterruption)
        assertTrue("Turning natural interruption off must keep background", onlyNaturalOff.backgroundConversations)
        assertFalse("Turning natural interruption off must keep streaming", onlyNaturalOff.streaming)
    }

    @Test
    fun toStringRedactsConfidentialConfigurationSessionsAndErrors() {
        val session = Session(
            id = "session-id-secret",
            title = "session-title-secret",
            directory = "/home/user/private-project",
            projectId = "project-id-secret",
        )
        val state = AppState(
            origin = "https://private-origin.example.test",
            username = "private-account",
            language = "el-GR",
            rate = 1.75f,
            streaming = false,
            saved = true,
            version = "version-secret",
            busy = true,
            error = "error-detail-secret",
            sessions = listOf(session),
            more = true,
            selected = session,
        )
        val rendered = state.toString()
        val forbidden = listOf(
            "private-origin", "private-account", "el-GR", "1.75", "version-secret",
            "error-detail-secret", "session-id-secret", "session-title-secret",
            "private-project", "project-id-secret",
        )
        for (value in forbidden) {
            assertFalse("toString leaked $value", rendered.contains(value))
        }
    }
}
