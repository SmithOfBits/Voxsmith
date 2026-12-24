package com.smithofbits.voxsmith.app

import com.smithofbits.voxsmith.network.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SessionPagingTest {
    private class Item(val id: String, val label: String)

    private fun item(id: String, label: String = id) = Item(id, label)

    @Test
    fun dedupeKeepsFirstOccurrence() {
        val result = SessionPaging.dedupe(listOf(item("a", "first"), item("b"), item("a", "second"))) { it.id }
        assertEquals(listOf("a", "b"), result.map { it.id })
        assertEquals("first", result.first().label)
    }

    @Test
    fun mergeAppendsNewItemsWithoutDuplicates() {
        val existing = listOf(item("a", "old-a"), item("b", "old-b"))
        val incoming = listOf(item("b", "new-b"), item("c", "new-c"), item("c", "dup-c"))
        val merged = SessionPaging.merge(existing, incoming) { it.id }
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        assertEquals("old-a", merged[0].label)
        assertEquals("old-b", merged[1].label)
        assertEquals("new-c", merged[2].label)
    }

    @Test
    fun currentSelectionWinsAndRefreshesFromList() {
        val current = item("a", "old-a")
        val refreshed = item("a", "new-a")
        val result = SessionPaging.resolveSelection(listOf(item("b"), refreshed), current, "b") { it.id }
        assertSame(refreshed, result)
    }

    @Test
    fun currentSelectionIsKeptWhenNotInCurrentPage() {
        val current = item("later", "old")
        val result = SessionPaging.resolveSelection(listOf(item("a")), current, "a") { it.id }
        assertSame(current, result)
    }

    @Test
    fun persistedSelectionRestoresOnlyWhenNothingSelected() {
        val restored = item("persisted", "title")
        val result = SessionPaging.resolveSelection(listOf(item("a"), restored), null, "persisted") { it.id }
        assertSame(restored, result)

        val current = item("current")
        val currentResult = SessionPaging.resolveSelection(
            listOf(current, restored), current, "persisted"
        ) { it.id }
        assertSame(current, currentResult)

        assertNull(SessionPaging.resolveSelection(listOf(item("a")), null, "missing") { it.id })
        assertNull(SessionPaging.resolveSelection(listOf(item("a")), null, null) { it.id })
    }

    @Test
    fun restoredStoredSelectionUsesFreshRecordWhenFetchedAndStaysOffPage() {
        val saved = StoredSelection("id", "old title", "/old", "project")
        val restored = saved.toSession()
        val fresh = Session("id", "new title", "/new", "project")

        val replaced = SessionPaging.resolveSelection(listOf(fresh), restored, null) { it.id }
        assertSame(fresh, replaced)

        val offPage = SessionPaging.resolveSelection(
            listOf(Session("other", "title", "/dir", "project")),
            restored,
            null,
        ) { it.id }
        assertSame(restored, offPage)
    }

    @Test
    fun nextCursorRejectsBlankAndRepeatingCursors() {
        assertNull(SessionPaging.nextCursor(null, null))
        assertNull(SessionPaging.nextCursor("", null))
        assertNull(SessionPaging.nextCursor("   ", null))
        assertEquals("cursor-2", SessionPaging.nextCursor(" cursor-2 ", null))
        assertNull(SessionPaging.nextCursor("cursor-1", "cursor-1"))
        assertEquals("cursor-2", SessionPaging.nextCursor("cursor-2", "cursor-1"))
    }
}
